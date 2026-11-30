// DroidDeck: modified from michaelisomer-cyber/Winlator-NeuralScale a0ab6b0f (see README.md).
// Winlator Ludashi OptiScaler-style NVIDIA NGX (DLSS) -> AMD FSR 4.1.1 Hexagon HTP NPU Bridge
//
// Exports the full 89-symbol NVIDIA NGX ABI (Vulkan + D3D12 + D3D11) so DLSS-capable Windows
// games (such as Red Dead Redemption 2 on Vulkan, Rise of the Tomb Raider / Cyberpunk on DX12)
// unlock DLSS in-game and route every EvaluateFeature call zero-copy into our native Android
// Vulkan Layer (libVkLayer_winlator_fsr4_npu.so) running FSR 4.1.1 on the Hexagon HTP v81 NPU.
#include <windows.h>
#include <stdint.h>
#include <stdbool.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <math.h>

#include "wl_seam_client.h"
#include "wl_vkd3d_interop.h"
#include "wl_xess3_direct.h"

typedef uint32_t NVSDK_NGX_Result;
#define NVSDK_NGX_Result_Success                  0x00000001u
#define NVSDK_NGX_Result_Fail                     0xBAD00000u
#define NVSDK_NGX_Result_FAIL_FeatureNotSupported 0xBAD00001u
#define NVSDK_NGX_Result_FAIL_InvalidParameter    0xBAD00005u
#define NVSDK_NGX_Result_FAIL_NotInitialized      0xBAD00007u

typedef struct { uint32_t Id; } NVSDK_NGX_Handle;

typedef struct {
    uint32_t FeatureSupported;  /* 0 = NVSDK_NGX_FeatureSupportResult_Supported */
    uint32_t MinHWArchitecture; /* 0 */
    char MinOSVersion[255];
} NVSDK_NGX_FeatureRequirement;

typedef struct {
    uint32_t SDKVersion;
    uint32_t FeatureID; /* 1=SuperSampling, 11=FrameGeneration, 13=RayReconstruction */
} NVSDK_NGX_FeatureDiscoveryInfoHead;

// Exact NVIDIA nvsdk_ngx_defs_vk.h layout (verified against NVIDIA/DLSS)
typedef struct {
    uint32_t aspectMask;
    uint32_t baseMipLevel;
    uint32_t levelCount;
    uint32_t baseArrayLayer;
    uint32_t layerCount;
} WlVkImageSubresourceRange;

typedef struct {
    uint64_t ImageView;
    uint64_t Image;
    WlVkImageSubresourceRange SubresourceRange;
    uint32_t Format;
    uint32_t Width;
    uint32_t Height;
} NVSDK_NGX_ImageViewInfo_VK;

typedef struct {
    uint64_t Buffer;
    uint32_t SizeInBytes;
} NVSDK_NGX_BufferInfo_VK;

typedef struct {
    union {
        NVSDK_NGX_ImageViewInfo_VK ImageViewInfo;
        NVSDK_NGX_BufferInfo_VK    BufferInfo;
    } Resource;
    uint32_t Type; /* 0 = VK_IMAGEVIEW, 1 = VK_BUFFER */
    bool ReadWrite;
} NVSDK_NGX_Resource_VK;

// ---- Parameter bag with exact 17-slot MSVC x64 C++ vtable ----
#define MAX_PARAMS 160

typedef struct {
    char key[96];
    int type; /* 0=ull/i/ui, 1=f, 2=d, 3=ptr */
    uint64_t u;
    float f;
    double d;
    void *p;
} WlNgxKv;

typedef struct WlNgxParam {
    void **vtbl;
    int owned;
    int count;
    WlNgxKv kv[MAX_PARAMS];
} WlNgxParam;

static WlNgxKv *kv_find(WlNgxParam *s, const char *k) {
    if (!s || !k) return NULL;
    for (int i = 0; i < s->count; i++) {
        if (_stricmp(s->kv[i].key, k) == 0) return &s->kv[i];
    }
    return NULL;
}

static void kv_set(WlNgxParam *s, const char *k, int type, uint64_t u, float f, double d, void *p) {
    if (!s || !k) return;
    WlNgxKv *e = kv_find(s, k);
    if (!e) {
        if (s->count >= MAX_PARAMS) return;
        e = &s->kv[s->count++];
        memset(e, 0, sizeof *e);
        strncpy(e->key, k, sizeof(e->key) - 1);
    }
    e->type = type; e->u = u; e->f = f; e->d = d; e->p = p;
}

static int kv_get_u(WlNgxParam *s, const char *k, uint64_t *out) {
    WlNgxKv *e = kv_find(s, k);
    if (!e) return 0;
    if (out) {
        if (e->type == 0) *out = e->u;
        else if (e->type == 1) *out = (uint64_t)(int64_t)e->f;
        else if (e->type == 2) *out = (uint64_t)(int64_t)e->d;
        else *out = (uint64_t)(uintptr_t)e->p;
    }
    return 1;
}

static int kv_get_f(WlNgxParam *s, const char *k, float *out) {
    WlNgxKv *e = kv_find(s, k);
    if (!e) return 0;
    if (out) {
        if (e->type == 1) *out = e->f;
        else if (e->type == 2) *out = (float)e->d;
        else *out = (float)(int64_t)e->u;
    }
    return 1;
}

static int kv_get_d(WlNgxParam *s, const char *k, double *out) {
    WlNgxKv *e = kv_find(s, k);
    if (!e) return 0;
    if (out) {
        if (e->type == 2) *out = e->d;
        else if (e->type == 1) *out = (double)e->f;
        else *out = (double)(int64_t)e->u;
    }
    return 1;
}

static int kv_get_p(WlNgxParam *s, const char *k, void **out) {
    WlNgxKv *e = kv_find(s, k);
    if (!e) return 0;
    if (out) *out = (e->type == 3) ? e->p : (void *)(uintptr_t)e->u;
    return 1;
}

// MSVC x64 C++ overloaded virtual function layout (reverse declaration order within Set/Get groups)
static void __cdecl P_SetVP(WlNgxParam *s, const char *k, void *v) { kv_set(s, k, 3, (uint64_t)(uintptr_t)v, 0, 0, v); }
static void __cdecl P_SetD12(WlNgxParam *s, const char *k, void *v) { kv_set(s, k, 3, (uint64_t)(uintptr_t)v, 0, 0, v); }
static void __cdecl P_SetD11(WlNgxParam *s, const char *k, void *v) { kv_set(s, k, 3, (uint64_t)(uintptr_t)v, 0, 0, v); }
static void __cdecl P_SetI(WlNgxParam *s, const char *k, int v) { kv_set(s, k, 0, (uint64_t)(int64_t)v, (float)v, (double)v, NULL); }
static void __cdecl P_SetUI(WlNgxParam *s, const char *k, uint32_t v) { kv_set(s, k, 0, (uint64_t)v, (float)v, (double)v, NULL); }
static void __cdecl P_SetD(WlNgxParam *s, const char *k, double v) { kv_set(s, k, 2, (uint64_t)(int64_t)v, (float)v, v, NULL); }
static void __cdecl P_SetF(WlNgxParam *s, const char *k, float v) { kv_set(s, k, 1, (uint64_t)(int64_t)v, v, (double)v, NULL); }
static void __cdecl P_SetULL(WlNgxParam *s, const char *k, uint64_t v) { kv_set(s, k, 0, v, (float)v, (double)v, (void *)(uintptr_t)v); }

