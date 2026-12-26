/*
 * BC to ETC2/EAC encoding for the Mali compatibility layer.
 *
 * Mali has no BC texture formats, and decoding BC to RGBA8/RGBA16F inflated textures 4-8x.
 * Instead, decode each 4x4 block and encode it into a natively compressed format (ETC2 RGB,
 * ETC2 RGB8_A1, ETC2 RGBA8, EAC R11 or EAC R11G11): block byte sizes stay the same as BC's.
 *
 * The tables are the ones defined by the ETC2/EAC specification. Encoded block layouts follow
 * the specification (big-endian words per block).
 */
#ifndef DD_BC_ETC_H
#define DD_BC_ETC_H

#include <stdbool.h>
#include <stdint.h>
#include <string.h>

static const int dd_etc1_mods[8][4] = {
    {  2,   8,  -2,   -8 },
    {  5,  17,  -5,  -17 },
    {  9,  29,  -9,  -29 },
    { 13,  42, -13,  -42 },
    { 18,  60, -18,  -60 },
    { 24,  80, -24,  -80 },
    { 33, 106, -33, -106 },
    { 47, 183, -47, -183 },
};

static const int dd_eac_mods[16][8] = {
    { -3, -6,  -9, -15, 2, 5, 8, 14 },
    { -3, -7, -10, -13, 2, 6, 9, 12 },
    { -2, -5,  -8, -13, 1, 4, 7, 12 },
    { -2, -4,  -6, -13, 1, 3, 5, 12 },
    { -3, -6,  -8, -12, 2, 5, 7, 11 },
    { -3, -7,  -9, -11, 2, 6, 8, 10 },
    { -4, -7,  -8, -11, 3, 6, 7, 10 },
    { -3, -5,  -8, -11, 2, 4, 7, 10 },
    { -2, -6,  -8, -10, 1, 5, 7,  9 },
    { -2, -5,  -8, -10, 1, 4, 7,  9 },
    { -2, -4,  -8, -10, 1, 3, 7,  9 },
    { -2, -5,  -7, -10, 1, 4, 6,  9 },
    { -3, -4,  -7, -10, 2, 3, 6,  9 },
    { -1, -2,  -3, -10, 0, 1, 2,  9 },
    { -4, -6,  -8,  -9, 3, 5, 7,  8 },
    { -3, -5,  -7,  -9, 2, 4, 6,  8 },
};

/* floor(0x100FF / (1 + mods[t][7] - mods[t][3])), from the table above. */
static const int dd_eac_range[16] = {
    2193, 2530, 2530, 2530, 2741, 2990, 2990, 2990,
    3289, 3289, 3289, 3289, 3289, 3289, 3655, 3655,
};

