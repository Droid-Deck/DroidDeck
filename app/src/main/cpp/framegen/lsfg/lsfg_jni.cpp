
#include "lsfg_dll.h"
#include "lsfg_npu_host.hpp"
#include "npu/lsfg_npu_rpc.h"

#include <jni.h>
#include <string>

namespace {

std::string toStdString(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeValidateDll(JNIEnv* env, jclass, jstring dllPath) {
    return (jint)lsfg::validateDll(toStdString(env, dllPath));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeBuildCache(JNIEnv* env, jclass, jstring dllPath,
                                                        jstring cachePath, jboolean preferFp16) {
    return (jint)lsfg::buildCache(toStdString(env, dllPath), toStdString(env, cachePath),
                                  preferFp16 == JNI_TRUE);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeCacheVariant(JNIEnv* env, jclass, jstring cachePath) {
    lsfg::Variant variant = lsfg::Variant::None;
    if (lsfg::cacheVariant(toStdString(env, cachePath), variant) != lsfg::DllStatus::Ok)
        return (jint)lsfg::Variant::None;
    return (jint)variant;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeCacheHasLsfg4(JNIEnv* env, jclass, jstring cachePath) {
    return lsfg::cacheHasLsfg4(toStdString(env, cachePath)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeStatusName(JNIEnv* env, jclass, jint status) {
    return env->NewStringUTF(lsfg::statusName((lsfg::DllStatus)status));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeVariantName(JNIEnv* env, jclass, jint variant) {
    return env->NewStringUTF(lsfg::variantName((lsfg::Variant)variant));
}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeDspArch(JNIEnv*, jclass) {
    return (jint)lsfg_npu_rpc_dsp_arch(lsfg_npu_rpc_get(nullptr, 0));
}

extern "C" JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeNpuGameChanged(JNIEnv*, jclass) {
    lsfg::NpuHost::gameChanged();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_gpu_LsfgNative_nativeNpuStatus(JNIEnv* env, jclass, jstring dspDir,
                                                       jstring paramsDir, jobjectArray detail, jint liveFlow) {
    char reason[192];
    const int state = lsfg::NpuHost::probe(toStdString(env, dspDir).c_str(), toStdString(env, paramsDir).c_str(), reason,
                                           sizeof reason, liveFlow);
    if (detail && env->GetArrayLength(detail) > 0) {
        if (jstring text = env->NewStringUTF(reason)) env->SetObjectArrayElement(detail, 0, text);
    }
    return (jint)state;
}
