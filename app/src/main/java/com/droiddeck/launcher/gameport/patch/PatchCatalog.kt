// Adapted from GamePort (gameport-project/gameport-app, GPLv3): core/patch/src/main/kotlin/app/gameport/core/patch/GamePatcher.kt (PatchCatalog)
package com.droiddeck.launcher.gameport.patch

import com.droiddeck.launcher.gameport.patch.patches.AllFilesAccessPatch
import com.droiddeck.launcher.gameport.patch.patches.AppLabelPatch
import com.droiddeck.launcher.gameport.patch.patches.CloudHookPatch
import com.droiddeck.launcher.gameport.patch.patches.MetaLoaderStubPatch
import com.droiddeck.launcher.gameport.patch.patches.MetaSupportedDevicesPatch
import com.droiddeck.launcher.gameport.patch.patches.MinSdkPatch
import com.droiddeck.launcher.gameport.patch.patches.OvrPluginStandInPatch
import com.droiddeck.launcher.gameport.patch.patches.PackageRenamePatch
import com.droiddeck.launcher.gameport.patch.patches.PassthroughFeaturePatch
import com.droiddeck.launcher.gameport.patch.patches.PatchVersionPatch
import com.droiddeck.launcher.gameport.patch.patches.PicoDisguisePatch
import com.droiddeck.launcher.gameport.patch.patches.PicoMetadataPatch
import com.droiddeck.launcher.gameport.patch.patches.PicoStoreMarksPatch
import com.droiddeck.launcher.gameport.patch.patches.SteamFrameExtensionsPatch
import com.droiddeck.launcher.gameport.patch.patches.SteamFrameLoginPatch
import com.droiddeck.launcher.gameport.patch.patches.SteamShimPatch
import com.droiddeck.launcher.gameport.patch.patches.StorageTargetPatch
import com.droiddeck.launcher.gameport.patch.patches.UnityMultiviewViewportsPatch
import com.droiddeck.launcher.gameport.patch.patches.UnityVertexInputDynamicStatePatch
import com.droiddeck.launcher.gameport.patch.patches.UnrealUnityPlayerStubPatch
import com.droiddeck.launcher.gameport.patch.patches.UsesLibraryPatch
import com.droiddeck.launcher.gameport.patch.patches.VersionCodePatch
import com.droiddeck.launcher.gameport.patch.patches.VrGameActivityPatch
import com.droiddeck.launcher.gameport.patch.patches.VrLauncherPatch
import com.droiddeck.launcher.gameport.patch.patches.XrLayerPatch
import com.droiddeck.launcher.gameport.patch.patches.XrLoaderPatch

/** Every patch GamePort knows, in the order they are applied. */
object PatchCatalog {
    val all: List<ApkPatch> = listOf(
        PackageRenamePatch, VrLauncherPatch, PicoMetadataPatch, PicoStoreMarksPatch, PicoDisguisePatch, MetaSupportedDevicesPatch, UnityMultiviewViewportsPatch,
        UnityVertexInputDynamicStatePatch, UnrealUnityPlayerStubPatch, VrGameActivityPatch, OvrPluginStandInPatch, PassthroughFeaturePatch, SteamShimPatch, CloudHookPatch,
        XrLayerPatch, SteamFrameExtensionsPatch, XrLoaderPatch, MetaLoaderStubPatch, StorageTargetPatch, AllFilesAccessPatch, MinSdkPatch, UsesLibraryPatch,
        SteamFrameLoginPatch, AppLabelPatch, VersionCodePatch, PatchVersionPatch,
    )

    val recommended: List<ApkPatch> get() = all.filter { it.recommended }

    /** The patches that only make sense in a headset: a flat device never gets them. */
    val vrOnly: Set<ApkPatch> = setOf(
        VrLauncherPatch, PicoMetadataPatch, PicoStoreMarksPatch, PicoDisguisePatch, MetaSupportedDevicesPatch, UnityMultiviewViewportsPatch, UnityVertexInputDynamicStatePatch,
        UnrealUnityPlayerStubPatch, VrGameActivityPatch, OvrPluginStandInPatch, PassthroughFeaturePatch, XrLayerPatch, SteamFrameExtensionsPatch, XrLoaderPatch, MetaLoaderStubPatch,
    )
}
