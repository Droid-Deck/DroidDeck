# Neural upscaling on the Hexagon NPU

Reference: [Winlator-NeuralScale](https://github.com/michaelisomer-cyber/Winlator-NeuralScale), a Winlator fork that
runs AMD FSR 4 on the Qualcomm Hexagon HTP through QNN, with GPU (DP4a) FSR 4 / XeSS / FSR 3.1 fallbacks. This note
records what carries over to DroidDeck, what does not, and what has been built so far.

## How the reference works

A Vulkan layer in the game's process intercepts the game's own upscaler calls (FSR 2/3/4, DLSS through an NGX
bridge, XeSS) via replacement DLLs. Those calls hand over colour, depth, motion vectors, exposure and jitter. The
layer runs the FSR 4 network (INT8, compiled on the device by `libQnnHtpPrepare.so`) on the NPU, with Vulkan passes
before and after it and `AHardwareBuffer` for the hand-off.

## What carries over, what does not

| Piece | In DroidDeck |
|---|---|
| Game-side hook (DLL replacement, NGX/FFX bridges) | The guest runs Steam under FEX and Proton, so the same Windows-side bridge DLLs could apply, but nothing in the repo loads them yet. |
| Temporal inputs (depth, motion vectors, jitter) | Only exist inside the guest. The Wayland compositor (`waylandcomp`, where FSR 1 / SGSR / frame generation run) sees a finished colour frame, so FSR 4 cannot run there. A compositor-side network would have to be a spatial-only super-resolution model, a different thing from FSR 4. |
| QNN runtime and skel libraries | Qualcomm's, not redistributable here. They would come from the user's own QAIRT SDK or a runtime download. |
| FSR 4 weights | AMD's. The reference ships them in its APK; DroidDeck should not copy them without a licence check. |
| DP4a GPU path | Independent of the NPU and the most portable part. Needs the same guest-side hook. |

## Findings: the NPU is reachable from an unprivileged app

Tested on the Retroid Pocket Duo (SM8750, Hexagon v79) and the AYANEO Pocket FIT Elite (SM8750P, stock, no root).

**The node is closed, but there is a supported way around it.**

- `/dev/fastrpc-cdsp` is `0664 system:system` and the two `-secure` nodes are `0644`. A real app uid (checked with
  `run-as` as uid 10185) fails `access(W_OK)`. This is Qualcomm's own `ueventd` setting, not an OEM quirk.
- Qualcomm's `libcdsprpc.so` is not loadable by an app on this firmware: `libcdsprpc.so` and even `libOpenCL.so` fail
  with "not found" from an app namespace, with or without `<uses-native-library>`, and a copy would need private
  system libraries (`libutils`, `libhidlbase`, `libcutils`). So QNN stubs that `dlopen("libcdsprpc.so")` fail today.
- The vendor AIDL service `vendor.qti.hardware.dsp.IDspService/default` (process `dspservice`, uid `system`) opens
  the node on behalf of callers. From the app, `AServiceManager_checkService` returns it,
  `getNewDSPSession(int)` returns an `IDspManager`, and `openSession(DSPDomain)` returns a `FastrpcDev` whose
  `NativeHandle` carries an open descriptor for `/dev/fastrpc-cdsp`. `readlink` on it gives `/dev/fastrpc-cdsp`.
- On that descriptor, from the app: `FASTRPC_IOCTL_GET_DSP_INFO` (`_IOWR('R', 13, ...)`) succeeds and reports
  unsigned-PD support (attribute 1 = 1). `FASTRPC_IOCTL_INIT_ATTACH` returns `EACCES`, and the kernel logs "untrusted
  app trying to attach to privileged DSP PD". That is the expected outcome: an app must create an unsigned PD
  (`INIT_CREATE`) instead of attaching to the root PD.

Wire format that worked (transaction codes are the AIDL order): `IDspService` 1 = `getNewDSPSession(int)`;
`IDspManager` 2 = `openSession`. The `in DSPDomain` argument is written as `[1 (non-null)][size][domain]`; domain 3 is
the compute DSP. The reply is `[status][1][size][int][int][NativeHandle: size, fd count, fds, int count]`.
`tools/experiments/npu-fastrpc-probe` reproduces all of it; results go to logcat tag `NPUPROBE`.

### AYN Thor (QCS8550, Hexagon v73, Android 13, release-keys): closed

- `/dev/adsprpc-smd` is `0664 system:system` and `open(O_RDWR)` from an app gives `EACCES`. There is no
  `/dev/fastrpc-cdsp`.
- There is no `IDspService` here. `checkService` returns null, and SELinux logs a `find` denial for
  `untrusted_app` on `default_android_service`.
- `dlopen("libcdsprpc.so")` fails with "not found" even with `<uses-native-library>` declared.
- So no route was found on this device without root. SELinux is enforcing here, which is the case the 8 Elite tests
  could not cover.

### How BananaNative's PR (moceure/BananaNative #703) gets in

It declares `<uses-native-library android:name="libcdsprpc.so" android:required="false"/>`, then
`dlopen("libcdsprpc.so")`, `remote_handle_control(4, {domain 3, enable 1})` to request an unsigned PD, and an
`ADSP_LIBRARY_PATH` that puts the app's own `adsp` directory first so the DSP can load the HTP skel from the app.
That only works on firmware that exposes the vendor library to apps; its logs are from a Xiaomi phone on a v81 SoC.
It does not work on the three Qualcomm-reference style builds tried here (Duo, FIT Elite, Thor), where the library is
invisible to app namespaces. Useful from it, if the NPU path goes ahead: a process-wide ref-counted QNN HTP runtime
shared by two users, zero-copy `AHardwareBuffer` DMA-BUF registration, a thermal power tier (turbo, balanced, low)
with hysteresis, and clamping the ADPF target duration to the frame-generated output period so the PowerHAL does not
halve a 2x frame-generated game. Its MIT-licensed GLSL for flow, splat and blend is a possible reference for DD-FG.
Its QNN graph binaries come from a companion repo; where they derive from is a licence question.

Caveats:

- SELinux is permissive on both devices (dev-keys builds). On an enforcing production build, `untrusted_app` may not
  be allowed to find `IDspService`, and that has not been tried.
- Nothing has run on the NPU yet. A descriptor and a capability query are not a graph execution.
- The reference fork does not need any of this on devices where the node is world-writable.

## Built so far

- `gpu/NpuInfo.kt`: maps the SoC model or board platform to a Hexagon generation (v68 to v81, with the VTCM size the
  reference caps `vtcmSizeInMB` to), checks whether the app's uid can open the FastRPC node (or the DSP service that
  can hand it over), and whether the QNN libraries are bundled. Shown as an "NPU" section in Device info.
