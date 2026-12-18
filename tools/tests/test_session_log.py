import re
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"


def log_redirect():
    match = re.search(r"^\s*(dd=.*)\n\s*(exec > >\(.*\) 2>&1)$", SESSION.read_text(), re.M)
    return "%s\n%s" % match.groups()


class SessionLogTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.log = self.tmp / "session.log"

    def run_session(self, body, cap=None):
        script = "DD_LOG=%s\n%s%s\n%s\n" % (self.log, "DD_LOG_CAP=%d\n" % cap if cap else "", log_redirect(), body)
        subprocess.run(["bash", "-c", script], timeout=30, check=False)

    def test_the_last_lines_survive_the_writer_being_killed(self):
        self.run_session('for i in $(seq 1 60); do echo "line $i"; done\nsleep 0.5\n'
                         'for p in $(pgrep -P $$); do kill -9 $(pgrep -P $p) $p 2>/dev/null; done')
        lines = self.log.read_text().splitlines()
        self.assertEqual(60, len(lines))
        self.assertEqual("line 60", lines[-1])

    def test_the_log_keeps_its_first_bytes_and_drains_the_rest(self):
        self.run_session("printf 'abcdefghij\\nklmnop\\n'\nsleep 0.5", cap=5)
        self.assertEqual("abcde", self.log.read_text())


class SessionWriterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.writer = Path(tmp.name) / "droiddeck-log-writer"
        src = SESSION.parents[4] / "log-writer/log_writer.c"
        subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-Werror", str(src), "-o", str(cls.writer)], check=True)

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.log = Path(tmp.name) / "log"

    def run_writer(self, dest, cap, data, code=0):
        with subprocess.Popen([self.writer, dest, str(cap)], stdin=subprocess.PIPE) as writer:
            writer.stdin.write(data)
            writer.stdin.close()
            self.assertEqual(writer.wait(timeout=5), code)

    def test_binary_append_and_drain_past_pipe_capacity(self):
        data = bytes(range(256)) * 8192
        self.log.write_bytes(b"previous")
        self.run_writer(self.log, 65539, data)
        self.assertEqual(self.log.read_bytes(), b"previous" + data[:65539])

    def test_zero_cap_drains(self):
        self.run_writer(self.log, 0, b"x" * 2097152)
        self.assertEqual(self.log.read_bytes(), b"")

    def test_output_failures_still_drain(self):
        for path in (self.log.parent, "/dev/full"):
            with self.subTest(path=path):
                self.run_writer(path, 1024, b"x" * 2097152, 1)


if __name__ == "__main__":
    unittest.main()
