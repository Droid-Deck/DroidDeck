#pragma once

#include "../../../../tools/upscale/layer/fsr4_qnn.h"
#include <android/log.h>
#include <dlfcn.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <deque>
#include <stdexcept>
#include <string>
#include <vector>

namespace nss {
using Tensor = Qnn_Tensor_t;
using Param = Qnn_Param_t;
using Half = _Float16;
using Clock = std::chrono::steady_clock;
constexpr unsigned W = 640, H = 360;
constexpr size_t weightsCount = 148456;

inline void check(uint64_t code, const char* op) {
    if (code) throw std::runtime_error(std::string(op) + " " + std::to_string(code));
}

class Graph {
    const QnnInterface_ImplV2_36_t* api = nullptr;
    void *lib = nullptr, *backend = nullptr, *device = nullptr, *context = nullptr, *graph = nullptr;
    void* logger = nullptr;
    const QnnHtpDevice_PerfInfrastructure_t* perf = nullptr;
    uint32_t vote = 0;
    Tensor input{}, output[2]{};

    struct Storage {
        std::deque<std::string> names;
        std::deque<std::vector<uint32_t>> dims;
        std::deque<std::vector<Half>> constants;
        const char* name() {
            names.push_back("nss_" + std::to_string(names.size()));
            return names.back().c_str();
        }
    } data;

