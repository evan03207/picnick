package com.picnick.app.indexing

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.BatteryManager
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.provider.MediaStore
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker.Result
import androidx.work.ProgressUpdater
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import com.picnick.app.MainActivity
import com.picnick.app.PicnickApp
import com.picnick.app.ai.ModelConfig
import com.picnick.app.ai.MultimodalEmbedder
import com.picnick.app.ai.smallModelSpecs
import com.picnick.app.ai.useSpecs
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.PhotoScanKind
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.cancelAndJoinAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 自動索引在鎖屏且未接電源時讓出，並能接續而不遺漏、重做或假裝完成。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class PhotoIndexLockedTest {

    private class FakeMediaProvider : ContentProvider() {
        @Volatile
        var ids: List<Long> = emptyList()
        lateinit var image: File

        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            val cursor = MatrixCursor(COLUMNS)
            ids.forEach { id ->
                cursor.addRow(
                    arrayOf<Any?>(
                        id, "IMG_$id.jpg", "Camera", BASE_TIME - id * 1000L, BASE_TIME / 1000L, 200L,
                        64, 64, 0, "image/jpeg", "DCIM/Camera/", 10_000L
                    )
                )
            }
            return cursor
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_ONLY)

        override fun getType(uri: Uri): String = "image/jpeg"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = 0
    }

    private class FakeEmbedder : MultimodalEmbedder {
        val loads = AtomicInteger(0)
        override val isReady = true
        override val config = ModelConfig(expectedEmbeddingDim = 4)
        override val lastError: String? = null
        override suspend fun ensureLoaded(): Boolean {
            loads.incrementAndGet()
            return true
        }
        override suspend fun encodeImage(bitmap: Bitmap): FloatArray? = floatArrayOf(1f, 0f, 0f, 0f)
        override suspend fun encodeText(query: String): FloatArray? = null
        override suspend fun classifyImageEmbedding(imageEmbedding: FloatArray): Pair<String, Float>? = null

        val textUnloads = AtomicInteger(0)
        override suspend fun unloadTextModel() {
            textUnloads.incrementAndGet()
        }
    }

    private val embedder = FakeEmbedder()
    private val viewModels = mutableListOf<PicnickViewModel>()
    private val foregroundRequests = CopyOnWriteArrayList<ForegroundInfo>()
    private val inUse = IndexDeviceConditions(inUse = true, powered = false, powerSaving = false)
    private val locked = IndexDeviceConditions(inUse = false, powered = false, powerSaving = false)
    private val away = inUse.copy(appVisible = false)

    private lateinit var app: PicnickApp
    private lateinit var provider: FakeMediaProvider
    private lateinit var executor: ExecutorService
    private lateinit var works: IsolatedTestWorkManager
    private val preferences: AppPreferences get() = app.container.preferences

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")

        val info = ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        provider = Robolectric.buildContentProvider(FakeMediaProvider::class.java).create(info).get()
        provider.image = File(app.cacheDir, "locked_sample.jpg").apply {
            parentFile?.mkdirs()
            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            bitmap.recycle()
        }

        // 解鎖訊號只在專屬案例中觸發
        IndexResumeSignal.settleMillis = TimeUnit.HOURS.toMillis(1)
        executor = Executors.newSingleThreadExecutor()
        works = IsolatedTestWorkManager(app)
        app.onCreate()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
    }

    @After
    fun tearDown() {
        IndexResumeSignal.settleMillis = 5_000L
        try {
            // 收尾畫面時會處理主執行緒，須先取消排入的工作
            works.cancelAll()
            viewModels.forEach { it.cancelAndJoinAll() }
            works.close()
        } finally {
            app.container.modelManager.modelDir.deleteRecursively()
            executor.shutdownNow()
            app.container.database.close()
            ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
            resetDataStoreSingleton()
        }
    }

    private fun resetDataStoreSingleton() {
        val delegateField = Class.forName("com.picnick.app.data.settings.AppPreferencesKt")
            .getDeclaredField("dataStore\$delegate").apply { isAccessible = true }
        val delegate = checkNotNull(delegateField.get(null))
        delegate.javaClass.getDeclaredField("INSTANCE").apply { isAccessible = true }.set(delegate, null)
    }

    private fun runIndex(
        quick: Boolean,
        limit: Int = Int.MAX_VALUE,
        userRequested: Boolean = false,
        conditions: () -> IndexDeviceConditions
    ): Result {
        val worker = PhotoIndexWorker(
            app,
            WorkerParameters(
                UUID.randomUUID(),
                workDataOf(
                    PhotoIndexWorker.KEY_MAX_PHOTOS to limit,
                    PhotoIndexWorker.KEY_IS_QUICK_START to quick,
                    PhotoIndexWorker.KEY_USER_REQUESTED to userRequested
                ),
                emptyList(),
                WorkerParameters.RuntimeExtras(),
                0,
                0,
                executor,
                Dispatchers.Default,
                WorkManagerTaskExecutor(executor),
                Configuration.Builder().build().workerFactory,
                ProgressUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } },
                ForegroundUpdater { _, _, info ->
                    foregroundRequests += info
                    SettableFuture.create<Void>().apply { set(null) }
                }
            )
        )
        worker.readConditions = conditions
        return runBlocking { worker.doWork() }
    }

    /** 以實際排入的內容執行，確認排程與降載兩段接得起來。 */
    private fun runAsScheduled(input: Data, conditions: () -> IndexDeviceConditions) = runIndex(
        quick = input.getBoolean(PhotoIndexWorker.KEY_IS_QUICK_START, false),
        limit = input.getInt(PhotoIndexWorker.KEY_MAX_PHOTOS, 0),
        userRequested = input.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, false),
        conditions = conditions
    )

    /** 模型檔已存在時，下載會直接成功而不連網；推論則由假的模型代替。 */
    private fun viewModelWithDownloadedModels(): PicnickViewModel {
        val modelManager = app.container.modelManager
        modelManager.useSpecs(smallModelSpecs(vision = 1, text = 1, tokenizer = 1))
        modelManager.modelDir.mkdirs()
        modelManager.specs.forEach { File(modelManager.modelDir, it.fileName).writeBytes(byteArrayOf(1)) }
        ReflectionHelpers.setField(app.container, "embedder", embedder)
        return PicnickViewModel(app).also { viewModels += it }
    }

    /** 執行畫面操作，直到它啟動的工作結束。之後不再處理主執行緒，排入的 Worker 才不會自行開始。 */
    private fun perform(vm: PicnickViewModel, action: PicnickViewModel.() -> Unit) {
        val scope = vm.viewModelScope.coroutineContext.job
        val before = scope.children.toSet()
        vm.action()
        val started = scope.children.filterNot { it in before }.toList()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (started.any { !it.isCompleted }) {
            check(System.nanoTime() < deadline) { "畫面操作沒有結束" }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
    }

    private fun lockDevice() {
        Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager).setIsInteractive(false)
        Shadows.shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).setKeyguardLocked(true)
    }

    /** 已完成照片的完成時間；重做過的照片時間會改變。 */
    private fun indexedTimes(): Map<Long, Long> = runBlocking {
        provider.ids.mapNotNull { app.container.photoDao.getPhoto(it) }
            .filter { it.indexedAtMillis > 0L }
            .associate { it.mediaId to it.indexedAtMillis }
    }

    private fun quickStartCompleted() = runBlocking { preferences.preferences.first().quickStartCompleted }

    private fun resume() = runBlocking { IndexCoordinator.resumeDeferred(app, preferences) }

    /** 前 [allowed] 次詢問回答使用中，之後鎖屏。 */
    private fun lockAfter(allowed: Int): () -> IndexDeviceConditions {
        var asked = 0
        return { if (asked++ < allowed) inUse else locked }
    }

    @Test
    fun quickIndexStartedWhileLocked_readsNothingAndLeavesOnlyConstrainedWork() {
        provider.ids = listOf(1L, 2L, 3L)
        assertEquals(Result.success(), runIndex(quick = true) { locked })

        assertNull("Not even the photo list is read", runBlocking { app.container.photoDao.getPhoto(1L) })
        assertFalse(quickStartCompleted())
        val background = works.unfinished(BACKGROUND).single()
        assertTrue(background.constraints.requiresCharging())
        assertTrue(background.constraints.requiresDeviceIdle())
        assertTrue(works.unfinished(QUICK).isEmpty())
    }

    @Test
    fun lockingMidway_keepsFinishedPhotos_andTheNextRunCompletesTheRestOnce() {
        provider.ids = (1L..6L).toList()
        // 開始前詢問一次，之後每張一次
        runIndex(quick = true, conditions = lockAfter(3))
        val firstRun = indexedTimes()
        assertEquals(2, firstRun.size)
        assertFalse(quickStartCompleted())

        Thread.sleep(5)
        runIndex(quick = true) { inUse }
        val all = indexedTimes()
        assertEquals(provider.ids.toSet(), all.keys)
        assertEquals("Finished photos are not indexed again", firstRun, all.filterKeys { it in firstRun })
        assertTrue(quickStartCompleted())
    }

    @Test
    fun userRequestedIndexingContinuesWhileLocked() {
        provider.ids = listOf(1L, 2L, 3L)
        assertEquals(Result.success(), runIndex(quick = true, userRequested = true) { locked })
        assertEquals(3, indexedTimes().size)
        assertTrue(quickStartCompleted())
    }

    @Test
    fun poweredIndexingContinuesWhileLocked() {
        provider.ids = listOf(1L, 2L, 3L)
        assertEquals(Result.success(), runIndex(quick = false) { locked.copy(powered = true) })
        assertEquals(3, indexedTimes().size)
        assertNull(runBlocking { preferences.takeDeferredIndexing() })
    }

    @Test
    fun unconstrainedBackgroundIndexingRunsInSmallPortionsWhileLocked() {
        runBlocking { preferences.setBackgroundChargingIdleOnly(false) }
        val budget = PhotoIndexWorker.LOCKED_PHOTO_BUDGET
        provider.ids = (1L..budget + 3L).toList()

        assertEquals(Result.retry(), runIndex(quick = false) { locked })
        assertEquals(budget, indexedTimes().size)
        assertEquals(Result.success(), runIndex(quick = false) { locked })
        assertEquals(budget + 3, indexedTimes().size)
    }

    @Test
    fun yieldingWithoutTheChargingRule_waitsBeforeBackgroundWorkStarts() {
        runBlocking { preferences.setBackgroundChargingIdleOnly(false) }
        provider.ids = listOf(1L)
        runIndex(quick = true) { locked }
        val background = works.unfinished(BACKGROUND).single()
        assertFalse(background.constraints.requiresCharging())
        assertEquals(TimeUnit.MINUTES.toMillis(15), background.initialDelayMillis)
    }

    @Test
    fun resumeSchedulesTheRemainderOnce_andReplacesTheWaitingBackgroundWork() {
        provider.ids = (1L..6L).toList()
        runIndex(quick = true, limit = 5, conditions = lockAfter(3))
        resume()
        resume()

        val quick = works.unfinished(QUICK).single()
        val input = works.savedInput(quick)
        assertEquals(3, input.getInt(PhotoIndexWorker.KEY_MAX_PHOTOS, -1))
        assertFalse(input.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true))
        assertTrue(works.unfinished(BACKGROUND).isEmpty())

        // 開啟 App 時的一般排程不會再加一份
        IndexCoordinator.enqueueQuickStart(app)
        assertEquals(quick.id, works.unfinished(QUICK).single().id)
    }

    @Test
    fun deferredBackgroundWorkResumesWithTheUsersCurrentRule() {
        runBlocking { preferences.deferIndexing(AppPreferences.DEFERRED_BACKGROUND) }
        resume()
        assertTrue(works.unfinished(BACKGROUND).single().constraints.requiresCharging())
        assertTrue(works.unfinished(QUICK).isEmpty())
    }

    /** 例如背景索引因發熱讓出後，使用者按下立即索引，接著手機降溫。 */
    @Test
    fun deferredBackgroundWorkDoesNotRunAlongsideUnfinishedQuickIndexing_andIsNotLost() {
        runBlocking {
            preferences.setBackgroundChargingIdleOnly(false)
            preferences.deferIndexing(AppPreferences.DEFERRED_BACKGROUND)
        }
        IndexCoordinator.enqueueUserRequested(app)
        val quick = works.unfinished(QUICK).single().id

        resume()
        assertTrue("Both would process the same photos", works.unfinished(BACKGROUND).isEmpty())
        assertEquals(quick, works.unfinished(QUICK).single().id)

        // 即時索引未正常結束時，仍能接續原本的背景索引
        works.cancelAll()
        resume()
        assertEquals(1, works.unfinished(BACKGROUND).size)
        assertTrue(works.unfinished(QUICK).isEmpty())
    }

    @Test
    fun onlyExplicitRequestsAreMarkedAsUserRequested() {
        IndexCoordinator.enqueueQuickStart(app)
        val automatic = works.unfinished(QUICK).single()
        assertFalse(works.savedInput(automatic).getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true))

        IndexCoordinator.enqueueQuickStart(app, replaceExisting = true)
        val replacement = works.unfinished(QUICK).single()
        assertNotEquals(automatic.id, replacement.id)
        assertFalse(
            "Replacing earlier work is not a request to ignore the lock screen",
            works.savedInput(replacement).getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true)
        )

        IndexCoordinator.enqueueUserRequested(app)
        val explicit = works.unfinished(QUICK).single()
        assertNotEquals(replacement.id, explicit.id)
        assertTrue(works.savedInput(explicit).getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, false))
    }

    @Test
    fun indexingAfterModelDownload_yieldsWhileLocked_andFinishesOnceAfterUnlocking() {
        provider.ids = listOf(1L, 2L, 3L)
        lockDevice()
        perform(viewModelWithDownloadedModels()) { downloadModels() }

        val scheduled = works.savedInput(works.unfinished(QUICK).single())
        assertFalse(scheduled.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true))
        assertEquals(Int.MAX_VALUE, scheduled.getInt(PhotoIndexWorker.KEY_MAX_PHOTOS, -1))
        runAsScheduled(scheduled) { locked }
        assertTrue(indexedTimes().isEmpty())
        assertFalse(quickStartCompleted())
        assertTrue(works.unfinished(BACKGROUND).single().constraints.requiresCharging())

        works.cancelAll()
        resume()
        val resumed = works.savedInput(works.unfinished(QUICK).single())
        assertFalse(resumed.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true))
        runAsScheduled(resumed) { inUse }
        val finished = indexedTimes()
        assertEquals(provider.ids.toSet(), finished.keys)
        assertTrue(quickStartCompleted())

        Thread.sleep(5)
        runAsScheduled(resumed) { inUse }
        assertEquals("Finished photos are not indexed again", finished, indexedTimes())
    }

    @Test
    fun modelDownloadDoesNotRestartPausedIndexing() {
        runBlocking { preferences.setIndexingPaused(true) }
        perform(viewModelWithDownloadedModels()) { downloadModels() }
        assertTrue("The models were ready", embedder.loads.get() > 0)
        assertTrue(works.unfinished(QUICK).isEmpty())
        assertTrue(works.unfinished(BACKGROUND).isEmpty())
    }

    @Test
    fun manualIndexingAndRetry_keepFullSpeedAndEndThePause() {
        val vm = viewModelWithDownloadedModels()
        listOf<PicnickViewModel.() -> Unit>({ triggerQuickIndexNow() }, { retryFailedIndex() }).forEach { action ->
            runBlocking { preferences.setIndexingPaused(true) }
            perform(vm, action)
            val input = works.savedInput(works.unfinished(QUICK).single())
            assertTrue(input.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, false))
            assertEquals(Int.MAX_VALUE, input.getInt(PhotoIndexWorker.KEY_MAX_PHOTOS, -1))
            assertFalse(runBlocking { preferences.preferences.first().isIndexingPaused })
            works.cancelAll()
        }
    }

    @Test
    fun readyModelKeepsAnUnfinishedUserRequest_butNotAnEndedOne() {
        IndexCoordinator.enqueueUserRequested(app)
        val request = works.unfinished(QUICK).single().id
        runBlocking { IndexCoordinator.restartWithReadyModel(app) }
        val restarted = works.unfinished(QUICK).single()
        assertNotEquals(request, restarted.id)
        assertTrue(works.savedInput(restarted).getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, false))

        works.cancelAll()
        runBlocking { IndexCoordinator.restartWithReadyModel(app) }
        val automatic = works.savedInput(works.unfinished(QUICK).single())
        assertFalse(automatic.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true))
    }

    @Test
    fun quickIndexingReplacesBackgroundWork_soTheyDoNotProcessTheSamePhotos() {
        provider.ids = listOf(1L, 2L)
        IndexCoordinator.enqueueBackgroundRemaining(app)
        val waiting = works.unfinished(BACKGROUND).single().id
        var asked = 0
        var duringRun = -1
        runIndex(quick = true) {
            if (++asked == 2) duringRun = works.unfinished(BACKGROUND).size
            inUse
        }
        assertEquals(0, duringRun)
        assertEquals(2, indexedTimes().size)
        assertNotEquals(waiting, works.unfinished(BACKGROUND).single().id)
    }

    @Test
    fun chargingRuleChangedDuringIndexing_appliesToTheFollowingBackgroundWork() {
        provider.ids = listOf(1L, 2L)
        var asked = 0
        runIndex(quick = true) {
            if (++asked == 2) runBlocking { preferences.setBackgroundChargingIdleOnly(false) }
            inUse
        }
        assertFalse(works.unfinished(BACKGROUND).single().constraints.requiresCharging())
    }

    @Test
    fun manualPauseDropsTheDeferredIndexing() {
        provider.ids = listOf(1L, 2L)
        runIndex(quick = true) { locked }
        runBlocking { preferences.setIndexingPaused(true) }
        IndexCoordinator.cancelAll(app)
        resume()
        assertFalse(runBlocking { preferences.deferIndexing(5) })

        runBlocking { preferences.setIndexingPaused(false) }
        resume()
        assertTrue(works.unfinished(QUICK).isEmpty())
        assertTrue(works.unfinished(BACKGROUND).isEmpty())
    }

    @Test
    fun pausingMidway_isNotReportedAsCompleted() {
        provider.ids = (1L..4L).toList()
        var asked = 0
        runIndex(quick = true) {
            if (++asked == 3) runBlocking { preferences.setIndexingPaused(true) }
            inUse
        }
        assertEquals(2, indexedTimes().size)
        assertFalse(quickStartCompleted())
        assertTrue(works.unfinished(BACKGROUND).isEmpty())
    }

    @Test
    fun syncReplacedByANewerOne_isRepeatedInsteadOfEndingWithoutIndexing() {
        provider.ids = listOf(1L, 2L)
        val scanner = app.container.mediaStoreScanner
        var replaced = false
        scanner.beforeCommitHook = {
            if (!replaced) {
                replaced = true
                scanner.syncMediaStoreWithResult()
            }
        }
        runIndex(quick = true) { inUse }
        assertTrue(replaced)
        assertEquals(2, indexedTimes().size)
    }

    @Test
    fun indexNotificationOpensTheApp_withoutPhotoData_andApartFromScans() {
        provider.ids = listOf(1L)
        runIndex(quick = true) { inUse }

        val info = foregroundRequests.first()
        assertFalse(info.notificationId in PhotoScanKind.entries.map { it.notificationId })
        val tap = checkNotNull(info.notification.contentIntent) { "點擊索引通知沒有反應" }
        assertTrue(Shadows.shadowOf(tap).flags and PendingIntent.FLAG_IMMUTABLE != 0)
        assertNotEquals("掃描通知使用 0", 0, Shadows.shadowOf(tap).requestCode)

        tap.send()
        val opened = checkNotNull(Shadows.shadowOf(app).nextStartedActivity)
        assertEquals(ComponentName(app, MainActivity::class.java), opened.component)
        // 與桌面圖示相同的意圖才會回到既有的返回棧；SINGLE_TOP 避免再疊一份主畫面
        assertEquals(Intent.ACTION_MAIN, opened.action)
        assertEquals(setOf(Intent.CATEGORY_LAUNCHER), opened.categories)
        val expected = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        assertEquals(expected, opened.flags and expected)
        assertEquals(0, opened.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK)
        assertNull(opened.data)
        assertNull(opened.clipData)
        assertTrue(opened.extras?.isEmpty ?: true)
        assertNull(Shadows.shadowOf(app).nextStartedActivity)
    }

    @Test
    fun conditionsFollowScreenKeyguardAndPower() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        val keyguard = Shadows.shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        assertFalse(IndexDeviceConditions.read(app).limitsAutomaticWork)

        keyguard.setKeyguardLocked(true)
        assertTrue("Lit but locked", IndexDeviceConditions.read(app).limitsAutomaticWork)
        keyguard.setKeyguardLocked(false)
        power.setIsInteractive(false)
        assertTrue("Screen off without a keyguard", IndexDeviceConditions.read(app).limitsAutomaticWork)

        // 暫停充電時狀態不是充電中，但並未消耗電池
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
                .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_NOT_CHARGING)
        )
        assertFalse(IndexDeviceConditions.read(app).limitsAutomaticWork)
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED)
                .putExtra(BatteryManager.EXTRA_PLUGGED, 0)
                .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
        )
        assertTrue(IndexDeviceConditions.read(app).limitsAutomaticWork)
    }

    @Test
    fun unlockingResumesOnce_butALitLockScreenDoesNot() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        val keyguard = Shadows.shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        power.setIsInteractive(false)
        keyguard.setKeyguardLocked(true)
        IndexResumeSignal.settleMillis = 50L
        provider.ids = listOf(1L)
        runIndex(quick = true) { IndexDeviceConditions.read(app) }

        power.setIsInteractive(true)
        broadcast(Intent.ACTION_SCREEN_ON)
        Thread.sleep(200)
        assertTrue(works.unfinished(QUICK).isEmpty())

        keyguard.setKeyguardLocked(false)
        broadcast(Intent.ACTION_USER_PRESENT)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (works.unfinished(QUICK).isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(1, works.unfinished(QUICK).size)
    }

    @Test
    fun leavingTheApp_endsAfterOnePortion_andTheRestIsCompletedOnceAfterReturning() {
        val portion = IndexLoadGate.PORTION_PHOTO_BUDGET
        provider.ids = (1L..portion + 5L).toList()
        // 開始前詢問一次，之後每張一次：在 App 內完成兩張後回到桌面
        var asked = 0
        assertEquals(Result.success(), runIndex(quick = true) { if (asked++ < 3) inUse else away })
        val firstRun = indexedTimes()
        assertEquals(2 + portion, firstRun.size)
        assertFalse(quickStartCompleted())
        assertTrue(works.unfinished(QUICK).isEmpty())
        assertTrue(works.unfinished(BACKGROUND).single().constraints.requiresCharging())

        resume()
        resume()
        val scheduled = works.savedInput(works.unfinished(QUICK).single())
        assertFalse(scheduled.getBoolean(PhotoIndexWorker.KEY_USER_REQUESTED, true))
        assertTrue(works.unfinished(BACKGROUND).isEmpty())
        Thread.sleep(5)
        runAsScheduled(scheduled) { inUse }
        val all = indexedTimes()
        assertEquals(provider.ids.toSet(), all.keys)
        assertEquals("Finished photos are not indexed again", firstRun, all.filterKeys { it in firstRun })
        assertTrue(quickStartCompleted())
    }

    @Test
    fun userRequestedIndexingIsNotShortenedAfterLeavingTheApp() {
        provider.ids = (1L..IndexLoadGate.PORTION_PHOTO_BUDGET + 2L).toList()
        runIndex(quick = true, userRequested = true) { away.copy(powerSaving = true, overheated = true) }
        assertEquals(provider.ids.size, indexedTimes().size)
        assertTrue(quickStartCompleted())
    }

    @Test
    fun searchRunningWhenLeavingTheApp_isWaitedForBeforeTheNextPhoto() {
        provider.ids = listOf(1L, 2L, 3L)
        val searches = app.container.foregroundSearchCoordinator
        var asked = 0
        var decidedDuringSearch = 0
        runIndex(quick = true) {
            if (searches.isForegroundSearchActive.value) decidedDuringSearch++
            if (++asked == 2) {
                searches.beginForegroundSearch(7L)
                Thread {
                    Thread.sleep(300)
                    searches.endForegroundSearch(7L)
                }.start()
            }
            away
        }
        assertEquals(0, decidedDuringSearch)
        assertEquals(3, indexedTimes().size)
    }

    @Test
    fun continuingInPortions_doesNotUnloadTheSearchModelAgain() {
        ReflectionHelpers.setField(app.container, "embedder", embedder)
        // 第二段開始時仍超過大量索引的門檻
        provider.ids = (1L..IndexLoadGate.PORTION_PHOTO_BUDGET + 85L).toList()
        runIndex(quick = true) { away }
        assertEquals(1, embedder.textUnloads.get())
        runIndex(quick = true) { away }
        assertEquals(2 * IndexLoadGate.PORTION_PHOTO_BUDGET, indexedTimes().size)
        assertEquals(1, embedder.textUnloads.get())
    }

    @Test
    fun fillingOnlyQualityAndFaces_doesNotLoadTheModel_butNewPhotosStillDo() {
        ReflectionHelpers.setField(app.container, "embedder", embedder)
        val dao = app.container.photoDao
        provider.ids = listOf(1L, 2L)
        runIndex(quick = false) { inUse }
        assertEquals(1, embedder.loads.get())
        val finished = indexedTimes()
        assertEquals(2, finished.size)

        // 與舊版升級後相同：文字與向量都已完成，只缺清晰度與人臉
        runBlocking {
            dao.upsertReplace(provider.ids.map { dao.getPhoto(it)!!.copy(faceCount = -1, blurScore = -1f) })
            assertEquals(2, dao.countPhotosNeedingQualityOrFace())
        }
        Thread.sleep(5)
        runIndex(quick = false) { inUse }
        assertEquals("The model is not used for quality and faces", 1, embedder.loads.get())
        runBlocking {
            assertEquals(0, dao.countPhotosNeedingQualityOrFace())
            provider.ids.forEach { assertTrue(dao.getPhoto(it)!!.embedding != null) }
        }
        assertEquals("Finished photos are not indexed again", finished, indexedTimes())

        provider.ids = listOf(1L, 2L, 3L)
        runIndex(quick = false) { inUse }
        assertEquals(2, embedder.loads.get())
        assertTrue(runBlocking { dao.getPhoto(3L)!!.embedding != null })
    }

    @Test
    fun afterYieldingAwayFromTheApp_onlyReturningResumes_andOnlyOnce() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        IndexResumeSignal.settleMillis = 50L
        provider.ids = listOf(1L)
        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        runIndex(quick = true) { IndexDeviceConditions.read(app) }
        assertTrue(indexedTimes().isEmpty())

        Thread.sleep(200)
        assertTrue("The lit screen alone is not a reason to continue", works.unfinished(QUICK).isEmpty())
        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        Thread.sleep(200)
        assertTrue("Still away from the app", works.unfinished(QUICK).isEmpty())

        Robolectric.buildActivity(Activity::class.java).create().start()
        assertEquals(1, awaitQuickWork())
        Thread.sleep(200)
        assertEquals(1, works.unfinished(QUICK).size)
    }

    @Test
    fun coolingDownWhileTheAppIsOpen_resumesTheIndexing() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        IndexResumeSignal.settleMillis = 50L
        Robolectric.buildActivity(Activity::class.java).create().start()
        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        provider.ids = (1L..IndexLoadGate.PORTION_PHOTO_BUDGET + 1L).toList()
        runIndex(quick = true) { IndexDeviceConditions.read(app) }
        assertEquals(IndexLoadGate.PORTION_PHOTO_BUDGET, indexedTimes().size)
        Thread.sleep(200)
        assertTrue(works.unfinished(QUICK).isEmpty())

        power.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        assertEquals(1, awaitQuickWork())
    }

    @Test
    fun afterExhaustingBackgroundPortion_unlockingAwayFromAppDoesNotReschedule_untilReturningOrPowered() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        val keyguard = Shadows.shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        IndexResumeSignal.settleMillis = 50L
        val portion = IndexLoadGate.PORTION_PHOTO_BUDGET
        provider.ids = (1L..portion + 5L).toList()

        // App 不可見、未充電、已解鎖下跑完 PORTION_PHOTO_BUDGET 並讓出
        assertFalse(app.visibility.isVisible)
        assertEquals(Result.success(), runIndex(quick = true) { IndexDeviceConditions.read(app) })
        assertEquals(portion, indexedTimes().size)
        assertTrue(works.unfinished(QUICK).isEmpty())

        // 之後鎖屏再亮屏解鎖，但未回到 App：不得重新排入即時索引
        lockDevice()
        power.setIsInteractive(true)
        broadcast(Intent.ACTION_SCREEN_ON)
        keyguard.setKeyguardLocked(false)
        broadcast(Intent.ACTION_USER_PRESENT)
        Thread.sleep(200)
        assertTrue(
            "Background portion already spent; unlocking away from app must not enqueue QUICK work",
            works.unfinished(QUICK).isEmpty()
        )

        // 實際回到前景後才接續一次
        Robolectric.buildActivity(Activity::class.java).create().start()
        assertEquals(1, awaitQuickWork())
    }

    @Test
    fun afterRevokingPermissionsAndCancelling_unlockingAndReturningToForegroundDoesNotReschedule() {
        val power = Shadows.shadowOf(app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        val keyguard = Shadows.shadowOf(app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
        IndexResumeSignal.settleMillis = 50L
        provider.ids = listOf(1L, 2L)

        lockDevice()
        assertEquals(Result.success(), runIndex(quick = true) { IndexDeviceConditions.read(app) })
        assertTrue(indexedTimes().isEmpty())

        // 撤銷完整與部分相片權限並取消排程
        Shadows.shadowOf(app).denyPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        IndexCoordinator.cancelAll(app)

        // 解鎖、回到前景並送出 USER_PRESENT，皆不得在 NONE 權限下重排
        power.setIsInteractive(true)
        keyguard.setKeyguardLocked(false)
        Robolectric.buildActivity(Activity::class.java).create().start()
        broadcast(Intent.ACTION_USER_PRESENT)
        Thread.sleep(200)
        assertTrue(works.unfinished(QUICK).isEmpty())
        assertTrue(works.unfinished(BACKGROUND).isEmpty())

        // 直接呼叫 resumeDeferred 亦不得重排，且清掉殘留的延後狀態
        resume()
        assertTrue(works.unfinished(QUICK).isEmpty())
        assertTrue(works.unfinished(BACKGROUND).isEmpty())
        assertNull(runBlocking { preferences.takeDeferredIndexing() })
    }

    @Test
    fun visibilityLastsUntilEveryScreenIsStopped() {
        assertFalse(app.visibility.isVisible)
        val first = Robolectric.buildActivity(Activity::class.java).create().start()
        assertTrue(IndexDeviceConditions.read(app).appVisible)
        val second = Robolectric.buildActivity(Activity::class.java).create().start()
        first.stop()
        assertTrue(app.visibility.isVisible)
        second.stop()
        assertFalse(IndexDeviceConditions.read(app).appVisible)
    }

    private fun awaitQuickWork(): Int {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (works.unfinished(QUICK).isEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
        return works.unfinished(QUICK).size
    }

    private fun broadcast(action: String) {
        app.sendBroadcast(Intent(action))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private companion object {
        const val QUICK = "picnick_quick_index"
        const val BACKGROUND = "picnick_bg_index"
        const val BASE_TIME = 1_700_000_000_000L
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
}
