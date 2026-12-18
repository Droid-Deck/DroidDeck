#define __ANDROID_UNAVAILABLE_SYMBOLS_ARE_WEAK__ 1
#include <android/choreographer.h>
#include <jni.h>
#include <stdatomic.h>
#include "sc_layer.h"

extern void droiddeck_wayland_vsync(int64_t frame_time_ns);

// Android does not provide cancellation for a posted native vsync callback.
static atomic_uintptr_t generation;

static void on_vsync(const AChoreographerFrameCallbackData *data, void *token) {
    if ((uintptr_t)token != atomic_load(&generation)) return;
    if (__builtin_available(android 33, *)) {
        const size_t count = AChoreographerFrameCallbackData_getFrameTimelinesLength(data);
        const size_t index = AChoreographerFrameCallbackData_getPreferredFrameTimelineIndex(data);
        const int64_t period = count > 1 ?
            AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(data, 1) -
            AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(data, 0) : 0;
        sc_layer_frame_timeline(
            AChoreographerFrameCallbackData_getFrameTimelineExpectedPresentationTimeNanos(data, index),
            AChoreographerFrameCallbackData_getFrameTimelineDeadlineNanos(data, index), period);
        droiddeck_wayland_vsync(AChoreographerFrameCallbackData_getFrameTimeNanos(data));
        AChoreographer_postVsyncCallback(AChoreographer_getInstance(), on_vsync, token);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeStartVsync(JNIEnv *env, jclass clazz) {
    if (__builtin_available(android 33, *)) {
        AChoreographer *choreographer = AChoreographer_getInstance();
        if (!choreographer) return JNI_FALSE;
        uintptr_t token = atomic_fetch_add(&generation, 1) + 1;
        AChoreographer_postVsyncCallback(choreographer, on_vsync, (void *)token);
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeStopVsync(JNIEnv *env, jclass clazz) {
    atomic_fetch_add(&generation, 1);
}
