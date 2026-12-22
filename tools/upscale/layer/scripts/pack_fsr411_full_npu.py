#!/usr/bin/env python3
"""Pack genuine AMD FSR 4.1.1 Full INT8 (12-block U-Net, pass-03..pass-25) into
zero-copy halo-aware QNN HTP v81/v79 .wpack binaries:
  - fsr411_full_zc_s8.wpack : pure symmetric SFIXED_POINT_8 end-to-end (0 Convert ops!)
  - fsr411_full_zc_i8.wpack : UFIXED_POINT_8 core fallback (if HTP rejects any S8 op)

Uses 100% genuine AMD FidelityFX FSR 4.1.1 Full INT8 weights & biases extracted from:
  - refs/vela/npu/graphs/params/performance/params_n1.pkl
  - refs/vela/npu/graphs/params/performance/p13_w.npz
  - app/src/main/assets/fsr4/fsr411_full/performance/initializers.bin

Input  tensor (zero-copy AHB+0)         : SFIXED_POINT_8 [1, 542, 962, 16] (scale=1.0, offset=0)
Output tensor (zero-copy AHB+8343552)   : SFIXED_POINT_8 [1, 542, 962, 16] (scale=1.0, offset=0)

Before either file is written, both packs are read back from their bytes and run
through a QNN graph simulator on a 32x64 input: each must match a numpy integer
reference of the shader math (correlation > 0.998), keep its 1-px output halo at
zero, and give the same output as the other variant.
"""
import argparse
import hashlib
import os
import pickle
import struct
import sys
import tempfile
from pathlib import Path
import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))
from pack_fsr412_lite_weights import WPK_MAGIC, WPK_VERSION, PASS0_PAD
from build_fsr412_lite_tiers import (
    ZcGraphPacker,
    TK_APP_WRITE, TK_APP_READ, TK_NATIVE, TK_STATIC_U8, TK_STATIC_S32,
    TK_APP_WRITE_S8, TK_APP_READ_S8, TK_NATIVE_S8, TK_STATIC_S8,
    OP_CONV2D, OP_RELU, OP_ADD, OP_CONCAT, OP_SLICE_CH, OP_DEPTH_TO_SPACE,
    OP_CONVERT, OP_SLICE_HW, OP_PAD_HW,
)


def _sb(w: int):
    return [((w >> (8 * i)) & 0xFF) - (256 if (w >> (8 * i)) & 0x80 else 0) for i in range(4)]


def _s32(v: int) -> int:
    return v - (1 << 32) if (v & 0x80000000) else v


def _put(W: np.ndarray, o: int, words):
    for (ib, dy, dx), w in words:
        for i, b in enumerate(_sb(w)):
            W[o, ib + i, dy, dx] = b


# params_n1.pkl comes from an outside checkout, so it is read as plain data only: Python containers and
# numbers plus numpy arrays/scalars. Any other class or function named in the file is refused, not called.
PKL_DATA_GLOBALS = {
    ("builtins", "set"), ("builtins", "frozenset"), ("__builtin__", "set"), ("__builtin__", "frozenset"),
    ("collections", "OrderedDict"), ("_codecs", "encode"),
    ("numpy", "dtype"), ("numpy", "ndarray"),
    ("numpy.core.multiarray", "_reconstruct"), ("numpy._core.multiarray", "_reconstruct"),
    ("numpy.core.multiarray", "scalar"), ("numpy._core.multiarray", "scalar"),
    ("numpy.core.numeric", "_frombuffer"), ("numpy._core.numeric", "_frombuffer"),
}


class DataOnlyUnpickler(pickle.Unpickler):
    def find_class(self, module, name):
        if (module, name) not in PKL_DATA_GLOBALS:
            raise pickle.UnpicklingError(f"refusing {module}.{name}: only plain data is loaded from a weights pickle")
        return super().find_class(module, name)