static inline int dd_clamp_int(int v, int lo, int hi)
{
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline int dd_expand4(int v)
{
    return (v << 4) | v;
}

static inline int dd_expand5(int v)
{
    return (v << 3) | (v >> 2);
}

static inline int dd_luma(const uint8_t *p)
{
    return p[0] * 77 + p[1] * 150 + p[2] * 29;
}

/* Pick the split (0: left/right halves, 1: top/bottom halves) with the lower intra-subblock variance. */
static int dd_choose_flip(const uint8_t rgba[64], bool skip_transparent)
{
    long cost[2] = {0, 0};
    for (int flip = 0; flip < 2; flip++) {
        long sum[2] = {0, 0}, sumsq[2] = {0, 0};
        int count[2] = {0, 0};
        for (int y = 0; y < 4; y++) {
            for (int x = 0; x < 4; x++) {
                const uint8_t *p = rgba + (y * 4 + x) * 4;
                if (skip_transparent && p[3] < 128)
                    continue;
                int sub = flip ? (y >= 2) : (x >= 2);
                long l = dd_luma(p);
                sum[sub] += l;
                sumsq[sub] += l * l;
                count[sub]++;
            }
        }
        for (int sub = 0; sub < 2; sub++) {
            if (count[sub] > 0)
                cost[flip] += sumsq[sub] - (sum[sub] * sum[sub]) / count[sub];
        }
    }
    return cost[1] < cost[0] ? 1 : 0;
}

/* Best two 5-bit subblock colors for ETC1 differential mode (bounds: delta in [-4,3]). */
static void dd_choose_diff_base(float a0, float a1, int *out0, int *out1)
{
    float best = 1e30f;
    int best0 = 0, best1 = 0;
    for (int d = -4; d <= 3; d++) {
        int lo = d < 0 ? -d : 0;
        int hi = d > 0 ? 31 - d : 31;
        if (lo > hi)
            continue;
        float f = (a0 + a1 - (float)d) * 0.5f;
        int b0 = f <= 0.0f ? 0 : (int)(f + 0.5f);
        if (b0 > 31)
            b0 = 31;
        if (b0 < lo)
            b0 = lo;
        if (b0 > hi)
            b0 = hi;
        float e = (b0 - a0) * (b0 - a0) + (b0 + d - a1) * (b0 + d - a1);
        if (e < best) {
            best = e;
            best0 = b0;
            best1 = b0 + d;
        }
    }
    *out0 = best0;
    *out1 = best1;
}

/* Choose the modifier table and per-pixel indices for one subblock. */
static void dd_choose_table(const uint8_t rgba[64], const uint8_t base[3],
                            const int gx[8], const int gy[8], int count,
                            bool nonopaque, uint8_t out_idx[16], int *out_table)
{
    int best_err = 0x7fffffff;
    int best_t = 0;
    uint8_t best_idx[8] = {0};

    for (int t = 0; t < 8; t++) {
        int err = 0;
        bool stop = false;
        uint8_t idx[8] = {0};
        for (int k = 0; k < count; k++) {
            const uint8_t *p = rgba + (gy[k] * 4 + gx[k]) * 4;
            if (nonopaque && p[3] < 128) {
                idx[k] = 2;
                continue;
            }
            int local_best = 0x7fffffff;
            int local_k = 0;
            if (nonopaque) {
                int m = dd_etc1_mods[t][1];
                const int vals[3] = {0, m, -m};
                const int ks[3] = {0, 1, 3};
                for (int j = 0; j < 3; j++) {
                    int dr = (int)p[0] - ((int)base[0] + vals[j]);
                    int dg = (int)p[1] - ((int)base[1] + vals[j]);
                    int db = (int)p[2] - ((int)base[2] + vals[j]);
                    int e = dr * dr * 2 + dg * dg * 3 + db * db;
                    if (e < local_best) {
                        local_best = e;
                        local_k = ks[j];
                    }
                }
            } else {
                for (int j = 0; j < 4; j++) {
                    int m = dd_etc1_mods[t][j];
                    int dr = (int)p[0] - ((int)base[0] + m);
                    int dg = (int)p[1] - ((int)base[1] + m);
                    int db = (int)p[2] - ((int)base[2] + m);
                    int e = dr * dr * 2 + dg * dg * 3 + db * db;
                    if (e < local_best) {
                        local_best = e;
                        local_k = j;
                    }
                }
            }
            idx[k] = (uint8_t)local_k;
            err += local_best;
            if (err >= best_err) {
                stop = true;
                break;
            }
        }
        if (!stop && err < best_err) {
            best_err = err;
            best_t = t;
            for (int k = 0; k < count && k < 8; k++)
                best_idx[k] = idx[k];
            if (best_err == 0)
                break;
        }
    }
    for (int k = 0; k < count; k++)
        out_idx[gx[k] * 4 + gy[k]] = best_idx[k];
    *out_table = best_t;
}

/*
 * Encode one 4x4 RGBA block (row-major, 4 bytes per texel) to an 8-byte ETC2 RGB or RGB8_A1
 * block. With punchthrough set, alpha < 128 becomes transparent (ETC2_R8G8B8A1); otherwise alpha
 * is ignored and the output is ETC2_R8G8B8.
 */
static void dd_encode_etc_rgb(const uint8_t rgba[64], bool punchthrough, uint8_t out[8])
{
    bool has_transparent = false;
    if (punchthrough) {
        for (int i = 0; i < 16; i++) {
            if (rgba[i * 4 + 3] < 128) {
                has_transparent = true;
                break;
            }
        }
    }
    bool nonopaque = punchthrough && has_transparent;
    int flip = dd_choose_flip(rgba, nonopaque);

    long sum[2][3] = {{0, 0, 0}, {0, 0, 0}};
    int count[2] = {0, 0};
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            const uint8_t *p = rgba + (y * 4 + x) * 4;
            if (nonopaque && p[3] < 128)
                continue;
            int sub = flip ? (y >= 2) : (x >= 2);
            sum[sub][0] += p[0];
            sum[sub][1] += p[1];
            sum[sub][2] += p[2];
            count[sub]++;
        }
    }
    float avg[2][3];
    for (int s = 0; s < 2; s++) {
        for (int c = 0; c < 3; c++)
            avg[s][c] = count[s] ? (float)sum[s][c] / (float)count[s] : 0.0f;
    }
    if (nonopaque) {
        if (count[0] == 0)
            memcpy(avg[0], avg[1], sizeof(avg[0]));
        if (count[1] == 0)
            memcpy(avg[1], avg[0], sizeof(avg[1]));
    }

    int base0_5[3], base1_5[3], base0_4[3], base1_4[3];
    int delta[3] = {0, 0, 0};
    float err_diff = 0.0f, err_ind = 0.0f;
    for (int c = 0; c < 3; c++) {
        dd_choose_diff_base(avg[0][c] * 31.0f / 255.0f, avg[1][c] * 31.0f / 255.0f,
                            &base0_5[c], &base1_5[c]);
        delta[c] = base1_5[c] - base0_5[c];
        float d0 = (float)dd_expand5(base0_5[c]) - avg[0][c];
        float d1 = (float)dd_expand5(base1_5[c]) - avg[1][c];
        err_diff += d0 * d0 + d1 * d1;

        base0_4[c] = dd_clamp_int((int)(avg[0][c] * 15.0f / 255.0f + 0.5f), 0, 15);
        base1_4[c] = dd_clamp_int((int)(avg[1][c] * 15.0f / 255.0f + 0.5f), 0, 15);
        d0 = (float)dd_expand4(base0_4[c]) - avg[0][c];
        d1 = (float)dd_expand4(base1_4[c]) - avg[1][c];
        err_ind += d0 * d0 + d1 * d1;
    }

    /* ETC2 RGB8_A1 has no individual mode: its block mode bit is the opaque flag. */
    bool differential = punchthrough || err_diff <= err_ind;
    uint8_t base[2][3];
    for (int s = 0; s < 2; s++) {
        for (int c = 0; c < 3; c++) {
            if (differential)
                base[s][c] = (uint8_t)dd_expand5(s ? base1_5[c] : base0_5[c]);
            else
                base[s][c] = (uint8_t)dd_expand4(s ? base1_4[c] : base0_4[c]);
        }
    }

    uint8_t indices[16];
    memset(indices, 0, sizeof(indices));
    int gx[2][8], gy[2][8];
    int gn[2] = {0, 0};
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++) {
            int sub = flip ? (y >= 2) : (x >= 2);
            int k = gn[sub]++;
            gx[sub][k] = x;
            gy[sub][k] = y;
        }
    }

    int tcw[2] = {0, 0};
    for (int sub = 0; sub < 2; sub++)
        dd_choose_table(rgba, base[sub], gx[sub], gy[sub], gn[sub], nonopaque, indices, &tcw[sub]);

    if (differential) {
        for (int c = 0; c < 3; c++)
            out[c] = (uint8_t)((base0_5[c] << 3) | (delta[c] & 7));
    } else {
        for (int c = 0; c < 3; c++)
            out[c] = (uint8_t)((base0_4[c] << 4) | base1_4[c]);
    }
    int bit1 = punchthrough ? (nonopaque ? 0 : 1) : (differential ? 1 : 0);
    out[3] = (uint8_t)((tcw[0] << 5) | (tcw[1] << 2) | (bit1 << 1) | flip);

    uint32_t low = 0, high = 0;
    for (int ci = 0; ci < 16; ci++) {
        int idx = indices[ci] & 3;
        low |= (uint32_t)(idx & 1) << ci;
        high |= (uint32_t)((idx >> 1) & 1) << ci;
    }
    uint32_t pix = low | (high << 16);
    out[4] = (uint8_t)(pix >> 24);
    out[5] = (uint8_t)(pix >> 16);
    out[6] = (uint8_t)(pix >> 8);
    out[7] = (uint8_t)pix;
}

