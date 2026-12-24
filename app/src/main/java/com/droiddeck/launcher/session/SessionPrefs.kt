package com.droiddeck.launcher.session

import android.content.Context
import android.content.pm.ActivityInfo
import androidx.annotation.StringRes
import com.droiddeck.launcher.R
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.core.TextureFiltering
import com.droiddeck.launcher.core.ZramSupport
import com.droiddeck.launcher.gpu.Cardboard
import com.droiddeck.launcher.gpu.FrameGen
import com.droiddeck.launcher.gpu.ScreenEffects
import com.droiddeck.launcher.gpu.SystemVulkanDriver
import com.droiddeck.launcher.gpu.TurnipDriver
import com.droiddeck.launcher.input.SecondScreenMode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private const val SCREEN_EFFECTS_PROFILE_UPSCALER_KEY = "upscaler"

object SessionPrefs {
    data class GameTextureFiltering(val anisotropy: Int? = null, val lodBias: String? = null)

    const val SUSPEND_AUTO = "auto"
    const val SUSPEND_NATIVE = "native"
    const val SUSPEND_MANUAL = "manual"
    const val SUSPEND_NEVER = "never"
    private const val LEGACY_SUSPEND_DOWNLOADS = "downloads"
    private const val STEAM_DOWNLOADS_IN_BACKGROUND = "steamDownloadsInBackground"
    private const val DECKY_ZIP_WARNING_SEEN = "deckyZipWarningSeen"
    private const val LOW_STORAGE_WARNING = "lowStorageWarning"
    private const val SLOW_USB_WARNING_OFF = "slowUsbWarningOff"
    private const val SLOW_USB_DISMISSED = "slowUsbDismissed"

    const val CONTROLLER_DECK = "deck"
    const val CONTROLLER_SWITCH_PRO = "switchpro"
    const val CONTROLLER_XBOX360 = "xbox360"
    const val CONTROLLER_STEAM = "steamcontroller"
    const val CONTROLLER_DS4 = "dualshock4"
    const val CONTROLLER_DUALSENSE = "dualsense"
    const val CONTROLLER_NONE = "none"
    const val OSC_AUTO = "auto"
    const val OSC_ALWAYS = "always"
    const val OSC_STEAM_QAM = "steam-qam"
    const val OSC_NEVER = "never"
    const val OSC_STEAM_TOUCH = "steam-touch"

    val BACK_MENU_THEN_QAM = R.string.back_menu_then_qam
    val BACK_QAM_THEN_MENU = R.string.back_qam_then_menu

    @StringRes
    fun backActionsOrder(inverted: Boolean): Int =
        if (inverted) BACK_QAM_THEN_MENU else BACK_MENU_THEN_QAM

    private fun prefs(context: Context) = TolerantPrefs.session(context)

    enum class XwaylandRedraw(val value: String, @StringRes val label: Int) {
        AUTO("auto", R.string.setup_dual_screen_auto),
        ON("on", R.string.setup_dual_screen_on),
        OFF("off", R.string.setup_dual_screen_off);

        fun addToGuestEnvironment(guest: MutableList<String>, mali: Boolean, device: String, topSessionDir: File? = null) {
            if (!mali) return
            if (guest.none { it.startsWith("DD_XWAYLAND_REDRAW=") }) guest.add("DD_XWAYLAND_REDRAW=$value")
            if (device.equals("turner", ignoreCase = true) && guest.none { it.startsWith("DD_XWAYLAND_KPAD=") }) {
                guest.add("DD_XWAYLAND_KPAD=1")
            }
            if (topSessionDir != null) guest.add("DD_XWAYLAND_TOP_SESSION_DIR=" + topSessionDir.path)
        }
    }

    fun xwaylandRedraw(context: Context): XwaylandRedraw {
        val value = prefs(context).getString("xwaylandRedraw", null)
        return XwaylandRedraw.entries.firstOrNull { it.value == value } ?: XwaylandRedraw.AUTO
    }

    fun setXwaylandRedraw(context: Context, mode: XwaylandRedraw) {
        prefs(context).edit().putString("xwaylandRedraw", mode.value).apply()
    }

    val orientationOptions = listOf(
        ActivityInfo.SCREEN_ORIENTATION_USER to R.string.setup_launcher_orientation_auto,
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT to R.string.setup_orientation_portrait,
        ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE to R.string.setup_orientation_auto,
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE to R.string.setup_orientation_landscape,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE to R.string.setup_orientation_reverse,
    )

    fun orientation(context: Context): Int =
        prefs(context).getInt("orientation", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
            .takeIf { value -> orientationOptions.any { it.first == value } }
            ?: ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

    fun orientation(context: Context, mode: String?): Int {
        val key = when (mode) {
            "steam", SessionService.MODE_STEAM, SessionService.MODE_RUN -> "orientation.steam"
            "desktop", SessionService.MODE_DESKTOP -> "orientation.desktop"
            else -> null
        } ?: return orientation(context)
        val stored = prefs(context).getInt(key, Int.MIN_VALUE)
        return if (stored == Int.MIN_VALUE) orientation(context)
            else stored.takeIf { value -> orientationOptions.any { it.first == value } } ?: orientation(context)
    }

    fun setOrientation(context: Context, mode: String, orientation: Int) {
        require(mode == "steam" || mode == "desktop")
        require(orientationOptions.any { it.first == orientation })
        val key = if (mode == "steam") "orientation.steam" else "orientation.desktop"
        prefs(context).edit().putInt(key, orientation).apply()
    }

    /** The session menu's width in dp the user dragged it to; null keeps the default. */
    fun drawerWidthDp(context: Context): Int? = prefs(context).getInt("drawerWidthDp", 0).takeIf { it > 0 }

    fun setDrawerWidthDp(context: Context, dp: Int) {
        prefs(context).edit().putInt("drawerWidthDp", dp).apply()
    }

    fun setOrientation(context: Context, orientation: Int) {
        require(orientationOptions.any { it.first == orientation })
        prefs(context).edit().putInt("orientation", orientation).apply()
    }

    fun windowOrientation(context: Context, followScreen: Boolean, smallestWidthDp: Int, mode: String? = null): Int {
        val modeKey = when (mode) {
            "steam", SessionService.MODE_STEAM, SessionService.MODE_RUN -> "orientation.steam"
            "desktop", SessionService.MODE_DESKTOP -> "orientation.desktop"
            else -> null
        }
        val preferences = prefs(context)
        if (modeKey != null && preferences.contains(modeKey)) return orientation(context, mode)
        return if (followScreen && smallestWidthDp >= SessionDisplay.UNFOLDED_MIN_DP && !preferences.contains("orientation"))
            ActivityInfo.SCREEN_ORIENTATION_USER else orientation(context)
    }

    fun portrait(context: Context, mode: String? = null): Boolean = when (orientation(context, mode)) {
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> true
        ActivityInfo.SCREEN_ORIENTATION_USER ->
            context.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
        else -> false
    }

    fun launcherFullscreenMode(context: Context): FullscreenMode {
        val preferences = prefs(context)
        return FullscreenMode.fromStored(preferences.getString("launcherFullscreenMode", null))
            ?: if (preferences.getBoolean("launcherFullscreen", true)) FullscreenMode.ALWAYS else FullscreenMode.OFF
    }

    fun setLauncherFullscreenMode(context: Context, mode: FullscreenMode) {
        prefs(context).edit().putString("launcherFullscreenMode", mode.name).apply()
    }

    fun sessionFullscreenMode(context: Context): FullscreenMode =
        FullscreenMode.fromStored(prefs(context).getString("sessionFullscreenMode", null)) ?: FullscreenMode.ALWAYS

    fun setSessionFullscreenMode(context: Context, mode: FullscreenMode) {
        prefs(context).edit().putString("sessionFullscreenMode", mode.name).apply()
    }

    fun launcherFrost(context: Context): Boolean = prefs(context).getBoolean("launcherFrost", false)

    fun setLauncherFrost(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("launcherFrost", on).apply()
    }

    fun frostWallpaper(context: Context): Boolean = prefs(context).getBoolean("frostWallpaper", true)

    fun setFrostWallpaper(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("frostWallpaper", on).apply()
    }

    fun frostCards(context: Context): Boolean = prefs(context).getBoolean("frostCards", true)

    fun setFrostCards(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("frostCards", on).apply()
    }

    fun frostTransparency(context: Context): Int = frostPercent(context, "frostTransparency", com.droiddeck.launcher.ui.FROST_WALLPAPER_DEFAULT)

    fun setFrostTransparency(context: Context, percent: Int) = setFrostPercent(context, "frostTransparency", percent)

    fun frostCardTransparency(context: Context): Int = frostPercent(context, "frostCardTransparency", com.droiddeck.launcher.ui.FROST_DEFAULT)

    fun setFrostCardTransparency(context: Context, percent: Int) = setFrostPercent(context, "frostCardTransparency", percent)

    private fun frostPercent(context: Context, key: String, default: Int): Int =
        prefs(context).getInt(key, default).coerceIn(0, com.droiddeck.launcher.ui.FROST_MAX)

    private fun setFrostPercent(context: Context, key: String, percent: Int) {
        prefs(context).edit().putInt(key, percent.coerceIn(0, com.droiddeck.launcher.ui.FROST_MAX)).apply()
    }

    fun controllerHaptics(context: Context): Boolean = prefs(context).getBoolean("controllerHaptics", true)

    fun setControllerHaptics(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("controllerHaptics", on).apply()
    }

    fun blackFrameInsertion(context: Context): Boolean = prefs(context).getBoolean("blackFrameInsertion", false)

    fun setBlackFrameInsertion(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("blackFrameInsertion", on).apply()
    }

    fun animationsEnabled(context: Context): Boolean = prefs(context).getBoolean("animations", true)

    fun setAnimationsEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("animations", on).apply()
    }

    private fun savedDualScreenMode(context: Context, key: String): String? =
        prefs(context).getString(key, null)?.takeIf { it in com.droiddeck.launcher.input.DualScreen.modes }

    private fun legacyDualScreenMode(context: Context): String =
        if (!prefs(context).getBoolean("dualScreenLauncher", true)) com.droiddeck.launcher.input.DualScreen.MODE_OFF
        else savedDualScreenMode(context, "dualScreenMode") ?: com.droiddeck.launcher.input.DualScreen.MODE_AUTO

    fun dualScreenMode(context: Context): String = legacyDualScreenMode(context)

    fun setDualScreenMode(context: Context, mode: String) {
        val sessions = dualScreenSessionMode(context)
        prefs(context).edit().remove("dualScreenLauncher").putString("dualScreenMode", mode).putString("dualScreenSessionMode", sessions).apply()
    }

    fun dualScreenSessionMode(context: Context): String =
        savedDualScreenMode(context, "dualScreenSessionMode") ?: legacyDualScreenMode(context)

    fun setDualScreenSessionMode(context: Context, mode: String) {
        val launcher = dualScreenMode(context)
        prefs(context).edit().remove("dualScreenLauncher").putString("dualScreenMode", launcher).putString("dualScreenSessionMode", mode).apply()
    }

    fun secondScreenPanel(context: Context, desktop: Boolean): String? = prefs(context).let {
        it.getString(secondScreenPanelKey(desktop), null) ?: if (desktop) null else it.getString("secondScreenPanel", null)?.takeIf { id -> id != "custom-controls" }
    }

    fun setSecondScreenPanel(context: Context, desktop: Boolean, mode: String) {
        val store = prefs(context)
        val editor = store.edit()
        // Keep per-game Dashboard tabs that still inherit the old global Dashboard.
        // Save them in the same write that replaces that global preference.
        if (!desktop && mode != "dashboard" && secondScreenPanel(context, desktop = false) == "dashboard") {
            for ((key, value) in store.all) {
                if (!key.startsWith("bottomPage.app.") || value !is String) continue
                val panelKey = "secondScreenPanel.app." + key.removePrefix("bottomPage.app.")
                if (!store.contains(panelKey)) {
                    editor.putString(panelKey, SecondScreenMode.savedPanelId("dashboard", value))
                }
            }
        }
        editor.putString(secondScreenPanelKey(desktop), mode).apply()
    }

    private fun secondScreenPanelKey(desktop: Boolean) = if (desktop) "secondScreenPanel.desktop" else "secondScreenPanel.game"

    fun gameSecondScreenPanel(context: Context, game: String, global: String? = null): String? = prefs(context).let {
        val saved = it.getString("secondScreenPanel.app.$game", null)
        val legacy = it.getString("bottomPage.app.$game", null)
        SecondScreenMode.gamePanelId(saved, global, legacy)
    }

    fun hasGameSecondScreenPanel(context: Context, game: String): Boolean = prefs(context).let {
        it.contains("secondScreenPanel.app.$game") || it.contains("bottomPage.app.$game")
    }

    fun setGameSecondScreenPanel(context: Context, game: String, mode: String) {
        prefs(context).edit().putString("secondScreenPanel.app.$game", mode).apply()
    }

    /** The bottom screen's brightness in percent, or null to follow the system. */
    fun bottomBrightness(context: Context): Int? = prefs(context).getInt("bottomBrightness", -1).takeIf { it >= 0 }

    fun setBottomBrightness(context: Context, percent: Int) {
        prefs(context).edit().putInt("bottomBrightness", percent).apply()
    }

    fun monitorPhoneOff(context: Context): Boolean = prefs(context).getBoolean("monitorPhoneOff", false)

    fun setMonitorPhoneOff(context: Context, off: Boolean) {
        prefs(context).edit().putBoolean("monitorPhoneOff", off).apply()
    }

    fun mirrorRegion(context: Context, game: String): String? = prefs(context).getString("mirrorRegion.app.$game", null)

    fun setMirrorRegion(context: Context, game: String, region: String) {
        prefs(context).edit().putString("mirrorRegion.app.$game", region).apply()
    }

    fun mirrorHide(context: Context, game: String): String = prefs(context).getString("mirrorHide.app.$game", null) ?: "off"

    fun setMirrorHide(context: Context, game: String, mode: String) {
        prefs(context).edit().putString("mirrorHide.app.$game", mode).apply()
    }

    /** How Steam's Quick Access menu sits on the bottom screen: full, left, center or right. */
    fun quickAccessLayout(context: Context): String? = prefs(context).getString("bottomQamLayout", null)

    fun setQuickAccessLayout(context: Context, id: String) {
        prefs(context).edit().putString("bottomQamLayout", id).apply()
    }

    fun clearGameBottomScreen(context: Context, game: String) {
        prefs(context).edit().remove("secondScreenPanel.app.$game").remove("bottomPage.app.$game").remove("mirrorRegion.app.$game")
            .remove("mirrorHide.app.$game").apply()
    }

    /** The bottom-screen desktop takes touch as a trackpad unless the user switched it to direct touch. */
    fun bottomDesktopDirectTouch(context: Context): Boolean = prefs(context).getBoolean("bottomDesktopDirectTouch", false)

    fun setBottomDesktopDirectTouch(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("bottomDesktopDirectTouch", on).apply()
    }

    fun statsStrip(context: Context): String? = prefs(context).getString("statsStrip", null)

    fun setStatsStrip(context: Context, id: String) {
        prefs(context).edit().putString("statsStrip", id).apply()
    }

    fun bottomStripMetrics(context: Context): Set<StripMetric> = StripMetric.parse(prefs(context).getString("bottomStripMetrics", null))

    fun setBottomStripMetric(context: Context, metric: StripMetric, on: Boolean) {
        val now = bottomStripMetrics(context).let { if (on) it + metric else it - metric }
        prefs(context).edit().putString("bottomStripMetrics", StripMetric.encode(now)).apply()
    }

    fun bottomHud(context: Context): Boolean = prefs(context).getBoolean("bottomHud", true)

    fun setBottomHud(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("bottomHud", on).apply()
    }

    fun statsHud(context: Context): String? = prefs(context).getString("statsHud", null)

    fun setStatsHud(context: Context, id: String) {
        prefs(context).edit().putString("statsHud", id).apply()
    }

    fun statsSpeedUnit(context: Context): String? = prefs(context).getString("statsSpeedUnit", null)

    fun setStatsSpeedUnit(context: Context, id: String) {
        prefs(context).edit().putString("statsSpeedUnit", id).apply()
    }

    fun statsDash(context: Context): String? = prefs(context).getString("statsDash", null)

    fun setStatsDash(context: Context, id: String) {
        prefs(context).edit().putString("statsDash", id).apply()
    }

    fun telemetryAuto(context: Context): Boolean = prefs(context).getBoolean("telemetryAuto", true)

    fun setTelemetryAuto(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("telemetryAuto", on).apply()
    }

    fun settingsSearches(context: Context): List<String> = runCatching {
        JSONArray(prefs(context).getString("settingsSearches", null) ?: "[]").let { a -> List(a.length()) { a.getString(it) } }
    }.getOrDefault(emptyList())

    fun setSettingsSearches(context: Context, searches: List<String>) {
        prefs(context).edit().putString("settingsSearches", JSONArray(searches).toString()).apply()
    }

    fun telemetryOff(context: Context): Set<String> = prefs(context).getStringSet("telemetryOff", null)?.toSet().orEmpty()

    fun setTelemetryOff(context: Context, keys: Set<String>) {
        prefs(context).edit().putStringSet("telemetryOff", keys.toSet()).apply()
    }

