"""Reads of a client's dma-buf wait for the client's unfinished GPU writes.

The compiled functions come from vk_present.c; the kernel's dma-buf and sync_file ioctls are faked.
"""
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src/vk_present.c'
COMPOSITOR = SOURCE.with_name('compositor.c')


def function(text, name):
    match = re.search(r'^(?:static )?[^\n;]+\b' + name + r'\([^;]*?\)\s*\{', text, re.M)
    if not match:
        raise AssertionError('Production function not found: ' + name)
    pos = text.index('{', match.start())
    depth, end = 1, pos + 1
    while depth:
        depth += (text[end] == '{') - (text[end] == '}')
        end += 1
    return text[match.start():end]


HARNESS = r'''
#include <assert.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#define DMA_BUF_SYNC_READ 1
#define DMA_BUF_IOCTL_EXPORT_SYNC_FILE 100
#define POLLIN 1
struct dma_buf_export_sync_file { unsigned flags; int fd; };
struct pollfd { int fd; short events, revents; };
struct vkp_image { int client_fd, has_client_fd, client_stalled; };
struct vkp_draw { struct vkp_image *img; };

/* Fake fds: 10..19 are client dma-bufs, 20+ are sync_files. A write finishes at finish_ms[dma-buf]. */
static int next_fd = 20, closed[64], export_ok = 1, interrupted, poll_fails, polled[64];
static int64_t now_ms, finish_ms[64];
static int owner[64];
static struct { unsigned client_write_waits; } g_perf;
static int64_t perf_now(void) { return now_ms * 1000000; }
static int ioctl(int fd, unsigned long req, void *arg) {
    struct dma_buf_export_sync_file *e = arg;
    assert(req == DMA_BUF_IOCTL_EXPORT_SYNC_FILE && fd >= 10 && fd < 20 && e->flags == DMA_BUF_SYNC_READ);
    if (!export_ok) { errno = ENOTTY; return -1; }
    e->fd = next_fd++; owner[e->fd] = fd; return 0;
}
static int poll(struct pollfd *p, unsigned n, int timeout) {
    assert(n == 1 && p->events == POLLIN && timeout >= 0);
    polled[p->fd]++;
    if (interrupted) { interrupted--; errno = EINTR; return -1; }
    if (poll_fails) { errno = ENOMEM; return -1; }
    const int buf = p->fd >= 20 ? owner[p->fd] : p->fd;
    if (finish_ms[buf] <= now_ms + timeout) { if (finish_ms[buf] > now_ms) now_ms = finish_ms[buf]; return 1; }
    now_ms += timeout; return 0;
}
static int close(int fd) { closed[fd]++; return 0; }
/* PRODUCTION_FUNCTIONS */
int main(void) {
    struct vkp_image idle = {0}, slow = {0}, stuck = {0}, shm = {0};
    vkp_image_track_client_writes(&idle, 10);
    vkp_image_track_client_writes(&slow, 11);
    vkp_image_track_client_writes(&stuck, 12);
    finish_ms[11] = 30; finish_ms[12] = 1000000;

    assert(vkp_image_client_writes_done(&shm) && vkp_image_client_writes_done(&idle));
    assert(g_perf.client_write_waits == 0 && now_ms == 0 && closed[20] == 1);

    struct vkp_draw draws[] = {{&idle}, {&slow}, {&shm}};
    assert(vkp_draws_client_writes_done(draws, 3) && now_ms == 30 && g_perf.client_write_waits == 1);

    /* A write still running at the deadline skips the read. Until it finishes, its image is only checked. */
    now_ms = 0;
    struct vkp_draw blocked[] = {{&slow}, {&stuck}};
    finish_ms[11] = 40;
    assert(!vkp_draws_client_writes_done(blocked, 2) && now_ms == 100 && g_perf.client_write_waits == 3);
    assert(vkp_client_write_deferrals() == 1);
    assert(!vkp_image_client_writes_done(&stuck) && now_ms == 100 && g_perf.client_write_waits == 3);
    assert(vkp_client_write_deferrals() == 2);
    assert(vkp_image_client_writes_done(&slow) && now_ms == 100 && vkp_client_write_deferrals() == 2);

    /* Two stalled images each block once, whatever order they are checked in. */
    finish_ms[11] = 1000;
    assert(!vkp_image_client_writes_done(&slow) && now_ms == 200);
    assert(!vkp_image_client_writes_done(&stuck) && !vkp_image_client_writes_done(&slow) && now_ms == 200);
    finish_ms[11] = 250; finish_ms[12] = 250; now_ms = 216;
    assert(!vkp_image_client_writes_done(&stuck) && now_ms == 216);
    now_ms = 260;
    assert(vkp_image_client_writes_done(&stuck) && vkp_image_client_writes_done(&slow) && now_ms == 260);
    assert(!stuck.client_stalled && !slow.client_stalled);
    finish_ms[12] = 290;
    assert(vkp_image_client_writes_done(&stuck) && now_ms == 290 && g_perf.client_write_waits == 5);
    for (int fd = 20; fd < next_fd; fd++) assert(closed[fd] == 1);

    /* Without sync_file export the dma-buf itself is polled for its write fences. */
    export_ok = 0; now_ms = 0; finish_ms[11] = 20;
    const int before = next_fd;
    assert(vkp_image_client_writes_done(&slow) && now_ms == 20 && next_fd == before && polled[11] == 2);
    finish_ms[11] = 1000;
    assert(!vkp_image_client_writes_done(&slow) && now_ms == 120 && closed[11] == 0);

    /* EINTR retries; a failing poll does not count as a finished write. */
    export_ok = 1; now_ms = 0; finish_ms[10] = 10; interrupted = 2;
    assert(vkp_image_client_writes_done(&idle) && now_ms == 10);
    poll_fails = 1;
    assert(!vkp_image_client_writes_done(&idle) && idle.client_stalled);
    puts("PASS");
    return 0;
}
'''


