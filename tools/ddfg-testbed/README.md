# DroidDeck DDFG testbed

Standalone Vulkan testbed for DroidDeck's `synth_fallback.comp` shader.
Adapted from an existing DDFG testbed; see `THIRD_PARTY_NOTICES.md`.

## Requirements

CMake, Ninja, a C++17 compiler, Vulkan headers and loader, a Vulkan compute
driver, `glslangValidator`, and `spirv-val`.

## Build and functional validation

Run from the DroidDeck repository root:

```sh
cmake -S tools/ddfg-testbed -B build-ddfg -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DDDFG_SHADER="$PWD/app/src/main/cpp/framegen/ddfg/synth_fallback.comp"
cmake --build build-ddfg
ctest --test-dir build-ddfg --output-on-failure
```

The runner executes the shader through Vulkan and validates generated pixels
against deterministic test cases. A successful compilation alone is not a
functional test pass.

## Performance A/B benchmark

```sh
bash tools/ddfg-testbed/scripts/ddfg_bench_ab.sh baseline.comp candidate.comp \
  "$HOME/ddfg-bench-results"
```

The benchmark records shader hashes, build output, GPU timings when supported,
and host timings as a separate fallback. It alternates A/B order at 160x90,
then checks 320x180, 640x360, and 1920x1080, followed by A/A repeatability
runs. It intentionally excludes 1440p and 4K profiles.

Compare results on the same device, driver, runtime, and test conditions.
Performance results are measurements, not a universal performance guarantee.
