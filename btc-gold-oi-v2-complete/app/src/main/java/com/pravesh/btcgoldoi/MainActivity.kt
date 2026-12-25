package com.pravesh.btcgoldoi

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var db: OiDatabase
    private val activityJob = SupervisorJob()
    private val uiScope = CoroutineScope(Dispatchers.Main + activityJob)
    private var isPageLoaded = false
    private var isReceiverRegistered = false

    private val snapshotReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (isPageLoaded) {
                notifyWebViewSnapshotsUpdated()
            }
        }
    }

    inner class AndroidBridge {

        // Legacy sync method kept for compatibility
        @JavascriptInterface
        fun fetchUrl(url: String): String {
            return NativeOiFetcher.fetchUrl(url) ?: ""
        }

        // Non-blocking async OkHttp fetch — zero UI/touch freeze & zero CORS issues
        @JavascriptInterface
        fun fetchUrlAsync(reqId: String, url: String) {
            uiScope.launch(Dispatchers.IO) {
                val body = NativeOiFetcher.fetchUrl(url)
                val ok = !body.isNullOrEmpty()
                val b64 = if (ok) {
                    Base64.encodeToString(body!!.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                } else {
                    ""
                }
                val safeId = JSONObject.quote(reqId)
                val js = "if (window.__onNativeFetchResult) window.__onNativeFetchResult($safeId, $ok, '$b64');"
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        webView.evaluateJavascript(js, null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun getSavedSnapshots(): String {
            return db.getRecentSnapshotsJson(288)
        }

        @JavascriptInterface
        fun getAllSavedSnapshots(): String {
            return db.getAllSnapshotsJson()
        }

        @JavascriptInterface
        fun saveSnapshot(timestamp: String, json: String): Boolean {
            return try {
                db.saveSnapshot(timestamp, json)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun clearSnapshots(): Boolean {
            return try {
                db.clearAll()
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun getSnapshotCount(): Int {
            return db.getCount()
        }

        @JavascriptInterface
        fun triggerBackgroundSyncNow() {
            try {
                val intent = Intent(this@MainActivity, OiSyncService::class.java).apply {
                    action = OiSyncService.ACTION_SYNC_NOW
                }
                startForegroundService(intent)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun isBatteryUnrestricted(): Boolean {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            return pm.isIgnoringBatteryOptimizations(packageName)
        }

        @SuppressLint("BatteryLife")
        @JavascriptInterface
        fun requestBatteryUnrestricted() {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {}
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        db = OiDatabase(this)

        requestNotificationPermissionIfNeeded()
        OiSyncWatchdogWorker.schedule(this)
        startOiSyncService()

        webView = WebView(this)
        setContentView(webView)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.loadsImagesAutomatically = true
        ws.allowFileAccess = true
        ws.allowUniversalAccessFromFileURLs = true
        ws.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        ws.cacheMode = WebSettings.LOAD_DEFAULT

        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.isClickable = true

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoaded = true
                notifyWebViewSnapshotsUpdated()
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    override fun onResume() {
        super.onResume()
        if (!isReceiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                snapshotReceiver,
                IntentFilter(OiSyncService.ACTION_SNAPSHOT_SAVED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            isReceiverRegistered = true
        }
        if (isPageLoaded) {
            notifyWebViewSnapshotsUpdated()
        }
    }

    override fun onPause() {
        if (isReceiverRegistered) {
            try {
                unregisterReceiver(snapshotReceiver)
            } catch (_: Exception) {}
            isReceiverRegistered = false
        }
        super.onPause()
    }

    private fun notifyWebViewSnapshotsUpdated() {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(
                    "if (window.onAndroidSnapshotsUpdated) window.onAndroidSnapshotsUpdated();",
                    null
                )
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    1001
                )
            }
        }
    }

    private fun startOiSyncService() {
        try {
            val intent = Intent(this, OiSyncService::class.java)
            startForegroundService(intent)
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        activityJob.cancel()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }
}
