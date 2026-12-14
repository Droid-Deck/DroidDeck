// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/VrGameActivityPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.VrPlatforms
import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.json.namedElement
import com.droiddeck.launcher.gameport.patch.json.takeEach
import com.droiddeck.launcher.gameport.patch.json.takeNodes
import com.droiddeck.launcher.gameport.patch.json.takeNodesEach
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject

/**
 * An Unreal game (4 or 5) can start from a splash activity that hands over to `GameActivity`, the one that runs the game. The system reads the manifest
 * of each activity, so the second one opens in a flat window beside the first, whatever the intent that starts it carries. This gives it the
 * immersive categories too, without the launcher one so it stays out of the app list.
 *
 * Only an Unreal `GameActivity` that has no launcher or VR entry of its own is touched, and only for a VR game. It is a patch of its own so a
 * game that does not get along with it can be patched without it.
 */
object VrGameActivityPatch : ApkPatch {
    override val id = "vr_game_activity"
    override val recommended = true
    override val locked = false

    /**
     * The activity that runs an Unreal game, by the package the engine puts it in: `com.epicgames.ue4` for Unreal 4, `com.epicgames.unreal` for Unreal 5. Any other package
     * under `com.epicgames` counts too, so a later version of the engine that names it differently is still found.
     */
    private val GAME_ACTIVITY = Regex("""com\.epicgames\.[A-Za-z0-9_]+\.GameActivity""")

    /** True for the name of an Unreal game's activity. */
    fun isGameActivity(name: String?): Boolean = name != null && GAME_ACTIVITY.matches(name)

    /** Application metadata the hook reads: present when this patch gave the game's activity its VR entry. */
    const val META_KEY = "app.gameport.vr_game_activity"

    private val ENTRY_CATEGORIES = VrPlatforms.allImmersiveLauncherCategories.toSet() + "android.intent.category.LAUNCHER"

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        if (context.isVr == false) return
        patchManifest(session.manifest, enabled = context.vrGameActivity)
    }

    /**
     * Gives the Unreal game activity its VR entry, or, when the player turned that off, takes away the one this patch gave it (a game patched
     * again starts from the APK already patched). An entry the game came with is never touched.
     */
    internal fun patchManifest(manifest: JSONObject, enabled: Boolean = true) {
        manifest.takeNodesEach({ named("manifest") }) {
            takeNodesEach({ named("application") }) {
                var ours = false
                val patched = takeNodesEach({ named("activity") }) {
                    val isGameActivity = isGameActivity(nameAttribute())
                    val hasEntry = elem<JSONArray>("nodes").elemEach<JSONObject> { named("intent-filter") }.any { filter ->
                        filter.elem<JSONArray>("nodes").elemEach<JSONObject> { named("category") }.any { it.nameAttribute() in ENTRY_CATEGORIES }
                    }
                    when {
                        !isGameActivity -> this
                        enabled && !hasEntry -> {
                            ours = true
                            takeNodes { (this ?: JSONArray()).apply { put(immersiveEntry()) } }
                        }
                        // An entry this patch gave on an earlier pass is still ours, and gets its mark if it has none (a game patched before the mark existed).
                        enabled -> this.also { if (elem<JSONArray>("nodes").elemEach<JSONObject> { named("intent-filter") }.any { it.isOurEntry() }) ours = true }
                        else -> takeNodesEach({ named("intent-filter") }) { if (isOurEntry()) null else this }
                    }
                }
                // A mark the hook writes into the game's log, so a problem report tells whether the game was given this entry.
                when {
                    // One mark, whatever the number of passes.
                    ours -> patched.takeNodes {
                        this.also { it.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == META_KEY }) { null } }
                            ?.put(element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", META_KEY), ManifestAttr("value", ATTR_VALUE, "STRING", "true")))
                    }
                    !enabled -> patched.takeNodes { this.also { it.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == META_KEY }) { null } } }
                    else -> patched
                }
            }
        }
    }

    /** The filter this patch adds: the main action and the immersive categories, and no launcher category. */
    private fun JSONObject?.isOurEntry(): Boolean {
        val categories = elem<JSONArray>("nodes").elemEach<JSONObject> { named("category") }.mapNotNull { it.nameAttribute() }
        return categories.isNotEmpty() && "android.intent.category.LAUNCHER" !in categories && categories.all { it in VrPlatforms.allImmersiveLauncherCategories }
    }

    /** An intent filter that only marks an activity as a VR one: the main action and the immersive categories, no launcher. */
    private fun immersiveEntry(): JSONObject = element(
        "intent-filter",
        children = listOf(namedElement("action", "android.intent.action.MAIN")) + VrPlatforms.allImmersiveLauncherCategories.map { namedElement("category", it) },
    )
}
