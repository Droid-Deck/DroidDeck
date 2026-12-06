// SPDX-License-Identifier: GPL-3.0-or-later

// lsfg_npu_engine.c: the flow engine's client for the per-frame pipeline (lsfg_npu_engine.h), on the FastRPC seam.
#include "lsfg_npu_engine.h"
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// eopen's configuration (ints), as the DSP side reads it
enum {
    TFE_CFG_VERSION = 0, TFE_CFG_PIPELINE, TFE_CFG_W, TFE_CFG_H, TFE_CFG_C, TFE_CFG_THREADS, TFE_CFG_HOLD_HVX, TFE_CFG_VTCM_BYTES, TFE_CFG_BAND_ROWS,
    TFE_CFG_POWER, TFE_CFG_VTCM_PER_RUN, TFE_CFG_OUT_F16, TFE_CFG_N
};
enum { TFE_PIPE_FRAME = 3 };
enum { TAG_TSTEP = 34 };   // a parameter-file record: the generated frame's timestamp (u32 num, den first)

struct lsfg_npu_engine {
    const lsfg_npu_rpc *rpc;
    uint64_t h;
    int open;
    int w[7], hh[7], bw[6], bh[6];   // the parameter file's level sizes
    int W, H;                        // the flow size
    int nts, ts_num[8], ts_den[8];   // the parameter file's timestamp records
    int gen_span;                    // what a TFR_GEN_ONLY call sends as input: 0 not tried, 2 the smallest mip, 1 all of them (an older library)
};

static void say(char *err, size_t n, const char *fmt, int v) {
    if (err && n) snprintf(err, n, fmt, v);
}

void lsfg_npu_engine_default_options(lsfg_npu_engine_options *o) {
    o->threads = 4; o->out_f16 = 0; o->hold_hvx = 0; o->qos = 1; o->poll_us = 10000; o->debug_phases = 0; o->debug_bits = 0; o->split = 1;
    o->corner = 0; o->allow_sleep = 0; o->bus_max = 0; o->sleep_latency = 0; o->duty_active_ms = 0; o->duty_period_ms = 0;
}

// The engine's power vote: mode 1 | corner << 4 | sleep << 8 | bus at MAX << 9
int lsfg_npu_engine_power_bits(int corner, int allow_sleep, int bus_max) {
    const int c = corner < 0 || corner > 6 ? 0 : corner;
    return 1 | c << 4 | (allow_sleep ? 1 << 8 : 0) | (bus_max ? 1 << 9 : 0);
}
int lsfg_npu_engine_power_bits_opt(const lsfg_npu_engine_options *o) {
    int b = lsfg_npu_engine_power_bits(o->corner, o->allow_sleep, o->bus_max);
    const int lat = o->sleep_latency < 0 || o->sleep_latency > 2 ? 0 : o->sleep_latency;
    b |= lat << 10;
    if (o->duty_active_ms > 0 && o->duty_period_ms > 0)
        b |= 1 << 12 | (o->duty_active_ms > 255 ? 255 : o->duty_active_ms) << 16 | (o->duty_period_ms > 127 ? 127 : o->duty_period_ms) << 24;
    return b;
}

int lsfg_npu_engine_set_power_ex(lsfg_npu_engine *f, int corner, int allow_sleep, int bus_max) {
    if (!f || !f->open) return LSFG_NPU_AEE_EBADPARM;
    int args[1] = {lsfg_npu_engine_power_bits(corner, allow_sleep, bus_max)};
    int64_t res[16] = {0};
    const int rc = lsfg_npu_thorflow_bench(f->rpc, f->h, TFB_ENGINE_POWER, args, 1, res, 16);
    return rc ? rc : (int)(res[0] ? res[0] : res[1]);
}
int lsfg_npu_engine_set_power(lsfg_npu_engine *f, int corner, int allow_sleep) { return lsfg_npu_engine_set_power_ex(f, corner, allow_sleep, 0); }
int lsfg_npu_engine_set_power_opt(lsfg_npu_engine *f, const lsfg_npu_engine_options *o, int64_t rcs[4]) {
    if (!f || !f->open || !o) return LSFG_NPU_AEE_EBADPARM;
    if (o->sleep_latency == 2) return LSFG_NPU_AEE_EBADPARM;   // deep sleep loses the pipeline's VTCM history
    int args[1] = {lsfg_npu_engine_power_bits_opt(o)};
    int64_t res[16] = {0};
    const int rc = lsfg_npu_thorflow_bench(f->rpc, f->h, TFB_ENGINE_POWER, args, 1, res, 16);
    if (rcs) { rcs[0] = res[0]; rcs[1] = res[1]; rcs[2] = res[3]; rcs[3] = res[4]; }
    return rc ? rc : (int)(res[0] ? res[0] : res[1]);
}

