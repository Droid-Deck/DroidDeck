"""The VTCM limit of an NPU graph survives QNN's refusals when the caller depends on it."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[2]
STUBS = {
    'android/log.h': '''#pragma once
enum { ANDROID_LOG_INFO = 4, ANDROID_LOG_WARN, ANDROID_LOG_ERROR };
int __android_log_print(int prio, const char *tag, const char *fmt, ...);
''',
    'android/dlext.h': '''#pragma once
#include <stdint.h>
struct android_namespace_t;
typedef struct { uint64_t flags; struct android_namespace_t *library_namespace; } android_dlextinfo;
enum { ANDROID_DLEXT_USE_NAMESPACE = 0x200 };
void *android_dlopen_ext(const char *name, int flags, const android_dlextinfo *info);
''',
    'android/hardware_buffer.h': '''#pragma once
#include <stdint.h>
typedef struct AHardwareBuffer AHardwareBuffer;
typedef struct { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; } AHardwareBuffer_Desc;
enum { AHARDWAREBUFFER_FORMAT_BLOB = 0x21, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN = 3, AHARDWAREBUFFER_USAGE_CPU_WRITE_OFTEN = 0x30 };
int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *desc, AHardwareBuffer **out);
void AHardwareBuffer_release(AHardwareBuffer *buf);
int AHardwareBuffer_sendHandleToUnixSocket(const AHardwareBuffer *buf, int fd);
''',
    'sys/system_properties.h': '''#pragma once
#define PROP_VALUE_MAX 92
int __system_property_get(const char *name, char *value);
''',
}


@unittest.skipUnless(sys.platform.startswith('linux'), 'needs the Linux dma-buf headers')
class Fsr4QnnVtcmTest(unittest.TestCase):
    def test_a_fixed_limit_is_never_dropped(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            self.skipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory(prefix='droiddeck-qnn-vtcm-') as tmp:
            folder = Path(tmp)
            for name, text in STUBS.items():
                header = folder / 'include' / name
                header.parent.mkdir(parents=True, exist_ok=True)
                header.write_text(text)
            binary = folder / 'vtcm'
            source = REPO / 'app/src/main/cpp/waylandcomp/src'
            build = subprocess.run([compiler, '-std=gnu11', '-pthread', '-fsanitize=address', '-g', '-w',
                                    f'-I{folder / "include"}', f'-I{source}', f'-I{REPO / "tools/upscale/layer"}',
                                    str(REPO / 'tools/tests/fsr4_qnn_vtcm_harness.c'), str(source / 'npu_sr_graph.c'),
                                    '-o', str(binary), '-ldl', '-lm'], capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stderr)
            run = subprocess.run([str(binary), tmp], capture_output=True, text=True, timeout=60)
            self.assertEqual((run.returncode, run.stdout.strip()), (0, 'PASS'), run.stderr)


if __name__ == '__main__':
    unittest.main()
