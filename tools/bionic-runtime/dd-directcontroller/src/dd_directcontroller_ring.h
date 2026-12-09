/*
 * dd-directcontroller: the read side of DroidDeck's controller ring file (one per pad slot), shared by the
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
#ifndef DD_DIRECTCONTROLLER_RING_H
#define DD_DIRECTCONTROLLER_RING_H

#include <stddef.h>
#include <stdint.h>

#define DDC_RING_MAGIC 0x46494252u
#define DDC_RING_VERSION 2u
#define DDC_RING_EVENT_SIZE 24u
#define DDC_RING_CAPACITY 4096u
#define DDC_RING_HEADER_SIZE 64u

#define DDC_OFF_MAGIC 0u
#define DDC_OFF_VERSION 4u
#define DDC_OFF_EVENT_SIZE 8u
#define DDC_OFF_CAPACITY 12u
#define DDC_OFF_GENERATION 24u /* low half */
#define DDC_OFF_SNAP_SEQ 32u   /* low half */
#define DDC_OFF_SNAP_BUTTONS 40u
#define DDC_OFF_SNAP_AXES 44u

/* Snapshot button bits: FakeInputWriter.BUTTON_MAP index (QAM = DroidDeck's quick-access button). */
enum {
    DDC_B_A, DDC_B_B, DDC_B_X, DDC_B_Y, DDC_B_TL, DDC_B_TR, DDC_B_SELECT, DDC_B_START,
    DDC_B_THUMBL, DDC_B_THUMBR, DDC_B_MODE, DDC_B_QAM,
};

enum { DDC_A_LX, DDC_A_LY, DDC_A_RX, DDC_A_RY, DDC_A_RT, DDC_A_LT, DDC_A_HATX, DDC_A_HATY };

/* XInput button bits */
#define DDC_XI_DPAD_UP 0x0001u
#define DDC_XI_DPAD_DOWN 0x0002u
#define DDC_XI_DPAD_LEFT 0x0004u
#define DDC_XI_DPAD_RIGHT 0x0008u
#define DDC_XI_START 0x0010u
#define DDC_XI_BACK 0x0020u
#define DDC_XI_LEFT_THUMB 0x0040u
#define DDC_XI_RIGHT_THUMB 0x0080u
#define DDC_XI_LEFT_SHOULDER 0x0100u
#define DDC_XI_RIGHT_SHOULDER 0x0200u
#define DDC_XI_GUIDE 0x0400u
#define DDC_XI_A 0x1000u
#define DDC_XI_B 0x2000u
#define DDC_XI_X 0x4000u
#define DDC_XI_Y 0x8000u

typedef struct {
    uint32_t seq;        /* low half of snapshot_seq (even) */
    uint32_t generation; /* low half */
    uint32_t buttons;
    int16_t axes[8];
} ddc_snap;

typedef struct {
    uint16_t buttons;
    uint8_t lt, rt;
    int16_t lx, ly, rx, ry;
} ddc_pad;

static inline uint32_t ddc_ld32(const uint8_t *v, uint32_t off, int order) {
    return __atomic_load_n((const uint32_t *)(const void *)(v + off), order);
}

/* 1 if the view starts with a version-2 ring header of the size this file reads. */
static inline int ddc_valid(const uint8_t *v) {
    return ddc_ld32(v, DDC_OFF_MAGIC, __ATOMIC_RELAXED) == DDC_RING_MAGIC &&
           ddc_ld32(v, DDC_OFF_VERSION, __ATOMIC_RELAXED) == DDC_RING_VERSION &&
           ddc_ld32(v, DDC_OFF_EVENT_SIZE, __ATOMIC_RELAXED) == DDC_RING_EVENT_SIZE &&
           ddc_ld32(v, DDC_OFF_CAPACITY, __ATOMIC_RELAXED) == DDC_RING_CAPACITY;
}