/* Encode 16 EAC R11 UNORM values, in column-major (x * 4 + y) order, to an 8-byte block. */
static void dd_eac_encode_r11(const uint8_t vals[16], uint8_t out[8])
{
    uint8_t min = vals[0], max = vals[0];
    bool solid = true;
    for (int i = 1; i < 16; i++) {
        if (vals[i] != vals[0])
            solid = false;
        if (vals[i] < min)
            min = vals[i];
        if (vals[i] > max)
            max = vals[i];
    }
    if (solid) {
        out[0] = vals[0];
        memset(out + 1, 0, 7);
        return;
    }

    int range = (int)max - (int)min;
    int mid = (int)min + range / 2;
    int best_err = 0x7fffffff;
    int best_t = 0, best_mul = 1;
    uint8_t best_idx[16] = {0};

    for (int t = 0; t < 16 && best_err != 0; t++) {
        int mul = ((range * dd_eac_range[t]) >> 16) + 1;
        if (mul > 15)
            mul = 15;
        int err = 0;
        uint8_t idx[16];
        bool worse = false;
        for (int i = 0; i < 16; i++) {
            int target = vals[i];
            int local_best = 0x7fffffff;
            uint8_t bi = 0;
            for (int j = 0; j < 8; j++) {
                int cand = mid + dd_eac_mods[t][j] * mul;
                if (cand < 0)
                    cand = 0;
                else if (cand > 255)
                    cand = 255;
                int d = target - cand;
                int e = d * d;
                if (e < local_best) {
                    local_best = e;
                    bi = (uint8_t)j;
                }
            }
            idx[i] = bi;
            err += local_best;
            if (err >= best_err) {
                worse = true;
                break;
            }
        }
        if (!worse && err < best_err) {
            best_err = err;
            best_t = t;
            best_mul = mul;
            memcpy(best_idx, idx, sizeof(best_idx));
        }
    }

    uint64_t d = ((uint64_t)mid << 56) |
                 ((uint64_t)(best_mul & 0xf) << 52) |
                 ((uint64_t)(best_t & 0xf) << 48);
    for (int i = 0; i < 16; i++)
        d |= (uint64_t)(best_idx[i] & 7) << (45 - 3 * i);
    for (int j = 0; j < 8; j++)
        out[j] = (uint8_t)((d >> (56 - 8 * j)) & 0xff);
}