- `NpuInfoTest`.

## Next steps, in order

1. Create an unsigned PD on the brokered descriptor (`INIT_CREATE`, with the DSP-side `fastrpc_shell_unsigned_3`) and
   invoke one remote call. Qualcomm's open-source userspace library (`quic/fastrpc`, BSD-3) implements this; it would
   be built as the app's own `libcdsprpc.so`, with the device open replaced by the binder call above. QNN stubs
   resolve `libcdsprpc.so` from the app's library directory, so they would pick it up unchanged.
2. Run a QNN HTP graph with the user's own QAIRT libraries (v79 skel for the 8 Elite) to prove an end-to-end NPU run.
3. Check the binder route on an enforcing 8 Elite build and on an 8 Elite Gen 5 device. Thor (v73) has no route at all.
4. Decide the hook point. Guest-side (Winlator's approach) is the only one that can run FSR 4; compositor-side
   limits it to spatial super-resolution.
5. GPU-only FSR 4.1 Lite (DP4a) behind the hook, since it needs no NPU access and exercises the same plumbing.
6. Per-architecture QNN cache directories (`v73/`, `v75/`, `v79/`, `v81/`) and a fallback to the GPU path whenever
   `NpuInfo.usable` is false.
7. Licence review of AMD weights and Qualcomm binaries before anything is bundled or downloaded.
