package com.danzku.m5framegen

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val svc = Intent(this, FgService::class.java).apply {
                action = FgService.ACTION_START
                putExtra(FgService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(FgService.EXTRA_RESULT_DATA, res.data)
            }
            startForegroundService(svc)
            notifyJs("window.onFgState && window.onFgState(true)")
        } else {
            notifyJs("window.onToast && window.onToast('Izin rekam layar dibatalkan')")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(M5Bridge(), "M5")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    private fun notifyJs(js: String) {
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    inner class M5Bridge {

        @JavascriptInterface
        fun getState(): String {
            val cfg = FgConfig.load(this@MainActivity)
            val rootOk = RootShell.isRooted()
            return JSONObject().apply {
                put("running", FgService.isRunning)
                put("inFps", FgService.lastInFps)
                put("outFps", FgService.lastOutFps)
                put("overlayOk", Settings.canDrawOverlays(this@MainActivity))
                put("rootOk", rootOk)
                put("mode", cfg.mode)
                put("quality", cfg.quality)
                put("uiGuard", cfg.uiGuard)
                put("showHud", cfg.showHud)
                put("captureScale", cfg.captureScale.toDouble())
            }.toString()
        }

        @JavascriptInterface
        fun saveConfig(json: String): String {
            return try {
                val o = JSONObject(json)
                val cfg = FgConfig(
                    mode = o.optString("mode", "30to60"),
                    quality = o.optInt("quality", 4),
                    uiGuard = o.optBoolean("uiGuard", true),
                    showHud = o.optBoolean("showHud", true),
                    captureScale = o.optDouble("captureScale", 0.75).toFloat()
                )
                cfg.save(this@MainActivity)
                if (FgService.isRunning) {
                    startService(Intent(this@MainActivity, FgService::class.java).apply {
                        action = FgService.ACTION_RELOAD_CFG
                    })
                }
                "ok"
            } catch (e: Exception) {
                "err:${e.message}"
            }
        }

        @JavascriptInterface
        fun requestOverlay() {
            if (!Settings.canDrawOverlays(this@MainActivity)) {
                runOnUiThread {
                    val i = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(i)
                }
            }
        }

        @JavascriptInterface
        fun toggleFg() {
            runOnUiThread {
                if (FgService.isRunning) {
                    startService(Intent(this@MainActivity, FgService::class.java).apply {
                        action = FgService.ACTION_STOP
                    })
                    notifyJs("window.onFgState && window.onFgState(false)")
                } else {
                    if (!Settings.canDrawOverlays(this@MainActivity)) {
                        requestOverlay()
                        notifyJs("window.onToast && window.onToast('Aktifkan izin Tampil di atas aplikasi lain dulu')")
                        return@runOnUiThread
                    }
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                }
            }
        }

        @JavascriptInterface
        fun tune(args: String): String {
            val r = RootShell.runTune(this@MainActivity, args)
            return JSONObject().apply {
                put("code", r.code)
                put("stdout", r.stdout)
                put("stderr", r.stderr)
            }.toString()
        }
    }
}
