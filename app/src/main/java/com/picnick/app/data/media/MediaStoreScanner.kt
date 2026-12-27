package com.picnick.app.data.media

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.room.withTransaction
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream

data class ExifLocation(val lat: Double, val lon: Double)

/**
 * 掃描 Android MediaStore 中的靜態照片與截圖（v1 排除 GIF 與影片），
 * 並同步新增與已刪除項目至 Room 資料庫。
 */
class MediaStoreScanner(
    private val context: Context,
    private val photoDao: PhotoDao,
    private val database: PicnickDatabase? = null
) {
    suspend fun syncMediaStore(): Int = withContext(Dispatchers.IO) {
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
            MediaStore.Images.Media.SIZE
        )

        val selection = "${MediaStore.Images.Media.MIME_TYPE} != ?"
        val selectionArgs = arrayOf("image/gif")
        val sortOrder = "${MediaStore.Images.Media.DATE_TAKEN} DESC"

        val scanned = mutableListOf<PhotoEntity>()
        val activeIds = HashSet<Long>()

        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
            val bucketCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            val takenCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
            val addedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
            val widthCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
            val heightCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
            val orientationCol = cursor.getColumnIndex(MediaStore.Images.Media.ORIENTATION)
            val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
            val sizeCol = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "IMG_$id"
                val bucket = cursor.getString(bucketCol) ?: "其他"
                val taken = cursor.getLong(takenCol)
                val added = cursor.getLong(addedCol)
                val modified = cursor.getLong(modifiedCol)
                val rawWidth = cursor.getInt(widthCol)
                val rawHeight = cursor.getInt(heightCol)
                val orientation = if (orientationCol >= 0) cursor.getInt(orientationCol) else 0
                val (width, height) = applyOrientation(rawWidth, rawHeight, orientation)
                val relativePath = cursor.getString(pathCol) ?: ""
                val fileSizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol).coerceAtLeast(0L) else 0L

                val timestamp = if (taken > 0L) taken else added * 1000L
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val sourceType = classifySourceType(
                    relativePath = relativePath,
                    bucketName = bucket,
                    displayName = name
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
                        fileSizeBytes = fileSizeBytes
                    )
                )
            }
        }

        val existingRows = photoDao.getMediaSyncRows()
        val existingMap = existingRows.associateBy { it.mediaId }
        val removedIds = existingMap.keys.filterNot { it in activeIds }

        val applyChanges: suspend () -> Unit = {
            if (scanned.isNotEmpty()) {
                scanned.chunked(300).forEach { batch ->
                    photoDao.insertIgnore(batch)
                }
                // 外部修圖或旋轉造成 dateModifiedSeconds 變新時，標記重跑 OCR 與向量；
                // 來源分類、方向寬高或檔案大小異動則就地同步，不重置 indexedAtMillis / embeddingVersion
                for (photo in scanned) {
                    val prev = existingMap[photo.mediaId] ?: continue
                    if (photo.dateModifiedSeconds > prev.dateModifiedSeconds) {
                        photoDao.resetForReindex(photo.mediaId, photo.dateModifiedSeconds)
                    }
                    if (photo.sourceType != prev.sourceType || photo.isScreenshot != prev.isScreenshot) {
                        photoDao.updateSourceType(photo.mediaId, photo.sourceType, photo.isScreenshot)
                    }
                    if (photo.width > 0 && photo.height > 0 &&
                        (photo.width != prev.width || photo.height != prev.height)
                    ) {
                        photoDao.updateDimensions(photo.mediaId, photo.width, photo.height)
                    }
                    if (photo.fileSizeBytes != prev.fileSizeBytes) {
                        photoDao.updateFileSize(photo.mediaId, photo.fileSizeBytes)
                    }
                }
            }

            // 清理已在系統相簿被刪除的記錄
            if (removedIds.isNotEmpty()) {
                removedIds.chunked(300).forEach { batch ->
                    photoDao.deleteByIds(batch)
                }
            }
        }

        if (database != null) {
            database.withTransaction { applyChanges() }
        } else {
            applyChanges()
        }

        scanned.size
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
