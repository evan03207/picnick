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
import coil.memory.MemoryCache
import coil.request.ErrorResult
import coil.request.ImageResult
import coil.request.Options
import coil.request.SuccessResult
import coil.size.Dimension
import com.picnick.app.data.local.PhotoVisibilityStamp
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * 輕量有界縮圖磁碟快取 Fetcher（上限 48 MB，專供時間軸／搜尋 256px 格狀縮圖）：
 * - 命中磁碟快取時直接以 `RGB_565` 解碼 12~15KB JPEG，耗時 < 1 ms。
 * - 未命中時呼叫 Android 10+ 原生 `ContentResolver.loadThumbnail()`，避免解碼 1200 萬畫素原圖。
 * - 大於 320px 的單欄細節圖或全螢幕檢視圖自動交還給 Coil 預設 Fetcher，不占用縮圖快取空間。
 * - QA-35：磁碟檔名與記憶體鍵納入 `(mediaInstanceId, contentVersion)` 並在解碼／寫檔前雙重驗票。
 */
class MediaStoreThumbFetcher(
    private val context: Context,
    private val uri: Uri,
    private val mediaId: Long,
    private val targetPx: Int,
    private val cacheDir: File,
    private val isMediaVisible: suspend (Long) -> Boolean = { true }
) : Fetcher {
    private var expectedMediaInstanceId: Long? = null
    private var expectedContentVersion: Long? = null
    private var getMediaStamp: (suspend (Long) -> PhotoVisibilityStamp?)? = null

    constructor(
        context: Context,
        uri: Uri,
        mediaId: Long,
        targetPx: Int,
        cacheDir: File,
        isMediaVisible: suspend (Long) -> Boolean,
        expectedMediaInstanceId: Long?,
        expectedContentVersion: Long?,
        getMediaStamp: (suspend (Long) -> PhotoVisibilityStamp?)?
    ) : this(context, uri, mediaId, targetPx, cacheDir, isMediaVisible) {
        this.expectedMediaInstanceId = expectedMediaInstanceId
        this.expectedContentVersion = expectedContentVersion
        this.getMediaStamp = getMediaStamp
    }

    private suspend fun resolveValidStamp(): PhotoVisibilityStamp? {
        val stampLoader = getMediaStamp
        val expInst = expectedMediaInstanceId
        val expVer = expectedContentVersion
        if (stampLoader != null) {
            val stamp = stampLoader.invoke(mediaId) ?: return null
            if (!stamp.isVisible) return null
            if (expInst != null && stamp.mediaInstanceId != expInst) return null
            if (expVer != null && stamp.contentVersion != expVer) return null
            return stamp
        }
        if (!isMediaVisible(mediaId)) return null
        return PhotoVisibilityStamp(
            mediaId = mediaId,
            isVisible = true,
            mediaInstanceId = expInst ?: 1L,
            contentVersion = expVer ?: 1L
        )
    }

    override suspend fun fetch(): FetchResult? {
        // 0. 權限／可見性與實例版本守門：撤權、同秒改版或同 ID 換圖不可讀取舊快取
        val initialStamp = resolveValidStamp()
        if (initialStamp == null) {
            deleteMediaCacheFiles(cacheDir, mediaId)
            return null
        }

        val cacheFile = File(
            cacheDir,
            diskFileName(
                mediaId = mediaId,
                instanceId = initialStamp.mediaInstanceId,
                contentVersion = initialStamp.contentVersion,
                targetPx = targetPx
            )
        )

        // 1. 磁碟命中：直接以 RGB_565 解碼小 JPEG，解碼後再次驗證版本
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            val decodeOpts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val cached = BitmapFactory.decodeFile(cacheFile.absolutePath, decodeOpts)
            if (cached != null) {
                val postDiskStamp = resolveValidStamp()
                if (postDiskStamp != null && postDiskStamp == initialStamp) {
                    return DrawableResult(
                        drawable = BitmapDrawable(context.resources, cached),
                        isSampled = true,
                        dataSource = DataSource.DISK
                    )
                }
                runCatching { cached.recycle() }
                deleteMediaCacheFiles(cacheDir, mediaId)
                return null
            } else {
                runCatching { cacheFile.delete() }
            }
        }

        // 2. 磁碟未命中：透過系統原生縮圖 API 讀取（比解碼原圖快數倍且省記憶體）
        val thumb = runCatching {
            context.contentResolver.loadThumbnail(uri, Size(targetPx, targetPx), null)
        }.getOrNull() ?: return null

        // 2b. QA-29 / QA-35：loadThumbnail 返回後再次確認可見性與實例版本，防止在途縮圖重建撤權或舊版檔案
        val postStamp = resolveValidStamp()
        if (postStamp == null || postStamp != initialStamp) {
            runCatching { thumb.recycle() }
            deleteMediaCacheFiles(cacheDir, mediaId)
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
        private var getMediaStamp: (suspend (Long) -> PhotoVisibilityStamp?)? = null

        constructor(
            context: Context,
            isMediaVisible: suspend (Long) -> Boolean,
            getMediaStamp: (suspend (Long) -> PhotoVisibilityStamp?)?
        ) : this(context, isMediaVisible) {
            this.getMediaStamp = getMediaStamp
        }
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

            val expectedInstanceId = options.parameters.value<Long>(PARAM_INSTANCE_ID)
            val expectedContentVersion = options.parameters.value<Long>(PARAM_CONTENT_VERSION)

            return MediaStoreThumbFetcher(
                context = appContext,
                uri = data,
                mediaId = mediaId,
                targetPx = maxDim,
                cacheDir = cacheDir,
                isMediaVisible = isMediaVisible,
                expectedMediaInstanceId = expectedInstanceId,
                expectedContentVersion = expectedContentVersion,
                getMediaStamp = getMediaStamp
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

        const val PARAM_INSTANCE_ID = "picnick_instance_id"
        const val PARAM_CONTENT_VERSION = "picnick_content_version"
        const val PARAM_MEMORY_ONLY = "picnick_memory_only"
        private val KEY_STAMP_REGEX = Regex("_i(\\d+)_v(\\d+)")

        private val writeCounter = AtomicInteger(0)
        private val trimLock = Any()

        fun diskFileName(mediaId: Long, instanceId: Long, contentVersion: Long, targetPx: Int): String =
            "t_${mediaId}_i${instanceId}_v${contentVersion}_${targetPx}.jpg"

        fun memoryKey(targetPx: Int, mediaId: Long, instanceId: Long, contentVersion: Long): String =
            "thumb_${targetPx}_${mediaId}_i${instanceId}_v${contentVersion}"

        fun detailMemoryKey(mediaId: Long, instanceId: Long, contentVersion: Long): String =
            "detail_${mediaId}_i${instanceId}_v${contentVersion}"

        fun parseStampFromMemoryKey(key: String): Pair<Long, Long>? {
            val match = KEY_STAMP_REGEX.find(key) ?: return null
            val inst = match.groupValues[1].toLongOrNull() ?: return null
            val ver = match.groupValues[2].toLongOrNull() ?: return null
            return inst to ver
        }

        private fun deleteMediaCacheFiles(dir: File, mediaId: Long) {
            runCatching {
                if (!dir.exists()) return
                val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".jpg") } ?: return
                for (f in files) {
                    val parts = f.name.removePrefix("t_").removeSuffix(".jpg").split('_')
                    val id = parts.firstOrNull()?.toLongOrNull() ?: continue
                    if (id == mediaId) {
                        f.delete()
                    }
                }
            }
        }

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

class MemoryOnlyCacheMissException : Exception("Memory-only fast scroll cache miss")

/**
 * QA-29 / QA-35 / T1：Coil 記憶體快取前的權限／身分版本攔截器。
 * 即使舊縮圖或詳情圖仍在 `MemoryCache` 中，只要 DB 判定不可見或 `(mediaInstanceId, contentVersion)` 過期，
 * 立即驅逐並拒絕回傳 `SuccessResult`；並為未帶版本鍵的請求補上版本化 `memoryCacheKey`。
 * 當請求帶有 `PARAM_MEMORY_ONLY = true`（時間軸高速滑動／日期拖曳）時，驗權後僅允許命中記憶體快取，
 * 未命中立即回傳 `MemoryOnlyCacheMissException`，絕不回退磁碟、原圖解碼或 `loadThumbnail()`。
 */
class VisibilityGuardInterceptor(
    private val context: Context,
    private val isMediaVisible: suspend (Long) -> Boolean
) : Interceptor {
    private var getMediaStamp: (suspend (Long) -> PhotoVisibilityStamp?)? = null

    constructor(
        context: Context,
        isMediaVisible: suspend (Long) -> Boolean,
        getMediaStamp: (suspend (Long) -> PhotoVisibilityStamp?)?
    ) : this(context, isMediaVisible) {
        this.getMediaStamp = getMediaStamp
    }
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val mediaId = MediaStoreThumbFetcher.extractMediaIdFromData(request.data)
        if (mediaId != null) {
            val stampLoader = getMediaStamp
            val stamp = if (stampLoader != null) {
                stampLoader.invoke(mediaId)
            } else {
                if (isMediaVisible(mediaId)) {
                    PhotoVisibilityStamp(mediaId, true, 1L, 1L)
                } else {
                    null
                }
            }

            val paramInstanceId = request.parameters.value<Long>(MediaStoreThumbFetcher.PARAM_INSTANCE_ID)
            val paramVersion = request.parameters.value<Long>(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION)
            val existingKeyStr = request.memoryCacheKey?.key
            val keyStampMismatch = if (existingKeyStr != null && stamp != null) {
                val parsed = MediaStoreThumbFetcher.parseStampFromMemoryKey(existingKeyStr)
                parsed != null && (parsed.first != stamp.mediaInstanceId || parsed.second != stamp.contentVersion)
            } else {
                false
            }

            val invalid = stamp == null ||
                !stamp.isVisible ||
                (paramInstanceId != null && paramInstanceId != stamp.mediaInstanceId) ||
                (paramVersion != null && paramVersion != stamp.contentVersion) ||
                keyStampMismatch

            if (invalid) {
                evictMemoryCacheKeysForId(mediaId, request.memoryCacheKey)
                MediaStoreThumbFetcher.evictIds(context, setOf(mediaId))
                return ErrorResult(
                    drawable = null,
                    request = request,
                    throwable = SecurityException("Media $mediaId is not visible or version mismatch")
                )
            }

            val expectedTag = "_i${stamp.mediaInstanceId}_v${stamp.contentVersion}"
            val needsNormalizedKey = existingKeyStr == null || !existingKeyStr.contains(expectedTag)
            val needsParams = paramInstanceId == null || paramVersion == null
            val effectiveKeyStr = when {
                existingKeyStr == null -> "media_${mediaId}_${request.sizeResolver}$expectedTag"
                existingKeyStr.contains(expectedTag) -> existingKeyStr
                else -> "$existingKeyStr$expectedTag"
            }

            // T1：高速滑動／日期拖曳模式僅取已驗證版本的記憶體快取，未命中即回傳佔位，禁止磁碟／解碼回退
            if (request.parameters.value<Boolean>(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY) == true) {
                val memCache = runCatching { coil.Coil.imageLoader(context).memoryCache }.getOrNull()
                val hit = memCache?.get(MemoryCache.Key(effectiveKeyStr))
                return if (hit != null) {
                    SuccessResult(
                        drawable = BitmapDrawable(context.resources, hit.bitmap),
                        request = request,
                        dataSource = DataSource.MEMORY_CACHE
                    )
                } else {
                    ErrorResult(
                        drawable = null,
                        request = request,
                        throwable = MemoryOnlyCacheMissException()
                    )
                }
            }

            if (needsNormalizedKey || needsParams) {
                val newParams = request.parameters.newBuilder()
                    .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, stamp.mediaInstanceId)
                    .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, stamp.contentVersion)
                    .build()
                val updatedRequest = request.newBuilder()
                    .memoryCacheKey(effectiveKeyStr)
                    .parameters(newParams)
                    .build()
                return chain.proceed(updatedRequest)
            }
        }
        return chain.proceed(request)
    }

    private fun evictMemoryCacheKeysForId(mediaId: Long, explicitKey: MemoryCache.Key?) {
        val memCache = runCatching { coil.Coil.imageLoader(context).memoryCache }.getOrNull() ?: return
        explicitKey?.let { memCache.remove(it) }
        val idPattern = "_${mediaId}_"
        val idSuffix = "_$mediaId"
        memCache.keys.filter { key ->
            val k = key.key
            k.contains(idPattern) || k.endsWith(idSuffix)
        }.forEach { memCache.remove(it) }
    }
}