    fun dualScreenSessionControls(context: Context): Boolean = prefs(context).getBoolean("dualScreenSessionControls", true)

    fun setDualScreenSessionControls(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("dualScreenSessionControls", on).apply()
    }

    fun androidTextFieldKeyboard(context: Context): Boolean = prefs(context).getBoolean("androidTextFieldKeyboard", false)

    fun setAndroidTextFieldKeyboard(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("androidTextFieldKeyboard", on).apply()
    }

    fun soundtracksIngame(context: Context): Boolean = prefs(context).getBoolean("soundtracksIngame", false)

    fun setSoundtracksIngame(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("soundtracksIngame", on).apply()
    }

    fun gameStoresSpeedTier(context: Context): String = prefs(context).getString("gameStoresSpeedTier", "fast") ?: "fast"

    fun setGameStoresSpeedTier(context: Context, tier: String) {
        prefs(context).edit().putString("gameStoresSpeedTier", tier).apply()
    }

    fun storesEpicMode(context: Context): String = prefs(context).getString("storesEpicMode", "adaptive") ?: "adaptive"

    fun storesShowMature(context: Context): Boolean = prefs(context).getBoolean("storesShowMature", false)

    fun setStoresShowMature(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("storesShowMature", show).apply()
    }

    fun storesSort(context: Context): String =
        prefs(context).getString("storesSort", null)?.takeIf { it in STORES_SORTS } ?: STORES_SORTS.first()

    fun setStoresSort(context: Context, sort: String) {
        prefs(context).edit().putString("storesSort", if (sort in STORES_SORTS) sort else STORES_SORTS.first()).apply()
    }

    fun storesView(context: Context): String =
        prefs(context).getString("storesView", null)?.takeIf { it in STORES_VIEWS } ?: DEFAULT_STORES_VIEW

    fun setStoresView(context: Context, view: String) {
        prefs(context).edit().putString("storesView", if (view in STORES_VIEWS) view else DEFAULT_STORES_VIEW).apply()
    }

    fun portsSort(context: Context): String? = prefs(context).getString("portsSort", null)

    fun setPortsSort(context: Context, sort: String) {
        prefs(context).edit().putString("portsSort", sort).apply()
    }

    fun libraryCardLevel(context: Context): Int = prefs(context).getInt("libraryCardLevel", 2)

    fun setLibraryCardLevel(context: Context, level: Int) {
        prefs(context).edit().putInt("libraryCardLevel", level).apply()
    }

    fun libraryShowTitle(context: Context): Boolean = prefs(context).getBoolean("libraryShowTitle", false)

    fun setLibraryShowTitle(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("libraryShowTitle", show).apply()
    }

    fun libraryShowSize(context: Context): Boolean = prefs(context).getBoolean("libraryShowSize", false)

    fun setLibraryShowSize(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("libraryShowSize", show).apply()
    }

    fun libraryShowRatings(context: Context): Boolean = prefs(context).getBoolean("libraryShowRatings", false)

    fun setLibraryShowRatings(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("libraryShowRatings", show).apply()
    }

    fun libraryShowHidden(context: Context): Boolean = prefs(context).getBoolean("libraryShowHidden", false)

    fun setLibraryShowHidden(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("libraryShowHidden", show).apply()
    }

    fun libraryHidden(context: Context): Set<String> = prefs(context).getStringSet("libraryHidden", null)?.toSet().orEmpty()

    fun setLibraryHidden(context: Context, keys: Set<String>) {
        prefs(context).edit().putStringSet("libraryHidden", keys.toSet()).apply()
    }

    fun railLabels(context: Context): Boolean = prefs(context).getBoolean("railLabels", false)

    fun setRailLabels(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("railLabels", show).apply()
    }

    fun discordPresence(context: Context): Boolean = prefs(context).getBoolean("discordPresence", false)

    fun setDiscordPresence(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("discordPresence", on).apply()
    }

    fun developerTools(context: Context): Boolean =
        prefs(context).getBoolean("developerTools", com.droiddeck.launcher.agent.AgentAccess.commandsEnabled(context))

    fun setDeveloperTools(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("developerTools", on).apply()
    }

    fun previewShortcuts(context: Context): Boolean = prefs(context).getBoolean("previewShortcuts", false)

    fun setPreviewShortcuts(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("previewShortcuts", on).apply()
    }

    fun fpsLimitKey(mode: String?, game: String?): String? = when (mode) {
        SessionService.MODE_RUN -> game?.trim()?.takeIf(com.droiddeck.launcher.frontend.GameLaunchLink::validId)?.let { "fpsLimit.game.$it" }
        SessionService.MODE_DESKTOP -> "fpsLimit.desktop"
        else -> null
    }

    fun savedFpsLimit(context: Context, key: String?): Int = key?.let { prefs(context).getInt(it, 0) } ?: 0

    fun saveFpsLimit(context: Context, key: String?, fps: Int) {
        key ?: return
        prefs(context).edit().apply { if (fps > 0) putInt(key, fps) else remove(key) }.apply()
    }

    internal const val DRAWER_CORNER_TAP = "drawerCornerTap"

    fun drawerCornerTap(context: Context): Boolean =
        prefs(context).getBoolean(DRAWER_CORNER_TAP, android.os.Build.MANUFACTURER.equals("Oculus", true) || android.os.Build.MANUFACTURER.equals("Meta", true))

    fun setDrawerCornerTap(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(DRAWER_CORNER_TAP, on).apply()
    }

    fun libraryShowUninstalled(context: Context): Boolean = prefs(context).getBoolean("libraryShowUninstalled", false)

    fun setLibraryShowUninstalled(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("libraryShowUninstalled", show).apply()
    }

    fun libraryShowNonSteamGames(context: Context): Boolean = prefs(context).getBoolean("libraryShowNonSteamGames", true)

    fun setLibraryShowNonSteamGames(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("libraryShowNonSteamGames", show).apply()
    }

    fun libraryFavorites(context: Context): Set<String> = prefs(context).getStringSet("libraryFavorites", null)?.toSet().orEmpty()

    fun setLibraryFavorites(context: Context, keys: Set<String>) {
        prefs(context).edit().putStringSet("libraryFavorites", keys.toSet()).apply()
    }

    fun storesTabOrderCustomized(context: Context): Boolean =
        prefs(context).getBoolean("storesTabOrderCustomized", false)

    fun setStoresTabOrderCustomized(context: Context, customized: Boolean) {
        prefs(context).edit().putBoolean("storesTabOrderCustomized", customized).apply()
    }

    fun storesTabOrder(context: Context): List<String> = idList(prefs(context).getString("storesTabOrder", null))

    /** An order nobody arranged stays unsaved, so it keeps following the default. */
    fun saveStoresTabs(context: Context, order: List<String>, hidden: Set<String>, arranged: Boolean) {
        if (arranged) setStoresTabOrderCustomized(context, true)
        if (storesTabOrderCustomized(context)) setStoresTabOrder(context, order)
        setStoresTabHidden(context, hidden)
    }

    private val LEGACY_STORES_TAB_ORDER = listOf("gog", "epic", "amazon", "xbox", "itch", "gamejolt", "battlenet", "ubisoft", "ea", "rockstar")

    /**
     * Forgets an order the user never arranged, so the Stores tabs and Library pills follow whatever the default is now.
     * Earlier versions saved the default of their day, which is why a saved order alone does not mean the user chose it.
     */
    fun settleStoresTabOrder(context: Context, defaults: List<String>) {
        if (storesTabOrderCustomized(context)) return
        val saved = storesTabOrder(context)
        if (saved.isEmpty()) return
        if (saved == LEGACY_STORES_TAB_ORDER || saved == defaults) prefs(context).edit().remove("storesTabOrder").apply()
        else setStoresTabOrderCustomized(context, true)
    }

    fun setStoresTabOrder(context: Context, order: List<String>) {
        prefs(context).edit().putString("storesTabOrder", order.joinToString(",")).apply()
    }

    /**
     * Where the Library's own tabs (Favorites, Steam, Custom games) sit among the store tabs, as "tab=the tab it follows" pairs in
     * strip order ("" follows nothing, i.e. first). Null until arranged.
     */
    fun libraryTabPlaces(context: Context): List<Pair<String, String>>? =
        prefs(context).getString("libraryTabPlaces", null)?.split(',')?.mapNotNull { pair ->
            pair.split('=', limit = 2).takeIf { it.size == 2 && it[0].isNotEmpty() }?.let { it[0] to it[1] }
        }

    fun setLibraryTabPlaces(context: Context, places: List<Pair<String, String>>) {
        prefs(context).edit().putString("libraryTabPlaces", places.joinToString(",") { "${it.first}=${it.second}" }).apply()
    }

    fun libraryTabsHidden(context: Context): Set<String> = idList(prefs(context).getString("libraryTabsHidden", null)).toSet()

    fun setLibraryTabsHidden(context: Context, hidden: Set<String>) {
        prefs(context).edit().putString("libraryTabsHidden", hidden.joinToString(",")).apply()
    }

    fun storesTabHidden(context: Context): Set<String> = idList(prefs(context).getString("storesTabHidden", null)).toSet()

    fun setStoresTabHidden(context: Context, hidden: Set<String>) {
        prefs(context).edit().putString("storesTabHidden", hidden.joinToString(",")).apply()
    }

    fun moreTabRows(context: Context): Boolean = prefs(context).getBoolean("moreTabRows", false)

    fun setMoreTabRows(context: Context, rows: Boolean) {
        prefs(context).edit().putBoolean("moreTabRows", rows).apply()
    }

    fun navTabOrder(context: Context): List<String> = idList(prefs(context).getString("navTabOrder", null))

    fun setNavTabOrder(context: Context, order: List<String>) {
        prefs(context).edit().putString("navTabOrder", order.joinToString(",")).apply()
    }

    fun navTabShelved(context: Context): Set<String>? = prefs(context).getString("navTabShelved", null)?.let { idList(it).toSet() }

    fun setNavTabShelved(context: Context, keys: Set<String>) {
        prefs(context).edit().putString("navTabShelved", keys.joinToString(",")).apply()
    }

    fun navTabHidden(context: Context): Set<String>? = prefs(context).getString("navTabHidden", null)?.let { idList(it).toSet() }

    fun navTabLayoutVersion(context: Context): Int = prefs(context).getInt("navTabLayout", 0)

    class LegacyTabSwitches(val touched: Boolean, val stores: Boolean, val soundtracks: Boolean, val agent: Boolean)

    fun legacyTabSwitches(context: Context): LegacyTabSwitches {
        val p = prefs(context)
        val keys = listOf("navTabOrder", "navTabShelved", "navTabHidden", "gameStoresEnabled", "soundtracksEnabled", "agentTab")
        return LegacyTabSwitches(
            touched = keys.any { p.contains(it) },
            stores = p.getBoolean("gameStoresEnabled", true),
            soundtracks = p.getBoolean("soundtracksEnabled", true),
            agent = p.getBoolean("agentTab", false) && p.getBoolean("developerTools", true),
        )
    }

    fun finishTabSwitchMigration(context: Context, version: Int) {
        val p = prefs(context)
        val e = p.edit()
        if (!p.contains("developerTools") && p.getBoolean("agentTab", false)) e.putBoolean("developerTools", true)
        e.remove("gameStoresEnabled").remove("soundtracksEnabled").remove("agentTab").putInt("navTabLayout", version).apply()
    }

    fun drawerPageOrder(context: Context): List<String> = idList(prefs(context).getString("drawerPageOrder", null))

    fun setDrawerPageOrder(context: Context, order: List<String>) {
        prefs(context).edit().putString("drawerPageOrder", order.joinToString(",")).apply()
    }

    fun drawerPageHidden(context: Context): Set<String> = idList(prefs(context).getString("drawerPageHidden", null)).toSet()

    fun setDrawerPageHidden(context: Context, keys: Set<String>) {
        prefs(context).edit().putString("drawerPageHidden", keys.joinToString(",")).apply()
    }

    fun drawerSections(context: Context): Map<String, Boolean> =
        idList(prefs(context).getString("drawerSections", null)).mapNotNull { entry ->
            val at = entry.lastIndexOf('=').takeIf { it > 0 } ?: return@mapNotNull null
            entry.substring(0, at) to (entry.substring(at + 1) == "1")
        }.toMap()

    fun setDrawerSections(context: Context, sections: Map<String, Boolean>) {
        prefs(context).edit().putString("drawerSections", sections.entries.filter { ',' !in it.key }
            .joinToString(",") { "${it.key}=${if (it.value) 1 else 0}" }).apply()
    }

    fun setNavTabHidden(context: Context, keys: Set<String>) {
        prefs(context).edit().putString("navTabHidden", keys.joinToString(",")).apply()
    }

    fun appsTabHomeSeen(context: Context): Boolean? =
        prefs(context).takeIf { it.contains("appsTabHomeSeen") }?.getBoolean("appsTabHomeSeen", false)

    fun setAppsTabHomeSeen(context: Context, seen: Boolean) {
        prefs(context).edit().putBoolean("appsTabHomeSeen", seen).apply()
    }

    private fun idList(raw: String?): List<String> = raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    val RATING_SORTS = setOf("metacriticDesc", "steamRatingDesc")
    val STORES_SORTS = listOf("lastPlayed", "recentlyInstalled", "titleAsc", "titleDesc", "sizeDesc", "sizeAsc", "releaseDateDesc") + RATING_SORTS
    val STORES_VIEWS = listOf("cards", "capsules", "list")
    const val DEFAULT_STORES_VIEW = "capsules"

    fun storesInstallTarget(context: Context): String = prefs(context).getString("storesInstallTarget", "") ?: ""

    fun setStoresInstallTarget(context: Context, path: String) {
        prefs(context).edit().putString("storesInstallTarget", path).apply()
    }

    fun storesInstallLanguage(context: Context): String = prefs(context).getString("storesInstallLanguage", "") ?: ""

    fun setStoresInstallLanguage(context: Context, code: String) {
        prefs(context).edit().putString("storesInstallLanguage", code).apply()
    }

    const val DEFAULT_STORAGE_ASK = "ask"
    const val DEFAULT_STORAGE_INTERNAL = "internal"
    const val DEFAULT_STORAGE_EXTERNAL = "external"
    private val DEFAULT_STORAGE_VALUES = setOf(DEFAULT_STORAGE_ASK, DEFAULT_STORAGE_INTERNAL, DEFAULT_STORAGE_EXTERNAL)

    fun defaultStorage(context: Context): String =
        prefs(context).getString("defaultStorage", DEFAULT_STORAGE_ASK)
            ?.takeIf { it in DEFAULT_STORAGE_VALUES } ?: DEFAULT_STORAGE_ASK

    fun setDefaultStorage(context: Context, value: String) {
        prefs(context).edit().putString("defaultStorage", value.takeIf { it in DEFAULT_STORAGE_VALUES } ?: DEFAULT_STORAGE_ASK).apply()
    }

    fun defaultStorageFolder(context: Context): String = prefs(context).getString("defaultStorageFolder", "") ?: ""

    fun defaultStorageFolderLabel(context: Context): String = prefs(context).getString("defaultStorageFolderLabel", "") ?: ""

    fun setDefaultStorageFolder(context: Context, path: String, label: String) {
        prefs(context).edit()
            .putString("defaultStorageFolder", path)
            .putString("defaultStorageFolderLabel", label)
            .apply()
    }

    fun clearDefaultStorageFolder(context: Context) {
        prefs(context).edit().remove("defaultStorageFolder").remove("defaultStorageFolderLabel").apply()
    }

    fun gameStoresParallel(context: Context): Int = prefs(context).getInt("gameStoresParallel", 1).coerceIn(1, 3)

    fun setGameStoresParallel(context: Context, count: Int) {
        prefs(context).edit().putInt("gameStoresParallel", count.coerceIn(1, 3)).apply()
    }

    fun hudEnabled(context: Context): Boolean = prefs(context).getBoolean(hudKey(context), false)

    fun hudOnlyDuringGame(context: Context): Boolean =
        prefs(context).getBoolean("hudOnlyDuringGame", false)

    fun setHudOnlyDuringGame(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("hudOnlyDuringGame", on).apply()
    }

