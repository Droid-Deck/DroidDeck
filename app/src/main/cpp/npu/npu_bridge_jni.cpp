#include <jni.h>
#include <cerrno>

#ifdef DD_HAVE_VELA_NPU
#include "fsr4npud_lib.h"

#include <iterator>
#include <string>
#endif

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_npu_NpuUpscalerService_nativeRun(
        JNIEnv* env, jobject, jstring graphs_dir, jstring graphs, jstring power) {
#ifdef DD_HAVE_VELA_NPU
    const char* graph_path = env->GetStringUTFChars(graphs_dir, nullptr);
    if (!graph_path) return -1;
    std::string graph_dir(graph_path);
    env->ReleaseStringUTFChars(graphs_dir, graph_path);

    const char* graph_names = env->GetStringUTFChars(graphs, nullptr);
    if (!graph_names) return -1;
    std::string graph_list(graph_names);
    env->ReleaseStringUTFChars(graphs, graph_names);

    const char* preset_name = env->GetStringUTFChars(power, nullptr);
    if (!preset_name) return -1;
    std::string preset(preset_name);
    env->ReleaseStringUTFChars(power, preset_name);

    char program[] = "fsr4npud";
    char graphs_flag[] = "--graphs";
    char dir[] = "--graph-dir";
    char alloc[] = "--alloc";
    char ahb[] = "ahb";
    char backend[] = "--backend";
    char qnn[] = "qnn";
    char power_flag[] = "--power-preset";
    char power_live[] = "--power-live";
    char selfcheck[] = "--selfcheck";
    char diag_dir[] = "--diag-dir";
    char off[] = "off";
    char* argv[] = {program, graphs_flag, graph_list.data(), dir, graph_dir.data(), alloc, ahb,
                    backend, qnn, power_flag, preset.data(), power_live, off, selfcheck, off,
                    diag_dir, off, nullptr};
    return fsr4npud_run_main(static_cast<int>(std::size(argv) - 1), argv);
#else
    return -ENOSYS;
#endif
}

extern "C" JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_npu_NpuUpscalerService_nativeStop(JNIEnv*, jobject) {
#ifdef DD_HAVE_VELA_NPU
    fsr4npud_request_stop();
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_npu_NpuUpscalerService_nativeListeningSockets(JNIEnv*, jobject) {
#ifdef DD_HAVE_VELA_NPU
    return fsr4npud_is_listening() ? fsr4npud_listening_sockets() : 0;
#else
    return 0;
#endif
}

extern "C" JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_npu_NpuUpscalerService_nativeSetPower(
        JNIEnv* env, jobject, jstring power) {
#ifdef DD_HAVE_VELA_NPU
    const char* preset = env->GetStringUTFChars(power, nullptr);
    if (!preset) return -1;
    const int result = fsr4npud_set_power_preset(preset);
    env->ReleaseStringUTFChars(power, preset);
    return result;
#else
    return -ENOSYS;
#endif
}
