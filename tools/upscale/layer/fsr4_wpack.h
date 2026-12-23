// The .wpack graph format fsr4_qnn.c compiles on the device: header, 1056 bytes of pass 0 constants, tensors, ops,
// payload.
#pragma once
#include <stdint.h>

#define WPK_MAGIC 0x314B505734525346ULL /* "FSR4WPK1" */

enum {
    WPK_TK_APP_WRITE    = 0,
    WPK_TK_APP_READ     = 1,
    WPK_TK_NATIVE       = 2,
    WPK_TK_STATIC_U8    = 3,
    WPK_TK_STATIC_S32   = 4,
    WPK_TK_APP_WRITE_S8 = 5,
    WPK_TK_APP_READ_S8  = 6,
    WPK_TK_NATIVE_S8    = 7,
    WPK_TK_STATIC_S8    = 8,
    // One scale per output channel, offset 0. The data is followed by that many floats; data_size covers both.
    WPK_TK_STATIC_S8_CH  = 9,  // a convolution's weights (channels on axis 3)
    WPK_TK_STATIC_S32_CH = 10, // its bias (channels on axis 0)

    WPK_OP_CONV2D         = 1,
    WPK_OP_RELU           = 2,
    WPK_OP_ADD            = 3,
    WPK_OP_CONCAT         = 4,
    WPK_OP_SLICE_CH       = 5,
    WPK_OP_DEPTH_TO_SPACE = 6,
    WPK_OP_CONVERT        = 7,
    WPK_OP_SLICE_HW       = 8,
    WPK_OP_PAD_HW         = 9,
};

typedef struct __attribute__((packed)) {
    uint64_t magic;
    uint32_t version;
    uint32_t in_h, in_w, in_c;
    uint32_t out_h, out_w, out_c;
    uint32_t num_tensors, num_ops;
    uint32_t in_tid;
    float    s_in, s_out;
    uint32_t out_tid, payload_bytes;
} WlWpkHeader;

typedef struct __attribute__((packed)) {
    uint32_t id, kind;
    uint32_t dims[4];
    uint32_t rank;
    float    scale;
    int32_t  offset;
    uint32_t data_offset, data_size;
} WlWpkTensor;

typedef struct __attribute__((packed)) {
    uint32_t op_type;
    uint32_t in_ids[3];
    uint32_t num_ins, out_id;
    uint32_t p0, p1, p2, p3;
} WlWpkOp;

#if defined(__STDC_VERSION__) && __STDC_VERSION__ >= 201112L
_Static_assert(sizeof(WlWpkHeader) == 64, "WlWpkHeader size");
_Static_assert(sizeof(WlWpkTensor) == 44, "WlWpkTensor size");
_Static_assert(sizeof(WlWpkOp) == 40, "WlWpkOp size");
#endif
