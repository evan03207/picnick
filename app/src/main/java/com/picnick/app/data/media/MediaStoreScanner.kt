package com.picnick.app.data.media

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.picnick.app.data.local.PhotoDao
import com.picnick.app.data.local.PhotoEntity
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
    private val photoDao: PhotoDao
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
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.RELATIVE_PATH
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
            val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "IMG_$id"
                val bucket = cursor.getString(bucketCol) ?: "其他"
                val taken = cursor.getLong(takenCol)
                val added = cursor.getLong(addedCol)
                val modified = cursor.getLong(modifiedCol)
                val width = cursor.getInt(widthCol)
                val height = cursor.getInt(heightCol)
                val relativePath = cursor.getString(pathCol) ?: ""

                val timestamp = if (taken > 0L) taken else added * 1000L
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                val isScreenshot = bucket.contains("screenshot", ignoreCase = true) ||
                    relativePath.contains("screenshot", ignoreCase = true) ||
                    name.startsWith("Screenshot", ignoreCase = true) ||
                    name.contains("截圖")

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
                        isScreenshot = isScreenshot
                    )
                )
            }
        }

        val existingRows = photoDao.getMediaModifiedRows()
        val existingModifiedMap = existingRows.associateBy({ it.mediaId }, { it.dateModifiedSeconds })

        if (scanned.isNotEmpty()) {
            scanned.chunked(300).forEach { batch ->
                photoDao.insertIgnore(batch)
            }
            // 外部修圖或旋轉造成 dateModifiedSeconds 變新時，標記重跑 OCR 與向量
            for (photo in scanned) {
                val prevMod = existingModifiedMap[photo.mediaId] ?: continue
                if (photo.dateModifiedSeconds > prevMod) {
                    photoDao.resetForReindex(photo.mediaId, photo.dateModifiedSeconds)
                }
            }
        }

        // 清理已在系統相簿被刪除的記錄
        val removedIds = existingModifiedMap.keys.filterNot { it in activeIds }
        if (removedIds.isNotEmpty()) {
            removedIds.chunked(300).forEach { batch ->
                photoDao.deleteByIds(batch)
            }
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
}
