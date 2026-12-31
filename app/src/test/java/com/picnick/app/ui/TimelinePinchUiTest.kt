package com.picnick.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ComponentRegistry
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.memory.MemoryCache
import coil.request.CachePolicy
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.data.local.PhotoVisibilityStamp
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.THUMB_UPGRADE_IDLE_MS
import com.picnick.app.ui.screens.TimelineScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** 每張照片以顏色編碼 mediaId，直接讀畫面像素驗證實際欄數，以及手指下的照片在換欄與換分組後不變 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class TimelinePinchUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())

    /** 主動送出快照通知，不依賴同一 JVM 前面測試留下的全域 Compose 排程狀態 */
    private fun idleFrame() {
        Snapshot.sendApplyNotifications()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }

    private fun pump(times: Int) = repeat(times) { idleFrame(); Thread.sleep(3) }

    // 避開各欄數（2..8）的格線間隙，手指下必為照片
    private val x = 500f
    private val y = 1200f

    @Test
    fun eachPinchMovesOneColumnKeepsPhotoAndNeverOpensDetail() {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val images = ImageLoader.Builder(ctx).allowHardware(false)
            .memoryCache { MemoryCache.Builder(ctx).maxSizeBytes(64 * 1024 * 1024).build() }.build()
        Coil.setImageLoader(images)
        val day = 86_400_000L
        val photos = (1L..240L).map { id ->
            for (px in listOf(256, 800)) {
                val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.rgb(id.toInt(), 255 - id.toInt(), 128))
                images.memoryCache!![MemoryCache.Key(MediaStoreThumbFetcher.memoryKey(px, id, 1, 1))] =
                    MemoryCache.Value(bmp)
            }
            TimelinePhotoRow(
                mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id",
                dateTakenMillis = 1_700_000_000_000L - id * day / 4, isFavorite = false, width = 100, height = 100
            )
        }
        var opened = 0
        var jump by mutableStateOf<Long?>(100L)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            TimelineScreen(photos = photos, jumpToMediaId = jump, onJumpConsumed = { jump = null }, onPhotoClick = { _, _ -> opened++ })
        }
        try {
            pump(20)
            touch(activity, MotionEvent.ACTION_DOWN, 5f to 5f)
            touch(activity, MotionEvent.ACTION_CANCEL, 5f to 5f)
            pump(60)
            awaitColumns(activity, 3, photo = null, step = "初始")

            fun pinchTo(expected: Int, from: Float, to: Float, step: String) {
                val photo = idNear(rowIds(activity, y), x)
                assertTrue("$step：手指下應有照片", photo > 0)
                pinch(activity, from, to)
                awaitColumns(activity, expected, photo, step)
                // 放手後不得再補跳
                pump(20)
                awaitColumns(activity, expected, photo, "$step（放手後）")
                assertEquals("$step：雙指操作不得開啟照片", 0, opened)
            }

            pinchTo(3, 300f, 330f, "微張不切")
            pinchTo(3, 330f, 300f, "微捏不切")
            // 強力手勢（指距約 7 倍）每次仍只切一欄；途中跨越日／月／年分組
            pinchTo(2, 60f, 420f, "強力張開 3→2")
            pinchTo(1, 60f, 420f, "強力張開 2→1")
            pinchTo(1, 60f, 420f, "已達 1 欄")
            for (n in 2..8) pinchTo(n, 420f, 60f, "強力捏合 ${n - 1}→$n")
            pinchTo(8, 420f, 60f, "已達 8 欄")

            // 右下角按鈕維持原有循環（8→4），錨點為畫面中央
            val button = labels(activity).single().second
            touch(activity, MotionEvent.ACTION_DOWN, button.center.x to button.center.y)
            touch(activity, MotionEvent.ACTION_UP, button.center.x to button.center.y)
            awaitColumns(activity, 4, photo = null, step = "按鈕 8→4")
            assertEquals("按鈕不得開啟照片", 0, opened)

            // 單指點擊仍可開啟；取手指附近照片的水平中心
            val row = rowIds(activity, y)
            val id = idNear(row, x)
            assertTrue("點擊處應有照片", id > 0)
            val tapX = (row.indexOf(id) + row.lastIndexOf(id)) / 2f
            touch(activity, MotionEvent.ACTION_DOWN, tapX to y)
            touch(activity, MotionEvent.ACTION_UP, tapX to y)
            pump(10)
            assertEquals(1, opened)
        } finally {
            controller.pause().stop().destroy()
            // Compose 的主執行緒排程器為全程序共用；抽乾待處理的幀，避免影響同一 JVM 的後續測試
            pump(20)
        }
    }

    private class Session(val activity: ComponentActivity, val opened: () -> Int)

    /** 3 欄起始、照片以顏色編碼；[pxInMemory] 為預先放入記憶體的縮圖尺寸 */
    private fun session(
        pxInMemory: List<Int>,
        /** 原圖邊長；預設小於縮圖，停穩後不會再提升清晰度 */
        originalPx: Int = 100,
        components: ComponentRegistry.Builder.(Application) -> Unit = {},
        block: Session.() -> Unit
    ) {
        val ctx = ApplicationProvider.getApplicationContext<Application>()
        val images = ImageLoader.Builder(ctx).allowHardware(false).components { components(ctx) }
            .memoryCache { MemoryCache.Builder(ctx).maxSizeBytes(64 * 1024 * 1024).build() }.build()
        Coil.setImageLoader(images)
        val photos = (1L..240L).map { id ->
            for (px in pxInMemory) {
                val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.rgb(id.toInt(), 255 - id.toInt(), 128))
                images.memoryCache!![MemoryCache.Key(MediaStoreThumbFetcher.memoryKey(px, id, 1, 1))] =
                    MemoryCache.Value(bmp)
            }
            TimelinePhotoRow(
                mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id",
                dateTakenMillis = 1_700_000_000_000L - id * 21_600_000L, isFavorite = false,
                width = originalPx, height = originalPx
            )
        }
        var opened = 0
        var jump by mutableStateOf<Long?>(100L)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            TimelineScreen(photos = photos, jumpToMediaId = jump, onJumpConsumed = { jump = null }, onPhotoClick = { _, _ -> opened++ })
        }
        try {
            pump(20)
            wake(activity)
            pump(60)
            awaitColumns(activity, 3, photo = null, step = "初始")
            Session(activity) { opened }.block()
        } finally {
            controller.pause().stop().destroy()
            pump(20)
            // 全程序共用；不把測試用攔截器留給後續測試
            Coil.setImageLoader(ImageLoader(ctx))
        }
    }

    private fun wake(a: ComponentActivity) {
        touch(a, MotionEvent.ACTION_DOWN, 5f to 5f)
        touch(a, MotionEvent.ACTION_CANCEL, 5f to 5f)
    }

    private val secondFinger = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT

    /** 雙指移動後按住不放 */
    private fun hold(a: ComponentActivity, from: Float, to: Float) {
        touch(a, MotionEvent.ACTION_DOWN, x - from to y)
        touch(a, MotionEvent.ACTION_POINTER_DOWN or secondFinger, x - from to y, x + from to y)
        for (i in 1..10) {
            val r = from + (to - from) * i / 10f
            touch(a, MotionEvent.ACTION_MOVE, x - r to y, x + r to y)
        }
        pump(5)
    }

    private fun release(a: ComponentActivity, at: Float) {
        touch(a, MotionEvent.ACTION_POINTER_UP or secondFinger, x - at to y, x + at to y)
        touch(a, MotionEvent.ACTION_UP, x - at to y)
    }

    private fun awaitWidth(a: ComponentActivity, id: Int, expected: Int, step: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val width = rowIds(a, y).count { it == id }
            if (width == expected) return
            if (System.nanoTime() >= deadline) throw AssertionError("$step：照片 $id 寬度應為 $expected，實際 $width")
            pump(3)
        }
    }

    @Test
    fun smallPinchFollowsFingersThenRestoresExactly() = session(listOf(256, 800)) {
        val id = idNear(rowIds(activity, y), x)
        val base = rowIds(activity, y).count { it == id }

        hold(activity, 300f, 345f)
        val held = rowIds(activity, y).count { it == id }
        assertTrue("微張應輕微放大：$base → $held", held > base * 1.02f && held < base * 1.08f)
        awaitColumns(activity, 3, id, "跟手期間欄數不變")
        release(activity, 345f)
        awaitWidth(activity, id, base, "鬆手回穩")

        hold(activity, 300f, 262f)
        val shrunk = rowIds(activity, y).count { it == id }
        assertTrue("微捏應輕微縮小：$base → $shrunk", shrunk < base * 0.99f && shrunk > base * 0.93f)
        // 系統取消手勢（來電、返回手勢等）
        touch(activity, MotionEvent.ACTION_CANCEL, x - 262f to y, x + 262f to y)
        awaitWidth(activity, id, base, "取消後不得殘留比例")
        assertEquals("雙指操作不得開啟照片", 0, opened())

        // 切換後的回饋在手指仍按住時就要結束，放手不得再變動
        hold(activity, 200f, 300f)
        awaitColumns(activity, 2, id, "取消後的下一次手勢仍有效")
        pump(30)
        val settled = rowIds(activity, y).count { it == id }
        release(activity, 300f)
        pump(30)
        assertEquals("放手後不得再縮放", settled, rowIds(activity, y).count { it == id })
        awaitColumns(activity, 2, id, "放手後")
        assertEquals(0, opened())
    }

    /** QA-50：8 欄快滑時，已在記憶體的照片進入畫面後須很快顯示，不得以持續空白換取流暢 */
    @Test
    fun denseFastScrollKeepsShowingCachedPhotos() = session(listOf(256)) {
        for (n in 4..8) {
            pinch(activity, 420f, 60f)
            awaitColumns(activity, n, photo = null, step = "捏合到 $n 欄")
            pump(20)
        }
        // 新的列由底端進入；相距 12px 的兩個高度不會同時落在 3px 的列距上
        fun nearBottom(): Int = listOf(2100f, 2112f).maxOf { idNear(rowIds(activity, it), 300f) }

        val before = nearBottom()
        assertTrue("起始畫面底端應有照片", before > 0)
        touch(activity, MotionEvent.ACTION_DOWN, 300f to 2000f)
        val seen = (1..10).map { i ->
            touch(activity, MotionEvent.ACTION_MOVE, 300f to 2000f - 100f * i)
            nearBottom()
        }
        touch(activity, MotionEvent.ACTION_CANCEL, 300f to 1000f)
        assertTrue("應確實捲過多列：$before → $seen", seen.max() >= before + 32)
        assertTrue("快滑途中底端照片：$seen", seen.count { it < 0 } <= 2)
    }

    /** QA-50：3 欄快滑與反向時已快取的照片持續顯示；撤權後才進入畫面的照片一律不得顯示快取縮圖 */
    @Test
    fun threeColumnFastScrollAndReverseShowOnlyVerifiedPhotos() {
        var revoked = false
        session(
            listOf(256),
            components = { ctx ->
                add(VisibilityGuardInterceptor(ctx, { !revoked }, { id -> PhotoVisibilityStamp(id, !revoked, 1L, 1L) }))
            }
        ) {
            // 兩個高度相距大於格線，不會同時落在列距上
            fun idAt(top: Float): Int = listOf(top, top + 12f).maxOf { idNear(rowIds(activity, it), 300f) }

            val before = idAt(2100f)
            assertTrue("起始畫面底端應有照片", before > 0)
            touch(activity, MotionEvent.ACTION_DOWN, 300f to 2000f)
            val down = (1..10).map { i ->
                touch(activity, MotionEvent.ACTION_MOVE, 300f to 2000f - 150f * i)
                idAt(2100f)
            }
            val up = (1..10).map { i ->
                touch(activity, MotionEvent.ACTION_MOVE, 300f to 500f + 150f * i)
                idAt(300f)
            }
            touch(activity, MotionEvent.ACTION_CANCEL, 300f to 2000f)
            assertTrue("應確實捲過多列：$before → $down", down.max() >= before + 9)
            assertTrue("快滑途中底端照片：$down", down.count { it < 0 } <= 2)
            assertTrue("應確實反向：$up", up.last() in 1 until up.max())
            assertTrue("反向途中頂端照片：$up", up.count { it < 0 } <= 2)

            // 再次往下捲過剛才看過的照片：每次進入畫面都須重新驗證
            revoked = true
            touch(activity, MotionEvent.ACTION_DOWN, 300f to 2000f)
            for (i in 1..14) {
                touch(activity, MotionEvent.ACTION_MOVE, 300f to 2000f - 120f * i)
                // 捲過約三列後，底端必為撤權後才進入畫面的照片；右側有滑塊與年月氣泡，不列入
                if (i >= 10) assertTrue("撤權後第 $i 步", rowIds(activity, 2100f).take(700).all { it == -1 })
            }
            touch(activity, MotionEvent.ACTION_CANCEL, 300f to 320f)
            assertEquals(0, opened())
        }
    }

    /** 高清請求：[open] 前停在載入中，之後回傳藍色分量為 64 的同色圖，與低清（128）區別 */
    private class SharpImages(private val ctx: Application) : Interceptor {
        val open = CompletableDeferred<Unit>()
        val active = mutableListOf<Int>()
        var started = 0
        var peak = 0
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val request = chain.request
            if (request.memoryCachePolicy != CachePolicy.DISABLED) return chain.proceed(request)
            val id = MediaStoreThumbFetcher.extractMediaIdFromData(request.data)!!.toInt()
            started++
            active += id
            peak = maxOf(peak, active.size)
            try {
                open.await()
            } finally {
                active -= id
            }
            val bmp = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.rgb(id, 255 - id, 64))
            return SuccessResult(BitmapDrawable(ctx.resources, bmp), request, DataSource.DISK)
        }
    }

    /** F-085：停穩後才分批載入高清；就緒前一直顯示低清，再次捲動即取消，換上時不閃灰也不換成別張 */
    @Test
    fun settledTimelineSharpensInBatchesKeepsLowResAndCancelsOnScroll() {
        lateinit var sharp: SharpImages
        session(
            listOf(256),
            originalPx = 4000,
            components = { ctx ->
                sharp = SharpImages(ctx)
                add(VisibilityGuardInterceptor(ctx, { true }, { id -> PhotoVisibilityStamp(id, true, 1L, 1L) }))
                add(sharp)
            }
        ) {
            fun await(step: String, condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!condition()) {
                    if (System.nanoTime() >= deadline) {
                        throw AssertionError("$step；載入中=${sharp.active}，已開始=${sharp.started}，該列=${rowIds(activity, y).toSet()}")
                    }
                    pump(3)
                }
            }

            await("停穩後應開始載入") { sharp.active.size == 2 }
            pump(20)
            assertEquals("同時最多兩張", 2, sharp.peak)
            awaitColumns(activity, 3, photo = null, step = "載入期間仍為低清")

            touch(activity, MotionEvent.ACTION_DOWN, 300f to 1500f)
            for (i in 1..6) touch(activity, MotionEvent.ACTION_MOVE, 300f to 1500f - 30f * i)
            await("再次捲動應取消載入中的高清圖") { sharp.active.isEmpty() }
            val beforeRest = sharp.started
            assertTrue("取消後仍須顯示低清", idNear(rowIds(activity, y), x) > 0 || idNear(rowIds(activity, y + 12f), x) > 0)
            for (i in 7..10) touch(activity, MotionEvent.ACTION_MOVE, 300f to 1500f - 30f * i)
            assertEquals("捲動中不得開始", beforeRest, sharp.started)
            touch(activity, MotionEvent.ACTION_CANCEL, 300f to 1200f)

            // 兩個高度相距大於格線，不會同時落在列距上
            val line = listOf(y, y + 12f).first { idNear(rowIds(activity, it), x) > 0 }
            val expected = idNear(rowIds(activity, line), x)
            sharp.open.complete(Unit)
            await("停穩後整列應換成高清") {
                val low = rowIds(activity, line)
                val high = rowIds(activity, line, blue = 64)
                assertTrue("換圖途中不得出現空白或別張照片", idNear(low, x) == expected || idNear(high, x) == expected)
                idNear(high, x) == expected && low.none { it > 0 }
            }
            assertTrue("同時最多兩張，實際 ${sharp.peak}", sharp.peak <= 2)
            pump(30)
            val total = sharp.started
            pump(30)
            assertEquals("全部清晰後不得再載入", total, sharp.started)
            assertEquals(0, opened())
        }
    }

    /** QA-50：按下還沒滑動時不得開始解碼原圖，否則正好壓在起滑的頭幾幀；放手沒有捲動則照常補清 */
    @Test
    fun touchingWithoutScrollingHoldsBackSharpeningUntilRelease() {
        lateinit var sharp: SharpImages
        session(
            listOf(256),
            originalPx = 4000,
            components = { ctx ->
                sharp = SharpImages(ctx)
                add(VisibilityGuardInterceptor(ctx, { true }, { id -> PhotoVisibilityStamp(id, true, 1L, 1L) }))
                add(sharp)
            }
        ) {
            fun await(step: String, condition: () -> Boolean) {
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                while (!condition()) {
                    if (System.nanoTime() >= deadline) {
                        throw AssertionError("$step；載入中=${sharp.active}，已開始=${sharp.started}")
                    }
                    pump(3)
                }
            }

            // 捲一小段使停穩重新計時，接著立刻按住不動
            touch(activity, MotionEvent.ACTION_DOWN, 300f to 1500f)
            for (i in 1..6) touch(activity, MotionEvent.ACTION_MOVE, 300f to 1500f - 30f * i)
            await("捲動應取消先前可能已開始的高清圖") { sharp.active.isEmpty() }
            touch(activity, MotionEvent.ACTION_CANCEL, 300f to 1320f)
            touch(activity, MotionEvent.ACTION_DOWN, 300f to 1320f)
            val before = sharp.started

            // 遠超過停穩門檻
            val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THUMB_UPGRADE_IDLE_MS * 2)
            while (System.nanoTime() < until) pump(3)
            assertEquals("手指按著時不得開始", before, sharp.started)

            touch(activity, MotionEvent.ACTION_CANCEL, 300f to 1320f)
            await("放手後應補清") { sharp.active.size == 2 }
            assertEquals(0, opened())
        }
    }

    /** 永不完成的 800px 載入，用來觀察大圖就緒前的畫面 */
    private class BlockLargeImages : Interceptor {
        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            if (chain.request.memoryCacheKey?.key?.startsWith("thumb_800_") == true) awaitCancellation()
            return chain.proceed(chain.request)
        }
    }

    @Test
    fun singleColumnShowsVerifiedSmallThumbnailWhileLargeOneLoads() = session(
        listOf(256),
        components = { ctx ->
            add(VisibilityGuardInterceptor(ctx, { true }, { id -> PhotoVisibilityStamp(id, true, 1L, 1L) }))
            add(BlockLargeImages())
        }
    ) {
        val id = idNear(rowIds(activity, y), x)
        pinch(activity, 60f, 420f)
        awaitColumns(activity, 2, id, "3→2")
        pinch(activity, 60f, 420f)
        awaitColumns(activity, 1, id, "大圖未完成時以同版本小圖墊底")
    }

    @Test
    fun singleColumnNeverShowsCachedThumbnailAfterAccessIsRevoked() {
        var revoked = false
        session(
            listOf(256),
            components = { ctx ->
                add(VisibilityGuardInterceptor(ctx, { !revoked }, { id -> PhotoVisibilityStamp(id, !revoked, 1L, 1L) }))
                add(BlockLargeImages())
            }
        ) {
            val id = idNear(rowIds(activity, y), x)
            pinch(activity, 60f, 420f)
            awaitColumns(activity, 2, id, "3→2")
            revoked = true
            pinch(activity, 60f, 420f)
            repeat(40) {
                pump(1)
                assertTrue("撤權後單欄不得顯示快取縮圖", pixelColumns(rowIds(activity, y)) != 1)
            }
            wake(activity)
            pump(10)
            assertTrue(labels(activity).single().first.endsWith("· 1 欄"))
            assertTrue("撤權後畫面不得留有縮圖", rowIds(activity, y).all { it == -1 })
        }
    }

    /** 限時等待像素實際欄數、右下角文字與錨定照片三者同時符合；逾時回報實際狀態 */
    private fun awaitColumns(a: ComponentActivity, expected: Int, photo: Int?, step: String) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            val row = rowIds(a, y)
            val columns = pixelColumns(row)
            val label = labels(a).map { it.first }
            val labelOk = label.size == 1 && label.single().endsWith("· $expected 欄")
            if (columns == expected && labelOk && (photo == null || photo in row)) return
            if (System.nanoTime() >= deadline) {
                throw AssertionError("$step：應為 $expected 欄，像素為 $columns 欄，右下角=$label，錨定照片=$photo，該列=${row.toSet()}")
            }
            pump(3)
        }
    }

    /** 由手指附近照片的像素寬度推算畫面實際欄數；無照片時為 -1 */
    private fun pixelColumns(row: IntArray): Int {
        val id = idNear(row, x)
        return if (id > 0) (row.size.toFloat() / row.count { it == id }).roundToInt() else -1
    }

    /** 右下角「N 欄」文字與其視窗座標 */
    private fun labels(a: ComponentActivity): List<Pair<String, Rect>> {
        val out = mutableListOf<Pair<String, Rect>>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach {
                if (it.text.endsWith(" 欄")) out += it.text to node.boundsInWindow
            }
            node.children.forEach { walk(it) }
        }
        fun visit(view: View) {
            if (view is RootForTest) walk(view.semanticsOwner.unmergedRootSemanticsNode)
            if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
        }
        visit(a.window.decorView)
        return out
    }

    /** 指定高度整列像素所對應的 mediaId；非照片處為 -1 */
    private fun rowIds(a: ComponentActivity, y: Float, blue: Int = 128): IntArray {
        val v = a.window.decorView
        val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(b))
        val px = IntArray(b.width)
        b.getPixels(px, 0, b.width, 0, y.toInt(), b.width, 1)
        b.recycle()
        return IntArray(px.size) { i ->
            val c = px[i]
            if (Color.blue(c) == blue &&Color.red(c) + Color.green(c) == 255) Color.red(c) else -1
        }
    }

    private fun idNear(row: IntArray, x: Float): Int =
        (0..12).flatMap { listOf(x.toInt() + it, x.toInt() - it) }.map { row[it] }.firstOrNull { it > 0 } ?: -1

    private fun pinch(a: ComponentActivity, from: Float, to: Float) {
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        touch(a, MotionEvent.ACTION_DOWN, x - from to y)
        touch(a, MotionEvent.ACTION_POINTER_DOWN or second, x - from to y, x + from to y)
        for (i in 1..15) {
            val r = from + (to - from) * i / 15f
            touch(a, MotionEvent.ACTION_MOVE, x - r to y, x + r to y)
        }
        touch(a, MotionEvent.ACTION_POINTER_UP or second, x - to to y, x + to to y)
        touch(a, MotionEvent.ACTION_UP, x - to to y)
    }

    private var downTime = 0L
    private fun touch(activity: ComponentActivity, action: Int, vararg points: Pair<Float, Float>) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downTime = now
        val props = Array(points.size) { i ->
            MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER }
        }
        val coords = Array(points.size) { i ->
            MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f }
        }
        val e = MotionEvent.obtain(downTime, now, action, points.size, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        activity.window.decorView.dispatchTouchEvent(e)
        e.recycle()
        idleFrame()
    }
}
