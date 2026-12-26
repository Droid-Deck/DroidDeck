import pathlib
import subprocess
import tempfile
import unittest


class DirectAudioWatchdogTest(unittest.TestCase):
    def test_recovery_threshold_callback_race_and_forced_exit(self):
        source = pathlib.Path('tools/directaudio/sink/module-directaudio-native-sink.c').read_text()
        watchdog = source[source.index('static void watchdog(struct userdata'):source.index('static void close_output(')]
        callback = source[source.index('static void record_callback('):
                          source.index('static aaudio_data_callback_result_t out_cb(')]
        constants = '\n'.join(line for line in source.splitlines()
                              if line.startswith(('#define DA_FREEZE_GAP_NS ', '#define DA_CB_STALL_NS ',
                                                  '#define DA_HOST_RESTART_STALLS ')))
        harness = r'''
#include <assert.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <unistd.h>
#include <string.h>
typedef void AAudioStream;
struct da_pace { int unused; };
#define DA_RING_RATE 48000
static bool too_slow, mmap_used;
static unsigned int left_mmap;
static void da_pace_restart(struct da_pace *p, uint32_t frames, uint64_t now) {}
static int da_pace_too_slow(struct da_pace *p, uint32_t frames, uint32_t rate, uint64_t now) { return too_slow; }
struct userdata {
    bool watchdog_on;
    AAudioStream *aq;
    uint64_t wd_last_tick_ns, last_cb_ns;
    unsigned int cb_count, wd_last_cb;
    uint64_t stall_state, cb_seen_ns, cb_streak_ns;
    uint32_t cb_frames;
    struct da_pace pace;
};
static uint64_t clock_ns = 10000000000ull;
static unsigned int reopens;
static bool callback_race, burst_race, burst_after_reopen;
static struct userdata *current;
static uint64_t now_ns(void) { return clock_ns; }
#define pa_log(...) ((void)0)
CALLBACK
static void callback(struct userdata *u) {
    record_callback(u);
    __atomic_add_fetch(&u->cb_count, 1, __ATOMIC_SEQ_CST);
}
static void request_reopen(struct userdata *u, const char *why) {
    reopens++;
    if (burst_after_reopen)
        for (int i = 0; i < 6; i++) callback(u);
}
static bool exchange(uint64_t *value, uint64_t *expected, uint64_t next,
                     int weak, int success, int failure) {
    if (callback_race) {
        struct userdata *u = current;
        u->cb_streak_ns = clock_ns - DA_CB_STALL_NS;
        u->cb_seen_ns = clock_ns;
        callback(u);
    } else if (burst_race) {
        callback(current);
    }
    return __atomic_compare_exchange_n(value, expected, next, weak, success, failure);
}
#define __atomic_compare_exchange_n exchange
static int leave_mmap(struct userdata *u) {
    int left = mmap_used;
    mmap_used = false;
    left_mmap += left;
    return left;
}
WATCHDOG
static void cleanup(void) { _exit(99); }
static void tick(struct userdata *u) {
    clock_ns += 1000000000ull;
    watchdog(u);
}
int main(int argc, char **argv) {
    struct userdata state = {.watchdog_on = true, .aq = (void *)1};
    struct userdata *u = &state;
    current = u;
    watchdog(u);
    if (argc > 1 && strcmp(argv[1], "burst") == 0) {
        atexit(cleanup);
        burst_after_reopen = true;
        for (int i = 0; i < 20; i++) tick(u);
        return 42;
    }
    if (argc > 1 && strcmp(argv[1], "zero") == 0) {
        callback_race = true;
        tick(u);
        assert(reopens == 0 && (uint32_t) u->stall_state == 0);
        return 0;
    }
    if (argc > 1 && strcmp(argv[1], "slow") == 0) {
        too_slow = true;
        callback(u);
        tick(u);
        assert(reopens == 0 && left_mmap == 0);
        mmap_used = true;
        callback(u);
        tick(u);
        assert(reopens == 1 && left_mmap == 1 && (uint32_t) u->stall_state == 0);
        callback(u);
        tick(u);
        assert(reopens == 1 && left_mmap == 1);
        return 0;
    }
    mmap_used = true;
    tick(u);
    assert(reopens == 1 && left_mmap == 1 && (uint32_t) u->stall_state == 1);
    tick(u);
    assert(reopens == 2 && (uint32_t) u->stall_state == 2);
    if (argc > 1 && strcmp(argv[1], "sustained") == 0) {
        burst_race = true;
        tick(u);
        burst_race = false;
        assert(reopens == 2 && (uint32_t) u->stall_state == 2);
        for (int i = 0; i < 6; i++) callback(u);
        assert((uint32_t) u->stall_state == 2);
        for (int i = 0; i < 12; i++) {
            clock_ns += 100000000ull;
            callback(u);
        }
        assert((uint32_t) u->stall_state == 0);
        return 0;
    }
    if (argc > 1 && strcmp(argv[1], "exit") == 0) {
        atexit(cleanup);
        tick(u);
        return 42;
    }
    callback_race = true;
    tick(u);
    assert(reopens == 2 && (uint32_t) u->stall_state == 0);
    callback_race = false;
    tick(u);
    assert(reopens == 2 && (uint32_t) u->stall_state == 0);
    tick(u);
    assert(reopens == 3 && (uint32_t) u->stall_state == 1);
    u->watchdog_on = false;
    tick(u);
    assert(reopens == 3 && (uint32_t) u->stall_state == 1);
    return 0;
}
'''.replace('CALLBACK', callback).replace('WATCHDOG', watchdog)
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder)
            (path / 'watchdog.c').write_text(constants + '\n' + harness)
            subprocess.run(['cc', '-std=c11', '-Werror', str(path / 'watchdog.c'),
                            '-o', str(path / 'watchdog')], check=True, capture_output=True)
            subprocess.run([str(path / 'watchdog')], check=True, timeout=5)
            subprocess.run([str(path / 'watchdog'), 'zero'], check=True, timeout=5)
            subprocess.run([str(path / 'watchdog'), 'slow'], check=True, timeout=5)
            result = subprocess.run([str(path / 'watchdog'), 'exit'], timeout=5)
            self.assertEqual(1, result.returncode)
            subprocess.run([str(path / 'watchdog'), 'sustained'], check=True, timeout=5)
            result = subprocess.run([str(path / 'watchdog'), 'burst'], timeout=5)
            self.assertEqual(1, result.returncode)

    def test_pace_and_leaving_shared_memory_output(self):
        harness = r'''
#include <assert.h>
#include <string.h>
#include "da_output_path.h"
static int known = 1, used = 1, policy = 0;
static int is_used(AAudioStream *aq) { return used; }
static int set_policy(int value) { policy = value; return AAUDIO_OK; }
void *dlopen(const char *name, int flags) { return (void *) 1; }
void *dlsym(void *lib, const char *name) {
    if (!known) return 0;
    return strcmp(name, "AAudioStream_isMMapUsed") ? (void *) set_policy : (void *) is_used;
}
int main(void) {
    struct da_pace pace;
    uint64_t second = 1000000000ull;
    uint32_t frames = 4294960000u;
    da_pace_restart(&pace, frames, second);
    for (int i = 2; i < 12; i++) {
        frames += 48000;
        assert(!da_pace_too_slow(&pace, frames, 48000, i * second));
    }
    frames += 9000;
    assert(!da_pace_too_slow(&pace, frames, 48000, 12 * second));
    frames += 48000;
    assert(!da_pace_too_slow(&pace, frames, 48000, 13 * second));
    frames += 9000;
    assert(!da_pace_too_slow(&pace, frames, 48000, 14 * second));
    frames += 9000;
    assert(da_pace_too_slow(&pace, frames, 48000, 15 * second));
    assert(!da_leave_mmap(0) && policy == 0);
    known = 0;
    assert(!da_leave_mmap((AAudioStream *) 1) && policy == 0);
    known = 1;
    used = 0;
    assert(!da_leave_mmap((AAudioStream *) 1) && policy == 0);
    used = 1;
    assert(da_leave_mmap((AAudioStream *) 1) && policy == DA_MMAP_POLICY_NEVER);
    return 0;
}
'''
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder)
            (path / 'aaudio').mkdir()
            (path / 'aaudio' / 'AAudio.h').write_text('typedef struct AAudioStream AAudioStream;\n#define AAUDIO_OK 0\n')
            (path / 'pace.c').write_text(harness)
            subprocess.run(['cc', '-std=gnu11', '-Werror', '-fno-builtin', '-I' + str(path), '-Itools/directaudio',
                            str(path / 'pace.c'), '-o', str(path / 'pace')], check=True, capture_output=True)
            subprocess.run([str(path / 'pace')], check=True, timeout=5)

    def test_the_sink_and_the_relay_share_the_recovery(self):
        sink = pathlib.Path('tools/directaudio/sink/module-directaudio-native-sink.c').read_text()
        relay = pathlib.Path('tools/directaudio/output-path.patch').read_text()
        for text in (sink, relay):
            self.assertIn('da_leave_mmap(', text)
            self.assertIn('da_pace_too_slow(', text)
        self.assertIn('output-path.patch', pathlib.Path('tools/directaudio/build-relay.sh').read_text())
