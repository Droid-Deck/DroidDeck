# NPU frame generation

Frame Generation's **NPU** engine (engine kind 3) interpolates SDR RGBA8 games on the Hexagon NPU without
Lossless Scaling. It runs Practical-RIFE v4.15-lite through Qualcomm QNN HTP as one fused graph and keeps the
GPU's work to a small pack pass, a decode pass and the per-frame warp.

## Flow

- `fge_process` packs the previous and current frame into the graph's `288x160x7` uint8 input, copies the current
  frame into the two-frame history, submits the command buffer halfway (`vkp_submit_recorded`) and waits for it.
- The worker's `wl_fsr4_qnn_multi` graph runs the RIFE graph on the HTP. Flow (FP16, `288x160x4`) and mask
  (`uint8`, `288x160`) are then decoded into sampled textures.
- `fge_generate` records the warp shader once per generated frame. For 2x the flow is used at t=0.5; for 3x/4x the
  shader uses the same bidirectional flow with symmetric linear offsets.
- The first frame only fills history, and the graph loads on a background thread. Until both are ready the engine
  plans zero generated frames and the real frame is presented normally.

The QNN libraries come from `UpscaleComponent`'s pinned download or from the phone's own QNN runtime, matching the
runtime `UpscaleComponent.npu()` selected. Bundled runtime files are copied and SHA-256 verified into the app's
private `files/npu_fg/runtime/` tree before the compositor loads them; the phone's runtime is loaded from the vendor
libraries. The RIFE graph is downloaded once from Vela's Package 38 NPU archive (`vela-npu-user-38.tar.zst`, pinned
SHA-256) into the private `files/npu_fg/<htp>/rife415_lite_288x160_pyr_gs16_b23.bin`; the v73/v75 build uses the root
`graphs/` copy and v79/v81 use their matching folders. No QAIRT or graph binaries are committed to the repository.

The native loader uses the runtime chosen by the app first and retries the other runtime once if loading fails. Reapplying
the NPU engine restarts it when it previously reported a problem, so a runtime or graph pairing that became usable later
does not need a session restart.

## Limits

- SDR 8-bit only. HDR frames follow the compositor's existing 8-bit fallback.
- Everything after the pack pass is synchronous on the compositor thread: the split submission waits for the GPU and
  then `QnnGraph_execute` blocks until the HTP answers. A future revision can move this to the queued path the LSFG
  NPU engine uses.
- The graph holds its VTCM from load to close. Switching frame generation engines stops the previous engine; a
  scaling filter that also owns the NPU shares it only after its own VTCM accounting is wired to this engine.
- The model and the flow/mask layout come from Vela's NPU FrameGen work. The shaders here are a reduced SDR port of
  Vela's `pack_rife`/`decode_rife`/`warp_mlfi` passes.

## Files

| File | What |
| --- | --- |
| `app/src/main/cpp/framegen/npu/npu_fg_engine.cpp` | Vulkan resources, split submission, QNN worker, pack/decode/warp |
| `app/src/main/cpp/framegen/npu/shaders/*.comp` | GLSL sources of the three compute passes |
| `app/src/main/cpp/framegen/npu/npu_fg_spv.hpp` | Generated SPIR-V headers (`tools/npu-fg/gen_spv.py`) |
| `tools/upscale/layer/fsr4_qnn.c` | `wl_fsr4_qnn_multi_*` precompiled multi-output context loader |
| `app/src/main/java/com/droiddeck/launcher/gpu/NpuFgGraph.kt` | Graph download/selection and verified private runtime staging |
| `app/src/main/java/com/droiddeck/launcher/ui/FrameGenMenu.kt` | NPU engine option and download status |
