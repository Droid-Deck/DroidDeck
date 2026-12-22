#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define WLOGI(...) ((void)0)
#define WLOGE(...) ((void)0)
#define SESSION_LOG_DIR "/nonexistent"

static FILE *g_log;

#include "compositor_log.inc"

static int recovers(const char *first, const char *second) {
    setenv("DD_WAYLAND_LOG", first, 1);
    droiddeck_log("gpu", "driver loaded");
    open_session_log();
    if (g_log) return 3;
    end_opening_lines();
    droiddeck_log("stats", "first session");
    droiddeck_log_switch(second);
    droiddeck_log("stats", "second session");
    return 0;
}

int main(int argc, char **argv) {
    const char *first = argv[1], *second = argv[2];
    if (argc > 3 && strcmp(argv[3], "recovers") == 0) return recovers(first, second);
    setenv("DD_WAYLAND_LOG", first, 1);
    droiddeck_log_switch(second);
    if (access(second, F_OK) == 0) return 2;
    droiddeck_log("gpu", "driver loaded");
    open_session_log();
    droiddeck_log("gpu", "DD_PRESENT_FAULT: stuck");
    droiddeck_log("screen", "size known");
    end_opening_lines();
    droiddeck_log("dmabuf", "formats known");
    for (int i = 0; i < 100; i++) droiddeck_log("stats", "first session %d", i);
    droiddeck_log_switch(first);
    droiddeck_log("stats", "still first");
    droiddeck_log_switch("/nonexistent/wayland.log");
    droiddeck_log("stats", "after a failed switch");
    droiddeck_log_switch("/dev/full");
    droiddeck_log("stats", "after a full disk");
    droiddeck_log_switch(second);
    droiddeck_log("stats", "second session");
    if (argc > 3) {
        unlink(second);
        droiddeck_log_switch(second);
        droiddeck_log("stats", "third session");
    }
    return 0;
}
