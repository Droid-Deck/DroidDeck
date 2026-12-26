# DroidDeck on Mali (Pixel 9 Pro) through Venus

Venus implementation notes and historical prototype measurements from a Pixel 9 Pro
(Tensor G4, Mali-G715, Android 17). These October prototype results do not validate
the current DroidDeck integration.

## Status (2026-10-08, night)

Prototype 13 is the APK on the phone, a release build (not debuggable).
Prototypes 12 and 13 are published as GitHub prereleases.
Steam Big Picture shows a clean, live picture, and Slay the Spire 2 runs at about 40 fps.

Direct3D 9-11 games run through DXVK.
Test game: Hollow Knight Silksong (Unity, D3D11), app id 1030300.
- Prototype 12: 35-40 fps in game, stable, with good audio. The phone was not throttling.
- Prototype 13 (cached frame readback, see Performance): 45-52 fps, averaging 47-52.

Done and verified on the phone:
- The Mali compatibility layer (`tools/venus/layer`) loads and reports the six features DXVK requires.
- DXVK accepts the GPU and creates its device. D3D11 runs at feature level 11_0.
- Silksong loads and plays.
- The APK carries the layer and the Venus ICD; nothing on the phone is installed by hand any more.

Fixed: a crash in the Venus guest driver, about 20 s after launch, with a black screen until then.
- Where: `vtest_vcmd_submit_cmd2` (`src/virtio/vulkan/vn_renderer_vtest.c`), on the `dxvk-submit` thread inside `vkQueueSubmit2`.
- What: it reads `batch->syncs[1]->sync_id` and `syncs[1]` is the pointer `0x1`.
- Cause: two threads submit to the same queue at once.
  - Venus's async present thread (`vn_wsi`) makes the WSI submits. On vtest, `vn_wsi_fence_wait` drops the queue lock while it waits on a fence.
  - It assumes one submit per swapchain. But `wsi_queue_submit2_unordered` makes a second, empty submit for DXVK's present fence.
  - DXVK's thread passes `vn_wsi_flush` in that window and submits at the same time.
  - Both use the per-queue scratch buffer `queue->storage`. The empty submit's `sync_vals[0] = 1` lands on DXVK's `syncs[1]`.
  - gamescope and Zink use no present fences, so Steam and Slay the Spire 2 never hit it.
- Fix: `vn_queue_submit` holds a new per-queue `submit_mutex`. Verified with Silksong.

Other open problems:
- Steam's UI blocks 30 s at a time on `IClientFriends::GetVoiceMicrophoneVolume`. A launch looks stuck on "Launching" even after the game died.
- The render server aborts ("pthread_mutex_lock called on a destroyed mutex") when a context dies after an error. Not fixed.
- The phone runs short of memory: about 1-2 GB free during a session. BC decoding makes textures 4-8x bigger.
- Prototype 13 is not debuggable, so private-storage access through `adb run-as` is unavailable.
  - To debug again: add `debuggable true` to the `release` build type in `app/build.gradle`, rebuild, reinstall. Keep it out of commits.
  - A debuggable build shows a harmless "not 16 KB-compatible" dialog.

## Performance

How a game frame reaches the screen (Silksong, 1280x720):
1. The game draws through Venus. gamescope's WSI layer turns its X11 window into a Wayland surface on gamescope.
2. Venus's present thread (`vn_wsi[0,0]`) runs WSI's software path (`MESA_VK_WSI_DEBUG=sw`).
   - It blits the image into a host-visible buffer, waits for the GPU, and `memcpy`s the buffer into a `wl_shm` buffer (3.6 MB).
3. gamescope uploads that `wl_shm` buffer into a texture (patch 0927), composites, and hands a dma-buf to the app.
4. The app's compositor draws it at 60 Hz. Its own work is about 2-3 ms a frame (`wayland.log`, `perf` lines).

Measured with `tools/venus/measure-present.patch`:

| Per frame | Prototype 12 | Prototype 13 |
|---|---|---|
| Frame interval | 26-29 ms | ~20 ms |
| `memcpy` out of the readback buffer | 7-10 ms (~400 MB/s) | ~1.3 ms, cache sync included |
| Present thread total | 17-20 ms | ~12 ms |
| GPU fence waits (two per present) | ~4 ms | ~4.5 ms |
| Game blocked in `vn_wsi_flush` | ~0.4 ms | ~0.01 ms |

