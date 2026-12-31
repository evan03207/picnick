package com.picnick.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * 讓測試照片可以真的解碼，避免「重試」按鈕出現在畫面中央干擾手勢。
 * 每次開檔都給新的記憶體串流，讀取本身不會拋例外；先解回一次，確認假圖完整。
 */
internal fun registerTestPhotos(context: Context, ids: LongRange) {
    val bytes = ByteArrayOutputStream().also {
        val written = Bitmap.createBitmap(300, 400, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it)
        check(written) { "測試假圖壓縮失敗" }
    }.toByteArray()
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    check(decoded != null && decoded.width == 300 && decoded.height == 400) { "測試假圖無法完整解碼（${bytes.size} bytes）" }
    for (id in ids) {
        Shadows.shadowOf(context.contentResolver)
            .registerInputStreamSupplier(Uri.parse("content://media/external/images/media/$id")) { bytes.inputStream() }
    }
}

/** 推進主執行緒直到 [condition] 成立，逾時即失敗；不碰畫面，Activity 銷毀後也能用 */
internal fun pumpMainLooperUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { "等待逾時：$what" }
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        Thread.sleep(1)
    }
}

/** 等 Job 與所有子協程真正結束。收尾要回主執行緒執行，直接阻塞 join 會死結，因此先推進再 join */
internal fun Job.joinWhilePumping(what: String) {
    pumpMainLooperUntil(what) { isCompleted }
    runBlocking { join() }
}

