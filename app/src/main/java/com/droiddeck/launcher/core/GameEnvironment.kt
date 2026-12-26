package com.droiddeck.launcher.core

import com.droiddeck.launcher.session.DesktopLocale
import com.droiddeck.launcher.session.SessionPrefs
import java.util.Locale

object GameEnvironment {
    data class Config(
        val shared: Map<String, String?> = emptyMap(),
        val games: Map<String, Map<String, String?>> = emptyMap(),
    ) {
        fun entries(scope: String) = if (scope.isEmpty()) shared else games[scope].orEmpty()

        fun withEntries(scope: String, entries: Map<String, String?>): Config =
            if (scope.isEmpty()) copy(shared = entries.toMap())
            else copy(games = if (entries.isEmpty()) games - scope else games + (scope to entries.toMap()))
    }

    private val namePattern = Regex("[A-Za-z_][A-Za-z0-9_]*")
    private val unused = setOf(
        "WINENTSYNC", "WINE_FAST_YIELD", "WINE_DO_NOT_CREATE_DXGI_DEVICE_MANAGER",
        "WINE_NEW_MEDIASOURCE", "WRAPPER_MAX_IMAGE_COUNT", "WRAPPER_DMAHEAP_CACHED",
        "ALSA_LATENCY_MS", "ALSA_VOLUME", "ALSA_BASS_BOOST", "ALSA_PERFORMANCE_MODE",
        "DXVK_ASYNC", "DXVK_GPLASYNCCACHE",
    )

    fun validName(name: String) = namePattern.matches(name)
    fun currentName(name: String) = if (name.startsWith("BL_")) "DD_" + name.removePrefix("BL_") else name
    fun supported(name: String) = name !in unused && !name.startsWith("BOX64_") && !name.startsWith("BOX86_")
    fun validValue(value: String) = '\u0000' !in value && value.length <= 8192
    fun validScope(scope: String) = scope.isEmpty() || (Regex("[1-9][0-9]*").matches(scope) && scope.toLongOrNull()?.let { it in 1..4294967295L } == true)

    fun defaults(preset: String, forceSsbs: Boolean = false): Map<String, String?> = linkedMapOf<String, String?>(
        "MESA_SHADER_CACHE_DISABLE" to "false",
        "DROIDDECK_ANTICHEAT_OFFLINE" to "1",
        "DOTNET_GCRegionRange" to "800000000",
        "DOTNET_EnableWriteXorExecute" to "0",
    ).apply {
        FexPreset.env(preset).forEach { put(it.substringBefore('='), it.substringAfter('=')) }
        if (forceSsbs) put(FORCE_SSBS, "1")
    }

    const val FORCE_SSBS = "DROIDDECK_FORCE_SSBS"

    const val NO_STEAM = "DROIDDECK_NO_STEAM"

    fun gameNoSteam(config: Config, scope: String): Boolean =
        scope.isNotEmpty() && config.games[scope]?.get(NO_STEAM)?.lowercase() in setOf("1", "on", "true", "yes")

    fun withGameNoSteam(config: Config, scope: String, on: Boolean): Config {
        require(scope.isNotEmpty() && validScope(scope))
        return withScopeValue(config, scope, NO_STEAM, if (on) "1" else null)
    }

    /** dd-directcontroller on DroidDeck-Bionic: "0" starts the game in pass-through (Wine's own xinput); unset = the pad state. */
    const val DIRECT_CONTROLLER = "DD_DIRECTCONTROLLER"

    fun gameDirectController(config: Config, scope: String): Boolean =
        scope.isEmpty() || config.games[scope]?.get(DIRECT_CONTROLLER) != "0"

    fun withGameDirectController(config: Config, scope: String, on: Boolean): Config {
        require(scope.isNotEmpty() && validScope(scope))
        return withScopeValue(config, scope, DIRECT_CONTROLLER, if (on) null else "0")
    }

    const val GAME_RESOLUTION = "DROIDDECK_GAME_RESOLUTION"

    fun gameResolution(config: Config, scope: String): GameResolution.Choice? =
        if (scope.isEmpty()) null else GameResolution.parse(config.games[scope]?.get(GAME_RESOLUTION))

    fun withGameResolution(config: Config, scope: String, choice: GameResolution.Choice?): Config {
        require(scope.isNotEmpty() && validScope(scope))
        return withScopeValue(config, scope, GAME_RESOLUTION, choice?.let(GameResolution::format))
    }

    const val LOCALE = "DROIDDECK_LOCALE"

    val locales: List<String> = AppLanguage.supported
        .map { DesktopLocale.lang(Locale.forLanguageTag(it)) }
        .distinct()

    fun localeName(tag: String): String? = AppLanguage.supported
        .firstOrNull { DesktopLocale.lang(Locale.forLanguageTag(it)) == tag }
        ?.let(AppLanguage::nativeName)

    fun gameLocale(config: Config, scope: String): String? =
        scope.takeIf { it.isNotEmpty() }?.let { config.games[it]?.get(LOCALE) }?.takeIf { it.isNotEmpty() }

    fun withGameLocale(config: Config, scope: String, locale: String?): Config {
        require(scope.isNotEmpty() && validScope(scope))
        require(locale == null || locale in locales)
        return withScopeValue(config, scope, LOCALE, locale)
    }

