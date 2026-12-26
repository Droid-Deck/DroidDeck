/* SPDX-License-Identifier: GPL-3.0-or-later */

/* LSFG 4's parameter blob ("TFL4", dsp/kernels/l4_spec.h) from the user's own Lossless.dll (3.3 or later): the weights of
 * its analysis passes, shaders 403 and 405 to 431, rounded to 8 bits. One blob serves every flow size.
 *
 * Every pass is evaluated symbolically and compared term by term with the form the engine's kernels compute: which images
 * and channels, at which pixels, through which sampler. Anything else is refused with a reason, never guessed at.
 *
 * Compile with -ffp-contract=off, as the rest of lsfg_npu_params. */
#include "lsfg_npu_params_int.h"

#include <math.h>
#include <stdlib.h>
#include <string.h>

extern int lsfg_npu_translate_dxbc(const uint8_t* dxbc, size_t n, uint32_t** words, size_t* nwords) __attribute__((weak));

#define ESH LSFG_NPU_PARAMS_ESHADER
#define ERA LSFG_NPU_PARAMS_ERANGE

enum { L4_VERSION = 1, L4_W428 = 32, L4_W420 = 192, L4_MATCH = 320, L4_MATCH_BYTES = 976, L4_CONV = L4_MATCH + 4 * L4_MATCH_BYTES,
       L4_NCONV = 23, L4_BYTES = L4_CONV + L4_NCONV * LNP_CONV_BYTES };

/* ---- one pass's expression graph */
typedef struct { lnp_spv s; int nin, nout; int32_t in[LNP_MAX_IMAGES], out[LNP_MAX_IMAGES]; int64_t border, clamp; lnp_err* e; } pass;

/* An image as the passes are written down here: 0.. the inputs in binding order (t0, t1, ...), 100.. the outputs. */
static int slot_of(const pass* p, int64_t var) {
    for (int i = 0; i < p->nin; i++) if (p->in[i] == var) return i;
    for (int i = 0; i < p->nout; i++) if (p->out[i] == var) return 100 + i;
    return -1;
}

static int open_pass(const uint8_t* dll, size_t n, int id, pass* p, lnp_err* e) {
    const uint8_t* b = NULL;
    size_t len = 0, nw = 0;
    uint32_t* w = NULL;
    lnp_cbuf cb;
    memset(p, 0, sizeof *p);
    p->e = e;
    int rc = lnp_pe_resource(dll, n, (uint32_t)id, &b, &len, e);
    if (rc) return rc;
    if (len < 4 || memcmp(b, "DXBC", 4)) return lnp_fail(e, LSFG_NPU_PARAMS_EFORMAT, "not a D3D11 shader");
    if ((rc = lnp_dxbc_cbuf(b, len, &cb, e))) return rc;
    if (!lsfg_npu_translate_dxbc || lsfg_npu_translate_dxbc(b, len, &w, &nw)) return lnp_fail(e, ESH, "it does not translate from DXBC");
    rc = lnp_spv_analyse_dxbc((const uint8_t*)w, nw * 4, &cb, NULL, 0, 0, &p->s, e);
    free(w);
    if (rc) return rc;
    p->nin = lnp_by_binding(&p->s, 0, p->in, LNP_MAX_IMAGES);
    p->nout = lnp_by_binding(&p->s, 1, p->out, LNP_MAX_IMAGES);
    /* binding order: the sampler with zeros outside comes first where there are two; 432 has only the clamping one */
    int64_t lo = INT64_MAX, hi = -1;
    for (int i = 0; i < p->s.nnode; i++)
        if (p->s.node[i].op == OP_SAMPLE) {
            const int64_t v = p->s.node[i].iv[1];
            if (v < lo) lo = v;
            if (v > hi) hi = v;
        }
    p->border = id == 432 ? -1 : lo;
    p->clamp = id == 432 || lo != hi ? hi : -1;
    return 0;
}
static void close_pass(pass* p) { lnp_spv_free(&p->s); }

/* ---- where a sample reads: (mul * pixel + 0.5 + d + k * flow) / size(ref) on each axis */
typedef struct { double c, k; int mul, axis, flow, ref, ok; } line;

