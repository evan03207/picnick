package com.picnick.app.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.knowledge.KnowledgeSnapshot
import com.picnick.app.data.knowledge.KnowledgeSyncState
import com.picnick.app.data.local.IndexProgressStats
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.ui.screens.IndexSettingsSheet
import com.picnick.app.ui.screens.OnboardingScreen
import com.picnick.app.ui.screens.OnboardingStep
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class PlacePrivacyUiTest {

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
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
                for (i in 0 until view.childCount) {
                    walk(view.getChildAt(i))
                }
            }
        }
        for (root in allRootViews(activity)) {
            walk(root)
        }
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
        throw AssertionError("Timed out waiting for '$needle'. Visible texts=${collectTexts(activity)}")
    }

    private fun waitForTextGone(activity: Activity, needle: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (!hasText(activity, needle)) return
        }
        throw AssertionError("Timed out waiting for '$needle' to disappear. Visible texts=${collectTexts(activity)}")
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

    @Test
    fun reResolvePlaces_cancelDismissConfirmAndReprompt_respectsPerBatchConsentAndPermission() {
        val reResolveCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        val hasAccessState = mutableStateOf(true)
        val placeResolveState = mutableStateOf<PlaceResolveState>(PlaceResolveState.Idle)

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent {
                PicnickTheme {
                    IndexSettingsSheet(
                        stats = IndexProgressStats(10, 10, 10),
                        prefs = IndexingPreferences(),
                        modelState = ModelDownloadState.Ready,
                        modelSizeMb = 120,
                        knowledgeSnapshot = KnowledgeSnapshot(),
                        knowledgeSyncState = KnowledgeSyncState.Idle,
                        placeResolveState = placeResolveState.value,
                        onDismiss = {},
                        onTogglePause = {},
                        onQuickIndexNow = {},
                        onToggleChargingIdleOnly = {},
                        onDownloadModels = {},
                        onDeleteModels = {},
                        onToggleAutoUpdateKnowledge = {},
                        onCheckKnowledgeUpdateNow = {},
                        onReResolvePlaces = { reResolveCalls.incrementAndGet() },
                        onCancelReResolvePlaces = { cancelCalls.incrementAndGet() },
                        hasMediaAccess = hasAccessState.value
                    )
                }
            }
            pumpMain(15)

            // Verify weekly knowledge pack check copy no longer claims zero traffic
            assertFalse(hasText(activity, "無變動零流量"))
            assertTrue(hasText(activity, "非完全零流量"))

            // 1. Clicking button opens confirmation dialog instead of invoking callback
            clickNodeWithText(activity, "精準重解析地點")
            waitForText(activity, "確認精準重解析地點")
            assertTrue(hasText(activity, "系統地理編碼服務"))
            assertTrue(hasText(activity, "不會上傳照片檔案"))
            assertTrue(hasText(activity, "僅限本次批次"))
            assertEquals(0, reResolveCalls.get())

            // 2. Clicking "取消" dismisses dialog without calling callback
            clickNodeWithText(activity, "取消")
            waitForTextGone(activity, "確認精準重解析地點")
            assertEquals(0, reResolveCalls.get())

            // 3. Re-clicking prompts again; Back dismisses dialog without calling callback
            clickNodeWithText(activity, "精準重解析地點")
            waitForText(activity, "確認精準重解析地點")
            val alertDialog = ShadowDialog.getLatestDialog()
            assertNotNull("Expected AlertDialog instance", alertDialog)
            alertDialog.onBackPressed()
            waitForTextGone(activity, "確認精準重解析地點")
            assertEquals(0, reResolveCalls.get())

            // 4. Clicking "僅此次允許" invokes callback exactly once
            clickNodeWithText(activity, "精準重解析地點")
            waitForText(activity, "確認精準重解析地點")
            clickNodeWithText(activity, "僅此次允許")
            waitForTextGone(activity, "確認精準重解析地點")
            assertEquals(1, reResolveCalls.get())

            // 5. Consent is NOT persisted: clicking again prompts again before second invocation
            clickNodeWithText(activity, "精準重解析地點")
            waitForText(activity, "確認精準重解析地點")
            assertEquals(1, reResolveCalls.get())
            clickNodeWithText(activity, "僅此次允許")
            waitForTextGone(activity, "確認精準重解析地點")
            assertEquals(2, reResolveCalls.get())

            // 6. Manual cancel asks first; continue and Back keep the batch running
            val cancelTitle = "要停止精準解析地點嗎？"
            placeResolveState.value = PlaceResolveState.Running(done = 3, total = 10)
            clickNodeWithText(activity, "取消解析")
            waitForText(activity, cancelTitle)
            assertTrue(hasText(activity, "已完成的地點更新會保留"))
            assertEquals(0, cancelCalls.get())
            clickNodeWithText(activity, "繼續解析")
            waitForTextGone(activity, cancelTitle)
            assertEquals(0, cancelCalls.get())

            clickNodeWithText(activity, "取消解析")
            waitForText(activity, cancelTitle)
            ShadowDialog.getLatestDialog().onBackPressed()
            waitForTextGone(activity, cancelTitle)
            assertEquals(0, cancelCalls.get())

            // 6a. Explicit confirmation cancels exactly once
            clickNodeWithText(activity, "取消解析")
            clickNodeWithText(activity, "停止解析")
            waitForTextGone(activity, cancelTitle)
            assertEquals(1, cancelCalls.get())

            // 6b. Batch finishing closes the dialog, and it does not reappear for the next batch
            clickNodeWithText(activity, "取消解析")
            waitForText(activity, cancelTitle)
            placeResolveState.value = PlaceResolveState.Done(updated = 10, total = 10)
            waitForTextGone(activity, cancelTitle)
            placeResolveState.value = PlaceResolveState.Running(done = 0, total = 10)
            waitForText(activity, "取消解析")
            assertFalse(hasText(activity, cancelTitle))
            assertEquals(1, cancelCalls.get())

            // 6c. Revoking access closes the dialog without a manual cancel call
            clickNodeWithText(activity, "取消解析")
            waitForText(activity, cancelTitle)
            hasAccessState.value = false
            waitForTextGone(activity, cancelTitle)
            assertEquals(1, cancelCalls.get())

            // 7. Revoking permission disables re-resolve and prevents launching dialog
            placeResolveState.value = PlaceResolveState.Idle
            hasAccessState.value = false
            pumpMain(10)
            waitForText(activity, "精準重解析地點")
            val disabledNode = allNodes(activity).firstOrNull { node ->
                nodeStrings(node).any { it.contains("精準重解析地點") } &&
                    node.config.getOrNull(SemanticsProperties.Disabled) != null
            }
            assertNotNull("Expected '精準重解析地點' button to be disabled when media access is revoked", disabledNode)
            assertFalse(hasText(activity, "確認精準重解析地點"))
            assertEquals(2, reResolveCalls.get())
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun reenablePlaceReminder_onlyOfferedWhenSuppressed_andDoesNotStartResolving() {
        val suppressed = mutableStateOf(false)
        val reenableCalls = AtomicInteger(0)
        val reResolveCalls = AtomicInteger(0)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent {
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
                        onReResolvePlaces = { reResolveCalls.incrementAndGet() },
                        placeReminderSuppressed = suppressed.value,
                        onReenablePlaceReminder = {
                            reenableCalls.incrementAndGet()
                            suppressed.value = false
                        }
                    )
                }
            }
            pumpMain(15)
            assertFalse(hasText(activity, "重新開啟地點提醒"))

            suppressed.value = true
            waitForText(activity, "重新開啟地點提醒")
            assertTrue(hasText(activity, "不代表同意連網"))
            clickNodeWithText(activity, "重新開啟地點提醒")
            waitForTextGone(activity, "重新開啟地點提醒")
            assertEquals(1, reenableCalls.get())
            assertEquals(0, reResolveCalls.get())
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    fun onboardingScreen_privacyAndLocationCopy_reflectsOfflineBackgroundAndControllableNetwork() {
        val stepState = mutableStateOf(OnboardingStep.PRIVACY)
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        try {
            activity.setContent {
                PicnickTheme {
                    OnboardingScreen(
                        step = stepState.value,
                        accessLevel = MediaAccessLevel.NONE,
                        permissionDeniedOnce = false,
                        notificationGranted = false,
                        showNotificationOption = false,
                        locationGranted = false,
                        modelState = ModelDownloadState.NotDownloaded,
                        modelSizeMb = 120,
                        indexStats = IndexProgressStats(0, 0, 0),
                        isReplay = false,
                        onStepChange = { stepState.value = it },
                        onRequestPhotoPermission = {},
                        onRequestNotificationPermission = {},
                        onRequestLocationPermission = {},
                        onOpenAppSettings = {},
                        onDownloadModels = {},
                        onTryExampleQuery = {},
                        onSkip = {},
                        onComplete = {}
                    )
                }
            }
            pumpMain(10)

            assertFalse(hasText(activity, "僅首次下載語意模型需要網路"))
            assertTrue(hasText(activity, "精準重解析地點"))
            assertTrue(hasText(activity, "每週 Wi-Fi 知識包自動檢查更新"))

            stepState.value = OnboardingStep.PERMISSION
            waitForText(activity, "照片位置資訊（EXIF）")
            assertFalse(hasText(activity, "資料僅留存本機"))
            assertTrue(hasText(activity, "背景索引僅以本機城市表離線比對"))
            assertTrue(hasText(activity, "系統地理編碼服務"))
        } finally {
            controller.pause().stop().destroy()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }
}
