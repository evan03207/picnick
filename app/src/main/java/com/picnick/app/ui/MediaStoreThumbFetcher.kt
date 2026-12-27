package com.picnick.app.ui

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.util.Size
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.Options
import coil.size.Dimension
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * 輕量有界縮圖磁碟快取 Fetcher（上限 48 MB，專供時間軸／搜尋 256px 格狀縮圖）：
 * - 命中磁碟快取時直接以 `RGB_565` 解碼 12~15KB JPEG，耗時 < 1 ms。
 * - 未命中時呼叫 Android 10+ 原生 `ContentResolver.loadThumbnail()`，避免解碼 1200 萬畫素原圖。
 * - 大於 320px 的單欄細節圖或全螢幕檢視圖自動交還給 Coil 預設 Fetcher，不占用縮圖快取空間。
 */
class MediaStoreThumbFetcher(
    private val context: Context,
    private val uri: Uri,
    private val mediaId: Long,
    private val targetPx: Int,
    private val cacheDir: File,
    private val isMediaVisible: suspend (Long) -> Boolean = { true }
) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val cacheFile = File(cacheDir, "t_${mediaId}_${targetPx}.jpg")

        // 0. 權限／可見性守門：撤權或已隱藏的照片不可讀取磁碟快取縮圖
        if (!isMediaVisible(mediaId)) {
            runCatching { cacheFile.delete() }
            return null
        }

        // 1. 磁碟命中：直接以 RGB_565 解碼小 JPEG
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val cached = BitmapFactory.decodeFile(cacheFile.absolutePath, decodeOpts)
            if (cached != null) {
                return DrawableResult(
                    drawable = BitmapDrawable(context.resources, cached),
                    isSampled = true,
                    dataSource = DataSource.DISK
                )
            } else {
                runCatching { cacheFile.delete() }
            }
        }

        // 2. 磁碟未命中：透過系統原生縮圖 API 讀取（比解碼原圖快數倍且省記憶體）
        val thumb = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
        }.getOrNull() ?: return null

        // 2b. QA-29：loadThumbnail 返回後再次確認可見性，防止在途縮圖重建撤權檔案
        if (!isMediaVisible(mediaId)) {
            runCatching { thumb.recycle() }
            runCatching { cacheFile.delete() }
            return null
        }

        // 3. 原子寫入壓縮 JPEG 並每 40 次寫入檢查一次 48 MB 容量上限
        writeThumbToDisk(thumb, cacheFile)
        if (writeCounter.incrementAndGet() % TRIM_INTERVAL == 0) {
            trimCacheIfNeeded(cacheDir)
        }

        return DrawableResult(
            drawable = BitmapDrawable(context.resources, thumb),
            isSampled = true,
            dataSource = DataSource.DISK
        )
    }

    private fun writeThumbToDisk(bitmap: Bitmap, target: File) {
        val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
        runCatching {
            if (!cacheDir.exists()) cacheDir.mkdirs()
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }.onFailure {
            runCatching { tmp.delete() }
        }
    }

    class Factory(
        context: Context,
        private val isMediaVisible: suspend (Long) -> Boolean = { true }
    ) : Fetcher.Factory<Uri> {
        private val appContext = context.applicationContext
        private val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }

        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.scheme != "content" || data.authority != "media") return null
            val mediaId = runCatching { ContentUris.parseId(data) }.getOrNull() ?: return null
            if (mediaId <= 0L) return null

            val widthPx = (options.size.width as? Dimension.Pixels)?.px ?: return null
            val heightPx = (options.size.height as? Dimension.Pixels)?.px ?: return null
            val maxDim = maxOf(widthPx, heightPx)
            if (maxDim !in MIN_THUMB_PX..MAX_THUMB_PX) return null

            return MediaStoreThumbFetcher(
                context = appContext,
                uri = data,
                mediaId = mediaId,
                targetPx = maxDim,
                cacheDir = cacheDir,
                isMediaVisible = isMediaVisible
            )
        }
    }

    companion object {
        private const val CACHE_DIR_NAME = "thumb_256_cache"
        private const val MIN_THUMB_PX = 64
        private const val MAX_THUMB_PX = 320
        private const val JPEG_QUALITY = 82
        private const val MAX_CACHE_BYTES = 48L * 1024L * 1024L
        private const val TRIM_TARGET_BYTES = 38L * 1024L * 1024L
        private const val TRIM_INTERVAL = 40

        private val writeCounter = AtomicInteger(0)
        private val trimLock = Any()

        /** 立即移除指定 mediaId（撤權或內容變更時）的磁碟縮圖快取 */
        fun evictIds(context: Context, mediaIds: Set<Long>) {
            if (mediaIds.isEmpty()) return
            runCatching {
                val dir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
                if (!dir.exists()) return
                val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
                for (f in files) {
                    val parts = f.name.removePrefix("t_").removeSuffix(".jpg").split('_')
                    val id = parts.firstOrNull()?.toLongOrNull() ?: continue
                    if (id in mediaIds) {
                        f.delete()
                    }
                }
            }
        }

        fun extractMediaIdFromData(data: Any?): Long? {
            val uri = when (data) {
                is Uri -> data
                is String -> runCatching { Uri.parse(data) }.getOrNull()
                else -> null
            } ?: return null
            if (uri.scheme != "content" || uri.authority != "media") return null
            return runCatching { ContentUris.parseId(uri) }.getOrNull()?.takeIf { it > 0L }
        }

        private fun trimCacheIfNeeded(dir: File) {
            synchronized(trimLock) {
                runCatching {
                    val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
                    var total = 0L
                    for (f in files) total += f.length()
                    if (total <= MAX_CACHE_BYTES) return

                    files.sortBy { it.lastModified() }
                    for (f in files) {
                        if (total <= TRIM_TARGET_BYTES) break
                        val len = f.length()
                        if (f.delete()) {
                            total -= len
                        }
                    }
                }
            }
        }
    }
}

/**
 * QA-29：Coil 記憶體快取前的權限／可見性攔截器。
 * 即使舊的 `thumb_256_<id>` 或詳情圖仍在 `MemoryCache` 中，只要 DB 判定不可見，立即驅逐並拒絕回傳 `SuccessResult`。
 */
class VisibilityGuardInterceptor(
    private val context: Context,
    private val isMediaVisible: suspend (Long) -> Boolean
) : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val mediaId = MediaStoreThumbFetcher.extractMediaIdFromData(request.data)
        if (mediaId != null && !isMediaVisible(mediaId)) {
            val memCache = coil.Coil.imageLoader(context).memoryCache
            if (memCache != null) {
                request.memoryCacheKey?.let { memCache.remove(it) }
                val suffix = "_$mediaId"
                memCache.keys.filter { it.key.endsWith(suffix) || it.key == "thumb_256_$mediaId" || it.key == "thumb_800_$mediaId" }
                    .forEach { memCache.remove(it) }
            }
            MediaStoreThumbFetcher.evictIds(context, setOf(mediaId))
            return ErrorResult(
                drawable = null,
                request = request,
                throwable = SecurityException("Media $mediaId is not visible")
            )
        }
        return chain.proceed(request)
    }
}
