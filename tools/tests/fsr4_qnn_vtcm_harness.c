/* Which VTCM limits fsr4_qnn.c asks QNN for when it refuses the first graph, with the scaling filter's graph. */
#include "fsr4_qnn.c"
#include "npu_sr_graph.h"

#include <assert.h>

int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    (void)prio; (void)tag; (void)fmt;
    return 0;
}
int __system_property_get(const char *name, char *value) {
    (void)name;
    value[0] = 0;
    return 0;
}
void *android_dlopen_ext(const char *name, int flags, const android_dlextinfo *info) {
    (void)name; (void)flags; (void)info;
    return NULL;
}
int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *desc, AHardwareBuffer **out) {
    (void)desc; (void)out;
    return -1;
}
void AHardwareBuffer_release(AHardwareBuffer *buf) { (void)buf; }
int AHardwareBuffer_sendHandleToUnixSocket(const AHardwareBuffer *buf, int fd) {
    (void)buf; (void)fd;
    return -1;
}

enum { DEFAULT = -1 };
static int asked[8], asks;
static int refuse_optimized, refuse_all, fail_finalize, scales_seen;
static const Qnn_ScaleOffset_t *scales[64];
static uint32_t scale_counts[64], per_channel;
static float first_scales[64];

static Qnn_ErrorHandle_t context_create(Qnn_BackendHandle_t b, Qnn_DeviceHandle_t d, const void **c, Qnn_ContextHandle_t *out) {
    (void)b; (void)d; (void)c;
    *out = (Qnn_ContextHandle_t)&asks;
    per_channel = 0;
    return 0;
}
static Qnn_ErrorHandle_t context_free(Qnn_ContextHandle_t c, Qnn_ProfileHandle_t p) { (void)c; (void)p; return 0; }
static Qnn_ErrorHandle_t graph_create(Qnn_ContextHandle_t c, const char *name, const QnnGraph_Config_t **config,
                                      Qnn_GraphHandle_t *out) {
    (void)c; (void)name;
    int vtcm = DEFAULT, optimized = 0;
    for (int i = 0; config && config[i]; i++) {
        const QnnHtpGraph_CustomConfig_t *custom = config[i]->customConfig;
        if (custom->option == QNN_HTP_GRAPH_CONFIG_OPTION_VTCM_SIZE) vtcm = (int)custom->vtcmSizeInMB;
        else optimized = 1;
    }
    assert(asks < 8);
    asked[asks++] = vtcm;
    if (refuse_all || (refuse_optimized && optimized)) return 1;
    *out = (Qnn_GraphHandle_t)&asked;
    return 0;
}
static Qnn_ErrorHandle_t add_node(Qnn_GraphHandle_t g, Qnn_OpConfig_t op) { (void)g; (void)op; return 0; }
static Qnn_ErrorHandle_t create_tensor(Qnn_GraphHandle_t g, Qnn_Tensor_t *t) {
    (void)g;
    if (t->v1.quantizeParams.quantizationEncoding == QNN_QUANT_ENC_AXIS_SCALE_OFFSET) {
        assert(per_channel < 64);
        scales[per_channel] = t->v1.quantizeParams.axisScaleOffsetEncoding.scaleOffset;
        scale_counts[per_channel] = t->v1.quantizeParams.axisScaleOffsetEncoding.numScaleOffsets;
        first_scales[per_channel] = scales[per_channel][0].scale;
        per_channel++;
    }
    return 0;
}
static Qnn_ErrorHandle_t finalize(Qnn_GraphHandle_t g, Qnn_ProfileHandle_t p, Qnn_SignalHandle_t s) {
    (void)g; (void)p; (void)s;
    if (fail_finalize-- > 0) return 1;
    for (uint32_t i = 0; i < per_channel; i++) {
        assert(scales[i][0].scale == first_scales[i] && scales[i][scale_counts[i] - 1].scale > 0);
        scales_seen++;
    }
    return 0;
}
static Qnn_ErrorHandle_t binary_size(Qnn_ContextHandle_t c, Qnn_ContextBinarySize_t *size) { (void)c; *size = 4; return 0; }
static Qnn_ErrorHandle_t binary(Qnn_ContextHandle_t c, void *out, Qnn_ContextBinarySize_t size, Qnn_ContextBinarySize_t *written) {
    (void)c;
    memset(out, 1, size);
    *written = size;
    return 0;
}

