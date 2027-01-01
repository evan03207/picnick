package com.picnick.app.data.knowledge

import android.content.Context
import android.content.ContextWrapper
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker.Result
import androidx.work.ProgressUpdater
import androidx.work.WorkerParameters
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import com.picnick.app.PicnickApp
import com.picnick.app.data.local.PicnickDatabase
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.settings.AppPreferences
import com.picnick.app.data.settings.IndexingPreferences
import com.picnick.app.indexing.IsolatedTestWorkManager
import com.picnick.app.ui.PicnickViewModel
import com.picnick.app.ui.cancelAndJoinAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** F-066：使用者未明確開啟前，知識包不會自動連網檢查。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = PicnickApp::class)
class KnowledgeAutoUpdateDefaultTest {

    private lateinit var app: PicnickApp
    private lateinit var executor: ExecutorService
    private lateinit var works: IsolatedTestWorkManager
    private val viewModels = mutableListOf<PicnickViewModel>()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        runCatching { app.container.database.close() }
        resetDataStoreSingleton()
        ReflectionHelpers.setStaticField(PicnickDatabase::class.java, "instance", null)
        File(app.filesDir, "datastore").deleteRecursively()
        app.deleteDatabase("picnick.db")
        executor = Executors.newSingleThreadExecutor()
        works = IsolatedTestWorkManager(app)
        app.onCreate()
        // 網址無效，嘗試檢查時在建立請求前就失敗：狀態會離開 Idle，但不可能連網
        ReflectionHelpers.setField(
            app.container,
            "knowledgePackManager",
            KnowledgePackManager(app, manifestUrl = "not-a-url")
        )
    }

    @After
    fun tearDown() {
        try {
            works.cancelAll()
            viewModels.forEach { it.cancelAndJoinAll() }
            works.close()
        } finally {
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

    private class RelocatedContext(base: Context, private val dir: File) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = dir
    }

    /** 從磁碟重讀設定。同一檔案不能同時開兩次，所以把已寫入的檔案複製到新位置再開啟。 */
    private fun reopenFromDisk(from: Context, name: String): Context {
        val dir = File(app.cacheDir, name)
        assertTrue(File(from.filesDir, "datastore").copyRecursively(File(dir, "datastore"), overwrite = true))
        resetDataStoreSingleton()
        return RelocatedContext(app, dir)
    }

    private fun autoUpdate(preferences: AppPreferences) =
        runBlocking { preferences.preferences.first().autoUpdateKnowledgePacks }

    private fun runWorker(): Result {
        val worker = KnowledgeSyncWorker(
            app,
            WorkerParameters(
                UUID.randomUUID(),
                Data.EMPTY,
                emptyList(),
                WorkerParameters.RuntimeExtras(),
                0,
                0,
                executor,
                Dispatchers.Default,
                WorkManagerTaskExecutor(executor),
                Configuration.Builder().build().workerFactory,
                ProgressUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } },
                ForegroundUpdater { _, _, _ -> SettableFuture.create<Void>().apply { set(null) } }
            )
        )
        return runBlocking { worker.doWork() }
    }

    private fun newViewModel() = PicnickViewModel(app).also { viewModels += it }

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

    @Test
    fun withoutAChoice_autoUpdateIsOff() {
        assertFalse(IndexingPreferences().autoUpdateKnowledgePacks)
        assertFalse(autoUpdate(app.container.preferences))

        // 既有安裝已有其他設定，但從未選擇過這一項
        runBlocking { app.container.preferences.markQuickStartCompleted() }
        val reopened = AppPreferences(reopenFromDisk(app, "other_settings_only"))
        assertTrue(runBlocking { reopened.preferences.first().quickStartCompleted })
        assertFalse(autoUpdate(reopened))
    }

    @Test
    fun explicitChoicesSurviveReopening() {
        runBlocking { app.container.preferences.setAutoUpdateKnowledgePacks(true) }
        val enabledContext = reopenFromDisk(app, "enabled")
        val enabled = AppPreferences(enabledContext)
        assertTrue(autoUpdate(enabled))

        runBlocking { enabled.setAutoUpdateKnowledgePacks(false) }
        assertFalse(autoUpdate(AppPreferences(reopenFromDisk(enabledContext, "disabled"))))
    }

    @Test
    fun workerChecksForUpdatesOnlyAfterExplicitOptIn() {
        val manager = app.container.knowledgePackManager
        // 舊版已排入的每週工作仍會執行，但不得發出請求
        assertEquals(Result.success(), runWorker())
        assertEquals(KnowledgeSyncState.Idle, manager.syncState.value)

        runBlocking { app.container.preferences.setAutoUpdateKnowledgePacks(true) }
        assertEquals(Result.retry(), runWorker())
        assertTrue(manager.syncState.value is KnowledgeSyncState.Error)
    }

    @Test
    fun firstLaunchSchedulesNothing_untilTheUserTurnsItOn() {
        // 只看知識包排程，不讓照片索引一併執行
        runBlocking { app.container.preferences.setIndexingPaused(true) }
        val vm = newViewModel()
        perform(vm) { onAccessLevelObserved(MediaAccessLevel.FULL) }
        assertTrue(works.unfinished(WEEKLY).isEmpty())

        perform(vm) { setAutoUpdateKnowledgePacks(true) }
        assertEquals(1, works.unfinished(WEEKLY).size)
        perform(vm) { setAutoUpdateKnowledgePacks(false) }
        assertTrue(works.unfinished(WEEKLY).isEmpty())

        // 已明確開啟的使用者，重開 App 後照常排程
        runBlocking { app.container.preferences.setAutoUpdateKnowledgePacks(true) }
        perform(newViewModel()) { onAccessLevelObserved(MediaAccessLevel.FULL) }
        assertEquals(1, works.unfinished(WEEKLY).size)
    }

    private companion object {
        const val WEEKLY = "picnick_weekly_knowledge_sync"
    }
}
