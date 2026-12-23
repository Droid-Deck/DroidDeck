"""Run the NPU scaling filter's graph on the CPU: what fsr4_qnn.c is given has to be a 2x upscaler."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


REPO = Path(__file__).resolve().parents[2]
SOURCES = REPO / 'app/src/main/cpp/waylandcomp/src'


class NpuSrGraphTest(unittest.TestCase):
    def test_flat_colours_keep_their_channels_and_place_at_twice_the_size(self):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            raise unittest.SkipTest('A host C compiler is required')
        with tempfile.TemporaryDirectory(prefix='droiddeck-npu-sr-') as folder:
            binary = Path(folder) / 'graph'
            build = subprocess.run([compiler, '-std=c11', '-O2', '-Wall', '-Wextra', '-DDD_UPSCALE_NO_ANDROID',
                                    f'-I{SOURCES}', f'-I{REPO / "tools/upscale/layer"}',
                                    str(REPO / 'tools/tests/npu_sr_graph_harness.c'), str(SOURCES / 'npu_sr_graph.c'),
                                    '-o', str(binary), '-lm'], capture_output=True, text=True)
            self.assertEqual(build.returncode, 0, build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True)
            self.assertEqual(run.returncode, 0, run.stdout + run.stderr)


if __name__ == '__main__':
    unittest.main()
