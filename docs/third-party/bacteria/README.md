# BacterIA neural HUD-hold attribution and scope

LSFG NPU **HUD hold (BacterIA)** runs the BacterIA tiny recurrent CNN
(~5,785 parameters) created by
[@hy300leosquizz-ctrl](https://github.com/hy300leosquizz-ctrl) (ZeroFG),
released under the MIT License (`LICENSE` here).

## Provenance and integration

- **Upstream weights and architecture**: exported from the author's
  `BacterIA-experimental-export` (`run4_v2` recurrent CNN checkpoint: 7-channel
  frame/motion features + 4-channel recurrent hidden state, three 3x3
  depthwise/pointwise convolution layers, 1-channel HUD hold mask output).
- **Hexagon DSP implementation**: quantized to 8-bit fixed-point HVX kernels in
  [daniel-h-0/lsfg-hexagon](https://github.com/daniel-h-0/lsfg-hexagon)
  (`bacteria_hvx_v2.h`, `bacteria_weights_run4_v2.h`, `bac_conv_asm.h`,
  `bac_blend_asm.h`), built from the pinned commit in
  `tools/lsfg-npu/release.env`.
- **DroidDeck integration**:
  - **Tier 1** (GPU generate): two small Vulkan compute shaders
    (`app/src/main/cpp/framegen/lsfg/shaders/bac_pack.comp` and
    `bac_blend.comp`, compiled to `lsfg_bacteria_spv.hpp` by
    `tools/lsfg-npu/gen_bacteria_spv.py`) pack 8-bit RGBA inputs into `rpcmem`
    for a single DSP `lsfg_npu_bac_t1` RPC and blend the returned half-res HUD
    mask (`w4`) into the GPU-generated frame. All GPU resources and pipelines
    are allocated lazily only when HUD hold is enabled.
  - **Tier 2** (full NPU): BacterIA runs directly inside the DSP's fused
    Stage 3 warp/blend pass (`TFG_DO_BACTERIA`), reading the linear input pair
    and blending static HUD pixels in HVX before display output.
