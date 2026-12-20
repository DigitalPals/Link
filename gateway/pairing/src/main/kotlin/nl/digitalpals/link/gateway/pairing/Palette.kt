package nl.digitalpals.link.gateway.pairing

import android.content.Context
import android.content.res.Configuration

/**
 * Link's fixed Material 3 scheme (seed #415F91, docs/design/gateway-dashboard).
 * No dynamic colour: states look the same every time on a dedicated Pixel.
 */
internal class Palette private constructor(
    val dark: Boolean,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
    val error: Int,
    val onError: Int,
    val errorContainer: Int,
    val onErrorContainer: Int,
    val surface: Int,
    val lowest: Int,
    val low: Int,
    val container: Int,
    val high: Int,
    val highest: Int,
    val onSurface: Int,
    val onSurfaceVariant: Int,
    val outline: Int,
    val outlineVariant: Int,
    val ok: Int,
    val okContainer: Int,
    val onOkContainer: Int,
    val warnContainer: Int,
    val onWarnContainer: Int,
) {
    fun container(tone: Tone) = when (tone) {
        Tone.ok -> okContainer
        Tone.warn -> warnContainer
        Tone.err -> errorContainer
        Tone.neutral -> highest
        Tone.primary -> primaryContainer
    }

    fun on(tone: Tone) = when (tone) {
        Tone.ok -> onOkContainer
        Tone.warn -> onWarnContainer
        Tone.err -> onErrorContainer
        Tone.neutral -> onSurfaceVariant
        Tone.primary -> onPrimaryContainer
    }

    companion object {
        private fun c(rgb: Long) = (0xFF000000 or rgb).toInt()

        val light = Palette(
            dark = false,
            primary = c(0x415f91), onPrimary = c(0xffffff),
            primaryContainer = c(0xd6e3ff), onPrimaryContainer = c(0x284777),
            secondaryContainer = c(0xdae2f9), onSecondaryContainer = c(0x3e4759),
            error = c(0xba1a1a), onError = c(0xffffff),
            errorContainer = c(0xffdad6), onErrorContainer = c(0x93000a),
            surface = c(0xf9f9ff), lowest = c(0xffffff), low = c(0xf3f3fa), container = c(0xededf4),
            high = c(0xe7e8ee), highest = c(0xe2e2e9),
            onSurface = c(0x191c20), onSurfaceVariant = c(0x44474e),
            outline = c(0x74777f), outlineVariant = c(0xc4c6d0),
            ok = c(0x2b6c3a), okContainer = c(0xc8f0cc), onOkContainer = c(0x0b3a17),
            warnContainer = c(0xffdcbe), onWarnContainer = c(0x693c00),
        )

        val night = Palette(
            dark = true,
            primary = c(0xaac7ff), onPrimary = c(0x0a305f),
            primaryContainer = c(0x284777), onPrimaryContainer = c(0xd6e3ff),
            secondaryContainer = c(0x3e4759), onSecondaryContainer = c(0xdae2f9),
            error = c(0xffb4ab), onError = c(0x690005),
            errorContainer = c(0x93000a), onErrorContainer = c(0xffdad6),
            surface = c(0x111318), lowest = c(0x0c0e13), low = c(0x191c20), container = c(0x1d2024),
            high = c(0x282a2f), highest = c(0x33353a),
            onSurface = c(0xe2e2e9), onSurfaceVariant = c(0xc4c6d0),
            outline = c(0x8e9099), outlineVariant = c(0x44474e),
            ok = c(0x8fd89a), okContainer = c(0x1d5129), onOkContainer = c(0xc8f0cc),
            warnContainer = c(0x5a3300), onWarnContainer = c(0xffdcbe),
        )

        /** Light and dark follow the system. */
        fun of(context: Context) =
            if (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) night
            else light
    }
}