static line line_at(const pass* p, int x, int* left) {
    const lnp_node* n = &p->s.node[x];
    const line none = {0, 0, 0, -1, -1, -1, 0};
    line a = none, b;
    if (--*left < 0) return none;
    a.ok = 1;
    switch (n->op) {
        case OP_CONST: a.c = n->dt <= DT_F32 ? n->fv : (double)n->iv[0]; return a;
        case OP_GID: a.mul = 1; a.axis = (int)n->iv[0]; return a;
        case OP_U2F: case OP_CVT: case OP_BITCAST: return line_at(p, n->a[0], left);
        case OP_NEG: a = line_at(p, n->a[0], left); a.c = -a.c; a.k = -a.k; a.mul = -a.mul; return a;
        case OP_SAMPLE: a.flow = x; a.k = 1; return a;
        case OP_ADD: case OP_IADD:
            a = line_at(p, n->a[0], left); b = line_at(p, n->a[1], left);
            if (!a.ok || !b.ok || (a.flow >= 0 && b.flow >= 0) || (a.mul && b.mul) || a.ref != b.ref) return none;
            a.c += b.c; a.k += b.k;
            if (b.mul) { a.mul = b.mul; a.axis = b.axis; }
            if (b.flow >= 0) a.flow = b.flow;
            return a;
        case OP_MUL: case OP_IMUL:
            a = line_at(p, n->a[0], left); b = line_at(p, n->a[1], left);
            if (a.mul || a.flow >= 0) { const line t = a; a = b; b = t; }
            if (!a.ok || !b.ok || a.mul || a.flow >= 0 || a.ref >= 0 || b.ref >= 0 || (b.mul && a.c != floor(a.c)) || fabs(a.c) > 64) return none;
            b.c *= a.c; b.k *= a.c; b.mul = (int)(b.mul * a.c);
            return b;
        case OP_DIV: {
            int d = n->a[1];
            a = line_at(p, n->a[0], left);
            while (p->s.node[d].op == OP_U2F) d = p->s.node[d].a[0];
            const lnp_node* z = &p->s.node[d];
            if (!a.ok || a.ref >= 0 || z->op != OP_SIZE || (a.axis >= 0 && z->iv[1] != a.axis)) return none;
            a.axis = (int)z->iv[1];
            a.ref = slot_of(p, z->iv[0]);
            return a.ref < 0 ? none : a;
        }
        default: return none;
    }
}
/* Sums share their operands, so a file made for it could ask for 2^n steps: a position has at most LINE_STEPS. */
enum { LINE_STEPS = 4096 };
static line line_of(const pass* p, int x) { int left = LINE_STEPS; return line_at(p, x, &left); }

typedef struct { int img, ch, dx, dy, clamp, mul, ref, flow; double k; } place;   /* flow: an image, or -1 */

static int place_of(const pass* p, int x, int moved, place* q) {
    const lnp_node* n = &p->s.node[x];
    line l[2];
    if (n->op != OP_SAMPLE) return lnp_fail(p->e, ESH, "a term that is not a sample");
    q->img = slot_of(p, n->iv[0]);
    q->ch = (int)n->iv[2];
    q->clamp = n->iv[1] == p->clamp;
    for (int ax = 0; ax < 2; ax++) {
        l[ax] = line_of(p, n->a[ax]);
        const double d = l[ax].c - 0.5;
        if (!l[ax].ok || l[ax].axis != ax || l[ax].mul < 1 || l[ax].mul > 2 || d != floor(d) || fabs(d) > 4 || n->iv[3 + ax] < -4 || n->iv[3 + ax] > 4)
            return lnp_fail(p->e, ESH, "a sampling position without the expected form");
        *(ax ? &q->dy : &q->dx) = (int)d + (int)n->iv[3 + ax];
    }
    if (q->img < 0 || q->img >= 100 || q->ch < 0 || q->ch > 3 || l[0].mul != l[1].mul || l[0].ref != l[1].ref || (l[0].flow < 0) != (l[1].flow < 0))
        return lnp_fail(p->e, ESH, "a sampling position without the expected form");
    q->mul = l[0].mul; q->ref = l[0].ref; q->flow = -1; q->k = 0;
    if (l[0].flow >= 0) {      /* the two channels of a flow image, read at this pixel's own place, repeated outside */
        place f[2];
        if (!moved || l[0].k != l[1].k) return lnp_fail(p->e, ESH, "a sampling position without the expected form");
        for (int ax = 0; ax < 2; ax++) {
            const int rc = place_of(p, l[ax].flow, 0, &f[ax]);
            if (rc) return rc;
            if (f[ax].ch != ax || !f[ax].clamp || f[ax].mul != 1 || f[ax].dx || f[ax].dy || f[ax].ref != q->ref || f[ax].img != f[0].img)
                return lnp_fail(p->e, ESH, "a flow read without the expected form");
        }
        q->flow = f[0].img; q->k = l[0].k;
    }
    return 0;
}

