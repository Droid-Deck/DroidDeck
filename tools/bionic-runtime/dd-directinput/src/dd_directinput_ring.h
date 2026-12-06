/*
 * dd-directinput: the read side of DroidDeck's controller ring file (one per pad slot), shared by the
 * XInput DLL and its host test.
 *
 * The app (input/FakeInputWriter.java) writes each slot's ring file; fakeinput_steam.cpp reads its events
 * for Wine's evdev path. The 64-byte header (FakeInputRingHeader, ABI-stable) also carries a snapshot of
 * the whole pad that the writer updates on every publish, under a sequence counter:
 *
 *    0 u32 magic 0x46494252      16 u64 write_seq            40 u32 snapshot buttons (bit = BUTTON_MAP index)
 *    4 u32 version 2             24 u64 generation           44 i16 snapshot axes[8]
 *    8 u32 event size 24         32 u64 snapshot_seq         60 u32 resync_seq
 *   12 u32 capacity 4096
 *
 * Snapshot protocol (FakeInputWriter.writeSnapshotLocked): seq + 1 (odd), store fence, buttons and axes,
 * store fence, seq + 2 (even). A reader takes the state when it saw the same even seq before and after.
 * Only 32-bit loads are used: on i386 a 64-bit atomic load is a cmpxchg8b, which writes and so faults on a
 * read-only view; the low halves of seq and generation are enough to see a change.
 *
 * Axes: [0] left X, [1] left Y, [2] right X, [3] right Y (evdev sense, -32767..32767, Y positive = down),
 * [4] right trigger, [5] left trigger (0..255), [6] hat X, [7] hat Y (-1, 0, 1; Y -1 = up).
 */
#ifndef DD_DIRECTINPUT_RING_H
#define DD_DIRECTINPUT_RING_H

#include <stddef.h>
#include <stdint.h>

#define DDI_RING_MAGIC 0x46494252u
#define DDI_RING_VERSION 2u
#define DDI_RING_EVENT_SIZE 24u
#define DDI_RING_CAPACITY 4096u
#define DDI_RING_HEADER_SIZE 64u

#define DDI_OFF_MAGIC 0u
#define DDI_OFF_VERSION 4u
#define DDI_OFF_EVENT_SIZE 8u
#define DDI_OFF_CAPACITY 12u
#define DDI_OFF_GENERATION 24u /* low half */
#define DDI_OFF_SNAP_SEQ 32u   /* low half */
#define DDI_OFF_SNAP_BUTTONS 40u
#define DDI_OFF_SNAP_AXES 44u

/* Snapshot button bits: FakeInputWriter.BUTTON_MAP index (QAM = DroidDeck's quick-access button). */
enum {
    DDI_B_A, DDI_B_B, DDI_B_X, DDI_B_Y, DDI_B_TL, DDI_B_TR, DDI_B_SELECT, DDI_B_START,
    DDI_B_THUMBL, DDI_B_THUMBR, DDI_B_MODE, DDI_B_QAM,
};

enum { DDI_A_LX, DDI_A_LY, DDI_A_RX, DDI_A_RY, DDI_A_RT, DDI_A_LT, DDI_A_HATX, DDI_A_HATY };

/* XInput button bits */
#define DDI_XI_DPAD_UP 0x0001u
#define DDI_XI_DPAD_DOWN 0x0002u
#define DDI_XI_DPAD_LEFT 0x0004u
#define DDI_XI_DPAD_RIGHT 0x0008u
#define DDI_XI_START 0x0010u
#define DDI_XI_BACK 0x0020u
#define DDI_XI_LEFT_THUMB 0x0040u
#define DDI_XI_RIGHT_THUMB 0x0080u
#define DDI_XI_LEFT_SHOULDER 0x0100u
#define DDI_XI_RIGHT_SHOULDER 0x0200u
#define DDI_XI_GUIDE 0x0400u
#define DDI_XI_A 0x1000u
#define DDI_XI_B 0x2000u
#define DDI_XI_X 0x4000u
#define DDI_XI_Y 0x8000u

typedef struct {
    uint32_t seq;        /* low half of snapshot_seq (even) */
    uint32_t generation; /* low half */
    uint32_t buttons;
    int16_t axes[8];
} ddi_snap;

typedef struct {
    uint16_t buttons;
    uint8_t lt, rt;
    int16_t lx, ly, rx, ry;
} ddi_pad;

static inline uint32_t ddi_ld32(const uint8_t *v, uint32_t off, int order) {
    return __atomic_load_n((const uint32_t *)(const void *)(v + off), order);
}

/* 1 if the view starts with a version-2 ring header of the size this file reads. */
static inline int ddi_valid(const uint8_t *v) {
    return ddi_ld32(v, DDI_OFF_MAGIC, __ATOMIC_RELAXED) == DDI_RING_MAGIC &&
           ddi_ld32(v, DDI_OFF_VERSION, __ATOMIC_RELAXED) == DDI_RING_VERSION &&
           ddi_ld32(v, DDI_OFF_EVENT_SIZE, __ATOMIC_RELAXED) == DDI_RING_EVENT_SIZE &&
           ddi_ld32(v, DDI_OFF_CAPACITY, __ATOMIC_RELAXED) == DDI_RING_CAPACITY;
}

