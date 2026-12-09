import os
import re
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


TOOLS = Path(__file__).resolve().parents[1]
SYSROOT = Path("/usr/aarch64-linux-gnu")
NO_LSE_CPUS = ("cortex-a53", "cortex-a57")


def toolchain():
    if not (shutil.which("aarch64-linux-gnu-gcc") and shutil.which("qemu-aarch64") and SYSROOT.is_dir()):
        if os.environ.get("CI"):
            raise AssertionError("CI must install gcc-aarch64-linux-gnu, libc6-dev-arm64-cross and qemu-user")
        raise unittest.SkipTest("needs aarch64-linux-gnu-gcc, libc6-dev-arm64-cross and qemu-user")


class LseEmuTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        toolchain()
        cls.tmp = tempfile.TemporaryDirectory(prefix="droiddeck-lse-")
        out = Path(cls.tmp.name)
        subprocess.run(["bash", str(TOOLS / "linuxfs/lse-emu/build.sh"), str(out)], check=True)
        cls.library = out / "usr/local/lib/droiddeck-lse/liblse_emu.so"
        cls.program = out / "lse-test"
        subprocess.run(["aarch64-linux-gnu-gcc", "-O1", "-march=armv8.1-a", "-Wall", "-Wextra", "-Werror", "-pthread",
                        str(Path(__file__).with_name("lse_emu_test.c")), "-o", str(cls.program)], check=True)
        cls.early_library = out / "liblse_emu_early.so"
        subprocess.run(["aarch64-linux-gnu-gcc", "-shared", "-fPIC", "-O1", "-march=armv8.1-a", "-Wall", "-Wextra", "-Werror",
                        str(Path(__file__).with_name("lse_emu_early_dependency.c")), "-o", str(cls.early_library)], check=True)
        cls.early_program = out / "lse-early-test"
        subprocess.run(["aarch64-linux-gnu-gcc", "-O1", "-Wall", "-Wextra", "-Werror",
                        str(Path(__file__).with_name("lse_emu_early_main.c")), "-L", str(out),
                        "-Wl,--no-as-needed", "-llse_emu_early", "-Wl,-rpath,$ORIGIN", "-o", str(cls.early_program)], check=True)
        cls.denied_library = out / "liblse_emu_mprotect_denied.so"
        subprocess.run(["aarch64-linux-gnu-gcc", "-shared", "-fPIC", "-O2", "-march=armv8-a",
                        "-mno-outline-atomics", "-pthread", "-DLSE_EMU_TEST_DENY_MPROTECT=1",
                        "-Wall", "-Wextra", "-Wno-unused-parameter", "-Wno-missing-field-initializers",
                        str(TOOLS / "linuxfs/lse-emu/lse_emu.c"), "-ldl",
                        "-o", str(cls.denied_library)], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_on(self, cpu, *env, threads=4, program=None, program_args=None):
        command = ["qemu-aarch64",
                   "-U", "LSE_EMU", "-U", "LSE_EMU_PATCH",
                   "-U", "LSE_EMU_STATS", "-U", "LSE_EMU_LOG", "-U", "LSE_EMU_SKIP",
                   "-cpu", cpu, "-L", str(SYSROOT)]
        for item in env:
            command += ["-E", item]
        args = [str(program or self.program)]
        if program_args is not None:
            args.extend(program_args)
        elif program is None:
            args.append(str(threads))
        return subprocess.run(command + args, capture_output=True, text=True, timeout=120)

    def test_armv8_0_cpus_fault_without_the_emulator(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu)
                self.assertEqual(result.returncode, -4, result.stdout + result.stderr)

    def test_dependency_constructor_can_execute_lse_before_preload_init(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=1", program=self.early_program)
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("early lse ok", result.stdout)

    def test_trapping_alone_runs_every_form_on_armv8_0_cpus(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=1", "LSE_EMU_STATS=1")
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("lse ok", result.stdout)
                self.assertRegex(result.stderr, r"traps=[1-9]\d* patched=0 ")

    def test_concurrent_sigill_registrations_keep_recycled_snapshots_coherent(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=1",
                                     program_args=["sigill-actions"])
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("sigill actions ok", result.stdout)

    def test_child_inherits_the_sigill_handler_but_not_other_threads_action_slots(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=1",
                                     program_args=["sigill-fork"])
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("sigill fork ok", result.stdout)

    def test_oneshot_sigill_is_consumed_before_dispatch_and_replacement_survives(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=1",
                                     program_args=["sigill-oneshot"])
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("sigill one-shot ok", result.stdout)

    def patched(self, cpu, threads):
        log = Path(self.tmp.name) / f"patched-{cpu}-{threads}.log"
        log.unlink(missing_ok=True)
        result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=1", "LSE_EMU_PATCH=1",
                             "LSE_EMU_STATS=1", f"LSE_EMU_LOG={log}", threads=threads)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("lse ok", result.stdout)
        self.assertRegex(result.stderr, r"patched=[1-9]\d* failed=0",
                         f"{result.stderr}\nLSE log:\n{log.read_text() if log.is_file() else '<missing>'}")
        self.assertTrue(log.is_file(), "patch log was not created")
        instructions = [
            int(match, 16)
            for match in re.findall(r"patched pc=0x[0-9a-f]+ insn=0x([0-9a-f]+)", log.read_text())
        ]
        self.assertTrue(
            any((insn & 0x3FFFFC00) == 0x38BFC000 for insn in instructions),
            "LDAPR did not use a generated stub",
        )
        self.assertFalse(
            any((insn & 0xBFA07C00) == 0x08207C00 for insn in instructions),
            "CASP must remain on the stack-safe trap path",
        )
        self.assertFalse(
            any(
                (insn & 0x3F200C00) == 0x38200000
                and ((insn >> 15) & 1) == 0
                and ((insn >> 12) & 7) >= 4
                for insn in instructions
            ),
            "min/max must remain on the stack-safe trap path",
        )
        self.assertNotRegex(result.stderr, r"unhandled pc=.*insn=0x(?!0000000000000000(?:\n|$))[0-9a-f]{16}")

    def test_patch_syscall_error_falls_back_to_trap_emulation(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                log = Path(self.tmp.name) / f"patch-denied-{cpu}.log"
                log.unlink(missing_ok=True)
                result = self.run_on(
                    cpu, f"LD_PRELOAD={self.denied_library}", "LSE_EMU=1", "LSE_EMU_PATCH=1",
                    "LSE_EMU_STATS=1", f"LSE_EMU_LOG={log}", threads=1,
                )
                self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
                self.assertIn("lse ok", result.stdout)
                self.assertRegex(result.stderr, r"traps=[1-9]\d* patched=0 failed=[1-9]\d*")
                self.assertTrue(log.is_file(), "fallback test did not create the emulator log")
                contents = log.read_text()
                self.assertIn("start patch=1", contents)
                self.assertIn("mprotect-failed", contents)
                self.assertNotIn("patched pc=", contents)

    def test_patching_runs_every_form_on_armv8_0_cpus(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                self.patched(cpu=cpu, threads=1)

    def test_patching_stays_atomic_across_threads(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                self.patched(cpu=cpu, threads=4)

    def test_it_stays_off_without_the_switch(self):
        for cpu in NO_LSE_CPUS:
            with self.subTest(cpu=cpu):
                result = self.run_on(cpu, f"LD_PRELOAD={self.library}", "LSE_EMU=0", "LSE_EMU_PATCH=0")
                self.assertEqual(result.returncode, -4, result.stdout + result.stderr)

    def test_it_stays_off_on_a_cpu_with_lse(self):
        result = self.run_on("neoverse-n1", f"LD_PRELOAD={self.library}", "LSE_EMU=1", "LSE_EMU_STATS=1")
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("traps=", result.stderr)


if __name__ == "__main__":
    unittest.main()
