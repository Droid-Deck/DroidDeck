#ifndef DROIDDECK_FRAMEGEN_HOLD_H
#define DROIDDECK_FRAMEGEN_HOLD_H

#include <stdint.h>

enum fg_hold_event { FG_HOLD_UNCHANGED, FG_HOLD_HELD, FG_HOLD_RESUMED };

struct fg_hold {
    int phase;
    int reported;
    int low_windows;
    uint32_t refresh_mhz;
    uint32_t rate_mhz;
    uint64_t frames, window_frames;
    int64_t frame_ns, window_ns;
};

void fg_hold_reset(struct fg_hold *h);
/* 1 while a fixed multiplier must not generate. The game's rate can only be judged while nothing is generated. */
int fg_hold_update(struct fg_hold *h, int64_t now_ns, uint64_t game_frames, uint32_t refresh_mhz,
                   enum fg_hold_event *event);

#endif
