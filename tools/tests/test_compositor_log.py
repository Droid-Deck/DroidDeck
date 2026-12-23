import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

REPO = Path(__file__).resolve().parents[2]


class CompositorLogTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if compiler is None:
            raise unittest.SkipTest('A host C compiler is required')
        source = (REPO / 'app/src/main/cpp/waylandcomp/src/compositor.c').read_text()
        start = source.index('#define OPENING_MAX')
        end = source.index('static int log_budget(void)', start)
        cls.temp = tempfile.TemporaryDirectory(prefix='droiddeck-compositor-log-')
        cls.addClassCleanup(cls.temp.cleanup)
        folder = Path(cls.temp.name)
        (folder / 'compositor_log.inc').write_text(source[start:end])
        cls.binary = folder / 'compositor-log-test'
        subprocess.run([compiler, '-std=gnu11', '-pthread', '-I', str(folder),
                        str(REPO / 'tools/tests/compositor_log_harness.c'),
                        '-o', str(cls.binary)], check=True, capture_output=True, text=True)

    def run_sessions(self, *extra):
        folder = Path(tempfile.mkdtemp(dir=self.temp.name))
        first, second = folder / 'first.log', folder / 'second.log'
        subprocess.run([str(self.binary), str(first), str(second), *extra], check=True)
        return first.read_text(), second.read_text()

    def test_each_session_gets_its_own_lines(self):
        first, second = self.run_sessions()
        self.assertIn('first session 99', first)
        self.assertNotIn('second session', first)
        self.assertIn('second session', second)
        self.assertNotIn('first session', second)
        self.assertNotIn('still first', second)

    def test_later_session_keeps_the_compositor_start(self):
        _, second = self.run_sessions()
        self.assertEqual(second.count('driver loaded'), 1)
        self.assertEqual(second.count('formats known'), 1)
        self.assertLess(second.index('size known'), second.index('the compositor kept running'))

    def test_earlier_fault_is_not_carried_over(self):
        first, second = self.run_sessions()
        self.assertIn('DD_PRESENT_FAULT', first)
        self.assertNotIn('DD_PRESENT_FAULT', second)

    def test_same_file_or_failed_switch_keeps_the_log(self):
        first, _ = self.run_sessions()
        self.assertEqual(first.count('Started'), 1)
        self.assertEqual(first.count('driver loaded'), 1)
        self.assertIn('still first', first)
        self.assertIn('after a failed switch', first)
        self.assertIn('after a full disk', first)

    def test_deleted_log_with_the_same_name_is_made_again(self):
        _, second = self.run_sessions('deleted')
        self.assertIn('third session', second)
        self.assertNotIn('second session', second)

    def test_later_session_recovers_when_the_first_log_never_opened(self):
        for blocked in ('/nonexistent/wayland.log', '/dev/full'):
            second = Path(tempfile.mkdtemp(dir=self.temp.name)) / 'second.log'
            subprocess.run([str(self.binary), blocked, str(second), 'recovers'], check=True)
            text = second.read_text()
            self.assertEqual(text.count('driver loaded'), 1)
            self.assertIn('second session', text)
            self.assertNotIn('first session', text)


if __name__ == '__main__':
    unittest.main()
