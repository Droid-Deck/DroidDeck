// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/patches/GamePortRemovalPatch.kt
package com.droiddeck.launcher.gameport.patch.patches

import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.PatchAssets
import com.droiddeck.launcher.gameport.patch.PatchContext
import com.droiddeck.launcher.gameport.patch.PatchSession

/**
 * Takes GamePort's additions back out of a patched game: the Steam shim and its config, the save
 * hook and the OpenXR layer. The game keeps starting as a VR app, and keeps its mark of who patched it. Not part of the catalog: it is
 * only used when the player asks for the patch to be removed.
 */
object GamePortRemovalPatch : ApkPatch {
    override val id = "gameport_removal"
    override val recommended = false
    override val locked = false

    override fun apply(session: PatchSession, context: PatchContext, assets: PatchAssets) {
        listOf(SteamShimPatch.SHIM_PATH, SteamShimPatch.CONFIG_PATH, XrLayerPatch.LIBRARY_PATH, XrLayerPatch.MANIFEST_PATH)
            .forEach(session::removeFile)
        // The marks of the Steam Frame plugin say what the layer's manifest offers: with the layer gone they say nothing.
        SteamFrameExtensionsPatch.mark(session.manifest, SteamFrameExtensionsPatch.META_PLUGIN, false)
        SteamFrameExtensionsPatch.mark(session.manifest, SteamFrameExtensionsPatch.META_OFFERED, false)
        session.existingHookDex?.let(session::removeFile)
        CloudHookPatch.removeFrom(session)
        // The game is still this GamePort's: without the mark, any other GamePort on the device (a test build beside the released one) would take it for the released one's.
        CloudHookPatch.markOwner(session, context.owner)
        PatchVersionPatch.write(session, PatchVersionPatch.REMOVED)
    }
}
