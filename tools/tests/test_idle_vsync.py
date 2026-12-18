import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "app/src/main/cpp/waylandcomp/src/vsync_jni.c"

STUBS = r'''
#define _GNU_SOURCE
#include <assert.h>
#include <pthread.h>
#include <stdint.h>
#include <stdatomic.h>
#include <time.h>
#define JNIEXPORT
#define JNICALL
#define JNI_FALSE 0
#define JNI_TRUE 1
typedef int jboolean, JNIEnv, jclass, AChoreographer, AChoreographerFrameCallbackData;
static int source, frames;
static atomic_int posts;
static void *posted;
static AChoreographer *AChoreographer_getInstance(void) { return &source; }
static void AChoreographer_postVsyncCallback(AChoreographer *c,
        void (*fn)(const AChoreographerFrameCallbackData *, void *), void *token) {
    assert(c == &source && fn);
    posted = token;
    posts++;
}
#define AChoreographerFrameCallbackData_getFrameTimelinesLength(d) 1
#define AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(d) 0
#define AChoreographerFrameCallbackData_getFrameTimeNanos(d) 0
#define AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(d,i) ((i) * 8333333LL)
#define AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(d,i) 0
#define sc_layer_frame_timeline(a,b,c) ((void)0)
void droiddeck_wayland_vsync(int64_t t) { frames++; }
'''

CHECKS = r'''
#define start() Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeStartVsync(NULL, 0)
#define stop() Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeStopVsync(NULL, 0)
static void quiet(void) {
    for (int i = 0; i < IDLE_TICKS; ++i) droiddeck_vsync_idle_tick();
}
static pthread_barrier_t gate;
static void *wake_loop(void *arg) {
    for (int i = 0; i < 5000; ++i) {
        pthread_barrier_wait(&gate);
        droiddeck_vsync_wake();
        pthread_barrier_wait(&gate);
    }
    return NULL;
}
int main(void) {
    assert(start() && posts == 1);
    void *first = posted;
    quiet();
    on_vsync(NULL, first);
    assert(frames == 0 && posts == 1);
    assert(droiddeck_vsync_wake());
    assert(!droiddeck_vsync_wake() && posts == 2);
    on_vsync(NULL, first);
    assert(frames == 1 && posts == 3);
    quiet();
    on_vsync(NULL, first);
    stop();
    assert(!droiddeck_vsync_wake() && posts == 3);
    assert(start() && posts == 4);
    on_vsync(NULL, first);
    assert(frames == 1 && posts == 4);
    void *second = posted;
    pthread_t waker;
    assert(!pthread_barrier_init(&gate, NULL, 2));
    assert(!pthread_create(&waker, NULL, wake_loop, NULL));
    for (int i = 0; i < 5000; ++i) {
        quiet();
        int before = posts;
        pthread_barrier_wait(&gate);
        on_vsync(NULL, second);
        pthread_barrier_wait(&gate);
        assert(posts == before + 1 && posted == second);
    }
    pthread_join(waker, NULL);
    stop();
}
'''


@unittest.skipUnless(sys.platform.startswith("linux"), "requires pthread barriers")
class IdleVsyncTest(unittest.TestCase):
    def test_wake_racing_the_last_tick_posts_exactly_one_callback(self):
        compiler = shutil.which(os.environ.get("CC", "cc"))
        if not compiler:
            self.skipTest("C compiler unavailable")
        source = SOURCE.read_text()
        code = source[source.index("extern void droiddeck_wayland_vsync"):]
        with tempfile.TemporaryDirectory() as tmp:
            harness = Path(tmp) / "vsync.c"
            harness.write_text(STUBS + code.replace("__builtin_available(android 33, *)", "1") + CHECKS)
            binary = Path(tmp) / "vsync"
            subprocess.run([compiler, "-std=c11", "-O2", "-pthread", str(harness), "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)
