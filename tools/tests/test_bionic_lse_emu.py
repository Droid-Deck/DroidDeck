import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
BUILD = ROOT / "tools/bionic-runtime/build.sh"
LAUNCH = ROOT / "tools/bionic-runtime/tool/launch.sh"


class BionicLseEmulatorTest(unittest.TestCase):
    def test_bionic_runtime_builds_a_baseline_android_library_and_audits_it(self):
        build = BUILD.read_text()
        self.assertIn('-march=armv8-a -mno-outline-atomics', build)
        self.assertIn('"$ROOT/tools/linuxfs/lse-emu/lse_emu.c"', build)
        self.assertIn('"$PACK/preload/liblse_emu.so"', build)
        self.assertIn('"$TC/llvm-objdump" -d "$PACK/preload/liblse_emu.so"', build)
        self.assertIn('Bionic liblse_emu.so itself contains LSE/RCpc instructions', build)
        self.assertIn('ldapr', build)
        self.assertIn('"$CC" -O2 -Wall "$HERE/gstag.c" -o "$PACK/bin/gstag"', build)

    def test_bionic_and_glibc_keep_the_native_lse_fast_path(self):
        emulator = (ROOT / "tools/linuxfs/lse-emu/lse_emu.c").read_text()
        glibc_tests = (ROOT / "tools/tests/test_lse_emu.py").read_text()
        self.assertIn("getauxval(AT_HWCAP) & HWCAP_ATOMICS", emulator)
        self.assertIn("return;                                             // CPU has real LSE", emulator)
        self.assertIn("test_it_stays_off_on_a_cpu_with_lse", glibc_tests)

    def test_bionic_wine_preloads_the_emulator_before_other_hooks(self):
        launch = LAUNCH.read_text()
        self.assertIn('export LSE_EMU=1 LSE_EMU_PATCH=0 LSE_EMU_LOG=$LOG', launch)
        preload = next(line for line in launch.splitlines() if line.startswith("PRELOAD="))
        entries = preload.removeprefix("PRELOAD=").split(":")
        self.assertEqual("$PACK/preload/liblse_emu.so", entries[0])
        self.assertEqual("$PACK/preload/libexecshim.so", entries[1])
        self.assertIn("LSE emulator: enabled for Bionic Wine (trap-only)", launch)


if __name__ == "__main__":
    unittest.main()
