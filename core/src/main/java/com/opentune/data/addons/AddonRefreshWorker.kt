package com.opentune.data.addons

import android.content.Context
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException

/**
 * Android batches these checks with other background work; no polling service or wake lock.
 *
 * Every few hours, not every half hour. The same check runs each time the app is opened and
 * every few minutes while it's on screen (see `AddonRefresh`), which is when a changed add-on
 * matters; this one only keeps a phone that hasn't opened the app in a while from drifting far
 * behind, and forty-eight wake-ups and fetches a day, on whatever connection the phone had,
 * was a lot to spend on that (issue #48).
 */
class AddonRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = try {
        if (AddonRefresh.refresh()) Result.success() else Result.retry()
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { Result.retry() }

    companion object {
        fun schedule(context: Context) {
            val work = runCatching { WorkManager.getInstance(context) }.getOrNull() ?: return
            val request = PeriodicWorkRequestBuilder<AddonRefreshWorker>(EVERY_HOURS, TimeUnit.HOURS, FLEX_MINUTES, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
                .build()
            // UPDATE, so a phone that already has the half-hourly schedule takes the new one.
            work.enqueueUniquePeriodicWork("audio-source-refresh", ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        private const val EVERY_HOURS = 6L
        private const val FLEX_MINUTES = 60L
    }
}
