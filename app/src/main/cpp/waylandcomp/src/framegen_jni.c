#include <jni.h>
#include "framegen_bridge.h"

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetFrameGenEngine(JNIEnv *env, jclass clazz, jint kind) {
    (void)env; (void)clazz;
    vkp_framegen_set_engine((int)kind);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetFrameGenArmed(JNIEnv *env, jclass clazz,
                                                                        jboolean armed, jint multiplier, jint targetFps) {
    (void)env; (void)clazz;
    vkp_framegen_set_armed(armed ? 1 : 0, (int)multiplier, (int)targetFps);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetFrameGenPacer(JNIEnv *env, jclass clazz, jboolean on) {
    (void)env; (void)clazz;
    vkp_framegen_set_pacer(on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetLsfgCachePath(JNIEnv *env, jclass clazz, jstring path) {
    (void)clazz;
    if (!path) { vkp_framegen_set_lsfg_cache_path(NULL); return; }
    const char *c = (*env)->GetStringUTFChars(env, path, NULL);
    vkp_framegen_set_lsfg_cache_path(c);
    if (c) (*env)->ReleaseStringUTFChars(env, path, c);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetLsfgNpu(JNIEnv *env, jclass clazz, jboolean on,
                                                                   jstring dspDir, jstring paramsDir) {
    (void)clazz;
    const char *dsp = NULL, *params = NULL;
    if (dspDir && !(dsp = (*env)->GetStringUTFChars(env, dspDir, NULL))) return;
    if (paramsDir && !(params = (*env)->GetStringUTFChars(env, paramsDir, NULL))) {
        if (dsp) (*env)->ReleaseStringUTFChars(env, dspDir, dsp);
        return;
    }
    vkp_framegen_set_lsfg_npu(on && dsp && params, dsp, params);
    if (dsp) (*env)->ReleaseStringUTFChars(env, dspDir, dsp);
    if (params) (*env)->ReleaseStringUTFChars(env, paramsDir, params);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetNpuFg(JNIEnv *env, jclass clazz,
                                                                   jstring dataDir, jstring graphPath, jstring arch,
                                                                   jboolean systemRuntime) {
    (void)clazz;
    const char *dir = NULL, *graph = NULL, *archs = NULL;
    if (dataDir && !(dir = (*env)->GetStringUTFChars(env, dataDir, NULL))) return;
    if (graphPath && !(graph = (*env)->GetStringUTFChars(env, graphPath, NULL))) {
        if (dir) (*env)->ReleaseStringUTFChars(env, dataDir, dir);
        return;
    }
    if (arch && !(archs = (*env)->GetStringUTFChars(env, arch, NULL))) {
        if (dir) (*env)->ReleaseStringUTFChars(env, dataDir, dir);
        if (graph) (*env)->ReleaseStringUTFChars(env, graphPath, graph);
        return;
    }
    vkp_framegen_set_npu_fg(dir, graph, archs, systemRuntime ? 1 : 0);
    if (dir) (*env)->ReleaseStringUTFChars(env, dataDir, dir);
    if (graph) (*env)->ReleaseStringUTFChars(env, graphPath, graph);
    if (archs) (*env)->ReleaseStringUTFChars(env, arch, archs);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetLsfgNpuHudHold(JNIEnv *env, jclass clazz,
                                                                               jboolean on) {
    (void)env; (void)clazz;
    vkp_framegen_set_lsfg_npu_hud_hold(on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetFrameGenTuning(JNIEnv *env, jclass clazz,
                                                                         jfloat flowScale, jfloat refreshHz) {
    (void)env; (void)clazz;
    vkp_framegen_set_tuning((float)flowScale, (float)refreshHz);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetDdFgTuning(JNIEnv *env, jclass clazz,
                                                                      jint model, jint perfPreset) {
    (void)env; (void)clazz;
    vkp_framegen_set_ddfg_tuning((int)model, (int)perfPreset);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetLsfgModel(JNIEnv *env, jclass clazz,
                                                                     jint model) {
    (void)env; (void)clazz;
    vkp_framegen_set_lsfg_model((int)model);
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeFrameGenProblem(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return (jint)vkp_framegen_problem();
}

JNIEXPORT jstring JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeFrameGenCapsReason(JNIEnv *env, jclass clazz) {
    (void)clazz;
    const char *r = vkp_framegen_caps_reason();
    return (*env)->NewStringUTF(env, r ? r : "");
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeFrameGenActive(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return vkp_framegen_active() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeFrameGenStats(JNIEnv *env, jclass clazz) {
    (void)clazz;
    float st[6] = {0.f, 0.f, 0.f, 0.f, -1.f, -1.f};
    vkp_framegen_stats(st);
    jfloatArray arr = (*env)->NewFloatArray(env, 6);
    if (arr) (*env)->SetFloatArrayRegion(env, arr, 0, 6, st);
    return arr;
}
