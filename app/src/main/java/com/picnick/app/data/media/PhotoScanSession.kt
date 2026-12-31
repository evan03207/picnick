package com.picnick.app.data.media

import android.database.SQLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 一種掃描的實際內容，以及結果與本機紀錄之間的轉換。 */
internal interface PhotoScanTask<P : Any, R : PhotoScanResult> {
    fun currentAccess(): DuplicateScanAccess

    suspend fun scan(checkpoint: PhotoScanCheckpoint, report: (P) -> Unit): R

    /** 不是完成的結果時回傳 null。 */
    fun toSaved(result: R): SavedScan?

    /** 重新核對權限與檔案狀態後才還原成可顯示的結果。 */
    suspend fun restore(saved: SavedScan): R
}

/** 安排 [PhotoScanSession.runPending] 在何處執行。 */
internal interface PhotoScanLauncher {
    fun enqueue()

    /** 有未完成的掃描，但不確定是否已排入時使用；已排入就不做任何事。 */
    fun ensureEnqueued()

    fun cancel()
}

/** 在呼叫者的範圍內直接執行，只用於指定照片來源的畫面；範圍結束後掃描不會繼續。 */
internal class LocalScanLauncher(private val scope: CoroutineScope) : PhotoScanLauncher {
    lateinit var work: suspend () -> Unit
    private var job: Job? = null

    override fun enqueue() {
        val previous = job
        job = scope.launch {
            previous?.join()
            work()
        }
    }

    override fun ensureEnqueued() {
        if (job?.isActive != true) enqueue()
    }

    override fun cancel() {
        job?.cancel()
    }
}

internal sealed interface ScanActivity<out P> {
    /** 已要求但尚未開始，或中斷後等待接續。 */
    data object Waiting : ScanActivity<Nothing>
    data class Running<P>(val progress: P) : ScanActivity<P>

    /** 沒有進行中的掃描；[revision] 每次都不同，畫面才會重新讀取紀錄。 */
    data class Idle(val revision: Int, val end: ScanEnd?) : ScanActivity<Nothing>
}

/** 已向系統重新核對過的先前結果。 */
internal class VerifiedScan<R>(val result: R, val access: DuplicateScanAccess, val completedAtMillis: Long)

/**
 * 一種掃描在整個程序中的唯一狀態，由畫面與背景工作共用。
 *
 * 是否正在掃描以 [store] 為準，因此離開頁面、程序結束後重開都能接續；
 * 同一時間只會有一次執行，新的執行會等前一次放開檔案。
 */
internal class PhotoScanSession<P : Any, R : PhotoScanResult>(
    private val task: PhotoScanTask<P, R>,
    private val store: PhotoScanStore,
    private val launcher: PhotoScanLauncher
) {
    /** 開始與取消不可隨頁面關閉而中途放棄，因此不使用頁面的範圍。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 讓紀錄與 [activity] 一起改變。 */
    private val requestLock = Mutex()
    private val runLock = Mutex()
    private val activityLock = Any()
    private var shownRequest: Long? = null
    private var revision = 0

    private val mutableActivity = MutableStateFlow<ScanActivity<P>?>(null)

    /** 尚未讀取本機紀錄時為 null。 */
    val activity: StateFlow<ScanActivity<P>?> = mutableActivity.asStateFlow()

    fun currentAccess(): DuplicateScanAccess = task.currentAccess()

    /** 已在掃描時不會重複開始。 */
    fun start(): Job = submit {
        val request = store.begin(task.currentAccess())
        if (request != null) {
            showWaiting(request)
            launcher.enqueue()
        } else {
            launcher.ensureEnqueued()
        }
    }

    /** 先讓要求失效再停止工作，之後才結束的讀取無法再寫入紀錄或畫面。 */
    fun cancel(): Job = submit {
        try {
            if (store.cancel()) settle(null, ScanEnd.CANCELLED)
        } finally {
            launcher.cancel()
        }
    }

    /** 依本機紀錄更新狀態；有未完成的掃描時確認它已排入。 */
    fun refresh(): Job = submit {
        val request = store.activeRequest()
        if (request != null) {
            showWaiting(request)
            launcher.ensureEnqueued()
        } else if (mutableActivity.value !is ScanActivity.Idle) {
            settle(null, store.lastEnd())
        }
    }

    /** 先前的完成紀錄，未曾完成時為 null；讀不到紀錄時拋出 [SQLException]。 */
    suspend fun loadSaved(): VerifiedScan<R>? {
        val saved = withContext(Dispatchers.IO) { store.loadSaved() } ?: return null
        return VerifiedScan(task.restore(saved), saved.access, saved.completedAtMillis)
    }

    /** 執行或接續尚未完成的要求；沒有要求時立即結束。被系統停止時保留進度。 */
    suspend fun runPending() {
        runLock.withLock {
            var requestId: Long? = null
            try {
                val request = withRequestLock { store.startRun()?.also { showWaiting(it.id) } }
                requestId = request?.id
                if (request != null) execute(request)
            } catch (_: SQLException) {
                // 本機紀錄無法讀寫，沒有可保存的結果
                withRequestLock { settle(requestId, ScanEnd.FAILED) }
            }
        }
    }

    private suspend fun execute(request: ScanRequest) {
        if (request.stalled) {
            finish(request.id, ScanEnd.FAILED, keepProgress = true)
            return
        }
        val checkpoint = store.checkpoint(request)
        val result = try {
            task.scan(checkpoint) { progress -> showProgress(request.id, progress) }
        } catch (e: CancellationException) {
            showInterrupted(request.id)
            throw e
        } catch (e: Throwable) {
            // 非預期的錯誤可能來自進度本身，不留給下一次
            finish(request.id, ScanEnd.FAILED)
            throw e
        } finally {
            checkpoint.flush()
        }
        finish(request.id, result.end, task.toSaved(result), keepProgress = result.end == ScanEnd.FAILED)
    }

    private suspend fun finish(
        requestId: Long,
        end: ScanEnd,
        saved: SavedScan? = null,
        keepProgress: Boolean = false
    ) = withRequestLock {
        if (store.finish(requestId, end, saved, keepProgress)) settle(requestId, end)
    }

    private fun submit(block: () -> Unit): Job = scope.launch {
        requestLock.withLock {
            try {
                block()
            } catch (_: SQLException) {
                settle(null, ScanEnd.FAILED)
            }
        }
    }

    private suspend fun <T> withRequestLock(block: () -> T): T =
        withContext(NonCancellable + Dispatchers.IO) { requestLock.withLock { block() } }

    private fun showWaiting(requestId: Long) = synchronized(activityLock) {
        if (shownRequest != requestId || mutableActivity.value !is ScanActivity.Running) {
            shownRequest = requestId
            mutableActivity.value = ScanActivity.Waiting
        }
    }

    private fun showProgress(requestId: Long, progress: P) = synchronized(activityLock) {
        if (shownRequest == requestId) mutableActivity.value = ScanActivity.Running(progress)
    }

    private fun showInterrupted(requestId: Long) = synchronized(activityLock) {
        if (shownRequest == requestId) mutableActivity.value = ScanActivity.Waiting
    }

    /** [requestId] 為 null 時不論目前是哪個要求都結束。 */
    private fun settle(requestId: Long?, end: ScanEnd?) = synchronized(activityLock) {
        if (requestId == null || shownRequest == requestId) {
            shownRequest = null
            revision++
            mutableActivity.value = ScanActivity.Idle(revision, end)
        }
    }
}
