# LSFG motion estimation on the NPU

LSFG estimates the motion between two game frames, then draws the frames in
between. Both steps run on the GPU, which the game also needs. This option runs
the motion estimation on the device's NPU (Qualcomm's Hexagon compute DSP)
instead. It is off by default.

## Using it

In the frame generation menu, pick LSFG and turn on **Use the NPU**. The choice
is saved with the frame generation mode, so each game can have its own. It
applies to LSFG 3.1 and to LSFG 4. When LSFG 4 is picked but cannot run, because
the DLL is older than 3.3 or its chain cannot be built, LSFG 3.1 takes its place,
on the DSP too while the switch is on. That uses Tier 1 and the saved *HUD hold*
setting, whose toggle shows only with LSFG 3.1 picked. With the switch off,
either model runs on the GPU.

LSFG 4 has a flow scale on the NPU only. The GPU runs it at 30 % of the picture
at most. The NPU takes the scale from the menu, up to a flow of 1280 across and
1280x720 pixels: 8 MB of the DSP's own memory hold every shape of that size.

While **Use the NPU** is on with LSFG 3.1, a second contextual toggle appears
underneath it:
**HUD hold (BacterIA)**. It is off by default, is saved globally and per game,
and can be toggled live in-game without tearing down the NPU session. It runs
the BacterIA neural HUD-hold model
([docs/third-party/bacteria](../third-party/bacteria/README.md), MIT) on the
Hexagon DSP to keep static HUD elements from warping during camera movement.
When it is off, no BacterIA shaders, buffers, or DSP passes are allocated or
run.

The switch is greyed out when the NPU can't be used:

| Message | Cause |
|---|---|
| Checking the NPU | The check is still running. |
| Apps can't use this device's NPU | There is none, it is switched off, it has too little memory, or the system blocks apps from it. |
| This version of Lossless Scaling doesn't work with the NPU | The engine can't read this `Lossless.dll`. |
| The NPU engine didn't start | Anything else. The reason is in the log under `LsfgNpu`, and the last check's status and reason are in `graphics-report.txt` (`lsfg on the npu:`) of every later session's shared logs. |

If the NPU runs out of memory while opening the frame pipeline (`0x7f02`),
the in-game menu suggests trying the next lower **Flow scale**. This setting
applies to all games. Two presets can use the same flow dimensions when
parameters are available for only some sizes, so lowering the scale may
leave memory requirements unchanged. At the lowest scale, try reducing the
game's resolution.
The switch stays on and the engine keeps retrying with your settings.

DroidDeck checks by opening a session on the NPU while the switch is on screen.
There is no list of chips to keep up to date.

Tier 2 (below) is on by default. To turn it off, run
`adb shell setprop debug.droiddeck.lsfg.tier2 0`. It applies from the next time
frame generation is turned on, and a reboot turns Tier 2 on again. When frame
generation starts, the log says `Tier 2 off` or `Tier 2 on`.

## How it works

The NPU path has two tiers. Under either tier, if the NPU has no answer for a
frame, that frame is shown without generated ones; motion estimation never falls
back to the GPU.

### Tier 2 (all of it on the NPU)

When it is turned on, linear RGBA8 display buffers and persistent DMA-BUF
mapping are available, and post-upscaling is not active:

1. The GPU runs a single detile pass (plus any pre-effects) directly into a
   linear RGBA8 input `AHardwareBuffer` and flushes it for external access.
2. On the NPU worker thread, the Hexagon DSP builds all seven luma mipmap
   levels, runs optical-flow motion estimation across up to 6 HVX threads, and
   warps/blends the generated frames directly into linear RGBA8 display
   `AHardwareBuffer` slots acquired from the display layer pool. On native
   portrait panels rotated to landscape (`90` or `270` degrees), the DSP
   pre-rotates both generated outputs and the current real frame directly into
   portrait display slots (`32x32` HVX butterfly + VTCM strip staging,
   ~0.3 ms/frame), and DroidDeck presents them with the inverse
   `ASurfaceTransaction_setGeometry` buffer transform (`ROT_270` / `ROT_90`) so
   the net HWC layer transform is `0` degrees.
