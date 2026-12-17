# HexEn relighting on Android

1. Open **More → NPU → Overview → HexEn relighting**.
2. Press **Choose DLL** for your NPU (Hexagon V73 or V79) or Adreno GPU (OpenCL). Select your own `nvngx_dlssnr.dll` containing Neural Rendering Preset A. Super Resolution and Frame Generation DLLs do not contain this model.
3. Keep DroidDeck open while it downloads verified tools and optimizes for this device. Allow 1.4 GB of free internal storage. Your DLL stays on the handheld. To prepare both processors, repeat for the other row. If setup fails, the existing model stays installed.

In **Frame Generation → HexEn relighting** select the processor, then enable neural rendering. Switching processors turns the effect off so you can activate the new backend explicitly. The settings apply across games and survive a restart. Start with 50% strength. Split view leaves the left side of the game untouched. Full screen removes the divider.

The renderer samples the primary game surface at up to 320×180 and uses all 71 Preset A blocks at 128×64 by default. It bounds exposure shifts, reduces edits during motion and draws only a transparent lighting layer over the live game. NPU updates default to 30 Hz. The scheduler respects the user limit, observed game cadence and a 40% model time budget. Lower the limit for less work. GPU mode spaces updates using the measured capture-to-overlay duration and a 10% time target by default. This is a pacing target, not a GPU utilization measurement. Each pass can stall gameplay. Choose Manual for still scenes and use Refresh lighting after moving the camera. Floating stats show the processor, lighting updates per second and both graph and total time. Total runs from PixelCopy request through submission to the overlay view. It excludes display scanout. The game has its own frame rate. To upgrade an existing GPU model to batched attention, choose **Replace DLL** once. NPU models need no rebuild.

## What setup downloads

