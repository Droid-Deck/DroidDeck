import os
from pathlib import Path
import shlex
import shutil
import subprocess
import tempfile
import unittest

from test_sempool_preload import NTDLL, PROGRAM, SemaphorePoolPreloadTest

ROOT = Path(__file__).resolve().parents[1]
NDK = os.environ.get("ANDROID_NDK_HOME") or os.environ.get("ANDROID_NDK_ROOT") or os.environ.get("NDK")
ADB = os.environ.get("ADB", "adb")
REMOTE = "/data/local/tmp/dd-sempool-test"


class BionicSemaphorePoolTest(SemaphorePoolPreloadTest):
    @classmethod
    def setUpClass(cls):
        if not NDK:
            raise unittest.SkipTest("ANDROID_NDK_HOME, ANDROID_NDK_ROOT or NDK is required")
        if shutil.which(ADB) is None:
            raise unittest.SkipTest("adb is required")
        state = subprocess.run([ADB, "get-state"], capture_output=True, text=True)
        if state.returncode or state.stdout.strip() != "device":
            raise unittest.SkipTest("one Android device, or ANDROID_SERIAL, is required")
        prebuilt = Path(NDK) / "toolchains/llvm/prebuilt"
        hosts = [p for p in prebuilt.iterdir() if p.is_dir()] if prebuilt.is_dir() else []
        if not hosts:
            raise unittest.SkipTest("NDK LLVM toolchain is missing")
        cc = hosts[0] / "bin/aarch64-linux-android30-clang"
        if not cc.exists():
            raise unittest.SkipTest("Android API 30 AArch64 compiler is missing")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        (tmp / "ntdll.c").write_text(NTDLL)
        (tmp / "prog.c").write_text(PROGRAM)
        subprocess.run([
            str(cc), "-std=c11", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-fvisibility=hidden", "-pthread",
            str(ROOT / "linuxfs/preload/sempool.c"), str(ROOT / "bionic-runtime/sempool_helpers.c"),
            "-ldl", "-o", str(tmp / "libsempool.so"),
        ], check=True)
        subprocess.run([
            str(cc), "-std=c11", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-fvisibility=hidden", "-pthread",
            "-DSP_SERVER_EXCLUSIVE_HANDLES=0", str(ROOT / "linuxfs/preload/sempool.c"),
            str(ROOT / "bionic-runtime/sempool_helpers.c"), "-ldl", "-o", str(tmp / "libsempool-pass.so"),
        ], check=True)
        subprocess.run([str(cc), "-shared", "-fPIC", "-O2", "-Wl,-soname,ntdll.so", "-o", str(tmp / "ntdll.so"),
                        str(tmp / "ntdll.c")], check=True)
        subprocess.run([str(cc), "-O1", "-pthread", "-o", str(tmp / "prog"), str(tmp / "prog.c"),
                        str(tmp / "ntdll.so"), "-Wl,-rpath,$ORIGIN"], check=True)
        readelf = hosts[0] / "bin/llvm-readelf"
        needed = subprocess.run([str(readelf), "-d", str(tmp / "prog")], check=True,
                                capture_output=True, text=True).stdout
        if "(NEEDED)" not in needed or "[ntdll.so]" not in needed:
            raise AssertionError("prog must depend on ntdll.so by SONAME, not its temporary build path")
        subprocess.run([ADB, "shell", "mkdir -p " + REMOTE], check=True)
        for name in ("libsempool.so", "ntdll.so", "prog"):
            subprocess.run([ADB, "push", str(tmp / name), REMOTE + "/" + name], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        if hasattr(cls, "tmp"):
            subprocess.run([ADB, "shell", "rm -rf " + REMOTE], capture_output=True)
            cls.tmp.cleanup()

    def run_program(self, mode, protocol="40,21", library="libsempool.so"):
        sempool = "DD_SEMPOOL=" + shlex.quote(protocol) + " " if protocol else ""
        command = ("cd " + REMOTE + " && TMPDIR=" + REMOTE + " " + sempool +
                   "LD_PRELOAD=" + REMOTE + "/" + library + " ./prog " + shlex.quote(mode) + "; echo $?")
        out = subprocess.run([ADB, "shell", command], capture_output=True, text=True, timeout=120)
        lines = out.stdout.split()
        self.assertEqual(lines[-1:], ["0"], out.stdout + out.stderr)
        creates, closes, others, distinct = map(int, lines[:-1])
        return creates, closes, others, distinct

    def test_disabled_exclusive_handles_pass_through(self):
        self.assertEqual(self.run_program("loop", library="libsempool-pass.so"), (1000, 1000, 0, 1000))


del SemaphorePoolPreloadTest

if __name__ == "__main__":
    unittest.main()