/* ---- an output: 0..1 clamp or not, bias + sum of c * leaf */
enum { PLAIN, CLAMPED, SIGMOID };
static int output_of(pass* p, int image, int comp, int kind, const lnp_term** t, int* nt) {
    lnp_spv* s = &p->s;
    int x = -1, rc, clamped = 0;
    for (int k = 0; k < s->nstore; k++)
        if (slot_of(p, s->store[k].image) == 100 + image) {
            const lnp_node *gx = &s->node[s->store[k].x], *gy = &s->node[s->store[k].y], *on = &s->node[s->store[k].guard];
            if (x >= 0 || comp >= s->store[k].nval || on->op != OP_CONST || !on->iv[0] || gx->op != OP_GID || gx->iv[0] != 0 || gy->op != OP_GID || gy->iv[0] != 1)
                return lnp_fail(p->e, ESH, "output %d is not stored once, at its own pixel", image);
            x = s->store[k].val[comp];
        }
    if (x < 0) return lnp_fail(p->e, ESH, "output %d is not stored", image);
    if (kind == SIGMOID) {     /* 1 / (1 + exp(v)) */
        const lnp_node* q = &s->node[x];
        int ex = -1;
        if (q->op == OP_DIV && s->node[q->a[0]].op == OP_CONST && s->node[q->a[0]].fv == 1.0 && s->node[q->a[1]].op == OP_ADD)
            for (int j = 0; j < 2; j++) {
                const lnp_node *one = &s->node[s->node[q->a[1]].a[j]], *f = &s->node[s->node[q->a[1]].a[1 - j]];
                if (one->op == OP_CONST && one->fv == 1.0 && f->op == OP_EXP) ex = f->a[0];
            }
        if (ex < 0) return lnp_fail(p->e, ESH, "output %d is not 1 / (1 + exp(v))", image);
        x = ex;
    }
    while (s->node[x].op == OP_CLAMP || s->node[x].op == OP_CVT) {
        if (s->node[x].op == OP_CLAMP) {
            const lnp_node *lo = &s->node[s->node[x].a[1]], *hi = &s->node[s->node[x].a[2]];
            if (lo->op != OP_CONST || hi->op != OP_CONST || lo->fv != 0.0 || hi->fv != 1.0) return lnp_fail(p->e, ESH, "output %d is clamped to other limits", image);
            clamped = 1;
        }
        x = s->node[x].a[0];
    }
    if (clamped != (kind == CLAMPED)) return lnp_fail(p->e, ESH, "output %d: a clamp %s", image, clamped ? "not expected" : "missing");
    if ((rc = lnp_poly_of(s, x, p->e))) return rc;
    *t = s->term + s->poly[x].off;
    *nt = s->poly[x].n;
    return 0;
}
/* a term's only leaf (power one), -1 for the constant, -2 for anything else */
static int leaf_of(const lnp_spv* s, const lnp_term* t) {
    if (!s->mlen[t->mono]) return -1;
    return s->mlen[t->mono] == 1 && s->pair[s->moff[t->mono] + 1] == 1 ? s->pair[s->moff[t->mono]] : -2;
}

/* ---- the linear passes: a 3 x 3 window over feature images, and what else a pass adds */
typedef struct {
    double w[9][16][16], b[16];        /* [3 dy + dx][channel][output] */
    double one[16][8];                 /* 420: single pixels of the first two images, at twice the size */
    double state[16][9];               /* 428: the menu state's window */
    double again[16];                  /* 410, 415, 426: the coarser level's value */
} linear;

