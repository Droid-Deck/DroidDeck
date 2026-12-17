# HexEn relighting on Android

Open **More → NPU → Overview → HexEn relighting**. Import the ZIP matching your processor. On supported V79 devices both choices are available. Adreno GPU mode needs OpenCL and a graph compiled on that device. It works without CDSP. Only import packs you built yourself. A standard APK includes the controls and service. No model, QAIRT or HexEn native libraries are distributed.

In **Frame Generation → HexEn relighting** select the processor, then enable neural rendering. Switching processors turns the effect off so you can activate the new backend explicitly. The settings apply across games and survive a restart. Start with 50% strength. Split view leaves the left side of the game untouched. Full screen removes the divider.

The renderer samples the primary game surface at up to 640×360 and uses Preset A at 320×192. It bounds exposure shifts, reduces edits during motion and draws only a transparent lighting layer over the live game. NPU updates default to 15 Hz. Lower the limit for less work. GPU mode spaces updates using the measured inference time and a 10% time target by default. This is a pacing target, not a GPU utilization measurement. Each pass can stall gameplay. Choose Manual for still scenes and use Refresh lighting after moving the camera. Floating stats show the processor, lighting updates per second and graph time. The game has its own frame rate.

## Build your own pack

Use your own authorized materials. [HexEn](https://github.com/Wildbiftek/HexEn/tree/3f64f6ed9a6f9a13b930db56ffda63b446951026) is MIT licensed. See LICENSE.HexEn and NOTICE.HexEn. That license does not cover NVIDIA models or Qualcomm libraries. Keep the source DLL, exported data, contexts, SDK and local APK private. Only run trusted inputs. This experiment has no download or update mechanism.

1. Prepare a normal DroidDeck checkout. Separately check out HexEn at the revision above. For the pinned bridge, use Windows x64 with Python 3.13 with NumPy, Pillow and SciPy, QAIRT 2.53.0.261127 and NDK 27.2.12479018. Point CLANG at the NDK aarch64-linux-android29-clang++ driver. OUT must be a new private directory outside both repositories.
2. Run the command below from DroidDeck. It adapts HexEn's compiler in OUT, builds the bench and JNI library, stages the matching QAIRT libraries, and exports Preset A from the PE resource as data. Use --opt 3 for longer compilation and faster execution.

```sh
python tools/hexen/prepare.py --hexen "$HEXEN" --qairt "$QAIRT" \
  --clang "$CLANG" --weights "$DLL" --out "$OUT" --opt 2
```

3. Reserve your device per docs/device-reservations.md. With the serial and lease exported, choose a fresh temporary directory. Allow at least 2 GB free. Compilation takes several minutes. Confirm the target supports the selected runtime. Run **one** of the two compilation options per directory.

```sh
tools/droiddeckctl adb shell 'mkdir /data/local/tmp/hexnr'
tools/droiddeckctl adb push "$OUT/device/." /data/local/tmp/hexnr/
# Adreno GPU only. The compiler expands the quantized static tensors to FP16.
tools/droiddeckctl adb shell 'cd /data/local/tmp/hexnr && chmod 755 gpu &&
  LD_LIBRARY_PATH=$PWD ./gpu . --compile-multi'
# Alternatively, Hexagon V79 only
tools/droiddeckctl adb shell 'cd /data/local/tmp/hexnr && chmod 755 bench &&
  export LD_LIBRARY_PATH=$PWD ADSP_LIBRARY_PATH=$PWD DSP_LIBRARY_PATH=$PWD &&
  ./bench . --compile-multi && ./bench . --bench-multi 60'
```

4. Copy your compiled context back and package it with its matching export. For V79 omit `--gpu`. Keep the two ZIPs separate if you build both.

```sh
tools/droiddeckctl adb pull /data/local/tmp/hexnr/context/context.bin "$OUT/context.bin"
python tools/hexen/pack.py --gpu "$OUT" "$OUT/context.bin" "$OUT/HexEn-A320.zip"
tools/droiddeckctl adb push "$OUT/HexEn-A320.zip" /sdcard/Download/
```

5. Import the ZIP as above. The app checks exact SHA-256 hashes for the native bridge, QAIRT libraries and fixed CPU weights, and validates both graph endpoints against the calibration parameters before installation and again on load. The graph checksum is supplied by the pack itself. It detects corruption only. Never import a third-party graph. A different compiler or SDK can produce a rejected library. Clean up the temporary compiler directory, remove the transfer ZIP, and release the reservation.

## Linux compilation for V79

An x86-64 Ubuntu host can do the expensive graph finalization instead of the handheld. With the same QAIRT release and its libc++, libc++abi and libunwind dependencies available, run these commands after step 2. Use Linux paths. The upstream configuration switch still has V81 in its name. The patch sets the actual device architecture to V79.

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

Transfer the device directory as in step 3 and omit the on-device compile command. Benchmark on the actual target before use.

## Limitations

This is a screen-space effect for the main SDR game surface. It does not receive engine motion vectors or depth. GPU inference uses QNN GPU, with CPU preprocessing, postprocessing and a small PixelCopy transfer. GPU and NPU outputs can differ. The compositor hold can disable direct presentation. The NPU requests burst performance. If activation fails, check CDSP access for V79 or the device OpenCL driver for GPU and inspect HexEn, HexPreview and FastRPC logs. Rebuild GPU packs after changing the vendor driver. The app installs no kernel modules.
