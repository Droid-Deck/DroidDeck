#ifndef FRAMEGEN_FIT_H
#define FRAMEGEN_FIT_H
#include <stdint.h>

struct framegen_cadence {
    int64_t samples[8], last;
    uint64_t scene, content;
    unsigned count, next;
};

#define FRAMEGEN_REDRAW (-1.0f)

/* A different surface can trigger a redraw. Only a new attachment on the selected surface counts as a frame. */
static inline float framegen_room(struct framegen_cadence *c, uint64_t scene, uint64_t content,
                                  int64_t now, int refresh_mhz) {
    if (c->scene + 1 != scene) c->count = c->next = 0;
    c->scene = scene;
    if (c->count && c->content == content) return FRAMEGEN_REDRAW;
    if (now <= c->last || now - c->last > 500000000LL) c->count = c->next = 0;
    c->content = content;
    c->last = now;
    const unsigned oldest = c->count < 8 ? 0 : c->next;
    const float room = c->count && refresh_mhz > 0
        ? (float)((double)(now - c->samples[oldest]) * refresh_mhz / (1e12 * c->count)) : 0.0f;
    c->samples[c->next] = now;
    c->next = (c->next + 1) % 8;
    if (c->count < 8) c->count++;
    return room;
}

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
