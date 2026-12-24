"""A size the Tier 2 check refuses, frame after frame: framegen_bridge.c as it is, with the engine's calls counted."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_effects_source_resolution import function
from test_queued_frames import HEADERS
from test_vk_terminal_callers import vulkan_include

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / 'app/src/main/cpp/waylandcomp/src'

OWN_HEADERS = {
    'android/log.h': '''#pragma once
#define ANDROID_LOG_DEBUG 3
int __android_log_print(int, const char *, const char *, ...);
''',
    'sys/system_properties.h': '''#pragma once
#define PROP_VALUE_MAX 92
int __system_property_get(const char *name, char *value);
''',
}

TIER1_X3 = ('600 frames, engine calls 3000 (rotation 0, check 0, prepare 0, configure 0, start 0), '
            'chains rebuilt 0, ring images made 0, log lines 0, frames generated 1200')
TIER1_X2 = ('600 frames, engine calls 3000 (rotation 0, check 0, prepare 0, configure 0, start 0), '
            'chains rebuilt 0, ring images made 0, log lines 0, frames generated 600')
REFUSED = ('600 frames, engine calls 1800 (rotation 1200, check 600, prepare 0, configure 0, start 0), '
           'chains rebuilt 0, ring images made 0, log lines 0, frames generated 0')


class Tier2RefusedTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        headers = vulkan_include()
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if headers is None or not compiler:
            raise unittest.SkipTest('A host C compiler and Vulkan headers (NDK or system) are required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-lsfg-npu-t2-refused-')
        cls.addClassCleanup(cls.tmp.cleanup)
        tmp = Path(cls.tmp.name)
        for name, text in {**HEADERS, **OWN_HEADERS}.items():
            (tmp / name).parent.mkdir(parents=True, exist_ok=True)
            (tmp / name).write_text(text)
        # The presenter's size for the Tier 2 check, as vk_present.c has it.
        present = (SRC / 'vk_present.c').read_text()
        (tmp / 't2_size_source.c').write_text(function(present, 'static int upscale_after_generation(') +
                                              function(present, 'int vkp_pass_t2_size('))
        cls.binary = tmp / 't2-refused'
        built = subprocess.run([compiler, '-std=gnu11', '-g', '-Wall', '-Wno-unused-function', '-UNDEBUG',
                                '-I', str(tmp), '-idirafter', str(headers), '-I', str(SRC),
                                str(Path(__file__).with_name('lsfg_npu_t2_refused_harness.c')),
                                str(SRC / 'framegen_hold.c'),
                                '-pthread', '-o', str(cls.binary)], capture_output=True, text=True)
        if built.returncode:
            raise AssertionError(built.stdout + built.stderr)

    def counts(self, case):
        ran = subprocess.run([str(self.binary), case], capture_output=True, text=True, timeout=30)
        self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)
        return dict(line.split(': ', 1) for line in ran.stdout.splitlines())

    def test_only_a_successfully_applied_game_owns_retries_in_either_tier(self):
        self.counts('game-switch')

    def test_a_refused_size_costs_three_engine_calls_a_frame_and_builds_and_says_nothing(self):
        self.assertEqual(REFUSED, self.counts('refused')['refused check'])

    def test_tier1_does_the_same_work_behind_a_refused_check_as_with_tier2_off(self):
        self.assertEqual(TIER1_X3, self.counts('refused')['tier 1 behind a refused check'])
        self.assertEqual(TIER1_X3, self.counts('off')['tier 1 with tier 2 off'])

    def test_with_tier2_off_the_check_asks_nothing_while_frames_run(self):
        self.assertEqual('600 frames, engine calls 0 (rotation 0, check 0, prepare 0, configure 0, start 0), '
                         'chains rebuilt 0, ring images made 0, log lines 0, frames generated 0',
                         self.counts('off')['check with tier 2 off'])

    def test_a_refused_check_at_another_size_than_tier1s_rebuilds_the_chain_twice_a_frame(self):
        sizes = self.counts('two-sizes')
        self.assertEqual('600 frames, engine calls 2400 (rotation 1200, check 600, prepare 600, configure 0, start 0), '
                         'chains rebuilt 600, ring images made 0, log lines 0, frames generated 0',
                         sizes['refused check at another size'])
        self.assertEqual('600 frames, engine calls 600 (rotation 0, check 0, prepare 600, configure 0, start 0), '
                         'chains rebuilt 600, ring images made 0, log lines 600, frames generated 0',
                         sizes['tier 1 behind it'])
        self.assertEqual(TIER1_X2, sizes['tier 1 with tier 2 off'])

    def test_the_presenter_asks_the_check_at_the_size_tier1_generates_at(self):
        sizes = self.counts('presenter-size')
        self.assertEqual('2560x1440', sizes['tier 2 asked at'])
        self.assertEqual(REFUSED, sizes["check at the presenter's size"])
        self.assertEqual(TIER1_X2, sizes["tier 1 behind the check at the presenter's size"])


if __name__ == '__main__':
    unittest.main()
