"""The in-game upscaler's NPU helper for DroidDeck-Proton games: the glibc layer (fsr4_qnn_remote.c) against the
helper's server (fsr4_npu_host.c), both as they are, the QNN runtime faked. Covers the shared buffer, errors, a helper
that goes away or stalls, and a game without a helper."""
import os
from pathlib import Path
import secrets
import shutil
import signal
import subprocess
import tempfile
import time
import unittest

ROOT = Path(__file__).resolve().parents[2]
LAYER = ROOT / 'tools/upscale/layer'
HERE = Path(__file__).resolve().parent

FAKE_HEADERS = {
    'android/log.h': '''#pragma once
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5
#define ANDROID_LOG_ERROR 6
int __android_log_print(int prio, const char *tag, const char *fmt, ...);
''',
    'jni.h': '''#pragma once
#include <stdint.h>
typedef int32_t jint;
typedef int32_t jsize;
typedef uint8_t jboolean;
typedef void *jobject;
typedef jobject jclass;
typedef jobject jstring;
typedef jobject jintArray;
struct JNINativeInterface_;
typedef const struct JNINativeInterface_ *JNIEnv;
struct JNINativeInterface_ {
    const char *(*GetStringUTFChars)(JNIEnv *, jstring, jboolean *);
    void (*ReleaseStringUTFChars)(JNIEnv *, jstring, const char *);
    jintArray (*NewIntArray)(JNIEnv *, jsize);
    void (*SetIntArrayRegion)(JNIEnv *, jintArray, jsize, jsize, const jint *);
};
#define JNIEXPORT __attribute__((visibility("default")))
#define JNICALL
''',
}


class UpscaleNpuHelperTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if not compiler or os.uname().sysname != 'Linux':
            raise unittest.SkipTest('A Linux host C compiler is required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-upscale-npu-helper-')
        cls.addClassCleanup(cls.tmp.cleanup)
        tmp = Path(cls.tmp.name)
        for name, text in FAKE_HEADERS.items():
            (tmp / name).parent.mkdir(parents=True, exist_ok=True)
            (tmp / name).write_text(text)
        flags = ['-std=gnu11', '-g', '-Wall', '-Wextra', '-Wno-unused-function', '-Wno-missing-field-initializers',
                 '-pthread']
        cls.host_bin = tmp / 'npu-host'
        cls.client_bin = tmp / 'npu-client'
        for out, args in (
                (cls.host_bin, ['-I', str(tmp), '-I', str(LAYER), str(HERE / 'upscale_npu_host_harness.c')]),
                (cls.client_bin, ['-DDD_UPSCALE_NO_ANDROID', '-I', str(LAYER),
                              str(HERE / 'upscale_npu_client_harness.c'), str(LAYER / 'fsr4_qnn_remote.c')])):
            built = subprocess.run([compiler, *flags, *args, '-o', str(out)], capture_output=True, text=True)
            if built.returncode:
                raise AssertionError(built.stdout + built.stderr)
            if 'warning' in built.stderr:
                raise AssertionError('warnings:\n' + built.stderr)

    def start_host(self, **env):
        name = 'droiddeck-upscale-npu-test-' + secrets.token_hex(6)
        proc = subprocess.Popen([str(self.host_bin), name], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                text=True, env={**os.environ, **env})
        self.addCleanup(self.stop, proc)
        self.assertEqual('listening 0', proc.stdout.readline().strip())
        return name, proc

    @staticmethod
    def stop(proc):
        if proc.poll() is None:
            proc.kill()
        proc.wait(5)
        if proc.stdout:
            proc.stdout.close()

    def client(self, case, name=None, **kw):
        env = {k: v for k, v in os.environ.items() if k not in ('DROIDDECK_UPSCALE_NPU_HOST', 'WINLATOR_FSR4_NPU_HOST')}
        if name:
            env['DROIDDECK_UPSCALE_NPU_HOST'] = name
        return subprocess.run([str(self.client_bin), case], capture_output=True, text=True, env=env, timeout=30, **kw)

    @staticmethod
    def host_lines(proc):
        proc.kill()
        out, _ = proc.communicate(timeout=5)
        return out.split('\n')

    def test_a_stop_and_a_start_on_the_same_name_rebind(self):
        name = 'droiddeck-upscale-npu-test-' + secrets.token_hex(6)
        out = subprocess.run([str(self.host_bin), name, 'restart'], capture_output=True, text=True, timeout=60)
        self.assertEqual('restarts failed 0', out.stdout.strip().split('\n')[-1])

    def test_without_a_helper_the_npu_init_fails_at_once(self):
        start = time.monotonic()
        out = self.client('basic').stdout.split('\n')
        self.assertLess(time.monotonic() - start, 5)
        self.assertEqual('init null error npu_needs_bionic configured 0', out[0])

    def test_graph_runs_on_the_shared_buffer(self):
        name, host = self.start_host()
        out = self.client('basic', name).stdout.split('\n')
        self.assertEqual('init ok error none configured 1', out[0])
        self.assertEqual('fd 1 mapped 1 ahb 0', out[1])
        self.assertTrue(out[2].startswith('exec slot 0 ok 1 ms 1.25'), out[2])
        # The helper wrote out = in + 1 through its own mapping: the game sees it in its mapping of the same buffer.
        self.assertEqual('out0 8', out[3])
        self.assertTrue(out[4].startswith('exec slot 1 ok 1 ms 1.25'), out[4])
        self.assertEqual('out1 42', out[5])
        self.assertEqual('power sent 1 mode burst', out[6])
        self.assertEqual('cache ready 1 missing 0', out[7])
        self.assertTrue(out[8].startswith('exec slot 0 ok 0'), out[8])
        self.assertTrue(out[9].startswith('exec slot 2 ok 0'), out[9])
        self.assertTrue(out[10].startswith('exec slot 0 ok 1 ms 1.25'), out[10])
        self.assertEqual('freed', out[11])
        time.sleep(0.2)
        lines = self.host_lines(host)
        self.assertIn('graph lite 2097152', lines)
        self.assertIn('power burst', lines)
        # The game freed its engine: the helper freed the graph with the connection.
        self.assertIn('free', lines)

    def test_a_failed_graph_reports_the_helpers_reason(self):
        name, _ = self.start_host()
        out = self.client('fail', name).stdout.split('\n')
        self.assertEqual('init null error qnn_fake_fail', out[0])

    def test_jobs_fail_fast_once_the_helper_is_gone(self):
        name, host = self.start_host()
        proc = subprocess.Popen([str(self.client_bin), 'gone'], stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True,
                                env={**os.environ, 'DROIDDECK_UPSCALE_NPU_HOST': name})
        self.assertEqual('init ok error none configured 1', proc.stdout.readline().strip())
        proc.stdout.readline()
        self.assertEqual('waiting', proc.stdout.readline().strip())
        host.send_signal(signal.SIGKILL)
        host.wait(5)
        out, _ = proc.communicate('go\n', timeout=10)
        lines = out.split('\n')
        for line in lines[:2]:
            ok, took = line.split(' ok ')[1].split()[0], int(line.rsplit(' ', 1)[1])
            self.assertEqual('0', ok, line)
            self.assertLess(took, 500, line)
        self.assertEqual('freed', lines[2])

    def test_a_stalled_job_times_out_and_the_graph_stops_using_the_helper(self):
        name, _ = self.start_host(FAKE_STALL_MS='4000')
        out = self.client('stall', name).stdout.split('\n')
        first, second = out[2], out[3]
        self.assertTrue(first.startswith('exec slot 0 ok 0'), first)
        self.assertGreaterEqual(int(first.rsplit(' ', 1)[1]), 1900)
        self.assertTrue(second.startswith('exec slot 1 ok 0'), second)
        self.assertLess(int(second.rsplit(' ', 1)[1]), 100)


if __name__ == '__main__':
    unittest.main()
