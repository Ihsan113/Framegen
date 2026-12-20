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
import android.view.Choreographer
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/**
 * Mesin Frame Generation OpenGL ES 3.0 khusus POCO M5 (Mali-G57 MC2).
 * Mendukung resize / rotasi dinamis (portrait <-> landscape) tanpa restart service.
 */
class FgRenderer(
    private var capW: Int,
    private var capH: Int,
    private val outSurface: Surface,
    private var outW: Int,
    private var outH: Int,
    private val configRef: AtomicReference<FgConfig>,
    private val onStats: (inFps: Int, outFps: Int) -> Unit,
    private val onInputSurfaceReady: (Surface) -> Unit,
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
    private val lumaTex = IntArray(2)
    private val lumaFbo = IntArray(2)
    private var mvTex = 0
    private var mvFbo = 0

    private var lumaW = 1
    private var lumaH = 1
    private var mvW = 1
    private var mvH = 1
    private var curIdx = 0
    private var hasTwoFrames = false
    private val frameAvailable = AtomicBoolean(false)

    private var progOes = 0
    private var progLuma = 0
    private var progMv = 0
    private var progInterp = 0
    private var progPresent = 0

    private var uOesTex = -1
    private var uOesMat = -1
    private var uLumaTex = -1
    private var uLumaTexel = -1
    private var uMvCur = -1
    private var uMvPrev = -1
    private var uMvSize = -1
    private var uIntPrev = -1
    private var uIntCur = -1
    private var uIntMv = -1
    private var uIntLS = -1
    private var uIntBN = -1
    private var uIntT = -1
    private var uIntUiGuard = -1
    private var uPresTex = -1

    private var dummyVao = 0
    private var inCount = 0
    private var outCount = 0
    private var statsStartNs = 0L
    private var pendingInterp = false

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running.get()) return
            renderTick(frameTimeNanos)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (running.getAndSet(true)) return
        val ht = HandlerThread("M5FgGL", Thread.MAX_PRIORITY)
        ht.start()
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        h.post {
            try {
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
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val h = handler ?: return
        h.post {
            try {
                Choreographer.getInstance().removeFrameCallback(frameCallback)
            } catch (_: Exception) {}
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

        val surfAttr = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, cfg, outSurface, surfAttr, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed"
        }
        EGL14.eglSwapInterval(eglDisplay, 1)
    }

    private fun initGlResources() {
        val vaos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        dummyVao = vaos[0]

        progOes = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_OES_BLIT)
        progLuma = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_LUMA_DOWN)
        progMv = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_MV_SAD)
        progInterp = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_INTERP)
        progPresent = linkProgram(FgShaders.VS_FULLSCREEN, FgShaders.FS_PRESENT)

        uOesTex = GLES30.glGetUniformLocation(progOes, "uTex")
        uOesMat = GLES30.glGetUniformLocation(progOes, "uTexMatrix")

        uLumaTex = GLES30.glGetUniformLocation(progLuma, "uTex")
        uLumaTexel = GLES30.glGetUniformLocation(progLuma, "uTexel")

        uMvCur = GLES30.glGetUniformLocation(progMv, "uCur")
        uMvPrev = GLES30.glGetUniformLocation(progMv, "uPrev")
        uMvSize = GLES30.glGetUniformLocation(progMv, "uSize")

        uIntPrev = GLES30.glGetUniformLocation(progInterp, "uPrev")
        uIntCur = GLES30.glGetUniformLocation(progInterp, "uCur")
        uIntMv = GLES30.glGetUniformLocation(progInterp, "uMv")
        uIntLS = GLES30.glGetUniformLocation(progInterp, "uLS")
        uIntBN = GLES30.glGetUniformLocation(progInterp, "uBN")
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
        val div = max(2, configRef.get().quality)
        lumaW = max(16, capW / div)
        lumaH = max(16, capH / div)
        mvW = max(2, (lumaW + 7) / 8)
        mvH = max(2, (lumaH + 7) / 8)

        for (i in 0..1) {
            val pair = createFbo(lumaW, lumaH, GLES30.GL_R8, GLES30.GL_RED, GLES30.GL_NEAREST)
            lumaFbo[i] = pair.first
            lumaTex[i] = pair.second
        }
        val mvPair = createFbo(mvW, mvH, GLES30.GL_RGBA8, GLES30.GL_RGBA, GLES30.GL_NEAREST)
        mvFbo = mvPair.first
        mvTex = mvPair.second
    }

    private fun destroyFbos() {
        GLES30.glDeleteFramebuffers(2, frameFbo, 0)
        GLES30.glDeleteTextures(2, frameTex, 0)
        GLES30.glDeleteFramebuffers(2, lumaFbo, 0)
        GLES30.glDeleteTextures(2, lumaTex, 0)
        if (mvFbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(mvFbo), 0)
        if (mvTex != 0) GLES30.glDeleteTextures(1, intArrayOf(mvTex), 0)
        mvFbo = 0
        mvTex = 0
    }

    private fun renderTick(nowNs: Long) {
        val cfg = configRef.get()
        GLES30.glBindVertexArray(dummyVao)

        if (frameAvailable.getAndSet(false)) {
            val st = surfaceTexture ?: return
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)

            val prevIdx = curIdx
            curIdx = 1 - curIdx
            inCount++

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frameFbo[curIdx])
            GLES30.glViewport(0, 0, capW, capH)
            GLES30.glUseProgram(progOes)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
            GLES30.glUniform1i(uOesTex, 0)
            GLES30.glUniformMatrix4fv(uOesMat, 1, false, texMatrix, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, lumaFbo[curIdx])
            GLES30.glViewport(0, 0, lumaW, lumaH)
            GLES30.glUseProgram(progLuma)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[curIdx])
            GLES30.glUniform1i(uLumaTex, 0)
            GLES30.glUniform2f(uLumaTexel, 1f / capW, 1f / capH)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

            if (hasTwoFrames) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, mvFbo)
                GLES30.glViewport(0, 0, mvW, mvH)
                GLES30.glUseProgram(progMv)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lumaTex[curIdx])
                GLES30.glUniform1i(uMvCur, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lumaTex[prevIdx])
                GLES30.glUniform1i(uMvPrev, 1)
                GLES30.glUniform2i(uMvSize, lumaW, lumaH)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            } else {
                hasTwoFrames = true
            }

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, outW, outH)
            GLES30.glUseProgram(progPresent)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frameTex[curIdx])
            GLES30.glUniform1i(uPresTex, 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            outCount++
            pendingInterp = true
        } else if (hasTwoFrames && pendingInterp) {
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
            GLES30.glUniform2f(uIntLS, lumaW.toFloat(), lumaH.toFloat())
            GLES30.glUniform2i(uIntBN, mvW, mvH)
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
            onStats(inFps, outFps)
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
