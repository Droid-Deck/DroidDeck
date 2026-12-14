#define _GNU_SOURCE 1
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

/*
 * GPU memory is not movable, so it comes from the one zone that holds little free memory: on a 12 GB
 * Snapdragon 8 Gen 2 about 60 MB lie between that zone's watermarks while gigabytes are free elsewhere.
 * A game loading takes a gigabyte a second, the kernel reclaims inside the allocations, and Android's
 * low-memory killer reads that as a device out of memory and kills down its list, the session included.
 * Background reclaim keeps up with about 600 MB/s taken in small pieces (measured: no reclaim stalls,
 * against some 200 for 256 MB taken at once). So growth is held to a rate, and before one large object the
 * zone is emptied in paced pieces that are then given back.
 */

struct kgsl_gpumem_alloc_id {
    unsigned int id;
    unsigned int flags;
    size_t size;
    size_t mmapsize;
    unsigned long gpuaddr;
    unsigned long __pad[2];
};

struct kgsl_gpumem_free_id {
    unsigned int id;
    unsigned int __pad;
};

struct kgsl_gpuobj_alloc {
    uint64_t size;
    uint64_t flags;
    uint64_t va_len;
    uint64_t mmapsize;
    unsigned int id;
    unsigned int metadata_len;
    uint64_t metadata;
};

#define KGSL_IOC_TYPE 0x09
#define IOCTL_KGSL_GPUMEM_ALLOC_ID _IOWR(KGSL_IOC_TYPE, 0x34, struct kgsl_gpumem_alloc_id)
#define IOCTL_KGSL_GPUMEM_FREE_ID _IOWR(KGSL_IOC_TYPE, 0x35, struct kgsl_gpumem_free_id)
#define IOCTL_KGSL_GPUOBJ_ALLOC _IOWR(KGSL_IOC_TYPE, 0x45, struct kgsl_gpuobj_alloc)

#define MB (1024ull * 1024ull)
#define RATE (480ull * MB)     /* bytes a second background reclaim keeps up with */
#define BURST (48ull * MB)     /* what the zone's own headroom covers */
#define PIECE (2ull * MB)
#define EMPTY_RATE (320ull * MB)
#define AHEAD (192ull * MB)    /* emptied at once, for the objects that follow the first large one */
#define MAX_PIECES 128
#define SETTLE_US 150000       /* the driver frees on a worker: the pages are back after about this long */
#define TIGHT_KB (1536ull * 1024ull)

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t emptying = PTHREAD_MUTEX_INITIALIZER;
static uint64_t tokens = BURST, refilled_ns, ready;
static int state;

static uint64_t now_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (uint64_t) t.tv_sec * 1000000000ull + (uint64_t) t.tv_nsec;
}

/* to the end even when a signal handler runs meanwhile, as the session's memory monitor's SIGURG does */
static void sleep_until(uint64_t deadline_ns) {
    struct timespec t = {(time_t) (deadline_ns / 1000000000ull), (long) (deadline_ns % 1000000000ull)};
    while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL) == EINTR) {
    }
}

static void sleep_us(uint64_t us) {
    sleep_until(now_ns() + us * 1000ull);
}

/* The client and compositors allocate on the thread that draws: emptying ahead of one hero image held a
 * Big Picture frame for about 850 ms (1-2 presses in 20 at 1080p), and their growth is small and bounded.
 * A thaw still rebuilds their GPU memory on vkshim's control thread, which stays paced. */
static int draws_the_ui(void) {
    static int ui = -1;
    if (ui < 0) {
        static const char *const names[] = {"steamwebhelper", "steam", "gamescope", "Xwayland"};
        int found = 0;
        for (size_t i = 0; i < sizeof(names) / sizeof(names[0]); i++)
            if (strcmp(program_invocation_short_name, names[i]) == 0) found = 1;
        ui = found;
    }
    if (!ui) return 0;
    static __thread int rebuild = -1;
    if (rebuild < 0) {
        char name[16] = "";
        rebuild = pthread_getname_np(pthread_self(), name, sizeof(name)) == 0 && strcmp(name, "vkshim-control") == 0;
    }
    return !rebuild;
}

static int enabled(void) {
    if (state == 0) {
        // only in a session that can be frozen, where a thaw writes its memory back at once; others allocate as before
        const char *on = getenv("DD_SNAPSHOTS"), *v = getenv("DD_KGSL_PACE");
        state = on == NULL || on[0] != '1' || (v != NULL && v[0] == '0') ? -1 : 1;
    }
    return state > 0 && !draws_the_ui();
}

