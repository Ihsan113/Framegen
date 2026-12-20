package com.danzku.m5framegen

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Mesin Frame Generation v2.1 khusus POCO M5 (Mali-G57 MC2):
 *  - eglSwapInterval(0) (non-blocking) agar tidak double-stall saat VSync lewat
 *  - Frame pacing berbasis SurfaceTexture.getTimestamp() (bypass otomatis jika game >= 52 FPS di 60Hz)
 *  - GL_BLEND dimatikan penuh agar warna & brightness 100% asli
 *  - Mode Passthrough (1:1) untuk diagnosa warna, delay, dan feedback loop
 */
class FgRenderer(
    private var capW: Int,
    private var capH: Int,
    private val outSurface: Surface,
    private var outW: Int,
    private var outH: Int,
    private val configRef: AtomicReference<FgConfig>,
    private val thermalThrottle: AtomicBoolean,
    private val onStats: (inFps: Int, outFps: Int, bypassed: Boolean) -> Unit,
    private val onInputSurfaceReady: (Surface) -> Unit,
    private val onRenderThreadReady: (tid: Int) -> Unit,
    private val onError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var oesTex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val texMatrix = FloatArray(16)

    private val frameTex = IntArray(2)
    private val frameFbo = IntArray(2)
    private var mvTex = 0
    private var mvFbo = 0

    private var mvW = 16
    private var mvH = 16
    private var curIdx = 0
    private var hasTwoFrames = false
    private val frameAvailable = AtomicBoolean(false)

    private var progOes = 0
    private var progMv = 0
    private var progInterp = 0
    private var progPresent = 0

    private var uOesTex = -1
    private var uOesMat = -1
    private var uMvCur = -1
    private var uMvPrev = -1
    private var uMvGrid = -1
    private var uMvTexelStep = -1
    private var uIntPrev = -1
    private var uIntCur = -1
    private var uIntMv = -1
    private var uIntTexelStep = -1
    private var uIntT = -1
    private var uIntUiGuard = -1
    private var uPresTex = -1

    private var dummyVao = 0
    private var inCount = 0
    private var outCount = 0
    private var statsStartNs = 0L

    // Timestamp-based pacing
    private var lastStTsNs = 0L
    private var emaFrameGapNs = 33_333_333L // default 30 FPS
    private var lastRealDrawNs = 0L
    private var pendingInterp = false
    private var lastBypassed = false
    private var skipToggle = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            renderTick(frameTimeNanos)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (running.getAndSet(true)) return
        val ht = HandlerThread("M5FgGL", Process.THREAD_PRIORITY_DISPLAY)
        ht.start()
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        h.post {
            try {
                onRenderThreadReady(Process.myTid())
                initEgl()
                initGlResources()
                statsStartNs = System.nanoTime()
                Choreographer.getInstance().postFrameCallback(frameCallback)
                inputSurface?.let { onInputSurfaceReady(it) }
            } catch (e: Exception) {
                onError("EGL/GL init gagal: ${e.message}")
                stop()
            }
        }
    }

    fun resize(newCapW: Int, newCapH: Int, newOutW: Int, newOutH: Int) {
        val h = handler ?: return
        h.post {
            if (!running.get()) return@post
            if (newCapW == capW && newCapH == capH && newOutW == outW && newOutH == outH) return@post
            capW = newCapW
            capH = newCapH
            outW = newOutW
            outH = newOutH
            surfaceTexture?.setDefaultBufferSize(capW, capH)
            destroyFbos()
            createFbos()
            hasTwoFrames = false
            pendingInterp = false
            lastStTsNs = 0L
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val h = handler ?: return
        h.post {
            try { Choreographer.getInstance().removeFrameCallback(frameCallback) } catch (_: Exception) {}
            releaseGl()
            thread?.quitSafely()
        }
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
        val vers = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, vers, 0, vers, 1)) { "eglInitialize failed" }

        val attrib = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x00000040,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numCfg = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, attrib, 0, configs, 0, 1, numCfg, 0) && numCfg[0] > 0) {
            "No EGL ES3 config found"
        }
        val cfg = configs[0]!!

        val ctxAttr = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, cfg, EGL14.EGL_NO_CONTEXT, ctxAttr, 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, outSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed"
        }
        // Non-blocking swap agar thread tidak pernah double-stall saat 1 frame lewat budget VSync
        EGL14.eglSwapInterval(eglDisplay, 0)
    }

    private fun initGlResources() {
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)

        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        dummyVao = vaos[0]

        progOes = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_OES_BLIT_LUMA)
        progMv = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_MV_SAD)
        progInterp = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_INTERP)
        progPresent = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_PRESENT)

        uOesTex = GLES30.glGetUniformLocation(progOes, "uTex")
        uOesMat = GLES30.glGetUniformLocation(progOes, "uTexMatrix")

        uMvCur = GLES30.glGetUniformLocation(progMv, "uCur")
        uMvPrev = GLES30.glGetUniformLocation(progMv, "uPrev")
        uMvGrid = GLES30.glGetUniformLocation(progMv, "uMvGrid")
        uMvTexelStep = GLES30.glGetUniformLocation(progMv, "uTexelStep")

        uIntPrev = GLES30.glGetUniformLocation(progInterp, "uPrev")
        uIntCur = GLES30.glGetUniformLocation(progInterp, "uCur")
        uIntMv = GLES30.glGetUniformLocation(progInterp, "uMv")
        uIntTexelStep = GLES30.glGetUniformLocation(progInterp, "uTexelStep")
        uIntT = GLES30.glGetUniformLocation(progInterp, "uT")
        uIntUiGuard = GLES30.glGetUniformLocation(progInterp, "uUiGuard")

        uPresTex = GLES30.glGetUniformLocation(progPresent, "uTex")

        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        val st = SurfaceTexture(oesTex)
        st.setDefaultBufferSize(capW, capH)
        st.setOnFrameAvailableListener({ frameAvailable.set(true) }, handler)
        surfaceTexture = st
        inputSurface = Surface(st)

        createFbos()
    }

    private fun createFbos() {
        for (i in 0..1) {
            val pair = createFbo(capW, capH, GLES30.GL_RGBA, GLES30.GL_RGBA, GLES30.GL_LINEAR)
            frameFbo[i] = pair.first
            frameTex[i] = pair.second
        }
        val div = max(2, configRef.get().mvDivisor)
        mvW = max(12, capW / (div * 4))
        mvH = max(12, capH / (div * 4))
        val mvPair = createFbo(mvW, mvH, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_LINEAR)
        mvFbo = mvPair.first
        mvTex = mvPair.second
    }

    private fun destroyFbos() {
        GLES30.glDeleteFramebuffers(2, frameFbo, 0)
        GLES30.glDeleteTextures(2, frameTex, 0)
        if (mvFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(mvFbo), 0)
        if (mvTex != 0) GLES30.glDeleteTextures(1, intArrayOf(mvTex), 0)
        mvFbo = 0
        mvTex = 0
    }

    private fun renderTick(nowNs: Long) {
        val cfg = configRef.get()
        GLES30.glBindVertexArray(dummyVao)
        GLES30.glDisable(GLES30.GL_BLEND)

        if (frameAvailable.getAndSet(false)) {
            val st = surfaceTexture ?: return
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            val ts = st.timestamp
            if (lastStTsNs != 0L && ts > lastStTsNs) {
                val gap = (ts - lastStTsNs).coerceIn(8_000_000L, 120_000_000L)
                emaFrameGapNs = (emaFrameGapNs * 7L + gap) / 8L
            }
            lastStTsNs = ts
            lastRealDrawNs = nowNs

            val prevIdx = curIdx
            curIdx = 1 - curIdx
            inCount++

            // Pass 1: OES -> RGB + Luma (di channel Alpha)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frameFbo[curIdx])
            GLES30.glViewport(0, 0, capW, capH)
            GLES30.glUseProgram(progOes)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glUniform1i(uOesTex, 0)
            GLES30.glUniformMatrix4fv(uOesMat, 1, false, texMatrix, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

            // Bypass interpolasi jika passthrough aktif ATAU game sudah lancar >= 52 FPS di mode 60Hz
            val highFpsBypass = (cfg.mode == "30to60" && emaFrameGapNs < 19_200_000L)
            lastBypassed = cfg.passthrough || highFpsBypass

            if (!lastBypassed && hasTwoFrames) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mvFbo)
                GLES30.glViewport(0, 0, mvW, mvH)
                GLES30.glUseProgram(progMv)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[curIdx])
                GLES30.glUniform1i(uMvCur, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[prevIdx])
                GLES30.glUniform1i(uMvPrev, 1)
                GLES30.glUniform2f(uMvGrid, mvW.toFloat(), mvH.toFloat())
                GLES30.glUniform2f(uMvTexelStep, cfg.mvDivisor.toFloat() / capW, cfg.mvDivisor.toFloat() / capH)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            } else if (!hasTwoFrames) {
                hasTwoFrames = true
            }

            // Present real frame murni (alpha 1.0, tanpa blending)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, outW, outH)
            GLES30.glUseProgram(progPresent)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[curIdx])
            GLES30.glUniform1i(uPresTex, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            outCount++
            pendingInterp = !lastBypassed && hasTwoFrames
        } else if (hasTwoFrames && pendingInterp && !cfg.passthrough) {
            // Hanya sisipkan tepat 1 frame di titik tengah interval asli (20ms..48ms)
            val gapMs = emaFrameGapNs / 1_000_000f
            val sinceLastReal = nowNs - lastRealDrawNs
            if (gapMs !in 19.5f..48.0f || sinceLastReal < (emaFrameGapNs * 0.42f).toLong()) {
                return
            }
            if (cfg.thermalGuard && thermalThrottle.get()) {
                skipToggle = !skipToggle
                if (skipToggle) {
                    pendingInterp = false
                    return
                }
            }
            val prevIdx = 1 - curIdx
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, outW, outH)
            GLES30.glUseProgram(progInterp)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[prevIdx])
            GLES30.glUniform1i(uIntPrev, 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[curIdx])
            GLES30.glUniform1i(uIntCur, 1)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mvTex)
            GLES30.glUniform1i(uIntMv, 2)
            GLES30.glUniform2f(uIntTexelStep, cfg.mvDivisor.toFloat() / capW, cfg.mvDivisor.toFloat() / capH)
            GLES30.glUniform1f(uIntT, 0.5f)
            GLES30.glUniform1f(uIntUiGuard, if (cfg.uiGuard) 1f else 0f)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            outCount++
            pendingInterp = false
        }

        val elapsed = nowNs - statsStartNs
        if (elapsed >= 1_000_000_000L) {
            val inFps = (inCount * 1_000_000_000L / elapsed).toInt()
            val outFps = (outCount * 1_000_000_000L / elapsed).toInt()
            inCount = 0
            outCount = 0
            statsStartNs = nowNs
            onStats(inFps, outFps, lastBypassed)
        }
    }

    private fun createFbo(w: Int, h: Int, internalFmt: Int, fmt: Int, filter: Int): Pair<Int, Int> {
        val tex = IntArray(1)
        val fbo = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFmt, w, h, 0, fmt, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        GLES30.glGenFramebuffers(1, fbo, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[0], 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        return Pair(fbo[0], tex[0])
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES30.glCreateShader(type)
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] == GLES30.GL_TRUE) { "Shader compile error: ${GLES30.glGetShaderInfoLog(sh)}" }
        return sh
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES30.GL_TRUE) { "Program link error: ${GLES30.glGetProgramInfoLog(prog)}" }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    private fun releaseGl() {
        try {
            destroyFbos()
            inputSurface?.release()
            surfaceTexture?.release()
            inputSurface = null
            surfaceTexture = null
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        } catch (_: Exception) {}
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        eglSurface = EGL14.EGL_NO_SURFACE
    }
}
