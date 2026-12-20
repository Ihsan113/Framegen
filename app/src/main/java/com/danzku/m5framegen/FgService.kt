package com.danzku.m5framegen

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class FgService : Service() {

    private var wm: WindowManager? = null
    private var dmService: DisplayManager? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var overlayView: SurfaceView? = null
    private var overlayLp: WindowManager.LayoutParams? = null
    private var hudView: TextView? = null
    private var renderer: FgRenderer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val configRef = AtomicReference(FgConfig())
    private val thermalThrottle = AtomicBoolean(false)
    private var turboApplied = false
    private var lastTempText = "--°C"
    private var curScreenW = 0
    private var curScreenH = 0
    private var curDpi = 0

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (isRunning) checkAndResize()
        }
    }

    private val tempTicker = object : Runnable {
        override fun run() {
            if (!isRunning) return
            Thread {
                var tempVal = 0f
                val r = RootShell.runOpt(this@FgService, "temps")
                if (r.code == 0) {
                    val map = r.stdout.lines()
                        .mapNotNull { l -> val p = l.split("=", limit = 2); if (p.size == 2) p[0] to p[1] else null }
                        .toMap()
                    val c = map["temp_cpu"]?.toFloatOrNull() ?: 0f
                    val b = map["temp_batt"]?.toFloatOrNull() ?: 0f
                    tempVal = if (c > 1f) c else b
                }
                if (tempVal <= 1f) {
                    val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    val raw = bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
                    if (raw > 0) tempVal = raw / 10f
                }
                if (tempVal > 1f) {
                    lastTempC = tempVal
                    lastTempText = "%.1f°C".format(tempVal)
                    val hot = configRef.get().thermalGuard && tempVal >= 43.0f
                    thermalThrottle.set(hot)
                }
            }.start()
            mainHandler.postDelayed(this, 2500L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        dmService = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        dmService?.registerDisplayListener(displayListener, mainHandler)
        configRef.set(FgConfig.load(this))
        createNotificationChannel()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isRunning) mainHandler.postDelayed({ checkAndResize() }, 100L)
    }

    private fun readMetrics(): Triple<Int, Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        return Triple(dm.widthPixels.coerceAtLeast(360), dm.heightPixels.coerceAtLeast(360), dm.densityDpi)
    }

    private fun checkAndResize() {
        val (w, h, dpi) = readMetrics()
        if (w == curScreenW && h == curScreenH) return
        curScreenW = w
        curScreenH = h
        curDpi = dpi

        val cfg = configRef.get()
        val capW = ((w * cfg.captureScale).toInt() / 2) * 2
        val capH = ((h * cfg.captureScale).toInt() / 2) * 2

        overlayLp?.let { lp ->
            lp.width = w
            lp.height = h
            overlayView?.let { v ->
                try { wm?.updateViewLayout(v, lp) } catch (_: Exception) {}
            }
        }
        try { virtualDisplay?.resize(capW, capH, dpi) } catch (_: Exception) {}
        renderer?.resize(capW, capH, w, h)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAll()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_CFG -> {
                configRef.set(FgConfig.load(this))
                hudView?.visibility = if (configRef.get().showHud) TextView.VISIBLE else TextView.GONE
                return START_STICKY
            }
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                if (code == Activity.RESULT_OK && data != null) {
                    startForeground(NOTIF_ID, buildNotification())
                    startPipeline(code, data)
                } else {
                    stopSelf()
                }
            }
        }
        return START_STICKY
    }

    /**
     * Terapkan flag eSkipScreenshot (0x40) pada SurfaceControl milik SurfaceView
     * agar VirtualDisplay tidak menangkap ulang overlay sendiri (memutus feedback loop).
     */
    private fun applySkipScreenshotOnSurface(sv: SurfaceView): Boolean {
        return try {
            val sc: SurfaceControl = sv.surfaceControl
            val tx = SurfaceControl.Transaction()
            var applied = false
            try {
                val m = tx.javaClass.getMethod("setSkipScreenshot", SurfaceControl::class.java, Boolean::class.javaPrimitiveType)
                m.invoke(tx, sc, true)
                applied = true
            } catch (_: Exception) {
                try {
                    val m2 = tx.javaClass.getMethod(
                        "setFlags",
                        SurfaceControl::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                    // SurfaceComposerClient::eSkipScreenshot = 0x00000040
                    m2.invoke(tx, sc, 0x40, 0x40)
                    applied = true
                } catch (_: Exception) {}
            }
            if (applied) tx.apply()
            tx.close()
            applied
        } catch (_: Exception) {
            false
        }
    }

    private fun startPipeline(resultCode: Int, data: Intent) {
        stopAll()
        isRunning = true
        exclusionOk = false
        val cfg = FgConfig.load(this)
        configRef.set(cfg)

        if (cfg.autoTurbo) {
            Thread {
                val r = RootShell.runOpt(this, "gpu_on ${cfg.targetHz}")
                turboApplied = (r.code == 0)
            }.start()
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mpm.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        projection = mp
        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    stopAll()
                    stopSelf()
                }
            }
        }, mainHandler)

        val (screenW, screenH, dpi) = readMetrics()
        curScreenW = screenW
        curScreenH = screenH
        curDpi = dpi
        val capW = ((screenW * cfg.captureScale).toInt() / 2) * 2
        val capH = ((screenH * cfg.captureScale).toInt() / 2) * 2

        val sv = SurfaceView(this)
        sv.holder.setFormat(PixelFormat.OPAQUE)
        val lp = WindowManager.LayoutParams(
            screenW, screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0
        lp.y = 0
        overlayLp = lp
        sv.alpha = 1.0f

        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                exclusionOk = applySkipScreenshotOnSurface(sv)
                val r = FgRenderer(
                    capW = capW,
                    capH = capH,
                    outSurface = holder.surface,
                    outW = curScreenW,
                    outH = curScreenH,
                    configRef = configRef,
                    thermalThrottle = thermalThrottle,
                    onStats = { inFps, outFps, bypassed ->
                        lastInFps = inFps
                        lastOutFps = outFps
                        val modeTag = when {
                            configRef.get().passthrough -> " · 1:1"
                            bypassed -> " · BYP"
                            thermalThrottle.get() -> " · COOL"
                            else -> ""
                        }
                        val exTag = if (exclusionOk) "EX:OK" else "EX:NO"
                        mainHandler.post {
                            hudView?.text = "FG ${inFps}→${outFps} · $lastTempText · $exTag$modeTag"
                        }
                    },
                    onInputSurfaceReady = { inSurf ->
                        mainHandler.post {
                            virtualDisplay = projection?.createVirtualDisplay(
                                "M5FrameGenCapture",
                                capW, capH, curDpi,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                                inSurf, null, mainHandler
                            )
                        }
                    },
                    onRenderThreadReady = { tid ->
                        if (cfg.autoTurbo) {
                            Thread { RootShell.runOpt(this@FgService, "boost $tid") }.start()
                        }
                    },
                    onError = {
                        mainHandler.post { stopSelf() }
                    }
                )
                renderer = r
                r.start()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (width > 0 && height > 0) {
                    exclusionOk = applySkipScreenshotOnSurface(sv) || exclusionOk
                    val c = configRef.get()
                    val cw = ((width * c.captureScale).toInt() / 2) * 2
                    val ch = ((height * c.captureScale).toInt() / 2) * 2
                    try { virtualDisplay?.resize(cw, ch, curDpi) } catch (_: Exception) {}
                    renderer?.resize(cw, ch, width, height)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                renderer?.stop()
                renderer = null
            }
        })

        wm?.addView(sv, lp)
        overlayView = sv
        addHudPill(cfg.showHud)
        mainHandler.post(tempTicker)
    }

    private fun addHudPill(visible: Boolean) {
        val tv = TextView(this).apply {
            text = "FG --→-- · --°C"
            setTextColor(Color.parseColor("#E6FFF6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(24, 10, 24, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC090D16"))
                cornerRadius = 40f
                setStroke(2, Color.parseColor("#8000E5A0"))
            }
            visibility = if (visible) View.VISIBLE else View.GONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 24
        lp.y = 90

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        tv.setOnTouchListener { v, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x; startY = lp.y
                    touchX = e.rawX; touchY = e.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = startX + (e.rawX - touchX).toInt()
                    lp.y = startY + (e.rawY - touchY).toInt()
                    wm?.updateViewLayout(v, lp)
                    true
                }
                else -> false
            }
        }
        wm?.addView(tv, lp)
        hudView = tv
    }

    private fun stopAll() {
        isRunning = false
        exclusionOk = false
        thermalThrottle.set(false)
        mainHandler.removeCallbacks(tempTicker)
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { renderer?.stop() } catch (_: Exception) {}
        renderer = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { overlayView?.let { wm?.removeView(it) } } catch (_: Exception) {}
        overlayView = null
        overlayLp = null
        try { hudView?.let { wm?.removeView(it) } } catch (_: Exception) {}
        hudView = null
        lastInFps = 0
        lastOutFps = 0

        if (turboApplied) {
            turboApplied = false
            Thread { RootShell.runOpt(this, "gpu_off") }.start()
        }
    }

    override fun onDestroy() {
        dmService?.unregisterDisplayListener(displayListener)
        stopAll()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CH_ID, "M5 FrameGen Service", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, FgService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CH_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("M5 FrameGen v2.1 Aktif")
            .setContentText("Non-blocking pacing + SurfaceControl exclusion")
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "Stop", stopPi).build())
            .setOngoing(true)
            .build()
    }

    companion object {
        const val CH_ID = "m5_fg_channel"
        const val NOTIF_ID = 505
        const val ACTION_START = "com.danzku.m5framegen.START"
        const val ACTION_STOP = "com.danzku.m5framegen.STOP"
        const val ACTION_RELOAD_CFG = "com.danzku.m5framegen.RELOAD"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"

        @Volatile var isRunning = false
        @Volatile var exclusionOk = false
        @Volatile var lastInFps = 0
        @Volatile var lastOutFps = 0
        @Volatile var lastTempC = 0f
    }
}
