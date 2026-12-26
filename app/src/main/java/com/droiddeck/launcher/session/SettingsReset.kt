package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.core.DownloadSource
import com.droiddeck.launcher.core.GameEnvironment
import com.droiddeck.launcher.input.ControllerPrefs
import com.droiddeck.launcher.input.InputProfiles
import com.droiddeck.launcher.runtime.DesktopCompositor
import com.droiddeck.launcher.runtime.LinuxRuntime

object SettingsReset {
    private const val TAG = "SettingsReset"

    internal val SESSION_KEYS = setOf(
        "orientation", "launcherFullscreen", "launcherFullscreenMode", "launcherTabLayout", "sessionFullscreenMode", "launcherFrost", "frostWallpaper", "frostCards", "frostTransparency", "frostCardTransparency", "controllerHaptics", "animations", "lowStorageWarning", "discordPresence", "theme", "runSteamAtStartup", "startupSession", "addedGamesArt",
        "drawerWidthDp", "dualScreenMode", "dualScreenSessionMode", "dualScreenLauncher", "dualScreenSessionControls", "androidTextFieldKeyboard",
        "soundtracksIngame", "gameStoresSpeedTier", "gameStoresParallel", "storesOpenTab", "storesShowMature",
        "storesInstallLanguage",
        "hud", "hudDeck", "hudFps", "hudBattery", "hudGraph", "hudColor", "hudOpacity", "__KEEP_droidDeckHud__", "__KEEP_droidDeckHudPos__", "backHold", "dockedMenuController", "backActionsInverted", "backDoubleTapMs", "touch", "pen", "penButton", "penPalm", "osc", "shape", "steamController",
        "gamepadLeft", "gamepadRight", "pipAutoEnter", "unfoldedControls", "unfoldedControlsWithController",
        "stretch16x9", "avoidNotch", "picturePosition", "picturePosition.portrait", "picturePosition.landscape", "integerScaling", "railLabels", "developerTools", "navTabOrder", "navTabShelved", "navTabHidden", "moreTabRows", "drawerPageOrder", "drawerPageHidden", "drawerSections", "pcKeyboardSize", "pcKeyboardOpacity", "pcKeyboardHiddenKeys", "desktopKeyboard",
        "gpuDriverMode", "androidDriver", "linuxDriver", "linuxDriver.steam", "linuxDriver.desktop",
        "tuSysmem", "glThread", "noGlError", "zinkLazy", "mangoapp", "gpuClockPin", "gamescopeRealtime", "producerAcquireFences", "paceCores", "steamSleep", "graphicsMemoryLimitMb",
        "directAudio", "mic", "wifiDiscovery", "clientCpusOverride", "clientCpus", "gameCpus",
        "noXalia", "fastSync", "fsyncFirst", "syncFallback", "prootNoSeccomp", "prootFastPath", "nativeUserland", "cursorComposite", "mountSharedStorage",
        "guestHostname", "fexPreset", "forceSsbs", "logs", "gameDebugLogsEnabled", "enhancedDiagnosticsNext", "storageDiagnostics", "buildWatermark",
        "upscaler", "upscaleSharpness", "upscaleFrameGenOrder", "screenEffects", "blackFrameInsertion", "textureAnisotropy", "textureLodBias",
        "adaptiveSuspendDelaySeconds", "adaptiveSuspendOnLowMemory",
        "steamDownloadsInBackground", "diskSpill", "steam_offline_mode", "steam_offline", "steam_offline_auto", "steam_offline_by_network", "bootMovie", "bootMovieSound", "bootMovieVolume", "bootMovieSeconds", "skipBootMovie",
        "bootMovieApplyNext", "bootMovieSteamSeen", "bootMovieShuffle",
        "questDefaultsV1", "telemetryAuto", "telemetryOff", "statsStrip", "statsHud", "bottomHud", "bottomStripMetrics", "bottomStripTabs", "statsDash", "statsSpeedUnit",
    )

    internal val SESSION_PREFIXES = listOf(
        "resolutionCap.", "displayResolution.", "customRes.", "hdr.", "fpsLimit.", "performanceMode.", "suspendPolicy.", "componentMode.",
    )

    private val STEAM_TOUCH_KEYS = listOf("feedback", "autoFade", "gyro", "shake")

    internal fun isSessionSetting(key: String) = key in SESSION_KEYS || SESSION_PREFIXES.any { key.startsWith(it) }

    fun resetAll(context: Context, gameProfiles: Boolean, gameScopes: Collection<String> = emptyList()): Boolean {
        if (!SessionPrefs.setGameDebugLogsEnabled(context, false)) return false
        var ok = true
        val session = context.getSharedPreferences("session", Context.MODE_PRIVATE)
        session.edit().apply { session.all.keys.filter { isSessionSetting(it) }.forEach { remove(it) } }.commit()
        SessionService.suspendPolicyChanged(context)
        BuildWatermarkSetting.setEnabled(context, true)
        com.droiddeck.launcher.power.GameSpaceFan.setEnabled(context, true)
        ControllerPrefs.resetAll(context)
        InputProfiles.resetAll(context)
        context.getSharedPreferences("app-ui", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("frame_gen", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("steam_touch", Context.MODE_PRIVATE).edit()
            .apply { STEAM_TOUCH_KEYS.forEach { remove(it) } }.commit()
        DownloadSource.reset(context)
        com.droiddeck.launcher.storage.StorageState.setKeepGameFiles(context, true)
        com.droiddeck.launcher.core.RedmagicPerformance.reset(context, gameProfiles)
        com.droiddeck.launcher.agent.AgentAccess.setCommandsEnabled(context, false)

        if (gameProfiles) {
            val scopes = (gameScopes + runCatching { GameEnvironmentStore.read(context).games.keys }.getOrDefault(emptySet()) +
                SessionPrefs.gameTextureFiltering(context).keys)
                .filter { it.isNotEmpty() && GameEnvironment.validScope(it) }.toSet()
            scopes.forEach { scope ->
                runCatching { GameProfileManager.reset(context, scope) }
                    .onFailure { ok = false; Log.w(TAG, "Could not reset the profile of $scope", it) }
            }
            session.edit().remove("gameTextureFiltering").commit()
            runCatching { GameEnvironmentStore.save(context, GameEnvironmentStore.read(context).copy(shared = emptyMap())) }
                .onFailure { ok = false; Log.w(TAG, "Could not clear the Default profile's environment", it) }
        }

        QuestExperimental.initialize(context)
        runCatching { OfflineMode.setMode(context, OfflineMode.Mode.AUTO) }
            .onFailure { ok = false; Log.w(TAG, "Could not reset offline mode", it) }
        if (DesktopCompositor.installed(context) && !DesktopCompositor.setForceSoftware(context, false)) {
            ok = false
            Log.w(TAG, "Could not put the desktop compositor back")
        }
        runCatching { GameEnvironmentStore.publish(context) }
            .onFailure { ok = false; Log.w(TAG, "Could not update game environment", it) }
        Log.i(TAG, "settings reset (game profiles: $gameProfiles, ok: $ok)")
        return ok
    }
}
