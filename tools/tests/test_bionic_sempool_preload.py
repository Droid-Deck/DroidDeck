import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

from test_sempool_preload import NTDLL, PROGRAM

ROOT = Path(__file__).resolve().parents[1]
NDK = os.environ.get("ANDROID_NDK_HOME") or os.environ.get("ANDROID_NDK_ROOT")
ADB = os.environ.get("ADB", "adb")


class BionicSemaphorePoolTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if not NDK:
            raise unittest.SkipTest("ANDROID_NDK_HOME or ANDROID_NDK_ROOT is required")
        if shutil.which(ADB) is None:
            raise unittest.SkipTest("adb is required")
        devices = subprocess.run([ADB, "get-state"], capture_output=True, text=True)
        if devices.returncode or devices.stdout.strip() != "device":
            raise unittest.SkipTest("one connected Android device is required")
        prebuilt = Path(NDK) / "toolchains/llvm/prebuilt"
        hosts = [p for p in prebuilt.iterdir() if p.is_dir()]
        if not hosts:
            raise unittest.SkipTest("NDK LLVM toolchain is missing")
        cls.cc = hosts[0] / "bin/aarch64-linux-android30-clang"
        if not cls.cc.exists():
            raise unittest.SkipTest("Android API 30 AArch64 compiler is missing")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        (tmp / "ntdll.c").write_text(NTDLL)
        (tmp / "prog.c").write_text(PROGRAM)
        subprocess.run([
            str(cls.cc), "-shared", "-fPIC", "-O2", "-Wall", "-o",
            str(tmp / "libsempool.so"),
            str(ROOT / "linuxfs/preload/sempool.c"),
            str(ROOT / "bionic-runtime/sempool_helpers.c"),
            "-DSP_SERVER_EXCLUSIVE_HANDLES=0", "-ldl", "-pthread",
        ], check=True)
        subprocess.run([
            str(cls.cc), "-shared", "-fPIC", "-O2", "-o",
            str(tmp / "ntdll.so"), str(tmp / "ntdll.c"),
        ], check=True)
        subprocess.run([
            str(cls.cc), "-O1", "-pthread", "-o", str(tmp / "prog"),
            str(tmp / "prog.c"), str(tmp / "ntdll.so"),
            "-Wl,-rpath,$ORIGIN",
        ], check=True)
        cls.remote = "/data/local/tmp/dd-sempool-test"
        subprocess.run([ADB, "shell", "mkdir", "-p", cls.remote], check=True)
        for name in ("libsempool.so", "ntdll.so", "prog"):
            subprocess.run([ADB, "push", str(tmp / name), cls.remote + "/" + name],
                           check=True, capture_output=True, text=True)

    @classmethod
    def tearDownClass(cls):
        if hasattr(cls, "tmp"):
            subprocess.run([ADB, "shell", "rm", "-rf", cls.remote],
                           capture_output=True, text=True)
            cls.tmp.cleanup()

    def test_create_close_loop_reaches_server_once(self):
        result = subprocess.run([
            ADB, "shell", "sh", "-c",
            "cd " + self.remote +
            " && DD_SEMPOOL=40,21 LD_PRELOAD=\"$PWD/libsempool.so\" ./prog loop"
        ], capture_output=True, text=True, timeout=120)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(tuple(map(int, result.stdout.split())), (1, 0, 0, 1))


if __name__ == "__main__":
    unittest.main()
