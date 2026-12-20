package com.danzku.m5framegen

import android.content.Context

data class FgConfig(
    val mode: String = "30to60",       // "30to60" (60Hz), "45to90" (90Hz)
    val preset: String = "seimbang",   // "adem", "seimbang", "tajam"
    val passthrough: Boolean = false,  // true = uji 1:1 tanpa interpolasi
    val uiGuard: Boolean = true,       // Jaga teks/HUD statis minim ghosting
    val autoTurbo: Boolean = true,     // Root: pin thread A76 + auto GPU lock MT6789
    val thermalGuard: Boolean = true,  // Kurangi beban otomatis jika suhu >= 43°C
    val showHud: Boolean = true        // Pill FPS & suhu mengambang
) {
    val targetHz: Int
        get() = if (mode == "45to90") 90 else 60

    val captureScale: Float
        get() = when (preset) {
            "adem" -> 0.60f
            "tajam" -> 0.85f
            else -> 0.75f
        }

    val mvDivisor: Int
        get() = when (preset) {
            "adem" -> 6
            "tajam" -> 3
            else -> 4
        }

    fun save(ctx: Context) {
        ctx.getSharedPreferences("m5_fg_v21", Context.MODE_PRIVATE).edit()
            .putString("mode", mode)
            .putString("preset", preset)
            .putBoolean("passthrough", passthrough)
            .putBoolean("uiGuard", uiGuard)
            .putBoolean("autoTurbo", autoTurbo)
            .putBoolean("thermalGuard", thermalGuard)
            .putBoolean("showHud", showHud)
            .apply()
    }

    companion object {
        fun load(ctx: Context): FgConfig {
            val p = ctx.getSharedPreferences("m5_fg_v21", Context.MODE_PRIVATE)
            return FgConfig(
                mode = p.getString("mode", "30to60") ?: "30to60",
                preset = p.getString("preset", "seimbang") ?: "seimbang",
                passthrough = p.getBoolean("passthrough", false),
                uiGuard = p.getBoolean("uiGuard", true),
                autoTurbo = p.getBoolean("autoTurbo", true),
                thermalGuard = p.getBoolean("thermalGuard", true),
                showHud = p.getBoolean("showHud", true)
            )
        }
    }
}
