"""The availability answer of LSFG's compute DSP engine, against a stand-in for the DSP transport.

Nothing here reaches a DSP. The probe is the engine's own (framegen/lsfg/npu); the transport it is given answers as
a device would in each case: no engine library, no session for apps, an unsuitable DSP, and DSPs that qualify.
"""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

NPU = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/framegen/lsfg/npu'
SOURCES = ('lsfg_npu_local.c', 'lsfg_npu_engine.c', 'lsfg_npu_rpc.c', 'lsfg_npu_client.c', 'lsfg_npu_pipe.c',
           'lsfg_npu_params_fit.c', 'lsfg_npu_params_model.c', 'lsfg_npu_params_pack.c', 'lsfg_npu_params_spv.c')

HARNESS = r'''
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>
#include "lsfg_npu_local.h"
#include "lsfg_npu_pipe.h"

static int session_rc, open_rc, invoke_rc, sessions, opens, closes, invokes;
static int64_t hvx_units, vtcm_bytes;

static int session_control(uint32_t req, void *data, uint32_t len) {
    const lsfg_npu_rpc_unsigned *u = data;
    assert(req == LSFG_NPU_RPC_SESSION_UNSIGNED_MODULE && len == sizeof *u && u->domain == LSFG_NPU_RPC_CDSP && u->enable == 1);
    sessions++;
    return session_rc;
}
static int handle_open(const char *uri, uint64_t *h) {
    assert(strstr(uri, "_dom=cdsp"));
    opens++;
    if (open_rc) return open_rc;
    *h = 7;
    return 0;
}
static int handle_invoke(uint64_t h, uint32_t scalars, lsfg_npu_rpc_arg *args) {
    assert(h == 7);
    invokes++;
    if (invoke_rc) return invoke_rc;
    const uint32_t *prim = args[0].buf.pv;
    int64_t *res = args[2].buf.pv;
    assert(scalars == LSFG_NPU_RPC_SCALARS(0, LSFG_NPU_MID_BENCH, 2, 1, 0, 0));
    assert(args[0].buf.nLen == 3 * sizeof(uint32_t) && prim[0] == TFB_INFO && prim[2] >= 4);
    assert(args[2].buf.nLen == 8 * (size_t)prim[2]);
    res[0] = hvx_units; res[1] = 0; res[2] = vtcm_bytes; res[3] = vtcm_bytes;
    return 0;
}
static int handle_close(uint64_t h) { assert(h == 7); closes++; return 0; }
static int handle_control(uint64_t h, uint32_t req, void *data, uint32_t len) { (void)h; (void)req; (void)data; (void)len; return 0; }
static int info_rc;
static uint32_t arch_word;
static int dsp_control(uint32_t req, void *data, uint32_t len) {
    uint32_t *c = data;
    assert(req == 2 && len == 12 && c[0] == 3 && c[1] == 6 && c[2] == 0);
    c[2] = arch_word;
    return info_rc;
}
static int reported(int rc, uint32_t word) {
    const lsfg_npu_rpc asked = {.dsp_control = dsp_control};
    info_rc = rc; arch_word = word;
    return lsfg_npu_rpc_dsp_arch(&asked);
}
static void *mem_alloc(int heap, uint32_t flags, int size) { (void)heap; (void)flags; (void)size; return NULL; }
static void mem_free(void *p) { (void)p; }
static int mem_to_fd(void *p) { (void)p; return -1; }
static const lsfg_npu_rpc transport = {"stand-in", session_control, handle_open, handle_invoke, handle_close, handle_control,
                                       mem_alloc, mem_free, mem_to_fd, NULL, NULL, NULL};

static lsfg_npu_local_state probe(const char *dsp_dir) {
    lsfg_npu_local_config config;
    lsfg_npu_local_status status;
    lsfg_npu_local_config_init(&config);
    config.dsp_dir = dsp_dir;
    config.rpc = &transport;
    sessions = opens = closes = invokes = 0;
    const lsfg_npu_local_state state = (lsfg_npu_local_state)lsfg_npu_local_probe(&config, &status);
    assert(state == status.state && status.reason[0] && strlen(status.reason) < sizeof status.reason);
    assert(opens == closes + (open_rc != 0));
    return state;
}

int main(int argc, char **argv) {
    assert(argc == 3);
    const char *empty = argv[1], *installed = argv[2];

    /* without the engine's library in the app's folder the DSP is not asked at all */
    assert(probe(empty) == LSFG_NPU_LOCAL_NO_DSP_LIBRARY && sessions == 0 && opens == 0);

    /* a DSP that takes no session from an app */
    session_rc = LSFG_NPU_AEE_EUNSUPPORTED;
    assert(probe(installed) == LSFG_NPU_LOCAL_NO_DSP && sessions == 1 && opens == 0);
    session_rc = 0;
    open_rc = (int)(LSFG_NPU_AEE_DSP_OFFSET + LSFG_NPU_AEE_DEFAULT_PROCESS);
    assert(probe(installed) == LSFG_NPU_LOCAL_NO_DSP && opens == 1 && invokes == 0);
    open_rc = LSFG_NPU_AEE_ENOSUCHDEVICE;
    assert(probe(installed) == LSFG_NPU_LOCAL_NO_DSP);
    open_rc = 0;
    hvx_units = 4 << 8; vtcm_bytes = 8 << 20;
    assert(probe(installed) == LSFG_NPU_LOCAL_OK);

    /* a library the DSP cannot load */
    open_rc = LSFG_NPU_AEE_ENOSUCHMOD;
    assert(probe(installed) == LSFG_NPU_LOCAL_NO_DSP_LIBRARY && opens == 1);
    open_rc = 0;

    /* the answer comes from what the DSP reports, not from its model: too little, enough, and more than today's */
    hvx_units = 0; vtcm_bytes = 8 << 20;
    assert(probe(installed) == LSFG_NPU_LOCAL_DSP_UNSUITABLE);
    hvx_units = 4 << 8; vtcm_bytes = (4 << 20) - 1;
    assert(probe(installed) == LSFG_NPU_LOCAL_DSP_UNSUITABLE);
    hvx_units = 4 << 8; vtcm_bytes = 4 << 20;
    assert(probe(installed) == LSFG_NPU_LOCAL_OK && sessions == 1 && opens == 1 && invokes == 1);
    hvx_units = 4 << 8; vtcm_bytes = 8 << 20;
    assert(probe(installed) == LSFG_NPU_LOCAL_OK && sessions == 1 && opens == 1 && invokes == 1);
    hvx_units = 8 << 8 | 8; vtcm_bytes = 64 << 20;
    assert(probe(installed) == LSFG_NPU_LOCAL_OK);

    /* a library that does not answer */
    invoke_rc = LSFG_NPU_AEE_EFAILED;
    assert(probe(installed) == LSFG_NPU_LOCAL_FAILED && closes == 1);
    invoke_rc = 0;

    /* the three images the generate pass reads, by the names the engine gives its outputs */
    int image = -1, channel = -1;
    assert(lsfg_npu_motion_place("g0m", 4, &image, &channel) && image == 0 && channel == 0);
    assert(lsfg_npu_motion_place("d0o1", 4, &image, &channel) && image == 1 && channel == 0);
    assert(lsfg_npu_motion_place("d0_o2", 4, &image, &channel) && image == 2 && channel == 0);
    assert(!lsfg_npu_motion_place("d0_o2", 2, &image, &channel) && !lsfg_npu_motion_place("other", 4, &image, &channel));

    /* 16-bit codes to half floats: value = (code + zero) * scale */
    const uint16_t codes[8] = {32768, 33024, 32512, 0, 65535, 32769, 40000, 20000};
    uint16_t halves[8];
    lsfg_npu_codes_to_half(codes, halves, 2, 4, 0, -32768, 1.0f / 256.0f);
    for (int i = 0; i < 8; i++) {
        const float want = (float)((int)codes[i] - 32768) / 256.0f;
        assert(fabsf(lsfg_npu_half_to(halves[i]) - want) <= fabsf(want) / 1024.0f);
    }

    assert(reported(0, 0x73) == 73 && reported(0, 0x8a75) == 75 && reported(0, 0x8d79) == 79 && reported(0, 0x81) == 81);
    assert(reported(0, 0) == 0 && reported(0, 0x7f) == 0 && reported(0, 0xffffffffu) == 0);
    assert(reported(LSFG_NPU_AEE_EUNSUPPORTED, 0x73) == 0);
    assert(lsfg_npu_rpc_dsp_arch(&transport) == 0 && lsfg_npu_rpc_dsp_arch(NULL) == 0);
    puts("PASS");
    return 0;
}
'''


