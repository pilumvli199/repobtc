package com.pravesh.btcgoldoi

import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

class OiSyncWatchdogWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val WORK_NAME = "oi_sync_watchdog_15m"
        private const val STALE_THRESHOLD_MS = 6 * 60 * 1000L

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val req = PeriodicWorkRequestBuilder<OiSyncWatchdogWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }

    override suspend fun doWork(): Result {
        val db = OiDatabase(applicationContext)
        val lastMs = db.getLastSnapshotEpochMs()
        val now = System.currentTimeMillis()

        // If foreground service was killed by OEM/Doze and last snapshot is stale (>6m), fetch directly
        if (lastMs == 0L || (now - lastMs) > STALE_THRESHOLD_MS) {
            val snap = NativeOiFetcher.fetchCompactSnapshot()
            if (snap != null) {
                db.saveSnapshot(snap.optString("timestamp"), snap.toString())
                applicationContext.sendBroadcast(
                    Intent(OiSyncService.ACTION_SNAPSHOT_SAVED).setPackage(applicationContext.packageName)
                )
            }
            // Attempt to revive foreground service safely (may be restricted in background on Android 12+)
            try {
                val svcIntent = Intent(applicationContext, OiSyncService::class.java)
                applicationContext.startForegroundService(svcIntent)
            } catch (_: Exception) {}
        }
        return Result.success()
    }
}