typedef struct { int16_t id; int8_t cin, cout, mul, unit; } form;
/* unit: 0 for 8-bit outputs, else the 16-bit outputs' steps to one as a power of two. In the blob's order. */
static const form FORM[L4_NCONV] = {
    {416, 3, 8, 2, 0},   {417, 8, 8, 1, 0},   {418, 8, 8, 1, 0},   {419, 8, 16, 2, 0},  {420, 16, 16, 1, 0}, {421, 16, 16, 1, 0},
    {428, 8, 8, 2, 0},   {429, 8, 8, 1, 0},   {430, 8, 8, 1, 0},   {431, 8, 1, 1, 8},   {406, 9, 16, 2, 0},  {407, 16, 16, 1, 0},
    {408, 16, 16, 1, 0}, {409, 16, 16, 1, 0}, {410, 16, 2, 1, 6},  {412, 16, 16, 2, 0}, {413, 16, 16, 1, 0}, {414, 16, 16, 1, 0},
    {415, 16, 2, 1, 6},  {423, 8, 8, 2, 0},   {424, 8, 8, 1, 0},   {425, 8, 8, 1, 0},   {426, 8, 2, 1, 6},
};

static int read_linear(pass* p, const form* f, linear* L) {
    const int id = f->id, first = id == 418 || id == 420 ? 2 : 0, ref = id == 431 ? 100 : first, nwin = (f->cin + 3) / 4;
    const int nin = first + nwin + (id == 428 || id == 410 || id == 415 ? 1 : id == 426 ? 2 : 0);
    memset(L, 0, sizeof *L);
    if (p->nin != nin) return lnp_fail(p->e, ESH, "%d input images, expected %d", p->nin, nin);
    for (int o = 0; o < f->cout; o++) {
        /* where output o is stored: four to an image; 426: two images of one; 431: the state is the second image */
        const int image = id == 426 ? o : id == 431 ? 1 : o / 4, comp = id == 426 || id == 431 ? 0 : o % 4;
        const lnp_term* t;
        int nt, skip = 0, rc = output_of(p, image, comp, f->unit ? PLAIN : CLAMPED, &t, &nt);
        if (rc) return rc;
        for (int k = 0; k < nt; k++) {
            const int x = leaf_of(&p->s, &t[k]);
            place q;
            if (x == -1) { L->b[o] = t[k].c; continue; }
            if (x < 0) return lnp_fail(p->e, ESH, "output %d is not linear", o);
            if ((rc = place_of(p, x, 0, &q))) return rc;
            const int g = q.img - first, tap = 3 * (q.dy + 1) + q.dx + 1, centre = !q.dx && !q.dy;
            const int near = q.dx >= -1 && q.dx <= 1 && q.dy >= -1 && q.dy <= 1 && !q.clamp && q.ref == ref && q.mul == f->mul;
            if (g >= 0 && g < nwin && near && 4 * g + q.ch < f->cin) L->w[tap][4 * g + q.ch][o] = t[k].c;
            else if (id == 418 && g < 0 && centre && q.mul == 1 && q.ref == ref && 4 * q.img + q.ch == o && t[k].c == 1.0) skip = 1;
            else if (id == 420 && g < 0 && centre && q.mul == 2 && q.ref == 0) L->one[o][4 * q.img + q.ch] = t[k].c;
            else if (id == 428 && g == 2 && near && q.ch == 0) L->state[o][tap] = t[k].c;
            else if ((id == 410 || id == 415) && g == 4 && centre && q.clamp && q.mul == 1 && q.ref == 0 && q.ch == o) L->again[o] = t[k].c;
            else if (id == 426 && g == 2 + o && centre && q.clamp && q.mul == 1 && q.ref == 0 && q.ch == 0) L->again[o] = t[k].c;
            else return lnp_fail(p->e, ESH, "output %d reads image %d where this pass should not", o, q.img);
        }
        if (id == 418 && !skip) return lnp_fail(p->e, ESH, "output %d lacks its own earlier value", o);
    }
    if (id == 431) {           /* the mask is the state's sigmoid: 1 / (1 + exp(-state)) */
        const lnp_term* t;
        int nt, rc = output_of(p, 0, 0, SIGMOID, &t, &nt), n = 0;
        if (rc) return rc;
        double b = 0;
        for (int k = 0; k < nt; k++) {
            const int x = leaf_of(&p->s, &t[k]);
            place q;
            if (x == -1) { b = t[k].c; continue; }
            if (x < 0) return lnp_fail(p->e, ESH, "the mask is not linear inside");
            if ((rc = place_of(p, x, 0, &q))) return rc;
            if (q.img > 1 || q.clamp || q.mul != 1 || q.ref != ref || abs(q.dx) > 1 || abs(q.dy) > 1 || fabs(L->w[3 * (q.dy + 1) + q.dx + 1][4 * q.img + q.ch][0] + t[k].c) > 1e-6 * fabs(t[k].c))
                return lnp_fail(p->e, ESH, "the mask is not the state's sigmoid");
            n++;
        }
        for (int k = 0; k < 9 * 8; k++) n -= L->w[k / 8][k % 8][0] != 0.0;
        if (n || fabs(b + L->b[0]) > 1e-6 * fabs(b)) return lnp_fail(p->e, ESH, "the mask is not the state's sigmoid");
    }
    return 0;
}

