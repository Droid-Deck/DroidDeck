# NPU scaling filter

"NPU (QuickSRNet)" in **Scaling filter** doubles the finished game picture with a small neural network on the Hexagon
NPU. It runs in the compositor on what the game has drawn, so it works with any game and API and needs no motion
vectors. The in-game upscaler (FSR 4 on the NPU, `tools/upscale/layer`) is separate: it needs a game with an upscaler of
its own.

## The network

QuickSRNet Small 2x, INT8, from Qualcomm's AIMET Model Zoo (BSD-3-Clause): four 3x3 convolutions and a depth-to-space,
23 KB of weights in `waylandcomp/src/quicksrnet_x2_i8.h`. `tools/upscale/npu_sr/gen_quicksrnet.py` makes that header
from the ONNX file of [npu-sr](https://github.com/AKMessi/npu-sr). The graph takes and gives RGBA8, so the GPU only
copies the picture in and out.

## A frame

1. The GPU copies the scene into memory it shares with the NPU, and that half of the frame is submitted and waited for
   (`vkp_submit_recorded`).
2. The NPU runs the graph (`npu_sr_execute`).
3. The GPU copies the result out. The rest of the effects chain takes it in the scene's place.

FSR 1 without sharpening covers what is left when the output is more than twice the game's size. A smaller output is
scaled down linearly.

## When FSR 1 stands in

- until the graph for the game's size is ready: it is built on its own thread once the size has held for 15 frames, and
  kept in `fsr4/<arch>/quicksrnet_s_x2_<w>x<h>_v4.bin`;
- while the app downloads the QNN libraries (phones with QNN of their own need no download);
- for HDR, and for pictures above 1920x1200 or below 64 pixels a side;
- after the NPU failed;
- while the NPU has not answered. A run gets 50 ms, on a thread of its own, so a stuck NPU delays one frame and never
  holds up the compositor or the app. After three late runs FSR stays until the filter is
  picked again; a minute of runs in time clears the count;
- after a graph build that had to be ended (below), for every size, until the filter is picked again.

The session log says when a graph is being built, is ready or failed, and gives the average time every 3600 frames.

With frame generation the filter always runs before it, so the NPU works once per game frame.

## Sharing the NPU

A run waits, without a limit, until the VTCM its graph was made for is free. LSFG on the NPU keeps its VTCM from open to
close, 8 MB where it can, which is all of it on a Snapdragon 8 Elite. So the filter's graph is made for 4 MB, and while
the filter is in use LSFG's engine is opened with 4 MB (`NpuHost::shareVtcm`). At 540p and 720p a run is as fast with
4 MB as with 8; a 1080p picture takes 9.7 ms instead of 6.1 on that chip.

## A stuck NPU

One thread (`watchdog` in `npu_sr.c`) ends the process's DSP session when a run has not returned after 5 s or a graph
build after 30 s. The graph is then dropped, because it belongs to that session. LSFG's engines share the session, so
nothing is ended while one is open; the watchdog tries again every second.

## When it wakes up

With a graph ready, or none wanted, the worker and the watchdog sleep until they are signalled, except once for a graph
unused for 60 s and once at a deadline that has passed. The worker looks again on a timer only while it waits for LSFG to
give up its VTCM (10 ms, doubling up to 320 ms) and while a DSP session is being ended (10 ms).