Why the copy was slow: Venus hid Mali's cached memory type.
- Mali's native types (`memtypes` probe): 0 = device-local, host-visible, coherent (uncached); 1 = device-local, host-visible, cached (not coherent).
- `vn_physical_device_init_memory_properties` strips host-visible from cached types that are not coherent, and labels type 0 "cached" for app compatibility.
- So WSI's readback buffer landed on uncached memory, and the CPU read it at ~400 MB/s.

The fix (prototype 13):
- Venus allocates WSI's readback buffer in the hidden cached type (`vn_wsi_memory_type_index`). Apps still never see that type.
- The vtest renderer keeps that buffer's dma-buf fd and implements flush and invalidate as `DMA_BUF_IOCTL_SYNC`.
- WSI calls `vkInvalidateMappedMemoryRanges` before every CPU read of a frame (Wayland and X11 software paths).
- The render server allocates cached memory types from the cached dma-buf heap (`/dev/dma_heap/system`).

What is left on the present thread (~12 ms):
- ~4.5 ms in two GPU fence waits. WSI makes a second, empty submit for DXVK's present fence, and Venus waits on each.
- ~6 ms in those two submits and their Venus round trips.
- Thread sample (`top -H`, prototype 12): no thread at 100%. Game main thread 48%, `vn_wsi` 30%, `dxvk-frame` 30%, Unity render thread 25%.
  - `dxvk-frame` mostly waits for presents; 30% CPU looks like Venus polling in its semaphore waits.

## Repository entrypoints

- `tools/venus/ci-build.sh`: guest ICD and Android server build.
- `tools/venus/build-layer.sh`: compatibility layer build, run by every APK build.
- `tools/venus/release.env`: Venus component pin consumed by APK builds.
- `.github/workflows/build-venus.yml`: Venus component artifact workflow.
- `tools/gamescope/build-in-arch.sh`: patched gamescope build.
- `tools/gamescope/release.env`: gamescope component pin consumed by APK builds.
- `.github/workflows/build.yml`: APK build and regression tests.

## How it works

The session's Linux processes (glibc) cannot load Mali's Android (bionic) Vulkan driver.
Venus bridges them:

1. The guest loads Mesa's Venus ICD (`libvulkan_virtio.so`) with `VN_DEBUG=vtest`.
2. The ICD serializes Vulkan calls over a unix socket: `files/venus/vtest.sock`.
3. virglrenderer's `virgl_test_server --venus --no-virgl` runs on the Android side as an app child process.
4. Per client, it forks `virgl_render_server`, which replays the calls on Mali's system Vulkan driver.

For Wine games, the Mali compatibility layer sits between DXVK (via winevulkan) and the Venus ICD.

The app's own compositor uses Mali's system driver directly.

## Mali compatibility layer (`tools/venus/layer`)

Why: DXVK 3.1.1 refuses any GPU without six features, and Mali-G715 has none of them.
The list comes from `dxvk/dxvk_device_info.cpp`, `getFeatureList`, compared with `vulkaninfo` through Venus.
Everything else DXVK requires is present: Vulkan 1.4, geometry and tessellation shaders, maxPushConstantsSize 256.

What it does, per feature:
- `fillModeNonSolid`: LINE and POINT polygon modes draw as FILL.
- `multiViewport`: reports maxViewports 16. Pipelines and `vkCmdSet{Viewport,Scissor}[WithCount]` keep only the first.
- `robustBufferAccess2`: the device gets `robustBufferAccess` (version 1) instead.
- `shaderClipDistance`: emulated per pipeline.
  - The last pre-rasterization stage writes the distances to a free varying location.
  - The fragment shader reads them and runs `OpKill` when one is negative.
  - Only when that stage is the only one using distances and the fragment shader's code is known.
  - Otherwise the distances are dropped. Depth-only passes lose clipping too.
  - DXVK passes shader code inline (`VkShaderModuleCreateInfo` in the stage), so its pipelines qualify.
  - Mali has no `graphicsPipelineLibraryIndependentInterpolationDecoration`, so DXVK compiles whole pipelines and the layer sees both stages.
- `shaderCullDistance`: dropped.
- `textureCompressionBC`: BC1-BC7 images are created as RGBA8, R8, RG8 or RGBA16F.
  - Every upload into one is decoded on the CPU with `bcdec` while the copy is recorded.
  - The source must be memory the application has mapped; DXVK's staging memory is.
  - Decoded texels go through the layer's own staging buffers, recycled when the command buffer is reset.
  - Copies from a BC image into a buffer, and between BC and uncompressed images, are skipped with a warning.
