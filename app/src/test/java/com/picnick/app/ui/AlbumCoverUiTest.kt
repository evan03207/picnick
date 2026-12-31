package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.CachePolicy
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.data.local.BucketCount
import com.picnick.app.data.local.CategoryCount
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.data.local.SourceCount
import com.picnick.app.domain.EventCapsule
import com.picnick.app.ui.screens.AlbumsScreen
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit

/** F-085：相簿封面以顏色編碼 mediaId，直接讀畫面像素分辨低清（藍 128）與高清（藍 64） */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class AlbumCoverUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())

    private fun idleFrame() {
        Snapshot.sendApplyNotifications()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }

    private fun pump(times: Int) = repeat(times) { idleFrame(); Thread.sleep(3) }

    private fun uri(id: Int) = "content://media/external/images/media/$id"

    private class Covers(private val ctx: Application) : Interceptor {
        val open = CompletableDeferred<Unit>()
        val active = mutableListOf<Int>()
        val started = mutableListOf<Int>()
        var peak = 0

        /** 低清圖須等放行才完成的封面 */
        val slowLowRes = mutableMapOf<Int, CompletableDeferred<Unit>>()

        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val request = chain.request
            val id = MediaStoreThumbFetcher.extractMediaIdFromData(request.data)!!.toInt()
            val sharp = request.memoryCachePolicy == CachePolicy.DISABLED
            if (sharp) {
                started += id
                active += id
                peak = maxOf(peak, active.size)
                try {
                    open.await()
                } finally {
                    active -= id
                }
            } else {
                slowLowRes[id]?.await()
            }
            val bmp = if (sharp) Bitmap.createBitmap(800, 800, Bitmap.Config.ARGB_8888)
            else Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.rgb(id, 255 - id, if (sharp) 64 else 128))
            return SuccessResult(BitmapDrawable(ctx.resources, bmp), request, DataSource.DISK)
        }
    }

    private inner class Session(val activity: ComponentActivity, val covers: Covers) {
        val opened = mutableListOf<String>()

        /** 以語意樹尋找並點擊文字或圖示說明 */
        val ui = ViewerTouchDriver(activity)
        var revoked = false
        var sources by mutableStateOf(
            PhotoSourceType.entries.mapIndexed { i, type -> SourceCount(type.key, 5, uri(10 + i)) }
        )

        /** 畫面上各封面的中心點；[blue] 為 128 時是低清，64 時是高清 */
        fun shown(blue: Int): Map<Int, Offset> {
            val v = activity.window.decorView
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(b))
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            val points = HashMap<Int, MutableList<Offset>>()
            for (y in 0 until b.height step 6) for (x in 0 until b.width step 6) {
                val c = px[y * b.width + x]
                val id = Color.red(c)
                if (Color.blue(c) == blue && id in 1..60 && id + Color.green(c) == 255) {
                    points.getOrPut(id) { mutableListOf() } += Offset(x.toFloat(), y.toFloat())
                }
            }
            b.recycle()
            return points.filterValues { it.size >= 20 }.mapValues { (_, at) ->
                Offset(at.map { it.x }.average().toFloat(), at.map { it.y }.average().toFloat())
            }
        }

        fun await(step: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!condition()) {
                if (System.nanoTime() >= deadline) {
                    throw AssertionError("$step；低清=${shown(128).keys}，高清=${shown(64).keys}，載入中=${covers.active}")
                }
                touch(MotionEvent.ACTION_DOWN, 2f, 2f)
                touch(MotionEvent.ACTION_CANCEL, 2f, 2f)
                pump(3)
            }
        }

        fun tap(at: Offset) {
            touch(MotionEvent.ACTION_DOWN, at.x, at.y)
            touch(MotionEvent.ACTION_UP, at.x, at.y)
            pump(10)
        }

        private var downTime = 0L
        fun touch(action: Int, x: Float, y: Float) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) downTime = now
            val e = MotionEvent.obtain(downTime, now, action, x, y, 0)
            activity.window.decorView.dispatchTouchEvent(e)
            e.recycle()
            idleFrame()
        }
    }

    private fun albums(block: Session.() -> Unit) {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val covers = Covers(ctx)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val session = Session(controller.get(), covers)
        Coil.setImageLoader(
            ImageLoader.Builder(ctx).allowHardware(false).components {
                add(
                    VisibilityGuardInterceptor(
                        ctx, { !session.revoked }, { id -> PhotoVisibilityStamp(id, !session.revoked, 1L, 1L) }
                    )
                )
                add(covers)
            }.build()
        )
        val capsule = EventCapsule(
            eventKey = "event", title = "聚餐", isCustomNamed = false, startMillis = 0L, endMillis = 1L,
            dateLabel = "2026", locationLabel = null, photoCount = 9, coverUri = uri(1), coverUris = listOf(uri(1), uri(2), uri(3))
        )
        val categories = (20..27).map { CategoryCount("category_$it", 3, uri(it)) }
        val buckets = (40..47).map { BucketCount("bucket_$it", 3, uri(it)) }
        controller.get().setContent {
            AlbumsScreen(
                eventCapsules = listOf(capsule),
                categories = categories,
                sourceCounts = session.sources,
                smartAlbums = emptyList(),
                buckets = buckets,
                onEventCapsuleClick = { session.opened += it.eventKey },
                onRenameEventCapsule = { _, _ -> session.opened += "rename" },
                onCategoryClick = { key, _ -> session.opened += key },
                onSourceTypeClick = { session.opened += it.key },
                onSmartAlbumClick = {},
                onSaveSmartAlbum = { _, _, _, _, _, _, _, _, _ -> },
                onDeleteSmartAlbum = {},
                onBucketClick = { session.opened += it }
            )
        }
        try {
            session.block()
        } finally {
            controller.pause().stop().destroy()
            pump(20)
            Coil.setImageLoader(ImageLoader(ctx))
        }
    }

    /** 拼貼的一大兩小、來源三格與主題分類前兩格，起始畫面必定完整可見 */
    private val alwaysVisible = setOf(1, 2, 3, 10, 11, 12, 20, 21)

    @Test
    fun everyCoverIsLowResFirstThenSharpensInPlaceAndOpensItsOwnAlbum() = albums {
        await("低清封面應先全部顯示") { shown(128).keys.containsAll(alwaysVisible) }
        await("停穩後應開始載入高清") { covers.active.size == 2 }
        pump(10)
        assertTrue("載入期間仍顯示低清", shown(128).keys.containsAll(alwaysVisible))

        // 捲動即取消，低清不受影響
        touch(MotionEvent.ACTION_DOWN, 540f, 1500f)
        for (i in 1..5) touch(MotionEvent.ACTION_MOVE, 540f, 1500f - 20f * i)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (covers.active.isNotEmpty() && System.nanoTime() < deadline) pump(3)
        assertTrue("捲動應取消高清載入", covers.active.isEmpty())
        assertTrue("取消後仍為低清", shown(128).keys.containsAll(alwaysVisible))
        touch(MotionEvent.ACTION_MOVE, 540f, 1500f)
        touch(MotionEvent.ACTION_CANCEL, 540f, 1500f)

        covers.open.complete(Unit)
        await("所有可見封面應換成高清，含拼貼小格") {
            val low = shown(128).keys
            val high = shown(64).keys
            assertTrue("換圖途中不得空白：低清=$low，高清=$high", (low + high).containsAll(alwaysVisible))
            high.containsAll(alwaysVisible) && low.isEmpty()
        }
        assertTrue("同時最多兩張，實際 ${covers.peak}", covers.peak <= 2)
        assertFalse("畫面外的封面不得載入高清：${covers.started}", 27 in covers.started || 47 in covers.started)

        var at = shown(64)
        val expected = mapOf(
            1 to "event", 3 to "event", 10 to "camera", 11 to "downloaded", 12 to "screenshot",
            20 to "category_20", 21 to "category_21"
        )
        for ((id, album) in expected) {
            opened.clear()
            tap(at.getValue(id))
            // 下載與截圖可能先進入虛擬子相簿，點「全部」才回呼；其餘封面一律須直接回呼
            val viaSubAlbum = id in setOf(11, 12) && opened.isEmpty()
            if (viaSubAlbum) {
                await("封面 $id 未直接回呼時須進入含「全部」的子相簿") { ui.has("全部") }
                assertTrue("點「全部」之前不得回呼：$opened", opened.isEmpty())
                ui.click("全部")
            }
            assertEquals("點擊封面 $id", listOf(album), opened)
            if (viaSubAlbum) {
                ui.click("返回相簿")
                await("返回後封面應恢復清晰") {
                    !ui.has("返回相簿") && shown(64).keys.containsAll(alwaysVisible) && shown(128).isEmpty()
                }
                assertEquals("返回不得再次回呼", listOf(album), opened)
                // 返回後版面可能不同，重新取得位置再點下一張
                at = shown(64)
            }
        }
    }

    @Test
    fun revokedCoversLoseTheirLowResInsteadOfSharpening() = albums {
        await("停穩後應開始載入高清") { shown(128).keys.containsAll(alwaysVisible) && covers.active.size == 2 }
        // 低清已顯示、高清解碼中才撤權：解碼完成後的再次驗證須擋下，其餘封面在請求時即被擋下
        revoked = true
        covers.open.complete(Unit)
        await("撤權後封面應移除") {
            assertTrue("撤權後不得顯示高清", shown(64).isEmpty())
            shown(128).isEmpty()
        }
    }

    @Test
    fun replacedCoverNeverKeepsThePreviousPhoto() = albums {
        covers.open.complete(Unit)
        await("原封面應已清晰") { 10 in shown(64).keys }
        sources = sources.map { if (it.sourceType == PhotoSourceType.CAMERA.key) it.copy(coverUri = uri(30)) else it }
        await("應換成新封面") { 30 in shown(128).keys + shown(64).keys }
        assertFalse("不得殘留前一張", 10 in shown(128).keys + shown(64).keys)
        await("新封面也應提升清晰度") { 30 in shown(64).keys }
        assertTrue("其他封面不受影響", shown(64).keys.containsAll(listOf(11, 12)))
    }

    /** 索引期間封面陸續更換：不得取消其他封面進行中的高清載入，否則整頁會一直停在低清 */
    @Test
    fun coverReplacedDuringIndexingDoesNotRestartOtherSharpening() = albums {
        await("停穩後應開始載入高清") { shown(128).keys.containsAll(alwaysVisible) && covers.active.size == 2 }
        val running = covers.active.toSet()
        val started = covers.started.toList()
        val replaced = (10..12).first { it !in running }
        val newLowRes = CompletableDeferred<Unit>()
        covers.slowLowRes[30] = newLowRes

        sources = sources.map { if (it.coverUri == uri(replaced)) it.copy(coverUri = uri(30)) else it }
        await("舊封面應移除") { replaced !in shown(128).keys }
        pump(60)
        assertEquals("載入中的不得取消", running, covers.active.toSet())
        assertEquals("也不得重新開始", started, covers.started)

        covers.open.complete(Unit)
        await("載入中的應照常換上高清") { shown(64).keys.containsAll(running) }
        assertEquals("新封面的低清圖優先，期間不開始其他高清", started, covers.started)

        newLowRes.complete(Unit)
        await("之後全部提升，含新封面") { shown(64).keys.containsAll(alwaysVisible - replaced + 30) }
        assertTrue("同時最多兩張，實際 ${covers.peak}", covers.peak <= 2)
    }
}
