// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/PicoDisguisePatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.AndroidIconBadger
import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.IconBadger
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.json.takeNodes
import com.droiddeck.launcher.gameport.patch.json.takeNodesEach
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject

/**
 * Disguises a game's icon on a Pico so the store's local recognition model ([com.bytedance.pico.matrix]'s `tt_sim_v3.0.model`) does not take it for a title it
 * sells. The model compares the installed app's label and icon to the store's catalogue; a re-signed game that matches is blocked at launch with
 * « Verification failed: illegal signature » and a « Buy now » window, a false positive for a player who owns the game on Steam.
 *
 * The icon is kept, with GamePort's logo inset as a patch in its bottom-right corner, on every density the game ships. The label is handled on its own by
 * [AppLabelPatch], which adds GamePort to it under the same condition. The name is what the model weighs most, and both together push the game clear of its
 * store twin.
 *
 * On a Pico and on a Quest, only for a VR game, and only when the disguise is asked for ([PatchContext.storeDisguise]); safe otherwise and when the icon or the logo
 * is missing (it changes nothing). Adaptive icons (a `.xml` drawable) are left as they are for now: only the raster densities are badged.
 */
object PicoDisguisePatch : ApkPatch {
    override val id = "pico_disguise"
    override val recommended = true
    override val locked = false

    /** The share of the icon's width the logo patch takes. */
    const val BADGE_FRACTION = 0.35f

    internal fun wanted(context: PatchContext): Boolean =
        context.storeDisguise && context.isVr != false && disguisedFamily(context.deviceFamily)

    /** The headset families that block a game by what they know of their store. */
    internal fun disguisedFamily(family: String?): Boolean = family == PicoMetadataPatch.FAMILY || family == "meta"

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) =
        apply(session, context, assets, AndroidIconBadger)

    /** The metadata GamePort leaves in the manifest once the icons carry the logo, so a patch that starts from an already patched APK does not lay it over a second time. */
    const val MARK = "app.gameport.pico_disguise_badge"

    internal fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets, badger: IconBadger) {
        if (!wanted(context)) return
        // A game patched again starts from the installed APK, whose icons already carry the logo: they are left as they are.
        if (marked(session.manifest)) return
        val logo = runCatching { assets.gamePortIcon?.open()?.use { it.readBytes() } }.getOrNull() ?: return
        val files = session.iconResPaths().mapNotNull { path -> session.readFile(path)?.let { path to it } }
        val badged = badgeIcons(files, logo, badger)
        badged.forEach { (path, bytes) -> session.addFile(path, bytes) }
        // Only when an icon really took the logo: a game with none to badge is tried again at the next patch.
        if (badged.isNotEmpty()) addMark(session.manifest)
    }

    /** True when the manifest says the icons carry the logo already. */
    internal fun marked(manifest: JSONObject): Boolean {
        var found = false
        manifest.takeNodesEach({ named("manifest") }) {
            val nodes = elem<JSONArray>("nodes")
            found = nodes.elemEach<JSONObject> { named("application") }.firstOrNull()
                ?.elem<JSONArray>("nodes").elemEach<JSONObject> { named("meta-data") }.any { it.nameAttribute() == MARK }
            this
        }
        return found
    }

    /** Leaves the mark in the application element. */
    internal fun addMark(manifest: JSONObject) {
        manifest.takeNodesEach({ named("manifest") }) {
            takeNodesEach({ named("application") }) {
                takeNodes {
                    val nodes = this ?: JSONArray()
                    nodes.put(element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", MARK), ManifestAttr("value", ATTR_VALUE, "STRING", "true")))
                    nodes
                }
            }
        }
    }

    /** Only the raster (`.png`) icon files are badged; an adaptive icon's `.xml` is skipped. */
    internal fun badgeablePaths(paths: List<String>): List<String> =
        paths.filter { it.endsWith(".png", ignoreCase = true) }

    /**
     * The icon files to rewrite, by path: each `.png` of [iconFiles] laid over with the [logo], the ones the badger could not read left out so nothing is
     * replaced by a broken file. A `.xml` (adaptive) icon is skipped.
     */
    internal fun badgeIcons(iconFiles: List<Pair<String, ByteArray>>, logo: ByteArray, badger: IconBadger): Map<String, ByteArray> {
        val badgeable = badgeablePaths(iconFiles.map { it.first }).toSet()
        val result = LinkedHashMap<String, ByteArray>()
        for ((path, bytes) in iconFiles) {
            if (path !in badgeable) continue
            badger.badge(bytes, logo, BADGE_FRACTION)?.let { result[path] = it }
        }
        return result
    }
}