/** 以真實 MotionEvent 驅動畫面、以語意樹讀取結果的測試輔助；每個 MOVE 間隔 16 ms */
internal class ViewerTouchDriver(private val activity: ComponentActivity) {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())
    private var downTime = 0L

    fun pump(frames: Int) = repeat(frames) {
        loop.idleFor(16, TimeUnit.MILLISECONDS)
        Thread.sleep(1)
    }

    fun waitUntil(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (!condition()) {
            check(System.nanoTime() < end) { "等待逾時：$what；畫面文字=${texts()}" }
            relayout()
            pump(2)
        }
    }

    /** Robolectric 換畫面後要有一次輸入才會重新排版；以立即取消的觸控喚醒，不觸發任何手勢 */
    fun relayout() {
        send(MotionEvent.ACTION_DOWN, 2f to 2f)
        send(MotionEvent.ACTION_CANCEL, 2f to 2f)
    }

    fun wake() {
        pump(20)
        relayout()
        pump(20)
    }

    fun send(action: Int, vararg points: Pair<Float, Float>) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val props = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f }
        }
        val e = MotionEvent.obtain(
            downTime, now, action, points.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0
        )
        activity.window.decorView.dispatchTouchEvent(e)
        e.recycle()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }

    /** [pxPerMove] 小於觸控門檻（320 dpi 為 16 px）才是一般手指速度 */
    fun swipe(from: Pair<Float, Float>, to: Pair<Float, Float>, pxPerMove: Float = 11f, settleFrames: Int = 50) {
        val dx = to.first - from.first
        val dy = to.second - from.second
        val steps = (maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) / pxPerMove).toInt().coerceAtLeast(1)
        send(MotionEvent.ACTION_DOWN, from)
        for (i in 1..steps) send(MotionEvent.ACTION_MOVE, from.first + dx * i / steps to from.second + dy * i / steps)
        send(MotionEvent.ACTION_UP, to)
        pump(settleFrames)
    }

    fun swipeLeft(px: Float = 11f) = swipe(610f to 640f, 110f to 640f, px)
    fun swipeRight(px: Float = 11f) = swipe(110f to 640f, 610f to 640f, px)

    fun doubleTap(x: Float, y: Float) {
        repeat(2) {
            send(MotionEvent.ACTION_DOWN, x to y)
            send(MotionEvent.ACTION_UP, x to y)
            pump(4)
        }
        pump(40)
    }

    /** Compose 等待雙擊的逾時走真實時鐘，虛擬時間推進不了 */
    fun settleTap() {
        pump(5)
        Thread.sleep(400)
        pump(40)
    }

    /** 上滑開啟資訊頁，確認後關閉 */
    fun openAndCloseInfo() {
        swipe(360f to 800f, 360f to 400f)
        val dialog = ShadowDialog.getLatestDialog()
        check(dialog != null && dialog.isShowing) { "上滑應開啟資訊頁" }
        (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed()
        val end = System.nanoTime() + 5_000_000_000
        while (dialog.isShowing && System.nanoTime() < end) pump(5)
        check(!dialog.isShowing) { "資訊頁應可關閉" }
        pump(20)
    }

    /** 以 (x,y) 為中心，兩指半距由 from 變為 to */
    fun pinch(x: Float, y: Float, from: Float, to: Float, liftOther: Boolean = true) {
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        send(MotionEvent.ACTION_DOWN, x - from to y)
        send(MotionEvent.ACTION_POINTER_DOWN or second, x - from to y, x + from to y)
        for (i in 1..16) {
            val r = from + (to - from) * i / 16f
            send(MotionEvent.ACTION_MOVE, x - r to y, x + r to y)
        }
        send(MotionEvent.ACTION_POINTER_UP or second, x - to to y, x + to to y)
        if (liftOther) send(MotionEvent.ACTION_UP, x - to to y)
        pump(40)
    }

    private fun roots(v: View): List<RootForTest> =
        (if (v is RootForTest) listOf(v) else emptyList()) +
            if (v is ViewGroup) (0 until v.childCount).flatMap { roots(v.getChildAt(it)) } else emptyList()

    private fun walk(node: SemanticsNode, ancestors: List<SemanticsNode> = emptyList()): Sequence<List<SemanticsNode>> =
        sequence {
            val path = ancestors + node
            yield(path)
            for (child in node.children) yieldAll(walk(child, path))
        }

    private fun paths(): List<List<SemanticsNode>> =
        roots(activity.window.decorView).flatMap { walk(it.semanticsOwner.unmergedRootSemanticsNode).toList() }

    private fun SemanticsNode.labels(): List<String> =
        config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
            config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    fun texts(): List<String> = paths().flatMap { it.last().labels() }

    fun has(label: String): Boolean = texts().any { it == label }

    fun boundsOf(label: String): List<Rect> =
        paths().map { it.last() }.filter { label in it.labels() }.map { it.boundsInRoot }

    /** 只含實際排入畫面的文字；仍保留在記憶體但未放置的頁面（例如隱藏中的時間軸）不算 */
    fun placedTexts(): List<String> =
        paths().map { it.last() }.filter { it.layoutInfo.isPlaced }.flatMap { it.labels() }

    /** 同 [click]，但不會點到未放置頁面中的同名元件 */
    fun clickPlaced(label: String) {
        val action = paths().filter { it.last().layoutInfo.isPlaced && label in it.last().labels() }
            .firstNotNullOfOrNull { path ->
                path.lastOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null }
                    ?.config?.getOrNull(SemanticsActions.OnClick)?.action
            }
        checkNotNull(action) { "畫面上找不到可點擊的「$label」；畫面文字=${placedTexts()}" }.invoke()
        wake()
    }

    /** 直向捲動清單中的一格；座標皆為視窗座標，[visible] 已扣除被清單裁切的部分 */
    private class ListCell(
        val label: String,
        val center: Offset,
        val visible: Rect,
        val viewport: Rect,
        val coveredBy: List<String>
    ) {
        val isTappable get() = visible.contains(center) && coveredBy.isEmpty()
        val distance get() = (center - viewport.center).getDistance()
        override fun toString() = "$label center=$center visible=$visible coveredBy=$coveredBy"
    }

    private fun SemanticsNode.isClickable() = config.getOrNull(SemanticsActions.OnClick) != null

    private fun listCells(accept: (String) -> Boolean): List<ListCell> {
        val placed = paths().filter { it.last().layoutInfo.isPlaced }
        val clickables = placed.filter { it.last().isClickable() }
        return placed.mapNotNull { path ->
            val node = path.last()
            val label = node.labels().firstOrNull(accept) ?: return@mapNotNull null
            val list = path.lastOrNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
                ?: return@mapNotNull null
            val owner = path.lastOrNull { it.isClickable() } ?: return@mapNotNull null
            val center = node.positionInWindow + Offset(node.size.width / 2f, node.size.height / 2f)
            // 格子自己、外層與內層的可點擊元件不算遮擋
            val ownIds = path.map { it.id }.toSet()
            val coveredBy = clickables.filter { other ->
                other.last().id !in ownIds && other.none { it.id == owner.id } && other.last().boundsInWindow.contains(center)
            }.map { other -> "${other.last().labels()} ${other.last().boundsInWindow}" }
            ListCell(label, center, node.boundsInWindow, list.boundsInWindow, coveredBy)
        }
    }

    /** 名稱符合 [accept] 的格子所在清單，目前在視窗中的可見範圍 */
    fun listViewport(accept: (String) -> Boolean): Rect =
        checkNotNull(listCells(accept).firstOrNull()) { "畫面上沒有符合的格子；${screenInfo()}" }.viewport

    /**
     * 以真實觸控點按清單中最靠近可見範圍中央的格子並回傳其名稱。
     * 只選中心點確實露出且未被其他可點擊元件蓋住的格子，與欄數、格子大小及螢幕尺寸無關。
     */
    fun tapMostCentral(accept: (String) -> Boolean): String {
        val cells = listCells(accept)
        val cell = checkNotNull(cells.filter { it.isTappable }.minByOrNull { it.distance }) {
            "沒有可點按的格子；清單可見範圍=${cells.firstOrNull()?.viewport}；各格=$cells；${screenInfo()}"
        }
        send(MotionEvent.ACTION_DOWN, cell.center.x to cell.center.y)
        send(MotionEvent.ACTION_UP, cell.center.x to cell.center.y)
        wake()
        return cell.label
    }

    private fun screenInfo(): String =
        activity.window.decorView.let { "視窗=${it.width}x${it.height}；畫面文字=${placedTexts()}" }

    /** 大圖 [name] 未經裁切的左上角與目前倍率；[boundsOf] 會被畫面裁切，看不出放大後的平移 */
    fun imageFrame(name: String): Pair<Offset, Float> {
        val image = paths().map { it.last() }.firstOrNull {
            name in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        val coordinates = checkNotNull(image) { "找不到大圖 $name；畫面文字=${texts()}" }.layoutInfo.coordinates
        val width = coordinates.size.width.toFloat()
        val origin = coordinates.localToRoot(Offset.Zero)
        return origin to (coordinates.localToRoot(Offset(width, 0f)).x - origin.x) / width
    }

    /** 觸發含有 [label] 的可點擊元件 */
    fun click(label: String) {
        val action = paths().filter { label in it.last().labels() }.firstNotNullOfOrNull { path ->
            path.lastOrNull { it.config.getOrNull(SemanticsActions.OnClick) != null }
                ?.config?.getOrNull(SemanticsActions.OnClick)?.action
        }
        checkNotNull(action) { "找不到可點擊的「$label」；畫面文字=${texts()}" }.invoke()
        wake()
    }

    /** 詳情頁標題列的頁碼，例如 5 / 10；未開啟詳情頁時為 null */
    fun pageLabel(): String? = texts().firstOrNull { PAGE.matches(it) }
    fun page(): Int? = pageLabel()?.substringBefore(" /")?.toInt()

    private companion object {
        val PAGE = Regex("\\d+ / \\d+")
    }
}
