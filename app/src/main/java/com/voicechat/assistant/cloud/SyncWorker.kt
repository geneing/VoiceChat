package com.voicechat.assistant.cloud

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.voicechat.assistant.VoiceChatApp
import java.util.concurrent.TimeUnit

/**
 * The background half of sync: a periodic catch-up and a one-shot upload when a
 * change is waiting.
 *
 * WorkManager is the right owner because the queue is durable: a work request
 * survives a reboot, honours the network constraint, and retries with backoff
 * instead of the app burning battery in a loop. The decision of what a run means
 * is [SyncWorkerPolicy], which is pure and tested; this class only maps it.
 */
class SyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? VoiceChatApp ?: return Result.success()
        val cloud = app.container.cloudSync
        val result = runCatching { cloud.syncNow(SyncTrigger.WORKER) }
            .getOrElse { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                SyncRunResult.Failure(error.message ?: "sync failed", retryable = true)
            }
        val failure = result as? SyncRunResult.Failure
        val outcome = SyncWorkerPolicy.decide(
            configured = cloud.isSignInReady,
            signedIn = cloud.isSignedInNow,
            error = failure?.message,
            retryable = failure?.retryable == true,
        )
        return when (outcome) {
            WorkerOutcome.SUCCESS ->
                // A change made during the run (or a rejected entry) is still
                // queued. Enqueueing another worker from inside this one is a no-op
                // while it runs, so ask WorkManager for an attempt instead.
                if (result == SyncRunResult.Success && cloud.pendingCount() > 0) {
                    Result.retry()
                } else {
                    Result.success()
                }
            WorkerOutcome.RETRY -> Result.retry()
            WorkerOutcome.GIVE_UP -> Result.failure()
        }
    }

    companion object {
        private const val PERIODIC_NAME = "cloud-sync-periodic"
        private const val IMMEDIATE_NAME = "cloud-sync-now"

        /**
         * A periodic catch-up, kept even if the app restarts: the queue is on
         * disk, so there is no reason to re-register and reset the schedule.
         */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<SyncWorker>(
                SyncScheduling.PERIODIC_HOURS,
                TimeUnit.HOURS,
            )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    SyncScheduling.RETRY_BACKOFF_SECONDS,
                    TimeUnit.SECONDS,
                )
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        /** One upload attempt when something is waiting; replacement debounces a burst. */
        fun enqueueOneShot(context: Context) {
            val request = OneTimeWorkRequestBuilder<SyncWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build(),
                )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    SyncScheduling.RETRY_BACKOFF_SECONDS,
                    TimeUnit.SECONDS,
                )
                .build()
            // KEEP, not REPLACE: REPLACE would cancel a worker that is currently
            // uploading when a new change is queued, throwing away that run. A
            // change made during a run is picked up by the next enqueue (the
            // service asks for one when work is still pending) or by the
            // periodic/foreground trigger.
            WorkManager.getInstance(context).enqueueUniqueWork(
                IMMEDIATE_NAME,
                ExistingWorkPolicy.KEEP,
                request,
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(PERIODIC_NAME)
            WorkManager.getInstance(context).cancelUniqueWork(IMMEDIATE_NAME)
        }
    }
}
