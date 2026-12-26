package com.whinechat.network

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

object OutboxRetryHook {
    @Volatile
    var onRetryTick: (suspend () -> Int)? = null
}

/**
 * WorkManager worker that periodically drains queued outbox envelopes with
 * exponential backoff and jitter across available transports.
 */
class OutboxRetryWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val cb = OutboxRetryHook.onRetryTick ?: return Result.success()
        val remaining = runCatching { cb() }.getOrDefault(0)
        return if (remaining > 0) Result.retry() else Result.success()
    }

    companion object {
        private const val UNIQUE_PERIODIC = "whinechat_outbox_retry_periodic"

        fun schedulePeriodic(context: Context) {
            val req = PeriodicWorkRequestBuilder<OutboxRetryWorker>(15, TimeUnit.MINUTES)
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UNIQUE_PERIODIC,
                    ExistingPeriodicWorkPolicy.KEEP,
                    req,
                )
            }
        }

        fun enqueueImmediate(context: Context) {
            val req = OneTimeWorkRequestBuilder<OutboxRetryWorker>().build()
            runCatching { WorkManager.getInstance(context).enqueue(req) }
        }
    }
}
