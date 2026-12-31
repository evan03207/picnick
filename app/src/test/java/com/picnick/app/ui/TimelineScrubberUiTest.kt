package com.picnick.app.ui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.SCRUB_THUMB_TAG
import com.picnick.app.ui.screens.SCRUB_TRACK_TAG
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.screens.TimelineScreen
import com.picnick.app.ui.screens.YEAR_MARKS_TAG
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** F-005：拖曳日期滑塊不得連帶重組整個時間軸，且放手後必須落在最後位置 */
@OptIn(InternalComposeTracingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class TimelineScrubberUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())

    /**
     * Compose 的全域快照通知由全程序共用的協程送出；其他測試結束時若遺失它的喚醒，
     * 之後狀態變更便不再通知。此處比照 Compose 測試框架主動送出，不依賴前面測試留下的狀態。
     */
    private fun idleFrame() {
        Snapshot.sendApplyNotifications()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }

    private fun pump(times: Int) = repeat(times) { idleFrame(); Thread.sleep(2) }

    private class ScreenTracer : CompositionTracer {
        var enabled = true
        var screenCompositions = 0
        /** 滑塊層內握把的組合次數；畫面上其他 Surface（如欄數膠囊）不計 */
        var thumbs = 0
        private val open = ArrayDeque<String>()
        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
            if (info.startsWith("com.picnick.app.ui.screens.TimelineScreen (")) screenCompositions++
            if (info.startsWith("androidx.compose.material3.Surface (") &&
                open.any { it.startsWith("com.picnick.app.ui.screens.TimelineScrubberOverlay (") }
            ) thumbs++
            open.addLast(info)
        }
        override fun traceEventEnd() { open.removeLastOrNull() }
        override fun isTraceInProgress(): Boolean = enabled
    }

    @Test
    fun scrubbingDoesNotRecomposeScreenAndLandsOnLastPosition() {
        TimelineGroupCache.clear()
        val photos = (1L..600L).map { id ->
            TimelinePhotoRow(
                mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id",
                dateTakenMillis = 1_700_000_000_000L - id * 86_400_000L / 10, isFavorite = false, width = 100, height = 100
            )
        }
        val opened = mutableListOf<Long>()
        val tracer = ScreenTracer()
        Composer.setTracer(tracer)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val a = controller.get()
        a.setContent { TimelineScreen(photos = photos, onPhotoClick = { id, _ -> opened += id }) }
        try {
            // Robolectric 只在有輸入時排版，逐次喚醒直到網格與軌道都實際排出
            await(a, "網格與滑塊軌道應排版完成", wake = { wake(a) }) {
                firstId(a) == 1L && (trackBounds(a)?.height ?: 0f) > 500f
            }
            wake(a)
            pump(10)
            assertTrue("追蹤器須確實收到重組事件", tracer.screenCompositions > 0)
            tracer.screenCompositions = 0

            val track = trackBounds(a)!!
            val x = track.center.x
            var y = track.top + track.height * 0.1f
            fun dragTo(target: Float, steps: Int) {
                val from = y
                for (i in 1..steps) {
                    y = from + (target - from) * i / steps
                    touch(a, MotionEvent.ACTION_MOVE, x, y)
                    Thread.sleep(4)
                }
            }
            // 手指按住時以 1px 抖動維持輸入，落點不變
            var jitter = 1f
            val hold = { jitter = -jitter; touch(a, MotionEvent.ACTION_MOVE, x, y + jitter) }

            touch(a, MotionEvent.ACTION_DOWN, x, y)
            dragTo(track.top + track.height * 0.6f, steps = 10)
            await(a, "往下拖到六成：手勢應到達軌道且網格跟上", wake = hold) { firstId(a) in 300L..400L }

            dragTo(track.top + track.height * 0.2f, steps = 8)
            await(a, "快速反向到兩成：網格應跟回", wake = hold) { firstId(a) in 60L..160L }

            // 拖到底後立刻放手，中間不等待：最後落點不得因限頻而遺失
            dragTo(track.bottom + 20f, steps = 16)
            touch(a, MotionEvent.ACTION_UP, x, y)
            await(a, "放手後應套用最後落點並到達底部", wake = { wake(a) }) { 600L in visiblePhotos(a) }

            assertTrue("拖曳期間整頁重組 ${tracer.screenCompositions} 次", tracer.screenCompositions <= 2)
            assertEquals("拖曳不得開啟照片", emptyList<Long>(), opened)

            pump(20)
            assertTrue("落底後不得再移動；${describe(a)}", 600L in visiblePhotos(a))
            val (id, bounds) = visiblePhotos(a).entries
                .filter { it.value.center.x < track.left / 2f }
                .minByOrNull { abs(it.value.center.y - 1000f) }!!
            touch(a, MotionEvent.ACTION_DOWN, bounds.center.x, bounds.center.y)
            touch(a, MotionEvent.ACTION_UP, bounds.center.x, bounds.center.y)
            pump(20)
            assertEquals("拖曳後一般點按仍應開啟手指下的照片；${describe(a)}", listOf(id), opened)
            assertTrue("應落在底部附近，實際 ${opened.single()}", opened.single() >= 550L)
        } finally {
            tracer.enabled = false
            controller.pause().stop().destroy()
            // Compose 的主執行緒排程器為全程序共用；抽乾待處理的幀，避免影響同一 JVM 的後續測試
            pump(20)
        }
    }

    /** 每天 10 張（全在同一年），或每 [perYear] 張換一年 */
    private fun rows(count: Long, perYear: Long? = null) = (1L..count).map { id ->
        val stepMs = if (perYear == null) 8_640_000L else 365L * 86_400_000L / perYear
        TimelinePhotoRow(
            mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id",
            dateTakenMillis = 1_700_000_000_000L - id * stepMs, isFavorite = false, width = 100, height = 100
        )
    }

    private fun withTimeline(photos: List<TimelinePhotoRow>, block: (ComponentActivity, opened: List<Long>) -> Unit) {
        TimelineGroupCache.clear()
        val opened = mutableListOf<Long>()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val a = controller.get()
        a.setContent { TimelineScreen(photos = photos, onPhotoClick = { id, _ -> opened += id }) }
        try {
            await(a, "網格與滑塊軌道應排版完成", wake = { wake(a) }) {
                firstId(a) == 1L && (trackBounds(a)?.height ?: 0f) > 500f
            }
            block(a, opened)
        } finally {
            controller.pause().stop().destroy()
            pump(20)
        }
    }

    private fun tagged(a: ComponentActivity, tag: String): Rect? =
        nodes(a).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }?.boundsInWindow

    private fun thumbTop(a: ComponentActivity): Float =
        tagged(a, SCRUB_THUMB_TAG)?.takeIf { it.height > 0f }?.top ?: throw AssertionError("捲動時應顯示握把；${describe(a)}")

    /** 由畫面頂端照片推算握把應在的位置；600 張、3 欄、一屏約 18 張 */
    private fun assertThumbMatchesGrid(a: ComponentActivity, step: String) {
        val track = trackBounds(a)!!
        val thumb = tagged(a, SCRUB_THUMB_TAG)!!
        val expected = track.top + (track.height - thumb.height) * ((firstId(a) - 1) / 585f).coerceAtMost(1f)
        assertTrue("$step：握把 ${thumb.top}，依網格應約 $expected；${describe(a)}", abs(thumb.top - expected) <= 40f)
    }

    /** 由 [from] 起手，每步 [step] px 拖動網格共 [times] 次，回傳各步握把位置；不放手 */
    private fun dragGrid(a: ComponentActivity, from: Float, step: Float, times: Int): List<Float> {
        touch(a, MotionEvent.ACTION_DOWN, 300f, from)
        val tops = mutableListOf<Float>()
        for (i in 1..times) {
            gridY = from + step * i
            touch(a, MotionEvent.ACTION_MOVE, 300f, gridY)
            // 越過觸控門檻且滑塊開始淡入後才有握把
            if (i > 8) tops += thumbTop(a)
        }
        return tops
    }

    private var gridY = 0f

    /** QA-49：手指直接捲動網格時，握把須逐步跟著移動，含列內位移、反向與慣性，且不重組整頁 */
    @Test
    fun thumbFollowsGridDragReverseAndFling() {
        val tracer = ScreenTracer()
        Composer.setTracer(tracer)
        try {
            withTimeline(rows(600)) { a, opened ->
                pump(10)
                tracer.screenCompositions = 0

                // 不到一列（約 360px）的位移也要反映
                val small = dragGrid(a, from = 2000f, step = -12f, times = 16)
                assertTrue("第一列仍在畫面內", 1L in visiblePhotos(a))
                assertTrue("列內位移：$small", small.last() - small.first() >= 1f)

                // 同一次手勢繼續往下捲
                val down = (1..20).map { gridY -= 60f; touch(a, MotionEvent.ACTION_MOVE, 300f, gridY); thumbTop(a) }
                assertTrue("往下捲時不得倒退：$down", down.zipWithNext().all { (x, y) -> y >= x })
                assertTrue("往下捲：$down", down.last() - down.first() > 15f)
                val up = (1..12).map { gridY += 60f; touch(a, MotionEvent.ACTION_MOVE, 300f, gridY); thumbTop(a) }
                assertTrue("反向時不得前進：$up", up.drop(1).zipWithNext().all { (x, y) -> y <= x })
                assertTrue("反向：$up", up.last() < up.first())
                touch(a, MotionEvent.ACTION_CANCEL, 300f, gridY)

                // 快速甩動後放手，慣性期間不再有任何觸控
                dragGrid(a, from = 2100f, step = -90f, times = 14)
                val released = firstId(a)
                val atRelease = thumbTop(a)
                touch(a, MotionEvent.ACTION_UP, 300f, gridY)
                var previous = -1L
                var quiet = 0
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (quiet < 4 && System.nanoTime() < deadline) {
                    pump(4)
                    val now = firstId(a)
                    quiet = if (now == previous) quiet + 1 else 0
                    previous = now
                }
                wake(a)
                assertTrue("應有慣性捲動：放手時 $released，停下時 ${firstId(a)}", firstId(a) > released)
                assertTrue("慣性期間握把須跟上", thumbTop(a) > atRelease)
                assertThumbMatchesGrid(a, "慣性停止")

                assertTrue("捲動期間整頁重組 ${tracer.screenCompositions} 次", tracer.screenCompositions <= 2)
                assertEquals("捲動不得開啟照片", emptyList<Long>(), opened)
            }
        } finally {
            tracer.enabled = false
        }
    }

    /** QA-49：拖完滑塊改用手指捲網格，握把須立即改跟網格，不得停在最後的手指位置；首尾須貼齊 */
    @Test
    fun thumbFollowsGridAfterScrubbingAndReachesBothEnds() = withTimeline(rows(600)) { a, _ ->
        fun scrubTo(fraction: Float) {
            val track = trackBounds(a)!!
            val x = track.center.x
            val target = track.top + track.height * fraction
            touch(a, MotionEvent.ACTION_DOWN, x, track.center.y)
            for (i in 1..8) touch(a, MotionEvent.ACTION_MOVE, x, track.center.y + (target - track.center.y) * i / 8f)
            touch(a, MotionEvent.ACTION_UP, x, target)
        }

        scrubTo(0.7f)
        await(a, "滑塊拖到七成", wake = { wake(a) }) { firstId(a) in 370L..450L }
        assertThumbMatchesGrid(a, "放手後")

        val before = firstId(a)
        val tops = dragGrid(a, from = 2000f, step = -60f, times = 25)
        assertTrue("網格應往下捲", firstId(a) > before)
        assertTrue("握把應跟著網格：$tops", tops.last() - tops.first() > 15f)
        assertThumbMatchesGrid(a, "拖完滑塊後捲動網格")
        touch(a, MotionEvent.ACTION_CANCEL, 300f, gridY)

        scrubTo(1.02f)
        await(a, "拖到底", wake = { wake(a) }) { 600L in visiblePhotos(a) }
        assertEquals("底端貼齊軌道", trackBounds(a)!!.bottom, tagged(a, SCRUB_THUMB_TAG)!!.bottom, 2f)
        scrubTo(-0.02f)
        await(a, "拖到頂", wake = { wake(a) }) { 1L in visiblePhotos(a) }
        assertEquals("頂端貼齊軌道", trackBounds(a)!!.top, thumbTop(a), 2f)
    }

    /** F-080：跨年份才顯示刻度，且刻度區不得攔截捲動與點擊 */
    @Test
    fun yearMarksAppearForSeveralYearsAndLetTouchesThrough() = withTimeline(rows(600, perYear = 150)) { a, opened ->
        // 軌道左側、年份文字所在的位置
        val x = trackBounds(a)!!.left - 12f
        touch(a, MotionEvent.ACTION_DOWN, x, 2000f)
        for (i in 1..20) touch(a, MotionEvent.ACTION_MOVE, x, 2000f - 60f * i)
        val marks = tagged(a, YEAR_MARKS_TAG)
        assertTrue("應顯示年份刻度", marks != null && marks.height > 500f)
        assertTrue("觸控點須在刻度範圍內才有意義：$marks", marks!!.left < x && x < marks.right)
        assertTrue("在刻度上仍是一般捲動；${describe(a)}", firstId(a) in 4L..40L)
        touch(a, MotionEvent.ACTION_CANCEL, x, 800f)
        pump(5)

        val (id, bounds) = visiblePhotos(a).entries.first { (_, b) -> b.height > 300f && x > b.left && x < b.right }
        touch(a, MotionEvent.ACTION_DOWN, x, bounds.center.y)
        touch(a, MotionEvent.ACTION_UP, x, bounds.center.y)
        pump(10)
        assertEquals("在刻度上點擊仍開啟下方照片", listOf(id), opened)
    }

    @Test
    fun singleYearShowsNoYearMarks() = withTimeline(rows(600)) { a, _ ->
        dragGrid(a, from = 2000f, step = -60f, times = 15)
        assertTrue("握把已顯示", tagged(a, SCRUB_THUMB_TAG) != null)
        assertEquals("只有一年時不顯示刻度", null, tagged(a, YEAR_MARKS_TAG))
        touch(a, MotionEvent.ACTION_CANCEL, 300f, gridY)
    }

    private fun spoken(a: ComponentActivity, tag: String): Rect? =
        nodes(a, spoken = true).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == tag }?.boundsInWindow

    private fun bubble(a: ComponentActivity): Rect? = nodes(a, spoken = true).firstOrNull { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.any { Regex("\\d+ 年 \\d+ 月").matches(it.text) } == true &&
            node.boundsInWindow.left > 600f && node.boundsInWindow.right < (trackBounds(a)?.left ?: 0f)
    }?.boundsInWindow

    /** 進場後與淡出後再滑，都不得在起滑時重新建立滑塊；看不見時不得留在語意樹，也不得攔截點擊 */
    @Test
    fun hiddenScrubberIsReadyBeforeSwipeButInvisibleToTouchAndAccessibility() {
        val tracer = ScreenTracer()
        Composer.setTracer(tracer)
        try {
            withTimeline(rows(600, perYear = 150)) { a, opened ->
                fun assertHidden(step: String) {
                    assertEquals("$step：握把", null, spoken(a, SCRUB_THUMB_TAG))
                    assertEquals("$step：年份刻度", null, spoken(a, YEAR_MARKS_TAG))
                    assertEquals("$step：氣泡", null, bubble(a))
                }
                pump(20)
                assertTrue("追蹤器須收到滑塊的建立", tracer.thumbs > 0)
                var shownBubble = Rect.Zero
                for (round in listOf("進場後", "淡出後")) {
                    assertHidden(round)
                    tracer.thumbs = 0
                    dragGrid(a, from = 2000f, step = -60f, times = 15)
                    // 只容許切換顯示、淡入開始與結束各更新一次
                    assertTrue("${round}起滑時握把重做 ${tracer.thumbs} 次", tracer.thumbs <= 3)
                    assertTrue("${round}捲動時應顯示握把", spoken(a, SCRUB_THUMB_TAG) != null)
                    shownBubble = bubble(a) ?: throw AssertionError("${round}捲動時應顯示年月氣泡")
                    touch(a, MotionEvent.ACTION_CANCEL, 300f, gridY)
                    await(a, "${round}停止後應淡出", wake = { pump(10) }) { spoken(a, SCRUB_THUMB_TAG) == null }
                    pump(30)
                }
                assertHidden("淡出後")

                val at = shownBubble.center
                val id = visiblePhotos(a).entries.first { it.value.contains(at) }.key
                touch(a, MotionEvent.ACTION_DOWN, at.x, at.y)
                touch(a, MotionEvent.ACTION_UP, at.x, at.y)
                pump(10)
                assertEquals("隱藏的氣泡不得擋住照片", listOf(id), opened)

                val before = firstId(a)
                val track = trackBounds(a)!!
                touch(a, MotionEvent.ACTION_DOWN, track.center.x, track.bottom - 50f)
                touch(a, MotionEvent.ACTION_UP, track.center.x, track.bottom - 50f)
                pump(30)
                wake(a)
                assertEquals("滑塊隱藏時點軌道不得跳轉", before, firstId(a))
            }
        } finally {
            tracer.enabled = false
        }
    }

    /** 限時等待畫面到達預期狀態；逾時以實際軌道座標與可見照片回報停在哪一步 */
    private fun await(a: ComponentActivity, step: String, wake: () -> Unit, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() >= deadline) throw AssertionError("$step；${describe(a)}")
            wake()
            pump(3)
        }
    }

    private fun describe(a: ComponentActivity): String {
        val ids = visiblePhotos(a).keys
        val decor = a.window.decorView
        return "軌道=${trackBounds(a)}，可見照片=${ids.minOrNull()}..${ids.maxOrNull()}（${ids.size} 張），視窗=${decor.width}x${decor.height}"
    }

    /** [spoken] 為 true 時略過已清除語意的內容，與朗讀工具所見相同；未合併的樹仍會列出它們 */
    private fun nodes(a: ComponentActivity, spoken: Boolean = false): List<SemanticsNode> {
        val out = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        fun visit(view: View) {
            if (view is RootForTest) {
                walk(view.semanticsOwner.run { if (spoken) rootSemanticsNode else unmergedRootSemanticsNode })
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(a.window.decorView)
        return out
    }

    private fun trackBounds(a: ComponentActivity): Rect? =
        nodes(a).firstOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == SCRUB_TRACK_TAG }?.boundsInWindow

    /** 畫面內的照片（contentDescription 即 mediaId）與其視窗座標 */
    private fun visiblePhotos(a: ComponentActivity): Map<Long, Rect> = nodes(a).mapNotNull { node ->
        val id = node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.toLongOrNull()
        val bounds = node.boundsInWindow
        if (id != null && bounds.width > 0f && bounds.height > 0f) id to bounds else null
    }.toMap()

    private fun firstId(a: ComponentActivity): Long = visiblePhotos(a).keys.minOrNull() ?: -1L

    /** 以立即取消的觸控觸發排版，不構成點按或捲動 */
    private fun wake(a: ComponentActivity) {
        touch(a, MotionEvent.ACTION_DOWN, 5f, 5f)
        touch(a, MotionEvent.ACTION_CANCEL, 5f, 5f)
    }

    private var downTime = 0L
    private fun touch(a: ComponentActivity, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val e = MotionEvent.obtain(downTime, now, action, x, y, 0)
        a.window.decorView.dispatchTouchEvent(e)
        e.recycle()
        idleFrame()
    }
}
