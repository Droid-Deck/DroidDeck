# GamePort by moi952

GamePort (https://github.com/gameport-project/gameport-app, GPLv3) installs the Android builds of Steam games on
headsets. DroidDeck's Steam APKs tab follows its idea and reads its public catalog
(https://github.com/gameport-project/gameport-catalog). The engine under the tab (`app/src/main/java/com/droiddeck/launcher/gameport/core/`)
is a reduced port of GamePort's core modules at the same commit: the catalog, library, install, save sync, achievement, play time,
extra content and expansion-file parts, without GamePort's screens and the services only they used. The patching framework in
`app/src/main/java/com/droiddeck/launcher/gameport/patch/` is a port of GamePort's `core/patch` module
(`ApkPatchEngine`, `ApkPatch`, the patches under `patches/`, `ZipRewriter`, `ResourceTableNames`, `IconBadger`,
`PatchVersioning`, `json/` and `unity/`), taken at commit 4815ed1fcd83 of gameport-project/gameport-app. Each file names its
origin in its header. `json/JsonNav.kt` and `patches/VrLauncherPatch.kt` are themselves adapted by GamePort from ovrport
(https://github.com/ovrport/app, GPLv3). Manifest editing uses ARSCLib 1.4.0 (Apache-2.0), signing uses apksig (Apache-2.0)
and Bouncy Castle (MIT).

`app/src/main/assets/gameport/libsteamclient.so` is GamePort's Steamworks stand-in, copied unchanged from its
`core/patch` assets (commit d14800469631). It is built from
https://github.com/gameport-project/gameport-steamworks-shim (LGPLv3), a fork of the Goldberg Steam Emulator
(https://gitlab.com/Mr_Goldberg/goldberg_emulator, LGPLv3); the source is in that repository. It is added only to games
the player owns, and reads only the public account data `GamePortPatch` writes beside it.

## Assets

All under `app/src/main/assets/gameport/`, copied unchanged from `core/patch/src/main/assets/` of GamePort (commit 4815ed1fcd83).
GamePort's own code is GPLv3; its sources are in the same repository (`hook/`, `xrlayer/`, `ovrplugin/`, `scripts/`).

| Asset | Origin | Licence | Added to a game by |
|---|---|---|---|
| `libsteamclient.so` | `shim/arm64-v8a/libsteamclient.so`; see above | LGPLv3 | `SteamShimPatch` |
| `hook/classes.dex` | GamePort `hook/` (built by `scripts/build_hook.sh`; includes the Unity player stub of `core/patch/src/dexstub`) | GPLv3 | `CloudHookPatch` (and the stub by `UnrealUnityPlayerStubPatch`) |
| `xrlayer/arm64-v8a/libXrApiLayer_gameport.so` | GamePort `xrlayer/` (OpenXR API layer, built by `scripts/build_xr_layer.sh` against the Khronos OpenXR headers, Apache-2.0 and MIT; its sharpening pass follows AMD FidelityFX-FSR RCAS, MIT, Copyright (c) 2021 Advanced Micro Devices, Inc.) | GPLv3 | `XrLayerPatch` |
| `xrloader/arm64-v8a/libopenxr_loader.so` | Khronos OpenXR loader 1.1.63, `openxr_loader_for_android` on Maven Central | Apache-2.0 and MIT | `XrLoaderPatch`, `MetaLoaderStubPatch` |
| `ovrplugin/arm64-v8a/libOVRPlugin.so` | GamePort `ovrplugin/ovrplugin_stand_in.c`, a stand-in for Meta's OVRPlugin (no Meta code) | GPLv3 | `OvrPluginStandInPatch` |
| `branding/icon-512.png` | GamePort's logo, from its `branding/` | GPLv3 | `PicoDisguisePatch` (inset into a game's icon) |

`PatchVersioning.GENERATION` is GamePort's patch generation number. Raise it when a patch or an injected binary changes.
