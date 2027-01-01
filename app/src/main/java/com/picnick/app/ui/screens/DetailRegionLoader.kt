package com.picnick.app.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.exifinterface.media.ExifInterface
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.Parameters
import coil.request.SuccessResult
import coil.size.Precision
import coil.size.Scale
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.ui.MediaStoreThumbFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/** 照片身分：分區解碼的每一步都必須與資料庫目前的實例與內容版本相符 */
internal data class DetailPhotoIdentity(
    val mediaId: Long,
    val mediaInstanceId: Long,
    val contentVersion: Long,
    val contentUri: String
)

/**
 * EXIF 方向換算（先水平翻轉、再順時針旋轉，與 Coil 底圖的處理順序一致）。
 * raw 為檔案內像素座標，oriented 為使用者看到的座標。
 */
internal data class OrientationMap(
    val rawWidth: Int,
    val rawHeight: Int,
    val flipped: Boolean = false,
    val rotationDegrees: Int = 0
) {
    private val swapsAxes: Boolean get() = rotationDegrees == 90 || rotationDegrees == 270
    val orientedWidth: Int get() = if (swapsAxes) rawHeight else rawWidth
    val orientedHeight: Int get() = if (swapsAxes) rawWidth else rawHeight

    fun toOriented(x: Float, y: Float): Offset {
        val fx = if (flipped) rawWidth - x else x
        return when (rotationDegrees) {
            90 -> Offset(rawHeight - y, fx)
            180 -> Offset(rawWidth - fx, rawHeight - y)
            270 -> Offset(y, rawWidth - fx)
            else -> Offset(fx, y)
        }
    }

    private fun toRaw(x: Int, y: Int): IntArray {
        val (fx, ry) = when (rotationDegrees) {
            90 -> y to rawHeight - x
            180 -> rawWidth - x to rawHeight - y
            270 -> rawWidth - y to x
            else -> x to y
        }
        return intArrayOf(if (flipped) rawWidth - fx else fx, ry)
    }

    fun toRaw(rect: PixelRect): PixelRect {
        val a = toRaw(rect.left, rect.top)
        val b = toRaw(rect.right, rect.bottom)
        return PixelRect(minOf(a[0], b[0]), minOf(a[1], b[1]), maxOf(a[0], b[0]), maxOf(a[1], b[1]))
    }
}

internal data class PixelRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun contains(o: PixelRect): Boolean =
        left <= o.left && top <= o.top && right >= o.right && bottom >= o.bottom
}

/** [visible] 為目前可視範圍，[region] 為含邊界的解碼範圍，皆為 oriented 原檔像素座標 */
internal data class RegionPlan(val visible: PixelRect, val region: PixelRect, val sampleSize: Int)

internal object DetailRegionMath {
    const val MIN_MAX_ZOOM = 5f
    const val HARD_MAX_ZOOM = 24f

    /** 單一分區 32 MB（ARGB_8888） */
    const val MAX_REGION_PIXELS = 8L * 1024L * 1024L

    /** 不支援分區解碼時的整張上限 48 MB，可完整容納 4096×3072 */
    const val MAX_FALLBACK_PIXELS = 4096L * 3072L

    private const val ENHANCE_SCALE_THRESHOLD = 1.05f
    private const val REGION_MARGIN = 0.15f

    /** ContentScale.Fit 下 1x 時每個原檔像素對應的螢幕像素 */
    fun fitScale(viewport: IntSize, imageWidth: Int, imageHeight: Int): Float {
        if (viewport.width <= 0 || viewport.height <= 0 || imageWidth <= 0 || imageHeight <= 0) return 0f
        return minOf(viewport.width.toFloat() / imageWidth, viewport.height.toFloat() / imageHeight)
    }

    /** 放大上限為 5x 與原檔 1:1 倍率取大者 */
    fun maxZoom(viewport: IntSize, imageWidth: Int, imageHeight: Int): Float {
        val fit = fitScale(viewport, imageWidth, imageHeight)
        if (fit <= 0f) return MIN_MAX_ZOOM
        return (1f / fit).coerceIn(MIN_MAX_ZOOM, HARD_MAX_ZOOM)
    }

