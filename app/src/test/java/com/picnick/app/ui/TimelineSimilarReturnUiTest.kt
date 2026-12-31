package com.picnick.app.ui

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.geometry.Rect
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
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.domain.HybridSearchEngine
import com.picnick.app.ui.screens.TimelineGroupCache
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** QA27：以完整 App 由時間軸開圖 → 找類似畫面 → 系統返回，須逐層回到原圖與原時間軸位置，不得離開 App */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = PicnickApp::class, qualifiers = "w360dp-h640dp-320dpi")
class TimelineSimilarReturnUiTest {
    private lateinit var db: PicnickDatabase
    private lateinit var vm: PicnickViewModel
    private lateinit var controller: ActivityController<ComponentActivity>
    private lateinit var ui: ViewerTouchDriver
    private val cleanups = mutableListOf<() -> Unit>()

    private fun onTearDown(cleanup: () -> Unit) {
        cleanups.add(cleanup)
    }

    /** 單數與雙數編號各為一組彼此相似的照片 */
    private fun photo(id: Long) = PhotoEntity(
        mediaId = id, contentUri = "content://media/external/images/media/$id",
        displayName = "p$id.jpg", bucketName = "QaTrip",
        dateTakenMillis = 1_700_000_000_000L - id * 60_000L, dateModifiedSeconds = 1_700_000_000L,
        width = 3000, height = 4000, isScreenshot = false, ocrText = "ticket",
        sourceType = PhotoSourceType.CAMERA.key,
        embedding = EmbeddingCodec.encode(if (id % 2 == 0L) floatArrayOf(1f, 0f, 0f, 0f) else floatArrayOf(0f, 1f, 0f, 0f)),
        embeddingVersion = MODEL_VERSION,
        indexedAtMillis = 1L
    )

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
        // 類似畫面只用已存的向量，不需要載入模型
        val noModel = object : MultimodalEmbedder {
            override val isReady = false
            override val config = ModelConfig(version = MODEL_VERSION, expectedEmbeddingDim = 4)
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
        runBlocking { db.photoDao().insertIgnore((1L..COUNT).map(::photo)) }
        val loader = app.newImageLoader()
        Coil.setImageLoader(loader)
        onTearDown {
            Coil.setImageLoader(ImageLoader(app))
            loader.shutdown()
        }
        startWorkManager(app)
        vm = PicnickViewModel(app)
        onTearDown {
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

    private fun names(): List<String> = ui.placedTexts().filter { NAME.matches(it) }.distinct()

    private fun idOf(name: String): Long = name.removePrefix("p").removeSuffix(".jpg").toLong()

    /** 時間軸右下角的欄數標示；時間軸不在畫面上時為 null */
    private fun columnsLabel(): String? = ui.placedTexts().firstOrNull { "檢視 · " in it }

    private fun timelinePositions(): Map<String, List<Rect>> = names().associateWith { ui.boundsOf(it) }

    private fun pressBack() {
        controller.get().onBackPressedDispatcher.onBackPressed()
        ui.wake()
        assertFalse("返回不得離開 App", controller.get().isFinishing)
    }

    private fun titleIs(name: String): Boolean = ui.boundsOf(name).any { it.top < 200f && it.height < 100f }

    private fun waitForViewer(id: Long) =
        ui.waitUntil("開啟 p$id") { ui.pageLabel() == "$id / $COUNT" && titleIs("p$id.jpg") }

    private fun findSimilar() {
        val before = vm.searchState.value.querySeq
        ui.waitUntil("找類似畫面按鈕") { ui.has("找類似畫面") }
        ui.click("找類似畫面")
        ui.waitUntil("類似結果") {
            vm.searchState.value.querySeq > before && names().isNotEmpty() &&
                ui.placedTexts().any { it.startsWith("與這張相似的畫面（$SIMILAR 張") }
        }
        assertNull("進入結果後大圖應已關閉", ui.pageLabel())
        assertNull("查看結果時時間軸不得出現在畫面上", columnsLabel())
    }

    private class Visit(val photoId: Long, val columns: String?, val positions: Map<String, List<Rect>>)

    /** 換欄並捲動時間軸，點開一張後翻到下一張，再查看類似畫面 */
    private fun openSimilarFromTimeline(): Visit {
        ui.click("時間軸")
        ui.waitUntil("時間軸照片") { names().size >= 9 }
        val initialColumns = checkNotNull(columnsLabel())
        ui.clickPlaced(initialColumns)
        ui.waitUntil("換欄") { columnsLabel().let { it != null && it != initialColumns } }
        ui.pump(60)
        val beforeScroll = timelinePositions()
        val viewport = ui.listViewport(NAME::matches)
        // 起訖都在清單可見範圍內；偏左以避開右側滑塊與右下角欄數標示
        val x = viewport.left + viewport.width * 0.4f
        ui.swipe(x to viewport.top + viewport.height * 0.85f, x to viewport.top + viewport.height * 0.25f)
        ui.relayout()
        ui.pump(150)

        val positions = timelinePositions()
        assertNotEquals("滑動應確實捲動時間軸", beforeScroll, positions)
        assertTrue(
            "時間軸應已捲離開頭，實際 $positions",
            "p1.jpg" !in positions || positions.getValue("p1.jpg").all { it.height <= 0f }
        )
        // 後面還要翻到下一張，不選最後一張
        val openedId = idOf(ui.tapMostCentral { NAME.matches(it) && idOf(it) < COUNT })
        waitForViewer(openedId)
        ui.swipeLeft()
        waitForViewer(openedId + 1)
        val visit = Visit(openedId + 1, columnsLabel(), positions)
        findSimilar()
        return visit
    }

    private fun assertBackOnTimeline(visit: Visit) {
        ui.waitUntil("回到時間軸") { ui.pageLabel() == null && columnsLabel() != null }
        ui.pump(60)
        assertNull(ui.pageLabel())
        assertEquals("欄數須與離開時相同", visit.columns, columnsLabel())
    }

    @Test
    fun backFromSimilarRestoresViewedPhotoThenTimelinePosition() {
        val visit = openSimilarFromTimeline()

        // 結果中的大圖與資訊頁先各自關閉
        ui.tapMostCentral(NAME::matches)
        ui.waitUntil("結果大圖") { ui.pageLabel()?.endsWith(" / $SIMILAR") == true }
        ui.pump(30)
        ui.openAndCloseInfo()
        assertNotNull("關閉資訊頁後仍在結果大圖", ui.pageLabel())
        pressBack()
        assertNull(ui.pageLabel())
        assertTrue("應仍在類似結果", ui.placedTexts().any { it.startsWith("與這張相似的畫面") })

        pressBack()
        waitForViewer(visit.photoId)

        pressBack()
        assertBackOnTimeline(visit)
        assertEquals("時間軸位置不得改變", visit.positions, timelinePositions())

        // 其後沿用既有返回：時間軸 → 乾淨的搜尋首頁，不再出現原圖或類似結果
        pressBack()
        assertNull(ui.pageLabel())
        assertNull(columnsLabel())
        assertNull(vm.searchState.value.activeHeaderTitle)
        assertFalse("不得殘留返回目標", controller.get().onBackPressedDispatcher.hasEnabledCallbacks())
    }

    @Test
    fun repeatedSimilarSearchesDoNotStack() {
        val visit = openSimilarFromTimeline()
        repeat(2) {
            ui.tapMostCentral(NAME::matches)
            ui.waitUntil("結果大圖") { ui.pageLabel()?.endsWith(" / $SIMILAR") == true }
            findSimilar()
        }
        pressBack()
        waitForViewer(visit.photoId)
        pressBack()
        assertBackOnTimeline(visit)
    }

    private fun assertUnavailableOriginFallsBack(change: suspend (Long) -> Unit, isApplied: (Long) -> Boolean) {
        val visit = openSimilarFromTimeline()
        runBlocking { change(visit.photoId) }
        ui.waitUntil("時間軸資料更新") { isApplied(visit.photoId) }
        ui.wake()
        pressBack()
        assertNull("無法查看的照片不得開啟", ui.pageLabel())
        assertBackOnTimeline(visit)
    }

    @Test
    fun deletedPhotoFallsBackToTimeline() = assertUnavailableOriginFallsBack(
        change = { db.photoDao().deleteById(it) },
        isApplied = { id -> vm.timelinePhotos.value.none { it.mediaId == id } }
    )

    @Test
    fun revokedPhotoFallsBackToTimeline() = assertUnavailableOriginFallsBack(
        change = { db.photoDao().setVisibilityByIds(listOf(it), false) },
        isApplied = { id -> vm.timelinePhotos.value.none { it.mediaId == id } }
    )

    @Test
    fun differentPhotoWithSameIdIsNotOpened() = assertUnavailableOriginFallsBack(
        change = { db.photoDao().upsertReplace(listOf(photo(it).copy(mediaInstanceId = 99L))) },
        isApplied = { id -> vm.timelinePhotos.value.any { it.mediaId == id && it.mediaInstanceId == 99L } }
    )

    @Test
    fun switchingTabDropsReturnTarget() {
        openSimilarFromTimeline()
        ui.click("相簿")
        pressBack()
        assertNull("換頁後不得再開啟原圖", ui.pageLabel())
        assertNull("換頁後不得再跳回時間軸", columnsLabel())
        assertFalse(controller.get().onBackPressedDispatcher.hasEnabledCallbacks())
    }

    @Test
    fun newSearchDropsReturnTarget() {
        openSimilarFromTimeline()
        vm.submitSearch("ticket")
        ui.waitUntil("新搜尋完成") { vm.searchState.value.let { it.filter.query == "ticket" && it.phase == SearchPhase.COMPLETED } }
        ui.wake()
        pressBack()
        assertNull("另查後不得再開啟原圖", ui.pageLabel())
        assertNull("另查後不得再跳回時間軸", columnsLabel())
        assertEquals("沿用既有返回：清除搜尋", "", vm.searchState.value.filter.query)
        assertFalse(controller.get().onBackPressedDispatcher.hasEnabledCallbacks())
    }

    private companion object {
        const val COUNT = 60L
        const val SIMILAR = 29
        const val MODEL_VERSION = 2
        val NAME = Regex("p\\d+\\.jpg")
    }
}
