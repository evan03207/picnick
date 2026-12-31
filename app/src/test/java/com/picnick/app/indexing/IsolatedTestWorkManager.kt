package com.picnick.app.indexing

import android.app.Application
import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import org.robolectric.Shadows
import java.lang.reflect.Modifier
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 只供單一案例使用的真實 WorkManager。
 *
 * 單例會留到下一個案例，但 Robolectric 每個案例結束都會關閉 SQLite 連線；因此先移開既有單例再初始化，
 * 結束時等內部工作做完、關閉資料庫，並放回原本的單例。
 * 主執行緒未處理待辦前，排入的 Worker 不會真的執行，可以只檢查排程。
 */
internal class IsolatedTestWorkManager(app: Application) : AutoCloseable {
    private val singletons = WorkManagerImpl::class.java.declaredFields
        .filter { Modifier.isStatic(it.modifiers) && it.type == WorkManagerImpl::class.java }
        .onEach { it.isAccessible = true }
    private val previous = singletons.map { it.get(null) }
    private val workerExecutor = Executors.newSingleThreadExecutor()

    /** 只有一條執行緒，才能確定內部工作已全部結束。 */
    private val taskExecutor = ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>())

    private val workManager: WorkManagerImpl = try {
        check(singletons.isNotEmpty()) { "找不到 WorkManager 的單例欄位" }
        singletons.forEach { it.set(null, null) }
        WorkManager.initialize(
            app,
            Configuration.Builder().setExecutor(workerExecutor).setTaskExecutor(taskExecutor).build()
        )
        WorkManager.getInstance(app) as WorkManagerImpl
    } catch (e: Throwable) {
        restore()
        throw e
    }

    fun unfinished(uniqueName: String): List<WorkInfo> =
        workManager.getWorkInfosForUniqueWork(uniqueName).get(10, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }

    /** 工作實際保存的輸入；程序重啟後會以相同內容重新執行。 */
    fun savedInput(work: WorkInfo) = taskExecutor.submit(
        Callable { checkNotNull(workManager.workDatabase.workSpecDao().getWorkSpec(work.id.toString())).input }
    ).get(10, TimeUnit.SECONDS)

    fun cancelAll() {
        workManager.cancelAllWork().result.get(10, TimeUnit.SECONDS)
    }

    override fun close() {
        try {
            cancelAll()
            awaitIdle()
            workManager.workDatabase.close()
        } finally {
            restore()
        }
    }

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
        workerExecutor.shutdownNow()
        singletons.forEachIndexed { index, field -> field.set(null, previous[index]) }
    }
}