    /** 底圖已是 Fit 尺寸；只有放大且原檔仍有更多細節時才需要補足 */
    fun needsDetail(viewport: IntSize, imageWidth: Int, imageHeight: Int, scale: Float): Boolean {
        val fit = fitScale(viewport, imageWidth, imageHeight)
        return fit > 0f && fit < 0.95f && scale > ENHANCE_SCALE_THRESHOLD
    }

    /** 依縮放與平移（以視窗中心為原點的 graphicsLayer 變換）推算原檔可視範圍與取樣倍率 */
    fun plan(
        viewport: IntSize,
        imageWidth: Int,
        imageHeight: Int,
        scale: Float,
        offset: Offset,
        maxPixels: Long = MAX_REGION_PIXELS
    ): RegionPlan? {
        if (!needsDetail(viewport, imageWidth, imageHeight, scale)) return null
        val fit = fitScale(viewport, imageWidth, imageHeight)
        val screenPerPixel = fit * scale
        val centerX = imageWidth / 2f - offset.x / screenPerPixel
        val centerY = imageHeight / 2f - offset.y / screenPerPixel
        val halfW = viewport.width / 2f / screenPerPixel
        val halfH = viewport.height / 2f / screenPerPixel

        fun rect(expand: Float): PixelRect = PixelRect(
            left = floor(centerX - halfW * expand).toInt().coerceIn(0, imageWidth),
            top = floor(centerY - halfH * expand).toInt().coerceIn(0, imageHeight),
            right = ceil(centerX + halfW * expand).toInt().coerceIn(0, imageWidth),
            bottom = ceil(centerY + halfH * expand).toInt().coerceIn(0, imageHeight)
        )

        val visible = rect(1f)
        if (visible.width <= 0 || visible.height <= 0) return null

        // 取不低於螢幕密度的最大二次方取樣；超過上限時先捨棄邊界，再降低取樣
        var sample = 1
        while (sample * 2 * screenPerPixel <= 1f) sample *= 2
        fun pixels(r: PixelRect, s: Int): Long =
            ceil(r.width / s.toDouble()).toLong() * ceil(r.height / s.toDouble()).toLong()

        var region = rect(1f + REGION_MARGIN * 2f)
        if (pixels(region, sample) > maxPixels) region = visible
        while (pixels(region, sample) > maxPixels) sample *= 2
        return RegionPlan(visible = visible, region = region, sampleSize = sample)
    }

    fun fallbackSize(imageWidth: Int, imageHeight: Int): IntSize {
        if (imageWidth <= 0 || imageHeight <= 0) {
            val side = sqrt(MAX_FALLBACK_PIXELS.toDouble()).toInt()
            return IntSize(side, side)
        }
        val ratio = sqrt(MAX_FALLBACK_PIXELS.toDouble() / (imageWidth.toDouble() * imageHeight)).coerceAtMost(1.0)
        return IntSize(
            (imageWidth * ratio).toInt().coerceAtLeast(1),
            (imageHeight * ratio).toInt().coerceAtLeast(1)
        )
    }
}

/** 已通過驗證、可疊在底圖上的高解析影像；[region] 為 oriented 座標，[isWhole] 代表整張解碼、任何位置都不必重做 */
internal class DetailPatch(
    val bitmap: Bitmap,
    val region: PixelRect,
    val sampleSize: Int,
    private val orientation: OrientationMap,
    val isWhole: Boolean = false
) {
    fun covers(plan: RegionPlan): Boolean =
        sampleSize <= plan.sampleSize && region.contains(plan.visible)

    /** 由點陣圖像素換算至 Fit 版面座標，方向只在繪製時套用，不另外配置旋轉後的點陣圖 */
    fun matrixFor(viewport: IntSize): Matrix {
        val raw = orientation.toRaw(region)
        val iw = orientation.orientedWidth
        val ih = orientation.orientedHeight
        val fit = DetailRegionMath.fitScale(viewport, iw, ih)
        val left = (viewport.width - iw * fit) / 2f
        val top = (viewport.height - ih * fit) / 2f
        fun map(x: Int, y: Int): Offset {
            val o = orientation.toOriented(x.toFloat(), y.toFloat())
            return Offset(left + o.x * fit, top + o.y * fit)
        }
        val p0 = map(raw.left, raw.top)
        val px = map(raw.right, raw.top)
        val py = map(raw.left, raw.bottom)
        val w = bitmap.width.toFloat()
        val h = bitmap.height.toFloat()
        return Matrix().apply {
            setValues(
                floatArrayOf(
                    (px.x - p0.x) / w, (py.x - p0.x) / h, p0.x,
                    (px.y - p0.y) / w, (py.y - p0.y) / h, p0.y,
                    0f, 0f, 1f
                )
            )
        }
    }
}

