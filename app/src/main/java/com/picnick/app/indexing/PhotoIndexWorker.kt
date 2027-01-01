package com.picnick.app.indexing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.picnick.app.PicnickApp
import com.picnick.app.ai.FaceQualityResult
import com.picnick.app.data.geo.OfflineGeoResolver
import com.picnick.app.data.geo.PlaceResolutionStore
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.MediaStoreScanner
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.domain.SearchTextNormalizer
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * 執行照片離線索引的 WorkManager Worker：
 * 1. 同步 MediaStore 新增與刪除項目
 * 2. 依序對未索引照片執行：EXIF 離線地名 + ML Kit 中英 OCR + ONNX 圖文向量與零樣本分類
 * 3. 支援首啟前景快速索引（最近 500 張）與背景充電/閒置補齊
 * 4. 自動索引在鎖屏且未接電源時讓出，離開 App 或手機發熱時只分段處理；
 *    解鎖、接電、降溫或再次開啟 App 後從未完成的照片接續
 */
class PhotoIndexWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    internal var readConditions: () -> IndexDeviceConditions = { IndexDeviceConditions.read(applicationContext) }

    override suspend fun doWork(): Result {
        val container = (applicationContext as PicnickApp).container
        val workerToken = id.toString()
        container.foregroundSearchCoordinator.beginIndexing(workerToken)
        try {
            val prefs = container.preferences.preferences.first()
            if (prefs.isIndexingPaused) return Result.success()
            if (MediaStoreScanner.resolveMediaAccessLevel(applicationContext) == MediaAccessLevel.NONE) {
                container.preferences.takeDeferredIndexing()
                IndexResumeSignal.disarm(applicationContext)
                return Result.success()
            }

            val maxCount = inputData.getInt(KEY_MAX_PHOTOS, Int.MAX_VALUE)
            val isQuickStart = inputData.getBoolean(KEY_IS_QUICK_START, false)
            val gate = IndexLoadGate(
                userRequested = inputData.getBoolean(KEY_USER_REQUESTED, false),
                lockedPhotoBudget = if (isQuickStart) 0 else LOCKED_PHOTO_BUDGET,
                conditions = readConditions
            )
            if (gate.isBlocked()) {
                return yieldRemaining(container.preferences, isQuickStart, maxCount, gate.stoppedByLock)
            }

            if (isQuickStart) {
                runCatching { setForeground(createForegroundInfo("正在準備索引最近照片…")) }
            }

            // 升級後背景工作可能早於開啟 App 執行，須在同步加入新照片之前記下舊照片
            PlaceResolutionStore(applicationContext, container.photoDao).ensureInitialized()
            val syncResult = syncUnlessSuperseded(container.mediaStoreScanner)
            if (syncResult !is MediaSyncResult.Success) {
                // 仍有權限卻沒同步成功時，留待下次開啟 App 接續，不當成已處理完
                if (syncResult != MediaSyncResult.PermissionDenied) {
                    container.preferences.deferIndexing(
                        if (isQuickStart) maxCount.coerceAtLeast(1) else AppPreferences.DEFERRED_BACKGROUND
                    )
                }
                return Result.success()
            }
            // 背景工作若同時執行，會取到同一批照片而重複推論
            if (isQuickStart) IndexCoordinator.cancelBackground(applicationContext)
            val pendingOcr = container.photoDao.countUnindexed()
            val targetCfg = container.modelManager.loadModelConfig()
            val pendingEmbed = if (container.modelManager.isVisionReady()) {
                container.photoDao.countNeedingEmbedding(targetCfg.version)
            } else {
                0
            }
            val pendingQuality = container.photoDao.countPhotosNeedingQualityOrFace()
            if (pendingOcr == 0 && pendingEmbed == 0 && pendingQuality == 0) {
                if (isQuickStart) {
                    container.preferences.markQuickStartCompleted()
                    IndexCoordinator.enqueueBackgroundRemaining(
                        applicationContext,
                        requireChargingIdle = prefs.backgroundOnlyWhenChargingAndIdle
                    )
                }
                return Result.success()
            }

            var wroteEmbeddings = false

            // 只剩清晰度與人臉待補時用不到圖文模型，不為此載入
            val needsModel = pendingOcr > 0 || pendingEmbed > 0
            val modelReady = needsModel && container.embedder.ensureLoaded()
            if (modelReady &&
                (pendingOcr + pendingEmbed) >= 80 &&
                !container.foregroundSearchCoordinator.isForegroundSearchActive.value &&
                !IndexResumeSignal.hasYielded(applicationContext)
            ) {
                // 僅在大量批次索引且無前景搜尋時卸載文字模型以降低記憶體壓力；日常少量新增照片保留溫熱的搜尋文字模型。
                // 分段接續時不再卸載，否則每次回到 App 後的搜尋都得重新載入
                container.embedder.unloadTextModel()
            }
            val modelVersion = if (modelReady) container.embedder.config.version else 0

            val totalPending = pendingOcr
            var processed = 0
            // 階段 A：針對尚未做過 OCR/EXIF 的照片執行完整索引（預設連續索引全部）
            // 沒載入模型時略過：計數後才加入的照片留給下次執行，以免缺少向量
            while (needsModel && processed < maxCount && !isStopped && !gate.hasYielded) {
                if (container.preferences.preferences.first().isIndexingPaused) break

                val batchLimit = minOf(BATCH_SIZE, maxCount - processed)
                val batch = container.photoDao.getUnindexedRecent(batchLimit)
                if (batch.isEmpty()) break

                for (photo in batch) {
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    if (!gate.tryNext()) break
                    try {
                        val bitmap = container.mediaStoreScanner.decodeSampledBitmap(photo.contentUri)
                        if (bitmap == null) {
                            container.photoDao.incrementIndexErrorGuarded(
                                mediaId = photo.mediaId,
                                expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                expectedContentVersion = photo.contentVersion,
                                expectedMediaInstanceId = photo.mediaInstanceId
                            )
                        } else {
                            val ocrResult = container.ocrEngine.recognizeWithBoxes(bitmap)
                            val ocrText = ocrResult.fullText
                            val ocrSearchTokens = SearchTextNormalizer.normalize(ocrText)
                            val rawEmbedding = if (modelReady) container.embedder.encodeImage(bitmap) else null
                            val fqResult = runCatching {
                                container.faceQualityAnalyzer.analyze(bitmap, photo.isScreenshot)
                            }.getOrDefault(FaceQualityResult(faceCount = 0, blurScore = 0.5f, qualityScore = 0.5f))
                            bitmap.recycle()

                            val encodedEmbedding = rawEmbedding?.let { EmbeddingCodec.encode(it) }
                            val categoryPair = when {
                                photo.isScreenshot -> "screenshot" to 1.0f
                                rawEmbedding != null -> container.embedder.classifyImageEmbedding(rawEmbedding)
                                ocrText.length >= 25 -> "document" to 0.75f
                                else -> null
                            }

                            val location = container.mediaStoreScanner.readExifLocation(photo.contentUri)
                            val place = location?.let { OfflineGeoResolver.resolve(it.lat, it.lon) }

                            val updated = container.photoDao.updateIndexResultGuarded(
                                mediaId = photo.mediaId,
                                expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                expectedContentVersion = photo.contentVersion,
                                expectedMediaInstanceId = photo.mediaInstanceId,
                                ocrText = ocrText,
                                ocrSearchTokens = ocrSearchTokens,
                                ocrBoxesJson = ocrResult.boxesJson,
                                categoryKey = categoryPair?.first,
                                categoryScore = categoryPair?.second ?: 0f,
                                embedding = encodedEmbedding,
                                embeddingVersion = if (encodedEmbedding != null) modelVersion else 0,
                                latitude = location?.lat,
                                longitude = location?.lon,
                                cityName = place?.cityName,
                                countryName = place?.countryName,
                                indexedAtMillis = System.currentTimeMillis(),
                                faceCount = fqResult.faceCount,
                                blurScore = fqResult.blurScore,
                                qualityScore = fqResult.qualityScore
                            )
                            if (updated > 0 && encodedEmbedding != null) {
                                wroteEmbeddings = true
                            }
                            processed++
                            if (isQuickStart && processed % 15 == 0) {
                                val displayTotal = if (maxCount == Int.MAX_VALUE) totalPending else minOf(maxCount, totalPending)
                                runCatching {
                                    setForeground(createForegroundInfo("已索引 $processed / $displayTotal 張照片"))
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        container.photoDao.incrementIndexErrorGuarded(
                            mediaId = photo.mediaId,
                            expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                            expectedContentVersion = photo.contentVersion,
                            expectedMediaInstanceId = photo.mediaInstanceId
                        )
                    }
                    container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                }
            }

            // 階段 B：若模型已就緒，針對「先前已完成 OCR 但尚未算向量（或模型升版）」的照片只補算向量
            if (modelReady) {
                while (processed < maxCount && !isStopped && !gate.hasYielded) {
                    if (container.preferences.preferences.first().isIndexingPaused) break
                    val batchLimit = minOf(BATCH_SIZE, maxCount - processed)
                    val backfillBatch = container.photoDao.getPhotosNeedingEmbedding(modelVersion, batchLimit)
                    if (backfillBatch.isEmpty()) break

                    for (photo in backfillBatch) {
                        if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                        container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                        if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                        if (!gate.tryNext()) break
                        try {
                            val bitmap = container.mediaStoreScanner.decodeSampledBitmap(
                                photo.contentUri,
                                maxDimension = container.embedder.config.imageSize * 2
                            )
                            if (bitmap == null) {
                                container.photoDao.incrementIndexErrorGuarded(
                                    mediaId = photo.mediaId,
                                    expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                    expectedContentVersion = photo.contentVersion,
                                    expectedMediaInstanceId = photo.mediaInstanceId
                                )
                            } else {
                                val rawEmbedding = container.embedder.encodeImage(bitmap)
                                bitmap.recycle()
                                if (rawEmbedding != null) {
                                    val encoded = EmbeddingCodec.encode(rawEmbedding)
                                    val categoryPair = if (photo.isScreenshot) {
                                        "screenshot" to 1.0f
                                    } else {
                                        container.embedder.classifyImageEmbedding(rawEmbedding)
                                    }
                                    val updated = container.photoDao.updateEmbeddingBackfillGuarded(
                                        mediaId = photo.mediaId,
                                        expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                        expectedContentVersion = photo.contentVersion,
                                        expectedMediaInstanceId = photo.mediaInstanceId,
                                        embedding = encoded,
                                        embeddingVersion = modelVersion,
                                        categoryKey = categoryPair?.first,
                                        categoryScore = categoryPair?.second ?: 0f
                                    )
                                    if (updated > 0) wroteEmbeddings = true
                                } else {
                                    container.photoDao.incrementIndexErrorGuarded(
                                        mediaId = photo.mediaId,
                                        expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                        expectedContentVersion = photo.contentVersion,
                                        expectedMediaInstanceId = photo.mediaInstanceId
                                    )
                                }
                                processed++
                            }
                        } catch (_: Throwable) {
                            container.photoDao.incrementIndexErrorGuarded(
                                mediaId = photo.mediaId,
                                expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                expectedContentVersion = photo.contentVersion,
                                expectedMediaInstanceId = photo.mediaInstanceId
                            )
                        }
                        container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                        if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    }
                }
            }

            // 階段 C：針對已完成索引但尚未分析清晰度與人臉的既有照片補齊品質與人臉欄位
            val stageCTotal = container.photoDao.countPhotosNeedingQualityOrFace()
            var stageCProcessed = 0
            while (processed < maxCount && !isStopped && !gate.hasYielded) {
                if (container.preferences.preferences.first().isIndexingPaused) break
                val batchLimit = minOf(BATCH_SIZE, maxCount - processed)
                val qualityBatch = container.photoDao.getPhotosNeedingQualityOrFace(batchLimit)
                if (qualityBatch.isEmpty()) break

                for (photo in qualityBatch) {
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    if (!gate.tryNext()) break
                    try {
                        val bitmap = container.mediaStoreScanner.decodeSampledBitmap(
                            photo.contentUri,
                            maxDimension = 512
                        )
                        if (bitmap == null) {
                            container.photoDao.incrementIndexErrorGuarded(
                                mediaId = photo.mediaId,
                                expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                expectedContentVersion = photo.contentVersion,
                                expectedMediaInstanceId = photo.mediaInstanceId
                            )
                        } else {
                            val fqResult = runCatching {
                                container.faceQualityAnalyzer.analyze(bitmap, photo.isScreenshot)
                            }.getOrDefault(FaceQualityResult(faceCount = 0, blurScore = 0.5f, qualityScore = 0.5f))
                            bitmap.recycle()

                            container.photoDao.updateQualityAndFaceGuarded(
                                mediaId = photo.mediaId,
                                expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                                expectedContentVersion = photo.contentVersion,
                                expectedMediaInstanceId = photo.mediaInstanceId,
                                faceCount = fqResult.faceCount,
                                blurScore = fqResult.blurScore,
                                qualityScore = fqResult.qualityScore
                            )
                            processed++
                            stageCProcessed++
                            if (isQuickStart && stageCProcessed % 15 == 0) {
                                runCatching {
                                    setForeground(createForegroundInfo("已補充分析 $stageCProcessed / $stageCTotal 張照片"))
                                }
                            }
                        }
                    } catch (_: Throwable) {
                        container.photoDao.incrementIndexErrorGuarded(
                            mediaId = photo.mediaId,
                            expectedDateModifiedSeconds = photo.dateModifiedSeconds,
                            expectedContentVersion = photo.contentVersion,
                            expectedMediaInstanceId = photo.mediaInstanceId
                        )
                    }
                    container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                }
            }

            if (wroteEmbeddings) {
                container.searchEngine.invalidateEmbeddingCache()
            }

            if (gate.hasYielded) {
                val remaining = if (maxCount == Int.MAX_VALUE) maxCount else maxCount - processed
                return yieldRemaining(container.preferences, isQuickStart, remaining, gate.stoppedByLock)
            }

            // 中途停止或暫停不算完成，也不再排入後續工作
            val latestPrefs = container.preferences.preferences.first()
            if (isQuickStart && !isStopped && !latestPrefs.isIndexingPaused) {
                container.preferences.markQuickStartCompleted()
                // 索引期間使用者可能改過充電規則，不可用開始時的舊值蓋掉
                IndexCoordinator.enqueueBackgroundRemaining(
                    applicationContext,
                    requireChargingIdle = latestPrefs.backgroundOnlyWhenChargingAndIdle
                )
            }

            return Result.success()
        } finally {
            container.foregroundSearchCoordinator.endIndexing(workerToken)
        }
    }

    /**
     * 結束這次執行，把剩餘照片留給之後：解鎖、回到 App、降溫或接電後接續原本的工作，
     * 在那之前即時索引交給背景工作，背景索引則延後重試。
     */
    private suspend fun yieldRemaining(
        preferences: AppPreferences,
        isQuickStart: Boolean,
        remaining: Int,
        stoppedByLock: Boolean
    ): Result {
        val limit = if (isQuickStart) remaining.coerceAtLeast(1) else AppPreferences.DEFERRED_BACKGROUND
        if (!preferences.deferIndexing(limit)) return Result.success()
        val result = if (isQuickStart) {
            IndexCoordinator.enqueueBackgroundRemaining(
                applicationContext,
                requireChargingIdle = preferences.preferences.first().backgroundOnlyWhenChargingAndIdle,
                afterYielding = true
            )
            Result.success()
        } else {
            Result.retry()
        }
        IndexResumeSignal.arm(applicationContext, preferences, stoppedByLock)
        return result
    }

    /** 開啟 App 時畫面也會同步；被較新的同步取代時稍後再試，避免把未完成當成沒有照片。 */
    private suspend fun syncUnlessSuperseded(scanner: MediaStoreScanner): MediaSyncResult {
        repeat(SUPERSEDED_SYNC_RETRIES) {
            val result = scanner.syncMediaStoreWithResult()
            if (result != MediaSyncResult.Superseded) return result
            delay(SUPERSEDED_SYNC_DELAY_MS)
        }
        return scanner.syncMediaStoreWithResult()
    }

    private fun createForegroundInfo(contentText: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Picnick 離線相簿索引",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        // 已開啟的畫面直接回到前面，不再疊一份；以自己的編號與掃描通知的 PendingIntent 區分
        val openApp = applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            ?.let { intent ->
                PendingIntent.getActivity(applicationContext, NOTIFICATION_ID, intent, PendingIntent.FLAG_IMMUTABLE)
            }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Picnick 正在離線建立照片索引")
            .setContentText(contentText)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_MAX_PHOTOS = "max_photos"
        const val KEY_IS_QUICK_START = "is_quick_start"

        /** 使用者明確要求立即索引，鎖屏時也不讓出。 */
        const val KEY_USER_REQUESTED = "user_requested"

        /** 使用者允許不充電也背景索引時，鎖屏期間每次執行處理的張數。 */
        internal const val LOCKED_PHOTO_BUDGET = 20
        private const val SUPERSEDED_SYNC_RETRIES = 2
        private const val SUPERSEDED_SYNC_DELAY_MS = 2_000L
        private const val BATCH_SIZE = 20
        private const val CHANNEL_ID = "picnick_indexing"
        private const val NOTIFICATION_ID = 1001
    }
}

object IndexCoordinator {
    private const val QUICK_WORK_NAME = "picnick_quick_index"
    private const val BG_WORK_NAME = "picnick_bg_index"
    private const val USER_REQUESTED_TAG = "picnick_user_requested_index"
    private const val BACKGROUND_RETRY_MINUTES = 15L

    /**
     * 自動連續索引未完成的照片（可隨時暫停），鎖屏且未接電源時會讓出。
     * [replaceExisting] 只決定是否取代既有工作，與降載無關；使用者明確要求時改用 [enqueueUserRequested]。
     */
    fun enqueueQuickStart(
        context: Context,
        limit: Int = Int.MAX_VALUE,
        replaceExisting: Boolean = false
    ) = submitQuick(
        context = context,
        limit = limit,
        userRequested = false,
        policy = if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
    )

    /** 使用者明確要求立即索引或重試：索引全部未完成的照片，鎖屏時仍全速進行。 */
    fun enqueueUserRequested(context: Context) =
        submitQuick(context, Int.MAX_VALUE, userRequested = true, policy = ExistingWorkPolicy.REPLACE)

    /**
     * 模型就緒後重新開始索引，讓執行中的工作也用上模型。
     * 這是自動接續，仍受降載限制；只有取代的是使用者要求且尚未完成的索引時，才沿用該要求。
     */
    internal suspend fun restartWithReadyModel(context: Context) {
        val replacesUserRequest = WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkFlow(QUICK_WORK_NAME)
            .first()
            .any { !it.state.isFinished && USER_REQUESTED_TAG in it.tags }
        if (replacesUserRequest) {
            enqueueUserRequested(context)
        } else {
            enqueueQuickStart(context, replaceExisting = true)
        }
    }

    /** 即時索引開始處理照片時呼叫；它結束或讓出時都會重新排入背景工作。 */
    internal fun cancelBackground(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork(BG_WORK_NAME)
    }

    /** 接續先前因鎖屏、離開 App 或發熱讓出的索引；沒有讓出過、已暫停或無相片權限時不做任何事。 */
    internal suspend fun resumeDeferred(context: Context, preferences: AppPreferences) {
        if (MediaStoreScanner.resolveMediaAccessLevel(context) == MediaAccessLevel.NONE) {
            preferences.takeDeferredIndexing()
            IndexResumeSignal.disarm(context)
            return
        }
        val prefs = preferences.preferences.first()
        if (prefs.isIndexingPaused) {
            preferences.takeDeferredIndexing()
            IndexResumeSignal.disarm(context)
            return
        }
        val limit = preferences.takeDeferredIndexing() ?: return
        if (limit == AppPreferences.DEFERRED_BACKGROUND) {
            val quickUnfinished = WorkManager.getInstance(context)
                .getWorkInfosForUniqueWorkFlow(QUICK_WORK_NAME)
                .first()
                .any { !it.state.isFinished }
            if (quickUnfinished) {
                // 即時索引已取代背景工作，此時再排入會同時處理相同照片；它結束或讓出時會自行排入。
                // 保留紀錄，萬一它沒能正常結束，下次開啟 App 仍可接續
                preferences.deferIndexing(limit)
                return
            }
            enqueueBackgroundRemaining(
                context,
                requireChargingIdle = prefs.backgroundOnlyWhenChargingAndIdle
            )
            return
        }
        // 讓出的那次執行可能還在收尾，用 KEEP 會被丟棄，因此排在其後
        submitQuick(context, limit, userRequested = false, policy = ExistingWorkPolicy.APPEND_OR_REPLACE)
        // 即時索引結束或再次讓出時都會重新排入背景工作，期間不需要兩者同時處理相同照片
        cancelBackground(context)
    }

    private fun submitQuick(
        context: Context,
        limit: Int,
        userRequested: Boolean,
        policy: ExistingWorkPolicy
    ) {
        val request = OneTimeWorkRequestBuilder<PhotoIndexWorker>()
            .setInputData(
                workDataOf(
                    PhotoIndexWorker.KEY_MAX_PHOTOS to limit,
                    PhotoIndexWorker.KEY_IS_QUICK_START to true,
                    PhotoIndexWorker.KEY_USER_REQUESTED to userRequested
                )
            )
            // WorkInfo 查不到輸入資料，因此另以標籤記錄
            .apply { if (userRequested) addTag(USER_REQUESTED_TAG) }
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(QUICK_WORK_NAME, policy, request)
    }

    /**
     * 剩餘照片在充電＋閒置時由背景補齊。
     * [afterYielding] 表示索引剛讓出；不要求充電時先等一段時間，避免立刻又開始處理。
     */
    fun enqueueBackgroundRemaining(
        context: Context,
        requireChargingIdle: Boolean = true,
        afterYielding: Boolean = false
    ) {
        val constraints = Constraints.Builder()
            .setRequiresCharging(requireChargingIdle)
            .setRequiresDeviceIdle(requireChargingIdle)
            .setRequiresBatteryNotLow(true)
            .build()

        val request = OneTimeWorkRequestBuilder<PhotoIndexWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
            .apply {
                // WorkManager 不允許要求裝置閒置的工作自訂重試間隔
                if (!requireChargingIdle) {
                    setBackoffCriteria(BackoffPolicy.LINEAR, BACKGROUND_RETRY_MINUTES, TimeUnit.MINUTES)
                    if (afterYielding) setInitialDelay(BACKGROUND_RETRY_MINUTES, TimeUnit.MINUTES)
                }
            }
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            BG_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelAll(context: Context) {
        IndexResumeSignal.disarm(context)
        if (MediaStoreScanner.resolveMediaAccessLevel(context) == MediaAccessLevel.NONE) {
            IndexResumeSignal.clearDeferredIfRevoked(context)
        }
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(QUICK_WORK_NAME)
        wm.cancelUniqueWork(BG_WORK_NAME)
    }
}
