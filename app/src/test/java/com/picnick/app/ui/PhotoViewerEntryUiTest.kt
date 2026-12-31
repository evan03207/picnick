package com.picnick.app.ui

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import coil.Coil
import coil.ImageLoader
import com.picnick.app.PicnickApp
import com.picnick.app.PicnickRoot
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.domain.HybridSearchEngine
import com.picnick.app.ui.screens.GroupingGranularity
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor

/** QA-46：以完整 App 畫面由時間軸、搜尋、相簿開啟第 5 張，各做五組左右往返 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = PicnickApp::class, qualifiers = "w360dp-h640dp-320dpi")
class PhotoViewerEntryUiTest {
    private lateinit var db: PicnickDatabase
    private lateinit var vm: PicnickViewModel
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var ui: ViewerTouchDriver
    private val cleanups = mutableListOf<() -> Unit>()

    private fun onTearDown(cleanup: () -> Unit) {
        cleanups.add(cleanup)
    }

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Application>() as PicnickApp
        registerTestPhotos(app, 1L..COUNT)
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        app.onCreate()
        val appDatabase = app.container.database
        onTearDown {
            appDatabase.close()
            ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        }
        db = Room.inMemoryDatabaseBuilder(app, PicnickDatabase::class.java).allowMainThreadQueries().build()
        onTearDown { db.close() }
        val noModel = object : MultimodalEmbedder {
            override val isReady = false
            override val config = ModelConfig(version = 2, expectedEmbeddingDim = 4)
            override val lastError: String? = null
            override suspend fun ensureLoaded() = false
            override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
            override suspend fun encodeText(query: String): FloatArray? = null
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray? = null
            override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
        }
        TimelineGroupCache.clear()
        val container = app.container
        ReflectionHelpers.setField(container, "photoDao", db.photoDao())
        ReflectionHelpers.setField(container, "recentSearchDao", db.recentSearchDao())
        ReflectionHelpers.setField(container, "smartAlbumDao", db.smartAlbumDao())
        ReflectionHelpers.setField(container, "eventLabelDao", db.eventLabelDao())
        ReflectionHelpers.setField(container, "embedder", noModel)
        ReflectionHelpers.setField(
            container, "searchEngine",
            HybridSearchEngine(
                photoDao = db.photoDao(), embedder = noModel, knowledgePackManager = KnowledgePackManager(app),
                eventLabelDao = db.eventLabelDao(),
                isVisualConceptLexiconEnabled = { false }, isSearchResultCacheEnabled = { false }
            )
        )
        runBlocking {
            db.photoDao().insertIgnore(
                (1L..COUNT).map { id ->
                    PhotoEntity(
                        mediaId = id, contentUri = "content://media/external/images/media/$id",
                        displayName = "p$id.jpg", bucketName = "QaTrip",
                        dateTakenMillis = 1_700_000_000_000L - id * 60_000L, dateModifiedSeconds = 1_700_000_000L,
                        width = 3000, height = 4000, isScreenshot = false, ocrText = "ticket",
                        sourceType = PhotoSourceType.CAMERA.key
                    )
                }
            )
        }
        useOwnImageLoader(app)
        startWorkManager(app)
        vm = PicnickViewModel(app)
        onTearDown {
            // 不在 ViewModelStore 內，銷毀 Activity 不會替它取消
            val job = vm.viewModelScope.coroutineContext.job
            vm.viewModelScope.cancel()
            job.joinWhilePumping("viewModelScope 結束")
        }
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        ui = ViewerTouchDriver(controller.get())
        onTearDown {
            controller.pause().stop().destroy()
            ui.pump(20)
        }
        controller.get().setContent { PicnickTheme { PicnickRoot(vm) } }
        ui.wake()
    }

    /** 與建立順序相反：畫面 → ViewModel → 排程 → 圖片載入 → 資料庫。每步都會執行，任何失敗最後仍會拋出 */
    @After
    fun tearDown() {
        var failure: Throwable? = null
        for (cleanup in cleanups.asReversed()) {
            try {
                cleanup()
            } catch (e: Throwable) {
                val first = failure
                if (first == null) failure = e else first.addSuppressed(e)
            }
        }
        cleanups.clear()
        failure?.let { throw it }
    }

    /**
     * Coil 的共用載入器跨測試保留，而 App 版載入器綁定建立當時的資料庫；
     * 不逐項重設的話，第二項起會拿上一項已關閉的資料庫做權限核對。
     */
    private fun useOwnImageLoader(app: PicnickApp) {
        val loader = app.newImageLoader()
        Coil.setImageLoader(loader)
        onTearDown {
            Coil.setImageLoader(ImageLoader(app))
            loader.shutdown()
        }
    }

    /** 為本測試的 App 真正初始化 WorkManager；同一 JVM 其他測試留下的執行個體先移開，結束後放回 */
    private fun startWorkManager(app: PicnickApp) {
        val fields = listOf("sDelegatedInstance", "sDefaultInstance")
        val previous = fields.map { ReflectionHelpers.getStaticField<Any?>(WorkManagerImpl::class.java, it) }
        val pool = ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, LinkedBlockingQueue<Runnable>())
        onTearDown {
            pool.shutdown()
            val stopped = pool.awaitTermination(10, TimeUnit.SECONDS)
            fields.forEachIndexed { i, name ->
                ReflectionHelpers.setStaticField(WorkManagerImpl::class.java, name, previous[i])
            }
            check(stopped) { "WorkManager 執行緒未在時限內結束" }
        }
        fields.forEach { ReflectionHelpers.setStaticField(WorkManagerImpl::class.java, it, null) }
        WorkManager.initialize(app, Configuration.Builder().setExecutor(pool).setTaskExecutor(pool).build())
        onTearDown {
            WorkManager.getInstance(app).cancelAllWork().result.get(10, TimeUnit.SECONDS)
            pumpMainLooperUntil("WorkManager 工作清空") { pool.activeCount == 0 && pool.queue.isEmpty() }
        }
    }

    /** 依畫面順序取得第 5 張的檔名，開啟後往返，再以下滑返回並確認清單位置未動 */
    private fun openFifthAndVerify() {
        ui.waitUntil("照片網格") { gridNames().size >= 9 }
        ui.pump(30)
        val order = gridNames()
        val name = order[4]
        val gridBefore = ui.boundsOf(name)
        ui.click(name)
        ui.waitUntil("詳情頁") { ui.pageLabel() == "5 / $COUNT" && titleIs(name) }

        repeat(5) { round ->
            ui.swipeLeft()
            assertEquals("第 ${round + 1} 組左滑", 6, ui.page())
            assertTrue("檔名須與頁碼一致", titleIs(order[5]))
            ui.swipeRight()
            assertEquals("第 ${round + 1} 組右滑", 5, ui.page())
            assertTrue("檔名須與頁碼一致", titleIs(name))
        }
        ui.swipeRight()
        assertEquals(4, ui.page())
        assertTrue(titleIs(order[3]))
        ui.swipeLeft()

        ui.doubleTap(360f, 640f)
        ui.swipeLeft(); ui.swipeLeft()
        assertEquals("放大時平移不得翻頁", 5, ui.page())
        ui.doubleTap(360f, 640f)
        ui.swipeLeft()
        assertEquals("縮回後可切圖", 6, ui.page())
        ui.swipeRight()
        assertEquals(5, ui.page())

        ui.openAndCloseInfo()
        ui.swipeLeft()
        assertEquals("關閉資訊後可切圖", 6, ui.page())
        ui.swipeRight()
        assertEquals(5, ui.page())

        ui.swipe(360f to 500f, 360f to 1000f)
        assertNull("下滑應退出", ui.pageLabel())
        assertEquals("返回後清單位置不得改變", gridBefore, ui.boundsOf(name))
    }

    private fun gridNames(): List<String> = ui.texts().filter { NAME.matches(it) }.distinct()

    /** 檔名同時出現在標題、大圖說明與底層網格，只認標題列位置的那一個 */
    private fun titleIs(name: String): Boolean = ui.boundsOf(name).any { it.top < 200f && it.height < 100f }

    @Test
    fun fromTimeline() {
        ui.click("時間軸")
        openFifthAndVerify()
    }

    @Test
    fun fromSearch() {
        vm.submitSearch("ticket")
        openFifthAndVerify()
    }

    @Test
    fun fromAlbum() {
        ui.click("相簿")
        ui.waitUntil("相簿內容") { ui.texts().size > 12 }
        repeat(8) { if (!ui.has("QaTrip")) { ui.swipe(200f to 1000f, 200f to 500f, settleFrames = 80); ui.wake() } }
        ui.click("QaTrip")
        openFifthAndVerify()
    }

    /** 分組在進場前已備妥：背景執行緒全忙時，進時間軸後的第一次滑動仍須捲動 */
    @Test
    fun firstSwipeRightAfterOpeningTimelineScrolls() {
        ui.waitUntil("進場前應已備妥分組") {
            val photos = vm.timelinePhotos.value
            photos.size == COUNT.toInt() &&
                TimelineGroupCache.get(TimelineGroupCache.key(photos, GroupingGranularity.MONTH)) != null
        }
        val release = CountDownLatch(1)
        val busy = CoroutineScope(Dispatchers.Default)
        val workers = Runtime.getRuntime().availableProcessors().coerceAtLeast(2)
        val started = CountDownLatch(workers)
        repeat(workers) { busy.launch { started.countDown(); release.await() } }
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS))
            ui.click("時間軸")
            assertTrue("進場即應有照片", "p1.jpg" in gridNames())
            ui.swipe(300f to 1000f, 300f to 400f)
            ui.relayout()
            ui.pump(20)
            assertTrue("第一次滑動應捲動網格，實際 ${gridNames().take(3)}", ui.boundsOf("p1.jpg").all { it.height <= 0f })
        } finally {
            release.countDown()
        }
    }

    private companion object {
        const val COUNT = 60L
        val NAME = Regex("p\\d+\\.jpg")
    }
}