static const char *dir;
static int cached(void) {
    char path[512];
    snprintf(path, sizeof path, "%s/graph.bin", dir);
    const int there = access(path, F_OK) == 0;
    unlink(path);
    return there;
}
static int compile(const uint8_t *pack, size_t bytes, uint32_t vtcm, int fixed) {
    asks = 0;
    return compile_wpack_to_cache_locked(dir, pack, bytes, "graph.bin", "graph", vtcm, fixed);
}

static const char *dsp_path(const char *before) {
    if (before) setenv("ADSP_LIBRARY_PATH", before, 1);
    else unsetenv("ADSP_LIBRARY_PATH");
    ensure_adsp_path("/data/guest/fsr4");
    return getenv("ADSP_LIBRARY_PATH");
}

/* QNN's folder goes ahead of the device's own, and behind the one frame generation takes its DSP library from. */
static void dsp_folders(void) {
    static const char lsfg[] = "/data/app/lsfg;/vendor/dsp/cdsp;/dsp";
    static const char both[] = "/data/app/lsfg;/data/guest/fsr4/adsp;/vendor/dsp/cdsp;/dsp";
    setenv("DSP_LIBRARY_PATH", lsfg, 1);
    assert(!strcmp(dsp_path(lsfg), both) && !strcmp(getenv("DSP_LIBRARY_PATH"), both));
    assert(!strcmp(dsp_path(both), both) && !strcmp(getenv("DSP_LIBRARY_PATH"), both));
    assert(!strcmp(dsp_path("/data/app/lsfg"), "/data/app/lsfg;/data/guest/fsr4/adsp"));
    assert(!strcmp(dsp_path("/vendor/dsp/cdsp;/dsp"), "/data/guest/fsr4/adsp;/vendor/dsp/cdsp;/dsp"));
    assert(!strncmp(dsp_path(NULL), "/data/guest/fsr4/adsp;/vendor/", 30));
}

int main(int argc, char **argv) {
    assert(argc == 2);
    dir = argv[1];
    dsp_folders();
    QnnInterface_ImplV2_36_t q = {0};
    q.contextCreate = context_create;
    q.contextFree = context_free;
    q.contextGetBinarySize = binary_size;
    q.contextGetBinary = binary;
    q.graphCreate = graph_create;
    q.graphAddNode = add_node;
    q.graphFinalize = finalize;
    q.tensorCreateGraphTensor = create_tensor;
    g_rt.Q = &q;
    g_rt.lib_prep = &q;
    size_t bytes = 0;
    uint8_t *pack = npu_sr_graph_build(64, 64, &bytes);
    assert(pack);

    assert(compile(pack, bytes, 4, 1) && asks == 1 && asked[0] == 4 && cached());
    assert(scales_seen > 0);

    /* Whatever QNN refuses, a fixed limit stays, and without it there is no graph. */
    refuse_optimized = 1;
    assert(compile(pack, bytes, 4, 1) && asks == 2 && asked[1] == 4 && cached());
    refuse_optimized = 0;
    fail_finalize = 1;
    assert(compile(pack, bytes, 4, 1) && asks == 2 && asked[1] == 4 && cached());
    refuse_all = 1;
    assert(!compile(pack, bytes, 4, 1) && !cached());
    for (int i = 0; i < asks; i++) assert(asked[i] == 4);
    refuse_all = 0;

    /* The in-game upscaler takes a graph with QNN's own limit rather than none. */
    refuse_optimized = 1;
    assert(compile(pack, bytes, 8, 0) && asks == 2 && asked[0] == 8 && asked[1] == DEFAULT && cached());
    refuse_optimized = 0;
    fail_finalize = 1;
    assert(compile(pack, bytes, 8, 0) && asks == 2 && asked[1] == DEFAULT && cached());
    free(pack);

    /* Something else in a file's place is no file, and nothing waits for it. */
    char path[600];
    size_t size = 0;
    snprintf(path, sizeof path, "%s/fifo", dir);
    assert(mkfifo(path, 0600) == 0 && !read_bin_file(path, &size));
    snprintf(path, sizeof path, "%s/file", dir);
    FILE *f = fopen(path, "wb");
    assert(f && fwrite("abc", 1, 3, f) == 3 && fclose(f) == 0);
    uint8_t *read = read_bin_file(path, &size);
    assert(read && size == 3 && !memcmp(read, "abc", 3));
    free(read);
    puts("PASS");
    return 0;
}
