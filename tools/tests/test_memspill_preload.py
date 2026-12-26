import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

TOOLS = Path(__file__).resolve().parents[1]
PRELOAD = TOOLS / "linuxfs/preload"
HARNESS = TOOLS / "tests/memspill_harness.c"
# qemu-user answers these itself, without doing what the kernel does.
NOT_EMULATED = {"DONTNEED_LOCKED", "over a hole", "guard pages", "moved and kept", "guard pages and a lock",
                "DONTNEED_LOCKED keeps the lock", "locked and grown"}


def build(cc, directory):
    subprocess.run([cc, "-shared", "-fPIC", "-O2", "-Wall", "-pthread", "-o", str(directory / "libddsession.so"),
                    *sorted(str(p) for p in PRELOAD.glob("*.c")), "-ldl"], check=True)
    subprocess.run([cc, "-O1", "-Wall", "-pthread", "-o", str(directory / "steamwebhelper"), str(HARNESS), "-ldl"], check=True)


class Harness:
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        cc, self.prefix = self.compiler()
        build(cc, self.dir)

    def run_mode(self, *args, name="steamwebhelper"):
        program = self.dir / name
        if name != "steamwebhelper":
            shutil.copy(self.dir / "steamwebhelper", program)
        preload = f"LD_PRELOAD={self.dir / 'libddsession.so'}"
        env = {k: v for k, v in os.environ.items() if k != "LD_PRELOAD"}
        env["SPILL_DIR"] = str(self.dir)
        command = [*self.prefix, "-E", preload] if self.prefix else ["env", preload]
        out = subprocess.run([*command, str(program), *args], env=env, capture_output=True, text=True, timeout=300)
        return out.returncode, out.stdout + out.stderr

    def steps(self, *args):
        _, text = self.run_mode("basic", *args)
        return {name: word == "ok" for word, name in re.findall(r"^(ok|WRONG) (.+)$", text, re.M)}, text


@unittest.skipUnless(platform.system() == "Linux" and platform.machine() in ("x86_64", "aarch64") and shutil.which("gcc"),
                     "needs gcc on 64-bit Linux")
class MemspillTest(Harness, unittest.TestCase):
    def compiler(self):
        return "gcc", []

    def test_a_discard_on_spilled_memory_is_like_one_on_anonymous_memory(self):
        code, text = self.run_mode("basic")
        self.assertEqual(0, code, text)

    def test_the_same_steps_find_stale_memory_without_the_net(self):
        steps, text = self.steps("unsafe")
        for name in ("whole range", "through syscall", "PROT_NONE and back", "MADV_FREE", "fork"):
            self.assertIs(steps.get(name), False, text)

    def test_a_process_with_no_room_for_mappings_still_gets_zeroes(self):
        code, text = self.run_mode("limit")
        self.assertEqual(0, code, text)

    def test_the_jump_fits_a_small_gap_between_libraries(self):
        code, text = self.run_mode("crowded")
        self.assertEqual(0, code, text)

    def test_threads_forks_and_other_programs_survive_repeated_spills(self):
        code, text = self.run_mode("stress", "8")
        self.assertEqual(0, code, text)
        self.assertNotIn(" in 0 passes", text)

    def test_the_stress_run_fails_without_the_net(self):
        code, text = self.run_mode("stress", "8", "unsafe")
        self.assertNotEqual(0, code, text)

    def test_other_programs_are_left_alone(self):
        for name in ("gamescope-wl", "pipewire", "Xwayland", "wineserver", "steamwebhelpe"):
            with self.subTest(name):
                self.assertEqual((2, "not ready: 0\n"), self.run_mode("basic", name=name))

    def test_programs_that_stay_for_the_session_are_ready(self):
        for name in ("steam", "wine", "wine-preloader", "python3", "crashpad_handler"):
            with self.subTest(name):
                code, text = self.run_mode("basic", name=name)
                self.assertEqual(0, code, text)


@unittest.skipUnless(runner()[0] and runner()[1], "needs the arm64 cross compiler and qemu-aarch64")
class MemspillArm64Test(Harness, unittest.TestCase):
    def compiler(self):
        return runner()

    def test_the_jump_out_of_libc_works(self):
        steps, text = self.steps()
        self.assertIn("nothing left busy", steps, text)
        self.assertEqual([], [name for name, ok in steps.items() if not ok and name not in NOT_EMULATED], text)
        self.assertIs(self.steps("unsafe")[0].get("whole range"), False)


if __name__ == "__main__":
    unittest.main()