static int session_open(const lsfg_npu_rpc *p, uint64_t *h, int (*gate)(void *ctx, int at), void *ctx, char *err, size_t errlen) {
    if (!p || !h || !p->session_control) return LSFG_NPU_AEE_EBADPARM;
    *h = 0;
    // the unsigned process domain on the compute DSP (harmless when this process already asked for it)
    lsfg_npu_rpc_unsigned u = {LSFG_NPU_RPC_CDSP, 1};
    int rc = p->session_control(LSFG_NPU_RPC_SESSION_UNSIGNED_MODULE, &u, (uint32_t)sizeof u);
    if (rc) { say(err, errlen, "unsigned PD refused (0x%x)", rc); return rc; }
    if (gate && (rc = gate(ctx, LSFG_NPU_ENGINE_GATE_OPEN))) return rc;
    rc = lsfg_npu_thorflow_open(p, LSFG_NPU_THORFLOW_URI_CDSP, h);
    if (rc) { say(err, errlen, "thorflow_open failed (0x%x): is libthorflow_skel.so on ADSP_LIBRARY_PATH?", rc); *h = 0; return rc; }
    return 0;
}
int lsfg_npu_engine_session_open(const lsfg_npu_rpc *p, uint64_t *h, char *err, size_t errlen) {
    return session_open(p, h, NULL, NULL, err, errlen);
}

int lsfg_npu_engine_query_dsp(const lsfg_npu_rpc *p, uint64_t h, lsfg_npu_dsp_info *info) {
    if (!info) return LSFG_NPU_AEE_EBADPARM;
    memset(info, 0, sizeof *info);
    for (int i = 0; i < 16; i++) info->raw[i] = -1;
    int64_t res[16];
    for (int i = 0; i < 16; i++) res[i] = -1;
    const int rc = lsfg_npu_thorflow_bench(p, h, TFB_INFO, NULL, 0, res, 16);   // (the library asks for at least 16 results)
    if (rc) return rc;
    memcpy(info->raw, res, sizeof res);
    info->hvx_units = res[0]; info->hvx_mode = res[1]; info->vtcm_bytes = res[2]; info->vtcm_free = res[3];
    info->hvx128 = res[0] > 0 ? (int)((res[0] >> 8) & 0xff) : 0;
    return 0;
}
int lsfg_npu_engine_dsp_info(const lsfg_npu_engine *f, lsfg_npu_dsp_info *info) {
    if (!f || !f->open) return LSFG_NPU_AEE_EBADPARM;
    return lsfg_npu_engine_query_dsp(f->rpc, f->h, info);
}

// The parameter file, whole (at most INT_MAX bytes: eopen takes an int length). NULL and *len < 0 when it cannot be opened
static unsigned char *read_params(const char *path, long *len, int *err_no) {
    *len = -1; *err_no = 0;
    FILE *f = fopen(path, "rb");
    if (!f) { *err_no = errno; return NULL; }
    long n = -1;
    if (!fseek(f, 0, SEEK_END)) n = ftell(f);
    if (fseek(f, 0, SEEK_SET)) n = -1;
    unsigned char *blob = NULL;
    if (n > 0 && (unsigned long)n <= (unsigned long)INT_MAX) {
        blob = malloc((size_t)n);
        if (blob && fread(blob, 1, (size_t)n, f) != (size_t)n) { free(blob); blob = NULL; }
    }
    fclose(f);
    *len = n < 0 ? 0 : n;
    return blob;
}
static uint32_t u32_at(const unsigned char *p) { uint32_t v; memcpy(&v, p, 4); return v; }

