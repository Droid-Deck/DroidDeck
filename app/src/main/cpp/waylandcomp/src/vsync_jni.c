#define __ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ 1
#include <android/choreographer.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <time.h>
#include "sc_layer.h"
#include "vsync_idle.h"

extern void droiddeck_wayland_vsync(int64_t frame_time_ns);

// Android does not provide cancellation for a posted native vsync callback.
static atomic_uintptr_t generation;
enum { IDLE_TICKS = 60 };
static atomic_uint quiet_ticks;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static AChoreographer *parked;

static void on_vsync(const AChoreographerFrameCallbackData *data, void *token);

void droiddeck_vsync_idle_tick(void) {
    if (atomic_load(&quiet_ticks) < IDLE_TICKS) atomic_fetch_add(&quiet_ticks, 1);
}

int droiddeck_vsync_wake(void) {
    if (atomic_exchange(&quiet_ticks, 0) < IDLE_TICKS) return 0;
    int resumed = 0;
    if (__builtin_available(android 33, *)) {
        pthread_mutex_lock(&lock);
        if (parked) {
            AChoreographer_postVsyncCallback(parked, on_vsync, (void *)atomic_load(&generation));
            parked = NULL;
            resumed = 1;
        }
        pthread_mutex_unlock(&lock);
    }
    return resumed;
}

static void on_vsync(const AChoreographerFrameCallbackData *data, void *token) {
    if ((uintptr_t)token != atomic_load(&generation)) return;
    if (__builtin_available(android 33, *)) {
        if (atomic_load(&quiet_ticks) >= IDLE_TICKS) {
            pthread_mutex_lock(&lock);
            if ((uintptr_t)token == atomic_load(&generation) && atomic_load(&quiet_ticks) >= IDLE_TICKS) {
                parked = AChoreographer_getInstance();
                pthread_mutex_unlock(&lock);
                return;
            }
            pthread_mutex_unlock(&lock);
        }
        const size_t count = AChoreographerFrameCallbackData_getFrameTimelinesLength(data);
        const size_t index = AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(data);
        const int64_t period = count > 1 ?
            AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(data, 1) -
            AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(data, 0) : 0;
        int64_t frame = AChoreographerFrameCallbackData_getFrameTimeNanos(data);
        // Match Java Choreographer.doFrame when a stalled looper misses whole refreshes.
        struct timespec ts;
        if (period > 0 && frame > 0 && clock_gettime(CLOCK_MONOTONIC, &ts) == 0) {
            const int64_t now = (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
            const int64_t late = now - frame;
            if (late >= period) frame = now - late % period;
        }
        sc_layer_frame_timeline(
            AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(data, index),
            AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(data, index), period);
        droiddeck_wayland_vsync(frame);
        AChoreographer_postVsyncCallback(AChoreographer_getInstance(), on_vsync, token);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeStartVsync(JNIEnv *env, jclass clazz) {
    if (__builtin_available(android 33, *)) {
        AChoreographer *choreographer = AChoreographer_getInstance();
        if (!choreographer) return JNI_FALSE;
        pthread_mutex_lock(&lock);
        parked = NULL;
        atomic_store(&quiet_ticks, 0);
        uintptr_t token = atomic_fetch_add(&generation, 1) + 1;
        pthread_mutex_unlock(&lock);
        AChoreographer_postVsyncCallback(choreographer, on_vsync, (void *)token);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeStopVsync(JNIEnv *env, jclass clazz) {
    pthread_mutex_lock(&lock);
    parked = NULL;
    atomic_fetch_add(&generation, 1);
    pthread_mutex_unlock(&lock);
}
