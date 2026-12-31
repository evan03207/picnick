package com.picnick.app.ui.screens

import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val GESTURE_LOG_TAG = "PicnickGesture"

/**
 * 手指是否在時間軸上。從按下到越過觸控門檻之間，網格還不算捲動；此時若啟動補清或預載，
 * 原圖解碼無法中途打斷，正好壓在起滑的頭幾幀。只供副作用讀取，不得在組合中讀取。
 */
@Stable
internal class TimelineTouchState {
    var isDown by mutableStateOf(false)
        private set

    /** 放手次數；很快的點按可能在一次通知內按下又放開，只看 [isDown] 會漏掉恢復 */
    var releases by mutableIntStateOf(0)
        private set

    fun begin() {
        isDown = true
    }

    fun end() {
        isDown = false
        releases++
    }
}

internal enum class TimelineGestureOutcome {
    /** 位移在觸控門檻內，含按停慣性滑行 */
    TAP,

    /** 收到移動事件，網格正常跟手（放手後可能有慣性） */
    SCROLL,

    /** 移動事件未送達，放手後以動畫補捲手指滑過的距離；沒有慣性 */
    CATCH_UP,

    /** 垂直滑動但網格沒有動：手勢落空 */
    MISSED,

    /** 本來就不會捲動：橫向滑動，或已在頂端、底端 */
    NOT_SCROLLABLE,
    PINCH,
    SCRUB
}

internal fun timelineGestureOutcome(
    travelPx: Float,
    touchSlop: Float,
    vertical: Boolean,
    gridMoved: Boolean,
    atEdge: Boolean,
    caughtUp: Boolean = false,
    pinched: Boolean = false,
    scrubbed: Boolean = false
): TimelineGestureOutcome = when {
    pinched -> TimelineGestureOutcome.PINCH
    scrubbed -> TimelineGestureOutcome.SCRUB
    travelPx <= touchSlop -> TimelineGestureOutcome.TAP
    gridMoved -> if (caughtUp) TimelineGestureOutcome.CATCH_UP else TimelineGestureOutcome.SCROLL
    !vertical || atEdge -> TimelineGestureOutcome.NOT_SCROLLABLE
    // 補捲時網格若仍是空的，一樣是落空
    else -> TimelineGestureOutcome.MISSED
}

/** 一次手勢的量測；只有時間、位移與捲動格數，不含照片編號、檔名或日期 */
internal class TimelineGestureSample(
    val downMs: Long,
    val lagMs: Long,
    val sinceEnterMs: Long,
    val gridReady: Boolean,
    val firstIndex: Int,
    val firstOffset: Int
) {
    var moved = Offset.Zero
        private set
    var travelPx = 0f
        private set
    var moves = 0
        private set
    var lastMs = downMs
        private set
    var caughtUp = false
    var pinched = false
    var scrubbed = false

    fun onEvent(fromDown: Offset, uptimeMs: Long, pressed: Boolean) {
        // 重新排版時 Compose 會補送位置不變的移動事件，那不是手指的移動
        if (pressed && fromDown != moved) moves++
        moved = fromDown
        travelPx = maxOf(travelPx, fromDown.getDistance())
        lastMs = uptimeMs
    }
}

/**
 * 排查首滑用：`adb shell setprop log.tag.PicnickGesture DEBUG` 後，每次手勢結束輸出一行。
 * 未開啟時不建立任何物件。
 *
 * - lag：按下事件產生到處理的延遲，代表主執行緒當時被占用多久。
 * - moves：實際收到的移動事件數；0 而位移很大即為漏送。
 * - coast：放手到網格停下的時間；entries：捲過的網格項目數。
 */
internal class TimelineGestureProbe(private val gridState: LazyGridState, private val touch: TimelineTouchState) {
    private val enteredAtMs = SystemClock.uptimeMillis()

    fun begin(downMs: Long): TimelineGestureSample? {
        if (!Log.isLoggable(GESTURE_LOG_TAG, Log.DEBUG)) return null
        return TimelineGestureSample(
            downMs = downMs,
            lagMs = SystemClock.uptimeMillis() - downMs,
            sinceEnterMs = downMs - enteredAtMs,
            gridReady = gridState.layoutInfo.visibleItemsInfo.isNotEmpty(),
            firstIndex = gridState.firstVisibleItemIndex,
            firstOffset = gridState.firstVisibleItemScrollOffset
        )
    }

    /** 等網格停下，或下一次手勢開始時才判定 */
    suspend fun report(sample: TimelineGestureSample, touchSlop: Float) {
        val releasedMs = SystemClock.uptimeMillis()
        // 慣性與補捲都在放手後才啟動
        repeat(2) { withFrameNanos { } }
        snapshotFlow { !gridState.isScrollInProgress || touch.isDown }.first { it }

        val entries = gridState.firstVisibleItemIndex - sample.firstIndex
        val outcome = timelineGestureOutcome(
            travelPx = sample.travelPx,
            touchSlop = touchSlop,
            vertical = abs(sample.moved.y) > abs(sample.moved.x),
            gridMoved = entries != 0 || gridState.firstVisibleItemScrollOffset != sample.firstOffset,
            atEdge = sample.gridReady &&
                !(if (sample.moved.y < 0f) gridState.canScrollForward else gridState.canScrollBackward),
            caughtUp = sample.caughtUp,
            pinched = sample.pinched,
            scrubbed = sample.scrubbed
        )
        Log.d(
            GESTURE_LOG_TAG,
            "gesture $outcome travel=${sample.travelPx.roundToInt()}px moves=${sample.moves} " +
                "press=${sample.lastMs - sample.downMs}ms lag=${sample.lagMs}ms " +
                "coast=${SystemClock.uptimeMillis() - releasedMs}ms entries=$entries " +
                "sinceEnter=${sample.sinceEnterMs}ms ready=${sample.gridReady}"
        )
    }
}