    Tensor tensor(std::vector<uint32_t> shape, unsigned type, void* values = nullptr,
                  unsigned bytes = 0, unsigned dtype = QNN_DATATYPE_FLOAT_16) {
        Tensor t{};
        t.version = QNN_TENSOR_VERSION_1;
        auto& v = t.v1;
        v.name = data.name();
        v.type = type;
        v.dataType = dtype;
        v.quantizeParams.encodingDefinition = QNN_DEFINITION_UNDEFINED;
        v.quantizeParams.quantizationEncoding = QNN_QUANT_ENC_UNDEFINED;
        v.rank = shape.size();
        data.dims.push_back(std::move(shape));
        v.dimensions = data.dims.back().data();
        v.clientBuf = {values, bytes};
        check(api->tensorCreateGraphTensor(graph, &t), "tensor");
        return t;
    }
    Param constant(const char* name, std::vector<uint32_t> shape, std::vector<uint32_t> values) {
        Param p{};
        p.name = name;
        p.paramType = QNN_PARAMTYPE_TENSOR;
        data.dims.push_back(std::move(values));
        auto& buf = data.dims.back();
        p.tensorParam = tensor(shape, QNN_TENSOR_TYPE_STATIC, buf.data(), buf.size()*4, QNN_DATATYPE_UINT_32);
        return p;
    }
    Tensor node(const char* op, std::vector<Tensor> inputs, std::vector<uint32_t> shape,
                std::vector<Param> params = {}, bool read = false) {
        auto result = tensor(shape, read ? QNN_TENSOR_TYPE_APP_READ : QNN_TENSOR_TYPE_NATIVE);
        Qnn_OpConfig_t cfg{};
        cfg.version = QNN_OPCONFIG_VERSION_1;
        cfg.v1 = {data.name(), "qti.aisw", op, uint32_t(params.size()), params.data(),
                  uint32_t(inputs.size()), inputs.data(), 1, &result};
        check(api->graphAddNode(graph, cfg), op);
        return result;
    }
    void compose(const float* weights) {
        const unsigned channels[] = {32,32,32,32,64,64,32,16,32,16,16,16,36,4};
        const float* cursor = weights;
        auto conv = [&](Tensor x, unsigned layer) {
            auto* d = x.v1.dimensions;
            unsigned in = d[3], out = channels[layer];
            unsigned stride = layer == 0 || layer == 2 || layer == 4 ? 2 : 1;
            unsigned count = in*out*9;
            if (size_t(cursor-weights)+count+out > weightsCount) throw std::runtime_error("weights");
            auto& kernel = data.constants.emplace_back(count);
            for (unsigned o=0; o<out; ++o)
                for (unsigned i=0; i<in; ++i)
                    for (unsigned k=0; k<9; ++k)
                        kernel[(k*in+i)*out+o] = *cursor++;
            auto& bias = data.constants.emplace_back(cursor, cursor+out);
            cursor += out;
            auto a = tensor({3,3,in,out}, QNN_TENSOR_TYPE_STATIC, kernel.data(), count*2);
            auto b = tensor({out}, QNN_TENSOR_TYPE_STATIC, bias.data(), out*2);
            std::vector<uint32_t> size{1,d[1]/stride,d[2]/stride,out};
            auto y = node("Conv2d", {x,a,b}, size, {
                constant("stride",{2},{stride,stride}),
                constant("pad_amount",{2,2},{1,1,1,1}),
                constant("dilation",{2},{1,1})});
            return node(layer >= 12 ? "Sigmoid" : "Relu", {y}, size, {}, layer >= 12);
        };
        auto up = [&](Tensor x) {
            auto* d = x.v1.dimensions;
            return node("ResizeNearestNeighbor",{x},{1,2*d[1],2*d[2],d[3]});
        };
        auto concat = [&](Tensor x, Tensor skip) {
            auto* d = x.v1.dimensions;
            Param axis{};
            axis.name = "axis";
            axis.paramType = QNN_PARAMTYPE_SCALAR;
            axis.scalarParam.dataType = QNN_DATATYPE_UINT_32;
            axis.scalarParam.uint32Value = 3;
            return node("Concat",{x,skip},{1,d[1],d[2],d[3]+skip.v1.dimensions[3]}, {axis});
        };
        input = tensor({1,H,W,12}, QNN_TENSOR_TYPE_APP_WRITE);
        auto first = conv(conv(input,0),1);
        auto second = conv(conv(first,2),3);
        auto x = conv(conv(conv(second,4),5),6);
        x = conv(concat(conv(up(x),7),second),8);
        auto kpn = x;
        x = conv(concat(conv(up(x),9),first),10);
        x = conv(x,11);
        output[0] = conv(kpn,12);
        output[1] = conv(up(x),13);
        if (cursor != weights+weightsCount) throw std::runtime_error("weight count");
        check(api->graphFinalize(graph,nullptr,nullptr), "finalize");
        input.v1.clientBuf = {features.data(), uint32_t(features.size()*2)};
        output[0].v1.clientBuf = {kernels.data(), uint32_t(kernels.size()*2)};
        output[1].v1.clientBuf = {feedback.data(), uint32_t(feedback.size()*2)};
    }
public:
    std::vector<Half> features = std::vector<Half>(W*H*12);
    std::vector<Half> kernels = std::vector<Half>(W*H/16*36);
    std::vector<Half> feedback = std::vector<Half>(W*H*4);
    void open(const std::string& dir, bool gpu, const float* weights) {
        lib = dlopen((dir + (gpu ? "/libQnnGpu.so" : "/libQnnHtp.so")).c_str(), RTLD_NOW);
        if (!lib) throw std::runtime_error(dlerror());
        using Providers = uint64_t (*)(const QnnInterface_t***, uint32_t*);
        auto providers = reinterpret_cast<Providers>(dlsym(lib,"QnnInterface_getProviders"));
        const QnnInterface_t** list = nullptr;
        uint32_t count = 0;
        if (!providers || providers(&list,&count) || !count || list[0]->apiVersion.coreApiVersion.major != 2)
            throw std::runtime_error("QNN provider");
        api = &list[0]->v2_36;
        api->logCreate([](const char* fmt, uint32_t, uint64_t, va_list args) {
            __android_log_vprint(ANDROID_LOG_WARN, "NssQnn", fmt, args);
        }, QNN_LOG_LEVEL_WARN, &logger);
        check(api->backendCreate(logger,nullptr,&backend),"backend");
        if (!gpu) {
            check(api->deviceCreate(logger,nullptr,&device),"device");
            const QnnHtpDevice_Infrastructure_t* infra = nullptr;
            if (!api->deviceGetInfrastructure(&infra) && infra &&
                infra->infraType == QNN_HTP_DEVICE_INFRA_TYPE_PERF &&
                !infra->perfInfra.createPowerConfigId(0,0,&vote)) {
                perf = &infra->perfInfra;
                QnnHtpPerfInfrastructure_PowerConfig_t cfg{};
                cfg.option = QNN_HTP_POWER_OPT_DCVS_V3;
                const auto high = QNN_HTP_VCORNER_MAX;
                cfg.dcvsV3Config = {vote,1,0,QNN_HTP_POWERMODE_PERF,1,100,0,0,
                                    1,high,high,high,1,high,high,high};
                const QnnHtpPerfInfrastructure_PowerConfig_t* opts[] = {&cfg,nullptr};
                perf->setPowerConfig(vote, opts);
            }
        }
        check(api->contextCreate(backend,device,nullptr,&context),"context");
        check(api->graphCreate(context,"nss",nullptr,&graph),"graph");
        compose(weights);
    }
    float run() {
        auto start = Clock::now();
        check(api->graphExecute(graph,&input,1,output,2,nullptr,nullptr),"execute");
        return std::chrono::duration<float,std::milli>(Clock::now()-start).count();
    }
    ~Graph() {
        if (context) api->contextFree(context,nullptr);
        if (perf) perf->destroyPowerConfigId(vote);
        if (device) api->deviceFree(device);
        if (backend) api->backendFree(backend);
        if (logger) api->logFree(logger);
        if (lib) dlclose(lib);
    }
};
}
