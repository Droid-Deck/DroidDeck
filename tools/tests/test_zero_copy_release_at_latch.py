import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from test_vk_pending_completion import function

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / 'app/src/main/cpp/waylandcomp/src'

HARNESS = r'''
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <wayland-util.h>
struct wl_listener { struct wl_list link; void (*notify)(struct wl_listener *, void *); };
struct wl_event_source { int unused; };
struct wl_event_loop;
enum { WL_EVENT_READABLE = 1 };
struct wl_client;
struct wl_resource { int unused; };
struct surface;
struct dmabuf_buffer { int fd; };
typedef struct AHardwareBuffer { int unused; } AHardwareBuffer;
DEFINES
STRUCT
static struct wl_list g_bufs;
static struct wl_event_loop *g_loop;
static int g_import_failed_logged;
static int import_ok, imports, imported_flags, deferred_releases, frees, sources, removes, merge_ok, merges;
static struct wl_event_source g_sources[4];
static struct wl_event_source *g_removed;
void wl_list_init(struct wl_list *l) { l->prev = l; l->next = l; }
void wl_list_insert(struct wl_list *l, struct wl_list *e) {
    e->next = l->next; e->prev = l; l->next->prev = e; l->next = e;
}
static int fake_ioctl(int fd, unsigned long req, void *arg) {
    if (req == SYNC_IOC_MERGE) {
        struct sync_merge_data *m = arg;
        assert(fd >= 0 && m->fd2 >= 0 && fd != m->fd2);
        ++merges;
        if (!merge_ok) { errno = ENOTTY; return -1; }
        m->fence = dup(m->fd2); return 0;
    }
    struct droiddeck_dma_buf_sync_file *f = arg;
    (void)fd;
    assert(req == DROIDDECK_DMA_BUF_IOCTL_IMPORT_SYNC_FILE);
    ++imports; imported_flags = (int)f->flags;
    if (import_ok) return 0;
    errno = ENOTTY; return -1;
}
#define ioctl fake_ioctl
static int droiddeck_dmabuf_fd(struct dmabuf_buffer *b) { return b->fd; }
static void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
static struct wl_event_source *wl_event_loop_add_fd(struct wl_event_loop *l, int fd, uint32_t m,
                                                    int (*cb)(int, uint32_t, void *), void *d) {
    (void)l; (void)fd; (void)m; (void)cb; (void)d; return &g_sources[sources++];
}
static void wl_event_source_remove(struct wl_event_source *s) { assert(s); ++removes; g_removed = s; }
static int on_fence_readable(int fd, uint32_t mask, void *data) { (void)fd; (void)mask; (void)data; return 0; }
static void send_deferred_release(struct ahb_buf *ab) { ++deferred_releases; ab->release_pending = 0; }
static void maybe_free(struct ahb_buf *ab) { (void)ab; ++frees; }
FUNCTIONS
static void reset(void) {
    import_ok = imports = imported_flags = deferred_releases = frees = sources = removes = merge_ok = merges = 0;
    g_removed = NULL;
}
static void run(int display, int can_import, int fence_signalled, int brokered) {
    reset();
    wl_list_init(&g_bufs);
    struct dmabuf_buffer b = {.fd = 7};
    struct ahb_buf ab;
    memset(&ab, 0, sizeof(ab));
    ab.id = 42; ab.b = &b; ab.display = display; ab.brokered = brokered;
    ab.on_layer = 1; ab.release_pending = 1; ab.fence_fd = -1;
    wl_list_insert(&g_bufs, &ab.link);
    int fds[2]; assert(pipe(fds) == 0);
    if (fence_signalled) assert(write(fds[1], "x", 1) == 1);
    import_ok = can_import;
    handle_released(42, fds[0], 1);
    assert(!ab.on_layer && imports == !brokered);
    if (!brokered) assert(imported_flags == DROIDDECK_DMA_BUF_SYNC_READ);
    if ((!brokered && can_import) || fence_signalled) {
        assert(deferred_releases == 1 && frees == 1 && !ab.fence_src && ab.fence_fd == -1);
        errno = 0; assert(fcntl(fds[0], F_GETFD) == -1 && errno == EBADF);
    } else {
        assert(deferred_releases == 0 && sources == 1 && ab.fence_src == &g_sources[0] && ab.fence_fd == fds[0]);
        close(fds[0]);
    }
    close(fds[1]);
}
static int closed(int fd) { errno = 0; return fcntl(fd, F_GETFD) == -1 && errno == EBADF; }
static void rerelease(int can_merge, int second_import, int second_signalled) {
    reset();
    wl_list_init(&g_bufs);
    struct dmabuf_buffer b = {.fd = 7};
    struct ahb_buf ab;
    memset(&ab, 0, sizeof(ab));
    ab.id = 42; ab.b = &b; ab.on_layer = 1; ab.release_pending = 1; ab.fence_fd = -1;
    wl_list_insert(&g_bufs, &ab.link);
    int first[2], second[2];
    assert(pipe(first) == 0 && pipe(second) == 0);
    handle_released(42, first[0], 1);
    assert(ab.fence_src == &g_sources[0] && ab.fence_fd == first[0] && deferred_releases == 0);
    ab.on_layer = 1;
    if (second_signalled) assert(write(second[1], "x", 1) == 1);
    import_ok = second_import; merge_ok = can_merge;
    handle_released(42, second[0], 1);
    assert(!ab.on_layer && deferred_releases == 0 && frees == 0);
    if (second_import || second_signalled) {
        assert(removes == 0 && merges == 0 && sources == 1 && ab.fence_src == &g_sources[0] && ab.fence_fd == first[0]);
        assert(closed(second[0]));
        close(first[0]);
    } else {
        assert(merges == 1 && removes == 1 && g_removed == &g_sources[0]);
        assert(sources == 2 && ab.fence_src == &g_sources[1] && ab.fence_fd >= 0);
        assert(closed(first[0]));
        if (can_merge) assert(closed(second[0]) && ab.fence_fd != second[0]);
        else assert(ab.fence_fd == second[0]);
        close(ab.fence_fd);
    }
    close(first[1]); close(second[1]);
}
int main(int argc, char **argv) {
    if (argc == 5 && !strcmp(argv[1], "rerelease")) {
        rerelease(atoi(argv[2]), atoi(argv[3]), atoi(argv[4]));
        return 0;
    }
    assert(argc == 5);
    run(atoi(argv[1]), atoi(argv[2]), atoi(argv[3]), atoi(argv[4]));
    return 0;
}
'''


class ZeroCopyReleaseAtLatchTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc = shutil.which(os.environ.get('CC', 'cc'))
        if not cc:
            raise AssertionError('C compiler required')
        source_dir = Path(os.environ.get('DROIDDECK_DMABUF_TEST_SOURCE', SRC))
        ahb = (source_dir / 'ahb_swapchain.c').read_text()
        defines = '\n'.join(re.findall(r'^(?:struct droiddeck_dma_buf_sync_file \{.*?\};|#define DROIDDECK_DMA_BUF_\w+ .*)$',
                                       ahb, re.M))
        struct = re.search(r'struct ahb_buf \{.*?\n\};', ahb, re.S).group()
        functions = '\n'.join(function(ahb, n) for n in ('find_buf', 'handle_released'))
        source = HARNESS.replace('DEFINES', '#include <fcntl.h>\n#include <linux/sync_file.h>\n#include <sys/ioctl.h>\n' + defines)
        source = source.replace('STRUCT', struct).replace('FUNCTIONS', functions)
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-release-latch-')
        cls.addClassCleanup(cls.tmp.cleanup)
        probe = Path(cls.tmp.name) / 'probe.c'
        probe.write_text(source)
        cls.binary = probe.with_suffix('')
        built = subprocess.run([cc, '-std=c11', '-Wall', '-Wextra', '-Werror', '-Wno-unused-function', '-UNDEBUG',
                                '-I', str(SRC.parent / 'prebuilt/include'), str(probe), '-o', str(cls.binary)],
                               capture_output=True, text=True)
        if built.returncode:
            raise AssertionError(built.stdout + built.stderr)

    def scenario(self, display, can_import, fence_signalled, brokered=0):
        result = subprocess.run([str(self.binary), str(display), str(can_import), str(fence_signalled), str(brokered)],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_display_buffer_released_at_latch_when_fence_attaches(self):
        self.scenario(1, 1, 0)

    def test_swapchain_buffer_released_at_latch_when_fence_attaches(self):
        self.scenario(0, 1, 0)

    def test_display_buffer_waits_for_fence_when_kernel_cannot_attach(self):
        self.scenario(1, 0, 0)

    def test_swapchain_buffer_waits_for_fence_when_kernel_cannot_attach(self):
        self.scenario(0, 0, 0)

    def test_signalled_fence_releases_without_waiting(self):
        self.scenario(1, 0, 1)

    def test_brokered_buffer_waits_even_when_kernel_can_attach_fence(self):
        self.scenario(1, 1, 0, brokered=1)

    def test_brokered_buffer_releases_after_fence_is_signalled(self):
        self.scenario(1, 1, 1, brokered=1)

    def rerelease(self, can_merge, second_import, second_signalled):
        result = subprocess.run([str(self.binary), 'rerelease', str(can_merge), str(second_import), str(second_signalled)],
                                capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_second_unsignalled_fence_merges_into_the_pending_wait(self):
        self.rerelease(1, 0, 0)

    def test_second_unsignalled_fence_replaces_the_wait_when_merge_fails(self):
        self.rerelease(0, 0, 0)

    def test_second_imported_fence_keeps_the_pending_wait(self):
        self.rerelease(1, 1, 0)

    def test_second_signalled_fence_keeps_the_pending_wait(self):
        self.rerelease(1, 0, 1)


if __name__ == '__main__':
    unittest.main()
