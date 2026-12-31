package com.picnick.app.ui.screens

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import coil.ImageLoader
import coil.request.CachePolicy
import coil.request.ErrorResult
import coil.request.ImageRequest
import coil.request.Parameters
import coil.request.SuccessResult
import coil.size.Precision
import coil.size.Scale
import coil.transform.Transformation
import com.picnick.app.ui.MediaStoreThumbFetcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 停穩多久後才開始提升清晰度；連續滑動之間的停頓、剛進頁準備滑動時都不算停穩。
 * 原圖解碼無法中途打斷，太早開始會與下一次滑動爭用處理器。
 */
internal const val THUMB_UPGRADE_IDLE_MS = 600L

/** 低清圖放大超過此倍率才值得重新解碼 */
internal const val THUMB_MAX_UPSCALE = 1.05f

/**
 * 6..8 欄的小方框放寬：長截圖的 256px 縮圖裁切後約 115px，放到 8 欄的 130px 方框看不出差別，
 * 卻要為此解碼整屏原圖。6、7 欄差距較大時仍會提升。
 */
internal const val DENSE_THUMB_MAX_UPSCALE = 1.2f

/** 解碼尺寸的長邊上限 */
private const val MAX_DECODE_EDGE_PX = 2048

/** [MediaStoreThumbFetcher] 接手的最大尺寸；超過才會由原圖解碼，也才不寫入縮圖磁碟快取 */
private const val SMALL_THUMB_MAX_PX = 320

/** [source] 以 [contentScale] 顯示於 [box] 時的放大倍率；任一尺寸未知時為 0 */
internal fun thumbUpscale(source: Size, box: Size, contentScale: ContentScale): Float =
    if (!source.isSpecified || source.isEmpty() || box.isEmpty()) 0f
    else contentScale.computeScaleFactor(source, box).scaleX

/**
 * 一張已顯示的低清縮圖，停穩後視實際方框決定要不要換成清晰版本。
 * 只有確實不夠清晰的才留在 [queue]；已足夠、已完成或已試過的都不排隊。
 *
 * 低清圖由擁有者保留到 [onReady]，載入中、取消或失敗都不影響畫面；只有 [SecurityException]
 * （撤權或版本不符）會呼叫 [onDenied] 移除已顯示的內容。僅限主執行緒使用。
 *
 * [load] 依方框像素載入，失敗時拋出例外。
 */