    fun effective(config: Config, preset: String, scope: String, forceSsbs: Boolean = false): Map<String, String?> =
        defaults(preset, forceSsbs) + config.shared + if (scope.isEmpty()) emptyMap() else knownGames[scope].orEmpty() + config.games[scope].orEmpty()

    /**
     * What some Steam games need here whatever the shared settings say; the game's own settings still win.
     * GTA III dies at 0042A703 when a new game starts with FEX's reduced x87 precision, as the Rockstar store copy does.
     * Blasphemous never leaves its title screen with FEX's Mono hacks: they stop FEX seeing Mono reuse a freed delegate
     * wrapper's code, so FEX runs the stale wrapper and calls Rewired's window hook without its object.
     * Mewgenics (via Zink GL 3.3) requires VK_EXT_vertex_attribute_divisor; Mali/Venus lacks it, so opt into clamping divisors != 1 to 1.
     */
    val knownGames: Map<String, Map<String, String?>> = mapOf(
        "12100" to mapOf("FEX_X87REDUCEDPRECISION" to "0"),
        "15100" to mapOf("FEX_X87REDUCEDPRECISION" to "0"),
        "774361" to mapOf("FEX_MONOHACKS" to "0"),
        "686060" to mapOf("DROIDDECK_MALI_COMPAT_CLAMP_DIVISOR" to "1"),
    )

    /** [config] with [knownGames] folded under each game's own settings, for the guest to read. */
    fun withKnownGames(config: Config): Config =
        config.copy(games = config.games + knownGames.mapValues { (scope, known) -> known + config.games[scope].orEmpty() })

    fun hasOverride(config: Config, scope: String, name: String): Boolean =
        scope.isNotEmpty() && config.entries(scope).containsKey(name)

    fun withScopeValue(config: Config, scope: String, name: String, value: String?): Config {
        require(scope.isEmpty() || validScope(scope))
        val entries = config.entries(scope).toMutableMap()
        if (value == null) entries.remove(name) else entries[name] = value
        return config.withEntries(scope, entries)
    }

    fun gameFexPreset(config: Config, scope: String): String? {
        require(scope.isNotEmpty() && validScope(scope))
        val entries = config.games[scope].orEmpty()
        if (FexPreset.environmentKeys.none(entries::containsKey)) return null
        return FexPreset.all.firstOrNull { preset ->
            val expected = presetFor(scope, preset.id)
            FexPreset.environmentKeys.all { key -> entries.containsKey(key) && entries[key] == expected[key] }
        }?.id ?: CUSTOM_FEX_PRESET
    }

    fun withGameFexPreset(config: Config, scope: String, preset: String?): Config {
        require(scope.isNotEmpty() && validScope(scope))
        require(preset == null || FexPreset.all.any { it.id == preset })
        val entries = config.entries(scope).filterKeys { it !in FexPreset.environmentKeys }.toMutableMap()
        if (preset != null) {
            val values = presetFor(scope, preset)
            FexPreset.environmentKeys.forEach { key -> entries[key] = values[key] }
        }
        return config.withEntries(scope, entries)
    }

    /** A FEX preset as a game gets it: picking one never undoes a fix the game is known to need. */
    private fun presetFor(scope: String, preset: String): Map<String, String?> =
        FexPreset.environment(preset) + knownGames[scope].orEmpty().filterKeys { it in FexPreset.environmentKeys }

    const val CUSTOM_FEX_PRESET = "__custom__"

    val syncBackends = listOf(SessionPrefs.SYNC_NTSYNC, SessionPrefs.SYNC_FSYNC, SessionPrefs.SYNC_ESYNC, SessionPrefs.SYNC_WINESERVER)

    val syncKeys = listOf("DD_SYNC", "DD_FSYNC_FIRST", "DD_SYNC_FALLBACK", "PROTON_NO_ESYNC", "PROTON_NO_FSYNC", "PROTON_NO_NTSYNC", "WINEESYNC")

    fun syncEnvironment(backend: String): Map<String, String> {
        require(backend in syncBackends) { "unknown sync $backend" }
        return buildMap {
            put("DD_SYNC", if (backend == SessionPrefs.SYNC_NTSYNC) "1" else "0")
            put("DD_FSYNC_FIRST", if (backend == SessionPrefs.SYNC_FSYNC) "1" else "0")
            put("DD_SYNC_FALLBACK", if (backend == SessionPrefs.SYNC_WINESERVER) "0" else "1")
            if (backend == SessionPrefs.SYNC_FSYNC) put("PROTON_NO_ESYNC", "1")
        }
    }

    fun gameSync(config: Config, scope: String): String? {
        require(scope.isNotEmpty() && validScope(scope))
        val entries = config.games[scope].orEmpty().filterKeys { it in syncKeys }
        if (entries.isEmpty()) return null
        return syncBackends.firstOrNull { entries == syncEnvironment(it) } ?: CUSTOM_SYNC
    }

    fun withGameSync(config: Config, scope: String, backend: String?): Config {
        require(scope.isNotEmpty() && validScope(scope))
        val entries = config.entries(scope).filterKeys { it !in syncKeys }.toMutableMap()
        if (backend != null) entries += syncEnvironment(backend)
        return config.withEntries(scope, entries)
    }

    const val CUSTOM_SYNC = "__custom__"
}