static double half_away(double v) { return v < 0 ? -floor(0.5 - v) : floor(v + 0.5); }

/* 8-bit weights with one step for each output, and the multiplier and shift that bring the sums to the output's codes.
 * in_unit is what an input code is worth (255 to one), out_unit the output's. ws: the steps. */
static int fit_scale(const double* most, const double* b, int n, double out_unit, double* ws, int32_t* bias, lnp_rq* rq, lnp_err* e) {
    double mult[16];
    for (int o = 0; o < n; o++) {
        if (!(most[o] > 1e-6) || !(most[o] < 1e3)) return lnp_fail(e, ERA, "output %d has weights of %g", o, most[o]);
        ws[o] = most[o] / 127.0;
        const double v = half_away(b[o] * 255.0 / ws[o]);
        if (!(fabs(v) < 16777216.0)) return lnp_fail(e, ERA, "output %d has a bias of %g", o, b[o]);
        bias[o] = (int32_t)v;
        mult[o] = ws[o] * out_unit / 255.0;
    }
    const int rc = lnp_requant(mult, n, 0, 26, rq, e);
    if (rc) return rc;
    if (rq->pre || rq->S < 33 || rq->S > 47) return lnp_fail(e, ERA, "a scale the kernels cannot take");
    return 0;
}

static int write_linear(const form* f, const linear* L, uint8_t* blob, uint8_t* out, lnp_err* e) {
    const int id = f->id, n = f->cout;
    double most[16], ws[16];
    int32_t bias[16];
    lnp_rq rq;
    for (int o = 0; o < n; o++) {
        most[o] = 0;
        for (int t = 0; t < 9; t++) for (int c = 0; c < 16; c++) if (fabs(L->w[t][c][o]) > most[o]) most[o] = fabs(L->w[t][c][o]);
        for (int c = 0; c < 8; c++) if (fabs(L->one[o][c]) > most[o]) most[o] = fabs(L->one[o][c]);
    }
    int rc = fit_scale(most, L->b, n, f->unit ? (double)(1 << f->unit) : 255.0, ws, bias, &rq, e);
    if (rc) return rc;
    int64_t wq[9 * 16 * 16], b[16];
    memset(wq, 0, sizeof wq);
    for (int o = 0; o < n; o++) {
        b[o] = bias[o];
        for (int t = 0; t < 9; t++) for (int c = 0; c < f->cin; c++) wq[(t * f->cin + c) * n + o] = (int64_t)half_away(L->w[t][c][o] / ws[o]);
    }
    if ((rc = lnp_conv_params(out, wq, f->cin, n, b, &rq, f->unit ? 1 : 0, 0, e))) return rc;
    if (id == 420)
        for (int o = 0; o < 16; o++) for (int c = 0; c < 8; c++) blob[L4_W420 + 8 * o + c] = (uint8_t)(int8_t)half_away(L->one[o][c] / ws[o]);
    if (id == 428) {           /* 16-bit weights on a 16-bit value (256 steps to one), the sum kept inside 32 bits */
        int sh = 15;
        for (; sh > 1; sh--) {
            int fits = 1;
            for (int o = 0; o < 8; o++) {
                double sum = 0, top = 0;
                for (int t = 0; t < 9; t++) { const double v = fabs(half_away(ldexp(L->state[o][t] * 255.0 / 256.0 / ws[o], sh))); sum += v; if (v > top) top = v; }
                fits &= top <= 32767 && sum <= 65535;
            }
            if (fits) break;
        }
        if (sh < 4) return lnp_fail(e, ERA, "the menu state's weights are too large");
        for (int o = 0; o < 8; o++) for (int t = 0; t < 9; t++) lnp_wr16(blob + L4_W428 + 2 * (10 * o + t), (int64_t)half_away(ldexp(L->state[o][t] * 255.0 / 256.0 / ws[o], sh)));
        lnp_wr32(blob + 16, sh);
    }
    if ((id == 410 || id == 415) && (L->again[0] != 2.0 || L->again[1] != 2.0)) return lnp_fail(e, ESH, "the coarser flow is not doubled");
    if (id == 426) {
        if (L->again[0] != L->again[1] || !(L->again[0] > 0) || !(L->again[0] < 0.999)) return lnp_fail(e, ESH, "the coarser blend values have gains of %g and %g", L->again[0], L->again[1]);
        lnp_wr32(blob + 12, (int64_t)half_away(L->again[0] * 32768.0));
    }
    return 0;
}