internal class ThumbUpgrade(
    /** 供 [ThumbUpgradeQueue.run] 判斷是否在畫面內 */
    val key: Any?,
    private val queue: ThumbUpgradeQueue,
    private val contentScale: ContentScale,
    private val load: suspend (box: IntSize) -> Painter,
    private val onReady: (Painter) -> Unit,
    private val onDenied: () -> Unit,
    private val maxUpscale: Float = THUMB_MAX_UPSCALE
) {
    /** 實際繪製的方框像素，由繪製階段回報；從未畫出來的格子維持 0，不會提升 */
    var box: Size = Size.Zero
        set(value) {
            val longest = maxOf(value.width, value.height)
            val bounded = if (longest > MAX_DECODE_EDGE_PX) value * (MAX_DECODE_EDGE_PX / longest) else value
            if (bounded == field) return
            field = bounded
            refresh()
        }

    /** 目前顯示內容的像素；方格縮圖為裁切後的尺寸。尚未顯示、已撤權或已離屏時未指定 */
    private var shown = Size.Unspecified

    /** 已試過的方框：原圖不夠大或載入失敗時不反覆重試，方框變大（換成較少欄）才再試 */
    private var attempted = Size.Unspecified
    private var job: Job? = null

    private val needed: Boolean
        get() = upscale(shown) > maxUpscale && (!attempted.isSpecified || upscale(attempted) > maxUpscale)

    val canStart: Boolean get() = job == null && needed

    private fun upscale(source: Size): Float = thumbUpscale(source, box, contentScale)

    /** 顯示內容、方框或嘗試結果改變後，決定是否該排隊；取消的仍需要，會留待下次停穩 */
    private fun refresh() {
        if (needed) queue.add(this) else queue.remove(this)
    }

    /** 通過驗證的低清圖已顯示 */
    fun onShown(size: Size) {
        shown = size
        refresh()
    }

    suspend fun run() {
        val target = box
        job = currentCoroutineContext()[Job]
        try {
            val painter = load(IntSize(target.width.roundToInt(), target.height.roundToInt()))
            // 取消與完成同時發生時以取消為準
            currentCoroutineContext().ensureActive()
            attempted = target
            // 原圖比低清圖還小時不替換
            if (upscale(painter.intrinsicSize) < upscale(shown)) {
                shown = painter.intrinsicSize
                onReady(painter)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            shown = Size.Unspecified
            onDenied()
        } catch (_: Throwable) {
            attempted = target
        } finally {
            job = null
            refresh()
        }
    }

    /** 離屏或回收；之後不再排隊 */
    fun release() {
        shown = Size.Unspecified
        queue.remove(this)
        job?.cancel()
    }
}

/**
 * 停穩後分批提升畫面內縮圖的清晰度。同時最多 [MAX_LOADING] 張，每幀最多開始同樣張數；
 * [run] 被取消（再次捲動、換欄、離頁）時，載入中的一併取消，低清圖不受影響。
 */
internal class ThumbUpgradeQueue {
    /** 只含確實需要提升的縮圖（含載入中） */
    private val thumbs = LinkedHashSet<ThumbUpgrade>()
    val size: Int get() = thumbs.size
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    /** 含已取消但解碼尚未退出者，反覆滑停也不會疊加解碼 */
    private var loading = 0

    fun add(thumb: ThumbUpgrade) {
        thumbs += thumb
        wake()
    }

    fun remove(thumb: ThumbUpgrade) {
        thumbs -= thumb
    }

    private fun wake() {
        wakeups.trySend(Unit)
    }

    fun startNext(scope: CoroutineScope, isVisible: (ThumbUpgrade) -> Boolean) {
        repeat(MAX_LOADING - loading) {
            val next = thumbs.firstOrNull { it.canStart && isVisible(it) } ?: return
            loading++
            // 立即執行到第一個暫停點，保證 finally 必定歸還名額
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    next.run()
                } finally {
                    loading--
                    wake()
                }
            }
        }
    }

    /**
     * 停穩期間執行。[isPaused] 為 true 時不開始新的載入，恢復後立即接續；載入中的不取消，
     * 因為解碼已無法打斷，取消只會白做一次。[isPaused] 須讀取 Compose 狀態，才會在改變時恢復。
     */
    suspend fun run(isPaused: () -> Boolean = { false }, isVisible: (ThumbUpgrade) -> Boolean) {
        coroutineScope {
            val scope = this
            while (true) {
                snapshotFlow { isPaused() }.first { !it }
                val started = withFrameNanos {
                    // 等待這一幀時可能又暫停
                    if (isPaused()) false else {
                        startNext(scope, isVisible)
                        true
                    }
                }
                if (started) wakeups.receive()
            }
        }
    }

    private companion object {
        const val MAX_LOADING = 2
    }
}

/** 送出解碼的尺寸：至少涵蓋方框，並大於小縮圖的上限，以免又取回同一級的小縮圖 */
internal fun upgradeDecodeSize(box: IntSize): IntSize {
    val longest = maxOf(box.width, box.height, 1)
    if (longest > SMALL_THUMB_MAX_PX) return box
    val scale = (SMALL_THUMB_MAX_PX + 1f) / longest
    return IntSize(ceil(box.width * scale).toInt(), ceil(box.height * scale).toInt())
}

/** 以填滿並置中裁切顯示於 [box] 時，原圖中實際可見的範圍 */
internal fun visibleCrop(width: Int, height: Int, box: IntSize): Rect {
    val scale = maxOf(box.width.toFloat() / width, box.height.toFloat() / height)
    val w = (box.width / scale).roundToInt().coerceIn(1, width)
    val h = (box.height / scale).roundToInt().coerceIn(1, height)
    val left = (width - w) / 2
    val top = (height - h) / 2
    return Rect(left, top, left + w, top + h)
}

/**
 * 解碼後（背景執行緒）裁成方框大小。留在畫面上的高清圖因此合計不超過約一個螢幕的像素，
 * 與欄數、原圖比例無關。
 */
private class CropToBox(private val box: IntSize, private val fullColor: Boolean) : Transformation {
    override val cacheKey: String = "crop_${box.width}x${box.height}_$fullColor"

