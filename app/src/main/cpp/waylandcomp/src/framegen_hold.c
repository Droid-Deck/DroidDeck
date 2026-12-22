#include "framegen_hold.h"

#include <string.h>

#define WINDOW_NS 500000000LL
#define STALL_NS 500000000LL
/* With no game frames for this long there is no game to protect, so whatever else draws generates as usual. */
#define IDLE_NS 2000000000LL
#define FULL_PERCENT 90
#define LOW_PERCENT 85
#define LOW_WINDOWS 2

enum { UNSET, MEASURE, FULL, GENERATE, IDLE };

void fg_hold_reset(struct fg_hold *h) { memset(h, 0, sizeof(*h)); }

static void measure(struct fg_hold *h, int64_t now_ns, uint64_t game_frames) {
    h->phase = MEASURE;
    h->low_windows = 0;
    h->window_ns = now_ns;
    h->window_frames = game_frames;
}

static int held(const struct fg_hold *h) {
    /* A count that never moved means nothing here is a game frame. */
    return h->frames && (h->phase == MEASURE || h->phase == FULL);
}

int fg_hold_update(struct fg_hold *h, int64_t now_ns, uint64_t game_frames, uint32_t refresh_mhz,
                   enum fg_hold_event *event) {
    *event = FG_HOLD_UNCHANGED;
    if (!refresh_mhz) {
        fg_hold_reset(h);
        return 0;
    }
    const uint32_t change = refresh_mhz > h->refresh_mhz ? refresh_mhz - h->refresh_mhz : h->refresh_mhz - refresh_mhz;
    if (h->phase == UNSET || change > h->refresh_mhz / 100) {
        h->refresh_mhz = refresh_mhz;
        h->frames = game_frames;
        h->frame_ns = now_ns;
        measure(h, now_ns, game_frames);
        return held(h);
    }
    if (game_frames == h->frames) {
        if (now_ns - h->frame_ns >= IDLE_NS) h->phase = IDLE;
        return held(h);
    }
    const int stalled = h->phase == IDLE || now_ns - h->frame_ns >= STALL_NS;
    h->frames = game_frames;
    h->frame_ns = now_ns;
    if (stalled) {
        measure(h, now_ns, game_frames);
        return held(h);
    }
    const int64_t elapsed = now_ns - h->window_ns;
    if (elapsed < WINDOW_NS) return held(h);
    h->rate_mhz = (uint32_t)((game_frames - h->window_frames) * 1000000000000ULL / (uint64_t)elapsed);
    h->window_ns = now_ns;
    h->window_frames = game_frames;

    int next = h->phase;
    if ((uint64_t)h->rate_mhz * 100 >= (uint64_t)refresh_mhz * FULL_PERCENT) {
        next = FULL;
        h->low_windows = 0;
    } else if (h->phase == MEASURE) {
        next = GENERATE;
    } else if (h->phase == FULL) {
        const int low = (uint64_t)h->rate_mhz * 100 < (uint64_t)refresh_mhz * LOW_PERCENT;
        h->low_windows = low ? h->low_windows + 1 : 0;
        if (h->low_windows >= LOW_WINDOWS) next = GENERATE;
    }
    h->phase = next;
    if (next == FULL && !h->reported) {
        h->reported = 1;
        *event = FG_HOLD_HELD;
    } else if (next == GENERATE && h->reported) {
        h->reported = 0;
        *event = FG_HOLD_RESUMED;
    }
    return held(h);
}
