#include "npu_sr_graph.h"
#include "fsr4_qnn.h"
#include "fsr4_wpack.h"

#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

enum { W = 24, H = 16 };
static const uint8_t *payload;
static WlWpkTensor tensors[64];
static uint8_t *values[64];

static float scale_of(const WlWpkTensor *t, uint32_t channel, uint32_t channels) {
    float s;
    memcpy(&s, payload + t->data_offset + t->data_size - (channels - channel) * sizeof s, sizeof s);
    return s;
}

static void convolve(const WlWpkOp *op) {
    const WlWpkTensor *in = &tensors[op->in_ids[0]], *k = &tensors[op->in_ids[1]], *b = &tensors[op->in_ids[2]];
    const WlWpkTensor *out = &tensors[op->out_id];
    const int h = (int)in->dims[1], w = (int)in->dims[2], ic = (int)in->dims[3], oc = (int)out->dims[3];
    assert(k->kind == WPK_TK_STATIC_S8_CH && b->kind == WPK_TK_STATIC_S32_CH && op->p0 == 1 && op->p1 == 1 && op->p2 == 1);
    assert(k->dims[0] == 3 && k->dims[1] == 3 && (int)k->dims[2] == ic && (int)k->dims[3] == oc && (int)b->dims[0] == oc);
    assert(k->data_size == 9u * (uint32_t)(ic * oc) + (uint32_t)oc * 4 && b->data_size == (uint32_t)oc * 8);
    const int8_t *weights = (const int8_t *)(payload + k->data_offset);
    const int32_t *bias = (const int32_t *)(const void *)(payload + b->data_offset);
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) for (int o = 0; o < oc; o++) {
        int32_t sum = bias[o];
        for (int ky = 0; ky < 3; ky++) for (int kx = 0; kx < 3; kx++) {
            const int sy = y + ky - 1, sx = x + kx - 1;
            if (sy < 0 || sy >= h || sx < 0 || sx >= w) continue;
            for (int i = 0; i < ic; i++)
                sum += weights[((ky * 3 + kx) * ic + i) * oc + o] * values[in->id][(sy * w + sx) * ic + i];
        }
        assert(fabsf(scale_of(b, (uint32_t)o, (uint32_t)oc) - scale_of(k, (uint32_t)o, (uint32_t)oc) * in->scale) < 1e-9f);
        const float v = (float)sum * scale_of(k, (uint32_t)o, (uint32_t)oc) * in->scale / out->scale;
        values[out->id][(y * w + x) * oc + o] = (uint8_t)(v <= 0 ? 0 : v >= 255 ? 255 : lrintf(v));
    }
}

static void depth_to_space(const WlWpkOp *op) {
    const WlWpkTensor *in = &tensors[op->in_ids[0]], *out = &tensors[op->out_id];
    const int s = (int)op->p0, w = (int)out->dims[2], h = (int)out->dims[1], c = (int)out->dims[3];
    assert(s == 2 && (int)in->dims[3] == c * s * s);
    for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) for (int o = 0; o < c; o++)
        values[out->id][(y * w + x) * c + o] =
            values[in->id][((y / s) * (w / s) + x / s) * c * s * s + ((y % s) * s + x % s) * c + o];
}

int main(void) {
    size_t bytes = 0;
    uint8_t *pack = npu_sr_graph_build(W, H, &bytes);
    assert(pack);
    WlWpkHeader hdr;
    memcpy(&hdr, pack, sizeof hdr);
    assert(hdr.magic == WPK_MAGIC && hdr.in_w == W && hdr.in_h == H && hdr.in_c == 4);
    assert(hdr.out_w == W * 2 && hdr.out_h == H * 2 && hdr.out_c == 4 && hdr.num_tensors <= 64);
    const size_t at = sizeof hdr + WL_FSR4_PASS0_WB_BYTES;
    const size_t ops_at = at + hdr.num_tensors * sizeof(WlWpkTensor);
    const size_t payload_at = ops_at + hdr.num_ops * sizeof(WlWpkOp);
    assert(bytes == payload_at + hdr.payload_bytes);
    memcpy(tensors, pack + at, hdr.num_tensors * sizeof(WlWpkTensor));
    payload = pack + payload_at;
    for (uint32_t i = 0; i < hdr.num_tensors; i++) {
        const WlWpkTensor *t = &tensors[i];
        assert(t->id == i && t->data_offset + t->data_size <= hdr.payload_bytes);
        if (t->rank == 4 && !t->data_size) values[i] = malloc((size_t)t->dims[1] * t->dims[2] * t->dims[3]);
    }

    /* Two flat colours side by side, with an alpha that must not matter. */
    static const uint8_t left[3] = {200, 90, 30}, right[3] = {40, 120, 180};
    for (int i = 0; i < W * H; i++) {
        memcpy(values[hdr.in_tid] + i * 4, i % W < W / 2 ? left : right, 3);
        values[hdr.in_tid][i * 4 + 3] = (uint8_t)(i * 37);
    }
    for (uint32_t i = 0; i < hdr.num_ops; i++) {
        WlWpkOp op;
        memcpy(&op, pack + ops_at + i * sizeof op, sizeof op);
        if (op.op_type == WPK_OP_CONV2D) convolve(&op);
        else {
            assert(op.op_type == WPK_OP_DEPTH_TO_SPACE);
            depth_to_space(&op);
        }
    }
    const uint8_t *out = values[hdr.out_tid];
    int worst = 0;
    for (int y = 0; y < H * 2; y++) for (int x = 0; x < W * 2; x++) {
        const uint8_t *p = out + (y * W * 2 + x) * 4, *want = x < W ? left : right;
        assert(p[3] == 255);
        if (y < 10 || y >= H * 2 - 10 || x < 10 || x >= W * 2 - 10 || abs(x - W) < 6) continue;
        for (int c = 0; c < 3; c++) if (abs(p[c] - want[c]) > worst) worst = abs(p[c] - want[c]);
    }
    printf("worst %d\n", worst);
    return worst <= 4 ? 0 : 1;
}