static NVSDK_NGX_Result __cdecl P_GetVP(WlNgxParam *s, const char *k, void **v) { return kv_get_p(s, k, v) ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_FAIL_InvalidParameter; }
static NVSDK_NGX_Result __cdecl P_GetD12(WlNgxParam *s, const char *k, void **v) { return kv_get_p(s, k, v) ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_FAIL_InvalidParameter; }
static NVSDK_NGX_Result __cdecl P_GetD11(WlNgxParam *s, const char *k, void **v) { return kv_get_p(s, k, v) ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_FAIL_InvalidParameter; }
static NVSDK_NGX_Result __cdecl P_GetI(WlNgxParam *s, const char *k, int *v) { uint64_t t = 0; if (!kv_get_u(s, k, &t)) return NVSDK_NGX_Result_FAIL_InvalidParameter; if (v) *v = (int)(int64_t)t; return NVSDK_NGX_Result_Success; }
static NVSDK_NGX_Result __cdecl P_GetUI(WlNgxParam *s, const char *k, uint32_t *v) { uint64_t t = 0; if (!kv_get_u(s, k, &t)) return NVSDK_NGX_Result_FAIL_InvalidParameter; if (v) *v = (uint32_t)t; return NVSDK_NGX_Result_Success; }
static NVSDK_NGX_Result __cdecl P_GetD(WlNgxParam *s, const char *k, double *v) { return kv_get_d(s, k, v) ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_FAIL_InvalidParameter; }
static NVSDK_NGX_Result __cdecl P_GetF(WlNgxParam *s, const char *k, float *v) { return kv_get_f(s, k, v) ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_FAIL_InvalidParameter; }
static NVSDK_NGX_Result __cdecl P_GetULL(WlNgxParam *s, const char *k, uint64_t *v) { return kv_get_u(s, k, v) ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_FAIL_InvalidParameter; }
static void __cdecl P_Reset(WlNgxParam *s) { if (s) s->count = 0; }

static void *g_param_vtbl[17] = {
    (void *)P_SetVP, (void *)P_SetD12, (void *)P_SetD11, (void *)P_SetI,
    (void *)P_SetUI, (void *)P_SetD,   (void *)P_SetF,   (void *)P_SetULL,
    (void *)P_GetVP, (void *)P_GetD12, (void *)P_GetD11, (void *)P_GetI,
    (void *)P_GetUI, (void *)P_GetD,   (void *)P_GetF,   (void *)P_GetULL,
    (void *)P_Reset,
};

static volatile uint32_t g_last_perf_quality = 0xFFFFFFFFu;

static uint32_t ngx_pq_to_wl_quality(uint32_t pq) {
    switch (pq) {
        case 0u: return WLFSR4_QUALITY_PERF;
        case 1u: return WLFSR4_QUALITY_BALANCED;
        case 2u: return WLFSR4_QUALITY_QUALITY;
        case 3u: return WLFSR4_QUALITY_ULTRA_PERF;
        case 4u: return WLFSR4_QUALITY_ULTRA_QUAL;
        case 5u: return WLFSR4_QUALITY_NATIVE_AA;
        default: return WLFSR4_QUALITY_AUTO;
    }
}

static uint32_t infer_quality_from_res(uint32_t rw, uint32_t ow) {
    if (rw == 0u || ow == 0u) return WLFSR4_QUALITY_AUTO;
    float r = (float)ow / (float)rw;
    if (r < 1.15f) return WLFSR4_QUALITY_NATIVE_AA;
    if (r < 1.38f) return WLFSR4_QUALITY_ULTRA_QUAL;
    if (r < 1.60f) return WLFSR4_QUALITY_QUALITY;
    if (r < 1.85f) return WLFSR4_QUALITY_BALANCED;
    if (r < 2.45f) return WLFSR4_QUALITY_PERF;
    return WLFSR4_QUALITY_ULTRA_PERF;
}

static NVSDK_NGX_Result __cdecl dlss_optimal_settings_cb(WlNgxParam *p) {
    if (!p) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    uint64_t ow = 1920, oh = 1080, pq = 0;
    if (!kv_get_u(p, "Width", &ow)) kv_get_u(p, "#\x10", &ow);
    if (!kv_get_u(p, "Height", &oh)) kv_get_u(p, "#\x11", &oh);
    if (kv_get_u(p, "PerfQualityValue", &pq) || kv_get_u(p, "#\x3f", &pq)) {
        g_last_perf_quality = (uint32_t)pq;
    }

    // Map DLSS quality values to exact FSR 4.1.1 scale ratios
    float scale = 2.0f; /* MaxPerf = 2.0x -> 960x540 for 1080p */
    if (pq == 1) scale = 1.7f;      /* Balanced */
    else if (pq == 2) scale = 1.5f; /* MaxQuality */
    else if (pq == 3) scale = 3.0f; /* UltraPerformance */
    else if (pq == 4) scale = 1.3f; /* UltraQuality */
    else if (pq == 5) scale = 1.0f; /* DLAA */

    uint32_t rw = ((uint32_t)((float)ow / scale)) & ~1u;
    uint32_t rh = ((uint32_t)((float)oh / scale)) & ~1u;
    if (rw < 320u) rw = 320u;
    if (rh < 180u) rh = 180u;
    uint32_t minw = ((uint32_t)((float)ow * 0.5f)) & ~1u;
    uint32_t minh = ((uint32_t)((float)oh * 0.5f)) & ~1u;
    if (rw < minw || rh < minh) { minw = rw; minh = rh; }
    if (pq == 5) { minw = rw; minh = rh; }
    float scale_ratio = (ow > 0) ? ((float)rw / (float)ow) : (1.0f / scale);
    uint64_t scratch_bytes = (uint64_t)ow * (uint64_t)oh * 31ULL;

    P_SetF(p, "Scale", scale_ratio);
    P_SetF(p, "SuperSampling.ScaleFactor", scale_ratio);
    P_SetUI(p, "OutWidth", rw);
    P_SetUI(p, "OutHeight", rh);
    P_SetUI(p, "DLSS.Get.Dynamic.Max.Render.Width", (uint32_t)ow);
    P_SetUI(p, "DLSS.Get.Dynamic.Max.Render.Height", (uint32_t)oh);
    P_SetUI(p, "DLSS.Get.Dynamic.Min.Render.Width", minw);
    P_SetUI(p, "DLSS.Get.Dynamic.Min.Render.Height", minh);
    P_SetF(p, "Sharpness", 0.0f);
    P_SetULL(p, "SizeInBytes", scratch_bytes);
    P_SetI(p, "DLSSMode", 1); /* NVSDK_NGX_DLSS_Mode_DLSS_DLISP */

    // Legacy EParameter aliases used by older NGX SDK titles (e.g. RDR2)
    P_SetF(p, "#\x0f", scale_ratio);
    P_SetUI(p, "#\x12", rw);
    P_SetUI(p, "#\x13", rh);
    P_SetULL(p, "#\x30", scratch_bytes);
    P_SetI(p, "#\x41", 1);
    return NVSDK_NGX_Result_Success;
}

static NVSDK_NGX_Result __cdecl dlss_get_stats_cb(WlNgxParam *p) {
    if (p) {
        uint64_t w = 1920, h = 1080;
        kv_get_u(p, "Width", &w);
        kv_get_u(p, "Height", &h);
        P_SetULL(p, "SizeInBytes", w * h * 31ULL);
    }
    return NVSDK_NGX_Result_Success;
}