static int open_frame(const lsfg_npu_rpc *p, lsfg_npu_engine **out, int flow_w, int flow_h, const char *params_path, const lsfg_npu_engine_options *opt,
                      int (*gate)(void *ctx, int at), void *ctx, char *err, size_t errlen) {
    // every mip level must hold at least one pixel; the deepest sleep vote loses the pipeline's history between calls
    if (opt && opt->sleep_latency == 2) {
        say(err, errlen, "sleep_latency 2 (65535 us) loses the frame engine's VTCM history between calls: refused (%d)", 2);
        return LSFG_NPU_AEE_EBADPARM;
    }
    if ((flow_w >> 6) < 1 || (flow_h >> 6) < 1) {
        say(err, errlen, "flow size too small for the frame pipeline: level 6 would be empty (need at least 64 x 64; width %d)", flow_w);
        return LSFG_NPU_AEE_EBADPARM;
    }
    lsfg_npu_engine_options o;
    if (opt) o = *opt; else lsfg_npu_engine_default_options(&o);
    // the parameter file
    long n = 0; int err_no = 0;
    unsigned char *blob = read_params(params_path, &n, &err_no);
    if (!blob && n < 0) { say(err, errlen, "cannot open the parameter file (errno %d)", err_no); return LSFG_NPU_AEE_ENOSUCHFILE; }
    // (its header and the 13 level sizes: 128 bytes at least)
    if (!blob || n < 128 || memcmp(blob, "TFP2", 4)) { say(err, errlen, "not a TFP2 parameter file (%d bytes)", (int)(n > INT_MAX ? INT_MAX : n)); free(blob); return LSFG_NPU_AEE_EBADPARM; }
    uint32_t hdr[5];
    for (int i = 0; i < 5; i++) hdr[i] = u32_at(blob + 4 + 4 * i);
    if ((int)hdr[1] != flow_w || (int)hdr[2] != flow_h || hdr[3] != 7) {
        say(err, errlen, "parameter file is for another flow size (%d wide)", (int)hdr[1]);
        free(blob);
        return LSFG_NPU_AEE_EBADPARM;
    }
    lsfg_npu_engine *t = calloc(1, sizeof *t);
    if (!t) { free(blob); return LSFG_NPU_AEE_ENOMEMORY; }
    t->rpc = p;
    int sizes_ok = 1;
    for (int i = 0; i < 26; i++) {
        const int32_t v = (int32_t)u32_at(blob + 24 + 4 * i);
        if (v < 1 || v > (1 << 16)) sizes_ok = 0;
        if (i < 14) { if (i & 1) t->hh[i / 2] = v; else t->w[i / 2] = v; }
        else { if (i & 1) t->bh[(i - 14) / 2] = v; else t->bw[(i - 14) / 2] = v; }
    }
    if (!sizes_ok) { say(err, errlen, "not a TFP2 parameter file (%d bytes)", (int)n); free(t); free(blob); return LSFG_NPU_AEE_EBADPARM; }
    {   // the timestamps the file has records for (the engine validates the rest)
        size_t off = 128;
        const size_t size = (size_t)n;
        for (uint32_t i = 0; i < hdr[4] && off + 16 <= size; i++) {
            uint32_t rh[4];
            for (int k = 0; k < 4; k++) rh[k] = u32_at(blob + off + 4 * k);
            if (rh[0] == TAG_TSTEP && rh[2] >= 8 && off + 24 <= size && t->nts < 8) {
                t->ts_num[t->nts] = (int)u32_at(blob + off + 16); t->ts_den[t->nts] = (int)u32_at(blob + off + 20); t->nts++;
            }
            const size_t body = ((size_t)rh[2] + 7) & ~(size_t)7;
            if (body > size) break;   // (a record longer than the file: no further record can be read)
            off += 16 + body;
        }
    }
    int rc = gate ? gate(ctx, LSFG_NPU_ENGINE_GATE_SESSION) : 0;
    if (!rc) rc = session_open(p, &t->h, gate, ctx, err, errlen);
    if (rc) { free(t); free(blob); return rc; }
    t->open = 1;
    if (o.qos && p->handle_control) {
        lsfg_npu_rpc_latency l;
        l.enable = o.qos == 2 ? LSFG_NPU_RPC_POLL_QOS : o.qos == 3 ? LSFG_NPU_RPC_ADAPTIVE_QOS : LSFG_NPU_RPC_PM_QOS;
        l.latency = o.qos == 2 ? (uint32_t)o.poll_us : 100;
        p->handle_control(t->h, LSFG_NPU_RPC_HANDLE_LATENCY, &l, (uint32_t)sizeof l);   // best effort
    }
    int cfg[TFE_CFG_N];
    memset(cfg, 0, sizeof cfg);
    cfg[TFE_CFG_VERSION] = 1;
    cfg[TFE_CFG_PIPELINE] = TFE_PIPE_FRAME;
    t->W = flow_w; t->H = flow_h;
    cfg[TFE_CFG_W] = flow_w; cfg[TFE_CFG_H] = flow_h;
    cfg[TFE_CFG_C] = o.debug_phases;
    cfg[TFE_CFG_BAND_ROWS] = o.debug_bits;
    cfg[TFE_CFG_THREADS] = o.threads < 1 ? 1 : o.threads > 8 ? 8 : o.threads;
    cfg[TFE_CFG_HOLD_HVX] = o.hold_hvx;
    cfg[TFE_CFG_POWER] = lsfg_npu_engine_power_bits_opt(&o);
    cfg[TFE_CFG_VTCM_PER_RUN] = 0;   // the per-frame pipeline holds its VTCM from open to close
    cfg[TFE_CFG_OUT_F16] = o.out_f16;
    int64_t info[12];
    memset(info, 0, sizeof info);
    rc = lsfg_npu_thorflow_eopen(p, t->h, cfg, TFE_CFG_N, blob, (int)n, info, 12);
    free(blob);
    if (rc) { say(err, errlen, "engine open failed (0x%x): parameter file and library disagree?", rc); lsfg_npu_engine_close(t); return rc; }
    *out = t;
    return 0;
}

