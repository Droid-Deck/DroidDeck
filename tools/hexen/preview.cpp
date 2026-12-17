#include <jni.h>
#include <android/log.h>
#include "universal_teacher_engine.hpp"
#define main hexen_bench
#include "bench.cpp"
#undef main

namespace {
struct Preview {
    UnifiedRuntime rt{"."};
    universal_teacher::UniversalTeacherEngine engine;
    returnal_fast::ThreadPool pool{4};
    TensorPack tensors;
    Qnn_ContextHandle_t context = nullptr;
    Qnn_GraphHandle_t graph = nullptr;
    Qnn_Tensor_t input{}, output{};
    std::vector<jint> src, dst;
    std::unique_ptr<PerfGuard> perf;

    explicit Preview(const fs::path& dir) : engine(dir) {
        auto bin = readbytes(dir / "context.bin");
        auto graphs = inspectAllGraphs(rt, bin);
        if (graphs.size() != 1) throw std::runtime_error("Expected one graph");
        auto& info = graphs.front();
        tensors.load(dir, false);
        if (tensors.it.size()!=1 || tensors.ot.size()!=1 ||
            tensors.ib[0].size()!=2*engine.in_elems() || tensors.ob[0].size()!=2*engine.out_elems())
            throw std::runtime_error("Incompatible HexEn tensors");
        input = gate_buffer(tensors.it.front()->t, tensors.ib[0].data(), tensors.ib[0].size());
        output = gate_buffer(tensors.ot.front()->t, tensors.ob[0].data(), tensors.ob[0].size());
        input.v1.id = info.in_ids.at(input.v1.name);
        output.v1.id = info.out_ids.at(output.v1.name);
        qcheck(rt.api.contextCreateFromBinary(rt.backend,nullptr,nullptr,bin.data(),bin.size(),&context,nullptr),"load");
        try {
            qcheck(rt.api.graphRetrieve(context,info.name.c_str(),&graph),"retrieve");
            perf = std::make_unique<PerfGuard>(rt,Json{{"dcvs_burst",true},{"rpc_polling_us",1000}});
        } catch (...) {
            rt.api.contextFree(context,nullptr);
            throw;
        }
    }
    ~Preview() {
        perf.reset();
        rt.api.contextFree(context,nullptr);
    }

    float render(int w,int h,float strength) {
        auto& slot = engine.slot(0);
        dst.resize(src.size());
        auto* pixels = reinterpret_cast<const uint8_t*>(src.data());
        engine.run_front_into(slot,pixels,w,h,w*4,reinterpret_cast<uint16_t*>(tensors.ib[0].data()),pool);
        double start = now_ms();
        qcheck(rt.api.graphExecute(graph,&input,1,&output,1,nullptr,nullptr),"execute");
        float ms = now_ms()-start;
        engine.run_back_from(slot,reinterpret_cast<uint16_t*>(tensors.ob[0].data()),0,pool);
        // HexEn expresses gain in 8-bit channel units.
        engine.compose_slot(slot,pixels,w*4,reinterpret_cast<uint8_t*>(dst.data()),w*4,255.f*strength,1,true,pool);
        return ms;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_droiddeck_launcher_HexPreview_open(JNIEnv* env,jobject,jstring path,jstring libs) {
    const char* dir = env->GetStringUTFChars(path,nullptr);
    const char* lib = env->GetStringUTFChars(libs,nullptr);
    Preview* p = nullptr;
    try {
        setenv("ADSP_LIBRARY_PATH",lib,1);
        p = new Preview(dir);
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR,"HexPreview","%s",e.what());
    }
    env->ReleaseStringUTFChars(path,dir);
    env->ReleaseStringUTFChars(libs,lib);
    return reinterpret_cast<jlong>(p);
}
extern "C" JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_HexPreview_close(JNIEnv*,jobject,jlong handle) {
    delete reinterpret_cast<Preview*>(handle);
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_droiddeck_launcher_HexPreview_process(JNIEnv* env,jobject,jlong handle,jintArray pixels,jint w,jint h,jfloat strength) {
    auto& p = *reinterpret_cast<Preview*>(handle);
    if(w<1 || h<1 || int64_t(w)*h!=env->GetArrayLength(pixels)) return -1;
    try {
        p.src.resize(w*h);
        env->GetIntArrayRegion(pixels,0,w*h,p.src.data());
        float ms = p.render(w,h,strength);
        env->SetIntArrayRegion(pixels,0,w*h,p.dst.data());
        return ms;
    } catch(const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR,"HexPreview","%s",e.what());
        return -1;
    }
}
