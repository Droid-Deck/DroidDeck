// The glibc layer's side of the NPU helper (tools/upscale/layer/fsr4_qnn_remote.c) as it is, driven case by case.
// Used by test_upscale_npu_helper.py.
#define _GNU_SOURCE
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "fsr4_qnn.h"

static const uint64_t IN[2] = { 0u, 1048576u }, OUT[2] = { 524288u, 1572864u };
#define TOTAL 2097152u

static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

static wl_fsr4_qnn *open_graph(const char *name) {
    return wl_fsr4_qnn_init_wpack_layout("/usr/local/lib/droiddeck-upscale/data/fsr4", "fsr412_lite/x.wpack",
                                         "v81/x_cache.bin", name, "balanced", TOTAL, IN, OUT);
}

static void job(wl_fsr4_qnn *q, int slot, uint64_t out_off) {
    double ms = -1, t0 = now_ms();
    const uint64_t in_off = (slot == 0 || slot == 1) ? IN[slot] : IN[0]; // a bad slot keeps a valid offset
    int ok = wl_fsr4_qnn_exec_offsets_zc(q, slot, in_off, 4096u, out_off, 4096u, 1, &ms);
    printf("exec slot %d ok %d ms %.2f took %d\n", slot, ok, ms, (int)(now_ms() - t0));
}

int main(int argc, char **argv) {
    const char *c = argc > 1 ? argv[1] : "";
    if (!strcmp(c, "fail")) {
        wl_fsr4_qnn *q = open_graph("fail");
        printf("init %s error %s\n", q ? "ok" : "null", wl_fsr4_qnn_last_error());
        return 0;
    }
    wl_fsr4_qnn *q = open_graph("lite");
    printf("init %s error %s configured %d\n", q ? "ok" : "null", wl_fsr4_qnn_last_error(), wl_fsr4_qnn_remote_configured());
    if (!q) return 0;
    uint8_t *m = wl_fsr4_qnn_mapped(q);
    printf("fd %d mapped %d ahb %d\n", wl_fsr4_qnn_dmabuf_fd(q) >= 0, m != NULL, wl_fsr4_qnn_ahb(q) != NULL);
    if (!strcmp(c, "basic")) {
        m[IN[0]] = 7;
        job(q, 0, OUT[0]);
        printf("out0 %d\n", m[OUT[0]]);
        m[IN[1]] = 41;
        job(q, 1, OUT[1]);
        printf("out1 %d\n", m[OUT[1]]);
        printf("power sent %d mode %s\n", wl_fsr4_qnn_set_power_mode("burst"), wl_fsr4_qnn_get_power_mode());
        printf("cache ready %d missing %d\n", wl_fsr4_qnn_cache_ready("/x", "v81/ready_cache.bin"),
               wl_fsr4_qnn_cache_ready("/x", "v81/missing_cache.bin"));
        job(q, 0, TOTAL);          // past the end: refused by the helper
        job(q, 2, OUT[0]);         // no such slot: refused here
        job(q, 0, OUT[0]);         // the connection still works
    } else if (!strcmp(c, "gone")) {
        printf("waiting\n");
        fflush(stdout);
        char line[16];
        if (!fgets(line, sizeof line, stdin)) return 1;
        job(q, 0, OUT[0]);
        job(q, 1, OUT[1]);
    } else if (!strcmp(c, "stall")) {
        job(q, 0, OUT[0]);
        job(q, 1, OUT[1]);
    }
    wl_fsr4_qnn_free(q);
    printf("freed\n");
    return 0;
}
