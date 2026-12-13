// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/PatchVersionPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchCatalog
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.takeEach
import com.droiddeck.launcher.gameport.patch.PatchVersioning
import com.droiddeck.launcher.gameport.patch.json.takeNodes
import com.droiddeck.launcher.gameport.patch.json.takeNodesEach
import com.reandroid.json.JSONObject

/**
 * Records which [PatchVersioning] version patched the game, as manifest metadata Android can read
 * without opening the APK. A game with an older number (or none) is offered a new patch.
 */
object PatchVersionPatch : ApkPatch {
    override val id = "patch_version"
    override val recommended = true
    override val locked = true

    const val META_KEY = "app.gameport.patch_version"

    /** Recorded instead of a version when the player took GamePort's patch off the game. */
    const val REMOVED = -1

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) = write(session, context.patchVersion)

    fun write(session: PatchSession, value: Int) {
        session.manifest.takeNodesEach({ named("manifest") }) {
            takeNodesEach({ named("application") }) {
                takeNodes {
                    this.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == META_KEY }) { null }
                    this?.put(
                        element(
                            "meta-data",
                            ManifestAttr("name", ATTR_NAME, "STRING", META_KEY),
                            ManifestAttr("value", ATTR_VALUE, "DEC", value),
                        ),
                    )
                }
            }
        }
    }
}
