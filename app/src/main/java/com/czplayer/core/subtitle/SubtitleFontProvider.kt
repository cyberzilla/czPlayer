package com.czplayer.core.subtitle

import android.content.Context
import java.io.File
import java.io.FileOutputStream

object SubtitleFontProvider {

    data class FontPaths(
        val fontsDir: File,
        val configDir: File
    )

    private val BUNDLED_FONTS = listOf(
        "DroidSans.ttf",
        "DroidSans-Bold.ttf",
        "Inter-Regular.otf",
        "Inter-SemiBold.otf"
    )

    @Volatile
    private var cachedPaths: FontPaths? = null

    fun ensureFontsReady(context: Context): FontPaths {
        cachedPaths?.let { if (it.fontsDir.exists() && it.configDir.exists()) return it }

        val fontsDir = File(context.filesDir, "cz_fonts").apply { mkdirs() }
        val configDir = File(context.filesDir, "cz_mpv_config").apply { mkdirs() }

        for (fileName in BUNDLED_FONTS) {
            val target = File(fontsDir, fileName)
            if (!target.exists() || target.length() == 0L) {
                runCatching {
                    context.assets.open("fonts/$fileName").use { input ->
                        FileOutputStream(target).use { output -> input.copyTo(output) }
                    }
                }
            }
        }

        // Default fallback subfont.ttf for libass when system fonts are broken/customized
        val subfontTarget = File(configDir, "subfont.ttf")
        if (!subfontTarget.exists() || subfontTarget.length() == 0L) {
            val droidSans = File(fontsDir, "DroidSans.ttf")
            if (droidSans.exists()) {
                runCatching { droidSans.copyTo(subfontTarget, overwrite = true) }
            }
        }

        return FontPaths(fontsDir = fontsDir, configDir = configDir).also { cachedPaths = it }
    }
}
