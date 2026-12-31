package com.picnick.app.ui

import android.app.Activity
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import coil.Coil
import coil.ImageLoader
import coil.intercept.Interceptor
import coil.request.ErrorResult
import coil.request.ImageResult
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.data.knowledge.KnowledgePackManager
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PhotoSourceType
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.local.SourceCount
import com.picnick.app.data.media.DuplicatePhoto
import com.picnick.app.data.media.DuplicatePhotoSource
import com.picnick.app.data.media.DuplicateScanAccess
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.PhotoFileStamp
import com.picnick.app.data.media.SourceAppAlbumSummary
import com.picnick.app.data.media.SourceAppClassifier
import com.picnick.app.data.media.SourceAppGroup
import com.picnick.app.data.media.SourceAppSelection
import com.picnick.app.domain.HybridSearchEngine
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchResultItem
import com.picnick.app.ui.screens.AlbumsScreen
import com.picnick.app.ui.screens.DuplicatePhotosScreen
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.screens.SimilarPhotosScreen
import com.picnick.app.ui.theme.PicnickTheme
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * QA26 回歸測試：
 * - F-078：相簿「螢幕截圖」「下載／存圖」虛擬來源 App 子層（全部、各來源與張數、來源不明、返回、相機維持直入、撤權隱藏）
 * - F-094：搜尋篩選清單加入「重複照片」「相似照片」入口，連至既有掃描頁且不自動掃描、返回保留搜尋
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class, qualifiers = "w411dp-h1600dp")
class F078AndF094UiTest {

