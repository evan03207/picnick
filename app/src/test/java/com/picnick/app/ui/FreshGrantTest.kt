package com.picnick.app.ui

import android.Manifest
import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import android.os.Bundle
import com.picnick.app.MainActivity
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelDownloadState
import com.picnick.app.data.local.PhotoEntity
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.indexing.IndexCoordinator
import com.picnick.app.ui.screens.OnboardingPolicy
import kotlinx.coroutines.flow.first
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class, shadows = [FreshGrantTest.ShadowIndexCoordinator::class])
class FreshGrantTest {

    @Implements(IndexCoordinator::class)
    class ShadowIndexCoordinator {
        @RealObject
        private lateinit var realObject: IndexCoordinator

        companion object {
            val quickStartCalls = AtomicInteger(0)
            val lastQuickStartLimit = AtomicInteger(0)

            /** 設為 true 時只記錄排程、不執行背景索引，避免它的同步與畫面的同步互相取代。 */
            @Volatile var recordOnly = false
            fun reset() {
                quickStartCalls.set(0)
                lastQuickStartLimit.set(0)
                recordOnly = false
            }
        }

        @Implementation
        fun enqueueQuickStart(context: Context, limit: Int, replaceExisting: Boolean) {
            quickStartCalls.incrementAndGet()
            lastQuickStartLimit.set(limit)
            if (recordOnly) return
            Shadow.directlyOn(realObject, IndexCoordinator::class.java)
                .enqueueQuickStart(context, limit, replaceExisting)
        }
    }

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
            uri: android.net.Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val cursor = MatrixCursor(COLUMNS)
            for (id in rows) {
                cursor.addRow(
                    arrayOf<Any?>(
                        id, "KEEP_$id.jpg", "Camera", 1_700_000_000_000L,
                        1_700_000_000L, 200L, 1000, 1000, 0, "image/jpeg", "DCIM/Camera/", 100_000L
                    )
                )
            }
            return cursor
        }
        override fun getType(uri: android.net.Uri): String = "image/jpeg"
        override fun insert(uri: android.net.Uri, values: ContentValues?): android.net.Uri? = null
        override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: android.net.Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }

    private lateinit var app: PicnickApp

    @Before
    fun setUp() {
        resetComposeUiDispatcher()
        ShadowIndexCoordinator.reset()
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
            // Already initialized in this JVM
        }

        app.onCreate()
        Shadows.shadowOf(app).denyPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.POST_NOTIFICATIONS,
            Manifest.permission.ACCESS_MEDIA_LOCATION
        )
        runBlocking { app.container.preferences.preferences.first() }
    }

    @After
    fun tearDown() {
        runCatching { WorkManager.getInstance(app).cancelAllWork().result.get() }
        runCatching { Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS) }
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

    private fun resetAndroidViewModelFactory() {
        val factoryClass = androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory::class.java
        for (field in factoryClass.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers) && field.type == factoryClass) {
                field.isAccessible = true
                field.set(null, null)
            }
        }
    }

    private fun viewModelOf(controller: org.robolectric.android.controller.ActivityController<MainActivity>): PicnickViewModel =
        androidx.lifecycle.ViewModelProvider(controller.get())[PicnickViewModel::class.java]

    private fun destroyController(controller: org.robolectric.android.controller.ActivityController<MainActivity>) {
        val vm = viewModelOf(controller)
        runCatching { controller.pause().stop().destroy() }
        vm.cancelAndJoinAll()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun resetDataStoreSingleton() {
        val prefsKt = Class.forName("com.picnick.app.data.settings.AppPreferencesKt")
        val delegateField = prefsKt.getDeclaredField("dataStore\$delegate").apply { isAccessible = true }
        val delegate = delegateField.get(null) ?: error("dataStore\$delegate was null")
        val instanceField = delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }
        instanceField.set(delegate, null)
    }

    private fun pumpMain(iterations: Int = 20) {
        val looper = Shadows.shadowOf(Looper.getMainLooper())
        repeat(iterations) {
            looper.idleFor(20, java.util.concurrent.TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return
            pumpMain(5)
        }
        assertTrue("Timed out waiting for: $description", condition())
    }

    private fun waitForText(activity: Activity, needle: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            pumpMain(5)
            if (hasText(activity, needle)) return
        }
        val roots = findComposeRoots(activity)
        val decorRoots = mutableListOf<ViewRootForTest>()
        fun walkDecor(v: View) {
            if (v is ViewRootForTest) decorRoots.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walkDecor(v.getChildAt(i))
        }
        walkDecor(activity.window.decorView)
        val prefsSnap = runCatching { runBlocking { app.container.preferences.preferences.first() } }.getOrNull()
        throw AssertionError(
            "Timed out waiting for text '$needle'. Visible texts: ${collectTexts(activity)} | prefs=$prefsSnap"
        )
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
        val windowViews = runCatching {
            val wmgClass = Class.forName("android.view.WindowManagerGlobal")
            val instance = wmgClass.getMethod("getInstance").invoke(null)
            @Suppress("UNCHECKED_CAST")
            wmgClass.getMethod("getWindowViews").invoke(instance) as? List<View>
        }.getOrNull()
        if (!windowViews.isNullOrEmpty()) {
            for (wv in windowViews) {
                walk(wv)
            }
        } else {
            walk(activity.window.decorView)
        }
        return result
    }

    private fun allNodes(activity: Activity): List<SemanticsNode> {
        val nodes = mutableListOf<SemanticsNode>()
        fun walk(node: SemanticsNode) {
            nodes.add(node)
            for (child in node.children) {
                walk(child)
            }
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

    private fun clickNodeWithText(activity: Activity, needle: String) {
        waitForText(activity, needle)
        val target = allNodes(activity).firstOrNull { node ->
            nodeStrings(node).any { it == needle || it.contains(needle) } &&
                node.config.getOrNull(SemanticsActions.OnClick) != null
        } ?: allNodes(activity).firstOrNull { node ->
            nodeStrings(node).any { it == needle || it.contains(needle) }
        }
        assertNotNull("Could not find node matching '$needle'. Texts=${collectTexts(activity)}", target)

        var cursor: SemanticsNode? = target
        while (cursor != null) {
            val action = cursor.config.getOrNull(SemanticsActions.OnClick)?.action
            if (action != null) {
                assertTrue("Click action returned false for '$needle'", action.invoke())
                pumpMain(15)
                return
            }
            cursor = cursor.parent
        }
        throw AssertionError("No clickable ancestor found for '$needle'")
    }

    // ==================== OnboardingPolicy Unit Tests ====================

    @Test
    fun onboardingPolicy_activeSessionHandlesPartialFullAndExistingUsers() {
        val fresh = IndexingPreferences(onboardingCompletedVersion = 0, quickStartCompleted = false)

        // Fresh NONE starts onboarding
        assertTrue(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.NONE, inActiveSession = false))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.NONE, inActiveSession = false))

        // Without active session, PARTIAL / FULL indicates pre-existing granted user -> silent upgrade
        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.PARTIAL, inActiveSession = false))
        assertTrue(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.PARTIAL, inActiveSession = false))

        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.FULL, inActiveSession = false))
        assertTrue(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.FULL, inActiveSession = false))

        // With active session (QA-39), PARTIAL / FULL during onboarding stays in onboarding and does NOT silently upgrade
        assertTrue(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.PARTIAL, inActiveSession = true))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.PARTIAL, inActiveSession = true))

        assertTrue(OnboardingPolicy.shouldAutoShowOnboarding(fresh, MediaAccessLevel.FULL, inActiveSession = true))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(fresh, MediaAccessLevel.FULL, inActiveSession = true))

        // Persisted onboardingInProgress flag preserves active session across OS process recreation
        val inProgress = fresh.copy(onboardingInProgress = true)
        assertTrue(OnboardingPolicy.shouldAutoShowOnboarding(inProgress, MediaAccessLevel.FULL, inActiveSession = false))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(inProgress, MediaAccessLevel.FULL, inActiveSession = false))

        // Completed version never auto-shows or re-upgrades
        val completed = IndexingPreferences(onboardingCompletedVersion = AppPreferences.CURRENT_ONBOARDING_VERSION)
        assertFalse(OnboardingPolicy.shouldAutoShowOnboarding(completed, MediaAccessLevel.FULL, inActiveSession = true))
        assertFalse(OnboardingPolicy.shouldSilentlyUpgradeExistingUser(completed, MediaAccessLevel.FULL, inActiveSession = false))
    }

    // ==================== QA-39 MainActivity Flow Tests ====================

    private fun dispatchPermissionResult(
        controller: org.robolectric.android.controller.ActivityController<MainActivity>,
        grantResults: IntArray
    ) {
        val activity = controller.get()
        val permReq = Shadows.shadowOf(activity).lastRequestedPermission
        assertNotNull("Expected a pending permission request", permReq)
        controller.pause()
        runCatching { ReflectionHelpers.setField(activity, "mHasCurrentPermissionsRequest", false) }
        activity.onRequestPermissionsResult(permReq.requestCode, permReq.requestedPermissions, grantResults)
        controller.resume()
        pumpMain(25)
    }

    @Test
    fun freshFullGrantAtStep2_reachesStep3AndSchedulesQuickStartOnce() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "新手導覽 · 1 / 3")
            clickNodeWithText(activity, "開始設定")
            waitForText(activity, "新手導覽 · 2 / 3")

            clickNodeWithText(activity, "授權相片存取")
            val permReq = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(permReq)

            Shadows.shadowOf(app).grantPermissions(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            dispatchPermissionResult(
                controller,
                IntArray(permReq.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED }
            )

            // Must remain on Step 2 with granted status & Continue button (NOT skipped as existing user)
            waitForText(activity, "已授權完整相片存取")
            assertTrue(hasText(activity, "新手導覽 · 2 / 3"))
            waitUntil("enqueueQuickStart scheduled once") { ShadowIndexCoordinator.quickStartCalls.get() >= 1 }
            assertEquals(1, ShadowIndexCoordinator.quickStartCalls.get())
            assertEquals(Int.MAX_VALUE, ShadowIndexCoordinator.lastQuickStartLimit.get())

            // Must NOT have marked onboarding complete yet
            val prefsMid = runBlocking { app.container.preferences.preferences.first() }
            assertEquals(0, prefsMid.onboardingCompletedVersion)

            // Clicking Continue reaches Step 3 (MODEL_AND_INDEX)
            clickNodeWithText(activity, "繼續")
            waitForText(activity, "新手導覽 · 3 / 3")
            waitForText(activity, "離線模型與索引狀態")
            assertEquals(1, ShadowIndexCoordinator.quickStartCalls.get())
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun freshPartialGrantAtStep2_reachesStep3AndSchedulesQuickStartOnce() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "開始設定")
            clickNodeWithText(activity, "開始設定")
            waitForText(activity, "授權相片存取")

            clickNodeWithText(activity, "授權相片存取")
            val permReq = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(permReq)

            Shadows.shadowOf(app).denyPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            val results = permReq.requestedPermissions.map { perm ->
                if (perm == Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) {
                    PackageManager.PERMISSION_GRANTED
                } else {
                    PackageManager.PERMISSION_DENIED
                }
            }.toIntArray()
            dispatchPermissionResult(controller, results)

            waitForText(activity, "已授權部分相片")
            assertTrue(hasText(activity, "重新選擇相片"))
            waitUntil("enqueueQuickStart scheduled once") { ShadowIndexCoordinator.quickStartCalls.get() >= 1 }
            assertEquals(1, ShadowIndexCoordinator.quickStartCalls.get())

            clickNodeWithText(activity, "繼續")
            waitForText(activity, "新手導覽 · 3 / 3")
            waitForText(activity, "離線模型與索引狀態")
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun denyThenRetryThenGrant_reachesStep3() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            clickNodeWithText(activity, "開始設定")
            clickNodeWithText(activity, "授權相片存取")

            val firstReq = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(firstReq)
            dispatchPermissionResult(
                controller,
                IntArray(firstReq.requestedPermissions.size) { PackageManager.PERMISSION_DENIED }
            )

            waitForText(activity, "尚未取得相片權限")
            assertTrue(hasText(activity, "重試授權"))
            assertEquals(0, ShadowIndexCoordinator.quickStartCalls.get())

            clickNodeWithText(activity, "重試授權")
            val retryReq = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(retryReq)
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            dispatchPermissionResult(
                controller,
                IntArray(retryReq.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED }
            )

            waitForText(activity, "已授權完整相片存取")
            clickNodeWithText(activity, "繼續")
            waitForText(activity, "新手導覽 · 3 / 3")
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun returnFromSystemSettings_withGrant_staysInStep2AndReachesStep3() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            clickNodeWithText(activity, "開始設定")
            clickNodeWithText(activity, "授權相片存取")

            val req = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(req)
            dispatchPermissionResult(
                controller,
                IntArray(req.requestedPermissions.size) { PackageManager.PERMISSION_DENIED }
            )

            clickNodeWithText(activity, "前往系統設定")
            val settingsIntent = Shadows.shadowOf(activity).nextStartedActivity
            assertNotNull(settingsIntent)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settingsIntent.action)

            // User grants permission in system Settings and returns (ON_RESUME)
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            controller.pause().resume()
            pumpMain(25)

            waitForText(activity, "已授權完整相片存取")
            assertTrue(hasText(activity, "新手導覽 · 2 / 3"))
            waitUntil("enqueueQuickStart scheduled once on resume") { ShadowIndexCoordinator.quickStartCalls.get() >= 1 }
            assertEquals(1, ShadowIndexCoordinator.quickStartCalls.get())

            clickNodeWithText(activity, "繼續")
            waitForText(activity, "新手導覽 · 3 / 3")
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun rotationAndStateRestoration_preservesActiveOnboardingAndStep() {
        var controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        var activity = controller.get()
        val savedState = Bundle()
        try {
            clickNodeWithText(activity, "開始設定")
            clickNodeWithText(activity, "授權相片存取")
            val req = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(req)
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            dispatchPermissionResult(
                controller,
                IntArray(req.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED }
            )
            waitForText(activity, "已授權完整相片存取")

            // Simulate activity recreation (e.g. rotation / process state restoration)
            val firstVm = viewModelOf(controller)
            controller.saveInstanceState(savedState).pause().stop().destroy()
            firstVm.cancelAndJoinAll()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            controller = Robolectric.buildActivity(MainActivity::class.java)
                .create(savedState)
                .postCreate(savedState)
                .start()
                .resume()
                .visible()
            activity = controller.get()
            waitForText(activity, "新手導覽 · 2 / 3")
            waitForText(activity, "已授權完整相片存取")

            clickNodeWithText(activity, "繼續")
            waitForText(activity, "新手導覽 · 3 / 3")

            val savedStep3 = Bundle()
            val secondVm = viewModelOf(controller)
            controller.saveInstanceState(savedStep3).pause().stop().destroy()
            secondVm.cancelAndJoinAll()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            controller = Robolectric.buildActivity(MainActivity::class.java)
                .create(savedStep3)
                .postCreate(savedStep3)
                .start()
                .resume()
                .visible()
            activity = controller.get()
            waitForText(activity, "新手導覽 · 3 / 3")
            waitForText(activity, "離線模型與索引狀態")
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun downloadLaterAtStep3_completesOnboardingAndEntersMainScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            clickNodeWithText(activity, "開始設定")
            clickNodeWithText(activity, "授權相片存取")
            val req = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(req)
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            dispatchPermissionResult(
                controller,
                IntArray(req.requestedPermissions.size) { PackageManager.PERMISSION_GRANTED }
            )
            clickNodeWithText(activity, "繼續")
            waitForText(activity, "稍後再下載，開始使用")
            clickNodeWithText(activity, "稍後再下載，開始使用")

            waitForText(activity, "搜尋")
            assertTrue(hasText(activity, "相簿"))
            assertTrue(hasText(activity, "時間軸"))

            waitUntil("onboardingCompletedVersion persisted") {
                val p = runBlocking { app.container.preferences.preferences.first() }
                p.onboardingCompletedVersion == AppPreferences.CURRENT_ONBOARDING_VERSION && !p.onboardingInProgress
            }
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun skipOnboarding_entersUnauthorizedHomeWithoutStartingScan() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "先略過")
            clickNodeWithText(activity, "先略過")

            waitForText(activity, "尚未授權相片存取")
            assertEquals(0, ShadowIndexCoordinator.quickStartCalls.get())

            waitUntil("onboardingCompletedVersion persisted after skip") {
                val p = runBlocking { app.container.preferences.preferences.first() }
                p.onboardingCompletedVersion == AppPreferences.CURRENT_ONBOARDING_VERSION && !p.onboardingInProgress
            }
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun replayOnboardingFromSettings_doesNotClearIndexOrStartDownload() {
        EmptyMediaProvider.rows = listOf(99L)
        runBlocking {
            app.container.preferences.setOnboardingCompletedVersion(AppPreferences.CURRENT_ONBOARDING_VERSION)
            app.container.photoDao.upsertReplace(
                listOf(
                    PhotoEntity(
                        mediaId = 99L,
                        contentUri = "content://media/external/images/media/99",
                        displayName = "KEEP_99.jpg",
                        bucketName = "Camera",
                        dateTakenMillis = 1_700_000_000_000L,
                        dateModifiedSeconds = 200L,
                        width = 1000,
                        height = 1000,
                        isScreenshot = false,
                        ocrText = "keep_ocr",
                        ocrSearchTokens = "keep_ocr",
                        indexedAtMillis = 500L,
                        isVisible = true
                    )
                )
            )
        }
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "搜尋")
            clickNodeWithText(activity, "索引狀態與設定")
            waitForText(activity, "重看新手使用導覽")
            clickNodeWithText(activity, "重看新手使用導覽")

            waitForText(activity, "導覽重播 · 1 / 3")
            assertTrue(app.container.modelManager.state.value is ModelDownloadState.NotDownloaded)
            val preserved = runBlocking { app.container.photoDao.getPhoto(99L) }
            assertNotNull(preserved)
            assertEquals("keep_ocr", preserved!!.ocrText)

            clickNodeWithText(activity, "結束導覽")
            waitForText(activity, "搜尋")
            assertNotNull(runBlocking { app.container.photoDao.getPhoto(99L) })
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun existingUserWithPreGrantedPermission_silentlyUpgradesWithoutShowingOnboarding() {
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "搜尋")
            assertFalse(hasText(activity, "歡迎使用 Picnick"))

            waitUntil("existing user silently upgraded") {
                val p = runBlocking { app.container.preferences.preferences.first() }
                p.onboardingCompletedVersion == AppPreferences.CURRENT_ONBOARDING_VERSION && !p.onboardingInProgress
            }
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun coldProcessRestartDuringOnboardingAfterGrant_preservesOnboardingWithoutSkippingStep3() {
        // Simulate process death during onboarding after granting permission (onboardingInProgress=true, no savedInstanceState)
        runBlocking {
            app.container.preferences.setOnboardingInProgress(true)
        }
        resetAndroidViewModelFactory()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)

        // Create Activity so PicnickViewModel initializes & prefsReady becomes true before Lifecycle reaches STARTED
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = controller.get()
        val vm = androidx.lifecycle.ViewModelProvider(activity)[PicnickViewModel::class.java]
        waitUntil("prefsReady becomes true") {
            pumpMain(2)
            vm.prefsReady.value
        }

        controller.start().postCreate(null).resume().visible()
        try {
            waitUntil("UI renders either onboarding or main") {
                pumpMain(5)
                hasText(activity, "新手導覽") || hasText(activity, "搜尋")
            }
            pumpMain(20)
            val prefsAfter = runBlocking { app.container.preferences.preferences.first() }
            assertEquals(
                "onboardingCompletedVersion must remain 0 while onboardingInProgress=true",
                0,
                prefsAfter.onboardingCompletedVersion
            )
            assertTrue(
                "Onboarding must remain visible instead of skipping Step 3. Texts=${collectTexts(activity)}",
                hasText(activity, "新手導覽")
            )
        } finally {
            destroyController(controller)
        }
    }

    @Test
    fun permissionDeniedWhileResumed_thenReturnFromSettingsWithGrant_syncsAndSchedulesQuickStart() {
        EmptyMediaProvider.rows = listOf(101L)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            waitForText(activity, "開始設定")
            clickNodeWithText(activity, "開始設定")
            clickNodeWithText(activity, "授權相片存取")

            val req = Shadows.shadowOf(activity).lastRequestedPermission
            assertNotNull(req)
            // Deliver denial result without an intervening pause/resume cycle (e.g. multi-resume or pre-result resume)
            runCatching { ReflectionHelpers.setField(activity, "mHasCurrentPermissionsRequest", false) }
            activity.onRequestPermissionsResult(
                req.requestCode,
                req.requestedPermissions,
                IntArray(req.requestedPermissions.size) { PackageManager.PERMISSION_DENIED }
            )
            pumpMain(20)

            clickNodeWithText(activity, "前往系統設定")
            Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
            controller.pause().resume()
            pumpMain(30)

            assertTrue(
                "Returning from Settings after granting permission must enqueueQuickStart",
                ShadowIndexCoordinator.quickStartCalls.get() >= 1
            )
            val syncedIds = runBlocking { app.container.photoDao.getAllMediaIds() }
            assertEquals(listOf(101L), syncedIds)
        } finally {
            destroyController(controller)
        }
    }

    /** F-064：部分授權由 A 改選 B，層級始終是 PARTIAL；回前景後 A 須消失，B 須出現並排入索引 */
    @Test
    fun partialReselectionOnResume_hidesOldPhotosAndQueuesNewOnesForIndexing() {
        ShadowIndexCoordinator.recordOnly = true
        val dao = app.container.photoDao
        val oldIds = setOf(201L, 202L)
        val newIds = setOf(203L, 204L)
        EmptyMediaProvider.rows = oldIds.toList()
        runBlocking {
            app.container.preferences.setOnboardingCompletedVersion(AppPreferences.CURRENT_ONBOARDING_VERSION)
        }
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val vm = viewModelOf(controller)
            fun waitForSync() = waitUntil("access sync finished") {
                ReflectionHelpers.getField<kotlinx.coroutines.Job?>(vm, "accessSyncJob")?.isActive != true
            }
            fun returnToForeground() {
                controller.pause().resume()
                waitForSync()
            }
            fun timelineIds() = vm.timelinePhotos.value.map { it.mediaId }.toSet()

            waitForText(controller.get(), "搜尋")
            waitUntil("first selection shown") { timelineIds() == oldIds }
            waitUntil("first selection queued") { ShadowIndexCoordinator.quickStartCalls.get() >= 1 }
            pumpMain()
            waitForSync()
            // 第一批已索引完成
            runBlocking {
                dao.upsertReplace(oldIds.map { id -> dao.getPhoto(id)!!.copy(indexedAtMillis = 500L) })
            }
            val queued = ShadowIndexCoordinator.quickStartCalls.get()

            returnToForeground()
            assertEquals(oldIds, runBlocking { dao.getAllMediaIds() }.toSet())
            assertEquals("沒有新照片時不重排索引", queued, ShadowIndexCoordinator.quickStartCalls.get())

            EmptyMediaProvider.rows = newIds.toList()
            returnToForeground()

            assertEquals(newIds, runBlocking { dao.getAllMediaIds() }.toSet())
            waitUntil("timeline shows only the new selection") { timelineIds() == newIds }
            for (id in oldIds) {
                assertEquals("photo $id", null, runBlocking { vm.observePhoto(id).first() })
                // 只隱藏、不刪除，重新選回時保留原有索引
                assertEquals("photo $id", false, runBlocking { dao.getPhotoVisibilityStamp(id) }?.isVisible)
            }
            assertEquals("改選的新照片須排入索引", queued + 1, ShadowIndexCoordinator.quickStartCalls.get())
        } finally {
            destroyController(controller)
        }
    }
}
