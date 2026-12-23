#ifndef DROIDDECK_FRAMEGEN_HOLD_H
#define DROIDDECK_FRAMEGEN_HOLD_H

#include <stdint.h>

#define FG_HOLD_PROBE_FRAMES 3

enum fg_hold_event { FG_HOLD_UNCHANGED, FG_HOLD_HELD, FG_HOLD_RESUMED, FG_HOLD_PROBE_FAILED };

struct fg_hold {
    int phase;
    int reported;
    int low_windows;
    uint32_t refresh_mhz;
    uint32_t rate_mhz;
    uint64_t frames, window_frames;
    int64_t frame_ns, window_ns;
    int64_t gap_ns, probe_due_ns, probe_start_ns;
    int64_t probe_ns[FG_HOLD_PROBE_FRAMES];
    int probe_seen;
};

void fg_hold_reset(struct fg_hold *h);
/* 1 while a fixed multiplier must not generate. Generation paces the game to refresh / multiplier, so a game
 * sitting there is held for a few frames now and then to see what it delivers on its own. */
int fg_hold_update(struct fg_hold *h, int64_t now_ns, uint64_t game_frames, uint32_t refresh_mhz,
                   uint32_t multiplier, enum fg_hold_event *event);
/* 0 once a probe is overdue, so that a game that stopped drawing in one does not count. */
int fg_hold_probing(const struct fg_hold *h, int64_t now_ns);

#endif
