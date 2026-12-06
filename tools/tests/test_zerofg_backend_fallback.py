import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "app/src/main/cpp/waylandcomp/src"
STUB = ROOT / "tools/tests/zerofg_stub"


class ZeroFGBackendFallbackTest(unittest.TestCase):
    """framegen_zerofg.cpp asks ZeroFG for Auto and, when Auto fails at creation or at Resize, for Compat once."""

    @classmethod
    def setUpClass(cls):
        compiler = shutil.which(os.environ.get("CXX", "c++"))
        if compiler is None:
            raise unittest.SkipTest("A host C++ compiler is required")
        candidates = [Path("/usr/include/vulkan"), Path("/opt/homebrew/include/vulkan")]
        for key in ("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "NDK_HOME"):
            if os.environ.get(key):
                candidates.extend(Path(os.environ[key]).glob("toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
        for sdk in {Path(os.environ.get("ANDROID_HOME", "/nonexistent")),
                    Path(os.environ.get("ANDROID_SDK_ROOT", "/nonexistent")),
                    Path.home() / "Library/Android/sdk", Path.home() / "Android/Sdk"}:
            candidates.extend(sdk.glob("ndk/*/toolchains/llvm/prebuilt/*/sysroot/usr/include/vulkan"))
        headers = next((p for p in candidates if (p / "vulkan.h").is_file()), None)
        if headers is None:
            raise unittest.SkipTest("Vulkan headers from the Android NDK or system SDK are required")
        cls.temp = tempfile.TemporaryDirectory(prefix="droiddeck-zerofg-backend-")
        cls.addClassCleanup(cls.temp.cleanup)
        work = Path(cls.temp.name)
        shutil.copytree(headers, work / "include/vulkan", ignore=shutil.ignore_patterns("*.hpp"))
        if (headers.parent / "vk_video").is_dir():
            shutil.copytree(headers.parent / "vk_video", work / "include/vk_video")
        cls.binary = work / "zerofg-backend"
        build = subprocess.run([
            compiler, "-std=c++17", "-O1", "-Wall", "-Wextra", "-Wno-missing-field-initializers",
            "-Wno-unused-parameter", "-I" + str(STUB), "-I" + str(work / "include"), "-I" + str(SRC),
            str(ROOT / "tools/tests/zerofg_backend_harness.cpp"), str(SRC / "framegen_zerofg.cpp"),
            "-o", str(cls.binary),
        ], capture_output=True, text=True, timeout=120)
        if build.returncode:
            raise RuntimeError(build.stdout + build.stderr)

    def run_case(self, mode):
        result = subprocess.run([str(self.binary), mode], capture_output=True, text=True, timeout=10)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        lines = result.stdout.splitlines()
        self.assertTrue(lines and lines[0].startswith("PASS "), result.stdout)
        values = dict(item.split("=", 1) for item in lines[0].split()[1:])
        events = next(l for l in lines if l.startswith("events="))[len("events="):].split(",")
        logs = [l[len("log="):] for l in lines if l.startswith("log=")]
        reason = next(l for l in lines if l.startswith("reason="))[len("reason="):]
        values["backend"] = next(l for l in lines if l.startswith("backend="))[len("backend="):]
        return values, events, logs, reason

    def test_auto_that_works_is_kept_and_compat_is_never_asked_for(self):
        values, events, logs, _ = self.run_case("auto-ok")
        self.assertEqual(events, ["create:auto:ok", "resize:auto:ok", "resize:auto:ok"])
        self.assertEqual((values["started"], values["prepared"], values["resized_again"], values["unavailable"]),
                         ("1", "1", "1", "0"))
        self.assertTrue(any("Auto -> Modern, patch pass q8" in l for l in logs), logs)
        self.assertFalse(any("Compat" in l for l in logs), logs)
        self.assertEqual(values["backend"], "Auto")

    def test_auto_refused_at_creation_retries_once_on_compat(self):
        values, events, logs, _ = self.run_case("auto-create-fails")
        self.assertEqual(events, ["create:auto:fail", "create:compat:ok", "resize:compat:ok", "resize:compat:ok"])
        self.assertEqual((values["started"], values["prepared"], values["resized_again"], values["unavailable"]),
                         ("1", "1", "1", "0"))
        self.assertTrue(any("creation on Auto failed" in l and "retrying on Compat" in l for l in logs), logs)
        self.assertTrue(any("ready: Compat (fallback after Auto failed)" in l for l in logs), logs)
        self.assertEqual(values["backend"], "Compat")

    def test_auto_refused_at_resize_recreates_the_engine_on_compat(self):
        values, events, logs, _ = self.run_case("auto-resize-fails")
        self.assertEqual(events, ["create:auto:ok", "resize:auto:fail", "create:compat:ok", "resize:compat:ok",
                                  "resize:compat:ok"])
        self.assertEqual((values["prepared"], values["resized_again"], values["unavailable"], values["live"]),
                         ("1", "1", "0", "1"))
        self.assertTrue(any("resize on Auto failed" in l for l in logs), logs)
        self.assertTrue(any("on Compat (fallback after Auto's resize failed)" in l for l in logs), logs)
        self.assertEqual(values["backend"], "Compat")

    def test_a_new_session_asks_for_auto_again(self):
        values, events, _, _ = self.run_case("restart")
        self.assertEqual(events[:4], ["create:auto:ok", "resize:auto:fail", "create:compat:ok", "resize:compat:ok"])
        self.assertEqual(events[4:], ["create:auto:ok", "resize:auto:ok", "resize:auto:ok"])
        self.assertEqual((values["restarted"], values["unavailable"]), ("1", "0"))
        self.assertEqual(values["backend"], "Auto")

    def test_compat_refused_too_reports_frame_generation_unavailable(self):
        values, events, logs, reason = self.run_case("both-create-fail")
        self.assertEqual(events, ["create:auto:fail", "create:compat:fail"])
        self.assertEqual((values["started"], values["unavailable"], values["live"]), ("0", "1", "0"))
        self.assertTrue(reason.startswith("interpolator creation failed"), reason)
        self.assertEqual(values["backend"], "none")

    def test_compat_resize_refused_too_fails_without_a_third_engine(self):
        values, events, _, reason = self.run_case("both-resize-fail")
        self.assertEqual(events, ["create:auto:ok", "resize:auto:fail", "create:compat:ok", "resize:compat:fail"])
        self.assertEqual((values["prepared"], values["unavailable"]), ("0", "1"))
        self.assertTrue(reason.startswith("resize failed"), reason)


if __name__ == "__main__":
    unittest.main()