class VkClientWriteFencesTest(unittest.TestCase):
    def test_reads_wait_for_client_writes_or_skip_the_frame(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        source = SOURCE.read_text()
        bound = re.search(r'^#define CLIENT_WRITE_WAIT_NS .*\nstatic unsigned g_client_write_deferrals;$',
                          source, re.M).group(0)
        functions = bound + '\n' + '\n'.join(function(source, name) for name in
                              ('wait_client_writes', 'vkp_draws_client_writes_done', 'vkp_image_client_writes_done',
                               'vkp_client_write_deferrals', 'vkp_image_track_client_writes'))
        with tempfile.TemporaryDirectory(prefix='droiddeck-client-writes-') as temp:
            folder = Path(temp)
            (folder / 'probe.c').write_text(HARNESS.replace('/* PRODUCTION_FUNCTIONS */', functions))
            built = subprocess.run([compiler, '-std=gnu11', '-Wall', '-Wextra', '-Wno-unused-parameter',
                                    '-Wno-missing-field-initializers', str(folder / 'probe.c'),
                                    '-o', str(folder / 'probe')], capture_output=True, text=True)
            self.assertEqual(built.returncode, 0, built.stdout + built.stderr)
            run = subprocess.run([str(folder / 'probe')], capture_output=True, text=True, timeout=10)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertEqual(run.stdout.strip(), 'PASS')

    def test_quest_layer_keeps_the_overlay_while_a_client_write_runs(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        render = function(SOURCE.read_text(), 'vkp_render')
        probe = r'''
#include <stdio.h>
struct vkp_draw { int unused; };
struct vkp_hdr_frame;
static int writes_done, overlay_hidden, presented;
static int vkp_quest_layer_presentation(void) { return 1; }
static int vkp_framegen_active(void) { return 0; }
static int vkp_cardboard_active(void) { return 0; }
static void vkp_apply_window_request(void) {}
static int vkp_draws_client_writes_done(const struct vkp_draw *d, int n) { (void)d; (void)n; return writes_done; }
static void sc_layer_hide_overlay(void) { overlay_hidden++; }
static int sc_layer_present_pass(const struct vkp_draw *d, int n, int w, int h) {
    (void)d; (void)n; (void)w; (void)h; presented++; return writes_done ? 0 : -1;
}
static void sc_layer_hide(void) {}
static void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
static int vkp_base_black(int w, int h) { (void)w; (void)h; return 0; }
static int render_impl(int w, int h, const struct vkp_draw *d, int n, const struct vkp_hdr_frame *hf, int *how) {
    (void)w; (void)h; (void)d; (void)n; (void)hf; (void)how; return 0;
}
RENDER
int main(void) {
    struct vkp_draw draw = {0};
    writes_done = 0;
    if (vkp_render(1280, 720, &draw, 1) != -1 || overlay_hidden || presented) { puts("FAIL pending"); return 1; }
    writes_done = 1;
    if (vkp_render(1280, 720, &draw, 1) != 0 || overlay_hidden != 1 || presented != 1) { puts("FAIL done"); return 1; }
    puts("PASS");
    return 0;
}
'''.replace('RENDER', render)
        with tempfile.TemporaryDirectory(prefix='droiddeck-quest-overlay-') as temp:
            folder = Path(temp)
            (folder / 'probe.c').write_text(probe)
            built = subprocess.run([compiler, '-std=gnu11', '-Wall', '-Wextra', str(folder / 'probe.c'),
                                    '-o', str(folder / 'probe')], capture_output=True, text=True)
            self.assertEqual(built.returncode, 0, built.stdout + built.stderr)
            run = subprocess.run([str(folder / 'probe')], capture_output=True, text=True, timeout=10)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertEqual(run.stdout.strip(), 'PASS')

    def test_a_waiting_dmabuf_cursor_outlives_its_wl_buffer(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        source = COMPOSITOR.read_text()
        functions = '\n'.join(function(source, name) for name in
                              ('surface_forget_idle_px', 'on_idle_buffer_destroyed', 'surface_hold_idle', 'surface_take_idle',
                               'surface_hold_cursor_db', 'surface_drop_idle', 'cursor_publish_buffer', 'cursor_retry_later',
                               'cursor_publish_or_hold', 'cursor_publish_held', 'on_cursor_retry'))
        probe = r'''
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#define CURSOR_MAX_PX (256 * 256)
struct wl_list { struct wl_list *prev, *next; };
struct wl_listener { struct wl_list link; void (*notify)(struct wl_listener *, void *); };
static void wl_list_init(struct wl_list *l) { l->prev = l->next = l; }
static void wl_list_remove(struct wl_list *l) { l->prev->next = l->next; l->next->prev = l->prev; }
#define wl_container_of(ptr, sample, member) (__typeof__(sample))((char *)(ptr) - offsetof(__typeof__(*sample), member))
struct dmabuf_buffer { int n_planes, width, height, refs, freed; };
struct wl_resource { struct wl_listener *listener; struct dmabuf_buffer *db; int released; };
struct wl_shm_buffer;
struct wl_event_source { int (*fire)(void *); void *data; int armed; };
struct wl_display;
struct wl_event_loop;
static struct wl_display *g_display;
static struct wl_event_source timer;
static atomic_int g_cursor_composite = 1;
static int g_cursor_hx, g_cursor_hy, write_done, published, renders;
enum surface_role { ROLE_NONE, ROLE_CURSOR };
struct surface {
    enum surface_role role;
    struct wl_resource *idle_buffer;
    struct wl_listener idle_buffer_destroy;
    struct dmabuf_buffer *cursor_db;
    uint32_t *idle_px;
    int idle_w, idle_h;
};
static struct surface *g_cursor_surface, *g_cursor_shown;
static void wl_resource_add_destroy_listener(struct wl_resource *r, struct wl_listener *l) {
    r->listener = l; wl_list_init(&l->link);
}
static struct wl_shm_buffer *wl_shm_buffer_get(struct wl_resource *r) { (void)r; return NULL; }
static int32_t wl_shm_buffer_get_width(struct wl_shm_buffer *b) { (void)b; return 0; }
static int32_t wl_shm_buffer_get_height(struct wl_shm_buffer *b) { (void)b; return 0; }
static int32_t wl_shm_buffer_get_stride(struct wl_shm_buffer *b) { (void)b; return 0; }
static void wl_shm_buffer_begin_access(struct wl_shm_buffer *b) { (void)b; }
static void wl_shm_buffer_end_access(struct wl_shm_buffer *b) { (void)b; }
static void *wl_shm_buffer_get_data(struct wl_shm_buffer *b) { (void)b; return NULL; }
static struct wl_event_loop *wl_display_get_event_loop(struct wl_display *d) { (void)d; return NULL; }
static struct wl_event_source *wl_event_loop_add_timer(struct wl_event_loop *l, int (*f)(void *), void *data) {
    (void)l; timer.fire = f; timer.data = data; return &timer;
}
static int wl_event_source_timer_update(struct wl_event_source *s, int ms) { s->armed = ms; return 0; }
/* The event loop fires an armed timer once; a callback that wants another try arms it again. */
static void tick(void) {
    if (!timer.armed) return;
    timer.armed = 0;
    timer.fire(timer.data);
}
static void dmabuf_buffer_unref(struct dmabuf_buffer *b) { if (b && --b->refs == 0) b->freed = 1; }
static struct dmabuf_buffer *get_dmabuf(struct wl_resource *r) { return r->db; }
static void cursor_publish_shm(struct wl_shm_buffer *shm, int hx, int hy) { (void)shm; (void)hx; (void)hy; }
static void send_buffer_release(struct wl_resource *r) { r->released++; }
static void schedule_render(void) { renders++; }
static int cursor_publish_dmabuf(struct surface *s, struct dmabuf_buffer *db) {
    if (db->freed) { puts("FAIL read a freed buffer"); exit(1); }
    if (!write_done) return 1;
    published++; g_cursor_shown = s; return 0;
}
/* A client destroys its wl_buffer: the listener runs, then the resource drops its reference. */
static void client_destroys(struct wl_resource *r) {
    if (r->listener) { struct wl_listener *l = r->listener; r->listener = NULL; l->notify(l, r); }
    dmabuf_buffer_unref(r->db);
}
static struct wl_event_source *g_cursor_retry;
static int on_cursor_retry(void *data);
FUNCTIONS
#define CHECK(c, what) do { if (!(c)) { puts("FAIL " what); return 1; } } while (0)
int main(void) {
    struct surface s = {.role = ROLE_CURSOR};
    g_cursor_surface = &s;

    struct dmabuf_buffer db = {.n_planes = 1, .width = 64, .height = 64, .refs = 1};
    struct wl_resource buf = {.db = &db};
    cursor_publish_or_hold(&s, &buf);
    CHECK(!buf.released && s.cursor_db == &db && db.refs == 2 && timer.armed == 16, "held");
    client_destroys(&buf);
    CHECK(!s.idle_buffer && db.refs == 1 && !db.freed, "kept after wl_buffer destroy");
    tick();
    CHECK(!published && s.cursor_db == &db && timer.armed == 16, "still waiting, retry armed again");
    write_done = 1;
    tick();
    CHECK(published == 1 && g_cursor_shown == &s && !s.cursor_db && db.freed && renders == 1 && !timer.armed,
          "published after destroy");

    /* Another surface takes the cursor while one waits; selecting the waiting one again resumes it. */
    write_done = 0;
    struct surface other = {.role = ROLE_CURSOR};
    struct dmabuf_buffer dbr = {.n_planes = 1, .width = 64, .height = 64, .refs = 1};
    struct wl_resource bufr = {.db = &dbr};
    cursor_publish_or_hold(&s, &bufr);
    client_destroys(&bufr);
    g_cursor_surface = &other;
    tick();
    CHECK(!timer.armed && s.cursor_db == &dbr, "waiting while not selected");
    g_cursor_surface = &s;
    cursor_publish_held(&s);
    CHECK(s.cursor_db == &dbr && timer.armed == 16, "reselected, retry armed");
    write_done = 1;
    tick();
    CHECK(published == 2 && !s.cursor_db && dbr.freed, "published after reselection");

    write_done = 0;
    struct dmabuf_buffer db2 = {.n_planes = 1, .width = 64, .height = 64, .refs = 1};
    struct wl_resource buf2 = {.db = &db2};
    cursor_publish_or_hold(&s, &buf2);
    surface_drop_idle(&s);
    CHECK(buf2.released == 1 && !s.cursor_db && db2.refs == 1, "replaced");

    write_done = 1;
    struct dmabuf_buffer db3 = {.n_planes = 1, .width = 64, .height = 64, .refs = 1};
    struct wl_resource buf3 = {.db = &db3};
    cursor_publish_or_hold(&s, &buf3);
    CHECK(buf3.released == 1 && !s.cursor_db && db3.refs == 1 && published == 3, "immediate");
    puts("PASS");
    return 0;
}
'''.replace('FUNCTIONS', functions)
        with tempfile.TemporaryDirectory(prefix='droiddeck-cursor-retry-') as temp:
            folder = Path(temp)
            (folder / 'probe.c').write_text(probe)
            built = subprocess.run([compiler, '-std=gnu11', '-Wall', '-Wextra', '-Wno-unused-function',
                                    str(folder / 'probe.c'), '-o', str(folder / 'probe')], capture_output=True, text=True)
            self.assertEqual(built.returncode, 0, built.stdout + built.stderr)
            run = subprocess.run([str(folder / 'probe')], capture_output=True, text=True, timeout=10)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
            self.assertEqual(run.stdout.strip(), 'PASS')

if __name__ == '__main__':
    unittest.main()
