"""The NPU weight decoder on DXVK's translation of DXBC (Lossless Scaling 3.3 ships no SPIR-V)."""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
from test_lsfg_npu_dll_twin import MODULES, pe_with  # noqa: E402

NPU = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/framegen/lsfg/npu'
LINKED = ('lsfg_npu_params_fit.c', 'lsfg_npu_params_pack.c', 'lsfg_npu_params_spv.c')

HARNESS = r'''
#include "lsfg_npu_params_model.c"

#include <assert.h>

static int translated;
static const char *spirv_path;

static uint8_t *load(const char *path, size_t *n) {
    FILE *f = fopen(path, "rb");
    assert(f);
    fseek(f, 0, SEEK_END);
    *n = (size_t)ftell(f);
    fseek(f, 0, SEEK_SET);
    uint8_t *p = malloc(*n ? *n : 1);
    assert(p && fread(p, 1, *n, f) == *n);
    fclose(f);
    return p;
}

int lsfg_npu_translate_dxbc(const uint8_t *dxbc, size_t n, uint32_t **words, size_t *nwords) {
    assert(n >= 4 && !memcmp(dxbc, "DXBC", 4));
    translated++;
    size_t len = 0;
    *words = (uint32_t *)load(spirv_path, &len);
    *nwords = len / 4;
    return 0;
}

static double coef(lnp_spv *s, int node, int leaf_op, lnp_err *e) {
    P p;
    double c = 0;
    assert(!poly(s, node, &p, e));
    for (int t = 0; t < p.n; t++) {
        int m = p.t[t].mono;
        if (leaf_op < 0 ? !mlen(s, m) : mlen(s, m) == 1 && s->node[mleaf(s, m, 0)].op == leaf_op) c += p.t[t].c;
    }
    return c;
}

int main(int argc, char **argv) {
    char why[200] = "";
    lnp_err e = {why, sizeof why};
    size_t n = 0;
    uint8_t *file = load(argv[2], &n);
    if (!strcmp(argv[1], "cbuf")) {
        lnp_cbuf cb;
        int rc = lnp_dxbc_cbuf(file, n, &cb, &e);
        printf("%d %d", rc, cb.n);
        for (int k = 0; k < cb.n; k++) printf(" %s@%d:%d:%d", cb.f[k].name, cb.f[k].offset, cb.f[k].size, cb.f[k].is_float);
        printf("|%s\n", why);
    } else if (!strcmp(argv[1], "eval")) {
        size_t nd = 0;
        uint8_t *dxbc = load(argv[3], &nd);
        lnp_cbuf cb;
        assert(!lnp_dxbc_cbuf(dxbc, nd, &cb, &e));
        const lnp_set sets[1] = {{"FirstIter", atoi(argv[4])}};
        lnp_spv s;
        int rc = lnp_spv_analyse_dxbc(file, n, &cb, sets, 1, 0, &s, &e);
        if (rc || (rc = check_grid(&s, 1, &e))) { printf("%d|%s\n", rc, why); return 0; }
        const lnp_store *st = &s.store[0];
        printf("0 %d %d", s.nstore, st->nval);
        for (int k = 0; k < st->nval; k++) {
            const lnp_node *v = &s.node[st->val[k]];
            assert(v->op == OP_CLAMP);
            printf(" %g:%g:%g:%g", coef(&s, v->a[0], OP_SAMPLE, &e), coef(&s, v->a[0], -1, &e),
                   s.node[v->a[1]].fv, s.node[v->a[2]].fv);
        }
        printf("|\n");
        lnp_spv_free(&s);
    } else {
        spirv_path = argv[3];
        char reason[160] = "";
        lnp_err re = {reason, sizeof reason};
        dec d = {file, n, &re, NULL, 0, 0, 1};
        int rc = pick_twin(&d);
        lsfg_npu_model *m = NULL;
        int decoded = lsfg_npu_model_decode(file, n, LSFG_NPU_PARAMS_NEAREST, &m, why, sizeof why);
        printf("%d %u %d %d|%s|%s\n", rc, d.twin, decoded, translated, reason, why);
    }
    return 0;
}
'''

# ---- a minimal SPIR-V assembler: ids are allocated by name
def words_of(text):
    raw = text.encode() + b'\0'
    raw += bytes(-len(raw) % 4)
    return list(struct.unpack(f'<{len(raw) // 4}I', raw))


def fbits(v):
    return struct.unpack('<I', struct.pack('<f', v))[0]