int lsfg_npu_engine_open_frame(const lsfg_npu_rpc *p, lsfg_npu_engine **out, int flow_w, int flow_h, const char *params_path,
                               const lsfg_npu_engine_options *opt, char *err, size_t errlen) {
    if (!out) return LSFG_NPU_AEE_EBADPARM;
    *out = NULL;
    if (!p || !params_path) return LSFG_NPU_AEE_EBADPARM;
    return open_frame(p, out, flow_w, flow_h, params_path, opt, NULL, NULL, err, errlen);
}
int lsfg_npu_engine_open_frame_gated(const lsfg_npu_rpc *p, lsfg_npu_engine **out, int flow_w, int flow_h, const char *params_path,
                                     const lsfg_npu_engine_options *opt, int (*gate)(void *ctx, int at), void *ctx, char *err,
                                     size_t errlen) {
    if (!out) return LSFG_NPU_AEE_EBADPARM;
    *out = NULL;
    if (!p || !params_path) return LSFG_NPU_AEE_EBADPARM;
    return open_frame(p, out, flow_w, flow_h, params_path, opt, gate, ctx, err, errlen);
}

// [lo, hi) grown to hold [b, b + n)
static void span(uintptr_t *lo, uintptr_t *hi, const void *ptr, size_t n) {
    if (!ptr) return;
    const uintptr_t b = (uintptr_t)ptr;
    if (!*lo || b < *lo) *lo = b;
    if (!*hi || b + n > *hi) *hi = b + n;
}

int lsfg_npu_engine_frame_n(lsfg_npu_engine *f, const uint8_t *const mips[7], uint8_t *const outs[3], uint8_t *const halves[14], uint8_t *const masks[6],
                            int flags, int64_t *stats, int nst) {
    if (!f || !f->open || !mips || (nst > TFF_ST_N && !stats)) return LSFG_NPU_AEE_EBADPARM;
    uintptr_t ilo = 0, ihi = 0;
    for (int L = 0; L < 7; L++) {
        if (!mips[L]) return LSFG_NPU_AEE_EBADPARM;
        span(&ilo, &ihi, mips[L], (size_t)(f->H >> L) * (size_t)(f->W >> L));
    }
    uintptr_t lo = 0, hi = 0;
    const size_t on = (size_t)f->w[0] * (size_t)f->hh[0] * 8;
    for (int i = 0; outs && i < 3; i++) span(&lo, &hi, outs[i], on);
    for (int L = 0; halves && L < 7; L++) for (int s = 0; s < 2; s++) span(&lo, &hi, halves[2 * L + s], (size_t)f->w[L] * (size_t)f->hh[L] * 4);
    for (int k = 0; masks && k < 6; k++) span(&lo, &hi, masks[k], (size_t)f->bw[k] * (size_t)f->bh[k]);
    if (lo && lo < ihi && ilo < hi) return LSFG_NPU_AEE_EBADPARM;   // the regions overlap
    if (ihi - ilo > (uintptr_t)INT_MAX || hi - lo > (uintptr_t)INT_MAX) return LSFG_NPU_AEE_EBADPARM;   // (lengths and offsets are ints on the wire)
    int offs[TFR_OFFS_N];
    for (int i = 0; i < TFR_OFFS_N; i++) offs[i] = -1;
    for (int L = 0; L < 7; L++) offs[L] = (int)((uintptr_t)mips[L] - ilo);
    for (int i = 0; outs && i < 3; i++) if (outs[i]) offs[7 + i] = (int)((uintptr_t)outs[i] - lo);
    for (int j = 0; halves && j < 14; j++) if (halves[j]) offs[10 + j] = (int)((uintptr_t)halves[j] - lo);
    for (int k = 0; masks && k < 6; k++) if (masks[k]) offs[24 + k] = (int)((uintptr_t)masks[k] - lo);
    int64_t st0[TFF_ST_N];
    memset(st0, 0, sizeof st0);
    int64_t *st = nst > TFF_ST_N ? stats : st0;   // a longer stats array also gets the task timeline
    const int ns = nst > TFF_ST_N ? nst : TFF_ST_N;
    // a TFR_GEN_ONLY call reads no mip: only the smallest goes with it. A library that refuses that (before it runs
    // anything) gets all of them, from then on.
    const unsigned char *in = (const unsigned char *)ilo;
    size_t in_len = (size_t)(ihi - ilo);
    if ((flags & TFR_GEN_ONLY) && f->gen_span != 1) { in = mips[6]; in_len = (size_t)(f->H >> 6) * (size_t)(f->W >> 6); }
    unsigned char *outp = (unsigned char *)lo;
    const int out_len = lo ? (int)(hi - lo) : 0;
    int rc = lsfg_npu_thorflow_frun(f->rpc, f->h, in, (int)in_len, outp, out_len, offs, TFR_OFFS_N, flags, st, ns);
    if ((flags & TFR_GEN_ONLY) && f->gen_span == 0) {
        if (!rc) f->gen_span = 2;
        else if (!(rc = lsfg_npu_thorflow_frun(f->rpc, f->h, (const unsigned char *)ilo, (int)(ihi - ilo), outp, out_len, offs, TFR_OFFS_N, flags, st, ns))) f->gen_span = 1;
    }
    if (stats && st == st0) for (int i = 0; i < TFF_ST_N; i++) stats[i] = rc ? 0 : st[i];
    return rc;
}