@unittest.skipUnless(sys.platform.startswith('linux'), 'needs a Linux host compiler')
class LsfgNpuProbeTest(unittest.TestCase):
    def test_the_probe_reports_what_the_dsp_answers(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            self.skipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-probe-') as tmp:
            folder = Path(tmp)
            (folder / 'probe.c').write_text(HARNESS)
            (folder / 'empty').mkdir()
            (folder / 'installed').mkdir()
            (folder / 'installed/libthorflow_skel.so').write_bytes(b'stand-in')
            build = subprocess.run([compiler, '-std=gnu11', '-Wall', '-Wextra', '-Wno-unused-parameter', '-I', str(NPU),
                                    str(folder / 'probe.c')] + [str(NPU / name) for name in SOURCES] +
                                   ['-o', str(folder / 'probe'), '-pthread', '-ldl', '-lm'],
                                   capture_output=True, text=True)
            self.assertEqual(0, build.returncode, build.stderr)
            run = subprocess.run([str(folder / 'probe'), str(folder / 'empty'), str(folder / 'installed')],
                                 capture_output=True, text=True, timeout=30)
            self.assertEqual(0, run.returncode, run.stdout + run.stderr)
            self.assertEqual('PASS', run.stdout.strip())


if __name__ == '__main__':
    unittest.main()
