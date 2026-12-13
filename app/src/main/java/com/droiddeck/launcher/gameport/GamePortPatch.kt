package com.droiddeck.launcher.gameport

import android.content.Context
import com.droiddeck.launcher.gameport.patch.ApkPatch
import com.droiddeck.launcher.gameport.patch.ApkPatchEngine
import com.droiddeck.launcher.gameport.patch.GamePortAssets
import com.droiddeck.launcher.gameport.patch.PatchRequest
import com.droiddeck.launcher.gameport.patch.PatchVersioning
import com.droiddeck.launcher.gameport.patch.SigningKeyStore
import java.io.File

// Patches the APKs of a Steam game the way GamePort does (gameport-project/gameport-app, GPLv3, core/patch), and signs them with a key made on this device.
// The patches live in the gameport.patch package; the Steamworks stand-in is GamePort's fork of the Goldberg Steam emulator (LGPLv3), see docs/third-party.
object GamePortPatch {
    private fun engine(context: Context) = ApkPatchEngine(SigningKeyStore(File(context.filesDir, "gameport/signing.p12")))

    // Writes the patched, signed [input] to [output]. [patches] defaults to the ones the request's plan chose.
    fun patch(context: Context, input: File, output: File, request: PatchRequest, patches: List<ApkPatch> = request.plan.patches, onStep: (String) -> Unit = {}) {
        engine(context).patch(input, output, patches, request.toContext(PatchVersioning.current(context)), GamePortAssets.of(context), onStep)
    }

    // The other APKs of a split install are not patched: they only need the same signature as the base.
    fun resign(context: Context, input: File, output: File) {
        val request = PatchRequest(owner = context.packageName, steamAppId = 0, steamId = 0, personaName = "", plan = com.droiddeck.launcher.gameport.patch.PatchPlan.flat)
        patch(context, input, output, request, patches = emptyList())
    }
}
