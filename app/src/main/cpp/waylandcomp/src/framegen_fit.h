#ifndef FRAMEGEN_FIT_H
#define FRAMEGEN_FIT_H
#include <stdint.h>

/* How many of the planned generated frames get a refresh of their own, spread evenly over the game's frames. refreshes is how
 * many the panel has for one game frame (0: not known). left carries the rest over; it starts at 0 and never goes below. */
static inline uint32_t framegen_fit(uint32_t planned, float refreshes, float *left) {
    const uint32_t most = planned + 1;
    /* A little more than fits: the display layer keeps a short reserve and leaves out what is over it. */
    const float room = refreshes * 1.03f;
    if (!planned || room <= 0.0f || room >= (float)most) {
        *left = 0.0f;
        return planned;
    }
    *left += room;
    if (*left > (float)(most + 1)) *left = (float)(most + 1);
    uint32_t images = (uint32_t)*left;
    if (images < 1) images = 1;
    if (images > most) images = most;
    *left = *left > (float)images ? *left - (float)images : 0.0f;
    return images - 1;
}

#endif