/* A consistent copy of the snapshot, in at most `attempts` tries; 0 if the writer kept lapping it. */
static inline int ddi_snapshot(const uint8_t *v, ddi_snap *out, unsigned attempts) {
    for (unsigned i = 0; i < attempts; i++) {
        uint32_t s1 = ddi_ld32(v, DDI_OFF_SNAP_SEQ, __ATOMIC_ACQUIRE);
        if (s1 & 1u) continue;
        uint32_t gen = ddi_ld32(v, DDI_OFF_GENERATION, __ATOMIC_RELAXED);
        uint32_t buttons = ddi_ld32(v, DDI_OFF_SNAP_BUTTONS, __ATOMIC_RELAXED);
        uint32_t w[4];
        for (unsigned k = 0; k < 4; k++) w[k] = ddi_ld32(v, DDI_OFF_SNAP_AXES + 4u * k, __ATOMIC_RELAXED);
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (ddi_ld32(v, DDI_OFF_SNAP_SEQ, __ATOMIC_RELAXED) != s1) continue;
        out->seq = s1;
        out->generation = gen;
        out->buttons = buttons;
        for (unsigned k = 0; k < 4; k++) { /* little endian: axis 2k in the low half */
            out->axes[2 * k] = (int16_t)(uint16_t)(w[k] & 0xffffu);
            out->axes[2 * k + 1] = (int16_t)(uint16_t)(w[k] >> 16);
        }
        return 1;
    }
    return 0;
}

static inline int16_t ddi_flip(int16_t v) { /* evdev Y (down = +) to XInput Y (up = +) */
    return v == INT16_MIN ? INT16_MAX : (int16_t)-v;
}

static inline uint8_t ddi_trigger(int16_t v) {
    return v <= 0 ? 0 : v >= 255 ? 255 : (uint8_t)v;
}

/* The snapshot as an XInput pad; Guide only when `guide` (XInputGetStateEx). */
static inline void ddi_map(const ddi_snap *s, int guide, ddi_pad *p) {
    static const uint16_t bit[11] = {
        DDI_XI_A, DDI_XI_B, DDI_XI_X, DDI_XI_Y, DDI_XI_LEFT_SHOULDER, DDI_XI_RIGHT_SHOULDER,
        DDI_XI_BACK, DDI_XI_START, DDI_XI_LEFT_THUMB, DDI_XI_RIGHT_THUMB, DDI_XI_GUIDE,
    };
    uint16_t b = 0;
    for (unsigned i = 0; i < 11; i++)
        if (s->buttons & (1u << i)) b |= bit[i];
    if (!guide) b &= (uint16_t)~DDI_XI_GUIDE;
    if (s->axes[DDI_A_HATX] < 0) b |= DDI_XI_DPAD_LEFT;
    if (s->axes[DDI_A_HATX] > 0) b |= DDI_XI_DPAD_RIGHT;
    if (s->axes[DDI_A_HATY] < 0) b |= DDI_XI_DPAD_UP;
    if (s->axes[DDI_A_HATY] > 0) b |= DDI_XI_DPAD_DOWN;
    p->buttons = b;
    p->lx = s->axes[DDI_A_LX];
    p->ly = ddi_flip(s->axes[DDI_A_LY]);
    p->rx = s->axes[DDI_A_RX];
    p->ry = ddi_flip(s->axes[DDI_A_RY]);
    p->lt = ddi_trigger(s->axes[DDI_A_LT]);
    p->rt = ddi_trigger(s->axes[DDI_A_RT]);
}

/* FAKE_EVDEV_MEMFD_PATHS: "<slot>=<unix path>;..." -> take(ctx, slot, path, len) for slots 0..max-1. */
#define DDI_DEFINE_PARSE_PATHS(fname, CH)                                                              \
    static void fname(const CH *s, void (*take)(void *, uint32_t, const CH *, size_t), void *ctx,     \
                      uint32_t max) {                                                                  \
        while (s && *s) {                                                                              \
            const CH *e = s;                                                                           \
            while (*e && *e != ';') e++;                                                               \
            const CH *q = s;                                                                           \
            uint32_t slot = 0;                                                                         \
            int digits = 0;                                                                            \
            while (q < e && *q >= '0' && *q <= '9' && digits < 3) slot = slot * 10u + (uint32_t)(*q++ - '0'), digits++; \
            if (digits && q < e && *q == '=' && q + 1 < e && slot < max) take(ctx, slot, q + 1, (size_t)(e - q - 1)); \
            s = *e ? e + 1 : e;                                                                        \
        }                                                                                              \
    }

#endif