3. Finished generated buffers and the real buffer go straight to
   SurfaceFlinger (`SDE | Pipe-1`) with no second Vulkan command buffer,
   submission, fence, or SDM inline rotator (`IWE`) pass.

Tier 2 is on by default (`debug.droiddeck.lsfg.tier2=0` turns it off).
Previously, presenting landscape linear RGBA8
Tier 2 buffers on the Thor's native-portrait 120 Hz display forced Qualcomm's
SDM HWC through its inline rotator (`IWE`), which serialized linear rotation
and capped display scanout at ~62 fps outdoors (107 fps in menus). In a test
build running this HVX portrait pre-rotation kernel, Skyrim at 1280x720 on the
Thor reached 60.1 fps (`x2`, 30->60, 10.8 ms NPU) and 119.2–120.0 fps (`x3`,
40->120, 19.4 ms NPU), plus 120.1 fps (`x4`, 30->120, 28.1 ms NPU) when that
test build bypassed the budget gate below (this branch keeps `1280x720 x4` at
120 Hz on Tier 1).

Frames with large vertical motion (scene changes, menus, a fast camera pitch)
used to send many of a Tier 2 frame's pixels to a slow scalar path on the DSP:
single calls took 100–280 ms, and an answer later than 150 ms drops the NPU
service, which stops frame generation for 3 seconds. Since lsfg-hexagon
`395deca`, each source image has its own VTCM window, placed where its samples
land, so those pixels stay on the HVX path. On the Thor (Skyrim at 1280x720,
`x3`, launched into the game and left for 2 minutes), the engine before it had
9 and 18 calls over 100 ms and 4 and 3 service drops in two runs; with it, two
runs had none, and the slowest call took 53 ms. Motion that no window can hold
(incoherent motion spread far wider than the window) still takes the slow path.

When it is on, Tier 2 runs only if the NPU can do a game frame's work in 80 % of
the time that frame and its generated ones are on screen at the refresh rate, or
at the Adaptive target if that is lower. A game's own frame limit doesn't change
it. The work is estimated from costs measured on the Thor's NPU (4 HVX threads)
at 1920x1080 with flow at 100 %:

| Step | Cost |
|---|---|
| Mipmaps | 1.5 ms (0.85 ms at 1:1, 1.34 ms scaled) |
| Flow | 8.5 ms, scaled by the flow's pixels to the power 0.8 |
| Each generated frame | 13.0 ms (11.4 to 12.1 ms measured) |
| Each generated frame after the first | 6.2 ms more |
| Portrait pre-rotation (90°/270° panel) | 0.75 ms per output frame (`ngen + 1` frames) |
| Cache work | 0.36 ms a frame, 0.18 ms more for each generated frame after the first |
| HUD hold (BacterIA), when enabled | 5.3 ms plus 1.2 ms for each generated frame after the first (scaled by game pixels and 4 / HVX threads) |
| Floor of a call | 9.08 ms for the frame's call, 7.58 ms for each further generated frame's (not scaled) |

The mipmaps, generated frames, portrait pre-rotation, and BacterIA scale with
the game's pixels, and all but the cache work with 4 / the HVX threads.

The NPU does a game frame in one call for the frame (mipmaps, flow, the first
generated frame) and one more call for each further generated frame, and below
1280x720 a call takes longer than its steps. Timed in the app on the Thor at
960x540, the frame's call takes 8.6 to 9.1 ms and a further one 7.6 to 8.0 ms,
where the steps above come to 6.3 and 5.2 ms; at 1280x720 they take 10.4 to
11.3 and 8.9 to 9.9 ms against 10.6 and 9.1, the higher ones as the DSP warms
(near 11.2 and 9.8 once steady). So the estimate of each call is the larger of
its steps and a floor, fitted to that call's time at the DSP's MAX corner at
960x540 and 1152x648 (the same weight each; 1152x648 is one launch). At
960x540 the frame call's floor is up to 0.5 ms over the calls timed and the
further call's up to 0.4 ms under them: a game frame at `x4` was timed at 23.8
to 25.1 ms, against 24.2 estimated. Under 960x540 the calls take less than the
floors (5.4 to 5.5 and 4.2 ms at 768x432, where the steps come to 4.3 and
3.4). The floors were measured with 4 HVX threads on a portrait panel with
flow at 80 % of the picture (768x432 at 960x540), the scale DroidDeck asks
LSFG for; they are not scaled by the thread count, are the same in landscape
and do not move with the flow's size. A floor can only raise the estimate. No
size above 1280x720 has been timed in the app, and the estimate there is the
steps alone.

