"""The LSFG compute DSP option reaches the engine only when it or its folders change, and with its folders."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_vk_pending_completion import function

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src/framegen_bridge.c'
HOST = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/framegen/lsfg/lsfg_npu_host.cpp'

PREAMBLE = r'''
#define _POSIX_C_SOURCE 200809L
#include <assert.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
static _Atomic int g_cfg_dirty, g_lsfg_npu, g_lsfg_npu_hud_hold;
static char *g_npu_dsp_dir, *g_npu_params_dir;
static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
'''

CHECKS = r'''
static int taken(void) { return atomic_exchange(&g_cfg_dirty, 0); }

int main(void) {
    assert(!atomic_load(&g_lsfg_npu));

    vkp_framegen_set_lsfg_npu(0, "/data/dsp", "/data/params");
    assert(taken() && !atomic_load(&g_lsfg_npu));
    assert(!strcmp(g_npu_dsp_dir, "/data/dsp") && !strcmp(g_npu_params_dir, "/data/params"));

    vkp_framegen_set_lsfg_npu(0, "/data/dsp", "/data/params");
    assert(!taken());

    vkp_framegen_set_lsfg_npu(7, "/data/dsp", "/data/params");
    assert(taken() && atomic_load(&g_lsfg_npu) == 1);
    vkp_framegen_set_lsfg_npu(1, "/data/dsp", "/data/params");
    assert(!taken());

    vkp_framegen_set_lsfg_npu(1, "/data/dsp", "/other/params");
    assert(taken() && !strcmp(g_npu_params_dir, "/other/params"));

    vkp_framegen_set_lsfg_npu(0, NULL, NULL);
    assert(taken() && !atomic_load(&g_lsfg_npu) && !g_npu_dsp_dir && !g_npu_params_dir);
    vkp_framegen_set_lsfg_npu(0, NULL, NULL);
    assert(!taken());

    assert(!atomic_load(&g_lsfg_npu_hud_hold));
    vkp_framegen_set_lsfg_npu_hud_hold(0);
    assert(!taken() && !atomic_load(&g_lsfg_npu_hud_hold));
    vkp_framegen_set_lsfg_npu_hud_hold(5);
    assert(taken() && atomic_load(&g_lsfg_npu_hud_hold) == 1);
    vkp_framegen_set_lsfg_npu_hud_hold(1);
    assert(!taken());
    vkp_framegen_set_lsfg_npu_hud_hold(0);
    assert(taken() && !atomic_load(&g_lsfg_npu_hud_hold));
    return 0;
}
'''

HOST_PREAMBLE = r'''
#include <atomic>
#include <cassert>
#include <cstdint>
#include <cstring>
#include <string>
#include <sys/eventfd.h>
#include <unistd.h>
struct lsfg_npu;
struct lsfg_npu_pipe {};
struct lsfg_npu_host {
    void *ctx;
    void (*log)(void *, const char *);
    int (*wait_inputs)(void *, uint64_t, int);
    void (*answered)(void *);
};
static int waitInputs(void *, uint64_t, int) { return 1; }
static void answered(void *) {}
static int g_answerFd = -1;
struct lsfg_npu_local_config {
    const char *dsp_dir, *params_dir, *dll_path;
    int corner, map_static, allow_sleep, vtcm_bytes;
    const void *rpc;
    void (*log)(void *, const char *);
    void *log_ctx;
};
typedef lsfg_npu *(*lsfg_npu_connect_fn)(void *, uint32_t, uint32_t);
static int pipes, releases;
static lsfg_npu_pipe the_pipe;
static unsigned appliedGame;
static unsigned vkp_framegen_applied_lsfg_game() { return appliedGame; }
static unsigned g_connectGeneration;
static int g_vtcmBytes, filterInUse;
static std::atomic<bool> g_engaged{false};
static int unlimited;
static int lsfg_npu_local_unlimited() { return unlimited; }
enum { LSFG_NPU_ENGINE_VTCM_NEED = 4 << 20 };
static int npu_sr_in_use() { return filterInUse; }
static lsfg_npu_connect_fn connector;
static void *connect_ctx, *opened_ctx;
static void lsfg_npu_local_config_init(lsfg_npu_local_config *c) { std::memset(c, 0, sizeof *c); c->corner = 3; c->map_static = 1; }
static lsfg_npu *lsfg_npu_local_open(void *ctx, uint32_t w, uint32_t h) {
    assert(w == 640 && h == 360);
    opened_ctx = ctx;
    return nullptr;
}
static lsfg_npu_pipe *lsfg_npu_pipe_new(const lsfg_npu_host *host) { assert(host->log); pipes++; return &the_pipe; }
static void lsfg_npu_pipe_set_connect(lsfg_npu_pipe *, lsfg_npu_connect_fn fn, void *ctx) { connector = fn; connect_ctx = ctx; }
#define NLOG(...) (void)0
static lsfg_npu_pipe *g_pipe;
static lsfg_npu_local_config g_config;
static std::string g_dspDir, g_paramsDir, g_dll;
static void logLine(void *, const char *) {}
struct NpuHost {
    bool on_{};
    void release() { releases++; }
    void configure(bool on, const char *dspDir, const char *paramsDir);
    bool shareVtcm();
};
'''

HOST_CHECKS = r'''
static void expect(const char *dsp, const char *params) {
    opened_ctx = nullptr;
    ++appliedGame;
    assert(connector && connect_ctx == &g_config);
    connector(connect_ctx, 640, 360);
    assert(g_connectGeneration == appliedGame);
    const lsfg_npu_local_config *c = static_cast<const lsfg_npu_local_config *>(opened_ctx);
    assert(c == &g_config && c->log == logLine && c->corner == 3 && c->map_static == 1);
    assert(c->dsp_dir && !std::strcmp(c->dsp_dir, dsp) && c->params_dir && !std::strcmp(c->params_dir, params));
}

int main() {
    NpuHost host;

    /* the usual order: a session starts with the option off, and it is switched on later */
    host.configure(false, "/files/dsp", "/files/params");
    assert(!host.on_ && pipes == 0);
    host.configure(true, "/files/dsp", "/files/params");
    assert(host.on_ && pipes == 1);
    expect("/files/dsp", "/files/params");

    releases = 0;
    host.configure(true, "/files/dsp", "/files/params");
    assert(host.on_ && pipes == 1 && releases == 0);
    expect("/files/dsp", "/files/params");

    host.configure(true, "/files/dsp", "/other/params");
    assert(host.on_ && releases == 1);
    expect("/files/dsp", "/other/params");

    host.configure(false, "/files/dsp", "/other/params");
    assert(!host.on_ && releases == 2);
    host.configure(true, "/files/dsp", "/other/params");
    expect("/files/dsp", "/other/params");

    /* the user's Lossless.dll is kept in the folder that holds the engine's own */
    host.configure(true, "/f/lsfg/npu/dsp", "/f/lsfg/npu/params");
    assert(!std::strcmp(g_config.dll_path, "/f/lsfg/Lossless.dll"));

    /* the NPU scaling filter needs half of the VTCM: the engine is opened again whenever that changes, and keeps to it */
    releases = 0;
    host.shareVtcm();
    assert(releases == 0);
    filterInUse = 1;
    assert(lsfg_npu_leaves_room());
    g_engaged = true;
    assert(!lsfg_npu_leaves_room());
    unlimited = 1;
    assert(host.shareVtcm() && !host.shareVtcm());
    assert(releases == 1 && !lsfg_npu_leaves_room());   /* it is still closing */
    unlimited = 0;
    assert(lsfg_npu_leaves_room());
    host.configure(true, "/files/dsp", "/files/params");
    expect("/files/dsp", "/files/params");
    assert(g_config.vtcm_bytes == LSFG_NPU_ENGINE_VTCM_NEED);
    filterInUse = 0;
    releases = 0;
    host.shareVtcm();
    assert(releases == 1);
    expect("/files/dsp", "/files/params");
    assert(g_config.vtcm_bytes == 0);

    /* a filter that asks for its share after the frame began, just before the engine is opened, gets it at once */
    filterInUse = 1;
    expect("/files/dsp", "/files/params");
    assert(g_config.vtcm_bytes == LSFG_NPU_ENGINE_VTCM_NEED && lsfg_npu_leaves_room());
    assert(!host.shareVtcm() && releases == 1);

    host.configure(true, "/files/dsp", nullptr);
    assert(!host.on_);
    return 0;
}
'''


class LsfgNpuSettingTest(unittest.TestCase):
    def test_the_option_marks_the_configuration_only_on_a_change(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler:
            self.skipTest('A host C compiler is required')
        source = SOURCE.read_text()
        code = (PREAMBLE + function(source, 'replace_text') + '\n'
                + function(source, 'vkp_framegen_set_lsfg_npu') + '\n'
                + function(source, 'vkp_framegen_set_lsfg_npu_hud_hold') + CHECKS)
        with tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-setting-') as tmp:
            folder = Path(tmp)
            (folder / 'setting.c').write_text(code)
            build = subprocess.run([compiler, '-std=c11', '-Wall', '-Wextra', '-Werror', '-pthread',
                                    str(folder / 'setting.c'), '-o', str(folder / 'setting')],
                                   capture_output=True, text=True)
            self.assertEqual(0, build.returncode, build.stderr)
            subprocess.run([str(folder / 'setting')], check=True, capture_output=True, timeout=10)

    def test_the_engine_is_given_its_folders_whenever_the_option_comes_on(self):
        compiler = shutil.which(os.environ.get('CXX', 'c++'))
        if not compiler:
            self.skipTest('A host C++ compiler is required')
        source = HOST.read_text()
        code = HOST_PREAMBLE + function(source, 'dllBeside') + '\n' + function(source, 'pipe') + '\n' + function(source, 'NpuHost::configure') + '\n' + function(source, 'NpuHost::shareVtcm') + '\n' + function(source, 'lsfg_npu_leaves_room') + HOST_CHECKS
        with tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-folders-') as tmp:
            folder = Path(tmp)
            (folder / 'folders.cpp').write_text(code)
            build = subprocess.run([compiler, '-std=c++17', '-Wall', '-Wextra', '-Werror', '-Wno-unused-function',
                                    str(folder / 'folders.cpp'), '-o', str(folder / 'folders')],
                                   capture_output=True, text=True)
            self.assertEqual(0, build.returncode, build.stderr)
            subprocess.run([str(folder / 'folders')], check=True, capture_output=True, timeout=10)

    def test_the_engine_gets_the_option_with_the_rest_of_the_configuration(self):
        text = SOURCE.read_text()
        run = function(text, 'vkp_framegen_run')
        if 'sync_engine_config(' in run:
            sync = function(text, 'sync_engine_config')
            self.assertLess(sync.index('fge_configure('), sync.index('fge_configure_lsfg_npu(atomic_load(&g_lsfg_npu)'))
            self.assertLess(sync.index('fge_configure_lsfg_npu(atomic_load(&g_lsfg_npu)'),
                            sync.index('fge_lsfg_npu_set_hud_hold(atomic_load(&g_lsfg_npu) && atomic_load(&g_lsfg_npu_hud_hold))'))
            self.assertLess(run.index('atomic_exchange(&g_cfg_dirty, 0)'), run.index('sync_engine_config('))
            self.assertLess(run.index('sync_engine_config('), run.index('fge_prepare('))
        else:
            configure = run.index('fge_configure(')
            self.assertLess(run.index('atomic_exchange(&g_cfg_dirty, 0)'), configure)
            self.assertLess(configure, run.index('fge_configure_lsfg_npu(atomic_load(&g_lsfg_npu)'))
            self.assertLess(run.index('fge_configure_lsfg_npu('), run.index('fge_prepare('))

    def test_tier2_is_on_unless_turned_off_and_off_asks_nothing(self):
        text = SOURCE.read_text()
        self.assertRegex(text, r'static _Atomic int\s+g_t2_on, g_t2_said;')
        armed = function(text, 'vkp_framegen_set_armed')
        self.assertIn('!(__system_property_get("debug.droiddeck.lsfg.tier2", v) > 0 && strcmp(v, "0") == 0)', armed)
        check = function(text, 'vkp_framegen_t2_supported')
        off = check.index('if (!atomic_load(&g_t2_on))')
        for later in ('ensure_engine(', 'atomic_exchange(&g_cfg_dirty, 0)', 'fge_lsfg_npu_t2_supported('):
            self.assertLess(off, check.index(later), later)

    def test_tier2_submit_keeps_engine_history_fresh(self):
        engine = (HOST.parent / 'lsfg_engine.cpp').read_text()
        fn = function(engine, 'Engine::npuT2Submit')
        self.assertIn('lastCopiedCount_ = count;', fn)
        self.assertIn('haveCopied_ = true;', fn)


if __name__ == '__main__':
    unittest.main()
