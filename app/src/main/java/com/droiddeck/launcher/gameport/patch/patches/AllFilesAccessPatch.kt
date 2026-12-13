// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/AllFilesAccessPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.json.takeNodes
import com.droiddeck.launcher.gameport.patch.json.takeNodesEach
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject

/**
 * Lets a game ask for access to all the files of the device (`MANAGE_EXTERNAL_STORAGE`), for the games that keep content of their own in shared storage (a folder of custom
 * songs, for one): without the permission in its manifest the game is not listed among the applications that can be given that access, and its own request leads nowhere.
 *
 * It is the player's choice, game by game, and off by default: it gives the game a view of every file of the device. The patch adds the permission only when the game
 * does not declare it, and leaves a mark beside it, so that turning the choice off takes away what GamePort added and never a permission the game came with.
 */
object AllFilesAccessPatch : ApkPatch {
    override val id = "all_files_access"
    override val recommended = true
    override val locked = false

    const val PERMISSION = "android.permission.MANAGE_EXTERNAL_STORAGE"

    /** The metadata GamePort leaves in the manifest when it added the permission. */
    const val MARK = "app.gameport.all_files_access"

    internal fun wanted(context: PatchContext): Boolean = context.allFilesAccess

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        patchManifest(session.manifest, wanted(context))
    }

    /** Adds the permission and the mark when [add], else takes away what the mark says GamePort added. A manifest with neither is left as it is. */
    internal fun patchManifest(manifest: JSONObject, add: Boolean) {
        var declared = false
        var marked = false
        manifest.takeNodesEach({ named("manifest") }) {
            val nodes = elem<JSONArray>("nodes")
            declared = nodes.elemEach<JSONObject> { named("uses-permission") }.any { it.nameAttribute() == PERMISSION }
            marked = nodes.elemEach<JSONObject> { named("application") }.firstOrNull()
                ?.elem<JSONArray>("nodes").elemEach<JSONObject> { named("meta-data") }.any { it.nameAttribute() == MARK }
            this
        }
        if (add) {
            if (declared) return
            manifest.takeNodesEach({ named("manifest") }) {
                takeNodes {
                    val nodes = this ?: JSONArray()
                    nodes.put(element("uses-permission", ManifestAttr("name", ATTR_NAME, "STRING", PERMISSION)))
                    nodes
                }
                takeNodesEach({ named("application") }) {
                    takeNodes {
                        val nodes = this ?: JSONArray()
                        nodes.put(element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", MARK), ManifestAttr("value", ATTR_VALUE, "STRING", "true")))
                        nodes
                    }
                }
            }
        } else if (marked) {
            manifest.takeNodesEach({ named("manifest") }) {
                takeNodes { this?.without { it.named("uses-permission") && it.nameAttribute() == PERMISSION } }
                takeNodesEach({ named("application") }) {
                    takeNodes { this?.without { it.named("meta-data") && it.nameAttribute() == MARK } }
                }
            }
        }
    }

    /** The same nodes, in the same order, except the ones [drop] says to take out. */
    private fun JSONArray.without(drop: (JSONObject) -> Boolean): JSONArray {
        val kept = JSONArray()
        for (index in 0 until length()) {
            val node = opt(index)
            if (node is JSONObject && drop(node)) continue
            kept.put(node)
        }
        return kept
    }
}