static inline float dd_half_to_float(uint16_t h)
{
    uint32_t sign = (uint32_t)(h & 0x8000u) << 16;
    uint32_t exp = (h >> 10) & 0x1fu;
    uint32_t mant = h & 0x3ffu;
    uint32_t bits;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            exp = 1;
            while (!(mant & 0x400u)) {
                mant <<= 1;
                exp--;
            }
            mant &= 0x3ffu;
            bits = sign | ((exp + 112u) << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7f800000u | (mant << 13);
    } else {
        bits = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float f;
    memcpy(&f, &bits, sizeof(f));
    return f;
}

/* Unsigned 5-bit-exponent float field used by VK_FORMAT_B10G11R11_UFLOAT_PACK32. */
static inline uint32_t dd_pack_ufloat_field(float f, int mantissa_bits)
{
    uint32_t bits;
    memcpy(&bits, &f, sizeof(bits));
    uint32_t exp_bits = (bits >> 23) & 0xffu;
    if (f <= 0.0f || exp_bits == 0)
        return 0;
    if (exp_bits == 0xffu)
        return (30u << mantissa_bits) | ((1u << mantissa_bits) - 1u);
    int exp = (int)exp_bits - 127;
    uint32_t mant = bits & 0x7fffffu;
    int e = exp + 15;
    if (e <= 0)
        return 0;
    int shift = 23 - mantissa_bits;
    uint32_t m = (mant + (1u << (shift - 1))) >> shift;
    if (m >= (1u << mantissa_bits)) {
        m = 0;
        e++;
    }
    if (e >= 31) {
        e = 30;
        m = (1u << mantissa_bits) - 1u;
    }
    return ((uint32_t)e << mantissa_bits) | m;
}

static inline uint32_t dd_pack_r11g11b10(uint16_t r, uint16_t g, uint16_t b)
{
    uint32_t rv = dd_pack_ufloat_field(dd_half_to_float(r), 6);
    uint32_t gv = dd_pack_ufloat_field(dd_half_to_float(g), 6);
    uint32_t bv = dd_pack_ufloat_field(dd_half_to_float(b), 5);
    return (rv & 0x7ffu) | ((gv & 0x7ffu) << 11) | ((bv & 0x3ffu) << 22);
}

/* Encode 16 signed EAC R11 SNORM values (two's complement bytes) to an 8-byte block. */
static void dd_eac_encode_r11_signed(const uint8_t vals[16], uint8_t out[8])
{
    int v[16];
    int min = 127, max = -127;
    bool solid = true;
    for (int i = 0; i < 16; i++) {
        v[i] = (int)(int8_t)vals[i];
        if (v[i] < -127)
            v[i] = -127;
        if (v[i] != v[0])
            solid = false;
        if (v[i] < min)
            min = v[i];
        if (v[i] > max)
            max = v[i];
    }
    if (solid) {
        out[0] = (uint8_t)(int8_t)v[0];
        memset(out + 1, 0, 7);
        return;
    }

    int range = max - min;
    int mid = min + range / 2;
    int best_err = 0x7fffffff;
    int best_t = 0, best_mul = 1;
    uint8_t best_idx[16] = {0};

    for (int t = 0; t < 16 && best_err != 0; t++) {
        int mul = ((range * dd_eac_range[t]) >> 16) + 1;
        if (mul > 15)
            mul = 15;
        int err = 0;
        uint8_t idx[16];
        bool worse = false;
        for (int i = 0; i < 16; i++) {
            int local_best = 0x7fffffff;
            uint8_t bi = 0;
            for (int j = 0; j < 8; j++) {
                int cand = mid + dd_eac_mods[t][j] * mul;
                if (cand < -127)
                    cand = -127;
                else if (cand > 127)
                    cand = 127;
                int d = v[i] - cand;
                int e = d * d;
                if (e < local_best) {
                    local_best = e;
                    bi = (uint8_t)j;
                }
            }
            idx[i] = bi;
            err += local_best;
            if (err >= best_err) {
                worse = true;
                break;
            }
        }
        if (!worse && err < best_err) {
            best_err = err;
            best_t = t;
            best_mul = mul;
            memcpy(best_idx, idx, sizeof(best_idx));
        }
    }

    uint64_t d = ((uint64_t)(uint8_t)(int8_t)mid << 56) |
                 ((uint64_t)(best_mul & 0xf) << 52) |
                 ((uint64_t)(best_t & 0xf) << 48);
    for (int i = 0; i < 16; i++)
        d |= (uint64_t)(best_idx[i] & 7) << (45 - 3 * i);
    for (int j = 0; j < 8; j++)
        out[j] = (uint8_t)((d >> (56 - 8 * j)) & 0xff);
}

/* ETC2 RGBA8: 8-byte EAC alpha block followed by an 8-byte ETC2 RGB block. */
static void dd_encode_etc_rgba8(const uint8_t rgba[64], uint8_t out[16])
{
    uint8_t alpha[16];
    for (int y = 0; y < 4; y++) {
        for (int x = 0; x < 4; x++)
            alpha[x * 4 + y] = rgba[(y * 4 + x) * 4 + 3];
    }
    dd_eac_encode_r11(alpha, out);
    dd_encode_etc_rgb(rgba, false, out + 8);
}

#endif