/* ---- the matching passes: weighted sums of absolute differences over a window that may follow a flow */
typedef struct { int16_t id; int8_t r, nsearch, cout, nimg; double k; } search;   /* nimg: images of one side */
static const search SEARCH[4] = {{427, 1, 1, 8, 2, 0}, {405, 1, 1, 9, 4, 0.5}, {411, 2, 1, 16, 4, 0.5}, {422, 1, 2, 8, 4, 0.25}};

static int write_match(pass* p, const search* m, uint8_t* out, lnp_err* e) {
    const int N = 2 * m->r + 1, cells = N * N;
    double w[16][2][25], b[16] = {0}, most[16], ws[16];
    int32_t bias[16];
    lnp_rq rq;
    memset(w, 0, sizeof w);
    if (p->nin != 2 * m->nimg + (m->k > 0 ? m->nsearch : 0)) return lnp_fail(e, ESH, "%d input images", p->nin);
    for (int o = 0; o < m->cout; o++) {
        const lnp_term* tt;
        int nt, rc = output_of(p, o / 4, o % 4, CLAMPED, &tt, &nt);
        if (rc) return rc;
        uint16_t seen[2][25];
        memset(seen, 0, sizeof seen);
        lnp_term* t = (lnp_term*)malloc((size_t)(nt > 0 ? nt : 1) * sizeof *t);   /* the terms move when a polynomial is added */
        if (!t) return lnp_fail(e, LSFG_NPU_PARAMS_ENOMEM, "out of memory");
        memcpy(t, tt, (size_t)nt * sizeof *t);
        most[o] = 0;
        for (int k = 0; k < nt && !rc; k++) {
            const int x = leaf_of(&p->s, &t[k]);
            if (x == -1) { b[o] = t[k].c; continue; }
            if (x < 0 || p->s.node[x].op != OP_ABS) { rc = lnp_fail(e, ESH, "output %d has a term that is not an absolute difference", o); break; }
            const int d = p->s.node[x].a[0];
            if ((rc = lnp_poly_of(&p->s, d, e))) break;
            const lnp_term* u = p->s.term + p->s.poly[d].off;
            const int one = p->s.poly[d].n == 2 ? leaf_of(&p->s, &u[0]) : -1, two = p->s.poly[d].n == 2 ? leaf_of(&p->s, &u[1]) : -1;
            place q[2];
            if (one < 0 || two < 0 || fabs(u[0].c) != 1.0 || u[0].c != -u[1].c) { rc = lnp_fail(e, ESH, "output %d has an unknown difference", o); break; }
            if ((rc = place_of(p, one, 1, &q[0])) || (rc = place_of(p, two, 1, &q[1]))) break;
            const place *mv = q[0].img < q[1].img ? &q[0] : &q[1], *fx = q[0].img < q[1].img ? &q[1] : &q[0];
            const int s = mv->flow < 0 ? 0 : mv->flow - 2 * m->nimg, cell = (mv->dy + m->r) * N + mv->dx + m->r;
            if (mv->img >= m->nimg || fx->img != mv->img + m->nimg || fx->ch != mv->ch || fx->flow >= 0 || fx->dx || fx->dy || fx->clamp || mv->clamp ||
                fx->mul != 1 || mv->mul != 1 || fx->ref != 0 || mv->ref != 0 || (mv->flow >= 0) != (m->k > 0) || mv->k != m->k || s < 0 || s >= m->nsearch ||
                abs(mv->dx) > m->r || abs(mv->dy) > m->r) { rc = lnp_fail(e, ESH, "output %d compares other pixels than this pass should", o); break; }
            const int bit = 1 << (4 * mv->img + mv->ch);
            if (seen[s][cell] & bit || (seen[s][cell] && fabs(w[o][s][cell] - t[k].c) > 1e-6)) { rc = lnp_fail(e, ESH, "output %d weighs the channels of one sum differently", o); break; }
            seen[s][cell] |= (uint16_t)bit;
            w[o][s][cell] = t[k].c;
            if (fabs(t[k].c) > most[o]) most[o] = fabs(t[k].c);
        }
        free(t);
        if (rc) return rc;
        for (int k = 0; k < 2 * 25; k++)
            if (seen[k / 25][k % 25] && seen[k / 25][k % 25] != (1 << (4 * m->nimg)) - 1) return lnp_fail(e, ESH, "output %d leaves channels out of a sum", o);
    }
    int rc = fit_scale(most, b, m->cout, 255.0, ws, bias, &rq, e);
    if (rc) return rc;
    memset(out, 0, L4_MATCH_BYTES);
    lnp_wr32(out, m->r); lnp_wr32(out + 4, m->nsearch); lnp_wr32(out + 8, m->cout); lnp_wr32(out + 12, rq.S - 32);
    for (int o = 0; o < m->cout; o++) {
        for (int s = 0; s < m->nsearch; s++) for (int c = 0; c < cells; c++) out[16 + 26 * (2 * o + s) + c] = (uint8_t)(int8_t)half_away(w[o][s][c] / ws[o]);
        lnp_wr32(out + 16 + 832 + 4 * o, bias[o]);
        lnp_wr32(out + 16 + 832 + 64 + 4 * o, rq.M[o]);
    }
    return 0;
}

