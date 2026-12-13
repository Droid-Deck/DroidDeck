package com.droiddeck.launcher.gameport.core.settings

// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/settings/UserSettings.kt

import android.content.Context
import com.droiddeck.launcher.gameport.core.model.AccentPresets
import com.droiddeck.launcher.gameport.core.model.AppLanguage
import com.droiddeck.launcher.gameport.core.model.ReturnMode
import com.droiddeck.launcher.gameport.core.model.CoverSize
import com.droiddeck.launcher.gameport.core.model.CoverSpacing
import com.droiddeck.launcher.gameport.core.model.DisplaySettings
import com.droiddeck.launcher.gameport.core.model.HoverAnimation
import com.droiddeck.launcher.gameport.core.model.NewRailSize
import com.droiddeck.launcher.gameport.core.model.PillSize
import com.droiddeck.launcher.gameport.core.model.LibrarySort
import com.droiddeck.launcher.gameport.core.model.ContinueScope
import com.droiddeck.launcher.gameport.core.model.SpeedUnit
import com.droiddeck.launcher.gameport.core.model.defaultSpeedUnit
import com.droiddeck.launcher.gameport.di.ApplicationContext
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Preferences the user can change; kept on the device, shared by every screen. */
@Singleton
class UserSettings @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val _speedUnit = MutableStateFlow(readSpeedUnit())

    val speedUnit: StateFlow<SpeedUnit> = _speedUnit.asStateFlow()

    fun setSpeedUnit(unit: SpeedUnit) {
        prefs.edit().putString(KEY_SPEED_UNIT, unit.name).apply()
        _speedUnit.value = unit
    }

    private val _freeMemoryBeforeLaunch = MutableStateFlow(prefs.getBoolean(KEY_FREE_MEMORY, true))

    /** Whether the apps running in the background are asked to close just before a game starts. On until the user turns it off. */
    val freeMemoryBeforeLaunch: StateFlow<Boolean> = _freeMemoryBeforeLaunch.asStateFlow()

    fun setFreeMemoryBeforeLaunch(free: Boolean) {
        prefs.edit().putBoolean(KEY_FREE_MEMORY, free).apply()
        _freeMemoryBeforeLaunch.value = free
    }

    private val _countPlaytimeOnSteam = MutableStateFlow(prefs.getBoolean(KEY_COUNT_PLAYTIME, true))

    /** Whether Steam is told a game is being played, so its time counts on the account; Steam allows one game at a time per account. */
    val countPlaytimeOnSteam: StateFlow<Boolean> = _countPlaytimeOnSteam.asStateFlow()

    fun setCountPlaytimeOnSteam(count: Boolean) {
        prefs.edit().putBoolean(KEY_COUNT_PLAYTIME, count).apply()
        _countPlaytimeOnSteam.value = count
    }

    private val _sendAchievementsToSteam = MutableStateFlow(prefs.getBoolean(KEY_SEND_ACHIEVEMENTS, true))

    /**
     * Whether the achievements a game unlocks are added to the Steam account. On by default, as the player expects the achievements of a
     * game played here to count on Steam; it writes to the account, and GamePort cannot take an achievement back, so it can be turned off.
     */
    val sendAchievementsToSteam: StateFlow<Boolean> = _sendAchievementsToSteam.asStateFlow()

    fun setSendAchievementsToSteam(send: Boolean) {
        prefs.edit().putBoolean(KEY_SEND_ACHIEVEMENTS, send).apply()
        _sendAchievementsToSteam.value = send
    }

    private val _whatsNewSeen = MutableStateFlow(prefs.getInt(KEY_WHATS_NEW_SEEN, 0))

    /** The version code of the newest GamePort whose news the player validated, 0 before any. */
    val whatsNewSeen: StateFlow<Int> = _whatsNewSeen.asStateFlow()

    fun markWhatsNewSeen(versionCode: Int) {
        prefs.edit().putInt(KEY_WHATS_NEW_SEEN, versionCode).apply()
        _whatsNewSeen.value = versionCode
    }

    private val _expansionNoticeSeen = MutableStateFlow(prefs.getBoolean(KEY_EXPANSION_NOTICE_SEEN, false))

    /** Whether the window about games that may be missing their large files was understood: it is shown once, then each game's page keeps the notice. */
    val expansionNoticeSeen: StateFlow<Boolean> = _expansionNoticeSeen.asStateFlow()

    fun markExpansionNoticeSeen() {
        prefs.edit().putBoolean(KEY_EXPANSION_NOTICE_SEEN, true).apply()
        _expansionNoticeSeen.value = true
    }

    private val _homeTourSeen = MutableStateFlow(prefs.getBoolean(KEY_HOME_TOUR_SEEN, false))

    /** Whether the complete guided tour was started once, so it opens by itself only the first time. */
    val homeTourSeen: StateFlow<Boolean> = _homeTourSeen.asStateFlow()

    fun markHomeTourSeen() {
        prefs.edit().putBoolean(KEY_HOME_TOUR_SEEN, true).apply()
        _homeTourSeen.value = true
    }

    /** Whether the first run after the tours appeared has been told apart from a first install; see [TourController.decideFirstRun]. */
    var tourDecided: Boolean
        get() = prefs.getBoolean(KEY_TOUR_DECIDED, false)
        set(value) = prefs.edit().putBoolean(KEY_TOUR_DECIDED, value).apply()

    // Before this setting, a switch ("return_to_gameport") said whether a game started by GamePort opens it again: that is kept.
    private val _returnMode = MutableStateFlow(
        ReturnMode.ofId(prefs.getString(KEY_RETURN_MODE, null)) ?: if (prefs.getBoolean(KEY_RETURN, true)) ReturnMode.APP else ReturnMode.NEVER,
    )

    /** For which games GamePort opens again when the game closes (Horizon would otherwise leave the player on its home). */
    val returnMode: StateFlow<ReturnMode> = _returnMode.asStateFlow()

    fun setReturnMode(mode: ReturnMode) {
        prefs.edit().putString(KEY_RETURN_MODE, mode.id).apply()
        _returnMode.value = mode
    }

    private val _updateCheckHours = MutableStateFlow(prefs.getInt(KEY_UPDATE_HOURS, DEFAULT_UPDATE_HOURS))

    /** Hours between two looks for a newer GamePort when it opens; 0 means never. Nothing is installed without a tap. */
    val updateCheckHours: StateFlow<Int> = _updateCheckHours.asStateFlow()

    fun setUpdateCheckHours(hours: Int) {
        prefs.edit().putInt(KEY_UPDATE_HOURS, hours).apply()
        _updateCheckHours.value = hours
    }

    private val _downloadsAtOnce = MutableStateFlow(prefs.getInt(KEY_DOWNLOADS_AT_ONCE, DEFAULT_DOWNLOADS_AT_ONCE).coerceIn(MIN_DOWNLOADS_AT_ONCE, MAX_DOWNLOADS_AT_ONCE))

    /** How many games download at the same time, from [MIN_DOWNLOADS_AT_ONCE] to [MAX_DOWNLOADS_AT_ONCE]; the others wait their turn. Installs always go one after the other. */
    val downloadsAtOnce: StateFlow<Int> = _downloadsAtOnce.asStateFlow()

    fun setDownloadsAtOnce(count: Int) {
        val kept = count.coerceIn(MIN_DOWNLOADS_AT_ONCE, MAX_DOWNLOADS_AT_ONCE)
        prefs.edit().putInt(KEY_DOWNLOADS_AT_ONCE, kept).apply()
        _downloadsAtOnce.value = kept
    }

    private val _display = MutableStateFlow(readDisplay())

    /** How the app looks and what the library shows. */
    val display: StateFlow<DisplaySettings> = _display.asStateFlow()

    fun updateDisplay(change: (DisplaySettings) -> DisplaySettings) {
        val updated = change(_display.value)
        prefs.edit()
            .putBoolean(KEY_BACKDROP, updated.backdrop)
            .putInt(KEY_BACKDROP_STRENGTH, updated.backdropStrength)
            .putInt(KEY_GAME_ARTWORK, updated.gameArtworkHeight)
            .putBoolean(KEY_COVER_TITLES, updated.coverTitles)
            .putString(KEY_COVER_SIZE, updated.coverSize.name)
            .putString(KEY_COVER_SPACING, updated.coverSpacing.name)
            .putString(KEY_HOVER, updated.hoverAnimation.name)
            .putLong(KEY_ACCENT, updated.accent)
            .putBoolean(KEY_HERO, updated.heroBanner)
            .putString(KEY_PILL_SIZE, updated.pillSize.name)
            .putString(KEY_NEW_RAIL_SIZE, updated.newRailSize.name)
            .putLong(KEY_GRADIENT_START, updated.gradientStart)
            .putLong(KEY_GRADIENT_END, updated.gradientEnd)
            .putString(KEY_CONTINUE_SCOPE, updated.continueScope.name)
            .putBoolean(KEY_CONTINUE, updated.showContinue)
            .putBoolean(KEY_FAVORITES, updated.showFavorites)
            .putBoolean(KEY_HIDE_UNINSTALLED, updated.hideUninstalled)
            .putString(KEY_SORT, updated.sort.name)
            .apply()
        _display.update { updated }
    }

    private val _language = MutableStateFlow(AppLanguage.ofTag(prefs.getString(KEY_LANGUAGE, null)))

    /** The language of the app's texts; [AppLanguage.AUTO] follows the device. Applied when a screen is created ([AppLocale]). */
    val language: StateFlow<AppLanguage> = _language.asStateFlow()

    fun setLanguage(language: AppLanguage) {
        prefs.edit().putString(KEY_LANGUAGE, language.tag).apply()
        _language.value = language
    }

    private fun readDisplay(): DisplaySettings {
        val defaults = DisplaySettings()
        return DisplaySettings(
            backdrop = prefs.getBoolean(KEY_BACKDROP, defaults.backdrop),
            backdropStrength = prefs.getInt(KEY_BACKDROP_STRENGTH, defaults.backdropStrength).coerceIn(0, 100),
            gameArtworkHeight = prefs.getInt(KEY_GAME_ARTWORK, defaults.gameArtworkHeight).coerceIn(0, 100),
            coverTitles = prefs.getBoolean(KEY_COVER_TITLES, defaults.coverTitles),
            coverSize = enumOf(KEY_COVER_SIZE, defaults.coverSize),
            coverSpacing = enumOf(KEY_COVER_SPACING, defaults.coverSpacing),
            hoverAnimation = enumOf(KEY_HOVER, defaults.hoverAnimation),
            accent = runCatching { prefs.getLong(KEY_ACCENT, defaults.accent) }.getOrDefault(defaults.accent),
            heroBanner = prefs.getBoolean(KEY_HERO, defaults.heroBanner),
            pillSize = enumOf(KEY_PILL_SIZE, defaults.pillSize),
            newRailSize = enumOf(KEY_NEW_RAIL_SIZE, defaults.newRailSize),
            gradientStart = runCatching { prefs.getLong(KEY_GRADIENT_START, defaults.gradientStart) }.getOrDefault(defaults.gradientStart),
            gradientEnd = runCatching { prefs.getLong(KEY_GRADIENT_END, defaults.gradientEnd) }.getOrDefault(defaults.gradientEnd),
            continueScope = enumOf(KEY_CONTINUE_SCOPE, defaults.continueScope),
            showContinue = prefs.getBoolean(KEY_CONTINUE, defaults.showContinue),
            showFavorites = prefs.getBoolean(KEY_FAVORITES, defaults.showFavorites),
            hideUninstalled = prefs.getBoolean(KEY_HIDE_UNINSTALLED, defaults.hideUninstalled),
            sort = enumOf(KEY_SORT, defaults.sort),
        )
    }

    private inline fun <reified E : Enum<E>> enumOf(key: String, default: E): E =
        runCatching { enumValueOf<E>(prefs.getString(key, null).orEmpty()) }.getOrDefault(default)

    private fun readSpeedUnit(): SpeedUnit =
        runCatching { SpeedUnit.valueOf(prefs.getString(KEY_SPEED_UNIT, null).orEmpty()) }
            .getOrDefault(defaultSpeedUnit(Locale.getDefault().toLanguageTag()))

    internal companion object {
        const val PREFS = "gameport_settings"
        const val KEY_SPEED_UNIT = "speed_unit"
        const val KEY_LANGUAGE = "language"
        const val KEY_UPDATE_HOURS = "update_check_hours"
        const val DEFAULT_UPDATE_HOURS = 4
        const val KEY_DOWNLOADS_AT_ONCE = "downloads_at_once"
        const val DEFAULT_DOWNLOADS_AT_ONCE = 2
        const val MIN_DOWNLOADS_AT_ONCE = 1
        const val MAX_DOWNLOADS_AT_ONCE = 10
        const val KEY_RETURN = "return_to_gameport"
        const val KEY_RETURN_MODE = "return_mode"
        const val KEY_COUNT_PLAYTIME = "count_playtime_on_steam"
        const val KEY_FREE_MEMORY = "free_memory_before_launch"
        const val KEY_SEND_ACHIEVEMENTS = "send_achievements_to_steam"
        const val KEY_WHATS_NEW_SEEN = "whats_new_seen"
        const val KEY_BACKDROP = "library_backdrop"
        const val KEY_BACKDROP_STRENGTH = "backdrop_strength"
        const val KEY_GAME_ARTWORK = "game_artwork_height"
        const val KEY_COVER_TITLES = "cover_titles"
        const val KEY_COVER_SIZE = "cover_size"
        const val KEY_COVER_SPACING = "cover_spacing"
        const val KEY_HOVER = "hover_animation"
        const val KEY_ACCENT = "accent_argb"
        const val KEY_HERO = "hero_title"
        const val KEY_PILL_SIZE = "pill_size"
        const val KEY_NEW_RAIL_SIZE = "new_rail_size"
        const val KEY_GRADIENT_START = "gradient_start"
        const val KEY_GRADIENT_END = "gradient_end"
        const val KEY_CONTINUE_SCOPE = "continue_scope"
        const val KEY_CONTINUE = "home_continue"
        const val KEY_FAVORITES = "home_favorites"
        const val KEY_HIDE_UNINSTALLED = "hide_uninstalled"
        const val KEY_SORT = "library_sort"
        const val KEY_TOUR_DECIDED = "tour_decided"
        const val KEY_EXPANSION_NOTICE_SEEN = "expansion_notice_seen"
        const val KEY_HOME_TOUR_SEEN = "home_tour_seen"
    }
}