- `dualSrcBlend`: reports maxFragmentDualSrcAttachments 1. DXVK 2.x and 3.x require it for D3D11.
  - Fragment outputs with `Index 1` become Private, in shader modules and in inline stage code.
  - SRC1 blend factors become source alpha: `SRC1_COLOR` and `SRC1_ALPHA` → `SRC_ALPHA`, their `ONE_MINUS_` forms → `ONE_MINUS_SRC_ALPHA`.
  - Pipelines and `vkCmdSetColorBlendEquationEXT` both.
  - Why alpha: output 0's color is the paint, its alpha is the usual coverage. Per-channel coverage collapses to one value; blending stays plain alpha blending, not tinted by the paint.

What it changes on every device it looks after, though nothing is missing:
- Render passes without attachments get at most 4096×4096 and one layer (`draw.c`).
  - DXVK begins them at the largest framebuffer size: 32768×32768 with 256 layers on a Mali-G610.
  - The tiler sets up for all of it. In one D3D9 game the render server grew by 1.1 GB within one to two seconds, until the kernel ended the context (`Not allocating new chunk for heap`) and the device was lost.
  - Such a pass only has side effects (occlusion queries, storage writes). Draws outside 4096×4096 lose them.

Limits the layer lowers:
- `maxBoundDescriptorSets`: at most 8 on ARM's driver (vendor `0x13B5`), whatever the driver reports.
  - The Mali-G715 driver on a Pixel 9 Pro XL accepts a vkd3d-proton pipeline layout of 10 sets and then crashes the render server in `vkCreatePipelineLayout` (`hal::halp::resource_table_layout::init`, fault address `0x900000018`).
  - The function keeps one 32-bit value per set in an 8-entry stack array. Entries 8 and 9 overwrite the first set layout pointer with `0x0000000900000008`, which `init` then reads.
  - vkd3d-proton checks `maxBoundDescriptorSets` before it creates a layout (`vkd3d_create_pipeline_layout`), so with 8 it fails that root signature with an error instead.

The SPIR-V version the driver gets:
- The phone's own driver compiles the guest's SPIR-V, and its compiler is old: on the MT6897
  Mali-G615 (r44p1, "Vulkan 1.3.247") it dies with a null read in `cmpbe_v2_compile_multiple_shaders`
  while compiling a pipeline, and the render server dies with it, so every guest client that
  draws loses its device.