    private lateinit var controller: ActivityController<ComponentActivity>
    private val activity: Activity get() = controller.get()

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<PicnickApp>()
        runCatching { WorkManager.initialize(app, Configuration.Builder().build()) }
        Coil.setImageLoader(
            ImageLoader.Builder(app).components {
                add(object : Interceptor {
                    override suspend fun intercept(chain: Interceptor.Chain): ImageResult =
                        ErrorResult(null, chain.request, IllegalStateException("no image in test"))
                })
            }.build()
        )
        controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
    }

    private fun show(content: @Composable () -> Unit) {
        controller.get().setContent { PicnickTheme { content() } }
        pumpMain()
    }

    @Test
    fun f078_albumsScreenshotAndDownloadedOpenVirtualSubAlbums_cameraStaysDirect() {
        val directSourceClicks = mutableListOf<PhotoSourceType>()
        val subAlbumClicks = mutableListOf<Pair<PhotoSourceType, SourceAppSelection>>()

        val screenshotSummary = SourceAppAlbumSummary(
            sourceType = PhotoSourceType.SCREENSHOT,
            totalCount = 3,
            appGroups = listOf(SourceAppGroup("LINE", 2, "")),
            unknownCount = 1
        )
        val downloadedSummary = SourceAppAlbumSummary(
            sourceType = PhotoSourceType.DOWNLOADED,
            totalCount = 2,
            appGroups = listOf(SourceAppGroup("Chrome", 1, "")),
            unknownCount = 1
        )

        show {
            AlbumsScreen(
                eventCapsules = emptyList(),
                categories = emptyList(),
                sourceCounts = listOf(
                    SourceCount(PhotoSourceType.CAMERA.key, 5, ""),
                    SourceCount(PhotoSourceType.DOWNLOADED.key, 2, ""),
                    SourceCount(PhotoSourceType.SCREENSHOT.key, 3, "")
                ),
                sourceAppSummaries = mapOf(
                    PhotoSourceType.SCREENSHOT to screenshotSummary,
                    PhotoSourceType.DOWNLOADED to downloadedSummary
                ),
                smartAlbums = emptyList(),
                buckets = emptyList(),
                onEventCapsuleClick = {},
                onRenameEventCapsule = { _, _ -> },
                onCategoryClick = { _, _ -> },
                onSourceTypeClick = { directSourceClicks += it },
                onSourceAppClick = { type, sel -> subAlbumClicks += (type to sel) },
                onSmartAlbumClick = {},
                onSaveSmartAlbum = { _, _, _, _, _, _, _, _, _ -> },
                onDeleteSmartAlbum = {},
                onBucketClick = {}
            )
        }

        // 相機實拍維持直接進入
        click("相機實拍")
        assertEquals(listOf(PhotoSourceType.CAMERA), directSourceClicks)

        // 點入螢幕截圖 -> 顯示固定三欄方形縮圖卡片：全部、LINE、來源不明（同行三欄）
        click("螢幕截圖")
        waitForText("虛擬來源相簿")
        waitForText("全部")
        waitForText("LINE")
        waitForText("來源不明")
        assertTrue(hasText("3 張"))
        assertTrue(hasText("2 張"))
        assertTrue(hasText("1 張"))
        val allCard = allNodes().first { strings(it).any { s -> s == "全部" } }
        val lineCard = allNodes().first { strings(it).any { s -> s == "LINE" } }
        val unknownCard = allNodes().first { strings(it).any { s -> s == "來源不明" } }
        assertEquals("三欄卡片應位於同一列", allCard.boundsInRoot.top, lineCard.boundsInRoot.top, 4f)
        assertEquals("三欄卡片應位於同一列", lineCard.boundsInRoot.top, unknownCard.boundsInRoot.top, 4f)
        assertTrue("三欄應由左至右排列", allCard.boundsInRoot.left < lineCard.boundsInRoot.left && lineCard.boundsInRoot.left < unknownCard.boundsInRoot.left)

        click("LINE")
        click("來源不明")
        click("全部")
        assertEquals(
            listOf(
                PhotoSourceType.SCREENSHOT to SourceAppSelection.App("LINE"),
                PhotoSourceType.SCREENSHOT to SourceAppSelection.Unknown,
                PhotoSourceType.SCREENSHOT to SourceAppSelection.All
            ),
            subAlbumClicks
        )

        // 返回相簿並改點下載／存圖
        click("返回相簿")
        waitForText("來源智慧分類")
        click("下載／存圖")
        waitForText("Chrome")
        assertTrue(hasText("來源不明"))
        click("Chrome")
        assertEquals(PhotoSourceType.DOWNLOADED to SourceAppSelection.App("Chrome"), subAlbumClicks.last())
    }

    @Test
    fun f078_sourceAppSearchFiltersOnlySelectedSource_andHidesRevokedPhotos() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<PicnickApp>()
        val db = Room.inMemoryDatabaseBuilder(app, PicnickDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val stubEmbedder = object : MultimodalEmbedder {
                override val isReady = false
                override val config = ModelConfig(expectedEmbeddingDim = 4)
                override val lastError: String? = null
                override suspend fun ensureLoaded() = false
                override suspend fun encodeImage(bitmap: android.graphics.Bitmap): FloatArray? = null
                override suspend fun encodeText(query: String): FloatArray? = null
                override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null
            }
            val engine = HybridSearchEngine(
                photoDao = db.photoDao(),
                embedder = stubEmbedder,
                knowledgePackManager = KnowledgePackManager(app),
                eventLabelDao = db.eventLabelDao()
            )
            db.photoDao().insertIgnore(
                listOf(
                    PhotoEntity(
                        mediaId = 1L,
                        contentUri = "content://media/external/images/media/1",
                        displayName = "Screenshot_20250101_120000_LINE.jpg",
                        bucketName = "Screenshots",
                        dateTakenMillis = 3000L,
                        dateModifiedSeconds = 3L,
                        width = 100,
                        height = 100,
                        isScreenshot = true,
                        sourceType = PhotoSourceType.SCREENSHOT.key,
                        sourceApp = "LINE",
                        isVisible = true
                    ),
                    PhotoEntity(
                        mediaId = 2L,
                        contentUri = "content://media/external/images/media/2",
                        displayName = "Screenshot_20250101_120001_Instagram.jpg",
                        bucketName = "Screenshots",
                        dateTakenMillis = 2000L,
                        dateModifiedSeconds = 2L,
                        width = 100,
                        height = 100,
                        isScreenshot = true,
                        sourceType = PhotoSourceType.SCREENSHOT.key,
                        sourceApp = "Instagram",
                        isVisible = true
                    ),
                    PhotoEntity(
                        mediaId = 3L,
                        contentUri = "content://media/external/images/media/3",
                        displayName = "Screenshot_20250101-120002.png",
                        bucketName = "Screenshots",
                        dateTakenMillis = 1000L,
                        dateModifiedSeconds = 1L,
                        width = 100,
                        height = 100,
                        isScreenshot = true,
                        sourceType = PhotoSourceType.SCREENSHOT.key,
                        sourceApp = null,
                        isVisible = true
                    )
                )
            )

            val lineOnly = engine.search(
                SearchFilter(
                    sourceType = PhotoSourceType.SCREENSHOT,
                    onlyScreenshots = true,
                    sourceApp = "LINE"
                )
            )
            assertEquals(listOf(1L), lineOnly.items.map { it.photo.mediaId })

            val unknownOnly = engine.search(
                SearchFilter(
                    sourceType = PhotoSourceType.SCREENSHOT,
                    onlyScreenshots = true,
                    sourceApp = SourceAppClassifier.UNKNOWN_APP_FILTER
                )
            )
            assertEquals(listOf(3L), unknownOnly.items.map { it.photo.mediaId })

            // 撤權隱藏後不可再露出
            db.photoDao().setVisibilityByIds(listOf(1L), false)
            val afterRevoke = engine.search(
                SearchFilter(
                    sourceType = PhotoSourceType.SCREENSHOT,
                    onlyScreenshots = true,
                    sourceApp = "LINE"
                )
            )
            assertTrue(afterRevoke.items.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun f078_clearingSourceOrTogglingScreenshotsNeverLeavesHiddenSourceApp() {
        val app = ApplicationProvider.getApplicationContext<PicnickApp>()
        val vm = PicnickViewModel(app)
        try {
            vm.openSourceAppInSearch(PhotoSourceType.SCREENSHOT, SourceAppSelection.App("LINE"))
            assertEquals("LINE", vm.searchState.value.filter.sourceApp)

            // 取消來源篩選再套其他條件，不得殘留隱形 sourceApp
            vm.setSourceTypeFilter(null)
            assertEquals(null, vm.searchState.value.filter.sourceType)
            assertEquals(null, vm.searchState.value.filter.sourceApp)
            assertEquals(null, vm.searchState.value.activeHeaderTitle)

            vm.setBucketFilter("Screenshots")
            assertEquals(null, vm.searchState.value.filter.sourceApp)

            // 透過 toggleScreenshotsFilter 關閉亦不得殘留 sourceApp
            vm.openSourceAppInSearch(PhotoSourceType.SCREENSHOT, SourceAppSelection.Unknown)
            assertEquals(SourceAppClassifier.UNKNOWN_APP_FILTER, vm.searchState.value.filter.sourceApp)
            vm.toggleScreenshotsFilter()
            assertEquals(null, vm.searchState.value.filter.sourceApp)
            assertEquals(null, vm.searchState.value.activeHeaderTitle)
        } finally {
            vm.cancelAndJoinAll()
        }
    }

    @Test
    fun f094_searchFilterListOpensDuplicateAndSimilarWithoutAutoScan_andReturnPreservesSearch() {
        val samplePhoto = PhotoEntity(
            mediaId = 10L,
            contentUri = "content://media/external/images/media/10",
            displayName = "cat.jpg",
            bucketName = "Camera",
            dateTakenMillis = 1000L,
            dateModifiedSeconds = 1L,
            width = 200,
            height = 200,
            isScreenshot = false
        )
        val searchState = SearchUiState(
            filter = SearchFilter(query = "貓"),
            draftQuery = "貓",
            results = listOf(SearchResultItem(photo = samplePhoto, score = 1f, matchReason = "文字命中")),
            phase = SearchPhase.COMPLETED
        )

        show {
            SearchScreen(
                state = searchState,
                recentSearches = emptyList(),
                smartAlbums = emptyList(),
                cities = emptyList(),
                venues = emptyList(),
                buckets = emptyList(),
                modelState = ModelDownloadState.Ready,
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
                onPhotoClick = { _, _ -> }
            )
        }

        waitForText("找到 1 張照片")
        click("篩選")
        waitForText("重複照片")
        assertTrue(hasText("相似照片"))

        // 進入重複照片掃描頁：不自動掃描（顯示「開始比對」），返回後覆蓋層關閉且保留原本搜尋結果
        click("重複照片")
        waitForText("開始比對")
        assertFalse(hasText("已比對"))
        controller.get().onBackPressedDispatcher.onBackPressed()
        waitUntil("returned from duplicate scan to preserved search") {
            !hasText("開始比對") && !hasText("開始掃描") && hasText("找到 1 張照片") && hasText("貓")
        }
        assertFalse(hasText("開始比對"))
        assertTrue(hasText("找到 1 張照片"))
        assertTrue(hasText("貓"))

        // 進入相似照片掃描頁：不自動掃描（顯示「開始掃描」），返回後覆蓋層關閉且保留原本搜尋結果
        click("篩選")
        waitForText("相似照片")
        click("相似照片")
        waitForText("開始掃描")
        assertFalse(hasText("已掃描"))
        controller.get().onBackPressedDispatcher.onBackPressed()
        waitUntil("returned from similar scan to preserved search") {
            !hasText("開始比對") && !hasText("開始掃描") && hasText("找到 1 張照片") && hasText("貓")
        }
        assertFalse(hasText("開始掃描"))
        assertTrue(hasText("找到 1 張照片"))
        assertTrue(hasText("貓"))
    }

    @Test
    fun f094_searchFilterListInvokesExplicitDuplicateAndSimilarCallbacksWithoutMutatingSearch() {
        var duplicateClicks = 0
        var similarClicks = 0
        val samplePhoto = PhotoEntity(
            mediaId = 11L,
            contentUri = "content://media/external/images/media/11",
            displayName = "dog.jpg",
            bucketName = "Camera",
            dateTakenMillis = 1000L,
            dateModifiedSeconds = 1L,
            width = 200,
            height = 200,
            isScreenshot = false
        )
        val searchState = SearchUiState(
            filter = SearchFilter(query = "狗"),
            draftQuery = "狗",
            results = listOf(SearchResultItem(photo = samplePhoto, score = 1f, matchReason = "文字命中")),
            phase = SearchPhase.COMPLETED
        )

        show {
            SearchScreen(
                state = searchState,
                recentSearches = emptyList(),
                smartAlbums = emptyList(),
                cities = emptyList(),
                venues = emptyList(),
                buckets = emptyList(),
                modelState = ModelDownloadState.Ready,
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
                onOpenDuplicatePhotos = { duplicateClicks++ },
                onOpenSimilarPhotos = { similarClicks++ }
            )
        }

        waitForText("找到 1 張照片")
        click("篩選")
        waitForText("重複照片")
        click("重複照片")
        assertEquals(1, duplicateClicks)
        assertEquals(0, similarClicks)
        assertFalse(hasText("開始比對"))
        assertTrue(hasText("找到 1 張照片"))
        assertTrue(hasText("狗"))

        click("篩選")
        waitForText("相似照片")
        click("相似照片")
        assertEquals(1, duplicateClicks)
        assertEquals(1, similarClicks)
        assertFalse(hasText("開始掃描"))
        assertTrue(hasText("找到 1 張照片"))
        assertTrue(hasText("狗"))
    }

    @Test
    fun qa30_albumsScanEntriesUseRootOverlayCallbacks_noFullscreenDialog_andBackHierarchyPreservesAlbums() {
        val day = 1_704_153_600_000L
        val fakeDupSource = object : DuplicatePhotoSource {
            private val entries = listOf(1L to "sameBytes", 2L to "sameBytes")
            private fun stamp(id: Long, body: String) = PhotoFileStamp(id, body.length.toLong(), 100L, 1L)
            override fun access() = DuplicateScanAccess(MediaAccessLevel.FULL, readsOriginalBytes = true)
            override fun forEachStamp(onStamp: (PhotoFileStamp) -> Unit) =
                entries.forEach { (id, body) -> onStamp(stamp(id, body)) }
            override fun loadPhotos(mediaIds: List<Long>): List<DuplicatePhoto> =
                mediaIds.mapNotNull { id ->
                    val body = entries.firstOrNull { it.first == id }?.second ?: return@mapNotNull null
                    DuplicatePhoto(stamp(id, body), "IMG_$id.jpg", "Camera", day + id * 1000L)
                }
            override fun openStream(mediaId: Long, originalBytes: Boolean): InputStream? =
                entries.firstOrNull { it.first == mediaId }?.second?.toByteArray()?.let(::ByteArrayInputStream)
        }
        var currentOverlay: String? = null

        show {
            var activeOverlay by remember { mutableStateOf<String?>(null) }
            currentOverlay = activeOverlay
            Box(modifier = Modifier.fillMaxSize()) {
                AlbumsScreen(
                    eventCapsules = emptyList(),
                    categories = emptyList(),
                    smartAlbums = emptyList(),
                    buckets = emptyList(),
                    onEventCapsuleClick = {},
                    onRenameEventCapsule = { _, _ -> },
                    onCategoryClick = { _, _ -> },
                    onSmartAlbumClick = {},
                    onSaveSmartAlbum = { _, _, _, _, _, _, _, _, _ -> },
                    onDeleteSmartAlbum = {},
                    onBucketClick = {},
                    onOpenDuplicatePhotos = { activeOverlay = "duplicates" },
                    onOpenSimilarPhotos = { activeOverlay = "similar" }
                )
                if (activeOverlay != null) {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        when (activeOverlay) {
                            "duplicates" -> DuplicatePhotosScreen(
                                onBack = { activeOverlay = null },
                                source = fakeDupSource
                            )
                            "similar" -> SimilarPhotosScreen(
                                onBack = { activeOverlay = null },
                                source = fakeDupSource
                            )
                        }
                    }
                }
            }
        }

        // 1. 相簿 → 尋找重複照片：經根層覆蓋顯示、不自動掃描、不使用全螢幕 Dialog
        waitForText("尋找重複照片")
        click("尋找重複照片")
        waitForText("開始比對")
        assertEquals("duplicates", currentOverlay)
        assertFalse(hasText("已比對"))
        assertFalse("Root overlay entry must not open fullscreen Dialog", ShadowDialog.getLatestDialog()?.isShowing == true)

        // 手動掃描並開啟群組大圖：仍在根層、不開 Dialog；先返回關大圖、再返回才回相簿
        click("開始比對")
        waitForText("共 2 張，封面 IMG_1.jpg")
        click("共 2 張，封面 IMG_1.jpg")
        waitForText("本組第 1 / 2 張")
        assertFalse("Preview in root overlay must not open fullscreen Dialog", ShadowDialog.getLatestDialog()?.isShowing == true)

        controller.get().onBackPressedDispatcher.onBackPressed()
        waitUntil("first back closes preview but stays in duplicate scan") {
            !hasText("本組第 1 / 2 張") && hasText("共 2 張，封面 IMG_1.jpg")
        }
        assertEquals("duplicates", currentOverlay)

        controller.get().onBackPressedDispatcher.onBackPressed()
        waitUntil("second back closes overlay and returns to albums") {
            currentOverlay == null && !hasText("共 2 張，封面 IMG_1.jpg") && hasText("尋找重複照片")
        }
        assertTrue(hasText("尋找相似照片"))

        // 2. 相簿 → 尋找相似照片：經根層覆蓋顯示、不自動掃描、返回回相簿
        click("尋找相似照片")
        waitForText("開始掃描")
        assertEquals("similar", currentOverlay)
        assertFalse(hasText("已掃描"))
        controller.get().onBackPressedDispatcher.onBackPressed()
        waitUntil("back from similar overlay returns to albums") {
            currentOverlay == null && !hasText("開始掃描") && hasText("尋找相似照片")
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

    private fun allNodes(): List<SemanticsNode> {
        val nodes = mutableListOf<SemanticsNode>()
        fun walkNode(node: SemanticsNode) {
            nodes.add(node)
            for (child in node.children) walkNode(child)
        }
        fun walkView(view: View) {
            if (view is ViewRootForTest) walkNode(view.semanticsOwner.rootSemanticsNode)
            if (view is ViewGroup) for (i in 0 until view.childCount) walkView(view.getChildAt(i))
        }
        walkView(activity.window.decorView)
        return nodes
    }

    private fun strings(node: SemanticsNode): List<String> =
        node.config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty() +
            listOfNotNull(node.config.getOrNull(SemanticsProperties.EditableText)?.text) +
            node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    private fun hasText(needle: String): Boolean =
        allNodes().any { node -> strings(node).any { it.contains(needle) } }

    private fun nudgeComposeLayout() {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 2f, 2f, 0)
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 2f, 2f, 0)
        try {
            activity.window.decorView.dispatchTouchEvent(down)
            activity.window.decorView.dispatchTouchEvent(cancel)
        } finally {
            down.recycle()
            cancel.recycle()
        }
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (condition()) return
            nudgeComposeLayout()
        }
        throw AssertionError("Timed out waiting for $description. Visible texts=${allNodes().flatMap(::strings)}")
    }

    private fun waitForText(needle: String) = waitUntil("'$needle'") { hasText(needle) }

    private fun click(needle: String) {
        waitForText(needle)
        val action = allNodes().firstNotNullOfOrNull { node ->
            node.config.getOrNull(SemanticsActions.OnClick)?.action
                ?.takeIf { strings(node).any { it.contains(needle) } }
        } ?: throw AssertionError("No clickable node for '$needle'")
        assertTrue(action.invoke())
        pumpMain()
    }
}
