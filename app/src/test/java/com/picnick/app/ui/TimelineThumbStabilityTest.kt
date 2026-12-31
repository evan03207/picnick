package com.picnick.app.ui

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import coil.request.Disposable
import coil.request.ImageResult
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.DenseNodeGate
import com.picnick.app.ui.screens.DenseRowNodes
import com.picnick.app.ui.screens.DenseThumb
import com.picnick.app.ui.screens.PrefetchWindowGate
import com.picnick.app.ui.screens.ScrollDistanceTracker
import com.picnick.app.ui.screens.ThumbCellLease
import com.picnick.app.ui.screens.ThumbCellState
import com.picnick.app.ui.screens.TimelineGridItem
import com.picnick.app.ui.screens.TimelineLoadState
import com.picnick.app.ui.screens.TimelinePrefetchController
import com.picnick.app.ui.screens.TimelinePrefetchKey
import com.picnick.app.ui.screens.TimelineScrubberState
import com.picnick.app.ui.screens.TimelineVelocityStateMachine
import com.picnick.app.ui.screens.VisibleLoadTracker
import com.picnick.app.ui.screens.VisibleThumbLimiter
import com.picnick.app.ui.screens.awaitScrubHold
import com.picnick.app.ui.screens.isScrubTargetInPlace
import com.picnick.app.ui.screens.scrubTargetIndex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineThumbStabilityTest {
    private val viewport = 2400
    private val cell = 360

    /** 以 60 fps 等速捲動三欄網格；回傳（快滑幀數、狀態切換次數） */
    private fun scroll(viewportsPerSec: Float, frames: Int = 300, realPixels: Boolean = true): Pair<Int, Long> {
        var now = 1_000_000_000L
        val sm = TimelineVelocityStateMachine(nanoTimeProvider = { now })
        val tracker = ScrollDistanceTracker()
        var fast = 0
        for (i in 0 until frames) {
            now += 16_666_667L
            val y = (i * viewportsPerSec * viewport / 60f).toInt()
            val row = y / cell
            val offsets = (row..row + viewport / cell + 1)
                .flatMap { r -> (0..2).map { (r * 3 + it) as Any to r * cell - y } }.toMap()
            val moved = tracker.advance(offsets)
            val s = sm.onScrollSample(
                row * 3, y % cell, 21, 9000, 3, viewport, isScrollInProgress = true, isScrubbing = false,
                scrolledPx = if (realPixels) moved else null
            )
            if (s == TimelineLoadState.FAST_SCROLL) fast++
        }
        return fast to sm.transitionCount()
    }

    @Test
    fun slowAndMediumScrollAreNeverMistakenForFast() {
        assertEquals(0, scroll(0.5f).first)
        assertEquals(0, scroll(1.0f).first)
        assertEquals(1L, scroll(1.0f).second)
        assertTrue("對照：舊的索引估算在 1.0 會誤判", scroll(1.0f, realPixels = false).first > 0)
    }

    @Test
    fun fastFlingEntersFastQuicklyWithoutFlapping() {
        val (fast, transitions) = scroll(5f)
        assertTrue("fast=$fast", fast >= 295)
        assertTrue("transitions=$transitions", transitions <= 2)
    }

    /** 逐幀送入位移（px），回傳各幀狀態 */
    private fun drive(sm: TimelineVelocityStateMachine, tick: () -> Unit, deltas: List<Int>): List<TimelineLoadState> =
        deltas.map { px ->
            tick()
            sm.onScrollSample(30, 0, 21, 9000, 3, viewport, isScrollInProgress = true, isScrubbing = false, scrolledPx = px)
        }

    @Test
    fun quickReverseStaysFastButSustainedSlowScrollLoadsPromptly() {
        var now = 1_000_000_000L
        val sm = TimelineVelocityStateMachine(nanoTimeProvider = { now })
        val tick = { now += 16_666_667L }
        drive(sm, tick, List(20) { 200 })
        assertEquals(TimelineLoadState.FAST_SCROLL, sm.state)

        // 快滑中按停後立刻反向起步：起步幾幀很慢，不得觸發整屏完整載入
        now += 16_666_667L
        sm.onScrollSample(30, 0, 21, 9000, 3, viewport, isScrollInProgress = false, isScrubbing = false, scrolledPx = 0)
        val reverse = drive(sm, tick, listOf(-2, -6, -12, -80, -200, -200, -200))
        assertTrue("$reverse", reverse.all { it == TimelineLoadState.FAST_SCROLL })
        assertEquals(-1, sm.lastDirection)

        // 真正轉為慢滑：速度視窗加遲滯合計約 200 ms 內恢復載入
        val slow = drive(sm, tick, List(14) { -10 })
        assertEquals("$slow", TimelineLoadState.SLOW_BROWSE, slow.last())
    }

    @Test
    fun fingerHeldStillAfterFastScrollResumesLoading() {
        var now = 1_000_000_000L
        val sm = TimelineVelocityStateMachine(nanoTimeProvider = { now })
        drive(sm, { now += 16_666_667L }, List(20) { 200 })
        assertEquals(TimelineLoadState.FAST_SCROLL, sm.state)
        assertFalse(sm.onScrollStalled().memoryOnlyVisible)

        sm.onScrubbingChanged(isScrubbing = true, pendingScrubScrollApply = true)
        assertEquals("拖曳滑塊優先", TimelineLoadState.SCRUBBING, sm.onScrollStalled())
    }

    // 以下兩項直接寫入 Compose 狀態，須留在純 JVM 測試：若在 Robolectric 執行而未抽乾主執行緒，
    // 全程序共用的 Compose 排程器會遺失喚醒，使後續 UI 測試不再重組
    @Test
    fun onlyLatestScrubRequestClearsPending() {
        val s = TimelineScrubberState()
        s.submit(0.2f)
        val stale = s.request!!
        s.submit(0.2f)
        s.onApplied(stale)
        assertTrue("過期落點完成不得解除等待", s.pendingApply)
        s.onApplied(s.request!!)
        assertFalse(s.pendingApply)
    }

    /**
     * [queuedInput] 為計時到期後第 [inputFrame] 幀才處理到的輸入；[tickMs] 為每次讀取時鐘前進的時間
     */
    private fun holdResult(
        tickMs: Long,
        holdMs: Long,
        inputFrame: Int = 1,
        queuedInput: (TimelineScrubberState) -> Unit = {}
    ): Pair<Boolean, Long> {
        val s = TimelineScrubberState(MutableTransitionState(true))
        s.isScrubbing = true
        s.submit(0.3f)
        s.onApplied(s.request!!)
        var frame = 0
        val frames = object : MonotonicFrameClock {
            override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
                if (++frame == inputFrame) queuedInput(s)
                return onFrame(0L)
            }
        }
        var now = -tickMs
        val held = runBlocking(frames) {
            awaitScrubHold(s, s.request, holdMs) { now += tickMs; now }
        }
        return held to now
    }

    @Test
    fun scrubHoldRequiresInputClockAndUnchangedTarget() {
        assertTrue(holdResult(tickMs = 100, holdMs = 5).first)
        val (held, elapsed) = holdResult(tickMs = 2, holdMs = 8)
        assertTrue(held)
        assertEquals("計時器到期但事件時鐘未滿，須繼續等", 8L, elapsed)

        assertFalse("排隊中的新落點", holdResult(100, 5) { it.submit(0.4f) }.first)
        assertFalse("新落點已套用仍須重新計時", holdResult(100, 5) { it.submit(0.4f); it.onApplied(it.request!!) }.first)
        assertFalse("已放手", holdResult(100, 5) { it.isScrubbing = false }.first)
        assertFalse("到期後第 3 幀才處理到的移動", holdResult(100, 5, inputFrame = 3) { it.submit(0.4f) }.first)
    }

    /** 開始拖曳時的淡入期間不計入停住，即使時鐘早已超過門檻 */
    @Test
    fun scrubHoldDoesNotStartUntilThumbIsFullyShown() {
        val s = TimelineScrubberState()
        s.isScrubbing = true
        s.submit(0.3f)
        s.onApplied(s.request!!)
        var clockReads = 0
        val result = runBlocking {
            withTimeoutOrNull(100) { awaitScrubHold(s, s.request, 5) { clockReads++; clockReads * 100L } }
        }
        assertNull(result)
        assertEquals("淡入期間不得開始計時", 0, clockReads)
    }

    @Test
    fun scrubTargetIsBoundedAndRedundantJumpsAreSkipped() {
        assertNull(scrubTargetIndex(0.5f, 0, 0))
        assertEquals(0, scrubTargetIndex(0f, 600, 21))
        assertEquals(290, scrubTargetIndex(0.5f, 600, 21))
        assertEquals("拖到底必須指向最後一項", 599, scrubTargetIndex(1f, 600, 21))

        assertTrue(isScrubTargetInPlace(0, canScrollForward = true))
        assertTrue("已達底部", isScrubTargetInPlace(300, canScrollForward = false))
        assertFalse(isScrubTargetInPlace(300, canScrollForward = true))
        assertFalse("頂端僅部分可見仍須對齊", isScrubTargetInPlace(-50, canScrollForward = false))
        assertFalse(isScrubTargetInPlace(null, canScrollForward = false))
    }

    @Test
    fun prefetchGateSkipsUnchangedWindowUntilReset() {
        val gate = PrefetchWindowGate()
        fun ask(first: Int = 0, direction: Int = 1, idle: Boolean = true) =
            gate.shouldUpdate(TimelineLoadState.SLOW_BROWSE, first, first + 20, direction, idle)
        assertTrue(ask())
        assertFalse(ask())
        assertTrue("換列", ask(first = 3))
        assertTrue("反向", ask(first = 3, direction = -1))
        assertTrue("可見格忙碌", ask(first = 3, direction = -1, idle = false))
        assertTrue("可見格就緒", ask(first = 3, direction = -1))
        gate.reset()
        assertTrue("取消預載後同一視窗須重排", ask(first = 3, direction = -1))
    }

    /** 只有按著期間略過的預載才在放手後補上；一般滑動放手不得在慣性開頭另排一批 */
    @Test
    fun prefetchIsResumedOnReleaseOnlyWhenTouchHeldItBack() {
        val gate = PrefetchWindowGate()
        assertFalse("沒有觸控", gate.isHeldBack)
        assertTrue(gate.allowEnqueue(visibleReady = true, undecidedTouch = false))
        assertFalse(gate.isHeldBack)

        assertFalse("按著尚未捲動不得預載", gate.allowEnqueue(visibleReady = true, undecidedTouch = true))
        assertTrue("放手後須補上", gate.isHeldBack)
        assertTrue("開始捲動後依一般規則", gate.allowEnqueue(visibleReady = true, undecidedTouch = false))
        assertFalse("已捲動過，放手時不必再補", gate.isHeldBack)

        assertFalse(gate.allowEnqueue(visibleReady = false, undecidedTouch = true))
        assertTrue("可見格可能在放手前才就緒，仍須重新決定", gate.isHeldBack)
        gate.reset()
        assertFalse("快滑取消預載後不得補排", gate.isHeldBack)
    }

    @Test
    fun distanceTrackerIgnoresRowChangesAndReportsJumps() {
        val t = ScrollDistanceTracker()
        assertNull(t.advance(mapOf(0 to 0, 3 to 360)))
        assertEquals(350, t.advance(mapOf(0 to -350, 3 to 10)))
        assertEquals(20, t.advance(mapOf(3 to -10, 6 to 350)))
        assertEquals(-20, t.advance(mapOf(3 to 10, 6 to 370)))
        assertNull(t.advance(mapOf(90 to 0)))
    }

    @Test
    fun displayedCellNeverSwapsItsRequest() {
        val hit = ThumbCellState()
        assertTrue(hit.useMemoryOnly(true))
        hit.onLoaded()
        assertTrue("命中後減速不換請求", hit.useMemoryOnly(false))

        val miss = ThumbCellState()
        assertTrue(miss.useMemoryOnly(true))
        assertFalse("落空者減速後升級", miss.useMemoryOnly(false))
        assertFalse("升級後再加速不降級", miss.useMemoryOnly(true))
    }

    @Test
    fun visibleLoadsResumeAsSoonAsScrollSlowsOrStops() {
        var now = 1_000_000_000L
        val sm = TimelineVelocityStateMachine(nanoTimeProvider = { now })
        val tick = { now += 16_666_667L }
        assertTrue("初次進頁", sm.visibleLoadsAllowed)
        drive(sm, tick, List(20) { 200 })
        assertFalse("快滑中", sm.visibleLoadsAllowed)

        // 停下當幀即可補載，不等停穩延遲
        tick()
        sm.onScrollSample(30, 0, 21, 9000, 3, viewport, isScrollInProgress = false, isScrubbing = false, scrolledPx = 0)
        assertTrue(sm.visibleLoadsAllowed)

        // 反向慢速起步仍可補載，但預載維持停用；加速後再次關閉
        drive(sm, tick, listOf(-2))
        assertEquals(TimelineLoadState.FAST_SCROLL, sm.state)
        assertTrue(sm.visibleLoadsAllowed)
        drive(sm, tick, List(8) { -200 })
        assertFalse(sm.visibleLoadsAllowed)

        sm.onScrubbingChanged(isScrubbing = true, pendingScrubScrollApply = true)
        assertFalse("拖曳滑塊中", sm.visibleLoadsAllowed)
        sm.onScrubbingChanged(isScrubbing = false)
        assertTrue("放開滑塊", sm.visibleLoadsAllowed)
    }

    @Test
    fun visibleLoadsArePacedLongestWaitingFirstAndDropOffscreenCells() {
        var now = 1_000_000_000L
        val limiter = VisibleThumbLimiter { now }
        limiter.configure(3)
        limiter.allowed = false
        val cells = List(21) { ThumbCellState() }
        cells.forEach(limiter::enter)
        assertEquals("快滑中不放行", 0, cells.count { it.admitted })

        cells[1].let(limiter::finish) // 離屏
        limiter.allowed = true
        limiter.drain()
        limiter.drain()
        assertEquals("同一幀只放行 4 格，停留最久者優先", listOf(0, 2, 3, 4), cells.indices.filter { cells[it].admitted })

        repeat(5) { now += 16_666_667L; limiter.drain() }
        assertEquals("在途上限 12", 12, cells.count { it.admitted })
        assertFalse(limiter.canDrain)

        // 完成或離屏歸還名額後才繼續
        cells[0].let(limiter::finish)
        cells[2].let(limiter::finish)
        now += 16_666_667L
        limiter.drain()
        assertEquals(14, cells.count { it.admitted })
        assertFalse("離屏格子不得再載入", cells[1].admitted)

        // 其餘全數完成後佇列必須清空，不留永久灰格
        repeat(10) {
            cells.filter { it.admitted }.forEach(limiter::finish)
            now += 16_666_667L
            limiter.drain()
        }
        assertEquals(20, cells.count { it.admitted })
        assertFalse(limiter.hasWaiting)
    }

    @Test
    fun slowScrollAdmitsAWholeRowImmediately() {
        for (columns in 2..8) {
            val limiter = VisibleThumbLimiter { 1_000_000_000L }
            limiter.configure(columns)
            val row = List(columns) { ThumbCellState() }
            row.forEach(limiter::enter)
            assertTrue("$columns 欄", row.all { it.admitted })
        }
    }

    @Test
    fun forgottenOrAbandonedCellReturnsItsSlot() {
        val limiter = VisibleThumbLimiter { 1_000_000_000L }
        limiter.configure(1)
        val loads = VisibleLoadTracker()
        val leases = List(3) { ThumbCellLease(limiter, loads) }
        assertTrue(leases[0].cell.admitted)
        assertTrue(limiter.hasWaiting)
        loads.onStart(leases[0].cell)
        leases[0].onForgotten()
        leases[2].onAbandoned()
        assertTrue(loads.isIdle)
        assertFalse(limiter.hasWaiting)
    }

    @Test
    fun visibleCellsAreAdmittedBeforePrecomposedOnes() {
        val limiter = VisibleThumbLimiter { 1_000_000_000L }
        limiter.configure(3)
        limiter.allowed = false
        val cells = List(8) { ThumbCellState("photo_$it") }
        cells.forEach(limiter::enter)
        limiter.allowed = true
        // 0..2 為先組合但不在畫面內的鄰列
        limiter.drain((3..7).mapTo(HashSet<Any>()) { "photo_$it" })
        assertEquals(listOf(3, 4, 5, 6), cells.indices.filter { cells[it].admitted })
    }

    @Test
    fun cachedCellTakesNoSlotAndRequeuesOnlyWhenEvicted() {
        val limiter = VisibleThumbLimiter { 1_000_000_000L }
        limiter.configure(3)
        val loads = VisibleLoadTracker()
        val cached = List(30) { ThumbCellLease(limiter, loads, key = it, isCached = { true }) }
        assertTrue("已在記憶體的格子只需驗證，不占名額", cached.none { it.cell.admitted })
        assertFalse(limiter.hasWaiting)

        cached[0].onLoaded()
        assertTrue(cached[0].cell.memoryOnly)
        cached[1].onError(MemoryOnlyCacheMissException())
        assertTrue("快取剛被淘汰須改走完整載入", cached[1].cell.admitted)
        assertFalse(cached[1].cell.memoryOnly)

        // 權限或版本被拒：不得重試，也不得留在佇列
        cached[2].onError(SecurityException("denied"))
        assertFalse(cached[2].cell.admitted)
        // 離屏後才送達的錯誤不得再占名額
        cached[3].onForgotten()
        cached[3].onError(MemoryOnlyCacheMissException())
        assertFalse(cached[3].cell.admitted)
        assertFalse(limiter.hasWaiting)
    }

    /** QA-50：8 欄快滑時已快取縮圖的驗證每窗限量，離屏者不驗證；減速後一次補齊 */
    @Test
    fun denseFastScrollPacesCachedVerificationAndCatchesUpAtOnce() {
        var now = 1_000_000_000L
        val limiter = VisibleThumbLimiter { now }
        limiter.configure(8)
        limiter.allowed = false
        val leases = List(40) { ThumbCellLease(limiter, VisibleLoadTracker(), key = it, isCached = { true }) }
        fun verified() = leases.indices.filter { leases[it].cell.cached }
        assertEquals("當幀即放行兩列", (0..15).toList(), verified())
        limiter.drain()
        assertEquals("同一窗不得超量", 16, verified().size)

        leases[16].onForgotten() // 等待期間已離屏
        now += 16_666_667L
        limiter.drain()
        assertEquals((0..15) + (17..32), verified())

        limiter.allowed = true
        assertTrue(limiter.canDrain)
        limiter.drain()
        assertEquals("減速後同一幀補齊其餘畫面內的格子", (0..39) - 16, verified())
        assertFalse(limiter.hasWaiting)
        assertTrue("驗證不占完整載入名額", leases.none { it.cell.admitted })
    }

    @Test
    fun cachedVerificationIsNotPacedInOrdinaryColumnsOrSlowScroll() {
        for ((columns, allowed) in listOf(3 to false, 5 to false, 8 to true)) {
            val limiter = VisibleThumbLimiter { 1_000_000_000L }
            limiter.configure(columns)
            limiter.allowed = allowed
            val leases = List(40) { ThumbCellLease(limiter, VisibleLoadTracker(), isCached = { true }) }
            assertTrue("$columns 欄", leases.all { it.cell.cached })
            assertFalse(limiter.hasWaiting)
        }
    }

    @Test
    fun previewIsRemovedOnceFullImageLoadsOrIsDenied() {
        val loads = VisibleLoadTracker()
        fun lease() = ThumbCellLease(VisibleThumbLimiter { 1L }, loads, hasPreview = { true })
        assertTrue(lease().cell.showsPreview)
        assertFalse(lease().also { it.onLoaded() }.cell.showsPreview)
        assertFalse(lease().also { it.onError(SecurityException("denied")) }.cell.showsPreview)
        assertFalse(ThumbCellLease(VisibleThumbLimiter { 1L }, loads).cell.showsPreview)
    }

    /** 重用池會保留整屏離屏格子；其圖片參照須立即釋放，否則點陣圖會留在記憶體快取上限之外 */
    @Test
    fun recycledCellDropsItsPainters() {
        val lease = ThumbCellLease(VisibleThumbLimiter { 1L }, VisibleLoadTracker(), hasPreview = { true })
        lease.cell.image = ColorPainter(Color.Red)
        lease.cell.preview = ColorPainter(Color.Red)
        lease.onForgotten()
        assertNull(lease.cell.image)
        assertNull(lease.cell.preview)
    }

    /** 記錄 [DenseThumb] 送出的請求，由測試決定何時回覆 */
    private class DenseLoads {
        class Sent(val memoryOnly: Boolean, val reply: (Result<Painter>) -> Unit, val handle: Handle)
        val sent = mutableListOf<Sent>()
        val tracker = VisibleLoadTracker()
        val limiter = VisibleThumbLimiter { 1_000_000_000L }.apply { configure(8) }

        fun thumb(cached: Boolean) = DenseThumb("row", limiter, tracker, cached) { memoryOnly, onResult ->
            Handle().also { sent += Sent(memoryOnly, onResult, it) }
        }
    }

    @Test
    fun denseThumbShowsOnlyVerifiedResultAndFallsBackOnMiss() {
        val loads = DenseLoads()
        val thumb = loads.thumb(cached = true)
        assertTrue("組合尚未套用前不得送出請求", loads.sent.isEmpty())
        thumb.onRemembered()
        assertEquals(listOf(true), loads.sent.map { it.memoryOnly })
        assertNull("驗證完成前不得顯示", thumb.image)
        assertTrue("驗證不算載入中", loads.tracker.isIdle)

        // 快取剛被淘汰：改走完整載入，占名額並計入載入中
        loads.sent[0].reply(Result.failure(MemoryOnlyCacheMissException()))
        assertEquals(listOf(true, false), loads.sent.map { it.memoryOnly })
        assertFalse(loads.tracker.isIdle)
        loads.sent[1].reply(Result.success(ColorPainter(Color.Red)))
        assertTrue(thumb.image != null)
        assertTrue(loads.tracker.isIdle)
        assertFalse(loads.limiter.hasWaiting)
    }

    @Test
    fun deniedDenseThumbIsNeitherShownNorRetried() {
        val loads = DenseLoads()
        val thumb = loads.thumb(cached = true).also { it.onRemembered() }
        loads.sent.single().reply(Result.failure(SecurityException("denied")))
        assertNull(thumb.image)
        assertEquals(1, loads.sent.size)
        assertFalse(loads.limiter.hasWaiting)
    }

    @Test
    fun recycledDenseThumbCancelsAndIgnoresLateResult() {
        val loads = DenseLoads()
        val thumb = loads.thumb(cached = false).also { it.onRemembered() }
        assertFalse(loads.sent.single().memoryOnly)
        thumb.onForgotten()
        assertTrue(loads.sent.single().handle.isDisposed)
        assertTrue(loads.tracker.isIdle)
        loads.sent.single().reply(Result.success(ColorPainter(Color.Red)))
        assertNull("離屏後才送達的圖片不得留住", thumb.image)

        // 同一窗的名額已用完，最後一張仍在排隊；全部離屏後不得留在佇列
        val others = List(8) { loads.thumb(cached = false).also { t -> t.onRemembered() } }
        assertTrue(loads.limiter.hasWaiting)
        others.forEach { it.onForgotten() }
        assertFalse(loads.limiter.hasWaiting)
        assertTrue(loads.tracker.isIdle)
        loads.limiter.allowed = false
        val abandoned = loads.thumb(cached = false)
        assertTrue(loads.limiter.hasWaiting)
        abandoned.onAbandoned()
        assertFalse("組合中途放棄不得留在佇列", loads.limiter.hasWaiting)
    }

    @Test
    fun denseNodesAreBuiltAFewRowsAtATimeAndSkipRecycledRows() {
        val gate = DenseNodeGate()
        val rows = List(10) { DenseRowNodes(gate).also { row -> row.onRemembered() } }
        assertTrue("停穩前不建立", rows.none { it.ready })
        rows[1].onForgotten()
        gate.buildNext()
        assertEquals(listOf(0, 2, 3, 4), rows.indices.filter { rows[it].ready })
        repeat(3) { gate.buildNext() }
        assertEquals((0..9) - 1, rows.indices.filter { rows[it].ready })
    }

    /** 沒有無障礙服務時每幀只補一列，依序補完 */
    @Test
    fun denseNodesCanBeBuiltOneRowAtATime() {
        val gate = DenseNodeGate()
        val rows = List(3) { DenseRowNodes(gate).also { row -> row.onRemembered() } }
        for (built in 1..3) {
            gate.buildNext(rows = 1)
            assertEquals((0 until built).toList(), rows.indices.filter { rows[it].ready })
        }
    }

    private class Handle : Disposable {
        override var isDisposed = false
        override val job: Deferred<ImageResult> = CompletableDeferred()
        override fun dispose() { isDisposed = true }
    }

    private val items = (1L..60L).map {
        TimelineGridItem.Photo("photo_$it", TimelinePhotoRow(it, "content://x/$it", "$it", 0L, false, 1, 1), 2026, 12)
    }

    @Test
    fun evictedThumbnailsArePrefetchedAgainAndCachedOnesSkipped() {
        val controller = TimelinePrefetchController()
        val memory = HashSet<TimelinePrefetchKey>()
        fun update(): Int {
            var n = 0
            controller.updateWindow(TimelineLoadState.SETTLED, items, 0, 11, 1, 256, isInMemory = { it in memory }) { _, key, done ->
                n++; memory += key; done(true); Handle()
            }
            return n
        }
        assertEquals(14, update())
        assertEquals(0, update())
        memory.clear()
        assertEquals("快取被淘汰後必須重新預載", 14, update())
    }

    /** 已取消的請求較晚才退出：其回呼不得讓同鍵的新請求脫離追蹤 */
    @Test
    fun lateCallbackOfCancelledPrefetchKeepsItsReplacementTracked() {
        val controller = TimelinePrefetchController()
        val handles = mutableListOf<Handle>()
        val callbacks = mutableListOf<(Boolean) -> Unit>()
        fun update() = controller.updateWindow(TimelineLoadState.SETTLED, items, 0, 11, 1, 256) { _, _, done ->
            callbacks += done
            Handle().also { handles += it }
        }
        update()
        controller.disposeAll()
        assertTrue(handles.all { it.isDisposed })
        update()
        assertEquals(28, handles.size)

        callbacks.take(14).forEach { it(false) }
        assertEquals("新請求仍須計入上限", 14, controller.activeCount())
        update()
        assertEquals("不得重複排入", 28, handles.size)
        controller.disposeAll()
        assertTrue("新請求仍須可取消", handles.all { it.isDisposed })
    }

    @Test
    fun prefetchWaitsForVisibleCells() {
        val tracker = VisibleLoadTracker()
        val controller = TimelinePrefetchController()
        fun update() = controller.updateWindow(
            TimelineLoadState.SETTLED, items, 0, 11, 1, 256, allowEnqueue = tracker.isIdle
        ) { _, _, _ -> Handle() }
        tracker.onStart("a"); tracker.onStart("b")
        update()
        assertEquals(0, controller.activeCount())
        tracker.onFinish("a"); tracker.onFinish("a")
        assertFalse(tracker.isIdle)
        tracker.onFinish("b")
        update()
        assertEquals(14, controller.activeCount())
        tracker.onStart("c")
        update()
        assertEquals("視窗內在途預載保留", 14, controller.activeCount())
    }
}
