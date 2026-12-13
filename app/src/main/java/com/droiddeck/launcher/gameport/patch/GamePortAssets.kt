// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/GamePatcher.kt (asset paths)
package com.droiddeck.launcher.gameport.patch

import android.content.Context

/** Where the binaries the patches inject are kept in the app's assets. */
object GamePortAssets {
    const val SHIM = "gameport/libsteamclient.so"
    const val HOOK_DEX = "gameport/hook/classes.dex"
    const val XR_LAYER = "gameport/xrlayer/arm64-v8a/libXrApiLayer_gameport.so"
    const val XR_LOADER = "gameport/xrloader/arm64-v8a/libopenxr_loader.so"
    const val OVR_PLUGIN = "gameport/ovrplugin/arm64-v8a/libOVRPlugin.so"
    const val ICON = "gameport/branding/icon-512.png"

    fun of(context: Context): PatchAssets = PatchAssets(
        shim = BinarySource { context.assets.open(SHIM) },
        hookDex = BinarySource { context.assets.open(HOOK_DEX) },
        xrLayer = BinarySource { context.assets.open(XR_LAYER) },
        xrLoader = BinarySource { context.assets.open(XR_LOADER) },
        ovrPlugin = BinarySource { context.assets.open(OVR_PLUGIN) },
        gamePortIcon = BinarySource { context.assets.open(ICON) },
    )
}
