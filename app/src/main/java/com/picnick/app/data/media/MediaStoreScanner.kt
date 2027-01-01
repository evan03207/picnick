package com.picnick.app.data.media

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import androidx.room.withTransaction
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SyncMetadataEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

data class ExifLocation(val lat: Double, val lon: Double)

enum class MediaAccessLevel {
    FULL,
    PARTIAL,
    NONE
}

sealed interface MediaSyncResult {
    data class Success(val visibleCount: Int, val accessLevel: MediaAccessLevel) : MediaSyncResult {
        var hasChanges: Boolean = false
            internal set

        internal constructor(
            visibleCount: Int,
            accessLevel: MediaAccessLevel,
            hasChanges: Boolean
        ) : this(visibleCount, accessLevel) {
            this.hasChanges = hasChanges
        }
    }
    data object PermissionDenied : MediaSyncResult
    data object Superseded : MediaSyncResult
    data class Failed(val reason: String) : MediaSyncResult
}

/**
 * 掃描 Android MediaStore 中的靜態照片與截圖（v1 排除 GIF 與影片），
 * 並以「授權層級區分 + 世代序號防競態 + 不可見隔離而非誤刪」的方式同步至 Room 資料庫：
 * - FULL：完整授權，可安全清理確定已從系統相簿刪除的列
 * - PARTIAL：部分授權（API 34+），僅將不可見項目設為 `isVisible = 0`，絕不刪除使用者收藏／手動分類
 * - NONE / SecurityException：全部隱藏保留資料，絕不誤刪
 * - null 游標 / 讀取中斷 / 取消：絕不執行差集刪除或部分提交
 */
