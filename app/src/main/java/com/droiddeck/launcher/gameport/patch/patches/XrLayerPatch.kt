// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/XrLayerPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession

/**
 * Adds GamePort's OpenXR layer to the game. The OpenXR loader finds it through the manifest placed
 * in the game's assets, and loads the library next to the game's own. The layer raises the world
 * for seated play and reports what the game asks of the runtime; without the library built into
 * GamePort the patch does nothing.
 */
object XrLayerPatch : ApkPatch {
    override val id = "xr_layer"
    override val recommended = true
    override val locked = false

    private const val LIBRARY = "libXrApiLayer_gameport.so"
    const val LIBRARY_PATH = "lib/arm64-v8a/$LIBRARY"
    const val MANIFEST_PATH = "assets/openxr/1/api_layers/implicit.d/XrApiLayer_gameport.json"

    private val MANIFEST = """
        {"file_format_version":"1.0.0","api_layer":{"name":"XR_APILAYER_GAMEPORT_compat","library_path":"$LIBRARY","api_version":"1.0","implementation_version":"1","description":"GamePort OpenXR compatibility layer","disable_environment":"DISABLE_GAMEPORT_XR_LAYER"}}
    """.trimIndent()

    /**
     * The extensions of Meta's controllers that a Pico's runtime does not have: a game that carries Meta's OVRPlugin looks for them before it makes the actions of its
     * controllers, and without them makes none. The layer offers them, and does not pass them on (they hold no function; see the layer).
     */
    val META_CONTROLLER_EXTENSIONS: List<String> = listOf("XR_FB_touch_controller_pro", "XR_FB_touch_controller_proximity", "XR_META_touch_controller_plus")

    /**
     * The extensions of the Steam Frame that a game built with Valve's Unreal plugin asks for as optional ones, and that the runtime of a Quest or a Pico does not have. The engine's input plugin
     * skips every key of the Frame's d-pad (FrameController_Left_DPad*) unless XR_EXT_dpad_binding is among the extensions it enabled, and the actions only those keys feed then have no binding and are
     * never read (Red Matter 2's two arrow buttons). The layer offers them, and does not pass them on to a runtime that lacks them (they hold no function; see the layer).
     */
    val STEAM_FRAME_EXTENSIONS: List<String> = listOf("XR_VALVE_frame_controller_interaction", "XR_EXT_dpad_binding")

    /**
     * The manifest of the layer: it also offers [META_CONTROLLER_EXTENSIONS] when the game is patched on a Pico and carries Meta's OVRPlugin, and [STEAM_FRAME_EXTENSIONS] when
     * [SteamFrameExtensionsPatch] asks for them. Nowhere else is it changed.
     */
    internal fun manifest(offersMetaControllers: Boolean, offersSteamFrame: Boolean = false): String {
        val names = (if (offersMetaControllers) META_CONTROLLER_EXTENSIONS else emptyList()) + (if (offersSteamFrame) STEAM_FRAME_EXTENSIONS else emptyList())
        if (names.isEmpty()) return MANIFEST
        val offered = names.joinToString(",") { """{"name":"$it","extension_version":"1"}""" }
        return MANIFEST.replace("\"disable_environment\"", "\"instance_extensions\":[$offered],\"disable_environment\"")
    }

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        // The OpenXR layer only concerns VR games.
        if (context.isVr == false) return
        val library = runCatching { assets.xrLayer?.open()?.use { it.readBytes() } }.getOrNull() ?: return
        session.addFile(LIBRARY_PATH, library)
        val metaPlugin = session.hasFile(OvrPluginStandInPatch.LIBRARY_PATH) && session.readFile(OvrPluginStandInPatch.LIBRARY_PATH)?.let { it.size > MIN_REAL_PLUGIN_BYTES } == true
        session.addFile(MANIFEST_PATH, manifest(context.deviceFamily == PicoMetadataPatch.FAMILY && metaPlugin).toByteArray())
    }

    /** The stand-in GamePort gives some games weighs a few kilobytes; the real OVRPlugin, megabytes. */
    private const val MIN_REAL_PLUGIN_BYTES = 1_000_000
}
