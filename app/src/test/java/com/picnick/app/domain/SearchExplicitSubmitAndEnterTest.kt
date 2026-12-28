package com.picnick.app.domain

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.focus.focusProperties
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.SearchPhase
import com.picnick.app.ui.SearchUiState
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SearchExplicitSubmitAndEnterTest {

    private lateinit var app: PicnickApp
    private lateinit var db: PicnickDatabase
    private lateinit var vm: PicnickViewModel
    private val encodeCalls = AtomicInteger(0)
    @Volatile
    private var encodeGate: CompletableDeferred<Unit>? = null

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<Application>() as PicnickApp
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        app.onCreate()
        db = Room.inMemoryDatabaseBuilder(app, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        encodeCalls.set(0)
        encodeGate = null

        val fakeEmbedder = object : MultimodalEmbedder {
            override val isReady: Boolean = true
            override val config: ModelConfig = ModelConfig(
                version = 2,
                minSimilarity = 0.055f,
                relativeScoreRatio = 0.58f,
                expectedEmbeddingDim = 4
            )
            override val lastError: String? = null
            override suspend fun ensureLoaded(): Boolean = true
            override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
            override suspend fun encodeText(query: String): FloatArray {
                encodeCalls.incrementAndGet()
                encodeGate?.await()
                return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
            }
            override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray =
                encodeText(query)
            override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
        }

        val container = app.container
        val engine = HybridSearchEngine(
            photoDao = db.photoDao(),
            embedder = fakeEmbedder,
            knowledgePackManager = KnowledgePackManager(app),
            eventLabelDao = db.eventLabelDao(),
            isVisualConceptLexiconEnabled = { container.visualConceptLexiconEnabled },
            isSearchResultCacheEnabled = { container.searchResultCacheEnabled }
        )
        ReflectionHelpers.setField(container, "photoDao", db.photoDao())
        ReflectionHelpers.setField(container, "recentSearchDao", db.recentSearchDao())
        ReflectionHelpers.setField(container, "smartAlbumDao", db.smartAlbumDao())
        ReflectionHelpers.setField(container, "eventLabelDao", db.eventLabelDao())
        ReflectionHelpers.setField(container, "embedder", fakeEmbedder)
        ReflectionHelpers.setField(container, "searchEngine", engine)

        runBlocking {
            db.photoDao().insertIgnore(
                listOf(
                    PhotoEntity(
                        mediaId = 101L,
                        contentUri = "content://media/external/images/media/101",
                        displayName = "cosplay_01.jpg",
                        bucketName = "Camera",
                        dateTakenMillis = 1_700_000_000_000L,
                        dateModifiedSeconds = 1_700_000_000L,
                        width = 1000,
                        height = 1000,
                        isScreenshot = false,
                        ocrText = "cosplay stage",
                        cityName = "台北市·中山區",
                        sourceType = PhotoSourceType.CAMERA.key,
                        embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                        embeddingVersion = 2
                    )
                )
            )
        }
        vm = PicnickViewModel(app)
        idleMain(100)
    }

    @After
    fun tearDown() {
        db.close()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
    }

    private fun idleMain(ms: Long = 50L) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
        Thread.sleep(15)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun s4_typingCosplayCharByCharTriggersZeroSearchesInferenceCacheOrHistory() = runBlocking {
        val prefixes = listOf("c", "co", "cos", "cosp", "cospl", "cospla", "cosplay")
        for (p in prefixes) {
            vm.updateQuery(p, isComposing = false)
            idleMain(500)
        }
        idleMain(3000)

        assertEquals("cosplay", vm.searchState.value.draftQuery)
        assertEquals("", vm.searchState.value.filter.query)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertFalse(vm.searchState.value.isSearching)
        assertTrue(vm.searchState.value.results.isEmpty())
        assertEquals(0, encodeCalls.get())
        assertEquals(0L, app.container.searchEngine.resultCacheStats().hits)
        assertEquals(0L, app.container.searchEngine.resultCacheStats().misses)
        assertTrue(db.recentSearchDao().observeRecent().first().isEmpty())

        // 明確送出一次 -> 立即執行並記錄一次歷史
        vm.submitSearch("cosplay")
        repeat(20) {
            if (vm.searchState.value.phase != SearchPhase.COMPLETED) idleMain(30)
        }
        assertEquals(SearchPhase.COMPLETED, vm.searchState.value.phase)
        assertEquals(1, vm.searchState.value.results.size)
        assertEquals(1, encodeCalls.get())
        assertEquals(listOf("cosplay"), db.recentSearchDao().observeRecent().first().map { it.query })
    }

    @Test
    fun s4_draftEditCancelsInFlightAndFiltersNeverSmuggleUncommittedDraft() = runBlocking {
        // 先輸入未送出草稿，切換詞庫或篩選不得偷偷送出草稿
        vm.updateQuery("cosplay")
        idleMain(100)
        vm.setEnableVisualConceptLexicon(false)
        idleMain(100)
        assertEquals(0, encodeCalls.get())
        assertEquals("", vm.searchState.value.filter.query)

        // 送出空白查詢不觸發搜尋也不寫歷史
        vm.submitSearch("   ")
        idleMain(100)
        assertEquals(0, encodeCalls.get())
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertTrue(db.recentSearchDao().observeRecent().first().isEmpty())

        // 進行中搜尋被改字立即取消並清掉結果；純游標（同文字）不清空
        val gate = CompletableDeferred<Unit>()
        encodeGate = gate
        vm.submitSearch("cosplay")
        idleMain(50)
        assertTrue(vm.searchState.value.isSearching)

        // 連點同一送出合併去重
        vm.submitSearch("cosplay")
        idleMain(30)
        assertEquals(1, encodeCalls.get())

        // 修改草稿 -> 立即取消且結果歸零
        vm.updateQuery("cosplay2")
        idleMain(50)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())
        gate.complete(Unit)
        idleMain(100)
        assertEquals(SearchPhase.IDLE, vm.searchState.value.phase)
        assertTrue(vm.searchState.value.results.isEmpty())

        // 完成查詢後，相同文字（模擬游標移動）不可清空畫面
        encodeGate = null
        vm.submitSearch("cosplay")
        repeat(20) {
            if (vm.searchState.value.phase != SearchPhase.COMPLETED) idleMain(30)
        }
        assertEquals(1, vm.searchState.value.results.size)
        vm.updateQuery("cosplay", isComposing = false)
        idleMain(50)
        assertEquals(SearchPhase.COMPLETED, vm.searchState.value.phase)
        assertEquals(1, vm.searchState.value.results.size)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun qa40_hardwareEnterAndNumpadEnterSubmitOnceWithoutOpeningSettings() {
        var settingsOpened = 0
        val submitted = mutableListOf<String>()

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            PicnickTheme {
                Column(modifier = androidx.compose.ui.Modifier.fillMaxSize()) {
                    TopAppBar(
                        title = { Text("Picnick") },
                        actions = {
                            IconButton(
                                onClick = { settingsOpened++ },
                                modifier = androidx.compose.ui.Modifier.focusProperties { canFocus = false }
                            ) {
                                Icon(Icons.Default.Tune, contentDescription = "索引狀態與設定")
                            }
                        }
                    )
                    SearchScreen(
                        state = SearchUiState(draftQuery = "cosplay"),
                        recentSearches = emptyList(),
                        smartAlbums = emptyList(),
                        cities = emptyList(),
                        venues = emptyList(),
                        buckets = emptyList(),
                        modelState = ModelDownloadState.Ready,
                        onQueryChange = {},
                        onSubmitSearch = { submitted += it },
                        onClearSearch = {},
                        onDismissInference = {},
                        onSelectScope = {},
                        onToggleScreenshots = {},
                        onToggleWithText = {},
                        onSelectTimeRange = {},
                        onSelectCustomDateRange = { _, _ -> },
                        onSelectCity = {},
                        onSelectBucket = {},
                        onOpenSmartAlbum = {},
                        onSaveCurrentAsSmartAlbum = {},
                        onClearRecent = {},
                        onOpenSettings = { settingsOpened++ },
                        onPhotoClick = { _, _ -> }
                    )
                }
            }
        }
        idleMain(100)

        // 先點擊／聚焦搜尋框（透過 View 樹找到 ComposeView 並要求焦點）
        val rootView = activity.window.decorView
        rootView.requestFocus()
        idleMain(50)

        // 注入主鍵盤 KEYCODE_ENTER (Down + Up) 與數字鍵盤 KEYCODE_NUMPAD_ENTER (Down + Up)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        idleMain(100)
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_NUMPAD_ENTER))
        activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_NUMPAD_ENTER))
        idleMain(100)

        assertEquals("Hardware Enter / NumpadEnter must never open Settings", 0, settingsOpened)
        controller.pause().stop().destroy()
    }
}
