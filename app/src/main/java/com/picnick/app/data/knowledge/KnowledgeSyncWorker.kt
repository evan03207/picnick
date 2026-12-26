package com.picnick.app.data.knowledge

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.picnick.app.PicnickApp
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * 每週於 Wi-Fi 下靜默檢查一次公開知識包版本（單向只讀，有新版才下載）。
 */
class KnowledgeSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as PicnickApp).container
        val prefs = container.preferences.preferences.first()
        if (!prefs.autoUpdateKnowledgePacks) return Result.success()

        val result = container.knowledgePackManager.checkAndUpdate()
        val err = result.exceptionOrNull()
        return when {
            result.isSuccess -> Result.success()
            err is KnowledgePackManager.HttpStatusException && err.code in listOf(401, 403, 404) -> Result.failure()
            else -> Result.retry()
        }
    }

    companion object {
        private const val WORK_NAME = "picnick_weekly_knowledge_sync"

        fun scheduleWeekly(context: Context, wifiOnly: Boolean = true) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<KnowledgeSyncWorker>(7, TimeUnit.DAYS)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
