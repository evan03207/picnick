package com.picnick.app.ui.screens

import android.os.SystemClock
import coil.request.Disposable
import com.picnick.app.data.local.TimelinePhotoRow
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * T1 時間軸縮圖載入狀態（由高至低優先）：
 * - [SCRUBBING]：右側日期拖曳中（可見格僅取記憶體命中，預載上限 0）
 * - [FAST_SCROLL]：快速滑動或高速慣性滑行（可見格僅取記憶體命中，預載上限 0）
 * - [SLOW_BROWSE]：慢速瀏覽（正常載入可見縮圖，預載上限 8）
 * - [SETTLED]：停穩或初次進頁（優先可見格，就緒後預載上限 14）
 */
enum class TimelineLoadState(val prefetchBudget: Int, val memoryOnlyVisible: Boolean) {
    SCRUBBING(prefetchBudget = 0, memoryOnlyVisible = true),
    FAST_SCROLL(prefetchBudget = 0, memoryOnlyVisible = true),
    SLOW_BROWSE(prefetchBudget = 8, memoryOnlyVisible = false),
    SETTLED(prefetchBudget = 14, memoryOnlyVisible = false)
}

data class TimelineThumbMetrics(
    val stateTransitions: Long = 0L,
    val prefetchEnqueued: Long = 0L,
    val prefetchCancelled: Long = 0L,
    val memoryOnlyRequests: Long = 0L,
    val fullRequests: Long = 0L
)

/**
 * 單調時鐘驅動之時間軸速度與遲滯狀態機：
 * - 初次進入直接為 [TimelineLoadState.SETTLED]，不加停穩等待。
 * - `isScrubbing` 具最高優先，從按下至放開（且最後一次 scrub scroll 套用完成）均維持 `SCRUBBING`。
 * - 以每秒移動視窗數（viewports/sec）搭配不同進出門檻（遲滯）防抖切換 `FAST_SCROLL` / `SLOW_BROWSE`。
 * - 高速停止後回傳需要等待 [settleDelayMs]（預設 110 ms）再切回 `SETTLED`；重新移動即取消待恢復工作。
 */
