package com.droiddeck.launcher.session

import android.content.res.Configuration
import androidx.annotation.StringRes
import com.droiddeck.launcher.R

enum class FullscreenMode(@StringRes val label: Int) {
    ALWAYS(R.string.widgets_on),
    LANDSCAPE_ONLY(R.string.setup_fullscreen_landscape_only),
    OFF(R.string.widgets_off);

    fun hidesSystemBars(orientation: Int): Boolean =
        this == ALWAYS || (this == LANDSCAPE_ONLY && orientation == Configuration.ORIENTATION_LANDSCAPE)

    companion object {
        fun fromStored(value: String?): FullscreenMode? = entries.firstOrNull { it.name == value }
    }
}
