// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/GamePatcher.kt
package com.droiddeck.launcher.gameport.patch

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Patches a downloaded game so it runs as a Steam game under the signed-in account. */
class GamePatcher(private val context: Context) {
    private val engine = ApkPatchEngine(SigningKeyStore(File(context.filesDir, "gameport/signing.p12")))

    suspend fun patch(
        input: File,
        output: File,
        patchContext: PatchContext,
        patches: List<ApkPatch> = PatchCatalog.recommended,
    ) = withContext(Dispatchers.IO) {
        engine.patch(
            input = input,
            output = output,
            patches = patches,
            context = patchContext.copy(patchVersion = PatchVersioning.current(context)),
            assets = GamePortAssets.of(context),
        )
    }
}
