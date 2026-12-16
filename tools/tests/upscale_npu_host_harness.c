// The NPU helper's server (tools/upscale/layer/fsr4_npu_host.c) as it is, with a fake QNN runtime: graphs are memfds,
// a job copies in[0] + 1 to out[0] through the helper's own mapping. Used by test_upscale_npu_helper.py.
#define _GNU_SOURCE
#include <fcntl.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include "fsr4_qnn.h"

struct wl_fsr4_qnn { int fd; uint8_t *map; size_t bytes; };
static __thread char fake_err[64] = "none";

int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    fprintf(stderr, "%d/%s: ", prio, tag);
    vfprintf(stderr, fmt, ap);
    fputc('\n', stderr);
    va_end(ap);
    return 0;
}

static wl_fsr4_qnn *fake_graph(const char *graph_name, size_t total) {
    if (graph_name && !strcmp(graph_name, "fail")) {
        snprintf(fake_err, sizeof fake_err, "qnn_fake_fail");
        return NULL;
    }
    wl_fsr4_qnn *q = calloc(1, sizeof *q);
    q->fd = (int)syscall(SYS_memfd_create, "fake-npu", 0);
    if (q->fd < 0 || ftruncate(q->fd, (off_t)total) != 0) return NULL;
    q->map = mmap(NULL, total, PROT_READ | PROT_WRITE, MAP_SHARED, q->fd, 0);
    q->bytes = total;
    printf("graph %s %zu\n", graph_name ? graph_name : "?", total);
    fflush(stdout);
    return q;
}

wl_fsr4_qnn *wl_fsr4_qnn_init_wpack_layout(const char *dir, const char *wpack, const char *cache, const char *graph,
                                           const char *power, size_t total, const uint64_t in[2], const uint64_t out[2]) {
    (void)dir; (void)wpack; (void)cache; (void)power; (void)in; (void)out;
    return fake_graph(graph, total);
}

wl_fsr4_qnn *wl_fsr4_qnn_load_cache_layout(const char *dir, const char *cache, const char *graph, const char *power,
                                           size_t total, const uint64_t in[2], const uint64_t out[2]) {
    (void)dir; (void)cache; (void)power; (void)in; (void)out;
    return fake_graph(graph, total);
}

int wl_fsr4_qnn_exec_offsets_zc(wl_fsr4_qnn *q, int slot, uint64_t in_off, uint32_t in_bytes, uint64_t out_off,
                                uint32_t out_bytes, int zero_copy, double *out_ms) {
    (void)slot; (void)in_bytes; (void)out_bytes; (void)zero_copy;
    const char *stall = getenv("FAKE_STALL_MS");
    if (stall) {
        struct timespec ts = { atoi(stall) / 1000, (long)(atoi(stall) % 1000) * 1000000L };
        nanosleep(&ts, NULL);
    }
    q->map[out_off] = (uint8_t)(q->map[in_off] + 1u);
    *out_ms = 1.25;
    return 1;
}

int wl_fsr4_qnn_set_power_mode(const char *mode) {
    printf("power %s\n", mode);
    fflush(stdout);
    return 1;
}

int wl_fsr4_qnn_cache_ready(const char *dir, const char *cache) {
    (void)dir;
    return strstr(cache, "ready") != NULL;
}

int wl_fsr4_qnn_dmabuf_fd(const wl_fsr4_qnn *q) { return q->fd; }
const char *wl_fsr4_qnn_last_error(void) { return fake_err; }

void wl_fsr4_qnn_free(wl_fsr4_qnn *q) {
    munmap(q->map, q->bytes);
    close(q->fd);
    free(q);
    printf("free\n");
    fflush(stdout);
}

#include "fsr4_npu_host.c"

int main(int argc, char **argv) {
    if (argc < 2) return 2;
    if (argc > 2 && !strcmp(argv[2], "restart")) {
        // A session ends and the next one binds the same name at once (the name is per app process).
        int bad = 0;
        for (int i = 0; i < 50; i++) {
            if (host_start(argv[1], "/fake/fsr4") != 0) bad++;
            host_stop();
        }
        printf("restarts failed %d\n", bad);
        return 0;
    }
    int rc = host_start(argv[1], "/fake/fsr4");
    printf("listening %d\n", rc);
    fflush(stdout);
    if (rc) return 1;
    for (;;) pause();
}
