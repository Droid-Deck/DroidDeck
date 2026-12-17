#!/usr/bin/env bash
# Run in the scratch directory containing gym/ and the High checkpoint.
set -euo pipefail
tools=$(cd "$(dirname "$0")" && pwd)
: "${QAIRT:?Set QAIRT to the extracted SDK version directory}"
: "${SERIAL:?Select the Odin 3 Portal adb serial}"
adb=${ADB:-adb}
device=/data/local/tmp/dd-nss-39ed
case "${2:-720}" in
    720) name=v; width=640; height=360 ;;
    1080) name=high; width=960; height=540 ;;
    *) echo "Expected 720 or 1080" >&2; exit 2 ;;
esac
python "$tools/replay.py" "$1" "$name" --width "$width" --height "$height" --export "$name.onnx"
printf '%s\n' "$name"/{0,1,2,3}.raw > "$name.list"
qairt-converter -i "$name.onnx" -o "$name.dlc"
qairt-converter -i "$name.onnx" -o "$name-fp16.dlc" --float_bitwidth 16
qairt-quantizer --input_dlc "$name.dlc" --output_dlc "$name-int8.dlc" \
    --input_list "$name.list" --use_per_channel_quantization
"$adb" -s "$SERIAL" shell mkdir -p "$device"
"$adb" -s "$SERIAL" push "$QAIRT"/bin/aarch64-android/qnn-{net-run,profile-viewer} \
    "$QAIRT"/lib/aarch64-android/libQnn{Gpu,Htp,HtpPrepare,HtpV79Stub,ModelDlc,System}.so \
    "$QAIRT"/lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so "$device/"
"$adb" -s "$SERIAL" shell "cd $device && chmod +x qnn-net-run qnn-profile-viewer"
"$adb" -s "$SERIAL" push "$name-fp16.dlc" "$device/gpu.dlc"
"$adb" -s "$SERIAL" push "$name-int8.dlc" "$device/htp.dlc"
python "$tools/odin.py" "$name" --adb "$adb" --serial "$SERIAL"