    fun setHudEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(hudKey(context), on).apply()
    }

    fun hudShowFps(context: Context): Boolean = prefs(context).getBoolean("hudFps", true)

    fun setHudShowFps(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("hudFps", on).apply()
    }

    fun hudShowBattery(context: Context): Boolean = prefs(context).getBoolean("hudBattery", true)

    fun setHudShowBattery(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("hudBattery", on).apply()
    }

    fun hudShowGraph(context: Context): Boolean = prefs(context).getBoolean("hudGraph", true)

    fun setHudShowGraph(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("hudGraph", on).apply()
    }

    fun hudOpacity(context: Context): Int =
        prefs(context).getInt("hudOpacity", HUD_OPACITY_DEFAULT).takeIf { it in HUD_OPACITY_RANGE } ?: HUD_OPACITY_DEFAULT

    fun setHudOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt("hudOpacity", percent.coerceIn(HUD_OPACITY_RANGE)).apply()
    }

    const val PC_KEYBOARD_SIZE_DEFAULT = 47
    const val WOW_CHAT_VOICE = "voice"
    const val WOW_CHAT_KEYBOARD = "keyboard"
    const val WOW_CHAT_GAME = "game"
    val PC_KEYBOARD_SIZE_RANGE = 25..70
    const val PC_KEYBOARD_OPACITY_DEFAULT = 100
    val PC_KEYBOARD_OPACITY_RANGE = 30..100

    fun pcKeyboardSize(context: Context): Int =
        prefs(context).getInt("pcKeyboardSize", PC_KEYBOARD_SIZE_DEFAULT).takeIf { it in PC_KEYBOARD_SIZE_RANGE } ?: PC_KEYBOARD_SIZE_DEFAULT

    fun desktopKeyboard(context: Context): String =
        DesktopKeyboard.normalize(prefs(context).getString("desktopKeyboard", DesktopKeyboard.ANDROID))

    fun setDesktopKeyboard(context: Context, value: String) {
        prefs(context).edit().putString("desktopKeyboard", DesktopKeyboard.normalize(value)).apply()
    }

    fun setPcKeyboardSize(context: Context, percent: Int) {
        prefs(context).edit().putInt("pcKeyboardSize", percent.coerceIn(PC_KEYBOARD_SIZE_RANGE)).apply()
    }

    fun wowChatInput(context: Context): String? =
        prefs(context).getString("wowChatInput", null)?.takeIf { it == WOW_CHAT_VOICE || it == WOW_CHAT_KEYBOARD || it == WOW_CHAT_GAME }

    fun setWowChatInput(context: Context, mode: String?) {
        prefs(context).edit().apply { if (mode == null) remove("wowChatInput") else putString("wowChatInput", mode) }.apply()
    }

    fun pcKeyboardOpacity(context: Context): Int =
        prefs(context).getInt("pcKeyboardOpacity", PC_KEYBOARD_OPACITY_DEFAULT).takeIf { it in PC_KEYBOARD_OPACITY_RANGE } ?: PC_KEYBOARD_OPACITY_DEFAULT

    fun setPcKeyboardOpacity(context: Context, percent: Int) {
        prefs(context).edit().putInt("pcKeyboardOpacity", percent.coerceIn(PC_KEYBOARD_OPACITY_RANGE)).apply()
    }

    fun pcKeyboardHiddenKeys(context: Context): Set<String> =
        idList(prefs(context).getString("pcKeyboardHiddenKeys", null)).toSet()

    fun setPcKeyboardHiddenKeys(context: Context, hidden: Set<String>) {
        prefs(context).edit().putString("pcKeyboardHiddenKeys", hidden.joinToString(",")).apply()
    }

    fun droidDeckHudConfig(context: Context): String? = prefs(context).getString("__KEEP_droidDeckHud__", null)

    fun setDroidDeckHudConfig(context: Context, config: String) {
        prefs(context).edit().putString("__KEEP_droidDeckHud__", config).apply()
    }

    fun droidDeckHudPosition(context: Context): Pair<Float, Float>? =
        prefs(context).getString("__KEEP_droidDeckHudPos__", null)?.split(',')?.mapNotNull { it.toFloatOrNull() }
            ?.takeIf { it.size == 2 }?.let { it[0] to it[1] }

    fun setDroidDeckHudPosition(context: Context, x: Float, y: Float) {
        prefs(context).edit().putString("__KEEP_droidDeckHudPos__", "$x,$y").apply()
    }

    val HUD_OPACITY_RANGE = 30..100
    const val HUD_OPACITY_DEFAULT = 70

    private fun hudKey(context: Context) = if (mangoappSession(context)) "hudDeck" else "hud"

    private fun mangoappSession(context: Context) =
        SessionState.mode == SessionService.MODE_STEAM && mangoapp(context)

    const val LOW_LATENCY_DEFAULT = false

    fun lowLatency(context: Context): Boolean = prefs(context).getBoolean("lowLatency", LOW_LATENCY_DEFAULT)

    fun setLowLatency(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("lowLatency", on).apply()
    }

    fun evdevMouse(context: Context): Boolean = prefs(context).getBoolean("evdevMouse", false)

    fun setEvdevMouse(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("evdevMouse", on).apply()
    }

    fun directCursor(context: Context): Boolean = prefs(context).getBoolean("directCursor", false)

    fun setDirectCursor(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("directCursor", on).apply()
    }

    fun backHold(context: Context): Boolean = prefs(context).getBoolean("backHold", true)

    fun setBackHold(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("backHold", on).apply()
    }

    fun dockedMenuController(context: Context): Boolean = prefs(context).getBoolean("dockedMenuController", false)

    fun setDockedMenuController(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("dockedMenuController", on).apply()
    }

    fun backActionsInverted(context: Context): Boolean = prefs(context).getBoolean("backActionsInverted", false)

    fun setBackActionsInverted(context: Context, inverted: Boolean) {
        prefs(context).edit().putBoolean("backActionsInverted", inverted).apply()
    }

    val BACK_DOUBLE_TAP_MS_OPTIONS = (100..800 step 100).toList()

    fun backDoubleTapMs(context: Context): Int =
        prefs(context).getInt("backDoubleTapMs", 500).takeIf { it in BACK_DOUBLE_TAP_MS_OPTIONS } ?: 500

    fun setBackDoubleTapMs(context: Context, ms: Int) {
        require(ms in BACK_DOUBLE_TAP_MS_OPTIONS)
        prefs(context).edit().putInt("backDoubleTapMs", ms).apply()
    }

    const val TOUCH_AUTO = "auto"
    const val TOUCH_PAD = "touchpad"
    const val TOUCH_DIRECT = "direct"
    const val TOUCH_GESTURES = "gestures"
    const val TOUCH_OFF = "off"

    fun touchMode(context: Context): String = prefs(context).getString("touch", TOUCH_AUTO) ?: TOUCH_AUTO

    fun setTouchMode(context: Context, mode: String) {
        prefs(context).edit().putString("touch", mode).apply()
    }

    const val PEN_MOUSE = "mouse"
    const val PEN_TOUCH = "touch"
    const val PEN_BUTTON_RIGHT = "right"
    const val PEN_BUTTON_MIDDLE = "middle"
    const val PEN_BUTTON_OFF = "off"

    data class Pen(val mode: String = PEN_MOUSE, val button: String = PEN_BUTTON_RIGHT, val palm: Boolean = true)

    private val PEN_SETTINGS = mapOf(
        "pen" to setOf(PEN_MOUSE, PEN_TOUCH),
        "penButton" to setOf(PEN_BUTTON_RIGHT, PEN_BUTTON_MIDDLE, PEN_BUTTON_OFF),
    )

    private fun penSetting(context: Context, key: String, default: String): String =
        prefs(context).getString(key, default)?.takeIf { it in PEN_SETTINGS.getValue(key) } ?: default

    fun setPenSetting(context: Context, key: String, value: String) {
        require(value in PEN_SETTINGS.getValue(key))
        prefs(context).edit().putString(key, value).apply()
    }

    fun penMode(context: Context): String = penSetting(context, "pen", PEN_MOUSE)
    fun penButton(context: Context): String = penSetting(context, "penButton", PEN_BUTTON_RIGHT)

    fun penPalm(context: Context): Boolean = prefs(context).getBoolean("penPalm", true)

    fun setPenPalm(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("penPalm", on).apply()
    }

    fun pen(context: Context): Pen = Pen(penMode(context), penButton(context), penPalm(context))

    fun penSeen(context: Context): Boolean = prefs(context).getBoolean("penSeen", false)

    fun setPenSeen(context: Context) {
        if (!penSeen(context)) prefs(context).edit().putBoolean("penSeen", true).apply()
    }

    const val SHAPE_AUTO = "auto"
    const val SHAPE_WIDE = "16:9"
    const val SHAPE_EXACT = "exact"

    private fun shapeMode(context: Context): String =
        prefs(context).getString("shape", null)
            ?: if (context.packageManager.hasSystemFeature("android.hardware.sensor.hinge_angle")) SHAPE_WIDE else SHAPE_AUTO

    fun oscMode(context: Context, steamSession: Boolean = true): String {
        val saved = prefs(context).getString("osc", OSC_AUTO) ?: OSC_AUTO
        return if (!steamSession && saved == OSC_STEAM_QAM) OSC_AUTO else saved
    }

    fun setOscMode(context: Context, mode: String) {
        prefs(context).edit().putString("osc", mode).apply()
    }


    fun oscRearButtons(context: Context): Boolean = prefs(context).getBoolean("oscRearButtons", false)
    fun setOscRearButtons(context: Context, shown: Boolean) { prefs(context).edit().putBoolean("oscRearButtons", shown).apply() }

    fun oscTrackpads(context: Context): Boolean = prefs(context).getBoolean("oscTrackpads", false)
    fun setOscTrackpads(context: Context, shown: Boolean) { prefs(context).edit().putBoolean("oscTrackpads", shown).apply() }

    fun linuxDriver(context: Context): String =
        prefs(context).getString("linuxDriver", null)
            ?: prefs(context).getString("linuxDriver.steam", null)
            ?: prefs(context).getString("linuxDriver.desktop", "") ?: ""

    fun setLinuxDriver(context: Context, id: String) {
        prefs(context).edit().putString("linuxDriver", id).apply()
    }

    const val GPU_DRIVERS_AUTO = "auto"
    const val GPU_DRIVERS_MANUAL = "manual"
    const val GPU_DRIVERS_MIX = "mix"

    const val TP_UBWC_AUTO = "auto"
    const val TP_UBWC_ON = "on"
    const val TP_UBWC_OFF = "off"

    fun tpUbwcMode(context: Context): String =
        prefs(context).getString("tpUbwcMode", TP_UBWC_AUTO)
            ?.takeIf { it in setOf(TP_UBWC_AUTO, TP_UBWC_ON, TP_UBWC_OFF) } ?: TP_UBWC_AUTO

    fun setTpUbwcMode(context: Context, mode: String) {
        require(mode in setOf(TP_UBWC_AUTO, TP_UBWC_ON, TP_UBWC_OFF))
        prefs(context).edit().putString("tpUbwcMode", mode).commit()
    }

    fun gpuDriverMode(context: Context): String =
        prefs(context).getString("gpuDriverMode", GPU_DRIVERS_AUTO) ?: GPU_DRIVERS_AUTO

    fun setGpuDriverMode(context: Context, mode: String) {
        prefs(context).edit().putString("gpuDriverMode", mode).apply()
    }

    fun componentMode(context: Context, comp: String): String =
        prefs(context).getString("componentMode.$comp", ComponentUpdates.AUTO)
            ?.takeIf { it == ComponentUpdates.AUTO || it == ComponentUpdates.MANUAL } ?: ComponentUpdates.AUTO

    fun componentModeChosen(context: Context, comp: String): Boolean = prefs(context).contains("componentMode.$comp")

    @Synchronized fun setComponentMode(context: Context, comp: String, mode: String) {
        require(mode == ComponentUpdates.AUTO || mode == ComponentUpdates.MANUAL)
        val edit = prefs(context).edit().putString("componentMode.$comp", mode)
        if (mode == ComponentUpdates.MANUAL) edit.remove("componentTakeOver.$comp")
        edit.commit()
    }

    @Synchronized fun startAutoTakeOver(context: Context, comp: String) {
        prefs(context).edit().putString("componentMode.$comp", ComponentUpdates.AUTO)
            .putString("componentTakeOver.$comp", UUID.randomUUID().toString()).commit()
    }

    fun takeOverRequest(context: Context, comp: String): String? = prefs(context).all["componentTakeOver.$comp"]?.toString()

    fun takeOverPending(context: Context, comp: String): Boolean = prefs(context).contains("componentTakeOver.$comp")

    @Synchronized fun endTakeOver(context: Context, comp: String, request: String) {
        if (takeOverRequest(context, comp) == request) prefs(context).edit().remove("componentTakeOver.$comp").commit()
    }

    @Synchronized fun abandonTakeOver(context: Context, comp: String, request: String): Boolean {
        if (takeOverRequest(context, comp) != request) return false
        setComponentMode(context, comp, ComponentUpdates.MANUAL)
        return true
    }

    fun autoTakenOver(context: Context, comp: String): Boolean =
        componentMode(context, comp) == ComponentUpdates.AUTO && !takeOverPending(context, comp)

    fun fexChoice(context: Context): FexCatalog.Choice = prefs(context).let { p ->
        FexCatalog.Choice(
            p.getString("fexMode", FexCatalog.AUTO)?.takeIf { it in FexCatalog.MODES } ?: FexCatalog.AUTO,
            p.getString("fexPair", null).orEmpty(),
            p.getString("fexMixLinux", null).orEmpty(),
            p.getString("fexMixWindows", null).orEmpty(),
        )
    }

    @Synchronized fun setFexChoice(context: Context, choice: FexCatalog.Choice) {
        require(choice.mode in FexCatalog.MODES)
        val edit = prefs(context).edit()
        val before = fexChoice(context)
        if (choice != before) {
            edit.putLong("fexChoiceAt", System.currentTimeMillis())
        }
        if (choice.mode != FexCatalog.AUTO) edit.remove("componentTakeOver.fex")
        else if (before.mode != FexCatalog.AUTO) edit.putString("componentTakeOver.fex", UUID.randomUUID().toString())
        edit.putString("fexMode", choice.mode).putString("fexPair", choice.pair)
            .putString("fexMixLinux", choice.linux).putString("fexMixWindows", choice.windows).commit()
    }

    fun fexChoiceAt(context: Context): Long = prefs(context).getLong("fexChoiceAt", 0L)

    fun settleGpuDriverMode(context: Context) {
        val p = prefs(context)
        if (p.contains("gpuDriverMode")) return
        val chosen = androidDriver(context).isNotEmpty() || linuxDriver(context).isNotEmpty()
        p.edit().putString("gpuDriverMode", if (chosen) GPU_DRIVERS_MANUAL else GPU_DRIVERS_AUTO).apply()
    }

    @JvmStatic
    fun ensurePowerVrAutoDrivers(context: Context) = reconcilePowerVrAutoDrivers(
        context, SystemVulkanDriver.isPowerVr(), SystemVulkanDriver.isXclipse(),
        com.droiddeck.launcher.gpu.VulkanInfo::cachedOrNull,
    )

    fun ensurePowerVrAutoDriversAfterGpuQuery(context: Context) = reconcilePowerVrAutoDrivers(
        context, SystemVulkanDriver.isPowerVr(), SystemVulkanDriver.isXclipse(),
        com.droiddeck.launcher.gpu.VulkanInfo::query,
    )

    internal fun reconcilePowerVrAutoDrivers(
        context: Context, powerVr: Boolean, xclipse: Boolean, vulkan: () -> Map<String, String>?,
    ) {
        val device = if (xclipse) vulkan() ?: return else null
        val unsupported = unsupportedXclipse(xclipse) {
            com.droiddeck.launcher.gpu.GpuInfo.systemDriverName(SystemVulkanDriver.gpuName(), device)
        }
        val activeKey = com.droiddeck.launcher.gpu.DriverBundle.active(context)
            ?.id
            ?.let(com.droiddeck.launcher.gpu.DriverPairs::nonAdreno)
        val upstreamBundle = activeKey == com.droiddeck.launcher.gpu.DriverPairs.NAD_RADV_XCLIPSE_UPSTREAM ||
            (activeKey != null && activeKey.startsWith("${com.droiddeck.launcher.gpu.DriverPairs.NAD_RADV_XCLIPSE_UPSTREAM}-"))
        if (com.droiddeck.launcher.core.DeviceSupport.openDriverActive(context) && (!unsupported || upstreamBundle)) return
        ensurePowerVrAutoDrivers(context, powerVr, unsupported)
    }

    internal fun unsupportedXclipse(xclipse: Boolean, gpuName: () -> String): Boolean =
        xclipse && com.droiddeck.launcher.gpu.DriverPairs.xclipseNeedsUpstream(gpuName())

    internal fun ensurePowerVrAutoDrivers(context: Context, powerVr: Boolean, autoOwnedOnly: Boolean = false) {
        if (!powerVr || gpuDriverMode(context) != GPU_DRIVERS_AUTO) return
        val owned = gpuAutoInstalled(context)
        val edit = prefs(context).edit()
        if (!autoOwnedOnly || linuxDriver(context) in owned) edit.putString("linuxDriver", "")
        if (!autoOwnedOnly || androidDriver(context) in owned) edit.putString("androidDriver", TurnipDriver.AUTO)
        edit.apply()
    }

    fun gpuAutoInstalled(context: Context): Set<String> =
        prefs(context).getStringSet("gpuAutoInstalled", emptySet()).orEmpty()

    fun setGpuAutoInstalled(context: Context, ids: Set<String>) {
        prefs(context).edit().putStringSet("gpuAutoInstalled", ids.toSet()).apply()
    }

    fun displayDriverFromAuto(context: Context): Boolean {
        val id = androidDriver(context)
        return id.isEmpty() || (gpuDriverMode(context) == GPU_DRIVERS_AUTO && id in gpuAutoInstalled(context))
    }


    private val picturePositions = setOf("center", "top", "bottom", "left", "right")

    private fun picturePositionKey(portrait: Boolean) =
        if (portrait) "picturePosition.portrait" else "picturePosition.landscape"

    fun picturePosition(context: Context, portrait: Boolean): String {
        val preferences = prefs(context)
        return preferences.getString(picturePositionKey(portrait), null)?.takeIf { it in picturePositions }
            ?: preferences.getString("picturePosition", null)?.takeIf { it in picturePositions }
            ?: if (portrait) "top" else "center"
    }

    fun setPicturePosition(context: Context, portrait: Boolean, position: String) {
        require(position in picturePositions)
        prefs(context).edit().putString(picturePositionKey(portrait), position).apply()
    }

    fun integerScaling(context: Context): Boolean =
        prefs(context).getBoolean("integerScaling", false)

    fun setIntegerScaling(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("integerScaling", enabled).apply()
    }

    fun returnAfterGame(context: Context): Boolean = prefs(context).getBoolean("returnAfterGame", true)

    /** Sleep to storage is withdrawn until it is reliable: the setting is hidden and a stored choice has no effect. */
    const val DISK_SPILL_AVAILABLE = false

    /** A sleeping session writes its memory to storage instead of zram. */
    fun diskSpill(context: Context): Boolean = DISK_SPILL_AVAILABLE && prefs(context).getBoolean("diskSpill", false)

    fun setDiskSpill(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("diskSpill", on).apply()
    }

    /**
     * Steam sessions can be saved to storage and resumed later (SessionSnapshots). It routes the session's
     * Vulkan through the snapshot shim and its Wayland through a relay, so it takes effect at the next start.
     */
    fun sessionSnapshots(context: Context): Boolean = prefs(context).getBoolean("sessionSnapshots", false)

    fun setSessionSnapshots(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("sessionSnapshots", on).apply()
    }

    fun valveProtonOnDemand(context: Context): Boolean = prefs(context).getBoolean("valveProtonOnDemand", true)

    fun setValveProtonOnDemand(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("valveProtonOnDemand", on).apply()
    }

    /** DroidDeck-Proton is the Proton placed before the client starts; Valve's ARM64 Proton waits for a title that needs it. */
    fun ownProtonFirst(context: Context): Boolean = valveProtonOnDemand(context) && !ProtonExtras.declined(context)

    fun setReturnAfterGame(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("returnAfterGame", on).apply()
    }

    private fun shaderPrecacheApplied(context: Context) =
        java.io.File(com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context), "root/.dd-shader-precache-applied")

    fun pendingShaderPrecache(context: Context): Boolean? {
        val prefs = prefs(context)
        if (!prefs.contains("shaderPrecache")) {
            if (steamConfig(context).exists()) return null
            prefs.edit().putBoolean("shaderPrecache", true).apply()
        }
        val on = prefs.getBoolean("shaderPrecache", true)
        val applied = shaderPrecacheApplied(context)
        val written = runCatching { applied.readText().trim() }.getOrNull() ?: return on
        applied.delete()
        if (written != if (on) "1" else "0") return on
        prefs.edit().remove("shaderPrecache").apply()
        return null
    }

    fun setShaderPrecache(context: Context, on: Boolean) {
        shaderPrecacheApplied(context).delete()
        prefs(context).edit().putBoolean("shaderPrecache", on).apply()
    }

    private fun steamConfig(context: Context) =
        java.io.File(steamRoot(context, steamClientArch(context)), "config/config.vdf")

    fun shaderPrecache(context: Context): Boolean = pendingShaderPrecache(context)
        ?: runCatching { com.droiddeck.launcher.storage.SteamStorage.shaderPrecache(
            steamConfig(context).readText()) }.getOrDefault(true)

    fun stretch16x9(context: Context): Boolean = prefs(context).getBoolean("stretch16x9", false)

    fun setStretch16x9(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("stretch16x9", on).apply()
    }

    fun avoidNotch(context: Context): Boolean = prefs(context).getBoolean("avoidNotch", false)

    fun setAvoidNotch(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("avoidNotch", on).apply()
    }


    fun directAudio(context: Context): Boolean = prefs(context).getBoolean("directAudio", true)

    fun setDirectAudio(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("directAudio", on).apply()
    }

    fun micEnabled(context: Context): Boolean = prefs(context).getBoolean("mic", false)

    fun micAsked(context: Context): Boolean = prefs(context).getBoolean("micAsked", false)

    fun bluetoothAsked(context: Context): Boolean = prefs(context).getBoolean("bluetoothAsked", false)

    fun setBluetoothAsked(context: Context) {
        prefs(context).edit().putBoolean("bluetoothAsked", true).apply()
    }

    fun setMicAsked(context: Context) {
        prefs(context).edit().putBoolean("micAsked", true).apply()
    }

    fun setMicEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("mic", on).apply()
    }

    fun wifiDiscoveryEnabled(context: Context): Boolean = prefs(context).getBoolean("wifiDiscovery", false)

    fun setWifiDiscoveryEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("wifiDiscovery", on).apply()
    }

    fun wifiDiscoveryAsked(context: Context): Boolean = prefs(context).getBoolean("wifiDiscoveryAsked", false)

    fun setWifiDiscoveryAsked(context: Context) {
        prefs(context).edit().putBoolean("wifiDiscoveryAsked", true).apply()
    }

    fun clientCpusOverride(context: Context): Boolean = prefs(context).getBoolean("clientCpusOverride", false)

    fun setClientCpusOverride(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("clientCpusOverride", on).apply()
    }

    fun clientCpus(context: Context): String = prefs(context).getString("clientCpus", "").orEmpty()

    fun setClientCpus(context: Context, list: String) {
        prefs(context).edit().putString("clientCpus", list).apply()
    }

    fun gameCpus(context: Context): String = prefs(context).getString("gameCpus", "").orEmpty()

    fun setGameCpus(context: Context, list: String) {
        prefs(context).edit().putString("gameCpus", list).apply()
        GameEnvironmentStore.publishGameCores(context)
    }

    fun noXalia(context: Context): Boolean = prefs(context).getBoolean("noXalia", true)

    fun setNoXalia(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("noXalia", on).apply()
    }

    fun fastSync(context: Context): Boolean = prefs(context).getBoolean("fastSync", true)

    fun setFastSync(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("fastSync", on).apply()
    }

    fun fsyncFirst(context: Context): Boolean = prefs(context).getBoolean("fsyncFirst", false)

    fun setFsyncFirst(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("fsyncFirst", on).apply()
    }

    const val SYNC_ESYNC = "esync"
    const val SYNC_NTSYNC = "ntsync"
    const val SYNC_FSYNC = "fsync"
    const val SYNC_WINESERVER = "wineserver"

    fun syncBackend(context: Context): String = syncBackendOf(fastSync(context), fsyncFirst(context), syncFallback(context))

    fun syncBackendOf(fastSync: Boolean, fsyncFirst: Boolean, syncFallback: Boolean): String = when {
        fastSync -> SYNC_NTSYNC
        fsyncFirst -> SYNC_FSYNC
        syncFallback -> SYNC_ESYNC
        else -> SYNC_WINESERVER
    }

    fun setSyncBackend(context: Context, backend: String) {
        require(backend == SYNC_ESYNC || backend == SYNC_NTSYNC || backend == SYNC_FSYNC || backend == SYNC_WINESERVER) { "unknown sync $backend" }
        prefs(context).edit()
            .putBoolean("fastSync", backend == SYNC_NTSYNC)
            .putBoolean("fsyncFirst", backend == SYNC_FSYNC)
            .putBoolean("syncFallback", backend != SYNC_WINESERVER)
            .apply()
    }

    fun applyNtsyncDefault(context: Context) {
        val prefs = prefs(context)
        if (prefs.getBoolean("ntsyncDefaultV1", false)) return
        prefs.edit()
            .putBoolean("fastSync", true)
            .putBoolean("fsyncFirst", false)
            .putBoolean("syncFallback", true)
            .putBoolean("ntsyncDefaultV1", true)
            .apply()
    }

    fun syncFallback(context: Context): Boolean = prefs(context).getBoolean("syncFallback", true)

    fun setSyncFallback(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("syncFallback", on).apply()
    }

    fun paceCores(context: Context): Boolean = prefs(context).getBoolean("paceCores", true)

    fun setPaceCores(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("paceCores", on).apply()
    }

    fun gamescopeRealtime(context: Context): Boolean = prefs(context).getBoolean("gamescopeRealtime", false)

    fun setGamescopeRealtime(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("gamescopeRealtime", on).apply()
    }


    fun gpuClockPin(context: Context): Boolean = prefs(context).getBoolean("gpuClockPin", false)

    fun setGpuClockPin(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("gpuClockPin", on).apply()
    }

    fun shaderPrepManual(context: Context): Boolean = prefs(context).getBoolean("shaderPrepManual", true)

    fun setShaderPrepManual(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("shaderPrepManual", on).apply()
    }

    fun gameThreadHints(context: Context): Boolean = prefs(context).getBoolean("gameThreadHints", true)

    /** Whether the phone's shared storage (/sdcard) is mounted into the Linux container. */
    @JvmStatic
    fun mountSharedStorage(context: Context): Boolean = prefs(context).getBoolean("mountSharedStorage", true)

    fun protonOnCard(context: Context): Boolean = prefs(context).getBoolean("protonOnCard", false)

    fun setProtonOnCard(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("protonOnCard", on).apply()
    }

    fun setMountSharedStorage(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("mountSharedStorage", on).apply()
    }

    /** The session's long-lived programs run in worker processes Android does not count (GuestWorkers). */
    fun childProcessHandoff(context: Context): Boolean = prefs(context).getBoolean("childProcessHandoff", true)

    /** Whether the Plasma desktop, and so its apps and shells, runs as an ordinary user instead of root (native userland only). */
    fun desktopAsUser(context: Context): Boolean = prefs(context).getBoolean("desktopAsUser", false)

    fun setDesktopAsUser(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("desktopAsUser", on).apply()
    }

    fun cursorComposite(context: Context): Boolean = prefs(context).getBoolean("cursorComposite", true)

    fun setCursorComposite(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("cursorComposite", on).apply()
    }

    @JvmStatic
    fun allowStockProot(context: Context): Boolean =
        context.getExternalFilesDir(null)?.let { File(it, "droiddeck-stock-proot").isFile } == true

    const val DEFAULT_GUEST_HOSTNAME = "DroidDeck"

    @JvmStatic
    fun guestHostname(context: Context): String =
        validGuestHostname(prefs(context).getString("guestHostname", null)) ?: DEFAULT_GUEST_HOSTNAME

    fun setGuestHostname(context: Context, name: String) {
        val valid = validGuestHostname(name)
        prefs(context).edit().apply { if (valid == null) remove("guestHostname") else putString("guestHostname", valid) }.apply()
    }

    fun validGuestHostname(name: String?): String? {
        val trimmed = name?.trim() ?: return null
        return trimmed.takeIf { Regex("[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?").matches(it) }
    }

    fun tuSysmem(context: Context): Boolean = prefs(context).getBoolean("tuSysmem", true)

    fun setTuSysmem(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("tuSysmem", on).apply()
    }

    fun glThread(context: Context): Boolean = prefs(context).getBoolean("glThread", true)
    fun setGlThread(context: Context, on: Boolean) { prefs(context).edit().putBoolean("glThread", on).apply() }

    fun noGlError(context: Context): Boolean = prefs(context).getBoolean("noGlError", true)
    fun setNoGlError(context: Context, on: Boolean) { prefs(context).edit().putBoolean("noGlError", on).apply() }

    fun steamController(context: Context): String =
        prefs(context).getString("steamController", CONTROLLER_DECK) ?: CONTROLLER_DECK
    fun setSteamController(context: Context, id: String) { prefs(context).edit().putString("steamController", id).apply() }

    fun switchProInputDevice(context: Context): String = prefs(context).getString("switchProInputDevice", "").orEmpty()
    fun setSwitchProInputDevice(context: Context, device: String) {
        prefs(context).edit().putString("switchProInputDevice", device).apply()
    }

    fun builtinPad(context: Context): Boolean = steamController(context) != CONTROLLER_NONE
    fun padType(id: String): Int = when (id) {
        CONTROLLER_STEAM -> com.droiddeck.launcher.input.FakeInputWriter.PAD_TYPE_STEAM
        CONTROLLER_SWITCH_PRO -> com.droiddeck.launcher.input.FakeInputWriter.PAD_TYPE_SWITCH_PRO
        CONTROLLER_XBOX360 -> com.droiddeck.launcher.input.FakeInputWriter.PAD_TYPE_XBOX
        CONTROLLER_DS4 -> com.droiddeck.launcher.input.FakeInputWriter.PAD_TYPE_DS4
        CONTROLLER_DUALSENSE -> com.droiddeck.launcher.input.FakeInputWriter.PAD_TYPE_DUALSENSE
        else -> com.droiddeck.launcher.input.FakeInputWriter.PAD_TYPE_DECK
    }

    fun mangoapp(context: Context): Boolean = prefs(context).getBoolean("mangoapp", true)
    fun vsyncThread(context: Context): Boolean = prefs(context).getBoolean("vsyncThread", true)
    fun renderOnCommit(context: Context): Boolean = prefs(context).getBoolean("renderOnCommit", true)
    fun setMangoapp(context: Context, on: Boolean) { prefs(context).edit().putBoolean("mangoapp", on).apply() }

    fun zinkLazy(context: Context): Boolean = prefs(context).getBoolean("zinkLazy", true)

    @JvmStatic
    fun vkBridge(context: Context): Boolean = prefs(context).getBoolean("vkBridge", com.droiddeck.launcher.core.DeviceSupport.mali())

    fun vkBridgeExplicit(context: Context): Boolean = prefs(context).contains("vkBridge")

    fun venus(context: Context): Boolean = prefs(context).getBoolean("venus", false)

    fun venusExplicit(context: Context): Boolean = prefs(context).contains("venus")

    fun hostVulkanApi(context: Context): String = prefs(context).getString("hostVulkanApi", "").orEmpty()

    fun setHostVulkanApi(context: Context, api: String) {
        if (api != hostVulkanApi(context)) prefs(context).edit().putString("hostVulkanApi", api).apply()
    }

    /** Auto can avoid a Mali bridge that ran for a minute without presenting its first frame. */
    fun bridgeNoFrame(context: Context): Boolean = prefs(context).getBoolean("bridgeNoFrame", false)

    fun setBridgeNoFrame(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("bridgeNoFrame", on).apply()
    }

    fun bridgeFellBack(context: Context): Boolean = prefs(context).getBoolean("bridgeFellBack", false)

    fun bridgeFellBackForMemory(context: Context): Boolean = prefs(context).getString("bridgeFallbackReason", "") == "memory"

    fun setBridgeFellBack(context: Context, on: Boolean, reason: String = "") {
        prefs(context).edit().putBoolean("bridgeFellBack", on).putString("bridgeFallbackReason", if (on) reason else "").apply()
    }

    fun steamGpuCompositing(context: Context): Boolean {
        if (!steamGpuCompositingAllowed()) {
            if (prefs(context).getBoolean("steamGpuCompositing", false))
                prefs(context).edit().putBoolean("steamGpuCompositing", false).apply()
            return false
        }
        return prefs(context).getBoolean("steamGpuCompositing", true)
    }

    fun steamGpuDrawingShown(context: Context, systemDriverPath: Boolean = systemDriverSteamPath(context)): Boolean =
        steamGpuCompositing(context) && (!systemDriverPath || prefs(context).contains("steamGpuCompositing"))

    fun steamGpuCompositingChosen(context: Context, mode: String): Boolean =
        mode == SessionService.MODE_STEAM && steamGpuDrawingShown(context, true)

    fun systemDriverSteamPath(context: Context): Boolean =
        systemDriverSteamPath(com.droiddeck.launcher.core.DeviceSupport.vkBridge(context), VenusComponent.wanted(context), linuxDriver(context))

    /** The same decision from values a session already captured, so its environment and ICD choice cannot disagree. */
    fun systemDriverSteamPath(bridge: Boolean, venus: Boolean, linuxDriverId: String): Boolean =
        !bridge && !venus && com.droiddeck.launcher.gpu.SystemVulkanDriver.usesDefault(linuxDriverId)

    fun steamGpuCompositingAllowed(): Boolean =
        !com.droiddeck.launcher.core.DeviceSupport.adreno() && (!com.droiddeck.launcher.core.DeviceSupport.mali() ||
            com.droiddeck.launcher.gpu.GpuInfo.maliNumber(com.droiddeck.launcher.gpu.GpuInfo.detect().name) in MALI_GPU_COMPOSITING)

    /** Mali GPUs checked with PanVK GPU web compositing; keep the G615 excluded. */
    private val MALI_GPU_COMPOSITING = setOf(715)

    fun setSteamGpuCompositing(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("steamGpuCompositing", on && steamGpuCompositingAllowed()).apply()
    }

    const val STEAM_UI_AUTO = "auto"
    const val STEAM_UI_ON = "on"
    const val STEAM_UI_OFF = "off"

    private fun steamUiChoice(context: Context, key: String): String =
        prefs(context).getString(key, STEAM_UI_AUTO)?.takeIf { it == STEAM_UI_ON || it == STEAM_UI_OFF } ?: STEAM_UI_AUTO

    private fun setSteamUiChoice(context: Context, key: String, value: String) {
        require(value == STEAM_UI_AUTO || value == STEAM_UI_ON || value == STEAM_UI_OFF)
        prefs(context).edit().putString(key, value).apply()
    }

    /** Steam's blur and long decorative animations; automatic turns them off where its UI draws in software. */
    fun steamUiLite(context: Context): String = steamUiChoice(context, "steamUiLite")

    fun setSteamUiLite(context: Context, value: String) = setSteamUiChoice(context, "steamUiLite", value)

    /** Steam downloads pausing while the controls are in use; automatic does so where its UI draws in software. */
    fun steamDownloadPause(context: Context): String = steamUiChoice(context, "steamDownloadPause")

    fun setSteamDownloadPause(context: Context, value: String) = setSteamUiChoice(context, "steamDownloadPause", value)

    /** The session's environment for [steamUiLite] and [steamDownloadPause]: nothing when automatic. */
    fun steamUiEnvironment(context: Context): List<String> = listOfNotNull(
        steamUiLite(context).takeIf { it != STEAM_UI_AUTO }?.let { "DD_STEAM_UI_LITE=" + if (it == STEAM_UI_ON) "1" else "0" },
        steamDownloadPause(context).takeIf { it != STEAM_UI_AUTO }?.let { "DD_STEAM_DOWNLOAD_PAUSE=" + if (it == STEAM_UI_ON) "1" else "0" },
    )

    fun takeMemoryKillNotice(context: Context): Boolean {
        val on = prefs(context).getBoolean("memoryKillNotice", false)
        if (on) prefs(context).edit().putBoolean("memoryKillNotice", false).apply()
        return on
    }

    fun setMemoryKillNotice(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("memoryKillNotice", on).apply()
    }

    fun maliFallbackByAuto(context: Context): String = prefs(context).getString("maliFallbackByAuto", "").orEmpty()

    fun maliFallbackKnown(context: Context): Boolean = prefs(context).contains("maliFallbackByAuto")

    fun setMaliFallbackByAuto(context: Context, route: String) {
        prefs(context).edit().putString("maliFallbackByAuto", route).apply()
    }

    fun setVenus(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("venus", on).apply()
    }

    /** Venus off with no choice stored, so that Auto turning it off does not read as the user's own choice. */
    fun clearVenus(context: Context) {
        prefs(context).edit().remove("venus").apply()
    }

    fun setVkBridge(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("vkBridge", on).putBoolean("bridgeFellBack", false)
            .apply()
        setMaliFallbackByAuto(context, "")
        if (on) setBridgeNoFrame(context, false)
    }

    @JvmStatic
    fun bridgeProtonDxvk(context: Context): Boolean = prefs(context).getBoolean("bridgeProtonDxvk", false)

    fun setBridgeProtonDxvk(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("bridgeProtonDxvk", on).apply()
    }

    @JvmStatic
    fun vkBridgeSafe(context: Context): Boolean = prefs(context).getBoolean("vkBridgeSafe", true)

    fun setVkBridgeSafe(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("vkBridgeSafe", on).apply()
    }

    @JvmStatic
    fun vkBridgeMode(context: Context): String = if (vkBridgeSafe(context)) "safe" else "performance"

    fun setZinkLazy(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("zinkLazy", on).apply()
    }

    @JvmStatic
    fun androidDriver(context: Context): String = prefs(context).getString("androidDriver", "") ?: ""

    @JvmStatic
    fun setAndroidDriver(context: Context, id: String) {
        prefs(context).edit().putString("androidDriver", id).apply()
    }


    fun romsDir(context: Context): String =
        prefs(context).getString("romsDir", "") ?: ""

    fun setRomsDir(context: Context, path: String) {
        prefs(context).edit().putString("romsDir", path).apply()
    }

    fun logsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("logs", true)

    fun setLogsEnabled(context: Context, on: Boolean): Boolean = synchronized(GameEnvironmentStore) {
        setLogPreference(
            context,
            key = "logs",
            oldValue = logsEnabled(context),
            newValue = on,
            newEffective = gameDebugLogsEffective(context, on, gameDebugLogsEnabled(context)),
        ).also { if (it) BuildWatermarkSetting.notifyChanged(context) }
    }

    fun gameDebugLogsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("gameDebugLogsEnabled", false)

    fun setGameDebugLogsEnabled(context: Context, on: Boolean): Boolean = synchronized(GameEnvironmentStore) {
        setLogPreference(
            context,
            key = "gameDebugLogsEnabled",
            oldValue = gameDebugLogsEnabled(context),
            newValue = on,
            newEffective = gameDebugLogsEffective(context, logsEnabled(context), on),
        ).also { if (it) BuildWatermarkSetting.notifyChanged(context) }
    }

    /** The setting lasts for the session that started with it on; the next session's start republishes the environment. */
    internal fun expireGameDebugLogs(context: Context) {
        prefs(context).edit().putBoolean("gameDebugLogsEnabled", false).apply()
        runCatching { BuildWatermarkSetting.notifyChanged(context) }
    }

    private fun setLogPreference(
        context: Context,
        key: String,
        oldValue: Boolean,
        newValue: Boolean,
        newEffective: Boolean,
    ): Boolean {
        if (oldValue == newValue) return true
        val saved = prefs(context)
        val oldEffective = gameDebugLogsEffective(context)
        fun publish(value: Boolean) = GameEnvironmentStore.publish(context, gameDebugLogsOverride = value)
        if (oldEffective == newEffective) {
            if (saved.edit().putBoolean(key, newValue).commit()) return true
            saved.edit().putBoolean(key, oldValue).commit()
            return false
        }
        if (oldEffective && !newEffective) {
            try {
                publish(false)
            } catch (e: Exception) {
                android.util.Log.e("GameEnvironment", "Could not disable game diagnostics", e)
                return false
            }
            if (saved.edit().putBoolean(key, newValue).commit()) return true
            saved.edit().putBoolean(key, oldValue).commit()
            runCatching { publish(oldEffective) }
                .onFailure { android.util.Log.e("GameEnvironment", "Could not restore game diagnostics", it) }
            return false
        }
        if (!saved.edit().putBoolean(key, newValue).commit()) {
            saved.edit().putBoolean(key, oldValue).commit()
            return false
        }
        return try {
            publish(newEffective)
            true
        } catch (e: Exception) {
            saved.edit().putBoolean(key, oldValue).commit()
            runCatching { publish(oldEffective) }
                .onFailure { android.util.Log.e("GameEnvironment", "Could not restore game diagnostics", it) }
            android.util.Log.e("GameEnvironment", "Could not update game diagnostics", e)
            false
        }
    }

    fun detailedGraphicsLogs(context: Context): Boolean =
        prefs(context).getBoolean("detailedGraphicsLogs", false)

    fun setDetailedGraphicsLogs(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("detailedGraphicsLogs", on).apply()
    }

    internal fun gameDebugLogsEffective(
        context: Context,
        logs: Boolean = logsEnabled(context),
        gameLogs: Boolean = gameDebugLogsEnabled(context),
    ): Boolean = EnhancedDiagnostics.isCurrentSessionActive(context) ||
        (logs && gameLogs && SessionPaths.currentSessionLogsRetained(context))

    fun battleNetNoSteamSet(context: Context): Boolean = prefs(context).getBoolean("battleNetNoSteamSet", false)
    fun setBattleNetNoSteamSet(context: Context) { prefs(context).edit().putBoolean("battleNetNoSteamSet", true).apply() }

    fun battleNetFolder(context: Context, code: String): String? = prefs(context).getString("battleNetFolder:$code", null)
    fun setBattleNetFolder(context: Context, code: String, path: String) { prefs(context).edit().putString("battleNetFolder:$code", path).apply() }

    fun clearCachedApps(context: Context): Boolean = prefs(context).getBoolean("clearCachedApps", false)
    fun setClearCachedApps(context: Context, on: Boolean) { prefs(context).edit().putBoolean("clearCachedApps", on).apply() }

    fun backgroundAppLimit(context: Context): Int = com.droiddeck.launcher.core.BackgroundAppLimit.choice(
        prefs(context).getInt("backgroundAppLimit", com.droiddeck.launcher.core.BackgroundAppLimit.OFF),
    )
    fun setBackgroundAppLimit(context: Context, limit: Int) {
        require(limit in com.droiddeck.launcher.core.BackgroundAppLimit.CHOICES)
        prefs(context).edit().putInt("backgroundAppLimit", limit).apply()
    }

    fun graphicsMemoryLimitMb(context: Context): Int =
        prefs(context).getInt("graphicsMemoryLimitMb", VramCap.OFF).takeIf { it in VramCap.CHOICES_MB } ?: VramCap.OFF
    fun setGraphicsMemoryLimitMb(context: Context, mb: Int) {
        require(mb in VramCap.CHOICES_MB)
        prefs(context).edit().putInt("graphicsMemoryLimitMb", mb).apply()
    }

    fun storageDiagnosticsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("storageDiagnostics", false)

    fun setStorageDiagnosticsEnabled(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("storageDiagnostics", on).apply()
    }

    fun vacDiagnostics(context: Context): Boolean =
        prefs(context).getBoolean("vac_diagnostics", false)

    fun setVacDiagnostics(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("vac_diagnostics", on).apply()
    }

    fun buildWatermarkEnabled(context: Context): Boolean =
        BuildWatermarkSetting.enabled(context)

    fun setBuildWatermarkEnabled(context: Context, on: Boolean) {
        BuildWatermarkSetting.setEnabled(context, on)
    }

    private fun resolutionCap(context: Context, mode: String): Int = prefs(context).getInt("resolutionCap.$mode", 720)

    fun resolutionChosen(context: Context, mode: String, portrait: Boolean = false): Boolean =
        prefs(context).contains("displayResolution.$mode") ||
            prefs(context).contains("resolutionCap.$mode") || customResolution(context, mode) != null ||
            (portrait && prefs(context).contains("displayResolution.portrait.$mode"))

    fun resolutionChoice(
        context: Context, mode: String, panel: Pair<Int, Int>, portrait: Boolean = false, nativeSteamDefault: Boolean = true,
    ): String = SessionDisplay.effectiveChoice(
        resolutionStored(context, mode, panel, false, nativeSteamDefault),
        resolutionStored(context, mode, panel, true, nativeSteamDefault), portrait,
    )

    fun followScales(
        context: Context, mode: String, panel: Pair<Int, Int>, nativeSteamDefault: Boolean = true,
    ): Pair<Float?, Float?> =
        SessionDisplay.followScale(resolutionChoice(context, mode, panel, false, nativeSteamDefault)) to
            SessionDisplay.followScale(resolutionChoice(context, mode, panel, true, nativeSteamDefault))

    fun resolutionStored(
        context: Context, mode: String, panel: Pair<Int, Int>, portrait: Boolean, nativeSteamDefault: Boolean = true,
    ): String {
        val steam = mode == SessionService.MODE_STEAM
        val panelDefault = steam && nativeSteamDefault
        if (!portrait) return landscapeResolutionStored(context, mode, panel, panelDefault)
        val fallback = when {
            panelDefault -> SessionDisplay.MATCH_SCREEN
            steam -> SessionDisplay.LEGACY_STEAM_PORTRAIT_RESOLUTION
            else -> SessionDisplay.LINK_LANDSCAPE
        }
        val value = prefs(context).getString("displayResolution.portrait.$mode", null) ?: return fallback
        if (value == SessionDisplay.LINK_LANDSCAPE || value == SessionDisplay.MATCH_SCREEN || SessionDisplay.isFollow(value) ||
            SessionDisplay.presetHeight(value) != null) return value
        return parseOrientedResolution(value)?.let { "${it.first}x${it.second}" } ?: fallback
    }

    fun parseOrientedResolution(text: String): Pair<Int, Int>? =
        parseResolution(text) ?: text.trim().split('x', 'X', '×', '*').takeIf { it.size == 2 }
            ?.let { parseResolution("${it[1]}x${it[0]}") }?.let { it.second to it.first }

    private fun landscapeResolutionStored(
        context: Context, mode: String, panel: Pair<Int, Int>, panelDefault: Boolean,
    ): String {
        val saved = prefs(context)
        saved.getString("displayResolution.$mode", null)?.let { value ->
            if (value == SessionDisplay.MATCH_SCREEN || value == SessionDisplay.LINK_PORTRAIT || SessionDisplay.isFollow(value) ||
                SessionDisplay.presetHeight(value) != null) return value
            parseResolution(value)?.let { return "${it.first}x${it.second}" }
        }
        if (!resolutionChosen(context, mode) && !saved.contains("shape"))
            return if (panelDefault) SessionDisplay.MATCH_SCREEN else SessionDisplay.DEFAULT_RESOLUTION
        val custom = customResolution(context, mode)
        val legacy = SessionDisplay.resolve(panel, resolutionCap(context, mode), shapeMode(context), custom)
        return if (legacy == SessionDisplay.screenSize(panel)) SessionDisplay.MATCH_SCREEN
        else if (custom == null && legacy == SessionDisplay.resolve(panel, legacy.second, SHAPE_AUTO)) "${legacy.second}p"
        else "${legacy.first}x${legacy.second}"
    }

    fun setResolutionChoice(context: Context, mode: String, choice: String, portrait: Boolean = false) {
        val link = if (portrait) SessionDisplay.LINK_LANDSCAPE else SessionDisplay.LINK_PORTRAIT
        val value = if (choice == link || choice == SessionDisplay.MATCH_SCREEN || SessionDisplay.isFollow(choice) ||
                SessionDisplay.presetHeight(choice) != null) choice else {
            val size = requireNotNull(if (portrait) parseOrientedResolution(choice) else parseResolution(choice)) { "Invalid resolution" }
            "${size.first}x${size.second}"
        }
        val panel = SessionDisplay.panelSize(context)
        val landscapeStored = resolutionStored(context, mode, panel, false)
        val portraitStored = resolutionStored(context, mode, panel, true)
        val edit = prefs(context).edit()
        if (value == link && SessionDisplay.isLink(if (portrait) landscapeStored else portraitStored)) {
            val concrete = SessionDisplay.effectiveChoice(landscapeStored, portraitStored, !portrait)
            edit.putString(if (portrait) "displayResolution.$mode" else "displayResolution.portrait.$mode", concrete)
        }
        edit.putString(if (portrait) "displayResolution.portrait.$mode" else "displayResolution.$mode", value).apply()
    }

    fun fexPreset(context: Context): String = prefs(context).getString("fexPreset", DEFAULT_FEX_PRESET) ?: DEFAULT_FEX_PRESET

    private const val DEFAULT_FEX_PRESET = "PERFORMANCE_TSO"

    fun forceSsbs(context: Context): Boolean = prefs(context).getBoolean("forceSsbs", false)

    fun setForceSsbs(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("forceSsbs", on).apply()
        runCatching { GameEnvironmentStore.publish(context) }
            .onFailure { android.util.Log.e("GameEnvironment", "Could not update game environment", it) }
    }

    fun setFexPreset(context: Context, id: String) {
        prefs(context).edit().putString("fexPreset", id).apply()
        runCatching { GameEnvironmentStore.publish(context) }
            .onFailure { android.util.Log.e("GameEnvironment", "Could not update game environment", it) }
    }

    fun steamClientArch(context: Context): String = prefs(context).getString("steamClientArch", null) ?: "arm64"

    fun setSteamClientArch(context: Context, id: String) {
        prefs(context).edit().putString("steamClientArch", id).apply()
    }

    fun activeSteamClientArch(context: Context): String =
        SessionState.steamClientArch?.takeIf { SessionState.running } ?: steamClientArch(context)

    fun activeSteamRoot(context: Context): java.io.File = steamRoot(context, activeSteamClientArch(context))

    fun steamRoot(context: Context, arch: String): java.io.File = java.io.File(
        com.droiddeck.launcher.runtime.LinuxRuntime.rootDir(context),
        if (arch == "x86_64") "root/.droiddeck-x64/.local/share/Steam" else "root/.local/share/Steam",
    )

    fun bootMovie(context: Context): String =
        prefs(context).getString("bootMovie", BootMovie.DEFAULT) ?: BootMovie.DEFAULT
    fun setBootMovie(context: Context, id: String) { prefs(context).edit().putString("bootMovie", id).apply() }
    fun bootMovieSound(context: Context): Boolean = prefs(context).getBoolean("bootMovieSound", true)
    fun setBootMovieSound(context: Context, on: Boolean) { prefs(context).edit().putBoolean("bootMovieSound", on).apply() }
    fun bootMovieVolume(context: Context): Int = prefs(context).getInt("bootMovieVolume", 100).coerceIn(0, 100)
    fun setBootMovieVolume(context: Context, percent: Int) { prefs(context).edit().putInt("bootMovieVolume", percent.coerceIn(0, 100)).apply() }
    fun bootMovieSeconds(context: Context): Int = prefs(context).getInt("bootMovieSeconds", 0).coerceAtLeast(0)
    fun setBootMovieSeconds(context: Context, seconds: Int) { prefs(context).edit().putInt("bootMovieSeconds", seconds.coerceAtLeast(0)).apply() }
    fun skipBootMovie(context: Context): Boolean = prefs(context).getBoolean("skipBootMovie", false)
    fun setSkipBootMovie(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("skipBootMovie", on).apply()
        setBootMovieApplyNext(context, true)
    }
    fun bootMovieApplyNext(context: Context): Boolean = prefs(context).getBoolean("bootMovieApplyNext", false)
    fun setBootMovieApplyNext(context: Context, on: Boolean) { prefs(context).edit().putBoolean("bootMovieApplyNext", on).apply() }
    fun bootMovieSteamSeen(context: Context): String? = prefs(context).getString("bootMovieSteamSeen", null)
    fun setBootMovieSteamSeen(context: Context, path: String) { prefs(context).edit().putString("bootMovieSteamSeen", path).apply() }
    fun bootMovieShuffle(context: Context): Boolean = prefs(context).getBoolean("bootMovieShuffle", false)
    fun setBootMovieShuffle(context: Context, on: Boolean) { prefs(context).edit().putBoolean("bootMovieShuffle", on).apply() }
    fun bootMovieShuffleSeen(context: Context, config: java.io.File): Boolean? {
        val key = "bootMovieShuffleSeen:${config.path}"
        return prefs(context).takeIf { it.contains(key) }?.getBoolean(key, false)
    }
    fun setBootMovieShuffleSeen(context: Context, config: java.io.File, on: Boolean) { prefs(context).edit().putBoolean("bootMovieShuffleSeen:${config.path}", on).apply() }
    fun bootMovieCustomName(context: Context): String? = prefs(context).getString("bootMovieCustomName", null)
    fun setBootMovieCustomName(context: Context, name: String?) {
        prefs(context).edit().apply { if (name == null) remove("bootMovieCustomName") else putString("bootMovieCustomName", name) }.apply()
    }

    const val STARTUP_OFF = ""
    const val STARTUP_STEAM = "steam"
    const val STARTUP_DESKTOP = "desktop"

    fun startupSession(context: Context): String {
        val p = prefs(context)
        return p.getString("startupSession", null) ?: if (p.getBoolean("runSteamAtStartup", false)) STARTUP_STEAM else STARTUP_OFF
    }

    fun setStartupSession(context: Context, id: String) {
        prefs(context).edit().putString("startupSession", id).remove("runSteamAtStartup").apply()
    }

    fun addedGamesDirs(context: Context): List<String> {
        val p = prefs(context)
        val list = p.getString("addedGamesDirs", null)
        if (list != null) return list.split('\n').filter { it.isNotEmpty() }
        val old = p.getString("addedGamesDir", "") ?: ""
        return if (old.isEmpty()) emptyList() else listOf(old)
    }

    fun setAddedGamesDirs(context: Context, dirs: List<String>) {
        prefs(context).edit().putString("addedGamesDirs", dirs.distinct().joinToString("\n")).remove("addedGamesDir").apply()
    }

    fun gameFolderBinds(context: Context): List<Pair<String, String>> =
        (prefs(context).getString("gameFolderBinds", "") ?: "").split('\n').mapNotNull { line ->
            line.split('\t').takeIf { it.size == 2 && it[0].isNotEmpty() && it[1].isNotEmpty() }?.let { it[0] to it[1] }
        }

    fun updateGameFolderBinds(context: Context, change: (List<Pair<String, String>>) -> List<Pair<String, String>>) =
        synchronized(addedGameLock) { setGameFolderBinds(context, change(gameFolderBinds(context))) }

    fun setGameFolderBinds(context: Context, binds: List<Pair<String, String>>) = synchronized(addedGameLock) {
        prefs(context).edit().putString("gameFolderBinds", binds.distinctBy { it.first }.joinToString("\n") { "${it.first}\t${it.second}" }).apply()
    }

    fun gamesFoldersMigrated(context: Context): Boolean = prefs(context).getBoolean("gamesFoldersMigrated", false)

    fun setGamesFoldersMigrated(context: Context) {
        prefs(context).edit().putBoolean("gamesFoldersMigrated", true).apply()
    }

    fun removedAddedGames(context: Context): List<String> =
        (prefs(context).getString("removedAddedGames", "") ?: "").split('\n').filter { it.isNotEmpty() }

    fun setAddedGameRemoved(context: Context, folderPath: String, removed: Boolean) {
        synchronized(addedGameLock) {
            val now = removedAddedGames(context).filter { it != folderPath } + listOfNotNull(folderPath.takeIf { removed })
            prefs(context).edit().putString("removedAddedGames", now.joinToString("\n")).apply()
        }
    }

    fun addedGameName(context: Context, folderPath: String): String = prefs(context).getString("addedName:$folderPath", "") ?: ""

    fun setAddedGameName(context: Context, folderPath: String, name: String) {
        prefs(context).edit().putString("addedName:$folderPath", name.trim()).apply()
    }

    fun addedGameStartIn(context: Context, folderPath: String): String = prefs(context).getString("addedStartIn:$folderPath", "") ?: ""

    fun setAddedGameStartIn(context: Context, folderPath: String, guestDir: String) {
        prefs(context).edit().putString("addedStartIn:$folderPath", guestDir.trim()).apply()
    }

    fun addedGameLaunch(context: Context, folderPath: String): String = prefs(context).getString("addedLaunch:$folderPath", "") ?: ""

    fun setAddedGameLaunch(context: Context, folderPath: String, options: String) {
        prefs(context).edit().putString("addedLaunch:$folderPath", options.trim()).apply()
    }

    fun addedGameTrainers(context: Context, folderPath: String): String =
        prefs(context).getString("addedTrainers:$folderPath", "") ?: ""

    fun allAddedGameTrainers(context: Context): List<String> =
        prefs(context).all.mapNotNull { (key, value) -> (value as? String)?.takeIf { key.startsWith("addedTrainers:") } }

    fun setAddedGameTrainers(context: Context, folderPath: String, json: String) {
        prefs(context).edit().putString("addedTrainers:$folderPath", json).apply()
    }

    fun addedGameAdopted(context: Context, folderPath: String, field: String): String? =
        prefs(context).getString("addedAdopted:$field:$folderPath", null)

    fun setAddedGameAdopted(context: Context, folderPath: String, field: String, value: String) {
        prefs(context).edit().putString("addedAdopted:$field:$folderPath", value).apply()
    }

    fun addedGameArtSource(context: Context, folderPath: String, slot: String): String =
        prefs(context).getString("addedArt:$slot:$folderPath", "") ?: ""

    fun setAddedGameArtSource(context: Context, folderPath: String, slot: String, source: String) {
        prefs(context).edit().putString("addedArt:$slot:$folderPath", source).apply()
    }

    fun addedGamesArt(context: Context): Boolean = prefs(context).getBoolean("addedGamesArt", true)

    fun setAddedGamesArt(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("addedGamesArt", on).apply()
    }

    fun addedGameExe(context: Context, folderPath: String): String = prefs(context).getString("addedExe:$folderPath", "") ?: ""

    private val addedGameLock = Any()

    fun setAddedGameExe(context: Context, folderPath: String, path: String) {
        synchronized(addedGameLock) { prefs(context).edit().putString("addedExe:$folderPath", path).apply() }
    }

    fun addedGameExeSeen(context: Context, folderPath: String): Int = prefs(context).getInt("addedExeSeen:$folderPath", 0)

    fun adoptAddedGameExe(context: Context, folderPath: String, expected: String, path: String, seen: Int): Boolean =
        synchronized(addedGameLock) {
            val unchanged = addedGameExe(context, folderPath) == expected
            if (unchanged) prefs(context).edit().putString("addedExe:$folderPath", path).putString("addedAdopted:Exe:$folderPath", path).putInt("addedExeSeen:$folderPath", seen).apply()
            unchanged
        }

    fun addedGameStoredAppId(context: Context, folderPath: String): Long? =
        prefs(context).getLong("addedAppId:$folderPath", 0L).takeIf { it != 0L }

    fun addedGameFolders(context: Context): Map<Long, String> = prefs(context).all.mapNotNull { (key, value) ->
        val id = (value as? Long)?.takeIf { key.startsWith("addedAppId:") && it != 0L } ?: return@mapNotNull null
        (id and 0xFFFFFFFFL) to key.removePrefix("addedAppId:")
    }.toMap()

    fun storeGameFolder(context: Context, key: String): String? = prefs(context).getString("storeFolder:$key", null)

    fun followStoreGame(context: Context, key: String, folderPath: String, gone: (String) -> Boolean) = synchronized(addedGameLock) {
        val p = prefs(context)
        val previous = p.getString("storeFolder:$key", null)
        if (previous == folderPath) return@synchronized
        if (previous != null && !gone(previous)) return@synchronized
        val edit = p.edit().putString("storeFolder:$key", folderPath)
        if (previous != null && !p.contains("addedAppId:$folderPath")) {
            val moved = movedAddedGame(p.all, previous, folderPath)
            moved.keys.forEach { edit.remove(it) }
            moved.values.forEach { (name, value) -> edit.putValue(name, value) }
            val removed = removedAddedGames(context)
            if (previous in removed) edit.putString("removedAddedGames", removed.map { if (it == previous) folderPath else it }.joinToString("\n"))
        }
        edit.apply()
    }

    fun inheritAddedGame(context: Context, from: String, to: String) = synchronized(addedGameLock) {
        val p = prefs(context)
        val all = p.all
        val edit = p.edit()
        all.filterKeys { it.startsWith("added") && it.endsWith(":$from") }.forEach { (name, value) ->
            val key = name.removeSuffix(from) + to
            if (key !in all) edit.putValue(key, value)
        }
        edit.apply()
    }

    private fun android.content.SharedPreferences.Editor.putValue(name: String, value: Any?) {
        when (value) {
            is String -> putString(name, value)
            is Long -> putLong(name, value)
            is Int -> putInt(name, value)
            is Boolean -> putBoolean(name, value)
            is Float -> putFloat(name, value)
        }
    }

    internal fun movedAddedGame(all: Map<String, *>, from: String, to: String): Map<String, Pair<String, Any?>> =
        all.filterKeys { it.startsWith("added") && it.endsWith(":$from") }.mapValues { (name, value) ->
            val moved = if (value is String && name.startsWith("addedTrainers:")) com.droiddeck.launcher.frontend.Trainers.moved(value, from, to)
                else if (value is String && (value == from || value.startsWith("$from/"))) to + value.removePrefix(from) else value
            name.removeSuffix(from) + to to moved
        }

    fun storedAddedGameAppId(context: Context, folderPath: String): Long? =
        prefs(context).getLong("addedAppId:$folderPath", 0L).takeIf { it != 0L }

    fun addedGameAppId(context: Context, folderPath: String, first: Long): Long = synchronized(addedGameLock) {
        val p = prefs(context)
        p.getLong("addedAppId:$folderPath", 0L).takeIf { it != 0L }
            ?: first.also { p.edit().putLong("addedAppId:$folderPath", it).apply() }
    }

    fun theme(context: Context): String = prefs(context).getString("theme", "graphite") ?: "graphite"

    fun setTheme(context: Context, id: String) {
        prefs(context).edit().putString("theme", id).apply()
    }

    fun gradientColors(context: Context): Pair<Int, Int> = prefs(context).let {
        it.getInt("gradientPrimary", com.droiddeck.launcher.ui.Themes.DEFAULT_PRIMARY) to
            it.getInt("gradientSecondary", com.droiddeck.launcher.ui.Themes.DEFAULT_SECONDARY)
    }

    fun rgbSpeed(context: Context): Int =
        prefs(context).getInt("innerGamerSpeed", com.droiddeck.launcher.ui.Themes.DEFAULT_RGB_SPEED).coerceIn(1, com.droiddeck.launcher.ui.Themes.RGB_SPEEDS)

    fun setRgbSpeed(context: Context, speed: Int) {
        prefs(context).edit().putInt("innerGamerSpeed", speed.coerceIn(1, com.droiddeck.launcher.ui.Themes.RGB_SPEEDS)).apply()
    }

    fun customRgbEnabled(context: Context): Boolean =
        prefs(context).getBoolean("customThemeRgb", false)

    fun setCustomRgbEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("customThemeRgb", enabled).apply()
    }

    fun setGradientColors(context: Context, primary: Int, secondary: Int) {
        prefs(context).edit().putInt("gradientPrimary", primary).putInt("gradientSecondary", secondary).apply()
    }

    fun gradientFromSystem(context: Context): Boolean = prefs(context).getBoolean("gradientFromSystem", false)

    fun setGradientFromSystem(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("gradientFromSystem", on).apply()
    }

    fun customThemeColors(context: Context): com.droiddeck.launcher.ui.CustomThemeColors =
        prefs(context).let { p ->
            val defaults = com.droiddeck.launcher.ui.CustomThemeColors()
            com.droiddeck.launcher.ui.CustomThemeColors(
                background = p.getInt("customThemeBackground", defaults.background),
                surface = p.getInt("customThemeSurface", defaults.surface),
                surfaceVariant = p.getInt("customThemeSurfaceVariant", defaults.surfaceVariant),
                line = p.getInt("customThemeLine", defaults.line),
                line2 = p.getInt("customThemeLine2", defaults.line2),
                onBackground = p.getInt("customThemeOnBackground", defaults.onBackground),
                onSurfaceVariant = p.getInt("customThemeOnSurfaceVariant", defaults.onSurfaceVariant),
                primary = p.getInt("customThemePrimary", defaults.primary),
                onPrimary = p.getInt("customThemeOnPrimary", defaults.onPrimary),
                signal = p.getInt("customThemeSignal", defaults.signal),
                good = p.getInt("customThemeGood", defaults.good),
                error = p.getInt("customThemeError", defaults.error),
                warning = p.getInt("customThemeWarning", defaults.warning),
            )
        }

    fun setCustomThemeColors(
        context: Context,
        colors: com.droiddeck.launcher.ui.CustomThemeColors,
    ) {
        prefs(context).edit()
            .putInt("customThemeBackground", colors.background)
            .putInt("customThemeSurface", colors.surface)
            .putInt("customThemeSurfaceVariant", colors.surfaceVariant)
            .putInt("customThemeLine", colors.line)
            .putInt("customThemeLine2", colors.line2)
            .putInt("customThemeOnBackground", colors.onBackground)
            .putInt("customThemeOnSurfaceVariant", colors.onSurfaceVariant)
            .putInt("customThemePrimary", colors.primary)
            .putInt("customThemeOnPrimary", colors.onPrimary)
            .putInt("customThemeSignal", colors.signal)
            .putInt("customThemeGood", colors.good)
            .putInt("customThemeError", colors.error)
            .putInt("customThemeWarning", colors.warning)
            .apply()
    }

    fun trueBlackHighlight(context: Context): Int =
        prefs(context).getInt("trueBlackHighlight", com.droiddeck.launcher.ui.Themes.DEFAULT_HIGHLIGHT)

    fun setTrueBlackHighlight(context: Context, highlight: Int) {
        prefs(context).edit().putInt("trueBlackHighlight", highlight).apply()
    }

    private fun customResolution(context: Context, mode: String): Pair<Int, Int>? =
        parseResolution(prefs(context).getString("customRes.$mode", null))

    fun parseResolution(text: String?): Pair<Int, Int>? {
        val parts = text?.trim()?.split('x', 'X', '×', '*')?.map { it.trim() } ?: return null
        if (parts.size != 2) return null
        val w = parts[0].toIntOrNull() ?: return null
        val h = parts[1].toIntOrNull() ?: return null
        if (w !in 320..3840 || h !in 240..2160) return null
        return Pair(w and 1.inv(), h and 1.inv())
    }

    fun hdrKey(mode: String): String = "hdr.$mode"

    fun isSuspendKey(key: String?): Boolean = key?.startsWith("suspendPolicy.") == true || key == STEAM_DOWNLOADS_IN_BACKGROUND

    fun hdr(context: Context, mode: String): Boolean = prefs(context).getBoolean(hdrKey(mode), false)

    fun setHdr(context: Context, mode: String, on: Boolean) {
        prefs(context).edit().putBoolean(hdrKey(mode), on).apply()
    }

    /**
     * Applied at the next session. Linux before 6.0 cannot export a dma-buf's fence, so without this every
     * game frame there is copied before it is shown.
     */
    fun producerAcquireFences(
        context: Context, kernel: String = System.getProperty("os.version").orEmpty(),
    ): Boolean = prefs(context).getBoolean("producerAcquireFences", !ZramSupport.kernelAtLeast(kernel, 6, 0))

    fun setProducerAcquireFences(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean("producerAcquireFences", on).apply()
    }

    fun zeroCopy(context: Context, mode: String): Boolean = prefs(context).getBoolean("zeroCopy.${prefMode(mode)}", true)

    fun setZeroCopy(context: Context, mode: String, on: Boolean) {
        prefs(context).edit().putBoolean("zeroCopy.${prefMode(mode)}", on).apply()
    }

    const val FPS_UNPACED = -1

    const val FPS_LIMIT_OFF = 15
    const val FPS_LIMIT_MAX = 165

    fun compositorFpsLimit(mirrorRefreshLimit: Int, sessionLimit: Int = 0, hostCap: Int = 0): Int =
        listOf(mirrorRefreshLimit, sessionLimit, hostCap).filter { it > 0 }.minOrNull() ?: FPS_UNPACED

    fun layerFrameRate(ownLimit: Int, refreshHz: Float, blackFrameInsertion: Boolean): Float =
        if (ownLimit > 0 && !blackFrameInsertion) ownLimit.toFloat() else refreshHz

    /** The per-app rate Android holds this window to (Game Mode's FPS override), or 0 when the panel's rate applies. */
    fun hostFrameCap(overrideHz: Float, panelHz: Float): Int =
        if (overrideHz > 1f && panelHz - overrideHz > 1f) Math.round(overrideHz) else 0

    fun gamescopeFrameLimit(noSteamSession: Boolean, sessionLimit: Int): Int? =
        if (noSteamSession) sessionLimit.coerceAtLeast(0) else null

    val upscalerChoices = listOf(
        2 to "Nearest", 0 to "Linear", 4 to "AMD FSR 1", 3 to "Snapdragon GSR",
        8 to "Snapdragon GSR (quality)", 7 to "NVIDIA NIS", 6 to "Sharpen only",
    )

    private val upscalerLabels = mapOf(
        0 to R.string.sprefs_upscaler_linear, 2 to R.string.sprefs_upscaler_nearest,
        8 to R.string.sprefs_upscaler_gsr_quality, 6 to R.string.sprefs_upscaler_sharpen,
    )

    fun upscalerChoices(context: Context): List<Pair<Int, String>> =
        upscalerChoices.map { (mode, label) -> mode to (upscalerLabels[mode]?.let(context::getString) ?: label) }

    fun canonicalUpscaler(mode: Int): Int = when (mode) {
        1 -> 0
        5 -> 4
        else -> mode.takeIf { m -> upscalerChoices.any { it.first == m } } ?: 2
    }

    fun upscalerHasSharpness(mode: Int): Boolean = canonicalUpscaler(mode) in 3..8

    fun upscalerIsSpatial(mode: Int): Boolean {
        val m = canonicalUpscaler(mode)
        return m in 3..8 && m != 6
    }

    const val UPSCALE_ORDER_AUTO = 0
    const val UPSCALE_ORDER_BEFORE_FRAMEGEN = 1
    const val UPSCALE_ORDER_AFTER_FRAMEGEN = 2

    fun upscaleOrderChoices(context: Context): List<Pair<Int, String>> = listOf(
        UPSCALE_ORDER_AUTO to context.getString(R.string.common_auto),
        UPSCALE_ORDER_BEFORE_FRAMEGEN to context.getString(R.string.display_upscale_order_before),
        UPSCALE_ORDER_AFTER_FRAMEGEN to context.getString(R.string.display_upscale_order_after),
    )

    fun upscaleFrameGenOrder(context: Context): Int =
        prefs(context).getInt("upscaleFrameGenOrder", UPSCALE_ORDER_AUTO)
            .coerceIn(UPSCALE_ORDER_AUTO, UPSCALE_ORDER_AFTER_FRAMEGEN)

    fun setUpscaleFrameGenOrder(context: Context, order: Int) {
        prefs(context).edit().putInt(
            "upscaleFrameGenOrder",
            order.coerceIn(UPSCALE_ORDER_AUTO, UPSCALE_ORDER_AFTER_FRAMEGEN),
        ).apply()
    }

    /** Mirrors vk_present.c upscale_after_generation() for Auto mode. */
    fun autoUpscaleAfterFrameGen(upscaler: Int, lsfgNpu: Boolean): Boolean {
        val m = canonicalUpscaler(upscaler)
        return !lsfgNpu || m == 3 || m == 8
    }

    /**
     * The order the row may name for Auto: true after frame generation, false before, null for neither.
     * The compositor upscales after frame generation only with no screen effect and no Cardboard pass
     * (vkp_effects_prepare_generated(), post_upscale in vk_present.c), so "after" is not named where one may be on.
     * Neither is named when the filter and effects given are not the ones the live output uses.
     */
    fun autoUpscaleOrderHint(
        upscaler: Int,
        lsfgNpu: Boolean,
        afterMayBeUnavailable: Boolean,
        appliesToLiveOutput: Boolean = true,
    ): Boolean? = when {
        !appliesToLiveOutput -> null
        !autoUpscaleAfterFrameGen(upscaler, lsfgNpu) -> false
        afterMayBeUnavailable -> null
        else -> true
    }

    /**
     * The same from the frame generation the compositor was last given, which need not be the mode the menu is
     * editing. Neither order is named while none runs: not applied, off, or held off for picture-in-picture.
     */
    fun autoUpscaleOrderHint(
        upscaler: Int,
        liveFrameGen: FrameGen.Mode?,
        afterMayBeUnavailable: Boolean,
        appliesToLiveOutput: Boolean = true,
        lsfg4: Boolean = false,
    ): Boolean? = if (liveFrameGen == null || liveFrameGen.engine == FrameGen.ENGINE_OFF) null else autoUpscaleOrderHint(
        upscaler,
        lsfgNpu = runsLsfgNpu(liveFrameGen, lsfg4),
        afterMayBeUnavailable = afterMayBeUnavailable,
        appliesToLiveOutput = appliesToLiveOutput,
    )

    /**
     * The settings dialog's line for Auto. That dialog reads no session's state, and a game may bring its own
     * filter, effects and frame generation, so the line states Auto's rule for the default filter and frame
     * generation, with what overrides it, and never one of the in-game menu's two lines, which name the order in use.
     */
    @StringRes
    fun autoUpscaleOrderRule(upscaler: Int, frameGen: FrameGen.Mode, lsfg4: Boolean = false): Int =
        if (autoUpscaleAfterFrameGen(upscaler, runsLsfgNpu(frameGen, lsfg4))) {
            R.string.display_upscale_order_rule_after
        } else {
            R.string.display_upscale_order_rule_before
        }

    /** LSFG 4 has no NPU path, so its NPU request does not count until LSFG 3.1 runs again. */
    private fun runsLsfgNpu(frameGen: FrameGen.Mode, lsfg4: Boolean): Boolean =
        frameGen.engine == FrameGen.ENGINE_LSFG && frameGen.npu && !lsfg4

    fun upscaler(context: Context): Int = canonicalUpscaler(prefs(context).getInt("upscaler", 2))

    fun setUpscaler(context: Context, mode: Int) {
        prefs(context).edit().putInt("upscaler", canonicalUpscaler(mode)).apply()
    }

    fun upscaleSharpness(context: Context): Int = prefs(context).getInt("upscaleSharpness", 75).coerceIn(0, 100)

    fun setUpscaleSharpness(context: Context, pct: Int) {
        prefs(context).edit().putInt("upscaleSharpness", pct.coerceIn(0, 100)).apply()
    }


    private const val SCREEN_EFFECTS_PROFILES_KEY = "screenEffects.profiles"
    const val SCREEN_EFFECTS_ACTIVE_PROFILE_KEY = "screenEffects.activeProfile"

    fun screenEffectsProfileId(mode: String, gameId: String?, program: String?): String? {
        if (mode == SessionService.MODE_DESKTOP) return "desktop"
        val id = gameId?.trim()?.takeIf { it.isNotEmpty() }
        if (id != null) return "game:$id"
        return if (mode == SessionService.MODE_RUN) {
            program?.trim()?.takeIf { it.isNotEmpty() }?.let { "program:$it" }
        } else null
    }

    fun activeScreenEffectsProfileId(context: Context): String? =
        prefs(context).getString(SCREEN_EFFECTS_ACTIVE_PROFILE_KEY, null)?.takeIf { it.isNotBlank() }

    fun setActiveScreenEffectsProfile(context: Context, profileId: String?) {
        prefs(context).edit().putString(SCREEN_EFFECTS_ACTIVE_PROFILE_KEY, profileId.orEmpty()).apply()
    }

    fun screenEffects(context: Context): ScreenEffects {
        val text = prefs(context).getString("screenEffects", null) ?: return ScreenEffects.OFF
        return runCatching { ScreenEffects.decode(JSONObject(text)) }.getOrDefault(ScreenEffects.OFF)
    }

    /** The same added game's profile under its other id (`game:<32-bit>` and `game:<64-bit>`), or null. */
    fun screenEffectsProfileAlias(profileId: String?): String? =
        profileId?.takeIf { it.startsWith("game:") }?.removePrefix("game:")?.let(::shortcutGameIdAlias)?.let { "game:$it" }

    fun sameScreenEffectsProfile(a: String?, b: String?): Boolean =
        a == b || (b != null && screenEffectsProfileAlias(a) == b)

    /**
     * The profile a menu entry stands for in a session running [sessionProfileId]: the session's own id when the entry
     * is the same added game under its other id, else the entry's own. Selecting that entry then shows what the session
     * runs and changes nothing live; a save, Reset or Delete under either id covers both.
     */
    fun screenEffectsProfileForEntry(entryProfileId: String, sessionProfileId: String?): String =
        sessionProfileId?.takeIf { sameScreenEffectsProfile(entryProfileId, it) } ?: entryProfileId

    /** Game ids in their order, with an added game's second id left out when its first is already there. */
    fun distinctScreenEffectsGameIds(ids: Collection<String>): List<String> {
        val kept = linkedSetOf<String>()
        ids.forEach { id ->
            val other = screenEffectsProfileAlias("game:$id")?.removePrefix("game:")
            if (other == null || other !in kept) kept.add(id)
        }
        return kept.toList()
    }

    /**
     * The entry of [listed] the menu shows as selected for [target]: [target] itself, or the same added game's entry
     * under its other id when only that one is listed. Which id lists the game can change while the selection is kept
     * (a library scan adds its library id, or a save drops the other id's entry). This only names the selection; the
     * profile the controls edit is still [target]'s.
     */
    fun listedScreenEffectsTarget(target: String, listed: Collection<String>): String =
        if (target in listed) target else listed.firstOrNull { sameScreenEffectsProfile(target, it) } ?: target

    private fun screenEffectsProfileIdsFor(profileId: String): List<String> =
        listOfNotNull(profileId, screenEffectsProfileAlias(profileId))

    fun screenEffects(context: Context, profileId: String?): ScreenEffects {
        if (profileId.isNullOrBlank()) return screenEffects(context)
        val storedProfiles = prefs(context).getString(SCREEN_EFFECTS_PROFILES_KEY, null)
        val profile = storedProfiles?.let { raw ->
            runCatching {
                val profiles = JSONObject(raw)
                screenEffectsProfileIdsFor(profileId).firstNotNullOfOrNull(profiles::optJSONObject)
            }.getOrNull()
        }
        return profile?.let {
            runCatching { ScreenEffects.decode(it) }.getOrDefault(ScreenEffects.OFF)
        } ?: screenEffects(context)
    }

    fun setScreenEffects(context: Context, effects: ScreenEffects) {
        prefs(context).edit().putString("screenEffects", effects.encode().toString()).apply()
    }

    fun setScreenEffects(context: Context, profileId: String?, effects: ScreenEffects) {
        if (profileId.isNullOrBlank()) {
            setScreenEffects(context, effects)
            return
        }
        val sessionPrefs = prefs(context)
        val profiles = runCatching {
            JSONObject(sessionPrefs.getString(SCREEN_EFFECTS_PROFILES_KEY, null) ?: "{}")
        }.getOrDefault(JSONObject())
        val encoded = effects.encode()
        val ids = screenEffectsProfileIdsFor(profileId)
        ids.mapNotNull(profiles::optJSONObject).firstOrNull { it.has(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY) }?.let { savedProfile ->
            encoded.put(
                SCREEN_EFFECTS_PROFILE_UPSCALER_KEY,
                savedProfile.optInt(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY),
            )
        }
        ids.drop(1).forEach(profiles::remove)
        profiles.put(profileId, encoded)
        sessionPrefs.edit().putString(SCREEN_EFFECTS_PROFILES_KEY, profiles.toString()).apply()
    }

    private const val GAME_UPSCALER_OVERRIDES_KEY = "upscaler.gameOverrides"
    private const val STEAM_SHORTCUT_FLAG = 0x02000000uL
    private const val STEAM_SHORTCUT_APP_ID_BIT = 0x80000000uL

    /**
     * A game added to the library goes by two ids: its 32-bit shortcut app id (`profileKey`, which a session started
     * without Steam carries) and the 64-bit id Steam runs it by (`gameIdString`, `appId shl 32 or 0x02000000`, which a
     * Steam session and the overlay's game list carry). Returns the other one, or null for an id that is not a shortcut's.
     */
    private fun shortcutGameIdAlias(gameId: String): String? {
        val id = gameId.toULongOrNull()?.takeIf { it.toString() == gameId } ?: return null
        val high = id shr 32
        val low = id and 0xFFFFFFFFuL
        return when {
            high == 0uL && low and STEAM_SHORTCUT_APP_ID_BIT != 0uL -> ((low shl 32) or STEAM_SHORTCUT_FLAG).toString()
            low == STEAM_SHORTCUT_FLAG && high and STEAM_SHORTCUT_APP_ID_BIT != 0uL -> high.toString()
            else -> null
        }
    }

    /** The game's own id first, then its other id, so an override set under either applies to both. */
    private fun gameUpscalerKeys(gameId: String): List<String> = listOfNotNull(gameId, shortcutGameIdAlias(gameId))

    private fun gameUpscalerOverrides(context: Context): JSONObject = runCatching {
        JSONObject(prefs(context).getString(GAME_UPSCALER_OVERRIDES_KEY, null) ?: "{}")
    }.getOrDefault(JSONObject())

    private fun storedGameUpscaler(context: Context, gameId: String): Int? {
        val keys = gameUpscalerKeys(gameId)
        val overrides = gameUpscalerOverrides(context)
        return keys.firstNotNullOfOrNull { key ->
            overrides.takeIf { it.has(key) }?.optInt(key, -1)?.takeIf { it >= 0 }?.let(::canonicalUpscaler)
        } ?: keys.firstNotNullOfOrNull { legacyScreenEffectsUpscaler(context, "game:$it") }
    }

    private fun legacyScreenEffectsUpscaler(context: Context, profileId: String): Int? =
        runCatching {
            val profiles = JSONObject(prefs(context).getString(SCREEN_EFFECTS_PROFILES_KEY, null) ?: "{}")
            val profile = profiles.optJSONObject(profileId)
            if (profile?.has(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY) == true) {
                profile.optInt(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY, -1).takeIf { it >= 0 }
            } else null
        }.getOrNull()?.let(::canonicalUpscaler)

    private fun clearLegacyScreenEffectsUpscaler(context: Context, profileId: String) {
        val sessionPrefs = prefs(context)
        val profiles = runCatching {
            JSONObject(sessionPrefs.getString(SCREEN_EFFECTS_PROFILES_KEY, null) ?: "{}")
        }.getOrNull() ?: return
        val profile = profiles.optJSONObject(profileId) ?: return
        if (!profile.has(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY)) return
        profile.remove(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY)
        if (profile.length() == 0) profiles.remove(profileId)
        sessionPrefs.edit().apply {
            if (profiles.length() == 0) remove(SCREEN_EFFECTS_PROFILES_KEY)
            else putString(SCREEN_EFFECTS_PROFILES_KEY, profiles.toString())
        }.apply()
    }

    fun hasGameUpscalerOverride(context: Context, gameId: String): Boolean =
        gameId.isNotBlank() && storedGameUpscaler(context, gameId) != null

    fun setGameUpscaler(context: Context, gameId: String, mode: Int) {
        if (gameId.isBlank()) return
        val overrides = gameUpscalerOverrides(context)
        overrides.put(gameId, canonicalUpscaler(mode))
        shortcutGameIdAlias(gameId)?.let(overrides::remove)
        prefs(context).edit().putString(GAME_UPSCALER_OVERRIDES_KEY, overrides.toString()).apply()
        gameUpscalerKeys(gameId).forEach { clearLegacyScreenEffectsUpscaler(context, "game:$it") }
    }

    fun clearGameUpscaler(context: Context, gameId: String) {
        if (gameId.isBlank()) return
        val sessionPrefs = prefs(context)
        val overrides = gameUpscalerOverrides(context)
        val keys = gameUpscalerKeys(gameId)
        if (keys.any(overrides::has)) {
            keys.forEach(overrides::remove)
            sessionPrefs.edit().apply {
                if (overrides.length() == 0) remove(GAME_UPSCALER_OVERRIDES_KEY)
                else putString(GAME_UPSCALER_OVERRIDES_KEY, overrides.toString())
            }.apply()
        }
        keys.forEach { clearLegacyScreenEffectsUpscaler(context, "game:$it") }
    }

    fun hasScreenEffectsUpscalerOverride(context: Context, profileId: String?): Boolean {
        if (profileId.isNullOrBlank()) return false
        if (profileId.startsWith("game:")) {
            return hasGameUpscalerOverride(context, profileId.removePrefix("game:"))
        }
        return legacyScreenEffectsUpscaler(context, profileId) != null
    }

    fun screenEffectsUpscaler(context: Context, profileId: String?): Int {
        if (profileId.isNullOrBlank()) return upscaler(context)
        if (profileId.startsWith("game:")) {
            return storedGameUpscaler(context, profileId.removePrefix("game:")) ?: upscaler(context)
        }
        return legacyScreenEffectsUpscaler(context, profileId) ?: upscaler(context)
    }

    fun setScreenEffectsUpscaler(context: Context, profileId: String?, mode: Int) {
        if (profileId.isNullOrBlank()) {
            setUpscaler(context, mode)
            return
        }
        if (profileId.startsWith("game:")) {
            setGameUpscaler(context, profileId.removePrefix("game:"), mode)
            return
        }
        val sessionPrefs = prefs(context)
        val profiles = runCatching {
            JSONObject(sessionPrefs.getString(SCREEN_EFFECTS_PROFILES_KEY, null) ?: "{}")
        }.getOrDefault(JSONObject())
        val profile = profiles.optJSONObject(profileId)
            ?: screenEffects(context, profileId).encode()
        profile.put(SCREEN_EFFECTS_PROFILE_UPSCALER_KEY, canonicalUpscaler(mode))
        profiles.put(profileId, profile)
        sessionPrefs.edit().putString(SCREEN_EFFECTS_PROFILES_KEY, profiles.toString()).apply()
    }

    fun screenEffectsProfileIds(context: Context): Set<String> {
        val profiles = runCatching {
            JSONObject(prefs(context).getString(SCREEN_EFFECTS_PROFILES_KEY, null) ?: "{}")
        }.getOrElse { JSONObject() }
        return buildSet {
            val keys = profiles.keys()
            while (keys.hasNext()) add(keys.next())
        }
    }

    fun hasScreenEffectsOverride(context: Context, profileId: String?): Boolean {
        if (profileId.isNullOrBlank()) return prefs(context).contains("screenEffects")
        val saved = screenEffectsProfileIds(context)
        return screenEffectsProfileIdsFor(profileId).any { it in saved }
    }

    fun resetScreenEffectsProfile(context: Context, profileId: String?) {
        setScreenEffects(context, profileId, ScreenEffects.OFF)
    }

    fun deleteScreenEffectsProfile(context: Context, profileId: String?) {
        if (profileId.isNullOrBlank()) return
        if (profileId.startsWith("game:")) clearGameUpscaler(context, profileId.removePrefix("game:"))
        val sessionPrefs = prefs(context)
        val profiles = runCatching {
            JSONObject(sessionPrefs.getString(SCREEN_EFFECTS_PROFILES_KEY, null) ?: "{}")
        }.getOrElse { JSONObject() }
        val ids = screenEffectsProfileIdsFor(profileId)
        if (ids.none(profiles::has)) return
        ids.forEach(profiles::remove)
        sessionPrefs.edit().apply {
            if (profiles.length() == 0) remove(SCREEN_EFFECTS_PROFILES_KEY)
            else putString(SCREEN_EFFECTS_PROFILES_KEY, profiles.toString())
        }.apply()
    }

    const val CARDBOARD_KEY = "cardboard"

    fun cardboard(context: Context): Cardboard {
        val text = prefs(context).getString(CARDBOARD_KEY, null) ?: return Cardboard.OFF
        return runCatching { Cardboard.decode(JSONObject(text)) }.getOrDefault(Cardboard.OFF)
    }

    fun setCardboard(context: Context, cardboard: Cardboard) {
        prefs(context).edit().putString(CARDBOARD_KEY, cardboard.encode().toString()).apply()
    }

    fun cardboardSourceBeforeSteamVr(context: Context): Int = prefs(context).getInt("cardboardSourceBeforeSteamVr", -1)

    fun setCardboardSourceBeforeSteamVr(context: Context, source: Int) {
        prefs(context).edit().putInt("cardboardSourceBeforeSteamVr", source).apply()
    }

    fun sessionPrefs(context: Context): android.content.SharedPreferences = prefs(context)

    val textureAnisotropyChoices = TextureFiltering.ANISOTROPY.map { it to if (it == 0) "Off" else "${it}x" }

    fun textureAnisotropyChoices(context: Context): List<Pair<Int, String>> =
        textureAnisotropyChoices.map { (value, label) -> value to if (value == 0) context.getString(R.string.frame_gen_off) else label }

    val textureLodBiasChoices = TextureFiltering.LOD_BIAS.map {
        it to when (it) {
            TextureFiltering.LOD_BIAS_OFF -> "Off"
            TextureFiltering.LOD_BIAS_AUTO -> "Auto (match scaling)"
            else -> it
        }
    }

    fun textureLodBiasChoices(context: Context): List<Pair<String, String>> = textureLodBiasChoices.map { (value, label) ->
        value to when (value) {
            TextureFiltering.LOD_BIAS_OFF -> context.getString(R.string.frame_gen_off)
            TextureFiltering.LOD_BIAS_AUTO -> context.getString(R.string.sprefs_lod_bias_auto)
            else -> label
        }
    }

    fun textureAnisotropy(context: Context): Int =
        prefs(context).getInt("textureAnisotropy", 0).takeIf { it in TextureFiltering.ANISOTROPY } ?: 0

    fun setTextureAnisotropy(context: Context, value: Int) {
        prefs(context).edit().putInt("textureAnisotropy", value).apply()
        publishGameEnvironment(context)
    }

    fun textureLodBias(context: Context): String =
        prefs(context).getString("textureLodBias", null)?.takeIf { it in TextureFiltering.LOD_BIAS } ?: TextureFiltering.LOD_BIAS_OFF

    fun setTextureLodBias(context: Context, choice: String) {
        prefs(context).edit().putString("textureLodBias", choice).apply()
        publishGameEnvironment(context)
    }

    fun gameTextureFiltering(context: Context, scope: String): GameTextureFiltering {
        require(GameEnvironment.validScope(scope))
        return gameTextureFiltering(context)[scope] ?: GameTextureFiltering()
    }

    fun gameTextureFiltering(context: Context): Map<String, GameTextureFiltering> {
        val json = runCatching {
            JSONObject(prefs(context).getString("gameTextureFiltering", null) ?: "{}")
        }.getOrElse { JSONObject() }
        return buildMap {
            json.keys().forEach { scope ->
                if (!GameEnvironment.validScope(scope)) return@forEach
                val entry = json.optJSONObject(scope) ?: return@forEach
                val anisotropy = entry.optInt("anisotropy").takeIf {
                    entry.has("anisotropy") && it in TextureFiltering.ANISOTROPY
                }
                val lodBias = entry.optString("lodBias").takeIf {
                    entry.has("lodBias") && it in TextureFiltering.LOD_BIAS
                }
                if (anisotropy != null || lodBias != null) {
                    put(scope, GameTextureFiltering(anisotropy, lodBias))
                }
            }
        }
    }

    fun setGameTextureAnisotropy(context: Context, scope: String, value: Int?) {
        require(value == null || value in TextureFiltering.ANISOTROPY)
        updateGameTextureFiltering(context, scope) { it.copy(anisotropy = value) }
    }

    fun setGameTextureLodBias(context: Context, scope: String, choice: String?) {
        require(choice == null || choice in TextureFiltering.LOD_BIAS)
        updateGameTextureFiltering(context, scope) { it.copy(lodBias = choice) }
    }

    fun clearGameTextureFiltering(context: Context, scope: String) {
        require(GameEnvironment.validScope(scope))
        val choices = gameTextureFiltering(context).toMutableMap()
        if (choices.remove(scope) == null) return
        saveGameTextureFiltering(context, choices)
        publishGameEnvironment(context)
    }

    private fun updateGameTextureFiltering(
        context: Context,
        scope: String,
        change: (GameTextureFiltering) -> GameTextureFiltering,
    ) {
        require(GameEnvironment.validScope(scope))
        val choices = gameTextureFiltering(context).toMutableMap()
        val next = change(choices[scope] ?: GameTextureFiltering())
        if (next.anisotropy == null && next.lodBias == null) choices.remove(scope) else choices[scope] = next
        saveGameTextureFiltering(context, choices)
        publishGameEnvironment(context)
    }

    private fun saveGameTextureFiltering(context: Context, choices: Map<String, GameTextureFiltering>) {
        val json = JSONObject()
        choices.forEach { (id, choice) ->
            json.put(id, JSONObject().apply {
                choice.anisotropy?.let { put("anisotropy", it) }
                choice.lodBias?.let { put("lodBias", it) }
            })
        }
        prefs(context).edit().putString("gameTextureFiltering", json.toString()).apply()
    }

    private fun publishGameEnvironment(context: Context) {
        runCatching { GameEnvironmentStore.publish(context) }
            .onFailure { android.util.Log.e("GameEnvironment", "Could not update game environment", it) }
    }

    fun prefMode(mode: String): String = if (mode == SessionService.MODE_RUN) SessionService.MODE_STEAM else mode

    fun displayMode(context: Context, mode: String, program: String?): String =
        if (mode == SessionService.MODE_RUN && com.droiddeck.launcher.runtime.UserApps.launches(program) &&
            (resolutionChosen(context, SessionService.MODE_DESKTOP) || resolutionChosen(context, SessionService.MODE_DESKTOP, true))) SessionService.MODE_DESKTOP
        else prefMode(mode)

    fun showGlassesShortcut(context: Context): Boolean = prefs(context).getBoolean("showGlassesShortcut", true)

    fun setShowGlassesShortcut(context: Context, show: Boolean) {
        prefs(context).edit().putBoolean("showGlassesShortcut", show).apply()
    }

    fun pipAutoEnter(context: Context): Boolean = prefs(context).getBoolean("pipAutoEnter", true)

    fun setPipAutoEnter(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("pipAutoEnter", enabled).apply()
    }

    fun unfoldedControls(context: Context): Boolean = prefs(context).getBoolean("unfoldedControls", false)

    fun controlsBelowWanted(context: Context, mode: String, width: Int, height: Int, pip: Boolean = false): Boolean =
        SessionDisplay.unfoldedControlsWanted(
            enabled = unfoldedControls(context) && (!SessionDisplay.foldable(context) || controlsBelow(context).allows(width, height)),
            foldable = SessionDisplay.foldable(context),
            controllerConnected = controllerConnected(),
            keepWithController = unfoldedControlsWithController(context),
            gamepadAvailable = mode == SessionService.MODE_STEAM && builtinPad(context),
            pip = pip, width = width, height = height,
            smallestWidthDp = context.resources.configuration.smallestScreenWidthDp,
        )

    private fun controllerConnected(): Boolean =
        com.droiddeck.launcher.input.PadBridge.anyControllerConnected() ||
            com.droiddeck.launcher.input.SteamControllerBle.connected

    enum class ControlsBelow(val label: Int) {
        OFF(R.string.widgets_off), HALF_FOLDED(R.string.deck_controls_when_half_folded),
        LANDSCAPE(R.string.setup_orientation_landscape), ALWAYS(R.string.common_always);

        val whenFlat get() = this == LANDSCAPE || this == ALWAYS

        fun allows(width: Int, height: Int) = this == ALWAYS || this == LANDSCAPE && width > height
    }

    fun controlsBelow(context: Context): ControlsBelow = when {
        unfoldedControls(context) -> if (prefs(context).getBoolean("unfoldedControlsLandscape", false)) ControlsBelow.LANDSCAPE else ControlsBelow.ALWAYS
        prefs(context).getBoolean("halfFoldControls", true) -> ControlsBelow.HALF_FOLDED
        else -> ControlsBelow.OFF
    }

    fun setControlsBelow(context: Context, choice: ControlsBelow) {
        prefs(context).edit()
            .putBoolean("unfoldedControls", choice.whenFlat)
            .putBoolean("unfoldedControlsLandscape", choice == ControlsBelow.LANDSCAPE)
            .putBoolean("halfFoldControls", choice != ControlsBelow.OFF)
            .apply()
    }

    fun menuControls(context: Context): ControlsBelow =
        prefs(context).getString("menuControls", null)?.let { saved -> ControlsBelow.entries.firstOrNull { it.name == saved } }
            ?: ControlsBelow.HALF_FOLDED

    fun setMenuControls(context: Context, choice: ControlsBelow) {
        prefs(context).edit().putString("menuControls", choice.name).apply()
    }

    fun menuControlsWanted(context: Context): Boolean = menuControls(context) != ControlsBelow.OFF &&
        (unfoldedControlsWithController(context) || !controllerConnected())

    fun halfFoldControlsWanted(context: Context, mode: String, pip: Boolean): Boolean =
        controlsBelow(context) != ControlsBelow.OFF && !pip && mode == SessionService.MODE_STEAM && builtinPad(context) &&
            (unfoldedControlsWithController(context) || !controllerConnected())

    fun setUnfoldedControls(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("unfoldedControls", enabled).apply()
    }

    fun unfoldedControlsWithController(context: Context): Boolean =
        prefs(context).getBoolean("unfoldedControlsWithController", false)

    fun setUnfoldedControlsWithController(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean("unfoldedControlsWithController", enabled).apply()
    }

    const val SURFACE_STICK = "stick"
    const val SURFACE_TRACKPAD = "trackpad"

    fun gamepadSurface(context: Context, right: Boolean): String =
        prefs(context).getString(if (right) "gamepadRight" else "gamepadLeft", null)
            ?: if (right) SURFACE_TRACKPAD else SURFACE_STICK

    fun deckPanel(context: Context): com.droiddeck.launcher.input.DeckPanel =
        com.droiddeck.launcher.input.DeckPanel.from(prefs(context).getString("deckPanel", null))

    fun setDeckPanel(context: Context, panel: com.droiddeck.launcher.input.DeckPanel) {
        prefs(context).edit().putString("deckPanel", panel.id).apply()
    }

    fun suspendPolicy(context: Context, mode: String): String =
        prefs(context).getString("suspendPolicy.${prefMode(mode)}",
            if (mode == SessionService.MODE_STEAM) SUSPEND_NATIVE else SUSPEND_MANUAL)
            ?.let { if (it == LEGACY_SUSPEND_DOWNLOADS) SUSPEND_AUTO else it }
            ?.takeIf { it in setOf(SUSPEND_AUTO, SUSPEND_NATIVE, SUSPEND_MANUAL, SUSPEND_NEVER) }
            ?.let { if (mode != SessionService.MODE_STEAM && it == SUSPEND_NATIVE) SUSPEND_AUTO else it }
            ?: SUSPEND_MANUAL

    fun setSuspendPolicy(context: Context, mode: String, policy: String) {
        val normalized = policy.takeIf { it in setOf(SUSPEND_AUTO, SUSPEND_MANUAL, SUSPEND_NEVER) ||
            (it == SUSPEND_NATIVE && mode == SessionService.MODE_STEAM) }
            ?: SUSPEND_MANUAL
        val prefs = prefs(context)
        val key = "suspendPolicy.${prefMode(mode)}"
        prefs.edit().apply {
            if (mode == SessionService.MODE_STEAM && prefs.getString(key, null) == LEGACY_SUSPEND_DOWNLOADS) {
                putBoolean(STEAM_DOWNLOADS_IN_BACKGROUND, true)
            }
            putString(key, normalized)
        }.apply()
    }

    fun deckyZipWarningSeen(context: Context): Boolean = prefs(context).getBoolean(DECKY_ZIP_WARNING_SEEN, false)

    fun setDeckyZipWarningSeen(context: Context) {
        prefs(context).edit().putBoolean(DECKY_ZIP_WARNING_SEEN, true).apply()
    }

    fun lowStorageWarning(context: Context): Boolean = prefs(context).getBoolean(LOW_STORAGE_WARNING, true)

    fun setLowStorageWarning(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(LOW_STORAGE_WARNING, on).apply()
    }

    fun slowUsbWarningOff(context: Context): Boolean = prefs(context).getBoolean(SLOW_USB_WARNING_OFF, false)

    fun setSlowUsbWarningOff(context: Context) {
        prefs(context).edit().putBoolean(SLOW_USB_WARNING_OFF, true).apply()
    }

    fun slowUsbDismissed(context: Context): Set<String> = prefs(context).getStringSet(SLOW_USB_DISMISSED, null)?.toSet().orEmpty()

    fun setSlowUsbDismissed(context: Context, keys: Set<String>) {
        prefs(context).edit().putStringSet(SLOW_USB_DISMISSED, keys.toSet()).apply()
    }

    fun steamDownloadsInBackground(context: Context): Boolean {
        val prefs = prefs(context)
        return prefs.getBoolean(STEAM_DOWNLOADS_IN_BACKGROUND, false) ||
            prefs.getString("suspendPolicy.${SessionService.MODE_STEAM}", null) == LEGACY_SUSPEND_DOWNLOADS
    }

    fun setSteamDownloadsInBackground(context: Context, enabled: Boolean) {
        val prefs = prefs(context)
        val policyKey = "suspendPolicy.${SessionService.MODE_STEAM}"
        prefs.edit().apply {
            putBoolean(STEAM_DOWNLOADS_IN_BACKGROUND, enabled)
            if (prefs.getString(policyKey, null) == LEGACY_SUSPEND_DOWNLOADS) {
                putString(policyKey, SUSPEND_AUTO)
            }
        }.apply()
    }


    fun gameStorage(context: Context): String = prefs(context).getString("gameStorage", "") ?: ""

    const val GAME_STORAGE_OFF = "off"

    fun gameStorageLabel(context: Context): String = prefs(context).getString("gameStorageLabel", "SD Card") ?: "SD Card"

    fun setGameStorage(context: Context, path: String, label: String) {
        prefs(context).edit().putString("gameStorage", path).putString("gameStorageLabel", label).apply()
    }

    fun steamLibraries(context: Context): String = prefs(context).getString("steamLibraries", "") ?: ""

    fun setSteamLibraries(context: Context, json: String) {
        prefs(context).edit().putString("steamLibraries", json).apply()
    }

    fun steamLibraryNextId(context: Context): Int = prefs(context).getInt("steamLibraryNextId", 1)

    fun setSteamLibraryNextId(context: Context, id: Int) {
        prefs(context).edit().putInt("steamLibraryNextId", id).apply()
    }
}
