#ifndef DA_OUTPUT_PATH_H
#define DA_OUTPUT_PATH_H

#include <aaudio/AAudio.h>
#include <dlfcn.h>
#include <stdint.h>

#define DA_MMAP_POLICY_NEVER 1
#define DA_PACE_WINDOW_NS    1000000000ull
#define DA_PACE_SLOW_WINDOWS 2

struct da_pace {
    uint64_t since_ns;
    uint32_t from_frames;
    unsigned int slow;
};

static inline void da_pace_restart(struct da_pace *p, uint32_t frames, uint64_t now) {
    p->since_ns = now;
    p->from_frames = frames;
    p->slow = 0;
}

static inline int da_pace_too_slow(struct da_pace *p, uint32_t frames, uint32_t rate, uint64_t now) {
    uint64_t span = now - p->since_ns;
    uint32_t played = frames - p->from_frames;

    if (span < DA_PACE_WINDOW_NS) return 0;
    p->slow = played < span * rate / 1000000000ull / 2 ? p->slow + 1 : 0;
    p->since_ns = now;
    p->from_frames = frames;
    return p->slow >= DA_PACE_SLOW_WINDOWS;
}

static inline int da_leave_mmap(AAudioStream *aq) {
    void *lib = dlopen("libaaudio.so", RTLD_NOW);
    int (*used)(AAudioStream *);
    int (*set_policy)(int);

    if (!aq || !lib) return 0;
    used = (int (*)(AAudioStream *)) dlsym(lib, "AAudioStream_isMMapUsed");
    set_policy = (int (*)(int)) dlsym(lib, "AAudio_setMMapPolicy");
    return used && set_policy && used(aq) && set_policy(DA_MMAP_POLICY_NEVER) == AAUDIO_OK;
}

#endif
