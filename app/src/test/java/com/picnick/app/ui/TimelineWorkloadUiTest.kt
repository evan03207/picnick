package com.picnick.app.ui

import android.app.Application
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.LayoutInfo
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.memory.MemoryCache
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.data.local.TimelinePhotoRow
import com.picnick.app.ui.screens.SCRUB_TRACK_TAG
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.screens.TimelineScreen
import com.picnick.app.ui.screens.prepareTimelineGrouping
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 以重組次數與請求數量衡量時間軸工作量；不量測幀率 */
@OptIn(InternalComposeTracingApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h914dp-420dpi")
class TimelineWorkloadUiTest {
    private val loop get() = Shadows.shadowOf(Looper.getMainLooper())
    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    private fun idleFrame() {
        Snapshot.sendApplyNotifications()
        loop.idleFor(16, TimeUnit.MILLISECONDS)
    }

    private fun pump(times: Int) = repeat(times) { idleFrame(); Thread.sleep(2) }

    private fun rows(count: Long) = (1L..count).map { id ->
        TimelinePhotoRow(
            mediaId = id, contentUri = "content://media/external/images/media/$id", displayName = "$id",
            dateTakenMillis = 1_700_000_000_000L - id * 86_400_000L / 10, isFavorite = false, width = 100, height = 100
        )
    }

    private fun withActivity(block: (ComponentActivity) -> Unit) {
        TimelineGroupCache.clear()
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
            // Compose 排程器與 Coil 皆為全程序共用；抽乾並還原，避免影響同一 JVM 的後續測試
            pump(20)
            Coil.setImageLoader(ImageLoader(context))
        }
    }

    private class WorkTracer : CompositionTracer {
        var enabled = true
        var screen = 0
        var cells = 0
        var rows = 0
        var denseCells = 0
        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
            if (info.startsWith("com.picnick.app.ui.screens.DenseCell (")) denseCells++
            if (info.startsWith("com.picnick.app.ui.screens.DensePhotoRow (")) rows++
            if (info.startsWith("com.picnick.app.ui.screens.TimelineScreen (")) screen++
            if (info.startsWith("com.picnick.app.ui.screens.TimelinePhotoCell (")) cells++
        }
        override fun traceEventEnd() = Unit
        override fun isTraceInProgress(): Boolean = enabled
    }

    /** 索引進行中上層會反覆重組並傳入新的回呼；可見格不得跟著重做，點擊仍須使用最新回呼 */
    @Test
    fun parentRecompositionDoesNotRecomposeCells() {
        val images = ImageLoader.Builder(context).allowHardware(false)
            .memoryCache { MemoryCache.Builder(context).maxSizeBytes(16 * 1024 * 1024).build() }.build()
        val photos = rows(200)
        for (p in photos) {
            images.memoryCache!![MemoryCache.Key(MediaStoreThumbFetcher.memoryKey(256, p.mediaId, 1, 1))] =
                MemoryCache.Value(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }
        Coil.setImageLoader(images)
        val tracer = WorkTracer()
        Composer.setTracer(tracer)
        try {
            withActivity { a ->
                var version by mutableIntStateOf(0)
                val opened = mutableListOf<Pair<Int, Long>>()
                a.setContent {
                    val current = version
                    TimelineScreen(photos = photos, onPhotoClick = { id, _ -> opened += current to id })
                }
                await(a, "網格應排版完成") { 1L in visiblePhotos(a) }
                wake(a)
                pump(30)
                assertTrue("追蹤器須確實收到格子重組事件", tracer.cells > 0)

                tracer.screen = 0
                tracer.cells = 0
                // 網格項目在排版時才重組，每次都須觸發排版，否則會漏算
                repeat(5) { version++; pump(2); wake(a); pump(2) }
                assertTrue("上層應確實重組，實際 ${tracer.screen} 次", tracer.screen >= 5)
                assertEquals("上層重組不得重做照片格", 0, tracer.cells)

                val (id, bounds) = visiblePhotos(a).entries.first { it.value.height > 300f }
                touch(a, MotionEvent.ACTION_DOWN, bounds.center.x, bounds.center.y)
                touch(a, MotionEvent.ACTION_UP, bounds.center.x, bounds.center.y)
                pump(10)
                assertEquals("點擊須使用最新回呼", listOf(5 to id), opened)
            }
        } finally {
            tracer.enabled = false
        }
    }

    /** 永不完成的載入；記錄同時在途的照片與請求種類。[cached] 為已在記憶體、直接放行的照片 */
    private class StuckLoads(private val cached: Set<Long> = emptySet()) : Interceptor {
        val active = mutableListOf<Long>()
        var started = 0
        var memoryOnly = 0
        var peak = 0

        /** 同一張照片已在載入時又收到請求的次數 */
        var duplicates = 0

        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val id = MediaStoreThumbFetcher.extractMediaIdFromData(chain.request.data)!!
            if (id in cached) return chain.proceed(chain.request)
            synchronized(this) {
                started++
                if (id in active) duplicates++
                if (chain.request.parameters.value<Boolean>(MediaStoreThumbFetcher.PARAM_MEMORY_ONLY) == true) memoryOnly++
                active += id
                peak = maxOf(peak, active.size)
            }
            try {
                awaitCancellation()
            } finally {
                synchronized(this) { active -= id }
            }
        }

        fun activeIds(): List<Long> = synchronized(this) { active.toList() }
    }

    @Test
    fun scrubbing3692UncachedPhotosKeepsRequestsBoundedAndVisible() {
        val loads = StuckLoads()
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(loads) }.build())
        val photos = rows(3692)
        withActivity { a ->
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "初始畫面應開始載入到名額上限") {
                1L in visiblePhotos(a) && (trackBounds(a)?.height ?: 0f) > 500f && loads.activeIds().size == 12
            }

            val track = trackBounds(a)!!
            val x = track.center.x
            touch(a, MotionEvent.ACTION_DOWN, x, track.top + track.height * 0.1f)
            val startedBeforeDrag = loads.started
            for (i in 1..40) touch(a, MotionEvent.ACTION_MOVE, x, track.top + track.height * (0.1f + 0.02f * i))
            // 起點對應約第 360 張：證明手勢確實拖動滑塊且網格已跳轉，而非因沒動到才沒有請求
            assertTrue("應為真正的滑塊拖曳，可見=${visiblePhotos(a).keys}", visiblePhotos(a).keys.min() > 300L)
            assertEquals("拖曳途中經過的照片不得發出請求", startedBeforeDrag, loads.started)
            touch(a, MotionEvent.ACTION_UP, x, track.top + track.height * 0.9f)

            await(a, "放手後在途請求應全部屬於畫面內的照片") {
                val visible = visiblePhotos(a).keys
                val active = loads.activeIds()
                visible.isNotEmpty() && visible.min() > 3000L && active.size == 12 && active.all { it in visible }
            }
            assertEquals("未快取的格子不得發出只取記憶體的空查詢", 0, loads.memoryOnly)
            assertTrue("同時在途上限 12，實際 ${loads.peak}", loads.peak <= 12)
        }
    }

    /** 主執行緒每步都忙超過停住門檻時，手指仍在移動就不得補載；真正停住後才補載該處 */
    @Test
    fun slowFramesWhileScrubbingAreNotMistakenForHolding() {
        val loads = StuckLoads()
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(loads) }.build())
        val photos = rows(3692)
        withActivity { a ->
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "初始畫面應開始載入到名額上限") {
                1L in visiblePhotos(a) && (trackBounds(a)?.height ?: 0f) > 500f && loads.activeIds().size == 12
            }
            val track = trackBounds(a)!!
            val x = track.center.x
            fun yAt(step: Int) = track.top + track.height * (0.1f + 0.04f * step)

            touch(a, MotionEvent.ACTION_DOWN, x, yAt(0))
            // 重現冷啟動：開始拖曳時滑塊淡入會讓 Robolectric 的時鐘在單次 idleFor 內前進約 120ms，
            // 其間插入真實卡頓使停住計時一併到期；這段時間沒有新輸入，但不得視為停住
            val main = Handler(Looper.getMainLooper())
            for (at in listOf(8L, 60L, 100L)) main.postDelayed({ Thread.sleep(100) }, at)
            for (i in 1..10) {
                touch(a, MotionEvent.ACTION_MOVE, x, yAt(i))
                // 模擬掉幀：真實時間超過 80ms，但事件時間只前進一幀
                Thread.sleep(100)
            }
            assertTrue("應為真正的滑塊拖曳", visiblePhotos(a).keys.min() > 300L)
            assertEquals("掉幀不等於停住", 12, loads.started)

            // 手指停住：不送任何事件，只讓時間前進
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (loads.activeIds().size < 12 && System.nanoTime() < deadline) pump(3)
            val visible = visiblePhotos(a).keys
            assertEquals("停住後應補載到名額上限", 12, loads.activeIds().size)
            assertTrue("在途=${loads.activeIds()}，可見=$visible", loads.activeIds().all { it in visible })
            assertEquals(24, loads.started)

            // 再次移動即停止補載
            for (i in 11..18) touch(a, MotionEvent.ACTION_MOVE, x, yAt(i))
            assertEquals("恢復拖曳後不得再發出請求", 24, loads.started)
            touch(a, MotionEvent.ACTION_UP, x, yAt(18))
            assertEquals(0, loads.memoryOnly)
            assertTrue("同時在途 ${loads.peak}", loads.peak <= 12)
        }
    }

    /** 滑塊每次跳轉都換掉整屏；暖機後應幾乎全部重用離屏格子，而非重新建立版面節點 */
    @Test
    fun scrubJumpsReuseCellsInsteadOfRebuildingThem() {
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(StuckLoads()) }.build())
        val photos = rows(3692)
        withActivity { a ->
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "網格與軌道應排版完成") { 1L in visiblePhotos(a) && (trackBounds(a)?.height ?: 0f) > 500f }
            val track = trackBounds(a)!!
            val x = track.center.x
            val seen = identitySet()
            var previousFirst = visiblePhotos(a).keys.min()
            var jumps = 0
            var shown = 0
            var created = 0

            touch(a, MotionEvent.ACTION_DOWN, x, track.top + track.height * 0.1f)
            for (i in 1..20) {
                // 每步約 130 張，必定換掉整屏；真實間隔超過跳轉限頻，使每步都套用
                touch(a, MotionEvent.ACTION_MOVE, x, track.top + track.height * (0.1f + 0.035f * i))
                Thread.sleep(50)
                pump(1)
                val cells = photoNodes(a)
                val fresh = cells.count { seen.add(it) }
                val first = visiblePhotos(a).keys.min()
                if (i > 5 && first != previousFirst) {
                    jumps++
                    shown += cells.size
                    created += fresh
                }
                previousFirst = first
            }
            touch(a, MotionEvent.ACTION_UP, x, track.top + track.height * 0.8f)

            assertTrue("應確實跳轉，實際 $jumps 次", jumps >= 10)
            assertTrue("$jumps 次跳轉顯示 $shown 格，其中新建 $created 格", created * 10 <= shown)
        }
    }

    /** 快速來回捲過已在記憶體的照片：每次進入畫面只組合一次、只驗證一次，且格子持續重用 */
    @Test
    fun reversingOverCachedPhotosComposesAndVerifiesEachEntryOnce() {
        val requests = AtomicInteger()
        val counter = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                requests.incrementAndGet()
                return chain.proceed(chain.request)
            }
        }
        val images = ImageLoader.Builder(context).allowHardware(false).components { add(counter) }
            .memoryCache { MemoryCache.Builder(context).maxSizeBytes(16 * 1024 * 1024).build() }.build()
        val photos = rows(200)
        for (p in photos) {
            images.memoryCache!![MemoryCache.Key(MediaStoreThumbFetcher.memoryKey(256, p.mediaId, 1, 1))] =
                MemoryCache.Value(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }
        Coil.setImageLoader(images)
        val tracer = WorkTracer()
        Composer.setTracer(tracer)
        try {
            withActivity { a ->
                a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
                await(a, "網格應排版完成") { 1L in visiblePhotos(a) }
                wake(a)
                pump(30)
                tracer.cells = 0
                requests.set(0)

                val seen = identitySet()
                var y = 2000f
                touch(a, MotionEvent.ACTION_DOWN, 500f, y)
                repeat(4) {
                    for (step in listOf(-60f, 60f)) repeat(25) {
                        y += step
                        touch(a, MotionEvent.ACTION_MOVE, 500f, y)
                        seen.addAll(photoNodes(a))
                    }
                }
                touch(a, MotionEvent.ACTION_CANCEL, 500f, y)
                pump(20)

                val composed = tracer.cells
                assertTrue("應確實來回捲動，實際組合 $composed 格", composed >= 40)
                assertTrue("組合 $composed 格、請求 ${requests.get()} 次：不得重複驗證", requests.get() <= composed)
                assertTrue("組合 $composed 格、請求 ${requests.get()} 次：圖片到達不得重組格子", composed <= requests.get() * 1.1f)
                assertTrue("共建立 ${seen.size} 個格子節點", seen.size <= 60)
            }
        } finally {
            tracer.enabled = false
        }
    }

    /** QA-50：3 欄快滑停下後補載灰格，取得名額只送出請求，不得再重組已在畫面上的格子 */
    @Test
    fun threeColumnCatchUpLoadsWithoutRecomposingCells() {
        val loads = StuckLoads()
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(loads) }.build())
        val tracer = WorkTracer()
        Composer.setTracer(tracer)
        try {
            withActivity { a ->
                val photos = rows(3692)
                a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
                await(a, "初始畫面應開始載入到名額上限") { 1L in visiblePhotos(a) && loads.activeIds().size == 12 }

                touch(a, MotionEvent.ACTION_DOWN, 300f, 2300f)
                for (i in 1..19) touch(a, MotionEvent.ACTION_MOVE, 300f, 2300f - 110f * i)
                // 位置不變的一步，讓最後一次捲動的排版與預先組合先完成
                touch(a, MotionEvent.ACTION_MOVE, 300f, 210f)
                val firstVisible = visiblePhotos(a).keys.min()
                assertTrue("首批載入中的照片應已離屏，目前自 $firstVisible 起", firstVisible > 12L)
                val startedBefore = loads.started
                tracer.cells = 0

                touch(a, MotionEvent.ACTION_CANCEL, 300f, 210f)
                await(a, "停下後應補載畫面內的照片到名額上限") {
                    val visible = visiblePhotos(a).keys
                    loads.activeIds().size == 12 && loads.activeIds().all { it in visible }
                }
                val resumed = loads.started - startedBefore
                assertTrue("應確實補載", resumed > 0)
                // 若取得名額會重組，組合數必不少於補載數；網格停下後預先組合的一列（3 格）不在此限
                assertTrue("補載 $resumed 格，期間卻組合 ${tracer.cells} 格", tracer.cells < resumed)
                assertTrue("同時在途 ${loads.peak}", loads.peak <= 12)
                assertEquals("未快取的格子不得發出空查詢", 0, loads.memoryOnly)
            }
        } finally {
            tracer.enabled = false
        }
    }

    /**
     * QA-50：8 欄快滑時以整列為單位組合，每格最多組合一次、節點持續重用、途中不發請求；
     * 停下後只補畫面內的照片，點擊仍開啟手指下的那一張。
     */
    @Test
    fun denseFastScrollComposesWholeRowsThenLoadsVisibleCells() {
        val loads = StuckLoads()
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(loads) }.build())
        val tracer = WorkTracer()
        Composer.setTracer(tracer)
        val opened = mutableListOf<Long>()
        val photos = rows(3692)
        try {
            withActivity { a ->
                // 直接派送的觸控事件不會切換系統輸入模式，須明確指定為觸控
                val input = FakeInputMode()
                a.setContent {
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        TimelineScreen(photos = photos, onPhotoClick = { id, _ -> opened += id })
                    }
                }
                await(a, "初始網格應排版完成") { 1L in visiblePhotos(a) }
                val seen = identitySet()
                for (columns in 4..8) {
                    pinchIn(a)
                    await(a, "應換成 $columns 欄") { hasText(a, "· $columns 欄") }
                    pump(20)
                    seen.addAll(photoNodes(a))
                }
                await(a, "8 欄應排滿畫面") { visiblePhotos(a).size > 100 }

                // 前段約 180ms 用來越過速度視窗、進入快滑，並讓重用池就緒
                touch(a, MotionEvent.ACTION_DOWN, 300f, 2300f)
                for (i in 1..11) {
                    touch(a, MotionEvent.ACTION_MOVE, 300f, 2300f - 110f * i)
                    seen.addAll(photoNodes(a))
                }
                val firstBefore = visiblePhotos(a).keys.min()
                val startedBefore = loads.started
                val nodesBefore = seen.size
                tracer.cells = 0
                tracer.rows = 0
                for (i in 12..19) {
                    touch(a, MotionEvent.ACTION_MOVE, 300f, 2300f - 110f * i)
                    seen.addAll(photoNodes(a))
                }
                assertTrue("應確實捲動多列", visiblePhotos(a).keys.min() >= firstBefore + 32)
                assertTrue("須以整列組合，實際 ${tracer.rows} 列", tracer.rows in 4..16)
                assertTrue("${tracer.rows} 列共組合 ${tracer.cells} 格", tracer.cells <= tracer.rows * 8)
                assertEquals("快滑途中不得發出請求", startedBefore, loads.started)
                // 約進入 6～7 列（50 多格），多數須來自重用
                assertTrue("新建 ${seen.size - nodesBefore} 個格子節點", seen.size - nodesBefore <= 32)

                touch(a, MotionEvent.ACTION_CANCEL, 300f, 210f)
                await(a, "停下後應補載畫面內的照片到名額上限") {
                    val visible = visiblePhotos(a).keys
                    loads.activeIds().size == 16 && loads.activeIds().all { it in visible }
                }
                assertTrue("同時在途 ${loads.peak}", loads.peak <= 16)
                assertEquals("未快取的格子不得發出空查詢", 0, loads.memoryOnly)
                await(a, "停穩後每格的朗讀節點應全部補上") { visiblePhotos(a).size > 100 }

                val (id, bounds) = visiblePhotos(a).entries.first { it.value.top > 1000f && it.value.center.x in 400f..700f }
                touch(a, MotionEvent.ACTION_DOWN, bounds.center.x, bounds.center.y)
                touch(a, MotionEvent.ACTION_UP, bounds.center.x, bounds.center.y)
                pump(10)
                assertEquals("8 欄點擊須開啟手指下的照片", listOf(id), opened)

                // 觸控由整列判斷落點：同一列不同格各開各的，橫向滑過多格不算點按
                val row = visiblePhotos(a).entries.filter { it.value.top > 1000f }
                    .groupBy { it.value.top }.values.first { it.size == 8 }.sortedBy { it.value.left }
                opened.clear()
                for ((_, cell) in listOf(row[0], row[5])) {
                    touch(a, MotionEvent.ACTION_DOWN, cell.center.x, cell.center.y)
                    touch(a, MotionEvent.ACTION_UP, cell.center.x, cell.center.y)
                    pump(5)
                }
                assertEquals(listOf(row[0].key, row[5].key), opened)
                val start = row[0].value.center
                touch(a, MotionEvent.ACTION_DOWN, start.x, start.y)
                for (i in 1..4) touch(a, MotionEvent.ACTION_MOVE, start.x + 80f * i, start.y)
                touch(a, MotionEvent.ACTION_UP, start.x + 320f, start.y)
                pump(5)
                assertEquals("橫向滑動不得開啟照片", 2, opened.size)

                // 朗讀服務以語意動作點擊，仍是逐格
                val spoken = row[3].key
                val node = nodes(a).first {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull() == "$spoken"
                }
                node.config[SemanticsActions.OnClick].action!!.invoke()
                assertEquals(spoken, opened.last())
            }
        } finally {
            tracer.enabled = false
        }
    }

    /**
     * QA-50：8 欄快滑經過已在記憶體的照片。途中持續送出驗證以顯示圖片，但不建立任何逐格節點；
     * 停下後畫面內每張都已驗證，節點才補齊。開啟觸控探索時節點則須立即存在。
     */
    @Test
    fun denseFastScrollOverCachedPhotosVerifiesWithoutPerCellWork() {
        val verified = Collections.synchronizedList(mutableListOf<Long>())
        val onMainThread = AtomicInteger()
        val counter = object : Interceptor {
            override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                if (Looper.myLooper() == Looper.getMainLooper()) onMainThread.incrementAndGet()
                verified += MediaStoreThumbFetcher.extractMediaIdFromData(chain.request.data)!!
                return chain.proceed(chain.request)
            }
        }
        val images = ImageLoader.Builder(context).allowHardware(false).components { add(counter) }
            .memoryCache { MemoryCache.Builder(context).maxSizeBytes(16 * 1024 * 1024).build() }.build()
        val photos = rows(1200)
        for (p in photos) {
            images.memoryCache!![MemoryCache.Key(MediaStoreThumbFetcher.memoryKey(256, p.mediaId, 1, 1))] =
                MemoryCache.Value(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }
        Coil.setImageLoader(images)
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val tracer = WorkTracer()
        Composer.setTracer(tracer)
        try {
            withActivity { a ->
                val input = FakeInputMode()
                a.setContent {
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        TimelineScreen(photos = photos, onPhotoClick = { _, _ -> })
                    }
                }
                await(a, "初始網格應排版完成") { 1L in visiblePhotos(a) }
                for (columns in 4..8) {
                    pinchIn(a)
                    await(a, "應換成 $columns 欄") { hasText(a, "· $columns 欄") }
                    pump(20)
                }
                await(a, "8 欄應排滿畫面") { visiblePhotos(a).size > 100 }

                fun drag(steps: IntRange) {
                    for (i in steps) {
                        touch(a, MotionEvent.ACTION_MOVE, 300f, 2300f - 110f * i)
                        // 驗證限量以真實時間計窗；讓每步都跨過一窗，與實機逐幀相同
                        Thread.sleep(16)
                    }
                }

                touch(a, MotionEvent.ACTION_DOWN, 300f, 2300f)
                drag(1..11)
                tracer.rows = 0
                tracer.denseCells = 0
                verified.clear()
                onMainThread.set(0)
                drag(12..19)
                assertEquals("8 欄的驗證不得占用主執行緒", 0, onMainThread.get())
                assertTrue("應有新的列進入畫面，實際 ${tracer.rows} 列", tracer.rows >= 4)
                assertEquals("快滑途中不得組合逐格節點", 0, tracer.denseCells)
                assertTrue("快滑途中仍須顯示已快取的照片，實際驗證 ${verified.size} 張", verified.size >= 32)
                assertEquals("同一張不得重複驗證", verified.toSet().size, verified.size)

                // 記錄涵蓋後續所有進入畫面的照片，停下後逐一核對
                touch(a, MotionEvent.ACTION_CANCEL, 300f, 210f)
                val untilRest = verified.toMutableSet()
                touch(a, MotionEvent.ACTION_DOWN, 300f, 2300f)
                drag(1..19)
                touch(a, MotionEvent.ACTION_CANCEL, 300f, 210f)
                await(a, "停穩後節點應補齊，且畫面內每張都已驗證") {
                    untilRest += verified.toList()
                    val visible = visiblePhotos(a).keys
                    visible.size > 100 && visible.all { it in untilRest }
                }
                assertTrue(tracer.denseCells > 100)

                Shadows.shadowOf(accessibility).setTouchExplorationEnabled(true)
                tracer.denseCells = 0
                touch(a, MotionEvent.ACTION_DOWN, 300f, 2300f)
                drag(1..12)
                assertTrue("觸控探索時新進入的列須立即有節點", tracer.denseCells >= 32)
                touch(a, MotionEvent.ACTION_CANCEL, 300f, 980f)
            }
        } finally {
            Shadows.shadowOf(accessibility).setTouchExplorationEnabled(false)
            tracer.enabled = false
        }
    }

    /** 可由測試切換的輸入模式 */
    @OptIn(ExperimentalComposeUiApi::class)
    private class FakeInputMode : InputModeManager {
        override var inputMode: InputMode by mutableStateOf(InputMode.Touch)
        override fun requestInputMode(inputMode: InputMode): Boolean {
            this.inputMode = inputMode
            return true
        }
    }

    /**
     * 8 欄以實體鍵盤操作：方向鍵逐格移動焦點、Enter 與中心鍵開啟該格，每次只開一張；
     * 改回觸控時第一下點按不遺失，之後進入畫面的列恢復整列處理。
     */
    @Test
    fun denseColumnsSupportKeyboardFocusAndReturnToRowTaps() {
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(StuckLoads()) }.build())
        val opened = mutableListOf<Long>()
        val input = FakeInputMode()
        val photos = rows(3692)
        withActivity { a ->
            a.setContent {
                CompositionLocalProvider(LocalInputModeManager provides input) {
                    TimelineScreen(photos = photos, onPhotoClick = { id, _ -> opened += id })
                }
            }
            await(a, "初始網格應排版完成") { 1L in visiblePhotos(a) }
            for (columns in 4..8) {
                pinchIn(a)
                await(a, "應換成 $columns 欄") { hasText(a, "· $columns 欄") }
                pump(20)
            }
            await(a, "8 欄應排滿畫面") { visiblePhotos(a).size > 100 }
            assertTrue("觸控時格子不含焦點節點", focusablePhotos(a).isEmpty())

            input.inputMode = InputMode.Keyboard
            await(a, "鍵盤模式下畫面內每格都應可聚焦") { focusablePhotos(a).keys == visiblePhotos(a).keys }

            val fullRows = visiblePhotos(a).entries.filter { it.value.top > 800f }
                .groupBy { it.value.top }.toSortedMap().values
                .filter { it.size == 8 }.map { row -> row.sortedBy { it.value.left }.map { it.key } }
            val (upper, lower) = fullRows
            focusablePhotos(a).getValue(upper[3]).config[SemanticsActions.RequestFocus].action!!.invoke()
            pump(3)
            assertEquals(upper[3], focusedPhoto(a))
            for ((code, expected) in listOf(
                KeyEvent.KEYCODE_DPAD_RIGHT to upper[4],
                KeyEvent.KEYCODE_DPAD_DOWN to lower[4],
                KeyEvent.KEYCODE_DPAD_LEFT to lower[3],
                KeyEvent.KEYCODE_DPAD_UP to upper[3]
            )) {
                press(a, code)
                assertEquals("按鍵 $code", expected, focusedPhoto(a))
            }
            assertTrue("移動焦點不得開啟照片", opened.isEmpty())

            press(a, KeyEvent.KEYCODE_ENTER)
            assertEquals("Enter 只開啟一次", listOf(upper[3]), opened)
            press(a, KeyEvent.KEYCODE_DPAD_RIGHT)
            press(a, KeyEvent.KEYCODE_DPAD_CENTER)
            assertEquals("中心鍵只開啟一次", listOf(upper[3], upper[4]), opened)

            // 手指按下的當下切回觸控模式，抬起前已重組：這一下仍須開啟，且只開一次
            opened.clear()
            val target = visiblePhotos(a).getValue(lower[2]).center
            input.inputMode = InputMode.Touch
            touch(a, MotionEvent.ACTION_DOWN, target.x, target.y)
            pump(3)
            touch(a, MotionEvent.ACTION_UP, target.x, target.y)
            pump(5)
            assertEquals("切回觸控的第一下不得遺失或重複", listOf(lower[2]), opened)

            // 捲過兩屏以上，換成觸控模式下才進入畫面的列
            repeat(3) {
                touch(a, MotionEvent.ACTION_DOWN, 300f, 2300f)
                for (i in 1..19) touch(a, MotionEvent.ACTION_MOVE, 300f, 2300f - 110f * i)
                touch(a, MotionEvent.ACTION_CANCEL, 300f, 210f)
            }
            await(a, "停穩後每格的朗讀節點應全部補上") { visiblePhotos(a).size > 100 }
            assertTrue("應已捲離原本的畫面", visiblePhotos(a).keys.min() > lower.last())
            assertTrue("新進入畫面的列應恢復整列處理", focusablePhotos(a).isEmpty())
            opened.clear()
            val (id, bounds) = visiblePhotos(a).entries.first { it.value.top > 1000f && it.value.center.x in 400f..700f }
            touch(a, MotionEvent.ACTION_DOWN, bounds.center.x, bounds.center.y)
            touch(a, MotionEvent.ACTION_UP, bounds.center.x, bounds.center.y)
            pump(5)
            assertEquals(listOf(id), opened)
        }
    }

    /** 畫面內可取得焦點的照片格 */
    private fun focusablePhotos(a: ComponentActivity): Map<Long, SemanticsNode> = nodes(a).mapNotNull { node ->
        val id = node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.toLongOrNull()
        val bounds = node.boundsInWindow
        val focusable = node.config.getOrNull(SemanticsActions.RequestFocus) != null
        if (id != null && focusable && bounds.width > 0f && bounds.height > 0f) id to node else null
    }.toMap()

    private fun focusedPhoto(a: ComponentActivity): Long? = focusablePhotos(a).entries
        .singleOrNull { it.value.config.getOrNull(SemanticsProperties.Focused) == true }?.key

    private fun press(a: ComponentActivity, code: Int) {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            a.window.decorView.dispatchKeyEvent(KeyEvent(action, code))
            idleFrame()
        }
        pump(2)
    }

    private fun hasText(a: ComponentActivity, suffix: String): Boolean = nodes(a).any { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.endsWith(suffix) }
    }

    private fun identitySet(): MutableSet<LayoutInfo> = Collections.newSetFromMap(IdentityHashMap())

    /** 畫面內照片格的版面節點；重用時為同一物件，重建時為新物件 */
    private fun photoNodes(a: ComponentActivity): List<LayoutInfo> = nodes(a).filter { node ->
        val bounds = node.boundsInWindow
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()?.toLongOrNull() != null &&
            bounds.width > 0f && bounds.height > 0f
    }.map { it.layoutInfo }

    /** 分組完成但尚未排版時，不得把「還沒有格子」當成「可見格已就緒」而預載首屏照片 */
    @Test
    fun coldStartRequestsOnlyVisiblePhotosOnce() {
        val loads = StuckLoads()
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(loads) }.build())
        val photos = rows(3692)
        withActivity { a ->
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "初始畫面應開始載入到名額上限") { 1L in visiblePhotos(a) && loads.activeIds().size == 12 }
            pump(20)
            val visible = visiblePhotos(a).keys
            assertEquals("同一張照片不得同時請求兩次", 0, loads.duplicates)
            assertEquals("首屏只發出名額內的請求", 12, loads.started)
            assertEquals(12, loads.peak)
            assertTrue("在途=${loads.activeIds()}，可見=$visible", loads.activeIds().all { it in visible })
        }
    }

    /** [open] 前停在載入中，之後立即完成；記錄收到與完成的照片 */
    private class GatedLoads(private val resources: Resources) : Interceptor {
        val open = CompletableDeferred<Unit>()
        val requested: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())
        val finished: MutableSet<Long> = Collections.synchronizedSet(mutableSetOf())

        override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
            val id = MediaStoreThumbFetcher.extractMediaIdFromData(chain.request.data)!!
            requested += id
            open.await()
            finished += id
            val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            return SuccessResult(BitmapDrawable(resources, bitmap), chain.request, DataSource.DISK)
        }
    }

    /** QA-50：首屏剛好在手指按下後載入完成。可見格照常補齊，但起滑前不得再插入預載；放手沒有捲動才補上 */
    @Test
    fun firstTouchHoldsBackPrefetchButNotVisiblePhotos() {
        val loads = GatedLoads(context.resources)
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(loads) }.build())
        val photos = rows(200)
        withActivity { a ->
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "首屏應開始載入") { 1L in visiblePhotos(a) && loads.requested.size == 12 }
            val visible = visiblePhotos(a).keys

            touch(a, MotionEvent.ACTION_DOWN, 500f, 1000f)
            loads.open.complete(Unit)
            // 按著時不能用 await：它會另送觸控
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!loads.finished.containsAll(visible) && System.nanoTime() < deadline) pump(3)
            assertTrue("按著時可見格仍須補齊，缺 ${visible - loads.finished}", loads.finished.containsAll(visible))
            pump(40)
            assertEquals("起滑前不得預載", emptySet<Long>(), loads.requested - visible)

            touch(a, MotionEvent.ACTION_CANCEL, 500f, 1000f)
            await(a, "放手後應補上預載") { (loads.requested - visible).isNotEmpty() }
        }
    }

    /** 3→4 欄後原本預載中的照片成為可見格：須先取消，不得與可見格的請求並存 */
    @Test
    fun columnChangeReplacesPrefetchInsteadOfDuplicatingIt() {
        val cached = (1L..27L).toSet()
        val loads = StuckLoads(cached)
        val images = ImageLoader.Builder(context).allowHardware(false).components { add(loads) }
            .memoryCache { MemoryCache.Builder(context).maxSizeBytes(16 * 1024 * 1024).build() }.build()
        for (id in cached) {
            images.memoryCache!![MemoryCache.Key(MediaStoreThumbFetcher.memoryKey(256, id, 1, 1))] =
                MemoryCache.Value(Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888))
        }
        Coil.setImageLoader(images)
        val photos = rows(200)
        withActivity { a ->
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "首屏皆在記憶體，應開始預載後續照片") { 1L in visiblePhotos(a) && loads.activeIds().size >= 3 }
            assertTrue("首屏須全在記憶體", visiblePhotos(a).keys.all { it in cached })

            pinchIn(a)
            await(a, "換成 4 欄後可見的未快取照片應全部載入中") {
                val wanted = visiblePhotos(a).keys - cached
                wanted.isNotEmpty() && loads.activeIds().toSet() == wanted
            }
            assertEquals("同一張照片不得同時請求兩次", 0, loads.duplicates)
            assertTrue("同時在途 ${loads.peak}", loads.peak <= 12)
        }
    }

    /** 記錄掃過整份清單的次數，背景與主執行緒分開計；[gate] 可讓背景分組停在途中 */
    private class CountingRows(
        private val rows: List<TimelinePhotoRow>,
        private val gate: CountDownLatch? = null
    ) : AbstractList<TimelinePhotoRow>() {
        val backgroundPasses = AtomicInteger()
        val mainPasses = AtomicInteger()
        override val size: Int get() = rows.size
        override fun get(index: Int): TimelinePhotoRow = rows[index]
        override fun iterator(): Iterator<TimelinePhotoRow> {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                backgroundPasses.incrementAndGet()
                gate?.await(10, TimeUnit.SECONDS)
            } else {
                mainPasses.incrementAndGet()
            }
            return rows.iterator()
        }
    }

    /** QA-50：分組已在進場前備妥時，進場與捲動都不得在主執行緒掃過整份清單；點開照片才整理一次順序 */
    @Test
    fun preparedTimelineNeverScansAllPhotosOnMainThreadUntilOpened() {
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(StuckLoads()) }.build())
        val all = rows(3692)
        val photos = CountingRows(all)
        val opened = mutableListOf<Pair<Long, List<Long>>>()
        withActivity { a ->
            runBlocking { prepareTimelineGrouping(photos) }
            val prepared = photos.backgroundPasses.get()
            assertTrue("應已在背景分組", prepared > 0)

            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { id, ids -> opened += id to ids }) }
            await(a, "網格應排版完成") { 1L in visiblePhotos(a) }
            touch(a, MotionEvent.ACTION_DOWN, 300f, 2000f)
            for (i in 1..10) touch(a, MotionEvent.ACTION_MOVE, 300f, 2000f - 110f * i)
            touch(a, MotionEvent.ACTION_CANCEL, 300f, 900f)
            await(a, "網格應已捲動") { visiblePhotos(a).keys.min() > 1L }
            assertEquals("進場與捲動不得在主執行緒掃過整份清單", 0, photos.mainPasses.get())
            assertEquals("已備妥的分組不得重做", prepared, photos.backgroundPasses.get())

            val (id, bounds) = visiblePhotos(a).entries.first { it.value.height > 300f && it.value.center.y in 600f..1800f }
            touch(a, MotionEvent.ACTION_DOWN, bounds.center.x, bounds.center.y)
            touch(a, MotionEvent.ACTION_UP, bounds.center.x, bounds.center.y)
            pump(10)
            assertEquals(listOf(id), opened.map { it.first })
            assertEquals("看圖順序須為整份清單", all.map { it.mediaId }, opened.single().second)
            assertEquals("只整理一次順序", 1, photos.mainPasses.get())
        }
    }

    /** 照片只改名、其餘不變：進場命中快取或停在畫面上時，都須顯示新檔名 */
    @Test
    fun renamedPhotoReplacesTheCachedName() {
        Coil.setImageLoader(ImageLoader.Builder(context).components { add(StuckLoads()) }.build())
        val original = rows(60)
        fun renamedTo(name: String) = original.map { if (it.mediaId == 1L) it.copy(displayName = name) else it }
        withActivity { a ->
            runBlocking { prepareTimelineGrouping(original) }
            var photos by mutableStateOf(renamedTo("900001"))
            a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
            await(a, "進場應顯示新檔名") { 900_001L in visiblePhotos(a) }
            assertTrue("不得再出現舊檔名", 1L !in visiblePhotos(a))

            photos = renamedTo("900002")
            await(a, "停在畫面上時改名也須更新") { 900_002L in visiblePhotos(a) }
            assertTrue("不得再出現舊檔名", 900_001L !in visiblePhotos(a))
        }
    }

    /** 清單變更後在分組完成前又還原（例如快速收藏再取消）：不得在背景無限重新分組 */
    @Test
    fun restoringAnEqualPhotoListDoesNotRegroupForever() {
        val all = rows(300)
        val gate = CountDownLatch(1)
        val changed = CountingRows(all.drop(1), gate)
        val restored = CountingRows(all.toList())
        var photos by mutableStateOf<List<TimelinePhotoRow>>(CountingRows(all))
        withActivity { a ->
            try {
                a.setContent { TimelineScreen(photos = photos, onPhotoClick = { _, _ -> }) }
                await(a, "初始網格應排版完成") { 1L in visiblePhotos(a) }
                photos = changed
                await(a, "變更後的清單應開始分組") { changed.backgroundPasses.get() > 0 }
                photos = restored
                await(a, "還原的清單應開始分組") { restored.backgroundPasses.get() > 0 }
                pump(60)
                assertTrue("背景分組 ${restored.backgroundPasses.get()} 次", restored.backgroundPasses.get() <= 2)
                assertTrue(1L in visiblePhotos(a))
            } finally {
                gate.countDown()
            }
        }
    }

    private fun await(a: ComponentActivity, step: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() >= deadline) {
                val ids = visiblePhotos(a).keys
                throw AssertionError("$step；可見照片=${ids.minOrNull()}..${ids.maxOrNull()}（${ids.size} 張），軌道=${trackBounds(a)}")
            }
            wake(a)
            pump(3)
        }
    }

    private fun nodes(a: ComponentActivity): List<SemanticsNode> {
        val out = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            out += node
            node.children.forEach(::walk)
        }
        fun visit(view: View) {
            if (view is RootForTest) walk(view.semanticsOwner.unmergedRootSemanticsNode)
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

    /** 以立即取消的觸控觸發排版，不構成點按或捲動 */
    private fun wake(a: ComponentActivity) {
        touch(a, MotionEvent.ACTION_DOWN, 5f, 5f)
        touch(a, MotionEvent.ACTION_CANCEL, 5f, 5f)
    }

    /** 雙指捏合一次，加一欄 */
    private fun pinchIn(a: ComponentActivity) {
        val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
        fun fingers(r: Float) = arrayOf(500f - r to 1200f, 500f + r to 1200f)
        touch(a, MotionEvent.ACTION_DOWN, 200f, 1200f)
        touch(a, MotionEvent.ACTION_POINTER_DOWN or second, *fingers(300f))
        for (i in 1..10) touch(a, MotionEvent.ACTION_MOVE, *fingers(300f - 10f * i))
        touch(a, MotionEvent.ACTION_POINTER_UP or second, *fingers(200f))
        touch(a, MotionEvent.ACTION_UP, 300f, 1200f)
    }

    private fun touch(a: ComponentActivity, action: Int, x: Float, y: Float) = touch(a, action, x to y)

    private var downTime = 0L
    private fun touch(a: ComponentActivity, action: Int, vararg points: Pair<Float, Float>) {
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
        a.window.decorView.dispatchTouchEvent(e)
        e.recycle()
        idleFrame()
    }
}
