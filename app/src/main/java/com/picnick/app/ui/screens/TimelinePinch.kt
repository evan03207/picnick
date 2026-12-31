package com.picnick.app.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect

/** 手指所在照片及其在格內的相對高度，換欄後用來把同一點放回手指下 */
internal data class GridAnchor(val key: String, val fractionY: Float)

internal data class GridCell(val key: String, val bounds: Rect)

internal object TimelinePinchMath {
    const val MIN_COLUMNS = 1
    const val MAX_COLUMNS = 8

    /** 雙指距離累計放大（或縮小）達此倍率才切換；手指自然抖動遠小於此值 */
    const val STEP_ZOOM = 1.2f

    /** 跟手縮放只作輕微回饋：取手指倍率的三成，並限制在小範圍內 */
    private const val FOLLOW_RATIO = 0.3f
    const val MIN_FOLLOW_SCALE = 0.95f
    const val MAX_FOLLOW_SCALE = 1.06f

    /** 張開減一欄（照片變大）、捏合加一欄；未達門檻為 0 */
    fun stepFor(zoom: Float): Int = when {
        zoom >= STEP_ZOOM -> -1
        zoom <= 1f / STEP_ZOOM -> 1
        else -> 0
    }

    fun columnsAfter(columns: Int, step: Int): Int = (columns + step).coerceIn(MIN_COLUMNS, MAX_COLUMNS)

    fun followScale(zoom: Float): Float =
        (1f + (zoom - 1f) * FOLLOW_RATIO).coerceIn(MIN_FOLLOW_SCALE, MAX_FOLLOW_SCALE)

    /** 切換後回饋的起始比例：欄數變少由略小長大，變多則由略大縮回 */
    fun switchScale(columnDelta: Int): Float = when {
        columnDelta < 0 -> 0.96f
        columnDelta > 0 -> 1.04f
        else -> 1f
    }

    fun cellWidth(viewportWidth: Int, columns: Int, sidePaddingPx: Float, spacingPx: Float): Float =
        ((viewportWidth - sidePaddingPx * 2f - spacingPx * (columns - 1)) / columns).coerceAtLeast(1f)

    /** 優先取手指正下方的照片；落在標題或間隙時取最接近的一張 */
    fun anchorAt(point: Offset, cells: List<GridCell>): GridAnchor? {
        val hit = cells.minByOrNull { c ->
            val dx = maxOf(c.bounds.left - point.x, 0f, point.x - c.bounds.right)
            val dy = maxOf(c.bounds.top - point.y, 0f, point.y - c.bounds.bottom)
            dx * dx + dy * dy
        } ?: return null
        val fraction = (point.y - hit.bounds.top) / hit.bounds.height.coerceAtLeast(1f)
        return GridAnchor(hit.key, fraction.coerceIn(0f, 1f))
    }
}

/**
 * 雙指手勢：一次手勢最多切換相鄰一欄，所有手指離開後才重設。
 * [scale] 與 [pivot] 只供 graphicsLayer 讀取，手勢與回饋動畫都不重組、不重排網格。
 */
@Stable
internal class TimelinePinchState {
    var isActive by mutableStateOf(false)
        private set
    var scale by mutableFloatStateOf(1f)
        private set
    var pivot by mutableStateOf(Offset.Zero)
        private set
    private var zoom = 1f
    private var stepped = false
    private var startScale = 1f

    /** 比例正由手指控制；此時不得啟動回穩或切換回饋動畫 */
    val isFollowing: Boolean get() = isActive && !stepped

    fun begin(centroid: Offset = Offset.Zero) {
        zoom = 1f
        stepped = false
        isActive = true
        // 上一次回饋尚未結束時由目前比例接續，並沿用原支點，避免畫面跳動
        startScale = scale
        if (scale == 1f) pivot = centroid
    }

    /** 首次跨越門檻時回傳 -1 或 +1，其餘一律為 0 */
    fun update(zoomChange: Float): Int {
        if (!isFollowing) return 0
        zoom *= zoomChange
        scale = (startScale * TimelinePinchMath.followScale(zoom))
            .coerceIn(TimelinePinchMath.MIN_FOLLOW_SCALE, TimelinePinchMath.MAX_FOLLOW_SCALE)
        val step = TimelinePinchMath.stepFor(zoom)
        if (step != 0) stepped = true
        return step
    }

    fun end() {
        isActive = false
    }

    /** 螢幕座標換回未縮放的版面座標 */
    fun toLayout(screen: Offset): Offset = pivot + (screen - pivot) / scale

    /** 與換欄同一快照呼叫；[focus] 為支點，因此錨定的照片在回饋期間不移動 */
    fun onColumnsChanged(columnDelta: Int, focus: Offset) {
        if (isFollowing) return
        pivot = focus
        scale = TimelinePinchMath.switchScale(columnDelta)
    }

    suspend fun settle() {
        if (scale != 1f) {
            animate(scale, 1f, animationSpec = tween(SETTLE_MS, easing = FastOutSlowInEasing)) { value, _ -> scale = value }
        }
        scale = 1f
    }

    private companion object {
        const val SETTLE_MS = 140
    }
}