The HUD hold's time is added to each call after its floor: at 960x540, where
the floors hold, it added 1.2 to 1.4 ms a game frame on the Thor (below).

At DroidDeck's flow scale of 80 % on a Thor (4 HVX threads) at 120 Hz (or
60 Hz where noted), showing landscape / portrait estimates:

| Game size | Multiplier | Refresh | HUD off (land / port) | HUD on (land / port) | Budget | Tier (off / on) |
|---|---|---|---|---|---|---|
| 1920x1080 | x2 | 120 Hz | 20.8 / 22.3 ms | 26.1 / 27.6 ms | 13.3 ms | 1 / 1 |
| 1920x1080 | x2 | 60 Hz | 20.8 / 22.3 ms | 26.1 / 27.6 ms | 26.7 ms | 2 / 2 (1 port) |
| 1280x720 | x2 | 120 Hz | 9.9 / 10.6 ms | 12.3 / 12.9 ms | 13.3 ms | 2 / 2 |
| 1280x720 | x3 | 120 Hz | 18.6 / 19.6 ms | 21.5 / 22.5 ms | 20.0 ms | 2 / 1 |
| 1280x720 | x4 | 120 Hz | 27.3 / 28.6 ms | 30.8 / 32.1 ms | 26.7 ms | 1 / 1 |
| 1152x648 | x3 | 120 Hz | 16.7 / 16.7 ms | 19.0 / 19.0 ms | 20.0 ms | 2 / 2 |
| 1152x648 | x4 | 120 Hz | 24.2 / 24.2 ms | 27.0 / 27.0 ms | 26.7 ms | 2 / 1 |
| 960x540 | x3 | 120 Hz | 16.7 / 16.7 ms | 18.3 / 18.3 ms | 20.0 ms | 2 / 2 |
| 960x540 | x4 | 120 Hz | 24.2 / 24.2 ms | 26.2 / 26.2 ms | 26.7 ms | 2 / 2 |

