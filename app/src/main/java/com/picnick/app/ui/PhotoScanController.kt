package com.picnick.app.ui

import android.database.SQLException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.picnick.app.data.media.DuplicateScanAccess
import com.picnick.app.data.media.MediaAccessLevel
import com.picnick.app.data.media.PhotoScanResult
import com.picnick.app.data.media.PhotoScanSession
import com.picnick.app.data.media.ScanActivity
import com.picnick.app.data.media.ScanEnd
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine

internal sealed interface PhotoScanUiState<out P, out R> {
    /** 正在讀取本機紀錄。 */
    data object Loading : PhotoScanUiState<Nothing, Nothing>

    /** 沒有先前的結果；[end] 為最近一次掃描結束的原因，從未掃描時為 null。 */
    data class Empty(val end: ScanEnd?) : PhotoScanUiState<Nothing, Nothing>

    /** [progress] 為 null 表示等待開始或接續。 */
    data class Scanning<P>(val progress: P?) : PhotoScanUiState<P, Nothing>

    /** 照片或權限可能已改變，核對完成前先收起舊結果。 */
    data object Rechecking : PhotoScanUiState<Nothing, Nothing>

    /** 剛核對過的結果；[end] 不是完成時，代表之後的重掃沒有成功。 */
    data class Showing<R>(
        val result: R,
        val access: DuplicateScanAccess,
        val completedAtMillis: Long,
        val end: ScanEnd?
    ) : PhotoScanUiState<Nothing, R>
}

/** 掃描頁的狀態，只能在主執行緒使用；只負責顯示，頁面關閉不會影響掃描。 */
internal class PhotoScanController<P : Any, R : PhotoScanResult>(
    private val session: PhotoScanSession<P, R>
) {
    var state: PhotoScanUiState<P, R> by mutableStateOf<PhotoScanUiState<P, R>>(PhotoScanUiState.Loading)
        private set

    private val resumes = MutableStateFlow(0)

    /** 頁面顯示期間持續收集。 */
    suspend fun observe() {
        session.refresh()
        combine(session.activity, resumes) { activity, _ -> activity }.collectLatest { activity ->
            when (activity) {
                null -> Unit
                ScanActivity.Waiting -> state = PhotoScanUiState.Scanning(null)
                is ScanActivity.Running -> state = PhotoScanUiState.Scanning(activity.progress)
                is ScanActivity.Idle -> showSaved(activity.end)
            }
        }
    }

    fun start() {
        session.start()
    }

    fun cancel() {
        session.cancel()
    }

    /** 回到前景時，照片可能已被刪改或收回授權，先前的結果必須重新核對。 */
    fun onResume() {
        hideIfAccessMayHaveChanged()
        session.refresh()
        resumes.value++
    }

    private fun hideIfAccessMayHaveChanged() {
        val showing = state as? PhotoScanUiState.Showing ?: return
        if (showing.access.level == MediaAccessLevel.PARTIAL || session.currentAccess() != showing.access) {
            state = PhotoScanUiState.Rechecking
        }
    }

    private suspend fun showSaved(end: ScanEnd?) {
        hideIfAccessMayHaveChanged()
        val current = state
        if (current !is PhotoScanUiState.Showing && current != PhotoScanUiState.Loading) {
            state = PhotoScanUiState.Rechecking
        }
        state = try {
            val verified = session.loadSaved()
            if (verified == null) {
                PhotoScanUiState.Empty(end.takeUnless { it == ScanEnd.PERMISSION_DENIED && hasAccess() })
            } else {
                PhotoScanUiState.Showing(verified.result, verified.access, verified.completedAtMillis, end)
            }
        } catch (_: SQLException) {
            PhotoScanUiState.Empty(ScanEnd.FAILED)
        }
    }

    private fun hasAccess(): Boolean = session.currentAccess().level != MediaAccessLevel.NONE
}
