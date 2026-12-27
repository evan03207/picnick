package com.picnick.app.ui

import android.Manifest
import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Looper
import android.provider.MediaStore
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import coil.Coil
import coil.ImageLoader
import coil.decode.DataSource
import coil.intercept.Interceptor
import coil.request.ImageResult
import coil.request.SuccessResult
import com.picnick.app.MainActivity
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.local.EmbeddingCodec
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.domain.HybridSearchEngine
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchResultItem
import com.picnick.app.domain.SearchScope
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.theme.PicnickTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class SearchPlanAPlusUiTest {

    private class EmptyMediaProvider : ContentProvider() {
        companion object {
            @Volatile var rows: List<Long> = emptyList()
            val COLUMNS = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.WIDTH,
                MediaStore.Images.Media.HEIGHT,
                MediaStore.Images.Media.ORIENTATION,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.SIZE
            )
        }
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val cursor = MatrixCursor(COLUMNS)
            for (id in rows) {
                cursor.addRow(
                    arrayOf<Any?>(
                        id, "IMG_$id.jpg", "Camera", 1_700_000_001_000L,
                        1_700_000_001L, 200L, 1000, 1000, 0, "image/jpeg", "DCIM/Camera/", 100_000L
                    )
                )
            }
            return cursor
        }
        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private class ControllableEmbedder : MultimodalEmbedder {
        @Volatile override var isReady: Boolean = true
        override val config: ModelConfig = ModelConfig(
            version = 2,
            minSimilarity = 0.055f,
            relativeScoreRatio = 0.58f,
            expectedEmbeddingDim = 4
        )
        override val lastError: String? = null
        @Volatile var onEncodeText: (suspend (String) -> FloatArray)? = null

        override suspend fun ensureLoaded(): Boolean = true
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = null
        override suspend fun encodeText(query: String): FloatArray? {
            val handler = onEncodeText
            if (handler != null) return handler(query)
            return EmbeddingCodec.normalize(floatArrayOf(1f, 0f, 0f, 0f))
        }
        override suspend fun encodeText(query: String, cacheNamespace: String): FloatArray? = encodeText(query)
        override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
    }

    private lateinit var app: PicnickApp

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        EmptyMediaProvider.rows = emptyList()
        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        Robolectric.buildContentProvider(EmptyMediaProvider::class.java).create(info).get()

        try {
            WorkManager.initialize(app, Configuration.Builder().setExecutor(Executors.newSingleThreadExecutor()).build())
        } catch (_: IllegalStateException) {
            // Already initialized
        }

        app.onCreate()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
    }

    @After
    fun tearDown() {
        runCatching { WorkManager.getInstance(app).cancelAllWork().result.get() }
        runCatching { Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS) }
        runCatching { Coil.setImageLoader(app.newImageLoader()) }
        runCatching { app.container.database.close() }
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        resetAndroidViewModelFactory()
        resetDataStoreSingleton()
        resetComposeUiDispatcher()
    }

    private fun resetComposeUiDispatcher() {
        runCatching {
            val clazz = androidx.compose.ui.platform.AndroidUiDispatcher::class.java
            val mainField = clazz.getDeclaredField("Main\$delegate").apply { isAccessible = true }
            val lazy = mainField.get(null) as? Lazy<*>
            if (lazy != null && lazy.isInitialized()) {
                val mainCtx = lazy.value as? kotlin.coroutines.CoroutineContext
                val dispatcher = mainCtx?.get(kotlin.coroutines.ContinuationInterceptor)
                if (dispatcher != null && clazz.isInstance(dispatcher)) {
                    val lock = clazz.getDeclaredField("lock").apply { isAccessible = true }.get(dispatcher)!!
                    synchronized(lock) {
                        clazz.getDeclaredField("choreographer").apply { isAccessible = true }
                            .set(dispatcher, android.view.Choreographer.getInstance())
                        clazz.getDeclaredField("handler").apply { isAccessible = true }
                            .set(dispatcher, android.os.Handler(Looper.getMainLooper()))
                        clazz.getDeclaredField("scheduledTrampolineDispatch").apply { isAccessible = true }
                            .setBoolean(dispatcher, false)
                        clazz.getDeclaredField("scheduledFrameDispatch").apply { isAccessible = true }
                            .setBoolean(dispatcher, false)
                        (clazz.getDeclaredField("toRunTrampolined").apply { isAccessible = true }.get(dispatcher) as? MutableCollection<*>)?.clear()
                        (clazz.getDeclaredField("toRunOnFrame").apply { isAccessible = true }.get(dispatcher) as? MutableList<*>)?.clear()
                        (clazz.getDeclaredField("spareToRunOnFrame").apply { isAccessible = true }.get(dispatcher) as? MutableList<*>)?.clear()
                    }
                }
            }
            val currentThreadField = clazz.getDeclaredField("currentThread").apply { isAccessible = true }
            (currentThreadField.get(null) as? ThreadLocal<*>)?.remove()
        }
    }

    private fun resetDataStoreSingleton() {
        runCatching {
            val prefsKt = Class.forName("com.picnick.app.data.settings.AppPreferencesKt")
            val delegateField = prefsKt.getDeclaredField("dataStore\$delegate").apply { isAccessible = true }
            val delegate = delegateField.get(null) ?: return
            val instanceField = delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }
            instanceField.set(delegate, null)
        }
    }

    private fun resetAndroidViewModelFactory() {
        val factoryClass = ViewModelProvider.AndroidViewModelFactory::class.java
        for (field in factoryClass.declaredFields) {
            if (Modifier.isStatic(field.modifiers) && field.type == factoryClass) {
                field.isAccessible = true
                field.set(null, null)
            }
        }
    }

    private fun pumpMain(iterations: Int = 10) {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(iterations) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }

    private fun findComposeRoots(activity: Activity): List<ViewRootForTest> {
        val result = mutableListOf<ViewRootForTest>()
        fun walk(view: View) {
            if (view is ViewRootForTest) result.add(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    walk(view.getChildAt(i))
                }
            }
        }
        walk(activity.window.decorView)
        return result
    }

    private fun allNodes(activity: Activity): List<SemanticsNode> {
        val nodes = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            nodes.add(node)
            for (child in node.children) walk(child)
        }
        for (root in findComposeRoots(activity)) {
            walk(root.semanticsOwner.rootSemanticsNode)
        }
        return nodes
    }

    private fun nodeStrings(node: SemanticsNode): List<String> {
        val texts = node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty()
        val descs = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        return texts + descs
    }

    private fun collectTexts(activity: Activity): List<String> =
        allNodes(activity).flatMap { nodeStrings(it) }.distinct()

    private fun hasText(activity: Activity, needle: String): Boolean =
        allNodes(activity).any { node -> nodeStrings(node).any { it.contains(needle) } }

    private fun waitForText(activity: Activity, needle: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (hasText(activity, needle)) return
        }
        val roots = findComposeRoots(activity)
        val vmReady = runCatching {
            if (activity is MainActivity) ViewModelProvider(activity)[PicnickViewModel::class.java].prefsReady.value else null
        }.getOrNull()
        throw AssertionError("Timed out waiting for '$needle'. Visible texts=${collectTexts(activity)} | roots=${roots.size}, vmReady=$vmReady")
    }

    private fun clickNodeWithText(activity: Activity, needle: String) {
        waitForText(activity, needle)
        val target = allNodes(activity).firstOrNull { node ->
            nodeStrings(node).any { it == needle || it.contains(needle) } &&
                node.config.getOrNull(SemanticsActions.OnClick) != null
        } ?: allNodes(activity).firstOrNull { node ->
            nodeStrings(node).any { it == needle || it.contains(needle) }
        }
        assertNotNull("Node '$needle' not found", target)
        var cursor: SemanticsNode? = target
        while (cursor != null) {
            val action = cursor.config.getOrNull(SemanticsActions.OnClick)?.action
            if (action != null) {
                assertTrue(action.invoke())
                pumpMain(10)
                return
            }
            cursor = cursor.parent
        }
        throw AssertionError("No clickable ancestor for '$needle'")
    }

    private fun sampleItem(id: Long, city: String? = "台北"): SearchResultItem = SearchResultItem(
        photo = PhotoEntity(
            mediaId = id,
            contentUri = "content://media/external/images/media/$id",
            displayName = "IMG_$id.jpg",
            bucketName = "Camera",
            dateTakenMillis = 1_700_000_000_000L + id * 1000L,
            dateModifiedSeconds = 200L,
            width = 1000,
            height = 1000,
            isScreenshot = false,
            cityName = city,
            isVisible = true,
            contentVersion = 1L,
            mediaInstanceId = id
        ),
        score = 0.8f,
        matchReason = "高度相符"
    )

    private fun mountSearchScreen(
        stateHolder: MutableState<SearchUiState>,
        fontScale: Float = 1.0f,
        onCancel: () -> Unit = {},
        onRetry: () -> Unit = {}
    ): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 2.0f, fontScale = fontScale)) {
                PicnickTheme {
                    SearchScreen(
                        state = stateHolder.value,
                        recentSearches = emptyList(),
                        smartAlbums = emptyList(),
                        cities = listOf("台北", "台南"),
                        venues = emptyList(),
                        buckets = emptyList(),
                        modelState = ModelDownloadState.Ready,
                        indexStats = IndexProgressStats(20, 20, 20),
                        onQueryChange = {},
                        onSubmitSearch = {},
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
                        onOpenSettings = {},
                        onPhotoClick = { _, _ -> },
                        onCancelSearch = onCancel,
                        onRetrySearch = onRetry
                    )
                }
            }
        }
        pumpMain(10)
        return controller
    }

    @Test
    fun phaseGating_copyRules_liveRegionPolite_and_largeFont160() {
        val activeFilter = SearchFilter(query = "拉麵")
        val stateHolder = mutableStateOf(
            SearchUiState(filter = activeFilter, phase = SearchPhase.DEBOUNCING, isAiInferencePath = true)
        )
        var cancelClicks = 0
        var retryClicks = 0
        val controller = mountSearchScreen(
            stateHolder = stateHolder,
            fontScale = 1.6f,
            onCancel = { cancelClicks++ },
            onRetry = { retryClicks++ }
        )
        val activity = controller.get()
        try {
            // 1. DEBOUNCING & SEARCHING_LIGHT: zero progress/hint/count/smart-album/refine flash
            for (quietPhase in listOf(SearchPhase.DEBOUNCING, SearchPhase.SEARCHING_LIGHT)) {
                stateHolder.value = SearchUiState(filter = activeFilter, phase = quietPhase, isAiInferencePath = true)
                pumpMain(8)
                val texts = collectTexts(activity)
                assertFalse(texts.any { it.contains("找到") })
                assertFalse(texts.any { it.contains("存為智慧相簿") })
                assertFalse(texts.any { it.contains("縮小：") })
                assertFalse(texts.any { it.contains("正在比對") || it.contains("正在尋找") })
            }

            // 2. SEARCHING_HINT (AI vs Non-AI) + Polite liveRegion ONLY on milestone node
            stateHolder.value = SearchUiState(filter = activeFilter, phase = SearchPhase.SEARCHING_HINT, isAiInferencePath = true)
            waitForText(activity, "正在比對相關畫面…")
            val politeNodesHint = allNodes(activity).filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
            assertEquals(1, politeNodesHint.size)
            assertTrue(nodeStrings(politeNodesHint.first()).any { it.contains("正在比對相關畫面…") })

            stateHolder.value = SearchUiState(filter = activeFilter, phase = SearchPhase.SEARCHING_HINT, isAiInferencePath = false)
            waitForText(activity, "正在尋找照片…")
            assertFalse(hasText(activity, "比對相關畫面"))

            // 3. PRELIMINARY_MATCHED (AI vs Non-AI)
            stateHolder.value = SearchUiState(
                filter = activeFilter,
                phase = SearchPhase.PRELIMINARY_MATCHED,
                preliminaryCount = 4,
                isAiInferencePath = true
            )
            waitForText(activity, "已找到 4 張照片，正在比對更多相關畫面…")

            stateHolder.value = SearchUiState(
                filter = activeFilter,
                phase = SearchPhase.PRELIMINARY_MATCHED,
                preliminaryCount = 4,
                isAiInferencePath = false
            )
            waitForText(activity, "已找到 4 張照片，正在整理結果…")
            assertFalse(hasText(activity, "比對更多相關畫面"))

            // 4. SEARCHING_SLOW + Cancel button
            stateHolder.value = SearchUiState(
                filter = activeFilter,
                phase = SearchPhase.SEARCHING_SLOW,
                preliminaryCount = 4,
                isAiInferencePath = true
            )
            waitForText(activity, "等待時間較長，可隨時取消或修改條件")
            clickNodeWithText(activity, "取消")
            assertEquals(1, cancelClicks)
            val politeNodesSlow = allNodes(activity).filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
            assertEquals(1, politeNodesSlow.size)

            // 5. CANCELLED distinct from empty COMPLETED
            stateHolder.value = SearchUiState(filter = activeFilter, phase = SearchPhase.CANCELLED)
            waitForText(activity, "已取消搜尋")
            assertFalse(hasText(activity, "沒有符合條件的照片"))
            clickNodeWithText(activity, "重新搜尋")
            assertEquals(1, retryClicks)

            // 6. FAILED + Retry button
            stateHolder.value = SearchUiState(
                filter = activeFilter,
                phase = SearchPhase.FAILED,
                errorMessage = "搜尋時發生錯誤，請稍後重試"
            )
            waitForText(activity, "搜尋時發生錯誤，請稍後重試")
            clickNodeWithText(activity, "重試")
            assertEquals(2, retryClicks)

            // 7. COMPLETED empty
            stateHolder.value = SearchUiState(filter = activeFilter, phase = SearchPhase.COMPLETED, results = emptyList())
            waitForText(activity, "找到 0 張照片")
            waitForText(activity, "沒有符合條件的照片")

            // 8. COMPLETED with 16 results -> header, save smart album, refine chips, polite completion header
            val items = (1L..16L).map { id -> sampleItem(id, city = if (id % 2L == 0L) "台北" else "台南") }
            stateHolder.value = SearchUiState(filter = activeFilter, phase = SearchPhase.COMPLETED, results = items)
            waitForText(activity, "找到 16 張照片")
            waitForText(activity, "存為智慧相簿")
            waitForText(activity, "縮小：")
            val politeNodesDone = allNodes(activity).filter { it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite }
            assertEquals(1, politeNodesDone.size)
            assertTrue(nodeStrings(politeNodesDone.first()).any { it.contains("找到 16 張照片") })
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun zeroThumbnailRequestsBeforeCompleted_and_decodesOnCompleted() {
        val thumbRequestCount = AtomicInteger(0)
        val countingLoader = ImageLoader.Builder(app)
            .components {
                add(Interceptor { chain ->
                    val dataStr = chain.request.data.toString()
                    if (dataStr.startsWith("content://media/")) {
                        thumbRequestCount.incrementAndGet()
                        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
                        SuccessResult(
                            drawable = BitmapDrawable(app.resources, bmp),
                            request = chain.request,
                            dataSource = DataSource.MEMORY_CACHE
                        )
                    } else {
                        chain.proceed(chain.request)
                    }
                })
            }
            .build()
        Coil.setImageLoader(countingLoader)

        val filter = SearchFilter(query = "貓")
        val stateHolder = mutableStateOf(SearchUiState(filter = filter, phase = SearchPhase.DEBOUNCING))
        val controller = mountSearchScreen(stateHolder = stateHolder)
        val activity = controller.get()
        try {
            val preCompleteStates = listOf(
                SearchUiState(filter = filter, phase = SearchPhase.DEBOUNCING),
                SearchUiState(filter = filter, phase = SearchPhase.SEARCHING_LIGHT, isSearching = true),
                SearchUiState(filter = filter, phase = SearchPhase.SEARCHING_HINT, isSearching = true, isAiInferencePath = true),
                SearchUiState(filter = filter, phase = SearchPhase.PRELIMINARY_MATCHED, preliminaryCount = 5, isSearching = true, isAiInferencePath = true),
                SearchUiState(filter = filter, phase = SearchPhase.SEARCHING_SLOW, preliminaryCount = 5, isSearching = true, isAiInferencePath = true),
                SearchUiState(filter = filter, phase = SearchPhase.CANCELLED),
                SearchUiState(filter = filter, phase = SearchPhase.FAILED, errorMessage = "err")
            )
            for (st in preCompleteStates) {
                stateHolder.value = st
                pumpMain(10)
                assertEquals("Expected 0 thumbnail requests during ${st.phase}", 0, thumbRequestCount.get())
            }

            // Transition to COMPLETED with results -> grid triggers Coil image requests
            stateHolder.value = SearchUiState(
                filter = filter,
                phase = SearchPhase.COMPLETED,
                results = listOf(sampleItem(1L), sampleItem(2L), sampleItem(3L))
            )
            waitForText(activity, "找到 3 張照片")
            pumpMain(20)
            assertTrue("Expected thumbnail requests after COMPLETED", thumbRequestCount.get() > 0)
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun mainActivity_wiresCancelAndRetryButtonsToViewModel() {
        EmptyMediaProvider.rows = listOf(1L)
        val fakeEmbedder = ControllableEmbedder()
        val engine = HybridSearchEngine(
            photoDao = app.container.photoDao,
            embedder = fakeEmbedder,
            knowledgePackManager = app.container.knowledgePackManager,
            eventLabelDao = app.container.eventLabelDao,
            isVisualConceptLexiconEnabled = { app.container.visualConceptLexiconEnabled }
        )
        ReflectionHelpers.setField(app.container, "embedder", fakeEmbedder)
        ReflectionHelpers.setField(app.container, "searchEngine", engine)

        runBlocking {
            app.container.preferences.setIndexingPaused(true)
            app.container.preferences.setOnboardingCompletedVersion(1)
            app.container.photoDao.upsertReplace(
                listOf(
                    PhotoEntity(
                        mediaId = 1L,
                        contentUri = "content://media/external/images/media/1",
                        displayName = "IMG_1.jpg",
                        bucketName = "Camera",
                        dateTakenMillis = 1_700_000_001_000L,
                        dateModifiedSeconds = 200L,
                        width = 1000,
                        height = 1000,
                        isScreenshot = false,
                        ocrText = "貓咪",
                        ocrSearchTokens = "貓咪",
                        embedding = EmbeddingCodec.encode(floatArrayOf(1f, 0f, 0f, 0f)),
                        embeddingVersion = 2,
                        indexedAtMillis = 500L,
                        isVisible = true
                    )
                )
            )
        }

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "搜尋內容、文字或活動")
            val vm = ViewModelProvider(activity)[PicnickViewModel::class.java]

            // 1. Slow search -> >= 3000ms -> click "取消" button in MainActivity -> CANCELLED
            val reachedSlow = CompletableDeferred<Unit>()
            val releaseSlow = CompletableDeferred<Unit>()
            fakeEmbedder.onEncodeText = {
                reachedSlow.complete(Unit)
                releaseSlow.await()
                floatArrayOf(1f, 0f, 0f, 0f)
            }
            vm.submitSearch("貓")
            val deadline = System.nanoTime() + 5_000_000_000L
            while (!reachedSlow.isCompleted && System.nanoTime() < deadline) {
                pumpMain(3)
            }
            assertTrue(reachedSlow.isCompleted)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(3100, TimeUnit.MILLISECONDS)
            waitForText(activity, "取消")
            clickNodeWithText(activity, "取消")
            waitForText(activity, "已取消搜尋")
            assertEquals(SearchPhase.CANCELLED, vm.searchState.value.phase)
            releaseSlow.complete(Unit)
            pumpMain(10)

            // 2. Failed search -> click "重試" button in MainActivity -> COMPLETED
            var shouldThrow = true
            fakeEmbedder.onEncodeText = {
                if (shouldThrow) throw IllegalStateException("fail")
                floatArrayOf(1f, 0f, 0f, 0f)
            }
            vm.submitSearch("貓")
            waitForText(activity, "重試")
            assertEquals(SearchPhase.FAILED, vm.searchState.value.phase)

            shouldThrow = false
            clickNodeWithText(activity, "重試")
            waitForText(activity, "找到 1 張照片")
            assertEquals(SearchPhase.COMPLETED, vm.searchState.value.phase)
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }
}
