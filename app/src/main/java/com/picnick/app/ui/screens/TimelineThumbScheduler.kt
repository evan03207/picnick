package com.picnick.app.ui.screens

import android.os.SystemClock
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.painter.Painter
import coil.compose.AsyncImagePainter
import coil.request.Disposable
import com.picnick.app.data.local.TimelinePhotoRow
import kotlinx.coroutines.channels.Channel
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
    /** 低速須持續這段時間才離開快滑；反向或接續滑動的瞬間減速不觸發整屏載入 */
    private val exitDwellMs: Long = 80L,
    /** 手指按住不動（捲動未結束但沒有位移）多久後視為慢速，讓落空的格子載入 */
    val stallDelayMs: Long = 80L,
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
    private var belowExitSinceNs: Long? = null

    /** 近 [SPEED_WINDOW_NS] 的位移樣本：起訖時間與移動的視窗數 */
    private class Movement(val startNs: Long, val endNs: Long, val viewports: Float)
    private val movements = ArrayDeque<Movement>()

    fun transitionCount(): Long = transitionCount

    /**
     * 可見格是否可開始限量補載。一減速或停下即為 true，不等 [exitDwellMs]／[settleDelayMs]；
     * 這兩段遲滯只用來避免預載反覆啟停，整屏暴衝改由 [VisibleThumbLimiter] 限量。
     */
    val visibleLoadsAllowed: Boolean
        get() = !state.memoryOnlyVisible || needsSettleDelay || belowExitSinceNs != null

    private fun setState(next: TimelineLoadState) {
        if (state != next) {
            state = next
            transitionCount++
        }
    }

    fun resetToSettled() {
        hasSample = false
        movements.clear()
        belowExitSinceNs = null
        needsSettleDelay = false
        setState(TimelineLoadState.SETTLED)
    }

    /** 捲動仍在進行但已 [stallDelayMs] 沒有新樣本時呼叫 */
    fun onScrollStalled(): TimelineLoadState {
        if (state == TimelineLoadState.FAST_SCROLL) {
            movements.clear()
            belowExitSinceNs = null
            setState(TimelineLoadState.SLOW_BROWSE)
        }
        return state
    }

    fun onScrubbingChanged(isScrubbing: Boolean, pendingScrubScrollApply: Boolean = false): TimelineLoadState {
        if (isScrubbing || pendingScrubScrollApply) {
            needsSettleDelay = false
            belowExitSinceNs = null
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
        pendingScrubScrollApply: Boolean = false,
        /** 與前一樣本間實際捲動的像素（向下為正）；null 時退回以索引估算 */
        scrolledPx: Int? = null
    ): TimelineLoadState {
        if (isScrubbing || pendingScrubScrollApply) {
            needsSettleDelay = false
            belowExitSinceNs = null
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
            movements.clear()
            belowExitSinceNs = null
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
        if (scrolledPx != null) {
            if (scrolledPx != 0) lastDirection = if (scrolledPx > 0) 1 else -1
        } else if (deltaIndex != 0) {
            lastDirection = if (deltaIndex > 0) 1 else -1
        } else if (deltaOffsetPx != 0) {
            lastDirection = if (deltaOffsetPx > 0) 1 else -1
        }

        val previousSampleNs = lastSampleNs
        lastSampleNs = nowNs
        lastFirstIndex = firstVisibleIndex
        lastFirstOffsetPx = firstVisibleOffsetPx

        if (!isScrollInProgress) {
            movements.clear()
            belowExitSinceNs = null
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
        // 換列時索引一次跳一整列、偏移歸零，逐幀換算會誤判為高速；有實際像素時一律採用
        val viewportsMoved = if (scrolledPx != null && viewportHeightPx > 0) {
            abs(scrolledPx).toFloat() / viewportHeightPx.toFloat()
        } else {
            maxOf(indexViewports, pxViewports)
        }
        movements.addLast(Movement(previousSampleNs, nowNs, viewportsMoved))
        while (movements.size > 1 && movements.first().endNs < nowNs - SPEED_WINDOW_NS) movements.removeFirst()
        val coveredNs = (nowNs - movements.first().startNs).coerceAtLeast(MIN_SPEED_SPAN_NS)
        val viewportsPerSec = movements.sumOf { it.viewports.toDouble() }.toFloat() / (coveredNs / 1_000_000_000f)

        needsSettleDelay = false
        when (state) {
            TimelineLoadState.FAST_SCROLL, TimelineLoadState.SCRUBBING -> {
                if (viewportsPerSec >= exitFastViewportsPerSec) {
                    belowExitSinceNs = null
                    setState(TimelineLoadState.FAST_SCROLL)
                } else {
                    val since = belowExitSinceNs ?: nowNs.also { belowExitSinceNs = it }
                    if (nowNs - since >= exitDwellMs * 1_000_000L) {
                        belowExitSinceNs = null
                        setState(TimelineLoadState.SLOW_BROWSE)
                    } else {
                        setState(TimelineLoadState.FAST_SCROLL)
                    }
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

    private companion object {
        const val SPEED_WINDOW_NS = 100_000_000L
        const val MIN_SPEED_SPAN_NS = 16_000_000L
    }
}

/** 以前後兩幀共同可見的項目求實際捲動像素，不受換列時索引跳動影響 */
internal class ScrollDistanceTracker {
    private var previous: Map<Any, Int> = emptyMap()

    /** [offsets] 為可見項目鍵與其垂直位置；無共同項目（跳轉或一幀超過一屏）時回傳 null */
    fun advance(offsets: Map<Any, Int>): Int? {
        val shared = offsets.entries.firstOrNull { it.key in previous }
        val moved = shared?.let { previous.getValue(it.key) - it.value }
        previous = offsets
        return moved
    }
}

/** 在 [VisibleThumbLimiter] 排隊的一格 */
internal interface ThumbWaiter {
    /** 所在惰性項目的鍵，用來判斷是否在畫面內 */
    val key: Any?

    /** 縮圖已在記憶體，可送出只取記憶體的驗證請求 */
    fun onVerify()

    /** 取得完整載入名額 */
    fun onAdmit()
}

/**
 * 單一可見格的請求模式：已顯示的格子不更換請求（更換會先清空畫面再重畫，造成閃白）。
 * 一旦升級為完整載入即維持；只取記憶體而落空的格子，減速後才升級。
 */
internal class ThumbCellState(override val key: Any? = null) : ThumbWaiter {
    private var loaded by mutableStateOf(false)
    private var failed by mutableStateOf(false)
    private var fullLoad = false

    /** 與 [loaded] 同值但不是 Compose 狀態：請求模式只須在取得名額時重算，圖片到達不得牽動重組 */
    private var displayed = false

    /** 縮圖已在記憶體且可以送出驗證：只需驗證後顯示，不占完整載入名額 */
    var cached by mutableStateOf(false)
        private set

    /** 記憶體有同版本的較小縮圖，可在大圖就緒前墊底 */
    var hasPreview = false

    /** 只在繪製階段讀取，圖片出現或更換時只重畫這一格，不重組也不重排 */
    var image by mutableStateOf<Painter?>(null)
    var preview by mutableStateOf<Painter?>(null)

    /** 停穩後依實際方框解碼的版本；就緒前維持 [image] */
    var sharp by mutableStateOf<Painter?>(null)

    /** 提升清晰度時才發現已撤權或改版：連同已顯示的大圖一併移除 */
    var denied by mutableStateOf(false)

    var upgrade: ThumbUpgrade? = null

    /** 大圖顯示後移除；大圖被拒絕或失敗時也移除，不留下未獲准的內容 */
    val showsPreview: Boolean get() = hasPreview && !loaded && !failed

    /** 只在取得名額時改變；載入完成不觸發格子重組 */
    val memoryOnly: Boolean get() = useMemoryOnly(!admitted)

    fun onFailed() {
        failed = true
    }

    /** 已取得 [VisibleThumbLimiter] 的完整載入名額 */
    var admitted by mutableStateOf(false)
        private set

    override fun onAdmit() {
        admitted = true
    }

    override fun onVerify() {
        cached = true
    }

    fun useMemoryOnly(fastScrolling: Boolean): Boolean {
        if (fullLoad) return false
        if (displayed) return true
        if (!fastScrolling) fullLoad = true
        return fastScrolling
    }

    fun onLoaded() {
        displayed = true
        loaded = true
    }
}

/**
 * 可見格完整載入的名額：每個時間窗只放行數格，且限制同時在途數，避免整屏同時查詢與解碼。
 * 先進先出，停留最久的格子優先；離屏的格子立即移出佇列並歸還名額。
 * 只決定「何時請求」，授權與內容版本驗證仍由請求本身執行。僅限主執行緒使用。
 */
internal class VisibleThumbLimiter(private val nanoTime: () -> Long = System::nanoTime) {
    private val waiting = LinkedHashSet<ThumbWaiter>()
    private val inFlight = HashSet<ThumbWaiter>()
    private var windowStartNs: Long? = null
    private var startedInWindow = 0
    private var perWindow = 4
    private var maxInFlight = 12

    /** 縮圖已在記憶體、但暫緩送出驗證的格子 */
    private val unverified = LinkedHashSet<ThumbWaiter>()
    private var verifiedInWindow = 0

    /** 快滑或拖曳中每窗的驗證上限 */
    private var verifyPerWindow = Int.MAX_VALUE

    /** 其餘時候每窗的驗證上限 */
    private var settledVerifyPerWindow = Int.MAX_VALUE

    /** 有可放行的格子時送出訊號；以 Channel 而非 Compose 狀態通知，避免觸發格子重組 */
    val wakeups = Channel<Unit>(Channel.CONFLATED)

    var allowed = true
        set(value) {
            field = value
            wake()
        }

    val hasWaiting: Boolean get() = waiting.isNotEmpty() || unverified.isNotEmpty()
    private val canAdmit: Boolean get() = allowed && waiting.isNotEmpty() && inFlight.size < maxInFlight
    val canDrain: Boolean get() = canAdmit || unverified.isNotEmpty()

    /** 每窗至少放行一整列；單欄為大圖，名額較少 */
    fun configure(columns: Int) {
        perWindow = if (columns == 1) 2 else maxOf(4, columns)
        maxInFlight = if (columns == 1) 4 else maxOf(12, columns * 2)
        val dense = columns >= DENSE_MIN_COLUMNS
        verifyPerWindow = if (dense) columns * 2 else Int.MAX_VALUE
        settledVerifyPerWindow = if (dense) columns * 6 else Int.MAX_VALUE
    }

    /**
     * 縮圖已在記憶體的格子進入畫面。每格驗證都是一個請求加一次資料庫查詢，密集欄數一幀可換掉
     * 上百格，因此每窗限量：快滑中兩列，暫緩期間離屏的格子就不必再驗證；減速或停下後六列，
     * 整屏約三幀補齊，不把上百個請求擠在連續滑動之間的同一幀。其餘欄數當下放行。
     */
    fun enterCached(cell: ThumbWaiter) {
        if (takeVerifySlot()) {
            cell.onVerify()
        } else {
            unverified += cell
            wake()
        }
    }

    /** 格子進入畫面；有名額時當下放行，不多繞一次只取記憶體的請求 */
    fun enter(cell: ThumbWaiter) {
        if (allowed && waiting.isEmpty() && takeSlot()) {
            start(cell)
        } else {
            waiting += cell
            wake()
        }
    }

    /** [visibleKeys] 為目前畫面內的項目；網格預先組合的鄰列須等畫面內的格子都放行後才輪到 */
    fun drain(visibleKeys: Set<Any>? = null) {
        while (canAdmit && takeSlot()) {
            val cell = nextOf(waiting, visibleKeys)
            waiting.remove(cell)
            start(cell)
        }
        while (unverified.isNotEmpty() && takeVerifySlot()) {
            val cell = nextOf(unverified, visibleKeys)
            unverified.remove(cell)
            cell.onVerify()
        }
    }

    private fun nextOf(cells: Set<ThumbWaiter>, visibleKeys: Set<Any>?): ThumbWaiter =
        visibleKeys?.let { keys -> cells.firstOrNull { it.key in keys } } ?: cells.first()

    /** 格子載入完成、失敗或離屏 */
    fun finish(cell: ThumbWaiter) {
        waiting.remove(cell)
        unverified.remove(cell)
        if (inFlight.remove(cell)) wake()
    }

    private fun start(cell: ThumbWaiter) {
        inFlight += cell
        cell.onAdmit()
    }

    private fun takeSlot(): Boolean {
        if (inFlight.size >= maxInFlight) return false
        refreshWindow()
        if (startedInWindow >= perWindow) return false
        startedInWindow++
        return true
    }

    private fun takeVerifySlot(): Boolean {
        refreshWindow()
        if (verifiedInWindow >= (if (allowed) settledVerifyPerWindow else verifyPerWindow)) return false
        verifiedInWindow++
        return true
    }

    private fun refreshWindow() {
        val now = nanoTime()
        val start = windowStartNs
        if (start == null || now - start >= WINDOW_NS) {
            windowStartNs = now
            startedInWindow = 0
            verifiedInWindow = 0
        }
    }

    private fun wake() {
        if (canDrain) wakeups.trySend(Unit)
    }

    private companion object {
        /** 略短於 60 Hz 一幀，避免幀時間抖動造成隔幀才放行 */
        const val WINDOW_NS = 15_000_000L
    }
}

/** 將格子的名額綁定組合生命週期；離屏、回收或組合中途放棄時都會歸還 */
internal class ThumbCellLease(
    private val limiter: VisibleThumbLimiter,
    private val visibleLoads: VisibleLoadTracker,
    key: Any? = null,
    isCached: () -> Boolean = { false },
    hasPreview: () -> Boolean = { false }
) : RememberObserver {
    val cell = ThumbCellState(key)
    private var released = false

    init {
        if (isCached()) {
            limiter.enterCached(cell)
        } else {
            cell.hasPreview = hasPreview()
            limiter.enter(cell)
        }
    }

    val onState: (AsyncImagePainter.State) -> Unit = { state ->
        when (state) {
            // 離屏後才送達的狀態不得留下「載入中」標記，否則預載會一直停用
            is AsyncImagePainter.State.Loading -> if (!released && !cell.memoryOnly) visibleLoads.onStart(cell)
            is AsyncImagePainter.State.Success -> {
                onLoaded()
                if (!released) cell.upgrade?.onShown(state.painter.intrinsicSize)
            }
            is AsyncImagePainter.State.Error -> onError(state.result.throwable)
            else -> visibleLoads.onFinish(cell)
        }
    }

    fun onLoaded() {
        cell.onLoaded()
        limiter.finish(cell)
        visibleLoads.onFinish(cell)
    }

    fun onError(error: Throwable) {
        visibleLoads.onFinish(cell)
        if (released) return
        if (cell.memoryOnly && error !is SecurityException) {
            // 查詢後、請求前快取剛好被淘汰：改排完整載入
            limiter.enter(cell)
        } else {
            limiter.finish(cell)
            cell.onFailed()
        }
    }

    override fun onRemembered() = Unit
    override fun onForgotten() = release()
    override fun onAbandoned() = release()

    private fun release() {
        released = true
        // 回收待用的格子仍持有這個狀態；清掉參照，才不會讓離屏點陣圖留在快取上限之外
        cell.image = null
        cell.preview = null
        cell.sharp = null
        cell.upgrade?.release()
        limiter.finish(cell)
        visibleLoads.onFinish(cell)
    }
}

/** 追蹤仍在載入的可見格；全部就緒前不新增預載，讓可見格優先 */
@Stable
internal class VisibleLoadTracker {
    private val pending = HashSet<Any>()
    var isIdle by mutableStateOf(true)
        private set

    fun onStart(token: Any) {
        pending += token
        isIdle = false
    }

    fun onFinish(token: Any) {
        if (pending.remove(token)) isIdle = pending.isEmpty()
    }
}

/** 預載視窗與前次相同時略過重算，避免每幀重查記憶體快取；取消預載後須 [reset] */
internal class PrefetchWindowGate {
    private data class Window(
        val state: TimelineLoadState,
        val first: Int,
        val last: Int,
        val direction: Int,
        val allowEnqueue: Boolean
    )

    private var previous: Window? = null

    /** 最近一次決定時手指正按著且尚未捲動；放手後須重新決定。開始捲動後的決定會清除 */
    var isHeldBack = false
        private set

    /** 可見格就緒且不在 [undecidedTouch]（按著但尚未捲動）期間才可新增預載 */
    fun allowEnqueue(visibleReady: Boolean, undecidedTouch: Boolean): Boolean {
        isHeldBack = undecidedTouch
        return visibleReady && !undecidedTouch
    }

    fun shouldUpdate(state: TimelineLoadState, first: Int, last: Int, direction: Int, allowEnqueue: Boolean): Boolean {
        val next = Window(state, first, last, direction, allowEnqueue)
        if (next == previous) return false
        previous = next
        return true
    }

    fun reset() {
        previous = null
        isHeldBack = false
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
    /** 單次請求的身分；同一鍵取消後重新排入時，用來分辨回呼屬於哪一次 */
    private class Ticket {
        var disposable: Disposable? = null
    }

    private val inFlight = LinkedHashMap<TimelinePrefetchKey, Ticket>()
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

    /**
     * 已取消的請求可能要等解碼或 IO 結束才真正退出並回呼；此時同一鍵或許已重新排入，
     * 過期回呼不得移除新請求，否則新請求會脫離追蹤、不受上限約束也無法取消。
     */
    private fun onFinished(key: TimelinePrefetchKey, ticket: Ticket, success: Boolean) {
        synchronized(lock) {
            if (inFlight[key] !== ticket) return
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
        val toDispose: List<Ticket>
        synchronized(lock) {
            toDispose = inFlight.values.toList()
            inFlight.clear()
        }
        for (t in toDispose) {
            runCatching { t.disposable?.dispose() }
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
        /** 可見格仍在載入時為 false：保留視窗內在途預載，但不新增 */
        allowEnqueue: Boolean = true,
        /** 查詢記憶體快取現況；完成紀錄不代表縮圖仍在快取中 */
        isInMemory: ((TimelinePrefetchKey) -> Boolean)? = null,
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
        val toDispose = ArrayList<Ticket>()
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
            if (allowEnqueue) for ((row, key) in desiredRows) {
                if (inFlight.size + toEnqueue.size >= budget) break
                val ready = isInMemory?.invoke(key) ?: (completed[key] == true)
                if (key !in inFlight && !ready) {
                    completed.remove(key)
                    toEnqueue.add(row to key)
                }
            }
        }
        for (t in toDispose) {
            runCatching { t.disposable?.dispose() }
            cancelledCounter.incrementAndGet()
        }

        // 2. 派發尚未在途且尚未完成之預載請求；先登記再派發，同步完成的回呼才對得上
        for ((row, key) in toEnqueue) {
            val ticket = Ticket()
            synchronized(lock) { inFlight[key] = ticket }
            ticket.disposable = enqueue(row, key) { success -> onFinished(key, ticket, success) }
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
