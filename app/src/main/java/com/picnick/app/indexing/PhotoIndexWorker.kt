package com.picnick.app.indexing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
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
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.media.MediaSyncResult
import com.picnick.app.domain.SearchTextNormalizer
import kotlinx.coroutines.flow.first

/**
 * 執行照片離線索引的 WorkManager Worker：
 * 1. 同步 MediaStore 新增與刪除項目
 * 2. 依序對未索引照片執行：EXIF 離線地名 + ML Kit 中英 OCR + ONNX 圖文向量與零樣本分類
 * 3. 支援首啟前景快速索引（最近 500 張）與背景充電/閒置補齊
 */
class PhotoIndexWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as PicnickApp).container
        val workerToken = id.toString()
        container.foregroundSearchCoordinator.beginIndexing(workerToken)
        try {
            val prefs = container.preferences.preferences.first()
            if (prefs.isIndexingPaused) return Result.success()

            val maxCount = inputData.getInt(KEY_MAX_PHOTOS, Int.MAX_VALUE)
            val isQuickStart = inputData.getBoolean(KEY_IS_QUICK_START, false)

            if (isQuickStart) {
                runCatching { setForeground(createForegroundInfo("正在準備索引最近照片…")) }
            }

            val syncResult = container.mediaStoreScanner.syncMediaStoreWithResult()
            if (syncResult !is MediaSyncResult.Success) {
                return Result.success()
            }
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

            val modelReady = container.embedder.ensureLoaded()
            if (modelReady &&
                (pendingOcr + pendingEmbed) >= 80 &&
                !container.foregroundSearchCoordinator.isForegroundSearchActive.value
            ) {
                // 僅在大量批次索引且無前景搜尋時卸載文字模型以降低記憶體壓力；日常少量新增照片保留溫熱的搜尋文字模型
                container.embedder.unloadTextModel()
            }
            val modelVersion = if (modelReady) container.embedder.config.version else 0

            val totalPending = pendingOcr
            var processed = 0
            // 階段 A：針對尚未做過 OCR/EXIF 的照片執行完整索引（預設連續索引全部）
            while (processed < maxCount && !isStopped) {
                if (container.preferences.preferences.first().isIndexingPaused) break

                val batchLimit = minOf(BATCH_SIZE, maxCount - processed)
                val batch = container.photoDao.getUnindexedRecent(batchLimit)
                if (batch.isEmpty()) break

                for (photo in batch) {
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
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
                            val place = location?.let { OfflineGeoResolver.resolvePrecise(applicationContext, it.lat, it.lon) }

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
                while (processed < maxCount && !isStopped) {
                    if (container.preferences.preferences.first().isIndexingPaused) break
                    val batchLimit = minOf(BATCH_SIZE, maxCount - processed)
                    val backfillBatch = container.photoDao.getPhotosNeedingEmbedding(modelVersion, batchLimit)
                    if (backfillBatch.isEmpty()) break

                    for (photo in backfillBatch) {
                        if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                        container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                        if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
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
            while (processed < maxCount && !isStopped) {
                if (container.preferences.preferences.first().isIndexingPaused) break
                val batchLimit = minOf(BATCH_SIZE, maxCount - processed)
                val qualityBatch = container.photoDao.getPhotosNeedingQualityOrFace(batchLimit)
                if (qualityBatch.isEmpty()) break

                for (photo in qualityBatch) {
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
                    container.foregroundSearchCoordinator.yieldIfForegroundSearching()
                    if (isStopped || container.preferences.preferences.first().isIndexingPaused) break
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

            if (isQuickStart) {
                container.preferences.markQuickStartCompleted()
                IndexCoordinator.enqueueBackgroundRemaining(applicationContext, requireChargingIdle = prefs.backgroundOnlyWhenChargingAndIdle)
            }

            return Result.success()
        } finally {
            container.foregroundSearchCoordinator.endIndexing(workerToken)
        }
    }

    private fun createForegroundInfo(contentText: String): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Picnick 離線相簿索引",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("Picnick 正在離線建立照片索引")
            .setContentText(contentText)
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
        private const val BATCH_SIZE = 20
        private const val CHANNEL_ID = "picnick_indexing"
        private const val NOTIFICATION_ID = 1001
    }
}

object IndexCoordinator {
    private const val QUICK_WORK_NAME = "picnick_quick_index"
    private const val BG_WORK_NAME = "picnick_bg_index"

    /** 前景立即連續索引全部未索引照片（可隨時暫停） */
    fun enqueueQuickStart(
        context: Context,
        limit: Int = Int.MAX_VALUE,
        replaceExisting: Boolean = false
    ) {
        val request = OneTimeWorkRequestBuilder<PhotoIndexWorker>()
            .setInputData(
                workDataOf(
                    PhotoIndexWorker.KEY_MAX_PHOTOS to limit,
                    PhotoIndexWorker.KEY_IS_QUICK_START to true
                )
            )
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            QUICK_WORK_NAME,
            if (replaceExisting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    /** 剩餘照片在充電＋閒置時由背景補齊 */
    fun enqueueBackgroundRemaining(context: Context, requireChargingIdle: Boolean = true) {
        val constraints = Constraints.Builder()
            .setRequiresCharging(requireChargingIdle)
            .setRequiresDeviceIdle(requireChargingIdle)
            .setRequiresBatteryNotLow(true)
            .build()

        val request = OneTimeWorkRequestBuilder<PhotoIndexWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(PhotoIndexWorker.KEY_IS_QUICK_START to false))
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            BG_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    fun cancelAll(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(QUICK_WORK_NAME)
        wm.cancelUniqueWork(BG_WORK_NAME)
    }
}
