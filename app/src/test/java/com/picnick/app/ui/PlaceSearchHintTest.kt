package com.picnick.app.ui

import android.app.Activity
import android.content.Context
import android.os.Looper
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
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.geo.PhotoIdentity
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.KnowledgeSyncState
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.domain.InferredChip
import com.picnick.app.domain.SearchFilter
import com.picnick.app.domain.SearchScope
import com.picnick.app.ui.screens.IndexSettingsSheet
import com.picnick.app.ui.screens.PlacePrecisionHintPrefs
import com.picnick.app.ui.screens.SearchScreen
import com.picnick.app.ui.screens.shouldShowPrecisePlaceHint
import com.picnick.app.ui.theme.PicnickTheme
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class PlaceSearchHintTest {

    private lateinit var app: PicnickApp

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences(PlacePrecisionHintPrefs.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        runCatching { Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS) }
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

    private fun pumpMain(iterations: Int = 10) {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(iterations) {
            Snapshot.sendApplyNotifications()
            looper.idleFor(20, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }

    private fun allRootViews(activity: Activity): List<View> {
        val views = LinkedHashSet<View>()
        views.add(activity.window.decorView)
        runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val instance = wmgClass.getMethod("getInstance").invoke(null)
            val viewsField = wmgClass.getDeclaredField("mViews").apply { isAccessible = true }
            val list = viewsField.get(instance) as? List<*>
            list?.forEach { v -> if (v is View) views.add(v) }
        }
        return views.toList()
    }

    private fun findComposeRoots(activity: Activity): List<ViewRootForTest> {
        val result = mutableListOf<ViewRootForTest>()
        fun walk(view: View) {
            if (view is ViewRootForTest) result.add(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        for (root in allRootViews(activity)) walk(root)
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

    private fun hasText(activity: Activity, needle: String): Boolean =
        allNodes(activity).any { node -> nodeStrings(node).any { it.contains(needle) } }

    private fun waitForText(activity: Activity, needle: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (hasText(activity, needle)) return
        }
        throw AssertionError("Timed out waiting for '$needle'")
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

    private fun mountSearchScreen(
        stateHolder: MutableState<SearchUiState>,
        fontScale: Float = 1.0f,
        onOpenSettings: () -> Unit = {},
        hintHolder: MutableState<PlaceHintState> = mutableStateOf(PlaceHintState.Intro(batchOf(1L))),
        onResolvePlaceBatch: (PlaceResolveBatch) -> Unit = {},
        onSnoozePlaceHint: (PlaceResolveBatch) -> Unit = {},
        onConfirmOldPlacesHandled: () -> Unit = {}
    ): ActivityController<ComponentActivity> {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        controller.get().setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 2.0f, fontScale = fontScale)) {
                PicnickTheme {
                    SearchScreen(
                        state = stateHolder.value,
                        recentSearches = emptyList(),
                        smartAlbums = emptyList(),
                        cities = listOf("台北"),
                        venues = emptyList(),
                        buckets = emptyList(),
                        modelState = ModelDownloadState.Ready,
                        indexStats = IndexProgressStats(10, 10, 10),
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
                        onOpenSettings = onOpenSettings,
                        onPhotoClick = { _, _ -> },
                        placeHint = hintHolder.value,
                        onResolvePlaceBatch = onResolvePlaceBatch,
                        onSnoozePlaceHint = onSnoozePlaceHint,
                        onConfirmOldPlacesHandled = onConfirmOldPlacesHandled
                    )
                }
            }
        }
        pumpMain(10)
        return controller
    }

    private fun batchOf(vararg ids: Long) =
        PlaceResolveBatch(ids.map { PhotoIdentity(it, it, 1L) }.toSet())

    @Test
    fun placeHintBanner_asksConsentForTheBatchTheUserSaw() {
        val resolved = mutableListOf<PlaceResolveBatch>()
        val snoozed = mutableListOf<PlaceResolveBatch>()
        val oldHandledCalls = AtomicInteger(0)
        val seen = batchOf(1L, 2L, 3L)
        val grown = batchOf(1L, 2L, 3L, 4L)
        val hintHolder = mutableStateOf<PlaceHintState>(PlaceHintState.Pending(seen))
        val controller = mountSearchScreen(
            stateHolder = mutableStateOf(
                SearchUiState(filter = SearchFilter(cityName = "台北"), phase = SearchPhase.COMPLETED)
            ),
            hintHolder = hintHolder,
            onResolvePlaceBatch = { resolved += it },
            onSnoozePlaceHint = { snoozed += it },
            onConfirmOldPlacesHandled = { oldHandledCalls.incrementAndGet() }
        )
        val consent = "GPS 經緯度會交由系統地理編碼服務"
        try {
            val activity = controller.get()
            waitForText(activity, "有 3 張照片尚未精準解析，要立即解析嗎？")

            // Cancelling the consent sends nothing
            clickNodeWithText(activity, "立即解析")
            waitForText(activity, consent)
            assertTrue(hasText(activity, "可能會連線網路"))
            clickNodeWithText(activity, "取消")
            assertFalse(hasText(activity, consent))
            assertTrue(resolved.isEmpty())

            // A photo arriving while the consent is open is not part of what the user agreed to
            clickNodeWithText(activity, "立即解析")
            waitForText(activity, "確認解析這 3 張照片的地點")
            hintHolder.value = PlaceHintState.Pending(grown)
            pumpMain(10)
            assertTrue(hasText(activity, "確認解析這 3 張照片的地點"))
            clickNodeWithText(activity, "僅此次允許")
            assertEquals(listOf(seen), resolved)
            assertFalse(hasText(activity, consent))

            waitForText(activity, "有 4 張照片尚未精準解析，要立即解析嗎？")
            clickNodeWithText(activity, "稍後")
            assertEquals(listOf(grown), snoozed)

            // Resolving or losing access hides the banner and any open consent
            clickNodeWithText(activity, "立即解析")
            waitForText(activity, consent)
            hintHolder.value = PlaceHintState.Hidden
            pumpMain(10)
            assertFalse(hasText(activity, consent))
            assertFalse(hasText(activity, "尚未精準解析"))

            // Upgrade question: both answers, and re-checking also needs consent
            val old = seen.copy(answersOldPhotosQuestion = true)
            hintHolder.value = PlaceHintState.OldPhotosQuestion(old)
            waitForText(activity, "有 3 張舊照片沒有精準解析紀錄")
            assertFalse("A closed consent must not reappear", hasText(activity, consent))
            clickNodeWithText(activity, "已處理舊照片")
            assertEquals(1, oldHandledCalls.get())
            clickNodeWithText(activity, "重新核對")
            waitForText(activity, consent)
            assertEquals(1, resolved.size)
            clickNodeWithText(activity, "僅此次允許")
            assertEquals(listOf(seen, old), resolved)

            // Re-enabling the reminder from settings brings the banner back without reopening the screen
            clickNodeWithText(activity, "不要，不再提醒")
            assertFalse(hasText(activity, "舊照片沒有精準解析紀錄"))
            PlacePrecisionHintPrefs.reenable(app)
            waitForText(activity, "有 3 張舊照片沒有精準解析紀錄")
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun hintPolicy_onlyShowsOnCompletedConfirmedPlaceSearchAndRespectsPermanentDismiss() {
        // Non-location queries and draft typing must never show the hint
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(filter = SearchFilter(query = "貓"), phase = SearchPhase.COMPLETED),
                permanentlyDismissed = false
            )
        )
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(
                    filter = SearchFilter(query = "截圖"),
                    inferredChips = listOf(InferredChip("auto_source_screenshot", "已直接篩選：螢幕截圖")),
                    phase = SearchPhase.COMPLETED
                ),
                permanentlyDismissed = false
            )
        )
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(draftQuery = "台北", filter = SearchFilter(cityName = "台北"), phase = SearchPhase.IDLE),
                permanentlyDismissed = false
            )
        )
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(filter = SearchFilter(cityName = "台北"), phase = SearchPhase.SEARCHING_LIGHT),
                permanentlyDismissed = false
            )
        )

        // Confirmed location searches in COMPLETED show the hint
        assertTrue(
            shouldShowPrecisePlaceHint(
                SearchUiState(filter = SearchFilter(cityName = "台北"), phase = SearchPhase.COMPLETED),
                permanentlyDismissed = false
            )
        )
        assertTrue(
            shouldShowPrecisePlaceHint(
                SearchUiState(
                    filter = SearchFilter(query = "台北"),
                    inferredChips = listOf(InferredChip("auto_loc_台北", "📍 地點：台北")),
                    phase = SearchPhase.COMPLETED
                ),
                permanentlyDismissed = false
            )
        )
        assertTrue(
            shouldShowPrecisePlaceHint(
                SearchUiState(
                    filter = SearchFilter(query = "大巨蛋", scope = SearchScope.EVENT_PLACE),
                    inferredChips = listOf(InferredChip("direct_venue_taipei_dome", "地點：大巨蛋")),
                    phase = SearchPhase.COMPLETED
                ),
                permanentlyDismissed = false
            )
        )

        // The event/place scope alone does not confirm a place
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(
                    filter = SearchFilter(query = "大巨蛋", scope = SearchScope.EVENT_PLACE),
                    phase = SearchPhase.COMPLETED
                ),
                permanentlyDismissed = false
            )
        )
        // Holiday and event searches are not place searches, even when the event implies a venue
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(
                    filter = SearchFilter(query = "聖誕節", scope = SearchScope.EVENT_PLACE),
                    inferredChips = listOf(InferredChip("holiday_christmas_2025", "聖誕節（2025）")),
                    phase = SearchPhase.COMPLETED
                ),
                permanentlyDismissed = false
            )
        )
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(
                    filter = SearchFilter(query = "漫展"),
                    inferredChips = listOf(
                        InferredChip("event_date_expo", "時間：2025-02-01 ~ 2025-02-02"),
                        InferredChip("event_expo_venue_hall", "地點：展覽館")
                    ),
                    phase = SearchPhase.COMPLETED
                ),
                permanentlyDismissed = false
            )
        )

        // Permanently dismissed suppresses all proactive hints
        assertFalse(
            shouldShowPrecisePlaceHint(
                SearchUiState(filter = SearchFilter(cityName = "台北"), phase = SearchPhase.COMPLETED),
                permanentlyDismissed = true
            )
        )
    }

    @Test
    fun placeHintBanner_openSettingsAndPermanentDismissPersistAcrossRelaunchWithoutAffectingManualDialog() {
        val openSettingsCalls = AtomicInteger(0)
        val stateHolder = mutableStateOf(
            SearchUiState(filter = SearchFilter(query = "截圖"), phase = SearchPhase.COMPLETED)
        )

        val controller1 = mountSearchScreen(
            stateHolder = stateHolder,
            fontScale = 1.6f,
            onOpenSettings = { openSettingsCalls.incrementAndGet() }
        )
        try {
            val activity1 = controller1.get()
            // Non-location completed search: hint must NOT appear
            assertFalse(hasText(activity1, "想找更精確的地點？"))

            // Confirmed place search (explicit city filter): non-blocking hint appears
            stateHolder.value = SearchUiState(
                filter = SearchFilter(cityName = "台北"),
                phase = SearchPhase.COMPLETED
            )
            waitForText(activity1, "想找更精確的地點？")
            waitForText(activity1, "前往設定")
            waitForText(activity1, "不要，不再提醒")

            // Clicking "前往設定" delegates to onOpenSettings only
            clickNodeWithText(activity1, "前往設定")
            assertEquals(1, openSettingsCalls.get())
            assertFalse(PlacePrecisionHintPrefs.isDismissed(app))

            // Clicking "不要，不再提醒" hides banner and persists in private SharedPreferences
            clickNodeWithText(activity1, "不要，不再提醒")
            assertFalse(hasText(activity1, "想找更精確的地點？"))
            assertTrue(PlacePrecisionHintPrefs.isDismissed(app))
        } finally {
            controller1.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }

        // Simulate app relaunch: fresh Activity + SearchScreen with confirmed place search stays silent
        val relaunchState = mutableStateOf(
            SearchUiState(
                filter = SearchFilter(query = "台北"),
                inferredChips = listOf(InferredChip("auto_loc_台北", "📍 地點：台北")),
                phase = SearchPhase.COMPLETED
            )
        )
        val controller2 = mountSearchScreen(stateHolder = relaunchState)
        try {
            val activity2 = controller2.get()
            pumpMain(10)
            assertFalse(hasText(activity2, "想找更精確的地點？"))
        } finally {
            controller2.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }

        // Permanent dismissal of proactive hint does NOT affect manual IndexSettingsSheet confirmation
        val manualReResolveCalls = AtomicInteger(0)
        val controller3 = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity3 = controller3.get()
            activity3.setContent {
                PicnickTheme {
                    IndexSettingsSheet(
                        stats = IndexProgressStats(10, 10, 10),
                        prefs = IndexingPreferences(),
                        modelState = ModelDownloadState.Ready,
                        modelSizeMb = 120,
                        knowledgeSnapshot = KnowledgeSnapshot(),
                        knowledgeSyncState = KnowledgeSyncState.Idle,
                        placeResolveState = PlaceResolveState.Idle,
                        onDismiss = {},
                        onTogglePause = {},
                        onQuickIndexNow = {},
                        onToggleChargingIdleOnly = {},
                        onDownloadModels = {},
                        onDeleteModels = {},
                        onToggleAutoUpdateKnowledge = {},
                        onCheckKnowledgeUpdateNow = {},
                        onReResolvePlaces = { manualReResolveCalls.incrementAndGet() }
                    )
                }
            }
            pumpMain(15)
            clickNodeWithText(activity3, "精準重解析地點")
            waitForText(activity3, "確認精準重解析地點")
            assertEquals(0, manualReResolveCalls.get())
        } finally {
            controller3.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }
}
