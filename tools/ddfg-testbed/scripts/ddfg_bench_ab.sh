#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -lt 2 ] || [ "$#" -gt 3 ]; then
  echo "Usage: $0 <baseline-shader.comp> <candidate-shader.comp> [output-dir]" >&2
  exit 2
fi

BASELINE="$(realpath "$1")"
CANDIDATE="$(realpath "$2")"
OUT="$(realpath -m "${3:-$HOME/ddfg-bench-results}")"
TESTBED_DIR="$(cd "$(dirname "$0")/.." && pwd)"

for shader in "$BASELINE" "$CANDIDATE"; do
  if [ ! -s "$shader" ]; then
    echo "Shader missing or empty: $shader" >&2
    exit 2
  fi
done

mkdir -p "$OUT"
RUN_OUT="$(mktemp -d "$OUT/run-$(date +%Y%m%d-%H%M%S)-XXXXXX")"
echo "Benchmark run directory: $RUN_OUT"

for variant in A B; do
  if [ "$variant" = A ]; then
    source_shader="$BASELINE"
  else
    source_shader="$CANDIDATE"
  fi

  # Snapshot each input before hashing or compiling so the manifest identifies
  # the exact bytes consumed by this invocation.
  source_name="$(basename -- "$source_shader")"
  if [[ "$source_name" == *.* ]]; then
    extension=".${source_name##*.}"
  else
    extension=""
  fi
  shader="$RUN_OUT/input-$variant$extension"
  cp -- "$source_shader" "$shader"
  build="$RUN_OUT/build-$variant"
  {
    echo "Variant: $variant"
    echo "Shader snapshot: $shader"
    sha256sum "$shader"
  } | tee "$RUN_OUT/manifest-$variant.txt"

  cmake -S "$TESTBED_DIR" -B "$build" -G Ninja \
    -DCMAKE_BUILD_TYPE=Release -DDDFG_SHADER="$shader" \
    -DDDFG_SHADER_INCLUDE_DIR="$(dirname -- "$source_shader")"
  cmake --build "$build"
  spirv-val --target-env vulkan1.1 "$build/ddfg_synth_fallback.spv"
done

run_bench() {
  local variant="$1" round="$2" width="$3" height="$4" samples="$5"
  local build="$RUN_OUT/build-$variant"
  local log="$RUN_OUT/bench-$variant-r$round-${width}x${height}.log"

  echo "== $variant round $round: ${width}x${height}, $samples samples =="
  if ! DDFG_BENCH_WIDTH="$width" \
       DDFG_BENCH_HEIGHT="$height" \
       DDFG_BENCH_WARMUPS=5 \
       DDFG_BENCH_SAMPLES="$samples" \
       "$build/ddfg_runner" "$build/ddfg_synth_fallback.spv" \
       --skip-validation >"$log" 2>&1; then
    cat "$log"
    echo "Benchmark failed: $log" >&2
    return 1
  fi

  grep -E 'Vulkan device:|Vulkan device info:|Shader local size:|Driver pipeline|GPU PERF|HOST PERF|FAIL:|PASS:|TIMING COMPLETE:' \
    "$log" || true
}

echo "== Paired A/B runs at 160x90 =="
for round in 1 2 3 4 5 6 7; do
  if (( round % 2 )); then
    run_bench A "$round" 160 90 40
    run_bench B "$round" 160 90 40
  else
    run_bench B "$round" 160 90 40
    run_bench A "$round" 160 90 40
  fi
done

echo "== Resolution scaling =="
for spec in "320 180 20" "640 360 20" "1920 1080 10"; do
  read -r width height samples <<< "$spec"
  run_bench A 1 "$width" "$height" "$samples"
  run_bench B 1 "$width" "$height" "$samples"
done

echo "== A/A repeatability control =="
for round in 1 2 3 4 5; do
  run_bench A "AA$round" 160 90 40
done

printf 'complete\n' > "$RUN_OUT/COMPLETE"
echo "Benchmark logs and manifests: $RUN_OUT"
echo "Completed result set: $RUN_OUT/COMPLETE"
