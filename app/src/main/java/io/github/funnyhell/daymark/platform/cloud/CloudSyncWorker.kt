package io.github.funnyhell.daymark.platform.cloud

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.funnyhell.daymark.container
import java.util.concurrent.TimeUnit

/**
 * Background cloud sync every 30 minutes, with a network and not on a low battery. Does nothing when cloud sync is
 * off. An idle round is one small "not modified" request; Doze still groups these runs into its maintenance windows.
 */
class CloudSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        applicationContext.container.cloud.syncIfEnabled()
        // A failure is shown on the cloud screen; the next period tries again (no retry storm against a down server).
        return Result.success()
    }

    companion object {
        private const val NAME = "daymark-cloud-sync"
        const val INTERVAL_MINUTES = 30L

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CloudSyncWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .build()
            // UPDATE: installs that scheduled the old 6-hour period switch to the new one without losing the job.
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
