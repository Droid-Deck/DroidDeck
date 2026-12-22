import json
import os
import re
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import unittest

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"
SERVICE = Path(__file__).resolve().parents[2] / "app/src/main/java/com/droiddeck/launcher/session/SessionService.kt"


class SteamPresentationTest(unittest.TestCase):
    def launch(self, enabled=None, inherited=None):
        source = SESSION.read_text()
        begin = source.index("    dd_steam_path=")
        end = source.index("\n    decky_loader=", begin)
        command = source.index('      PATH="$dd_steam_path"')
        command_end = source.index("\n      rc=$?", command)
        script = (source[begin:end] + '\n_dd_ui=(-gamepadui); _dd_cdp=(); _dd_lang=()\n'
                  # 0.5.0 launches through steam_client (the arm64 client, or the x86-64 one under FEX).
                  + 'steam_client=("$steam_root/steamrtarm64/steam")\n'
                  + source[command:command_end])
        env = dict(os.environ)
        for key in ("DD_STEAM_GL_PRESENT", "DD_STEAM_GPU_COMPOSITING", "DD_STEAM_SOFT_COMPOSITING", "DISABLE_GAMESCOPE_WSI", "LIBGL_KOPPER_DISABLE"):
            env.pop(key, None)
        env.pop("TMPDIR", None)
        if enabled is not None:
            env["DD_STEAM_GL_PRESENT"] = enabled
        env.update(inherited or {})
        with tempfile.TemporaryDirectory(prefix="droiddeck-steam-gl-") as tmp:
            program = Path(tmp) / "steamrtarm64/steam"
            program.parent.mkdir()
            program.write_text(f"#!{sys.executable}\n" +
                               'import json, os, sys\nprint(json.dumps({"args":sys.argv[1:],'
                               '"disable":os.getenv("DISABLE_GAMESCOPE_WSI"),'
                               '"kopper":os.getenv("LIBGL_KOPPER_DISABLE"),'
                               '"path":os.getenv("PATH"),'
                               '"tmpdir":os.getenv("TMPDIR"),'
                               '"helper":os.getenv("DD_STEAM_WEBHELPER")}))\n')
            program.chmod(0o755)
            env.update(steam_root=tmp, steam_channel="steamdeck_publicbeta")
            result = subprocess.run(["bash", "-c", script, "test", "steam://open/main"],
                                    env=env, capture_output=True, text=True, timeout=5)
            self.assertEqual(result.returncode, 0, result.stderr)
            launch = json.loads(result.stdout.splitlines()[-1])
            self.assertEqual(launch["path"], "/usr/local/libexec/droiddeck-steam:" + env["PATH"])
            self.assertEqual(launch["helper"], str(Path(tmp) / "steamrtarm64/steamwebhelper"))
            return launch

    def test_webhelper_socket_fits_with_the_native_guest_tmp_alias(self):
        with tempfile.TemporaryDirectory(dir="/tmp") as root:
            native_tmp = Path(root) / ("android-private-" * 6)
            native_tmp.symlink_to("/tmp", target_is_directory=True)
            tmpdir = self.launch(inherited={"TMPDIR": str(native_tmp)})["tmpdir"]
            with tempfile.TemporaryDirectory(prefix=".com.valvesoftware.Steam.", dir=tmpdir) as profile:
                with socket.socket(socket.AF_UNIX) as sock:
                    sock.bind(os.path.join(profile, "SingletonSocket"))
            self.assertEqual(tmpdir, "/tmp")

    def test_steam_defaults_to_guest_tmp(self):
        for inherited in ({}, {"TMPDIR": ""}):
            with self.subTest(inherited=inherited):
                self.assertEqual(self.launch(inherited=inherited)["tmpdir"], "/tmp")

    def test_steam_preserves_a_custom_tmpdir(self):
        with tempfile.TemporaryDirectory(prefix="steam tmp ", dir="/tmp") as custom:
            self.assertEqual(self.launch(inherited={"TMPDIR": custom})["tmpdir"], custom)

    def test_default_keeps_vulkan(self):
        result = self.launch()
        self.assertIn("-cef-use-angle=vulkan", result["args"])
        self.assertNotIn("-cef-disable-gpu-compositing", result["args"])
        self.assertIsNone(result["disable"])
        self.assertIsNone(result["kopper"])

    def test_system_powervr_keeps_gpu_gl_with_software_web_compositing(self):
        result = self.launch("1")
        self.assertIn("-cef-use-angle=gl", result["args"])
        self.assertIn("-cef-use-gl=angle", result["args"])
        self.assertIn("-cef-force-gpu", result["args"])
        self.assertIn("-cef-disable-gpu-compositing", result["args"])
        self.assertNotIn("-cef-disable-gpu", result["args"])
        self.assertEqual(result["disable"], "1")
        self.assertEqual(result["kopper"], "true")
        self.assertEqual(result["args"][-1], "steam://open/main")

    def test_explicit_software_compositing_keeps_gpu_raster(self):
        result = self.launch(inherited={"DD_STEAM_SOFT_COMPOSITING": "1"})
        self.assertIn("-cef-disable-gpu-compositing", result["args"])
        self.assertIn("-cef-force-gpu", result["args"])
        self.assertIn("-cef-use-angle=vulkan", result["args"])
        self.assertNotIn("-cef-disable-gpu", result["args"])

    def test_explicit_gpu_compositing_preserves_vulkan(self):
        result = self.launch(inherited={"DD_STEAM_SOFT_COMPOSITING": "0"})
        self.assertNotIn("-cef-disable-gpu-compositing", result["args"])
        self.assertIn("-cef-force-gpu", result["args"])
        self.assertIn("-cef-use-angle=vulkan", result["args"])

    def test_powervr_presentation_keeps_its_software_fallback(self):
        result = self.launch("1", {"DD_STEAM_SOFT_COMPOSITING": "0"})
        self.assertIn("-cef-disable-gpu-compositing", result["args"])
        self.assertIn("-cef-use-angle=gl", result["args"])

    def test_powervr_presentation_honors_chosen_gpu_compositing(self):
        result = self.launch("1", {"DD_STEAM_GPU_COMPOSITING": "1"})
        self.assertNotIn("-cef-disable-gpu-compositing", result["args"])
        self.assertIn("-cef-force-gpu", result["args"])
        self.assertIn("-cef-use-angle=gl", result["args"])
        self.assertEqual(result["disable"], "1")
        self.assertEqual(result["kopper"], "true")

    def test_disabled_option_preserves_existing_environment(self):
        result = self.launch("0", {"DISABLE_GAMESCOPE_WSI": "0", "LIBGL_KOPPER_DISABLE": "false"})
        self.assertIn("-cef-use-angle=vulkan", result["args"])
        self.assertNotIn("-cef-disable-gpu-compositing", result["args"])
        self.assertEqual(result["disable"], "0")
        self.assertEqual(result["kopper"], "false")

    def test_app_sends_the_name_the_session_reads(self):
        sent = set(re.findall(r'guest\.add\("(DD_STEAM_\w*COMPOSITING)=1"\)', SERVICE.read_text()))
        self.assertIn("DD_STEAM_GPU_COMPOSITING", sent)
        script = SESSION.read_text()
        for name in sent:
            self.assertIn("${%s:" % name, script)


if __name__ == "__main__":
    unittest.main()