static void populate_cap_params(WlNgxParam *p) {
    if (!p) return;
    P_SetI(p, "SuperSampling.Available", 1);
    P_SetI(p, "SuperSampling.NeedsUpdatedDriver", 0);
    P_SetUI(p, "SuperSampling.MinDriverVersionMajor", 0);
    P_SetUI(p, "SuperSampling.MinDriverVersionMinor", 0);
    P_SetUI(p, "SuperSampling.FeatureInitResult", NVSDK_NGX_Result_Success);
    P_SetI(p, "SuperSampling.Allow", 1);
    P_SetI(p, "DLSS.Available", 1);
    P_SetI(p, "Snippet.OptIn", 1);
    P_SetI(p, "Snippet.OptLevel", 0);
    P_SetI(p, "Snippet.IsDevBranch", 0);
    P_SetI(p, "FreeMemOnReleaseFeature", 0);
    P_SetI(p, "CreationNodeMask", 1);
    P_SetI(p, "VisibilityNodeMask", 1);
    P_SetI(p, "DLSS.Enable.Output.Subrects", 1);
    P_SetI(p, "RTXValue", 0);
    P_SetF(p, "Sharpness", 0.0f);
    P_SetF(p, "MV.Scale.X", 1.0f);
    P_SetF(p, "MV.Scale.Y", 1.0f);
    P_SetF(p, "MV.Offset.X", 0.0f);
    P_SetF(p, "MV.Offset.Y", 0.0f);
    P_SetF(p, "DLSS.Exposure.Scale", 1.0f);
    P_SetI(p, "PerfQualityValue", 0);
    P_SetULL(p, "SizeInBytes", 1920ULL * 1080ULL * 31ULL);
    P_SetVP(p, "DLSSOptimalSettingsCallback", (void *)dlss_optimal_settings_cb);
    P_SetVP(p, "DLSSDOptimalSettingsCallback", (void *)dlss_optimal_settings_cb);
    P_SetVP(p, "DLSSGetStatsCallback", (void *)dlss_get_stats_cb);

    // Render preset hints (DLSS 3.1+ / Streamline / Cyberpunk 2077)
    P_SetUI(p, "DLSS.Hint.Render.Preset.DLAA", 0u);
    P_SetUI(p, "DLSS.Hint.Render.Preset.UltraQuality", 0u);
    P_SetUI(p, "DLSS.Hint.Render.Preset.Quality", 0u);
    P_SetUI(p, "DLSS.Hint.Render.Preset.Balanced", 0u);
    P_SetUI(p, "DLSS.Hint.Render.Preset.Performance", 0u);
    P_SetUI(p, "DLSS.Hint.Render.Preset.UltraPerformance", 0u);

    // Report Ray Reconstruction & Frame Generation unavailable so games stick to DLSS Super Resolution
    P_SetI(p, "SuperSamplingDenoising.Available", 0);
    P_SetI(p, "SuperSamplingDenoising.NeedsUpdatedDriver", 0);
    P_SetUI(p, "SuperSamplingDenoising.MinDriverVersionMajor", 0);
    P_SetUI(p, "SuperSamplingDenoising.MinDriverVersionMinor", 0);
    P_SetI(p, "SuperSamplingDenoising.FeatureInitResult", 0);
    P_SetI(p, "FrameGeneration.Available", 0);
    P_SetI(p, "FrameInterpolation.Available", 0);

    // Legacy EParameter aliases (CRITICAL for RDR2 / DLSS 2.x games)
    P_SetI(p, "#\x01", 1); /* SuperSampling_Available */
    P_SetI(p, "#\x44", 0); /* OptLevel */
    P_SetI(p, "#\x45", 0); /* IsDevSnippetBranch */
    P_SetVP(p, "#\x3e", (void *)dlss_optimal_settings_cb); /* DLSSOptimalSettingsCallback */
    P_SetF(p, "#\x14", 0.0f); /* Sharpness */
    P_SetF(p, "#\x2c", 1.0f); /* MV_Scale_X */
    P_SetF(p, "#\x2d", 1.0f); /* MV_Scale_Y */
    P_SetF(p, "#\x38", 0.0f); /* MV_Offset_X */
    P_SetF(p, "#\x39", 0.0f); /* MV_Offset_Y */
}

static WlNgxParam *alloc_param(int owned, int caps) {
    WlNgxParam *p = (WlNgxParam *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(WlNgxParam));
    if (!p) return NULL;
    p->vtbl = g_param_vtbl;
    p->owned = owned;
    if (caps) populate_cap_params(p);
    return p;
}

// ---- Global Vulkan & DX12 runtime state ----
static CRITICAL_SECTION g_cs;
static int g_cs_ready = 0;
static WlSeamClient g_vk_seam;
static WlSeamClient g_dx12_seam;
static WlID3D12DXVKInteropDevice1 *g_dx12_interop = NULL;
static void *g_d3d12_dev = NULL;
static WlXess3State g_vk_xess3;
static WlXess3State g_dx12_xess3;
static WlNgxParam *g_cap_param = NULL;
static uint32_t g_next_handle_id = 1u;

typedef struct {
    uint32_t id;
    int is_dx12;
    int has_perf_quality;
    int needs_reset;
    uint32_t rw, rh, ow, oh;
    uint32_t create_flags;
    uint32_t perf_quality;
} WlNgxFeature;

#define MAX_FEATURES 16
static WlNgxFeature g_feats[MAX_FEATURES];

static void ensure_cs(void) {
    if (!g_cs_ready) { InitializeCriticalSection(&g_cs); g_cs_ready = 1; }
}

static WlNgxFeature *find_feat(const NVSDK_NGX_Handle *h) {
    if (!h) return NULL;
    for (int i = 0; i < MAX_FEATURES; i++) {
        if (g_feats[i].id == h->Id) return &g_feats[i];
    }
    return NULL;
}

static WlNgxFeature *create_feat(int is_dx12, WlNgxParam *params, NVSDK_NGX_Handle **out_h) {
    for (int i = 0; i < MAX_FEATURES; i++) {
        if (g_feats[i].id == 0) {
            WlNgxFeature *f = &g_feats[i];
            memset(f, 0, sizeof *f);
            f->id = g_next_handle_id++;
            f->is_dx12 = is_dx12;
            f->needs_reset = 1;
            uint64_t v = 0;
            if (kv_get_u(params, "Width", &v) || kv_get_u(params, "#\x10", &v)) f->rw = (uint32_t)v;
            if (kv_get_u(params, "Height", &v) || kv_get_u(params, "#\x11", &v)) f->rh = (uint32_t)v;
            if (kv_get_u(params, "OutWidth", &v) || kv_get_u(params, "#\x12", &v)) f->ow = (uint32_t)v;
            if (kv_get_u(params, "OutHeight", &v) || kv_get_u(params, "#\x13", &v)) f->oh = (uint32_t)v;
            if (kv_get_u(params, "DLSS.Feature.Create.Flags", &v)) f->create_flags = (uint32_t)v;
            if (kv_get_u(params, "PerfQualityValue", &v) || kv_get_u(params, "#\x3f", &v)) {
                f->perf_quality = (uint32_t)v;
                f->has_perf_quality = 1;
                g_last_perf_quality = (uint32_t)v;
            } else if (g_last_perf_quality != 0xFFFFFFFFu) {
                f->perf_quality = g_last_perf_quality;
                f->has_perf_quality = 1;
            }
            NVSDK_NGX_Handle *nh = (NVSDK_NGX_Handle *)HeapAlloc(GetProcessHeap(), HEAP_ZERO_MEMORY, sizeof(NVSDK_NGX_Handle));
            nh->Id = f->id;
            if (out_h) *out_h = nh;
            return f;
        }
    }
    return NULL;
}

