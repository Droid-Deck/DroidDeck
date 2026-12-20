"""Compile production window teardown and pool drain.

SurfaceControl, Vulkan and AHardwareBuffer endpoints are fake. No device is used.
"""
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile
import unittest

from test_vk_pending_completion import function

SRC = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src'

HARNESS = r'''
#define _DEFAULT_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
typedef struct { int refs; } AHardwareBuffer;
typedef struct ASurfaceControl { unsigned hides; } ASurfaceControl;
typedef struct ASurfaceTransaction { unsigned hides; } ASurfaceTransaction;
#define ASC_VISIBILITY_HIDE 0
typedef struct ANativeWindow { int refs; } ANativeWindow;
typedef struct { int32_t left, top, right, bottom; } ARect;
#define POOL_MAX 5
#define SC_LAYER_COUNT 2
#define SC_LAYER_GAME 0
#define SC_LAYER_OVERLAY 1
struct vkp_image { int unused; };
/* PRODUCTION_STRUCTS */
static struct layer g_layers[SC_LAYER_COUNT];
static ASurfaceControl *g_base_sc;
static ASurfaceTransaction tx;
static unsigned visibility_applies, visibility_deletes;
static int visibility_tx_unavailable;
static ASurfaceTransaction *create_tx(void) {
    if (visibility_tx_unavailable) return NULL;
    tx.hides = 0;
    return &tx;
}
static void set_visibility(ASurfaceTransaction *t, ASurfaceControl *sc, int action) {
    assert(t == &tx && action == ASC_VISIBILITY_HIDE);
    ++t->hides;
    ++sc->hides;
}
static void apply_tx(ASurfaceTransaction *t) { assert(t == &tx); ++visibility_applies; }
static void delete_tx(ASurfaceTransaction *t) { assert(t == &tx); ++visibility_deletes; }
static struct {
    int state;
    ASurfaceTransaction *(*txCreate)(void);
    void (*setVisibility)(ASurfaceTransaction *, ASurfaceControl *, int);
    void (*txApply)(ASurfaceTransaction *);
    void (*txDelete)(ASurfaceTransaction *);
} api = {
    .txCreate = create_tx, .setVisibility = set_visibility,
    .txApply = apply_tx, .txDelete = delete_tx,
};
static int g_dev_state, g_pending_cb;
static pthread_mutex_t g_req_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_req_condition = PTHREAD_COND_INITIALIZER;
static ANativeWindow *g_req_window, *g_window;
static int g_req_pending, g_req_detached;
static uint64_t g_req_generation, g_req_processed;
static int g_req_handoff_ok = 1;
static int g_swap_hdr_unavailable, g_swap_fail_logged, g_fifo_backdrop;
static int droiddeck_vsync_wake(void) { return 0; }
static int64_t g_swap_retry_at_ns;
static int quarantine_on_idle;
static void destroy_swapchain(void) {
    if (quarantine_on_idle) g_dev_state = -3;
}
static void ANativeWindow_release(ANativeWindow *window) {
    assert(window->refs > 0);
    --window->refs;
}
static unsigned base_hides, initializations, retirements, ahb_releases;
static unsigned destroyed, queue_drops, callback_resets;
static unsigned t2_releases, t2_flushes, forgotten_views;
static int g_t2_callbacks_set;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static int64_t now_ns(void) { return 0; }
static void droiddeck_log(const char *tag, const char *format, ...) {
    (void)tag; (void)format;
}
static void base_hide(int gone) { assert(gone == 1); ++base_hides; }
static void layers_init(void) { ++initializations; }
static void free_idle_pools(void) { abort(); }
static int hide_layer(struct layer *l) { (void)l; abort(); }
static void retire_sc(struct layer *l) { (void)l; ++retirements; }
static void queue_drop(struct layer *l) {
    assert(l == &g_layers[SC_LAYER_GAME]);
    ++queue_drops;
}
static void vkp_framegen_set_t2_callbacks(const void *callbacks) {
    assert(!callbacks);
    ++callback_resets;
}
static void vkp_framegen_t2_forget_fd(int fd) { (void)fd; }
static void vkp_image_forget_storage_view(struct vkp_image *img) {
    assert(img);
    ++forgotten_views;
}
static void t2_in_release(struct layer *l, int force_all) {
    assert(l == &g_layers[SC_LAYER_GAME] && force_all);
    ++t2_releases;
}
static void t2_flush_retired(void) { ++t2_flushes; }
static void AHardwareBuffer_release(AHardwareBuffer *ahb) {
    assert(ahb->refs == 1); --ahb->refs; ++ahb_releases;
}
static void vkp_image_destroy(struct vkp_image *img) {
    ++destroyed;
    free(img);
}
static struct { int fd; } g_queued[1];
static int g_queued_n;
static unsigned queue_pumps;
static void pump_queued_frames(int make_room) {
    assert(make_room == 0);
    ++queue_pumps;
}
/* PRODUCTION_FUNCTIONS */
static int test_late_picture(void) {
    int picture[2];
    assert(pipe(picture) == 0);
    g_queued[0].fd = picture[0];
    g_queued_n = 1;
    g_dev_state = 1;
    assert(sc_layer_queue_fd() == picture[0]);
    sc_layer_queue_pump(0);
    assert(queue_pumps == 1);
    g_dev_state = -3;
    sc_layer_window_gone();
    sc_layer_hide_overlay();
    sc_layer_hide();
    assert(!queue_drops && !retirements && !initializations);
    assert(write(picture[1], "x", 1) == 1);
    sc_layer_queue_pump(0);
    assert(sc_layer_queue_fd() == -1);
    assert(queue_pumps == 1 && g_queued_n == 1);
    assert(g_queued[0].fd == picture[0] && fcntl(picture[0], F_GETFD) >= 0);
    close(picture[0]);
    close(picture[1]);
    return 0;
}
static int test_handoff(const char *test) {
    ANativeWindow window = {.refs = 2};
    g_window = &window;
    g_dev_state = strcmp(test, "quarantined") == 0 ? -3 : 1;
    quarantine_on_idle = strcmp(test, "idle-failure") == 0;
    vk_present_set_window(NULL);
    if (strcmp(test, "rebound") == 0) vk_present_set_window(&window);
    assert(vkp_apply_window_request());
    assert(vkp_wait_window_request(100) == (g_dev_state != -3));
    assert(!g_req_pending && g_req_processed == g_req_generation);
    if (strcmp(test, "quarantined") == 0) {
        assert(!base_hides && !retirements && !queue_drops);
        vk_present_set_window(NULL);
        assert(!vkp_apply_window_request());
        assert(!vkp_wait_window_request(100));
    }
    return 0;
}
int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "late-picture") == 0) return test_late_picture();
    if (argc == 2) return test_handoff(argv[1]);
    assert(argc == 4 || argc == 5);
    visibility_tx_unavailable = argc == 5;
    g_dev_state = atoi(argv[1]); api.state = atoi(argv[2]);
    const int repeats = atoi(argv[3]);
    g_t2_callbacks_set = 1;
    for (int i=0; i<SC_LAYER_COUNT; ++i)
        for (int j=0; j<POOL_MAX; ++j) g_layers[i].slots[j].release_fd = -1;
    struct vkp_image *img = calloc(1, sizeof(*img)); assert(img);
    AHardwareBuffer ahb = {.refs=1};
    int pipefd[2]; assert(pipe(pipefd) == 0);
    assert(write(pipefd[1], "x", 1) == 1);
    struct slot *slot = &g_layers[0].slots[0];
    slot->ahb=&ahb; slot->img=img; slot->busy=1; slot->release_fd=pipefd[0];
    g_layers[0].first_logged=1;
    ASurfaceControl layers[SC_LAYER_COUNT] = {{0}};
    ASurfaceControl base = {0};
    g_base_sc = &base;
    if (g_dev_state == -3) {
        for (int i = 0; i < SC_LAYER_COUNT; ++i) g_layers[i].sc = &layers[i];
    }
    struct layer before[SC_LAYER_COUNT]; memcpy(before,g_layers,sizeof(before));
    for (int i=0; i<repeats; ++i) sc_layer_window_gone();
    if (g_dev_state == -3) {
        const unsigned hides = api.state == 1 && !visibility_tx_unavailable ? repeats : 0;
        assert(visibility_applies == hides && visibility_deletes == hides);
        assert(base.hides == hides && g_base_sc == &base);
        for (int i = 0; i < SC_LAYER_COUNT; ++i) assert(layers[i].hides == hides);
        assert(!ahb_releases && ahb.refs == 1);
        assert(!base_hides && !initializations && !retirements);
        assert(!destroyed && !forgotten_views);
        assert(!queue_drops && !callback_resets && g_t2_callbacks_set);
        assert(!t2_releases && !t2_flushes);
        assert(memcmp(before,g_layers,sizeof(before)) == 0);
        assert(fcntl(pipefd[0],F_GETFD) >= 0);
        free(img); close(pipefd[0]);
    } else if (api.state == 1) {
        assert(base_hides == (unsigned)repeats);
        assert(initializations == (unsigned)(2 * repeats));
        assert(queue_drops == (unsigned)repeats);
        assert(callback_resets == (unsigned)repeats && !g_t2_callbacks_set);
        assert(t2_releases == (unsigned)repeats);
        assert(t2_flushes == (unsigned)repeats);
        assert(retirements == (unsigned)(SC_LAYER_COUNT*repeats));
        assert(ahb_releases == 1 && ahb.refs == 0);
        assert(destroyed == 1 && forgotten_views == 1);
        assert(!slot->img && !slot->ahb && !slot->busy && slot->release_fd == -1);
        assert(!g_layers[0].first_logged);
        errno=0; assert(fcntl(pipefd[0],F_GETFD) == -1 && errno == EBADF);
    } else {
        assert(base_hides == (unsigned)repeats);
        assert(initializations == (unsigned)repeats);
        assert(queue_drops == (unsigned)repeats);
        assert(callback_resets == (unsigned)repeats && !g_t2_callbacks_set);
        assert(!retirements && !ahb_releases && !t2_releases && !t2_flushes);
        assert(memcmp(before,g_layers,sizeof(before)) == 0);
        free(img); close(pipefd[0]);
    }
    close(pipefd[1]);
    return 0;
}
'''


class ScLayerQuarantineTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        source_dir = Path(os.environ.get('DROIDDECK_WINDOW_TEST_SOURCE', SRC))
        sc = (source_dir / 'sc_layer.c').read_text()
        vk = (source_dir / 'vk_present.c').read_text()
        structs = '\n'.join(re.search(r'struct ' + name + r' \{.*?\n\};', sc, re.S).group()
                            for name in ('slot', 'layer'))
        production = '\n'.join([function(vk, 'vkp_completion_unknown'),
                                function(sc, 'layer_of'),
                                function(sc, 'drain_and_free_pools'),
                                function(sc, 'hide_quarantined_layers'),
                                function(sc, 'sc_layer_hide_overlay'),
                                function(sc, 'sc_layer_hide'),
                                function(sc, 'sc_layer_window_gone'),
                                function(sc, 'sc_layer_queue_fd'),
                                function(sc, 'sc_layer_queue_pump'),
                                function(vk, 'vk_present_set_window'),
                                function(vk, 'finish_window_request'),
                                function(vk, 'vkp_wait_window_request'),
                                function(vk, 'vkp_apply_window_request')])
        probe = HARNESS.replace('/* PRODUCTION_STRUCTS */', structs)
        probe = probe.replace('/* PRODUCTION_FUNCTIONS */', production)
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-window-quarantine-')
        cls.addClassCleanup(cls.tmp.cleanup)
        src = Path(cls.tmp.name) / 'probe.c'
        cls.binary = src.with_suffix('')
        src.write_text(probe)
        cc = shutil.which(os.environ.get('CC', 'cc'))
        if not cc:
            raise AssertionError('C compiler required')
        result = subprocess.run([cc, '-std=c11', '-Wall', '-Wextra', '-Werror',
                                 '-UNDEBUG', '-pthread',
                                 *shlex.split(os.environ.get('DROIDDECK_TEST_CFLAGS', '')),
                                 str(src), '-o', str(cls.binary)], capture_output=True, text=True)
        if result.returncode:
            raise AssertionError(result.stdout + result.stderr)

    def run_scenario(self, state, api=1, repeats=1, tx_unavailable=False):
        args = [str(self.binary), str(state), str(api), str(repeats)]
        if tx_unavailable:
            args.append('no-transaction')
        result = subprocess.run(args,
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_surface_handoff_reports_the_outcome(self):
        for case in ('healthy', 'quarantined', 'idle-failure', 'rebound'):
            with self.subTest(case=case):
                result = subprocess.run([str(self.binary), case],
                                        capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_late_picture_cannot_be_pumped_or_rearmed_in_quarantine(self):
        result = subprocess.run([str(self.binary), 'late-picture'],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_unknown_completion_hides_layers_and_retains_ahb_image_and_fd(self):
        self.run_scenario(-3)

    def test_unknown_completion_repeated_requests_do_not_retire(self):
        self.run_scenario(-3, repeats=100)

    def test_unknown_completion_stops_before_base_hide_with_no_api(self):
        self.run_scenario(-3, api=0)

    def test_unknown_completion_retains_resources_if_hide_cannot_be_created(self):
        self.run_scenario(-3, tx_unavailable=True)

    def test_healthy_teardown_releases_ahb_image_and_fd(self):
        self.run_scenario(1)

    def test_genuine_device_loss_keeps_cleanup(self):
        self.run_scenario(-2)

    def test_uninitialized_device_keeps_existing_cleanup(self):
        self.run_scenario(0)

    def test_healthy_no_api_clears_queue_and_hides_base(self):
        self.run_scenario(1, api=0)


if __name__ == '__main__':
    unittest.main()
