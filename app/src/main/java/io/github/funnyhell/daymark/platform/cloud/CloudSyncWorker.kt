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

/** Background cloud sync a few times a day, only with a network connection. Does nothing when cloud sync is off. */
class CloudSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        applicationContext.container.cloud.syncIfEnabled()
        // A failure is shown on the cloud screen; the next period tries again (no retry storm against a down server).
        return Result.success()
    }

    companion object {
        private const val NAME = "daymark-cloud-sync"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<CloudSyncWorker>(6, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