/* With little memory left anywhere, taking more to give it back would be the pressure it is meant to avoid. */
static int memory_tight(void) {
    FILE *f = fopen("/proc/meminfo", "re");
    if (f == NULL) return 1;
    char line[128];
    unsigned long long kb = 0;
    while (fgets(line, sizeof(line), f))
        if (sscanf(line, "MemAvailable: %llu", &kb) == 1) break;
    fclose(f);
    return kb < TIGHT_KB;
}

static void wait_for(uint64_t bytes) {
    for (;;) {
        pthread_mutex_lock(&lock);
        uint64_t now = now_ns();
        if (refilled_ns == 0) refilled_ns = now;
        if (now > refilled_ns) {
            uint64_t elapsed = now - refilled_ns;
            tokens += (elapsed > 1000000000ull ? 1000000000ull : elapsed) * RATE / 1000000000ull;
            refilled_ns = now;
        }
        if (tokens > BURST) tokens = BURST;
        if (tokens >= bytes || bytes > BURST) {
            /* more than a burst is never there to wait for: it is taken as a debt, which moves the refill
             * past the time that pays it, so the next caller waits it out instead of being credited it */
            uint64_t short_by = tokens >= bytes ? 0 : bytes - tokens;
            tokens = tokens >= bytes ? tokens - bytes : 0;
            refilled_ns += short_by * 1000000000ull / RATE;
            uint64_t until = refilled_ns;
            pthread_mutex_unlock(&lock);
            if (short_by && until > now) sleep_until(until);
            return;
        }
        uint64_t missing = bytes - tokens;
        pthread_mutex_unlock(&lock);
        sleep_us(missing * 1000000ull / RATE + 200);
    }
}

/* Returns what was emptied; the share of it beyond size is left ready for the objects that follow. */
static uint64_t empty_ahead(int (*real)(int, unsigned long, void *), int fd, uint64_t size) {
    static unsigned int ids[MAX_PIECES];
    uint64_t want = size > AHEAD ? size : AHEAD;
    if (want > MAX_PIECES * PIECE) want = MAX_PIECES * PIECE;
    int n = 0, saved = errno;
    for (uint64_t taken = 0; taken < want && n < MAX_PIECES; taken += PIECE) {
        /* no burst here: the zone's headroom may already be gone, and reclaim is busy with the game's reads */
        sleep_us(PIECE * 1000000ull / EMPTY_RATE);
        struct kgsl_gpumem_alloc_id piece = {.size = PIECE};
        if (real(fd, IOCTL_KGSL_GPUMEM_ALLOC_ID, &piece) != 0) break;
        ids[n++] = piece.id;
    }
    for (int i = 0; i < n; i++) {
        struct kgsl_gpumem_free_id gone = {.id = ids[i]};
        real(fd, IOCTL_KGSL_GPUMEM_FREE_ID, &gone);
    }
    if (n > 0) sleep_us(SETTLE_US);
    errno = saved;
    uint64_t prepared = (uint64_t) n * PIECE;
    pthread_mutex_lock(&lock);
    ready = prepared > size ? prepared - size : 0;
    pthread_mutex_unlock(&lock);
    return prepared;
}

__attribute__((visibility("hidden")))
void dd_kgsl_pace(int (*real)(int, unsigned long, void *), int fd, unsigned long request, void *arg) {
    uint64_t size;
    if (arg == NULL) return;
    if (request == IOCTL_KGSL_GPUMEM_ALLOC_ID) size = ((struct kgsl_gpumem_alloc_id *) arg)->size;
    else if (request == IOCTL_KGSL_GPUOBJ_ALLOC) size = ((struct kgsl_gpuobj_alloc *) arg)->size;
    else return;
    if (size == 0 || !enabled()) return;

    pthread_mutex_lock(&lock);
    if (ready >= size) {
        ready -= size;
        pthread_mutex_unlock(&lock);
        return;
    }
    pthread_mutex_unlock(&lock);
    if (size <= BURST / 4) {
        wait_for(size);
        return;
    }
    pthread_mutex_lock(&emptying);
    pthread_mutex_lock(&lock);
    int served = ready >= size;
    if (served) ready -= size;
    pthread_mutex_unlock(&lock);
    if (!served) {
        if (memory_tight()) {
            wait_for(size);
        } else {
            uint64_t prepared = empty_ahead(real, fd, size);
            if (prepared < size) wait_for(size - prepared);
        }
    }
    pthread_mutex_unlock(&emptying);
}