class Asm:
    def __init__(self):
        self.ids, self.code = {}, []

    def id(self, name):
        return self.ids.setdefault(name, len(self.ids) + 1)

    def op(self, code, *args):
        out = []
        for a in args:
            if isinstance(a, str) and a.startswith('%'):
                out.append(self.id(a))
            elif isinstance(a, str):
                out += words_of(a)
            else:
                out.append(a)
        self.code.append(((len(out) + 1) << 16) | code)
        self.code += out

    def binary(self):
        return struct.pack(f'<{5 + len(self.code)}I', 0x07230203, 0x00010300, 0, len(self.ids) + 1, 0, *self.code)


def dxvk_module(weights=(3.0, 2.0), bias=0.25, fma=True):
    """A pass as DXVK writes one: main calls the body; registers r0..r2 as private vec4s; the thread id and
    FirstIter (cb0[0].z, a uint) through bitcasts; a branch on FirstIter; out = saturate(w sample + bias) at gid."""
    a = Asm()
    O = a.op
    O(17, 1)
    O(11, '%glsl', 'GLSL.std.450')
    O(14, 0, 1)
    O(15, 5, '%main', 'main', '%gid')
    O(16, '%main', 17, 8, 8, 1)
    O(71, '%gid', 11, 28)
    O(71, '%tex', 33, 0)
    O(71, '%out', 33, 1)
    O(19, '%void'); O(33, '%fnty', '%void'); O(20, '%bool')
    O(22, '%f32', 32); O(21, '%u32', 32, 0); O(21, '%i32', 32, 1)
    O(23, '%v2f', '%f32', 2); O(23, '%v4f', '%f32', 4); O(23, '%v2u', '%u32', 2); O(23, '%v3u', '%u32', 3)
    O(23, '%v4u', '%u32', 4); O(23, '%v2i', '%i32', 2)
    O(25, '%img', '%f32', 1, 0, 0, 0, 1, 0); O(25, '%simg', '%f32', 1, 0, 0, 0, 2, 0)
    O(26, '%smp'); O(27, '%si', '%img')
    O(43, '%u32', '%u0', 0); O(43, '%u32', '%u2', 2); O(43, '%u32', '%ones', 0xFFFFFFFF)
    O(43, '%i32', '%i0', 0); O(43, '%f32', '%f0', fbits(0.0)); O(43, '%f32', '%f1', fbits(1.0))
    O(43, '%f32', '%half', fbits(0.5)); O(43, '%f32', '%w0', fbits(weights[0])); O(43, '%f32', '%w1', fbits(weights[1]))
    O(43, '%f32', '%b', fbits(bias))
    O(44, '%v2u', '%zero2u', '%u0', '%u0'); O(44, '%v2f', '%half2', '%half', '%half')
    O(44, '%v4f', '%zero4', '%f0', '%f0', '%f0', '%f0'); O(44, '%v4f', '%one4', '%f1', '%f1', '%f1', '%f1')
    O(44, '%v4f', '%bias4', '%b', '%b', '%b', '%b')
    O(28, '%arr', '%v4f', '%u2'); O(30, '%cbt', '%arr')
    O(32, '%p_cb', 2, '%cbt'); O(32, '%p_uv4', 2, '%v4f'); O(32, '%p_uf', 2, '%f32')
    O(32, '%p_img', 0, '%img'); O(32, '%p_simg', 0, '%simg'); O(32, '%p_smp', 0, '%smp')
    O(32, '%p_in', 1, '%v3u'); O(32, '%p_reg', 6, '%v4f')
    O(59, '%p_cb', '%cb', 2); O(59, '%p_img', '%tex', 0); O(59, '%p_smp', '%sampler', 0)
    O(59, '%p_simg', '%out', 0); O(59, '%p_in', '%gid', 1)
    for r in ('%r0', '%r1', '%r2'):
        O(59, '%p_reg', r, 6)
    O(54, '%void', '%body', 0, '%fnty'); O(248, '%entry')
    O(61, '%v3u', '%g', '%gid'); O(79, '%v4u', '%g4', '%g', '%g', 0, 1, 1, 1)
    O(124, '%v4f', '%gf', '%g4'); O(62, '%r0', '%gf')
    O(61, '%img', '%t', '%tex'); O(103, '%v2u', '%sz', '%t', '%u0'); O(106, '%u32', '%lv', '%t')
    O(176, '%bool', '%lok', '%u0', '%lv'); O(169, '%v2u', '%szs', '%lok', '%sz', '%zero2u')
    O(112, '%v2f', '%szf', '%szs')
    O(61, '%v4f', '%r0a', '%r0'); O(79, '%v2f', '%gxy', '%r0a', '%r0a', 0, 1); O(124, '%v2u', '%gu', '%gxy')
    O(112, '%v2f', '%guf', '%gu'); O(129, '%v2f', '%c', '%guf', '%half2'); O(136, '%v2f', '%uv', '%c', '%szf')
    O(65, '%p_uv4', '%cbrow', '%cb', '%i0', '%i0'); O(65, '%p_uf', '%cbz', '%cbrow', '%u2')
    O(61, '%f32', '%fi', '%cbz'); O(124, '%u32', '%fiu', '%fi'); O(171, '%bool', '%fne', '%fiu', '%u0')
    O(169, '%u32', '%mask', '%fne', '%ones', '%u0'); O(124, '%f32', '%maskf', '%mask')
    O(61, '%v4f', '%r1a', '%r1'); O(82, '%v4f', '%r1b', '%maskf', '%r1a', 0); O(62, '%r1', '%r1b')
    O(61, '%v4f', '%r1c', '%r1'); O(81, '%f32', '%mx', '%r1c', 0); O(124, '%u32', '%mu', '%mx')
    O(170, '%bool', '%first0', '%mu', '%u0')
    O(61, '%smp', '%sv', '%sampler'); O(86, '%si', '%sis', '%t', '%sv')
    O(88, '%v4f', '%smpl', '%sis', '%uv', 2, '%f0')
    O(247, '%merge', 0); O(250, '%first0', '%then', '%else')
    for label, w in (('%then', '%w1'), ('%else', '%w0')):
        O(248, label)
        if fma:
            O(80, '%v4f', label + 'w', w, w, w, w)
            O(12, '%v4f', label + 'v', '%glsl', 50, '%smpl', label + 'w', '%bias4')
        else:
            O(142, '%v4f', label + 'v', '%smpl', w)
        O(62, '%r2', label + 'v'); O(249, '%merge')
    O(248, '%merge')
    O(61, '%v4f', '%r2a', '%r2'); O(12, '%v4f', '%mxv', '%glsl', 80, '%r2a', '%zero4')
    O(12, '%v4f', '%mnv', '%glsl', 79, '%mxv', '%one4')
    O(61, '%v4f', '%r0b', '%r0'); O(124, '%v4u', '%r0u', '%r0b'); O(79, '%v2u', '%at', '%r0u', '%r0u', 0, 1)
    O(124, '%v2i', '%ati', '%at')
    O(61, '%simg', '%o', '%out'); O(99, '%o', '%ati', '%mnv')
    O(253); O(56)
    O(54, '%void', '%main', 0, '%fnty'); O(248, '%mainl'); O(57, '%void', '%call', '%body'); O(253); O(56)
    return a.binary()


