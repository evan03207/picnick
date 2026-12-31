package com.picnick.app.indexing

import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker
import androidx.work.ProgressUpdater
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.impl.WorkManagerImpl
import androidx.work.impl.utils.futures.SettableFuture
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import com.picnick.app.MainActivity
import com.picnick.app.data.media.FakeScanLauncher
import com.picnick.app.data.media.FakeSimilarAlbum
import com.picnick.app.data.media.PhotoScanKind
import com.picnick.app.data.media.PhotoScanSession
import com.picnick.app.data.media.PhotoScans
import com.picnick.app.data.media.TestScenes
import com.picnick.app.data.media.WorkManagerScanLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhotoScanWorkerTest {

    private lateinit var app: Application
    private lateinit var executor: ExecutorService
    private val album = FakeSimilarAlbum()
    private val foregroundRequests = CopyOnWriteArrayList<ForegroundInfo>()
    private val release = CountDownLatch(1)

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        executor = Executors.newSingleThreadExecutor()
        val pixels = TestScenes.render(TestScenes.scene(60))
        for (id in 1L..3L) album.add(id, pixels)
    }

    @After
    fun tearDown() {
        release.countDown()
        executor.shutdownNow()
    }

    private fun worker(input: Data) = PhotoScanWorker(
        app,
        WorkerParameters(
            UUID.randomUUID(),
            input,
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

    private fun runWorker(input: Data): ListenableWorker.Result =
        runBlocking { withTimeout(20_000) { worker(input).doWork() } }

    private fun PhotoScanSession<*, *>.startNow() = runBlocking { start().join() }

    @Test
    fun workerFinishesOnlyItsOwnKind_andTheResultStaysAvailable() {
        val scans = PhotoScans(
            duplicates = PhotoScans.duplicateSession(app, album, FakeScanLauncher()),
            similar = PhotoScans.similarSession(app, album, album, FakeScanLauncher())
        )
        PhotoScans.install(app, scans)
        scans.similar.startNow()

        val input = workDataOf(PhotoScanWorker.KEY_KIND to PhotoScanKind.SIMILAR.name)
        assertEquals(ListenableWorker.Result.success(), runWorker(input))

        assertNotNull(runBlocking { scans.similar.loadSaved() })
        assertNull(runBlocking { scans.duplicates.loadSaved() })
        assertEquals(listOf(PhotoScanKind.SIMILAR.notificationId), foregroundRequests.map { it.notificationId })

        // 沒有要求時再次執行不會重掃
        album.loaded.clear()
        assertEquals(ListenableWorker.Result.success(), runWorker(input))
        assertTrue(album.loaded.isEmpty())
    }

    @Test
    fun scanNotificationsOpenTheApp_withoutPhotoData() {
        val scans = PhotoScans(
            duplicates = PhotoScans.duplicateSession(app, album, FakeScanLauncher()),
            similar = PhotoScans.similarSession(app, album, album, FakeScanLauncher())
        )
        PhotoScans.install(app, scans)
        PhotoScanKind.entries.forEach { runWorker(workDataOf(PhotoScanWorker.KEY_KIND to it.name)) }

        assertEquals(PhotoScanKind.entries.map { it.notificationId }, foregroundRequests.map { it.notificationId })
        foregroundRequests.forEach { info ->
            val tap = checkNotNull(info.notification.contentIntent) { "點擊掃描通知沒有反應" }
            assertTrue(Shadows.shadowOf(tap).flags and PendingIntent.FLAG_IMMUTABLE != 0)
            tap.send()
            val opened = checkNotNull(Shadows.shadowOf(app).nextStartedActivity)
            assertEquals(ComponentName(app, MainActivity::class.java), opened.component)
            assertNull(opened.data)
            assertNull(opened.clipData)
            assertTrue(opened.extras?.isEmpty ?: true)
        }
    }

    @Test
    fun unknownKindFailsWithoutReadingPhotos() {
        assertEquals(ListenableWorker.Result.failure(), runWorker(workDataOf(PhotoScanWorker.KEY_KIND to "OTHER")))
        assertTrue(album.loaded.isEmpty())
    }

    @Test
    fun workManagerKeepsOneWorkPerKind_andCancelsOnlyThatKind() = IsolatedWorkManager().use {
        // 若工作立即被執行，就停在第一張，讓它保持未完成
        album.beforeLoad = { release.await(10, TimeUnit.SECONDS) }
        album.beforeOpen = { release.await(10, TimeUnit.SECONDS) }
        val scans = PhotoScans(
            duplicates = PhotoScans.duplicateSession(
                app,
                album,
                WorkManagerScanLauncher(app, PhotoScanKind.DUPLICATES)
            ),
            similar = PhotoScans.similarSession(
                app,
                album,
                album,
                WorkManagerScanLauncher(app, PhotoScanKind.SIMILAR)
            )
        )
        PhotoScans.install(app, scans)
        scans.similar.startNow()
        scans.similar.startNow()
        runBlocking { scans.similar.refresh().join() }
        scans.duplicates.startNow()
        assertEquals(1, works(PhotoScanKind.SIMILAR).size)
        assertEquals(1, works(PhotoScanKind.DUPLICATES).size)

        runBlocking { scans.similar.cancel().join() }
        assertTrue(works(PhotoScanKind.SIMILAR).all { it.state.isFinished })
        assertTrue(works(PhotoScanKind.DUPLICATES).none { it.state == WorkInfo.State.CANCELLED })
    }

    private fun works(kind: PhotoScanKind): List<WorkInfo> =
        WorkManager.getInstance(app).getWorkInfosForUniqueWork(kind.workName).get()

    /**
     * 只供單一案例使用的真實 WorkManager。
     *
     * WorkManager 的單例會留到同一程序的下一個案例，但 Robolectric 在每個案例結束時關閉所有
     * SQLite 連線，沿用先前的單例就會讀到失效的連線。因此先移開既有單例再初始化，
     * 結束時等內部工作做完、關閉資料庫，並放回原本的單例，不影響其他測試。
     */
    private inner class IsolatedWorkManager : AutoCloseable {
        private val singletons = WorkManagerImpl::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == WorkManagerImpl::class.java }
            .onEach { it.isAccessible = true }
        private val previous = singletons.map { it.get(null) }

        /** 只有一條執行緒，才能確定內部工作已全部結束。 */
        private val taskExecutor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>())

        private val workManager: WorkManagerImpl = try {
            check(singletons.isNotEmpty()) { "找不到 WorkManager 的單例欄位" }
            singletons.forEach { it.set(null, null) }
            WorkManager.initialize(
                app,
                Configuration.Builder().setExecutor(executor).setTaskExecutor(taskExecutor).build()
            )
            WorkManager.getInstance(app) as WorkManagerImpl
        } catch (e: Throwable) {
            restore()
            throw e
        }

        override fun close() {
            try {
                release.countDown()
                PhotoScanKind.entries.forEach {
                    workManager.cancelUniqueWork(it.workName).result.get(10, TimeUnit.SECONDS)
                }
                awaitIdle()
                workManager.workDatabase.close()
            } finally {
                restore()
            }
        }

        /** 內部工作與主執行緒會互相接續，兩邊都沒有待辦才算結束。 */
        private fun awaitIdle() {
            val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
            repeat(1_000) {
                mainLooper.idle()
                val noTasks = taskExecutor.submit(Callable { taskExecutor.queue.isEmpty() }).get(10, TimeUnit.SECONDS)
                if (noTasks && mainLooper.isIdle) return
            }
            error("WorkManager 的內部工作沒有結束")
        }

        private fun restore() {
            taskExecutor.shutdownNow()
            singletons.forEachIndexed { index, field -> field.set(null, previous[index]) }
        }
    }
}
