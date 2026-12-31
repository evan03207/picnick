package com.picnick.app.data.media

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.picnick.app.indexing.PhotoScanWorker
import kotlinx.coroutines.CoroutineScope
import java.io.File

internal typealias DuplicateScanSession = PhotoScanSession<DuplicateScanProgress, DuplicateScanResult>
internal typealias SimilarScanSession = PhotoScanSession<SimilarScanProgress, SimilarScanResult>

/** 兩種掃描各有自己的工作名稱與紀錄檔，互不影響。 */
internal enum class PhotoScanKind(
    val workName: String,
    val recordFile: String,
    val notificationId: Int,
    val notificationTitle: String
) {
    DUPLICATES("picnick_duplicate_scan", "duplicate_scan.db", 1002, "正在比對重複照片"),
    SIMILAR("picnick_similar_scan", "similar_scan.db", 1003, "正在尋找相似照片")
}

private class DuplicateScanTask(
    private val scanner: DuplicatePhotoScanner
) : PhotoScanTask<DuplicateScanProgress, DuplicateScanResult> {
    override fun currentAccess() = scanner.currentAccess()

    override suspend fun scan(
        checkpoint: PhotoScanCheckpoint,
        report: (DuplicateScanProgress) -> Unit
    ): DuplicateScanResult {
        var result: DuplicateScanResult = DuplicateScanResult.Failed
        scanner.scan(checkpoint).collect { event ->
            when (event) {
                is DuplicateScanEvent.Progress -> report(event.progress)
                is DuplicateScanEvent.Finished -> result = event.result
            }
        }
        return result
    }

    override fun toSaved(result: DuplicateScanResult): SavedScan? =
        (result as? DuplicateScanResult.Completed)?.let(scanner::toSaved)

    override suspend fun restore(saved: SavedScan) = scanner.restore(saved)
}

private class SimilarScanTask(
    private val scanner: SimilarPhotoScanner
) : PhotoScanTask<SimilarScanProgress, SimilarScanResult> {
    override fun currentAccess() = scanner.currentAccess()

    override suspend fun scan(
        checkpoint: PhotoScanCheckpoint,
        report: (SimilarScanProgress) -> Unit
    ): SimilarScanResult {
        var result: SimilarScanResult = SimilarScanResult.Failed
        scanner.scan(checkpoint).collect { event ->
            when (event) {
                is SimilarScanEvent.Progress -> report(event.progress)
                is SimilarScanEvent.Finished -> result = event.result
            }
        }
        return result
    }

    override fun toSaved(result: SimilarScanResult): SavedScan? =
        (result as? SimilarScanResult.Completed)?.let(scanner::toSaved)

    override suspend fun restore(saved: SavedScan) = scanner.restore(saved)
}

/** 同名工作只會有一個在等待或執行，與另一種掃描、照片索引互不影響；不需要網路。 */
internal class WorkManagerScanLauncher(context: Context, private val kind: PhotoScanKind) : PhotoScanLauncher {
    private val appContext = context.applicationContext

    /**
     * 新的要求可能緊接在前一次剛寫完結果、工作尚未標示結束時到來；
     * 若用 KEEP 會被當成重複而丟棄，因此排在其後。沒有要求的工作會立即結束。
     */
    override fun enqueue() = submit(ExistingWorkPolicy.APPEND_OR_REPLACE)

    override fun ensureEnqueued() = submit(ExistingWorkPolicy.KEEP)

    override fun cancel() {
        WorkManager.getInstance(appContext).cancelUniqueWork(kind.workName)
    }

    private fun submit(policy: ExistingWorkPolicy) {
        val request = OneTimeWorkRequestBuilder<PhotoScanWorker>()
            .setInputData(workDataOf(PhotoScanWorker.KEY_KIND to kind.name))
            .build()
        WorkManager.getInstance(appContext).enqueueUniqueWork(kind.workName, policy, request)
    }
}

/** 重複與相似掃描在此程序內的共用狀態。 */
internal class PhotoScans(
    val duplicates: DuplicateScanSession,
    val similar: SimilarScanSession
) {
    fun session(kind: PhotoScanKind): PhotoScanSession<*, *> = when (kind) {
        PhotoScanKind.DUPLICATES -> duplicates
        PhotoScanKind.SIMILAR -> similar
    }

    companion object {
        private var installed: Pair<Context, PhotoScans>? = null

        fun get(context: Context): PhotoScans {
            val appContext = context.applicationContext
            return synchronized(this) {
                installed?.takeIf { it.first === appContext }?.second
                    ?: create(appContext).also { installed = appContext to it }
            }
        }

        /** 供測試換成假的照片來源。 */
        fun install(context: Context, scans: PhotoScans) = synchronized(this) {
            installed = context.applicationContext to scans
        }

        private fun create(context: Context): PhotoScans {
            val source = MediaStoreDuplicatePhotoSource(context)
            return PhotoScans(
                duplicates = duplicateSession(
                    context,
                    source,
                    WorkManagerScanLauncher(context, PhotoScanKind.DUPLICATES)
                ),
                similar = similarSession(
                    context,
                    source,
                    MediaStorePhotoPixelSource(context),
                    WorkManagerScanLauncher(context, PhotoScanKind.SIMILAR)
                )
            )
        }

        fun duplicateSession(
            context: Context,
            source: DuplicatePhotoSource,
            launcher: PhotoScanLauncher
        ): DuplicateScanSession = PhotoScanSession(
            task = DuplicateScanTask(DuplicatePhotoScanner(source)),
            store = PhotoScanStore(recordFile(context, PhotoScanKind.DUPLICATES)),
            launcher = launcher
        )

        fun similarSession(
            context: Context,
            source: DuplicatePhotoSource,
            pixelSource: PhotoPixelSource,
            launcher: PhotoScanLauncher
        ): SimilarScanSession = PhotoScanSession(
            task = SimilarScanTask(SimilarPhotoScanner(source, pixelSource)),
            store = PhotoScanStore(recordFile(context, PhotoScanKind.SIMILAR)),
            launcher = launcher
        )

        fun localDuplicateSession(
            context: Context,
            source: DuplicatePhotoSource,
            scope: CoroutineScope
        ): DuplicateScanSession {
            val launcher = LocalScanLauncher(scope)
            val session = duplicateSession(context, source, launcher)
            launcher.work = { session.runPending() }
            return session
        }

        fun localSimilarSession(
            context: Context,
            source: DuplicatePhotoSource,
            pixelSource: PhotoPixelSource,
            scope: CoroutineScope
        ): SimilarScanSession {
            val launcher = LocalScanLauncher(scope)
            val session = similarSession(context, source, pixelSource, launcher)
            launcher.work = { session.runPending() }
            return session
        }

        /** 不備份的私有目錄，其他 App 無法讀取。 */
        fun recordFile(context: Context, kind: PhotoScanKind) = File(context.noBackupFilesDir, kind.recordFile)
    }
}