The APK pins the source URLs, byte lengths and SHA-256 digests in `app/src/main/assets/hexen.json`. The installer fetches the Android Python runtime and wheels from Maven Central and Chaquopy, the [DroidDeck conversion tools](https://github.com/Droid-Deck/HexEn/releases/tag/android-v2), and just the required library ranges from Qualcomm’s QAIRT 2.53.0.261127 SDK. Use only authorized materials. Qualcomm and NVIDIA terms apply separately. The converter reads the PE file as data. Nothing from the DLL or generated model is uploaded. The app uses an Android ARM64 subprocess for calibration and the device driver for graph compilation.

[Droid-Deck/HexEn](https://github.com/Droid-Deck/HexEn/tree/b99c00252f6f8979a98226df462a56262e194314/android), our fork of [Wildbiftek/HexEn](https://github.com/Wildbiftek/HexEn), is MIT licensed. See LICENSE.HexEn and NOTICE.HexEn. No model, DLL or Qualcomm binaries are included in the tools release. The Android port replaces the calibration GELU’s SciPy erf with a small vector loop over Android libm.

On Thor firmware 1.0.0.377 the FastRPC device can exist while CDSP is disabled in the device tree. A running daemon alone is insufficient. Check for a running CDSP in `/sys/class/remoteproc`. DroidDeck does not request root or change the kernel. The Odin 3 module is incompatible with Thor.

### Motion and detail

**Stabilize lighting in motion** defaults on for NPU. It searches nearby 8×8 tiles in the previous capture and blends only the transparent lighting layer. Large color changes reject history. Changes to strength, split view or capture size reset it, as do gaps over 150 ms. Turning it off is useful for comparisons. GPU submissions are usually too far apart to reuse history.

After the fast NPU installation, **NPU · Detail** can build a second model from the same DLL. Choose **Lighting resolution** in the drawer to switch. The larger field is intended for slower scenes. Both options use all 71 blocks with the same mixed weight precision. Earlier Odin 3 Portal measurements were 6 ms and 27.5 ms for the model alone. The 30 Hz limit is a ceiling.

### Strength

The original range is 0–100%. Choose 125–250% to multiply the lighting change after the model runs. Try 150% first. At 250% the overlay can reach 80% opacity in a static area. Stronger settings can obscure fine texture and amplify flicker. Switch back to 100% or lower if moving edges look unstable. No model rebuild is needed.

### Fast mode on handhelds

At the 30 Hz limit the Fast NPU path can start one surface read while the previous frame finishes. The read waits until the model's estimated run time has elapsed and respects the update interval. A slow read can still push the time to show the result past 33 ms. Watch both the update rate and total time when checking motion.

On Hexagon V73 the Fast path samples a smaller guide and draws a layer up to 224×126. The V79 Fast path and both Detail paths keep the 320×180 limit. This changes how precisely lighting can follow edges. It leaves the game resolution, model weights and graph dimensions alone.

### Measuring motion

Build `replay` with the standalone preparation command below. In the private runtime folder feed it tightly packed 320×180 BGRA frames via standard input. The optional argument is a gain from 0 to 2.5, where 1 means 100%. Standard output contains premultiplied RGBA overlays, with graph times on standard error. To compare the same predictions with stabilization enabled, run on a Linux host

```sh
g++ -O3 tools/hexen/test_motion.cpp -o /tmp/hex-motion
/tmp/hex-motion frames.bgra overlays.rgba > stabilized.rgba
```

The test uses continuous frames with no scene pauses or setting changes. For each overlay, subtract source RGB times alpha from premultiplied RGB to get the visible lighting change. Compare consecutive changes at pixels where no source channel changed by more than three levels. This measures flicker on nearly static pixels. Also inspect moving edges for trailing. Offline playback does not measure game or display cadence.

## Developer builds

End users can skip this section. With a clean HexEn checkout at the revision above, Windows x64, Python 3.13, the original QAIRT SDK ZIP and its extracted directory, and NDK 27.2.12479018, use the aarch64-linux-android29-clang++ driver. OUT must be new and outside both repositories.

```sh
git clone https://github.com/Droid-Deck/HexEn.git "$HEXEN"
git -C "$HEXEN" checkout --detach b99c00252f6f8979a98226df462a56262e194314
python tools/hexen/component.py --hexen "$HEXEN" --qairt "$QAIRT" \
  --sdk-zip "$SDK_ZIP" --clang "$CLANG" --out "$OUT" --tag "$TAG"
```

The fork owns the Android compiler and exporter. DroidDeck builds the JNI bridge and packages the pinned fork without patching its source. Inspect the manifest and tools archive before publication. Only `hexen-tools.zip` belongs in the fork's Android release. Publish the tag at the pinned commit, verify the downloaded digest and check the bridge hash in HexenPack before updating the app manifest.

For standalone benchmarking, run `prepare.py` with `--hexen`, `--qairt`, `--clang`, `--weights "$DLL"`, `--out "$OUT"`, and `--opt 3`. Add `--gpu` for the Adreno graph, `--htp 73` for V73, or `--detail` for 320×192. Install NumPy, SciPy and Pillow for the desktop exporter. Both geometries retain the upstream graph slot name g_320. Reserve the device per docs/device-reservations.md and push the contents of OUT/device to a fresh temporary directory. Set LD_LIBRARY_PATH, ADSP_LIBRARY_PATH and DSP_LIBRARY_PATH to that directory. Run `./bench . --compile-multi` there for HTP or `./gpu . --compile-multi` for GPU. Copy context/context.bin back and use `python tools/hexen/pack.py "$OUT" "$CONTEXT" "$PRIVATE_ZIP"` (add `--gpu` for GPU). Keep this benchmark fixture private. Remove temporary files and release the reservation after testing.

## Compare graph time

For each export, unpack its private ZIP in a fresh directory under `/data/local/tmp` on the same target. Push the generated `$OUT/bench_preview` into that directory and run the following there with the game closed.

```sh
chmod 755 bench_preview
export LD_LIBRARY_PATH=$PWD ADSP_LIBRARY_PATH=$PWD DSP_LIBRARY_PATH=$PWD
./bench_preview
```

Compare the median of all six calls, including the first. The benchmark uses the same six 640×360 gray ramps for both graph sizes. It times QNN execution only. The active count checks for nonzero lighting edits at half strength. This measures neither visual quality nor game FPS.

## Linux compilation for V79

An x86-64 Ubuntu host can finalize a benchmark graph after the desktop export with `prepare.py`. Use Linux paths with the same QAIRT release and its libc++, libc++abi and libunwind dependencies. The upstream configuration switch still has V81 in its name. The fork sets the offline architecture to V79.

```sh
g++ -std=c++20 -I"$QAIRT/include/QNN" -I"$HEXEN/native/third_party" \
  "$OUT/bench.cpp" -ldl -o "$OUT/linuxbench"
python - "$OUT/device/session.json" <<'PY'
import json, pathlib, sys
p = pathlib.Path(sys.argv[1])
config = json.loads(p.read_text())
config["context_options"]["offline_v81_device"] = True
p.write_text(json.dumps(config))
PY
LD_LIBRARY_PATH="$QAIRT/lib/x86_64-linux-clang:${LD_LIBRARY_PATH:-}" \
  "$OUT/linuxbench" "$OUT/device" --compile-multi
```

Transfer the device directory as described in Developer builds and omit the on-device compile command. Benchmark on the actual target before use.

## Limitations

This is a screen-space effect for the main SDR game surface. It does not receive engine motion vectors or depth. GPU inference uses QNN GPU, with CPU preprocessing, postprocessing and a small PixelCopy transfer. GPU and NPU outputs can differ. The compositor hold can disable direct presentation. The NPU requests burst performance. If activation fails, check CDSP access for V73 or V79 or the device OpenCL driver for GPU and inspect HexEn, HexPreview and FastRPC logs. Rebuild GPU packs after changing the vendor driver. The app installs no kernel modules.