- Zink writes SPIR-V 1.6 for any Vulkan 1.3 device (`zink_screen.c`: `spirv_version` from the
  device's version), and SPIR-V 1.4 changed the entry point's interface: it has to list every
  global variable, not only the input and output ones.
- The layer therefore lowers every module to SPIR-V 1.3 before the driver sees it: the version
  word, the interface list (back to the input and output variables) and `OpTerminateInvocation`
  (SPIR-V 1.6's name for `OpKill`). This covers shader modules, and code given inline to
  graphics and compute pipelines.
- A module that uses something 1.3 cannot express is left alone and the layer says so in its
  log: a `ShaderViewportIndex` capability, the Vulkan memory model, `OpCopyLogical`, an
  `OpSelect` of a structure or array, the newer loop controls and image operands, or a
  capability, decoration or instruction that became core later without the extension 1.3
  needs for it (`ShaderNonUniform` without `SPV_EXT_descriptor_indexing`).
- The version cap runs on every device the layer is active on; clip and cull distances are
  only taken out where the layer emulates them. `DROIDDECK_MALI_COMPAT=0` turns both off.
- This is what Dawn ("Disable SPIR-V 1.4 on Android ARM"), ANGLE (`supportsSPIRV14`) and naga
  (`AVOID_SPIRV_COPY_LOGICAL`) do for a proprietary compiler they cannot trust.
- Render node: Zink binds a GBM or DRI screen (KWin, Xwayland's glamor) to the Vulkan device
  whose `VkPhysicalDeviceDrmPropertiesEXT` render node matches the screen's DRM fd. Venus over
  vtest reports none, so KWin 6.8, which has no QPainter compositor, drew nothing on Desktop.
  When the driver reports no render node, the layer reports the stand-in node's numbers
  (`DD_DRM_STANDIN=/dev/mali0`, bound into the guest as `/dev/dri/renderD<minor>`). The
  extension stays unlisted, and the layer is off in gamescope, so gamescope keeps its no-DRM path.
  Venus gets the stand-in node only in Desktop sessions. Steam and program sessions keep running
  without one, so their Xwayland, Zink and gamescope paths stay as they were.

Geometry shaders:
- The Mali-G610's driver (r38p1) crashes compiling Zink's geometry shaders, always at the same
  place (SIGSEGV at 0x40 in `cmpbe_v2_compile_multiple_shaders`): its shader for `GL_QUADS`, and
  a GLSL geometry shader that only passes triangles on.
- A geometry shader that only passes triangles on, from a plain Vulkan program, does not crash it
  but draws nothing, in SPIR-V 1.0, 1.3 and 1.6, with and without the layer.
- Zink writes them in SPIR-V 1.6 with the Vulkan memory model, which the version cap leaves alone.
  Lowering them would not help, since the plain shader draws nothing at 1.0 and 1.3 either.
- On ARM GPUs the layer reports no `geometryShader` to Zink (engine name `mesa zink`). Mesa then
  splits quads into triangles itself, and Zink still offers OpenGL 3.2. DXVK keeps the feature: it
  needs it for D3D10 and 11.
- `DROIDDECK_MALI_COMPAT_NO_GS=0` keeps the feature for Zink, `=1` hides it from every application.

Files:
- `layer.c`: loader plumbing, feature and limit reporting, device creation, the hook table.
- `pipeline.c`: pipelines, shader modules, viewports.
- `spirv.c`: the SPIR-V rewriter for clip and cull distances and the second blend source, and the version cap.
- `bc.c`: BC formats, images and uploads.
- `VkLayer_droiddeck_mali_compat.json`: implicit layer manifest.

When it is active:
- Only in Wine processes (`WINEPREFIX` set), and only for features the GPU lacks.
- `DROIDDECK_MALI_COMPAT=1` forces it on, `0` off. `DROIDDECK_MALI_COMPAT_DISABLE=1` keeps the loader from loading it.
- Wine's own `explorer.exe` uses Zink, so it gets the layer too.
- It logs one line per device: `droiddeck-mali-compat: emulating …`.
- When active, if the driver lacks `vkGetDeviceBufferMemoryRequirements`, the layer tries the corresponding `vkGetDeviceBufferMemoryRequirementsKHR` entry.

How it ships:
- Every APK build compiles `layer/` with `tools/venus/build-layer.sh` into `assets/linuxfs/usr/local/…`
  (CI's components job and `tools/build_local.sh`). `ci-build.sh` no longer packs it, and the copy in
  older `venus.tzst` bundles is not extracted, so a merged layer change ships without a new bundle.
- The builder verifies the Vulkan, SPIR-V and bcdec header contents against pinned hashes before compilation.
  Local builds snapshot the layer sources and builder before selecting CI components or compiling locally.
  If those inputs change before the runtime manifest is recorded, rerun `tools/build_local.sh`.
- Both CI and local builds use `build-layer.sh extract` to unpack only the pinned ICD/server and
  preserve the tree-built layer. A missing layer or mismatched manifest fails packaging.
- `SessionFiles.kt` stages both files into the guest at every session start (its `optional` list).
  - Guest paths: `usr/local/lib/droiddeck-mali/` and `usr/local/share/vulkan/implicit_layer.d/`.

Not done yet:
- Unit tests for the clip and cull distance rewriter. It is untested beyond DXVK's shaders, and unknown whether Silksong's shaders used clip distances at all.
  - The dual-source rewrite has them: `tools/tests/test_mali_compat_layer.py`.
  - The version cap has them: `tools/tests/test_mali_compat_spirv.py`.
- Performance: BC decoding on the CPU makes loads slow. A compute-shader decoder would be the next step.

## Changes on the branch

App (Kotlin/C):
- `session/VenusComponent.kt` (new): on a non-Adreno GPU, starts the vtest server and stages the ICD to `files/venus/`.
  - It sets the guest env: `VK_ICD_FILENAMES`, `VN_DEBUG=vtest`, `VTEST_SOCKET_NAME`, `MESA_VK_WSI_DEBUG=sw`.
- `session/SessionService.kt`: uses the Venus env instead of the Turnip ICD, and adds the component.
- `gpu/TurnipDriver.java`: the compositor uses the system Vulkan driver on non-Adreno.
- `cpp/waylandcomp/src/vk_present.c`:
  - Enables only the dma-buf extensions the driver has.
  - Logs the driver's full extension list.
  - Gives a zero row pitch a packed 64-byte row (gamescope's 1x1 root buffer).
- `gpu/GpuInfo.kt`, `FrontEndActivity.kt`, `core/DeviceReport.kt`: wording, plus a "Venus" line in `device.txt`.
- `session/SessionFiles.kt`: stages the Mali compatibility layer when the APK carries it.
- `tools/linuxfs/preload/venus.c` (new, part of `libddsession`): unsets `LIBGL_KOPPER_DISABLE` when `VN_DEBUG` has `vtest`.
  - Steam's `steamwebhelper.sh` sets it unconditionally.
  - Without kopper and without DRI3, Zink gets no GL context, and the Steam UI crash-loops.
  - Steam restores that script when it verifies its install, so it cannot be edited.

`tools/venus/mesa-venus-vtest.patch` (Mesa 26.2.4, guest side):
- No `VK_EXT_physical_device_drm` under vtest. gamescope otherwise demanded a primary node.
- Sync-fd export for fences and semaphores under vtest: a CPU wait that returns -1 (already signaled). gamescope requires `VK_KHR_external_semaphore_fd`.
- WSI skips attaching a -1 sync file to a dma-buf.
- `vn_queue_submission_init_syncs` submits only the sync slots it filled.
- Timeline semaphores free all `queue_count + 1` renderer syncs. Upstream freed one too few and leaked a vtest sync each.
- `vn_queue_submit` runs under a per-queue `submit_mutex`. The async present thread raced the app's submits; see Status.
- Pipelines are created synchronously under vtest, on the thread that created the device too.
  - Upstream sends that thread's creates without waiting and assumes they succeed. A phone's Mali driver can refuse one, and the render server then has no object for the id.
  - The next command that names it, such as `vkCmdBindPipeline`, is fatal to the whole context. A Mali-G52 MC2 lost Steam's web helper this way two seconds after Big Picture appeared.
  - Waiting returns the driver's error to the application, and Venus frees the failed handles.
- WSI's CPU readback buffer goes to Mali's hidden cached memory type; see Performance.
  - `vn_physical_device`: keeps the renderer's real memory flags, and picks the hidden type under vtest.
  - `vn_renderer_vtest.c`: flush and invalidate of incoherent memory are `DMA_BUF_IOCTL_SYNC` on the bo's dma-buf.
  - WSI common code: `vkInvalidateMappedMemoryRanges` before every CPU read of a frame.

`tools/venus/measure-present.patch`: per-frame present timings on stderr, applied on top for `MEASURE=1` builds only.

`tools/venus/virglrenderer-android.patch` (virglrenderer 1.3.0, host side):
- Mali on Android can import dma-bufs but cannot export any memory.
  - Buffers report dma_buf features 0x4 (importable only); opaque fd reports nothing.
  - virglrenderer's minigbm fallback does not exist on Android.
- On Android the server allocates the dma-buf itself and imports it.
  - Source for coherent types: `/dev/dma_heap/system-uncached`, then `/dev/dma_heap/system`, then an `AHardwareBuffer` fd.
  - Uncached because Mali here is not cache-coherent with the CPU, and nobody calls `DMA_BUF_IOCTL_SYNC` on coherent memory.
  - The guest maps coherent memory without syncs, and on the cached heap frames tore at cache-line granularity: the streaks.
  - Cached types (not coherent) come from `/dev/dma_heap/system`. Whoever maps them syncs through the dma-buf.
  - The fd rides the existing udmabuf plumbing.
- Image and buffer queries report "importable dma-buf" as exportable too. gamescope keeps only exportable modifiers.
- Exports of any memory type go through that allocator.
- Logs what the driver reports, and failed allocations.

`tools/venus/virglrenderer-log-refused-pipeline.patch`: when the driver refuses a graphics or compute pipeline, the render server logs the `VkResult` and the number of pipelines.

`tools/gamescope/patches/0927-shm-buffers-upload-every-commit.patch`:
- Xwayland has no glamor here, so it reuses about three wl_shm buffers with new pixels.
- gamescope cached one texture per buffer, copied at first import.
- The screen cycled through three stale frames: the flicker. Input and audio still worked.
- The patch caches dma-buf textures only, and uploads shm buffers on every commit.
- See `tools/gamescope/PATCHES.md`.
- The session stages gamescope from the APK assets every start, so it needs an APK rebuild.

## Build

Run workflows on the branch being tested:

1. Build the Venus component with `.github/workflows/build-venus.yml`. Its `venus`
   artifact contains `venus.tzst` and its SHA256. For a local Linux build with Docker,
   the Android NDK, Meson and Ninja, run:
   `ANDROID_NDK_HOME=/path/to/ndk WORK="$PWD/venus-work" bash tools/venus/ci-build.sh`.
2. After gamescope patches change, run `.github/workflows/build-gamescope.yml`.
   Leave its tag input empty for an artifact-only build. This runs
   `tools/gamescope/build-in-arch.sh` in an Arch Linux ARM container and produces
   `gamescope.tzst` and its SHA256.
3. Publish component bundles and update their repository, tag and SHA256 pins in
   the corresponding `release.env` before building an APK that fetches them.
   Building Venus alone does not rebuild gamescope or the APK.
4. Push the branch for `.github/workflows/build.yml` to prepare pinned components,
   compile the APK and run Android, Python and native tests. For a configured
   local environment, `tools/build_local.sh` fetches the same pinned inputs and
   builds the APK.

Release APKs remain non-debuggable. Private-storage debugging requires a separate
local development build; exported session logs work with standard builds.

## Device validation

Install a compatibly signed APK with `adb install -r /path/to/build.apk`. Start a
Steam session with Mali (Venus) selected in Setup. Check the exported session
folder under `/sdcard/Download/DroidDeck/`:

- `session.log`: gamescope, Steam and game output.
- `venus.log`: vtest and render server output.
- `wayland.log`: compositor frames and windows.
- `events.jsonl`: `frame.first` records the first displayed frame.
- `crash.log`: crash diagnostics when available.

Use `tools/droiddeckctl` for diagnostics on standard builds. The
`tools/venus/guest-vulkaninfo.sh` helper requires a configured development build.
Stop the session through DroidDeck to collect the final Steam logs.

Validate Steam UI rendering and a game on real Mali hardware, then check Adreno
regressions. Historical prototype results do not replace testing a new APK.

## Failure history (prototype → cause → fix)

1. Official APK installed → Turnip ICD, no GPU → install the prototype.
2. gamescope: "physical device has no primary node" → Mesa: drop `EXT_physical_device_drm` under vtest.
3. gamescope: missing `VK_KHR_external_semaphore_fd` → Mesa: CPU-wait sync-fd export.
4. Hang on loading: server "minigbm_allocation is not enabled" → virgl: relax the export check. Not enough: Mali exports nothing.
5. Same hang → virgl: allocate a dma-buf (dma-heap or AHB) and import it.
6. gamescope assert `modifiers.size() > 0` → virgl: report importable dma-buf as exportable; route exports through the allocator.
7. Updater "zink: could not create swapchain"; Xwayland has no glamor, so no DRI3 → `MESA_VK_WSI_DEBUG=sw`.
8. steamwebhelper restart loop, "failed to acquire a gl context" → `venus.c` preload unsets `LIBGL_KOPPER_DISABLE`.
9. Frames reach the compositor but "0 windows open" and the overlay stays → compositor: fix stride 0 on gamescope's 1x1 root buffer.
10. Sign-in screen shows, with dash streaks across it → virgl: allocate from the uncached dma-heap.
11. Picture looks frozen or flickers between old frames, though clicks play sounds → gamescope patch 0927.
12. Steam sign-in and Slay the Spire 2 at about 40 fps. Silksong: "d3d11: failed to create factory"; DXVK skips the GPU for `fillModeNonSolid` → the Mali compatibility layer.
13. Silksong: D3D11 starts, black screen, then a crash in Venus's `vtest_vcmd_submit_cmd2` → Mesa: serialize queue submits against the async present thread. Silksong plays at 35-40 fps.
14. Silksong held at 35-40 fps; Venus's present thread spent half its time copying frames from uncached memory → cached readback buffer (prototype 13), 47-52 fps.

## Next steps

1. Performance, measured first with `MEASURE=1` (see Performance):
   - The two GPU fence waits and two submits per present (~10 ms on the present thread).
   - The `dxvk-frame` thread at 30% CPU, probably Venus polling in semaphore waits.
2. Silksong: check BC textures look right and loading time is bearable.
3. Test more games on different engines: GameMaker, FNA (Celeste, Stardew Valley), Unity D3D9, Godot. Fix shared gaps in the layer, never per game.
4. Direct3D 12 games use VKD3D-Proton, which has its own requirement list. Check it the same way.
5. Clean up: delete `droiddeck-env` when debugging is done.
