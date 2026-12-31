package com.picnick.app.indexing

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.picnick.app.data.media.PhotoScanKind
import com.picnick.app.data.media.PhotoScans
import kotlinx.coroutines.CancellationException

/**
 * 在背景執行或接續使用者已要求的重複、相似照片掃描。
 * 被系統停止或程序結束時，WorkManager 會重新安排，並由檢查點繼續。
 */
class PhotoScanWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val kindName = inputData.getString(KEY_KIND)
        val kind = PhotoScanKind.entries.firstOrNull { it.name == kindName } ?: return Result.failure()
        promoteToForeground(kind)
        PhotoScans.get(applicationContext).session(kind).runPending()
        return Result.success()
    }

    private suspend fun promoteToForeground(kind: PhotoScanKind) {
        try {
            setForeground(foregroundInfo(kind))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 系統可能不允許由背景啟動前景服務；仍以一般背景工作分段執行並接續進度
        }
    }

    /** 通知只說明正在做什麼，不含照片名稱或結果。 */
    private fun foregroundInfo(kind: PhotoScanKind): ForegroundInfo {
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "重複與相似照片掃描", NotificationManager.IMPORTANCE_LOW)
        )
        val openApp = applicationContext.packageManager
            .getLaunchIntentForPackage(applicationContext.packageName)
            ?.let { intent ->
                PendingIntent.getActivity(applicationContext, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            }
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(kind.notificationTitle)
            .setContentText("全程在手機上進行，不會修改照片")
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        return ForegroundInfo(kind.notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        const val KEY_KIND = "kind"
        private const val CHANNEL_ID = "picnick_photo_scan"
    }
}
