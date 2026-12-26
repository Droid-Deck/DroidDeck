package com.droiddeck.launcher.input

import android.content.Context
import com.droiddeck.launcher.R

object ControllerPrefs {
    const val STEAM_BLUE = 0xFF1A9FFF.toInt()
    const val OFF = "off"

    val tints = listOf(
        STEAM_BLUE to R.string.ctrl_tint_steam_blue,
        0xFF66C0F4.toInt() to R.string.ctrl_tint_sky,
        0xFFE8EEF4.toInt() to R.string.ctrl_tint_white,
        0xFFC77DFF.toInt() to R.string.ctrl_tint_violet,
        0xFF3DDC84.toInt() to R.string.ctrl_tint_green,
        0xFFFFA726.toInt() to R.string.ctrl_tint_amber,
        0xFFFF5252.toInt() to R.string.ctrl_tint_red,
        0xFFFF6FB5.toInt() to R.string.ctrl_tint_pink,
    )

    val opacities = listOf(40, 60, 80, 100)
    val onScreenOpacityRange = 10..100

    val sizes = listOf(80, 85, 90, 95, 100, 105, 110, 115, 120, 125)

    val deadZones = listOf(0, 5, 8, 12, 15, 20, 25)
    const val DEFAULT_DEAD_ZONE_PERCENT = 12

    val mappable = listOf(
        "a" to R.string.ctrl_button_a, "b" to R.string.ctrl_button_b, "x" to R.string.ctrl_button_x, "y" to R.string.ctrl_button_y,
        "lb" to R.string.ctrl_button_lb, "rb" to R.string.ctrl_button_rb, "lt" to R.string.ctrl_button_lt, "rt" to R.string.ctrl_button_rt,
        "select" to R.string.ctrl_button_view, "start" to R.string.ctrl_button_menu,
    )

    val targets = listOf(
        "a" to R.string.ctrl_target_a, "b" to R.string.ctrl_target_b, "x" to R.string.ctrl_target_x, "y" to R.string.ctrl_target_y,
        "lb" to R.string.ctrl_target_lb, "rb" to R.string.ctrl_target_rb, "lt" to R.string.ctrl_target_lt, "rt" to R.string.ctrl_target_rt,
        "l3" to R.string.ctrl_target_l3, "r3" to R.string.ctrl_target_r3, "select" to R.string.ctrl_target_view, "start" to R.string.ctrl_target_menu, "guide" to R.string.ctrl_target_steam,
        "up" to R.string.ctrl_target_up, "down" to R.string.ctrl_target_down, "left" to R.string.ctrl_target_left, "right" to R.string.ctrl_target_right,
        OFF to R.string.ctrl_target_hidden,
    )

    class Settings(
        val tint: Int,
        val opacity: Int,
        val size: Int,
        val stickClick: Boolean,
        val adaptiveSticks: Boolean,
        val onScreenOpacity: Int,
        val rumble: Boolean,
        val virtualHaptics: Boolean,
        val rumbleLeftMin: Int,
        val rumbleLeftMax: Int,
        val rumbleRightMin: Int,
        val rumbleRightMax: Int,
        val steamButton: Boolean,
        val qamButton: Boolean,
        val keyboardButton: Boolean,
        val selectSteam: Boolean,
        val joyConVr: Boolean,
        val snap: Boolean,
        val customLayout: Boolean,
        val mapping: Map<String, String>,
        val deadZone: Int,
    )

    internal fun prefs(context: Context) = context.getSharedPreferences("controller", Context.MODE_PRIVATE)

    fun read(context: Context): Settings {
        val p = prefs(context)
        return Settings(
            tint = p.getInt("tint", STEAM_BLUE),
            opacity = p.getInt("opacity", 100).takeIf { it in opacities } ?: 100,
            size = p.getInt("size", 100).takeIf { it in sizes } ?: 100,
            stickClick = p.getBoolean("stickClick", true),
            adaptiveSticks = p.getBoolean("adaptiveSticks", false),
            onScreenOpacity = onScreenOpacity(context),
            rumble = rumbleEnabled(context),
            virtualHaptics = virtualHapticsEnabled(context),
            rumbleLeftMin = rumbleLeftMin(context),
            rumbleLeftMax = rumbleLeftMax(context),
            rumbleRightMin = rumbleRightMin(context),
            rumbleRightMax = rumbleRightMax(context),
            steamButton = p.getBoolean("steamButton", true),
            qamButton = p.getBoolean("qamButton", true),
            keyboardButton = p.getBoolean("keyboardButton", true),
            selectSteam = p.getBoolean("selectSteam", false),
            joyConVr = joyConVr(context),
            snap = snap(context),
            customLayout = p.all.keys.any { it.startsWith("layout.") },
            mapping = mappable.associate { (id, _) -> id to target(context, id) },
            deadZone = deadZone(context),
        )
    }

    fun target(context: Context, id: String): String =
        prefs(context).getString("map.$id", id)?.takeIf { t -> targets.any { it.first == t } } ?: id

