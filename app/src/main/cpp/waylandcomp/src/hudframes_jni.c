#include <android/native_window_jni.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>

#include "hudframes.h"

enum { CAPACITY = 1024 };
struct hud_reader {
    struct hud_frames *frames;
    int64_t frametimes[CAPACITY];
    int64_t times[CAPACITY];
};

JNIEXPORT jlong JNICALL
Java_com_droiddeck_launcher_hud_HudFrames_nativeOpen(JNIEnv *env, jclass clazz, jstring path) {
    (void)clazz;
    const char *p = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
    if (!p) return 0;
    struct hud_frames *h = hud_frames_open(p);
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (!h) return 0;
    struct hud_reader *reader = malloc(sizeof(*reader));
    if (!reader) {
        hud_frames_close(h);
        return 0;
    }
    reader->frames = h;
    return (jlong)(intptr_t)reader;
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_hud_HudFrames_nativeClose(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    struct hud_reader *reader = (struct hud_reader *)(intptr_t)handle;
    if (!reader) return;
    hud_frames_close(reader->frames);
    free(reader);
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_hud_HudFrames_nativePoll(JNIEnv *env, jclass clazz, jlong handle,
                                                     jlongArray frametimes, jlongArray times) {
    (void)clazz;
    struct hud_reader *reader = (struct hud_reader *)(intptr_t)handle;
    if (!reader || !frametimes || !times) return -1;
    jsize max = (*env)->GetArrayLength(env, frametimes);
    jsize max2 = (*env)->GetArrayLength(env, times);
    if (max2 < max) max = max2;
    if (max <= 0) return -1;
    if (max > CAPACITY) max = CAPACITY;
    int n = hud_frames_poll(reader->frames, reader->frametimes, reader->times, max);
    if (n > 0) {
        (*env)->SetLongArrayRegion(env, frametimes, 0, n, (const jlong *)reader->frametimes);
        (*env)->SetLongArrayRegion(env, times, 0, n, (const jlong *)reader->times);
    }
    return n;
}

JNIEXPORT jstring JNICALL
Java_com_droiddeck_launcher_hud_HudFrames_nativeInfo(JNIEnv *env, jclass clazz, jlong handle, jintArray info) {
    (void)clazz;
    const struct hud_reader *reader = (const struct hud_reader *)(intptr_t)handle;
    if (!reader || !info || (*env)->GetArrayLength(env, info) < 5) return NULL;
    int32_t values[5];
    char engine[41];
    if (!hud_frames_info(reader->frames, values, engine, sizeof(engine))) return NULL;
    (*env)->SetIntArrayRegion(env, info, 0, 5, (const jint *)values);
    return (*env)->NewStringUTF(env, engine);
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_hud_HudFrames_nativeSetBuffers(JNIEnv *env, jclass clazz, jobject surface,
                                                           jint width, jint height, jint transform) {
    (void)clazz;
    ANativeWindow *window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    if (!window) return JNI_FALSE;
    int ok = ANativeWindow_setBuffersGeometry(window, width, height, WINDOW_FORMAT_RGBA_8888) == 0 &&
             ANativeWindow_setBuffersTransform(window, transform) == 0;
    ANativeWindow_release(window);
    return ok ? JNI_TRUE : JNI_FALSE;
}