def dxbc_with_cbuf(fields, version=0x0500, extra_cbuffers=0):
    """A DXBC container whose RDEF chunk holds one constant buffer: (name, offset, size, D3D type) fields."""
    var_size = 40 if (version >> 8) >= 5 else 24
    head = 28
    cb_desc = head
    var_desc = cb_desc + 24 * (1 + extra_cbuffers)
    type_desc = var_desc + var_size * len(fields)
    names = type_desc + 16 * len(fields)
    strings = bytearray()
    def name(text):
        at = names + len(strings)
        strings.extend(text.encode() + b'\0')
        return at
    body = bytearray(names)
    struct.pack_into('<IIIIII', body, 0, 1 + extra_cbuffers, cb_desc, 0, 0, version | 0x43530000, 0)
    for k in range(1 + extra_cbuffers):
        struct.pack_into('<IIIIII', body, cb_desc + 24 * k, name('cb' if k == 0 else f'cb{k}'), len(fields), var_desc, 48, 0, 0)
    for k, (fname, offset, size, kind) in enumerate(fields):
        struct.pack_into('<IIIII', body, var_desc + var_size * k, name(fname), offset, size, 2, type_desc + 16 * k)
        struct.pack_into('<HHHHHH', body, type_desc + 16 * k, 1 if size > 4 else 0, kind, 1, size // 4, 0, 0)
    rdef = bytes(body) + bytes(strings)
    rdef += bytes(-len(rdef) % 4)
    chunk = b'RDEF' + struct.pack('<I', len(rdef)) + rdef
    total = 32 + 4 + len(chunk)
    return b'DXBC' + bytes(16) + struct.pack('<III', 1, total, 1) + struct.pack('<I', 36) + chunk


CB = (('InputOffset', 0, 8, 19), ('FirstIter', 8, 4, 19), ('FirstIterS', 12, 4, 19), ('Timestamp', 28, 4, 3))


@unittest.skipUnless(sys.platform.startswith('linux'), 'needs a Linux host compiler')
class LsfgNpuDxbcTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            raise unittest.SkipTest('A host C compiler is required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-dxbc-')
        folder = Path(cls.tmp.name)
        (folder / 'dxbc.c').write_text(HARNESS)
        cls.exe = folder / 'dxbc'
        build = subprocess.run([compiler, '-std=gnu11', '-ffp-contract=off', '-I', str(NPU), str(folder / 'dxbc.c')] +
                               [str(NPU / name) for name in LINKED] + ['-o', str(cls.exe), '-lm'],
                               capture_output=True, text=True)
        if build.returncode:
            cls.tmp.cleanup()
            raise AssertionError(build.stderr)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_harness(self, *args):
        files = []
        for k, a in enumerate(args):
            if isinstance(a, bytes):
                path = Path(self.tmp.name) / f'in{k}'
                path.write_bytes(a)
                files.append(str(path))
            else:
                files.append(str(a))
        run = subprocess.run([str(self.exe)] + files, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        return run.stdout.rstrip('\n')

    def test_the_constant_buffer_fields_come_from_rdef(self):
        out = self.run_harness('cbuf', dxbc_with_cbuf(CB))
        self.assertEqual('0 4 InputOffset@0:8:0 FirstIter@8:4:0 FirstIterS@12:4:0 Timestamp@28:4:1|', out)
        self.assertEqual('0 4 InputOffset@0:8:0 FirstIter@8:4:0 FirstIterS@12:4:0 Timestamp@28:4:1|',
                         self.run_harness('cbuf', dxbc_with_cbuf(CB, version=0x0400)))

    def test_a_module_without_rdef_has_no_fields(self):
        empty = b'DXBC' + bytes(16) + struct.pack('<III', 1, 32, 0)
        self.assertEqual('0 0|', self.run_harness('cbuf', empty))

    def test_a_malformed_container_is_refused(self):
        self.assertTrue(self.run_harness('cbuf', b'DXBC' + bytes(28)).startswith('0 0'))
        rc = self.run_harness('cbuf', b'DXBC' + bytes(16) + struct.pack('<IIII', 1, 36, 1, 400))
        self.assertTrue(rc.startswith('3 0|'), rc)
        self.assertTrue(self.run_harness('cbuf', dxbc_with_cbuf(CB, extra_cbuffers=1)).startswith('4 0|'))

    def test_dxvk_output_reads_as_the_pass_it_computes(self):
        dxbc = dxbc_with_cbuf(CB)
        for fma in (True, False):
            for first, w in ((0, 2.0), (1, 3.0)):
                b = 0.25 if fma else 0
                lane = f'{w:g}:{b:g}:0:1'
                self.assertEqual(f'0 1 4 {lane} {lane} {lane} {lane}|',
                                 self.run_harness('eval', dxvk_module(fma=fma), dxbc, str(first)), (fma, first))

    def test_a_dll_with_only_dxbc_is_read_through_the_translator(self):
        spirv = Path(self.tmp.name) / 'module.spv'
        spirv.write_bytes(dxvk_module())
        image = pe_with({mid: dxbc_with_cbuf(CB) for mid in MODULES})
        rc, twin, decoded, translated = (int(v) for v in self.run_harness('dll', image, spirv).split('|')[0].split())
        self.assertEqual((0, 0), (rc, twin))
        self.assertNotEqual(0, decoded)
        self.assertGreater(translated, 0)

    def test_a_dll_with_a_module_that_is_not_dxbc_is_refused(self):
        spirv = Path(self.tmp.name) / 'module.spv'
        spirv.write_bytes(dxvk_module())
        res = {mid: dxbc_with_cbuf(CB) for mid in MODULES}
        res[291] = b'not a shader'
        out = self.run_harness('dll', pe_with(res), spirv).split('|')
        self.assertEqual('3 1 3 0', out[0])
        self.assertIn('no SPIR-V twin', out[1])


if __name__ == '__main__':
    unittest.main()
