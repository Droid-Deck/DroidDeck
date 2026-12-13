// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/SteamFrameExtensionsPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.takeEach
import com.droiddeck.launcher.gameport.patch.json.takeNodes
import com.droiddeck.launcher.gameport.patch.json.takeNodesEach
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject

/**
 * Offers the Steam Frame's controller extensions to a game built with Valve's Unreal plugin for the Steam Frame, through the manifest of GamePort's OpenXR layer
 * ([XrLayerPatch], which this patch follows and whose manifest it rewrites).
 *
 * Why: the engine's input plugin skips every key of the Frame's d-pad (FrameController_*_DPad*) unless XR_EXT_dpad_binding is among the extensions it enabled, and Valve's plugin
 * only asks for that extension, and for XR_VALVE_frame_controller_interaction, as optional ones, which Unreal drops when the runtime lacks them (a Quest's and a Pico's). The actions
 * only those keys feed then have no binding, and the engine never reads them (Red Matter 2's two arrow buttons, which its tutorial waits for). The layer offers the two names and does
 * not pass them on to a runtime that lacks them (they hold no function; see the layer).
 *
 * Cases (game x device -> what the manifest offers). The device is not one of them: what the engine does without the extensions is the game's, the same on any headset whose runtime lacks them.
 * | game                                                         | device                | offered                                                                  |
 * |--------------------------------------------------------------|-----------------------|--------------------------------------------------------------------------|
 * | Unreal game with Valve's plugin in its engine library        | any headset           | the two names (the layer drops them before a runtime that lacks them)    |
 * | Unreal game without the plugin, Unity game, any other        | any                   | nothing, the manifest stays the one of [XrLayerPatch]                    |
 * | flat game, or the layer was not added to the game            | any                   | nothing is done                                                          |
 * A runtime that already offers a name gets it passed on as it is. A second patch of an already patched game starts again from [XrLayerPatch]'s manifest, so the result is the same.
 * The patch can be left out of a patch list (the debug receiver's `--es without steam_frame_extensions`), to tell what a game owes to it.
 *
 * The engine library is the only one scanned (its name starts with libUE or libUnreal): the plugin's module name is written there, and a library of 200 MB is read once, in blocks.
 */
object SteamFrameExtensionsPatch : ApkPatch {
    override val id = "steam_frame_extensions"
    override val recommended = true
    override val locked = false

    /** What a game's libraries say about Valve's Unreal plugin for the Steam Frame: its module's name, written in the engine library that carries it. */
    internal val STEAM_FRAME_PLUGIN_MARK: ByteArray = "SteamFrameOpenXRExtension".toByteArray(Charsets.US_ASCII)

    private const val SCAN_BLOCK = 1 shl 20

    /** True when [input] holds [needle] anywhere, read once in blocks so that a library of hundreds of megabytes is never held in memory. */
    internal fun streamContains(input: java.io.InputStream, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        val block = ByteArray(SCAN_BLOCK)
        var kept = 0
        while (true) {
            val read = input.read(block, kept, block.size - kept)
            if (read < 0) return false
            val length = kept + read
            for (start in 0..length - needle.size) {
                var i = 0
                while (i < needle.size && block[start + i] == needle[i]) i++
                if (i == needle.size) return true
            }
            // Keep the end of the block, which may hold the start of the needle, in front of the next one.
            kept = minOf(needle.size - 1, length)
            System.arraycopy(block, length - kept, block, 0, kept)
        }
    }

    /** True when one of the game's native libraries carries Valve's Unreal plugin for the Steam Frame. */
    internal fun carriesSteamFramePlugin(session: PatchSession): Boolean =
        session.paths("lib/arm64-v8a/").filter { path ->
            val name = path.substringAfterLast('/')
            name.endsWith(".so") && (name.startsWith("libUE") || name.startsWith("libUnreal"))
        }.any { path ->
            runCatching { session.openFile(path)?.use { streamContains(it, STEAM_FRAME_PLUGIN_MARK) } == true }.getOrDefault(false)
        }


    /** Application metadata the app reads: present when the game carries Valve's Unreal plugin, whether its extensions are offered or not. */
    const val META_PLUGIN = "app.gameport.steam_frame_plugin"

    /** Application metadata the app reads: present when the extensions are offered to the game. */
    const val META_OFFERED = "app.gameport.steam_frame_extensions"

    /** What this patch does for a game: [detected] it carries the plugin, [offered] its extensions are offered. */
    internal data class Decision(val detected: Boolean, val offered: Boolean)

    /**
     * Cases (the game's plugin x the device -> mark and offer). The player's choice is not one of them: the offer is declared in the layer's manifest, which cannot change without patching
     * the game again, so it is made whenever it can be, and the choice is read by the layer at every start (`GAMEPORT_XR_FRAME_DPAD`), which leaves the d-pad out when it is off.
     * - no plugin -> nothing;
     * - plugin -> detected and offered, on any headset.
     */
    internal fun decide(carriesPlugin: Boolean) = Decision(detected = carriesPlugin, offered = carriesPlugin)

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        if (context.isVr == false) return
        val current = session.readFile(XrLayerPatch.MANIFEST_PATH)?.toString(Charsets.UTF_8) ?: return
        val decision = decide(carriesSteamFramePlugin(session))
        mark(session.manifest, META_PLUGIN, decision.detected)
        mark(session.manifest, META_OFFERED, decision.offered)
        if (!decision.offered) return
        // What the layer's manifest already offers (Meta's controllers, on a Pico) is kept.
        val keepsMeta = XrLayerPatch.META_CONTROLLER_EXTENSIONS.all { current.contains(it) }
        session.addFile(XrLayerPatch.MANIFEST_PATH, XrLayerPatch.manifest(offersMetaControllers = keepsMeta, offersSteamFrame = true).toByteArray())
    }

    /** Writes or takes away one mark the app reads, once. */
    internal fun mark(manifest: JSONObject, key: String, present: Boolean) {
        manifest.takeNodesEach({ named("manifest") }) {
            takeNodesEach({ named("application") }) {
                takeNodes {
                    val nodes = this ?: JSONArray()
                    nodes.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == key }) { null }
                    if (present) nodes.put(element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", key), ManifestAttr("value", ATTR_VALUE, "STRING", "true")))
                    nodes
                }
            }
        }
    }
}
