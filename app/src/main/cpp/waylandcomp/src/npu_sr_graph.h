#pragma once
#include <stddef.h>
#include <stdint.h>

// QuickSRNet Small 2x for the NPU as a .wpack (tools/upscale/layer/fsr4_wpack.h): RGBA8 w x h in, RGBA8 2w x 2h out.
// malloc'd; NULL when out of memory.
uint8_t *npu_sr_graph_build(uint32_t w, uint32_t h, size_t *bytes);