/** 分區解碼來源；測試可替換以控制時序 */
internal interface RegionSource {
    val orientation: OrientationMap
    fun decode(rawRect: PixelRect, sampleSize: Int): Bitmap?
    fun close()
}

internal sealed interface DetailResult {
    data class Ready(val patch: DetailPatch) : DetailResult

    /** 撤權、刪除或版本不符：呼叫端必須立即清掉既有高清區塊 */
    data object Rejected : DetailResult
    data object Failed : DetailResult

    /** 原檔本身沒有比底圖更多的細節 */
    data object NotNeeded : DetailResult
}

/**
 * QA-45：放大停穩後以原檔補足可視範圍細節。
 *
 * 不經 Coil 攔截器，因此自行在「開檔前、解碼前、交付前」核對可見性、實例與內容版本，
 * 任何一步不符都丟棄結果。結果只存在呼叫端記憶體，不寫入磁碟或共用快取。
 * 單一執行個體只供單一協程依序使用；用畢必須呼叫 [close]。
 */
internal class DetailRegionLoader(
    private val context: Context,
    private val identity: DetailPhotoIdentity,
    private val loadStamp: suspend (Long) -> PhotoVisibilityStamp?,
    private val openSource: (Context, Uri) -> RegionSource? = ::openPlatformRegionSource
) {
    private var source: RegionSource? = null
    private var opened = false

    private suspend fun isCurrent(): Boolean {
        val stamp = loadStamp(identity.mediaId) ?: return false
        return stamp.isVisible &&
            stamp.mediaInstanceId == identity.mediaInstanceId &&
            stamp.contentVersion == identity.contentVersion
    }

    suspend fun load(
        viewport: IntSize,
        scale: Float,
        offset: Offset,
        imageWidth: Int,
        imageHeight: Int,
        current: DetailPatch?
    ): DetailResult {
        if (!isCurrent()) return DetailResult.Rejected
        if (!opened) {
            withContext(Dispatchers.IO) {
                source = guarded { openSource(context, Uri.parse(identity.contentUri)) }
                opened = true
            }
        }
        val src = source
        val patch = if (src != null) {
            val o = src.orientation
            val plan = DetailRegionMath.plan(viewport, o.orientedWidth, o.orientedHeight, scale, offset)
                ?: return DetailResult.NotNeeded
            if (current != null && current.covers(plan)) return DetailResult.Ready(current)
            decodeRegion(src, plan) ?: run {
                // 此檔無法分區解碼：之後固定改用整張，避免每次停穩都重試失敗路徑
                close()
                decodeWhole(imageWidth, imageHeight, current)
            }
        } else {
            decodeWhole(imageWidth, imageHeight, current)
        }
        // 解碼期間可能已撤權或換圖，交付前必須重驗
        var accepted = false
        try {
            accepted = isCurrent()
        } finally {
            // 重驗不符，或重驗途中因平移／切張而取消：未交付的原檔像素立即釋放，不等垃圾回收。
            // 整張解碼的點陣圖來自 Coil 或仍在畫面上，不由此處回收
            if (!accepted && patch != null && !patch.isWhole) patch.bitmap.recycle()
        }
        if (!accepted) return DetailResult.Rejected
        return if (patch != null) DetailResult.Ready(patch) else DetailResult.Failed
    }

    private suspend fun decodeRegion(src: RegionSource, plan: RegionPlan): DetailPatch? {
        var bitmap: Bitmap? = null
        try {
            withContext(Dispatchers.IO) {
                bitmap = guarded { src.decode(src.orientation.toRaw(plan.region), plan.sampleSize) }
                ensureActive()
            }
        } catch (e: CancellationException) {
            // 在外層回收，連同解碼已完成、但切回呼叫端前才取消的情況
            bitmap?.recycle()
            throw e
        }
        return bitmap?.let { DetailPatch(it, plan.region, plan.sampleSize, src.orientation) }
    }

    /** HEIF 等格式改走 Coil 有上限整張解碼：方向與底圖一致，且仍受 VisibilityGuardInterceptor 把關 */
    private suspend fun decodeWhole(imageWidth: Int, imageHeight: Int, current: DetailPatch?): DetailPatch? {
        // 只由呼叫端持有（最大 48 MB）；因記憶體壓力清掉後，此處不得留有參照，否則並未真正釋放
        if (current != null && current.isWhole) return current
        val size = DetailRegionMath.fallbackSize(imageWidth, imageHeight)
        val request = ImageRequest.Builder(context)
            .data(identity.contentUri)
            .size(size.width, size.height)
            .scale(Scale.FIT)
            .precision(Precision.INEXACT)
            .allowRgb565(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .parameters(
                Parameters.Builder()
                    .set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, identity.mediaInstanceId)
                    .set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, identity.contentVersion)
                    .build()
            )
            .build()
        val result = context.imageLoader.execute(request) as? SuccessResult ?: return null
        val bitmap = (result.drawable as? BitmapDrawable)?.bitmap ?: return null
        return DetailPatch(
            bitmap = bitmap,
            region = PixelRect(0, 0, bitmap.width, bitmap.height),
            sampleSize = 1,
            orientation = OrientationMap(bitmap.width, bitmap.height),
            isWhole = true
        )
    }

    fun close() {
        source?.close()
        source = null
    }

    private inline fun <T> guarded(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }
}