    override suspend fun transform(input: Bitmap, size: coil.size.Size): Bitmap {
        val source = visibleCrop(input.width, input.height, box)
        val scale = minOf(1f, box.width.toFloat() / source.width())
        val out = Bitmap.createBitmap(
            (source.width() * scale).roundToInt().coerceAtLeast(1),
            (source.height() * scale).roundToInt().coerceAtLeast(1),
            if (fullColor || input.hasAlpha()) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        )
        Canvas(out).drawBitmap(
            input, source, Rect(0, 0, out.width, out.height), Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        )
        return out
    }
}

/**
 * 依方框像素由原圖解碼。與其他縮圖請求經過同一個攔截器驗證權限與版本，解碼完成後再驗一次，
 * 避免解碼期間才撤權或改版的內容被顯示。
 *
 * 結果不寫入記憶體與磁碟快取：大圖會擠掉快滑所需的小縮圖，因此只由顯示中的格子持有。
 *
 * [fullColor] 為 true 時不套用全域的 RGB_565；供張數少、方框大的封面避免色帶。
 */
internal suspend fun loadUpgradedThumb(
    context: Context,
    imageLoader: ImageLoader,
    uri: String,
    box: IntSize,
    crop: Boolean,
    instanceId: Long? = null,
    contentVersion: Long? = null,
    fullColor: Boolean = false
): Drawable {
    val decode = upgradeDecodeSize(box)
    val result = imageLoader.execute(
        ImageRequest.Builder(context)
            .data(uri)
            .size(decode.width, decode.height)
            .scale(Scale.FILL)
            .precision(Precision.INEXACT)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .parameters(stampParameters(instanceId, contentVersion, memoryOnly = false))
            .crossfade(false)
            .apply {
                if (fullColor) allowRgb565(false)
                if (crop) transformations(CropToBox(box, fullColor))
            }
            .build()
    )
    val loaded = when (result) {
        is SuccessResult -> result
        is ErrorResult -> throw result.throwable
    }

    // 只取記憶體的請求在驗證通過後才查快取，因此除了 SecurityException 都代表驗證通過。
    // 呼叫端不知道版本時，攔截器已把解碼當時的版本填入 parameters
    val verified = imageLoader.execute(
        ImageRequest.Builder(context)
            .data(uri)
            .size(1)
            .memoryCachePolicy(CachePolicy.READ_ONLY)
            .diskCachePolicy(CachePolicy.DISABLED)
            .parameters(
                stampParameters(
                    loaded.request.parameters.value<Long>(MediaStoreThumbFetcher.PARAM_INSTANCE_ID),
                    loaded.request.parameters.value<Long>(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION),
                    memoryOnly = true
                )
            )
            .build()
    )
    val denied = (verified as? ErrorResult)?.throwable as? SecurityException
    if (denied != null) throw denied
    return loaded.drawable
}

private fun stampParameters(instanceId: Long?, contentVersion: Long?, memoryOnly: Boolean): Parameters =
    Parameters.Builder()
        .apply {
            if (instanceId != null) set(MediaStoreThumbFetcher.PARAM_INSTANCE_ID, instanceId)
            if (contentVersion != null) set(MediaStoreThumbFetcher.PARAM_CONTENT_VERSION, contentVersion)
            if (memoryOnly) set(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY, true)
        }
        .build()

/** [square] 為 true 時只取中央正方形，等同 [ContentScale.Crop]；先裁好，繪製時每格不必再設一次裁切範圍 */
internal fun Drawable.toThumbPainter(square: Boolean): Painter {
    val bitmap = (this as? BitmapDrawable)?.bitmap ?: run {
        val copy = Bitmap.createBitmap(
            intrinsicWidth.coerceAtLeast(1), intrinsicHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888
        )
        setBounds(0, 0, copy.width, copy.height)
        draw(Canvas(copy))
        copy
    }
    if (!square) return BitmapPainter(bitmap.asImageBitmap())
    val side = minOf(bitmap.width, bitmap.height)
    return BitmapPainter(
        image = bitmap.asImageBitmap(),
        srcOffset = IntOffset((bitmap.width - side) / 2, (bitmap.height - side) / 2),
        srcSize = IntSize(side, side)
    )
}
