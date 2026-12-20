package com.danzku.m5framegen

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.atomic.AtomicReference

class FgService : Service() {

    private var wm: WindowManager? = null
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var overlayView: SurfaceView? = null
    private var hudView: TextView? = null
    private var renderer: FgRenderer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val configRef = AtomicReference(FgConfig())
    private var lastTempText = "--°C"

    private val tempTicker = object : Runnable {
        override fun run() {
            if (!isRunning) return
            Thread {
                val r = RootShell.runTune(this@FgService, "temps")
                if (r.code == 0) {
                    val map = r.stdout.lines()
                        .mapNotNull { l -> val p = l.split("=", limit = 2); if (p.size == 2) p[0] to p[1] else null }
                        .toMap()
                    val t = map["temp_cpu"]?.takeIf { it != "0" } ?: map["temp_batt"] ?: "--"
                    lastTempText = "${t}°C"
                }
            }.start()
            mainHandler.postDelayed(this, 3000L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        configRef.set(FgConfig.load(this))
        createNotificationChannel()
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

    private fun startPipeline(resultCode: Int, data: Intent) {
        stopAll()
        isRunning = true
        val cfg = FgConfig.load(this)
        configRef.set(cfg)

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

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getRealMetrics(dm)
        val screenW = dm.widthPixels.coerceAtLeast(360)
        val screenH = dm.heightPixels.coerceAtLeast(640)
        val capW = ((screenW * cfg.captureScale).toInt() / 2) * 2
        val capH = ((screenH * cfg.captureScale).toInt() / 2) * 2
        val dpi = dm.densityDpi

        val sv = SurfaceView(this)
        sv.holder.setFormat(PixelFormat.TRANSLUCENT)
        val lp = WindowManager.LayoutParams(
            screenW, screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.x = 0
        lp.y = 0
        sv.alpha = 0.99f

        sv.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val r = FgRenderer(
                    capW = capW,
                    capH = capH,
                    outSurface = holder.surface,
                    outW = screenW,
                    outH = screenH,
                    configRef = configRef,
                    onStats = { inFps, outFps ->
                        lastInFps = inFps
                        lastOutFps = outFps
                        mainHandler.post {
                            hudView?.text = "FG ${inFps}→${outFps} FPS · $lastTempText"
                        }
                    },
                    onInputSurfaceReady = { inSurf ->
                        mainHandler.post {
                            virtualDisplay = projection?.createVirtualDisplay(
                                "M5FrameGenCapture",
                                capW, capH, dpi,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                                inSurf, null, mainHandler
                            )
                        }
                    },
                    onError = {
                        mainHandler.post { stopSelf() }
                    }
                )
                renderer = r
                r.start()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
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
            text = "FG --→-- FPS · --°C"
            setTextColor(Color.parseColor("#E6FFF6"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(24, 10, 24, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC090D16"))
                cornerRadius = 40f
                setStroke(2, Color.parseColor("#8000E5A0"))
            }
            visibility = if (visible) TextView.VISIBLE else TextView.GONE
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
        mainHandler.removeCallbacks(tempTicker)
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { renderer?.stop() } catch (_: Exception) {}
        renderer = null
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        try { overlayView?.let { wm?.removeView(it) } } catch (_: Exception) {}
        overlayView = null
        try { hudView?.let { wm?.removeView(it) } } catch (_: Exception) {}
        hudView = null
        lastInFps = 0
        lastOutFps = 0
    }

    override fun onDestroy() {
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
            .setContentTitle("M5 FrameGen Aktif")
            .setContentText("Interpolasi OpenGL ES 3.0 berjalan (POCO M5)")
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
        @Volatile var lastInFps = 0
        @Volatile var lastOutFps = 0
    }
}