def load_fsr411_full_weights(vela_params: Path, initializers: Path):
    with open(vela_params / "params_n1.pkl", "rb") as f:
        P = DataOnlyUnpickler(f).load()
    INIT = initializers.read_bytes()
    p13_npz = np.load(vela_params / "p13_w.npz", allow_pickle=False)

    def i32(uidx, n):
        return np.array(struct.unpack_from(f"<{n}i", INIT, 4 * uidx), dtype=np.int64)

    def gblk(p):
        q = P[p]; c = q["cons"]
        w1 = np.zeros((16, 16, 3, 3), np.int64)
        w2 = np.zeros((32, 16, 1, 1), np.int64)
        w3 = np.zeros((16, 32, 1, 1), np.int64)
        for o, d in q["W1"].items(): _put(w1, o, [((4 * j, dy, dx), w) for (dy, dx, j), w in d.items()])
        for o, d in q["W2"].items(): _put(w2, o, [((4 * j, 0, 0), w) for j, w in d.items()])
        for o, d in q["W3"].items(): _put(w3, o, [((4 * j, 0, 0), w) for j, w in d.items()])
        R = int(round(c["ar"] / c["ab"]))
        sh = c["D"].bit_length() - 1
        return dict(
            kind="g", s1=int(c["s1"]), s2=int(c["s2"]),
            w1=w1, b1=i32(q["b1"], 16),
            w2=w2, b2=i32(q["b2"], 32),
            w3=w3, b3=i32(q["b3"], 16),
            sf=np.full(16, sh, np.int64), R=np.full(16, R, np.int64), lo=16,
        )

    def hblk(p):
        q = P[p]; W, B = q["W"], q["bias"]
        w1 = np.zeros((16, 16, 3, 3), np.int64)
        w2 = np.zeros((64, 32, 1, 1), np.int64)
        w3 = np.zeros((32, 64, 1, 1), np.int64)
        for o, d in W[1].items(): _put(w1, o, [((4 * j, dy, dx), w) for (_, dy, dx, j), w in d.items()])
        for o, d in W[2].items(): _put(w2, o, [((4 * j + (16 if t == "b" else 0), 0, 0), w) for (t, j), w in d.items()])
        for o, d in W[3].items(): _put(w3, o, [((4 * (j - 4), 0, 0), w) for (_, j), w in d.items()])
        bb = lambda k, n: np.array([_s32(B[k][o]) for o in range(n)], np.int64)
        return dict(
            kind="h", s1=int(q["s1"]), s2=int(q["s2"]),
            w1=w1, b1=bb(1, 16), w2=w2, b2=bb(2, 64), w3=w3, b3=bb(3, 32),
            sf=np.array([q["sfR"][o // 4][0] for o in range(32)], np.int64),
            R=np.array([q["sfR"][o // 4][1] for o in range(32)], np.int64),
            lo=16,
        )

    def iblk(p):
        q = P[p]
        w1 = np.zeros((32, 16, 3, 3), np.int64)
        for t in range(9):
            for o in range(32):
                w1[o, :, t // 3, t % 3] = q["w1"][t][o]
        r = dict(
            kind="i", s1=int(q["s1"]), s2=int(q["s2"]),
            w1=w1, b1=np.array(q["b1"], np.int64),
            w2=np.array(q["w2"], np.int64)[:, :, None, None], b2=np.array(q["b2"], np.int64),
            w3=np.array(q["w3"], np.int64)[:, :, None, None], b3=np.array(q["b3"], np.int64),
            sf=np.array([q["sh"][o >> 5] for o in range(64)], np.int64),
            R=np.array([q["M"][o >> 5] for o in range(64)], np.int64),
            lo=32, group=2,
        )
        if p == "p19":
            r["w4"] = np.concatenate([np.array(q["w4"][sp], np.int64) for sp in range(4)])[:, :, None, None]
            r["b4"] = np.tile(np.array(q["b4"], np.int64), 4)
            r["t_sf"], r["t_R"] = 9, 256
        return r

    def h23blk():
        q = P["p23"]
        w1 = np.zeros((16, 16, 3, 3), np.int64)
        w2 = np.zeros((64, 32, 1, 1), np.int64)
        w3 = np.zeros((32, 64, 1, 1), np.int64)
        w4 = np.zeros((64, 32, 1, 1), np.int64)
        for o, (b, d) in enumerate(q["S1"]): _put(w1, o, [((4 * k, dy, dx), w) for (dy, dx, k), w in d.items()])
        for o, (b, d) in enumerate(q["S2"]): _put(w2, o, [((4 * k + (16 if t == "b" else 0), 0, 0), w) for (t, k), w in d.items()])
        for o, (b, d) in enumerate(q["S3"]): _put(w3, o, [((4 * k, 0, 0), w) for k, w in d.items()])
        b4 = np.zeros(64, np.int64)
        for (dy, dx, oc), (b, d) in q["S4"].items():
            _put(w4, (2 * dy + dx) * 16 + oc, [((4 * k, 0, 0), w) for k, w in d.items()])
            b4[(2 * dy + dx) * 16 + oc] = b
        return dict(
            kind="h", s1=8, s2=8,
            w1=w1, b1=np.array([b for b, _ in q["S1"]], np.int64),
            w2=w2, b2=np.array([b for b, _ in q["S2"]], np.int64),
            w3=w3, b3=np.array([b for b, _ in q["S3"]], np.int64),
            sf=np.full(32, 9, np.int64), R=np.full(32, 256, np.int64), lo=16,
            w4=w4, b4=b4, t_sf=7, t_R=128,
        )

    def h07():
        W, bias = P["p07"]
        w = np.zeros((32, 16, 2, 2), np.int64)
        for o, d in W.items(): _put(w, o, [((4 * j, dy, dx), v) for (dy, dx, j), v in d.items()])
        return dict(kind="d", w=w, b=np.array([_s32(bias[o]) for o in range(32)], np.int64), sh=7)

    L = {}
    for p in ("p03", "p05", "p25"):
        L[p] = gblk(p)
    L["p07"] = h07()
    L["p13"] = dict(
        kind="d",
        w=p13_npz["w"].astype(np.int64),
        b=p13_npz["b"].astype(np.int64),
        sh=int(p13_npz["sh"]),
    )
    for p in ("p09", "p11", "p21"):
        L[p] = hblk(p)
    for p in ("p15", "p17", "p19"):
        L[p] = iblk(p)
    L["p23"] = h23blk()
    return L


def emit_block(gp: ZcGraphPacker, v: dict, y_id: int, use_s8: bool):
    """Emit one exact FSR 4.1.1 Full residual block (g, h, or i) in QNN fixed-point math.

    Every activation tensor returned has scale = 1.0 (real = 1.0 * int8_val) so all
    skips, concats, and downstream blocks share exact unit scale!
    For half-scale residual channels (R / 2^sf == 0.5), we scale the conv3 weights by
    2^-(sf-1) and sum with y (scale=1.0) into an Add output of scale=2.0 — which has
    exact integer value round((conv3_acc + 2^(sf-1)*y) / 2^sf)! If a block has mixed
    halves (one half 1.0, one half 0.5), we emit two halves with matched output scale
    via a 1x1 identity/scale-1.0 re-anchoring or keep split halves (zero precision loss!).
    Wait: even cleaner — if we use scale=1.0 on y, notice for Add(conv3, y):
      - R/2^sf == 1.0 -> conv3(s_w = 2^-sf, s_out = 2.0) + y(s=1.0) -> out(s=1.0)
      - R/2^sf == 0.5 -> conv3(s_w = 2^-(sf-1), s_out = 2.0) + y(s=1.0) -> out(s=2.0)
    And ANY tensor with s=2.0 simply feeds the next Conv2d with s_w_eff = s_w / s_in,
    OR when we need two halves to have equal scale before Concat, we pass the scale-2.0
    half through a 1-to-1 scale-preserving Conv? No! Even simpler: keep (y_lo, y_hi)
    as a pair of tensors whenever their scales differ — ZERO extra ops!
    """
    raise NotImplementedError


def emit_conv_from_pair(gp: ZcGraphPacker, y_pair, w_oihw: np.ndarray, b_i32: np.ndarray,
                        sh: int, s_out: float, stride: int, pad: int, use_s8: bool):
    """Run Conv2d when input is either a single tensor id or a (lo_id, hi_id) pair
    with potentially different scales (s_lo vs s_hi) — zero extra ops when scales match!"""
    if isinstance(y_pair, int):
        s_in = gp.tensors[y_pair]["scale"]
        return gp.conv2d_exact(y_pair, w_oihw.astype(np.int8), b_i32.astype(np.int32),
                               s_w=(2.0 ** -sh) / s_in, s_out=s_out, stride=stride, pad=pad, use_s8=use_s8)
    lo_id, hi_id = y_pair
    s_lo = gp.tensors[lo_id]["scale"]
    s_hi = gp.tensors[hi_id]["scale"]
    c_lo = gp.tensors[lo_id]["dims"][3]
    if abs(s_lo - s_hi) < 1e-12:
        cat = gp.concat_c(lo_id, hi_id, s_out=s_lo, use_s8=use_s8)
        return gp.conv2d_exact(cat, w_oihw.astype(np.int8), b_i32.astype(np.int32),
                               s_w=(2.0 ** -sh) / s_lo, s_out=s_out, stride=stride, pad=pad, use_s8=use_s8)
    # Different scales (e.g. s_lo=1.0, s_hi=2.0): split input-channel conv into 2 exact convs + Add!
    # (Same exact trick as FSR 4.1.2 Lite up_lo + up_hi — 0 precision loss, 0 Convert ops!)
    Co = w_oihw.shape[0]
    p_lo = gp.conv2d_exact(lo_id, w_oihw[:, :c_lo, :, :].astype(np.int8), b_i32.astype(np.int32),
                           s_w=(2.0 ** -sh) / s_lo, s_out=2.0 * s_out, stride=stride, pad=pad, use_s8=use_s8)
    p_hi = gp.conv2d_exact(hi_id, w_oihw[:, c_lo:, :, :].astype(np.int8), np.zeros(Co, dtype=np.int32),
                           s_w=(2.0 ** -sh) / s_hi, s_out=2.0 * s_out, stride=stride, pad=pad, use_s8=use_s8)
    return gp.add(p_lo, p_hi, s_out=s_out, use_s8=use_s8)


def emit_res_add(gp: ZcGraphPacker, m_id: int, y_id: int, w3: np.ndarray, b3: np.ndarray,
                 sf: int, R: int, use_s8: bool) -> int:
    """Emit out = clamp(round((conv(m, w3) + b3 + R * y) / 2^sf), -128, 127).
    Exact for both R/2^sf == 1.0 (s_out = s_y) and R/2^sf == 0.5 (s_out = 2 * s_y)!
    """
    s_m = gp.tensors[m_id]["scale"]
    s_y = gp.tensors[y_id]["scale"]
    ratio = R / float(1 << sf)
    if abs(ratio - 1.0) < 1e-9:
        # real_conv = s_y * (conv3_acc / 2^sf), real_y = s_y * y -> sum / s_y = (conv3_acc + 2^sf * y) / 2^sf
        f = gp.conv2d_exact(m_id, w3.astype(np.int8), b3.astype(np.int32),
                            s_w=(s_y * (2.0 ** -sf)) / s_m, s_out=2.0 * s_y, stride=1, pad=0, use_s8=use_s8)
        return gp.add(f, y_id, s_out=s_y, use_s8=use_s8)
    elif abs(ratio - 0.5) < 1e-9:
        # real_conv = s_y * (conv3_acc / 2^(sf-1)), real_y = s_y * y -> sum / (2*s_y) = (conv3_acc + 2^(sf-1)*y) / 2^sf
        f = gp.conv2d_exact(m_id, w3.astype(np.int8), b3.astype(np.int32),
                            s_w=(s_y * (2.0 ** -(sf - 1))) / s_m, s_out=2.0 * s_y, stride=1, pad=0, use_s8=use_s8)
        return gp.add(f, y_id, s_out=2.0 * s_y, use_s8=use_s8)
    else:
        raise ValueError(f"Unexpected residual ratio R={R} sf={sf} ({ratio})")


def emit_gblk(gp: ZcGraphPacker, v: dict, y_id: int, use_s8: bool) -> int:
    s_y = gp.tensors[y_id]["scale"]
    h = gp.conv2d_exact(y_id, v["w1"].astype(np.int8), v["b1"].astype(np.int32),
                        s_w=(2.0 ** -v["s1"]) / s_y, s_out=1.0, stride=1, pad=1, use_s8=use_s8)
    m = gp.relu(gp.conv2d_exact(h, v["w2"].astype(np.int8), v["b2"].astype(np.int32),
                                s_w=2.0 ** -v["s2"], s_out=1.0, stride=1, pad=0, use_s8=use_s8), use_s8=use_s8)
    return emit_res_add(gp, m, y_id, v["w3"], v["b3"], int(v["sf"][0]), int(v["R"][0]), use_s8)


def emit_hblk(gp: ZcGraphPacker, v: dict, y_pair, use_s8: bool):
    """32-ch block (p09, p11, p21, p23): keep unified 32-ch tensor whenever lo & hi share scale & residual ratio!"""
    unified_in = isinstance(y_pair, int)
    if unified_in:
        y_lo = gp.slice_ch(y_pair, 0, 16, use_s8=use_s8)
        y_hi = gp.slice_ch(y_pair, 16, 32, use_s8=use_s8)
    else:
        y_lo, y_hi = y_pair
    s_lo = gp.tensors[y_lo]["scale"]
    s_hi = gp.tensors[y_hi]["scale"]
    # Match h's scale to y_hi's scale so Concat(h, y_hi) -> single unified full-width 32->64 HMX Conv2d (0 split)!
    h = gp.conv2d_exact(y_lo, v["w1"].astype(np.int8), v["b1"].astype(np.int32),
                        s_w=(s_hi * (2.0 ** -v["s1"])) / s_lo, s_out=s_hi, stride=1, pad=1, use_s8=use_s8)
    m_pre = emit_conv_from_pair(gp, (h, y_hi), v["w2"], v["b2"], v["s2"], s_out=1.0, stride=1, pad=0, use_s8=use_s8)
    m = gp.relu(m_pre, use_s8=use_s8)

    sf_lo, R_lo = int(v["sf"][0]), int(v["R"][0])
    sf_hi, R_hi = int(v["sf"][16]), int(v["R"][16])
    # Fast full-width 32-ch HMX path when input is unified and lo/hi have identical (sf, R)!
    if unified_in and sf_lo == sf_hi and R_lo == R_hi:
        return emit_res_add(gp, m, y_pair, v["w3"], v["b3"], sf_lo, R_lo, use_s8)

    out_lo = emit_res_add(gp, m, y_lo, v["w3"][:16], v["b3"][:16], sf_lo, R_lo, use_s8)
    out_hi = emit_res_add(gp, m, y_hi, v["w3"][16:], v["b3"][16:], sf_hi, R_hi, use_s8)
    # Re-unify immediately whenever out_lo & out_hi land on the same scale (e.g., p11 -> E2)!
    s_olo = gp.tensors[out_lo]["scale"]
    s_ohi = gp.tensors[out_hi]["scale"]
    if abs(s_olo - s_ohi) < 1e-12:
        return gp.concat_c(out_lo, out_hi, s_out=s_olo, use_s8=use_s8)
    return (out_lo, out_hi)


def emit_iblk(gp: ZcGraphPacker, v: dict, y_pair, use_s8: bool):
    """64-ch bottleneck block (p15, p17, p19): native group=2 3x3 conv + full-width 64-ch HMX residual when unified!"""
    unified_in = isinstance(y_pair, int)
    if unified_in:
        y_lo = gp.slice_ch(y_pair, 0, 32, use_s8=use_s8)
        y_hi = gp.slice_ch(y_pair, 32, 64, use_s8=use_s8)
    else:
        y_lo, y_hi = y_pair
    s_lo = gp.tensors[y_lo]["scale"]
    s_hi = gp.tensors[y_hi]["scale"]
    # Native QNN Conv2d group=2 + scale matched to y_hi so Concat(h, y_hi) -> single full-width 64->128 HMX Conv2d!
    h = gp.conv2d_exact(y_lo, v["w1"].astype(np.int8), v["b1"].astype(np.int32),
                        s_w=(s_hi * (2.0 ** -v["s1"])) / s_lo, s_out=s_hi, stride=1, pad=1, use_s8=use_s8, group=2)
    m_pre = emit_conv_from_pair(gp, (h, y_hi), v["w2"], v["b2"], v["s2"], s_out=1.0, stride=1, pad=0, use_s8=use_s8)
    m = gp.relu(m_pre, use_s8=use_s8)

    sf_lo, R_lo = int(v["sf"][0]), int(v["R"][0])
    sf_hi, R_hi = int(v["sf"][32]), int(v["R"][32])
    if unified_in and sf_lo == sf_hi and R_lo == R_hi:
        return emit_res_add(gp, m, y_pair, v["w3"], v["b3"], sf_lo, R_lo, use_s8)

    out_lo = emit_res_add(gp, m, y_lo, v["w3"][:32], v["b3"][:32], sf_lo, R_lo, use_s8)
    out_hi = emit_res_add(gp, m, y_hi, v["w3"][32:], v["b3"][32:], sf_hi, R_hi, use_s8)
    # Re-unify immediately whenever out_lo & out_hi land on the same scale (e.g., p17 -> F2)!
    s_olo = gp.tensors[out_lo]["scale"]
    s_ohi = gp.tensors[out_hi]["scale"]
    if abs(s_olo - s_ohi) < 1e-12:
        return gp.concat_c(out_lo, out_hi, s_out=s_olo, use_s8=use_s8)
    return (out_lo, out_hi)


def emit_tail(gp: ZcGraphPacker, v: dict, y_pair, res_pair, use_s8: bool):
    """Emit upsample tail: clamp(round((d2s(conv1x1(y, w4, b4)) + t_R * res) / 2^t_sf), -128, 127).
    Handles res as either a single tensor (X2, 16ch) or a pair (E2_lo, E2_hi, 32ch with possibly different scales!).
    """
    t_sf = int(v["t_sf"])
    t_R = int(v["t_R"])
    ratio = t_R / float(1 << t_sf)
    assert abs(ratio - 1.0) < 1e-9 or abs(ratio - 0.5) < 1e-9

    if isinstance(res_pair, int):
        s_r = gp.tensors[res_pair]["scale"]
        eff_sh = t_sf if abs(ratio - 1.0) < 1e-9 else (t_sf - 1)
        # Produce conv4 scaled by s_r * 2^-eff_sh -> d2s -> Add with res_pair
        # Because emit_conv_from_pair uses (2^-sh)/s_in, absorb s_r into s_out!
        # Wait: simpler: conv4 outputs scale = 2.0, then we want real(conv4) = s_r * acc / 2^eff_sh.
        # Since s_r is always a power of 2 (1, 2, 4, ...), eff_sh - log2(s_r) is exact integer!
        r_pow = int(round(np.log2(s_r)))
        assert abs(s_r - (2.0 ** r_pow)) < 1e-12
        c4 = emit_conv_from_pair(gp, y_pair, v["w4"], v["b4"], eff_sh - r_pow,
                                 s_out=2.0 * s_r, stride=1, pad=0, use_s8=use_s8)
        d2 = gp.depth_to_space(c4, block=2, use_s8=use_s8)
        s_out = s_r if abs(ratio - 1.0) < 1e-9 else (2.0 * s_r)
        return gp.add(d2, res_pair, s_out=s_out, use_s8=use_s8)

    # res_pair is (E2_lo, E2_hi) -> split 4 spatial DCR groups for lo (16ch) and hi (16ch)!
    r_lo, r_hi = res_pair
    C_total = v["w4"].shape[0] // 4
    C_half = C_total // 2
    idx_lo = np.concatenate([np.arange(sp * C_total, sp * C_total + C_half) for sp in range(4)])
    idx_hi = np.concatenate([np.arange(sp * C_total + C_half, (sp + 1) * C_total) for sp in range(4)])
    eff_sh = t_sf if abs(ratio - 1.0) < 1e-9 else (t_sf - 1)

    outs = []
    for r_id, idx in ((r_lo, idx_lo), (r_hi, idx_hi)):
        s_r = gp.tensors[r_id]["scale"]
        r_pow = int(round(np.log2(s_r)))
        assert abs(s_r - (2.0 ** r_pow)) < 1e-12
        c4 = emit_conv_from_pair(gp, y_pair, v["w4"][idx], v["b4"][idx], eff_sh - r_pow,
                                 s_out=2.0 * s_r, stride=1, pad=0, use_s8=use_s8)
        d2 = gp.depth_to_space(c4, block=2, use_s8=use_s8)
        s_out = s_r if abs(ratio - 1.0) < 1e-9 else (2.0 * s_r)
        outs.append(gp.add(d2, r_id, s_out=s_out, use_s8=use_s8))
    return (outs[0], outs[1])


def build_fsr411_full_wpack(L: dict, name: str, native_s8: bool) -> bytes:
    gp = ZcGraphPacker()
    s8 = bool(native_s8)
    nh, nw = 540, 960
    nh2, nw2 = 542, 962

    # Input: [1, 542, 962, 16] SFIXED_POINT_8 (scale=1.0, offset=0) at AHB + 0
    x_raw = gp.add_act_s8(nh2, nw2, 16, 1.0, kind=TK_APP_WRITE_S8)
    x_crop = gp.slice_hw_s8(x_raw, 1, nh + 1, 1, nw + 1)
    x0 = x_crop if s8 else gp.convert_s8_to_u8(x_crop)

    # Full 12-block AMD FSR 4.1.1 U-Net (p03..p25)
    x1 = emit_gblk(gp, L["p03"], x0, s8)
    x2 = emit_gblk(gp, L["p05"], x1, s8)
    d0 = emit_conv_from_pair(gp, x2, L["p07"]["w"], L["p07"]["b"], L["p07"]["sh"],
                             s_out=1.0, stride=2, pad=0, use_s8=s8)
    e1 = emit_hblk(gp, L["p09"], d0, s8)
    e2 = emit_hblk(gp, L["p11"], e1, s8)
    f0 = emit_conv_from_pair(gp, e2, L["p13"]["w"], L["p13"]["b"], L["p13"]["sh"],
                             s_out=1.0, stride=2, pad=0, use_s8=s8)
    f1 = emit_iblk(gp, L["p15"], f0, s8)
    f2 = emit_iblk(gp, L["p17"], f1, s8)
    f3 = emit_iblk(gp, L["p19"], f2, s8)
    g0 = emit_tail(gp, L["p19"], f3, e2, s8)
    g1 = emit_hblk(gp, L["p21"], g0, s8)
    g2 = emit_hblk(gp, L["p23"], g1, s8)
    h0 = emit_tail(gp, L["p23"], g2, x2, s8)
    out_core = emit_gblk(gp, L["p25"], h0, s8)

    # Pad 1-px halo border (constant 0.0f -> int8(0)!) directly into APP_READ_S8 [1, 542, 962, 16]
    if s8:
        out_id = gp.pad_hw_s8(out_core, 1, 1, 1, 1, out_kind=TK_APP_READ_S8)
    else:
        out_pad = gp.pad_hw_u8(out_core, 1, 1, 1, 1)
        out_id = gp.convert_u8_to_s8(out_pad, out_kind=TK_APP_READ_S8)

    s_out_final = gp.tensors[out_id]["scale"]
    hdr = struct.pack(
        "<QIIIIIIIIIIffII",
        WPK_MAGIC, WPK_VERSION,
        nh2, nw2, 16,
        nh2, nw2, 16,
        len(gp.tensors), len(gp.ops),
        x_raw, 1.0, float(s_out_final),
        out_id, len(gp.payload),
    )
    assert len(hdr) == 64

    buf = bytearray(hdr)
    buf.extend(b"\x00" * PASS0_PAD)
    for t in gp.tensors:
        buf.extend(struct.pack(
            "<IIIIIIIfiII",
            t["id"], t["kind"],
            t["dims"][0], t["dims"][1], t["dims"][2], t["dims"][3],
            t["rank"], t["scale"], t["offset"],
            t["data_offset"], t["data_size"],
        ))
    for o in gp.ops:
        buf.extend(struct.pack(
            "<IIIIIIIIII",
            o["op_type"],
            o["in_ids"][0], o["in_ids"][1], o["in_ids"][2],
            o["num_ins"], o["out_id"],
            o["p0"], o["p1"], o["p2"], o["p3"],
        ))
    buf.extend(gp.payload)

    print(f"  packed {name}: {len(buf)} B ({len(gp.tensors)} tensors, {len(gp.ops)} ops, "
          f"s_out={s_out_final}, sha256={hashlib.sha256(buf).hexdigest()[:12]})")
    return bytes(buf)


def publish(path: Path, data: bytes):
    # Stage in a temp dir only this run uses, so another run on the same out_dir cannot rewrite it first.
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent, prefix=f".{path.name}.") as staging:
        tmp = Path(staging) / path.name
        tmp.write_bytes(data)
        os.replace(tmp, path)


HALO = 1
U8_KINDS = (TK_APP_WRITE, TK_APP_READ, TK_NATIVE, TK_STATIC_U8)
STATIC_DTYPES = {TK_STATIC_U8: np.uint8, TK_STATIC_S32: np.int32, TK_STATIC_S8: np.int8}


def parse_wpack(buf: bytes, name: str) -> dict:
    """Read a pack back from its bytes, with the checks fsr4_qnn.c wpack_valid() makes."""
    def fail(msg):
        raise RuntimeError(f"{name}: {msg}")

    (magic, version, ih, iw, ic, oh, ow, oc, n_t, n_o,
     in_id, s_in, s_out, out_id, payload_bytes) = struct.unpack_from("<QIIIIIIIIIIffII", buf, 0)
    t_off = 64 + PASS0_PAD
    o_off = t_off + 44 * n_t
    p_off = o_off + 40 * n_o
    if magic != WPK_MAGIC or version != WPK_VERSION:
        fail("bad magic/version")
    if p_off + payload_bytes != len(buf):
        fail(f"size {len(buf)} != {p_off + payload_bytes}")
    tensors = []
    for i in range(n_t):
        f = struct.unpack_from("<IIIIIIIfiII", buf, t_off + 44 * i)
        t = dict(id=f[0], kind=f[1], dims=list(f[2:6]), rank=f[6], scale=f[7], offset=f[8],
                 data_offset=f[9], data_size=f[10])
        static = t["kind"] in STATIC_DTYPES
        if t["id"] != i or t["kind"] > TK_STATIC_S8 or t["rank"] > 4 or \
                (static and t["data_offset"] + t["data_size"] > payload_bytes):
            fail(f"tensor {i} invalid: {t}")
        tensors.append(t)
    ops = []
    for i in range(n_o):
        f = struct.unpack_from("<IIIIIIIIII", buf, o_off + 40 * i)
        o = dict(op_type=f[0], in_ids=list(f[1:4]), num_ins=f[4], out_id=f[5], p0=f[6], p1=f[7], p2=f[8], p3=f[9])
        if not (OP_CONV2D <= o["op_type"] <= OP_PAD_HW) or not (1 <= o["num_ins"] <= 3) or \
                o["out_id"] >= n_t or any(k >= n_t for k in o["in_ids"][:o["num_ins"]]):
            fail(f"op {i} invalid: {o}")
        ops.append(o)
    if in_id >= n_t or out_id >= n_t:
        fail("input/output id out of range")
    ti, to = tensors[in_id], tensors[out_id]
    if ti["kind"] != TK_APP_WRITE_S8 or to["kind"] != TK_APP_READ_S8:
        fail(f"input/output kinds {ti['kind']}/{to['kind']}")
    if ti["dims"] != [1, ih, iw, ic] or to["dims"] != [1, oh, ow, oc] or ti["scale"] != s_in or to["scale"] != s_out:
        fail("header input/output does not match its tensors")
    # The shaders write the input and read the output as plain int8; the simulator takes them the same way.
    if ti["scale"] != 1.0 or ti["offset"] != 0 or to["offset"] != 0:
        fail(f"input must be scale 1.0 offset 0 and output offset 0, got input {ti['scale']}/{ti['offset']}, "
             f"output offset {to['offset']}")
    return dict(tensors=tensors, ops=ops, payload=buf[p_off:], in_id=in_id, out_id=out_id, s_out=s_out)


ACT_KINDS = (TK_APP_WRITE, TK_APP_READ, TK_NATIVE, TK_APP_WRITE_S8, TK_APP_READ_S8, TK_NATIVE_S8)
OP_NUM_INS = {OP_CONV2D: 3, OP_ADD: 2, OP_CONCAT: 2}


def check_declared_shapes(pk: dict, name: str):
    """QNN builds the graph from the full-size dims in the pack, while the simulator runs a small
    input, so every op's declared output dims must follow from its declared inputs and parameters."""
    T = pk["tensors"]

    def fail(msg):
        raise RuntimeError(f"{name}: {msg}")

    def act(k):
        t = T[k]
        if t["kind"] not in ACT_KINDS or t["rank"] != 4 or t["dims"][0] != 1:
            fail(f"tensor {k} is not a [1, H, W, C] activation: {t}")
        return t["dims"]

    for i, o in enumerate(pk["ops"]):
        ot, ids, (p0, p1, p2, p3) = o["op_type"], o["in_ids"][:o["num_ins"]], (o["p0"], o["p1"], o["p2"], o["p3"])
        if len(ids) != OP_NUM_INS.get(ot, 1):
            fail(f"op {i} type {ot} has {len(ids)} inputs")
        _, H, W, C = act(ids[0])
        bad = False
        if ot == OP_CONV2D:
            wt, bt = T[ids[1]], T[ids[2]]
            kh, kw, ci, co = wt["dims"]
            grp = p2 if p2 > 0 else 1
            bad = wt["kind"] not in (TK_STATIC_U8, TK_STATIC_S8) or wt["rank"] != 4 or \
                bt["kind"] != TK_STATIC_S32 or bt["rank"] != 1 or bt["dims"][0] != co or \
                ci * grp != C or co % grp or p0 < 1 or H + 2 * p1 < kh or W + 2 * p1 < kw
            want = [1, (H + 2 * p1 - kh) // max(p0, 1) + 1, (W + 2 * p1 - kw) // max(p0, 1) + 1, co]
        elif ot in (OP_RELU, OP_CONVERT):
            want = [1, H, W, C]
        elif ot == OP_ADD:
            bad = act(ids[1]) != [1, H, W, C]
            want = [1, H, W, C]
        elif ot == OP_CONCAT:
            d1 = act(ids[1])
            bad = p0 != 3 or d1[:3] != [1, H, W]
            want = [1, H, W, C + d1[3]]
        elif ot == OP_SLICE_CH:
            bad = not 0 <= p0 < p1 <= C
            want = [1, H, W, p1 - p0]
        elif ot == OP_DEPTH_TO_SPACE:
            bad = p0 < 1 or C % (p0 * p0) != 0
            want = [1, H * p0, W * p0, C // max(p0 * p0, 1)]
        elif ot == OP_SLICE_HW:
            bad = not (0 <= p0 < p1 <= H and 0 <= p2 < p3 <= W)
            want = [1, p1 - p0, p3 - p2, C]
        elif ot == OP_PAD_HW:
            want = [1, H + p0 + p1, W + p2 + p3, C]
        else:
            fail(f"op {i} unexpected type {ot}")
        if bad:
            fail(f"op {i} (type {ot}) inputs {[T[k]['dims'] for k in ids]} do not fit its parameters {o}")
        if act(o["out_id"]) != want:
            fail(f"op {i} (type {ot}) declares output {T[o['out_id']]['dims']}, its inputs and parameters give {want}")


def verify_against_shader_ref(L: dict, packs: dict):
    """Run a numpy integer reference of the shader math and a QNN graph simulator for
    each pack (read back from its bytes) on a small 32x64 input. Tensor kinds, scales,
    offsets, static data and op parameters all come from the pack, whose full-size shapes
    are checked first; the full-size crop and pad parameters are carried over to the test size."""
    def rq(a, s, relu=False):
        s = np.asarray(s, np.int64)
        if relu:
            a = np.maximum(a, 0)
        return np.clip((a + (1 << (s - 1)) - 1 + ((a >> s) & 1)) >> s, -128, 127)

    def ref_conv(x, w, b, stride=1, pad=0, group=1):
        O, I, kh, kw = w.shape; H, Wd, C = x.shape
        if pad:
            x = np.pad(x, ((pad, pad), (pad, pad), (0, 0)))
        Ho, Wo = (x.shape[0] - kh) // stride + 1, (x.shape[1] - kw) // stride + 1
        acc = np.broadcast_to(b, (Ho, Wo, O)).astype(np.int64).copy()
        og = O // group
        for g in range(group):
            for dy in range(kh):
                for dx in range(kw):
                    xs = x[dy:dy + stride * Ho:stride, dx:dx + stride * Wo:stride, g * I:(g + 1) * I].reshape(-1, I)
                    acc[..., g * og:(g + 1) * og] += (xs @ w[g * og:(g + 1) * og, :, dy, dx].T).reshape(Ho, Wo, og)
        return acc

    def d2s(a):
        H, W, C4 = a.shape; C = C4 // 4
        return a.reshape(H, W, 2, 2, C).transpose(0, 2, 1, 3, 4).reshape(2 * H, 2 * W, C)

    def ref_block(v, y):
        if v["kind"] == "d":
            return rq(ref_conv(y, v["w"], v["b"], 2), v["sh"])
        lo = v["lo"]; xin = y if v["kind"] == "g" else y[..., :lo]
        h = rq(ref_conv(xin, v["w1"], v["b1"], 1, 1, v.get("group", 1)), v["s1"])
        cat = h if v["kind"] == "g" else np.concatenate([h, y[..., lo:]], -1)
        m = rq(ref_conv(cat, v["w2"], v["b2"]), v["s2"], relu=True)
        return rq(ref_conv(m, v["w3"], v["b3"]) + v["R"] * y, v["sf"])

    def ref_tail(v, y, res):
        return rq(d2s(ref_conv(y, v["w4"], v["b4"])) + v["t_R"] * res, v["t_sf"])

    rng = np.random.default_rng(7)
    x0 = rng.integers(-64, 64, size=(32, 64, 16), dtype=np.int8).astype(np.int64)
    # Exact shader reference
    X1 = ref_block(L["p03"], x0)
    X2 = ref_block(L["p05"], X1)
    D0 = ref_block(L["p07"], X2)
    E1 = ref_block(L["p09"], D0)
    E2 = ref_block(L["p11"], E1)
    F0 = ref_block(L["p13"], E2)
    F1 = ref_block(L["p15"], F0)
    F2 = ref_block(L["p17"], F1)
    G0 = ref_tail(L["p19"], ref_block(L["p19"], F2), E2)
    G1 = ref_block(L["p21"], G0)
    H0 = ref_tail(L["p23"], ref_block(L["p23"], G1), X2)
    OUT_ref = ref_block(L["p25"], H0)

    # Graph input: the 32x64 core inside a 1-px halo of random values the crop must drop.
    x_in = rng.integers(-128, 128, size=(32 + 2 * HALO, 64 + 2 * HALO, 16)).astype(np.int64)
    x_in[HALO:-HALO, HALO:-HALO] = x0
    ring = np.ones(x_in.shape[:2], bool)
    ring[HALO:-HALO, HALO:-HALO] = False

    def simulate(name, pk):
        check_declared_shapes(pk, name)
        T = pk["tensors"]

        def fail(msg):
            raise RuntimeError(f"{name}: {msg}")

        def requant(real, t):
            # Values are kept as (q + offset), i.e. real / scale, clamped to the tensor's quantized range.
            lo, hi = (0, 255) if t["kind"] in U8_KINDS else (-128, 127)
            return np.clip(np.rint(real / t["scale"]), lo + t["offset"], hi + t["offset"]).astype(np.int64)

        vals = {pk["in_id"]: x_in[None, ...]}
        for t in T:
            if t["kind"] in STATIC_DTYPES:
                dt = np.dtype(STATIC_DTYPES[t["kind"]])
                shape = t["dims"][:t["rank"]]
                if t["data_size"] != int(np.prod(shape)) * dt.itemsize:
                    fail(f"tensor {t['id']} data size {t['data_size']} does not match dims {shape}")
                raw = pk["payload"][t["data_offset"]:t["data_offset"] + t["data_size"]]
                vals[t["id"]] = np.frombuffer(raw, dtype=dt).astype(np.int64).reshape(shape) + t["offset"]

        for i, o in enumerate(pk["ops"]):
            ot = o["op_type"]
            ids = o["in_ids"][:o["num_ins"]]
            ins = [vals[k] for k in ids]
            ti = [T[k] for k in ids]
            to = T[o["out_id"]]
            if ot == OP_SLICE_HW:
                Hf, Wf = ti[0]["dims"][1:3]
                Ht, Wt = ins[0].shape[1:3]
                h0, h1, w0, w1 = o["p0"], o["p1"] - Hf + Ht, o["p2"], o["p3"] - Wf + Wt
                if not (0 <= h0 < h1 <= Ht and 0 <= w0 < w1 <= Wt):
                    fail(f"op {i} slice [{o['p0']}:{o['p1']}, {o['p2']}:{o['p3']}] of {ti[0]['dims']} does not fit the test size")
                out = requant(ins[0][:, h0:h1, w0:w1, :] * ti[0]["scale"], to)
            elif ot == OP_PAD_HW:
                pads = (o["p0"], o["p1"], o["p2"], o["p3"])
                padded = np.pad(ins[0] * ti[0]["scale"], ((0, 0), pads[0:2], pads[2:4], (0, 0)), constant_values=0.0)
                out = requant(padded, to)
            elif ot == OP_CONVERT:
                out = requant(ins[0] * ti[0]["scale"], to)
            elif ot == OP_SLICE_CH:
                out = requant(ins[0][..., o["p0"]:o["p1"]] * ti[0]["scale"], to)
            elif ot == OP_CONCAT:
                if o["p0"] != 3:
                    fail(f"op {i} concat axis {o['p0']}")
                out = requant(np.concatenate([v * t["scale"] for v, t in zip(ins, ti)], axis=3), to)
            elif ot == OP_RELU:
                out = requant(np.maximum(ins[0], 0) * ti[0]["scale"], to)
            elif ot == OP_DEPTH_TO_SPACE:
                if o["p0"] != 2 or o["p1"] != 0:
                    fail(f"op {i} DepthToSpace block={o['p0']} mode={o['p1']}")
                out = requant(d2s(ins[0][0])[None, ...] * ti[0]["scale"], to)
            elif ot == OP_CONV2D:
                x, w, b = ins[0][0], ins[1].transpose(3, 2, 0, 1), ins[2]
                grp = o["p2"] if o["p2"] > 0 else 1
                acc = ref_conv(x, w, np.zeros(w.shape[0], np.int64), stride=o["p0"], pad=o["p1"], group=grp)
                real = acc * (ti[0]["scale"] * ti[1]["scale"]) + b * ti[2]["scale"]
                out = requant(real, to)[None, ...]
            elif ot == OP_ADD:
                out = requant(ins[0] * ti[0]["scale"] + ins[1] * ti[1]["scale"], to)
            else:
                fail(f"unexpected op {ot}")
            if out.shape[3] != to["dims"][3]:
                fail(f"op {i} gives {out.shape[3]} channels, tensor {o['out_id']} has {to['dims'][3]}")
            vals[o["out_id"]] = out

        out = vals[pk["out_id"]][0]
        if out.shape[:2] != x_in.shape[:2]:
            fail(f"output {out.shape[:2]} != halo layout {x_in.shape[:2]}")
        if np.any(out[ring] != 0):
            fail(f"{int(np.count_nonzero(out[ring]))} non-zero values in the output halo")
        core = out[HALO:-HALO, HALO:-HALO]
        diff = np.abs(core - OUT_ref)
        corr = np.corrcoef(core.ravel(), OUT_ref.ravel())[0, 1]
        print(f"  12-block FSR 4.1.1 Full verification {name} (32x64x16): "
              f"mean_abs_diff={diff.mean():.3f}, p95={np.percentile(diff, 95):.1f}, max={diff.max()}, "
              f"corr={corr:.6f}, halo zero")
        if not corr > 0.998:
            fail(f"correlation {corr:.6f} too low")
        return core, pk["s_out"]

    results = {name: simulate(name, parse_wpack(buf, name)) for name, buf in packs.items()}
    (n0, (c0, s0)), *rest = results.items()
    for n1, (c1, s1) in rest:
        if s1 != s0 or not np.array_equal(c1, c0):
            raise RuntimeError(f"{n1} output differs from {n0}")


def main():
    ap = argparse.ArgumentParser(description="Pack FSR 4.1.1 Full INT8 into fsr411_full_zc_s8.wpack and fsr411_full_zc_i8.wpack.")
    ap.add_argument("vela_params", type=Path, help="vela npu/graphs/params/performance (params_n1.pkl, p13_w.npz)")
    ap.add_argument("initializers", type=Path, help="fsr411_full/performance/initializers.bin")
    ap.add_argument("out_dir", type=Path, help="dir the two .wpack files are written to")
    args = ap.parse_args()

    L = load_fsr411_full_weights(args.vela_params, args.initializers)
    print("=== Packing Genuine AMD FSR 4.1.1 Full INT8 (12 blocks, 540x960) ===")
    packs = {
        "fsr411_full_zc_s8.wpack": build_fsr411_full_wpack(L, "fsr411_full_zc_s8.wpack", native_s8=True),
        "fsr411_full_zc_i8.wpack": build_fsr411_full_wpack(L, "fsr411_full_zc_i8.wpack", native_s8=False),
    }
    verify_against_shader_ref(L, packs)
    for name, buf in packs.items():
        publish(args.out_dir / name, buf)
    print(f"FSR 4.1.1 Full INT8 NPU wpack verification PASSED (S8 and U8), wrote both packs to {args.out_dir}")


if __name__ == "__main__":
    main()
