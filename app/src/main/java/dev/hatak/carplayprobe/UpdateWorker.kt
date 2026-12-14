package dev.hatak.carplayprobe

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Background update check (C): once a day, while on a network, ask GitHub for the latest release and post a
 * notification if it's newer. Runs without the app open; [Updater.notifyUpdate] reuses one notification id
 * so repeated days never stack. Scheduled from [MainActivity] with KEEP, so it's set up once and survives.
 */
class UpdateWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val r = Updater.fetchLatest() ?: return Result.success()  // transient failure: try again next period
        if (Updater.isNewer(r)) Updater.notifyUpdate(applicationContext, r)
        return Result.success()
    }

    companion object {
        private const val NAME = "update-check"

        /** Schedule the daily check once (idempotent: KEEP leaves an existing schedule untouched). */
        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<UpdateWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            runCatching {
                WorkManager.getInstance(ctx)
                    .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
            }
        }
    }
}