class TimelineVelocityStateMachine(
    private val enterFastViewportsPerSec: Float = 2.2f,
    private val exitFastViewportsPerSec: Float = 0.8f,
    val settleDelayMs: Long = 110L,
    private val nanoTimeProvider: () -> Long = { SystemClock.elapsedRealtimeNanos() }
) {
    var state: TimelineLoadState = TimelineLoadState.SETTLED
        private set

    var lastDirection: Int = 1
        private set

    var needsSettleDelay: Boolean = false
        private set

    private var lastSampleNs: Long = 0L
    private var lastFirstIndex: Int = 0
    private var lastFirstOffsetPx: Int = 0
    private var lastColumns: Int = 3
    private var hasSample: Boolean = false
    private var transitionCount: Long = 0L

    fun transitionCount(): Long = transitionCount

    private fun setState(next: TimelineLoadState) {
        if (state != next) {
            state = next
            transitionCount++
        }
    }

    fun resetToSettled() {
        hasSample = false
        needsSettleDelay = false
        setState(TimelineLoadState.SETTLED)
    }

    fun onScrubbingChanged(isScrubbing: Boolean, pendingScrubScrollApply: Boolean = false): TimelineLoadState {
        if (isScrubbing || pendingScrubScrollApply) {
            needsSettleDelay = false
            setState(TimelineLoadState.SCRUBBING)
            return state
        }
        if (state == TimelineLoadState.SCRUBBING) {
            hasSample = false
            needsSettleDelay = true
        }
        return state
    }

    fun onScrollSample(
        firstVisibleIndex: Int,
        firstVisibleOffsetPx: Int,
        visibleItemCount: Int,
        totalItemCount: Int,
        activeColumns: Int,
        viewportHeightPx: Int,
        isScrollInProgress: Boolean,
        isScrubbing: Boolean,
        pendingScrubScrollApply: Boolean = false
    ): TimelineLoadState {
        if (isScrubbing || pendingScrubScrollApply) {
            needsSettleDelay = false
            setState(TimelineLoadState.SCRUBBING)
            return state
        }
        if (totalItemCount <= 0 || visibleItemCount <= 0) {
            resetToSettled()
            return state
        }
        val nowNs = nanoTimeProvider()
        if (!hasSample || activeColumns != lastColumns) {
            hasSample = true
            lastSampleNs = nowNs
            lastFirstIndex = firstVisibleIndex
            lastFirstOffsetPx = firstVisibleOffsetPx
            lastColumns = activeColumns
            if (!isScrollInProgress) {
                if (state == TimelineLoadState.FAST_SCROLL || state == TimelineLoadState.SCRUBBING) {
                    needsSettleDelay = true
                } else {
                    needsSettleDelay = false
                    setState(TimelineLoadState.SETTLED)
                }
            }
            return state
        }

        val deltaIndex = firstVisibleIndex - lastFirstIndex
        val deltaOffsetPx = firstVisibleOffsetPx - lastFirstOffsetPx
        if (deltaIndex != 0) {
            lastDirection = if (deltaIndex > 0) 1 else -1
        } else if (deltaOffsetPx != 0) {
            lastDirection = if (deltaOffsetPx > 0) 1 else -1
        }

        val dtSec = ((nowNs - lastSampleNs).coerceAtLeast(1_000_000L)) / 1_000_000_000f
        lastSampleNs = nowNs
        lastFirstIndex = firstVisibleIndex
        lastFirstOffsetPx = firstVisibleOffsetPx

        if (!isScrollInProgress) {
            if (state == TimelineLoadState.FAST_SCROLL || state == TimelineLoadState.SCRUBBING) {
                needsSettleDelay = true
            } else {
                needsSettleDelay = false
                setState(TimelineLoadState.SETTLED)
            }
            return state
        }

        val itemsPerViewport = visibleItemCount.coerceAtLeast(activeColumns.coerceAtLeast(1)).toFloat()
        val indexViewports = abs(deltaIndex).toFloat() / itemsPerViewport
        val pxViewports = if (viewportHeightPx > 0) abs(deltaOffsetPx).toFloat() / viewportHeightPx.toFloat() else 0f
        val viewportsMoved = maxOf(indexViewports, pxViewports)
        val viewportsPerSec = viewportsMoved / dtSec

        needsSettleDelay = false
        when (state) {
            TimelineLoadState.FAST_SCROLL, TimelineLoadState.SCRUBBING -> {
                if (viewportsPerSec < exitFastViewportsPerSec) {
                    setState(TimelineLoadState.SLOW_BROWSE)
                } else {
                    setState(TimelineLoadState.FAST_SCROLL)
                }
            }
            TimelineLoadState.SLOW_BROWSE, TimelineLoadState.SETTLED -> {
                if (viewportsPerSec >= enterFastViewportsPerSec) {
                    setState(TimelineLoadState.FAST_SCROLL)
                } else {
                    setState(TimelineLoadState.SLOW_BROWSE)
                }
            }
        }
        return state
    }

    fun onSettleDelayElapsed(isScrollInProgress: Boolean, isScrubbing: Boolean): TimelineLoadState {
        if (!isScrollInProgress && !isScrubbing) {
            needsSettleDelay = false
            setState(TimelineLoadState.SETTLED)
        }
        return state
    }
}

data class TimelinePrefetchKey(
    val mediaId: Long,
    val mediaInstanceId: Long,
    val contentVersion: Long,
    val targetPx: Int
)

/**
 * 有界、可取消的時間軸縮圖預載控制器：
 * - 以 `(mediaId, mediaInstanceId, contentVersion, targetPx)` 為鍵（不再只用 `mediaId`）。
 * - 整個鄰近視窗共用上限（`SLOW_BROWSE <= 8`、`SETTLED <= 14`、`FAST_SCROLL/SCRUBBING == 0`），絕不疊加排隊。
 * - 方向反轉、換欄、跨月、進入高速／拖曳或離頁時立即 `dispose()` 不再需要的 Coil 請求。
 * - 取消或失敗的項目會自狀態表移除，停穩後可安全重試。
 */
class TimelinePrefetchController {
    private val lock = Any()
    private val inFlight = LinkedHashMap<TimelinePrefetchKey, Disposable>()
    private val completed = LinkedHashMap<TimelinePrefetchKey, Boolean>(96, 0.75f, true)

    private val enqueuedCounter = AtomicLong(0L)
    private val cancelledCounter = AtomicLong(0L)
    private val memoryOnlyCounter = AtomicLong(0L)
    private val fullRequestCounter = AtomicLong(0L)

    fun recordVisibleRequest(memoryOnly: Boolean) {
        if (memoryOnly) memoryOnlyCounter.incrementAndGet() else fullRequestCounter.incrementAndGet()
    }

