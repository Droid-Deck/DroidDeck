// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/UnityVertexInputDynamicStatePatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession

/**
 * Stops Unity from using dynamic vertex input (`VK_EXT_vertex_input_dynamic_state`) on a Pico. The Adreno driver of a Pico 4 advertises the extension but feeds every
 * vertex attribute but the first from the wrong place: positions are right, texture coordinates are not, so Gorilla Tag drew its stump and forest with each texture
 * smeared from one spot. Unity turns it on by itself when the driver offers it, so the line is added when the game's `boot.config` does not have it.
 */
object UnityVertexInputDynamicStatePatch : ApkPatch {
    override val id = "unity_vertex_input_dynamic_state_off"
    override val recommended = true
    override val locked = false

    const val BOOT_CONFIG = "assets/bin/Data/boot.config"
    private const val KEY = "vulkan-vertex-input-dynamic-state="
    private val SETTING = Regex("(?m)^(vulkan-vertex-input-dynamic-state=)(.*?)(\\r?)$")

    internal fun wanted(context: PatchContext): Boolean = context.isVr != false && context.deviceFamily == PicoMetadataPatch.FAMILY

    /** The text of the file with dynamic vertex input off, or null when it already is. */
    internal fun rewrite(text: String): String? {
        val m = SETTING.find(text)
        if (m != null) return if (m.groupValues[2].trim() == "0") null else SETTING.replace(text) { it.groupValues[1] + "0" + it.groupValues[3] }
        val nl = if (text.contains("\r\n")) "\r\n" else "\n"
        return text + (if (text.isEmpty() || text.endsWith("\n")) "" else nl) + KEY + "0" + nl
    }

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        if (!wanted(context)) return
        val current = session.readFile(BOOT_CONFIG)?.toString(Charsets.UTF_8) ?: return
        val changed = rewrite(current) ?: return
        session.addFile(BOOT_CONFIG, changed.toByteArray(Charsets.UTF_8))
    }
}