/** 僅處理方向語意明確的 JPEG／PNG／WebP；其餘格式回傳 null 由整張解碼接手 */
internal fun openPlatformRegionSource(context: Context, uri: Uri): RegionSource? {
    val resolver = context.contentResolver
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    val mime = bounds.outMimeType
    if (mime != "image/jpeg" && mime != "image/png" && mime != "image/webp") return null

    var flipped = false
    var degrees = 0
    if (mime != "image/png") { // Coil 底圖不套用 PNG 的 EXIF 方向，兩者須一致
        resolver.openInputStream(uri)?.use {
            val exif = ExifInterface(it)
            flipped = exif.isFlipped
            degrees = exif.rotationDegrees
        }
    }

    // 以檔案描述子開啟可避免把整個原檔讀進記憶體
    val pfd = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
    val decoder = pfd?.let { runCatching { newRegionDecoder(it) }.getOrNull() }
    if (decoder == null) {
        runCatching { pfd?.close() }
        val streamed = resolver.openInputStream(uri)?.use { newRegionDecoder(it) } ?: return null
        return PlatformRegionSource(streamed, null, flipped, degrees)
    }
    return PlatformRegionSource(decoder, pfd, flipped, degrees)
}

@Suppress("DEPRECATION")
private fun newRegionDecoder(pfd: ParcelFileDescriptor): BitmapRegionDecoder? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        BitmapRegionDecoder.newInstance(pfd)
    } else {
        BitmapRegionDecoder.newInstance(pfd.fileDescriptor, false)
    }

@Suppress("DEPRECATION")
private fun newRegionDecoder(stream: java.io.InputStream): BitmapRegionDecoder? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        BitmapRegionDecoder.newInstance(stream)
    } else {
        BitmapRegionDecoder.newInstance(stream, false)
    }

private class PlatformRegionSource(
    private val decoder: BitmapRegionDecoder,
    private val pfd: ParcelFileDescriptor?,
    flipped: Boolean,
    degrees: Int
) : RegionSource {
    override val orientation = OrientationMap(decoder.width, decoder.height, flipped, degrees)

    override fun decode(rawRect: PixelRect, sampleSize: Int): Bitmap? = decoder.decodeRegion(
        Rect(rawRect.left, rawRect.top, rawRect.right, rawRect.bottom),
        BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
    )

    override fun close() {
        decoder.recycle()
        runCatching { pfd?.close() }
    }
}
