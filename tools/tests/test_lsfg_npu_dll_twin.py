import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest

NPU = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/framegen/lsfg/npu'
LINKED = ('lsfg_npu_params_fit.c', 'lsfg_npu_params_pack.c', 'lsfg_npu_params_spv.c')
MODULES = range(280, 303)
SPIRV = struct.pack('<5I', 0x07230203, 0x00010300, 0, 16, 0)
DXBC = b'DXBC' + bytes(28)

HARNESS = r'''
#include "lsfg_npu_params_model.c"

#include <assert.h>

static uint8_t *load(const char *path, size_t *n) {
    FILE *f = fopen(path, "rb");
    assert(f);
    fseek(f, 0, SEEK_END);
    *n = (size_t)ftell(f);
    fseek(f, 0, SEEK_SET);
    uint8_t *p = malloc(*n);
    assert(p && fread(p, 1, *n, f) == *n);
    fclose(f);
    return p;
}

int main(int argc, char **argv) {
    assert(argc == 2);
    size_t n = 0;
    uint8_t *dll = load(argv[1], &n);
    char reason[160] = "", why[200] = "";
    lnp_err e = {reason, sizeof reason};
    dec d = {dll, n, &e, NULL, 0, 0, 0};
    const int rc = pick_twin(&d);
    lsfg_npu_model *m = NULL;
    const int decoded = lsfg_npu_model_decode(dll, n, LSFG_NPU_PARAMS_NEAREST, &m, why, sizeof why);
    assert(!m && decoded);
    printf("%d %u %d|%s|%s\n", rc, d.twin, decoded, reason, why);
    free(dll);
    return 0;
}
'''


def pe_with(resources):
    ids = sorted(resources)
    root, type_dir = 0, 24
    name_dirs = type_dir + 16 + 8 * len(ids)
    entries = name_dirs + 24 * len(ids)
    data = entries + 16 * len(ids)
    section_rva, raw = 0x1000, 0x400
    blob = bytearray(data)
    struct.pack_into('<HH', blob, root + 12, 0, 1)
    struct.pack_into('<II', blob, root + 16, 10, 0x80000000 | type_dir)
    struct.pack_into('<HH', blob, type_dir + 12, 0, len(ids))
    for k, rid in enumerate(ids):
        name_dir, entry = name_dirs + 24 * k, entries + 16 * k
        struct.pack_into('<II', blob, type_dir + 16 + 8 * k, rid, 0x80000000 | name_dir)
        struct.pack_into('<HH', blob, name_dir + 12, 0, 1)
        struct.pack_into('<II', blob, name_dir + 16, 0x409, entry)
        payload = resources[rid]
        struct.pack_into('<II', blob, entry, section_rva + len(blob), len(payload))
        blob += payload + bytes(-len(payload) % 4)
    pe, optsize = 0x40, 240
    head = bytearray(raw)
    head[0:2] = b'MZ'
    struct.pack_into('<I', head, 0x3C, pe)
    head[pe:pe + 4] = b'PE\0\0'
    struct.pack_into('<HHIIIHH', head, pe + 4, 0x8664, 1, 0, 0, 0, optsize, 0x2022)
    opt = pe + 24
    struct.pack_into('<H', head, opt, 0x20B)
    struct.pack_into('<II', head, opt + 112 + 16, section_rva, len(blob))
    section = opt + optsize
    head[section:section + 8] = b'.rsrc\0\0\0'
    struct.pack_into('<IIII', head, section + 8, len(blob), section_rva, len(blob), raw)
    return bytes(head) + bytes(blob)


def dll(fp16=True, fp32=True, drop16=(), bad16=()):
    res = {mid: DXBC for mid in MODULES}
    for mid in MODULES:
        if fp16 and mid not in drop16:
            res[mid + 49] = DXBC if mid in bad16 else SPIRV
        if fp32:
            res[mid + 98] = SPIRV
    return pe_with(res)


@unittest.skipUnless(sys.platform.startswith('linux'), 'needs a Linux host compiler')
class LsfgNpuDllTwinTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            raise unittest.SkipTest('A host C compiler is required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-twin-')
        folder = Path(cls.tmp.name)
        (folder / 'twin.c').write_text(HARNESS)
        cls.exe = folder / 'twin'
        build = subprocess.run([compiler, '-std=gnu11', '-ffp-contract=off', '-I', str(NPU), str(folder / 'twin.c')] +
                               [str(NPU / name) for name in LINKED] + ['-o', str(cls.exe), '-lm'],
                               capture_output=True, text=True)
        if build.returncode:
            cls.tmp.cleanup()
            raise AssertionError(build.stderr)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def pick(self, image):
        path = Path(self.tmp.name) / 'Lossless.dll'
        path.write_bytes(image)
        run = subprocess.run([str(self.exe), str(path)], capture_output=True, text=True, timeout=30)
        self.assertEqual(0, run.returncode, run.stdout + run.stderr)
        codes, reason, why = run.stdout.rstrip('\n').split('|')
        rc, twin, decoded = (int(v) for v in codes.split())
        return rc, twin, decoded, reason, why

    def test_a_dll_with_every_fp16_twin_keeps_them(self):
        for image in (dll(), dll(fp32=False)):
            rc, twin, _, _, why = self.pick(image)
            self.assertEqual((0, 49), (rc, twin))
            self.assertTrue(why.startswith('module 280: '), why)
            self.assertNotIn('RCDATA', why)

    def test_a_dll_without_fp16_twins_is_read_from_its_fp32_twins(self):
        for image in (dll(fp16=False), dll(drop16=(280,)), dll(drop16=(302,)), dll(bad16=(291,))):
            rc, twin, _, _, why = self.pick(image)
            self.assertEqual((0, 98), (rc, twin))
            self.assertTrue(why.startswith('module 280: '), why)
            self.assertNotIn('no RCDATA resource 329', why)

    def test_a_dll_with_no_complete_spirv_set_is_refused_before_any_module(self):
        cases = ((dll(fp16=False, fp32=False), 329, 378), (dll(fp32=False, drop16=(280,)), 329, 378),
                 (dll(fp32=False, bad16=(291,)), 340, 378))
        for image, fp16, fp32 in cases:
            rc, _, decoded, reason, why = self.pick(image)
            self.assertEqual(3, rc)
            self.assertEqual(3, decoded)
            self.assertIn('no SPIR-V twin', reason)
            self.assertIn(f'resource {fp16} (FP16) and {fp32} (FP32)', reason)
            self.assertEqual(reason, why)

    def test_a_file_that_is_not_a_dll_is_refused(self):
        rc, _, decoded, _, _ = self.pick(b'not a portable executable' * 4)
        self.assertEqual((3, 3), (rc, decoded))


if __name__ == '__main__':
    unittest.main()
