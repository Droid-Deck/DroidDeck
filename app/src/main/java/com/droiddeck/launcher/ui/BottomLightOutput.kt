package com.droiddeck.launcher.ui

internal data class BottomLightOutput(val windowBrightness: Float?, val overlayOpacity: Float) {
    companion object {
        // On the Thor, the presentation window's brightness can affect both built-in panels.
        // Keep the backlight alone and darken only the contents of this presentation.
        fun usePanelDimmer(model: String, builtIn: Boolean): Boolean =
            builtIn && model.trim().startsWith("ayn thor", ignoreCase = true)

        fun resolve(panelDimmer: Boolean, level: Float, off: Boolean): BottomLightOutput {
            if (panelDimmer) {
                val opacity = when {
                    off -> 1f
                    level < 0f -> 0f // Follow system, without overriding window brightness.
                    else -> 1f - level.coerceIn(0f, 1f)
                }
                return BottomLightOutput(null, opacity)
            }
            return BottomLightOutput(level, if (off) 1f else 0f)
        }
    }
}
