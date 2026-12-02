#ifndef DISPLAY_PROBE_H
#define DISPLAY_PROBE_H
#include <stdint.h>

/* What the panel showed of the game layer: each frame carries its kind, when its real frame reached the
 * compositor, the game moment it shows and the refresh it was timed for; the transaction's present fence
 * gives the moment it was shown. Times are CLOCK_MONOTONIC ns. */

enum { DPROBE_REAL = 1, DPROBE_GENERATED = 2, DPROBE_FALLBACK = 3 };

struct dprobe_meta {
    uint64_t seq;
    int kind;
    int64_t issue_ns, content_ns, planned_ns;
};

/* Compositor thread: what the next game-layer transaction carries. */
void dprobe_set_next(int kind, int64_t issue_ns, int64_t content_ns);
/* Compositor thread: the refresh the next game-layer transaction was timed for (0: none). */
void dprobe_set_planned(int64_t planned_ns);
/* Compositor thread: hands the pending description to a transaction; 1 when there was one. */
int dprobe_take_next(struct dprobe_meta *out);
/* Any thread: the transaction completed; takes ownership of present_fd (-1: none). */
void dprobe_complete(const struct dprobe_meta *meta, int present_fd);
/* Compositor thread: collects the present fences that signalled. */
void dprobe_poll(void);
/* Compositor thread: logs the last window and starts a new one ([paced]: frames the pacer timed). */
void dprobe_summary(unsigned paced);

#endif
