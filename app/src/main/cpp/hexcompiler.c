#include <jni.h>
#include <dlfcn.h>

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
