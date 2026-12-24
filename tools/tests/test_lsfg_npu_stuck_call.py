"""The local NPU engine's answer to a DSP call that does not return, against a stand-in for the DSP transport.

Nothing here reaches a DSP. The serving code is the engine's own (framegen/lsfg/npu/lsfg_npu_local.c); the transport it is
given lets a frame call hang until the process's DSP session is killed, and enforces what FastRPC's remote.h asks after a
kill: every handle from the killed session is closed before a new one is opened.
"""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

NPU = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/framegen/lsfg/npu'
SOURCES = ('lsfg_npu_local.c', 'lsfg_npu_engine.c', 'lsfg_npu_rpc.c', 'lsfg_npu_client.c', 'lsfg_npu_pipe.c',
           'lsfg_npu_params_fit.c', 'lsfg_npu_params_model.c', 'lsfg_npu_params_pack.c', 'lsfg_npu_params_spv.c')
STUCK_MS = 300   # the watchdog's limit in this build (the app's is seconds)
OPEN_STUCK_MS = 2000   # how long an open under way holds a due kill off in this build
HELLO_TIMEOUT_MS = 4000

HARNESS = r'''
#define _GNU_SOURCE
#include <assert.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>
#include "lsfg_npu_local.h"

/* ---- the stand-in transport ---- */
enum { MAX_H = 64 };
static pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
static unsigned session;              /* the session's number: a kill starts the next */
static unsigned h_session[MAX_H];     /* the session each handle was opened in */
static int h_open[MAX_H], next_h = 1;
static int opens, closes, kills_asked, kill_domain = -1, kill_rc, opened_over_dead;
static int allocs, frees, runs, dead_calls;
static int hang_next, hanging, release;   /* the next frame call hangs until a kill (or release) */
static int pause_open, open_paused, open_go;   /* the next open waits, before it looks at the session, until open_go */
static int pause_close, close_paused, close_go; /* the next handle close waits until close_go */
static int open_calls;                         /* opens begun (counted as they enter, before any pause) */
static int pause_kill, kill_paused, kill_go;    /* the next kill waits until kill_go */
static int pipeline_rc;
static int fail_alloc;                         /* the next shared block is refused */
static int pause_alloc, alloc_paused, alloc_go;   /* the next shared block waits until alloc_go (the server has counted its handle) */
static int unsigned_rc, unsigned_calls;        /* the unsigned-module session control's answer, and how often it was asked */
static int pause_unsigned, unsigned_paused, unsigned_go;   /* the next unsigned-module request waits until unsigned_go */
static int pause_params, params_paused, params_go;   /* the next parameter file's open waits until params_go */

/* The engine reads its parameter file through fopen: this one can hold that read */
FILE *fopen(const char *path, const char *mode) {
    static FILE *(*real)(const char *, const char *);
    if (!__atomic_load_n(&real, __ATOMIC_ACQUIRE))
        __atomic_store_n(&real, (FILE *(*)(const char *, const char *))dlsym(RTLD_NEXT, "fopen"), __ATOMIC_RELEASE);
    if (strstr(path, "/frame_params_")) {
        pthread_mutex_lock(&mu);
        if (pause_params) {
            pause_params = 0; params_paused = 1; pthread_cond_broadcast(&cv);
            while (!params_go) pthread_cond_wait(&cv, &mu);
            params_paused = 0; params_go = 0;
        }
        pthread_mutex_unlock(&mu);
    }
    return __atomic_load_n(&real, __ATOMIC_ACQUIRE)(path, mode);
}

static int dead_open_locked(void) {
    for (int i = 1; i < next_h; i++) if (h_open[i] && h_session[i] != session) return 1;
    return 0;
}
static int session_control(uint32_t req, void *data, uint32_t len) {
    if (req == LSFG_NPU_RPC_SESSION_UNSIGNED_MODULE) {
        const lsfg_npu_rpc_unsigned *u = data;
        assert(len == sizeof *u && u->domain == LSFG_NPU_RPC_CDSP && u->enable == 1);
        pthread_mutex_lock(&mu);
        unsigned_calls++;
        if (pause_unsigned) {
            pause_unsigned = 0; unsigned_paused = 1; pthread_cond_broadcast(&cv);
            while (!unsigned_go) pthread_cond_wait(&cv, &mu);
            unsigned_paused = 0; unsigned_go = 0;
        }
        const int rc = unsigned_rc;
        pthread_mutex_unlock(&mu);
        return rc;
    }
    assert(req == LSFG_NPU_RPC_SESSION_PROCESS_KILL && len == sizeof(lsfg_npu_rpc_process_kill));
    pthread_mutex_lock(&mu);
    kills_asked++;
    kill_domain = ((const lsfg_npu_rpc_process_kill *)data)->domain;
    if (pause_kill) {
        pause_kill = 0; kill_paused = 1; pthread_cond_broadcast(&cv);
        while (!kill_go) pthread_cond_wait(&cv, &mu);
        kill_paused = 0; kill_go = 0;
    }
    const int rc = kill_rc;
    if (!rc) { session++; pthread_cond_broadcast(&cv); }
    pthread_mutex_unlock(&mu);
    return rc;
}
static int handle_open(const char *uri, uint64_t *h) {
    assert(strstr(uri, "_dom=cdsp"));
    pthread_mutex_lock(&mu);
    open_calls++;
    if (pause_open) {   /* (the server has marked its open by now: a kill in this pause finds the open under way) */
        pause_open = 0; open_paused = 1; pthread_cond_broadcast(&cv);
        while (!open_go) pthread_cond_wait(&cv, &mu);
        open_paused = 0; open_go = 0;
    }
    if (dead_open_locked()) opened_over_dead++;
    assert(next_h < MAX_H);
    const int i = next_h++;
    h_open[i] = 1; h_session[i] = session; opens++;
    pthread_mutex_unlock(&mu);
    *h = (uint64_t)i;
    return 0;
}
static int handle_invoke(uint64_t h, uint32_t scalars, lsfg_npu_rpc_arg *args) {
    const int method = (int)((scalars >> 24) & 0x1f);
    pthread_mutex_lock(&mu);
    assert(h > 0 && h < (uint64_t)next_h && h_open[h]);
    int rc = 0;
    if (h_session[h] != session) { dead_calls++; rc = LSFG_NPU_AEE_ECONNREFUSED; }   /* the killed session answers nothing */
    else if (method == LSFG_NPU_MID_EOPEN) rc = pipeline_rc;
    else if (method == LSFG_NPU_MID_FRUN) {
        runs++;
        if (hang_next) {
            hang_next = 0; hanging = 1; pthread_cond_broadcast(&cv);
            const unsigned at = session;
            while (session == at && !release) pthread_cond_wait(&cv, &mu);
            if (session != at) {   /* the kill reaches the hung call late: its handle stays open a while after it */
                pthread_mutex_unlock(&mu);
                const struct timespec late = {0, 500 * 1000000L};
                nanosleep(&late, NULL);
                pthread_mutex_lock(&mu);
            }
            hanging = 0; release = 0;
            rc = LSFG_NPU_AEE_ECONNREFUSED;
        }
    }
    pthread_mutex_unlock(&mu);
    (void)args;
    return rc;
}
static int handle_close(uint64_t h) {
    pthread_mutex_lock(&mu);
    assert(h > 0 && h < (uint64_t)next_h && h_open[h]);
    if (pause_close) {
        pause_close = 0; close_paused = 1; pthread_cond_broadcast(&cv);
        while (!close_go) pthread_cond_wait(&cv, &mu);
        close_paused = 0; close_go = 0;
    }
    h_open[h] = 0; closes++;
    pthread_mutex_unlock(&mu);
    return 0;
}
static int handle_control(uint64_t h, uint32_t req, void *data, uint32_t len) { (void)h; (void)req; (void)data; (void)len; return 0; }
static struct { void *p; int fd; } blocks[MAX_H];
static void *mem_alloc(int heap, uint32_t flags, int size) {
    (void)heap; (void)flags;
    pthread_mutex_lock(&mu);
    const int refuse = fail_alloc;
    fail_alloc = 0;
    if (pause_alloc) {
        pause_alloc = 0; alloc_paused = 1; pthread_cond_broadcast(&cv);
        while (!alloc_go) pthread_cond_wait(&cv, &mu);
        alloc_paused = 0; alloc_go = 0;
    }
    pthread_mutex_unlock(&mu);
    if (refuse) return NULL;
    void *p = aligned_alloc(4096, ((size_t)size + 4095) / 4096 * 4096);
    pthread_mutex_lock(&mu);
    for (int i = 0; i < MAX_H; i++) if (!blocks[i].p) { blocks[i].p = p; blocks[i].fd = open("/dev/null", O_RDONLY | O_CLOEXEC); break; }
    allocs++;
    pthread_mutex_unlock(&mu);
    return p;
}
static void mem_free(void *p) {
    pthread_mutex_lock(&mu);
    for (int i = 0; i < MAX_H; i++) if (blocks[i].p == p) { close(blocks[i].fd); blocks[i].p = NULL; }
    frees++;
    pthread_mutex_unlock(&mu);
    free(p);
}
static int mem_to_fd(void *p) {
    int fd = -1;
    pthread_mutex_lock(&mu);
    for (int i = 0; i < MAX_H; i++) if (blocks[i].p == p) fd = blocks[i].fd;
    pthread_mutex_unlock(&mu);
    return fd;
}
static const lsfg_npu_rpc transport = {"stand-in", session_control, handle_open, handle_invoke, handle_close, handle_control,
                                       mem_alloc, mem_free, mem_to_fd, NULL, NULL};

/* ---- the client's side: the raw protocol ---- */
static int vtcm_waits, vtcm_left;              /* engines that waited for one of the other kind; whose client left then */
static void log_line(void *ctx, const char *line) {
    (void)ctx; fprintf(stderr, "  [serve] %s\n", line);
    pthread_mutex_lock(&mu);
    vtcm_waits += !!strstr(line, "waiting for the engine before");
    vtcm_left += !!strstr(line, "client left while the engine before");
    pthread_mutex_unlock(&mu);
}
static lsfg_npu_local_config config;
static long long ms(void) { struct timespec t; clock_gettime(CLOCK_MONOTONIC, &t); return (long long)t.tv_sec * 1000 + t.tv_nsec / 1000000; }
static void nap(int m) { struct timespec t = {m / 1000, (m % 1000) * 1000000L}; nanosleep(&t, NULL); }
static int answer(int fd, lsfg_npu_msg *r, int timeout_ms) {   /* 1: a message; 0: none in time */
    struct pollfd p = {fd, POLLIN, 0};
    if (poll(&p, 1, timeout_ms) != 1) return 0;
    union { char buf[CMSG_SPACE(2 * sizeof(int))]; struct cmsghdr align; } c;
    struct iovec io = {r, sizeof *r};
    struct msghdr h;
    memset(&h, 0, sizeof h);
    h.msg_iov = &io; h.msg_iovlen = 1; h.msg_control = c.buf; h.msg_controllen = sizeof c.buf;
    if (recvmsg(fd, &h, 0) != (ssize_t)sizeof *r) return 0;
    for (struct cmsghdr *m = CMSG_FIRSTHDR(&h); m; m = CMSG_NXTHDR(&h, m))
        if (m->cmsg_type == SCM_RIGHTS) { int got; memcpy(&got, CMSG_DATA(m), sizeof got); close(got); }
    return 1;
}
static void put(int fd, uint32_t type, uint32_t seq, uint32_t frame) {
    lsfg_npu_msg m;
    memset(&m, 0, sizeof m);
    m.magic = LSFG_NPU_MAGIC; m.version = LSFG_NPU_VERSION; m.type = type; m.seq = seq; m.w = 256; m.h = 256;
    m.plan = LSFG_NPU_PLAN_FULL; m.frame = frame;
    assert(send(fd, &m, sizeof m, MSG_NOSIGNAL) == (ssize_t)sizeof m);
}
/* A connection for a scenario's client. The serving thread of the last scenario's client gives its slot back a little
   after its engine is closed (once its watchdog has finished), so EBUSY is waited out here, for 2 s at most */
static int connect_slot(void) {
    for (int waited = 0;; waited += 10) {
        const int fd = lsfg_npu_local_connect(&config);
        if (fd >= 0 || errno != EBUSY || waited >= 2000) return fd;
        nap(10);
    }
}
static int connect_hello(void) {
    const int fd = connect_slot();
    if (fd < 0) return fd;
    lsfg_npu_msg r;
    put(fd, LSFG_NPU_HELLO, 0, 0);
    assert(answer(fd, &r, 3000) && r.type == LSFG_NPU_READY);
    return fd;
}
static int connect_hello_fails(void) {   /* a client whose HELLO is refused after the open's wait (2 s) */
    const int fd = connect_slot();
    assert(fd >= 0);
    lsfg_npu_msg r;
    const long long t = ms();
    put(fd, LSFG_NPU_HELLO, 0, 0);
    assert(answer(fd, &r, 5000) && r.type == LSFG_NPU_FAIL && ms() - t >= 1900);
    return fd;
}
static uint32_t run(int fd, uint32_t frame, int timeout_ms) {   /* DONE, FAIL or 0 (no answer) */
    lsfg_npu_msg r;
    put(fd, LSFG_NPU_RUN, frame + 1, frame);
    return answer(fd, &r, timeout_ms) ? r.type : 0;
}
static int count(int *v) { pthread_mutex_lock(&mu); const int x = *v; pthread_mutex_unlock(&mu); return x; }
static int settled(void) { pthread_mutex_lock(&mu); const int s = opens == closes && allocs == frees; pthread_mutex_unlock(&mu); return s; }
static int wait_for(int (*f)(void), int timeout_ms) { const long long end = ms() + timeout_ms; while (!f()) { if (ms() > end) return 0; nap(10); } return 1; }
static int is_hanging(void) { return count(&hanging); }
static int killed_once(void) { return count(&kills_asked) == 1; }
static int is_open_paused(void) { return count(&open_paused); }
static int is_close_paused(void) { return count(&close_paused); }
static void close_proceed(void) { pthread_mutex_lock(&mu); close_go = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu); }
static int no_dead_open(void) { pthread_mutex_lock(&mu); const int r = !dead_open_locked(); pthread_mutex_unlock(&mu); return r; }
static void open_proceed(void) { pthread_mutex_lock(&mu); open_go = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu); }
static int is_alloc_paused(void) { return count(&alloc_paused); }
static void alloc_proceed(void) { pthread_mutex_lock(&mu); alloc_go = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu); }
static int is_params_paused(void) { return count(&params_paused); }
static int is_unsigned_paused(void) { return count(&unsigned_paused); }
static void unsigned_proceed(void) { pthread_mutex_lock(&mu); unsigned_go = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu); }
static void params_proceed(void) { pthread_mutex_lock(&mu); params_go = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu); }
enum { WATCH_MS = 200 };   /* the watchdog's tick (LSFG_NPU_LOCAL_WATCH_MS) */

/* Another client's engine is dead after the kill. Its next RUN is refused and closes it, or its next HELLO closes it; the
   HELLO opens it again only once the hung call's handle is closed too */
static void second_client(int hello_first) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    const int b = connect_hello();
    assert(b >= 0 && run(b, 0, 1000) == LSFG_NPU_DONE);
    close(a);
    assert(wait_for(killed_once, 5 * STUCK_MS));
    assert(!lsfg_npu_local_dsp_can_open());   /* QNN waits for the hung call's handle too */
    if (!hello_first) assert(run(b, 1, 1000) == LSFG_NPU_FAIL);
    lsfg_npu_msg r;
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY);
    assert(!is_hanging());   /* (READY came after the hung call's handle was closed) */
    assert(run(b, 2, 1000) == LSFG_NPU_DONE);
    close(b);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0);
}

/* A kill that falls due while another client's engine is being opened waits for that open to return, so no open runs
   across the kill; an open that does not return itself holds the kill off for LSFG_NPU_LOCAL_OPEN_STUCK_MS only. Either
   way the engine from that open is dead, closed by the next RUN and opened again by the HELLO after it */
static void open_during_kill(int open_stuck) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    const int b = connect_slot();
    assert(b >= 0);
    pthread_mutex_lock(&mu); pause_open = 1; pthread_mutex_unlock(&mu);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(is_open_paused, 2000));
    close(a);
    nap(STUCK_MS + 3 * WATCH_MS);
    assert(count(&kills_asked) == 0 && is_hanging());   /* the kill is due and waits for the open */
    if (open_stuck) {
        assert(wait_for(killed_once, OPEN_STUCK_MS + 5 * STUCK_MS));
        assert(wait_for(no_dead_open, 2000));   /* (the stand-in's open then finds no handle from before the kill) */
    }
    open_proceed();
    lsfg_npu_msg r;
    assert(answer(b, &r, 3000));
    if (open_stuck) {
        assert(r.type == LSFG_NPU_FAIL);
    } else {
        assert(r.type == LSFG_NPU_READY || r.type == LSFG_NPU_FAIL);
        assert(wait_for(killed_once, 3 * WATCH_MS));
        if (r.type == LSFG_NPU_READY) assert(run(b, 1, 1000) == LSFG_NPU_FAIL);
    }
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY);
    assert(!is_hanging());
    assert(run(b, 2, 1000) == LSFG_NPU_DONE);
    close(b);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);
}

/* An unresponsive settings probe returns while the same-session watchdog recovers the handle. */
static void probe_that_does_not_return(void) {
    pthread_mutex_lock(&mu);
    kills_asked = 0;
    pause_open = 1;
    pthread_mutex_unlock(&mu);
    lsfg_npu_local_status st;
    assert(lsfg_npu_local_probe(&config, &st) == LSFG_NPU_LOCAL_FAILED);
    assert(st.rc == ETIMEDOUT && is_open_paused());
    assert(lsfg_npu_local_probe(&config, &st) == LSFG_NPU_LOCAL_FAILED && st.rc == EBUSY);
    assert(wait_for(killed_once, OPEN_STUCK_MS + 5 * STUCK_MS));
    open_proceed();
    const long long deadline = ms() + 2000;
    const int calls = count(&open_calls);
    while (lsfg_npu_local_probe(&config, &st) == LSFG_NPU_LOCAL_FAILED && st.rc == EBUSY) {
        assert(ms() < deadline);
        nap(10);
    }
    assert(count(&open_calls) == calls + 1 && wait_for(settled, 2000));
}

/* The server owns the handshake deadline; a client that stops polling cannot leave an open behind. */
static void hello_expires_without_client_polling(void) {
    pthread_mutex_lock(&mu);
    kills_asked = 0; pause_open = 1;
    pthread_mutex_unlock(&mu);
    const int fd = connect_slot();
    assert(fd >= 0);
    put(fd, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(is_open_paused, 2000));
    assert(wait_for(killed_once, LSFG_NPU_HELLO_TIMEOUT_MS + 5 * WATCH_MS));
    lsfg_npu_msg msg;
    assert(recv(fd, &msg, sizeof msg, MSG_DONTWAIT) == 0);
    close(fd);
    open_proceed();
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0);
}

/* A client whose handle was counted before the kill, but whose open had not begun, does not open over the killed
   session's handles: its HELLO fails without reaching the transport's open, and the next HELLO waits for them to close */
static void counted_before_kill(void) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    const int b = connect_slot();
    assert(b >= 0);
    pthread_mutex_lock(&mu); pause_alloc = 1; pthread_mutex_unlock(&mu);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(is_alloc_paused, 2000));   /* (B's handle is counted, its open not begun) */
    const int calls = count(&open_calls);
    close(a);
    assert(wait_for(killed_once, 5 * STUCK_MS));
    assert(!no_dead_open());   /* the hung call's handle from the killed session is still open */
    alloc_proceed();
    lsfg_npu_msg r;
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_FAIL);
    assert(count(&open_calls) == calls);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY);
    assert(no_dead_open() && !is_hanging());
    assert(run(b, 1, 1000) == LSFG_NPU_DONE);
    close(b);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);
}

/* The engine reads its parameter file before the open is marked: a kill during that read is not held off, and the
   open that follows it does not reach the transport while handles from the killed session are open */
static void read_before_kill(void) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    const int b = connect_slot();
    assert(b >= 0);
    pthread_mutex_lock(&mu); pause_params = 1; pthread_mutex_unlock(&mu);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(is_params_paused, 2000));   /* (B's handle is counted, its parameter file not read yet) */
    const int calls = count(&open_calls), sessions = count(&unsigned_calls);
    close(a);
    assert(wait_for(killed_once, 5 * STUCK_MS));   /* (sooner than OPEN_STUCK_MS: no open is under way) */
    assert(!no_dead_open());   /* the hung call's handle from the killed session is still open */
    params_proceed();
    lsfg_npu_msg r;
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_FAIL);
    assert(count(&open_calls) == calls && count(&unsigned_calls) == sessions);   /* nothing reached the transport */
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY);
    assert(no_dead_open() && !is_hanging());
    assert(run(b, 1, 1000) == LSFG_NPU_DONE);
    close(b);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);
}

/* The probe's open is waited for the same way */
static lsfg_npu_local_status probe_st;   /* the last probe's answer (read after its thread is joined) */
static void *probe_thread(void *arg) {
    lsfg_npu_local_probe(&config, &probe_st);
    return arg;
}
/* An open held in the unsigned-domain request past LSFG_NPU_LOCAL_OPEN_STUCK_MS: the kill goes ahead, and the handle's
   open after that request is not made while the killed session's handles are open. probe: the probe's open, not a
   client's */
static void held_before_open(int probe) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    const int b = probe ? -1 : connect_slot();
    pthread_t t = 0;
    pthread_mutex_lock(&mu); pause_unsigned = 1; pthread_mutex_unlock(&mu);
    if (probe) assert(pthread_create(&t, NULL, probe_thread, NULL) == 0);
    else { assert(b >= 0); put(b, LSFG_NPU_HELLO, 0, 0); }
    assert(wait_for(is_unsigned_paused, 2000));   /* (the open is admitted and held before the handle's open) */
    const int calls = count(&open_calls);
    close(a);
    nap(STUCK_MS + 3 * WATCH_MS);
    assert(count(&kills_asked) == 0 && is_hanging());   /* the kill waits for the open under way */
    assert(wait_for(killed_once, OPEN_STUCK_MS + 5 * STUCK_MS));   /* until that open has run its limit */
    assert(!no_dead_open());   /* the hung call's handle from the killed session is still open */
    unsigned_proceed();
    lsfg_npu_msg r;
    if (probe) {
        assert(pthread_join(t, NULL) == 0);
        assert(probe_st.state == LSFG_NPU_LOCAL_FAILED);
    } else {
        assert(answer(b, &r, 3000) && r.type == LSFG_NPU_FAIL);
    }
    assert(count(&open_calls) == calls);   /* no handle's open over the killed session's */
    if (!probe) {
        put(b, LSFG_NPU_HELLO, 0, 0);
        assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY);
        assert(no_dead_open() && !is_hanging());
        assert(run(b, 1, 1000) == LSFG_NPU_DONE);
        close(b);
    }
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);
}

static int open_waits;   /* opens that found another under way and began to wait */
void open_wait_hook(void) { pthread_mutex_lock(&mu); open_waits++; pthread_mutex_unlock(&mu); }   /* (LSFG_NPU_LOCAL_OPEN_WAIT_HOOK) */
static int an_open_waits(void) { return count(&open_waits) > 0; }
static void probe_during_kill(void) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    pthread_mutex_lock(&mu); pause_open = 1; pthread_mutex_unlock(&mu);
    pthread_t t;
    assert(pthread_create(&t, NULL, probe_thread, NULL) == 0);
    assert(wait_for(is_open_paused, 2000));
    close(a);
    nap(STUCK_MS + 3 * WATCH_MS);
    assert(count(&kills_asked) == 0 && is_hanging());
    open_proceed();
    assert(pthread_join(t, NULL) == 0);
    assert(wait_for(killed_once, 5 * STUCK_MS));
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0);
}

/* Two opens at once: the second waits for the first, so the kill always has the open under way to wait for. Then the
   probe either opens after the client's open, before the kill (which waits for it too), or waits for the old handles
   to close, or gives up after its wait: never an open across the kill */
static void two_opens_during_kill(void) {
    pthread_mutex_lock(&mu); kills_asked = 0; pthread_mutex_unlock(&mu);
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    const int b = connect_slot();
    assert(b >= 0);
    pthread_mutex_lock(&mu); pause_open = 1; pthread_mutex_unlock(&mu);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(is_open_paused, 2000));
    const int calls = count(&open_calls), sessions = count(&unsigned_calls);
    pthread_mutex_lock(&mu); open_waits = 0; pthread_mutex_unlock(&mu);
    pthread_t t;
    assert(pthread_create(&t, NULL, probe_thread, NULL) == 0);
    assert(wait_for(an_open_waits, 2000));   /* the probe has found B's open under way and waits for it */
    close(a);
    nap(STUCK_MS + 3 * WATCH_MS);
    assert(count(&kills_asked) == 0 && is_hanging());
    assert(count(&open_calls) == calls && count(&unsigned_calls) == sessions);   /* the probe waits, outside the transport */
    open_proceed();
    lsfg_npu_msg r;
    assert(answer(b, &r, 3000) && (r.type == LSFG_NPU_READY || r.type == LSFG_NPU_FAIL));
    assert(wait_for(killed_once, 3 * WATCH_MS));
    if (r.type == LSFG_NPU_READY) assert(run(b, 1, 1000) == LSFG_NPU_FAIL);
    assert(pthread_join(t, NULL) == 0);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY);
    assert(run(b, 2, 1000) == LSFG_NPU_DONE);
    close(b);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);
}

static int none_unlimited(void) { return lsfg_npu_local_unlimited() == 0; }

static int waits_for_vtcm(void) { return count(&vtcm_waits); }
static int left_the_wait(void) { return count(&vtcm_left); }
enum { STAYS, LEAVES_FIRST, LEAVES_AS_IT_CLOSES };
/* An engine is only opened once the one before it, with the other VTCM limit, has closed; and not at all for a client
   that has left by then */
static void other_limit(int before, int after, int leaves) {
    assert(wait_for(settled, 2000) && wait_for(none_unlimited, 2000));
    config.vtcm_bytes = before;
    const int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    assert(lsfg_npu_local_unlimited() == !before);
    pthread_mutex_lock(&mu); pause_close = 1; vtcm_waits = vtcm_left = 0; const int opened = open_calls; pthread_mutex_unlock(&mu);
    close(a);
    assert(wait_for(is_close_paused, 2000));
    config.vtcm_bytes = after;
    const int b = connect_slot();
    assert(b >= 0 && lsfg_npu_local_unlimited() == 1);
    put(b, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(waits_for_vtcm, 2000));
    lsfg_npu_msg r;
    assert(!answer(b, &r, 50) && count(&open_calls) == opened);
    if (leaves) {
        close(b);
        if (leaves == LEAVES_FIRST) assert(wait_for(left_the_wait, 2000));
        close_proceed();
        assert(wait_for(left_the_wait, 2000) && wait_for(settled, 2000) && wait_for(none_unlimited, 2000) && count(&open_calls) == opened);
    } else {
        close_proceed();
        assert(answer(b, &r, 3000) && r.type == LSFG_NPU_READY && count(&open_calls) > opened);
        if (after) assert(wait_for(none_unlimited, 2000));
        assert(run(b, 0, 1000) == LSFG_NPU_DONE);
        close(b);
    }
    assert(wait_for(settled, 2000));
    config.vtcm_bytes = 0;
}

static int is_kill_paused(void) { return count(&kill_paused); }
static int can_open(void) { return lsfg_npu_local_dsp_can_open(); }
static unsigned qnn_session;
static int qnn_kill(void) { return lsfg_npu_local_kill_stuck_session(qnn_session) == 1; }
static void *qnn_kill_thread(void *arg) { assert(wait_for(qnn_kill, 2000)); return arg; }

/* The scaling filter's own stuck call, in the same DSP session: it is ended only once no engine is open that the kill
   would take along. Whoever draws never waits for a kill */
static void filter_kill(void) {
    pthread_mutex_lock(&mu); kill_rc = 0; kills_asked = 0; pthread_mutex_unlock(&mu);
    int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    qnn_session = lsfg_npu_local_dsp_generation();
    assert(lsfg_npu_local_kill_stuck_session(qnn_session) == 0 && count(&kills_asked) == 0);
    assert(run(a, 1, 1000) == LSFG_NPU_DONE);
    close(a);
    assert(wait_for(settled, 2000) && wait_for(can_open, 2000));

    pthread_mutex_lock(&mu); pause_kill = 1; pthread_mutex_unlock(&mu);
    pthread_t killer;
    assert(!pthread_create(&killer, NULL, qnn_kill_thread, NULL) && wait_for(is_kill_paused, 3000));
    const long long asked = ms();
    assert(!lsfg_npu_local_dsp_can_open() && lsfg_npu_local_dsp_kill_pending());
    assert(lsfg_npu_local_dsp_generation() == qnn_session && ms() - asked < 1000);
    pthread_mutex_lock(&mu); kill_go = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu);
    assert(!pthread_join(killer, NULL) && lsfg_npu_local_dsp_generation() != qnn_session);
    assert(count(&kills_asked) == 1 && kill_domain == LSFG_NPU_RPC_CDSP && wait_for(can_open, 2000));
    assert(qnn_kill() && count(&kills_asked) == 1);   /* already killed: the new session is left alone */

    /* its graph being closed holds an open and a kill up, but not for good */
    qnn_session = lsfg_npu_local_dsp_generation();
    lsfg_npu_local_dsp_cleanup_begin();
    assert(!lsfg_npu_local_dsp_can_open() && lsfg_npu_local_kill_stuck_session(qnn_session) == 0);
    a = connect_slot();
    assert(a >= 0);
    put(a, LSFG_NPU_HELLO, 0, 0);
    lsfg_npu_msg r;
    assert(!answer(a, &r, STUCK_MS / 3));
    assert(answer(a, &r, 3000) && r.type == LSFG_NPU_READY && run(a, 0, 1000) == LSFG_NPU_DONE);
    lsfg_npu_local_dsp_cleanup_end();
    close(a);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    lsfg_npu_local_config_init(&config);
    config.params_dir = argv[1];
    config.rpc = &transport;
    config.log = log_line;

    const struct { int session, pipeline, ready; } cases[] = {
        {0, 0x7f02, LSFG_NPU_READY_FLOW_MEMORY}, {0, 0x7f04, -1}, {0x7f02, 0, -1},
    };
    for (size_t i = 0; i < sizeof cases / sizeof cases[0]; i++) {
        pthread_mutex_lock(&mu);
        pipeline_rc = cases[i].pipeline;
        unsigned_rc = cases[i].session;
        pthread_mutex_unlock(&mu);
        lsfg_npu *n = lsfg_npu_open_fd(connect_slot(), 256, 256);
        assert(n);
        const long long end = ms() + 3000;
        int ready;
        while (!(ready = lsfg_npu_ready(n)) && ms() < end) nap(5);
        assert(ready == cases[i].ready);
        uint32_t w, h;
        lsfg_npu_offer(n, &w, &h);
        assert(!w && !h);
        lsfg_npu_close(n);
        assert(wait_for(settled, 2000));
    }
    pthread_mutex_lock(&mu); unsigned_rc = pipeline_rc = 0; pthread_mutex_unlock(&mu);

    /* an ordinary client: the engine opened at HELLO, closed when the client leaves */
    assert(wait_for(none_unlimited, 2000));
    int a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE && run(a, 1, 1000) == LSFG_NPU_DONE);
    assert(lsfg_npu_local_unlimited() == 1);
    close(a);
    assert(wait_for(settled, 2000) && count(&kills_asked) == 0);
    assert(wait_for(none_unlimited, 2000));
    other_limit(0, LSFG_NPU_ENGINE_VTCM_NEED, STAYS);
    other_limit(LSFG_NPU_ENGINE_VTCM_NEED, 0, STAYS);
    other_limit(0, LSFG_NPU_ENGINE_VTCM_NEED, LEAVES_FIRST);
    for (int i = 0; i < 5; i++) other_limit(0, LSFG_NPU_ENGINE_VTCM_NEED, LEAVES_AS_IT_CLOSES);
    /* a HELLO that fails before the engine's open leaves no open under way behind it */
    a = connect_slot();
    assert(a >= 0);
    lsfg_npu_msg r;
    pthread_mutex_lock(&mu); fail_alloc = 1; pthread_mutex_unlock(&mu);
    put(a, LSFG_NPU_HELLO, 0, 0);
    assert(answer(a, &r, 3000) && r.type == LSFG_NPU_FAIL);
    put(a, LSFG_NPU_HELLO, 0, 0);
    assert(answer(a, &r, 1000) && r.type == LSFG_NPU_READY);
    close(a);
    assert(wait_for(settled, 2000));
    /* opens go one at a time: a HELLO while another client's open has not returned fails after its wait */
    a = connect_slot();
    assert(a >= 0);
    pthread_mutex_lock(&mu); pause_open = 1; pthread_mutex_unlock(&mu);
    put(a, LSFG_NPU_HELLO, 0, 0);
    assert(wait_for(is_open_paused, 2000));
    int c = connect_hello_fails();
    open_proceed();
    assert(answer(a, &r, 3000) && r.type == LSFG_NPU_READY);
    put(c, LSFG_NPU_HELLO, 0, 0);
    assert(answer(c, &r, 3000) && r.type == LSFG_NPU_READY);
    assert(run(a, 0, 1000) == LSFG_NPU_DONE && run(c, 0, 1000) == LSFG_NPU_DONE);
    close(a); close(c);
    assert(wait_for(settled, 2000) && count(&kills_asked) == 0);
    /* a probe refused by the compute DSP leaves no open under way behind it */
    pthread_mutex_lock(&mu); unsigned_rc = LSFG_NPU_AEE_EUNSUPPORTED; pthread_mutex_unlock(&mu);
    lsfg_npu_local_status st;
    assert(lsfg_npu_local_probe(&config, &st) == LSFG_NPU_LOCAL_NO_DSP);
    pthread_mutex_lock(&mu); unsigned_rc = 0; pthread_mutex_unlock(&mu);
    a = connect_slot();
    assert(a >= 0);
    put(a, LSFG_NPU_HELLO, 0, 0);
    assert(answer(a, &r, 1000) && r.type == LSFG_NPU_READY);
    close(a);
    assert(wait_for(settled, 2000));

    /* a frame call that hangs: no kill while its client waits, even past the limit; one kill once it has gone */
    a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 3 * STUCK_MS) == 0 && wait_for(is_hanging, 2000));
    assert(count(&kills_asked) == 0);
    const long long left = ms();
    close(a);
    assert(wait_for(killed_once, 5 * STUCK_MS) && kill_domain == LSFG_NPU_RPC_CDSP);
    assert(wait_for(settled, 2000));   /* the call returned: engine closed, block freed */
    fprintf(stderr, "killed and closed %lld ms after the client left\n", ms() - left);
    /* and a new client is served by a new session */
    a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE && run(a, 1, 1000) == LSFG_NPU_DONE);
    close(a);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0 && count(&kills_asked) == 1);

    second_client(0);
    second_client(1);
    open_during_kill(0);
    open_during_kill(1);
    probe_that_does_not_return();
    hello_expires_without_client_polling();
    counted_before_kill();
    read_before_kill();
    held_before_open(0);
    held_before_open(1);
    probe_during_kill();
    two_opens_during_kill();

    /* a kill that is refused changes nothing: the hung call keeps its thread, a second client is served, a third is not */
    pthread_mutex_lock(&mu); kills_asked = 0; kill_rc = LSFG_NPU_AEE_EUNSUPPORTED; pthread_mutex_unlock(&mu);
    a = connect_hello();
    assert(a >= 0 && run(a, 0, 1000) == LSFG_NPU_DONE);
    pthread_mutex_lock(&mu); hang_next = 1; pthread_mutex_unlock(&mu);
    assert(run(a, 1, 100) == 0 && wait_for(is_hanging, 2000));
    close(a);
    assert(wait_for(killed_once, 5 * STUCK_MS));
    nap(3 * STUCK_MS);
    assert(is_hanging() && count(&kills_asked) == 1);
    const int b = connect_hello();
    assert(b >= 0 && run(b, 0, 1000) == LSFG_NPU_DONE);
    assert(lsfg_npu_local_connect(&config) < 0 && errno == EBUSY);
    close(b);
    pthread_mutex_lock(&mu); release = 1; pthread_cond_broadcast(&cv); pthread_mutex_unlock(&mu);
    assert(wait_for(settled, 2000) && count(&opened_over_dead) == 0);

    filter_kill();
    puts("PASS");
    return 0;
}
'''


