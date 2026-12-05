package io.github.svatoslavgordon1create.svitloduet

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import android.provider.Settings
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * The remote: shows the same control panel as the website (assets/index.html).
 * Bluetooth goes through BleBridge; KeepAliveService keeps the process and the
 * animations running when the screen is off or another app is open.
 */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private var pendingMic: PermissionRequest? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // a dedicated remote: keep the screen on while it is open
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(Color.rgb(6, 6, 11))
        setContentView(web)
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = true
        }
        web.webChromeClient = object : WebChromeClient() {
            // microphone ("під музику") and camera (Ambilight)
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val need = neededFor(request).filterNot { has(it) }
                    if (need.isEmpty()) request.grant(request.resources)
                    else {
                        pendingMic = request
                        requestPermissions(need.toTypedArray(), REQ_MIC)
                    }
                }
            }
        }
        web.addJavascriptInterface(BleBridge(this, web), "AndroidBle")
        web.webViewClient = object : WebViewClient() {
            // only the control panel itself opens inside the app; any other link goes to the browser
            override fun shouldOverrideUrlLoading(v: WebView, req: WebResourceRequest): Boolean {
                val u = req.url.toString()
                if (u.startsWith(REMOTE_URL) || u.startsWith(LOCAL_URL)) return false
                try { startActivity(Intent(Intent.ACTION_VIEW, req.url)) } catch (_: Exception) {}
                return true
            }
            // no internet or the site is down: use the copy built into the app
            override fun onReceivedError(v: WebView, req: WebResourceRequest, err: WebResourceError) {
                if (req.isForMainFrame) useLocal()
            }
            override fun onReceivedHttpError(v: WebView, req: WebResourceRequest, resp: WebResourceResponse) {
                if (req.isForMainFrame && resp.statusCode >= 400) useLocal()
            }
        }
        loadPanel()

        askBluetoothPermissions()
    }

    private var usingLocal = false

    /**
     * The panel (animations, AI engine, UI) is loaded from the website, so new animations and
     * engine updates arrive without rebuilding the APK. The Bluetooth bridge is injected before
     * the page's own scripts. Without that WebView feature, or offline, the built-in copy is used.
     */
    private fun loadPanel() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // the owner's private build carries the Gemini key, so the page gets it without typing
            val cfg = "window.__svitloConfig={geminiKey:" + JSONObject.quote(BuildConfig.GEMINI_KEY) + "};\n"
            val js = assets.open("ble-polyfill.js").bufferedReader().use { it.readText() }
            WebViewCompat.addDocumentStartJavaScript(web, cfg + js, setOf(REMOTE_ORIGIN))
            loadedAt = SystemClock.elapsedRealtime()
            web.loadUrl(freshUrl())          // a fresh copy every launch, never a stale cached one
        } else {
            useLocal()
        }
    }

    private var loadedAt = 0L
    private fun freshUrl() = REMOTE_URL + "?v=" + System.currentTimeMillis() / 60000

    // the app lives on in the background (foreground service), so check for a newer panel when it comes back
    override fun onResume() {
        super.onResume()
        if (!usingLocal && loadedAt != 0L) {
            if (SystemClock.elapsedRealtime() - loadedAt > 6 * 60 * 60 * 1000L) {
                loadedAt = SystemClock.elapsedRealtime(); web.loadUrl(freshUrl())
            } else {
                web.evaluateJavascript("window.__svitloCheckUpdate&&window.__svitloCheckUpdate()", null)
            }
        }
    }

    private fun useLocal() {
        if (usingLocal) return
        usingLocal = true
        web.loadUrl(LOCAL_URL)
    }

    private fun neededFor(r: PermissionRequest): List<String> {
        val out = mutableListOf<String>()
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in r.resources) out += Manifest.permission.RECORD_AUDIO
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE in r.resources) out += Manifest.permission.CAMERA
        return out
    }

    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun askBluetoothPermissions() {
        val need = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            need += Manifest.permission.BLUETOOTH_SCAN
            need += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            need += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filterNot { has(it) }
        if (missing.isEmpty()) onPermissionsReady()
        else requestPermissions(missing.toTypedArray(), REQ_BT)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_BT -> onPermissionsReady()
            REQ_MIC -> {
                val r = pendingMic
                pendingMic = null
                if (r != null) {
                    if (neededFor(r).all { has(it) }) r.grant(r.resources) else r.deny()
                }
            }
        }
    }

    private fun onPermissionsReady() {
        startKeepAlive()
        askToIgnoreBatteryOptimizations()
    }

    private fun startKeepAlive() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, KeepAliveService::class.java))
        } catch (_: Exception) {
            // without the Bluetooth permission Android 14 refuses this service type; it starts after the grant
        }
    }

    /** Some phones kill background apps aggressively; ask once to leave this one alone. */
    @SuppressLint("BatteryLife")
    private fun askToIgnoreBatteryOptimizations() {
        val prefs = getSharedPreferences("svitlo", MODE_PRIVATE)
        if (prefs.getBoolean("askedBattery", false)) return
        prefs.edit().putBoolean("askedBattery", true).apply()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
            }
        }
    }

    // "Back" hides the remote instead of closing it, so the animations keep going
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    // note: web.onPause() is never called on purpose — the page keeps animating in the background

    companion object {
        private const val REMOTE_ORIGIN = "https://svatoslavgordon1-create.github.io"
        private const val REMOTE_URL = "$REMOTE_ORIGIN/svitlo-duet/"
        private const val LOCAL_URL = "file:///android_asset/index.html"
        private const val REQ_BT = 1
        private const val REQ_MIC = 2
    }
}
