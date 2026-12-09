# LSFG motion estimation on the NPU

LSFG estimates the motion between two game frames, then draws the frames in
between. Both steps run on the GPU, which the game also needs. This option runs
the motion estimation on the device's NPU (Qualcomm's Hexagon compute DSP)
instead. It is off by default.

## Using it

In the frame generation menu, pick LSFG and turn on **Use the NPU**. The choice
is saved with the frame generation mode, so each game can have its own.

The switch is greyed out when the NPU can't be used:

| Message | Cause |
|---|---|
| Checking the NPU | The check is still running. |
| Apps can't use this device's NPU | There is none, it is switched off, it has too little memory, or the system blocks apps from it. |
| This version of Lossless Scaling doesn't work with the NPU | The engine can't read this `Lossless.dll`. |
| The NPU engine didn't start | Anything else. The reason is in the log under `LsfgNpu`. |
| Disabled while the phone's frame interpolation is on | The system's GPP interpolation is running; see Known limits. |

DroidDeck checks by opening a session on the NPU while the switch is on screen.
There is no list of chips to keep up to date.

## How it works

The NPU path has two tiers. Under either tier, if the NPU has no answer for a
frame, that frame is shown without generated ones; motion estimation never falls
back to the GPU.

### Tier 2 (full NPU pipeline, zero second GPU pass)

When linear RGBA8 display buffers and persistent DMA-BUF mapping are available
(and post-upscaling is not active):

1. The GPU runs a single detile pass (plus any pre-effects) directly into a
   linear RGBA8 input `AHardwareBuffer` and flushes it for external access.
2. On the NPU worker thread, the Hexagon DSP builds all seven luma mipmap
   levels, runs optical-flow motion estimation across up to 6 HVX threads, and
   warps/blends the generated frames directly into linear RGBA8 display
   `AHardwareBuffer` slots acquired from the display layer pool.
3. Finished generated buffers and the linear real buffer go straight to
   SurfaceFlinger with no second Vulkan command buffer, submission, or fence.

### Tier 1 (GPU mipmaps and generate, DSP motion estimation)

When Tier 2 is unavailable or post-upscaling is active, DroidDeck falls back
seamlessly to Tier 1:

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

| Code | Purpose |
|---|---|
| `app/src/main/cpp/framegen/lsfg/lsfg_npu_host.*` | Connects LSFG to the engine |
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
the first time.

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

Frames shown on the Thor's 120 Hz screen, by SurfaceFlinger's own timing, in
Skyrim's menu at 1080p. "GPU full" means another program kept the GPU 99 % busy.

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
- It must not run while the system's frame interpolation (Qualcomm GPP, switched on from a game assistant such as
  Honor's Game Space) is on. On an Honor BRM-AN00, GPP's HEXLP path runs on the same Hexagon DSP: with both on, the
  screen stopped releasing buffers within two seconds (`present: acquire 0 failed (TIMEOUT 2)` every second) and
  Android restarted. The compositor pauses the NPU path while `system_frc_active()` reports interpolation
  (`vkp_framegen_block_lsfg_npu`), and LSFG runs on the GPU meanwhile. Any new NPU or DSP user needs the same guard.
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
