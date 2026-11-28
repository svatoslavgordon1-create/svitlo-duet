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
import android.provider.Settings
import android.view.WindowManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.core.content.ContextCompat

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
        web.loadUrl("file:///android_asset/index.html")

        askBluetoothPermissions()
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
        private const val REQ_BT = 1
        private const val REQ_MIC = 2
    }
}