class MediaStoreScanner(
    private val context: Context,
    private val photoDao: PhotoDao,
    private val database: PicnickDatabase? = null,
    private val accessLevelProvider: () -> MediaAccessLevel = { resolveMediaAccessLevel(context) },
    private val onVisibilityChanged: ((hiddenOrModifiedIds: Set<Long>) -> Unit)? = null,
    private val onInMemoryInvalidate: (() -> Unit)? = null
) {
    private val syncGeneration = AtomicLong(0L)
    private val commitMutex = Mutex()

    private class SyncSupersededException : RuntimeException()

    /** 僅供決定性鎖閂回歸測試使用（在取得提交鎖前模擬查詢晚完成競態） */
    internal var beforeCommitHook: (suspend (generation: Long) -> Unit)? = null

    init {
        isolateUnconfirmedVisibilityOnStartup()
    }

    /**
     * 冷啟動／重建時，若當前系統授權小於上次已確認範圍（例如由 FULL 縮為 PARTIAL 或 NONE），
     * 在首次成功同步完成前立即隱藏尚未確認的舊列，絕不刪除使用者標記。
     */
    private fun isolateUnconfirmedVisibilityOnStartup() {
        val db = database ?: return
        runCatching {
            val currentAccess = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
            val sqliteDb = db.openHelper.writableDatabase
            val lastConfirmed = sqliteDb.query("SELECT lastConfirmedAccessLevel FROM sync_metadata WHERE id = 1 LIMIT 1").use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            if (currentAccess == MediaAccessLevel.NONE ||
                (currentAccess == MediaAccessLevel.PARTIAL && lastConfirmed != MediaAccessLevel.PARTIAL.name)
            ) {
                sqliteDb.execSQL("UPDATE photos SET isVisible = 0 WHERE isVisible = 1")
                onInMemoryInvalidate?.invoke() ?: onVisibilityChanged?.invoke(emptySet())
            } else if (currentAccess == MediaAccessLevel.PARTIAL && lastConfirmed == MediaAccessLevel.PARTIAL.name) {
                val allowedIds = runCatching {
                    val ids = HashSet<Long>()
                    val cursor = context.contentResolver.query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        arrayOf(MediaStore.Images.Media._ID),
                        "${MediaStore.Images.Media.MIME_TYPE} != ?",
                        arrayOf("image/gif"),
                        null
                    ) ?: throw IllegalStateException("null_cursor")
                    cursor.use { c ->
                        val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                        while (c.moveToNext()) {
                            ids.add(c.getLong(idCol))
                        }
                    }
                    ids
                }.getOrNull()

                if (allowedIds == null) {
                    sqliteDb.execSQL("UPDATE photos SET isVisible = 0 WHERE isVisible = 1")
                    onInMemoryInvalidate?.invoke() ?: onVisibilityChanged?.invoke(emptySet())
                } else {
                    val toHide = mutableListOf<Long>()
                    sqliteDb.query("SELECT mediaId FROM photos WHERE isVisible = 1").use { c ->
                        while (c.moveToNext()) {
                            val id = c.getLong(0)
                            if (id !in allowedIds) {
                                toHide.add(id)
                            }
                        }
                    }
                    if (toHide.isNotEmpty()) {
                        toHide.chunked(300).forEach { batch ->
                            val placeholders = batch.joinToString(",") { "?" }
                            sqliteDb.execSQL(
                                "UPDATE photos SET isVisible = 0 WHERE mediaId IN ($placeholders)",
                                batch.map { it as Any }.toTypedArray()
                            )
                        }
                        onVisibilityChanged?.invoke(toHide.toSet())
                    }
                }
            }
        }
    }

    suspend fun syncMediaStore(): Int = when (val result = syncMediaStoreWithResult()) {
        is MediaSyncResult.Success -> result.visibleCount
        MediaSyncResult.PermissionDenied,
        MediaSyncResult.Superseded,
        is MediaSyncResult.Failed -> 0
    }

    suspend fun syncMediaStoreWithResult(): MediaSyncResult = withContext(Dispatchers.IO) {
        val myGen = syncGeneration.incrementAndGet()
        val startAccess = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
        if (startAccess == MediaAccessLevel.NONE) {
            return@withContext commitHideAllIfLatest(myGen, MediaSyncResult.PermissionDenied)
        }

        // QA-33：PARTIAL 同級改選或查詢期間，提交前先將既有可見列隔離為不可見，避免查詢耗時途中讀取未確認舊列
        if (startAccess == MediaAccessLevel.PARTIAL) {
            val preIsolated = commitMutex.withLock {
                if (syncGeneration.get() != myGen) return@withLock false
                val nextId = resolveNextInstanceIdLocked()
                photoDao.hideAllPhotos()
                photoDao.saveSyncMetadata(
                    SyncMetadataEntity(
                        id = 1,
                        lastConfirmedAccessLevel = "",
                        nextInstanceId = nextId
                    )
                )
                true
            }
            if (!preIsolated) {
                return@withContext MediaSyncResult.Superseded
            }
            onInMemoryInvalidate?.invoke() ?: onVisibilityChanged?.invoke(emptySet())
        }

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.ORIENTATION,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.SIZE,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME
        )

        val selection = "${MediaStore.Images.Media.MIME_TYPE} != ?"
        val selectionArgs = arrayOf("image/gif")
        val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC"

        val scanned = mutableListOf<PhotoEntity>()
        val activeIds = HashSet<Long>()

        try {
            val cursor = try {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    selectionArgs,
                    sortOrder
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SecurityException) {
                return@withContext commitHideAllIfLatest(myGen, MediaSyncResult.PermissionDenied)
            } catch (t: Throwable) {
                return@withContext commitHideAllIfLatest(
                    myGen,
                    MediaSyncResult.Failed(t.message ?: t.javaClass.simpleName)
                )
            }

            if (cursor == null) {
                val latestAccess = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
                if (latestAccess == MediaAccessLevel.NONE) {
                    return@withContext commitHideAllIfLatest(myGen, MediaSyncResult.PermissionDenied)
                }
                return@withContext commitHideAllIfLatest(myGen, MediaSyncResult.Failed("null_cursor"))
            }

            try {
                cursor.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val nameCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                    val bucketCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                    val takenCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                    val addedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                    val modifiedCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                    val widthCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                    val heightCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
                    val orientationCol = c.getColumnIndex(MediaStore.Images.Media.ORIENTATION)
                    val pathCol = c.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                    val sizeCol = c.getColumnIndex(MediaStore.Images.Media.SIZE)
                    val ownerCol = c.getColumnIndex(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)

                    while (c.moveToNext()) {
                        coroutineContext.ensureActive()
                        val id = c.getLong(idCol)
                        val name = c.getString(nameCol) ?: "IMG_$id"
                        val bucket = c.getString(bucketCol) ?: "其他"
                        val taken = c.getLong(takenCol)
                        val added = c.getLong(addedCol)
                        val modified = c.getLong(modifiedCol)
                        val rawWidth = c.getInt(widthCol)
                        val rawHeight = c.getInt(heightCol)
                        val orientation = if (orientationCol >= 0) c.getInt(orientationCol) else 0
                        val (width, height) = applyOrientation(rawWidth, rawHeight, orientation)
                        val relativePath = c.getString(pathCol) ?: ""
                        val fileSizeBytes = if (sizeCol >= 0) c.getLong(sizeCol).coerceAtLeast(0L) else 0L
                        val ownerPackage = if (ownerCol >= 0) c.getString(ownerCol) else null

                        val timestamp = if (taken > 0L) taken else added * 1000L
                        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                        val sourceType = classifySourceType(
                            relativePath = relativePath,
                            bucketName = bucket,
                            displayName = name
                        )
                        val sourceApp = SourceAppClassifier.classify(
                            sourceType = sourceType,
                            relativePath = relativePath,
                            bucketName = bucket,
                            displayName = name,
                            ownerPackageName = ownerPackage
                        )
                        val isScreenshot = sourceType == PhotoSourceType.SCREENSHOT

                        activeIds.add(id)
                        scanned.add(
                            PhotoEntity(
                                mediaId = id,
                                contentUri = uri.toString(),
                                displayName = name,
                                bucketName = bucket,
                                dateTakenMillis = timestamp,
                                dateModifiedSeconds = modified,
                                width = width,
                                height = height,
                                isScreenshot = isScreenshot,
                                sourceType = sourceType.key,
                                sourceApp = sourceApp,
                                fileSizeBytes = fileSizeBytes,
                                isVisible = true
                            )
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: SecurityException) {
                return@withContext commitHideAllIfLatest(myGen, MediaSyncResult.PermissionDenied)
            } catch (t: Throwable) {
                return@withContext commitHideAllIfLatest(
                    myGen,
                    MediaSyncResult.Failed(t.message ?: t.javaClass.simpleName)
                )
            }

            beforeCommitHook?.invoke(myGen)
            coroutineContext.ensureActive()
        } catch (ce: CancellationException) {
            handleCancellationIsolation(myGen)
            throw ce
        }

        var affectedIds: Set<Long> = emptySet()
        val result: MediaSyncResult = commitMutex.withLock {
            if (syncGeneration.get() != myGen) {
                return@withLock MediaSyncResult.Superseded
            }
            val currentAccess = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
            if (currentAccess == MediaAccessLevel.NONE) {
                val existingIds = photoDao.getMediaSyncRows().filter { it.isVisible }.map { it.mediaId }.toSet()
                val nextId = resolveNextInstanceIdLocked()
                photoDao.hideAllPhotos()
                photoDao.saveSyncMetadata(
                    SyncMetadataEntity(
                        id = 1,
                        lastConfirmedAccessLevel = MediaAccessLevel.NONE.name,
                        nextInstanceId = nextId
                    )
                )
                affectedIds = existingIds
                return@withLock MediaSyncResult.PermissionDenied
            }
            if (currentAccess != startAccess) {
                // 查詢期間授權層級已變動：立即隔離尚未確認的可見舊列，拒絕提交過期查詢結果
                val existingIds = photoDao.getMediaSyncRows().filter { it.isVisible }.map { it.mediaId }.toSet()
                val nextId = resolveNextInstanceIdLocked()
                photoDao.hideAllPhotos()
                photoDao.saveSyncMetadata(
                    SyncMetadataEntity(
                        id = 1,
                        lastConfirmedAccessLevel = "",
                        nextInstanceId = nextId
                    )
                )
                affectedIds = existingIds
                return@withLock MediaSyncResult.Superseded
            }

            fun ensureStillCurrent() {
                val latest = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
                if (syncGeneration.get() != myGen || latest != currentAccess) {
                    throw SyncSupersededException()
                }
            }

            val changed = HashSet<Long>()
            var syncHasChanges = false
            val applyChanges: suspend () -> Unit = {
                var localChanged = false
                val existingRows = photoDao.getMediaSyncRows()
                // QA-28：在交易內讀完既有列後立即再次核對世代序號與授權，防止舊交易先刪後補
                ensureStillCurrent()

                val baseNext = maxOf(
                    photoDao.getSyncMetadata()?.nextInstanceId ?: 1L,
                    (existingRows.maxOfOrNull { it.mediaInstanceId } ?: 0L) + 1L,
                    (photoDao.getMaxMediaInstanceId() ?: 0L) + 1L
                )
                var nextInstanceId = baseNext

                val existingMap = existingRows.associateBy { it.mediaId }
                val missingIds = existingMap.keys.filterNot { it in activeIds }

                val toInsert = mutableListOf<PhotoEntity>()
                val toReplace = mutableListOf<PhotoEntity>()
                val toRevealIds = mutableListOf<Long>()

                for (photo in scanned) {
                    val prev = existingMap[photo.mediaId]
                    if (prev == null) {
                        toInsert.add(photo.copy(mediaInstanceId = nextInstanceId++))
                    } else if (isMediaIdReused(prev, photo)) {
                        // 不同照片重用舊 mediaId：強制以全新列與全新實例身分覆寫，絕不繼承舊收藏或手動分類
                        toReplace.add(photo.copy(mediaInstanceId = nextInstanceId++))
                        changed.add(photo.mediaId)
                    } else {
                        if (!prev.isVisible) {
                            toRevealIds.add(photo.mediaId)
                        }
                        val contentChanged = photo.dateModifiedSeconds != prev.dateModifiedSeconds ||
                            (prev.fileSizeBytes > 0L && photo.fileSizeBytes > 0L && photo.fileSizeBytes != prev.fileSizeBytes) ||
                            (prev.width > 0 && photo.width > 0 && photo.width != prev.width) ||
                            (prev.height > 0 && photo.height > 0 && photo.height != prev.height) ||
                            isTakenSecondReplaced(prev.dateTakenMillis, photo.dateTakenMillis)
                        if (contentChanged) {
                            photoDao.resetForReindex(photo.mediaId, photo.dateModifiedSeconds)
                            // 拍攝時間也屬於新內容；不更新的話，之後每次同步都會再判定為已替換
                            if (photo.dateTakenMillis > 0L && photo.dateTakenMillis != prev.dateTakenMillis) {
                                photoDao.updateDateTaken(photo.mediaId, photo.dateTakenMillis)
                            }
                            changed.add(photo.mediaId)
                            localChanged = true
                        }
                        if (photo.displayName != prev.displayName || photo.bucketName != prev.bucketName) {
                            photoDao.updateNames(photo.mediaId, photo.displayName, photo.bucketName)
                            changed.add(photo.mediaId)
                            localChanged = true
                        }
                        if (photo.sourceType != prev.sourceType || photo.isScreenshot != prev.isScreenshot) {
                            photoDao.updateSourceType(photo.mediaId, photo.sourceType, photo.isScreenshot)
                            localChanged = true
                        }
                        if (photo.sourceApp != prev.sourceApp) {
                            photoDao.updateSourceApp(photo.mediaId, photo.sourceApp)
                            localChanged = true
                        }
                        if (photo.width > 0 && photo.height > 0 &&
                            (photo.width != prev.width || photo.height != prev.height)
                        ) {
                            photoDao.updateDimensions(photo.mediaId, photo.width, photo.height)
                            localChanged = true
                        }
                        if (photo.fileSizeBytes != prev.fileSizeBytes) {
                            photoDao.updateFileSize(photo.mediaId, photo.fileSizeBytes)
                            localChanged = true
                        }
                    }
                }

                if (toInsert.isNotEmpty()) {
                    toInsert.chunked(300).forEach { batch ->
                        photoDao.insertIgnore(batch)
                    }
                    localChanged = true
                }
                if (toReplace.isNotEmpty()) {
                    toReplace.chunked(300).forEach { batch ->
                        photoDao.upsertReplace(batch)
                    }
                    localChanged = true
                }
                if (toRevealIds.isNotEmpty()) {
                    toRevealIds.chunked(300).forEach { batch ->
                        photoDao.setVisibilityByIds(batch, true)
                    }
                    changed.addAll(toRevealIds)
                    localChanged = true
                }

                if (missingIds.isNotEmpty()) {
                    if (currentAccess == MediaAccessLevel.FULL) {
                        missingIds.chunked(300).forEach { batch ->
                            photoDao.deleteByIds(batch)
                        }
                    } else {
                        // PARTIAL：只隱藏不可見項目，完整保留使用者收藏、手動分類與既有索引
                        missingIds.chunked(300).forEach { batch ->
                            photoDao.setVisibilityByIds(batch, false)
                        }
                    }
                    changed.addAll(missingIds)
                    localChanged = true
                }

                photoDao.saveSyncMetadata(
                    SyncMetadataEntity(
                        id = 1,
                        lastConfirmedAccessLevel = currentAccess.name,
                        nextInstanceId = nextInstanceId
                    )
                )
                // 提交前最終確認：若交易期間有新請求抵達則回滾整筆交易
                ensureStillCurrent()
                syncHasChanges = localChanged
            }

            try {
                if (database != null) {
                    database.withTransaction { applyChanges() }
                } else {
                    applyChanges()
                }
                affectedIds = changed
                MediaSyncResult.Success(
                    visibleCount = scanned.size,
                    accessLevel = currentAccess,
                    hasChanges = syncHasChanges
                )
            } catch (_: SyncSupersededException) {
                // QA-34：交易回滾保留收藏後，若仍是最新世代且發生真實失權／授權降級，立即隔離可見列
                val latestGen = syncGeneration.get()
                val latestAccess = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
                if (latestGen == myGen) {
                    val nextId = resolveNextInstanceIdLocked()
                    when {
                        latestAccess == MediaAccessLevel.NONE -> {
                            affectedIds = photoDao.getMediaSyncRows().filter { it.isVisible }.map { it.mediaId }.toSet()
                            photoDao.hideAllPhotos()
                            photoDao.saveSyncMetadata(
                                SyncMetadataEntity(
                                    id = 1,
                                    lastConfirmedAccessLevel = MediaAccessLevel.NONE.name,
                                    nextInstanceId = nextId
                                )
                            )
                            MediaSyncResult.PermissionDenied
                        }
                        latestAccess != currentAccess -> {
                            affectedIds = photoDao.getMediaSyncRows().filter { it.isVisible }.map { it.mediaId }.toSet()
                            photoDao.hideAllPhotos()
                            photoDao.saveSyncMetadata(
                                SyncMetadataEntity(
                                    id = 1,
                                    lastConfirmedAccessLevel = "",
                                    nextInstanceId = nextId
                                )
                            )
                            MediaSyncResult.Superseded
                        }
                        else -> MediaSyncResult.Superseded
                    }
                } else {
                    MediaSyncResult.Superseded
                }
            }
        }

        if (affectedIds.isNotEmpty()) {
            onVisibilityChanged?.invoke(affectedIds)
        }
        result
    }

    private suspend fun resolveNextInstanceIdLocked(): Long {
        val metaNext = photoDao.getSyncMetadata()?.nextInstanceId ?: 1L
        val maxRow = (photoDao.getMaxMediaInstanceId() ?: 0L) + 1L
        return maxOf(metaNext, maxRow)
    }

    private suspend fun handleCancellationIsolation(myGen: Long) = withContext(NonCancellable) {
        var affected: Set<Long> = emptySet()
        var shouldNotify = false
        commitMutex.withLock {
            if (syncGeneration.get() == myGen) {
                val latestAccess = runCatching { accessLevelProvider() }.getOrDefault(MediaAccessLevel.NONE)
                if (latestAccess != MediaAccessLevel.FULL) {
                    affected = photoDao.getMediaSyncRows().filter { it.isVisible }.map { it.mediaId }.toSet()
                    val nextId = resolveNextInstanceIdLocked()
                    photoDao.hideAllPhotos()
                    photoDao.saveSyncMetadata(
                        SyncMetadataEntity(
                            id = 1,
                            lastConfirmedAccessLevel = if (latestAccess == MediaAccessLevel.NONE) {
                                MediaAccessLevel.NONE.name
                            } else {
                                ""
                            },
                            nextInstanceId = nextId
                        )
                    )
                    shouldNotify = true
                }
            }
        }
        if (shouldNotify) {
            onVisibilityChanged?.invoke(affected)
        }
    }

    private suspend fun commitHideAllIfLatest(
        myGen: Long,
        returnResult: MediaSyncResult
    ): MediaSyncResult {
        var hiddenIds: Set<Long> = emptySet()
        val applied = commitMutex.withLock {
            if (syncGeneration.get() != myGen) return@withLock false
            hiddenIds = photoDao.getMediaSyncRows().filter { it.isVisible }.map { it.mediaId }.toSet()
            val nextId = resolveNextInstanceIdLocked()
            photoDao.hideAllPhotos()
            val savedLevel = if (returnResult == MediaSyncResult.PermissionDenied) {
                MediaAccessLevel.NONE.name
            } else {
                ""
            }
            photoDao.saveSyncMetadata(
                SyncMetadataEntity(
                    id = 1,
                    lastConfirmedAccessLevel = savedLevel,
                    nextInstanceId = nextId
                )
            )
            true
        }
        if (!applied) return MediaSyncResult.Superseded
        if (hiddenIds.isNotEmpty()) {
            onVisibilityChanged?.invoke(hiddenIds)
        }
        return returnResult
    }

    /**
     * 同一修改秒內換成大小與尺寸都相同的圖片時，只剩拍攝時間能看出差異。
     * 只差毫秒可能是系統重新掃描後精度不同，差距較大可能是時區重新推算，都不足以證明內容已換，
     * 不可因此讓整個圖庫重新索引。
     */
    private fun isTakenSecondReplaced(previousMillis: Long, incomingMillis: Long): Boolean =
        previousMillis > 0L && incomingMillis > 0L &&
            previousMillis / 1000L != incomingMillis / 1000L &&
            abs(incomingMillis - previousMillis) <= 60_000L

    private fun isMediaIdReused(
        prev: com.picnick.app.data.local.MediaSyncRow,
        incoming: PhotoEntity
    ): Boolean {
        val takenDiffMs = abs(incoming.dateTakenMillis - prev.dateTakenMillis)
        if (takenDiffMs <= 60_000L) {
            return false
        }
        val nameChanged = incoming.displayName != prev.displayName
        val bucketChanged = incoming.bucketName != prev.bucketName
        val sourceChanged = incoming.sourceType != prev.sourceType || incoming.isScreenshot != prev.isScreenshot
        val dimsChanged = prev.width > 0 && incoming.width > 0 &&
            (incoming.width != prev.width || incoming.height != prev.height)
        val sizeChanged = prev.fileSizeBytes > 0L && incoming.fileSizeBytes > 0L &&
            incoming.fileSizeBytes != prev.fileSizeBytes
        return dimsChanged || sizeChanged || bucketChanged || sourceChanged || nameChanged
    }

    /** 以節省記憶體的方式解碼適合 OCR 與模型推論的縮圖並修正 EXIF 旋轉 */
    fun decodeSampledBitmap(uriString: String, maxDimension: Int = 1024): Bitmap? {
        val uri = Uri.parse(uriString)
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / sampleSize > maxDimension || bounds.outHeight / sampleSize > maxDimension) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = openStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val rotation = readOrientationDegrees(uri)
            if (rotation == 0f) {
                raw
            } else {
                val matrix = Matrix().apply { postRotate(rotation) }
                Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                    if (it !== raw) raw.recycle()
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun readExifLocation(uriString: String): ExifLocation? {
        val rawUri = Uri.parse(uriString)
        val uri = runCatching { MediaStore.setRequireOriginal(rawUri) }.getOrDefault(rawUri)
        return try {
            openStream(uri)?.use { stream ->
                val exif = ExifInterface(stream)
                val latLong = exif.latLong ?: return null
                ExifLocation(latLong[0], latLong[1])
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readOrientationDegrees(uri: Uri): Float {
        return try {
            openStream(uri)?.use { stream ->
                when (ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (_: Throwable) {
            0f
        }
    }

    private fun openStream(uri: Uri): InputStream? =
        context.contentResolver.openInputStream(uri)

    companion object {
        private val DOWNLOAD_SUBSTRING_HINTS = listOf(
            "download",
            "下載",
            "chrome",
            "telegram",
            "whatsapp",
            "messenger",
            "facebook",
            "instagram",
            "wechat",
            "twitter",
            "pixiv",
            "reddit",
            "threads",
            "restored",
            "android/media"
        )

        private val DOWNLOAD_TOKEN_HINTS = setOf(
            "line",
            "browser",
            "saved"
        )

        private val SEGMENT_SPLIT_REGEX = Regex("[/\\\\\\s_\\-.]+")

        fun resolveMediaAccessLevel(context: Context): MediaAccessLevel {
            return when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                    when {
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED -> MediaAccessLevel.FULL
                        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED -> MediaAccessLevel.PARTIAL
                        else -> MediaAccessLevel.NONE
                    }
                }
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED) {
                        MediaAccessLevel.FULL
                    } else {
                        MediaAccessLevel.NONE
                    }
                }
                else -> {
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                        MediaAccessLevel.FULL
                    } else {
                        MediaAccessLevel.NONE
                    }
                }
            }
        }

        fun applyOrientation(width: Int, height: Int, orientationDegrees: Int): Pair<Int, Int> {
            val normalized = ((orientationDegrees % 360) + 360) % 360
            return if ((normalized == 90 || normalized == 270) && width > 0 && height > 0) {
                height to width
            } else {
                width to height
            }
        }

        fun classifySourceType(
            relativePath: String,
            bucketName: String,
            displayName: String
        ): PhotoSourceType {
            val normPath = relativePath.replace('\\', '/').trim()
            val lowerPath = normPath.lowercase()
            val lowerBucket = bucketName.trim().lowercase()
            val lowerName = displayName.trim().lowercase()

            val isScreenshot = lowerBucket.contains("screenshot") ||
                lowerBucket.contains("screen_shot") ||
                lowerBucket.contains("截圖") ||
                lowerBucket.contains("螢幕擷取") ||
                lowerPath.contains("screenshot") ||
                lowerPath.contains("screen_shot") ||
                lowerPath.contains("截圖") ||
                lowerPath.contains("螢幕擷取") ||
                lowerPath.contains("screenrecorder") ||
                lowerName.startsWith("screenshot") ||
                lowerName.startsWith("screen_shot") ||
                lowerName.startsWith("截圖") ||
                lowerName.contains("截圖")
            if (isScreenshot) return PhotoSourceType.SCREENSHOT

            val matchesDownloadSubstring = DOWNLOAD_SUBSTRING_HINTS.any { hint ->
                lowerPath.contains(hint) || lowerBucket.contains(hint)
            }
            if (matchesDownloadSubstring) return PhotoSourceType.DOWNLOADED

            val tokens = (lowerPath.split(SEGMENT_SPLIT_REGEX) + lowerBucket.split(SEGMENT_SPLIT_REGEX))
                .filter { it.isNotEmpty() }
            if (tokens.any { it in DOWNLOAD_TOKEN_HINTS }) {
                return PhotoSourceType.DOWNLOADED
            }

            if (lowerPath.isNotEmpty()) {
                val isDcim = lowerPath == "dcim" || lowerPath.startsWith("dcim/")
                if (!isDcim) {
                    return PhotoSourceType.DOWNLOADED
                }
                if (lowerPath.startsWith("dcim/camera") ||
                    lowerPath.startsWith("dcim/opencamera") ||
                    lowerPath.startsWith("dcim/100")
                ) {
                    return PhotoSourceType.CAMERA
                }
                // DCIM 下其他非社群/非還原目錄（如廠牌相機子資料夾）歸為相機實拍
                return PhotoSourceType.CAMERA
            }

            if (lowerBucket == "camera" || lowerBucket == "相機" || lowerBucket == "opencamera") {
                return PhotoSourceType.CAMERA
            }
            return PhotoSourceType.CAMERA
        }
    }
}
