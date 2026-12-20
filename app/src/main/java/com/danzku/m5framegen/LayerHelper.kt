package com.danzku.m5framegen

import android.view.SurfaceControl
import android.view.SurfaceView
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Helper ringan khusus Frame Gen (tanpa GPU lock, tanpa CPU governor, tanpa SkiaGL override).
 * - Mengecualikan overlay SurfaceView dari capture (eSkipScreenshot)
 * - Mengecek ketersediaan root KernelSU & daftar layer game aktif
 */
object LayerHelper {

    fun checkRoot(): Boolean {
        return try {
            val proc = ProcessBuilder("su", "-c", "id -u").start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLine()?.trim() ?: "" }
            proc.waitFor(3, TimeUnit.SECONDS)
            proc.exitValue() == 0 && out == "0"
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Terapkan flag eSkipScreenshot (0x40) pada SurfaceControl milik overlay SurfaceView
     * agar VirtualDisplay tidak menangkap ulang overlay sendiri (memutus feedback loop).
     */
    fun applySkipScreenshot(sv: SurfaceView): Boolean {
        return try {
            val sc: SurfaceControl = sv.surfaceControl
            val tx = SurfaceControl.Transaction()
            var applied = false
            try {
                val m = tx.javaClass.getMethod(
                    "setSkipScreenshot",
                    SurfaceControl::class.java,
                    Boolean::class.javaPrimitiveType
                )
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
}
