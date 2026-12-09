# Vela NPU upscaling bridge

DroidDeck can host [Vela](https://github.com/zrprod9-cmyk/vela)'s `fsr4npud`
daemon inside a separate Android Bionic service process (`:npu`) so the Linux
guest can offload FSR 4 and CuNNy HQ upscaling to Qualcomm Hexagon HTP on
unrooted, SELinux-enforcing devices.

## How it works

- The guest runs glibc Linux, while Qualcomm's vendor `libcdsprpc.so`, Android
  QNN HTP libraries, and `AHardwareBuffer` allocation live in Android Bionic.
- `NpuUpscalerService` runs Vela's upstream `fsr4npud` library
  ([companion Vela PR](https://github.com/zrprod9-cmyk/vela/pull/16)) in `:npu` under the same Android UID.
- Vela's implicit Vulkan layer in the guest (`libVkLayer_VELA_npu.so` or
  `libVkLayer_VELA_npusr.so`) connects directly to `@fsr4npud_<graph>` over
  Linux abstract Unix sockets — no socket file mounts and no guest daemon.
- `fsr4npud --alloc ahb` exports `AHardwareBuffer` dma-buf FDs over
  `SCM_RIGHTS`, which Mesa Turnip imports via `VK_EXT_external_memory_dma_buf`
  while QNN registers the same backing memory via `MEMHANDLE` (zero CPU pixel
  copies).
- If assets are missing or `:npu` fails to report listening, the guest starts
  normally without the layer. If FastRPC's watchdog terminates `:npu`, the
  launcher logs the disconnect and keeps the session running.

## Local build and runtime setup

DroidDeck keeps `minSdk 26`. Default builds omit Vela and compile a no-op stub
so neither Vela sources nor Qualcomm QAIRT libraries are required.

NPU Upscaling is off by default, including in Vela-enabled builds. On Android 12 or
newer, it selects HTP v79 assets for Snapdragon 8 Elite (SM8750), or v81 for
8 Elite Gen 5 (SM8850). Unknown SoCs and incomplete or mismatched assets do not
start the service. The standard APK does not enable the bridge or install the
required assets.

1. Point `DROIDDECK_VELA_NPU_DIR` (Gradle property, environment variable, or
   `droiddeck.velaNpuDir` in ignored `local.properties`) at Vela's `npu/src`
   directory at the pinned [DroidDeck Vela source revision](https://github.com/Droid-Deck/vela/tree/84ba6be3efbc7c4eaf1ca6b90d749815ae319811/npu/src).
   It is based on Vela 0.25.0, which incorporates the Android library patch.
2. Set `droiddeck.qairtJniLibs` in `local.properties` to a local `jniLibs`
   root containing matching Bionic `arm64-v8a/` QAIRT libraries
   (`libQnnHtp.so`, `libQnnSystem.so`, `libQnnHtpV79Stub.so` or `libQnnHtpV81Stub.so`,
   `libQnnHtpPrepare.so`, plus their release dependencies).
3. Stage runtime assets under the app's private `files/npu/vela/` directory
   (`files/npu/vela37/` is also accepted as a fallback):

   | Relative path | Contents |
   | --- | --- |
   | `adsp/` | Matching `libQnnHtpV79Skel.so` or `libQnnHtpV81Skel.so` |
   | `graphs/v79/` or `graphs/v81/` | Matching Vela `.bin` graph contexts and aliases |
   | `layers/` | `VkLayer_VELA_npu.json` + `libVkLayer_VELA_npu.so` (or `npusr` pair) |

The Linux Vela installer is not an Android installer. Use Android Bionic
QAIRT libraries, not the libraries built for the Linux guest. The bridge
expects already compiled chip-specific graphs. Upstream [Package 38](https://github.com/zrprod9-cmyk/vela/releases/tag/v0.24.0) contains graph contexts for both v79 and v81; only stage the files for the selected chip.
This bridge does not install Package 39 or turn its universal weights into
Android graph contexts.

Only `layers/` is exposed to the guest via `VK_ADD_IMPLICIT_LAYER_PATH`.
On a compatible device with the CuNNy assets installed, **Session menu →
Frame Generation → NPU Upscaling** enables CuNNy for the next session. The
switch is independent of frame generation and applies to all sessions. The
layer only upscales compatible Vulkan surfaces; if it or the service cannot
run, the game continues without NPU upscaling.

For development, explicit session settings `VELA_NPU=1` (FSR 4) or
`VELA_NPUSR=1` (Universal NPU) override the UI choice. The default is
CuNNy HQ when its graphs are available, or CuNNy otherwise.
`VELA_NPUSR_MODEL` can select a different model. `DD_NPU_POWER_MODE` selects `auto` (default), `eco`, or `perf`.
Do not commit QAIRT libraries or graph binaries to this repository.

## Device verification

Tested on an unrooted Lenovo Legion Y700 Gen 5 (Snapdragon 8 Elite Gen 5 /
SM8850P, Hexagon HTP v81, SELinux enforcing) with this branch +
https://github.com/zrprod9-cmyk/vela/pull/16, Vela v0.23.1 (Package 37 v81), QAIRT 2.48 Bionic libraries, and
DD-Turnip 1.2.0 in *Cyberpunk 2077* (`960x540 -> 1920x1080`, `model=fsr4fast`,
`npuexact=0`):

- All 53 graph sockets bound and healthy across `auto`, `eco`, and `perf`.
- GPU `fsr4fast` baseline (`35.7 -> 36.5 °C`): `24.84 avg / 19.19 min / 32.17 max FPS`.
- NPU `fsr4fast` (`perf`, `29.9 -> 32.5 °C`): **`33.26 avg / 24.45 min / 45.89 max FPS`**, HTP p50 `3.591 ms`, 0 GPU fallbacks.
- NPU `fsr4fast` (`auto`, `32.5 -> 35.1 °C`): **`31.58 avg / 21.86 min / 44.06 max FPS`**, HTP p50 `4.449 ms`, 0 GPU fallbacks; power vote withdrawn 3.04 s after idle and cleanly restored on resume.

## Related PRs

- Companion Vela PR: https://github.com/zrprod9-cmyk/vela/pull/16
- Independent of [#3674](https://github.com/Droid-Deck/DroidDeck/pull/3674)
  (Hexagon DSP motion estimation for LSFG; both use optional `libcdsprpc.so`)
  and [#3399](https://github.com/Droid-Deck/DroidDeck/pull/3399).