int lsfg_npu_engine_frame(lsfg_npu_engine *f, const uint8_t *const mips[7], uint8_t *const outs[3], uint8_t *const halves[14], uint8_t *const masks[6],
                          int flags, int64_t *stats) {
    return lsfg_npu_engine_frame_n(f, mips, outs, halves, masks, flags, stats, TFF_ST_N);
}

static int ts_ok(int num, int den) { return den > 0 && den < 256 && num > 0 && num < den; }

int lsfg_npu_engine_frame_t(lsfg_npu_engine *f, const uint8_t *const mips[7], uint8_t *const outs[3], uint8_t *const halves[14], uint8_t *const masks[6],
                            int flags, int ts_num, int ts_den, int64_t *stats) {
    if (!ts_ok(ts_num, ts_den) || (flags & ~(TFR_RESET | TFR_ALPHA_ONLY | TFR_GEN_ONLY))) return LSFG_NPU_AEE_EBADPARM;
    return lsfg_npu_engine_frame_n(f, mips, outs, halves, masks, flags | TFR_TS(ts_num, ts_den), stats, TFF_ST_N);
}

int lsfg_npu_engine_generate(lsfg_npu_engine *f, const uint8_t *const mips[7], uint8_t *const outs[3], int ts_num, int ts_den, int64_t *stats) {
    if (!outs || !outs[0] || !outs[1] || !outs[2]) return LSFG_NPU_AEE_EBADPARM;
    return lsfg_npu_engine_frame_t(f, mips, outs, NULL, NULL, TFR_GEN_ONLY, ts_num, ts_den, stats);
}

int lsfg_npu_engine_timesteps(const lsfg_npu_engine *f, int num[8], int den[8]) {
    if (!f) return 0;
    for (int i = 0; i < f->nts; i++) {
        if (num) num[i] = f->ts_num[i];
        if (den) den[i] = f->ts_den[i];
    }
    return f->nts;
}

void lsfg_npu_engine_sizes(const lsfg_npu_engine *f, int w[7], int h[7], int bw[6], int bh[6]) {
    for (int L = 0; L < 7; L++) { w[L] = f->w[L]; h[L] = f->hh[L]; }
    for (int k = 0; k < 6; k++) { bw[k] = f->bw[k]; bh[k] = f->bh[k]; }
}

int lsfg_npu_engine_close(lsfg_npu_engine *f) {
    if (!f) return 0;
    int rc = 0;
    if (f->open) {
        lsfg_npu_thorflow_eclose(f->rpc, f->h);
        rc = lsfg_npu_thorflow_close(f->rpc, f->h);
    }
    free(f);
    return rc;
}
