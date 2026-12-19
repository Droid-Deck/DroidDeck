#include <jni.h>
#include <dlfcn.h>
#include "hexen_motion.h"

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_HexenService_stabilize(JNIEnv *env, jobject self,
        jobject layer, jobject guide, jobject old, jobject history, jobject next,
        jint w, jint h, jboolean split, jboolean warm) {
    if (w < 1 || h < 1 || w > 320 || h > 320) return;
    jobject inputs[] = {layer, guide, old, history, next};
    void *ptr[5];
    for (int i=0; i<5; i++) {
        if ((*env)->GetDirectBufferCapacity(env, inputs[i]) != w*h*(i<3 ? 4 : 8)) return;
        ptr[i] = (*env)->GetDirectBufferAddress(env, inputs[i]);
        if (!ptr[i]) return;
    }
    hex_stabilize(ptr[0], ptr[1], ptr[2], warm ? ptr[3] : NULL, ptr[4], w, h, split);
}

// The SHA-pinned v1 bridge exports the upstream C++ entry point as
// int hexen_bench(int, char **). Keep that dependency out of the APK link.
JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_HexenCompiler_compile(JNIEnv *env, jobject self,
                                                  jstring bridge, jstring model) {
    const char *file = (*env)->GetStringUTFChars(env, bridge, NULL);
    if (!file) return -1;
    void *lib = dlopen(file, RTLD_NOW | RTLD_NOLOAD);
    (*env)->ReleaseStringUTFChars(env, bridge, file);
    if (!lib) return -2;
    int (*entry)(int, char **) = dlsym(lib, "_Z11hexen_benchiPPc");
    int result = -3;
    if (entry) {
        const char *dir = (*env)->GetStringUTFChars(env, model, NULL);
        if (dir) {
            char *args[] = {"hexen", (char *)dir, "--compile-multi", NULL};
            result = entry(3, args);
            (*env)->ReleaseStringUTFChars(env, model, dir);
        }
    }
    dlclose(lib);
    return result;
}
