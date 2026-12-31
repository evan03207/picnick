package com.picnick.app.ui.screens

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.MutatorMutex
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** 縮放與平移必須同時更新，避免同一幀內讀到不一致的組合 */
internal data class ZoomTransform(val scale: Float = 1f, val offset: Offset = Offset.Zero)

/**
 * QA-44：單張照片的縮放狀態。
 *
 * [transform] 逐幀變動，只可在 graphicsLayer 或 snapshotFlow 內讀取，不得在組合階段讀取；
 * 組合階段請用只在跨越門檻時改變的 [isZoomed]。座標以視窗中心為原點。
 */
@Stable
internal class ZoomState {
    var transform by mutableStateOf(ZoomTransform())
        private set
    var viewport by mutableStateOf(IntSize.Zero)
        private set
    private var imageWidth = 0
    private var imageHeight = 0
    private val mutex = MutatorMutex()

    val scale: Float get() = transform.scale
    val offset: Offset get() = transform.offset
    val isZoomed: Boolean by derivedStateOf { transform.scale > ZOOMED_THRESHOLD }
    val maxScale: Float get() = DetailRegionMath.maxZoom(viewport, imageWidth, imageHeight)

    fun updateLayout(viewport: IntSize, imageWidth: Int, imageHeight: Int) {
        if (this.viewport == viewport && this.imageWidth == imageWidth && this.imageHeight == imageHeight) return
        this.viewport = viewport
        this.imageWidth = imageWidth
        this.imageHeight = imageHeight
        // 旋轉螢幕或尺寸更正後仍須停在合法範圍
        set(transform.scale, transform.offset)
    }

    /** 可平移範圍以照片實際邊緣為準；照片窄於視窗的方向固定置中 */
    private fun bounds(scale: Float): Offset {
        val fit = DetailRegionMath.fitScale(viewport, imageWidth, imageHeight)
        val w = if (fit > 0f) imageWidth * fit else viewport.width.toFloat()
        val h = if (fit > 0f) imageHeight * fit else viewport.height.toFloat()
        return Offset(
            ((w * scale - viewport.width) / 2f).coerceAtLeast(0f),
            ((h * scale - viewport.height) / 2f).coerceAtLeast(0f)
        )
    }

    private fun resolve(scale: Float, offset: Offset): ZoomTransform {
        val s = scale.coerceIn(1f, maxScale)
        if (s <= 1f) return ZoomTransform()
        val b = bounds(s)
        return ZoomTransform(s, Offset(offset.x.coerceIn(-b.x, b.x), offset.y.coerceIn(-b.y, b.y)))
    }

    private fun set(scale: Float, offset: Offset) {
        transform = resolve(scale, offset)
    }

    private fun fromCenter(position: Offset) = position - Offset(viewport.width / 2f, viewport.height / 2f)

    /** 保持 [centroid]（本次事件前的雙指中心）下的影像點跟著手指移動 */
    fun transformBy(centroid: Offset, pan: Offset, zoom: Float) {
        val old = transform
        val next = (old.scale * zoom).coerceIn(1f, maxScale)
        val c = fromCenter(centroid)
        set(next, c + pan - (c - old.offset) * (next / old.scale))
    }

    fun panBy(delta: Offset) = set(transform.scale, transform.offset + delta)

    /**
     * 停穩後把照片原點對齊整數螢幕像素（位移不足一個像素）。
     * 平移常停在小數位置，1:1 時會被雙線性取樣平均掉相鄰像素而變糊。
     */
    fun alignToPixels() {
        val t = transform
        val fit = DetailRegionMath.fitScale(viewport, imageWidth, imageHeight)
        if (t.scale <= ZOOMED_THRESHOLD || fit <= 0f) return
        val dx = pixelShift(viewport.width, imageWidth * fit * t.scale, t.offset.x)
        val dy = pixelShift(viewport.height, imageHeight * fit * t.scale, t.offset.y)
        if (abs(dx) > ALIGN_EPSILON || abs(dy) > ALIGN_EPSILON) {
            transform = t.copy(offset = t.offset + Offset(dx, dy))
        }
    }

    private fun pixelShift(view: Int, content: Float, offset: Float): Float {
        val origin = (view - content) / 2f + offset
        var target = origin.roundToInt()
        val overflow = content - view
        // 可平移時不得因對齊而露出照片邊緣外
        if (overflow >= 1f) target = target.coerceIn(ceil(-overflow - ALIGN_EPSILON).toInt(), 0)
        return target - origin
    }

    /** 新的觸碰立即中止慣性與動畫，畫面停在當下位置 */
    suspend fun stop() = mutex.mutate { }

    suspend fun toggle(position: Offset) {
        if (transform.scale > DOUBLE_TAP_RESET_SCALE) {
            animateTo(ZoomTransform())
        } else {
            val target = DOUBLE_TAP_SCALE.coerceAtMost(maxScale)
            val c = fromCenter(position)
            animateTo(resolve(target, c - (c - transform.offset) * (target / transform.scale)))
        }
    }

    suspend fun reset() = animateTo(ZoomTransform())

    private suspend fun animateTo(target: ZoomTransform) = mutex.mutate {
        val start = transform
        if (start == target) return@mutate
        Animatable(0f).animateTo(1f, tween(ZOOM_ANIMATION_MS, easing = FastOutSlowInEasing)) {
            set(
                start.scale + (target.scale - start.scale) * value,
                start.offset + (target.offset - start.offset) * value
            )
        }
        transform = target
    }

    suspend fun fling(velocity: Velocity) = mutex.mutate {
        val b = bounds(transform.scale)
        coroutineScope {
            if (b.x > 0f && abs(velocity.x) > MIN_FLING_VELOCITY) launch {
                AnimationState(transform.offset.x, velocity.x).animateDecay(exponentialDecay(FLING_FRICTION)) {
                    set(transform.scale, transform.offset.copy(x = value))
                    if (abs(value) >= b.x) cancelAnimation()
                }
            }
            if (b.y > 0f && abs(velocity.y) > MIN_FLING_VELOCITY) launch {
                AnimationState(transform.offset.y, velocity.y).animateDecay(exponentialDecay(FLING_FRICTION)) {
                    set(transform.scale, transform.offset.copy(y = value))
                    if (abs(value) >= b.y) cancelAnimation()
                }
            }
        }
    }

    companion object {
        const val ZOOMED_THRESHOLD = 1.05f
        const val DOUBLE_TAP_SCALE = 2.5f
        private const val DOUBLE_TAP_RESET_SCALE = 1.2f
        private const val ZOOM_ANIMATION_MS = 220
        private const val ALIGN_EPSILON = 0.01f
        private const val FLING_FRICTION = 1.6f
        private const val MIN_FLING_VELOCITY = 80f
    }
}
