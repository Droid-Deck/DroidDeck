# Arm NSS on Odin 3 Portal

The DroidDeck app runs [Arm NSS High](https://huggingface.co/Arm/neural-super-sampling) directly on the handheld. The scripts below are for measurement and reference comparisons only.

## Try it in game

1. Open **More → NPU → Arm NSS**, review the model license and tap **Set up**. Alternatively, import `nss_v1_0_1_high_fp32.pt`. Import still downloads the Qualcomm runtime. The installer checks SHA-256 digests for the checkpoint and libraries.
2. Start a game. Open **Frame Generation → Arm NSS** in the drawer. Pick **NPU** or **GPU**, then turn on **Neural rendering**. Changing processors stops the effect. Turn it back on to build the selected graph on the device.
3. Start at 100% with frame history on. Use **Original left · Enhanced right** to compare live. Raise strength up to 250% to exaggerate the difference, which can clip highlights. The reconstruction limit and floating stats control the NSS layer. HexEn and NSS run one at a time.

[Installed model](figures/setup2.webp) · [Processor](figures/drawer-gpu.webp) · [Controls](figures/nss-controls.webp)

## Cyberpunk 2077 on Odin 3 Portal

![Odin replay through the Hexagon renderer, original left and NSS right](figures/divider.webp)

Split view draws HexEn's one-pixel mint divider after updating frame history. The image above replays the original Cyberpunk capture through the updated renderer on the Odin. The [live HUD capture](figures/face-npu-hud.webp) and benchmark shots below predate the divider.

[Split without NSS stats](figures/face-npu-split.webp) · [250% strength](figures/face-npu-250.webp) · [Adreno split](figures/face-gpu-hud.webp) · [Matching full-screen crops](figures/detail.webp)

![Game FPS and processed layer rates](figures/live.png)

| Scene | Off FPS | Hexagon FPS | Adreno FPS | Hexagon overlay Hz | Adreno overlay Hz |
| --- | ---: | ---: | ---: | ---: | ---: |
| Charter Hill café | 21.89 | 21.55 | 20.45 | 21.88 | 18.50 |
| V in photo mode | 24.89 | 24.20 | 22.90 | 24.04 | 17.67 |

Café captures with NSS [off](figures/actualOff.webp), on [Hexagon](figures/actualNpu.webp) and on [Adreno](figures/actualGpu.webp). The world kept moving with the camera fixed. At 100% the filter softens fine hair and text. Hexagon kept closest to game cadence. On Adreno, the game could show 23 FPS while the processed image updated about 18 times per second.

**FPS** averages the [visible integer HUD readings](figures/hud.png) in [hud.csv](figures/hud.csv). Each condition used 20 screen grabs with a one-second pause between them. Two blank café readings and one blank face reading were omitted from the off averages. Full screen, 100%, history enabled, 30 Hz limit, frame generation off. Café order was off, NPU, GPU. Photo order was GPU, NPU, off. Small differences can reflect rounding, capture cost, time and scene changes. These short runs estimate gameplay cost, with no claim of a speedup.

**Overlay Hz** uses separate Android SurfaceFlinger presentation traces in [live.csv](figures/live.csv). The café ran full screen in order off A, NPU A, GPU A, GPU B, NPU B, off B for roughly 25 seconds each. The table uses B for both processors. GPU A measured 18.65 Hz. The face used split view for 15 seconds each. Rows ending in `-overlay` measure the activity layer. Other rows track the direct game layer when off and its SurfaceView when enabled. These surfaces can repeat content. Do not treat their rates as unique rendered game frames.

To collect a trace, identify the layer with `adb shell dumpsys SurfaceFlinger --list`. For each sample append `cat /proc/uptime` and `dumpsys SurfaceFlinger --latency "LAYER"` on the device, one snapshot per second. Run `python live.py trace.txt --csv intervals.csv` per layer or pass multiple trace files. The script checks overlap and progress, discards pending fences and the initial history, and differences unique actual presentation times. Hz is interval count divided by elapsed seconds.

## How the app uses the model

HexEn supplies capture, shared memory, controls and compositing. Its relighting graph predicts a light field. NSS has a different input layout and predicts 36 kernel values and four feedback channels. The app loads the pinned checkpoint's raw tensor records without executing Python or pickle. It constructs an FP16 QNN graph for Hexagon V79 or Adreno in a separate process. No NVIDIA DLL or exported model is required.

A 1280×720 capture supplies rotating 640×360 sample phases. Native CPU code prepares features, applies the predicted filters and blends history with a per-pixel change check. Split view leaves the left half transparent over the original game. This is an SDR post-process without engine depth, motion vectors or camera jitter. It leaves game render resolution unchanged. Fast motion can trail, and the HUD is filtered too.

## Earlier offline reference experiment

This is an offline experiment with [Arm NSS v1.0.1 High](https://huggingface.co/Arm/neural-super-sampling/tree/39ed48a9beef9dc7250c0fbea5a4c8d6d49666b8). The Odin runs the kernel prediction and feedback network. A Linux host runs Arm's PyTorch preprocessing and reconstruction for each frame. This tool does not change the APK.

## What the device measured

Odin 3 Portal V1.0.0.259, QAIRT 2.53.0.261127, burst requested. Both backends use the same FP32 checkpoint exported to ONNX. The GPU uses an FP16 DLC. Hexagon uses per-channel INT8 weight quantization and 8-bit activations calibrated on V's four FP32 inputs at each size. This is a local conversion, distinct from Arm's quantization-aware checkpoint. V is in the calibration set. Café and Ozob are held out.

| Input → output | Hexagon V79 median / p95 | Adreno 830 median / p95 |
| --- | --- | --- |
| [640×360 → 1280×720](figures/720.csv) | 3.92 / 3.99 ms | 5.20 / 5.27 ms |
| [960×540 → 1920×1080](figures/1080.csv) | 9.23 / 10.98 ms | 9.55 / 10.60 ms |

At 720p the NPU saves 1.28 ms. At 1080p its median advantage shrinks to 0.32 ms and its p95 is slower. The 540-line network input pads to 544. Each trace uses two invocations per backend on V, first the reset tensor and then the fourth tensor containing history. The order reverses in the second round. Each repeats one input 110 times and drops the first ten. CSV run indexes start at zero. Only QNN NETRUN root EXECUTE microseconds count. Capture, file transfers, graph setup, host work and presentation are outside this measurement. These runs establish neither game FPS nor sustained power or thermal behavior.

![720p timing](figures/latency.png)
![1080p timing](figures/latency1080.png)

## What the samples show

Start with the original 1920×1080 HexEn-off WebPs from [#4386](https://github.com/Droid-Deck/DroidDeck/pull/4386), resampled to 1280×720 with Lanczos. Each of four frames takes a different quadrant of every 2×2 block in row-major order. A second V run repeats the upper-left phase. Depth is constant, motion zero and exposure one. History, derivative state and each backend's own feedback carry forward. Across four phases the input contains every reference pixel, an idealized static test. The baseline uses only the last phase, with phase-aligned cubic spline interpolation in linear RGB. The comparison cannot establish performance in motion. Fixed phase also changes the last sample position.

[PSNR](figures/quality.csv) compares full 8-bit sRGB frames including HUD against that resized reference. Higher scores coexist with softer fine detail. Inspect V's eyebrows, the edge of the cup and Ozob's nose. The optional HexEn 100% column uses the earlier full-image lighting replay at the same crop. Its input already has full detail so it is excluded from reconstruction scores.

![Quality](figures/quality.png)
![V](figures/v.png)
![Café](figures/cafe.png)
![Ozob](figures/ozob.png)
![V with a single repeated phase](figures/fixed.png)

## Reproduce

Use a scratch directory outside the repo, Ubuntu x86-64, Python 3.12 and a configured QAIRT SDK with its converter dependencies. The replay used CPU PyTorch 2.16, NumPy 1.26.4, ONNX 1.17, PyYAML, Pillow 13, SciPy 1.17 and Matplotlib 3.11. Review the [Arm license](https://huggingface.co/Arm/neural-super-sampling/blob/main/Arm_AI_Model_Community_License_v1_0_PRE-1154.pdf) and Qualcomm terms before using their materials. Keep the checkpoint, SDK, device tools and generated graphs private. The replay checks the checkpoint SHA-256 before loading.

Supply three 16:9 screenshots named `v-off.webp`, `cafe-off.webp` and `ozob-off.webp`. Use your own captures to try other content. Set `T` to the absolute path to this folder, `SERIAL` to the target adb serial and `QAIRT` to the SDK version directory. Export all three variables. For WSL with Windows platform tools also export `ADB=adb.exe` and work on a Windows-mounted drive with relative filenames.

```bash
git clone https://github.com/arm/neural-graphics-model-gym gym
git -C gym checkout a2a24d1e39c34a1f027562ee2c2263a974d649de
curl -fLO https://huggingface.co/Arm/neural-super-sampling/resolve/39ed48a9beef9dc7250c0fbea5a4c8d6d49666b8/nss_v1_0_1_high_fp32.pt
(cd "$T" && python -m unittest test_replay)
bash "$T/prepare.sh" v-off.webp 1080
bash "$T/prepare.sh" v-off.webp 720
for scene in v cafe ozob fixed; do
    input="$scene-off.webp"
    flags=()
    if [[ $scene == fixed ]]; then input=v-off.webp; flags=(--fixed); fi
    python "$T/replay.py" "$input" "$scene" "${flags[@]}"
    for backend in Htp Gpu; do
        python "$T/replay.py" "$input" "$scene-$backend" "${flags[@]}" \
            --backend "$backend" --serial "$SERIAL" --adb "${ADB:-adb}"
    done
done
python "$T/report.py"
```

Each preparation replaces the two graphs in `/data/local/tmp/dd-nss-39ed` on the selected device. Prepare 720 last for the visual replay. Use a single run at a time. Remove that scratch folder when finished. To include relighting in the viewer, pass `--hexen DIR` to the report with matching `v-100.webp`, `cafe-100.webp` and `ozob-100.webp`. Open the resulting `compare.html` offline for the split, blend, zoom, swap and backend controls.

A live integration would need a jittered render target, depth, motion, reset signals and a full-resolution output before HUD composition. HexEn's small transparent lighting layer cannot reconstruct the game surface. A live implementation would also need device-side reconstruction, synchronization and measurements under game load.