In portrait at 960x540, Tier 2 took 16.4 to 16.8 ms of NPU time a game frame
at `x3` without the HUD hold and 17.6 to 18.2 ms with it (the table's 16.7 and
18.3 ms), and 24.0 to 24.6 ms at `x4` without it and 25.4 to 26.0 ms with it
(24.2 and 26.2 ms). At 1152x648 `x3` with the HUD hold it took 19.8 ms (the
table's 19.0 ms). At 1152x648 `x4` with the HUD hold the estimate is 0.3 ms
over the budget, so Tier 1 runs there; that case hasn't been timed. At
1280x720 `x2` with the HUD hold it took 12.4 to 13.0 ms, as the table says
(12.9 ms). The DSP's clock vote was on auto in these runs and sat at its MAX
and TURBO corners.

Where the game kept its frame limit (60 fps at `x2`, 40 at `x3`, 30 at `x4`)
the panel showed 120 images a second in those runs, with one exception. At
960x540 `x4` there were stretches short of 120, with the HUD hold and without
it, with the game at its 30 fps, every image computed and the NPU's times
unchanged. Of five sessions that entered the game there, three had one, by
the compositor's ten-second counts. With the HUD hold: about 90 and then 104
to 110 images a second for two minutes after the entry in one, about 91 for
45 seconds in another. Without it: 110 for 20 seconds from 45 seconds after
the entry and for 45 more from 135 seconds after it, where a capture has the
missing images twelve refreshes apart in 92 of 93 gaps. The other two, one
with the HUD hold and one without, showed 120 from twenty seconds after the
entry. The HUD hold adds about 1.3 ms a game frame there (25.4 to 26.0 ms
against 24.0 to 24.6 ms, of a 33.3 ms frame); the stretches are not shown to
depend on it. Outdoors at 1280x720 with frame generation on, Skyrim does
not keep 60 fps on the Thor with or without the HUD hold, on either tier (104
to 106 images a second on Tier 2 with the HUD hold, 96 without it, 91 on
Tier 1 with it, the GPU full in all three).

If the system refuses to map one of Tier 2's buffers for the NPU, Tier 1 runs for
30 seconds, then 60, then 90. After four refusals in one NPU session, Tier 1 runs
until the next session.

### Tier 1 (GPU mipmaps and generate, DSP motion estimation)

Tier 1 runs when Tier 2 is turned off. It also runs when Tier 2 is on but the
budget or a refused map keeps it off, and when post-upscaling is active:

1. The GPU composes directly into the queued NPU input image when no effects
   run, builds the seven linear mipmap levels, and hands them over via
   zero-copy `rpcmem` DMA-BUF buffers.
2. A worker thread passes those persistent file descriptors to the NPU, which
   computes FP16 optical flow across up to 6 HVX threads while the game draws
   its next frame.
3. The GPU generates the intermediate frames from that motion, writing directly
   into display `AHardwareBuffer` storage images when supported (skipping the
   extra layer blit), and presents each frame at its own refresh.

DroidDeck doesn't wait for the GPU in any of these steps, so frame generation
keeps up when the GPU is full. Up to five game frames can be on their way at
once. When the game is faster than the screen can show, DroidDeck makes
as many frames as fit.

HDR frames, and frames composed with a window or pointer on top, still wait for
the GPU and are shown one game frame later.

If the NPU has no answer for a frame, that frame is shown without generated
ones. The GPU does not take over. So if the NPU stops being usable while the
switch is on, LSFG generates nothing until you turn it off.

With Snapdragon GSR, images are generated at the game's own size and each is
upscaled when it is shown. The other filters run before frame generation.

### HUD hold (BacterIA)

When **HUD hold (BacterIA)** is turned on under either tier:

- **Tier 1**: two lightweight Vulkan compute shaders (`bac_pack.comp` and
  `bac_blend.comp`, precompiled to `lsfg_bacteria_spv.hpp`) pack the previous
  and current RGBA frames into linear `rpcmem` staging buffers, submit a single
  DSP RPC (`lsfg_npu_bac_t1`) that computes the recurrent 8-bit HUD hold
  mask (`w4`), and blend protected HUD pixels into the GPU-generated output.
  Both pipelines and staging buffers are allocated lazily on first enable.
- **Tier 2**: the DSP runs BacterIA directly inside its fused Stage 3
  warp/blend pass (`TFG_DO_BACTERIA`), reusing the linear input pair already
  resident on the NPU and blending static HUD pixels in HVX before writing the
  display buffer.

Both tiers use one mask byte per 4x4 source block. After bilinear
interpolation, a pixel whose two source RGB values match exactly gets a
little more protection. For a rounded mask byte `w`, add `floor(w / 16)`
to the blend weight in byte units, saturating at 255. Tier 1 keeps the
fractional part of the original weight. The extra weight is at most 15/255.
A zero mask stays zero, and even a one-code change in any RGB channel keeps
the previous blend. The rule only affects the final blend. It leaves the
model, its history, the skipped regions and the generated alpha unchanged.

Identical endpoints can hide motion between them, particularly in repeating
textures. Check moving text and scenery alongside fixed overlays. The device
measurements below predate this adjustment. Its cost and visual effect on
the handheld still need a paired run.

The HUD hold needs a game width and height that are multiples of 4. At any
other size frame generation runs without it. Tier 1's code logs that once
(`BacterIA HUD hold skipped for ...`); Tier 2 logs nothing: at 854x480 with the
hold asked for, Tier 2 ran with no hold on the DSP. A preset's width follows
the panel's shape, so 720p, 900p and 1080p are multiples of 4 on a 16:9 panel
and may not be on a wider one (900p on a 2340x1080 panel is 1950 wide).

Measured live in Skyrim outdoors at 1280x720 on the AYN Thor (4 HVX threads):

- **Tier 1 + BacterIA**: `x2` 120.0 fps (3.9 ms DSP), `x3` 120.0 fps (5.3 ms
  DSP), `x4` 120.0 fps (6.8 ms DSP); HUD hold reduces HUD warp MAE by ~37–41 %
  during camera pans and brisk turns.
- **Tier 2 + BacterIA**: `x2` (30->60 Hz) 60.1 fps (13.4 ms total NPU, GPU
  42 %); enabling HUD hold on `720p x3` (4-HVX) drops cleanly to Tier 1 via the
  budget gate above.

With the slow-call fix above, a strip's window of an image can sit away from
the strip's own rows. The HUD-hold blend reads both images at the output
pixel's own row, so since lsfg-hexagon `b906d86` it takes a row from DDR when
a moved window doesn't hold it, and a pixel repaired on the scalar path gets
the scalar blend. On the Thor with that engine (Skyrim at 960x540, `x3`, a
40 fps limit), Tier 2 with the HUD hold put 120.0 images a second on the
panel in the menu and outdoors, as it did without it, and took 18.15 and
17.76 ms of NPU time a game frame there, against 18.04 and 17.61 ms on the
engine before the fix, taken side by side. In a launch and two minutes in the
game with the HUD hold on, no NPU call took over 100 ms and the service never
dropped; the engine before the fix had five calls over 100 ms and two service
drops in a run of the same kind. The engine's host tests run that blend
through the same window rule as the DSP (`test_hold_pan`), and a test build
compared it on the DSP with the scalar blend at four game sizes from 852x480
to 1280x720: 1.13 billion pixels, rows copied from DDR and a partial last
chunk among them, none different.

| Code | Purpose |
|---|---|
| `app/src/main/cpp/framegen/lsfg/lsfg_npu_host.*` | Connects LSFG to the engine |
| `app/src/main/cpp/framegen/lsfg/lsfg_bacteria_vk.hpp` | Lazy Vulkan compute pack/blend helper for Tier 1 BacterIA HUD hold |
| `app/src/main/cpp/framegen/lsfg/shaders/bac_*.comp` | GLSL sources for `lsfg_bacteria_spv.hpp` (built via `tools/lsfg-npu/gen_bacteria_spv.py`) |
| `app/src/main/cpp/framegen/lsfg/npu/` | The engine's app side: `host/` of [lsfg-hexagon](https://github.com/daniel-h-0/lsfg-hexagon) at the pinned commit |
| `tools/lsfg-npu/` | Builds the engine's NPU library from a pinned commit of that repository |

`tools/lsfg-npu/release.env` pins the commit, the hash of its source archive and
the hash of the library built from it, with Ubuntu 24.04's clang-18 and lld-18.
If an update to those changes the library, the build stops with "the library is
not the pinned one". The new hash goes in once that library has run on a device.

The engine runs in the app's own process and needs no root. It does the same
calculations as Lossless Scaling's motion estimation shaders and was written by
analysing them. It contains none of their code or data. It reads the weights
from the user's own `Lossless.dll`, on the device, which takes 2 to 3 seconds
the first time. Up to Lossless Scaling 3.2 it reads the SPIR-V copies of the
shaders that the DLL ships. From 3.3 the DLL ships only DXBC, so it reads the
same DXVK translation of the DXBC that the GPU path runs. For 3.1's DLL both
give the same weights, byte for byte, as its FP32 copies. 3.3 keeps 3.1's
network, so the NPU runs LSFG 3.1 with either DLL. LSFG 4 needs the DLL from 3.3
or later.

With LSFG 4 the GPU runs the pyramid and the generated frame, and the DSP
everything between: features, coarse-to-fine matching, blend images and the menu
mask, 11 images in all. One answer serves every frame generated between the same
two game frames, so 3x and 4x cost the DSP no more than 2x. Tier 2 and the HUD
hold are LSFG 3.1's.

## Where it works

| Device | Result |
|---|---|
| AYN Thor (Snapdragon 8 Gen 2), NPU enabled with a modified boot image, SELinux permissive | Works in DroidDeck |
| The same Thor, SELinux enforcing | The system stops apps from starting an NPU session. |
| A stock Thor | The NPU is switched off. |
| Retroid Pocket Duo, AYANEO Pocket FIT Elite (Snapdragon 8 Elite) | Apps can't load Qualcomm's NPU library, according to [#3399](https://github.com/Droid-Deck/DroidDeck/pull/3399). It found another way in, which the engine doesn't use yet. |
| Others | Not tested |

[#3399](https://github.com/Droid-Deck/DroidDeck/pull/3399) lists the Thor as
closed to apps. On this Thor, a plain test app with DroidDeck's
`<uses-native-library>` line loads Qualcomm's library with SELinux permissive or
enforcing. With enforcing, the system then refuses the session.

The NPU library gives the same output in Qualcomm's simulator of the 8 Gen 3,
8 Elite and 8 Elite Gen 5 as on the Thor.

## Results

All the results here are Tier 1's. Frames shown on the Thor's 120 Hz screen, by
SurfaceFlinger's own timing, in Skyrim's menu at 1080p. "GPU full" means another
program kept the GPU 99 % busy.

| Multiplier | Game | GPU free | GPU full |
|---|---|---|---|
| x2 | 60 fps | 120 a second | 120 a second |
| x3 | 40 fps | 120 a second | 120 a second |
| x4 | 30 fps | 120 a second | 120 a second |

x3 with the game at 60 fps also gave 120. No run had more than 2 uneven gaps in
12 to 20 seconds, and the NPU answered every game frame. The FPS counter was on,
with `debug.sf.latch_unsignaled` set to 0 (see below).

### In play

Skyrim outdoors at 1080p with no frame limit, so the GPU is full. Flow scale 80 %.

| Frame generation | Game | Shown | Delay |
|---|---|---|---|
| Off | 52 fps | 26 a second | 51 ms |
| x2 on the GPU | 49 fps | 45 a second | 85 ms |
| x2 on the NPU | 46 fps | 92 a second | 111 ms |
| x3 on the GPU | 49 fps | 37 a second | not measured |
| x3 on the NPU | 45 fps | 120 a second | 153 ms |

The delay runs from the moment the game hands over a frame until that frame is on
screen. It is shorter with a frame limit the game can hold. At 30 fps:

| Frame generation | Shown | Delay |
|---|---|---|
| Off | 30 a second | 31 to 36 ms |
| x2 on the GPU | 60 a second | 46 to 59 ms |
| x2 on the NPU | 60 a second | 66 ms |
| x3 on the GPU | 90 a second | 54 to 80 ms |
| x3 on the NPU | 90 a second | 87 to 89 ms |

### What the NPU saves

With the GPU full, most of the extra frames shown come from not waiting for the
GPU. GPU frame generation could do that too. This compares the two in a test
build where it does. Same scene, no frame limit, flow scale 100 %:

| Frame generation | Game | Shown | GPU time per game frame |
|---|---|---|---|
| x2 on the GPU | 41 fps | 83 a second | 5.8 ms |
| x2 on the NPU | 44 fps | 92 a second | 3.3 ms |
| x3 on the GPU | 37.5 fps | 113 a second | 8.3 ms |
| x3 on the NPU | 42 fps | 120 a second | 3.8 ms |

## Known limits

- On a Thor as sold, turn the FPS counter off in games that fill the GPU. With it
  on, about 45 frames a second reach the screen. The main cause is the Thor's
  `debug.sf.latch_unsignaled=1` setting.
- Not tried yet: Adaptive targets, HDR and long play sessions.
- It needs up to about 200 MB more memory at 1080p, going by the buffer sizes.
- One app at a time can use the engine.
- The NPU stays awake while frame generation runs, and for about 10 seconds
  after the game stops drawing.

## Tests

    python3 -m unittest discover -s tools/tests -p 'test_lsfg_npu_*.py'
    python3 -m unittest discover -s tools/tests -p 'test_framegen_engine_stub.py'
    python3 -m unittest discover -s tools/tests -p 'test_queued_frames.py'
    ./gradlew -PskipRust=true :app:testDebugUnitTest --tests '*FrameGenTest' --tests '*LsfgNpuTest'

They cover when the switch is available, how the setting reaches the engine, the
conversion of its results, and the order and timing of queued frames. They need
no NPU, but they need Linux, a C and C++ compiler and Vulkan headers (from
`ANDROID_NDK_HOME` or the system). Without those they are skipped, and the run
still prints OK.
