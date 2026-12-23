#ifndef DD_DIRECT_CHOICE_H
#define DD_DIRECT_CHOICE_H
#include <stdint.h>

/* Whether a game's frame, whose fence came with it, goes to the display itself or as a copy. A copy gives the buffer
 * back to the game at once, which keeps a light game steadier. In a heavy one it waits behind the game's next frame on
 * the GPU, and the buffer itself is faster by far. The time the copies take tells the two apart. A game just short of
 * the refresh rate can have slow copies and still lose frames while the display holds its buffers, so after each change
 * the pace of the frames is compared with the pace before it, and the faster way stays. */
/* A copy takes 4 to 6 ms on an Adreno 740 that a light game leaves at a low clock, and 14 ms or more behind a busy one. */
#define DD_COPY_SLOW_NS 8000000LL
#define DD_COPY_SEEN 16
#define DD_COPY_SLOW_MAX 6
#define DD_TRY_SLOW_MAX 3
#define DD_TRY_FIRST_NS 3000000000LL
#define DD_TRY_GAP_MAX_NS 120000000000LL
#define DD_COPY_SETTLED_NS 30000000000LL
/* The first frames after a change were made ready the way before it. */
#define DD_PACE_SKIP 6
#define DD_PACE_SEEN 24
#define DD_PACE_PAUSE_NS 250000000LL
#define DD_BAR_FIRST_NS 15000000000LL

struct dd_direct_choice {
    int direct;
    int trying;          /* copies are being tried after direct frames */
    int slow;
    uint32_t recent;     /* one bit for each of the last DD_COPY_SEEN copies, set when it was slow */
    int64_t gap_ns, try_ns, copying_since_ns;
    int64_t at[DD_PACE_SEEN + 1];  /* when the last frames of the present way came */
    int frames, compared;
    int64_t other_pace_ns;         /* time per frame on the way before this one, 0 when not known */
    int64_t bar_ns, bar_gap_ns;    /* direct frames were the slower way: none before bar_ns */
};

static inline int64_t dd_direct_next_gap(int64_t gap_ns, int64_t first_ns) {
    if (!gap_ns) return first_ns;
    return gap_ns >= DD_TRY_GAP_MAX_NS / 2 ? DD_TRY_GAP_MAX_NS : gap_ns * 2;
}

/* Time per frame over the last DD_PACE_SEEN frames of the present way, 0 while there are too few. */
static inline int64_t dd_direct_pace(const struct dd_direct_choice *c) {
    if (c->frames <= DD_PACE_SKIP + DD_PACE_SEEN) return 0;
    return (c->at[(c->frames - 1) % (DD_PACE_SEEN + 1)] - c->at[c->frames % (DD_PACE_SEEN + 1)]) / DD_PACE_SEEN;
}

static inline void dd_direct_turn(struct dd_direct_choice *c, int direct) {
    c->other_pace_ns = dd_direct_pace(c);
    c->direct = direct;
    c->frames = 0;
    c->compared = 0;
}

static inline int dd_direct_slower(int64_t direct_pace_ns, int64_t copy_pace_ns) {
    return direct_pace_ns && copy_pace_ns && direct_pace_ns > copy_pace_ns + copy_pace_ns / 10;
}

static inline void dd_direct_bar(struct dd_direct_choice *c, int64_t now_ns) {
    c->bar_gap_ns = dd_direct_next_gap(c->bar_gap_ns, DD_BAR_FIRST_NS);
    c->bar_ns = now_ns + c->bar_gap_ns;
}

static inline void dd_direct_to_copies(struct dd_direct_choice *c, int64_t now_ns, int trying) {
    dd_direct_turn(c, 0);
    c->trying = trying;
    c->recent = 0;
    c->slow = 0;
    c->copying_since_ns = now_ns;
}

static inline int dd_direct_wanted(struct dd_direct_choice *c, int64_t now_ns) {
    if (c->frames && now_ns - c->at[(c->frames - 1) % (DD_PACE_SEEN + 1)] > DD_PACE_PAUSE_NS) c->frames = 0;
    c->at[c->frames % (DD_PACE_SEEN + 1)] = now_ns;
    if (++c->frames > 1 << 24) c->frames -= (1 << 23) / (DD_PACE_SEEN + 1) * (DD_PACE_SEEN + 1);
    if (!c->direct) return 0;
    const int64_t pace = dd_direct_pace(c);
    if (pace && !c->compared) {
        c->compared = 1;
        if (dd_direct_slower(pace, c->other_pace_ns)) {
            dd_direct_bar(c, now_ns);
            dd_direct_to_copies(c, now_ns, 0);
            return 0;
        }
    }
    if (now_ns < c->try_ns) return 1;
    dd_direct_to_copies(c, now_ns, 1);
    return 0;
}

/* 1 when this copy turned the choice to direct frames. */
static inline int dd_direct_copied(struct dd_direct_choice *c, int64_t now_ns, int64_t took_ns) {
    if (c->direct) return 0;
    if (!c->copying_since_ns) c->copying_since_ns = now_ns;
    const uint32_t slow = took_ns >= DD_COPY_SLOW_NS;
    c->slow += (int)slow - (int)(c->recent >> (DD_COPY_SEEN - 1) & 1);
    c->recent = (c->recent << 1 | slow) & ((1u << DD_COPY_SEEN) - 1);
    if (now_ns - c->copying_since_ns >= DD_COPY_SETTLED_NS && now_ns >= c->bar_ns) c->gap_ns = 0;
    int limit = DD_COPY_SLOW_MAX;
    if (c->trying) {
        const int64_t pace = dd_direct_pace(c);
        if (!pace) return 0;
        c->trying = 0;
        limit = DD_TRY_SLOW_MAX;
        if (dd_direct_slower(c->other_pace_ns, pace)) dd_direct_bar(c, now_ns);
        else c->bar_gap_ns = 0;
    }
    if (now_ns < c->bar_ns || c->slow < limit) return 0;
    dd_direct_turn(c, 1);
    c->gap_ns = dd_direct_next_gap(c->gap_ns, DD_TRY_FIRST_NS);
    c->try_ns = now_ns + c->gap_ns;
    return 1;
}
#endif