static void apply_ngx_create_flags(WlFsr4FrameDesc *dst, uint32_t cf) {
    if (cf & (1u << 0)) dst->flags |= WLFSR4_FLAG_HDR;
    if (!(cf & (1u << 1)) && cf != 0u) dst->flags |= WLFSR4_FLAG_DISPLAY_RES_MV;
    if (cf & (1u << 2)) dst->flags |= WLFSR4_FLAG_MV_JITTERED;
    if (cf & (1u << 3)) dst->flags |= WLFSR4_FLAG_DEPTH_INVERTED;
    if (cf & (1u << 5)) dst->flags |= WLFSR4_FLAG_SHARPEN;
    if (cf & (1u << 6)) dst->flags |= WLFSR4_FLAG_AUTO_EXPOSURE;
}

static uint64_t g_app_id = 0x24480451ULL;

// ---- Generic C parameter helpers & NGX metadata exports ----
__declspec(dllexport) const wchar_t *GetNGXResultAsString(NVSDK_NGX_Result r) {
    return (r == NVSDK_NGX_Result_Success) ? L"NVSDK_NGX_Result_Success" : L"NVSDK_NGX_Result_Fail";
}
__declspec(dllexport) uint32_t NVSDK_NGX_GetAPIVersion(void) { return 19u; }
__declspec(dllexport) uint32_t NVSDK_NGX_GetApplicationId(void) { return (uint32_t)g_app_id; }
__declspec(dllexport) uint32_t NVSDK_NGX_GetDriverVersion(void) { return 0x023A0000u; /* 570.00 */ }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_GetDriverVersionEx(uint32_t *versions, uint32_t inCnt, uint32_t *outCnt) {
    if (!versions && !outCnt) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    if (outCnt) *outCnt = 2u;
    if (versions && inCnt >= 1u) {
        versions[0] = 570u;
        if (inCnt >= 2u) versions[1] = 0u;
    }
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) uint32_t NVSDK_NGX_GetGPUArchitecture(void) { return 0x0190u; /* Ada */ }
__declspec(dllexport) uint32_t NVSDK_NGX_GetSnippetVersion(void) { return 0x00030700u; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_ProcessCommand(const char *cmd, const char *val, void *unk) { (void)cmd; (void)val; (void)unk; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_SetInfoCallback(void *cb) { (void)cb; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_SetTelemetryEvaluateCallback(void *cb) { (void)cb; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_UpdateFeature(const void *a, uint32_t b) { (void)a; (void)b; return NVSDK_NGX_Result_Success; }

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetULL(WlNgxParam *p, const char *k, uint64_t v) { P_SetULL(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetF(WlNgxParam *p, const char *k, float v) { P_SetF(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetD(WlNgxParam *p, const char *k, double v) { P_SetD(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetUI(WlNgxParam *p, const char *k, uint32_t v) { P_SetUI(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetI(WlNgxParam *p, const char *k, int v) { P_SetI(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetD3d11Resource(WlNgxParam *p, const char *k, void *v) { P_SetD11(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetD3d12Resource(WlNgxParam *p, const char *k, void *v) { P_SetD12(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_SetVoidPointer(WlNgxParam *p, const char *k, void *v) { P_SetVP(p, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetULL(WlNgxParam *p, const char *k, uint64_t *v) { return P_GetULL(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetF(WlNgxParam *p, const char *k, float *v) { return P_GetF(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetD(WlNgxParam *p, const char *k, double *v) { return P_GetD(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetUI(WlNgxParam *p, const char *k, uint32_t *v) { return P_GetUI(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetI(WlNgxParam *p, const char *k, int *v) { return P_GetI(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetD3d11Resource(WlNgxParam *p, const char *k, void **v) { return P_GetD11(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetD3d12Resource(WlNgxParam *p, const char *k, void **v) { return P_GetD12(p, k, v); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_Parameter_GetVoidPointer(WlNgxParam *p, const char *k, void **v) { return P_GetVP(p, k, v); }

// ---- VULKAN NGX API (RDR2, DOOM Eternal, etc.) ----
static void vk_ngx_attach(VkInstance inst, VkPhysicalDevice phys, VkDevice dev, PFN_wlVkGetDeviceProcAddr gdpa) {
    ensure_cs();
    EnterCriticalSection(&g_cs);
    if (dev && (!g_vk_seam.ready || g_vk_seam.dev != dev)) {
        if (g_vk_seam.ready) wl_seam_destroy(&g_vk_seam);
        wl_seam_init(&g_vk_seam, inst, phys, dev, gdpa);
    }
    LeaveCriticalSection(&g_cs);
}

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Init(uint64_t appId, const wchar_t *path, VkInstance inst, VkPhysicalDevice phys, VkDevice dev, void *gipa, void *gdpa, void *info, uint32_t ver) {
    (void)appId; (void)path; (void)gipa; (void)info; (void)ver;
    vk_ngx_attach(inst, phys, dev, (PFN_wlVkGetDeviceProcAddr)gdpa);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Init_Ext(uint64_t appId, const wchar_t *path, VkInstance inst, VkPhysicalDevice phys, VkDevice dev, uint32_t ver, void *info) {
    (void)appId; (void)path; (void)ver; (void)info;
    vk_ngx_attach(inst, phys, dev, NULL);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Init_Ext2(uint64_t appId, const wchar_t *path, VkInstance inst, VkPhysicalDevice phys, VkDevice dev, void *gipa, void *gdpa, uint32_t ver, void *info) {
    (void)appId; (void)path; (void)gipa; (void)ver; (void)info;
    vk_ngx_attach(inst, phys, dev, (PFN_wlVkGetDeviceProcAddr)gdpa);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Init_ProjectID(const char *proj, uint32_t eng, const char *engv, const wchar_t *path, VkInstance inst, VkPhysicalDevice phys, VkDevice dev, void *gipa, void *gdpa, uint32_t ver, void *info) {
    (void)proj; (void)eng; (void)engv; (void)path; (void)gipa; (void)ver; (void)info;
    vk_ngx_attach(inst, phys, dev, (PFN_wlVkGetDeviceProcAddr)gdpa);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Init_with_ProjectID(const char *proj, uint32_t eng, const char *engv, const wchar_t *path, VkInstance inst, VkPhysicalDevice phys, VkDevice dev, void *gipa, void *gdpa, void *info, uint32_t ver) {
    (void)proj; (void)eng; (void)engv; (void)path; (void)gipa; (void)info; (void)ver;
    vk_ngx_attach(inst, phys, dev, (PFN_wlVkGetDeviceProcAddr)gdpa);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Init_ProjectID_Ext(const char *proj, uint32_t eng, const char *engv, const wchar_t *path, VkInstance inst, VkPhysicalDevice phys, VkDevice dev, void *gipa, void *gdpa, uint32_t ver, void *info) {
    (void)proj; (void)eng; (void)engv; (void)path; (void)gipa; (void)ver; (void)info;
    vk_ngx_attach(inst, phys, dev, (PFN_wlVkGetDeviceProcAddr)gdpa);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Shutdown(void) {
    ensure_cs(); EnterCriticalSection(&g_cs);
    wl_xess3_destroy(&g_vk_xess3);
    wl_seam_destroy(&g_vk_seam);
    LeaveCriticalSection(&g_cs);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_Shutdown1(VkDevice dev) {
    (void)dev;
    return NVSDK_NGX_VULKAN_Shutdown();
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_RequiredExtensions(uint32_t *instCnt, const char ***instExts, uint32_t *devCnt, const char ***devExts) {
    // OptiScaler pattern: return 0 required extensions so the game never fails VkDevice creation
    // if an intermediate Wine/wrapper layer filters NVX names; our Vulkan layer still advertises
    // VK_NVX_binary_import / VK_NVX_image_view_handle for games that explicitly probe them.
    if (instCnt) *instCnt = 0;
    if (instExts) *instExts = NULL;
    if (devCnt) *devCnt = 0;
    if (devExts) *devExts = NULL;
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetFeatureInstanceExtensionRequirements(const void *info, uint32_t *outCnt, void **outExts) {
    (void)info;
    if (outCnt) *outCnt = 0;
    if (outExts) *outExts = NULL;
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetFeatureDeviceExtensionRequirements(VkInstance inst, VkPhysicalDevice pd, const void *info, uint32_t *outCnt, void **outExts) {
    (void)inst; (void)pd; (void)info;
    if (outCnt) *outCnt = 0;
    if (outExts) *outExts = NULL;
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetFeatureExtensionRequirements(const void *info, uint32_t *instCnt, void **instExts, uint32_t *devCnt, void **devExts) {
    (void)info;
    if (instCnt) *instCnt = 0;
    if (instExts) *instExts = NULL;
    if (devCnt) *devCnt = 0;
    if (devExts) *devExts = NULL;
    return NVSDK_NGX_Result_Success;
}
static NVSDK_NGX_Result fill_feature_requirements(const void *info, NVSDK_NGX_FeatureRequirement *outReq) {
    if (!outReq) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    memset(outReq, 0, sizeof *outReq);
    strcpy(outReq->MinOSVersion, "10.0.10240.16384");
    uint32_t fid = 1u; /* Default SuperSampling */
    if (info) fid = ((const NVSDK_NGX_FeatureDiscoveryInfoHead *)info)->FeatureID;
    if (fid == 1u || fid == 3u) {
        outReq->FeatureSupported = 0u; /* NVSDK_NGX_FeatureSupportResult_Supported */
        outReq->MinHWArchitecture = 0u;
    } else {
        outReq->FeatureSupported = 4u; /* AdapterUnsupported for FG / RayReconstruction */
        outReq->MinHWArchitecture = 0x0190u;
    }
    return NVSDK_NGX_Result_Success;
}

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetFeatureRequirements(VkInstance inst, VkPhysicalDevice pd, const void *info, NVSDK_NGX_FeatureRequirement *outReq) {
    (void)inst; (void)pd;
    return fill_feature_requirements(info, outReq);
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetCapabilityParameters(WlNgxParam **outP) {
    ensure_cs(); EnterCriticalSection(&g_cs);
    if (!g_cap_param) g_cap_param = alloc_param(0, 1);
    if (outP) *outP = g_cap_param;
    LeaveCriticalSection(&g_cs);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetParameters(WlNgxParam **outP) { return NVSDK_NGX_VULKAN_GetCapabilityParameters(outP); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_AllocateParameters(WlNgxParam **outP) {
    if (outP) *outP = alloc_param(1, 0);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_DestroyParameters(WlNgxParam *p) {
    if (p && p->owned) HeapFree(GetProcessHeap(), 0, p);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_PopulateParameters_Impl(WlNgxParam *p) { populate_cap_params(p); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetScratchBufferSize(uint32_t feat, WlNgxParam *p, size_t *sz) { (void)feat; (void)p; if (sz) *sz = 1024 * 1024; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_SetParameter(const char *k, void *v) { ensure_cs(); if (!g_cap_param) g_cap_param = alloc_param(0, 1); P_SetVP(g_cap_param, k, v); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_GetParameter(const char *k, void **v) { ensure_cs(); if (!g_cap_param) g_cap_param = alloc_param(0, 1); return P_GetVP(g_cap_param, k, v); }

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_CreateFeature(VkCommandBuffer cb, uint32_t feat, WlNgxParam *p, NVSDK_NGX_Handle **outH) {
    (void)cb; (void)feat;
    ensure_cs(); EnterCriticalSection(&g_cs);
    create_feat(0, p, outH);
    LeaveCriticalSection(&g_cs);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_CreateFeature1(VkDevice dev, VkCommandBuffer cb, uint32_t feat, WlNgxParam *p, NVSDK_NGX_Handle **outH) {
    vk_ngx_attach(NULL, NULL, dev, NULL);
    return NVSDK_NGX_VULKAN_CreateFeature(cb, feat, p, outH);
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_ReleaseFeature(NVSDK_NGX_Handle *h) {
    ensure_cs(); EnterCriticalSection(&g_cs);
    WlNgxFeature *f = find_feat(h);
    if (f) memset(f, 0, sizeof *f);
    LeaveCriticalSection(&g_cs);
    if (h) HeapFree(GetProcessHeap(), 0, h);
    return NVSDK_NGX_Result_Success;
}

static void extract_ngx_vk_res(WlFsr4ImageRef *dst, wl_xess_vk_img_t *ximg, WlNgxParam *p, const char *k1, const char *k2, int is_depth) {
    memset(dst, 0, sizeof *dst);
    if (ximg) memset(ximg, 0, sizeof *ximg);
    void *rp = NULL;
    if (!kv_get_p(p, k1, &rp) && k2) kv_get_p(p, k2, &rp);
    if (!rp) return;
    const NVSDK_NGX_Resource_VK *r = (const NVSDK_NGX_Resource_VK *)rp;
    if (r->Type == 0) {
        dst->vk_image = r->Resource.ImageViewInfo.Image;
        dst->vk_view = r->Resource.ImageViewInfo.ImageView;
        dst->vk_format = r->Resource.ImageViewInfo.Format;
        dst->width = r->Resource.ImageViewInfo.Width;
        dst->height = r->Resource.ImageViewInfo.Height;
        dst->vk_layout = r->ReadWrite ? 1u : (is_depth ? 4u : 5u); /* GENERAL or SHADER_READ_ONLY */
        dst->aspect = is_depth ? 2u : 1u;
        if (ximg) {
            ximg->imageView = r->Resource.ImageViewInfo.ImageView;
            ximg->image     = r->Resource.ImageViewInfo.Image;
            ximg->subresourceRange.aspectMask     = r->Resource.ImageViewInfo.SubresourceRange.aspectMask ? r->Resource.ImageViewInfo.SubresourceRange.aspectMask : (is_depth ? 2u : 1u);
            ximg->subresourceRange.baseMipLevel   = r->Resource.ImageViewInfo.SubresourceRange.baseMipLevel;
            ximg->subresourceRange.levelCount     = r->Resource.ImageViewInfo.SubresourceRange.levelCount ? r->Resource.ImageViewInfo.SubresourceRange.levelCount : 1u;
            ximg->subresourceRange.baseArrayLayer = r->Resource.ImageViewInfo.SubresourceRange.baseArrayLayer;
            ximg->subresourceRange.layerCount     = r->Resource.ImageViewInfo.SubresourceRange.layerCount ? r->Resource.ImageViewInfo.SubresourceRange.layerCount : 1u;
            ximg->format    = r->Resource.ImageViewInfo.Format;
            ximg->width     = r->Resource.ImageViewInfo.Width;
            ximg->height    = r->Resource.ImageViewInfo.Height;
        }
    }
}

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_EvaluateFeature(VkCommandBuffer cb, const NVSDK_NGX_Handle *h, WlNgxParam *p, void *cbk) {
    (void)cbk;
    if (!cb || !p) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    ensure_cs();
    EnterCriticalSection(&g_cs);
    WlNgxFeature *feat = find_feat(h);
    int ready = g_vk_seam.ready;
    int do_reset = 0;
    uint32_t feat_cf = 0, feat_pq = 0;
    int feat_has_pq = 0;
    uint32_t feat_rw = 0, feat_rh = 0, feat_ow = 0, feat_oh = 0;
    if (feat) {
        if (feat->needs_reset) { do_reset = 1; feat->needs_reset = 0; }
        feat_cf = feat->create_flags;
        feat_pq = feat->perf_quality;
        feat_has_pq = feat->has_perf_quality;
        feat_rw = feat->rw; feat_rh = feat->rh; feat_ow = feat->ow; feat_oh = feat->oh;
    }
    LeaveCriticalSection(&g_cs);
    if (!ready) return NVSDK_NGX_Result_Fail;

    WlFsr4FrameDesc f;
    memset(&f, 0, sizeof f);
    wl_xess_vk_img_t x_col, x_dep, x_mv, x_out;
    f.api_source = WLFSR4_API_NGX_VK;
    extract_ngx_vk_res(&f.color, &x_col, p, "Color", "#\x1e", 0);
    if (!f.color.vk_image) extract_ngx_vk_res(&f.color, &x_col, p, "__ColorInput", NULL, 0);
    extract_ngx_vk_res(&f.depth, &x_dep, p, "Depth", "#\x3d", 1);
    extract_ngx_vk_res(&f.motion, &x_mv, p, "MotionVectors", "#\x27", 0);
    if (!f.motion.vk_image) extract_ngx_vk_res(&f.motion, &x_mv, p, "__MVecInput", NULL, 0);
    extract_ngx_vk_res(&f.output, &x_out, p, "Output", "#\x22", 0);
    if (!f.output.vk_image) extract_ngx_vk_res(&f.output, &x_out, p, "__Output", NULL, 0);

    uint64_t u = 0;
    f.render_w = kv_get_u(p, "DLSS.Render.Subrect.Dimensions.Width", &u) ? (uint32_t)u
               : (kv_get_u(p, "#\x2a", &u) ? (uint32_t)u : (f.color.width ? f.color.width : feat_rw));
    f.render_h = kv_get_u(p, "DLSS.Render.Subrect.Dimensions.Height", &u) ? (uint32_t)u
               : (kv_get_u(p, "#\x2b", &u) ? (uint32_t)u : (f.color.height ? f.color.height : feat_rh));
    f.output_w = f.output.width ? f.output.width : (feat_ow ? feat_ow : 1920u);
    f.output_h = f.output.height ? f.output.height : (feat_oh ? feat_oh : 1080u);

    kv_get_f(p, "Jitter.Offset.X", &f.jitter_x);
    kv_get_f(p, "Jitter.Offset.Y", &f.jitter_y);
    f.mv_scale_x = 1.0f; f.mv_scale_y = 1.0f;
    if (!kv_get_f(p, "MV.Scale.X", &f.mv_scale_x)) kv_get_f(p, "#\x2c", &f.mv_scale_x);
    if (!kv_get_f(p, "MV.Scale.Y", &f.mv_scale_y)) kv_get_f(p, "#\x2d", &f.mv_scale_y);
    f.pre_exposure = 1.0f;
    kv_get_f(p, "DLSS.Pre.Exposure", &f.pre_exposure);
    if (!kv_get_f(p, "Sharpness", &f.sharpness)) kv_get_f(p, "#\x14", &f.sharpness);
    if (f.sharpness > 0.01f) f.flags |= WLFSR4_FLAG_SHARPEN;
    if ((kv_get_u(p, "Reset", &u) && u) || (kv_get_u(p, "#\x25", &u) && u) || do_reset) f.flags |= WLFSR4_FLAG_RESET;
    apply_ngx_create_flags(&f, feat_cf);

    uint32_t qm = WLFSR4_QUALITY_AUTO;
    if (kv_get_u(p, "PerfQualityValue", &u)) {
        g_last_perf_quality = (uint32_t)u;
        qm = ngx_pq_to_wl_quality((uint32_t)u);
    } else if (feat_has_pq) {
        qm = ngx_pq_to_wl_quality(feat_pq);
    } else if (g_last_perf_quality != 0xFFFFFFFFu) {
        qm = ngx_pq_to_wl_quality(g_last_perf_quality);
    } else {
        qm = infer_quality_from_res(f.render_w, f.output_w);
    }
    f.quality_mode = qm;
    if (qm == WLFSR4_QUALITY_ULTRA_PERF) f.preset_hint = WLFSR4_PRESET_ULTRAPERF;

    int live_en = 1;
    int live_backend = wl_seam_live_backend(&g_vk_seam, &live_en);
    if (live_en && live_backend == WL_FSR_BACKEND_XESS3_GPU) {
        if (wl_xess3_eval_vk(&g_vk_xess3, &g_vk_seam, cb, &f, &x_col, &x_dep, &x_mv, &x_out)) {
            return NVSDK_NGX_Result_Success;
        }
        wl_xess3_tag_fallback(&g_vk_xess3, &f);
    } else {
        wl_xess3_on_inactive(&g_vk_xess3);
    }

    int ok = wl_seam_dispatch_or_blit(&g_vk_seam, cb, &f);
    return ok ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_Fail;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_VULKAN_EvaluateFeature_C(VkCommandBuffer cb, const NVSDK_NGX_Handle *h, WlNgxParam *p, void *cbk) {
    return NVSDK_NGX_VULKAN_EvaluateFeature(cb, h, p, cbk);
}

// ---- D3D12 NGX API (via vkd3d-proton ID3D12DXVKInteropDevice1 -> same Hexagon NPU Vulkan layer!) ----
static void dx12_ngx_attach(void *d3d12_dev) {
    ensure_cs();
    EnterCriticalSection(&g_cs);
    if (d3d12_dev) g_d3d12_dev = d3d12_dev;
    if (!g_dx12_seam.ready && d3d12_dev) {
        if (!g_dx12_interop) g_dx12_interop = wl_query_vkd3d_interop(d3d12_dev);
        if (g_dx12_interop) {
            void *vk_inst = NULL, *vk_phys = NULL, *vk_dev = NULL;
            if (g_dx12_interop->lpVtbl->GetVulkanHandles(g_dx12_interop, &vk_inst, &vk_phys, &vk_dev) == S_OK && vk_dev) {
                wl_seam_init(&g_dx12_seam, vk_inst, vk_phys, vk_dev, NULL);
            }
        }
    }
    LeaveCriticalSection(&g_cs);
}

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_Init(uint64_t appId, const wchar_t *path, void *dev, void *info, uint32_t ver) {
    (void)appId; (void)path; (void)info; (void)ver;
    dx12_ngx_attach(dev);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_Init_Ext(uint64_t appId, const wchar_t *path, void *dev, uint32_t ver, void *info) {
    (void)appId; (void)path; (void)ver; (void)info;
    dx12_ngx_attach(dev);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_Init_ProjectID(const char *proj, uint32_t eng, const char *engv, const wchar_t *path, void *dev, void *info, uint32_t ver) {
    (void)proj; (void)eng; (void)engv; (void)path; (void)info; (void)ver;
    dx12_ngx_attach(dev);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_Init_with_ProjectID(const char *proj, uint32_t eng, const char *engv, const wchar_t *path, void *dev, void *info, uint32_t ver) {
    (void)proj; (void)eng; (void)engv; (void)path; (void)info; (void)ver;
    dx12_ngx_attach(dev);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_Shutdown(void) {
    ensure_cs(); EnterCriticalSection(&g_cs);
    wl_xess3_destroy(&g_dx12_xess3);
    wl_seam_destroy(&g_dx12_seam);
    if (g_dx12_interop) { g_dx12_interop->lpVtbl->Release(g_dx12_interop); g_dx12_interop = NULL; }
    g_d3d12_dev = NULL;
    LeaveCriticalSection(&g_cs);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_Shutdown1(void *dev) { (void)dev; return NVSDK_NGX_D3D12_Shutdown(); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_GetFeatureRequirements(void *adapter, const void *info, NVSDK_NGX_FeatureRequirement *outReq) {
    (void)adapter;
    return fill_feature_requirements(info, outReq);
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_GetCapabilityParameters(WlNgxParam **outP) { return NVSDK_NGX_VULKAN_GetCapabilityParameters(outP); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_GetParameters(WlNgxParam **outP) { return NVSDK_NGX_VULKAN_GetCapabilityParameters(outP); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_AllocateParameters(WlNgxParam **outP) { return NVSDK_NGX_VULKAN_AllocateParameters(outP); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_DestroyParameters(WlNgxParam *p) { return NVSDK_NGX_VULKAN_DestroyParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_PopulateParameters_Impl(WlNgxParam *p) { populate_cap_params(p); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_GetScratchBufferSize(uint32_t feat, WlNgxParam *p, size_t *sz) { (void)feat; (void)p; if (sz) *sz = 1024 * 1024; return NVSDK_NGX_Result_Success; }

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_CreateFeature(void *cmdList, uint32_t feat, WlNgxParam *p, NVSDK_NGX_Handle **outH) {
    (void)cmdList; (void)feat;
    ensure_cs(); EnterCriticalSection(&g_cs);
    create_feat(1, p, outH);
    LeaveCriticalSection(&g_cs);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_ReleaseFeature(NVSDK_NGX_Handle *h) { return NVSDK_NGX_VULKAN_ReleaseFeature(h); }

static void *extract_ngx_dx12_res(WlID3D12DXVKInteropDevice1 *interop, WlFsr4ImageRef *dst, WlNgxParam *p, const char *k1, const char *k2, int is_depth) {
    memset(dst, 0, sizeof *dst);
    void *res = NULL;
    if (!kv_get_p(p, k1, &res) && k2) kv_get_p(p, k2, &res);
    if (!res || !interop) return res;
    UINT64 vk_img = 0, off = 0;
    UINT32 vk_fmt = 0;
    if (interop->lpVtbl->GetVulkanResourceInfo1(interop, res, &vk_img, &off, &vk_fmt) == S_OK && vk_img) {
        dst->vk_image = vk_img;
        dst->vk_format = vk_fmt;
        dst->vk_layout = is_depth ? 4u : 1u; /* DEPTH_STENCIL_READ_ONLY or GENERAL */
        dst->aspect = is_depth ? 2u : 1u;
    }
    return res;
}

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D12_EvaluateFeature(void *cmdList, const NVSDK_NGX_Handle *h, WlNgxParam *p, void *cbk) {
    (void)cbk;
    if (!cmdList || !p) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    ensure_cs();
    EnterCriticalSection(&g_cs);
    WlNgxFeature *feat = find_feat(h);
    WlID3D12DXVKInteropDevice1 *interop = g_dx12_interop;
    void *d3d12_dev = g_d3d12_dev;
    int ready = g_dx12_seam.ready;
    int do_reset = 0;
    uint32_t feat_cf = 0, feat_pq = 0;
    int feat_has_pq = 0;
    uint32_t feat_rw = 0, feat_rh = 0, feat_ow = 0, feat_oh = 0;
    if (feat) {
        if (feat->needs_reset) { do_reset = 1; feat->needs_reset = 0; }
        feat_cf = feat->create_flags;
        feat_pq = feat->perf_quality;
        feat_has_pq = feat->has_perf_quality;
        feat_rw = feat->rw; feat_rh = feat->rh; feat_ow = feat->ow; feat_oh = feat->oh;
    }
    LeaveCriticalSection(&g_cs);
    if (!ready || !interop) return NVSDK_NGX_Result_Fail;

    WlFsr4FrameDesc f;
    memset(&f, 0, sizeof f);
    f.api_source = WLFSR4_API_NGX_DX12;
    void *res_col = extract_ngx_dx12_res(interop, &f.color, p, "Color", "#\x1e", 0);
    if (!f.color.vk_image) res_col = extract_ngx_dx12_res(interop, &f.color, p, "__ColorInput", NULL, 0);
    void *res_dep = extract_ngx_dx12_res(interop, &f.depth, p, "Depth", "#\x3d", 1);
    void *res_mv  = extract_ngx_dx12_res(interop, &f.motion, p, "MotionVectors", "#\x27", 0);
    if (!f.motion.vk_image) res_mv = extract_ngx_dx12_res(interop, &f.motion, p, "__MVecInput", NULL, 0);
    void *res_out = extract_ngx_dx12_res(interop, &f.output, p, "Output", "#\x22", 0);
    if (!f.output.vk_image) res_out = extract_ngx_dx12_res(interop, &f.output, p, "__Output", NULL, 0);

    uint64_t u = 0;
    f.render_w = kv_get_u(p, "DLSS.Render.Subrect.Dimensions.Width", &u) ? (uint32_t)u
               : (kv_get_u(p, "#\x2a", &u) ? (uint32_t)u : (feat_rw ? feat_rw : 960u));
    f.render_h = kv_get_u(p, "DLSS.Render.Subrect.Dimensions.Height", &u) ? (uint32_t)u
               : (kv_get_u(p, "#\x2b", &u) ? (uint32_t)u : (feat_rh ? feat_rh : 540u));
    f.output_w = feat_ow ? feat_ow : 1920u;
    f.output_h = feat_oh ? feat_oh : 1080u;
    kv_get_f(p, "Jitter.Offset.X", &f.jitter_x);
    kv_get_f(p, "Jitter.Offset.Y", &f.jitter_y);
    f.mv_scale_x = 1.0f; f.mv_scale_y = 1.0f;
    if (!kv_get_f(p, "MV.Scale.X", &f.mv_scale_x)) kv_get_f(p, "#\x2c", &f.mv_scale_x);
    if (!kv_get_f(p, "MV.Scale.Y", &f.mv_scale_y)) kv_get_f(p, "#\x2d", &f.mv_scale_y);
    f.pre_exposure = 1.0f;
    kv_get_f(p, "DLSS.Pre.Exposure", &f.pre_exposure);
    if (!kv_get_f(p, "Sharpness", &f.sharpness)) kv_get_f(p, "#\x14", &f.sharpness);
    if (f.sharpness > 0.01f) f.flags |= WLFSR4_FLAG_SHARPEN;
    if ((kv_get_u(p, "Reset", &u) && u) || (kv_get_u(p, "#\x25", &u) && u) || do_reset) f.flags |= WLFSR4_FLAG_RESET;
    apply_ngx_create_flags(&f, feat_cf);

    uint32_t qm = WLFSR4_QUALITY_AUTO;
    if (kv_get_u(p, "PerfQualityValue", &u)) {
        g_last_perf_quality = (uint32_t)u;
        qm = ngx_pq_to_wl_quality((uint32_t)u);
    } else if (feat_has_pq) {
        qm = ngx_pq_to_wl_quality(feat_pq);
    } else if (g_last_perf_quality != 0xFFFFFFFFu) {
        qm = ngx_pq_to_wl_quality(g_last_perf_quality);
    } else {
        qm = infer_quality_from_res(f.render_w, f.output_w);
    }
    f.quality_mode = qm;
    if (qm == WLFSR4_QUALITY_ULTRA_PERF) f.preset_hint = WLFSR4_PRESET_ULTRAPERF;

    int live_en = 1;
    int live_backend = wl_seam_live_backend(&g_dx12_seam, &live_en);
    if (live_en && live_backend == WL_FSR_BACKEND_XESS3_GPU && d3d12_dev) {
        if (wl_xess3_eval_d3d12(&g_dx12_xess3, &g_dx12_seam, interop, d3d12_dev, cmdList,
                                &f, res_col, res_dep, res_mv, res_out)) {
            return NVSDK_NGX_Result_Success;
        }
        wl_xess3_tag_fallback(&g_dx12_xess3, &f);
    } else {
        wl_xess3_on_inactive(&g_dx12_xess3);
    }

    void *vk_cb = NULL;
    int ok = 0;
    if (interop->lpVtbl->BeginVkCommandBufferInterop(interop, cmdList, &vk_cb) == S_OK && vk_cb) {
        ok = wl_seam_dispatch_or_blit(&g_dx12_seam, (VkCommandBuffer)vk_cb, &f);
        interop->lpVtbl->EndVkCommandBufferInterop(interop, cmdList);
    }
    return ok ? NVSDK_NGX_Result_Success : NVSDK_NGX_Result_Fail;
}

// ---- D3D11 & CUDA stubs (prevent unresolved symbol crashes on multi-API games) ----
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_Init(uint64_t a, const wchar_t *b, void *c, void *d, uint32_t e) { (void)a;(void)b;(void)c;(void)d;(void)e; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_Init_Ext(uint64_t a, const wchar_t *b, void *c, uint32_t d, void *e) { (void)a;(void)b;(void)c;(void)d;(void)e; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_Init_ProjectID(const char *a, uint32_t b, const char *c, const wchar_t *d, void *e, void *f, uint32_t g) { (void)a;(void)b;(void)c;(void)d;(void)e;(void)f;(void)g; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_Init_with_ProjectID(const char *a, uint32_t b, const char *c, const wchar_t *d, void *e, void *f, uint32_t g) { (void)a;(void)b;(void)c;(void)d;(void)e;(void)f;(void)g; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_Shutdown(void) { return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_Shutdown1(void *a) { (void)a; return NVSDK_NGX_Result_Success; }
// DroidDeck: D3D11 has no path to the Vulkan layer, so it reports DLSS unavailable and games hide it.
static void populate_d3d11_cap_params(WlNgxParam *p) {
    if (!p) return;
    populate_cap_params(p);
    P_SetI(p, "SuperSampling.Available", 0);
    P_SetUI(p, "SuperSampling.FeatureInitResult", NVSDK_NGX_Result_FAIL_FeatureNotSupported);
    P_SetI(p, "DLSS.Available", 0);
    P_SetI(p, "#\x01", 0); /* SuperSampling_Available */
}
static WlNgxParam *g_d3d11_cap_param = NULL;

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_GetFeatureRequirements(void *a, const void *b, NVSDK_NGX_FeatureRequirement *c) {
    (void)a; (void)b;
    if (!c) return NVSDK_NGX_Result_FAIL_InvalidParameter;
    memset(c, 0, sizeof *c);
    strcpy(c->MinOSVersion, "10.0.10240.16384");
    c->FeatureSupported = 4u; /* NVSDK_NGX_FeatureSupportResult_AdapterUnsupported */
    c->MinHWArchitecture = 0x0190u;
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_GetCapabilityParameters(WlNgxParam **p) {
    ensure_cs(); EnterCriticalSection(&g_cs);
    if (!g_d3d11_cap_param) {
        g_d3d11_cap_param = alloc_param(0, 0);
        populate_d3d11_cap_params(g_d3d11_cap_param);
    }
    if (p) *p = g_d3d11_cap_param;
    LeaveCriticalSection(&g_cs);
    return NVSDK_NGX_Result_Success;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_GetParameters(WlNgxParam **p) { return NVSDK_NGX_D3D11_GetCapabilityParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_AllocateParameters(WlNgxParam **p) { return NVSDK_NGX_VULKAN_AllocateParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_DestroyParameters(WlNgxParam *p) { return NVSDK_NGX_VULKAN_DestroyParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_PopulateParameters_Impl(WlNgxParam *p) { populate_d3d11_cap_params(p); return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_GetScratchBufferSize(uint32_t a, WlNgxParam *b, size_t *c) { return NVSDK_NGX_VULKAN_GetScratchBufferSize(a, b, c); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_CreateFeature(void *a, uint32_t b, WlNgxParam *c, NVSDK_NGX_Handle **d) {
    (void)a; (void)b; (void)c;
    if (d) *d = NULL;
    return NVSDK_NGX_Result_FAIL_FeatureNotSupported;
}
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_ReleaseFeature(NVSDK_NGX_Handle *h) { return NVSDK_NGX_VULKAN_ReleaseFeature(h); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_EvaluateFeature(void *a, const NVSDK_NGX_Handle *b, WlNgxParam *c, void *d) { (void)a;(void)b;(void)c;(void)d; return NVSDK_NGX_Result_FAIL_FeatureNotSupported; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_D3D11_EvaluateFeature_C(void *a, const NVSDK_NGX_Handle *b, WlNgxParam *c, void *d) { (void)a;(void)b;(void)c;(void)d; return NVSDK_NGX_Result_FAIL_FeatureNotSupported; }

__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_Init(uint64_t a, const wchar_t *b, void *c, uint32_t d) { (void)a;(void)b;(void)c;(void)d; return NVSDK_NGX_Result_FAIL_FeatureNotSupported; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_Init_with_ProjectID(const char *a, uint32_t b, const char *c, const wchar_t *d, void *e, uint32_t f) { (void)a;(void)b;(void)c;(void)d;(void)e;(void)f; return NVSDK_NGX_Result_FAIL_FeatureNotSupported; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_Shutdown(void) { return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_GetCapabilityParameters(WlNgxParam **p) { return NVSDK_NGX_VULKAN_GetCapabilityParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_GetParameters(WlNgxParam **p) { return NVSDK_NGX_VULKAN_GetCapabilityParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_AllocateParameters(WlNgxParam **p) { return NVSDK_NGX_VULKAN_AllocateParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_DestroyParameters(WlNgxParam *p) { return NVSDK_NGX_VULKAN_DestroyParameters(p); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_GetScratchBufferSize(uint32_t a, WlNgxParam *b, size_t *c) { return NVSDK_NGX_VULKAN_GetScratchBufferSize(a, b, c); }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_CreateFeature(uint32_t a, WlNgxParam *b, NVSDK_NGX_Handle **c) { (void)a;(void)b;(void)c; return NVSDK_NGX_Result_FAIL_FeatureNotSupported; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_ReleaseFeature(NVSDK_NGX_Handle *h) { (void)h; return NVSDK_NGX_Result_Success; }
__declspec(dllexport) NVSDK_NGX_Result NVSDK_NGX_CUDA_EvaluateFeature(const NVSDK_NGX_Handle *a, WlNgxParam *b, void *c) { (void)a;(void)b;(void)c; return NVSDK_NGX_Result_FAIL_FeatureNotSupported; }

BOOL WINAPI DllMain(HINSTANCE hinst, DWORD reason, LPVOID reserved) {
    (void)hinst; (void)reserved;
    if (reason == DLL_PROCESS_ATTACH) {
        DisableThreadLibraryCalls(hinst);
        ensure_cs();
    }
    return TRUE;
}
