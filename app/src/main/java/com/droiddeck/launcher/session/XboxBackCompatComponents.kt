package com.droiddeck.launcher.session

import android.content.Context
import android.util.Log
import com.droiddeck.launcher.gpu.GpuInfo
import com.droiddeck.launcher.stores.Store
import com.droiddeck.launcher.stores.StoreGameSidecar
import com.droiddeck.launcher.stores.StoreInstallRoot
import com.droiddeck.launcher.stores.xbox.XboxManifest

/**
 * Microsoft's original Xbox releases for PC run its emulator, which needs FEX and VKD3D-Proton builds with fixes of
 * their own (each off unless droiddeck-game-env turns it on for these games) and a newer DXVK than some Protons carry.
 * Each installed one gets them as its game components. A component the player chose for the game is never replaced;
 * one set here follows this list, so a newer build replaces it, and one the player cleared stays cleared.
 */
internal object XboxBackCompatComponents {
    private const val TAG = "XboxBackCompat"
    private const val PREFS = "xbox-backcompat-components"

    internal data class Wanted(val comp: String, val file: String, val release: String)

    internal fun wanted(family: GpuInfo.Family?): List<Wanted> = listOf(
        Wanted("fex", "FEXCore-2611.1-xbox-bionic.wcp", ComponentsManager.DD_XBOX),
        Wanted("vkd3d", "vkd3d-proton-arm64ec-3.1-xbox-linux.wcp", "Vkd3d-proton-Linux"),
        Wanted("dxvk", if (family == GpuInfo.Family.A6XX) "dxvk-gplasync-3.2-a6xx-1-linux.wcp" else "dxvk-gplasync-3.2-1-linux.wcp",
            "Dxvk-gplasync-Linux"),
    )

    internal fun fixedPackage(comp: String, file: String, release: String): Boolean =
        listOf(GpuInfo.Family.A6XX, null).any { family -> wanted(family).any { it.comp == comp && it.file == file && it.release == release } }

    /** The file to set for one component of a game, or null to leave it as it is. */
    internal fun decide(current: String?, assigned: String?, wanted: String): String? = when {
        current == null && assigned == null -> wanted
        current != null && current == assigned && current != wanted -> wanted
        else -> null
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
        return lines.joinToString("; ").ifEmpty { null }
    }
}
