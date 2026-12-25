package com.pravesh.btcgoldoi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class OiSyncService : Service() {

    private val serviceJob = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + serviceJob)
    private lateinit var db: OiDatabase
    private var isLoopStarted = false

    companion object {
        const val ACTION_SNAPSHOT_SAVED = "com.pravesh.btcgoldoi.SNAPSHOT_SAVED"
        const val ACTION_SYNC_NOW = "com.pravesh.btcgoldoi.SYNC_NOW"
        private const val CHANNEL_ID = "oi_sync_channel"
        private const val NOTIF_ID = 101
        private const val INTERVAL_MS = 5 * 60 * 1000L
    }

    override fun onCreate() {
        super.onCreate()
        db = OiDatabase(this)
        createChannel()
        startForegroundSafely(buildNotification("OI Background Sync Active (Starting...)"))
        startSyncLoop()
    }

    private fun startForegroundSafely(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun startSyncLoop() {
        if (isLoopStarted) return
        isLoopStarted = true

        scope.launch {
            while (isActive) {
                runSingleSyncCycle()
                // Align next fetch to exact 5-minute clock boundary (:00, :05, :10...)
                val now = System.currentTimeMillis()
                val remaining = INTERVAL_MS - (now % INTERVAL_MS)
                delay(if (remaining < 10_000L) INTERVAL_MS else remaining)
            }
        }
    }

    private suspend fun runSingleSyncCycle() {
        if (!isNetworkConnected()) {
            updateNotification("Mobile data OFF — Waiting for connection...")
            return
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "BtcGoldOi::SyncWakeLock"
        )
        try {
            wakeLock.acquire(50_000L) // Max 50s wake lock per sync
            val snap = NativeOiFetcher.fetchCompactSnapshot()
            if (snap != null) {
                db.saveSnapshot(snap.optString("timestamp"), snap.toString())
                val count = db.getCount()
                val label = snap.optString("label")
                updateNotification("Synced $label • Saved: $count snapshots (5m)")
                sendBroadcast(Intent(ACTION_SNAPSHOT_SAVED).setPackage(packageName))
            } else {
                updateNotification("API busy — retrying next 5m cycle")
            }
        } catch (_: Exception) {
            updateNotification("Sync error — retrying next 5m cycle")
        } finally {
            if (wakeLock.isHeld) wakeLock.release()
        }
    }

    private fun isNetworkConnected(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL_ID,
            "BTC & Gold OI Background Sync",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps 5-minute BTC & Gold OI snapshots updating in background"
            setShowBadge(false)
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("BTC & Gold OI Analyzer")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startSyncLoop()
        if (intent?.action == ACTION_SYNC_NOW) {
            scope.launch { runSingleSyncCycle() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceJob.cancel()
        isLoopStarted = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