    fun metrics(stateTransitions: Long = 0L): TimelineThumbMetrics = TimelineThumbMetrics(
        stateTransitions = stateTransitions,
        prefetchEnqueued = enqueuedCounter.get(),
        prefetchCancelled = cancelledCounter.get(),
        memoryOnlyRequests = memoryOnlyCounter.get(),
        fullRequests = fullRequestCounter.get()
    )

    fun activeCount(): Int = synchronized(lock) { inFlight.size }

    fun markCompleted(key: TimelinePrefetchKey, success: Boolean) {
        synchronized(lock) {
            inFlight.remove(key)
            if (success) {
                completed[key] = true
                trimCompletedLocked()
            } else {
                completed.remove(key)
            }
        }
    }

    fun disposeAll() {
        val toDispose: List<Disposable>
        synchronized(lock) {
            toDispose = inFlight.values.toList()
            inFlight.clear()
        }
        for (d in toDispose) {
            runCatching { d.dispose() }
            cancelledCounter.incrementAndGet()
        }
    }

    internal fun updateWindow(
        state: TimelineLoadState,
        items: List<TimelineGridItem>,
        firstVisibleIndex: Int,
        lastVisibleIndex: Int,
        direction: Int,
        targetPx: Int,
        enqueue: (TimelinePhotoRow, TimelinePrefetchKey, onResult: (Boolean) -> Unit) -> Disposable
    ) {
        val budget = state.prefetchBudget
        if (budget <= 0 || items.isEmpty()) {
            disposeAll()
            return
        }

        // 計算本次有界預取視窗（總上限即為 budget，不再每次事件疊加）
        val desiredRows = ArrayList<Pair<TimelinePhotoRow, TimelinePrefetchKey>>(budget)
        val desiredKeys = HashSet<TimelinePrefetchKey>(budget * 2)

        fun collectFrom(startIdx: Int, step: Int, limit: Int) {
            var idx = startIdx
            while (idx in items.indices && desiredRows.size < limit) {
                val item = items[idx]
                if (item is TimelineGridItem.Photo) {
                    val row = item.row
                    val key = TimelinePrefetchKey(
                        mediaId = row.mediaId,
                        mediaInstanceId = row.mediaInstanceId,
                        contentVersion = row.contentVersion,
                        targetPx = targetPx
                    )
                    if (desiredKeys.add(key)) {
                        desiredRows.add(row to key)
                    }
                }
                idx += step
            }
        }

        if (direction >= 0) {
            collectFrom(lastVisibleIndex + 1, +1, budget)
            if (state == TimelineLoadState.SETTLED && desiredRows.size < budget) {
                collectFrom(firstVisibleIndex - 1, -1, budget)
            }
        } else {
            collectFrom(firstVisibleIndex - 1, -1, budget)
            if (state == TimelineLoadState.SETTLED && desiredRows.size < budget) {
                collectFrom(lastVisibleIndex + 1, +1, budget)
            }
        }

        // 1. 取消不在最新有界視窗內的在途請求（含反轉、換欄、跳月、換圖改版）
        val toDispose = ArrayList<Disposable>()
        val toEnqueue = ArrayList<Pair<TimelinePhotoRow, TimelinePrefetchKey>>()
        synchronized(lock) {
            val it = inFlight.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key !in desiredKeys) {
                    toDispose.add(entry.value)
                    it.remove()
                }
            }
            for ((row, key) in desiredRows) {
                if (inFlight.size + toEnqueue.size >= budget) break
                if (key !in inFlight && completed[key] != true) {
                    toEnqueue.add(row to key)
                }
            }
        }
        for (d in toDispose) {
            runCatching { d.dispose() }
            cancelledCounter.incrementAndGet()
        }

        // 2. 派發尚未在途且尚未完成之預載請求
        for ((row, key) in toEnqueue) {
            var finishedSync = false
            val disposable = enqueue(row, key) { success ->
                finishedSync = true
                markCompleted(key, success)
            }
            synchronized(lock) {
                if (!finishedSync && completed[key] != true) {
                    inFlight[key] = disposable
                }
            }
            enqueuedCounter.incrementAndGet()
        }
    }

    private fun trimCompletedLocked() {
        val it = completed.entries.iterator()
        while (it.hasNext() && completed.size > 128) {
            it.next()
            it.remove()
        }
    }
}