def params_file(w, h):
    """A TFP2 parameter file with the protocol's level sizes for w x h and no records (the stand-in never reads it)."""
    def lvl(v, level):
        return max(v >> level, 1)
    ow = [((lvl(w, level) + 1) // 2 + 1) // 2 for level in range(7)]
    oh = [((lvl(h, level) + 1) // 2 + 1) // 2 for level in range(7)]
    sizes = []
    for level in range(7):
        sizes += [ow[level], oh[level]]
    for k in range(6):
        sizes += [lvl(ow[0], k), lvl(oh[0], k)]
    return b'TFP2' + struct.pack('<5I', 2, w, h, 7, 0) + struct.pack('<26i', *sizes)


@unittest.skipUnless(sys.platform.startswith('linux'), 'needs a Linux host compiler')
class LsfgNpuStuckCallTest(unittest.TestCase):
    def test_a_call_that_does_not_return_is_killed_once_its_client_has_gone(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            self.skipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-stuck-') as tmp:
            folder = Path(tmp)
            (folder / 'stuck.c').write_text(HARNESS)
            (folder / 'params').mkdir()
            (folder / 'params/frame_params_256x256.bin').write_bytes(params_file(256, 256))
            build = subprocess.run([compiler, '-std=gnu11', '-Wall', '-Wextra', '-Wno-unused-parameter', '-I', str(NPU),
                                    f'-DLSFG_NPU_LOCAL_STUCK_MS={STUCK_MS}', f'-DSTUCK_MS={STUCK_MS}',
                                    f'-DLSFG_NPU_LOCAL_OPEN_STUCK_MS={OPEN_STUCK_MS}', f'-DOPEN_STUCK_MS={OPEN_STUCK_MS}',
                                    '-DLSFG_NPU_LOCAL_OPEN_WAIT_HOOK=open_wait_hook',
                                    f'-DLSFG_NPU_LOCAL_PROBE_TIMEOUT_MS={OPEN_STUCK_MS + 4 * STUCK_MS}',
                                    f'-DLSFG_NPU_HELLO_TIMEOUT_MS={HELLO_TIMEOUT_MS}',
                                    str(folder / 'stuck.c')] + [str(NPU / name) for name in SOURCES] +
                                   ['-o', str(folder / 'stuck'), '-pthread', '-ldl', '-lm'],
                                   capture_output=True, text=True)
            self.assertEqual(0, build.returncode, build.stderr)
            run = subprocess.run([str(folder / 'stuck'), str(folder / 'params')], capture_output=True, text=True,
                                 timeout=60)
            self.assertEqual(0, run.returncode, run.stdout + run.stderr)
            self.assertEqual('PASS', run.stdout.strip())


if __name__ == '__main__':
    unittest.main()
