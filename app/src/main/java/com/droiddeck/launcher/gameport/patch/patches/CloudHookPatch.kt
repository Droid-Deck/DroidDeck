// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/CloudHookPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession
import com.droiddeck.launcher.gameport.patch.json.ATTR_AUTHORITIES
import com.droiddeck.launcher.gameport.patch.json.ATTR_EXPORTED
import com.droiddeck.launcher.gameport.patch.json.ATTR_INIT_ORDER
import com.droiddeck.launcher.gameport.patch.json.ATTR_NAME
import com.droiddeck.launcher.gameport.patch.json.ATTR_VALUE
import com.droiddeck.launcher.gameport.patch.json.ManifestAttr
import com.droiddeck.launcher.gameport.patch.json.element
import com.droiddeck.launcher.gameport.patch.json.named
import com.droiddeck.launcher.gameport.patch.json.takeNodes
import com.droiddeck.launcher.gameport.patch.json.takeNodesEach
import com.droiddeck.launcher.gameport.patch.json.elem
import com.droiddeck.launcher.gameport.patch.json.elemEach
import com.droiddeck.launcher.gameport.patch.json.nameAttribute
import com.droiddeck.launcher.gameport.patch.json.takeEach
import com.reandroid.json.JSONArray
import com.reandroid.json.JSONObject

/**
 * Adds GamePort's hook to the game: a small dex with a content provider. Android creates the
 * provider before any of the game's own code runs, however the game was started, and the hook uses
 * that moment to hand over to GamePort for the save sync.
 */
object CloudHookPatch : ApkPatch {
    override val id = "cloud_hook"
    override val recommended = true
    override val locked = true

    private const val HOOK_PROVIDER = "app.gameport.hook.GamePortHookProvider"

    /** What the game's manifest says about the GamePort that patched it: the hook reads it to know whom to talk to. */
    const val META_OWNER = "app.gameport.owner"

    /** The authority of the provider the owner answers the games on. */
    fun authorityOf(owner: String) = "$owner$CLOUD_SUFFIX"

    // A game patched before carries a queries block naming its owner and the owner's provider: GamePort's own package (and its test builds), or any DroidDeck build,
    // whose provider authority always ends in ".cloud". All are told apart from the game's own queries.
    private const val GAMEPORT_PACKAGE = "app.gameport"
    private const val CLOUD_SUFFIX = ".cloud"

    private fun String?.isGamePortPackage() = this == GAMEPORT_PACKAGE || this?.startsWith("$GAMEPORT_PACKAGE.") == true

    private fun JSONObject?.authoritiesAttribute(): String? =
        elem<JSONArray>("attributes").elemEach<JSONObject> { named("authorities") }.firstOrNull().elem<String>("data")

    private fun JSONObject?.isGamePortQueries(): Boolean =
        named("queries") && elem<JSONArray>("nodes").elemEach<JSONObject> {
            (named("package") && nameAttribute().isGamePortPackage()) || (named("provider") && authoritiesAttribute()?.endsWith(CLOUD_SUFFIX) == true)
        }.isNotEmpty()

    /** Writes who patched the game, replacing any mark already there: only that GamePort lists the game as its own and starts it. */
    fun markOwner(session: PatchSession, owner: String) {
        session.manifest.takeNodesEach({ named("manifest") }) {
            takeNodesEach({ named("application") }) {
                takeNodes {
                    this.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == META_OWNER }) { null }
                    this?.put(element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", META_OWNER), ManifestAttr("value", ATTR_VALUE, "STRING", owner)))
                }
            }
        }
    }

    /** Takes the hook's manifest entries out again; the caller removes the dex. */
    fun removeFrom(session: PatchSession) {
        session.manifest.takeNodesEach({ named("manifest") }) {
            takeNodes {
                this.takeEach<JSONObject>({ isGamePortQueries() }) { null }
                this
            }
            takeNodesEach({ named("application") }) {
                takeNodes {
                    this.takeEach<JSONObject>({ named("provider") && nameAttribute() == HOOK_PROVIDER }) { null }
                    this.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == META_OWNER }) { null }
                    this
                }
            }
        }
    }

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        session.addFile(session.existingHookDex ?: session.nextDexName(), assets.hookDex.open().use { it.readBytes() })

        // The game may be installed under a name of GamePort's own (PackageRenamePatch): the hook answers on the name the game really carries.
        val hookAuthority = "${PackageRenamePatch.installName(context, session)}.gameporthook"
        session.manifest.takeNodesEach({ named("manifest") }) {
            takeNodes {
                // Patching a game again must not stack a second copy on the first.
                this.takeEach<JSONObject>({ isGamePortQueries() }) { null }
                // Since Android 11 an app only sees the packages and providers it declares.
                this?.put(
                    element(
                        "queries",
                        children = listOf(
                            element("package", ManifestAttr("name", ATTR_NAME, "STRING", context.owner)),
                            element("provider", ManifestAttr("authorities", ATTR_AUTHORITIES, "STRING", authorityOf(context.owner))),
                        ),
                    ),
                )
            }
            takeNodesEach({ named("application") }) {
                takeNodes {
                    this.takeEach<JSONObject>({ named("provider") && nameAttribute() == HOOK_PROVIDER }) { null }
                    this.takeEach<JSONObject>({ named("meta-data") && nameAttribute() == META_OWNER }) { null }
                    // Who patched the game: only that GamePort lists it as its own and starts it.
                    this?.put(element("meta-data", ManifestAttr("name", ATTR_NAME, "STRING", META_OWNER), ManifestAttr("value", ATTR_VALUE, "STRING", context.owner)))
                    this?.put(
                        element(
                            "provider",
                            ManifestAttr("name", ATTR_NAME, "STRING", HOOK_PROVIDER),
                            ManifestAttr("authorities", ATTR_AUTHORITIES, "STRING", hookAuthority),
                            // GamePort calls it to send the saves of a game that is not running; the hook accepts no other caller.
                            ManifestAttr("exported", ATTR_EXPORTED, "BOOLEAN", true),
                            // Runs before the game's other providers and its Application.
                            ManifestAttr("initOrder", ATTR_INIT_ORDER, "DEC", Int.MAX_VALUE),
                        ),
                    )
                }
            }
        }
    }
}
