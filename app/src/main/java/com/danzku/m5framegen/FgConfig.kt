package com.danzku.m5framegen

import android.content.Context

data class FgConfig(
    val mode: String = "30to60",       // "30to60" | "45to90"
    val preset: String = "seimbang",   // "adem" | "seimbang" | "tajam"
    val passthrough: Boolean = false,  // true = uji kecerahan/delay 1:1
    val uiGuard: Boolean = true,       // Jaga teks & HUD statis minim ghosting
    val showHud: Boolean = true        // Pill FPS mengambang
) {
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
        ctx.getSharedPreferences("m5_fg_v3", Context.MODE_PRIVATE).edit()
            .putString("mode", mode)
            .putString("preset", preset)
            .putBoolean("passthrough", passthrough)
            .putBoolean("uiGuard", uiGuard)
            .putBoolean("showHud", showHud)
            .apply()
    }

    companion object {
        fun load(ctx: Context): FgConfig {
            val p = ctx.getSharedPreferences("m5_fg_v3", Context.MODE_PRIVATE)
            return FgConfig(
                mode = p.getString("mode", "30to60") ?: "30to60",
                preset = p.getString("preset", "seimbang") ?: "seimbang",
                passthrough = p.getBoolean("passthrough", false),
                uiGuard = p.getBoolean("uiGuard", true),
                showHud = p.getBoolean("showHud", true)
            )
        }
    }
}
