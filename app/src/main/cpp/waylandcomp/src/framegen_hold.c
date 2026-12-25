#include "framegen_hold.h"

#include <string.h>

#define WINDOW_NS 500000000LL
#define STALL_NS 500000000LL
/* With no game frames for this long there is no game to protect, so whatever else draws generates as usual. */
#define IDLE_NS 2000000000LL
#define FULL_PERCENT 90
#define LOW_PERCENT 85
#define LOW_WINDOWS 2
/* Of refresh / multiplier. Below it the game is slow by itself and is left generating. Not higher: the cost of
 * generation alone can keep a full-rate game a little under the paced rate. */
#define PACED_PERCENT 85
#define PROBE_NS 100000000LL
#define FIRST_GAP_NS 3000000000LL
#define MAX_GAP_NS 120000000000LL
/* A game that keeps its pace through a probe is held by its own limit, which seldom changes. */
#define LIMITED_GAP_NS 30000000000LL
#define LIMITED_PERCENT 115

enum { UNSET, MEASURE, FULL, GENERATE, IDLE, PROBE };

void fg_hold_reset(struct fg_hold *h) { memset(h, 0, sizeof(*h)); }

/* At least six refreshes, so that the frames to judge fit on a slow panel too. */
static int64_t probe_limit_ns(const struct fg_hold *h) {
    const int64_t six = (int64_t)(6000000000000ULL / h->refresh_mhz);
    return six > PROBE_NS ? six : PROBE_NS;
}

int fg_hold_probing(const struct fg_hold *h, int64_t now_ns) {
    return h->phase == PROBE && now_ns - h->probe_start_ns < probe_limit_ns(h);
}

static void restart_window(struct fg_hold *h, int64_t now_ns, uint64_t game_frames) {
    h->low_windows = 0;
    h->window_ns = now_ns;
    h->window_frames = game_frames;
}

static void measure(struct fg_hold *h, int64_t now_ns, uint64_t game_frames) {
    h->phase = MEASURE;
    h->gap_ns = FIRST_GAP_NS;
    restart_window(h, now_ns, game_frames);
}

static int held(const struct fg_hold *h) {
    /* A count that never moved means nothing here is a game frame. */
    return h->frames && (h->phase == MEASURE || h->phase == FULL || h->phase == PROBE);
}

static void enter_full(struct fg_hold *h, enum fg_hold_event *event) {
    h->phase = FULL;
    h->low_windows = 0;
    if (h->reported) return;
    h->reported = 1;
    *event = FG_HOLD_HELD;
}

static void enter_generate(struct fg_hold *h, int64_t now_ns, enum fg_hold_event *event) {
    h->phase = GENERATE;
    /* Every return to generating widens the gap, so that a probe passed by a few quick frames of a slower game
     * costs less and less. */
    h->probe_due_ns = now_ns + h->gap_ns;
    h->gap_ns = h->gap_ns * 2 > MAX_GAP_NS ? MAX_GAP_NS : h->gap_ns * 2;
    if (!h->reported) return;
    h->reported = 0;
    *event = FG_HOLD_RESUMED;
}

/* The last few intervals are judged, not the average: the first frames may still arrive at the paced rate. */
static void probe(struct fg_hold *h, int64_t now_ns, uint64_t game_frames, int new_frame, uint32_t multiplier,
                  enum fg_hold_event *event) {
    if (new_frame) {
        int64_t *slot = &h->probe_ns[h->probe_seen % FG_HOLD_PROBE_FRAMES];
        if (h->probe_seen >= FG_HOLD_PROBE_FRAMES) {
            const uint32_t rate =
                (uint32_t)(FG_HOLD_PROBE_FRAMES * 1000000000000ULL / (uint64_t)(now_ns - *slot));
            if (rate > h->rate_mhz) h->rate_mhz = rate;
            if ((uint64_t)rate * 100 >= (uint64_t)h->refresh_mhz * LOW_PERCENT) {
                /* A few quick frames are not the panel rate yet: the next whole window decides. */
                h->phase = MEASURE;
                restart_window(h, now_ns, game_frames);
                return;
            }
        }
        *slot = now_ns;
        h->probe_seen++;
    }
    if (now_ns - h->probe_start_ns < probe_limit_ns(h)) return;
    restart_window(h, now_ns, game_frames);
    if ((uint64_t)h->rate_mhz * multiplier * 100 < (uint64_t)h->refresh_mhz * LIMITED_PERCENT && h->gap_ns < LIMITED_GAP_NS)
        h->gap_ns = LIMITED_GAP_NS;
    enter_generate(h, now_ns, event);
    *event = FG_HOLD_PROBE_FAILED;
}

int fg_hold_update(struct fg_hold *h, int64_t now_ns, uint64_t game_frames, uint32_t refresh_mhz,
                   uint32_t multiplier, enum fg_hold_event *event) {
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
        else if (h->phase == PROBE) probe(h, now_ns, game_frames, 0, multiplier, event);
        return held(h);
    }
    const int stalled = h->phase == IDLE || now_ns - h->frame_ns >= STALL_NS;
    h->frames = game_frames;
    h->frame_ns = now_ns;
    if (stalled) {
        measure(h, now_ns, game_frames);
        return held(h);
    }
    if (h->phase == PROBE) {
        probe(h, now_ns, game_frames, 1, multiplier, event);
        return held(h);
    }
    const int64_t elapsed = now_ns - h->window_ns;
    if (elapsed < WINDOW_NS) return held(h);
    h->rate_mhz = (uint32_t)((game_frames - h->window_frames) * 1000000000000ULL / (uint64_t)elapsed);
    h->window_ns = now_ns;
    h->window_frames = game_frames;

    if ((uint64_t)h->rate_mhz * 100 >= (uint64_t)h->refresh_mhz * FULL_PERCENT) {
        /* Only a whole window at the panel rate shortens the gap again, not a probe alone. */
        h->gap_ns = FIRST_GAP_NS;
        enter_full(h, event);
    } else if (h->phase == MEASURE) {
        enter_generate(h, now_ns, event);
    } else if (h->phase == FULL) {
        const int low = (uint64_t)h->rate_mhz * 100 < (uint64_t)h->refresh_mhz * LOW_PERCENT;
        h->low_windows = low ? h->low_windows + 1 : 0;
        if (h->low_windows >= LOW_WINDOWS) enter_generate(h, now_ns, event);
    } else if (h->phase == GENERATE && now_ns >= h->probe_due_ns &&
               (uint64_t)h->rate_mhz * multiplier * 100 >= (uint64_t)h->refresh_mhz * PACED_PERCENT) {
        h->phase = PROBE;
        h->probe_start_ns = now_ns;
        h->probe_seen = 0;
        h->rate_mhz = 0;
    }
    return held(h);
}
