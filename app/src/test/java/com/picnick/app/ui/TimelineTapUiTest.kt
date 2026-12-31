package com.picnick.app.ui

import android.app.Application
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.GESTURE_LOG_TAG
import com.picnick.app.ui.screens.TimelineGestureOutcome
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.screens.TimelineScreen
import com.picnick.app.ui.screens.timelineGestureOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.util.concurrent.TimeUnit

/** 第十輪快滑誤入詳情：主執行緒繁忙時 MOVE 可能未送達，只剩相距甚遠的 DOWN 與 UP */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class TimelineTapUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())

    /** 主動送出快照通知，不依賴同一 JVM 前面測試留下的全域 Compose 排程狀態 */
    private fun idleFrame() {
        Snapshot.sendApplyNotifications()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }

    private fun pump(times: Int) = repeat(times) { idleFrame(); Thread.sleep(2) }

    /** 分組快取為全程序共用，各例自行建立；改名等內容變更的正確性由 TimelineGroupCacheTest 把關 */
    @Before
    @After
    fun clearGroupCache() = TimelineGroupCache.clear()

    @Test
    fun swipeWithoutDeliveredMovesDoesNotOpenPhoto() {
        val photos = (1L..200L).map { id ->
            TimelinePhotoRow(
                mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id",
                dateTakenMillis = 1_700_000_000_000L - id, isFavorite = false, width = 100, height = 100
            )
        }
        var opened = 0
        var lastOpenedId = -1L
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val a = controller.get()
        a.setContent { TimelineScreen(photos = photos, onPhotoClick = { id, _ -> opened++; lastOpenedId = id }) }
        try {
            awaitGrid(a)

            // 位移 755 px 且不送 MOVE：DOWN 確實落在照片上，否則不開啟並不能證明滑動被拒絕
            val (_, swipeStart) = photoCenterNear(a, Offset(350f, 1000f))
            val swipeEnd = Offset(swipeStart.x, swipeStart.y - 755f)
            assertTrue("滑動終點須在畫面內：$swipeEnd", swipeEnd.y > 0f)
            touch(a, MotionEvent.ACTION_DOWN, swipeStart.x, swipeStart.y)
            touch(a, MotionEvent.ACTION_UP, swipeEnd.x, swipeEnd.y)
            pump(20)
            assertEquals("位移 755 px 不是點擊", 0, opened)
            // 只有 DOWN 與 UP 也是使用者的滑動：不開照片，但網格須跟著捲動
            wakeUntil(a, "漏送 MOVE 的滑動應捲動網格") { firstFullyVisible(a) > 1L }

            // 水平滑動不捲網格
            wake(a)
            val settled = visiblePhotos(a)
            touch(a, MotionEvent.ACTION_DOWN, 200f, 1000f)
            touch(a, MotionEvent.ACTION_UP, 700f, 1100f)
            pump(60)
            wake(a)
            assertEquals("網格不得移動", settled, visiblePhotos(a))
            assertEquals(0, opened)

            // 手指輕微晃動仍是點擊；滑動後重新量測位置
            val (tapId, tap) = photoCenterNear(a, Offset(250f, 1000f))
            touch(a, MotionEvent.ACTION_DOWN, tap.x, tap.y)
            touch(a, MotionEvent.ACTION_UP, tap.x + 4f, tap.y + 3f)
            pump(20)
            assertEquals("輕微晃動應開啟照片 $tapId（觸點 $tap）；${describe(a)}", 1, opened)
            assertEquals("應開啟手指下的照片", tapId, lastOpenedId)
        } finally {
            controller.pause().stop().destroy()
            // Compose 的主執行緒排程器為全程序共用；抽乾待處理的幀，避免影響後續測試
            pump(20)
        }
    }

    /** Debug 記錄須分得出點按、正常滑動、漏送 MOVE 的補捲與橫滑；未開啟時不輸出，也不得帶出照片資訊 */
    @Test
    fun gestureLogTellsTapScrollAndCatchUpApart() {
        val photos = (1L..200L).map { id ->
            TimelinePhotoRow(
                // 檔名以容易辨認的數字代替，供下方確認記錄中沒有出現
                mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "${987_654_000L + id}",
                dateTakenMillis = 1_700_000_000_000L - id, isFavorite = false, width = 100, height = 100
            )
        }
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val a = controller.get()
        a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
        fun logs() = ShadowLog.getLogsForTag(GESTURE_LOG_TAG).map { it.msg }.filter { it.startsWith("gesture ") }

        /** 送出一次手勢並回傳它的記錄；等待期間不送觸控，以免中止捲動 */
        fun logOf(gesture: () -> Unit): String {
            val before = logs().size
            gesture()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (logs().size == before && System.nanoTime() < deadline) pump(5)
            return logs().drop(before).single()
        }
        try {
            wakeUntil(a, "網格應排版完成") { visiblePhotos(a).size >= 9 }
            assertTrue("未開啟時不得輸出", logs().isEmpty())
            ShadowLog.setLoggable(GESTURE_LOG_TAG, Log.DEBUG)

            val caughtUp = logOf {
                touch(a, MotionEvent.ACTION_DOWN, 350f, 1500f)
                touch(a, MotionEvent.ACTION_UP, 350f, 745f)
            }
            assertTrue(caughtUp, caughtUp.startsWith("gesture CATCH_UP travel=755px moves=0 "))
            assertTrue(caughtUp, caughtUp.endsWith("ready=true"))

            val scrolled = logOf {
                touch(a, MotionEvent.ACTION_DOWN, 350f, 1500f)
                for (i in 1..8) touch(a, MotionEvent.ACTION_MOVE, 350f, 1500f - 80f * i)
                touch(a, MotionEvent.ACTION_UP, 350f, 860f)
            }
            assertTrue(scrolled, scrolled.startsWith("gesture SCROLL travel=640px moves=8 "))

            val tapped = logOf {
                touch(a, MotionEvent.ACTION_DOWN, 350f, 1000f)
                touch(a, MotionEvent.ACTION_UP, 353f, 1002f)
            }
            assertTrue(tapped, tapped.startsWith("gesture TAP "))

            val sideways = logOf {
                touch(a, MotionEvent.ACTION_DOWN, 200f, 1000f)
                touch(a, MotionEvent.ACTION_UP, 700f, 1050f)
            }
            assertTrue(sideways, sideways.startsWith("gesture NOT_SCROLLABLE "))
            assertTrue("不得記錄照片資訊", logs().none { "987654" in it || "content:" in it })
        } finally {
            controller.pause().stop().destroy()
            pump(20)
        }
    }

    /** 垂直滑動而網格沒動才算落空；到底、橫滑、點按都不是，補捲時網格仍空則仍是落空 */
    @Test
    fun missedSwipeIsDistinguishedFromGesturesThatCannotScroll() {
        fun outcome(
            travel: Float = 700f, vertical: Boolean = true, moved: Boolean = false, atEdge: Boolean = false,
            caughtUp: Boolean = false
        ) = timelineGestureOutcome(travel, 20f, vertical, moved, atEdge, caughtUp)
        assertEquals(TimelineGestureOutcome.MISSED, outcome())
        assertEquals(TimelineGestureOutcome.MISSED, outcome(caughtUp = true))
        assertEquals(TimelineGestureOutcome.CATCH_UP, outcome(caughtUp = true, moved = true))
        assertEquals(TimelineGestureOutcome.SCROLL, outcome(moved = true))
        assertEquals(TimelineGestureOutcome.NOT_SCROLLABLE, outcome(atEdge = true))
        assertEquals(TimelineGestureOutcome.NOT_SCROLLABLE, outcome(vertical = false))
        assertEquals("按停慣性滑行也是點按", TimelineGestureOutcome.TAP, outcome(travel = 5f, moved = true))
    }

    /** Robolectric 只在有輸入時排版；以立即取消的觸控喚醒，直到照片實際排出且位置連續兩次相同 */
    private fun awaitGrid(a: ComponentActivity) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        var previous = emptyMap<Long, Rect>()
        while (true) {
            touch(a, MotionEvent.ACTION_DOWN, 5f, 5f)
            touch(a, MotionEvent.ACTION_CANCEL, 5f, 5f)
            pump(5)
            val current = visiblePhotos(a)
            if (1L in current && current.size >= 9 && current == previous) return
            if (System.nanoTime() >= deadline) throw AssertionError("網格未在期限內排版完成；${describe(a)}")
            previous = current
        }
    }

    private fun wake(a: ComponentActivity) {
        touch(a, MotionEvent.ACTION_DOWN, 5f, 5f)
        touch(a, MotionEvent.ACTION_CANCEL, 5f, 5f)
        pump(5)
    }

    /** 等待期間不送觸控，否則按下會中止捲動動畫；動畫跑完才喚醒排版 */
    private fun wakeUntil(a: ComponentActivity, step: String, condition: () -> Boolean) {
        pump(60)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() >= deadline) throw AssertionError("$step；${describe(a)}")
            wake(a)
        }
    }

    private fun firstFullyVisible(a: ComponentActivity): Long =
        visiblePhotos(a).filterValues { it.height > 300f }.keys.minOrNull() ?: -1L

    /** 最接近 [target] 的照片及其實測中心；並確認該點只落在這張照片內 */
    private fun photoCenterNear(a: ComponentActivity, target: Offset): Pair<Long, Offset> {
        val visible = visiblePhotos(a)
        val nearest = visible.entries.minByOrNull { (it.value.center - target).getDistance() }
            ?: throw AssertionError("畫面上沒有照片；${describe(a)}")
        val center = nearest.value.center
        assertEquals(
            "觸點 $center 必須落在照片 ${nearest.key} 內；${describe(a)}",
            listOf(nearest.key),
            visible.filterValues { it.contains(center) }.keys.toList()
        )
        return nearest.key to center
    }

    private fun describe(a: ComponentActivity): String {
        val visible = visiblePhotos(a)
        val decor = a.window.decorView
        return "可見照片=${visible.keys.minOrNull()}..${visible.keys.maxOrNull()}（${visible.size} 張），視窗=${decor.width}x${decor.height}"
    }

    /** 畫面內的照片（contentDescription 即 mediaId）與其視窗座標 */
    private fun visiblePhotos(a: ComponentActivity): Map<Long, Rect> {
        val out = LinkedHashMap<Long, Rect>()
        fun walk(node: SemanticsNode) {
            val id = node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.toLongOrNull()
            val bounds = node.boundsInWindow
            if (id != null && bounds.width > 0f && bounds.height > 0f) out[id] = bounds
            node.children.forEach { walk(it) }
        }
        fun visit(view: View) {
            if (view is RootForTest) walk(view.semanticsOwner.unmergedRootSemanticsNode)
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(a.window.decorView)
        return out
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
