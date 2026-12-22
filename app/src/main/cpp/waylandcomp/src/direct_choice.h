#ifndef DD_DIRECT_CHOICE_H
#define DD_DIRECT_CHOICE_H
#include <stdint.h>

/* Whether a game's frame, whose fence came with it, goes to the display itself or as a copy. A copy gives the buffer
 * back to the game at once, which keeps a light game steadier. In a heavy one it waits behind the game's next frame on
 * the GPU, and the buffer itself is faster by far. The time the copies take tells the two apart. */
/* A copy takes 4 to 6 ms on an Adreno 740 that a light game leaves at a low clock, and 14 ms or more behind a busy one. */
#define DD_COPY_SLOW_NS 8000000LL
#define DD_COPY_SEEN 16
#define DD_COPY_SLOW_MAX 6
#define DD_TRY_SLOW_MAX 3
#define DD_TRY_FIRST_NS 3000000000LL
#define DD_TRY_GAP_MAX_NS 120000000000LL
#define DD_COPY_SETTLED_NS 30000000000LL

struct dd_direct_choice {
    int direct;
    int trying;          /* copies since direct frames were left, until DD_COPY_SEEN */
    int slow;
    uint32_t recent;     /* one bit for each of the last DD_COPY_SEEN copies, set when it was slow */
    int64_t gap_ns, try_ns, copying_since_ns;
};

static inline int dd_direct_wanted(struct dd_direct_choice *c, int64_t now_ns) {
    if (!c->direct) return 0;
    if (now_ns < c->try_ns) return 1;
    c->direct = 0;
    c->trying = DD_COPY_SEEN;
    c->recent = 0;
    c->slow = 0;
    c->copying_since_ns = now_ns;
    return 0;
}

/* 1 when this copy turned the choice to direct frames. */
static inline int dd_direct_copied(struct dd_direct_choice *c, int64_t now_ns, int64_t took_ns) {
    if (c->direct) return 0;
    if (!c->copying_since_ns) c->copying_since_ns = now_ns;
    const uint32_t slow = took_ns >= DD_COPY_SLOW_NS;
    c->slow += (int)slow - (int)(c->recent >> (DD_COPY_SEEN - 1) & 1);
    c->recent = (c->recent << 1 | slow) & ((1u << DD_COPY_SEEN) - 1);
    if (now_ns - c->copying_since_ns >= DD_COPY_SETTLED_NS) c->gap_ns = 0;
    const int limit = c->trying ? DD_TRY_SLOW_MAX : DD_COPY_SLOW_MAX;
    if (c->trying) c->trying--;
    if (c->slow < limit) return 0;
    c->direct = 1;
    c->gap_ns = !c->gap_ns ? DD_TRY_FIRST_NS : c->gap_ns >= DD_TRY_GAP_MAX_NS / 2 ? DD_TRY_GAP_MAX_NS : c->gap_ns * 2;
    c->try_ns = now_ns + c->gap_ns;
    return 1;
}
#endif
