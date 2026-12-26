#include <jni.h>
#include <android/log.h>
#include "universal_teacher_engine.hpp"
#define main hexen_bench
#include "bench.cpp"
#undef main

namespace {
#include "lighting.h"
struct Preview {
    bool gpu;
    UnifiedRuntime rt;
    universal_teacher::UniversalTeacherEngine engine;
    returnal_fast::ThreadPool pool{4};
    TensorPack tensors;
    Qnn_ContextHandle_t context = nullptr;
    Qnn_GraphHandle_t graph = nullptr;
    Qnn_Tensor_t input{}, output{};
    std::vector<jint> src, dst, previous;
    std::unique_ptr<PerfGuard> perf;

    explicit Preview(const fs::path& dir) : gpu(fs::exists(dir/"libQnnGpu.so")),
        rt(gpu ? "gpu" : "."), engine(dir) {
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
        if (gpu) {
            for (auto* tensor : {&input, &output}) {
                tensor->v1.dataType = QNN_DATATYPE_FLOAT_16;
                tensor->v1.quantizeParams = QNN_QUANTIZE_PARAMS_INIT;
            }
        }
        qcheck(rt.api.contextCreateFromBinary(rt.backend,nullptr,nullptr,bin.data(),bin.size(),&context,nullptr),"load");
        try {
            qcheck(rt.api.graphRetrieve(context,info.name.c_str(),&graph),"retrieve");
            if (!gpu) perf = std::make_unique<PerfGuard>(rt,Json{{"dcvs_burst",true},{"rpc_polling_us",1000}});
        } catch (...) {
            rt.api.contextFree(context,nullptr);
            throw;
        }
    }
    ~Preview() {
        perf.reset();
        rt.api.contextFree(context,nullptr);
    }

    float render(int w,int h) {
        auto& slot = engine.slot(0);
        dst.resize(src.size());
        auto* pixels = reinterpret_cast<const uint8_t*>(src.data());
        engine.run_front_into(slot,pixels,w,h,w*4,reinterpret_cast<uint16_t*>(tensors.ib[0].data()),pool);
        // The host front and back use U16. GPU graphs take FP16 at both ends.
        if (gpu) {
            auto* data = tensors.ib[0].data();
            auto& t = *tensors.it[0];
            for (size_t i=0; i<tensors.ib[0].size()/2; ++i) {
                uint16_t q;
                memcpy(&q, data+2*i, 2);
                __fp16 value = (int(q)-t.zp)*t.scale;
                memcpy(data+2*i, &value, 2);
            }
        }
        double start = now_ms();
        qcheck(rt.api.graphExecute(graph,&input,1,&output,1,nullptr,nullptr),"execute");
        float ms = now_ms()-start;
        if (gpu) {
            auto* data = tensors.ob[0].data();
            auto& t = *tensors.ot[0];
            for (size_t i=0; i<tensors.ob[0].size()/2; ++i) {
                __fp16 value;
                memcpy(&value, data+2*i, 2);
                if (!std::isfinite(float(value))) throw std::runtime_error("Invalid GPU output");
                uint16_t q = std::clamp(float(value)/t.scale+t.zp+.5f,0.f,65535.f);
                memcpy(data+2*i, &q, 2);
            }
        }
        engine.run_back_from(slot,reinterpret_cast<uint16_t*>(tensors.ob[0].data()),0,pool);
        engine.compose_slot(slot,pixels,w*4,reinterpret_cast<uint8_t*>(dst.data()),w*4,255.f,1,false,pool);
        return ms;
    }
};
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_droiddeck_launcher_HexenService_open(JNIEnv* env,jobject,jstring path) {
    const char* dir = env->GetStringUTFChars(path,nullptr);
    Preview* p = nullptr;
    try {
        p = new Preview(dir);
    } catch (const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR,"HexPreview","%s",e.what());
    }
    env->ReleaseStringUTFChars(path,dir);
    return reinterpret_cast<jlong>(p);
}
extern "C" JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_HexenService_close(JNIEnv*,jobject,jlong handle) {
    delete reinterpret_cast<Preview*>(handle);
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_droiddeck_launcher_HexenService_process(JNIEnv* env,jobject,jlong handle,jobject pixels,jint w,jint h,jfloat strength,jboolean split) {
    auto& p = *reinterpret_cast<Preview*>(handle);
    if(w<1 || h<1 || w>4096 || h>4096 || int64_t(w)*h*4!=env->GetDirectBufferCapacity(pixels)) return -1;
    auto* rgba = static_cast<uint32_t*>(env->GetDirectBufferAddress(pixels));
    if (!rgba) return -1;
    auto swapRB = [](uint32_t v) {
        return (v & 0xff00ff00u) | ((v & 255u)<<16) | ((v>>16)&255u);
    };
    try {
        p.src.resize(w*h);
        for(int i=0;i<w*h;i++) p.src[i]=swapRB(rgba[i]);
        float ms = p.render(w,h);
        const int begin = split ? w/2 : 0;
        const bool history = p.previous.size()==p.src.size();
        p.pool.parallel_for([&](int band, int bands) {
            for(int y=h*band/bands;y<h*(band+1)/bands;y++) {
                auto* row=rgba+y*w;
                std::fill_n(row,begin,0u);
                for(int x=begin;x<w;x++) {
                    const int i=y*w+x;
                    row[x]=lighting(p.src[i],p.dst[i],history ? p.previous[i] : p.src[i],strength);
                }
                if(split) row[begin]=0xffcaef65u;
            }
        });
        p.previous.swap(p.src);
        return ms;
    } catch(const std::exception& e) {
        __android_log_print(ANDROID_LOG_ERROR,"HexPreview","%s",e.what());
        return -1;
    }
}
