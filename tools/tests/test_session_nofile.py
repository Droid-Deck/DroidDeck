import os
import re
import resource
import subprocess
import unittest
from pathlib import Path

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"


def limit_block():
    match = re.search(r'^if \[ -z "\$\{DD_INSIDE:-\}" \]; then\n  dd_nofile_was.*?^fi\n', SESSION.read_text(), re.M | re.S)
    return match.group(0)


def usable_hard(cap=4096):
    hard = resource.getrlimit(resource.RLIMIT_NOFILE)[1]
    if hard == resource.RLIM_INFINITY or hard > cap:
        hard = cap
    return hard


def run(env_extra="", hard_cap=4096):
    hard = usable_hard(hard_cap)
    soft = min(hard // 2, 256)

    def limits():
        resource.setrlimit(resource.RLIMIT_NOFILE, (soft, hard))

    env = {k: v for k, v in os.environ.items() if k != "DD_INSIDE"}
    script = env_extra + limit_block() + "ulimit -Sn\n"
    out = subprocess.run(["bash", "-c", script], capture_output=True, text=True, preexec_fn=limits, env=env)
    return soft, hard, int(out.stdout.strip().splitlines()[-1])


class SessionNofileTest(unittest.TestCase):
    def setUp(self):
        if usable_hard() < 4:
            self.skipTest("hard open-files limit too low")

    def test_soft_limit_rises_to_hard_without_gpu_flag(self):
        _, hard, result = run()
        self.assertEqual(result, hard)

    def test_nested_session_keeps_limit(self):
        soft, _, result = run("export DD_INSIDE=1\n")
        self.assertEqual(result, soft)

    def test_snapshot_session_caps_soft_limit_at_ddsnap_max(self):
        if usable_hard(8192) <= 6144:
            self.skipTest("hard open-files limit too low for snapshot cap")
        _, _, result = run("export DD_SNAPSHOTS=1\n", hard_cap=8192)
        self.assertEqual(result, 6144)

    def test_snapshot_session_uses_hard_limit_when_below_ddsnap_max(self):
        _, hard, result = run("export DD_SNAPSHOTS=1\n", hard_cap=4096)
        self.assertEqual(result, hard)


if __name__ == "__main__":
    unittest.main()
