package com.droiddeck.launcher.session

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.runtime.NativeGuest
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.xbox.XboxManifest
import java.io.File

/**
 * Microsoft's original Xbox releases for PC run its emulator, which needs FEX and VKD3D-Proton builds with fixes of
 * their own (each off unless droiddeck-game-env turns it on for these games) and a newer DXVK than some Protons carry.
 * Each installed one gets them as its game components. A component the player chose for the game is never replaced;
 * one set here follows this list, so a newer build replaces it, and one the player cleared stays cleared.
 */
internal object XboxBackCompatComponents {
    private const val TAG = "XboxBackCompat"
    private const val PREFS = "xbox-backcompat-components"
    private const val EMULATOR_SWITCH = "WINE_SPECIAL_APC_INTERRUPT"
    private const val PLAYER = "player"

    internal data class Wanted(val comp: String, val file: String, val release: String)

    internal fun wanted(family: GpuInfo.Family?): List<Wanted> = listOf(
        Wanted("fex", "FEXCore-2611.1-xbox-bionic.wcp", ComponentsManager.DD_XBOX),
        Wanted("vkd3d", "vkd3d-proton-arm64ec-3.1-xbox-linux.wcp", "Vkd3d-proton-Linux"),
        Wanted("dxvk", if (family == GpuInfo.Family.A6XX) "dxvk-gplasync-3.2-a6xx-1-linux.wcp" else "dxvk-gplasync-3.2-1-linux.wcp",
            "Dxvk-gplasync-Linux"),
    )

    /** The file to set for one component of a game, or null to leave it as it is. */
    internal fun decide(current: String?, assigned: String?, wanted: String): String? = when {
        current == null && assigned == null -> wanted
        current != null && current == assigned && current != wanted -> wanted
        else -> null
    }

    internal fun emulatorProton(protons: List<ComponentsManager.Proton>): ComponentsManager.Proton? =
        protons.filter { !it.valve && ComponentsManager.bionicTool(it.dir.name) && passesSwitches(it.dir) }
            .maxWithOrNull { a, b -> ProtonExtras.compareVersions(a.dir.name, b.dir.name) }

    private fun passesSwitches(dir: File): Boolean =
        runCatching { File(dir, "bionic/launch.sh").readText() }.getOrNull()?.contains(EMULATOR_SWITCH) == true

    internal fun pickProton(context: Context, scope: String, wanted: ComponentsManager.Proton, marks: SharedPreferences): Boolean {
        val key = "$scope/proton"
        if (marks.contains(key) || ProtonDefault.playerRequested(context, scope)) return false
        val assigned = ProtonDefault.requestGameIfAbsent(context, scope, wanted)
        marks.edit().putString(key, if (assigned) wanted.dir.name else PLAYER).apply()
        return assigned
    }

    internal class Game(val scope: String, val title: String)

    internal fun installed(context: Context): List<Game> = StoreInstallRoot.gameFolders(context).mapNotNull { folder ->
        val sidecar = StoreGameSidecar.read(folder)?.takeIf { it.store == Store.XBOX && it.isInstalled } ?: return@mapNotNull null
        if (!XboxManifest.backCompat(folder)) return@mapNotNull null
        val appId = SessionPrefs.storedAddedGameAppId(context, folder.path) ?: return@mapNotNull null
        Game(appId.toString(), sidecar.title)
    }

    fun ensure(context: Context): String? {
        val games = installed(context)
        if (games.isEmpty()) return null
        val marks = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val wanted = wanted(runCatching { GpuInfo.detect().family }.getOrNull())
        val lines = mutableListOf<String>()
        for (game in games) {
            val current = ComponentsManager.gameComponents(context, game.scope)
            for (w in wanted) {
                val key = "${game.scope}/${w.comp}"
                val file = decide(current[w.comp], marks.getString(key, null), w.file) ?: continue
                val label = ComponentsManager.LABEL[w.comp]
                runCatching {
                    ComponentsManager.assignGameComponent(context, game.scope, w.comp, file, w.release, expected = current[w.comp]) {
                        marks.edit().putString(key, file).apply()
                    }
                }
                    .onSuccess { result ->
                        lines += when (result) {
                            ComponentsManager.Assigned.SET -> "${game.title}: $label ${file.removeSuffix(".wcp")}"
                            ComponentsManager.Assigned.NOT_LISTED -> "${game.title}: $file is not listed; $label unchanged"
                            ComponentsManager.Assigned.CHANGED -> "${game.title}: $label was chosen during the download; kept"
                        }
                    }
                    .onFailure { e ->
                        Log.w(TAG, "${game.title}: $file", e)
                        lines += "${game.title}: $label unchanged (${e.message ?: e.javaClass.simpleName})"
                    }
            }
        }
        val native = NativeGuest.enabled(context)
        val proton = if (native) emulatorProton(ComponentsManager.protons(context)) else null
        val missing = if (native) "no DroidDeck-Bionic with the original Xbox fixes is installed" else "DroidDeck-Bionic needs Run without proot"
        for (game in games) {
            if (proton == null) {
                if (ProtonDefault.gameChoice(context, game.scope) == null) lines += "${game.title}: $missing; Proton unchanged"
                continue
            }
            runCatching { pickProton(context, game.scope, proton, marks) }
                .onSuccess { if (it) lines += "${game.title}: Proton ${proton.dir.name}" }
                .onFailure { e ->
                    Log.w(TAG, "${game.title}: ${proton.dir.name}", e)
                    lines += "${game.title}: Proton unchanged (${e.message ?: e.javaClass.simpleName})"
                }
        }
        return lines.joinToString("; ").ifEmpty { null }
    }
}
