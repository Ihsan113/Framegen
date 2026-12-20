package com.danzku.m5framegen

import android.content.Context

data class FgConfig(
    val mode: String = "30to60",       // "30to60", "45to90", "auto"
    val quality: Int = 4,              // Luma/MV downscale divisor: 6 (Hemat), 4 (Seimbang), 3 (Tajam)
    val uiGuard: Boolean = true,       // Jaga teks/UI statis agar minim ghosting
    val showHud: Boolean = true,       // Tampilkan pill FPS & suhu
    val captureScale: Float = 0.75f    // Skala resolusi buffer capture untuk meringankan Mali-G57 MC2
) {
    val targetOutFps: Int
        get() = when (mode) {
            "45to90" -> 90
            "auto" -> 90
            else -> 60
        }

    fun save(ctx: Context) {
        ctx.getSharedPreferences("m5_fg_prefs", Context.MODE_PRIVATE).edit()
            .putString("mode", mode)
            .putInt("quality", quality)
            .putBoolean("uiGuard", uiGuard)
            .putBoolean("showHud", showHud)
            .putFloat("captureScale", captureScale)
            .apply()
    }

    companion object {
        fun load(ctx: Context): FgConfig {
            val p = ctx.getSharedPreferences("m5_fg_prefs", Context.MODE_PRIVATE)
            return FgConfig(
                mode = p.getString("mode", "30to60") ?: "30to60",
                quality = p.getInt("quality", 4),
                uiGuard = p.getBoolean("uiGuard", true),
                showHud = p.getBoolean("showHud", true),
                captureScale = p.getFloat("captureScale", 0.75f)
            )
        }
    }
}
