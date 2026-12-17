# HexEn on Android (local experiment)

This build adds a HexEn switch above the primary session surface. It is off by default. The experiment targets a landscape 16:9 session on a V79 device with working CDSP, FP16 NEON and access to libcdsprpc. It samples a 960×540 copy of the rendered game, runs the 320×192 Preset A graph through QNN HTP, and composites the result over the game. Menus and controls remain separate. This is independent image-space relighting. It has no engine motion vectors, depth or frame generation.

Tap HexEn to start or stop. The preview holds DroidDeck's composed output while active because PixelCopy misses the separate zero-copy game layer. Split shows the original on the left and the processed half of the same capture on the right. Tap Split for full view. Tap the percentage to cycle through gains in 25-point steps, including zero. The two counters measure graph execution and completed preview updates. Neither measures game FPS. The overlay holds the last completed frame, so moving scenes can lag.

## Private build

Use your own authorized materials. [HexEn](https://github.com/Wildbiftek/HexEn/tree/3f64f6ed9a6f9a13b930db56ffda63b446951026) is MIT licensed. See LICENSE.HexEn and NOTICE.HexEn. That license does not cover NVIDIA models or Qualcomm libraries. Keep the source DLL, exported data, contexts, SDK and local APK private. Only run trusted inputs. This experiment has no download or update mechanism.

1. Prepare a normal DroidDeck checkout. Separately check out HexEn at the revision above. Use Python 3.13 with NumPy, Pillow and SciPy, QAIRT 2.53.0.261127 and NDK 27.2.12479018. Point CLANG at the NDK aarch64-linux-android29-clang++ driver. OUT must be a new private directory outside both repositories.
2. Run the command below from DroidDeck. It adapts HexEn's compiler in OUT, builds the bench and JNI library, stages the matching QAIRT libraries, and exports Preset A from the PE resource as data. Use --opt 3 for longer compilation and faster execution.

```sh
python tools/hexen/prepare.py --hexen "$HEXEN" --qairt "$QAIRT" \
  --clang "$CLANG" --weights "$DLL" --out "$OUT" --opt 2
```

3. Reserve the development device per docs/device-reservations.md. With the device serial and lease exported, use a fresh temporary directory and compile on the target. The graph finalization step can take several minutes. A successful benchmark reports graph and chain timings.

```sh
tools/droiddeckctl adb shell 'mkdir /data/local/tmp/hexnr'
tools/droiddeckctl adb push "$OUT/device/." /data/local/tmp/hexnr/
tools/droiddeckctl adb shell 'cd /data/local/tmp/hexnr && chmod 755 bench &&
  export LD_LIBRARY_PATH=$PWD ADSP_LIBRARY_PATH=$PWD &&
  ./bench . --compile-multi && ./bench . --bench-multi 60'
```

4. Build the local app with `./gradlew -PhexenLocal="$OUT" :app:assembleRelease` after normal runtime preparation. Sign with a compatible key and install with droiddeckctl. The optional build includes QAIRT runtime libraries. The model stays outside the APK. With the standard package installed, stage only these files in its external files directory.

```sh
tools/droiddeckctl adb shell 'cd /data/local/tmp/hexnr &&
  dest=/sdcard/Android/data/com.droiddeck.launcher/files/hexen &&
  mkdir -p "$dest" &&
  cp context/context.bin cpu_front_back_weights.bin graphs/g_320/tensors.txt "$dest/"'
```

5. Start a game. If the switch reports Retry, check logcat for HexPreview and FastRPC. Check CDSP availability after each reboot. The app does not load kernel modules. Remove the temporary compiler directory after testing and release the reservation. To revert, install a standard signed build and remove the three private model files.

## Linux compilation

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

This is a local prototype. It uses CPU copies through PixelCopy, integer arrays and a bitmap, with no zero-copy path. It does not track alternate displays, HDR, aspect-ratio changes or the game's frame clock. It requests burst performance while enabled. Only use locally generated, matching graph files. The prototype does not authenticate them or support arbitrary bundles. There is no CPU or GPU fallback.
