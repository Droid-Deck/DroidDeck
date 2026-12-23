#include "npu_sr_graph.h"

#include "fsr4_qnn.h"
#include "fsr4_wpack.h"
#include "quicksrnet_x2_i8.h"

#include <stdlib.h>
#include <string.h>

#define KERNEL 3
#define SCALE 2
#define TENSORS (1 + QSR_LAYERS * 3 + 1)
#define OPS (QSR_LAYERS + 1)

static const float UNORM8 = 1.0f / 255.0f;

struct pack {
    WlWpkTensor tensors[TENSORS];
    WlWpkOp ops[OPS];
    uint32_t tensor_count, op_count, payload_bytes;
    uint8_t *payload;
};

static uint32_t add_tensor(struct pack *p, uint32_t kind, uint32_t rank, const uint32_t dims[4], float scale) {
    WlWpkTensor *t = &p->tensors[p->tensor_count];
    memset(t, 0, sizeof *t);
    t->id = p->tensor_count;
    t->kind = kind;
    t->rank = rank;
    for (uint32_t i = 0; i < rank; i++) t->dims[i] = dims[i];
    t->scale = scale;
    return p->tensor_count++;
}

static uint32_t add_static(struct pack *p, uint32_t kind, uint32_t rank, const uint32_t dims[4],
                           const void *data, uint32_t bytes, const float *scales, float scale_mul, uint32_t channels) {
    uint32_t id = add_tensor(p, kind, rank, dims, 0.0f);
    WlWpkTensor *t = &p->tensors[id];
    t->data_offset = p->payload_bytes;
    t->data_size = bytes + channels * (uint32_t) sizeof(float);
    if (p->payload) {
        memcpy(p->payload + t->data_offset, data, bytes);
        for (uint32_t c = 0; c < channels; c++) {
            float s = scales[c] * scale_mul;
            memcpy(p->payload + t->data_offset + bytes + c * sizeof s, &s, sizeof s);
        }
    }
    p->payload_bytes += (t->data_size + 63u) & ~63u;
    return id;
}

static void describe(struct pack *p, uint32_t w, uint32_t h) {
    p->tensor_count = p->op_count = p->payload_bytes = 0;
    const uint32_t in_dims[4] = {1, h, w, (uint32_t) qsr_layers[0].in};
    uint32_t prev = add_tensor(p, WPK_TK_APP_WRITE, 4, in_dims, UNORM8);
    for (int i = 0; i < QSR_LAYERS; i++) {
        const struct qsr_layer *l = &qsr_layers[i];
        const uint32_t in = (uint32_t) l->in, out = (uint32_t) l->out;
        const uint32_t w_dims[4] = {KERNEL, KERNEL, in, out}, b_dims[4] = {out};
        const uint32_t o_dims[4] = {1, h, w, out};
        uint32_t weights = add_static(p, WPK_TK_STATIC_S8_CH, 4, w_dims, l->weights, KERNEL * KERNEL * in * out,
                                      l->scales, 1.0f, out);
        uint32_t bias = add_static(p, WPK_TK_STATIC_S32_CH, 1, b_dims, l->bias, out * 4u, l->scales, UNORM8, out);
        // Each layer clips to 0..1, which is exactly what the uint8 output can hold.
        uint32_t result = add_tensor(p, WPK_TK_NATIVE, 4, o_dims, UNORM8);
        p->ops[p->op_count++] = (WlWpkOp) {.op_type = WPK_OP_CONV2D, .in_ids = {prev, weights, bias}, .num_ins = 3,
                                           .out_id = result, .p0 = 1, .p1 = KERNEL / 2, .p2 = 1};
        prev = result;
    }
    const uint32_t out_dims[4] = {1, h * SCALE, w * SCALE, 4};
    uint32_t image = add_tensor(p, WPK_TK_APP_READ, 4, out_dims, UNORM8);
    p->ops[p->op_count++] = (WlWpkOp) {.op_type = WPK_OP_DEPTH_TO_SPACE, .in_ids = {prev}, .num_ins = 1,
                                       .out_id = image, .p0 = SCALE};
}

uint8_t *npu_sr_graph_build(uint32_t w, uint32_t h, size_t *bytes) {
    struct pack p = {0};
    describe(&p, w, h);
    const size_t tensors_off = sizeof(WlWpkHeader) + WL_FSR4_PASS0_WB_BYTES;
    const size_t ops_off = tensors_off + sizeof p.tensors;
    const size_t payload_off = ops_off + sizeof p.ops;
    *bytes = payload_off + p.payload_bytes;
    uint8_t *out = calloc(1, *bytes);
    if (!out) return NULL;
    p.payload = out + payload_off;
    describe(&p, w, h);
    const WlWpkHeader hdr = {.magic = WPK_MAGIC, .version = 1, .in_h = h, .in_w = w, .in_c = 4,
                             .out_h = h * SCALE, .out_w = w * SCALE, .out_c = 4,
                             .num_tensors = p.tensor_count, .num_ops = p.op_count, .in_tid = 0,
                             .s_in = UNORM8, .s_out = UNORM8, .out_tid = p.tensor_count - 1,
                             .payload_bytes = p.payload_bytes};
    memcpy(out, &hdr, sizeof hdr);
    memcpy(out + tensors_off, p.tensors, sizeof p.tensors);
    memcpy(out + ops_off, p.ops, sizeof p.ops);
    return out;
}