/* A consistent copy of the snapshot, in at most `attempts` tries; 0 if the writer kept lapping it. */
static inline int ddc_snapshot(const uint8_t *v, ddc_snap *out, unsigned attempts) {
    for (unsigned i = 0; i < attempts; i++) {
        uint32_t s1 = ddc_ld32(v, DDC_OFF_SNAP_SEQ, __ATOMIC_ACQUIRE);
        if (s1 & 1u) continue;
        uint32_t gen = ddc_ld32(v, DDC_OFF_GENERATION, __ATOMIC_RELAXED);
        uint32_t buttons = ddc_ld32(v, DDC_OFF_SNAP_BUTTONS, __ATOMIC_RELAXED);
        uint32_t w[4];
        for (unsigned k = 0; k < 4; k++) w[k] = ddc_ld32(v, DDC_OFF_SNAP_AXES + 4u * k, __ATOMIC_RELAXED);
        __atomic_thread_fence(__ATOMIC_ACQUIRE);
        if (ddc_ld32(v, DDC_OFF_SNAP_SEQ, __ATOMIC_RELAXED) != s1) continue;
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

static inline int16_t ddc_flip(int16_t v) { /* evdev Y (down = +) to XInput Y (up = +) */
    return v == INT16_MIN ? INT16_MAX : (int16_t)-v;
}

static inline uint8_t ddc_trigger(int16_t v) {
    return v <= 0 ? 0 : v >= 255 ? 255 : (uint8_t)v;
}

/* The snapshot as an XInput pad; Guide only when `guide` (XInputGetStateEx). */
static inline void ddc_map(const ddc_snap *s, int guide, ddc_pad *p) {
    static const uint16_t bit[11] = {
        DDC_XI_A, DDC_XI_B, DDC_XI_X, DDC_XI_Y, DDC_XI_LEFT_SHOULDER, DDC_XI_RIGHT_SHOULDER,
        DDC_XI_BACK, DDC_XI_START, DDC_XI_LEFT_THUMB, DDC_XI_RIGHT_THUMB, DDC_XI_GUIDE,
    };
    uint16_t b = 0;
    for (unsigned i = 0; i < 11; i++)
        if (s->buttons & (1u << i)) b |= bit[i];
    if (!guide) b &= (uint16_t)~DDC_XI_GUIDE;
    if (s->axes[DDC_A_HATX] < 0) b |= DDC_XI_DPAD_LEFT;
    if (s->axes[DDC_A_HATX] > 0) b |= DDC_XI_DPAD_RIGHT;
    if (s->axes[DDC_A_HATY] < 0) b |= DDC_XI_DPAD_UP;
    if (s->axes[DDC_A_HATY] > 0) b |= DDC_XI_DPAD_DOWN;
    p->buttons = b;
    p->lx = s->axes[DDC_A_LX];
    p->ly = ddc_flip(s->axes[DDC_A_LY]);
    p->rx = s->axes[DDC_A_RX];
    p->ry = ddc_flip(s->axes[DDC_A_RY]);
    p->lt = ddc_trigger(s->axes[DDC_A_LT]);
    p->rt = ddc_trigger(s->axes[DDC_A_RT]);
}

/* The whole ring (header + events): a view this long can read the newest event's timestamp. */
#define DDC_RING_FULL_SIZE (DDC_RING_HEADER_SIZE + DDC_RING_CAPACITY * DDC_RING_EVENT_SIZE) /* 98368 */
#define DDC_OFF_WRITE_SEQ 16u /* low half */

/* Unix microseconds of the newest event in a full-ring view (app rings: System.currentTimeMillis, Steam's
 * virtual pads: gettimeofday), or 0 when there is none. Two 32-bit loads per field: the writer may be
 * replacing the entry, so the caller checks the result is plausible. */
static inline int64_t ddc_newest_event_us(const uint8_t *v) {
    uint32_t w = ddc_ld32(v, DDC_OFF_WRITE_SEQ, __ATOMIC_ACQUIRE);
    if (!w) return 0;
    uint32_t off = DDC_RING_HEADER_SIZE + ((w - 1u) & (DDC_RING_CAPACITY - 1u)) * DDC_RING_EVENT_SIZE;
    uint64_t sec = (uint64_t)ddc_ld32(v, off, __ATOMIC_RELAXED) | (uint64_t)ddc_ld32(v, off + 4u, __ATOMIC_RELAXED) << 32;
    uint64_t usec = (uint64_t)ddc_ld32(v, off + 8u, __ATOMIC_RELAXED) | (uint64_t)ddc_ld32(v, off + 12u, __ATOMIC_RELAXED) << 32;
    if (usec >= 1000000u) return 0;
    return (int64_t)sec * 1000000 + (int64_t)usec;
}

/* Steam's virtual pads. Steam makes them through /dev/uinput; fakeinput_steam.cpp (publish_uinput) keeps
 * each as <FAKE_EVDEV_DIR>/.uinput-event<K> (K = 16..63, the node <FAKE_EVDEV_DIR>/event<K>): a ring like
 * the app's, with the same snapshot (flush_uinput), followed by fakeinput's UinputDescription:
 *    0 u32 magic 0x46495544    8 input_id (bustype, vendor, product, version)   164 evbits[4]
 *    4 i32 owner pid          16 u32 ff_effects_max  20 name[80]  100 phys[64]  168 keybits[96]  264 absbits[8]
 * A Steam virtual pad reports sticks -32767..32767, triggers 0..255 and the hat -1..1, like the app's pads,
 * so the snapshot reads the same way. */
#define DDC_UINPUT_FIRST 16u
#define DDC_UINPUT_LIMIT 64u
#define DDC_UINPUT_DESC_OFF DDC_RING_FULL_SIZE
#define DDC_UINPUT_DESC_SIZE 1824u
#define DDC_UINPUT_FILE_SIZE (DDC_UINPUT_DESC_OFF + DDC_UINPUT_DESC_SIZE) /* 100192 */
#define DDC_UINPUT_MAGIC 0x46495544u
#define DDC_UD_EVBITS 164u
#define DDC_UD_KEYBITS 168u
#define DDC_UD_ABSBITS 264u
#define DDC_UD_CHECK_LEN 272u

static inline int ddc_bit(const uint8_t *bits, unsigned n) { return (bits[n >> 3] >> (n & 7u)) & 1; }

/* 1 if the first DDC_UD_CHECK_LEN bytes of a UinputDescription describe a gamepad (fakeinput's
 * is_gamepad: EV_KEY with BTN_SOUTH, EV_ABS with ABS_X). */
static inline int ddc_uinput_gamepad(const uint8_t *d) {
    uint32_t magic = (uint32_t)d[0] | (uint32_t)d[1] << 8 | (uint32_t)d[2] << 16 | (uint32_t)d[3] << 24;
    return magic == DDC_UINPUT_MAGIC && ddc_bit(d + DDC_UD_EVBITS, 1u /* EV_KEY */) &&
           ddc_bit(d + DDC_UD_EVBITS, 3u /* EV_ABS */) && ddc_bit(d + DDC_UD_KEYBITS, 0x130u /* BTN_SOUTH */) &&
           ddc_bit(d + DDC_UD_ABSBITS, 0u /* ABS_X */);
}

/* Measurement (DD_DIRECTCONTROLLER_MEASURE): two answers count as the same pad state when the buttons
 * match exactly and sticks / triggers are within these distances. Wine's path turns the evdev value into
 * a HID value and back, which can move it by a few units. */
#define DDC_MEASURE_STICK_TOL 512
#define DDC_MEASURE_TRIGGER_TOL 3
#define DDC_MEASURE_BUCKETS 256u /* 1 ms each; the last one holds everything from 255 ms */

static inline int ddc_near(int a, int b, int tol) { return a - b <= tol && b - a <= tol; }

static inline int ddc_pad_same(const ddc_pad *a, const ddc_pad *b) {
    return a->buttons == b->buttons && ddc_near(a->lt, b->lt, DDC_MEASURE_TRIGGER_TOL) &&
           ddc_near(a->rt, b->rt, DDC_MEASURE_TRIGGER_TOL) && ddc_near(a->lx, b->lx, DDC_MEASURE_STICK_TOL) &&
           ddc_near(a->ly, b->ly, DDC_MEASURE_STICK_TOL) && ddc_near(a->rx, b->rx, DDC_MEASURE_STICK_TOL) &&
           ddc_near(a->ry, b->ry, DDC_MEASURE_STICK_TOL);
}

/* The bucket holding the permille-th share of `total` samples in a DDC_MEASURE_BUCKETS histogram. */
static inline unsigned ddc_hist_quantile(const uint32_t *hist, uint32_t total, unsigned permille) {
    if (!total) return 0;
    uint64_t want = ((uint64_t)total * permille + 999u) / 1000u;
    if (!want) want = 1;
    uint64_t seen = 0;
    for (unsigned i = 0; i < DDC_MEASURE_BUCKETS; i++) {
        seen += hist[i];
        if (seen >= want) return i;
    }
    return DDC_MEASURE_BUCKETS - 1u;
}

/* FAKE_EVDEV_MEMFD_PATHS: "<slot>=<unix path>;..." -> take(ctx, slot, path, len) for slots 0..max-1. */
#define DDC_DEFINE_PARSE_PATHS(fname, CH)                                                              \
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
