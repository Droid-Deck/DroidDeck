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

DroidDeck checks by opening a session on the NPU while the switch is on screen.
There is no list of chips to keep up to date.

## How it works

1. The GPU makes LSFG's seven input images from the game's frame and copies them
   to memory.
2. A worker thread passes them to the NPU, which works out the motion while the
   game draws its next frame.
3. The GPU draws the generated frames from that motion. They go to the screen
   when they are finished, each at its own refresh.

DroidDeck doesn't wait for the GPU in any of these steps, so frame generation
keeps up when the GPU is full. Up to five game frames can be on their way at
once. When the game is faster than the screen can show, DroidDeck makes
as many frames as fit.

HDR frames, and frames composed with a window or pointer on top, still wait for
the GPU and are shown one game frame later.

If the NPU has no answer for a frame, that frame is shown without generated
ones. The GPU does not take over. So if the NPU stops being usable while the
switch is on, LSFG generates nothing until you turn it off.

With spatial upscaling on, the filter runs before frame generation.

| Code | Purpose |
|---|---|
| `app/src/main/cpp/framegen/lsfg/lsfg_npu_host.*` | Connects LSFG to the engine |
| `app/src/main/cpp/framegen/lsfg/npu/` | The engine's app side, copied from [lsfg-hexagon](https://github.com/daniel-h-0/lsfg-hexagon) |
| `tools/lsfg-npu/` | Builds the engine's NPU library from a pinned commit of that repository |

The engine runs in the app's own process and needs no root. It does the same
calculations as Lossless Scaling's motion estimation shaders and was written by
analysing them. It contains none of their code or data. It reads the weights
from the user's own `Lossless.dll`, on the device, which takes 2 to 3 seconds
the first time.

## Where it works

| Device | Result |
|---|---|
| AYN Thor (Snapdragon 8 Gen 2), NPU enabled with a modified boot image, SELinux permissive | The engine works in a test app. It hasn't run in DroidDeck yet. |
| The same Thor, SELinux enforcing | The system stops apps from starting an NPU session. |
| A stock Thor | The NPU is switched off. |
| Retroid Pocket Duo, AYANEO Pocket FIT Elite (Snapdragon 8 Elite) | Apps can't load Qualcomm's NPU library, according to [#3399](https://github.com/Droid-Deck/DroidDeck/pull/3399). It found another way in, which the engine doesn't use yet. |
| Others | Not tested |

The NPU library gives the same output in Qualcomm's simulator of the 8 Gen 3,
8 Elite and 8 Elite Gen 5 as on the Thor.

## Results

Frames shown on the Thor's 120 Hz screen, by SurfaceFlinger's own timing, in one
game's menu with motion estimated at full resolution. DroidDeck itself uses 80 %,
which is less work for the NPU. "GPU full" means another program kept the GPU at
least 99 % busy.

| Multiplier | Game | GPU free | GPU full |
|---|---|---|---|
| x2 | 60 fps | 120 a second | 120 a second |
| x3 | 40 fps | 120 a second | 120 a second |
| x4 | 30 fps | 120 a second | 120 a second |

x2 without a frame limit also gave 120. No run had more than one uneven gap.

In play, in Skyrim outdoors at x3, the screen showed 120 a second with the game
held to 40 fps. With no frame limit and the game using 99 % of the GPU, it showed
115 to 120. The first 40 seconds after loading a save are left out: there it was
93 to 108.

At x3, with motion estimated at 80 %, a game frame's pictures were ready 19 ms
after it arrived, or 46 to 52 ms with the GPU full.

These come from an experimental build that ran the engine in a separate root
service. The FPS counter was off in the menu. In play it was on, with
`debug.sf.latch_unsignaled` set to 0 (see below).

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
no NPU.