    fun setTarget(context: Context, id: String, target: String) {
        prefs(context).edit().putString("map.$id", target).apply()
    }

    fun setTint(context: Context, tint: Int) {
        prefs(context).edit().putInt("tint", tint).apply()
    }

    fun setOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt("opacity", percent).apply()
    }

    fun setSize(context: Context, percent: Int) {
        prefs(context).edit().putInt("size", percent).apply()
    }

    fun setStickClick(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("stickClick", on).apply()
    }

    fun onScreenOpacity(context: Context): Int =
        prefs(context).getInt("onScreenOpacity", 100).coerceIn(onScreenOpacityRange)

    fun setOnScreenOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt("onScreenOpacity", percent.coerceIn(onScreenOpacityRange)).apply()
    }

    fun setAdaptiveSticks(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("adaptiveSticks", on).apply()
    }

    fun rumbleEnabled(context: Context): Boolean = prefs(context).getBoolean("rumble", true)

    fun trackpadMomentum(context: Context): Boolean = prefs(context).getBoolean("trackpadMomentum", true)

    fun setTrackpadMomentum(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("trackpadMomentum", on).apply()
    }

    fun virtualHapticsEnabled(context: Context): Boolean = prefs(context).getBoolean("virtualHaptics", false)

    fun setVirtualHaptics(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("virtualHaptics", on).apply()
    }

    fun rumbleLeftMin(context: Context): Int = prefs(context).getInt("rumbleLeftMin", 0).coerceIn(0, 255)
    fun rumbleLeftMax(context: Context): Int = prefs(context).getInt("rumbleLeftMax", 255).coerceIn(0, 255)
    fun rumbleRightMin(context: Context): Int = prefs(context).getInt("rumbleRightMin", 0).coerceIn(0, 255)
    fun rumbleRightMax(context: Context): Int = prefs(context).getInt("rumbleRightMax", 255).coerceIn(0, 255)

    fun setRumbleLeftRange(context: Context, min: Int, max: Int) {
        val lo = min.coerceIn(0, 255)
        val hi = max.coerceIn(lo, 255)
        prefs(context).edit().putInt("rumbleLeftMin", lo).putInt("rumbleLeftMax", hi).apply()
    }

    fun setRumbleRightRange(context: Context, min: Int, max: Int) {
        val lo = min.coerceIn(0, 255)
        val hi = max.coerceIn(lo, 255)
        prefs(context).edit().putInt("rumbleRightMin", lo).putInt("rumbleRightMax", hi).apply()
    }

    fun deadZone(context: Context): Int =
        prefs(context).getInt("deadZone", DEFAULT_DEAD_ZONE_PERCENT).takeIf { it in deadZones } ?: DEFAULT_DEAD_ZONE_PERCENT

    fun setDeadZone(context: Context, percent: Int) {
        prefs(context).edit().putInt("deadZone", percent).apply()
    }

    fun setRumble(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("rumble", on).apply()
    }

    fun setSteamButton(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("steamButton", on).apply()
    }

    fun setKeyboardButton(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("keyboardButton", on).apply()
    }

    fun setSelectSteam(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("selectSteam", on).apply()
    }

    fun joyConVr(context: Context): Boolean = prefs(context).getBoolean("joyConVr", true)

    fun setJoyConVr(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("joyConVr", on).apply()
    }

    fun snap(context: Context): Boolean = prefs(context).getBoolean("snap", true)

    fun setSnap(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("snap", on).apply()
    }

    /** Layout editor grid cells across the width: 0 (no grid), or one of [editorGrids]. */
    val editorGrids = listOf(0, 50, 25)

    fun editorGrid(context: Context): Int = prefs(context).getInt("editorGrid", 0).takeIf { it in editorGrids } ?: 0

    fun setEditorGrid(context: Context, cells: Int) {
        prefs(context).edit().putInt("editorGrid", cells.takeIf { it in editorGrids } ?: 0).apply()
    }

    fun layout(context: Context, width: Int, height: Int): Map<String, Pair<Float, Float>> {
        val raw = prefs(context).getString("layout.${width}x$height", null) ?: return emptyMap()
        return raw.split(';').mapNotNull { entry ->
            val (group, pos) = entry.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
            val (x, y) = pos.split(',').mapNotNull { it.toFloatOrNull() }.takeIf { it.size == 2 } ?: return@mapNotNull null
            group to (x to y)
        }.toMap()
    }

    fun setLayout(context: Context, width: Int, height: Int, positions: Map<String, Pair<Float, Float>>) {
        val raw = positions.entries.joinToString(";") { (group, pos) -> "$group:${pos.first},${pos.second}" }
        prefs(context).edit().putString("layout.${width}x$height", raw).apply()
    }

    fun resetLayout(context: Context, width: Int, height: Int) {
        prefs(context).edit().remove("layout.${width}x$height").apply()
    }

    fun resetAll(context: Context) {
        prefs(context).edit().clear().putBoolean("rumble", true).apply()
    }
}
