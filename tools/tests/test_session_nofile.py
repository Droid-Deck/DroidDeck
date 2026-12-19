import re
import resource
import subprocess
import unittest
from pathlib import Path

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"


def limit_block():
    match = re.search(r'^if \[ -z "\$\{DD_INSIDE:-\}" \]; then\n  dd_nofile_was.*?^fi\n', SESSION.read_text(), re.M | re.S)
    return match.group(0)


def run(env_extra=""):
    soft, hard = 256, 4096

    def limits():
        resource.setrlimit(resource.RLIMIT_NOFILE, (soft, hard))

    script = env_extra + limit_block() + "ulimit -Sn\n"
    out = subprocess.run(["bash", "-c", script], capture_output=True, text=True, preexec_fn=limits)
    return int(out.stdout.strip().splitlines()[-1])


class SessionNofileTest(unittest.TestCase):
    def test_soft_limit_rises_to_hard_without_gpu_flag(self):
        self.assertEqual(run(), 4096)

    def test_nested_session_keeps_limit(self):
        self.assertEqual(run("export DD_INSIDE=1\n"), 256)


if __name__ == "__main__":
    unittest.main()