/* ---- the passes without weights of their own */
/* 432: each of four images enlarged as it is */
static int check_enlarge(pass* p, lnp_err* e) {
    if (p->nin != 4 || p->nout != 4) return lnp_fail(e, ESH, "%d images in, %d out", p->nin, p->nout);
    for (int o = 0; o < 16; o++) {
        const lnp_term* t;
        int nt, rc = output_of(p, o / 4, o % 4, PLAIN, &t, &nt);
        place q;
        if (rc) return rc;
        if (nt != 1 || leaf_of(&p->s, t) < 0 || t->c != 1.0) return lnp_fail(e, ESH, "output %d is not one sample", o);
        if ((rc = place_of(p, leaf_of(&p->s, t), 0, &q))) return rc;
        if (4 * q.img + q.ch != o || q.dx || q.dy || !q.clamp || q.mul != 1 || q.ref < 100) return lnp_fail(e, ESH, "output %d is not its input enlarged", o);
    }
    return 0;
}
/* 403: C's second values of each direction, read where the other direction's flow B points */
static int check_moved(pass* p, lnp_err* e) {
    if (p->nin != 4 || p->nout != 2) return lnp_fail(e, ESH, "%d images in, %d out", p->nin, p->nout);
    for (int o = 0; o < 2; o++) {
        const lnp_term* t;
        int nt, rc = output_of(p, o, 0, PLAIN, &t, &nt);
        place q;
        if (rc) return rc;
        if (nt != 1 || leaf_of(&p->s, t) < 0 || t->c != 1.0) return lnp_fail(e, ESH, "output %d is not one sample", o);
        if ((rc = place_of(p, leaf_of(&p->s, t), 1, &q))) return rc;
        if (q.img != 2 + o || q.ch || q.dx || q.dy || q.clamp || q.mul != 1 || q.ref != 0 || q.flow != 1 - o || q.k != 0.25)
            return lnp_fail(e, ESH, "output %d is not the moved read this pass should be", o);
    }
    return 0;
}

/* ---- the blob */
static uint64_t l4_key(const void* dll, size_t n) { return lnp_hash64(dll, n, (uint64_t)n * 256 + 0x4C340000u + L4_VERSION); }
static uint32_t l4_sum(const uint8_t* b) { const uint64_t h = lnp_hash64(b + 32, L4_BYTES - 32, lnp_hash64(b, 28, 1)); return (uint32_t)(h ^ h >> 32); }

int lsfg_npu_l4_build(const void* dll, size_t dll_len, uint8_t** out, size_t* out_len, char* why, size_t why_len) {
    char reason[160] = "";
    lnp_err e = {why, why_len}, in = {reason, sizeof reason};
    if (why && why_len) why[0] = 0;
    if (!dll || !out || !out_len) return lnp_fail(&e, LSFG_NPU_PARAMS_EARG, "null argument");
    *out = NULL;
    uint8_t* b = (uint8_t*)calloc(1, L4_BYTES);
    linear* L = (linear*)malloc(sizeof *L);
    int rc = b && L ? 0 : lnp_fail(&in, LSFG_NPU_PARAMS_ENOMEM, "out of memory"), id = 0;
    for (int k = 0; !rc && k < L4_NCONV + 4 + 2; k++) {
        const form* f = k < L4_NCONV ? &FORM[k] : NULL;
        const search* m = !f && k < L4_NCONV + 4 ? &SEARCH[k - L4_NCONV] : NULL;
        pass p;
        id = f ? f->id : m ? m->id : k == L4_NCONV + 4 ? 403 : 432;
        if ((rc = open_pass((const uint8_t*)dll, dll_len, id, &p, &in))) { close_pass(&p); break; }
        if (f) { if (!(rc = read_linear(&p, f, L))) rc = write_linear(f, L, b, b + L4_CONV + k * LNP_CONV_BYTES, &in); }
        else if (m) rc = write_match(&p, m, b + L4_MATCH + (k - L4_NCONV) * L4_MATCH_BYTES, &in);
        else rc = id == 403 ? check_moved(&p, &in) : check_enlarge(&p, &in);
        close_pass(&p);
    }
    free(L);
    if (rc) { free(b); return lnp_fail(&e, rc, "LSFG 4's shader %d: %s", id, reason); }
    memcpy(b, "TFL4", 4);
    lnp_wr32(b + 4, L4_VERSION);
    lnp_wr32(b + 8, L4_BYTES);
    const uint64_t key = l4_key(dll, dll_len);
    lnp_wr32(b + 20, (int64_t)(uint32_t)key);
    lnp_wr32(b + 24, (int64_t)(uint32_t)(key >> 32));
    lnp_wr32(b + 28, (int64_t)l4_sum(b));
    *out = b;
    *out_len = L4_BYTES;
    return 0;
}

static uint32_t rd32le(const uint8_t* p) { return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24; }

int lsfg_npu_l4_check(const void* saved, size_t len, const void* dll, size_t dll_len) {
    const uint8_t* b = (const uint8_t*)saved;
    if (!b || !dll) return LSFG_NPU_PARAMS_EARG;
    if (len != L4_BYTES || memcmp(b, "TFL4", 4) || rd32le(b + 4) != L4_VERSION || rd32le(b + 8) != L4_BYTES || rd32le(b + 28) != l4_sum(b)) return LSFG_NPU_PARAMS_EFORMAT;
    const uint64_t key = l4_key(dll, dll_len);
    return rd32le(b + 20) == (uint32_t)key && rd32le(b + 24) == (uint32_t)(key >> 32) ? 0 : LSFG_NPU_PARAMS_EFORMAT;
}

/* Whether the DLL has LSFG 4's shaders at all (3.3 on): the resources, not their form. */
int lsfg_npu_l4_present(const void* dll, size_t dll_len) {
    for (uint32_t id = 401; id <= 432; id++) {
        const uint8_t* p;
        size_t n;
        if (!dll || lnp_pe_resource((const uint8_t*)dll, dll_len, id, &p, &n, NULL) || n < 4 || memcmp(p, "DXBC", 4)) return 0;
    }
    return 1;
}
