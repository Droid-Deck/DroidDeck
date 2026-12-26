import contextlib
import errno
import fcntl
import hashlib
import io
import json
import lzma
import os
import re
import shutil
from pathlib import Path
import runpy
import shlex
import struct
import subprocess
import sys
import tempfile
import threading
import time
from unittest import mock
import unittest
import zipfile
from unittest.mock import patch

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
MODULE = runpy.run_path(str(BIN / "droiddeck-game-env"))
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))
STATE = tempfile.TemporaryDirectory()
COMPAT["main"].__globals__["COMPAT_DIR"] = STATE.name
MODULE["sha_ni_openssl"].__globals__["OPENSSL_SCAN_CACHE"] = Path(STATE.name) / "openssl-sha-ni.json"


def loader(path, resources=b"", machine=0x14C, section=b".rsrc", legacy=False, tail=b"", pe=0x80, data=0x400):
    dos = bytearray(pe)
    dos[:2] = b"MZ"
    dos[0x3C:0x40] = pe.to_bytes(4, "little")
    if legacy:
        dos[0x30:0x34] = b"Inno"
    header = b"PE\0\0" + machine.to_bytes(2, "little") + (1).to_bytes(2, "little") + bytes(12) \
        + (0xE0).to_bytes(2, "little") + bytes(2)
    entry = section.ljust(8, b"\0") + bytes(8) + len(resources).to_bytes(4, "little") \
        + data.to_bytes(4, "little") + bytes(16)
    path.write_bytes((bytes(dos) + header + bytes(0xE0) + entry).ljust(data, b"\0") + resources + tail)
    return str(path)


class UpscalerSettingsTest(unittest.TestCase):
    def setUp(self):
        self.root = tempfile.mkdtemp()
        Path(self.root, "bridges/x86_64-windows").mkdir(parents=True)
        Path(self.root, "bridges/x86_64-windows/libxess.dll").write_bytes(b"MZ")
        self.run = os.path.join(self.root, "run")
        self.patch = patch.dict(MODULE["upscale_settings"].__globals__, {"UPSCALE_ROOT": self.root, "UPSCALE_RUN": self.run})
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        shutil.rmtree(self.root)

    def test_off_leaves_the_environment_alone(self):
        env = {"DROIDDECK_UPSCALE_MODE": "off", "WINEDLLOVERRIDES": "dxgi=n"}
        self.assertEqual((env, []), MODULE["upscale_settings"](env, None))

    def game(self, *files):
        exe_dir = Path(self.root, "library", "game", "Binaries", "Win64")
        exe_dir.mkdir(parents=True, exist_ok=True)
        (exe_dir / "Game-Win64-Shipping.exe").write_bytes(b"MZ")
        for rel in files:
            path = Path(self.root, "library", "game", rel)
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"MZ")
        return str(exe_dir / "Game-Win64-Shipping.exe")

    def recorded(self):
        deadline = time.monotonic() + 10
        while not Path(self.run, "game").exists() and time.monotonic() < deadline:
            time.sleep(0.01)
        return Path(self.run, "game").read_text()

    def test_nothing_stored_leaves_the_upscaler_off_even_with_upscaler_files(self):
        exe = self.game("Plugins/DLSS/Binaries/ThirdParty/Win64/nvngx_dlss.dll", "Binaries/Win64/libxess.dll")
        env = {"WINEDLLOVERRIDES": "dxgi=n"}
        result, notes = MODULE["upscale_settings"](env, None, exe, "42")
        self.assertEqual(env, result)
        self.assertEqual([], notes)
        self.assertEqual("app=42\nfiles=libxess.dll,nvngx_dlss.dll\nupscaler=0\nxess=0\n", self.recorded())

    def test_auto_turns_dlss_mode_on_for_a_game_with_dlss_files(self):
        exe = self.game("Plugins/DLSS/Binaries/ThirdParty/Win64/nvngx_dlss.dll", "Binaries/Win64/libxess.dll")
        env, notes = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "auto"}, None, exe, "42")
        self.assertEqual("1", env["DROIDDECK_UPSCALE"])
        self.assertEqual("rtx", env["DROIDDECK_UPSCALE_GPU_SPOOF"])
        self.assertTrue(any("auto: the game has libxess.dll, nvngx_dlss.dll" in n for n in notes))
        self.assertEqual("app=42\nfiles=libxess.dll,nvngx_dlss.dll\nupscaler=1\nxess=0\n", Path(self.run, "game").read_text())

    def test_auto_without_dlss_files_runs_fsr_mode_without_the_nvidia_spoof(self):
        exe = self.game("Binaries/Win64/ffx_fsr2_api_x64.dll")
        env, notes = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "auto"}, None, exe, "42")
        self.assertEqual("off", env["DROIDDECK_UPSCALE_GPU_SPOOF"])
        self.assertNotIn("nvapi64", env["WINEDLLOVERRIDES"])
        self.assertTrue(any("no NVIDIA spoof" in n for n in notes))

    def test_auto_leaves_a_game_without_upscaler_files_alone(self):
        exe = self.game("Binaries/Win64/steam_api64.dll")
        env = {"WINEDLLOVERRIDES": "dxgi=n", "DROIDDECK_UPSCALE_MODE": "auto"}
        result, notes = MODULE["upscale_settings"](env, None, exe, "42")
        self.assertEqual(env, result)
        self.assertTrue(any("auto: off" in n for n in notes))
        self.assertEqual("app=42\nfiles=\nupscaler=0\nxess=0\n", Path(self.run, "game").read_text())

    def test_off_still_records_the_files_for_the_in_game_menu(self):
        exe = self.game("Binaries/Win64/nvngx_dlss.dll")
        env = {"DROIDDECK_UPSCALE_MODE": "off"}
        self.assertEqual((env, []), MODULE["upscale_settings"](env, None, exe, "42"))
        self.assertEqual("app=42\nfiles=nvngx_dlss.dll\nupscaler=0\nxess=0\n", self.recorded())

    def test_auto_finds_unreal_plugins_from_the_root_launcher(self):
        self.game("Plugins/Runtime/Nvidia/DLSS/Binaries/ThirdParty/Win64/nvngx_dlss.dll")
        Path(self.root, "library", "game", "Content").mkdir()
        Path(self.root, "library", "Game.exe").write_bytes(b"MZ")
        self.assertEqual(["nvngx_dlss.dll"], MODULE["upscale_scan"](os.path.join(self.root, "library", "Game.exe")))

    def test_auto_skips_data_folders_and_stops_at_the_folder_cap(self):
        exe = self.game("Content/Movies/nvngx_dlss.dll")
        self.assertEqual([], MODULE["upscale_scan"](exe))
        with patch.dict(MODULE["upscale_scan"].__globals__, {"UPSCALE_SCAN_MAX_DIRS": 1}):
            self.assertEqual([], MODULE["upscale_scan"](self.game("Binaries/Win64/x/libxess.dll")))

    def test_auto_without_the_bridge_pack_says_why(self):
        exe = self.game("Binaries/Win64/libxess.dll")
        os.unlink(os.path.join(self.root, "bridges/x86_64-windows/libxess.dll"))
        env = {"DROIDDECK_UPSCALE_MODE": "auto"}
        result, notes = MODULE["upscale_settings"](env, None, exe, "42")
        self.assertEqual(env, result)
        self.assertTrue(any("not installed" in n for n in notes))

    def test_an_npu_switched_on_after_the_session_started_runs_npu_engines(self):
        env = {"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "fsr4_1_lite_npu",
               "DROIDDECK_UPSCALE_NPU": "0", "DROIDDECK_UPSCALE_HTP_ARCH": "v79"}
        with patch.object(MODULE["upscale_settings"].__globals__["os"].path, "exists", return_value=True):
            result, _ = MODULE["upscale_settings"](env, None)
        self.assertEqual("fsr4_1_lite_npu", result["DROIDDECK_UPSCALE_BACKEND"])
        self.assertEqual("1", result["DROIDDECK_UPSCALE_NPU"])
        with patch.object(MODULE["upscale_settings"].__globals__["os"].path, "exists", return_value=False):
            result, _ = MODULE["upscale_settings"](env, None)
        self.assertEqual("fsr4_1_lite_gpu", result["DROIDDECK_UPSCALE_BACKEND"])

    def test_render_size_reaches_the_bridges_and_npu_sync_is_ignored(self):
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_RENDER": "performance",
                                             "DROIDDECK_UPSCALE_NPU_SYNC": "1"}, None)
        self.assertEqual("2.0", env["DROIDDECK_UPSCALE_RENDER_SCALE"])
        self.assertEqual("async", env["DROIDDECK_UPSCALE_NPU_SYNC"])
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_RENDER": "bogus"}, None)
        self.assertNotIn("DROIDDECK_UPSCALE_RENDER_SCALE", env)

    def test_fsr_mode_overrides_the_upscaler_dlls_without_spoofing(self):
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "WINEDLLOVERRIDES": "dxgi=n"}, None)
        self.assertEqual("1", env["DROIDDECK_UPSCALE"])
        self.assertTrue(env["WINEDLLOVERRIDES"].startswith("dxgi=n;libxess=b,n;"))
        self.assertNotIn("nvapi64", env["WINEDLLOVERRIDES"])
        self.assertNotIn("DXVK_CONFIG", env)
        self.assertEqual(self.root + "/bridges", env["WINEDLLPATH"])
        self.assertEqual("off", env["DROIDDECK_UPSCALE_GPU_SPOOF"])

    def test_dlss_mode_spoofs_an_nvidia_gpu(self):
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss", "DXVK_CONFIG": "a = 1"}, None)
        self.assertIn("nvngx=b,n", env["WINEDLLOVERRIDES"])
        self.assertIn("nvapi64=b,n", env["WINEDLLOVERRIDES"])
        self.assertEqual("1", env["PROTON_ENABLE_NVAPI"])
        self.assertTrue(env["DXVK_CONFIG"].startswith("a = 1; dxgi.hideNvidiaGpu = False; dxgi.customVendorId = 10de"))

    def test_upscale_old_fsr4_npu_runs_full_fsr4_and_sgsr2_passes(self):
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "fsr4_0_npu",
                                             "DROIDDECK_UPSCALE_NPU": "1"}, None)
        self.assertEqual("fsr4_1_full_npu", env["DROIDDECK_UPSCALE_BACKEND"])
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "fsr4_1_full_npu"}, None)
        self.assertEqual("fsr4_1_full_gpu", env["DROIDDECK_UPSCALE_BACKEND"])
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "sgsr2_gpu"}, None)
        self.assertEqual("sgsr2_gpu", env["DROIDDECK_UPSCALE_BACKEND"])

    def test_npu_engines_fall_back_to_the_gpu_without_an_npu(self):
        env, notes = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "fsr4_1_lite_npu"}, None)
        self.assertEqual("fsr4_1_lite_gpu", env["DROIDDECK_UPSCALE_BACKEND"])
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "fsr4_1_lite_npu",
                                             "DROIDDECK_UPSCALE_NPU": "1"}, None)
        self.assertEqual("fsr4_1_lite_npu", env["DROIDDECK_UPSCALE_BACKEND"])

    def test_without_the_bridge_pack_the_game_starts_without_the_upscaler(self):
        os.unlink(os.path.join(self.root, "bridges/x86_64-windows/libxess.dll"))
        env = {"DROIDDECK_UPSCALE_MODE": "fsr"}
        result, notes = MODULE["upscale_settings"](env, None)
        self.assertEqual(env, result)
        self.assertTrue(notes)

    def test_the_control_file_follows_this_games_settings(self):
        Path(self.run).mkdir()
        Path(self.run, "ctrl").write_text("enabled=0\nbackend=fsr4_1_lite_gpu\nsharpness=0.55\nnpu_sync=0\n")
        _, notes = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "xess3_gpu",
                                               "DROIDDECK_UPSCALE_SHARPNESS": "40"}, None)
        self.assertEqual("enabled=1\nbackend=xess3_gpu\nsharpness=0.40\nnpu_sync=0\n", Path(self.run, "ctrl").read_text())
        self.assertFalse([n for n in notes if "control file" in n])

    def test_the_xess_runtime_goes_into_any_upscaler_game_once_downloaded(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        Path(prefix, "pfx/drive_c/windows/system32").mkdir(parents=True)
        source = Path(self.root, "data/xess", MODULE["UPSCALE_XESS"])
        source.parent.mkdir(parents=True)
        source.write_bytes(b"MZ-xess")
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "fsr4_1_lite_gpu"}, prefix, None, "42")
        target = Path(prefix, "pfx/drive_c/windows/system32", MODULE["UPSCALE_XESS"])
        self.assertEqual(b"MZ-xess", target.read_bytes())
        self.assertEqual(source.stat().st_ino, target.stat().st_ino)
        self.assertEqual("app=42\nfiles=\nupscaler=1\nxess=1\n", Path(self.run, "game").read_text())

    def test_the_xess_runtime_goes_into_the_prefix_the_launch_environment_names(self):
        stale, actual = tempfile.mkdtemp(), tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, stale, True)
        self.addCleanup(shutil.rmtree, actual, True)
        for prefix in (stale, actual):
            Path(prefix, "pfx/drive_c/windows/system32").mkdir(parents=True)
        source = Path(self.root, "data/xess", MODULE["UPSCALE_XESS"])
        source.parent.mkdir(parents=True)
        source.write_bytes(b"MZ-xess")
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "xess3_gpu",
                                    "STEAM_COMPAT_DATA_PATH": actual + "/"}, stale, None, "42")
        self.assertEqual(b"MZ-xess", Path(actual, "pfx/drive_c/windows/system32", MODULE["UPSCALE_XESS"]).read_bytes())
        self.assertFalse(Path(stale, "pfx/drive_c/windows/system32", MODULE["UPSCALE_XESS"]).exists())
        self.assertEqual("app=42\nfiles=\nupscaler=1\nxess=1\n", Path(self.run, "game").read_text())

    def test_a_failed_xess_replace_is_not_recorded_as_placed(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        system32 = Path(prefix, "pfx/drive_c/windows/system32")
        system32.mkdir(parents=True)
        Path(system32, MODULE["UPSCALE_XESS"]).write_bytes(b"MZ-old")
        source = Path(self.root, "data/xess", MODULE["UPSCALE_XESS"])
        source.parent.mkdir(parents=True)
        source.write_bytes(b"MZ-xess")
        def failing_link(*_args, **_kwargs):
            raise OSError("read-only")
        scope = MODULE["upscale_settings"].__globals__
        self.addCleanup(scope.__setitem__, "upscale_link", scope["upscale_link"])
        scope["upscale_link"] = failing_link
        _, notes = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "xess3_gpu"}, prefix, None, "42")
        self.assertEqual("app=42\nfiles=\nupscaler=1\nxess=0\n", Path(self.run, "game").read_text())
        self.assertTrue([n for n in notes if n.startswith("XeSS: read-only")])

    def test_dlss_mode_turns_the_signature_fix_on_unless_switched_off(self):
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, None)
        self.assertEqual("1", env["DROIDDECK_UPSCALE_SIGFIX"])
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss", "DROIDDECK_UPSCALE_SIGFIX": "0"}, None)
        self.assertEqual("0", env["DROIDDECK_UPSCALE_SIGFIX"])
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr"}, None)
        self.assertNotIn("DROIDDECK_UPSCALE_SIGFIX", env)
    def test_dlss_mode_puts_nvapi_and_ngx_in_system32_and_other_modes_take_ours_out(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        system32 = Path(prefix, "pfx/drive_c/windows/system32")
        system32.mkdir(parents=True)
        for name in ("nvapi64.dll", "_nvngx.dll", "nvngx.dll", "nvngx_dlss.dll"):
            Path(self.root, "bridges/x86_64-windows", name).write_bytes(b"MZ-v1-" + name.encode())
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, prefix)
        self.assertEqual(b"MZ-v1-nvapi64.dll", (system32 / "nvapi64.dll").read_bytes())
        self.assertEqual(b"MZ-v1-_nvngx.dll", (system32 / "_nvngx.dll").read_bytes())
        Path(self.root, "bridges/x86_64-windows/_nvngx.dll").unlink()
        Path(self.root, "bridges/x86_64-windows/_nvngx.dll").write_bytes(b"MZ-v2-_nvngx.dll")
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, prefix)
        self.assertEqual(b"MZ-v2-_nvngx.dll", (system32 / "_nvngx.dll").read_bytes())
        self.assertEqual("rtx", env["DROIDDECK_UPSCALE_GPU_SPOOF"])
        (system32 / "nvngx.dll").write_bytes(b"someone else's nvngx")
        env, _ = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr"}, prefix)
        self.assertEqual("off", env["DROIDDECK_UPSCALE_GPU_SPOOF"])
        self.assertFalse((system32 / "nvapi64.dll").exists())
        self.assertFalse((system32 / "_nvngx.dll").exists())
        self.assertEqual(b"someone else's nvngx", (system32 / "nvngx.dll").read_bytes())


    def test_a_foreign_nvapi_is_kept_aside_in_dlss_mode_and_back_after_it(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        system32 = Path(prefix, "pfx/drive_c/windows/system32")
        system32.mkdir(parents=True)
        (system32 / "nvapi64.dll").write_bytes(b"MZ-dxvk-nvapi")
        for name in ("nvapi64.dll", "_nvngx.dll", "nvngx.dll", "nvngx_dlss.dll"):
            Path(self.root, "bridges/x86_64-windows", name).write_bytes(b"MZ-v1-" + name.encode())
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, prefix)
        self.assertEqual(b"MZ-v1-nvapi64.dll", (system32 / "nvapi64.dll").read_bytes())
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, prefix)
        self.assertEqual(b"MZ-dxvk-nvapi", (system32 / ("nvapi64.dll" + MODULE["UPSCALE_NGX_SAVED"])).read_bytes())
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr"}, prefix)
        self.assertEqual(b"MZ-dxvk-nvapi", (system32 / "nvapi64.dll").read_bytes())
        self.assertFalse((system32 / ("nvapi64.dll" + MODULE["UPSCALE_NGX_SAVED"])).exists())
        self.assertFalse((system32 / "_nvngx.dll").exists())

    def test_a_set_aside_nvapi_comes_back_when_our_copy_never_landed(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        system32 = Path(prefix, "pfx/drive_c/windows/system32")
        system32.mkdir(parents=True)
        (system32 / ("nvapi64.dll" + MODULE["UPSCALE_NGX_SAVED"])).write_bytes(b"MZ-dxvk-nvapi")
        Path(self.root, "bridges/x86_64-windows", "nvapi64.dll").write_bytes(b"MZ-v1-nvapi64.dll")
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr"}, prefix)
        self.assertEqual(b"MZ-dxvk-nvapi", (system32 / "nvapi64.dll").read_bytes())
        self.assertFalse((system32 / ("nvapi64.dll" + MODULE["UPSCALE_NGX_SAVED"])).exists())

    def test_our_ngx_copies_go_after_a_newer_bridge_pack_but_replaced_ones_stay(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        system32 = Path(prefix, "pfx/drive_c/windows/system32")
        system32.mkdir(parents=True)
        for name in ("nvapi64.dll", "_nvngx.dll", "nvngx.dll", "nvngx_dlss.dll"):
            Path(self.root, "bridges/x86_64-windows", name).write_bytes(b"MZ-v1-" + name.encode())
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, prefix)
        self.assertTrue(Path(prefix, "pfx", MODULE["UPSCALE_NGX_RECORD"]).is_file())
        for name in ("nvapi64.dll", "_nvngx.dll", "nvngx.dll", "nvngx_dlss.dll"):
            Path(self.root, "bridges/x86_64-windows", name).write_bytes(b"MZ-v2-" + name.encode())
        (system32 / "nvngx.dll").write_bytes(b"someone else's nvngx")
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr"}, prefix)
        self.assertEqual(["nvngx.dll"], sorted(p.name for p in system32.iterdir()))
        self.assertFalse(Path(prefix, "pfx", MODULE["UPSCALE_NGX_RECORD"]).exists())

    def test_off_takes_our_nvapi_and_ngx_copies_out_too(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        system32 = Path(prefix, "pfx/drive_c/windows/system32")
        system32.mkdir(parents=True)
        for name in ("nvapi64.dll", "_nvngx.dll", "nvngx.dll", "nvngx_dlss.dll"):
            Path(self.root, "bridges/x86_64-windows", name).write_bytes(b"MZ-" + name.encode())
        MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "dlss"}, prefix)
        self.assertTrue((system32 / "nvapi64.dll").exists())
        env = {"DROIDDECK_UPSCALE_MODE": "off"}
        self.assertEqual((env, []), MODULE["upscale_settings"](env, prefix))
        self.assertEqual([], sorted(p.name for p in system32.iterdir()))

    def test_a_game_started_on_xess_without_the_runtime_says_so(self):
        prefix = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, prefix, True)
        Path(prefix, "pfx/drive_c/windows/system32").mkdir(parents=True)
        _, notes = MODULE["upscale_settings"]({"DROIDDECK_UPSCALE_MODE": "fsr", "DROIDDECK_UPSCALE_ENGINE": "xess3_gpu"}, prefix)
        self.assertTrue([n for n in notes if "XeSS runtime not downloaded" in n])

    def test_the_app_stages_every_dll_the_bridge_build_makes(self):
        repo = Path(__file__).resolve().parents[2]
        build = (repo / "tools/upscale/bridges/build.sh").read_text()
        built = set(re.search(r"names=\(([^)]*)\)", build).group(1).split())
        kotlin = (repo / "app/src/main/java/com/droiddeck/launcher/session/UpscaleComponent.kt").read_text()
        staged = set(re.findall(r'"([A-Za-z0-9_]+\.dll)"', kotlin[kotlin.index("BRIDGE_NAMES"):kotlin.index("BRIDGE_FILES")]))
        self.assertEqual(built, staged)

    def test_ngx_registry_entries_wait_for_a_settled_registry(self):
        whole = "WINE REGISTRY Version 2\n\n[Software\\\\Wine] 1\n"
        with tempfile.TemporaryDirectory() as prefix:
            pfx = Path(prefix, "pfx")
            pfx.mkdir()
            reg = pfx / "system.reg"
            reg.write_text(whole)
            (pfx / MODULE["HIVE_REPAIR"]).write_bytes(b"")
            self.assertFalse(MODULE["upscale_registry"](prefix))
            self.assertEqual(whole, reg.read_text())
            (pfx / MODULE["HIVE_REPAIR"]).unlink()
            reg.write_bytes(b"\0" * 64)
            self.assertFalse(MODULE["upscale_registry"](prefix))
            self.assertEqual(b"\0" * 64, reg.read_bytes())
            reg.write_text(whole)
            self.assertTrue(MODULE["upscale_registry"](prefix))

    def test_ngx_registry_entries_are_added_once(self):
        prefix = tempfile.mkdtemp()
        try:
            Path(prefix, "pfx").mkdir()
            Path(prefix, "pfx/system.reg").write_text("WINE REGISTRY Version 2\n\n[Software\\\\Wine] 1\n")
            self.assertTrue(MODULE["upscale_registry"](prefix))
            self.assertFalse(MODULE["upscale_registry"](prefix))
            text = Path(prefix, "pfx/system.reg").read_text()
            self.assertIn("[Software\\\\NVIDIA Corporation\\\\Global\\\\NGXCore]", text)
            self.assertIn('"FullPath"="C:\\\\windows\\\\system32"', text)
            self.assertNotIn("CurrentControlSet", text)
        finally:
            shutil.rmtree(prefix)


class OpenSslShaNiTest(unittest.TestCase):
    SHA_NI_OFF = {"OPENSSL_ia32cap": ":~0x20000000"}

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.cache = self.root / "cache/openssl-sha-ni.json"
        self.patch = patch.dict(MODULE["sha_ni_openssl"].__globals__, {"OPENSSL_SCAN_CACHE": self.cache})
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.tmp.cleanup()

    def binary(self, path, version=b"", machine=0x8664, header_at=0x80):
        path.parent.mkdir(parents=True, exist_ok=True)
        dos = bytearray(header_at)
        dos[:2] = b"MZ"
        dos[0x3C:0x40] = header_at.to_bytes(4, "little")
        header = b"PE\0\0" + machine.to_bytes(2, "little") + bytes(18)
        path.write_bytes(bytes(dos) + header + bytes(0x3000) + version + bytes(64))
        return str(path)

    def fixes(self, exe):
        return MODULE["engine_fixes"](exe, [])

    def test_an_unreal_game_with_the_broken_openssl_runs_without_crypto_extensions_from_either_executable(self):
        game = self.root / "Spyro Reignited Trilogy"
        launcher = self.binary(game / "Spyro.exe")
        shipping = self.binary(game / "Falcon/Binaries/Win64/Spyro-Win64-Shipping.exe", b"OpenSSL 1.0.2g  1 Mar 2016")
        for exe in (launcher, shipping):
            env, extra, notes = self.fixes(exe)
            self.assertEqual((env, extra), (self.SHA_NI_OFF, []), exe)
            self.assertTrue(any(note.startswith("OpenSSL 1.0.2 to 1.0.2h") for note in notes))
        config = {"version": 1, "games": {"42": {"FEX_HOSTFEATURES": "off"}}}
        self.assertEqual(MODULE["apply_config"]({}, {"version": 1}, "42", env)["OPENSSL_ia32cap"], ":~0x20000000")
        self.assertEqual(MODULE["apply_config"]({}, config, "42", env)["FEX_HOSTFEATURES"], "off")

    def test_only_the_releases_before_the_fix_count(self):
        for version in (b"OpenSSL 1.0.2 22 Jan 2015", b"OpenSSL 1.0.2a 19 Mar 2015", b"OpenSSL 1.0.2h  3 May 2016"):
            exe = self.binary(self.root / version.decode().replace(" ", "_") / "Game.exe", version)
            self.assertEqual(self.fixes(exe)[0], self.SHA_NI_OFF, version)
        for version in (b"OpenSSL 1.0.2i  22 Sep 2016", b"OpenSSL 1.0.2u  20 Dec 2019", b"OpenSSL 1.1.0  25 Aug 2016",
                        b"OpenSSL 1.0.1u  22 Sep 2016", b""):
            exe = self.binary(self.root / (version.decode().replace(" ", "_") or "none") / "Game.exe", version)
            self.assertEqual(self.fixes(exe), ({}, [], []), version)

    def test_a_32_bit_binary_or_a_text_file_does_not_count(self):
        exe = self.binary(self.root / "x86/Game.exe", b"OpenSSL 1.0.2g  1 Mar 2016", machine=0x14C)
        self.assertEqual(self.fixes(exe), ({}, [], []))
        notes = self.root / "notes/Game.exe"
        notes.parent.mkdir()
        notes.write_bytes(b"OpenSSL 1.0.2g  1 Mar 2016")
        self.assertEqual(self.fixes(str(notes)), ({}, [], []))
        self.assertEqual(self.fixes(str(self.root / "missing/Game.exe")), ({}, [], []))

    def test_an_openssl_dll_beside_the_game_counts(self):
        exe = self.binary(self.root / "dll/Game.exe")
        self.binary(self.root / "dll/LIBEAY32.dll", b"OpenSSL 1.0.2d 9 Jul 2015")
        self.assertEqual(self.fixes(exe)[0], self.SHA_NI_OFF)
        game = self.root / "unreal"
        launcher = self.binary(game / "Game.exe")
        self.binary(game / "Game/Binaries/Win64/Game-Win64-Shipping.exe")
        self.binary(game / "Game/Binaries/Win64/libeay32.dll", b"OpenSSL 1.0.2h  3 May 2016")
        self.assertEqual(self.fixes(launcher)[0], self.SHA_NI_OFF)

    def test_a_pe_header_far_into_the_file_is_read(self):
        exe = self.binary(self.root / "far/Game.exe", b"OpenSSL 1.0.2g  1 Mar 2016", header_at=0x2000)
        self.assertEqual(self.fixes(exe)[0], self.SHA_NI_OFF)

    def test_the_scan_is_kept_until_the_binary_changes(self):
        exe = self.binary(self.root / "cached/Game.exe", b"OpenSSL 1.0.2g  1 Mar 2016")
        self.assertTrue(MODULE["sha_ni_openssl"](exe))
        cache = json.loads(self.cache.read_text())
        self.assertEqual([entry["bug"] for entry in cache.values()], [True])
        key = next(iter(cache))
        cache[key]["bug"] = False
        self.cache.write_text(json.dumps(cache))
        self.assertFalse(MODULE["sha_ni_openssl"](exe))
        self.binary(Path(exe), b"OpenSSL 1.0.2g  1 Mar 2016 ")
        self.assertTrue(MODULE["sha_ni_openssl"](exe))
        os.unlink(exe)
        self.binary(self.root / "cached/Other.exe")
        MODULE["sha_ni_openssl"](str(self.root / "cached/Other.exe"))
        self.assertNotIn(key, json.loads(self.cache.read_text()))


class GameLocaleTest(unittest.TestCase):
    def setUp(self):
        self.locale = MODULE["game_locale"]
        self.configured = MODULE["configured_lang"]
        self.root = tempfile.TemporaryDirectory()
        self.addCleanup(self.root.cleanup)
        for name in ("de_DE.utf8", "ja_JP.utf8"):
            directory = Path(self.root.name) / name
            directory.mkdir()
            (directory / "LC_CTYPE").write_bytes(b"")
        self.patch = patch.dict(self.locale.__globals__, {"locale_present": lambda name, root=Path(self.root.name): MODULE["locale_present"](name, root)})
        self.patch.start()
        self.addCleanup(self.patch.stop)

    def test_game_lang_wins_when_the_runtime_has_it(self):
        env = self.locale({"LANG": "ja_JP.UTF-8", "DROIDDECK_LOCALE": "de_DE.UTF-8"}, True)
        self.assertEqual(env["LANG"], "ja_JP.UTF-8")
        self.assertEqual(env["LANGUAGE"], "ja_JP:ja")

    def test_locale_stored_in_the_archive_is_recognised(self):
        root = Path(self.root.name)
        (root / "locale-archive").write_bytes(b"")
        present = MODULE["locale_present"]
        done = type("Done", (), {"stdout": "C\nfr_FR.utf8\n"})()
        with patch.dict(present.__globals__, {"subprocess": type("S", (), {"run": staticmethod(lambda *a, **k: done), "SubprocessError": Exception})}):
            self.assertTrue(present("fr_FR.UTF-8", root))
            self.assertFalse(present("it_IT.UTF-8", root))

    def test_missing_game_lang_keeps_the_environment(self):
        env = {"LANG": "fr_FR.UTF-8"}
        self.assertEqual(self.locale(env, True), env)

    def test_unconfigured_game_follows_the_session_locale(self):
        env = self.locale({"LANG": "C", "DROIDDECK_LOCALE": "de_DE.UTF-8"})
        self.assertEqual(env["LANG"], "de_DE.UTF-8")

    def test_unconfigured_game_without_session_locale_is_untouched(self):
        env = {"LANG": "en_US.UTF-8"}
        self.assertEqual(self.locale(env), env)

    def test_invalid_names_are_ignored(self):
        env = {"LANG": "de_DE; rm -rf /"}
        self.assertEqual(self.locale(env, True), env)

    def test_configured_lang_reads_only_the_games_own_entry(self):
        config = {"games": {"1": {"LANG": "de_DE.UTF-8"}, "2": {}}}
        self.assertTrue(self.configured(config, "1"))
        self.assertFalse(self.configured(config, "2"))
        self.assertFalse(self.configured(config, "3"))


class ProducerAcquireGameEnvironmentTest(unittest.TestCase):
    def test_prefixed_opt_in_enters_only_the_game_environment(self):
        key = "DROIDDECK_GAME_FRAME_ACQUIRE"
        scope = MODULE["GAME_PREFIX"] + key
        self.assertEqual({}, MODULE["game_gpu"]({scope: "1"}, keep=True))
        self.assertEqual({key: "1"}, MODULE["game_gpu"]({scope: "1"}))
        self.assertEqual({}, MODULE["game_gpu"]({key: "1", scope: ""}))
        self.assertEqual({}, MODULE["game_gpu"]({}))


class SupergiantDotnetReporterTest(unittest.TestCase):
    def test_allows_the_builtin_mscoree_for_supergiant_reporter(self):
        game = mock.Mock(files={"basecampbugreporter.native.dll"})
        self.assertEqual(
            ({"WINEDLLOVERRIDES": "mscoree=n,b"}, [], "Supergiant: allow the builtin mscoree"),
            MODULE["supergiant_dotnet_reporter"](game),
        )

    def test_ignores_games_without_the_supergiant_reporter(self):
        game = mock.Mock(files={"enginewin64s.dll"})
        self.assertIsNone(MODULE["supergiant_dotnet_reporter"](game))


class DeathStrandingAllocatorTest(unittest.TestCase):
    def make_exe(self, name="ds.exe", size=None, window=None, tail=None):
        folder = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, folder, True)
        path = os.path.join(folder, name)
        with open(path, "wb") as game:
            game.truncate(MODULE["DS_SIZE"] if size is None else size)
            game.seek(MODULE["DS_WINDOW_OFFSET"] - 1)
            game.write(b"<" + (MODULE["DS_WINDOW"] if window is None else window) + (MODULE["DS_ORIGINAL"] if tail is None else tail) + b">")
        return path

    def read_tail(self, path):
        with open(path, "rb") as game:
            game.seek(MODULE["DS_WINDOW_OFFSET"] - 1)
            return game.read(len(MODULE["DS_WINDOW"]) + len(MODULE["DS_ORIGINAL"]) + 2)

    def run_fix(self, path, app_id="1850570"):
        errors = io.StringIO()
        with mock.patch("sys.stderr", errors):
            return MODULE["death_stranding_allocator"](app_id, path), errors.getvalue()

    def test_window_and_patch_have_the_measured_shape(self):
        self.assertEqual(41, len(MODULE["DS_WINDOW"]))
        self.assertEqual(6, len(MODULE["DS_ORIGINAL"]))
        self.assertEqual(6, len(MODULE["DS_FIXED"]))
        self.assertEqual(0x38FE1B9, MODULE["DS_WINDOW_OFFSET"] + len(MODULE["DS_WINDOW"]))

    def test_replaces_only_the_jump_in_the_original_build(self):
        path = self.make_exe()
        patched, message = self.run_fix(path)
        self.assertTrue(patched)
        self.assertIn("Death Stranding", message)
        self.assertEqual(b"<" + MODULE["DS_WINDOW"] + MODULE["DS_FIXED"] + b">", self.read_tail(path))
        self.assertEqual(MODULE["DS_SIZE"], os.path.getsize(path))

    def test_an_already_patched_game_is_left_alone(self):
        path = self.make_exe(tail=MODULE["DS_FIXED"])
        before = os.stat(path).st_mtime_ns
        self.assertEqual((False, ""), self.run_fix(path))
        self.assertEqual(before, os.stat(path).st_mtime_ns)
        self.assertEqual(b"<" + MODULE["DS_WINDOW"] + MODULE["DS_FIXED"] + b">", self.read_tail(path))

    def test_a_second_run_changes_nothing(self):
        path = self.make_exe()
        self.assertTrue(self.run_fix(path)[0])
        after_first = self.read_tail(path)
        self.assertEqual((False, ""), self.run_fix(path))
        self.assertEqual(after_first, self.read_tail(path))

    def test_other_builds_of_the_game_are_not_touched(self):
        for size, window in ((MODULE["DS_SIZE"] + 1, None), (None, bytes(len(MODULE["DS_WINDOW"])))):
            path = self.make_exe(size=size, window=window)
            before = self.read_tail(path)
            self.assertEqual((False, ""), self.run_fix(path))
            self.assertEqual(before, self.read_tail(path))

    def test_an_unknown_instruction_at_the_patch_site_is_not_touched(self):
        path = self.make_exe(tail=bytes.fromhex("0f85a6000000"))
        before = self.read_tail(path)
        self.assertEqual((False, ""), self.run_fix(path))
        self.assertEqual(before, self.read_tail(path))

    def test_other_executables_are_ignored(self):
        path = self.make_exe(name="game.exe")
        before = self.read_tail(path)
        self.assertEqual((False, ""), self.run_fix(path))
        self.assertEqual(before, self.read_tail(path))

    def test_other_games_are_not_touched_even_with_a_matching_file(self):
        for app_id in ("440", "", None):
            path = self.make_exe()
            before = self.read_tail(path)
            self.assertEqual((False, ""), self.run_fix(path, app_id))
            self.assertEqual(before, self.read_tail(path))

    def test_both_death_stranding_app_ids_are_patched(self):
        for app_id in ("1850570", "1190460"):
            self.assertTrue(self.run_fix(self.make_exe(), app_id)[0])

    def test_the_file_name_check_ignores_case(self):
        self.assertTrue(self.run_fix(self.make_exe(name="DS.EXE"))[0])

    def test_a_missing_game_file_is_reported_without_raising(self):
        patched, message = self.run_fix(os.path.join(tempfile.gettempdir(), "droiddeck-no-such-folder", "ds.exe"))
        self.assertFalse(patched)
        self.assertIn("not applied", message)


def mapping_of(text):
    tokens = COMPAT["tokenize"](text)
    return COMPAT["read_mapping"](tokens, COMPAT["mapping_block"](tokens))


def config_text(entries):
    mapping = "".join('"%s" { "name" "%s" "config" "" "priority" "%s" }' % (app, name, "75" if app == "0" else "250") for app, name in entries)
    return '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }' % mapping


class RenderPathDefaultsTest(unittest.TestCase):
    DRIVER = "/drivers/DD-Turnip_v0.4.0/icd.json"
    COMMAND = ["proton", "waitforexitandrun", "/games/Spintires/SpinTires.exe"]

    def apply(self, env=None, command=None, model="Adreno722", library="libvulkan_freedreno.so"):
        env = dict({"VK_DRIVER_FILES": self.DRIVER} if env is None else env)
        manifest = json.dumps({"ICD": {"library_path": library}})
        with mock.patch.object(Path, "read_text", return_value=model), \
             mock.patch.object(Path, "is_file", return_value=False), \
             mock.patch("builtins.open", mock.mock_open(read_data=manifest)):
            note = MODULE["render_path_defaults"](command or self.COMMAND, env)
        return env, note

    def test_tested_render_path_keeps_other_options(self):
        env, note = self.apply({"VK_DRIVER_FILES": self.DRIVER, "DXVK_CONFIG": "d3d9.maxFrameLatency = 2; ", "CUSTOM": "kept"})
        self.assertEqual(env["DXVK_CONFIG"], "d3d9.maxFrameLatency = 2; dxvk.tilerMode = False")
        self.assertEqual(env["CUSTOM"], "kept")
        self.assertIsNotNone(note)
        self.assertEqual(self.apply()[0]["DXVK_CONFIG"], "dxvk.tilerMode = False")
        self.assertIsNotNone(self.apply({"VK_ICD_FILENAMES": self.DRIVER})[1])

    def test_other_games_devices_and_drivers_keep_their_environment(self):
        for changes in (
            {"command": ["proton", "waitforexitandrun", "/games/MudRunner.exe"]},
            {"command": ["proton", "run", self.COMMAND[2]]},
            {"command": ["proton"]},
            {"model": "Adreno740"},
            {"model": "Mali-G715"},
            {"library": "libvulkan.so"},
            {"env": {}},
            {"env": {"VK_DRIVER_FILES": "/drivers/new-turnip/icd.json"}},
            {"env": {"VK_DRIVER_FILES": "", "VK_ICD_FILENAMES": self.DRIVER}},
        ):
            with self.subTest(changes=changes):
                env, note = self.apply(**changes)
                self.assertIsNone(note)
                self.assertNotIn("DXVK_CONFIG", env)

    def test_explicit_environment_and_config_files_take_precedence(self):
        for value in ("dxvk.tilerMode = Auto", "d3d9.maxFrameLatency = 1; dxvk.tilerMode=True", "dxvk.tilerMode = False"):
            env, note = self.apply({"VK_DRIVER_FILES": self.DRIVER, "DXVK_CONFIG": value})
            self.assertIsNone(note)
            self.assertEqual(env["DXVK_CONFIG"], value)
        env, note = self.apply({"VK_DRIVER_FILES": self.DRIVER, "DXVK_CONFIG_FILE": "/games/custom.conf"})
        self.assertIsNone(note)
        self.assertNotIn("DXVK_CONFIG", env)
        with mock.patch.object(Path, "is_file", return_value=True):
            env = {"VK_DRIVER_FILES": self.DRIVER}
            self.assertIsNone(MODULE["render_path_defaults"](self.COMMAND, env))
            self.assertNotIn("DXVK_CONFIG", env)

    def test_unreadable_or_invalid_driver_metadata_leaves_launch_unchanged(self):
        for data in ("not-json", "{}", '{"ICD":{"library_path":null}}'):
            with mock.patch.object(Path, "read_text", return_value="Adreno722"), \
                 mock.patch.object(Path, "is_file", return_value=False), \
                 mock.patch("builtins.open", mock.mock_open(read_data=data)):
                env = {"VK_DRIVER_FILES": self.DRIVER}
                self.assertIsNone(MODULE["render_path_defaults"](self.COMMAND, env))
                self.assertNotIn("DXVK_CONFIG", env)
        with mock.patch.object(Path, "read_text", side_effect=PermissionError), \
             mock.patch.object(Path, "is_file", return_value=False):
            self.assertIsNone(MODULE["render_path_defaults"](self.COMMAND, {"VK_DRIVER_FILES": self.DRIVER}))


class DirtTelemetryFixTest(unittest.TestCase):
    SHOWDOWN_ON = '<x><motion enabled="true" ip="127.0.0.1" port="20777" delay="1" extradata="3" /></x>'
    SHOWDOWN_DEFAULT = '<x><motion enabled="true" ip="dbox" port="20777" delay="1" extradata="0" /></x>'

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.prefix = root / "compatdata/2848447563"
        self.proton = root / "Proton/proton"
        self.own = root / "Proton/files/lib/wine/i386-windows/ws2_32.dll"
        self.own.parent.mkdir(parents=True)
        self.own.write_bytes(b"MZ wine ws2_32")
        self.proton.write_text("")
        self.target = self.prefix / "pfx/drive_c/windows/syswow64/ws2_32.dll"
        self.target.parent.mkdir(parents=True)
        self.target.symlink_to(self.own)
        self.stand_in = root / "droiddeck-dirt/ws2_32.dll"
        self.stand_in.parent.mkdir()
        self.stand_in.write_bytes(b"MZ droiddeck-dirt-ws2_32 stand-in")
        self.patch = mock.patch.dict(MODULE["dirt_ws2_wanted"].__globals__, {"DIRT_WS2": str(self.stand_in)})
        self.patch.start()

    def tearDown(self):
        self.patch.stop()
        self.tmp.cleanup()

    def config(self, folder, text):
        path = self.prefix / "pfx/drive_c/users/steamuser/Documents/My Games" / folder / "hardwaresettings/hardware_settings_config.xml"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text)

    def command(self, exe="showdown.exe"):
        return [str(self.proton), "waitforexitandrun", "/root/Storage/games/DiRT Showdown/" + exe]

    def env(self):
        return {"STEAM_COMPAT_DATA_PATH": str(self.prefix)}

    def test_telemetry_counts_as_on_when_the_game_sends_somewhere(self):
        self.config("DiRT Showdown", self.SHOWDOWN_DEFAULT)
        self.assertFalse(MODULE["dirt_telemetry_on"](self.prefix, "dirtshowdown"))
        self.config("DiRT Showdown", self.SHOWDOWN_ON)
        self.assertTrue(MODULE["dirt_telemetry_on"](self.prefix, "dirtshowdown"))
        self.config("DiRT Showdown", self.SHOWDOWN_ON.replace('enabled="true"', 'enabled="false"'))
        self.assertFalse(MODULE["dirt_telemetry_on"](self.prefix, "dirtshowdown"))
        self.config("DiRT3", '<x><motion enabled="true" ip="192.168.1.20" port="20777" /></x>')
        self.assertTrue(MODULE["dirt_telemetry_on"](self.prefix, "dirt3"))

    def test_stand_in_is_wanted_only_for_the_dirt_games_with_telemetry_on_and_a_proton_without_the_fix(self):
        wanted = MODULE["dirt_ws2_wanted"]
        self.config("DiRT Showdown", self.SHOWDOWN_DEFAULT)
        self.assertIsNone(wanted(self.command(), self.env()))
        self.config("DiRT Showdown", self.SHOWDOWN_ON)
        self.assertEqual(wanted(self.command(), self.env()), str(self.prefix))
        self.assertEqual(wanted(self.command("Showdown_AVX.exe"), self.env()), str(self.prefix))
        self.assertIsNone(wanted(self.command("DiRTRally2.exe"), self.env()))
        self.own.write_bytes(b"MZ wine ws2_32 " + "showdown_avx.exe".encode("utf-16-le"))
        self.assertIsNone(wanted(self.command(), self.env()))

    def test_swap_keeps_the_prefix_link_and_restore_puts_it_back(self):
        MODULE["swap_dirt_ws2"](self.prefix)
        saved = self.target.with_name("ws2_32.dll.droiddeck-original")
        self.assertFalse(self.target.is_symlink())
        self.assertEqual(self.target.read_bytes(), self.stand_in.read_bytes())
        self.assertEqual(os.readlink(saved), str(self.own))
        self.assertEqual(self.own.read_bytes(), b"MZ wine ws2_32")
        MODULE["swap_dirt_ws2"](self.prefix)
        self.assertEqual(os.readlink(saved), str(self.own))
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, self.proton))
        self.assertEqual(os.readlink(self.target), str(self.own))
        self.assertFalse(os.path.lexists(saved))
        self.assertFalse(MODULE["restore_dirt_ws2"](self.prefix, self.proton))

    def test_restore_keeps_a_file_proton_put_back_meanwhile(self):
        MODULE["swap_dirt_ws2"](self.prefix)
        newer = self.own.with_name("ws2_32-newer.dll")
        newer.write_bytes(b"MZ newer wine ws2_32")
        self.target.unlink()
        self.target.symlink_to(newer)
        self.assertFalse(MODULE["restore_dirt_ws2"](self.prefix, self.proton))
        self.assertEqual(os.readlink(self.target), str(newer))
        self.assertFalse(os.path.lexists(self.target.with_name("ws2_32.dll.droiddeck-original")))

    def test_after_a_proton_switch_the_running_protons_file_goes_back(self):
        MODULE["swap_dirt_ws2"](self.prefix)
        other = Path(self.tmp.name) / "GE-Proton/proton"
        other_own = other.parent / "files/lib/wine/i386-windows/ws2_32.dll"
        other_own.parent.mkdir(parents=True)
        other_own.write_bytes(b"MZ GE wine ws2_32")
        other.write_text("")
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, other))
        self.assertEqual(os.readlink(self.target), str(other_own))
        self.assertFalse(os.path.lexists(self.target.with_name("ws2_32.dll.droiddeck-original")))

    def test_restore_follows_a_proton_reached_through_a_linked_folder(self):
        MODULE["swap_dirt_ws2"](self.prefix)
        pack = Path(self.tmp.name) / "pack"
        (pack / "files/lib/wine").mkdir(parents=True)
        (pack / "files/lib/wine/i386-windows").symlink_to(self.own.parent)
        (pack / "proton").write_text("")
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, pack / "proton"))
        self.assertEqual(os.readlink(self.target), str(self.own))

    def test_a_stand_in_left_without_the_saved_link_is_replaced_by_protons_own_file(self):
        self.target.unlink()
        self.target.write_bytes(self.stand_in.read_bytes())
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, self.proton))
        self.assertEqual(os.readlink(self.target), str(self.own))

    def test_launch_swaps_the_stand_in_in_for_the_game_and_back_afterwards(self):
        self.config("DiRT Showdown", self.SHOWDOWN_ON)
        self.proton.write_text("#!" + sys.executable + "\nimport os, sys\n"
            "target = os.path.join(os.environ['STEAM_COMPAT_DATA_PATH'], 'pfx/drive_c/windows/syswow64/ws2_32.dll')\n"
            "print(os.environ.get('WINEDLLOVERRIDES', ''))\n"
            "print(os.path.islink(target), b'droiddeck-dirt-ws2_32' in open(target, 'rb').read())\n")
        self.proton.chmod(0o755)
        runner = Path(self.tmp.name) / "run.py"
        runner.write_text("import runpy, sys\nmain = runpy.run_path(sys.argv[1])['main']\nmain.__globals__['DIRT_WS2'] = sys.argv[2]\n"
                          "sys.argv = [sys.argv[1]] + sys.argv[3:]\nsys.exit(main())\n")
        home = Path(self.tmp.name) / "home"
        home.mkdir()
        result = subprocess.run([sys.executable, str(runner), str(BIN / "droiddeck-game-env"), str(self.stand_in), *self.command()],
            env={**os.environ, "HOME": str(home), "STEAM_COMPAT_DATA_PATH": str(self.prefix)}, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        overrides, state = result.stdout.splitlines()[-2:]
        self.assertIn("ws2_32=n,b", overrides.split(";"))
        self.assertEqual(state, "False True")
        self.assertIn("DiRT telemetry fix: ws2_32 stand-in", result.stderr)
        self.assertEqual(os.readlink(self.target), str(self.own))
        self.assertFalse(os.path.lexists(self.target.with_name("ws2_32.dll.droiddeck-original")))

    def test_a_proton_that_cannot_start_leaves_the_prefix_as_it_was(self):
        self.config("DiRT Showdown", self.SHOWDOWN_ON)
        self.proton.write_text("not a program")
        self.proton.chmod(0o644)
        runner = Path(self.tmp.name) / "run.py"
        runner.write_text("import runpy, sys\nmain = runpy.run_path(sys.argv[1])['main']\nmain.__globals__['DIRT_WS2'] = sys.argv[2]\n"
                          "sys.argv = [sys.argv[1]] + sys.argv[3:]\nsys.exit(main())\n")
        home = Path(self.tmp.name) / "home"
        home.mkdir()
        result = subprocess.run([sys.executable, str(runner), str(BIN / "droiddeck-game-env"), str(self.stand_in), *self.command()],
            env={**os.environ, "HOME": str(home), "STEAM_COMPAT_DATA_PATH": str(self.prefix)}, text=True, capture_output=True)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("DiRT telemetry fix: ws2_32 stand-in", result.stderr)
        self.assertEqual(os.readlink(self.target), str(self.own))
        self.assertFalse(os.path.lexists(self.target.with_name("ws2_32.dll.droiddeck-original")))

    def test_launch_with_telemetry_off_leaves_the_prefix_alone(self):
        self.config("DiRT Showdown", self.SHOWDOWN_DEFAULT)
        self.proton.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('WINEDLLOVERRIDES', ''))\n")
        self.proton.chmod(0o755)
        home = Path(self.tmp.name) / "home"
        home.mkdir()
        result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), *self.command()],
            env={**os.environ, "HOME": str(home), "STEAM_COMPAT_DATA_PATH": str(self.prefix)}, text=True, capture_output=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("ws2_32=n,b", result.stdout)
        self.assertEqual(os.readlink(self.target), str(self.own))

    def test_a_failed_put_back_does_not_end_the_launch_with_an_error(self):
        def fail():
            raise OSError(28, "No space left on device")
        stderr = io.StringIO()
        with mock.patch("sys.stderr", stderr):
            code = MODULE["start"]([sys.executable, "-c", "raise SystemExit(0)"], dict(os.environ), None, fail)
        self.assertEqual(code, 0)
        self.assertIn("not put back", stderr.getvalue())

    def test_a_half_done_swap_is_put_back(self):
        saved = self.target.with_name("ws2_32.dll.droiddeck-original")
        os.replace(self.target, saved)
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, self.proton))
        self.assertEqual(os.readlink(self.target), str(self.own))
        self.assertFalse(os.path.lexists(saved))

    def test_a_native_ws2_32_goes_back_as_it_was_after_a_proton_switch(self):
        self.target.unlink()
        self.target.write_bytes(b"MZ a mod's own ws2_32")
        MODULE["swap_dirt_ws2"](self.prefix)
        other = Path(self.tmp.name) / "GE-Proton/proton"
        (other.parent / "files/lib/wine/i386-windows").mkdir(parents=True)
        (other.parent / "files/lib/wine/i386-windows/ws2_32.dll").write_bytes(b"MZ GE wine ws2_32")
        other.write_text("")
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, other))
        self.assertFalse(self.target.is_symlink())
        self.assertEqual(self.target.read_bytes(), b"MZ a mod's own ws2_32")

    def test_a_link_to_a_mods_ws2_32_goes_back_as_it_was(self):
        mod = Path(self.tmp.name) / "mods/ws2_32.dll"
        mod.parent.mkdir()
        mod.write_bytes(b"MZ a mod's ws2_32")
        self.target.unlink()
        self.target.symlink_to(mod)
        MODULE["swap_dirt_ws2"](self.prefix)
        other = Path(self.tmp.name) / "GE-Proton/proton"
        (other.parent / "files/lib/wine/i386-windows").mkdir(parents=True)
        (other.parent / "files/lib/wine/i386-windows/ws2_32.dll").write_bytes(b"MZ GE wine ws2_32")
        other.write_text("")
        self.assertTrue(MODULE["restore_dirt_ws2"](self.prefix, other))
        self.assertEqual(os.readlink(self.target), str(mod))

    def test_start_gives_the_signal_handlers_back(self):
        import signal
        before = {s: signal.getsignal(s) for s in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP)}
        MODULE["start"]([sys.executable, "-c", "pass"], dict(os.environ), None, lambda: None)
        self.assertEqual(before, {s: signal.getsignal(s) for s in before})

    def test_start_puts_the_file_back_after_the_game_exits(self):
        calls = []
        code = MODULE["start"]([sys.executable, "-c", "raise SystemExit(3)"], dict(os.environ), None, lambda: calls.append("restored"))
        self.assertEqual(code, 3)
        self.assertEqual(calls, ["restored"])
        with self.assertRaises(OSError):
            MODULE["start"]([str(Path(self.tmp.name) / "missing")], dict(os.environ), None, lambda: calls.append("again"))
        self.assertEqual(calls, ["restored"])


class EgoCorePlanTest(unittest.TestCase):

    @staticmethod
    def rule(op, value, worker_map):
        return ('            <restrict_if name="cores" op="%s" value="%d">\r\n                <restrict_add>\r\n'
                '                    <threadStrategy parallelUpdateRender="true"  workerMapFile="system/%s" updateProcessor="2" />\r\n'
                '                </restrict_add>\r\n            </restrict_if>\r\n' % (op, value, worker_map))

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.system = Path(self.tmp.name) / "DiRT 3/system"
        self.system.mkdir(parents=True)
        cpu = "".join(self.rule("int_eq", n, "workerMap%dCore.xml" % n) for n in (2, 3, 4, 6)) + self.rule("int_ge", 8, "workerMap8Core.xml")
        self.shipped = ('<?xml version="1.0" encoding="UTF-8" ?>\r\n<hardware_settings_restrictions>\r\n    <cpu>\r\n'
                        '        <restrict_info>\r\n' + cpu +
                        '            <restrict_else>\r\n                <restrict_add>\r\n'
                        '                    <threadStrategy parallelUpdateRender="false" workerMapFile="system/workerMap.xml" />\r\n'
                        '                </restrict_add>\r\n            </restrict_else>\r\n        </restrict_info>\r\n    </cpu>\r\n'
                        '    <audio_card>\r\n' + self.rule("int_eq", 5, "audio.xml") + '    </audio_card>\r\n'
                        '</hardware_settings_restrictions>').encode("latin-1")
        self.path = self.system / "hardware_settings_restrictions.xml"
        self.path.write_bytes(self.shipped)
        for name in ("workerMap.xml", "workerMap2Core.xml", "workerMap3Core.xml", "workerMap4Core.xml", "workerMap6Core.xml", "workerMap8Core.xml"):
            (self.system / name).write_text("<workerMap />")
        self.command = ["/proton", "waitforexitandrun", str(self.system.parent / "dirt3_game.exe")]
        self.saved = self.path.with_name(self.path.name + ".droiddeck-original")

    def plan(self, topology, command=None):
        env = {} if topology is None else {"WINE_CPU_TOPOLOGY": topology}
        return MODULE["ego_core_plan"](command or self.command, env)

    def test_five_cores_get_a_copy_of_the_four_core_plan(self):
        note = self.plan("5:7,3,4,5,6")
        self.assertIn("5 cores", note)
        self.assertIn("4-core plan", note)
        text = self.path.read_bytes()
        four = self.rule("int_eq", 4, "workerMap4Core.xml").encode("latin-1")
        five = self.rule("int_eq", 5, "workerMap4Core.xml").encode("latin-1")
        self.assertEqual(text, self.shipped.replace(four, four + five))
        self.assertNotIn(b"\n", text.replace(b"\r\n", b""))
        self.assertEqual(self.saved.read_bytes(), self.shipped)
        self.assertEqual(sorted(p.name for p in self.system.glob("*droiddeck-tmp*")), [])
        self.assertIsNone(self.plan("5:7,3,4,5,6"))
        self.assertEqual(self.path.read_bytes(), text)
        self.assertEqual(self.saved.read_bytes(), self.shipped)

    def test_seven_cores_get_the_six_core_plan(self):
        self.assertIn("6-core plan", self.plan("7:7,1,2,3,4,5,6"))
        self.assertIn(b'value="7">\r\n                <restrict_add>\r\n                    <threadStrategy parallelUpdateRender="true"  '
                      b'workerMapFile="system/workerMap6Core.xml"', self.path.read_bytes())

    def test_counts_with_a_plan_are_left_alone(self):
        for topology in ("2:7,6", "4:7,3,4,5", "6:7,3,4,5,6,2", "8:7,2,3,4,5,6,0,1", "12:0,1,2,3,4,5,6,7,8,9,10,11"):
            self.assertIsNone(self.plan(topology), topology)
        self.assertEqual(self.path.read_bytes(), self.shipped)
        self.assertFalse(os.path.lexists(self.saved))

    def test_nothing_changes_without_a_core_count_a_restrictions_file_a_smaller_plan_or_its_worker_map(self):
        self.assertIsNone(self.plan(None))
        self.assertIsNone(self.plan(""))
        self.assertIsNone(self.plan("x:1"))
        self.assertIsNone(self.plan("\u00b2:7"))
        self.assertIsNone(self.plan("1:7"))
        self.assertIsNone(self.plan("5:7,3,4,5,6", ["/proton", "waitforexitandrun"]))
        self.assertIsNone(self.plan("5:7,3,4,5,6", ["/proton", "waitforexitandrun", "/elsewhere/game.exe"]))
        (self.system / "workerMap4Core.xml").unlink()
        self.assertIsNone(self.plan("5:7,3,4,5,6"))
        self.assertEqual(self.path.read_bytes(), self.shipped)
        self.assertFalse(os.path.lexists(self.saved))

    def test_an_unknown_comparison_counts_as_a_plan(self):
        self.path.write_bytes(self.shipped.replace(b'op="int_ge" value="8"', b'op="int_between" value="8"'))
        self.assertIsNone(self.plan("5:7,3,4,5,6"))

    def test_main_adds_the_plan_before_the_game_starts(self):
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / "probe"
            probe.write_text('#!/bin/sh\ngrep -c \'value="5"\' "%s"\n' % self.path)
            probe.chmod(0o755)
            env = {k: v for k, v in os.environ.items() if not k.startswith(("WINE", "PROTON", "DROIDDECK", "DD_", "STEAM"))}
            env.update(HOME=tmp, STEAM_COMPAT_DATA_PATH="/compatdata/3791535942", WINE_CPU_TOPOLOGY="5:7,3,4,5,6")
            result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun", self.command[2]],
                                    env=env, text=True, capture_output=True, check=True)
        self.assertEqual(result.stdout.strip(), "2", result.stderr)
        self.assertIn("added a copy of its 4-core plan", result.stderr)


class ReplayEnvRecordTest(unittest.TestCase):
    def launch(self, shader, command=None, **extra):
        env = {"STEAM_COMPAT_SHADER_PATH": str(shader), "TU_DEBUG": "sysmem", "MESA_SHADER_CACHE_DIR": str(shader),
               "VK_DRIVER_FILES": "/drivers/icd.json", "WINEDEBUG": "-all", "SteamAppId": "42", **extra}
        with mock.patch("os.execvpe") as execute:
            MODULE["start_process"](command or ["/proton", "waitforexitandrun", "game.exe"], env, None)
        return env, execute

    def test_game_launch_records_only_driver_and_cache_settings(self):
        with tempfile.TemporaryDirectory() as tmp:
            env, execute = self.launch(Path(tmp))
            self.assertEqual((Path(tmp) / "droiddeck-replay.env").read_text(),
                             "MESA_SHADER_CACHE_DIR=%s\nTU_DEBUG=sysmem\nVK_DRIVER_FILES=/drivers/icd.json\n" % tmp)
            self.assertEqual(execute.call_args.args[2], env)

    def test_steam_cache_folder_wins_when_the_library_folder_is_missing(self):
        with tempfile.TemporaryDirectory() as tmp:
            cache = Path(tmp) / "internal"
            cache.mkdir()
            self.launch(Path(tmp) / "card", MESA_SHADER_CACHE_DIR=str(cache))
            self.assertTrue((cache / "droiddeck-replay.env").is_file())
            self.assertFalse((Path(tmp) / "card").exists())

    def test_custom_shader_cache_dir_still_records_settings_in_the_steam_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "steam"
            steam.mkdir()
            custom = Path(tmp) / "custom"
            custom.mkdir()
            self.launch(steam, MESA_SHADER_CACHE_DIR=str(custom))
            text = "MESA_SHADER_CACHE_DIR=%s\nTU_DEBUG=sysmem\nVK_DRIVER_FILES=/drivers/icd.json\n" % custom
            self.assertEqual((steam / "droiddeck-replay.env").read_text(), text)
            self.assertEqual((custom / "droiddeck-replay.env").read_text(), text)

    def test_other_calls_powervr_and_missing_folders_record_nothing(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.launch(Path(tmp), ["/proton", "run", "setup.exe"])
            self.assertFalse((Path(tmp) / "droiddeck-replay.env").exists())
            self.launch(Path(tmp) / "missing")
            self.assertFalse((Path(tmp) / "missing").exists())
            with mock.patch.dict(MODULE["record_replay_env"].__globals__,
                                 {"system_graphics_launch": lambda command, env: (command, env)}):
                self.launch(Path(tmp), DROIDDECK_POWERVR_RUNTIME="/runtime")
            self.assertFalse((Path(tmp) / "droiddeck-replay.env").exists())

    def test_a_compiled_cache_is_used_when_steam_names_no_cache(self):
        with tempfile.TemporaryDirectory() as tmp:
            client = Path(tmp) / "Steam"
            shader = client / "steamapps/shadercache/42"
            (shader / "mesa_shader_cache_sf").mkdir(parents=True)
            missing = Path(tmp) / "card/steamapps/shadercache/42"
            select = MODULE["compiled_cache_env"]
            env = {"STEAM_COMPAT_SHADER_PATH": str(missing), "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(client),
                   "MESA_SHADER_CACHE_DISABLE": "false"}
            used = {**env, **MODULE["STEAM_CACHE_SETTINGS"],
                    "MESA_SHADER_CACHE_DIR": str(shader), "MESA_GLSL_CACHE_DIR": str(shader)}
            self.assertEqual(select(env), (used, False))
            (shader / "droiddeck-shaders-prepared").write_text("x")
            self.assertEqual(select(env), (used, True))
            self.assertEqual(select({**env, "STEAM_COMPAT_SHADER_PATH": str(shader)}),
                             ({**used, "STEAM_COMPAT_SHADER_PATH": str(shader)}, True))
            self.assertEqual(select({**env, "MESA_SHADER_CACHE_MAX_SIZE": "1G"}),
                             ({**used, "MESA_SHADER_CACHE_MAX_SIZE": "1G"}, True))
            for name, value in (("MESA_SHADER_CACHE_DIR", "/chosen"), ("MESA_DISK_CACHE_SINGLE_FILE", "0"),
                                ("MESA_SHADER_CACHE_DISABLE", "true"), ("DROIDDECK_POWERVR_RUNTIME", "/runtime"),
                                ("STEAM_COMPAT_SHADER_PATH", str(missing.with_name("..")))):
                changed = {**env, name: value}
                self.assertEqual(select(changed), (changed, False))

    def test_a_launch_without_steam_caching_stays_offered_but_lends_its_settings_to_no_other_game(self):
        with tempfile.TemporaryDirectory() as tmp:
            shader = Path(tmp) / "42"
            shader.mkdir()
            recorded = shader / "droiddeck-replay.env"
            self.launch(shader, MESA_GLSL_CACHE_DIR=str(shader), **MODULE["STEAM_CACHE_SETTINGS"])
            steam = recorded.read_text()
            launched = self.launch(shader, MESA_SHADER_CACHE_DIR="")[1].call_args.args[2]
            own_recorded = shader / "droiddeck-replay-own.env"
            own_only = steam + "DROIDDECK_REPLAY_OWN_ONLY=1\n"
            self.assertNotIn("DROIDDECK_REPLAY_OWN_ONLY", steam)
            self.assertFalse(recorded.exists())
            self.assertEqual(own_recorded.read_text(), own_only)
            self.assertNotIn("MESA_DISK_CACHE_SINGLE_FILE", launched)
            (shader / "mesa_shader_cache_sf").mkdir()
            (shader / "droiddeck-shaders-prepared").write_text("x")
            launched = self.launch(shader, MESA_SHADER_CACHE_DIR="")[1].call_args.args[2]
            self.assertFalse(recorded.exists())
            self.assertEqual(own_recorded.read_text(), own_only)
            self.assertEqual(launched["MESA_DISK_CACHE_SINGLE_FILE"], "1")

    def test_only_the_latest_launch_keeps_its_settings(self):
        with tempfile.TemporaryDirectory() as tmp:
            shader = Path(tmp) / "42"
            shader.mkdir()
            recorded, own_recorded = shader / "droiddeck-replay.env", shader / "droiddeck-replay-own.env"
            steam = {"MESA_GLSL_CACHE_DIR": str(shader), **MODULE["STEAM_CACHE_SETTINGS"]}
            self.launch(shader, MESA_SHADER_CACHE_DIR="", TU_DEBUG="gmem")
            self.assertFalse(recorded.exists())
            self.assertIn("TU_DEBUG=gmem\n", own_recorded.read_text())
            self.launch(shader, TU_DEBUG="sysmem", **steam)
            self.assertFalse(own_recorded.exists())
            self.assertIn("TU_DEBUG=sysmem\n", recorded.read_text())
            self.assertNotIn("DROIDDECK_REPLAY_OWN_ONLY", recorded.read_text())
            self.launch(shader, MESA_SHADER_CACHE_DIR="", TU_DEBUG="gmem")
            self.assertFalse(recorded.exists())
            self.assertIn("TU_DEBUG=gmem\n", own_recorded.read_text())
            target = Path(tmp) / "target"
            target.write_text("kept")
            own_recorded.unlink()
            own_recorded.symlink_to(target)
            self.launch(shader, **steam)
            self.assertTrue(own_recorded.is_symlink())
            self.assertEqual(target.read_text(), "kept")

    def test_a_linked_settings_file_is_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / "target"
            target.write_text("kept")
            shader = Path(tmp) / "shader"
            shader.mkdir()
            (shader / "droiddeck-replay.env").symlink_to(target)
            self.launch(shader)
            self.assertEqual(target.read_text(), "kept")


class SystemGraphicsLaunchTest(unittest.TestCase):
    def test_start_configures_ubisoft_with_proton_before_wrapping_the_game(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            runtime, _ = self.runtime(root)
            prefix = root / "42" / "pfx"
            (prefix / MODULE["UBISOFT_LAUNCHER"]).mkdir(parents=True)
            (prefix / "user.reg").write_text("WINE REGISTRY Version 2\n")
            env = {"DROIDDECK_POWERVR_RUNTIME": str(runtime), "STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            command = ["/selected/proton", "waitforexitandrun", "game.exe"]
            with mock.patch("subprocess.run") as run, mock.patch("os.execvpe") as execute:
                MODULE["start"](command, env, None)
            self.assertEqual(run.call_count, 2)
            for call in run.call_args_list:
                self.assertEqual(call.args[0][:3], ["/selected/proton", "runinprefix", "reg.exe"])
            self.assertEqual(execute.call_args.args[:2], (str(runtime / "run-proton.py"),
                                                         [str(runtime / "run-proton.py"), *command]))

    def runtime(self, root):
        runtime = root / "system_vulkan" / ("a" * 64)
        files = ["run-proton.py", "lib/libVkLayer_hybris_compat.so",
                 "wsi/libVkLayer_window_system_integration.so",
                 "wsi/VkLayer_window_system_integration.json"]
        files += ["dxvk/%s/%s.dll" % (arch, name) for arch in ("x32", "x64")
                  for name in ("d3d8", "d3d9", "d3d10core", "d3d11", "dxgi")]
        for name in files:
            target = runtime / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(b"component")
        (runtime / "run-proton.py").chmod(0o755)
        return runtime, files

    def test_other_gpus_and_non_game_calls_keep_the_original_launch(self):
        command = ["/proton", "waitforexitandrun", "game.exe"]
        base = {"STEAM_COMPAT_DATA_PATH": "/compatdata/42", "VK_LAYER_PATH": "original"}
        selected = dict(base, DROIDDECK_POWERVR_RUNTIME="/not-installed")
        cases = [(command, base), (command, dict(selected, STEAM_COMPAT_DATA_PATH="/compatdata/0")),
                 (command, dict(selected, STEAM_COMPAT_DATA_PATH="/compatdata/invalid")),
                 (["/proton", "run", "iscriptevaluator.exe"], selected),
                 (["/proton", "getcompatpath", "x"], selected), (command[:2], selected)]
        for args, env in cases:
            with self.subTest(args=args, env=env):
                actual, inherited = MODULE["system_graphics_launch"](args, env)
                self.assertIs(actual, args)
                self.assertIs(inherited, env)

    def test_system_graphics_follow_game_configuration_and_preserve_other_keys(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime, _ = self.runtime(Path(tmp))
            base = {"DROIDDECK_POWERVR_RUNTIME": str(runtime), "STEAM_COMPAT_DATA_PATH": "/compatdata/42"}
            config = {"version": 1, "games": {"42": {
                "PROTON_USE_WINED3D": "1", "DISABLE_WSI_LAYER": "1",
                "ENABLE_VK_LAYER_VALVE_steam_fossilize_1": "1", "HYBRIS_BC_TEXTURES": "0",
                "VK_LAYER_PATH": "old", "VK_INSTANCE_LAYERS": "old", "ENABLE_GAMESCOPE_WSI": "1",
                "FEX_TSOENABLED": "1", "WINESERVER": "/selected/wineserver", "CUSTOM": "literal $value",
            }}}
            env = MODULE["apply_config"](base, config, "42")
            command = ["/selected/proton", "waitforexitandrun", "game with spaces.exe"]
            launch, result = MODULE["system_graphics_launch"](command, env)
            self.assertEqual(launch, [str(runtime / "run-proton.py"), *command])
            self.assertEqual(result["HYBRIS_BC_TEXTURES"], "dxvk")
            self.assertEqual(result["VK_LAYER_PATH"], f"{runtime}/wsi:{runtime}/lib")
            self.assertEqual(result["VK_INSTANCE_LAYERS"], "VK_LAYER_window_system_integration:VK_LAYER_HYBRIS_compat")
            self.assertEqual(result["VK_LOADER_LAYERS_DISABLE"], "*gamescope*")
            self.assertEqual(result["ENABLE_GAMESCOPE_WSI"], "0")
            self.assertEqual(result["DISABLE_VK_LAYER_VALVE_steam_fossilize_1"], "1")
            for key in ("PROTON_USE_WINED3D", "DISABLE_WSI_LAYER", "ENABLE_VK_LAYER_VALVE_steam_fossilize_1"):
                self.assertNotIn(key, result)
                self.assertIn(key, env)
            for key in ("FEX_TSOENABLED", "WINESERVER", "CUSTOM"):
                self.assertEqual(result[key], env[key])

    def test_xclipse_selection_adds_its_layers_layer_path_and_dxvk_payload(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime, _ = self.runtime(Path(tmp))
            env = {"DROIDDECK_POWERVR_RUNTIME": str(runtime), "STEAM_COMPAT_DATA_PATH": "/compatdata/42",
                   "DROIDDECK_HYBRIS_LAYERS": "VK_LAYER_DROIDDECK_xclipse:VK_LAYER_HYBRIS_compat",
                   "DROIDDECK_HYBRIS_LAYER_PATH": "/usr/local/lib/droiddeck-xclipse",
                   "DROIDDECK_HYBRIS_DXVK": "dxvk-2.6.2"}
            command = ["/proton", "waitforexitandrun", "game.exe"]
            # The selected payload is required like the default one.
            with self.assertRaises(MODULE["SystemGraphicsError"]):
                MODULE["system_graphics_launch"](command, env)
            for arch in ("x32", "x64"):
                for name in ("d3d8", "d3d9", "d3d10core", "d3d11", "dxgi"):
                    target = runtime / "dxvk-2.6.2" / arch / (name + ".dll")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(b"component")
            launch, result = MODULE["system_graphics_launch"](command, env)
            self.assertEqual(launch, [str(runtime / "run-proton.py"), *command])
            self.assertEqual(result["VK_INSTANCE_LAYERS"],
                             "VK_LAYER_window_system_integration:VK_LAYER_DROIDDECK_xclipse:VK_LAYER_HYBRIS_compat")
            self.assertEqual(result["VK_LAYER_PATH"], f"{runtime}/wsi:{runtime}/lib:/usr/local/lib/droiddeck-xclipse")
            self.assertEqual(result["DROIDDECK_HYBRIS_DXVK"], "dxvk-2.6.2")
            for name in ("../dxvk", "other", "dxvk/x"):
                with self.subTest(name=name), self.assertRaises(MODULE["SystemGraphicsError"]):
                    MODULE["system_graphics_launch"](command, dict(env, DROIDDECK_HYBRIS_DXVK=name))

    def test_incomplete_runtime_fails_before_any_proton_exec(self):
        with tempfile.TemporaryDirectory() as tmp:
            runtime, files = self.runtime(Path(tmp))
            env = {"DROIDDECK_POWERVR_RUNTIME": str(runtime), "STEAM_COMPAT_DATA_PATH": "/compatdata/42"}
            command = ["/proton", "waitforexitandrun", "game.exe"]
            for name in files:
                target = runtime / name
                original = target.read_bytes()
                for missing in (False, True):
                    with self.subTest(name=name, missing=missing):
                        target.unlink() if missing else target.write_bytes(b"")
                        with patch.object(os, "execvpe") as execute:
                            with self.assertRaises(MODULE["SystemGraphicsError"]):
                                MODULE["exec_proton"](command, env)
                            execute.assert_not_called()
                        target.write_bytes(original)
                        if name == "run-proton.py":
                            target.chmod(0o755)
            (runtime / "run-proton.py").chmod(0o644)
            with self.assertRaises(MODULE["SystemGraphicsError"]):
                MODULE["system_graphics_launch"](command, env)
            with self.assertRaises(MODULE["SystemGraphicsError"]):
                MODULE["system_graphics_launch"](command, dict(env, DROIDDECK_POWERVR_RUNTIME="relative"))

    def test_wrapper_receives_the_sync_selected_proton(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            runtime, _ = self.runtime(root)
            env = {"HOME": tmp, "DROIDDECK_POWERVR_RUNTIME": str(runtime),
                   "STEAM_COMPAT_DATA_PATH": "/compatdata/42"}
            command = ["/stock/proton", "waitforexitandrun", "game.exe"]
            selected = ["/sync-pack/proton", *command[1:]]
            selected_env = dict(env, WINESERVER="/sync-pack/wineserver", DD_SYNC_PACK="selected")
            main = MODULE["main"]
            with patch.dict(os.environ, env, clear=True), patch.object(sys, "argv", ["game-env", *command]), \
                    patch.dict(main.__globals__, {"load_sync": lambda: {},
                                                  "select_sync": lambda *args: (selected, selected_env),
                                                  "win_components": lambda *args: ""}), \
                    patch.object(os, "execvpe", side_effect=SystemExit(23)) as execute:
                with self.assertRaises(SystemExit) as stopped:
                    main()
            self.assertEqual(stopped.exception.code, 23)
            execute.assert_called_once()
            path, args, actual_env = execute.call_args.args
            self.assertEqual(path, str(runtime / "run-proton.py"))
            self.assertEqual(args, [path, *selected])
            self.assertEqual(actual_env["WINESERVER"], "/sync-pack/wineserver")
            self.assertEqual(actual_env["DD_SYNC_PACK"], "selected")


class LaunchSettingsRecordTest(unittest.TestCase):
    def test_names_only_the_launched_game_settings_tool_arguments_and_effective_fex(self):
        config = {"version": 1, "shared": {"DXVK_HUD": "fps"},
                  "games": {"42": {"FEX_MULTIBLOCK": "0", "WINEDLLOVERRIDES": "a b", "PROTON_LOG": None},
                            "43": {"FEX_TSOENABLED": "0"}}}
        command = ["/compat/DroidDeck-Proton/proton", "waitforexitandrun", "/games/My Game/game.exe", "-dx11"]
        env = {"FEX_MULTIBLOCK": "0", "FEX_TSOENABLED": "1", "DXVK_HUD": "fps"}
        self.assertEqual([
            "game 42 settings: FEX_MULTIBLOCK=0 PROTON_LOG unset WINEDLLOVERRIDES='a b'",
            "game 42 tool: /compat/DroidDeck-Proton/proton",
            "game 42 launch: '/games/My Game/game.exe' -dx11",
            "game 42 FEX: FEX_MULTIBLOCK=0 FEX_TSOENABLED=1",
        ], MODULE["launch_settings"]("42", config, command, env))

    def test_credential_values_are_redacted_and_the_command_is_unchanged(self):
        config = {"version": 1, "games": {"42": {"STEAM_PASSWORD": "hunter2", "FEX_MULTIBLOCK": "0"}}}
        command = ["/proton", "waitforexitandrun", "/games/game.exe", "+password", "hunter2", "-dx11",
                   "--auth-token=abc123", "/secret", "s3cr3t", "-windowed", "+connect", "1.2.3.4"]
        original = list(command)
        record = MODULE["launch_settings"]("42", config, command, {})
        self.assertEqual("game 42 settings: FEX_MULTIBLOCK=0 STEAM_PASSWORD=<redacted>", record[0])
        self.assertEqual("game 42 launch: /games/game.exe +password <redacted> -dx11 --auth-token=<redacted> "
                         "/secret <redacted> -windowed +connect 1.2.3.4", record[2])
        self.assertNotIn("hunter2", "\n".join(record))
        self.assertNotIn("abc123", "\n".join(record))
        self.assertNotIn("s3cr3t", "\n".join(record))
        self.assertEqual(original, command)

    def test_a_companion_packages_arguments_are_hidden(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            companions = home / ".config/droiddeck/companions.json"
            companions.parent.mkdir(parents=True)
            companions.write_text(json.dumps({"games": {"42": {"id": "overlay", "args": ["-link", "s3cr3t"]}}}))
            probe = home / "proton"
            probe.write_text("#!" + sys.executable + "\nimport sys\nprint(sys.argv[2:])\n")
            probe.chmod(0o755)
            env = dict(os.environ, HOME=tmp, STEAM_COMPAT_DATA_PATH=str(home / "compatdata/42"))
            game = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun",
                                   "/games/game.exe", "-dx11"], env=env, text=True, capture_output=True, check=True)
        self.assertEqual("['/games/game.exe', '-dx11', '-link', 's3cr3t']", game.stdout.strip())
        self.assertIn("droiddeck-game-env: game 42 launch: /games/game.exe -dx11 <redacted> <redacted>\n", game.stderr)
        self.assertNotIn("s3cr3t", game.stderr)

    def test_paths_and_ordinary_options_naming_no_credential_stay_visible(self):
        command = ["/proton", "waitforexitandrun", "/games/tokens/game.exe", "-passes", "2", "-skipintro",
                   "-width=1280", "-user", "player"]
        self.assertEqual("game 42 launch: /games/tokens/game.exe -passes 2 -skipintro -width=1280 -user player",
                         MODULE["launch_settings"]("42", None, command, {})[2])

    def test_colon_form_credential_values_are_redacted(self):
        command = ["/proton", "waitforexitandrun", "/games/game.exe", "/password:hunter2", "-token:xyz",
                   "-res:1280x720", "C:\\Games\\game.exe"]
        record = MODULE["launch_settings"]("42", None, command, {})
        self.assertEqual("game 42 launch: /games/game.exe /password:<redacted> -token:<redacted> -res:1280x720 "
                         "'C:\\Games\\game.exe'", record[2])
        self.assertNotIn("hunter2", "\n".join(record))
        self.assertNotIn("xyz", "\n".join(record))

    def test_url_credentials_inside_values_are_redacted_and_the_rest_stays_visible(self):
        config = {"version": 1, "games": {"42": {
            "DATABASE_URL": "https://user:hunter2@db.example/app?mode=ro&access_token=abc123&lang=en",
            "PROXY": "socks5://proxy.example:1080", "MAIL": "me@example.org"}}}
        command = ["/proton", "waitforexitandrun", "/games/game.exe", "-connect=wss://bob:s3cr3t@host:9000/play",
                   "https://host/join?ticket=xyz&room=7", "-res:1280x720"]
        original = list(command)
        record = MODULE["launch_settings"]("42", config, command, {})
        self.assertEqual("game 42 settings: DATABASE_URL='https://<redacted>@db.example/app?mode=ro"
                         "&access_token=<redacted>&lang=en' MAIL=me@example.org PROXY=socks5://proxy.example:1080",
                         record[0])
        self.assertEqual("game 42 launch: /games/game.exe '-connect=wss://<redacted>@host:9000/play' "
                         "'https://host/join?ticket=<redacted>&room=7' -res:1280x720", record[2])
        for secret in ("user", "hunter2", "abc123", "bob", "s3cr3t", "xyz"):
            self.assertNotIn(secret, "\n".join(record))
        self.assertEqual(original, command)

    def test_credential_named_fex_values_are_redacted_on_the_fex_line(self):
        config = {"version": 1, "games": {"42": {"FEX_TOKEN": "abc", "FEX_MULTIBLOCK": "0"}}}
        record = MODULE["launch_settings"]("42", config, ["/proton", "waitforexitandrun"],
                                           {"FEX_TOKEN": "abc", "FEX_MULTIBLOCK": "0"})
        self.assertEqual("game 42 settings: FEX_MULTIBLOCK=0 FEX_TOKEN=<redacted>", record[0])
        self.assertEqual("game 42 FEX: FEX_MULTIBLOCK=0 FEX_TOKEN=<redacted>", record[3])
        self.assertNotIn("abc", "\n".join(record))

    def test_a_game_without_own_settings_or_valid_configuration_says_so(self):
        for config in (None, {"version": 1}, {"version": 1, "games": []}, [], {"version": 1, "games": {"42": "x"}}):
            with self.subTest(config=config):
                self.assertEqual([
                    "game 42 settings: none",
                    "game 42 tool: /proton",
                    "game 42 launch: none",
                    "game 42 FEX: FEX defaults",
                ], MODULE["launch_settings"]("42", config, ["/proton", "waitforexitandrun"], {}))

    def test_game_launch_writes_the_record_and_installer_runs_do_not(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "shared": {"FEX_MULTIBLOCK": "1", "FEX_TSOENABLED": "0"},
                                          "games": {"42": {"FEX_MULTIBLOCK": "0", "FEX_TSOENABLED": "1"},
                                                    "43": {"FEX_X87REDUCEDPRECISION": "1"}}}))
            probe = home / "proton"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('FEX_MULTIBLOCK', ''))\n")
            probe.chmod(0o755)
            env = {key: value for key, value in os.environ.items() if not key.startswith("FEX_")}
            env.update(HOME=tmp, STEAM_COMPAT_DATA_PATH=str(home / "compatdata/42"))
            game = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun"],
                                  env=env, text=True, capture_output=True, check=True)
            installer = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "run"],
                                       env=env, text=True, capture_output=True, check=True)
        self.assertEqual("0", game.stdout.strip())
        self.assertIn("droiddeck-game-env: game 42 settings: FEX_MULTIBLOCK=0 FEX_TSOENABLED=1\n", game.stderr)
        self.assertIn("droiddeck-game-env: game 42 tool: %s\n" % probe, game.stderr)
        self.assertIn("droiddeck-game-env: game 42 launch: none\n", game.stderr)
        self.assertIn("droiddeck-game-env: game 42 FEX: FEX_MULTIBLOCK=0 FEX_TSOENABLED=1\n", game.stderr)
        self.assertNotIn("FEX_X87REDUCEDPRECISION", game.stderr)
        self.assertNotIn("game 42 settings", installer.stderr)


class SlayTheSpire2LaunchTest(unittest.TestCase):
    def test_automatic_flag_reaches_the_real_proton_launch_entry_point(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            proton = home / "proton"
            proton.write_text("#!" + sys.executable + "\nimport json, sys\nprint(json.dumps(sys.argv[1:]))\n")
            proton.chmod(0o755)
            cases = (
                ("2868840", "waitforexitandrun", r"C:\Games\Slay the Spire 2\SlayTheSpire2.exe",
                 [], ["--accessibility", "disabled"]),
                ("2868840", "waitforexitandrun", "/games/Slay the Spire 2/SlayTheSpire2.exe",
                 ["--accessibility", "always", "--rendering-driver", "vulkan", "--accessibility=auto",
                  "--", "--accessibility", "mod value"],
                 ["--rendering-driver", "vulkan", "--accessibility", "disabled", "--", "--accessibility", "mod value"]),
                ("2868840", "waitforexitandrun", "SlayTheSpire2.exe",
                 ["--accessibility", "disabled", "++", "a b"],
                 ["--accessibility", "disabled", "++", "a b"]),
                ("2868840", "waitforexitandrun", "SlayTheSpire2.exe",
                 ["--accessibility", "--no-vsync"],
                 ["--no-vsync", "--accessibility", "disabled"]),
                ("42", "waitforexitandrun", "SlayTheSpire2.exe", [], []),
                ("2868840", "waitforexitandrun", "setup.exe", [], []),
                ("2868840", "waitforexitandrun", "SlayTheSpire2.x86_64", [], []),
                ("2868840", "run", "SlayTheSpire2.exe", [], []),
            )
            for app_id, verb, exe, args, expected in cases:
                with self.subTest(app_id=app_id, verb=verb, exe=exe, args=args):
                    result = subprocess.run(
                        [sys.executable, str(BIN / "droiddeck-game-env"), str(proton), verb, exe, *args],
                        env={"HOME": tmp, "PATH": os.defpath, "DROIDDECK_FASTEST_CORES": "0",
                             "STEAM_COMPAT_DATA_PATH": str(home / "compatdata" / app_id)},
                        text=True, capture_output=True,
                    )
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(json.loads(result.stdout), [verb, exe, *expected])


class GameDebugLoggingTest(unittest.TestCase):
    def test_maintenance_precision_survives_run_with_performance_game_settings(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "shared": {"FEX_X87REDUCEDPRECISION": "1"},
                                          "games": {"42": {"FEX_X87REDUCEDPRECISION": "1"}}}))
            probe = home / "proton"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ['FEX_X87REDUCEDPRECISION'])\n")
            probe.chmod(0o755)
            base = {**os.environ, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": str(home / "compatdata/42")}
            maintenance = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "run"],
                env={**base, "DROIDDECK_GOG_MAINTENANCE": "1", "FEX_X87REDUCEDPRECISION": "0"}, text=True, capture_output=True, check=True)
            game = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun"],
                env={**base, "FEX_X87REDUCEDPRECISION": "1"}, text=True, capture_output=True, check=True)
            self.assertEqual("0", maintenance.stdout.strip())
            self.assertEqual("1", game.stdout.strip())

    def test_real_game_launch_without_config_file_keeps_the_base_environment(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            probe = home / "proton"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ['PROTON_LOG'])\n")
            probe.chmod(0o755)
            result = subprocess.run(
                [sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun"],
                env={**os.environ, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": str(home / "compatdata/42"),
                     "DD_DEBUG_DIR": tmp, "PROTON_LOG": "0"},
                text=True, capture_output=True, check=True,
            )
            self.assertEqual(result.stdout.strip(), "0")

    def test_game_debug_logs_override_only_diagnostic_values_and_keep_raw_settings(self):
        with tempfile.TemporaryDirectory(prefix="game logs '") as debug_dir:
            inherited = {"DD_DEBUG_DIR": debug_dir, "PROTON_LOG": "0", "WINEDEBUG": "-all,+relay",
                         "PROTON_LOG_DIR": "/old", "PROTON_CRASH_REPORT_DIR": "/old-crashes",
                         "DXVK_LOG_PATH": "/old-dxvk", "DXVK_LOG_LEVEL": "none", "VKD3D_DEBUG": "none",
                         "VKD3D_SHADER_DEBUG": "none",
                         "CUSTOM": "$(touch never); 'quoted' = literal", "DXVK_CONFIG": "dxvk.tearFree = True"}
            config = {"version": 1, "gameDebugLogs": True,
                      "shared": {"PROTON_LOG": "0", "DD_DEBUG_DIR": "/profile-redirect"},
                      "games": {"42": {"PROTON_LOG_DIR": None, "DXVK_LOG_PATH": "/game-redirect"}}}
            normal = MODULE["apply_config"](inherited, config, "42")
            debug = MODULE["apply_game_debug_logs"](normal, config, inherited["DD_DEBUG_DIR"])
            self.assertEqual(debug["PROTON_LOG"], "1")
            for key in ("PROTON_LOG_DIR", "PROTON_CRASH_REPORT_DIR", "DXVK_LOG_PATH"):
                self.assertEqual(debug[key], debug_dir)
            self.assertEqual(debug["DXVK_LOG_LEVEL"], "debug")
            self.assertEqual(debug["VKD3D_DEBUG"], "warn")
            self.assertEqual(debug["VKD3D_SHADER_DEBUG"], "warn")
            self.assertIn("+relay", debug["WINEDEBUG"].split(","))
            self.assertTrue(debug["WINEDEBUG"].endswith("+loaddll,+mscoree"))
            for key in ("CUSTOM", "DXVK_CONFIG", "DD_DEBUG_DIR"):
                self.assertEqual(debug[key], normal[key])
            self.assertEqual(normal["PROTON_LOG"], "0")
            self.assertEqual(inherited["PROTON_LOG_DIR"], "/old")
            self.assertIs(MODULE["apply_game_debug_logs"](normal, {**config, "gameDebugLogs": False}, debug_dir), normal)
            self.assertEqual(MODULE["apply_game_debug_logs"](debug, config, debug_dir), debug)

    @staticmethod
    def proton_log_like_proton(env):
        path = os.path.join(env["PROTON_LOG_DIR"], "steam-" + env["SteamGameId"] + ".log")
        if os.path.lexists(path):
            os.remove(path)
        os.makedirs(env["PROTON_LOG_DIR"], exist_ok=True)
        return open(path, "a")

    def test_second_proton_run_of_a_game_keeps_the_first_runs_log(self):
        config = {"version": 1, "gameDebugLogs": True}
        with tempfile.TemporaryDirectory() as debug_dir:
            base = {"DD_DEBUG_DIR": debug_dir, "SteamGameId": "11150221161898442752"}
            first = MODULE["apply_game_debug_logs"](base, config, debug_dir)
            self.assertEqual(first["PROTON_LOG_DIR"], debug_dir)
            self.assertEqual(MODULE["apply_game_debug_logs"](first, config, debug_dir), first)
            with self.proton_log_like_proton(first) as launcher:
                launcher.write("launcher\n")
                launcher.flush()
                second = MODULE["apply_game_debug_logs"](base, config, debug_dir)
                runs = os.path.join(debug_dir, "proton-runs")
                self.assertEqual(os.path.dirname(second["PROTON_LOG_DIR"]), runs)
                for key in ("PROTON_CRASH_REPORT_DIR", "DXVK_LOG_PATH"):
                    self.assertEqual(second[key], second["PROTON_LOG_DIR"])
                self.assertEqual(MODULE["apply_game_debug_logs"](second, config, debug_dir), second)
                with self.proton_log_like_proton(second) as handoff:
                    handoff.write("handoff\n")
                launcher.write("game child\n")
            log = Path(debug_dir, "steam-11150221161898442752.log")
            self.assertEqual(log.read_text(), "launcher\ngame child\n")
            self.assertEqual(Path(second["PROTON_LOG_DIR"], log.name).read_text(), "handoff\n")
            third = MODULE["apply_game_debug_logs"](base, config, debug_dir)
            self.assertNotIn(third["PROTON_LOG_DIR"], (debug_dir, second["PROTON_LOG_DIR"]))
            self.assertEqual(len(os.listdir(runs)), 2)

    def test_proton_log_folder_stays_the_session_folder_for_other_games(self):
        config = {"version": 1, "gameDebugLogs": True}
        with tempfile.TemporaryDirectory() as debug_dir:
            Path(debug_dir, "steam-42.log").write_text("other game\n")
            Path(debug_dir, "Wow-arm64_d3d11.log").write_text("dxvk\n")
            env = MODULE["apply_game_debug_logs"]({"SteamGameId": "7"}, config, debug_dir)
            self.assertEqual(env["PROTON_LOG_DIR"], debug_dir)
            self.assertFalse(os.path.exists(os.path.join(debug_dir, "proton-runs")))
            unknown = MODULE["apply_game_debug_logs"]({}, config, debug_dir)
            self.assertEqual(os.path.dirname(unknown["PROTON_LOG_DIR"]), os.path.join(debug_dir, "proton-runs"))
            outside = MODULE["apply_game_debug_logs"]({"SteamGameId": "42", "PROTON_LOG_DIR": "/elsewhere"},
                                                     config, debug_dir)
            self.assertEqual(os.path.dirname(outside["PROTON_LOG_DIR"]), os.path.join(debug_dir, "proton-runs"))
            self.assertEqual(Path(debug_dir, "steam-42.log").read_text(), "other game\n")

    def test_proton_log_is_skipped_when_no_free_log_folder_can_be_made(self):
        config = {"version": 1, "gameDebugLogs": True}
        with tempfile.TemporaryDirectory() as debug_dir:
            Path(debug_dir, "steam-42.log").write_text("first run\n")
            Path(debug_dir, "proton-runs").write_text("not a folder\n")
            inherited = {"SteamGameId": "42", "PROTON_LOG": "1", "PROTON_LOG_DIR": debug_dir, "WINEDEBUG": "+relay"}
            with patch("sys.stderr", new_callable=io.StringIO) as stderr:
                env = MODULE["apply_game_debug_logs"](inherited, config, debug_dir)
            self.assertNotIn("PROTON_LOG", env)
            self.assertNotIn("PROTON_LOG_DIR", env)
            self.assertEqual(env["DXVK_LOG_PATH"], debug_dir)
            self.assertEqual(env["PROTON_CRASH_REPORT_DIR"], debug_dir)
            self.assertIn("+relay", env["WINEDEBUG"])
            self.assertIn("+seh", env["WINEDEBUG"])
            self.assertIn("Proton log skipped", stderr.getvalue())
            self.assertEqual(Path(debug_dir, "steam-42.log").read_text(), "first run\n")
            other = MODULE["apply_game_debug_logs"]({"SteamGameId": "7"}, config, debug_dir)
            self.assertEqual(other["PROTON_LOG_DIR"], debug_dir)

    def test_wine_debug_channels_are_formatted_deduplicated_and_diagnostics_win(self):
        formatted = MODULE["game_debug_channels"](
            " +relay, trace-vulkan, -all, -seh, +relay, trace+vulkan, garbage, $(touch never) ",
            "+seh,warn-foo,warn+foo,+relay",
        )
        self.assertEqual(formatted, "-all,trace+vulkan,warn+foo,+relay," +
                         "+timestamp,+pid,+tid,+seh,+unwind,+threadname,+debugstr,+loaddll,+mscoree")
        self.assertEqual(MODULE["game_debug_channels"](formatted, "1"), formatted)
        self.assertNotIn("-seh", formatted)
        for value in ("x\0,+relay", "+" + "x" * 8192, 1, None):
            self.assertEqual(MODULE["game_debug_channels"](value), MODULE["game_debug_channels"]())
        oversized = ",".join("+channel_" + str(i) for i in range(550))
        other = ",".join("+other_" + str(i) for i in range(550))
        self.assertLessEqual(len(MODULE["game_debug_channels"](oversized, other)), 8192)
        self.assertTrue(MODULE["game_debug_channels"](oversized, other).endswith("+loaddll,+mscoree"))

    def test_class_qualified_seh_and_unwind_selectors_replace_the_forced_trace_channels(self):
        formatted = MODULE["game_debug_channels"]("warn+seh,warn+unwind,+relay")
        self.assertEqual(formatted, "-all,err+all,warn+seh,warn+unwind,+relay," +
                         "+timestamp,+pid,+tid,+threadname,+debugstr,+loaddll,+mscoree")
        self.assertEqual(MODULE["game_debug_channels"](formatted, "1"), formatted)
        self.assertIn("+seh", MODULE["game_debug_channels"]("warn+seh,+seh").split(","))
        self.assertIn("+unwind", MODULE["game_debug_channels"]("warn+seh").split(","))
        negative = MODULE["game_debug_channels"]("warn-seh").split(",")
        self.assertIn("warn-seh", negative)
        self.assertIn("+seh", negative)

    def test_wine_debug_defaults_keep_fixme_off_and_respect_explicit_all_selectors(self):
        tail = "+timestamp,+pid,+tid,+seh,+unwind,+threadname,+debugstr,+loaddll,+mscoree"
        self.assertEqual(MODULE["game_debug_channels"](), "-all,err+all," + tail)
        self.assertEqual(MODULE["game_debug_channels"]("+relay"), "-all,err+all,+relay," + tail)
        self.assertEqual(MODULE["game_debug_channels"]("+all"), "+all," + tail)
        self.assertEqual(MODULE["game_debug_channels"]("fixme+all"), "fixme+all," + tail)
        boundary = "+relay," + ",".join("+channel_%d" % n for n in range(632))
        kept = MODULE["game_debug_channels"](boundary)
        self.assertTrue(kept.startswith("-all,err+all,"))
        self.assertTrue(kept.endswith(tail))
        self.assertLessEqual(len(kept), 8192)
        explicit = "fixme+all," + ",".join("+channel_%d" % n for n in range(634))
        self.assertLessEqual(len(explicit), 8192)
        kept = MODULE["game_debug_channels"](explicit)
        self.assertTrue(kept.startswith("fixme+all,"))
        self.assertTrue(kept.endswith(tail))
        self.assertLessEqual(len(kept), 8192)

    def test_game_debug_logs_require_opt_in_and_a_real_session_log_directory(self):
        env = {"PROTON_LOG": "user", "CUSTOM": "keep"}
        for config in ({}, {"version": 1}, {"version": 1, "gameDebugLogs": False},
                       {"version": 1, "gameDebugLogs": "true"}, {"version": 2, "gameDebugLogs": True}):
            self.assertIs(MODULE["apply_game_debug_logs"](env, config, "/"), env)
        with tempfile.TemporaryDirectory() as tmp:
            not_a_directory = Path(tmp) / "file"
            not_a_directory.write_text("file")
            for path in (None, "", "relative", "bad\0path", str(not_a_directory), str(Path(tmp) / "missing")):
                with self.subTest(path=path):
                    self.assertIs(MODULE["apply_game_debug_logs"](env, {"version": 1, "gameDebugLogs": True}, path), env)

    def test_game_debug_toggle_is_live_preserves_command_and_excludes_probes(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config_path = home / ".config/droiddeck/game-environment.json"
            config_path.parent.mkdir(parents=True)
            debug_dir = home / "session logs '$literal; directory'"
            debug_dir.mkdir()
            probe = home / "fake proton"
            probe.write_text("#!" + sys.executable + "\nimport json, os, sys\n"
                             "print(json.dumps({'env': dict(os.environ), 'argv': sys.argv[1:]}))\n")
            probe.chmod(0o755)
            literal = "$(touch " + str(home / "never-created") + "); 'literal'=value"
            config = {"version": 1, "gameDebugLogs": True,
                      "shared": {"PROTON_LOG": "0", "WINEDEBUG": "-all,+relay", "CUSTOM": literal,
                                 "DD_DEBUG_DIR": "/profile-must-not-redirect"}}
            env = {**os.environ, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": str(home / "compatdata/42"),
                   "DD_DEBUG_DIR": str(debug_dir), "PROTON_LOG": "0", "WINEDEBUG": "-all"}
            command = [str(probe), "waitforexitandrun", "game 'with quotes'.exe", "argument with spaces", "$(literal)", "%command%"]

            def launch(arguments, environment):
                result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), *arguments],
                                        env=environment, text=True, capture_output=True, check=True)
                return json.loads(result.stdout)

            for enabled in (True, False, True):
                config_path.write_text(json.dumps({**config, "gameDebugLogs": enabled}))
                result = launch(command, env)
                self.assertEqual(result["argv"], command[1:])
                self.assertEqual(result["env"]["CUSTOM"], literal)
                self.assertEqual(result["env"]["PROTON_LOG"], "1" if enabled else "0")
                if enabled:
                    self.assertEqual(result["env"]["PROTON_LOG_DIR"], str(debug_dir))
                    self.assertIn("+relay", result["env"]["WINEDEBUG"].split(","))
                    self.assertIn("+seh", result["env"]["WINEDEBUG"].split(","))
                else:
                    self.assertEqual(result["env"]["WINEDEBUG"], "-all,+relay")
            for verb, prefix in (("run", "42"), ("waitforexitandrun", "0"), ("waitforexitandrun", "not-a-game")):
                result = launch([str(probe), verb], {**env, "STEAM_COMPAT_DATA_PATH": str(home / "compatdata" / prefix)})
                self.assertEqual(result["env"]["PROTON_LOG"], "0")
                self.assertEqual(result["env"]["WINEDEBUG"], "-all")
            result = launch(command, {**env, "STEAM_COMPAT_DATA_PATH": str(home / "compatdata/-1")})
            self.assertEqual(result["env"]["PROTON_LOG"], "1")
            self.assertFalse((home / "never-created").exists())
            self.assertEqual(json.loads(config_path.read_text())["shared"], config["shared"])


class ReadConfigMappingTest(unittest.TestCase):
    def test_missing_parent_or_unbalanced_vdf_is_not_treated_as_absent_choices(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text('"InstallConfigStore" { "Software" { "Other" {} } }')
            self.assertIsNone(COMPAT["read_config_mapping"](str(config)))
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" {} }')
            self.assertIsNone(COMPAT["read_config_mapping"](str(config)))

    def test_valid_steam_parent_without_compat_mapping_has_no_per_app_choices(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" {} } } }')
            self.assertEqual(COMPAT["read_config_mapping"](str(config)), {})


def launch_stubs(changes):
    return {
        "game_gpu": lambda env: env,
        "install_scripts_done": lambda scripts, env: False,
        "scripts_digest": lambda scripts: None,
        "restore_compatible_system_dlls": lambda *args: [],
        "gl_vsync": lambda env: False,
        "game_images": lambda env: None,
        "skip_red_launcher": lambda command: command,
        "ubisoft_overlay_off": lambda env: None,
        "project_zomboid_jvm": lambda command: None,
        "engine_fixes": lambda *args: ({}, [], []),
        "dirt_ws2_wanted": lambda *args: None,
        "apply_game_debug_logs": lambda env, config, debug_dir: env,
        "offline_without_anticheat": lambda command, env: command,
        "game_logs": lambda command, env, app_id: env,
        "directaudio_settings": lambda env: env,
        "render_path_defaults": lambda *args: None,
        "bridge_feature_level": lambda env: None,
        "force_ssbs": lambda command, env: env,
        "game_cores": lambda env: None,
        "cpu_topology": lambda env, command: None,
        "ego_core_plan": lambda *args: None,
        "runpy": mock.Mock(run_path=lambda *args: {"launch": lambda command, env: None}),
        "load_sync": lambda: {},
        "select_sync": lambda command, env, sync: (command, env),
        **changes,
    }


class GameEnvironmentTest(unittest.TestCase):
    def test_component_filter_and_prefix_repair_use_per_game_proton_architecture(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "shared": {"PROTON_USE_ARM64": "1"},
                                          "games": {"42": {"PROTON_USE_ARM64": "0"}}}))
            seen_components, seen_repair, seen_start, seen_mark = [], [], [], []
            globals = MODULE["main"].__globals__
            stubs = launch_stubs({
                "mark_install_scripts": lambda command, env: seen_mark.append(env.copy()) or [],
                "win_components": lambda *args: seen_components.append(args[3]) or "",
                "repair_foreign_system_dlls": lambda *args: seen_repair.append(args[2]) or [],
                "start": lambda command, env, *args: seen_start.append(env) or 7,
            })
            environment = {"HOME": tmp, "STEAM_COMPAT_DATA_PATH": "/compatdata/42", "PROTON_USE_ARM64": "1"}
            command = ["/stock/proton", "waitforexitandrun", "/game/game.exe"]
            with patch.dict(os.environ, environment, clear=True), patch.object(sys, "argv", ["game-env", *command]), \
                    patch.dict(globals, stubs):
                self.assertEqual(MODULE["main"](), 7)
            self.assertEqual(["0"], [env["PROTON_USE_ARM64"] for env in seen_components])
            self.assertEqual(["0"], [env["PROTON_USE_ARM64"] for env in seen_repair])
            self.assertEqual(["0"], [env["PROTON_USE_ARM64"] for env in seen_start])
            self.assertEqual(["0"], [env["PROTON_USE_ARM64"] for env in seen_mark])
            seen_mark.clear()
            seen_start.clear()
            command[1] = "run"
            with patch.dict(os.environ, environment, clear=True), patch.object(sys, "argv", ["game-env", *command]), \
                    patch.dict(globals, stubs):
                self.assertEqual(MODULE["main"](), 7)
            self.assertEqual(["1"], [env["PROTON_USE_ARM64"] for env in seen_mark])
            self.assertEqual(["1"], [env["PROTON_USE_ARM64"] for env in seen_start])

    def test_a_users_mscoree_override_beats_the_component_choice(self):
        for saved, shared, inherited, expected in (
            ({}, {}, {}, "b"),
            ({"WINEDLLOVERRIDES": "mscoree=n"}, {}, {}, "n"),
            ({}, {"WINEDLLOVERRIDES": "mscoree=n"}, {}, "n"),
            ({}, {}, {"WINEDLLOVERRIDES": "d3d9,mscoree=n"}, "n"),
            ({}, {}, {"WINEDLLOVERRIDES": "d3d9=n"}, "b"),
        ):
            with self.subTest(saved=saved, shared=shared, inherited=inherited), tempfile.TemporaryDirectory() as tmp:
                home = Path(tmp)
                config = home / ".config/droiddeck/game-environment.json"
                config.parent.mkdir(parents=True)
                config.write_text(json.dumps({"version": 1, "shared": shared, "games": {"42": saved}}))
                loader = home / "store/dotnet35/drive_c/windows/syswow64/mscoree.dll"
                loader.parent.mkdir(parents=True)
                loader.write_bytes(b"MZ" + b"\0" * 62 + b"\xbd\x04\xef\xfe\0\0\1\0\0\0\2\0")
                (home / "store/dotnet35/component.json").write_text(json.dumps({"id": "dotnet35", "overrides": ["mscoree"]}))
                selection = home / "wincomponents.json"
                selection.write_text(json.dumps({"version": 1, "games": {"42": ["dotnet35"]}}))
                components = runpy.run_path(str(BIN / "droiddeck-wincomponents"))
                components["apply"].__defaults__ = (selection, home / "store", home / "none.json", None, None, None, None)
                components["apply"].__globals__["program_clr_version"] = lambda path: 4
                seen_start = []
                stubs = launch_stubs({
                    "win_components": MODULE["win_components"],
                    "runpy": mock.Mock(run_path=lambda path, **_: components if path.endswith("droiddeck-wincomponents")
                                       else {"launch": lambda command, env: None}),
                    "start": lambda command, env, *args: seen_start.append(env) or 7,
                })
                environment = {"HOME": tmp, "SteamGameId": "42", "STEAM_COMPAT_DATA_PATH": tmp + "/compatdata/42", **inherited}
                command = ["/stock/proton", "waitforexitandrun", "/game/game.exe"]
                with patch.dict(os.environ, environment, clear=True), patch.object(sys, "argv", ["game-env", *command]), \
                        patch.dict(MODULE["main"].__globals__, stubs):
                    self.assertEqual(MODULE["main"](), 7)
                modes = [mode for names, _, mode in (entry.partition("=") for entry in seen_start[0]["WINEDLLOVERRIDES"].split(";"))
                         if "mscoree" in names.split(",")]
                self.assertEqual(modes[-1], expected)

    def test_keyboard_helper_is_off_unless_steam_keyboard_or_the_user_wants_it(self):
        cases = (
            ({}, "tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "dxgi=n"}, "dxgi=n;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "tabtipx=d"}, "tabtipx=d;tabtip.exe=d"),
            ({"SteamDeck": "0"}, "tabtip.exe=d"),
            ({"SteamDeck": "1"}, None),
            ({"SteamDeck": "1", "WINEDLLOVERRIDES": "dxgi=n"}, "dxgi=n"),
            ({"WINEDLLOVERRIDES": "tabtip.exe=b"}, "tabtip.exe=b"),
            ({"WINEDLLOVERRIDES": "dxgi=n; TabTip.EXE=n,b"}, "dxgi=n; TabTip.EXE=n,b"),
            ({"WINEDLLOVERRIDES": "dxgi=n; TabTip=n,b"}, "dxgi=n; TabTip=n,b;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "d3d11 tabtip.exe"}, "d3d11 tabtip.exe;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "tabtip.exe;dxgi=n"}, "tabtip.exe;dxgi=n;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "d3d11,tabtip.exe=b"}, "d3d11,tabtip.exe=b"),
            ({"WINEDLLOVERRIDES": "d3d11 tabtip.exe=b"}, "d3d11 tabtip.exe=b"),
            ({"WINEDLLOVERRIDES": "d3d11\ttabtip.exe=b"}, "d3d11\ttabtip.exe=b"),
            ({"WINEDLLOVERRIDES": "d3d11\ttabtip=b"}, "d3d11\ttabtip=b;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "d3d11 dxgi=n"}, "d3d11 dxgi=n;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "*tabtip.exe=b"}, "*tabtip.exe=b"),
            ({"WINEDLLOVERRIDES": "TabTip.exe.DLL=b"}, "TabTip.exe.DLL=b"),
            ({"WINEDLLOVERRIDES": "d3d11,*tabtip.exe.dll=n"}, "d3d11,*tabtip.exe.dll=n"),
            ({"WINEDLLOVERRIDES": "*tabtip=b"}, "*tabtip=b;tabtip.exe=d"),
            ({"WINEDLLOVERRIDES": "tabtip.dll=b"}, "tabtip.dll=b;tabtip.exe=d"),
        )
        for before, overrides in cases:
            with self.subTest(env=before):
                env = dict(before)
                note = MODULE["keyboard_helper_off"](env)
                self.assertEqual(env.get("WINEDLLOVERRIDES"), overrides)
                self.assertEqual(note is not None, overrides != before.get("WINEDLLOVERRIDES"))

    def test_game_launch_turns_the_keyboard_helper_off_and_keeps_user_choices(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            probe = home / "probe"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('WINEDLLOVERRIDES', 'unset'))\n")
            probe.chmod(0o755)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            cases = (
                ("waitforexitandrun", {}, "tabtip.exe=d"),
                ("waitforexitandrun", {"WINEDLLOVERRIDES": "dxgi=n"}, "dxgi=n;tabtip.exe=d"),
                ("waitforexitandrun", {"SteamDeck": "1"}, "unset"),
                ("waitforexitandrun", {"WINEDLLOVERRIDES": "tabtip.exe=b"}, "tabtip.exe=b"),
                ("run", {}, "unset"),
            )
            for verb, profile, expected in cases:
                with self.subTest(verb=verb, profile=profile):
                    config.write_text(json.dumps({"version": 1, "games": {"42": profile}}))
                    env = {k: v for k, v in os.environ.items() if k not in ("SteamDeck", "WINEDLLOVERRIDES")}
                    env.update(HOME=tmp, STEAM_COMPAT_DATA_PATH="/compatdata/42")
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), verb],
                                            env=env, text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.strip().splitlines()[-1], expected)

    def test_nvapi_is_off_unless_the_user_chose_an_nvapi_setting(self):
        cases = (
            ({}, {"PROTON_DISABLE_NVAPI": "1"}),
            ({"WINEDLLOVERRIDES": "nvcuda=n,b"}, {"WINEDLLOVERRIDES": "nvcuda=n,b", "PROTON_DISABLE_NVAPI": "1"}),
            ({"PROTON_DISABLE_NVAPI": "0"}, {"PROTON_DISABLE_NVAPI": "0"}),
            ({"PROTON_DISABLE_NVAPI": ""}, {"PROTON_DISABLE_NVAPI": ""}),
            ({"PROTON_FORCE_NVAPI": "1"}, {"PROTON_FORCE_NVAPI": "1"}),
            ({"DXVK_ENABLE_NVAPI": "1"}, {"DXVK_ENABLE_NVAPI": "1"}),
        )
        for before, after in cases:
            with self.subTest(env=before):
                env = dict(before)
                note = MODULE["nvapi_off"](env)
                self.assertEqual(env, after)
                self.assertEqual(note is not None, env != before)

    def test_game_launch_turns_nvapi_off_and_keeps_user_choices(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            probe = home / "probe"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('PROTON_DISABLE_NVAPI', 'unset'), os.environ.get('PROTON_FORCE_NVAPI', 'unset'))\n")
            probe.chmod(0o755)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            cases = (
                ("waitforexitandrun", {}, "1 unset"),
                ("waitforexitandrun", {"PROTON_DISABLE_NVAPI": "0"}, "0 unset"),
                ("waitforexitandrun", {"PROTON_FORCE_NVAPI": "1"}, "unset 1"),
                ("run", {}, "unset unset"),
            )
            for verb, profile, expected in cases:
                with self.subTest(verb=verb, profile=profile):
                    config.write_text(json.dumps({"version": 1, "games": {"42": profile}}))
                    env = {k: v for k, v in os.environ.items()
                           if k not in ("PROTON_DISABLE_NVAPI", "PROTON_FORCE_NVAPI", "DXVK_ENABLE_NVAPI")}
                    env.update(HOME=tmp, STEAM_COMPAT_DATA_PATH="/compatdata/42")
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), verb],
                                            env=env, text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.strip().splitlines()[-1], expected)

    def test_optional_xbox_loader_failure_keeps_stock_launch(self):
        from unittest.mock import patch
        for error in (FileNotFoundError('missing'), RuntimeError('module initialization failed')):
            calls = []
            with patch.dict(os.environ, {}, clear=True), patch('sys.argv', ['droiddeck-game-env', '/stock', 'run']), \
                 patch('runpy.run_path', side_effect=error), patch('os.execvpe', side_effect=lambda *args: calls.append(args)), \
                 patch.dict(MODULE['main'].__globals__, load_sync=lambda: None, select_sync=lambda command, env, sync: (command, env)):
                MODULE['main']()
            self.assertEqual(calls[0][0:2], ('/stock', ['/stock', 'run']))


    def test_directaudio_capture_follows_the_session_microphone_setting(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            probe = home / "probe"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('AUDIO_DIRECT_MIC', 'unset'))\n")
            probe.chmod(0o755)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            for enabled, override, expected in (("1", None, "1"), ("0", "1", "0"), ("1", "0", "0")):
                with self.subTest(enabled=enabled, override=override):
                    profile = {} if override is None else {
                        "AUDIO_DIRECT_MIC": override, "DD_MIC_ENABLED": override,
                    }
                    config.write_text(json.dumps({"version": 1, "games": {"42": profile}}))
                    env = dict(os.environ, HOME=tmp, DD_MIC_ENABLED=enabled,
                               AUDIO_DIRECT_MIC="1", STEAM_COMPAT_DATA_PATH="/compatdata/42")
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"),
                                             str(probe), "waitforexitandrun"],
                                            env=env, text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.strip(), expected)

    def test_game_profile_directaudio_settings_reach_the_driver(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            probe = home / "probe"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(' '.join(sorted(k + '=' + v for k, v in os.environ.items() if k.startswith('BANNER_AUDIO_DIRECT_'))))\n")
            probe.chmod(0o755)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "games": {"42": {"AUDIO_DIRECT_MS": "80"}}}))
            base = {key: value for key, value in os.environ.items() if "AUDIO_DIRECT_" not in key}
            base.update(HOME=tmp, DD_MIC_ENABLED="0", STEAM_COMPAT_DATA_PATH="/compatdata/42",
                        AUDIO_DIRECT_MS="60", AUDIO_DIRECT_PERIOD_MS="20", AUDIO_DIRECT_MIC="1",
                        BANNER_AUDIO_DIRECT_MS="60", BANNER_AUDIO_DIRECT_MIC="1")
            for driver, expected in (("directaudio,pulse", "BANNER_AUDIO_DIRECT_MIC=0 BANNER_AUDIO_DIRECT_MS=80 BANNER_AUDIO_DIRECT_PERIOD_MS=20"),
                                     ("pulse", "BANNER_AUDIO_DIRECT_MIC=1 BANNER_AUDIO_DIRECT_MS=60")):
                with self.subTest(driver=driver):
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun"],
                                            env=dict(base, WINE_AUDIO_DRIVER=driver), text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.strip(), expected)

    def test_desktop_games_restart_on_the_gpu_with_steams_preloads_handed_back(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            gpu = home / "gpu"
            gpu.write_text("#!/bin/bash\necho \"gpu LD_PRELOAD=${LD_PRELOAD-unset}\"\nexport DD_DESKTOP_GPU_CHILD=1\nexec \"$@\"\n")
            gpu.chmod(0o755)
            launcher = home / "launcher"
            setup = COMPAT["DD_DESKTOP_GPU_SETUP"].replace("/usr/local/bin/droiddeck-gpu", str(gpu))
            launcher.write_text("#!/bin/bash\nverb=$1; shift\n" + setup + "echo \"game $verb $* LD_PRELOAD=${LD_PRELOAD-unset} saved=${DD_GPU_SAVED_LD_PRELOAD-unset}\"\n")
            launcher.chmod(0o755)
            base = {key: value for key, value in os.environ.items() if not key.startswith("DD_")}
            base["LD_PRELOAD"] = "overlay.so"
            for extra, args, expected in (
                ({"DD_DESKTOP": "1"}, ["waitforexitandrun", "game.exe"],
                 ["gpu LD_PRELOAD=unset", "game waitforexitandrun game.exe LD_PRELOAD=overlay.so saved=unset"]),
                ({"DD_DESKTOP": "1", "DD_DESKTOP_GPU": "Off"}, ["waitforexitandrun", "game.exe"],
                 ["game waitforexitandrun game.exe LD_PRELOAD=overlay.so saved=unset"]),
                ({"DD_DESKTOP": "1"}, ["run", "setup.exe"],
                 ["game run setup.exe LD_PRELOAD=overlay.so saved=unset"]),
                ({"DD_DESKTOP": "1"}, ["waitforexitandrun", "iscriptevaluator.exe"],
                 ["game waitforexitandrun iscriptevaluator.exe LD_PRELOAD=overlay.so saved=unset"]),
                ({}, ["waitforexitandrun", "game.exe"],
                 ["game waitforexitandrun game.exe LD_PRELOAD=overlay.so saved=unset"]),
            ):
                with self.subTest(extra=extra, args=args):
                    result = subprocess.run([str(launcher)] + args, env=dict(base, **extra),
                                            text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.splitlines(), expected)

    def test_inside_a_gamescope_session_desktop_games_hand_off_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            gpu = Path(tmp) / "droiddeck-gpu"
            shutil.copyfile(BIN.parents[3] / "desktop/droiddeck-gpu", gpu)
            gpu.chmod(0o755)
            launcher = Path(tmp) / "launcher"
            setup = COMPAT["DD_DESKTOP_GPU_SETUP"].replace("/usr/local/bin/droiddeck-gpu", str(gpu))
            launcher.write_text("#!/bin/bash\nverb=$1; shift\n" + setup + "echo \"game $verb $* LD_PRELOAD=${LD_PRELOAD-unset} saved=${DD_GPU_SAVED_LD_PRELOAD-unset}\"\n")
            launcher.chmod(0o755)
            env = {key: value for key, value in os.environ.items() if not key.startswith("DD_")}
            env.update(LD_PRELOAD="overlay.so", DD_DESKTOP="1", GAMESCOPE_WAYLAND_DISPLAY="gamescope-0")
            result = subprocess.run([str(launcher), "waitforexitandrun", "game.exe"], env=env,
                                    text=True, capture_output=True, check=True, timeout=30)
            lines = result.stdout.splitlines()
            self.assertEqual(sum("already in gamescope" in line for line in lines), 1)
            self.assertEqual(lines[-1], "game waitforexitandrun game.exe LD_PRELOAD=overlay.so saved=unset")

    def test_the_install_script_evaluator_gets_its_scripts_marked_first(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "files/bin-arm64").mkdir(parents=True)
            (root / "files/bin-arm64/wineserver").write_text("")
            (root / "files/bin-arm64/wineserver").chmod(0o755)
            script = root / "legacycompat/evaluatorscript_409710.vdf"
            script.parent.mkdir(parents=True)
            script.write_text("{}")
            calls = []
            run = MODULE["mark_install_scripts"].__globals__["subprocess"].run
            MODULE["mark_install_scripts"].__globals__["subprocess"].run = lambda args, **kw: calls.append((args, kw["env"]))
            try:
                env = {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root), "STEAM_COMPAT_DATA_PATH": str(root / "compatdata/409710")}
                evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_409710.vdf"]
                MODULE["mark_install_scripts"](evaluator, env)
                MODULE["mark_install_scripts"](["/proton", "waitforexitandrun", "/game/Game.exe"], env)
                self.assertEqual(len(calls), 3)
                self.assertEqual(calls[0][0], [str(root / "proton"), "run", "cmd.exe", "/c", "exit", "0"])
                self.assertEqual(calls[0][1], env)
                self.assertEqual(calls[1][0], [str(root / "files/bin-arm64/wineserver"), "-w"])
                self.assertEqual(calls[1][1]["WINEPREFIX"], str(root / "compatdata/409710/pfx"))
                self.assertEqual(calls[1][1].get("DROIDDECK_SEED_SCRIPTS"), None)
                self.assertEqual(calls[2][0][1], str(root))
                self.assertEqual(calls[2][1]["DROIDDECK_SEED_SCRIPTS"], str(script))
                (root / "compatdata/409710/pfx").mkdir(parents=True)
                (root / "compatdata/409710/pfx/system.reg").write_text("")
                calls.clear()
                MODULE["mark_install_scripts"](evaluator, env)
                self.assertEqual([args[0] for args, _ in calls], [MODULE["SEED_REDISTS"]])
            finally:
                MODULE["mark_install_scripts"].__globals__["subprocess"].run = run

    def test_the_install_script_seeder_runs_when_prefix_probe_times_out(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "files/bin-arm64").mkdir(parents=True)
            (root / "files/bin-arm64/wineserver").write_text("")
            (root / "files/bin-arm64/wineserver").chmod(0o755)
            script = root / "legacycompat/evaluatorscript_409710.vdf"
            script.parent.mkdir(parents=True)
            script.write_text("{}")
            calls = []
            run = MODULE["mark_install_scripts"].__globals__["subprocess"].run

            def fake_run(args, **kwargs):
                calls.append((args, kwargs["env"]))
                if len(calls) == 1:
                    raise subprocess.TimeoutExpired(args, 120)

            MODULE["mark_install_scripts"].__globals__["subprocess"].run = fake_run
            try:
                env = {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root), "STEAM_COMPAT_DATA_PATH": str(root / "compatdata/409710")}
                MODULE["mark_install_scripts"]([str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_409710.vdf"], env)
                self.assertEqual(calls[1][0], [str(root / "files/bin-arm64/wineserver"), "-w"])
                self.assertEqual(calls[2][0][0], MODULE["SEED_REDISTS"])
            finally:
                MODULE["mark_install_scripts"].__globals__["subprocess"].run = run

    def test_the_install_script_seeder_skips_failed_wineserver_waits(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            script = root / "legacycompat/evaluatorscript_409710.vdf"
            script.parent.mkdir(parents=True)
            script.write_text("{}")
            env = {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root), "STEAM_COMPAT_DATA_PATH": str(root / "compatdata/409710")}
            evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_409710.vdf"]
            wineserver = str(root / "files/bin-arm64/wineserver")
            run = MODULE["mark_install_scripts"].__globals__["subprocess"].run
            for failure in (subprocess.TimeoutExpired([wineserver, "-w"], 120), OSError("cannot start"),
                            subprocess.CalledProcessError(1, [wineserver, "-w"])):
                with self.subTest(failure=type(failure).__name__):
                    calls = []

                    def fake_run(args, **kwargs):
                        calls.append((args, kwargs))
                        if len(calls) == 2:
                            self.assertTrue(kwargs["check"])
                            raise failure

                    MODULE["mark_install_scripts"].__globals__["subprocess"].run = fake_run
                    try:
                        self.assertEqual(MODULE["mark_install_scripts"](evaluator, env), [str(script)])
                        self.assertEqual(len(calls), 2)
                        self.assertEqual(calls[1][0], [wineserver, "-w"])
                        self.assertEqual(calls[1][1]["env"]["WINEPREFIX"], str(root / "compatdata/409710/pfx"))
                    finally:
                        MODULE["mark_install_scripts"].__globals__["subprocess"].run = run

    def run_install_marker(self, root, env):
        script = root / "legacycompat/evaluatorscript_409710.vdf"
        script.parent.mkdir(parents=True, exist_ok=True)
        script.write_text("{}")
        calls = []
        module = MODULE["mark_install_scripts"].__globals__["subprocess"]
        run = module.run
        module.run = lambda args, **kw: calls.append((args, kw["env"]))
        try:
            evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_409710.vdf"]
            self.assertEqual(MODULE["mark_install_scripts"](evaluator, env), [str(script)])
        finally:
            module.run = run
        return calls

    def test_the_install_script_wait_finds_wineserver_in_files_bin(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "files/bin").mkdir(parents=True)
            (root / "files/bin/wineserver").write_text("")
            (root / "files/bin/wineserver").chmod(0o755)
            calls = self.run_install_marker(root, {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root),
                                                   "STEAM_COMPAT_DATA_PATH": str(root / "compatdata/409710")})
            self.assertEqual(calls[1][0], [str(root / "files/bin/wineserver"), "-w"])
            self.assertEqual(calls[2][0][0], MODULE["SEED_REDISTS"])

    def test_the_install_script_seeder_skips_the_probe_without_compat_data(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            calls = self.run_install_marker(root, {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root)})
            self.assertEqual([args[0] for args, _ in calls], [MODULE["SEED_REDISTS"]])

    def test_the_install_script_seeder_checks_only_the_selected_template(self):
        for machine in ("aarch64", "x86_64"):
            for setting in (None, "1", "0", ""):
                for arm64_bin in (False, True):
                    for template in ("default_pfx", "default_pfx_arm64"):
                        with self.subTest(machine=machine, setting=setting, arm64_bin=arm64_bin, template=template):
                            with tempfile.TemporaryDirectory() as tmp:
                                root = Path(tmp)
                                if arm64_bin:
                                    (root / "files/bin-arm64").mkdir(parents=True)
                                reg = root / "files/share" / template / "system.reg"
                                reg.parent.mkdir(parents=True)
                                reg.write_text("")
                                env = {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root),
                                       "STEAM_COMPAT_DATA_PATH": str(root / "compatdata/409710")}
                                if setting is not None:
                                    env["PROTON_USE_ARM64"] = setting
                                before = dict(env)
                                with patch("platform.machine", return_value=machine):
                                    calls = self.run_install_marker(root, env)
                                selected = "default_pfx_arm64" if machine == "aarch64" and arm64_bin and setting in (None, "1") else "default_pfx"
                                expected = [MODULE["SEED_REDISTS"]]
                                if template != selected:
                                    expected = [str(root / "proton"), str(root / ("files/bin-arm64/wineserver")), *expected]
                                self.assertEqual([args[0] for args, _ in calls], expected)
                                self.assertEqual(env, before)

    SCRIPT = ('"evaluatorscript" { "0" { "appid" "228980" "compat_installscript" { "run process" { '
              '"x64 14.28.29334.0" { "hasrunkey" "HKEY_LOCAL_MACHINE\\\\Software\\\\Valve\\\\Steam\\\\Apps\\\\CommonRedist\\\\vcredist\\\\2019" '
              '"process 1" "%INSTALLDIR%\\\\x64.cmd" "requirement_os" { "Is64BitWindows" "1" } } '
              '"Setup" { "process 1" "%INSTALLDIR%\\\\setup.exe" } } } } }')
    REDIST = "[Software\\\\Wow6432Node\\\\Valve\\\\Steam\\\\Apps\\\\CommonRedist\\\\vcredist\\\\2019] 1\n\"x64 14.28.29334.0\"=dword:00000001\n"
    SETUP = "[Software\\\\Valve\\\\Steam\\\\Apps\\\\228980] 1\n\"Setup\"=dword:00000001\n"

    def test_install_script_run_keys_default_to_the_app_key(self):
        keys = MODULE["run_keys"](MODULE["read_vdf"](self.SCRIPT))
        self.assertEqual(keys, {
            ("hkey_local_machine\\software\\valve\\steam\\apps\\commonredist\\vcredist\\2019", "x64 14.28.29334.0", 1),
            ("hkey_local_machine\\software\\valve\\steam\\apps\\228980", "setup", 1),
        })
        with_minimum = self.SCRIPT.replace('"Setup" { "process 1"', '"Setup" { "MinimumHasRunValue" "3" "process 1"')
        self.assertIn(("hkey_local_machine\\software\\valve\\steam\\apps\\228980", "setup", 3),
                      MODULE["run_keys"](MODULE["read_vdf"](with_minimum)))
        with self.assertRaises(ValueError):
            MODULE["read_vdf"]('"a" { "b" }')

    def test_install_scripts_count_as_done_only_when_recorded_and_still_marked(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "evaluatorscript_1.vdf"
            script.write_text(self.SCRIPT)
            prefix = Path(tmp) / "compat/pfx"
            env = {"STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            done = MODULE["install_scripts_done"]
            self.assertFalse(done([str(script)], env))
            prefix.mkdir(parents=True)
            MODULE["record_install_scripts"](MODULE["scripts_digest"]([str(script)]), env)
            self.assertFalse(done([str(script)], env))
            (prefix / "system.reg").write_text(self.REDIST)
            self.assertFalse(done([str(script)], env))
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP)
            self.assertTrue(done([str(script)], env))
            # Steam rewrote the file: only marked "run process" entries, so its evaluator would run nothing either
            script.write_text(self.SCRIPT.replace("x64.cmd", "x64-update.cmd"))
            self.assertTrue(done([str(script)], env))
            script.write_text(self.SCRIPT.replace('"Setup"', '"Setup 2"'))
            self.assertFalse(done([str(script)], env))
            script.write_text('"InstallScript" { "Registry" { "HKEY_LOCAL_MACHINE\\\\Software\\\\Game" { "string" { "Path" "%INSTALLDIR%" } } } }')
            MODULE["record_install_scripts"](MODULE["scripts_digest"]([str(script)]), env)
            self.assertFalse(done([str(script)], env))

    def test_marked_run_process_scripts_count_as_done_without_a_record(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "evaluatorscript_291550.vdf"
            script.write_text(self.SCRIPT.replace('"0" { "appid" "228980"',
                                                  '"0" { "appid" "228980" "mode" "1" "language" "english" '
                                                  '"install_path" "/root/x" "SteamID" "7656"'))
            prefix = Path(tmp) / "compat/pfx"
            prefix.mkdir(parents=True)
            env = {"STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            done = MODULE["install_scripts_done"]
            (prefix / "system.reg").write_text(self.REDIST)
            self.assertFalse(done([str(script)], env))
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP)
            self.assertTrue(done([str(script)], env))
            (prefix / MODULE["INSTALL_STAMP"]).write_text("an older digest\n")
            self.assertTrue(done([str(script)], env))
            script.write_text(self.SCRIPT.replace('"run process" {',
                                                  '"registry" { "HKEY_LOCAL_MACHINE\\\\Software\\\\Game" { "string" { "Path" "x" } } } "run process" {'))
            self.assertFalse(done([str(script)], env))

    def test_installers_steam_still_runs_are_named(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "evaluatorscript_1.vdf"
            script.write_text(self.SCRIPT.replace(
                '"Setup" { "process 1" "%INSTALLDIR%\\\\setup.exe"',
                '"Setup" { "MinimumHasRunValue" "2" "process 1" "%INSTALLDIR%\\\\redist\\\\setup.exe" "command 1" "/quiet"'))
            prefix = Path(tmp) / "compat/pfx"
            prefix.mkdir(parents=True)
            env = {"STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            proton = Path(tmp) / "tool/proton"
            template = proton.parent / "files/share/default_pfx/system.reg"
            template.parent.mkdir(parents=True)

            def pending(scripts, env):
                return MODULE["pending_installers"](scripts, env, str(proton))

            self.assertEqual(pending([str(script)], env), ["x64 14.28.29334.0 (x64.cmd)", "Setup (setup.exe /quiet)"])
            template.write_text(self.REDIST + self.SETUP)
            self.assertEqual(pending([str(script)], env), ["Setup (setup.exe /quiet)"])
            (prefix / "system.reg").write_text(self.SETUP)
            self.assertEqual(pending([str(script)], env), ["x64 14.28.29334.0 (x64.cmd)", "Setup (setup.exe /quiet)"])
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP.replace("dword:00000001", "dword:00000002"))
            self.assertEqual(pending([str(script)], env), [])
            script.write_text('"a" { "b" }')
            self.assertEqual(pending([str(script), str(script) + ".gone"], env), [])

    def test_install_scripts_need_their_dword_guards_satisfied(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "evaluatorscript_1.vdf"
            script.write_text(self.SCRIPT)
            prefix = Path(tmp) / "compat/pfx"
            prefix.mkdir(parents=True)
            env = {"STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            done = MODULE["install_scripts_done"]
            MODULE["record_install_scripts"](MODULE["scripts_digest"]([str(script)]), env)
            # a guard DWORD of 0 means Steam still runs the process, recorded or not
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP.replace("dword:00000001", "dword:00000000"))
            self.assertFalse(done([str(script)], env))
            (prefix / MODULE["INSTALL_STAMP"]).unlink()
            self.assertFalse(done([str(script)], env))
            # a value that is not a DWORD does not count either
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP.replace("dword:00000001", '"1"'))
            self.assertFalse(done([str(script)], env))
            # MinimumHasRunValue: below it the process runs again, at or above it the scripts are done
            script.write_text(self.SCRIPT.replace('"Setup" { "process 1"', '"Setup" { "MinimumHasRunValue" "2" "process 1"'))
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP)
            self.assertFalse(done([str(script)], env))
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP.replace("dword:00000001", "dword:00000002"))
            self.assertTrue(done([str(script)], env))

    def test_the_evaluator_is_skipped_once_it_finished_the_same_scripts(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "legacycompat").mkdir()
            evaluator = root / "legacycompat/iscriptevaluator.exe"
            evaluator.write_bytes(b"evaluator")
            script = root / "legacycompat/evaluatorscript_1.vdf"
            prefix = root / "compatdata/1/pfx"
            prefix.mkdir(parents=True)
            (prefix / "system.reg").write_text(self.REDIST + self.SETUP)
            runs = root / "runs"
            proton = root / "proton"
            proton.write_text("#!/bin/sh\necho run >> %s\nexit ${EXIT_CODE:-0}\n" % shlex.quote(str(runs)))
            proton.chmod(0o755)

            # a registry action besides the marked runs: Steam's evaluator has work to do, so it runs once
            with_registry = self.SCRIPT.replace(
                '"run process" {', '"registry" { "HKEY_LOCAL_MACHINE\\\\Software\\\\Game" { "string" { "Path" "x" } } } "run process" {')

            def evaluate(exit_code="0", text=None):
                script.write_text(text or (with_registry if exit_code != "changed" else with_registry.replace("setup.exe", "setup-update.exe")))
                env = dict(os.environ, HOME=tmp, STEAM_COMPAT_CLIENT_INSTALL_PATH=str(root),
                           STEAM_COMPAT_DATA_PATH=str(prefix.parent), EXIT_CODE="0" if exit_code == "changed" else exit_code)
                result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(proton), "run",
                                         str(evaluator), "legacycompat\\evaluatorscript_1.vdf"],
                                        env=env, text=True, capture_output=True)
                return result.returncode, len(runs.read_text().splitlines()) if runs.exists() else 0

            self.assertEqual(evaluate("3"), (3, 1))
            self.assertFalse((prefix / ".droiddeck-install-scripts").exists())
            self.assertEqual(evaluate(), (0, 2))
            self.assertEqual(evaluate(), (0, 2))
            self.assertEqual(evaluate("changed"), (0, 3))
            # only marked "run process" entries, all set: skipped even though the file differs from the recorded one
            self.assertEqual(evaluate(text=self.SCRIPT.replace("x64.cmd", "x64-update.cmd")), (0, 3))

    EA_SCRIPT = (
        '"evaluatorscript" { "0" { "appid" "1328660" "install_path" "%s" "installscript" { "Run Process" { '
        '"EADesktopSetup" { '
        '"process 1" "%%INSTALLDIR%%\\\\__Installer\\\\Origin\\\\redist\\\\internal\\\\EAappInstaller.exe" '
        '"command 1" "EAX_LAUNCH_CLIENT=0 IGNORE_INSTALLED=1" '
        '"HasRunStringKey" "HKEY_LOCAL_MACHINE\\\\SOFTWARE\\\\Electronic Arts\\\\EA Desktop\\\\InstallSuccessful" '
        '"HasRunStringValue" "true" '
        '"RunType" "1" } '
        '"Windows6.1-KB2670838-x64.msu" { '
        '"process 1" "%%INSTALLDIR%%\\\\__Installer\\\\patch.msu" '
        '"command 1" "/quiet" } } } } }'
    )

    def ea_game(self, root, manifest=True, offer=True):
        folder = Path(root) / "steamapps/common/Need for Speed Heat"
        (folder / "NeedForSpeedHeat.exe").parent.mkdir(parents=True, exist_ok=True)
        (folder / "NeedForSpeedHeat.exe").write_bytes(b"MZ")
        if manifest:
            xml = folder / "__Installer/installerdata.xml"
            xml.parent.mkdir(parents=True, exist_ok=True)
            xml.write_text(
                '<DiPManifest version="4.0"><contentIDs><contentID>196394</contentID></contentIDs>'
                '<gameTitles><gameTitle locale="en_US">Need for Speed Heat</gameTitle></gameTitles>'
                '<runtime><launcher><filePath>[HKEY_LOCAL_MACHINE\\SOFTWARE\\EA\\Install Dir]NeedForSpeedHeat.exe</filePath>'
                '<parameters></parameters><trial>0</trial></launcher></runtime></DiPManifest>'
            )
        if offer:
            loc = folder / "__Installer/LOC/Origin.OFR.50.0003711.dat"
            loc.parent.mkdir(parents=True, exist_ok=True)
            loc.write_bytes(b"offer")
        return folder

    EA_KEYS = ("EADesktopSetup", "Windows6.1-KB2670838-x64.msu")

    def test_install_script_string_guards_do_not_count_as_run(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "evaluatorscript_1328660.vdf"
            script.write_text(self.EA_SCRIPT % tmp)
            app = "hkey_local_machine\\software\\valve\\steam\\apps\\1328660"
            self.assertEqual(MODULE["run_keys"](MODULE["read_vdf"](script.read_text())), {(app, name.lower(), 1) for name in self.EA_KEYS})
            prefix = Path(tmp) / "compat/pfx"
            prefix.mkdir(parents=True)
            env = {"STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            done = MODULE["install_scripts_done"]
            string = '[Software\\\\Electronic Arts\\\\EA Desktop] 1\n"InstallSuccessful"="true"\n\n'
            section = '[Software\\\\Wow6432Node\\\\Valve\\\\Steam\\\\Apps\\\\1328660] 1\n'
            (prefix / "system.reg").write_text(string + section + '"%s"=dword:00000001\n' % self.EA_KEYS[1])
            self.assertFalse(done([str(script)], env))
            self.assertEqual(MODULE["pending_installers"]([str(script)], env, "/x/proton"),
                             ["EADesktopSetup (EAappInstaller.exe EAX_LAUNCH_CLIENT=0 IGNORE_INSTALLED=1)"])
            (prefix / "system.reg").write_text(section + "".join('"%s"=dword:00000001\n' % name for name in self.EA_KEYS))
            self.assertTrue(done([str(script)], env))

    def test_installers_with_a_satisfied_string_guard_get_the_mark_steam_reads(self):
        script_text = self.EA_SCRIPT.replace("EAappInstaller.exe", "vendor.exe").replace("Electronic Arts", "Vendor")
        for value, marked in (("True", True), ("false", False), (None, False)):
            with self.subTest(value=value), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                script = root / "legacycompat/evaluatorscript_1328660.vdf"
                script.parent.mkdir(parents=True)
                script.write_text(script_text % "Z:")
                prefix = root / "compatdata/1328660/pfx"
                prefix.mkdir(parents=True)
                reg = prefix / "system.reg"
                section = '[Software\\\\Wow6432Node\\\\Vendor\\\\EA Desktop] 1\n'
                reg.write_text("WINE REGISTRY Version 2\n\n" + section + ('"InstallSuccessful"="%s"\n' % value if value else ""))
                before = reg.read_text()
                env = {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root), "STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
                evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_1328660.vdf"]
                with patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run"):
                    MODULE["mark_install_scripts"](evaluator, env)
                    first = reg.read_text()
                    MODULE["mark_install_scripts"](evaluator, env)
                self.assertEqual(reg.read_text(), first)
                self.assertEqual(first.count('"EADesktopSetup"=dword:00000001'), 2 if marked else 0)
                self.assertNotIn("KB2670838", first)
                if not marked:
                    self.assertEqual(first, before)

    def test_vendor_marks_stay_when_ea_markers_are_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp)
            reg = prefix / "system.reg"
            reg.write_text("WINE REGISTRY Version 2\n")
            apps = "HKEY_LOCAL_MACHINE\\Software\\Valve\\Steam\\Apps\\1"
            self.assertTrue(MODULE["seed_ea_install_guards"](prefix, [(apps, "EA", 1)]))
            self.assertTrue(MODULE["seed_install_guards"](prefix, lambda values: [(apps, "Vendor", 1)]))
            self.assertTrue(MODULE["drop_ea_install_guards"](prefix))
            text = reg.read_text()
            self.assertEqual((text.count('"Vendor"=dword:00000001'), text.count('"EA"=')), (2, 0))

    def test_strings_droiddeck_wrote_are_not_proof_that_an_installer_ran(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp)
            (prefix / "system.reg").write_text("WINE REGISTRY Version 2\n")
            parsed = [MODULE["read_vdf"](self.EA_SCRIPT % "Z:")]
            seen = lambda: MODULE["registry_values"](prefix / "system.reg")
            self.assertTrue(MODULE["seed_ea_install_guards"](prefix, [
                ("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]))
            self.assertEqual(MODULE["string_marked_guards"](parsed, seen(), MODULE["seeded_ea_guards"](prefix)), [])
            MODULE["forget_ea_guards"](prefix)
            self.assertFalse(MODULE["has_ea_client"](prefix))
            self.assertEqual(MODULE["string_marked_guards"](parsed, seen()), [])
            client = prefix / "drive_c/Program Files/Electronic Arts/EA Desktop/13.1/EA Desktop/EADesktop.exe"
            client.parent.mkdir(parents=True)
            client.touch()
            self.assertTrue(MODULE["has_ea_client"](prefix))
            self.assertEqual(len(MODULE["string_marked_guards"](parsed, seen(), ea_client=True)), 1)

    def test_a_string_does_not_raise_a_mark_below_the_required_value(self):
        script = self.EA_SCRIPT.replace("EAappInstaller.exe", "vendor.exe").replace("Electronic Arts", "Vendor") % "Z:"
        parsed = [MODULE["read_vdf"](script)]
        key, name, wanted = MODULE["_entry_string_guards"](next(MODULE["run_entries"](parsed[0]))[1])[0]
        guard = next(MODULE["run_entries"](parsed[0]))[2]
        view = lambda path, value: (MODULE["guard_views"](path)[-1].lower(), value.lower())
        values = {view(key, name): wanted}
        self.assertEqual(MODULE["string_marked_guards"](parsed, values), [guard])
        values[view(*guard[:2])] = guard[2] - 1
        self.assertEqual(MODULE["string_marked_guards"](parsed, values), [])

    def test_a_mark_outside_a_dword_is_not_written(self):
        with tempfile.TemporaryDirectory() as tmp:
            reg = Path(tmp) / "system.reg"
            reg.write_text("WINE REGISTRY Version 2\n")
            before = reg.read_text()
            for minimum in (-5, 0x100000000):
                self.assertFalse(MODULE["seed_install_guards"](tmp, lambda values: [("HKEY_LOCAL_MACHINE\\Software\\A", "B", minimum)]))
            self.assertEqual(reg.read_text(), before)
            self.assertTrue(MODULE["seed_install_guards"](tmp, lambda values: [("HKEY_LOCAL_MACHINE\\Software\\A", "B", 0xFFFFFFFF)]))
            self.assertIn('"B"=dword:ffffffff', reg.read_text())

    def test_ea_install_script_is_seeded_for_supported_signed_in_steam_ea_title(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = self.ea_game(root)
            script = root / "legacycompat/evaluatorscript_1328660.vdf"
            script.parent.mkdir(parents=True)
            win_folder = ("Z:" + str(folder).replace("/", "\\")).replace("\\", "\\\\")
            script.write_text(self.EA_SCRIPT % win_folder)
            prefix = root / "compatdata/1328660/pfx"
            prefix.mkdir(parents=True)
            reg = prefix / "system.reg"
            reg.write_text('WINE REGISTRY Version 2\n\n[Software\\\\Valve\\\\Steam\\\\Apps\\\\1328660] 1\n"Windows6.1-KB2670838-x64.msu"=dword:00000001\n')
            os.utime(reg, (1_700_000_000, 1_700_000_000))
            launch_dir = root / "session"
            env = {
                "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root),
                "STEAM_COMPAT_DATA_PATH": str(prefix.parent),
                "DD_LAUNCH_DIR": str(launch_dir),
            }
            store = MODULE["load_store_launch"]()
            asked = []
            store["ask"] = lambda channel, req, timeout=5.0: asked.append((channel, req)) or {"ok": True, "signedIn": True}
            evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_1328660.vdf"]
            with patch.dict(MODULE["mark_install_scripts"].__globals__, {"load_store_launch": lambda: store}), \
                 patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run"):
                scripts = MODULE["mark_install_scripts"](evaluator, env)
            self.assertEqual(scripts, [str(script)])
            self.assertEqual(asked, [(launch_dir / "stores", {"op": "ea-signed-in"})])
            text = reg.read_text()
            self.assertIn('[SOFTWARE\\\\Electronic Arts\\\\EA Desktop]', text)
            self.assertIn('[Software\\\\Wow6432Node\\\\Electronic Arts\\\\EA Desktop]', text)
            self.assertEqual(text.count('"InstallSuccessful"="true"'), 2)
            self.assertEqual(text.count('"EADesktopSetup"=dword:00000001'), 2)
            self.assertEqual(int(reg.stat().st_mtime), 1_700_000_000)
            self.assertTrue(MODULE["install_scripts_done"](scripts, env))
            self.assertFalse(MODULE["seed_ea_install_guards"](prefix, [
                ("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true"),
            ]))
            self.assertEqual(reg.read_text(), text)

    def test_the_ea_app_is_offered_again_once_ea_names_no_program(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = root / "steamapps/common/Older"
            (folder / "__Installer/LOC").mkdir(parents=True)
            (folder / "Older.exe").write_bytes(b"MZ")
            (folder / "__Installer/LOC/OFB-EAST12345.dat").write_bytes(b"")
            (folder / "__Installer/installerdata.xml").write_text(
                '<game gameVersion="1.0" manifestVersion="2.1"><contentIDs><contentID>1</contentID></contentIDs></game>')
            script = root / "legacycompat/evaluatorscript_1328660.vdf"
            script.parent.mkdir(parents=True)
            script.write_text(self.EA_SCRIPT % ("Z:" + str(folder).replace("/", "\\")).replace("\\", "\\\\"))
            prefix = root / "compatdata/1328660/pfx"
            prefix.mkdir(parents=True)
            reg = prefix / "system.reg"
            reg.write_text("WINE REGISTRY Version 2\n")
            env = {"STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root), "STEAM_COMPAT_DATA_PATH": str(prefix.parent),
                   "DD_LAUNCH_DIR": str(root / "session")}
            store = MODULE["load_store_launch"]()
            launcher = {"ok": True, "path": "Older.exe"}
            ask = lambda channel, request, timeout=5.0: {"ok": True, "signedIn": True} if request["op"] == "ea-signed-in" else launcher
            store["steam_ea_manifest"].__globals__["ask"] = ask
            store["ask"] = ask
            evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_1328660.vdf"]
            with patch.dict(MODULE["mark_install_scripts"].__globals__, {"load_store_launch": lambda: store}), \
                 patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run"):
                for launcher, seeded in (({"ok": True, "path": "Older.exe"}, True), (None, True), ({"ok": False, "reason": "no-launcher"}, False)):
                    with self.subTest(launcher=launcher):
                        MODULE["mark_install_scripts"](evaluator, env)
                        self.assertEqual(seeded, '"InstallSuccessful"="true"' in reg.read_text())
                        self.assertEqual(seeded, (prefix / MODULE["EA_GUARDS"]).exists())

    def test_an_older_ea_title_skips_the_ea_app_only_with_a_program_from_ea(self):
        path = "[HKEY_LOCAL_MACHINE\\SOFTWARE\\EA\\Install Dir]Older.exe"
        cases = (
            (True, {"ok": True, "path": path}, "new", True),
            (True, {"ok": True, "path": path}, "unwritable", False),
            (True, {"ok": True, "path": "Other.exe"}, "new", False),
            (True, {"ok": False, "reason": "no-launcher"}, "new", False),
            (True, None, "new", False),
            (False, {"ok": True, "path": path}, "new", False),
        )
        for signed_in, launcher, data, expected in cases:
            with self.subTest(signed_in=signed_in, launcher=launcher, data=data), tempfile.TemporaryDirectory() as tmp:
                compat_data = Path(tmp) / data
                if data == "unwritable":
                    compat_data.write_bytes(b"")
                folder = Path(tmp) / "steamapps/common/Older"
                (folder / "__Installer/LOC").mkdir(parents=True)
                (folder / "Older.exe").write_bytes(b"MZ")
                (folder / "__Installer/LOC/OFB-EAST12345.dat").write_bytes(b"")
                (folder / "__Installer/installerdata.xml").write_text(
                    '<game gameVersion="1.0" manifestVersion="2.1"><contentIDs><contentID>1</contentID></contentIDs></game>')
                store = MODULE["load_store_launch"]()
                asked = []

                def ask(channel, request, timeout=5.0):
                    asked.append(request["op"])
                    return {"ok": True, "signedIn": signed_in} if request["op"] == "ea-signed-in" else launcher

                store["steam_ea_manifest"].__globals__["ask"] = ask
                store["ask"] = ask
                env = {"STEAM_COMPAT_DATA_PATH": str(compat_data), "DD_LAUNCH_DIR": tmp, "STEAM_COMPAT_INSTALL_PATH": str(folder)}
                with patch.dict(MODULE["can_skip_ea_install_script"].__globals__, {"load_store_launch": lambda: store}):
                    self.assertIs(expected, MODULE["can_skip_ea_install_script"](env))
                self.assertEqual(["ea-signed-in"] + ["ea-launcher"] * signed_in, asked)

    def test_a_kept_ea_program_neither_grants_nor_withdraws_the_install_skip(self):
        def refuse(*args, **kwargs):
            raise OSError(errno.EACCES, "refused")

        for launcher, expected in ((None, None), ({"ok": False, "reason": "failed"}, None), ({"ok": False, "reason": "no-launcher"}, False)):
            with self.subTest(launcher=launcher), tempfile.TemporaryDirectory() as tmp:
                folder = Path(tmp) / "steamapps/common/Older"
                (folder / "__Installer/LOC").mkdir(parents=True)
                (folder / "Older.exe").write_bytes(b"MZ")
                (folder / "__Installer/LOC/OFB-EAST12345.dat").write_bytes(b"")
                (folder / "__Installer/installerdata.xml").write_text(
                    '<game gameVersion="1.0" manifestVersion="2.1"><contentIDs><contentID>1</contentID></contentIDs></game>')
                store = MODULE["load_store_launch"]()
                (Path(tmp) / store["STEAM_EA_LISTED"]).write_text(
                    json.dumps({"offers": ["OFB-EAST:12345"], "launcher": {"ok": True, "path": "Older.exe"}}))
                ask = lambda channel, request, timeout=5.0: {"ok": True, "signedIn": True} if request["op"] == "ea-signed-in" else launcher
                store["steam_ea_manifest"].__globals__["ask"] = ask
                store["ask"] = ask
                env = {"STEAM_COMPAT_DATA_PATH": tmp, "DD_LAUNCH_DIR": tmp, "STEAM_COMPAT_INSTALL_PATH": str(folder)}
                with patch.dict(MODULE["can_skip_ea_install_script"].__globals__, {"load_store_launch": lambda: store}), \
                     patch.object(Path, "unlink", refuse):
                    self.assertIs(expected, MODULE["can_skip_ea_install_script"](env))

    def test_a_failed_read_of_the_ea_program_leaves_the_install_script_alone(self):
        def fail(*args):
            raise OSError(errno.EIO, "read failed")

        with tempfile.TemporaryDirectory() as tmp:
            store = {
                "STEAM_EA_CLIENT": "EA/launcher.exe",
                "ea_manifest": lambda folder: {"exe": None, "launcher": False, "contentIds": ["1"]},
                "steam_ea_offers": lambda folder: ["OFB-EAST:12345"],
                "steam_ea_manifest": fail,
                "ask": lambda channel, request, timeout: {"signedIn": True},
            }
            env = {"STEAM_COMPAT_DATA_PATH": tmp, "DD_LAUNCH_DIR": tmp, "STEAM_COMPAT_INSTALL_PATH": tmp}
            with patch.dict(MODULE["can_skip_ea_install_script"].__globals__, {"load_store_launch": lambda: store}):
                self.assertIsNone(MODULE["can_skip_ea_install_script"](env))
            store = MODULE["load_store_launch"]()
            with patch.object(Path, "exists", fail):
                self.assertIsNone(store["find_case"](tmp, "Older.exe"))

    def test_ea_install_script_initializes_new_prefix_without_touching_default_pfx(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            folder = self.ea_game(root)
            (root / "files/bin-arm64").mkdir(parents=True)
            (root / "files/bin-arm64/wineserver").write_text("")
            (root / "files/bin-arm64/wineserver").chmod(0o755)
            default_reg = root / "files/share/default_pfx_arm64/system.reg"
            default_reg.parent.mkdir(parents=True)
            default_reg.write_text("WINE REGISTRY Version 2\n")
            script = root / "legacycompat/evaluatorscript_1328660.vdf"
            script.parent.mkdir(parents=True)
            win_folder = ("Z:" + str(folder).replace("/", "\\")).replace("\\", "\\\\")
            script.write_text(self.EA_SCRIPT % win_folder)
            compat = root / "compatdata/1328660"
            env = {
                "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root),
                "STEAM_COMPAT_DATA_PATH": str(compat),
                "STEAM_COMPAT_INSTALL_PATH": str(folder),
                "DD_LAUNCH_DIR": str(root / "session"),
            }
            store = MODULE["load_store_launch"]()
            store["ask"] = lambda channel, req, timeout=5.0: {"ok": True, "signedIn": True}
            calls = []

            def fake_run(args, **kw):
                calls.append(args)
                if args[:3] == [str(root / "proton"), "run", "cmd.exe"]:
                    (compat / "pfx").mkdir(parents=True, exist_ok=True)
                    (compat / "pfx/system.reg").write_text(default_reg.read_text())

            evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_1328660.vdf"]
            with patch("platform.machine", return_value="aarch64"), \
                 patch.dict(MODULE["mark_install_scripts"].__globals__, {"load_store_launch": lambda: store}), \
                 patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run", side_effect=fake_run):
                MODULE["mark_install_scripts"](evaluator, env)
            self.assertEqual([c[0] for c in calls], [str(root / "proton"), str(root / "files/bin-arm64/wineserver"), MODULE["SEED_REDISTS"]])
            self.assertIn('"InstallSuccessful"="true"', (compat / "pfx/system.reg").read_text())
            self.assertNotIn("InstallSuccessful", default_reg.read_text())

    def test_ea_install_script_is_left_alone_when_signed_out_unsupported_or_client_installed(self):
        for case in ("signed_out", "no_manifest", "no_offer", "client_installed"):
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                folder = self.ea_game(root, manifest=case != "no_manifest", offer=case != "no_offer")
                script = root / "legacycompat/evaluatorscript_1328660.vdf"
                script.parent.mkdir(parents=True)
                script.write_text(self.EA_SCRIPT % str(folder))
                prefix = root / "compatdata/1328660/pfx"
                prefix.mkdir(parents=True)
                reg = prefix / "system.reg"
                reg.write_text('WINE REGISTRY Version 2\n')
                store = MODULE["load_store_launch"]()
                if case == "client_installed":
                    client = prefix / store["STEAM_EA_CLIENT"]
                    client.parent.mkdir(parents=True)
                    client.write_bytes(b"MZ")
                store["ask"] = lambda channel, req, timeout=5.0: {"ok": True, "signedIn": case != "signed_out"}
                env = {
                    "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root),
                    "STEAM_COMPAT_DATA_PATH": str(prefix.parent),
                    "STEAM_COMPAT_INSTALL_PATH": str(folder),
                    "DD_LAUNCH_DIR": str(root / "session"),
                }
                evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_1328660.vdf"]
                with patch.dict(MODULE["mark_install_scripts"].__globals__, {"load_store_launch": lambda: store}), \
                     patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run"):
                    scripts = MODULE["mark_install_scripts"](evaluator, env)
                self.assertNotIn("InstallSuccessful", reg.read_text())
                self.assertFalse(MODULE["install_scripts_done"](scripts, env))

    def test_ea_install_script_is_offered_again_after_signing_out(self):
        rewritten = (
            'WINE REGISTRY Version 2\r\n\r\n[Software\\\\Electronic Arts\\\\EA Desktop] 2\r\n#time=1\r\n'
            '"InstallSuccessful"="true"\r\n"Kept"="caf\\xe9"\r\n\r\n'
            '[Software\\\\Wow6432Node\\\\Electronic Arts\\\\EA Desktop] 2\r\n"InstallSuccessful"="true"\r\n\r\n'
            '[Software\\\\Electronic Arts\\\\Origin] 2\r\n"InstallSuccessful"="true"\r\n\r\n'
            '[Software\\\\Valve\\\\Steam\\\\Apps\\\\1328660] 2\r\n"EADesktopSetup"=dword:00000001\r\n\r\n'
            '[Software\\\\Wow6432Node\\\\Valve\\\\Steam\\\\Apps\\\\1328660] 2\r\n"EADesktopSetup"=dword:00000001\r\n'
        ).encode()
        dropped = rewritten.replace(b'"InstallSuccessful"="true"\r\n', b"", 2).replace(b'"EADesktopSetup"=dword:00000001\r\n', b"")
        cases = {
            "signed_out": ({"ok": True, "signedIn": False}, dropped),
            "unsupported": ({"ok": True, "signedIn": True}, dropped),
            "no_answer": (None, rewritten),
            "older_app": ({"ok": False, "reason": "unknown-op"}, rewritten),
            "client_installed": ({"ok": True, "signedIn": False}, rewritten),
            "not_ours": ({"ok": True, "signedIn": False}, rewritten),
        }
        for case, (answer, expected) in cases.items():
            with self.subTest(case=case), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                folder = self.ea_game(root)
                script = root / "legacycompat/evaluatorscript_1328660.vdf"
                script.parent.mkdir(parents=True)
                script.write_text(self.EA_SCRIPT % str(folder))
                prefix = root / "compatdata/1328660/pfx"
                prefix.mkdir(parents=True)
                reg = prefix / "system.reg"
                reg.write_text("WINE REGISTRY Version 2\n")
                store = MODULE["load_store_launch"]()
                env = {
                    "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(root),
                    "STEAM_COMPAT_DATA_PATH": str(prefix.parent),
                    "STEAM_COMPAT_INSTALL_PATH": str(folder),
                    "DD_LAUNCH_DIR": str(root / "session"),
                }
                evaluator = [str(root / "proton"), "run", str(root / "legacycompat/iscriptevaluator.exe"), "legacycompat\\evaluatorscript_1328660.vdf"]
                with patch.dict(MODULE["mark_install_scripts"].__globals__, {"load_store_launch": lambda: store}), \
                     patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run"):
                    if case != "not_ours":
                        store["ask"] = lambda channel, req, timeout=5.0: {"ok": True, "signedIn": True}
                        MODULE["mark_install_scripts"](evaluator, env)
                        self.assertIn("InstallSuccessful", reg.read_text())
                    reg.write_bytes(rewritten)
                    os.utime(reg, (1_700_000_000, 1_700_000_000))
                    if case == "unsupported":
                        (folder / "__Installer/installerdata.xml").unlink()
                    if case == "client_installed":
                        client = prefix / store["STEAM_EA_CLIENT"]
                        client.parent.mkdir(parents=True)
                        client.write_bytes(b"MZ")
                    store["ask"] = lambda channel, req, timeout=5.0: answer
                    scripts = MODULE["mark_install_scripts"](evaluator, env)
                self.assertEqual(reg.read_bytes(), expected)
                self.assertEqual(int(reg.stat().st_mtime), 1_700_000_000)
                self.assertFalse(MODULE["install_scripts_done"](scripts, env))
                record = prefix / MODULE["EA_GUARDS"]
                self.assertEqual(record.exists(), case in ("no_answer", "older_app"))
                if case == "signed_out":
                    reg.write_bytes(rewritten)
                    with patch.dict(MODULE["mark_install_scripts"].__globals__, {"load_store_launch": lambda: store}), \
                         patch.object(MODULE["mark_install_scripts"].__globals__["subprocess"], "run"):
                        MODULE["mark_install_scripts"](evaluator, env)
                    self.assertEqual(reg.read_bytes(), rewritten)

    def test_a_failed_ea_marker_write_leaves_the_registry_and_the_record_as_they_were(self):
        guards = [("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]
        earlier = json.dumps([["software\\other", "value", "1"]]).encode()
        real_open, real_replace = Path.open, Path.replace
        for before in (None, earlier):
            for failure in ("registry copy", "registry time", "record", "registry swap"):
                with self.subTest(before=before, failure=failure), tempfile.TemporaryDirectory() as tmp:
                    reg = Path(tmp) / "system.reg"
                    reg.write_bytes(b"WINE REGISTRY Version 2\n")
                    os.utime(reg, (1_700_000_000, 1_700_000_000))
                    record = Path(tmp) / MODULE["EA_GUARDS"]
                    if before is not None:
                        record.write_bytes(before)

                    def failing_open(path, mode="r", *args, **kwargs):
                        if failure == "registry copy" and path.name.endswith(".droiddeck-tmp"):
                            real_open(path, "wb").close()
                            raise OSError("disk full")
                        return real_open(path, mode, *args, **kwargs)

                    def failing_replace(path, target):
                        if Path(target) == {"record": record, "registry swap": reg}.get(failure):
                            raise OSError("disk full")
                        return real_replace(path, target)

                    utime = unittest.mock.Mock(side_effect=PermissionError("not the owner")) if failure == "registry time" else os.utime
                    with patch.object(Path, "open", failing_open), patch.object(Path, "replace", failing_replace), \
                         patch.object(os, "utime", utime), contextlib.redirect_stderr(io.StringIO()) as log:
                        self.assertFalse(MODULE["seed_ea_install_guards"](tmp, guards))
                    self.assertIn("markers not written", log.getvalue())
                    self.assertEqual(reg.read_bytes(), b"WINE REGISTRY Version 2\n")
                    self.assertEqual(int(reg.stat().st_mtime), 1_700_000_000)
                    self.assertEqual(record.read_bytes() if record.exists() else None, before)
                    self.assertEqual(list(Path(tmp).glob("*.droiddeck-tmp")), [])

    def test_a_rejected_ea_marker_write_keeps_the_record_a_repair_put_back_meanwhile(self):
        guards = [("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]
        stage = MODULE["stage_registry"]
        repaired = b'WINE REGISTRY Version 2\n\n[Software\\\\New] 1\n"x"="1"\n'
        restored = json.dumps([["software\\other", "value", "1"]]).encode()
        for before in (None, b"[]"):
            with self.subTest(before=before), tempfile.TemporaryDirectory() as tmp:
                reg = Path(tmp) / "system.reg"
                record = Path(tmp) / MODULE["EA_GUARDS"]
                reg.write_bytes(b"WINE REGISTRY Version 2\n")
                if before is not None:
                    record.write_bytes(before)

                def repaired_meanwhile(path, lines):
                    staged = stage(path, lines)
                    reg.write_bytes(repaired)
                    record.write_bytes(restored)
                    return staged

                with patch.dict(MODULE["seed_install_guards"].__globals__, stage_registry=repaired_meanwhile), \
                        contextlib.redirect_stderr(io.StringIO()):
                    self.assertFalse(MODULE["seed_ea_install_guards"](tmp, guards))
                self.assertEqual(repaired, reg.read_bytes())
                self.assertEqual(restored, record.read_bytes())

    def test_removing_ea_markers_keeps_the_record_a_repair_put_back_meanwhile(self):
        marker = ["software\\ea", "installed", "true"]
        restored = json.dumps([marker, ["software\\other", "value", "1"]]).encode()
        repaired = b'WINE REGISTRY Version 2\n\n[Software\\\\EA] 1\n"Installed"="true"\n"x"="1"\n'
        scan = MODULE["registry_value"]
        for found in (False, True):
            with self.subTest(found=found), tempfile.TemporaryDirectory() as tmp:
                reg = Path(tmp) / "system.reg"
                record = Path(tmp) / MODULE["EA_GUARDS"]
                value = b"true" if found else b"false"
                reg.write_bytes(b'WINE REGISTRY Version 2\n\n[Software\\\\EA] 1\n"Installed"="' + value + b'"\n')
                record.write_text(json.dumps([marker]))

                def repaired_meanwhile(line):
                    reg.write_bytes(repaired)
                    record.write_bytes(restored)
                    return scan(line)

                with patch.dict(MODULE["drop_ea_install_guards"].__globals__, registry_value=repaired_meanwhile), \
                        contextlib.redirect_stderr(io.StringIO()):
                    self.assertFalse(MODULE["drop_ea_install_guards"](tmp))
                self.assertEqual(repaired, reg.read_bytes())
                self.assertEqual(restored, record.read_bytes())

    def test_ea_markers_do_not_replace_a_registry_that_was_written_meanwhile(self):
        guards = [("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]
        stage = MODULE["stage_registry"]
        written = b'WINE REGISTRY Version 2\n\n[Software\\\\New] 1\n"x"="1"\n'

        def written_meanwhile(reg, lines):
            staged = stage(reg, lines)
            reg.write_bytes(written)
            return staged

        with tempfile.TemporaryDirectory() as tmp:
            reg = Path(tmp) / "system.reg"
            record = Path(tmp) / MODULE["EA_GUARDS"]
            scope = MODULE["seed_ea_install_guards"].__globals__
            for action in ("seed", "drop"):
                with self.subTest(action=action):
                    reg.write_bytes(b"WINE REGISTRY Version 2\n")
                    if action == "drop":
                        self.assertTrue(MODULE["seed_ea_install_guards"](tmp, guards))
                    before = record.read_bytes() if record.exists() else None
                    with patch.dict(scope, {"stage_registry": written_meanwhile}), contextlib.redirect_stderr(io.StringIO()) as log:
                        done = MODULE["seed_ea_install_guards"](tmp, guards) if action == "seed" else MODULE["drop_ea_install_guards"](tmp)
                    self.assertFalse(done)
                    self.assertIn("registry changed meanwhile", log.getvalue())
                    self.assertEqual(reg.read_bytes(), written)
                    self.assertEqual(record.read_bytes() if record.exists() else None, before)
                    self.assertEqual(list(Path(tmp).glob("*.droiddeck-tmp")), [])

    def test_ea_markers_leave_the_registry_to_a_running_wineserver(self):
        guards = [("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]
        with tempfile.TemporaryDirectory() as tmp:
            pfx = Path(tmp) / "pfx"
            pfx.mkdir()
            reg = pfx / "system.reg"
            reg.write_bytes(b"WINE REGISTRY Version 2\n")
            record = pfx / MODULE["EA_GUARDS"]
            env = {"DD_WINE_SERVER_BASE": str(Path(tmp) / "wine")}
            st = pfx.stat()
            server = Path(tmp) / "wine" / ("server-%x-%x" % (st.st_dev, st.st_ino)) / "socket"
            server.parent.mkdir(parents=True)
            for action in ("seed", "drop"):
                with self.subTest(action=action):
                    edit = (lambda: MODULE["seed_ea_install_guards"](pfx, guards, env)) if action == "seed" else (lambda: MODULE["drop_ea_install_guards"](pfx, env))
                    before = (reg.read_bytes(), record.read_bytes() if record.exists() else None)
                    server.write_text("")
                    with contextlib.redirect_stderr(io.StringIO()) as log:
                        self.assertFalse(edit())
                    self.assertIn("wineserver is running", log.getvalue())
                    self.assertEqual((reg.read_bytes(), record.read_bytes() if record.exists() else None), before)
                    self.assertEqual(list(pfx.glob("*.droiddeck-tmp")), [])
                    server.unlink()
                    self.assertTrue(edit())

    def test_a_left_over_wineserver_socket_does_not_count_as_running(self):
        with tempfile.TemporaryDirectory() as tmp:
            pfx = Path(tmp) / "pfx"
            pfx.mkdir()
            env = {"DD_WINE_SERVER_BASE": str(Path(tmp) / "wine")}
            st = pfx.stat()
            server = Path(tmp) / "wine" / ("server-%x-%x" % (st.st_dev, st.st_ino))
            server.mkdir(parents=True)
            (server / "socket").write_text("")
            (server / "lock").write_text("")
            self.assertFalse(MODULE["_wineserver_running"](pfx, env))
            code = "import fcntl, sys; lock = open(sys.argv[1], 'w'); fcntl.lockf(lock, fcntl.LOCK_EX, 1); print('held', flush=True); sys.stdin.read()"
            with subprocess.Popen([sys.executable, "-c", code, str(server / "lock")], stdin=subprocess.PIPE, stdout=subprocess.PIPE) as holder:
                self.assertEqual(holder.stdout.readline().strip(), b"held")
                self.assertTrue(MODULE["_wineserver_running"](pfx, env))
                holder.stdin.close()
                holder.wait(10)
            self.assertFalse(MODULE["_wineserver_running"](pfx, env))

    def test_ea_marker_swap_waits_for_the_prefix_lock(self):
        guards = [("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]
        with tempfile.TemporaryDirectory() as tmp:
            pfx = Path(tmp) / "pfx"
            pfx.mkdir()
            reg = pfx / "system.reg"
            reg.write_bytes(b"WINE REGISTRY Version 2\n")
            env = {"DD_WINE_SERVER_BASE": str(Path(tmp) / "wine")}
            for edit in (lambda: MODULE["seed_ea_install_guards"](pfx, guards, env), lambda: MODULE["drop_ea_install_guards"](pfx, env)):
                before, done = reg.read_bytes(), []
                lock = MODULE["prefix_lock"](tmp)
                worker = threading.Thread(target=lambda: done.append(edit()))
                try:
                    worker.start()
                    worker.join(0.3)
                    self.assertTrue(worker.is_alive())
                    self.assertEqual(reg.read_bytes(), before)
                finally:
                    os.close(lock)
                    worker.join(10)
                self.assertEqual(done, [True])
                self.assertNotEqual(reg.read_bytes(), before)

    def test_ea_markers_keep_the_rest_of_the_registry_byte_for_byte(self):
        guards = [("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "InstallSuccessful", "true")]
        with tempfile.TemporaryDirectory() as tmp:
            reg = Path(tmp) / "system.reg"
            original = b'WINE REGISTRY Version 2\r\n\n[Software\\\\A] 1\n"x"="\xff\xe9"\n'
            reg.write_bytes(original)
            os.chmod(reg, 0o600)
            os.utime(reg, (1_700_000_000, 1_700_000_000))
            self.assertTrue(MODULE["seed_ea_install_guards"](tmp, guards))
            self.assertTrue(reg.read_bytes().startswith(original))
            self.assertEqual(reg.stat().st_mode & 0o777, 0o600)
            self.assertEqual(int(reg.stat().st_mtime), 1_700_000_000)
            self.assertTrue(MODULE["drop_ea_install_guards"](tmp))
            self.assertNotIn(b"InstallSuccessful", reg.read_bytes())
            self.assertTrue(reg.read_bytes().startswith(original))

    def test_an_ea_marker_record_without_its_markers_is_removed(self):
        entry = json.dumps([["software\\electronic arts\\ea desktop", "installsuccessful", "true"]])
        with tempfile.TemporaryDirectory() as tmp:
            reg = Path(tmp) / "system.reg"
            record = Path(tmp) / MODULE["EA_GUARDS"]
            record.write_text(entry)
            with contextlib.redirect_stderr(io.StringIO()):
                self.assertFalse(MODULE["drop_ea_install_guards"](tmp))
            self.assertEqual(record.read_text(), entry)
            reg.write_bytes(b"WINE REGISTRY Version 2\n")
            os.utime(reg, (1_700_000_000, 1_700_000_000))
            self.assertFalse(MODULE["drop_ea_install_guards"](tmp))
            self.assertFalse(record.exists())
            self.assertEqual(reg.read_bytes(), b"WINE REGISTRY Version 2\n")
            self.assertEqual(int(reg.stat().st_mtime), 1_700_000_000)

    def test_an_ea_marker_record_that_cannot_be_removed_does_not_stop_the_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            record = Path(tmp) / MODULE["EA_GUARDS"]
            record.mkdir()
            with contextlib.redirect_stderr(io.StringIO()) as log:
                MODULE["forget_ea_guards"](tmp)
            self.assertTrue(record.is_dir())
            self.assertIn("EA app install script record not removed", log.getvalue())

    def test_seed_ea_install_guards_combines_duplicate_dword_minima(self):
        for order in ((1, 2), (2, 1)):
            with self.subTest(order=order), tempfile.TemporaryDirectory() as tmp:
                prefix = Path(tmp) / "compat/pfx"
                prefix.mkdir(parents=True)
                reg = prefix / "system.reg"
                reg.write_text("WINE REGISTRY Version 2\n")
                guards = [
                    ("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "Version", order[0]),
                    ("HKEY_LOCAL_MACHINE\\SOFTWARE\\Electronic Arts\\EA Desktop", "Version", order[1]),
                ]
                self.assertTrue(MODULE["seed_ea_install_guards"](str(prefix), guards))
                values = MODULE["registry_values"](reg)
                self.assertEqual(values.get(("software\\electronic arts\\ea desktop", "version")), 2)
                self.assertEqual(values.get(("software\\wow6432node\\electronic arts\\ea desktop", "version")), 2)

    def test_the_mali_bridge_caps_the_vkd3d_feature_level(self):
        bridge = {"DD_VKBRIDGE": "1", "VKD3D_FEATURE_LEVEL": "12_2"}
        self.assertIn("capped", MODULE["bridge_feature_level"](bridge))
        self.assertEqual(bridge["VKD3D_FEATURE_LEVEL"], "12_0")
        for env in ({"DD_VKBRIDGE": "1", "VKD3D_FEATURE_LEVEL": "11_1"}, {"VKD3D_FEATURE_LEVEL": "12_2"}, {"DD_VKBRIDGE": "1"}):
            before = dict(env)
            self.assertIsNone(MODULE["bridge_feature_level"](env))
            self.assertEqual(env, before)

    def test_profile_precedence_and_unset(self):
        env = {"KEEP": "inherited", "REMOVE": "inherited", "CUSTOM": "launch option"}
        config = {"version": 1, "shared": {"CUSTOM": "shared"}, "games": {"42": {"REMOVE": None, "CUSTOM": "game", "EMPTY": ""}}}
        self.assertEqual(MODULE["apply_config"](env, config, "42"), {"KEEP": "inherited", "CUSTOM": "game", "EMPTY": ""})
        self.assertEqual(env["REMOVE"], "inherited")
        self.assertEqual(MODULE["apply_config"](env, config, "43")["CUSTOM"], "shared")

    def test_games_get_their_own_turnip_debug_and_a_game_profile_still_wins(self):
        gpu = MODULE["game_gpu"]
        self.assertEqual(gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "", "KEEP": "1"}), {"KEEP": "1"})
        self.assertEqual(gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "sysmem"}), {"TU_DEBUG": "sysmem"})
        self.assertEqual(gpu({"DROIDDECK_GAME_TU_DEBUG": "nolrz"}), {"TU_DEBUG": "nolrz"})
        self.assertEqual(gpu({"TU_DEBUG": "sysmem"}), {"TU_DEBUG": "sysmem"})
        config = {"version": 1, "games": {"42": {"TU_DEBUG": "sysmem"}}}
        env = gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": ""})
        self.assertEqual(MODULE["apply_config"](env, config, "42")["TU_DEBUG"], "sysmem")
        self.assertNotIn("TU_DEBUG", MODULE["apply_config"](env, config, "43"))
        def applied(config, app_id="42", env=None):
            return MODULE["apply_config"](env or {"TU_DEBUG": "sysmem"}, config, app_id)
        prefixed = "DROIDDECK_GAME_TU_DEBUG"
        config = {"version": 1, "games": {"42": {prefixed: "gmem"}, "43": {prefixed: ""}}}
        self.assertEqual(applied(config)["TU_DEBUG"], "gmem")
        self.assertNotIn("TU_DEBUG", applied(config, "43"))
        self.assertNotIn(prefixed, applied(config))
        shared = {"version": 1, "shared": {prefixed: "gmem"}, "games": {"42": {"TU_DEBUG": "nolrz"}, "43": {"TU_DEBUG": None}}}
        self.assertEqual(applied(shared)["TU_DEBUG"], "nolrz")
        self.assertNotIn("TU_DEBUG", applied(shared, "43"))
        self.assertEqual(applied(shared, "44")["TU_DEBUG"], "gmem")
        self.assertNotIn(prefixed, applied(shared, "44"))
        both = {"version": 1, "games": {"42": {"TU_DEBUG": "sysmem", prefixed: ""}, "43": {"TU_DEBUG": None, prefixed: "gmem"}}}
        self.assertEqual(applied(both)["TU_DEBUG"], "sysmem")
        self.assertNotIn("TU_DEBUG", applied(both, "43", {"TU_DEBUG": "nolrz"}))
        self.assertNotIn(prefixed, applied(both))

    def test_games_run_with_gl_error_checks_unless_the_user_turns_them_off(self):
        gpu = MODULE["game_gpu"]
        session = {"MESA_NO_ERROR": "1", "DROIDDECK_GAME_MESA_NO_ERROR": "", "KEEP": "1"}
        self.assertEqual(gpu(session), {"KEEP": "1"})
        self.assertEqual(gpu(session, True), {"MESA_NO_ERROR": "1", "KEEP": "1"})
        self.assertEqual(gpu({"MESA_NO_ERROR": "1"}), {"MESA_NO_ERROR": "1"})
        self.assertEqual(gpu({"MESA_NO_ERROR": "1", "DROIDDECK_GAME_MESA_NO_ERROR": "1"}), {"MESA_NO_ERROR": "1"})
        both = gpu({"MESA_NO_ERROR": "1", "DROIDDECK_GAME_MESA_NO_ERROR": "", "TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "nolrz"})
        self.assertEqual(both, {"TU_DEBUG": "nolrz"})
        self.assertEqual(gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "", "MESA_NO_ERROR": "1"}),
                         {"MESA_NO_ERROR": "1"})
        config = {"version": 1, "games": {"42": {"MESA_NO_ERROR": "1"}}}
        env = gpu(session)
        self.assertEqual(MODULE["apply_config"](env, config, "42")["MESA_NO_ERROR"], "1")
        self.assertNotIn("MESA_NO_ERROR", MODULE["apply_config"](env, config, "43"))

    def test_a_chromium_app_keeps_the_sessions_turnip_debug(self):
        gpu = MODULE["game_gpu"]
        self.assertEqual(gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "", "KEEP": "1"}, True),
                         {"TU_DEBUG": "sysmem", "KEEP": "1"})
        self.assertEqual(gpu({"TU_DEBUG": "sysmem", "DROIDDECK_GAME_TU_DEBUG": "nolrz"}, True), {"TU_DEBUG": "sysmem"})
        self.assertEqual(gpu({"TU_DEBUG": "sysmem"}, True), {"TU_DEBUG": "sysmem"})

    def test_chromium_files_are_found_four_levels_deep_and_no_further(self):
        chromium = MODULE["chromium_app"]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "app"
            (root / "usr/lib/tool").mkdir(parents=True)
            (root / "usr/lib/tool/libtool.so").write_bytes(b"")
            self.assertFalse(chromium(str(root)))
            for name in ("chrome-sandbox", "chrome_100_percent.pak", "v8_context_snapshot.bin"):
                found = root / "a/b/c" / name
                found.parent.mkdir(parents=True, exist_ok=True)
                found.write_bytes(b"")
                self.assertTrue(chromium(str(root)), name)
                found.unlink()
            deep = root / "a/b/c/d/chrome-sandbox"
            deep.parent.mkdir(parents=True)
            deep.write_bytes(b"")
            self.assertFalse(chromium(str(root)))
            self.assertFalse(chromium(str(Path(tmp) / "missing")))

    def test_chromium_detection_does_not_follow_links_inside_the_app(self):
        chromium = MODULE["chromium_app"]
        with tempfile.TemporaryDirectory() as tmp:
            other = Path(tmp) / "other"
            other.mkdir()
            (other / "chrome-sandbox").write_bytes(b"")
            root = Path(tmp) / "app"
            root.mkdir()
            (root / "linked").symlink_to(other, target_is_directory=True)
            self.assertFalse(chromium(str(root)))
            link = Path(tmp) / "app-link"
            link.symlink_to(other, target_is_directory=True)
            self.assertTrue(chromium(str(link)))

    def test_a_games_wine_sync_choice_also_reaches_its_setup_runs(self):
        env = {"DD_SYNC": "1", "DD_SYNC_FALLBACK": "1", "DD_FSYNC_FIRST": "0", "OTHER": "kept"}
        config = {"version": 1, "games": {"42": {"DD_SYNC": "0", "DD_FSYNC_FIRST": "1", "PROTON_NO_ESYNC": "1", "FEX_TSOENABLED": "1"}}}
        chosen = MODULE["apply_config"](env, MODULE["sync_config"](config, "42"), "42")
        self.assertEqual(chosen, {"DD_SYNC": "0", "DD_SYNC_FALLBACK": "1", "DD_FSYNC_FIRST": "1", "PROTON_NO_ESYNC": "1", "OTHER": "kept"})

    def test_component_profiles_override_general_and_restore_it_for_the_next_game(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            home = root / "home"
            component_dir = home / ".local/share/droiddeck-components"
            base = root / "proton"
            target = base / "files/lib/wine/dxvk/aarch64-windows/d3d11.dll"
            leftover = target.with_name("d3d8.dll")
            component_dir.mkdir(parents=True)
            target.parent.mkdir(parents=True)
            (base / "version").write_text("1 build-1\n")
            general = root / "general.dll"
            game = root / "game.dll"
            general.write_text("general")
            game.write_text("game")
            target.write_text("old")
            leftover.write_text("old")
            digest = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()
            (component_dir / "desired.tsv").write_text(
                "*\tproton\tbuild-1\tdxvk\tfiles/lib/wine/dxvk/aarch64-windows/d3d11.dll\t%s\t%s\n"
                "42\tproton\tbuild-1\tdxvk\tfiles/lib/wine/dxvk/aarch64-windows/d3d11.dll\t%s\t%s\n"
                "42\tproton\tbuild-1\tdxvk\tfiles/lib/wine/dxvk/aarch64-windows/d3d8.dll\t-\t-\n"
                % (digest(general), general, digest(game), game)
            )
            script = COMPAT["DD_COMPONENTS_SETUP"] + '\nverb=waitforexitandrun; dd_components "$1"\n'
            env = dict(os.environ, HOME=str(home), STEAM_COMPAT_DATA_PATH="/steam/compatdata/42")
            subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True)
            self.assertEqual(target.read_text(), "game")
            self.assertFalse(leftover.exists())

            env["STEAM_COMPAT_DATA_PATH"] = "/steam/compatdata/43"
            subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True)
            self.assertEqual(target.read_text(), "general")

    def test_system_powervr_preserves_dxvk_profiles_without_applying_them(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            home = root / "home"
            component_dir = home / ".local/share/droiddeck-components"
            component_dir.mkdir(parents=True)
            base = root / "proton"
            paths = {
                "dxvk": "files/lib/wine/dxvk/aarch64-windows/d3d11.dll",
                "fex": "files/lib/wine/aarch64-windows/libarm64ecfex.dll",
                "vkd3d": "files/lib/wine/vkd3d-proton/aarch64-windows/d3d12.dll",
            }
            rows = []
            for comp, rel in paths.items():
                target = base / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text("bundled " + comp)
                for scope in ("*", "42"):
                    source = root / (comp + ("-general" if scope == "*" else "-game"))
                    source.write_text(source.name)
                    rows.append("%s\tproton\tbuild-1\t%s\t%s\t%s\t%s\n" % (
                        scope, comp, rel, hashlib.sha256(source.read_bytes()).hexdigest(), source,
                    ))
            leftover = (base / paths["dxvk"]).with_name("d3d8.dll")
            leftover.write_text("bundled d3d8")
            rows.append("42\tproton\tbuild-1\tdxvk\t%s\t-\t-\n" % leftover.relative_to(base))
            (base / "version").write_text("1 build-1\n")
            selection = component_dir / "desired.tsv"
            selection.write_text("".join(rows))
            saved = selection.read_bytes()
            script = COMPAT["DD_COMPONENTS_SETUP"] + '\nverb=waitforexitandrun; dd_components "$1"\n'
            env = dict(os.environ, HOME=str(home), STEAM_COMPAT_DATA_PATH="/steam/compatdata/42",
                       DROIDDECK_POWERVR_RUNTIME="/system_vulkan/runtime")

            subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True)

            self.assertEqual((base / paths["dxvk"]).read_text(), "bundled dxvk")
            self.assertEqual(leftover.read_text(), "bundled d3d8")
            for comp in ("fex", "vkd3d"):
                self.assertEqual((base / paths[comp]).read_text(), comp + "-game")
            self.assertEqual(selection.read_bytes(), saved)

            # A subsequent manual-driver session still applies the saved per-game DXVK choice.
            env.pop("DROIDDECK_POWERVR_RUNTIME")
            subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True)
            self.assertEqual((base / paths["dxvk"]).read_text(), "dxvk-game")
            self.assertFalse(leftover.exists())
            self.assertEqual(selection.read_bytes(), saved)

    def test_droiddeck_bionic_takes_only_android_fex_rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            home = root / "home"
            component_dir = home / ".local/share/droiddeck-components"
            store = component_dir / "store"
            component_dir.mkdir(parents=True)
            unix = "files/lib/wine/aarch64-unix/libwow64fex.so"
            other = "files/lib/wine/aarch64-unix/libarm64ecfex.so"
            dll = "files/lib/wine/aarch64-windows/libwow64fex.dll"
            digest = lambda path: hashlib.sha256(path.read_bytes()).hexdigest()

            def source(key, rel, text):
                path = store / key / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text)
                return path

            def row(scope, tool, rel, path):
                return "%s\t%s\tbuild-1\tfex\t%s\t%s\t%s\n" % (scope, tool, rel, digest(path), path)

            bionic, glibc_tool = "DroidDeck-Bionic-12.8-r24", "DroidDeck-Proton-11-12.8"
            for tool in (bionic, glibc_tool):
                for rel in (unix, other, dll):
                    (root / tool / rel).parent.mkdir(parents=True, exist_ok=True)
                    (root / tool / rel).write_text("bundled " + rel)
                (root / tool / "version").write_text("1 build-1\n")
            glibc = source("FEXCore-2611-linux", unix, "glibc so")
            android = source("FEXCore-2611-bionic", unix, "android so")
            android_dll = source("FEXCore-2611-Bionic", dll, "android dll")
            saved = source("original-%s-%s-fex" % (bionic, bionic), unix, "saved android so")
            rows = []
            for tool in (bionic, glibc_tool):
                rows += [row("42", tool, unix, glibc), "42\t%s\tbuild-1\tfex\t%s\t-\t-\n" % (tool, other)]
                rows += [row("43", tool, unix, android), row("43", tool, dll, android_dll)]
                rows += [row("*", tool, unix, saved)]
            (component_dir / "desired.tsv").write_text("".join(rows))
            script = COMPAT["DD_COMPONENTS_SETUP"] + '\nverb=waitforexitandrun; dd_components "$1"\n'
            run = lambda tool, app: subprocess.run(
                ["bash", "-c", script, "test", str(root / tool)], check=True, capture_output=True,
                env=dict(os.environ, HOME=str(home), STEAM_COMPAT_DATA_PATH="/steam/compatdata/" + app))

            run(bionic, "42")
            self.assertEqual((root / bionic / unix).read_text(), "bundled " + unix)
            self.assertEqual((root / bionic / other).read_text(), "bundled " + other)
            run(bionic, "43")
            self.assertEqual((root / bionic / unix).read_text(), "android so")
            self.assertEqual((root / bionic / dll).read_text(), "android dll")
            run(bionic, "44")
            self.assertEqual((root / bionic / unix).read_text(), "saved android so")

            run(glibc_tool, "42")
            self.assertEqual((root / glibc_tool / unix).read_text(), "glibc so")
            self.assertFalse((root / glibc_tool / other).exists())

    def test_component_swaps_keep_droiddeck_bionic_windows_files_read_only(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            component_dir = root / ".local/share/droiddeck-components"
            component_dir.mkdir(parents=True)
            files = {
                "dxvk": "files/lib/wine/dxvk/i386-windows/d3d11.dll",
                "vkd3d": "files/lib/wine/vkd3d-proton/aarch64-windows/d3d12.dll",
                "fex": "files/lib/wine/aarch64-windows/libarm64ecfex.dll",
            }
            unix = "files/lib/wine/aarch64-unix/libarm64ecfex.so"
            tools = ("DroidDeck-Bionic-12.8-r24", "DroidDeck-Proton-11-12.8")
            rows = []
            for tool in tools:
                for comp, rel in list(files.items()) + [("fex", unix)]:
                    target = root / tool / rel
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_text("bundled")
                    target.chmod(0o444)
                    for scope in ("*", "42"):
                        source = root / ("%s-bionic-%s-%s" % (comp, Path(rel).suffix[1:], "own" if scope == "*" else "game"))
                        source.write_text(source.name)
                        rows.append("%s\t%s\tbuild-1\t%s\t%s\t%s\t%s\n" % (
                            scope, tool, comp, rel, hashlib.sha256(source.read_bytes()).hexdigest(), source))
                (root / tool / "version").write_text("1 build-1\n")
            (component_dir / "desired.tsv").write_text("".join(rows))
            script = COMPAT["DD_COMPONENTS_SETUP"] + '\nverb=waitforexitandrun; dd_components "$1"\n'
            for app, name in (("42", "game"), ("43", "own"), ("42", "game")):
                for tool in tools:
                    subprocess.run(["bash", "-c", script, "test", str(root / tool)], check=True, capture_output=True,
                                   env=dict(os.environ, HOME=str(root), STEAM_COMPAT_DATA_PATH="/steam/compatdata/" + app))
                    modes = {}
                    for comp, rel in files.items():
                        self.assertEqual("%s-bionic-dll-%s" % (comp, name), (root / tool / rel).read_text())
                        modes[comp] = (root / tool / rel).stat().st_mode & 0o777
                    kept = 0o444 if tool.startswith("DroidDeck-Bionic") else 0o644
                    self.assertEqual({"dxvk": kept, "vkd3d": kept, "fex": 0o644}, modes)
                    self.assertEqual(0o755, (root / tool / unix).stat().st_mode & 0o777)
            bionic = root / tools[0]
            for name in ("chmod", "mv"):
                shims = root / ("bin-" + name)
                shims.mkdir()
                calls = shims / "calls"
                (shims / name).write_text('#!/bin/sh\nfor f; do case "$f" in *.dll.dd-new) stat -c %%a "$f" >> "%s" ;; esac; done\nexit 1\n' % calls)
                (shims / name).chmod(0o755)
                subprocess.run(["bash", "-c", script, "test", str(bionic)], check=True, capture_output=True,
                               env=dict(os.environ, HOME=str(root), STEAM_COMPAT_DATA_PATH="/steam/compatdata/43",
                                        PATH="%s:%s" % (shims, os.environ["PATH"])))
                self.assertEqual(3, len(calls.read_text().split()))
                for comp, rel in files.items():
                    self.assertEqual("%s-bionic-dll-game" % comp, (bionic / rel).read_text())
                    self.assertEqual(0o644 if comp == "fex" else 0o444, (bionic / rel).stat().st_mode & 0o777)
                self.assertEqual([], list(bionic.rglob("*.dd-new")))
            self.assertEqual(["444", "444", "644"], sorted(calls.read_text().split()))

    def test_component_scope_matches_environment_scope_for_shortcut_ids(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            component_dir = root / ".local/share/droiddeck-components"
            base = root / "proton"
            target = base / "files/lib/wine/dxvk/aarch64-windows/d3d11.dll"
            component_dir.mkdir(parents=True)
            target.parent.mkdir(parents=True)
            (base / "version").write_text("1 build-1\n")
            rows = []
            for scope in ("*", "42", "4294967295", "2147483648"):
                source = root / ("default" if scope == "*" else scope)
                source.write_text(scope)
                rows.append("%s\tproton\tbuild-1\tdxvk\t%s\t%s\t%s\n" % (
                    scope, target.relative_to(base),
                    hashlib.sha256(source.read_bytes()).hexdigest(), source,
                ))
            (component_dir / "desired.tsv").write_text("".join(rows))
            script = COMPAT["DD_COMPONENTS_SETUP"] + '\nverb=waitforexitandrun; dd_components "$1"\n'
            for value in (
                "42", "00042", "43", "-1", "-0001", "4294967295", "-2147483648",
                "2147483648", "-1///", "0", "-0", "000", "-2147483649", "4294967296",
                "999999999999999999999999999", "not-an-id", "1+1", "",
            ):
                with self.subTest(prefix=value):
                    env = dict(os.environ, HOME=str(root), STEAM_COMPAT_DATA_PATH="/steam/compatdata/" + value)
                    target.write_text("untouched")
                    subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True, capture_output=True)
                    scope = MODULE["game_id"](env)
                    expected = "untouched" if scope is None else scope if scope in {"42", "4294967295", "2147483648"} else "*"
                    self.assertEqual(target.read_text(), expected)
            for app, expected in (("42", "42"), ("4294967295", "4294967295"), ("43", "*"), ("", "*"), ("x", "*")):
                with self.subTest(shared=app):
                    env = dict(os.environ, HOME=str(root), STEAM_COMPAT_DATA_PATH="/steam/compatdata/2929927072", SteamAppId=app)
                    target.write_text("untouched")
                    subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True, capture_output=True)
                    self.assertEqual(MODULE["game_id"](env), app if app in {"42", "4294967295", "43"} else "2929927072")
                    self.assertEqual(target.read_text(), expected)
            for game, expected in (
                (str(42 << 32 | 0x02000000), "42"), (str(4294967295 << 32 | 0x02000000), "4294967295"),
                (str(42 << 32 | 0x02000001), "*"), (str(42 << 32 | 0x02000000 | 1 << 64), "*"), ("33554432", "*"), ("x", "*"),
            ):
                with self.subTest(direct=game):
                    env = dict(os.environ, HOME=str(root), STEAM_COMPAT_DATA_PATH="/steam/compatdata/2929927072", SteamAppId="0", SteamGameId=game)
                    target.write_text("untouched")
                    subprocess.run(["bash", "-c", script, "test", str(base)], env=env, check=True, capture_output=True)
                    self.assertEqual(MODULE["game_id"](env), expected if expected != "*" else "2929927072")
                    self.assertEqual(target.read_text(), expected)

    def test_engine_fixes_follow_the_games_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "Godot Game"
            (game / "data_game_windows_x86_64").mkdir(parents=True)
            for name in ("Game.exe", "Game.pck", "libsentry.windows.release.x86_64.dll", "data_game_windows_x86_64/coreclr.dll"):
                (game / name).touch()
            env, extra, notes = MODULE["engine_fixes"](str(game / "Game.exe"), [])
            self.assertEqual(env["FEX_TSOENABLED"], "1")
            self.assertNotIn("FEX_MULTIBLOCK", env)
            self.assertEqual(env["WINEDLLOVERRIDES"], "libsentry.windows.release.x86_64=d")
            self.assertEqual(extra, ["--rendering-driver", "vulkan"])
            self.assertEqual(MODULE["engine_fixes"](str(game / "Game.exe"), ["--rendering-driver", "opengl3"])[1], [])
            (game / "data_game_windows_x86_64/Sentry.Godot.dll").touch()
            self.assertNotIn("WINEDLLOVERRIDES", MODULE["engine_fixes"](str(game / "Game.exe"), [])[0])
            script = Path(tmp) / "GDScript Game"
            script.mkdir()
            for name in ("Game.exe", "Game.pck", "libsentry.windows.release.x86_64.dll"):
                (script / name).touch()
            env, extra, notes = MODULE["engine_fixes"](str(script / "Game.exe"), [])
            self.assertNotIn("WINEDLLOVERRIDES", env)
            self.assertEqual(extra, ["--rendering-driver", "vulkan"])
            other = Path(tmp) / "Other"
            other.mkdir()
            (other / "Other.exe").touch()
            self.assertEqual(MODULE["engine_fixes"](str(other / "Other.exe"), []), ({}, [], []))

    def test_godot_vulkan_only_for_executables_built_with_the_vulkan_driver(self):
        vulkan = ["--rendering-driver", "vulkan"]
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "Godot Game"
            game.mkdir()
            (game / "Game.pck").touch()
            exe = game / "Game.exe"
            for name, kwargs, expected in (
                ("volk loader", {"resources": bytes(64) + b"vulkan-1.dll\0" + bytes(64)}, vulkan),
                ("x86 volk loader", {"resources": b"vulkan-1.dll", "machine": 0x14C}, vulkan),
                ("no Vulkan driver", {"resources": bytes(64) + b"opengl32.dll\0" + bytes(64)}, []),
                ("name only in the appended pack", {"resources": bytes(256), "tail": b"vulkan-1.dll"}, []),
                ("section table past the first page", {"resources": b"vulkan-1.dll", "pe": 0xF00, "data": 0x1200}, vulkan),
                ("no Vulkan driver, section table past the first page",
                 {"resources": b"opengl32.dll", "pe": 0xF00, "data": 0x1200}, []),
            ):
                with self.subTest(name):
                    loader(exe, machine=kwargs.pop("machine", 0x8664), section=b".rdata", **kwargs)
                    env, extra, notes = MODULE["engine_fixes"](str(exe), [])
                    self.assertEqual(extra, expected)
                    self.assertEqual("Godot: Vulkan renderer" in notes, bool(expected))
                    self.assertEqual(MODULE["engine_fixes"](str(exe), ["--rendering-driver", "opengl3"])[1], [])
            truncated = Path(loader(exe, b"opengl32.dll", machine=0x8664, section=b".rdata", pe=0xF00, data=0x1200)).read_bytes()
            for name, content in (("empty", b""), ("not a PE image", b"MZ" + bytes(256)), ("truncated header", b"MZ"),
                                  ("truncated section table", truncated[:0xF00 + 24 + 0xE0 + 20])):
                with self.subTest(name):
                    exe.write_bytes(content)
                    self.assertEqual(MODULE["engine_fixes"](str(exe), [])[1], vulkan)
            exe.unlink()
            self.assertEqual(MODULE["engine_fixes"](str(exe), [])[1], vulkan)
            other = Path(tmp) / "Other"
            other.mkdir()
            self.assertEqual(MODULE["engine_fixes"](loader(other / "Other.exe", bytes(256), machine=0x8664), []), ({}, [], []))

    def test_original_xbox_games_get_the_emulator_fixes_instead_of_the_dotnet_preset(self):
        expected = {"FEX_TSOENABLED": "1", "FEX_VECTORTSOENABLED": "0", "FEX_MEMCPYSETTSOENABLED": "0",
                    "FEX_HALFBARRIERTSOENABLED": "1", "FEX_X87REDUCEDPRECISION": "1", "WINE_SPECIAL_APC_INTERRUPT": "1",
                    "FEX_SYNCX87CONTEXT": "1", "FEX_LOOPSUSPENDCHECK": "1", "FEX_SAFEIMAGEMAP": "1",
                    "WINE_MF_DISPLAY_APERTURE": "1", "WINE_PRECISE_SLEEP": "1", "VKD3D_INTEROP_PRESENT": "1",
                    "VKD3D_PACKED_422": "1"}

        def package(folder, identity):
            (folder / "EmuMenu").mkdir(parents=True)
            for name in ("Emu.exe", "EmuMenu/EmuMenu.exe", "EmuMenu/coreclr.dll"):
                (folder / name).touch()
            (folder / "MicrosoftGame.config").write_text(
                '<?xml version="1.0" encoding="utf-8"?><Game configVersion="1"><Identity Name="%s" '
                'Publisher="CN=Microsoft" Version="1.0.0.0"/><ExecutableList><Executable Name="EmuMenu\\EmuMenu.exe"/>'
                '</ExecutableList></Game>' % identity)

        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "Fuzion Frenzy"
            package(game, "Xbox360BackwardCompatibil.PrimaryFuzionFrenzyFuzio")
            for exe in (game / "Emu.exe", game / "EmuMenu/EmuMenu.exe"):
                env, extra, notes = MODULE["engine_fixes"](str(exe), [], "2773102903")
                self.assertEqual((env, extra), (expected, []))
                self.assertEqual(len(notes), 1)
                self.assertTrue(notes[0].startswith("Original Xbox game"))
            config = {"version": 1, "games": {"2773102903": {"FEX_X87REDUCEDPRECISION": "0", "VKD3D_PACKED_422": None}}}
            result = MODULE["apply_config"]({}, config, "2773102903", env)
            self.assertEqual(result["FEX_X87REDUCEDPRECISION"], "0")
            self.assertNotIn("VKD3D_PACKED_422", result)
            self.assertEqual(result["WINE_SPECIAL_APC_INTERRUPT"], "1")
            store = Path(tmp) / "Psychonauts"
            package(store, "Microsoft.PsychonautsforWindows10")
            env, extra, notes = MODULE["engine_fixes"](str(store / "Emu.exe"), [])
            self.assertEqual(env, MODULE["DOTNET_FEX"])
            self.assertEqual(notes, [".NET runtime: FEX with full TSO"])
            (store / "MicrosoftGame.config").write_text("<Game><Identity Name=")
            self.assertEqual(MODULE["engine_fixes"](str(store / "Emu.exe"), [])[0], MODULE["DOTNET_FEX"])
            self.assertEqual(MODULE["xbox_identity"](str(Path(tmp) / "Other/Game.exe")), "")
            # The Xbox store accepts the file name in any case.
            (game / "MicrosoftGame.config").rename(game / "microsoftgame.config")
            self.assertEqual(MODULE["xbox_identity"](str(game / "EmuMenu/EmuMenu.exe")),
                             "Xbox360BackwardCompatibil.PrimaryFuzionFrenzyFuzio")

    def test_easy_anti_cheat_games_start_offline_only_when_opted_in(self):
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "ELDEN RING/Game"
            (game / "EasyAntiCheat").mkdir(parents=True)
            for name in ("start_protected_game.exe", "eldenring.exe"):
                (game / name).touch()
            (game / "EasyAntiCheat/settings.json").write_text('\ufeff{ "executable" : "eldenring.exe" }', encoding="utf-8")
            command = ["proton", "waitforexitandrun", str(game / "start_protected_game.exe"), "-arg"]
            offline = MODULE["offline_without_anticheat"]
            self.assertEqual(offline(command, {}), command)
            self.assertEqual(offline(command, {"DROIDDECK_ANTICHEAT_OFFLINE": "0"}), command)
            self.assertEqual(offline(command, {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}),
                             ["proton", "waitforexitandrun", str(game / "eldenring.exe"), "-arg"])
            (game / "EasyAntiCheat/settings.json").write_text('{ "executable" : "../../escape.exe" }')
            (Path(tmp) / "escape.exe").touch()
            self.assertEqual(offline(command, {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}), command)
            (game / "EasyAntiCheat/settings.json").write_text('{ "executable" : "missing.exe" }')
            self.assertEqual(offline(command, {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}), command)
            (game / "EasyAntiCheat/settings.json").write_text('{ "executable" : "link/escape.exe" }')
            outside = Path(tmp) / "outside"
            outside.mkdir()
            (outside / "escape.exe").touch()
            (game / "link").symlink_to(outside, target_is_directory=True)
            self.assertEqual(offline(command, {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}), command)
            (game / "EasyAntiCheat/settings.json").write_text('{ "executable" : "eldenring.exe" }')
            plain = ["proton", "waitforexitandrun", str(game / "eldenring.exe")]
            self.assertEqual(offline(plain, {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}), plain)
            self.assertEqual(offline(["proton", "run", command[2]],
                                     {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}),
                             ["proton", "run", command[2]])

    def test_renamed_easy_anti_cheat_bootstrapper_starts_the_game_offline(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "Game/GameData"
            (folder / "EasyAntiCheat").mkdir(parents=True)
            (folder / "Binaries").mkdir()
            game = folder / "Binaries/Game.exe"
            game.write_bytes(b"MZ" + "EasyAntiCheat".encode("utf-16-le"))
            (folder / "EasyAntiCheat/Settings.json").write_text('{ "executable" : "binaries\\\\game.exe" }')
            on = {"DROIDDECK_ANTICHEAT_OFFLINE": "1"}
            offline = MODULE["offline_without_anticheat"]
            for mark in ("EasyAntiCheat\\EasyAntiCheat_x86.dll".encode("utf-16-le"),
                         "Easy Anti-Cheat Bootstrapper (EOS)".encode("utf-16-le"), b"EasyAntiCheat_x64.dll"):
                with self.subTest(mark=mark):
                    launcher = folder / "rename.exe"
                    launcher.write_bytes(b"MZ\0" + mark + b"\0")
                    command = ["proton", "waitforexitandrun", str(launcher), "-arg"]
                    self.assertEqual(offline(command, on), ["proton", "waitforexitandrun", str(game), "-arg"])
                    self.assertEqual(offline(command, {"DROIDDECK_ANTICHEAT_OFFLINE": "0"}), command)
                    self.assertEqual(offline(command, {}), command)
                    self.assertEqual(offline(["proton", "run", str(launcher)], on), ["proton", "run", str(launcher)])
            direct = ["proton", "waitforexitandrun", str(game)]
            self.assertEqual(offline(direct, on), direct)
            tool = folder / "Config.exe"
            tool.write_bytes(b"MZ\0config tool\0")
            self.assertEqual(offline(["proton", "waitforexitandrun", str(tool)], on),
                             ["proton", "waitforexitandrun", str(tool)])
            large = folder / "Large.exe"
            with large.open("wb") as target:
                target.write(b"MZ" + "Easy Anti-Cheat".encode("utf-16-le"))
                target.truncate(MODULE["EAC_BOOTSTRAPPER_LIMIT"] + 1)
            self.assertEqual(offline(["proton", "waitforexitandrun", str(large)], on),
                             ["proton", "waitforexitandrun", str(large)])
            (folder / "EasyAntiCheat/Settings.json").write_text('{ "executable" : "Binaries/Missing.exe" }')
            command = ["proton", "waitforexitandrun", str(folder / "rename.exe")]
            self.assertEqual(offline(command, on), command)

    def test_easy_anti_cheat_forwarding_through_entrypoint(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            game = home / "ELDEN RING/Game"
            (game / "EasyAntiCheat").mkdir(parents=True)
            bootstrapper = game / "start_protected_game.exe"
            target = game / "eldenring.exe"
            bootstrapper.touch()
            target.touch()
            (game / "EasyAntiCheat/settings.json").write_text(json.dumps({"executable": "eldenring.exe"}))
            proton = home / "fake-proton"
            proton.write_text("#!" + sys.executable + "\nimport json, sys\nprint(json.dumps(sys.argv[1:]))\n")
            proton.chmod(0o755)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            env = dict(os.environ, HOME=tmp, STEAM_COMPAT_DATA_PATH="/compatdata/42")
            env.pop("DROIDDECK_ANTICHEAT_OFFLINE", None)
            for setting, expected in (("1", target), ("0", bootstrapper), (None, bootstrapper)):
                with self.subTest(setting=setting):
                    values = {} if setting is None else {"DROIDDECK_ANTICHEAT_OFFLINE": setting}
                    config.write_text(json.dumps({"version": 1, "games": {"42": values}}))
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"),
                                             str(proton), "waitforexitandrun", str(bootstrapper), "-arg"],
                                            env=env, text=True, capture_output=True, check=True)
                    self.assertEqual(json.loads(result.stdout.strip()),
                                     ["waitforexitandrun", str(expected), "-arg"])
                    self.assertIn("droiddeck-game-env: game 42 tool: %s\n" % proton, result.stderr)
                    self.assertIn("droiddeck-game-env: game 42 launch: %s -arg\n" % shlex.quote(str(expected)),
                                  result.stderr)

    def test_deep_rock_gdk_avoids_the_raytracing_pipeline_crash(self):
        game = "/game/FSD/Binaries/WinGDK/FSD-WinGDK-Shipping.exe"
        env, extra, notes = MODULE["engine_fixes"](game, [])
        self.assertEqual(extra, ["-noraytracing", "-ini:Engine:[/Script/Engine.RendererSettings]:r.RayTracing=False"])
        self.assertEqual(env, {})
        self.assertTrue(notes)
        for choice in ("-raytracing", "-noraytracing"):
            self.assertEqual(MODULE["engine_fixes"](game, [choice]), ({}, [], []))
        self.assertEqual(MODULE["engine_fixes"]("/game/FSD-Win64-Shipping.exe", []), ({}, [], []))
        self.assertEqual(MODULE["engine_fixes"]("/game/Other-WinGDK-Shipping.exe", []), ({}, [], []))

    def test_bomb_rush_workers_only_default_for_the_game(self):
        game = "/game/Bomb Rush Cyberfunk.exe"
        fixes = MODULE["engine_fixes"]
        self.assertEqual(fixes(game, [], "1353230")[1], ["-job-worker-count", "1"])
        self.assertEqual(fixes(game, ["-job-worker-count", "4"], "1353230")[1], [])
        self.assertEqual(fixes(game, ["-job-worker-count=3"], "1353230")[1], [])
        self.assertEqual(fixes(game, ["-Job-Worker-Count", "2"], "1353230")[1], [])
        self.assertEqual(fixes("/game/setup.exe", [], "1353230")[1], [])
        self.assertEqual(fixes(game, [], "1234")[1], [])

    def test_dragons_dogma_2_turns_its_wine_detection_off_unless_the_user_sets_it(self):
        game = "/game/Dragons Dogma 2/DD2.exe"
        env, extra, notes = MODULE["engine_fixes"](game, [], "2054970")
        self.assertEqual(extra, ["/WineDetectionEnabled:False"])
        self.assertEqual(env, {})
        self.assertTrue(notes)
        self.assertEqual(MODULE["engine_fixes"](game, ["-dx12"], "2054970")[1], ["/WineDetectionEnabled:False"])
        for own in ("/WineDetectionEnabled:False", "/WineDetectionEnabled:True", "/winedetectionenabled:false"):
            self.assertEqual(MODULE["engine_fixes"](game, [own], "2054970"), ({}, [], []))
        self.assertEqual(MODULE["engine_fixes"](game, [], "42"), ({}, [], []))
        self.assertEqual(MODULE["engine_fixes"](game, []), ({}, [], []))

    def test_dragon_quest_monsters_4_writes_full_detail_mesh_settings(self):
        apply = MODULE["dragon_quest_monsters_4_mesh_detail"]
        wanted = "r.SkeletalMeshLODBias=-4\nr.SkeletalMeshLODRadiusScale=0.25\n"
        for exe, project in (("DragonQuestMonsters4Demo.exe", "DragonQuestMonsters4Demo"),
                             ("DragonQuestMonsters4-Win64-Shipping.exe", "DragonQuestMonsters4")):
            with self.subTest(exe=exe), tempfile.TemporaryDirectory() as tmp:
                (Path(tmp) / "pfx").mkdir()
                config = Path(tmp) / "pfx/drive_c/users/steamuser/AppData/Local" / project / "Saved/Config/Windows/Engine.ini"
                with contextlib.redirect_stderr(io.StringIO()):
                    apply("/game/" + exe, {"STEAM_COMPAT_DATA_PATH": tmp})
                self.assertEqual(config.read_text(), "[SystemSettings]\n" + wanted)

    def test_dragon_quest_monsters_4_keeps_other_engine_settings(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "pfx").mkdir()
            config = Path(tmp) / "pfx/drive_c/users/steamuser/AppData/Local/DragonQuestMonsters4Demo/Saved/Config/Windows/Engine.ini"
            config.parent.mkdir(parents=True)
            config.write_text("[Core.Log]\nLogTemp=Log\n\n[SystemSettings]\nr.Fog=0\nr.SkeletalMeshLODBias=0\n\n[Other]\nKey=1\n")
            config.chmod(0o444)
            with contextlib.redirect_stderr(io.StringIO()):
                MODULE["dragon_quest_monsters_4_mesh_detail"]("/game/DragonQuestMonsters4Demo.exe", {"STEAM_COMPAT_DATA_PATH": tmp})
            self.assertEqual(config.read_text(), "[Core.Log]\nLogTemp=Log\n\n[SystemSettings]\nr.Fog=0\n"
                             "r.SkeletalMeshLODBias=-4\nr.SkeletalMeshLODRadiusScale=0.25\n\n[Other]\nKey=1\n")
            self.assertEqual(config.stat().st_mode & 0o777, 0o444)

    def test_dragon_quest_monsters_4_settings_use_the_game_profile_prefix(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            exe = home / "game/DragonQuestMonsters4Demo.exe"
            exe.parent.mkdir()
            exe.touch()
            proton = home / "fake-proton"
            proton.write_text("#!" + sys.executable + "\nimport json, sys\nprint(json.dumps(sys.argv[1:]))\n")
            proton.chmod(0o755)
            inherited, chosen = home / "compatdata/42", home / "profile/42"
            for data in (inherited, chosen):
                (data / "pfx").mkdir(parents=True)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "games": {"42": {"STEAM_COMPAT_DATA_PATH": str(chosen)}}}))
            subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(proton), "waitforexitandrun", str(exe)],
                           env=dict(os.environ, HOME=tmp, STEAM_COMPAT_DATA_PATH=str(inherited)),
                           text=True, capture_output=True, check=True)
            engine = "pfx/drive_c/users/steamuser/AppData/Local/DragonQuestMonsters4Demo/Saved/Config/Windows/Engine.ini"
            self.assertIn("r.SkeletalMeshLODBias=-4", (chosen / engine).read_text())
            self.assertFalse((inherited / engine).exists())

    def test_dragon_quest_monsters_4_prefix_errors_do_not_stop_the_launch(self):
        errors = io.StringIO()
        with mock.patch.object(Path, "is_dir", side_effect=PermissionError("denied")), contextlib.redirect_stderr(errors):
            MODULE["dragon_quest_monsters_4_mesh_detail"]("/game/DragonQuestMonsters4Demo.exe", {"STEAM_COMPAT_DATA_PATH": "/compatdata/42"})
        self.assertIn("left as is", errors.getvalue())

    def test_other_games_do_not_get_the_dragon_quest_monsters_4_settings(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "pfx").mkdir()
            MODULE["dragon_quest_monsters_4_mesh_detail"]("/game/DragonQuestMonsters3.exe", {"STEAM_COMPAT_DATA_PATH": tmp})
            self.assertEqual(list((Path(tmp) / "pfx").iterdir()), [])

    def test_arkham_city_gets_full_x87_precision_over_the_preset(self):
        with tempfile.TemporaryDirectory() as tmp:
            city = Path(tmp) / "Batman Arkham City GOTY/Binaries/Win32"
            city.mkdir(parents=True)
            for name in ("BatmanAC.exe", "BmLauncher.exe"):
                (city / name).touch()
            for exe in ("BatmanAC.exe", "BmLauncher.exe"):
                env, extra, notes = MODULE["engine_fixes"](str(city / exe), [])
                self.assertEqual((env, extra), ({"FEX_X87REDUCEDPRECISION": "0"}, []))
            config = {"version": 1, "shared": {"FEX_X87REDUCEDPRECISION": "1"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "200260", env)["FEX_X87REDUCEDPRECISION"], "0")
            config["games"] = {"200260": {"FEX_X87REDUCEDPRECISION": "1"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "200260", env)["FEX_X87REDUCEDPRECISION"], "1")
            asylum = Path(tmp) / "Batman Arkham Asylum GOTY/Binaries"
            asylum.mkdir(parents=True)
            for name in ("ShippingPC-BmGame.exe", "BmLauncher.exe"):
                (asylum / name).touch()
            self.assertEqual(MODULE["engine_fixes"](str(asylum / "BmLauncher.exe"), []), ({}, [], []))

    def test_assassins_creed_gets_full_x87_precision_over_the_preset(self):
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "Assassins Creed"
            game.mkdir()
            for name in ("AssassinsCreed_Game.exe", "AssassinsCreed_Dx9.exe", "AssassinsCreed_Dx10.exe"):
                (game / name).touch()
            for exe in ("AssassinsCreed_Game.exe", "AssassinsCreed_Dx9.exe", "AssassinsCreed_Dx10.exe"):
                env, extra, notes = MODULE["engine_fixes"](str(game / exe), [])
                self.assertEqual((env, extra), ({"FEX_X87REDUCEDPRECISION": "0"}, []))
            config = {"version": 1, "shared": {"FEX_X87REDUCEDPRECISION": "1", "FEX_MULTIBLOCK": "1"}}
            result = MODULE["apply_config"]({}, config, "15100", env)
            self.assertEqual((result["FEX_X87REDUCEDPRECISION"], result["FEX_MULTIBLOCK"]), ("0", "1"))
            config["games"] = {"15100": {"FEX_X87REDUCEDPRECISION": "1"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "15100", env)["FEX_X87REDUCEDPRECISION"], "1")
            sequel = Path(tmp) / "Assassins Creed 2"
            sequel.mkdir()
            (sequel / "AssassinsCreedIIGame.exe").touch()
            self.assertEqual(MODULE["engine_fixes"](str(sequel / "AssassinsCreedIIGame.exe"), []), ({}, [], []))

    def test_playstation_pc_sdk_games_get_full_x87_precision_over_the_preset(self):
        with tempfile.TemporaryDirectory() as tmp:
            unreal = Path(tmp) / "StellarBlade"
            binaries = unreal / "SB/Binaries/Win64"
            binaries.mkdir(parents=True)
            for name in ("SB-Win64-Shipping.exe", "PsPcSdkRuntimeInstaller.msi"):
                (binaries / name).touch()
            (unreal / "SB.exe").touch()
            for exe in (unreal / "SB.exe", binaries / "SB-Win64-Shipping.exe"):
                env, extra, notes = MODULE["engine_fixes"](str(exe), [])
                self.assertEqual((env, extra), ({"FEX_X87REDUCEDPRECISION": "0"}, []))
                self.assertIn("PlayStation PC SDK: FEX with full x87 precision", notes)
            config = {"version": 1, "shared": {"FEX_X87REDUCEDPRECISION": "1"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "3489700", env)["FEX_X87REDUCEDPRECISION"], "0")
            config["games"] = {"3489700": {"FEX_X87REDUCEDPRECISION": "1"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "3489700", env)["FEX_X87REDUCEDPRECISION"], "1")

            port = Path(tmp) / "Port"
            port.mkdir()
            for name in ("Game.exe", "install_pspc_sdk_runtime.bat"):
                (port / name).touch()
            self.assertEqual(MODULE["engine_fixes"](str(port / "Game.exe"), [])[0], {"FEX_X87REDUCEDPRECISION": "0"})

            other = Path(tmp) / "OtherUnreal"
            other_binaries = other / "Other/Binaries/Win64"
            other_binaries.mkdir(parents=True)
            (other_binaries / "Other-Win64-Shipping.exe").touch()
            (other / "Other.exe").touch()
            (other / "Other/Binaries/Win64/PsPcSdkRuntimeInstaller.txt").touch()
            for exe in (other / "Other.exe", other_binaries / "Other-Win64-Shipping.exe"):
                self.assertEqual(MODULE["engine_fixes"](str(exe), []), ({}, [], []))

    def test_arkham_origins_uses_directx_9_unless_a_renderer_is_chosen(self):
        exe = "/game/Batman Arkham Origins/SinglePlayer/Binaries/Win32/BatmanOrigins.exe"
        for app_id in ("209000", ""):
            env, extra, notes = MODULE["engine_fixes"](exe, [], app_id)
            self.assertEqual((env, extra), ({}, ["-d3d9"]))
            self.assertTrue(notes)
        self.assertEqual(MODULE["engine_fixes"]("/game/Other/Game.exe", [], "209000")[1], ["-d3d9"])
        self.assertEqual(MODULE["engine_fixes"](exe, ["-windowed"], "209000")[1], ["-d3d9"])
        for choice in ("-d3d9", "-d3d10", "-d3d11", "-D3D11", "/d3d11", "d3d11"):
            self.assertEqual(MODULE["engine_fixes"](exe, [choice], "209000"), ({}, [], []))
        self.assertEqual(MODULE["engine_fixes"]("/game/Other/Game.exe", [], "42"), ({}, [], []))
        self.assertEqual(MODULE["engine_fixes"]("/game/Batman Arkham Knight/Binaries/Win64/BatmanAK.exe", []), ({}, [], []))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "BatmanArkhamOrigins"
            gog_exe = root / "SinglePlayer/Binaries/Win32/BatmanOrigins.exe"
            gog_exe.parent.mkdir(parents=True)
            gog_exe.touch()
            launcher = root / ".droiddeck-launch.bat"
            launcher.touch()
            (root / ".droiddeck-store.json").write_text(json.dumps({
                "store": "gog", "id": "123", "title": "Batman: Arkham Origins",
                "exe": "SinglePlayer/Binaries/Win32/BatmanOrigins.exe", "launcher": ".droiddeck-launch.bat",
            }))
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350")[1], ["-d3d9"])
            (root / ".droiddeck-store.json").write_text(json.dumps({
                "store": "gog", "id": "123", "title": "Batman: Arkham Origins",
                "exe": "SinglePlayer/Binaries/Win32/BatmanOrigins.exe", "launcher": ".droiddeck-launch.bat",
                "args": ["-windowed", "-d3d11"],
            }))
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350"), ({}, [], []))
            (root / ".droiddeck-store.json").write_text(json.dumps({
                "store": "epic", "id": "123", "title": "Batman: Arkham Origins",
                "exe": "SinglePlayer/Binaries/Win32/BatmanOrigins.exe", "launcher": ".droiddeck-launch.bat",
                "args": ["-d3d11"],
            }))
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350"), ({}, [], []))
            (root / ".droiddeck-epic-args").write_bytes(b"-epicapp=Fig -windowed\r\n")
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350")[1], ["-d3d9"])
            (root / ".droiddeck-epic-args").write_bytes(b'-epicusername="Some -d3d11" -windowed\r\n')
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350")[1], ["-d3d9"])
            self.assertEqual((root / ".droiddeck-epic-args").read_bytes(), b'-epicusername="Some -d3d11" -windowed\r\n')
            (root / ".droiddeck-epic-args").write_bytes(b'-epicusername="Some One" -d3d11\r\n')
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350"), ({}, [], []))
            self.assertEqual((root / ".droiddeck-epic-args").read_bytes(), b'-epicusername="Some One" -d3d11\r\n')
            (root / ".droiddeck-epic-args").write_bytes(b'-epicusername="Some One" "-d3d11"\r\n')
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350"), ({}, [], []))
            self.assertEqual((root / ".droiddeck-epic-args").read_bytes(), b'-epicusername="Some One" "-d3d11"\r\n')
            (root / ".droiddeck-epic-args").write_bytes(b"-epicusername=O'Brien -d3d11\r\n")
            self.assertEqual(MODULE["engine_fixes"](str(launcher), [], "3648205350"), ({}, [], []))

    def test_store_launcher_resolves_the_game_executable_from_the_sidecar(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "BatmanArkhamCity"
            bin_dir = root / "Binaries/Win32"
            bin_dir.mkdir(parents=True)
            for name in ("Batman2.exe", "BatmanAC.exe"):
                (bin_dir / name).touch()
            launcher = root / ".droiddeck-launch.bat"
            launcher.touch()
            (root / ".droiddeck-store.json").write_text(json.dumps({
                "store": "epic", "id": "Egret", "title": "Batman Arkham City",
                "exe": "Binaries/Win32/Batman2.exe", "launcher": ".droiddeck-launch.bat",
            }))
            env, extra, notes = MODULE["engine_fixes"](str(launcher), [])
            self.assertEqual((env, extra), ({"FEX_X87REDUCEDPRECISION": "0"}, []))
            self.assertTrue(notes)

            home = Path(tmp) / "home"
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "shared": {"FEX_X87REDUCEDPRECISION": "1"}}))
            probe = home / "proton"
            probe.write_text("#!" + sys.executable + "\nimport os, sys\n"
                             "print(os.environ.get('FEX_X87REDUCEDPRECISION', ''))\n"
                             "print(sys.argv[2])\n")
            probe.chmod(0o755)
            base = {k: v for k, v in os.environ.items() if not k.startswith(("FEX_", "WINE", "PROTON", "DROIDDECK", "DD_", "STEAM"))}
            base.update(HOME=str(home), STEAM_COMPAT_DATA_PATH=str(home / "compatdata/3648205350"))
            result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun", str(launcher)],
                                    env=base, text=True, capture_output=True, check=True)
            self.assertEqual(result.stdout.splitlines(), ["0", str(launcher)])
            self.assertIn("Batman: Arkham City: FEX with full x87 precision", result.stderr)

            rebirth = Path(tmp) / "FF7Rebirth"
            rebirth_exe = rebirth / "End/Binaries/Win64/ff7rebirth_.exe"
            rebirth_exe.parent.mkdir(parents=True)
            rebirth_exe.touch()
            rebirth_launcher = rebirth / ".droiddeck-launch.bat"
            rebirth_launcher.touch()
            (rebirth / ".droiddeck-store.json").write_text(json.dumps({
                "store": "epic", "id": "ff7", "title": "FF7 Rebirth",
                "exe": r"End\Binaries\Win64\ff7rebirth_.exe", "launcher": ".droiddeck-launch.bat",
            }))
            self.assertEqual(MODULE["engine_fixes"](str(rebirth_launcher), [])[0], {"VKD3D_FEATURE_LEVEL": "12_2"})

    def test_store_launcher_ignores_missing_invalid_or_escaping_sidecar_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            outside = Path(tmp) / "Outside"
            outside.mkdir()
            outside_exe = outside / "BatmanAC.exe"
            outside_exe.touch()

            root = Path(tmp) / "Game"
            sub = root / "sub"
            sub.mkdir(parents=True)
            (root / "real.exe").touch()
            (sub / "nested.exe").touch()
            (root / "escape.exe").symlink_to(outside_exe)
            (root / "linkdir").symlink_to(outside)
            launcher = root / ".droiddeck-launch.bat"
            launcher.touch()
            sidecar = root / ".droiddeck-store.json"

            resolve = MODULE["store_game_exe"]
            self.assertEqual(resolve(str(launcher)), str(launcher))

            for payload in ("not-json", "[]", json.dumps({"exe": ""}), json.dumps({"exe": 123}),
                            json.dumps({"exe": "missing.exe"}), json.dumps({"exe": "sub"}),
                            json.dumps({"exe": "../Outside/BatmanAC.exe"}),
                            json.dumps({"exe": "sub/../real.exe"}),
                            json.dumps({"exe": r"sub\..\real.exe"}),
                            json.dumps({"exe": "linkdir/../real.exe"}),
                            json.dumps({"exe": "sub/../../Outside/BatmanAC.exe"}),
                            json.dumps({"exe": str(outside_exe)}),
                            json.dumps({"exe": r"C:\Windows\notepad.exe"}),
                            json.dumps({"exe": "escape.exe"})):
                with self.subTest(payload=payload):
                    sidecar.write_text(payload)
                    self.assertEqual(resolve(str(launcher)), str(launcher))

            sidecar.write_text(json.dumps({"exe": "real.exe"}))
            self.assertEqual(resolve(str(launcher)), str(root / "real.exe"))
            sidecar.write_text(json.dumps({"exe": "sub/nested.exe"}))
            self.assertEqual(resolve(str(launcher)), str(sub / "nested.exe"))
            other_bat = root / "custom.bat"
            other_bat.touch()
            self.assertEqual(resolve(str(other_bat)), str(other_bat))

    def test_securom_executables_get_x87_fip_unless_the_game_sets_jit_features(self):
        with tempfile.TemporaryDirectory() as tmp:
            fip = {"FEX_JITFEATURES": "enablex87fip"}
            exes = []
            for index, section in enumerate((b".cms_t", b".cms_d", b".securom")):
                game = Path(tmp) / ("Protected%d" % index)
                game.mkdir()
                exes.append(loader(game / "Game.exe", section=section))
            for exe in exes:
                for app_id in ("", "42"):
                    env, extra, notes = MODULE["engine_fixes"](exe, [], app_id)
                    self.assertEqual((env, extra), (fip, []))
                    self.assertTrue(notes)
            late = Path(tmp) / "Late"
            late.mkdir()
            self.assertEqual(MODULE["engine_fixes"](loader(late / "Game.exe", section=b".cms_t", pe=0xF00, data=0x1200),
                                                    [], ""), (fip, [], mock.ANY))
            plain = Path(tmp) / "Plain"
            plain.mkdir()
            for name, section in (("Game.exe", b".text"), ("Rsrc.exe", b".rsrc")):
                self.assertEqual(MODULE["engine_fixes"](loader(plain / name, section=section), [], "297860"),
                                 ({}, [], []))
            (plain / "Stub.exe").write_bytes(b"MZ")
            self.assertEqual(MODULE["engine_fixes"](str(plain / "Stub.exe"), [], ""), ({}, [], []))
            self.assertEqual(MODULE["engine_fixes"](str(plain / "Missing.exe"), [], ""), ({}, [], []))
            config = {"version": 1, "shared": {"FEX_X87REDUCEDPRECISION": "1"}}
            env = MODULE["engine_fixes"](exes[0], [], "")[0]
            self.assertEqual(MODULE["apply_config"]({}, config, "42", env),
                             {"FEX_X87REDUCEDPRECISION": "1", "FEX_JITFEATURES": "enablex87fip"})
            config["games"] = {"42": {"FEX_JITFEATURES": "off"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "42", env)["FEX_JITFEATURES"], "off")

    def test_inno_setup_installers_get_the_stability_preset_over_the_default(self):
        stability = {"FEX_TSOENABLED": "1", "FEX_VECTORTSOENABLED": "1", "FEX_MEMCPYSETTSOENABLED": "1",
                     "FEX_HALFBARRIERTSOENABLED": "1", "FEX_X87REDUCEDPRECISION": "0", "FEX_MULTIBLOCK": "0"}
        performance_tso = {"FEX_TSOENABLED": "1", "FEX_VECTORTSOENABLED": "0", "FEX_MEMCPYSETTSOENABLED": "0",
                           "FEX_HALFBARRIERTSOENABLED": "0", "FEX_X87REDUCEDPRECISION": "1", "FEX_MULTIBLOCK": "1"}

        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            table = bytes(64) + b"rDlPtS\xcd\xe6\xd7{\x0b*" + bytes(64)
            installers = [
                loader(folder / "setup.exe", table),
                loader(folder / "setup_game_1.0.exe", bytes(64) + b"nS5W7dT\x83\xaa\x1b\x0fj"),
                loader(folder / "old_setup.exe", legacy=True),
                loader(folder / "setup_far_header.exe", table, pe=0xF00, data=0x1200),
            ]
            for installer in installers:
                env, extra, notes = MODULE["engine_fixes"](installer, [])
                self.assertEqual((env, extra), (stability, []), installer)
                self.assertTrue(notes)
            config = {"version": 1, "shared": performance_tso}
            self.assertEqual({k: v for k, v in MODULE["apply_config"]({}, config, "42", env).items() if k in stability},
                             stability)
            config["games"] = {"42": {"FEX_MULTIBLOCK": "1"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "42", env)["FEX_MULTIBLOCK"], "1")

            not_installers = [
                loader(folder / "Game.exe", bytes(256)),
                loader(folder / "Game64.exe", table, machine=0x8664),
                loader(folder / "Data.exe", table, section=b".data"),
                loader(folder / "Late.exe", bytes(MODULE["INNO_RESOURCE_LIMIT"]) + table),
                folder / "missing.exe",
            ]
            (folder / "empty.exe").touch()
            not_installers.append(folder / "empty.exe")
            truncated = Path(installers[-1]).read_bytes()[:0xF00 + 24 + 0xE0 + 20]
            (folder / "truncated.exe").write_bytes(truncated)
            not_installers.append(folder / "truncated.exe")
            (folder / "notes.exe").write_bytes(b"rDlPtS\xcd\xe6\xd7{\x0b*")
            not_installers.append(folder / "notes.exe")
            for other in not_installers:
                self.assertEqual(MODULE["engine_fixes"](str(other), []), ({}, [], []), other)

            # The run verb skips engine_fixes; an installer started that way still gets Stability.
            probe = folder / "proton"
            probe.write_text("#!" + sys.executable + "\nimport json, os\nprint(json.dumps(dict(os.environ)))\n")
            probe.chmod(0o755)
            base = {**os.environ, **performance_tso, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": str(folder / "compatdata/42")}

            def run_verb(program):
                out = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "run", program],
                                     env=base, text=True, capture_output=True, check=True).stdout
                return {name: value for name, value in json.loads(out).items() if name in stability}

            self.assertEqual(run_verb(installers[0]), stability)
            self.assertEqual(run_verb(str(folder / "Game.exe")), performance_tso)
            config_path = folder / ".config/droiddeck/game-environment.json"
            config_path.parent.mkdir(parents=True)
            config_path.write_text(json.dumps({"version": 1, "shared": {"WINEESYNC": "1"}}))
            self.assertEqual(run_verb(installers[0]), stability)
            config_path.write_text(json.dumps({"version": 1, "games": {"42": {"FEX_MULTIBLOCK": "1"}}}))
            self.assertEqual(run_verb(installers[0]), {**stability, "FEX_MULTIBLOCK": "1"})
            config_path.write_text(json.dumps({"version": 1, "games": {"42": {"FEX_MULTIBLOCK": None}}}))
            self.assertNotIn("FEX_MULTIBLOCK", run_verb(installers[0]))

    def test_d3dgear_capture_hook_beside_the_game_is_turned_off(self):
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "The Crew 2"
            game.mkdir()
            for name in ("TheCrew2.exe", "TheCrew2_BE.exe", "d3dgear64.dll"):
                (game / name).touch()
            env, extra, notes = MODULE["engine_fixes"](str(game / "TheCrew2.exe"), [])
            self.assertEqual((env, extra), ({"WINEDLLOVERRIDES": "d3dgear64=d"}, []))
            self.assertTrue(notes)
            (game / "d3dgear64.dll").rename(game / "D3DGear64.DLL")
            self.assertEqual(MODULE["engine_fixes"](str(game / "TheCrew2.exe"), [])[0], {"WINEDLLOVERRIDES": "d3dgear64=d"})
            (game / "D3DGear64.DLL").unlink()
            self.assertEqual(MODULE["engine_fixes"](str(game / "TheCrew2.exe"), []), ({}, [], []))

    def test_doom_2016_keeps_the_swapchain_image_count_it_asks_for(self):
        with tempfile.TemporaryDirectory() as tmp:
            game = Path(tmp) / "DOOM (2016)"
            game.mkdir()
            for name in ("DOOMx64.exe", "DOOMx64vk.exe", "Galaxy64.dll"):
                (game / name).touch()
            images = {
                "GAMESCOPE_WSI_MIN_IMAGE_COUNT": None,
                "GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT": None,
                "vk_x11_strict_image_count": "true",
            }
            for exe in ("DOOMx64.exe", "DOOMx64vk.exe"):
                env, extra, notes = MODULE["engine_fixes"](str(game / exe), [])
                self.assertEqual((env, extra), (images, []))
                self.assertTrue(notes)
            launched = {"GAMESCOPE_WSI_MIN_IMAGE_COUNT": "8", "GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT": "1"}
            result = MODULE["apply_config"](launched, {"version": 1}, "3566086475", env)
            self.assertNotIn("GAMESCOPE_WSI_MIN_IMAGE_COUNT", result)
            self.assertNotIn("GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT", result)
            self.assertEqual(result["vk_x11_strict_image_count"], "true")
            config = {"version": 1, "games": {"3566086475": {"GAMESCOPE_WSI_MIN_IMAGE_COUNT": "3"}}}
            self.assertEqual(MODULE["apply_config"](launched, config, "3566086475", env)["GAMESCOPE_WSI_MIN_IMAGE_COUNT"], "3")
            eternal = Path(tmp) / "DOOMEternal"
            eternal.mkdir()
            (eternal / "DOOMEternalx64vk.exe").touch()
            self.assertEqual(MODULE["engine_fixes"](str(eternal / "DOOMEternalx64vk.exe"), []), ({}, [], []))
            other = Path(tmp) / "Other"
            other.mkdir()
            for name in ("Other.exe", "DOOMx64vk.exe"):
                (other / name).touch()
            self.assertEqual(MODULE["engine_fixes"](str(other / "Other.exe"), []), ({}, [], []))

    def test_dll_overrides_from_several_fixes_are_all_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            for name in ("Game.exe", "Game.pck", "GodotSharp.dll", "libsentry.windows.release.x86_64.dll", "d3dgear64.dll"):
                (Path(tmp) / name).touch()
            env = MODULE["engine_fixes"](str(Path(tmp) / "Game.exe"), [])[0]
            self.assertEqual(env["WINEDLLOVERRIDES"], "libsentry.windows.release.x86_64=d;d3dgear64=d")

    def test_black_ops_iii_and_dark_souls_remastered_skip_protonfixes(self):
        for exe in ("/game/Call of Duty Black Ops III/BlackOps3.exe", "/game/DARK SOULS REMASTERED/DarkSoulsRemastered.exe"):
            env, extra, notes = MODULE["engine_fixes"](exe, [])
            self.assertEqual((env, extra), ({"PROTONFIXES_DISABLE": "1"}, []))
            self.assertTrue(notes)
        self.assertEqual(MODULE["engine_fixes"]("/game/Game/DarkSoulsII.exe", []), ({}, [], []))

    def test_black_ops_ii_starts_with_steam_exec_handling(self):
        for exe in ("/game/Call of Duty Black Ops II/t6zm.exe", "/game/Call of Duty Black Ops II/t6mp.exe", "/game/Call of Duty Black Ops II/t6sp.exe"):
            env, extra, notes = MODULE["engine_fixes"](exe, [])
            self.assertEqual((env, extra), ({"WINESTEAMNOEXEC": "0"}, []))
            self.assertTrue(notes)
        self.assertEqual(MODULE["engine_fixes"]("/game/Game/Other.exe", [], "202990")[0], {"WINESTEAMNOEXEC": "0"})
        self.assertEqual(MODULE["engine_fixes"]("/game/Game/Other.exe", []), ({}, [], []))

    def test_little_nightmares_keeps_its_render_thread(self):
        env, extra, notes = MODULE["engine_fixes"]("/game/Little Nightmares/Atlas/Binaries/Win64/LittleNightmares.exe", [])
        self.assertEqual((env, extra), ({"PROTONFIXES_DISABLE": "1"}, []))
        self.assertTrue(notes)
        self.assertEqual(MODULE["engine_fixes"]("/game/Little Nightmares II/Moonlight/Binaries/Win64/LittleNightmaresII.exe", []), ({}, [], []))

    def test_detroit_become_human_spoofs_amd_vk_vendor(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "Detroit Become Human" / "DetroitBecomeHuman.exe"
            exe.parent.mkdir(parents=True)
            exe.touch()
            other = Path(tmp) / "Other" / "OtherGame.exe"
            other.parent.mkdir(parents=True)
            other.touch()

            env, extra, notes = MODULE["engine_fixes"](str(exe), [], "1222140")
            self.assertEqual((env, extra), ({"force_vk_vendor": "0x1002"}, []))
            self.assertTrue(any("Detroit: Become Human" in note for note in notes))

            env_stem, extra_stem, _ = MODULE["engine_fixes"](str(exe), [], "")
            self.assertEqual((env_stem, extra_stem), ({"force_vk_vendor": "0x1002"}, []))

            env_id, extra_id, _ = MODULE["engine_fixes"](str(other), [], "1222140")
            self.assertEqual((env_id, extra_id), ({"force_vk_vendor": "0x1002"}, []))

            env_other, extra_other, _ = MODULE["engine_fixes"](str(other), [], "999999")
            self.assertEqual((env_other, extra_other), ({}, []))

    def test_non_steam_redacted_spoofs_steaminput_vidpid(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "REDACTED"
            shipping = root / "Redacted/Binaries/Win64/Redacted-Win64-Shipping.exe"
            shipping.parent.mkdir(parents=True)
            shipping.touch()
            wrapper = root / "Redacted.exe"
            wrapper.touch()
            launcher = root / ".droiddeck-launch.bat"
            launcher.touch()
            (root / ".droiddeck-store.json").write_text(json.dumps({
                "store": "epic", "id": "98614687b212444c9ff0d42095f56cb3", "title": "[REDACTED]",
                "exe": "Redacted.exe", "launcher": ".droiddeck-launch.bat",
            }))

            for exe in (launcher, wrapper, shipping):
                for app_id in ("", "2690122162"):
                    env, extra, notes = MODULE["engine_fixes"](str(exe), [], app_id)
                    self.assertEqual((env, extra), ({"PROTON_SPOOF_STEAMINPUT_VIDPID": "1"}, []), (exe, app_id))
                    self.assertTrue(notes)

            for exe in (wrapper, shipping):
                self.assertEqual(MODULE["engine_fixes"](str(exe), [], "2229940"), ({}, [], []))

            unrelated = Path(tmp) / "Other/Redacted.exe"
            unrelated.parent.mkdir()
            unrelated.touch()
            self.assertEqual(MODULE["engine_fixes"](str(unrelated), [], "2690122162"), ({}, [], []))

            config = {"version": 1, "shared": {"PROTON_SPOOF_STEAMINPUT_VIDPID": "0"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "2690122162", env)["PROTON_SPOOF_STEAMINPUT_VIDPID"], "1")
            config["games"] = {"2690122162": {"PROTON_SPOOF_STEAMINPUT_VIDPID": "0"}}
            self.assertEqual(MODULE["apply_config"]({}, config, "2690122162", env)["PROTON_SPOOF_STEAMINPUT_VIDPID"], "0")
            config["games"] = {"2690122162": {"PROTON_SPOOF_STEAMINPUT_VIDPID": None}}
            self.assertNotIn("PROTON_SPOOF_STEAMINPUT_VIDPID", MODULE["apply_config"]({}, config, "2690122162", env))

    def test_game_cores_are_parsed_from_lists_and_ranges(self):
        parse = MODULE["parse_cores"]
        self.assertEqual(parse("0-3,6"), {0, 1, 2, 3, 6})
        self.assertEqual(parse(" 4, 5 "), {4, 5})
        for bad in ("", "a", "3-1", "1,,2", "-1", "1-"):
            self.assertIsNone(parse(bad), bad)

    def test_a_profiles_game_cores_pin_the_game_within_the_online_cores(self):
        calls = []
        os_mod = MODULE["os"]
        with mock.patch.dict(MODULE["game_cores"].__globals__, {"online_cores": lambda: {0, 1, 2, 3, 4, 5, 6, 7}}), \
                mock.patch.object(os_mod, "sched_setaffinity", side_effect=lambda pid, cores: calls.append(set(cores)), create=True):
            MODULE["game_cores"]({"DROIDDECK_GAME_CORES": "0-2,9"})
            MODULE["game_cores"]({"DROIDDECK_GAME_CORES": "junk"})
            MODULE["game_cores"]({"DROIDDECK_GAME_CORES": "12-13"})
            MODULE["game_cores"]({})
        self.assertEqual(calls, [{0, 1, 2}])
        self.assertEqual(MODULE["parse_cores"]("0,2-7"), {0, 2, 3, 4, 5, 6, 7})

    def test_windows_games_see_only_the_cores_they_are_pinned_to(self):
        os_mod = MODULE["os"]
        online = {"online_cores": lambda: {0, 1, 2, 3, 4, 5, 6, 7}}
        cases = [
            ({"DD_GAME_CPUS": "6,7"}, {6, 7}, "2:6,7", "2:6,7"),
            ({"DROIDDECK_GAME_CORES": "0-2"}, {0, 1, 2}, "3:0,1,2", "3:0,1,2"),
            ({"DD_GAME_CPUS": "0-7"}, set(range(8)), None, None),
            ({}, {6, 7}, None, None),
            ({"DD_GAME_CPUS": "6,7", "WINE_CPU_TOPOLOGY": "4:0,1,2,3"}, {6, 7}, "4:0,1,2,3", "4:0,1,2,3"),
            ({"WINE_CPU_TOPOLOGY": "2:0,1"}, set(range(8)), "2:0,1", "2:0,1"),
            ({"DD_GAME_CPUS": "6,7", "WINE_CPU_TOPOLOGY": ""}, {6, 7}, "", None),
            ({"DD_GAME_CPUS": "6,7", "PROTON_CPU_TOPOLOGY": "1:7"}, {6, 7}, None, "1:7"),
            ({"DD_GAME_CPUS": "9"}, {9}, None, None),
        ]
        for env, affinity, expected, proton in cases:
            env["DROIDDECK_FASTEST_CORES"] = "0"
            with mock.patch.dict(MODULE["cpu_topology"].__globals__, online), \
                    mock.patch.object(MODULE["allowed_cores"], "__defaults__", ("/missing/status",)), \
                    mock.patch.object(os_mod, "sched_getaffinity", return_value=affinity, create=True):
                MODULE["cpu_topology"](env)
            self.assertEqual(env.get("WINE_CPU_TOPOLOGY"), expected, env)
            self.assertEqual(env.get("PROTON_CPU_TOPOLOGY"), proton, env)

    def test_only_games_get_the_larger_swapchain(self):
        game = {"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/945360"}
        self.assertTrue(MODULE["game_images"](game))
        self.assertEqual(game["GAMESCOPE_WSI_MIN_IMAGE_COUNT"], "8")
        self.assertEqual(game["GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT"], "0")
        own = {"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/945360", "GAMESCOPE_WSI_MIN_IMAGE_COUNT": "3",
               "GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT": "1"}
        MODULE["game_images"](own)
        self.assertEqual(own["GAMESCOPE_WSI_MIN_IMAGE_COUNT"], "3")
        self.assertEqual(own["GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT"], "1")
        for env in ({}, {"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/0"}):
            self.assertFalse(MODULE["game_images"](env))
            self.assertNotIn("GAMESCOPE_WSI_MIN_IMAGE_COUNT", env)

    def test_opengl_games_do_not_wait_for_the_screen_refresh(self):
        cases = [
            ({}, "0"),
            ({"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/-686078602"}, "0"),
            ({"vblank_mode": "2"}, "2"),
            ({"vblank_mode": ""}, ""),
            ({"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/0"}, None),
            ({"STEAM_COMPAT_DATA_PATH": ""}, None),
        ]
        for env, expected in cases:
            env.setdefault("STEAM_COMPAT_DATA_PATH", "/steam/compatdata/3608888694")
            added = expected == "0" and "vblank_mode" not in env
            self.assertEqual(MODULE["gl_vsync"](env), added, env)
            self.assertEqual(env.get("vblank_mode"), expected, env)
        said = "OpenGL does not wait for the screen refresh"
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / "probe"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('vblank_mode', 'unset'))\n")
            probe.chmod(0o755)
            config = Path(tmp) / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            for inherited, edits, expected in (({}, None, "0"), ({"vblank_mode": "3"}, None, "3"),
                                               ({}, {"vblank_mode": None}, "unset"), ({}, {"vblank_mode": "2"}, "2"),
                                               ({"vblank_mode": "3"}, {"vblank_mode": None}, "unset")):
                with self.subTest(inherited=inherited, edits=edits):
                    config.write_text(json.dumps({"version": 1, "games": {"42": edits or {}}}))
                    env = {name: value for name, value in os.environ.items() if name != "vblank_mode"}
                    env.update(HOME=tmp, STEAM_COMPAT_DATA_PATH="/compatdata/42", **inherited)
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun"],
                                            env=env, text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.strip(), expected)
                    self.assertEqual(said in result.stderr, expected == "0" and not inherited, result.stderr)

    def test_teardown_keeps_its_own_vsync_unless_the_player_chose(self):
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / "probe"
            probe.write_text("#!" + sys.executable + "\nimport os\nprint(os.environ.get('vblank_mode', 'unset'))\n")
            probe.chmod(0o755)
            game = Path(tmp) / "Teardown/teardown.exe"
            game.parent.mkdir()
            game.write_bytes(b"MZ")
            config = Path(tmp) / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            for inherited, edits, shared, expected in (({}, None, None, "2"), ({"vblank_mode": "0"}, None, None, "0"),
                                                       ({}, {"vblank_mode": "1"}, None, "1"),
                                                       ({}, None, {"vblank_mode": "1"}, "1")):
                with self.subTest(inherited=inherited, edits=edits, shared=shared):
                    config.write_text(json.dumps({"version": 1, "shared": shared or {}, "games": {"1167630": edits or {}}}))
                    env = {name: value for name, value in os.environ.items() if name != "vblank_mode"}
                    env.update(HOME=tmp, STEAM_COMPAT_DATA_PATH="/compatdata/1167630", **inherited)
                    result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun", str(game)],
                                            env=env, text=True, capture_output=True, check=True)
                    self.assertEqual(result.stdout.strip(), expected, result.stderr)

    def test_windows_cpu_0_is_the_fastest_core(self):
        os_mod = MODULE["os"]
        pocket_fit = {0: 379, 1: 379, 2: 923, 3: 923, 4: 923, 5: 867, 6: 867, 7: 1024}
        every = set(range(8))
        with tempfile.TemporaryDirectory() as tmp:
            proton = Path(tmp) / "proton"
            proton.write_text('default_cpu_limit = {\n    "19900"     :  "16",  # Far Cry 2\n'
                              '    "2229830"   :  "1",   # Command & Conquer\n    "11440"     :  "4",   # DiRT\n'
                              '    "1038250"   :  "P",   # DIRT 5\n    "618970"    :  4,     # Outcast, written as Proton 10 does\n'
                              '}\n\nother = {\n    "620"       :  "2",\n}\n')
            command = [str(proton), "waitforexitandrun", "/game/game.exe"]
            cases = [
                ({}, every, pocket_fit, "8:7,2,3,4,5,6,0,1", "8:7,2,3,4,5,6,0,1"),
                ({"DD_GAME_CPUS": "6,7"}, {6, 7}, pocket_fit, "2:7,6", "2:7,6"),
                ({"DROIDDECK_GAME_CORES": "0-2"}, {0, 1, 2}, pocket_fit, "3:2,0,1", "3:2,0,1"),
                ({"DD_GAME_CPUS": "0-7"}, every, pocket_fit, "8:7,2,3,4,5,6,0,1", "8:7,2,3,4,5,6,0,1"),
                ({"WINE_CPU_TOPOLOGY": "2:0,1"}, every, pocket_fit, "2:0,1", "2:0,1"),
                ({"WINE_CPU_TOPOLOGY": ""}, every, pocket_fit, "", None),
                ({"PROTON_CPU_TOPOLOGY": "1:0"}, every, pocket_fit, None, "1:0"),
                ({"DROIDDECK_FASTEST_CORES": "0"}, every, pocket_fit, None, None),
                ({"SteamGameId": "2229830"}, every, pocket_fit, "1:7", "1:7"),
                ({"SteamGameId": "11440"}, every, pocket_fit, "4:7,2,3,4", "4:7,2,3,4"),
                ({"SteamGameId": "19900"}, every, pocket_fit, "8:7,2,3,4,5,6,0,1", "8:7,2,3,4,5,6,0,1"),
                ({"SteamGameId": "1038250"}, every, pocket_fit, None, None),
                ({"SteamGameId": "618970"}, every, pocket_fit, "4:7,2,3,4", "4:7,2,3,4"),
                ({"SteamGameId": "620"}, every, pocket_fit, "8:7,2,3,4,5,6,0,1", "8:7,2,3,4,5,6,0,1"),
                ({"SteamGameId": "2229830", "DD_GAME_CPUS": "0,1"}, {0, 1}, pocket_fit, "2:0,1", "2:0,1"),
                ({"SteamGameId": "2229830", "DROIDDECK_GAME_CORES": "12-13"}, every, pocket_fit, "1:7", "1:7"),
                ({"SteamGameId": "11440", "DD_GAME_CPUS": "0-7"}, every, pocket_fit, "4:7,2,3,4", "4:7,2,3,4"),
                ({}, every, {core: 100 for core in every}, None, None),
                ({}, every, None, None, None),
                ({"SteamGameId": "11440"}, every, None, "4:0,1,2,3", "4:0,1,2,3"),
                ({"DD_GAME_CPUS": "9"}, {9}, pocket_fit, None, None),
            ]
            cases += [
                ({"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/0"}, every, pocket_fit, None, None),
                ({"STEAM_COMPAT_DATA_PATH": ""}, every, pocket_fit, None, None),
                ({"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/0", "DD_GAME_CPUS": "6,7"}, {6, 7}, pocket_fit, "2:6,7", "2:6,7"),
            ]
            for env, affinity, speeds, expected, proton_topology in cases:
                env.setdefault("STEAM_COMPAT_DATA_PATH", "/steam/compatdata/3608888694")
                with mock.patch.dict(MODULE["cpu_topology"].__globals__, {"online_cores": lambda: every}), \
                        mock.patch.dict(MODULE["fastest_first"].__globals__, {"core_speeds": lambda cores, speeds=speeds: speeds}), \
                        mock.patch.object(MODULE["allowed_cores"], "__defaults__", ("/missing/status",)), \
                        mock.patch.object(os_mod, "sched_getaffinity", return_value=affinity, create=True):
                    MODULE["cpu_topology"](env, command)
                self.assertEqual(env.get("WINE_CPU_TOPOLOGY"), expected, env)
                self.assertEqual(env.get("PROTON_CPU_TOPOLOGY"), proton_topology, env)
            self.assertIsNone(MODULE["proton_cpu_limit"](["/missing/proton"], {"SteamGameId": "11440"}))
            self.assertIsNone(MODULE["proton_cpu_limit"](command, {}))
            self.assertEqual(MODULE["proton_cpu_limit"](command, {"SteamGameId": "1038250"}), "P")
            self.assertEqual(MODULE["proton_cpu_limit"](command, {"SteamGameId": "618970"}), 4)

    def test_windows_sees_the_same_cores_while_android_pauses_some(self):
        os_mod = MODULE["os"]
        kalama = {0: 411, 1: 411, 2: 411, 3: 869, 4: 869, 5: 869, 6: 869, 7: 1024}
        every = set(range(8))
        cases = [
            ({}, "0-7", {3, 4, 5, 6}, "8:7,3,4,5,6,0,1,2"),
            ({}, "0-7", {0, 1, 2, 3, 4, 5, 7}, "8:7,3,4,5,6,0,1,2"),
            ({}, "0-7", every, "8:7,3,4,5,6,0,1,2"),
            ({"DD_GAME_CPUS": "6,7"}, "6-7", {6}, "2:7,6"),
            ({"DROIDDECK_GAME_CORES": "3-7"}, "3-7", {3, 4, 5}, "5:7,3,4,5,6"),
            ({}, "0-9", {3, 4}, "8:7,3,4,5,6,0,1,2"),
            ({"DROIDDECK_FASTEST_CORES": "0"}, "0-7", {3, 4, 5, 6}, "8:0,1,2,3,4,5,6,7"),
            ({"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/0"}, "0-7", {3, 4, 5, 6}, "8:0,1,2,3,4,5,6,7"),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            status = Path(tmp) / "status"
            for env, allowed, active, expected in cases:
                env.setdefault("STEAM_COMPAT_DATA_PATH", "/steam/compatdata/1687950")
                status.write_text("Name:\tpython3\nCpus_allowed:\tff\nCpus_allowed_list:\t%s\n" % allowed)
                with mock.patch.dict(MODULE["cpu_topology"].__globals__, {"online_cores": lambda: every}), \
                        mock.patch.dict(MODULE["fastest_first"].__globals__, {"core_speeds": lambda cores: kalama}), \
                        mock.patch.object(MODULE["allowed_cores"], "__defaults__", (str(status),)), \
                        mock.patch.object(os_mod, "sched_getaffinity", return_value=active, create=True):
                    MODULE["cpu_topology"](env, ["/missing/proton", "waitforexitandrun", "/game/P5R.exe"])
                self.assertEqual(env.get("WINE_CPU_TOPOLOGY"), expected, (env, allowed, active))
                self.assertEqual(env.get("PROTON_CPU_TOPOLOGY"), expected, (env, allowed, active))

    def test_allowed_cores_read_the_tasks_mask_before_the_active_one(self):
        os_mod = MODULE["os"]
        allowed = MODULE["allowed_cores"]
        with tempfile.TemporaryDirectory() as tmp:
            status = Path(tmp) / "status"
            with mock.patch.object(os_mod, "sched_getaffinity", return_value={3, 4}, create=True):
                status.write_text("Cpus_allowed_list:\t0-2,4,6-7\n")
                self.assertEqual(allowed(str(status)), {0, 1, 2, 4, 6, 7})
                for text in ("Name:\tpython3\n", "Cpus_allowed_list:\t\n", "Cpus_allowed_list:\tjunk\n"):
                    status.write_text(text)
                    self.assertEqual(allowed(str(status)), {3, 4}, text)
                self.assertEqual(allowed(str(Path(tmp) / "missing")), {3, 4})

    def test_cores_the_kernel_halts_for_now_stay_visible_to_windows(self):
        os_mod = MODULE["os"]
        thor = {0: 325, 1: 325, 2: 325, 3: 870, 4: 870, 5: 870, 6: 870, 7: 1024}
        every = set(range(8))
        halted = every - {5, 7}
        with tempfile.TemporaryDirectory() as tmp:
            proton = Path(tmp) / "proton"
            proton.write_text('default_cpu_limit = {\n    "11440"     :  "4",\n    "1038250"   :  "P",\n}\n')
            command = [str(proton), "waitforexitandrun", "/game/game.exe"]
            cases = [
                ({}, every, halted, "8:7,3,4,5,6,0,1,2"),
                ({"DD_GAME_CPUS": "0-7"}, every, halted, "8:7,3,4,5,6,0,1,2"),
                ({"DD_GAME_CPUS": "0-7", "DROIDDECK_FASTEST_CORES": "0"}, every, halted, "8:0,1,2,3,4,5,6,7"),
                ({"DROIDDECK_FASTEST_CORES": "0"}, every, halted, "8:0,1,2,3,4,5,6,7"),
                ({"STEAM_COMPAT_DATA_PATH": "/steam/compatdata/0"}, every, halted, "8:0,1,2,3,4,5,6,7"),
                ({"SteamGameId": "11440"}, every, halted, "4:7,3,4,5"),
                ({"DD_GAME_CPUS": "6,7", "DROIDDECK_FASTEST_CORES": "0"}, {6, 7}, {6}, "2:6,7"),
                ({"SteamGameId": "1038250"}, every, halted, None),
                ({"DROIDDECK_FASTEST_CORES": "0"}, {0, 1, 2, 3}, {0, 1, 2}, "4:0,1,2,3"),
                ({"DROIDDECK_FASTEST_CORES": "0"}, {0, 1, 2, 3}, {0, 1, 2, 3}, None),
                ({"DROIDDECK_FASTEST_CORES": "0"}, {9}, set(), None),
                ({"DROIDDECK_FASTEST_CORES": "0"}, every, every, None),
                ({"WINE_CPU_TOPOLOGY": "2:0,1"}, every, halted, "2:0,1"),
                ({"WINE_CPU_TOPOLOGY": ""}, every, halted, ""),
            ]
            for env, allowed, visible, expected in cases:
                env.setdefault("STEAM_COMPAT_DATA_PATH", "/steam/compatdata/3608888694")
                with mock.patch.dict(MODULE["cpu_topology"].__globals__, {"online_cores": lambda: every,
                                                                          "allowed_cores": lambda allowed=allowed: allowed}), \
                        mock.patch.dict(MODULE["fastest_first"].__globals__, {"core_speeds": lambda cores: thor}), \
                        mock.patch.object(os_mod, "sched_getaffinity", return_value=visible, create=True):
                    MODULE["cpu_topology"](env, command)
                self.assertEqual(env.get("WINE_CPU_TOPOLOGY"), expected, env)

    def test_offline_cores_stay_out_of_the_windows_cpu_topology(self):
        os_mod = MODULE["os"]
        thor = {0: 325, 1: 325, 2: 325, 3: 870, 4: 870, 5: 870, 6: 870, 7: 1024}
        every = set(range(8))
        online = every - {7}
        halted = online - {5}
        gap = every - {6}
        cases = [
            ({}, online, every, online, "7:3,4,5,6,0,1,2"),
            ({}, online, every, halted, "7:3,4,5,6,0,1,2"),
            ({"DROIDDECK_FASTEST_CORES": "0"}, online, every, online, None),
            ({"DROIDDECK_FASTEST_CORES": "0"}, online, every, halted, "7:0,1,2,3,4,5,6"),
            ({"DROIDDECK_FASTEST_CORES": "0"}, online, {7}, set(), None),
            ({}, gap, every, gap, None),
            ({}, gap, every, gap - {7}, None),
            ({"DROIDDECK_FASTEST_CORES": "0"}, gap, every, gap - {7}, None),
            ({"DD_GAME_CPUS": "0-3", "DROIDDECK_FASTEST_CORES": "0"}, gap, {0, 1, 2, 3}, {0, 1, 2}, "4:0,1,2,3"),
        ]
        for env, online, allowed, visible, expected in cases:
            env.setdefault("STEAM_COMPAT_DATA_PATH", "/steam/compatdata/3608888694")
            with mock.patch.dict(MODULE["cpu_topology"].__globals__, {"online_cores": lambda online=online: online,
                                                                      "allowed_cores": lambda allowed=allowed: allowed}), \
                    mock.patch.dict(MODULE["fastest_first"].__globals__, {"core_speeds": lambda cores: thor}), \
                    mock.patch.object(os_mod, "sched_getaffinity", return_value=visible, create=True):
                MODULE["cpu_topology"](env)
            self.assertEqual(env.get("WINE_CPU_TOPOLOGY"), expected, env)

    def test_core_speeds_read_capacity_then_top_clock(self):
        with tempfile.TemporaryDirectory() as tmp:
            for core, capacity, clock in ((0, "379", "2265600"), (1, None, "3302400")):
                folder = Path(tmp) / ("cpu%d" % core) / "cpufreq"
                folder.mkdir(parents=True)
                (folder / "cpuinfo_max_freq").write_text(clock + "\n")
                if capacity:
                    (folder.parent / "cpu_capacity").write_text(capacity + "\n")
            speeds = MODULE["core_speeds"]
            self.assertEqual(speeds([0], tmp), {0: 379})
            self.assertEqual(speeds([0, 1], tmp), {0: 2265600, 1: 3302400})
            self.assertIsNone(speeds([0, 2], tmp))

    def test_titles_with_former_feature_level_workarounds_keep_detected_capabilities(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            names = (
                "StellarBlade/SB.exe", "StellarBlade/.droiddeck-launch.bat",
                "StellarBlade/SB/Binaries/Win64/SB-Win64-Shipping.exe",
                "Caravan/CaravanSandWitch.exe", "Caravan/.droiddeck-launch.bat",
                "Caravan/CaravanSandWitch/Binaries/Win64/CaravanSandWitch-Win64-Shipping.exe",
                "RoboCop/RoboCop.exe", "RoboCop/RoboCop/Binaries/Win64/RoboCop-Win64-Shipping.exe",
                "ReSkate/Skate.exe", "ReSkate/ReSkate.dll", "ReSkate/ReSkateLauncher.exe",
                "Cyberpunk/REDprelauncher.exe", "Cyberpunk/bin/x64/Cyberpunk2077.exe",
            )
            for name in names:
                p = root / name
                p.parent.mkdir(parents=True, exist_ok=True)
                p.touch()
            for name in names:
                if name.endswith(".dll"):
                    continue
                env, extra, notes = MODULE["engine_fixes"](str(root / name), [])
                self.assertNotIn("VKD3D_FEATURE_LEVEL", env, name)
                self.assertNotIn("VKD3D_SHADER_MODEL", env, name)
                for values in ({}, {"VKD3D_FEATURE_LEVEL": "12_2", "VKD3D_SHADER_MODEL": "6_9"}):
                    config = {"version": 1, "shared": values}
                    self.assertEqual(MODULE["apply_config"]({}, config, "42", env), values, name)
                    config = {"version": 1, "shared": {}, "games": {"42": values}}
                    self.assertEqual(MODULE["apply_config"]({}, config, "42", env), values, name)

    def test_ff7_rebirth_runs_at_feature_level_12_2_unless_the_game_overrides_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "FINAL FANTASY VII REBIRTH"
            game = root / "End/Binaries/Win64/ff7rebirth_.exe"
            game.parent.mkdir(parents=True)
            for exe in (root / "ff7rebirth.exe", game):
                exe.touch()
                env, extra, notes = MODULE["engine_fixes"](str(exe), [])
                self.assertEqual(env, {"VKD3D_FEATURE_LEVEL": "12_2"}, exe.name)
                self.assertTrue(notes)
                config = {"version": 1, "shared": {}, "games": {"42": {"VKD3D_FEATURE_LEVEL": "12_1"}}}
                self.assertEqual(MODULE["apply_config"]({}, config, "42", env), {"VKD3D_FEATURE_LEVEL": "12_1"})

    def test_kcd2_runs_at_feature_level_12_2_by_app_id_unless_the_game_overrides_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "Bin/Win64MasterMasterSteamPGO/KingdomCome.exe"
            exe.parent.mkdir(parents=True)
            exe.touch()
            env, extra, notes = MODULE["engine_fixes"](str(exe), [], "1771300")
            self.assertEqual(env, {"VKD3D_FEATURE_LEVEL": "12_2", "VKD3D_SHADER_MODEL": "6_9"})
            self.assertTrue(notes)
            config = {"version": 1, "shared": {}, "games": {"1771300": {"VKD3D_FEATURE_LEVEL": "12_1"}}}
            self.assertEqual(MODULE["apply_config"]({}, config, "1771300", env), {"VKD3D_FEATURE_LEVEL": "12_1", "VKD3D_SHADER_MODEL": "6_9"})
            self.assertEqual(MODULE["engine_fixes"](str(exe), [], "42")[0], {})

    def test_hades_ii_runs_at_feature_level_12_2_from_steam_and_xbox_unless_the_game_overrides_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            for exe in (Path(tmp) / "Hades II/Ship/Hades2.exe", Path(tmp) / "Xbox/Hades II/Hades2.exe"):
                exe.parent.mkdir(parents=True)
                exe.touch()
                env, extra, notes = MODULE["engine_fixes"](str(exe), [])
                self.assertEqual(env, {"VKD3D_FEATURE_LEVEL": "12_2"}, str(exe))
                self.assertTrue(notes)
                config = {"version": 1, "shared": {}, "games": {"42": {"VKD3D_FEATURE_LEVEL": "12_1"}}}
                self.assertEqual(MODULE["apply_config"]({}, config, "42", env), {"VKD3D_FEATURE_LEVEL": "12_1"})
            self.assertEqual(MODULE["engine_fixes"]("/game/Hades/x64/Hades.exe", [])[0], {})

    def test_unity_players_keep_tso_over_the_preset(self):
        with tempfile.TemporaryDirectory() as tmp:
            def game(*names):
                for name in names:
                    (Path(tmp) / name).parent.mkdir(parents=True, exist_ok=True)
                    (Path(tmp) / name).touch()
                return str(Path(tmp) / names[0])

            il2cpp = game("Megabonk/Megabonk.x86_64", "Megabonk/UnityPlayer.so", "Megabonk/GameAssembly.so")
            mono = game("Mono/Game.x86_64", "Mono/UnityPlayer.so")
            windows = game("Crab Game/Crab Game.exe", "Crab Game/UnityPlayer.dll", "Crab Game/GameAssembly.dll")
            windows_mono = game("RoR2/Risk of Rain 2.exe", "RoR2/UnityPlayer.dll", "RoR2/MonoBleedingEdge/mono-2.0-bdwgc.dll")
            for exe in (il2cpp, mono, windows, windows_mono):
                env, extra, notes = MODULE["engine_fixes"](exe, [])
                self.assertEqual((env, extra, notes), ({"FEX_TSOENABLED": "1"}, [], ["Unity: FEX with TSO"]))
            performance = {"version": 1, "shared": {"FEX_TSOENABLED": "0", "FEX_VECTORTSOENABLED": "0"}}
            result = MODULE["apply_config"]({}, performance, "3405340", env)
            self.assertEqual((result["FEX_TSOENABLED"], result["FEX_VECTORTSOENABLED"]), ("1", "0"))
            performance["games"] = {"3405340": {"FEX_TSOENABLED": "0"}}
            self.assertEqual(MODULE["apply_config"]({}, performance, "3405340", env)["FEX_TSOENABLED"], "0")

    def test_mono_games_keep_fex_code_tracking_over_the_preset(self):
        with tempfile.TemporaryDirectory() as tmp:
            def game(*names):
                for name in names:
                    (Path(tmp) / name).parent.mkdir(parents=True, exist_ok=True)
                    (Path(tmp) / name).touch()
                return str(Path(tmp) / names[0])

            current = game("ULTRAKILL/ULTRAKILL.exe", "ULTRAKILL/UnityPlayer.dll",
                           "ULTRAKILL/MonoBleedingEdge/EmbedRuntime/mono-2.0-bdwgc.dll")
            legacy = game("Old/Old.exe", "Old/Old_Data/Mono/mono.dll")
            store = game("Store/.droiddeck-launch.bat", "Store/Bin/Old.exe", "Store/Bin/Old_Data/Mono/mono.dll")
            (Path(tmp) / "Store/.droiddeck-store.json").write_text('{"exe": "Bin\\\\Old.exe"}')
            il2cpp = game("Crab Game/Crab Game.exe", "Crab Game/UnityPlayer.dll", "Crab Game/GameAssembly.dll")
            for exe in (current, legacy, store):
                env = {"FEX_SMCCHECKS": "none", "FEX_TSOENABLED": "0"}
                self.assertTrue(MODULE["mono_code_tracking"](exe, env), exe)
                self.assertEqual(env, {"FEX_SMCCHECKS": "mtrack", "FEX_TSOENABLED": "0"})
            for exe, value in ((il2cpp, "none"), (current, "full"), (current, None)):
                env = {} if value is None else {"FEX_SMCCHECKS": value}
                before = dict(env)
                self.assertIsNone(MODULE["mono_code_tracking"](exe, env))
                self.assertEqual(env, before)

    def test_a_new_fix_only_needs_registering(self):
        with tempfile.TemporaryDirectory() as tmp:
            (Path(tmp) / "Game.exe").touch()
            (Path(tmp) / "engine.dll").touch()
            check = lambda game: ({"ENGINE": "1"}, ["--flag"], "engine") if "engine.dll" in game.files else None
            MODULE["FIXES"].append(check)
            try:
                self.assertEqual(MODULE["engine_fixes"](str(Path(tmp) / "Game.exe"), []), ({"ENGINE": "1"}, ["--flag"], ["engine"]))
            finally:
                MODULE["FIXES"].remove(check)

    def test_engine_fixes_sit_between_shared_and_game_profiles(self):
        env = {"WINEDLLOVERRIDES": "dxgi=n"}
        fixes = {"FEX_MULTIBLOCK": "0", "WINEDLLOVERRIDES": "libsentry=d"}
        config = {"version": 1, "shared": {"FEX_MULTIBLOCK": "1"}, "games": {"42": {"FEX_TSOENABLED": "0"}}}
        result = MODULE["apply_config"](env, config, "42", {**fixes, "FEX_TSOENABLED": "1"})
        self.assertEqual(result["FEX_MULTIBLOCK"], "0")
        self.assertEqual(result["FEX_TSOENABLED"], "0")
        self.assertEqual(result["WINEDLLOVERRIDES"], "dxgi=n;libsentry=d")

    def test_game_dll_overrides_follow_droiddecks_own(self):
        fixes = {"WINEDLLOVERRIDES": "msvcp100=n,b"}
        config = {"version": 1, "shared": {}, "games": {"42": {"WINEDLLOVERRIDES": "windowscodecs,windowscodecsext=n"}}}
        result = MODULE["apply_config"]({}, config, "42", fixes)
        self.assertEqual(result["WINEDLLOVERRIDES"], "msvcp100=n,b;windowscodecs,windowscodecsext=n")

    def test_game_dll_overrides_edge_cases(self):
        fixes = {"WINEDLLOVERRIDES": "msvcp100=n,b"}
        env = {"WINEDLLOVERRIDES": "dxgi=n"}
        for game, shared, expected in (
            ({"WINEDLLOVERRIDES": "msvcp100=b"}, {}, "msvcp100=n,b;msvcp100=b"),
            ({"WINEDLLOVERRIDES": ""}, {}, "msvcp100=n,b"),
            ({"WINEDLLOVERRIDES": None}, {}, None),
            ({"WINEDLLOVERRIDES": "d3d9=n"}, {"WINEDLLOVERRIDES": "xinput1_3=n"}, "msvcp100=n,b;d3d9=n"),
            ({}, {}, "dxgi=n;msvcp100=n,b"),
            ({"WINEDLLOVERRIDES": "x" * 8179}, {}, "msvcp100=n,b;" + "x" * 8179),
        ):
            with self.subTest(game=game, shared=shared):
                config = {"version": 1, "shared": shared, "games": {"42": game, "43": {"WINEDLLOVERRIDES": "d3d11=n"}}}
                result = MODULE["apply_config"](env, config, "42", fixes)
                self.assertEqual(result.get("WINEDLLOVERRIDES"), expected)
                self.assertEqual(MODULE["apply_config"](env, config, "43")["WINEDLLOVERRIDES"], "d3d11=n")
        stderr = io.StringIO()
        config = {"version": 1, "shared": {}, "games": {"42": {"WINEDLLOVERRIDES": "x" * 8192}}}
        with mock.patch("sys.stderr", stderr):
            result = MODULE["apply_config"](env, config, "42", fixes)
        self.assertEqual(result["WINEDLLOVERRIDES"], "x" * 8192)
        self.assertIn("too long", stderr.getvalue())

    def test_invalid_configuration_is_atomic(self):
        env = {"ORIGINAL": "unchanged"}
        for entries in ({"A": "ok", "BAD=KEY": "x"}, {"A": "bad\0value"}, {"A": 1}):
            with self.assertRaises(ValueError):
                MODULE["apply_config"](env, {"version": 1, "shared": entries}, "42")
            self.assertEqual(env, {"ORIGINAL": "unchanged"})

    def test_texture_filtering_is_appended_to_dxvk_config(self):
        options = "d3d9.samplerAnisotropy = 16; d3d11.samplerAnisotropy = 16"
        config = {"version": 1, "shared": {}, "games": {}, "dxvkConfig": options}
        self.assertEqual(MODULE["apply_config"]({}, config, "42")["DXVK_CONFIG"], options)
        own = {"DXVK_CONFIG": "dxvk.maxFrameRate = 60; "}
        self.assertEqual(MODULE["apply_config"](own, config, "42")["DXVK_CONFIG"], "dxvk.maxFrameRate = 60; " + options)
        shared = {"version": 1, "shared": {"DXVK_CONFIG": "dxvk.tearFree = True"}, "games": {}, "dxvkConfig": options}
        self.assertEqual(MODULE["apply_config"]({}, shared, "42")["DXVK_CONFIG"], "dxvk.tearFree = True; " + options)
        self.assertNotIn("DXVK_CONFIG", MODULE["apply_config"]({}, {**config, "dxvkConfig": ""}, "42"))
        for bad in (1, "a\0b", "x" * 8193):
            with self.assertRaises(ValueError):
                MODULE["apply_config"]({}, {**config, "dxvkConfig": bad}, "42")

    def test_game_texture_filtering_overrides_default_without_leaking(self):
        default = "d3d9.samplerAnisotropy = 16"
        game = "d3d9.samplerAnisotropy = 4"
        config = {
            "version": 1,
            "shared": {},
            "games": {},
            "dxvkConfig": default,
            "dxvkConfigGames": {"42": game, "43": ""},
        }
        self.assertEqual(MODULE["apply_config"]({}, config, "42")["DXVK_CONFIG"], game)
        self.assertNotIn("DXVK_CONFIG", MODULE["apply_config"]({}, config, "43"))
        self.assertEqual(MODULE["apply_config"]({}, config, "44")["DXVK_CONFIG"], default)
        with self.assertRaises(ValueError):
            MODULE["apply_config"]({}, {**config, "dxvkConfigGames": []}, "42")

    def test_game_logs_only_when_asked_and_only_for_game_launches(self):
        game_logs = MODULE["game_logs"]
        with tempfile.TemporaryDirectory() as tmp:
            command = ["/proton", "waitforexitandrun", "/games/Hades/Hades.exe"]
            env = {"DD_DEBUG_DIR": tmp, "VK_DRIVER_FILES": "/icd.json"}
            self.assertEqual(game_logs(command, env, "1145360", now=0), env)
            on = dict(env, DD_GAME_LOGS="1")
            self.assertEqual(game_logs(["/proton", "run", "x.exe"], on, "1145360", now=0), on)
            result = game_logs(command, on, "1145360", now=0)
            folder = Path(result["PROTON_LOG_DIR"])
            self.assertEqual(folder.parent, Path(tmp) / "games")
            self.assertTrue(folder.name.endswith("-1145360"))
            self.assertEqual(result["DXVK_LOG_PATH"], str(folder))
            self.assertEqual(result["PROTON_LOG"], "1")
            launch = (folder / "launch.txt").read_text()
            self.assertIn("VK_DRIVER_FILES=/icd.json", launch)
            self.assertNotIn("PROTON_LOG", env)
            named = game_logs(command, on, None, now=0)
            self.assertTrue(Path(named["PROTON_LOG_DIR"]).name.endswith("-Hades"))

    def test_graphics_logs_trace_wine_only_when_asked(self):
        game_logs = MODULE["game_logs"]
        command = ["/proton", "waitforexitandrun", "/games/Hades/Hades.exe"]
        with tempfile.TemporaryDirectory() as tmp, mock.patch("subprocess.Popen"):
            on = {"DD_GAME_LOGS": "1", "DD_DEBUG_DIR": tmp}
            for given in ({}, {"PROTON_LOG": "0"}, {"PROTON_LOG": ""}):
                with self.subTest(given=given):
                    result = game_logs(command, {**on, **given}, "42", now=0)
                    self.assertEqual(result["PROTON_LOG"], "1")
                    self.assertEqual(result["WINEDEBUG"], "-all,err+all")
            own = game_logs(command, {**on, "WINEDEBUG": "+relay"}, "42", now=0)
            self.assertEqual(own["WINEDEBUG"], "+relay")
            for value in ("1", "+relay"):
                with self.subTest(proton_log=value):
                    user = game_logs(command, {**on, "PROTON_LOG": value}, "42", now=0)
                    self.assertEqual(user["PROTON_LOG"], value)
                    self.assertNotIn("WINEDEBUG", user)
            config = {"version": 1, "gameDebugLogs": True}
            debug = game_logs(command, MODULE["apply_game_debug_logs"](on, config, tmp), "42", now=0)
            self.assertEqual(debug["PROTON_LOG"], "1")
            self.assertEqual(debug["WINEDEBUG"], MODULE["game_debug_channels"]())

    def test_game_debug_switch_controls_wine_traces_with_graphics_logs_on(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config_path = home / ".config/droiddeck/game-environment.json"
            config_path.parent.mkdir(parents=True)
            probe = home / "proton"
            probe.write_text("#!" + sys.executable + "\nimport json, os\n"
                             "print(json.dumps({k: os.environ.get(k) for k in ('PROTON_LOG', 'WINEDEBUG')}))\n")
            probe.chmod(0o755)
            env = {**os.environ, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": str(home / "compatdata/599140"),
                   "DD_DEBUG_DIR": tmp, "DD_GAME_LOGS": "1"}
            for name in ("PROTON_LOG", "WINEDEBUG"):
                env.pop(name, None)
            for enabled in (True, False, True):
                with self.subTest(enabled=enabled):
                    config_path.write_text(json.dumps({"version": 1, "gameDebugLogs": enabled}))
                    result = json.loads(subprocess.run(
                        [sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun", "game.exe"],
                        env=env, text=True, capture_output=True, check=True).stdout)
                    self.assertEqual(result["PROTON_LOG"], "1")
                    if enabled:
                        self.assertIn("+seh", result["WINEDEBUG"].split(","))
                    else:
                        self.assertEqual(result["WINEDEBUG"], "-all,err+all")

    def test_rapid_game_launches_keep_separate_diagnostics(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch("subprocess.Popen"):
            env = {"DD_GAME_LOGS": "1", "DD_DEBUG_DIR": tmp}
            first = MODULE["game_logs"](["/proton", "waitforexitandrun", "first.exe"], env, "42", now=0)
            second = MODULE["game_logs"](["/proton", "waitforexitandrun", "second.exe"], env, "42", now=0)
            self.assertNotEqual(first["PROTON_LOG_DIR"], second["PROTON_LOG_DIR"])
            self.assertIn("exe: first.exe", (Path(first["PROTON_LOG_DIR"]) / "launch.txt").read_text())
            self.assertIn("exe: second.exe", (Path(second["PROTON_LOG_DIR"]) / "launch.txt").read_text())

    def test_audio_probe_watches_this_launch(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch("subprocess.Popen") as popen:
            env = {"DD_GAME_LOGS": "1", "DD_DEBUG_DIR": tmp}
            result = MODULE["game_logs"](["/proton", "waitforexitandrun", "game.exe"], env, "42", now=0)
            self.assertEqual(popen.call_args.args[0], [
                "sh", "-c", MODULE["AUDIO_STREAMS_PROBE"], "audio", result["PROTON_LOG_DIR"], str(os.getpid()), "20", "60",
            ])

    def test_audio_probe_ends_with_the_game_and_keeps_its_samples_while_it_runs(self):
        probe = ["sh", "-c", MODULE["AUDIO_STREAMS_PROBE"], "audio"]

        def samples(folder):
            path = Path(folder) / "audio-streams.txt"
            return sum(line.startswith("== ") for line in path.read_text().splitlines()) if path.exists() else 0

        with tempfile.TemporaryDirectory() as tmp:
            game = subprocess.Popen(["sleep", "60"])
            try:
                subprocess.run(probe + [tmp, str(game.pid), "1", "2"], timeout=15, check=True)
                self.assertEqual(samples(tmp), 2)
            finally:
                game.kill()
                game.wait()

        with tempfile.TemporaryDirectory() as tmp:
            game = subprocess.Popen(["sleep", "60"])
            running = subprocess.Popen(probe + [tmp, str(game.pid), "1", "600"])
            try:
                deadline = time.monotonic() + 15
                while samples(tmp) < 1 and time.monotonic() < deadline:
                    time.sleep(0.1)
                self.assertEqual(samples(tmp), 1)
                game.kill()
                game.wait()
                self.assertEqual(running.wait(timeout=10), 0)
                self.assertEqual(samples(tmp), 1)
            finally:
                game.kill()
                game.wait()
                running.kill()
                running.wait()

        with tempfile.TemporaryDirectory() as tmp:
            ended = subprocess.Popen(["true"])
            ended.wait()
            subprocess.run(probe + [tmp, str(ended.pid), "20", "60"], timeout=10, check=True)
            self.assertEqual(samples(tmp), 0)

        with tempfile.TemporaryDirectory() as tmp:
            game = subprocess.Popen(["sleep", "0.5"])
            running = subprocess.Popen(probe + [tmp, str(game.pid), "1"])
            try:
                game.wait()
                self.assertEqual(running.wait(timeout=10), 0)
                self.assertEqual(samples(tmp), 0)
            finally:
                running.kill()
                running.wait()

    def test_open_driver_pairs_report_the_drivers_own_vkd3d_caps(self):
        apply = MODULE["apply_config"]
        config = {"version": 1, "shared": {"VKD3D_FEATURE_LEVEL": "12_2", "VKD3D_SHADER_MODEL": "6_9"},
                  "games": {"42": {"VKD3D_SHADER_MODEL": "6_6"}}}
        adreno = apply({}, config, "1")
        self.assertEqual(adreno["VKD3D_FEATURE_LEVEL"], "12_2")
        pair = apply({"DD_OPEN_DRIVER": "1"}, config, "1")
        self.assertNotIn("VKD3D_FEATURE_LEVEL", pair)
        self.assertNotIn("VKD3D_SHADER_MODEL", pair)
        self.assertEqual(pair["DROIDDECK_VKD3D_CAPS"], "driver")
        own = apply({"DD_OPEN_DRIVER": "1"}, config, "42")
        self.assertEqual(own["VKD3D_SHADER_MODEL"], "6_6")
        self.assertNotIn("VKD3D_FEATURE_LEVEL", own)

    def test_game_ids_and_probes(self):
        for prefix in ("", "/compatdata/0", "/compatdata/0-123", "/compatdata/nope", "/compatdata/4294967296"):
            self.assertIsNone(MODULE["game_id"]({"STEAM_COMPAT_DATA_PATH": prefix}))
        self.assertEqual(MODULE["game_id"]({"STEAM_COMPAT_DATA_PATH": "/a/compatdata/42/"}), "42")
        self.assertEqual(MODULE["game_id"]({"STEAM_COMPAT_DATA_PATH": "/a/compatdata/-1"}), "4294967295")
        shared = {"STEAM_COMPAT_DATA_PATH": "/a/compatdata/2929927072", "SteamAppId": "2424921676"}
        self.assertEqual(MODULE["game_id"](shared), "2424921676")
        self.assertEqual(MODULE["game_id"]({"STEAM_COMPAT_DATA_PATH": "/a/compatdata/2929927072"}), "2929927072")
        self.assertEqual(MODULE["game_id"]({"STEAM_COMPAT_DATA_PATH": "/a/compatdata/42", "SteamAppId": "7"}), "42")

    def test_launch_reads_updates_preserves_argv_and_does_not_execute_values(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            probe = home / "fake-proton"
            probe.write_text("#!/usr/bin/python3\nimport json, os, sys\nprint(json.dumps([os.environ.get('CUSTOM'), sys.argv[1:]]))\n")
            probe.chmod(0o755)
            env = {**os.environ, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": "/compatdata/42"}
            for value in ("first value", "$(touch " + str(home / "injected") + "); 'literal'=value"):
                config.write_text(json.dumps({"version": 1, "shared": {"CUSTOM": value}}))
                result = subprocess.check_output([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun", "path with spaces", "a=b"], env=env, text=True)
                self.assertEqual(json.loads(result), [value, ["waitforexitandrun", "path with spaces", "a=b"]])
            self.assertFalse((home / "injected").exists())
            for verb, prefix in (("run", "/compatdata/42"), ("waitforexitandrun", "/compatdata/0")):
                output = subprocess.check_output([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), verb], env={**env, "STEAM_COMPAT_DATA_PATH": prefix, "CUSTOM": "original"}, text=True)
                self.assertEqual(json.loads(output)[0], "original")
            config.write_text("{broken")
            result = subprocess.run([sys.executable, str(BIN / "droiddeck-game-env"), str(probe), "waitforexitandrun"], env={**env, "CUSTOM": "original"}, text=True, capture_output=True, check=True)
            self.assertEqual(json.loads(result.stdout)[0], "original")

    def test_generated_valve_and_third_party_launchers_apply_configuration(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            steam = home / "Steam"
            tools = steam / "compatibilitytools.d"
            depot = steam / "steamapps/common" / COMPAT["SOURCES"][0]
            (depot / "files/bin-arm64").mkdir(parents=True)
            extra = tools / "custom-proton"
            extra.mkdir(parents=True)
            for base in (depot, extra):
                proton = base / "proton"
                proton.write_text("#!/usr/bin/python3\nimport json, os, sys\nprint(json.dumps([os.environ['CUSTOM'], sys.argv[1:]]))\nsys.exit(7)\n")
                proton.chmod(0o755)
            (extra / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton %verb%" }')
            COMPAT["build_tool"](str(tools / COMPAT["TOOL"]), str(depot))
            COMPAT["adopt_extras"](str(tools))
            config = home / ".config/droiddeck/game-environment.json"
            config.parent.mkdir(parents=True)
            config.write_text(json.dumps({"version": 1, "shared": {"CUSTOM": "shared"}, "games": {"42": {"CUSTOM": "specific"}}}))
            wrappers = (tools / COMPAT["TOOL"] / COMPAT["LAUNCHER"], extra / COMPAT["EXTRA_WRAPPER"])
            for wrapper in wrappers:
                wrapper.write_text(wrapper.read_text().replace("/usr/local/bin/droiddeck-game-env", "%s %s" % (BIN / "droiddeck-helper", BIN / "droiddeck-game-env")))
                result = subprocess.run([str(wrapper), "waitforexitandrun", "game with spaces.exe"],
                    env={"PATH": os.defpath, "HOME": tmp, "STEAM_COMPAT_DATA_PATH": "/compatdata/42", "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(steam)},
                    text=True, capture_output=True)
                self.assertEqual(result.returncode, 7, result.stderr)
                self.assertEqual(json.loads(result.stdout), ["specific", ["waitforexitandrun", "game with spaces.exe"]])

    def test_default_is_compatible_tool_and_labels_mark_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            label = home / "label"
            label.write_text("Compatible\n")
            COMPAT["display_name"].__globals__["LABEL_FILE"] = str(label)
            tools = home / "compatibilitytools.d"
            extra = tools / "proton-cachyos-11"
            extra.mkdir(parents=True)
            (extra / "proton").write_text("")
            (extra / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton %verb%" }')
            vdf = tools / COMPAT["TOOL"] / "compatibilitytool.vdf"
            COMPAT["build_tool"](str(tools / COMPAT["TOOL"]), None)
            self.assertIn('"display_name" "Proton ARM64 (Compatible)"', vdf.read_text())
            for source in COMPAT["SOURCES"]:
                COMPAT["build_tool"](str(tools / COMPAT["TOOL"]), str(home / "steamapps/common" / source))
                self.assertIn('"display_name" "%s ARM64 (Compatible)"' % source.replace(" (ARM64)", ""), vdf.read_text())
            protect = COMPAT["adopt_extras"](str(tools))
            self.assertIn('"display_name" "proton-cachyos-11 (Compatible)"', (extra / "compatibilitytool.vdf").read_text())
            config = home / "config.vdf"
            mapping = "".join('"%s" { "name" "%s" "config" "" "priority" "%s" }' % entry for entry in (
                ("0", "GE-Proton10-25", "75"), ("42", "proton_experimental_arm64", "250"), ("43", "proton-cachyos-11", "250")))
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }' % mapping)
            COMPAT["register_default"](str(config), ["44"], protect=protect)
            tokens = COMPAT["tokenize"](config.read_text())
            names = {tokens[i - 1].strip('"'): tokens[i + 2].strip('"') for i in range(1, len(tokens) - 2) if tokens[i] == "{" and tokens[i + 1] == '"name"'}
            self.assertEqual(names, {"0": COMPAT["TOOL"], "42": COMPAT["TOOL"], "43": "proton-cachyos-11", "44": COMPAT["TOOL"]})

    def test_existing_install_moves_to_new_tool_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            (home / "label").write_text("Compatible\n")
            COMPAT["main"].__globals__["LABEL_FILE"] = str(home / "label")
            steam = home / "Steam"
            depot = steam / "steamapps/common" / COMPAT["SOURCES"][0]
            (depot / "files/bin-arm64").mkdir(parents=True)
            (steam / "steamapps/appmanifest_42.acf").write_text("")
            legacy = steam / "compatibilitytools.d" / COMPAT["LEGACY_TOOL"]
            legacy.mkdir(parents=True)
            for name in COMPAT["OWN_FILES"]:
                (legacy / name).write_text("old")
            (steam / "config").mkdir()
            config = steam / "config/config.vdf"
            mapping = "".join('"%s" { "name" "%s" "config" "" "priority" "%s" }' % (app, COMPAT["LEGACY_TOOL"], priority)
                              for app, priority in (("0", "75"), ("42", "250")))
            config.write_text('"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }' % mapping)
            argv = sys.argv
            try:
                sys.argv = ["steam-compatibility", str(steam)]
                COMPAT["main"]()
                migrated = config.read_text()
                COMPAT["main"]()
            finally:
                sys.argv = argv
            self.assertFalse(legacy.exists())
            self.assertIn('"display_name" "Proton Experimental ARM64 (Compatible)"',
                          (steam / "compatibilitytools.d" / COMPAT["TOOL"] / "compatibilitytool.vdf").read_text())
            self.assertNotIn(COMPAT["LEGACY_TOOL"], migrated)
            self.assertEqual(migrated.count('"%s"' % COMPAT["TOOL"]), 2)
            self.assertEqual(config.read_text(), migrated)

    def test_launchers_and_adopted_protons_from_before_the_rename_move_over(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            (home / "label").write_text("Compatible\n")
            COMPAT["main"].__globals__["LABEL_FILE"] = str(home / "label")
            tools = home / "compatibilitytools.d"
            own = tools / COMPAT["TOOL"]
            own.mkdir(parents=True)
            for name in ("toolmanifest.vdf", "compatibilitytool.vdf", COMPAT["LEGACY_LAUNCHER"]):
                (own / name).write_text("old")
            spare = tools / COMPAT["TOOL_11"]
            spare.mkdir()
            for name in ("toolmanifest.vdf", "compatibilitytool.vdf", COMPAT["LEGACY_LAUNCHER"]):
                (spare / name).write_text("old")
            extra = tools / "GE-Proton11-7"
            extra.mkdir()
            (extra / "proton").write_text("")
            (extra / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/%s %%verb%%" }' % COMPAT["LEGACY_EXTRA_WRAPPER"])
            (extra / ("toolmanifest.vdf" + COMPAT["LEGACY_ORIGINAL_SUFFIX"])).write_text('"manifest" { "commandline" "/proton %verb%" }')
            (extra / COMPAT["LEGACY_EXTRA_WRAPPER"]).write_text("old")
            COMPAT["build_tool"](str(own), None)
            COMPAT["remove_tool"](str(spare))
            self.assertEqual(COMPAT["adopt_extras"](str(tools)), {"GE-Proton11-7": "GE-Proton11-7"})
            self.assertEqual(sorted(os.listdir(own)), sorted(COMPAT["OWN_FILES"]))
            self.assertFalse(spare.exists())
            self.assertEqual(sorted(os.listdir(extra)), sorted(["proton", "toolmanifest.vdf", "compatibilitytool.vdf",
                                                                 COMPAT["EXTRA_WRAPPER"], "toolmanifest.vdf" + COMPAT["ORIGINAL_SUFFIX"]]))
            self.assertIn("/%s %%verb%%" % COMPAT["EXTRA_WRAPPER"], (extra / "toolmanifest.vdf").read_text())
            self.assertIn('"/proton %verb%"', (extra / ("toolmanifest.vdf" + COMPAT["ORIGINAL_SUFFIX"])).read_text())
            self.assertIn('"$here/proton"', (extra / COMPAT["EXTRA_WRAPPER"]).read_text())
            self.assertIn("GE-Proton11-7", [entry["name"] for entry in COMPAT["tool_catalog"](str(home), None)])

    def test_droiddeck_proton_is_adopted_and_labelled_like_any_other_extra(self):
        with tempfile.TemporaryDirectory() as tmp:
            home = Path(tmp)
            (home / "label").write_text("Compatible\n")
            COMPAT["display_name"].__globals__["LABEL_FILE"] = str(home / "label")
            tools = home / "compatibilitytools.d"
            extra = tools / "DroidDeck-Proton 11-7.5"
            extra.mkdir(parents=True)
            (extra / "proton").write_text("")
            (extra / "toolmanifest.vdf").write_text('"manifest" { "version" "2" "commandline" "/proton %verb%" "require_tool_appid" "4185400" }')
            (extra / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "DroidDeck-Proton-11-7.5" { "install_path" "." '
                '"display_name" "DroidDeck-Proton 11-7.5" "from_oslist" "windows" "to_oslist" "linux" } } }')
            COMPAT["build_tool"](str(tools / COMPAT["TOOL"]), None)
            protect = COMPAT["adopt_extras"](str(tools))
            self.assertEqual(protect, {"DroidDeck-Proton-11-7.5": "DroidDeck-Proton 11-7.5"})
            compat = (extra / "compatibilitytool.vdf").read_text()
            self.assertIn('"DroidDeck-Proton-11-7.5"', compat)
            self.assertIn('"display_name" "DroidDeck-Proton 11-7.5 (Compatible)"', compat)
            self.assertNotIn("require_tool_appid", (extra / "toolmanifest.vdf").read_text())
            self.assertIn('"$here/proton"', (extra / COMPAT["EXTRA_WRAPPER"]).read_text())
            catalog = COMPAT["tool_catalog"](str(home), None)
            self.assertIn({"name": "DroidDeck-Proton-11-7.5", "display": "DroidDeck-Proton 11-7.5 (Compatible)",
                           "dir": "DroidDeck-Proton 11-7.5", "valve": False}, catalog)
            config = home / "config.vdf"
            config.write_text(config_text([("0", COMPAT["TOOL"]), ("42", "DroidDeck-Proton-11-7.5")]))
            COMPAT["register_default"](str(config), ["42", "43"], protect=protect)
            self.assertEqual(mapping_of(config.read_text()), {"0": COMPAT["TOOL"], "42": "DroidDeck-Proton-11-7.5", "43": COMPAT["TOOL"]})
            changes, _ = COMPAT["plan_mapping"]({"0": COMPAT["TOOL"], "42": "DroidDeck-Proton-11-7.5"}, ["42"], [COMPAT["TOOL"]], COMPAT["TOOL"], {})
            self.assertEqual(changes, {"42": COMPAT["TOOL"]})

    def test_both_proton_wrappers_call_environment_launcher(self):
        self.assertIn('dd_directaudio "$depot" "$@"', COMPAT["LAUNCHER_SH"])
        self.assertIn('dd_directaudio "$here" "$@"', COMPAT["extra_wrapper_sh"]("proton"))
        for script in (COMPAT["LAUNCHER_SH"], COMPAT["extra_wrapper_sh"]("proton")):
            subprocess.run(["bash", "-n"], input=script, text=True, check=True)
            self.assertIn('dd_run "${DD_TASKSET[@]}" /usr/local/bin/droiddeck-game-env', script)

    def test_both_proton_wrappers_answer_steams_driver_query_without_wine(self):
        scripts = (COMPAT["launcher_sh"](), COMPAT["extra_wrapper_sh"]("proton"))
        query = "/root/.local/share/Steam/steamrtarm64/../bin/d3ddriverquery64.exe"
        probe = "/root/.local/share/Steam/steamapps/compatdata/0"
        for script, here in zip(scripts, ("$depot", "$here")):
            subprocess.run(["bash", "-n"], input=script, text=True, check=True)
            answered = script.index('case "$verb:${1##*/}:')
            self.assertLess(answered, script.index('dd_components "%s"' % here))
            self.assertLess(answered, script.index('dd_anticheat "$@"'))
            for args, prefix in (([query, "-d3d12"], probe), ([query], probe + "/"),
                                 ([query.replace("64.exe", ".exe")], probe)):
                result = subprocess.run(["bash", "-s", "run"] + args, input=script, text=True, capture_output=True,
                                        env={"PATH": os.defpath, "HOME": "/nonexistent", "STEAM_COMPAT_DATA_PATH": prefix},
                                        timeout=10)
                self.assertEqual(result.returncode, 1, result.stderr)
                self.assertEqual(result.stdout, "")
                self.assertIn("D3D driver query is not run", result.stderr)
        skip = COMPAT["DD_DRIVER_QUERY_SKIP"]
        for verb, args, prefix in (
                ("getcompatpath", [query], probe),
                ("run", [query], "/root/.local/share/Steam/steamapps/compatdata/2276548447"),
                ("run", [query], None),
                ("waitforexitandrun", ["/games/AIO/AIO-Graphics-Test-64bit.exe", "--cube", "dx11"], probe),
                ("run", ["/games/Tool/tool.exe", query], probe),
                ("run", ["/games/d3ddriverquery64.exe.bak"], probe)):
            env = {"PATH": os.defpath}
            if prefix is not None:
                env["STEAM_COMPAT_DATA_PATH"] = prefix
            out = subprocess.run(["bash", "-c", "verb=" + verb + "\n" + skip + "echo continued", "_"] + args,
                                 env=env, capture_output=True, text=True, check=True).stdout
            self.assertEqual(out, "continued\n", (verb, args, prefix))

    def test_bionic_tool_starts_droiddeck_proton_when_proot_is_on(self):
        script = COMPAT["extra_wrapper_sh"]("proton")
        with tempfile.TemporaryDirectory() as tmp:
            tools = Path(tmp) / "compatibilitytools.d"

            def tool(name, bionic=False):
                d = tools / name
                (d / "bionic").mkdir(parents=True)
                if bionic:
                    (d / "bionic" / "launch.sh").write_text("")
                wrapper = d / "droiddeck-proton-wrap"
                wrapper.write_text(script if bionic else '#!/bin/sh\necho "ran ${0%/*}" "$@"\n')
                wrapper.chmod(0o755)
                return wrapper

            bionic = tool("DroidDeck-Bionic-12.8-r37", bionic=True)
            tool("DroidDeck-Proton 11-12.8")
            tool("DroidDeck-Proton-11-12.10")
            tool("DroidDeck-Proton-12.8-bionic-test", bionic=True)
            tool("GE-Proton10-25")
            base = {"PATH": os.defpath, "HOME": "/nonexistent"}

            def launch(extra=()):
                env = dict(base, **dict(extra))
                return subprocess.run([str(bionic), "waitforexitandrun", "/games/A B/game.exe", "-x"], env=env,
                                      capture_output=True, text=True, timeout=10)

            result = launch()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout, "ran %s waitforexitandrun /games/A B/game.exe -x\n"
                             % os.path.realpath(tools / "DroidDeck-Proton-11-12.10"))
            self.assertIn("this launch uses DroidDeck-Proton-11-12.10", result.stderr)

            shutil.rmtree(tools / "DroidDeck-Proton-11-12.10")
            self.assertIn("ran %s " % os.path.realpath(tools / "DroidDeck-Proton 11-12.8"), launch().stdout)

            self.assertNotIn("ran ", launch({"DDNATV_ROOT": "/data/rootfs"}).stdout)
            shutil.rmtree(tools / "DroidDeck-Proton 11-12.8")
            self.assertNotIn("this launch uses", launch().stderr)

    def test_wrappers_preload_the_session_library_before_the_input_shim(self):
        overlay = "/root/.local/share/Steam/ubuntu12_64/gameoverlayrenderer.so"
        with tempfile.TemporaryDirectory() as tmp:
            for name in ("libddsession.so", "libfakeinput.so"):
                (Path(tmp) / name).write_bytes(b"")
            for script in (COMPAT["LAUNCHER_SH"], COMPAT["extra_wrapper_sh"]("proton")):
                start = script.index("for fake in ")
                block = script[start:script.index("\ndone\n", start) + 6].replace("/usr/local/lib/", tmp + "/")
                for inherited, expected in (
                        (None, ["libddsession.so", "libfakeinput.so"]),
                        (overlay, ["libddsession.so", "libfakeinput.so", overlay]),
                        (tmp + "/libfakeinput.so:" + overlay, ["libddsession.so", "libfakeinput.so", overlay]),
                        (tmp + "/libddsession.so:" + tmp + "/libfakeinput.so", ["libddsession.so", "libfakeinput.so"])):
                    env = {"PATH": os.defpath}
                    if inherited is not None:
                        env["LD_PRELOAD"] = inherited
                    out = subprocess.run(["bash", "-c", block + 'printf %s "$LD_PRELOAD"'], env=env,
                                         capture_output=True, text=True, check=True).stdout
                    self.assertEqual([entry.replace(tmp + "/", "") for entry in out.split(":")], expected, inherited)


class ProtonDefaultTest(unittest.TestCase):
    TOOL = COMPAT["TOOL"]
    CATALOG = [
        {"name": COMPAT["TOOL"], "display": "Proton Experimental ARM64", "dir": "Proton Experimental (ARM64)", "valve": True},
        {"name": COMPAT["TOOL_11"], "display": "Proton 11.0 ARM64", "dir": "Proton 11.0 (ARM64)", "valve": True},
        {"name": "GE-Proton11-7", "display": "GE-Proton11-7", "dir": "GE-Proton11-7", "valve": False},
    ]
    NAMES = [t["name"] for t in CATALOG]

    def plan(self, current, installed, default, auto):
        return COMPAT["plan_mapping"](current, installed, self.NAMES, default, auto)

    def test_new_installs_and_valve_picks_follow_the_default(self):
        changes, auto = self.plan({"0": self.TOOL, "10": "proton_experimental", "11": "proton_11_arm64", "12": "GE-Proton11-7", "13": "steamlinuxruntime"},
                                  ["10", "11", "12", "13", "14"], "GE-Proton11-7", {})
        self.assertEqual(changes, {"0": "GE-Proton11-7", "10": "GE-Proton11-7", "11": "GE-Proton11-7", "14": "GE-Proton11-7"})
        self.assertEqual(auto, {"10": "GE-Proton11-7", "11": "GE-Proton11-7", "14": "GE-Proton11-7"})

    def test_games_on_a_removed_custom_proton_go_back_to_the_default(self):
        changes, auto = COMPAT["plan_mapping"](
            {"0": self.TOOL, "311210": "bo3fix-proton", "42": "GE-Proton11-7"}, ["311210", "42"], self.NAMES, self.TOOL, {},
            removed={"bo3fix-proton"})
        self.assertEqual(changes, {"311210": self.TOOL})
        self.assertEqual(auto, {"311210": self.TOOL})

    def test_removed_tools_are_custom_builds_missing_from_the_catalog(self):
        state = {"tools": [
            {"name": self.TOOL, "valve": True},
            {"name": "bo3fix-proton", "valve": False},
            {"name": "GE-Proton11-7", "valve": False},
        ]}
        self.assertEqual(COMPAT["removed_tools"](state, self.CATALOG), {"bo3fix-proton"})
        self.assertEqual(COMPAT["removed_tools"]({}, self.CATALOG), set())

    def test_a_failed_extra_adoption_is_not_classified_as_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tools = Path(tmp) / "compatibilitytools.d"
            tools.mkdir()
            state = {"tools": [{"name": "GE-Proton11-7", "dir": "GE-Proton11-7", "valve": False}]}
            (tools / "GE-Proton11-7").mkdir()
            catalog = [tool for tool in self.CATALOG if tool["name"] != "GE-Proton11-7"]
            self.assertEqual(COMPAT["removed_tools"](state, catalog, str(tools)), set())
            (tools / "GE-Proton11-7").rmdir()
            self.assertEqual(COMPAT["removed_tools"](state, catalog, str(tools)), {"GE-Proton11-7"})

    def test_a_build_being_replaced_is_not_classified_as_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            tools = Path(tmp) / "compatibilitytools.d"
            state = {"tools": [{"name": "GE-Proton11-7", "dir": "GE-Proton11-7", "valve": False}]}
            catalog = [tool for tool in self.CATALOG if tool["name"] != "GE-Proton11-7"]
            aside = tools / COMPAT["REPLACING"] / "GE-Proton11-7"
            aside.mkdir(parents=True)
            self.assertEqual(COMPAT["removed_tools"](state, catalog, str(tools)), set())
            aside.rmdir()
            self.assertEqual(COMPAT["removed_tools"](state, catalog, str(tools)), {"GE-Proton11-7"})

    def test_a_request_for_a_removed_tool_is_dropped_and_others_are_kept(self):
        state = {"tools": self.CATALOG, "games_applied": {}}
        requests = {"10": {"valve": False, "dir": "GE-Proton11-7"}, "11": {"valve": False, "dir": "Never-Installed"},
                    "12": {"valve": True, "dir": "GE-Proton11-7"}}
        catalog = [tool for tool in self.CATALOG if tool["name"] != "GE-Proton11-7"]
        settled, moved = COMPAT["settle_game_requests"](requests, state, {}, catalog, removed={"GE-Proton11-7"})
        self.assertTrue(moved)
        self.assertEqual(settled, {"11": requests["11"], "12": requests["12"]})
        self.assertEqual(COMPAT["settle_game_requests"](requests, state, {}, catalog), (requests, False))
        malformed = {"10": {"valve": False, "dir": []}}
        self.assertEqual(COMPAT["settle_game_requests"](malformed, state, {}, catalog, removed={"GE-Proton11-7"}), (malformed, False))

    def test_a_game_on_a_removed_tool_follows_the_default_across_registrations(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text(config_text([("0", self.TOOL), ("10", "GE-Proton11-7"), ("11", "GE-Proton11-7")]))
            request = {"valve": False, "dir": "GE-Proton11-7"}
            available = [tool for tool in self.CATALOG if tool["name"] != "GE-Proton11-7"]
            (Path(tmp) / "games.json").write_text(json.dumps({"version": 1, "games": {"10": request}}))
            (Path(tmp) / "state.json").write_text(json.dumps({
                "default": self.TOOL,
                "tools": self.CATALOG,
            }))
            for default in (self.TOOL, self.TOOL, COMPAT["TOOL_11"]):
                COMPAT["register_default"](
                    str(config), ["10", "11"], default=default, catalog=available,
                    directory=tmp,
                )
            self.assertEqual(mapping_of(config.read_text()),
                             {"0": COMPAT["TOOL_11"], "10": COMPAT["TOOL_11"], "11": COMPAT["TOOL_11"]})
            self.assertEqual(json.loads((Path(tmp) / "games.json").read_text())["games"], {})

    def test_a_steam_pick_survives_the_removal_of_another_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text(config_text([("0", self.TOOL), ("10", COMPAT["TOOL_11"])]))
            available = [tool for tool in self.CATALOG if tool["name"] != "GE-Proton11-7"]
            (Path(tmp) / "games.json").write_text(json.dumps(
                {"version": 1, "games": {"10": {"valve": False, "dir": "GE-Proton11-7"}}}))
            (Path(tmp) / "state.json").write_text(json.dumps({"default": self.TOOL, "tools": self.CATALOG, "auto": {}}))
            COMPAT["register_default"](str(config), ["10"], default=self.TOOL, catalog=available, directory=tmp)
            self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, "10": COMPAT["TOOL_11"]})

    def test_windows_only_titles_still_follow_the_default(self):
        changes, auto = COMPAT["plan_mapping"](
            {"0": self.TOOL}, ["42"], self.NAMES, self.TOOL, {})
        self.assertEqual(changes, {"42": self.TOOL})
        self.assertEqual(auto, {"42": self.TOOL})

    def test_native_arm64_default_clears_only_our_auto_mapping(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text(config_text([("0", self.TOOL), ("42", self.TOOL)]))
            (Path(tmp) / "state.json").write_text(json.dumps({
                "default": self.TOOL,
                "auto": {"42": self.TOOL},
            }))
            globals_ = COMPAT["register_default"].__globals__
            original_native_targets = globals_["native_targets"]
            globals_["native_targets"] = lambda _root, _apps: {"42": None}
            try:
                COMPAT["register_default"](
                    str(config), ["42"], catalog=self.CATALOG, directory=tmp)
                first = config.read_bytes()
                self.assertEqual(mapping_of(first.decode()), {"0": self.TOOL})
                self.assertEqual(COMPAT["tokenize"](first.decode()),
                                 COMPAT["tokenize"](config_text([("0", self.TOOL)])))
                self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["auto"], {})

                COMPAT["register_default"](
                    str(config), ["42"], catalog=self.CATALOG, directory=tmp)
                self.assertEqual(config.read_bytes(), first)
            finally:
                globals_["native_targets"] = original_native_targets

    def test_saved_native_choice_survives_valve_pick_without_appinfo(self):
        app = "452280"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            steam = root / "Steam"
            config = steam / "config/config.vdf"
            config.parent.mkdir(parents=True)
            (steam / "steamapps").mkdir()
            (steam / "steamapps" / ("appmanifest_%s.acf" % app)).write_text("")
            config.write_text(config_text([("0", self.TOOL)]))
            (root / "state.json").write_text(json.dumps({
                "default": self.TOOL,
                "auto": {},
                "native_choices": [app],
            }))

            globals_ = COMPAT["register_default"].__globals__
            original_native_targets = globals_["native_targets"]
            globals_["native_targets"] = lambda _root, _apps: {}
            try:
                COMPAT["register_default"](
                    str(config), [], catalog=self.CATALOG, directory=tmp, picks=[app])
                self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL})
                state = json.loads((root / "state.json").read_text())
                self.assertEqual(state["auto"], {})
                self.assertEqual(state["native_choices"], [app])
            finally:
                globals_["native_targets"] = original_native_targets

    def test_a_default_request_moves_a_native_choice_onto_the_default_proton(self):
        app = "774361"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            config = root / "Steam" / "config" / "config.vdf"
            config.parent.mkdir(parents=True)
            config.write_text(config_text([("0", self.TOOL)]))
            (root / "games.json").write_text(json.dumps({"version": 1, "games": {app: None}}))
            (root / "state.json").write_text(json.dumps({
                "default": self.TOOL,
                "tools": self.CATALOG,
                "auto": {},
                "native_choices": [app],
                "games_applied": {},
            }))

            globals_ = COMPAT["register_default"].__globals__
            original_native_targets = globals_["native_targets"]
            globals_["native_targets"] = lambda _root, wanted: {app: COMPAT["NATIVE_CHOICE"]} if app in wanted else {}
            try:
                for _ in range(2):
                    COMPAT["register_default"](str(config), [app], catalog=self.CATALOG, directory=tmp)
                    self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, app: self.TOOL})
                    state = json.loads((root / "state.json").read_text())
                    self.assertEqual(state["auto"], {app: self.TOOL})
                    self.assertEqual(state["native_choices"], [])
                self.assertEqual(json.loads((root / "games.json").read_text())["games"], {})
            finally:
                globals_["native_targets"] = original_native_targets

    def test_shortcuts_scanner_keeps_native_choice_for_unrelated_app_list(self):
        app, added_shortcut = "452280", "3537741571"
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            steam = root / "Steam"
            config = steam / "config/config.vdf"
            config.parent.mkdir(parents=True)
            (steam / "steamapps").mkdir()
            (steam / "steamapps" / ("appmanifest_%s.acf" % app)).write_text("")
            config.write_text(config_text([("0", self.TOOL)]))
            (root / "state.json").write_text(json.dumps({
                "default": self.TOOL,
                "auto": {},
                "native_choices": [app],
            }))

            globals_ = COMPAT["register_default"].__globals__
            original_native_targets = globals_["native_targets"]
            globals_["native_targets"] = lambda _root, wanted: {
                app: COMPAT["NATIVE_CHOICE"]
            } if app in wanted else {}
            try:
                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                self.assertEqual(json.loads((root / "state.json").read_text())["native_choices"], [app])

                COMPAT["register_default"](
                    str(config), [added_shortcut], catalog=self.CATALOG, directory=tmp)
                state = json.loads((root / "state.json").read_text())
                self.assertEqual(state["native_choices"], [app])
                self.assertEqual(state["auto"], {added_shortcut: self.TOOL})
                self.assertEqual(mapping_of(config.read_text()), {
                    "0": self.TOOL,
                    added_shortcut: self.TOOL,
                })
            finally:
                globals_["native_targets"] = original_native_targets

    def test_a_listed_title_with_a_bundled_arm64_linux_build_defaults_to_fex(self):
        globals_ = COMPAT["native_targets"].__globals__
        original_platforms = globals_["appinfo_platforms"]
        platforms = {
            "427520": ({"linux", "macos", "windows"}, "", "game"),
            "4385780": ({"linux", "windows"}, "64", "game"),
            "4415500": ({"linux", "windows"}, "64", "demo"),
            "42": ({"linux", "windows"}, "64", "game"),
        }
        globals_["appinfo_platforms"] = lambda _path, wanted: {
            app: meta for app, meta in platforms.items() if app in wanted
        }
        try:
            native = COMPAT["native_targets"]("/nonexistent", ["427520", "4385780", "4415500", "42"])
        finally:
            globals_["appinfo_platforms"] = original_platforms
        self.assertEqual(native["427520"], COMPAT["FEX_TOOL"])
        self.assertEqual(native["4385780"], COMPAT["FEX_TOOL"])
        self.assertEqual(native["4415500"], COMPAT["FEX_TOOL"])
        self.assertIs(native["42"], COMPAT["NATIVE_CHOICE"])

        for app in ("427520", "4385780"):
            changes, auto = COMPAT["plan_mapping"](
                {"0": self.TOOL}, [app], self.NAMES, self.TOOL, {}, native)
            self.assertEqual(changes, {app: COMPAT["FEX_TOOL"]})
            self.assertEqual(auto, {app: COMPAT["FEX_TOOL"]})

            changes, auto = COMPAT["plan_mapping"](
                {"0": self.TOOL, app: self.TOOL}, [app], self.NAMES, self.TOOL, {app: self.TOOL}, native)
            self.assertEqual(changes, {app: COMPAT["FEX_TOOL"]})
            self.assertEqual(auto, {app: COMPAT["FEX_TOOL"]})

            for choice in (self.TOOL, "GE-Proton11-7"):
                changes, auto = COMPAT["plan_mapping"](
                    {"0": self.TOOL, app: choice}, [app], self.NAMES, self.TOOL, {}, native)
                self.assertEqual(changes, {})
                self.assertEqual(auto, {})

    def test_a_cleared_fex_default_for_a_listed_title_is_kept_as_a_native_choice(self):
        fex = COMPAT["FEX_TOOL"]
        for app, meta in (
            ("427520", ({"linux", "macos", "windows"}, "", "game")),
            ("4385780", ({"linux", "windows"}, "64", "game")),
        ):
            with self.subTest(app=app), tempfile.TemporaryDirectory() as tmp:
                steam = Path(tmp) / "Steam"
                config = steam / "config/config.vdf"
                config.parent.mkdir(parents=True)
                config.write_text(config_text([("0", self.TOOL)]))
                (Path(tmp) / "state.json").write_text(json.dumps({"default": self.TOOL, "auto": {}}))

                globals_ = COMPAT["native_targets"].__globals__
                original_platforms = globals_["appinfo_platforms"]
                globals_["appinfo_platforms"] = lambda _path, wanted, a=app, m=meta: {
                    a: m
                } if a in wanted else {}
                try:
                    def run():
                        COMPAT["register_default"](str(config), [app], catalog=self.CATALOG, directory=tmp)
                        return json.loads((Path(tmp) / "state.json").read_text())

                    state = run()
                    self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, app: fex})
                    self.assertEqual(state["auto"], {app: fex})

                    config.write_text(config_text([("0", self.TOOL), (app, "")]))
                    state = run()
                    cleared = config.read_bytes()
                    self.assertEqual(mapping_of(cleared.decode()), {"0": self.TOOL, app: ""})
                    self.assertEqual(state["auto"], {})
                    self.assertEqual(state["native_choices"], [app])
                    run()
                    self.assertEqual(config.read_bytes(), cleared)

                    config.write_text(config_text([("0", self.TOOL), (app, fex)]))
                    state = run()
                    self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, app: fex})
                    self.assertEqual(state["native_choices"], [])
                finally:
                    globals_["appinfo_platforms"] = original_platforms

    def test_unlisted_dual_platform_title_preserves_an_observed_native_choice_despite_ambiguous_metadata(self):
        app = "892970"
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            config = steam / "config/config.vdf"
            config.parent.mkdir(parents=True)
            config.write_text(config_text([("0", self.TOOL)]))
            state = {"default": self.TOOL, "auto": {}}
            (Path(tmp) / "state.json").write_text(json.dumps(state))

            globals_ = COMPAT["native_targets"].__globals__
            original_platforms = globals_["appinfo_platforms"]
            globals_["appinfo_platforms"] = lambda _path, wanted: {
                app: ({"linux", "macos", "windows"}, "", "game")
            } if app in wanted else {}
            try:
                native = COMPAT["native_targets"](str(steam), [app])
                self.assertIs(native[app], COMPAT["NATIVE_CHOICE"])

                changes, auto = COMPAT["plan_mapping"](
                    {"0": self.TOOL}, [app], self.NAMES, self.TOOL, {}, native)
                self.assertEqual(changes, {app: self.TOOL})
                self.assertEqual(auto, {app: self.TOOL})

                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, app: self.TOOL})

                state["auto"] = {app: self.TOOL}
                (Path(tmp) / "state.json").write_text(json.dumps(state))
                config.write_text(config_text([("0", self.TOOL)]))
                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                first = config.read_bytes()
                self.assertEqual(mapping_of(first.decode()), {"0": self.TOOL})
                self.assertEqual(COMPAT["tokenize"](first.decode()),
                                 COMPAT["tokenize"](config_text([("0", self.TOOL)])))
                self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["auto"], {})
                self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["native_choices"], [app])

                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                self.assertEqual(config.read_bytes(), first)

                config.write_text(config_text([("0", self.TOOL), (app, "")]))
                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                native_choice = config.read_bytes()
                self.assertEqual(mapping_of(native_choice.decode()), {"0": self.TOOL, app: ""})
                self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["auto"], {})
                self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["native_choices"], [app])
                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                self.assertEqual(config.read_bytes(), native_choice)

                for choice in (COMPAT["FEX_TOOL"], COMPAT["TOOL_11"], "GE-Proton11-7"):
                    config.write_text(config_text([("0", self.TOOL), (app, choice)]))
                    COMPAT["register_default"](
                        str(config), [app], catalog=self.CATALOG, directory=tmp)
                    self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, app: choice})
                    self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["native_choices"], [])

                state = json.loads((Path(tmp) / "state.json").read_text())
                state["native_choices"] = [app]
                state["auto"] = {}
                (Path(tmp) / "state.json").write_text(json.dumps(state))
                config.write_text(config_text([("0", self.TOOL), (app, "proton_experimental")]))
                COMPAT["register_default"](
                    str(config), [app], catalog=self.CATALOG, directory=tmp)
                self.assertEqual(mapping_of(config.read_text()), {"0": self.TOOL, app: self.TOOL})
                saved = json.loads((Path(tmp) / "state.json").read_text())
                self.assertEqual(saved["native_choices"], [])
                self.assertEqual(saved["auto"], {})
            finally:
                globals_["appinfo_platforms"] = original_platforms

    def test_native_arm64_preserves_a_proton_mapping_without_managed_state(self):
        changes, auto = COMPAT["plan_mapping"](
            {"0": self.TOOL, "42": self.TOOL}, ["42"], self.NAMES, self.TOOL,
            {"42": self.TOOL}, {"42": None}, managed=())
        self.assertEqual(changes, {})
        self.assertEqual(auto, {})

    def test_native_arm64_keeps_a_chosen_valve_proton_through_its_wrapper(self):
        changes, auto = COMPAT["plan_mapping"](
            {"0": self.TOOL, "42": "proton_experimental"}, ["42"], self.NAMES,
            self.TOOL, {}, {"42": None})
        self.assertEqual(changes, {"42": self.TOOL})
        self.assertEqual(auto, {})

        changes, auto = COMPAT["plan_mapping"](
            {"0": self.TOOL, "42": self.TOOL}, ["42"], self.NAMES,
            self.TOOL, {}, {"42": None})
        self.assertEqual(changes, {})
        self.assertEqual(auto, {})

    def test_native_arm64_keeps_explicit_runtime_fex_and_proton_profiles(self):
        fex = COMPAT["FEX_TOOL"]
        current = {
            "0": self.TOOL,
            "42": COMPAT["TOOL_11"],
            "43": "GE-Proton11-7",
            "44": "steamlinuxruntime_arm64",
            "45": fex,
            "46": "",
        }
        changes, auto = COMPAT["plan_mapping"](
            current, ["42", "43", "44", "45", "46"], self.NAMES, self.TOOL, {},
            {app: None for app in ("42", "43", "44", "45", "46")},
            overrides={"46": "GE-Proton11-7"},
        )
        self.assertEqual(changes, {"46": "GE-Proton11-7"})
        self.assertEqual(auto, {})

    def test_titles_following_the_default_move_with_it_and_picks_stay(self):
        current = {"0": self.TOOL, "10": self.TOOL, "11": "GE-Proton11-7", "12": self.TOOL}
        auto = {"10": self.TOOL, "11": self.TOOL, "12": self.TOOL}
        changes, auto = self.plan(current, ["10", "11", "12"], COMPAT["TOOL_11"], auto)
        self.assertEqual(changes, {"0": COMPAT["TOOL_11"], "10": COMPAT["TOOL_11"], "12": COMPAT["TOOL_11"]})
        self.assertEqual(auto, {"10": COMPAT["TOOL_11"], "12": COMPAT["TOOL_11"]})

    def test_a_removed_tool_falls_back_to_the_default(self):
        changes, auto = self.plan({"0": self.TOOL, "10": "GE-Proton10-1", "11": "droiddeck-proton-12-arm64"}, ["10", "11"], self.TOOL, {"10": "GE-Proton10-1"})
        self.assertEqual(changes, {"10": self.TOOL, "11": self.TOOL})
        self.assertEqual(auto, {"10": self.TOOL, "11": self.TOOL})

    def test_uninstalled_titles_are_forgotten(self):
        changes, auto = self.plan({"0": self.TOOL}, [], self.TOOL, {"10": self.TOOL})
        self.assertEqual((changes, auto), ({}, {}))

    def test_per_game_proton_override_and_inherit_follow_steam_mappings(self):
        current = {"0": self.TOOL, "10": self.TOOL, "11": "GE-Proton11-7", "12": self.TOOL}
        overrides = {"10": "GE-Proton11-7", "11": None}
        changes, auto = COMPAT["plan_mapping"](
            current, ["10", "11", "12"], self.NAMES, COMPAT["TOOL_11"],
            {"10": self.TOOL, "12": self.TOOL}, overrides=overrides)
        self.assertEqual(changes, {"0": COMPAT["TOOL_11"], "10": "GE-Proton11-7", "11": COMPAT["TOOL_11"], "12": COMPAT["TOOL_11"]})
        self.assertEqual(auto, {"11": COMPAT["TOOL_11"], "12": COMPAT["TOOL_11"]})

    def test_per_game_requests_resolve_identity_and_defer_a_new_live_tool(self):
        requests = {
            "10": {"valve": False, "dir": "GE-Proton11-7"},
            "11": None,
            "12": {"valve": True, "dir": "Proton 11.0 (ARM64)"},
            "0": None,
        }
        self.assertEqual(
            COMPAT["requested_games"](requests, self.CATALOG),
            {"10": "GE-Proton11-7", "11": None, "12": COMPAT["TOOL_11"]},
        )
        self.assertEqual(
            COMPAT["requested_games"](requests, self.CATALOG, [self.TOOL, COMPAT["TOOL_11"]]),
            {"10": COMPAT["DEFERRED_GAME_TOOL"], "11": None, "12": COMPAT["TOOL_11"]},
        )

    def test_missing_per_game_proton_is_preserved_during_default_registration(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text(config_text([
                ("0", self.TOOL),
                ("10", "GE-Proton9-1"),
                ("11", self.TOOL),
            ]))
            (Path(tmp) / "games.json").write_text(json.dumps({
                "version": 1,
                "games": {
                    "10": {"valve": False, "dir": "GE-Proton9-1"},
                },
            }))

            COMPAT["register_default"](
                str(config), ["10", "11"], default=COMPAT["TOOL_11"],
                catalog=self.CATALOG, directory=tmp,
            )

            self.assertEqual(mapping_of(config.read_text()), {
                "0": COMPAT["TOOL_11"],
                "10": "GE-Proton9-1",
                "11": COMPAT["TOOL_11"],
            })

    def test_per_game_proton_that_was_removed_goes_back_to_the_default(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text(config_text([
                ("0", self.TOOL),
                ("10", "Experimental-DroidDeck-Proton-11-12.8-pr34-build"),
                ("12", "GE-Proton9-1"),
            ]))
            (Path(tmp) / "games.json").write_text(json.dumps({
                "version": 1,
                "games": {
                    "10": {"valve": False, "dir": "Experimental-DroidDeck-Proton-11-12.8-pr34-build"},
                    "12": {"valve": False, "dir": "GE-Proton9-1"},
                },
            }))
            (Path(tmp) / "state.json").write_text(json.dumps({
                "default": self.TOOL,
                "tools": self.CATALOG + [{
                    "name": "Experimental-DroidDeck-Proton-11-12.8-pr34-build",
                    "display": "Experimental-DroidDeck-Proton-11-12.8-pr34-build",
                    "dir": "Experimental-DroidDeck-Proton-11-12.8-pr34-build", "valve": False,
                }],
            }))

            COMPAT["register_default"](
                str(config), ["10", "12"], default=self.TOOL,
                catalog=self.CATALOG, directory=tmp,
            )

            self.assertEqual(mapping_of(config.read_text()), {
                "0": self.TOOL,
                "10": self.TOOL,
                "12": "GE-Proton9-1",
            })

    def test_the_last_side_to_change_wins(self):
        state = {"default": self.TOOL, "applied": 5}
        default, state = COMPAT["choose_default"]("GE-Proton11-7", state, {"seq": 5, "dir": "Proton 11.0 (ARM64)", "valve": True}, self.CATALOG, now=100)
        self.assertEqual((default, state["source"], state["seq"]), ("GE-Proton11-7", "steam", 100))
        default, state = COMPAT["choose_default"]("GE-Proton11-7", state, {"seq": 6, "dir": "Proton 11.0 (ARM64)", "valve": True}, self.CATALOG, now=200)
        self.assertEqual((default, state["source"], state["seq"], state["applied"]), (COMPAT["TOOL_11"], "app", 200, 6))
        default, state = COMPAT["choose_default"]("GE-Proton11-7", state, {"seq": 6}, self.CATALOG, adopt_steam=False, now=300)
        self.assertEqual((default, state["seq"]), (COMPAT["TOOL_11"], 200))
        default, state = COMPAT["choose_default"]("proton_experimental", state, {"seq": 6}, self.CATALOG, now=300)
        self.assertEqual(default, COMPAT["TOOL_11"])

    def test_a_request_for_a_missing_tool_is_dropped(self):
        default, state = COMPAT["choose_default"](self.TOOL, {"default": self.TOOL}, {"seq": 9, "dir": "GE-Proton9-1", "valve": False}, self.CATALOG, now=1)
        self.assertEqual((default, state["applied"]), (self.TOOL, 9))
        default, state = COMPAT["choose_default"]("GE-Proton11-7", state, {"seq": 9, "dir": "GE-Proton9-1", "valve": False}, self.CATALOG, now=2)
        self.assertEqual(default, "GE-Proton11-7")

    def test_settle_before_the_client_starts(self):
        with tempfile.TemporaryDirectory() as tmp:
            config = Path(tmp) / "config.vdf"
            config.write_text(config_text([("0", self.TOOL), ("10", "proton_experimental"), ("11", "GE-Proton11-7")]))
            (Path(tmp) / "request.json").write_text(json.dumps({"seq": 3, "dir": "Proton 11.0 (ARM64)", "valve": True}))
            default = COMPAT["register_default"](str(config), ["10", "11", "12"], catalog=self.CATALOG, directory=tmp, settle=True)
            self.assertEqual(default, COMPAT["TOOL_11"])
            self.assertEqual(mapping_of(config.read_text()), {"0": COMPAT["TOOL_11"], "10": COMPAT["TOOL_11"], "11": "GE-Proton11-7", "12": COMPAT["TOOL_11"]})
            state = json.loads((Path(tmp) / "state.json").read_text())
            self.assertEqual((state["applied"], state["source"], state["tools"]), (3, "app", self.CATALOG))
            config.write_text(config_text([("0", "GE-Proton11-7"), ("10", COMPAT["TOOL_11"]), ("11", "GE-Proton11-7"), ("12", COMPAT["TOOL_11"])]))
            default = COMPAT["register_default"](str(config), ["10", "11", "12"], catalog=self.CATALOG, directory=tmp, settle=True)
            self.assertEqual(default, "GE-Proton11-7")
            self.assertEqual(mapping_of(config.read_text())["10"], "GE-Proton11-7")
            self.assertEqual(json.loads((Path(tmp) / "state.json").read_text())["source"], "steam")
            config.write_text(config_text([("0", "proton_experimental")]))
            default = COMPAT["register_default"](str(config), ["10"], catalog=self.CATALOG, directory=tmp)
            self.assertEqual(mapping_of(config.read_text()), {"0": "GE-Proton11-7", "10": "GE-Proton11-7"})

    def test_the_shortcut_writer_keeps_the_chosen_default(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            for name in COMPAT["SOURCES"]:
                (steam / "steamapps/common" / name / "files/bin-arm64").mkdir(parents=True)
            (steam / "config").mkdir()
            config = steam / "config/config.vdf"
            config.write_text(config_text([("0", COMPAT["TOOL_11"]), ("10", COMPAT["TOOL_11"]), ("3044416433", COMPAT["TOOL_11"])]))
            (Path(tmp) / "state.json").write_text(json.dumps({"default": COMPAT["TOOL_11"], "auto": {"10": COMPAT["TOOL_11"], "3044416433": COMPAT["TOOL_11"]}}))
            COMPAT["register_default"](str(config), apps=["3044416433", "3212965118"], protect={}, directory=tmp)
            self.assertEqual(mapping_of(config.read_text()), {"0": COMPAT["TOOL_11"], "10": COMPAT["TOOL_11"], "3044416433": COMPAT["TOOL_11"], "3212965118": COMPAT["TOOL_11"]})

    def test_each_valve_depot_gets_its_own_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            for name in COMPAT["SOURCES"]:
                (steam / "steamapps/common" / name / "files/bin-arm64").mkdir(parents=True)
            self.assertEqual(COMPAT["find_source"](str(steam), COMPAT["OWN_TOOLS"][1][1]), str(steam / "steamapps/common/Proton 11.0 (ARM64)"))
            self.assertEqual(COMPAT["find_source"](str(steam)), str(steam / "steamapps/common/Proton Experimental (ARM64)"))
            self.assertEqual([(t["name"], t["dir"]) for t in COMPAT["tool_catalog"](str(steam), {})],
                             [(COMPAT["TOOL"], "Proton Experimental (ARM64)"), (COMPAT["TOOL_11"], "Proton 11.0 (ARM64)")])
            for name, sources in COMPAT["OWN_TOOLS"]:
                COMPAT["build_tool"](str(steam / "compatibilitytools.d" / name), COMPAT["find_source"](str(steam), sources), sources, name)
            self.assertEqual(COMPAT["adopt_extras"](str(steam / "compatibilitytools.d")), {})
            self.assertEqual(sorted(os.listdir(steam / "compatibilitytools.d" / COMPAT["TOOL_11"])), sorted(COMPAT["OWN_FILES"]))
            launcher = COMPAT["launcher_sh"](COMPAT["OWN_TOOLS"][1][1])
            self.assertIn('for name in "Proton 11.0 (ARM64)"; do', launcher)
            self.assertIn("${major%%.*}", launcher)



class DirectAudioPrefixTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        base = Path(self.tmp.name)
        self.tool = base / "tool"
        (self.tool / "files/bin-arm64").mkdir(parents=True)
        wine = self.tool / "files/bin-arm64/wine"
        wine.write_text("#!/bin/sh\necho wine-11.0-4c8f2e1 '(Staging)'\n")
        wine.chmod(0o755)
        (self.tool / "files/lib/wine/aarch64-unix").mkdir(parents=True)
        self.winepulse = self.tool / "files/lib/wine/aarch64-unix/winepulse.so"
        self.winepulse.write_bytes(b"\x7fELF classic wine 11 pulse driver")
        self.sets = base / "directaudio"
        for set_name in ("linux-wine11", "linux-wine11-systhread"):
            for arch in ("aarch64-windows", "i386-windows", "aarch64-unix"):
                (self.sets / set_name / "lib/wine" / arch).mkdir(parents=True)
            (self.sets / set_name / "lib/wine/aarch64-windows/winedirectaudio.drv").write_bytes(b"arm64x-" + set_name.encode())
            (self.sets / set_name / "lib/wine/i386-windows/winedirectaudio.drv").write_bytes(b"i386")
        self.audio = self.sets / "linux-wine11"
        self.compat = base / "compat"
        self.windows = self.compat / "pfx/drive_c/windows"
        for folder in ("system32", "syswow64"):
            (self.windows / folder).mkdir(parents=True)
        self.reg = self.compat / "pfx/user.reg"

    def run_setup(self, verb="waitforexitandrun", target="game.exe", cwd=None, extra=None):
        script = COMPAT["DD_DIRECTAUDIO_SETUP"] + '\nverb=$2\ndd_directaudio "$1" "$3"\necho "WINEDLLPATH=$WINEDLLPATH"\necho "WINE_AUDIO_DRIVER=${WINE_AUDIO_DRIVER:-}"\nenv | grep "^BANNER_AUDIO_DIRECT_" | sort\n'
        steam = self.compat.parent / "Steam"
        env = dict(os.environ, DD_DIRECTAUDIO=str(self.sets), STEAM_COMPAT_DATA_PATH=str(self.compat),
                   STEAM_COMPAT_CLIENT_INSTALL_PATH=str(steam), **(extra or {}))
        env.pop("WINEDLLPATH", None)
        env.pop("WINE_AUDIO_DRIVER", None)
        return subprocess.run(["bash", "-c", script, "bash", str(self.tool), verb, target], cwd=cwd, env=env,
                              capture_output=True, text=True, check=True)

    def audio_values(self):
        found, current = [], None
        for line in self.reg.read_text().splitlines():
            if line.startswith("["):
                current = line.rsplit("] ", 1)[0] + "]"
            elif line.startswith('"Audio"='):
                found.append((current, line))
        return found

    def link(self, folder):
        path = self.windows / folder / "winedirectaudio.drv"
        return os.readlink(path) if path.is_symlink() else None

    def test_steam_installscript_evaluator_does_not_change_prefix_audio(self):
        legacycompat = self.compat.parent / "Steam/legacycompat"
        legacycompat.mkdir(parents=True)
        (legacycompat / "iscriptevaluator.exe").write_bytes(b"Steam install-script evaluator")
        self.reg.write_text("WINE REGISTRY Version 2\n\n#arch=win64\n")

        result = self.run_setup(target="iscriptevaluator.exe", cwd=legacycompat)

        self.assertIn("DirectAudio skipped for Steam's install-script evaluator", result.stderr)
        self.assertIn("WINEDLLPATH=\n", result.stdout)
        self.assertIn("WINE_AUDIO_DRIVER=\n", result.stdout)
        self.assertEqual(self.reg.read_text(), "WINE REGISTRY Version 2\n\n#arch=win64\n")
        self.assertIsNone(self.link("system32"))
        self.assertIsNone(self.link("syswow64"))

    def test_same_basename_outside_steam_legacycompat_keeps_normal_setup(self):
        legacycompat = self.compat.parent / "Steam/legacycompat"
        legacycompat.mkdir(parents=True)
        (legacycompat / "iscriptevaluator.exe").write_bytes(b"Steam install-script evaluator")
        other = self.compat.parent / "other"
        other.mkdir()
        (other / "iscriptevaluator.exe").write_bytes(b"unrelated executable")
        self.reg.write_text("WINE REGISTRY Version 2\n\n#arch=win64\n")

        result = self.run_setup(target="iscriptevaluator.exe", cwd=other)

        self.assertIn("DirectAudio selected", result.stderr)
        self.assertEqual(self.link("system32"), str(self.audio / "lib/wine/aarch64-windows/winedirectaudio.drv"))
        self.assertEqual(self.audio_values(), [("[Software\\\\Wine\\\\Drivers]", '"Audio"="directaudio,pulse"')])

    def test_a_damaged_registry_is_not_written_before_its_repair(self):
        repair = self.compat / "pfx/.droiddeck-registry-repair.zip"
        whole = "WINE REGISTRY Version 2\n\n#arch=win64\n"
        for text, waiting in ((whole + '\n[Software\\\\Exam', False), (whole, True)):
            with self.subTest(waiting=waiting):
                self.reg.write_text(text)
                if waiting:
                    repair.write_bytes(b"")
                result = self.run_setup()
                self.assertEqual(text, self.reg.read_text())
                self.assertIn("DirectAudio waits for the registry to be repaired", result.stderr)
                self.assertNotIn("DirectAudio selected", result.stderr)
        repair.unlink()
        self.assertIn("DirectAudio selected", self.run_setup().stderr)

    def test_audio_direct_settings_reach_the_driver_under_its_own_names(self):
        self.reg.write_text("WINE REGISTRY Version 2\n\n#arch=win64\n")
        result = self.run_setup(extra={"AUDIO_DIRECT_MS": "60", "AUDIO_DIRECT_PERIOD_MS": "20",
                                       "AUDIO_DIRECT_RELAY": "/run/relay.sock", "OTHER_AUDIO_DIRECT_MS": "5"})
        lines = [line for line in result.stdout.splitlines() if line.startswith("BANNER_")]
        self.assertEqual(lines, ["BANNER_AUDIO_DIRECT_MS=60", "BANNER_AUDIO_DIRECT_PERIOD_MS=20",
                                 "BANNER_AUDIO_DIRECT_RELAY=/run/relay.sock"])

    def test_audio_direct_settings_are_not_handed_on_when_directaudio_stays_off(self):
        legacycompat = self.compat.parent / "Steam/legacycompat"
        legacycompat.mkdir(parents=True)
        (legacycompat / "iscriptevaluator.exe").write_bytes(b"Steam install-script evaluator")
        result = self.run_setup(target="iscriptevaluator.exe", cwd=legacycompat, extra={"AUDIO_DIRECT_MS": "60"})
        self.assertNotIn("BANNER_AUDIO_DIRECT_MS", result.stdout)

    def test_non_launch_verbs_preserve_audio_configuration(self):
        for verb in ("getcompatpath", "getnativepath", "destroyprefix"):
            with self.subTest(verb=verb):
                self.reg.write_text('WINE REGISTRY Version 2\n\n[Software\\\\Wine\\\\Drivers] 1\n"Audio"="pulse"\n')
                before = self.reg.read_bytes()
                result = self.run_setup(verb)
                self.assertEqual(self.reg.read_bytes(), before)
                self.assertIsNone(self.link("system32"))
                self.assertIsNone(self.link("syswow64"))
                self.assertIn("WINEDLLPATH=\n", result.stdout)
                self.assertIn("WINE_AUDIO_DRIVER=\n", result.stdout)

    def test_other_windows_launch_verbs_still_set_up_audio(self):
        self.reg.write_text("WINE REGISTRY Version 2\n")
        for verb in ("run", "runinprefix"):
            with self.subTest(verb=verb):
                result = self.run_setup(verb)
                self.assertIn("DirectAudio ready", result.stderr)
                self.assertIn("WINE_AUDIO_DRIVER=directaudio,pulse\n", result.stdout)
                self.assertEqual(self.link("system32"), str(self.audio / "lib/wine/aarch64-windows/winedirectaudio.drv"))

    def test_the_driver_is_placed_and_selected_the_way_wine_reads_it(self):
        self.reg.write_text("WINE REGISTRY Version 2\n;; All keys relative to \\\\User\\\\S-1-5-21-0-0-0-1000\n\n#arch=win64\n")
        result = self.run_setup()
        self.assertIn("DirectAudio selected", result.stderr)
        self.assertIn("WINEDLLPATH=%s/lib/wine" % self.audio, result.stdout)
        self.assertIn("WINE_AUDIO_DRIVER=directaudio,pulse\n", result.stdout)
        self.assertEqual(self.link("system32"), str(self.audio / "lib/wine/aarch64-windows/winedirectaudio.drv"))
        self.assertEqual(self.link("syswow64"), str(self.audio / "lib/wine/i386-windows/winedirectaudio.drv"))
        self.assertEqual((self.windows / "system32/winedirectaudio.drv").read_bytes(), b"arm64x-linux-wine11")
        self.assertEqual(self.audio_values(), [("[Software\\\\Wine\\\\Drivers]", '"Audio"="directaudio,pulse"')])
        before = self.reg.read_text()
        self.assertNotIn("DirectAudio selected", self.run_setup().stderr)
        self.assertEqual(self.reg.read_text(), before)
        self.assertEqual(sorted(os.listdir(self.windows / "system32")), ["winedirectaudio.drv"])

    def test_without_a_prefix_it_waits_for_the_next_launch(self):
        result = self.run_setup()
        self.assertIn("takes effect the next time this game starts", result.stderr)
        self.assertEqual(self.link("system32"), None)

    def test_the_system_thread_set_is_picked_from_winepulse_not_the_version(self):
        self.reg.write_text("WINE REGISTRY Version 2\n\n#arch=win64\n")
        self.winepulse.write_bytes(b"\x7fELF cachyos pulse driver PsCreateSystemThread NtSetInformationThread")
        result = self.run_setup()
        systhread = self.sets / "linux-wine11-systhread"
        self.assertIn("DirectAudio ready (Wine 11, linux-wine11-systhread)", result.stderr)
        self.assertIn("WINEDLLPATH=%s/lib/wine" % systhread, result.stdout)
        self.assertEqual(self.link("system32"), str(systhread / "lib/wine/aarch64-windows/winedirectaudio.drv"))
        self.assertEqual((self.windows / "system32/winedirectaudio.drv").read_bytes(), b"arm64x-linux-wine11-systhread")

    def test_no_set_for_the_interface_leaves_protons_own_audio(self):
        self.reg.write_text("WINE REGISTRY Version 2\n\n#arch=win64\n")
        self.winepulse.write_bytes(b"\x7fELF PsCreateSystemThread")
        shutil.rmtree(self.sets / "linux-wine11-systhread")
        result = self.run_setup()
        self.assertIn("no driver set for the linux-wine11-systhread interface", result.stderr)
        self.assertIn("WINEDLLPATH=\n", result.stdout)
        self.assertIn("WINE_AUDIO_DRIVER=\n", result.stdout)
        self.assertFalse((self.windows / "system32/winedirectaudio.drv").exists())

    def test_older_selections_are_upgraded(self):
        self.reg.write_text('WINE REGISTRY Version 2\n\n[SoftwareWineDrivers] 1790995967\n#time=1dd52e24550e980\n"Audio"="directaudio"\n'
                            '\n[Software\\\\Wine\\\\Drivers] 1790995986\n#time=1dd52e250b31ec4\n"Audio"="directaudio"\n')
        self.assertIn("DirectAudio selected", self.run_setup().stderr)
        self.assertEqual(self.audio_values(), [("[SoftwareWineDrivers]", '"Audio"="directaudio"'),
                                               ("[Software\\\\Wine\\\\Drivers]", '"Audio"="directaudio"'),
                                               ("[Software\\\\Wine\\\\Drivers]", '"Audio"="directaudio,pulse"')])
        self.assertNotIn("DirectAudio selected", self.run_setup().stderr)

    def test_a_copied_driver_is_replaced_by_the_staged_one(self):
        self.reg.write_text("WINE REGISTRY Version 2\n")
        (self.windows / "system32/winedirectaudio.drv").write_bytes(b"stale copy")
        self.run_setup()
        self.assertEqual(self.link("system32"), str(self.audio / "lib/wine/aarch64-windows/winedirectaudio.drv"))

    def test_nothing_is_selected_without_the_driver_in_the_prefix(self):
        self.reg.write_text("WINE REGISTRY Version 2\n")
        shutil.rmtree(self.windows)
        self.assertIn("could not be placed", self.run_setup().stderr)
        self.assertEqual(self.audio_values(), [])
        (self.windows / "system32").mkdir(parents=True)
        (self.audio / "lib/wine/aarch64-windows/winedirectaudio.drv").unlink()
        self.assertIn("could not be placed", self.run_setup().stderr)
        self.assertEqual(self.audio_values(), [])

    def test_a_new_prefix_waits_for_the_next_launch(self):
        shutil.rmtree(self.compat / "pfx")
        self.assertIn("no prefix yet", self.run_setup().stderr)
        self.assertFalse(self.reg.exists())

    def test_another_wine_major_is_left_alone(self):
        (self.tool / "files/bin-arm64/wine").write_text("#!/bin/sh\necho wine-10.0\n")
        self.reg.write_text("WINE REGISTRY Version 2\n")
        result = self.run_setup()
        self.assertIn("left off", result.stderr)
        self.assertIn("WINEDLLPATH=\n", result.stdout)
        self.assertEqual(self.audio_values(), [])
        self.assertIsNone(self.link("system32"))


class ProjectZomboidJvmTest(unittest.TestCase):
    ARGS = ["-Djava.awt.headless=true", "-Xmx3072m", "-XX:+UseZGC", "-XX:-CreateCoredumpOnCrash"]

    def launch(self, tmp, args=None, stem="ProjectZomboid64"):
        settings = Path(tmp) / (stem + ".json")
        settings.write_text(json.dumps({"mainClass": "zombie/gameStates/MainScreenState", "vmArgs": args or self.ARGS}))
        command = ["proton", "waitforexitandrun", str(Path(tmp) / (stem + ".exe"))]
        return settings, command

    def test_zgc_becomes_g1_and_the_c1_jit_flag_is_added_once(self):
        with tempfile.TemporaryDirectory() as tmp:
            settings, command = self.launch(tmp)
            MODULE["project_zomboid_jvm"](command)
            data = json.loads(settings.read_text())
            self.assertEqual(data["vmArgs"], ["-Djava.awt.headless=true", "-Xmx3072m", "-XX:-CreateCoredumpOnCrash",
                                              "-XX:+UseG1GC", "-XX:TieredStopAtLevel=1"])
            self.assertEqual(data["mainClass"], "zombie/gameStates/MainScreenState")
            before = settings.read_text()
            MODULE["project_zomboid_jvm"](command)
            self.assertEqual(settings.read_text(), before)

    def test_other_collectors_and_windows_specific_lists_are_rewritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            settings, command = self.launch(tmp)
            settings.write_text(json.dumps({"vmArgs": ["-XX:+UseParallelGC", "-Xmx1g"],
                                            "windows": {"10.0.17134": {"vmArgs": ["-XX:+UseZGC", "-XX:+UseG1GC"]}}}))
            MODULE["project_zomboid_jvm"](command)
            data = json.loads(settings.read_text())
            flags = ["-XX:+UseG1GC", "-XX:TieredStopAtLevel=1"]
            self.assertEqual(data["vmArgs"], ["-Xmx1g"] + flags)
            self.assertEqual(data["windows"]["10.0.17134"]["vmArgs"], flags)

    def test_other_games_and_unreadable_files_are_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            settings, command = self.launch(tmp, stem="Other")
            before = settings.read_text()
            MODULE["project_zomboid_jvm"](command)
            self.assertEqual(settings.read_text(), before)
            settings.write_text("{")
            MODULE["project_zomboid_jvm"](command[:2] + [str(Path(tmp) / "Other.exe")])
            (Path(tmp) / "ProjectZomboid64.json").write_text("{")
            MODULE["project_zomboid_jvm"](command[:2] + [str(Path(tmp) / "ProjectZomboid64.exe")])
            self.assertEqual((Path(tmp) / "ProjectZomboid64.json").read_text(), "{")


class UbisoftOverlayTest(unittest.TestCase):
    SETTINGS = (
        "language:\n  code: en-US\n"
        "overlay:\n  enabled: true\n  forceunhookgame: false\n  fps_enabled: false\n  warning_enabled: true\n"
        "patchTrigger:\n  source: USER_RESTART\n"
    )

    def test_the_overlay_and_its_prompt_are_turned_off_and_the_rest_is_kept(self):
        got = MODULE["overlay_off"](self.SETTINGS)
        self.assertEqual(got, self.SETTINGS.replace("enabled: true", "enabled: false"))
        self.assertEqual(MODULE["overlay_off"](got), got)

    def test_missing_keys_or_section_are_added(self):
        self.assertEqual(MODULE["overlay_off"]("overlay:\n  fps_enabled: true\nmisc:\n  a: 1\n"),
                         "overlay:\n  fps_enabled: true\n  enabled: false\n  warning_enabled: false\nmisc:\n  a: 1\n")
        self.assertEqual(MODULE["overlay_off"](""), "overlay:\n  enabled: false\n  warning_enabled: false\n")

    def test_blank_lines_inside_the_overlay_section_do_not_end_it(self):
        text = "overlay:\n  enabled: true\n\n  warning_enabled: true\n\nmisc:\n  a: 1\n"
        self.assertEqual(MODULE["overlay_off"](text), text.replace("true", "false"))
        self.assertEqual(MODULE["overlay_off"]("overlay:\n  fps_enabled: true\n\nmisc:\n  a: 1\n"),
                         "overlay:\n  fps_enabled: true\n  enabled: false\n  warning_enabled: false\n\nmisc:\n  a: 1\n")

    def test_an_annotated_overlay_header_is_the_same_section(self):
        self.assertEqual(MODULE["overlay_off"]("overlay:  # in-game\n  enabled: true\n"),
                         "overlay:  # in-game\n  enabled: false\n  warning_enabled: false\n")

    def test_only_prefixes_with_ubisoft_connect_are_touched(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp) / "447040/pfx"
            env = {"STEAM_COMPAT_DATA_PATH": str(prefix.parent)}
            settings = prefix / MODULE["UBISOFT_SETTINGS"]
            prefix.mkdir(parents=True)
            MODULE["ubisoft_overlay_off"](env)
            self.assertFalse(settings.exists())
            (prefix / MODULE["UBISOFT_LAUNCHER"]).mkdir(parents=True)
            MODULE["ubisoft_overlay_off"](env)
            self.assertEqual(settings.read_text(), "overlay:\n  enabled: false\n  warning_enabled: false\n")
            settings.write_text(self.SETTINGS)
            settings.chmod(0o644)
            MODULE["ubisoft_overlay_off"](env)
            self.assertEqual(settings.read_text(), self.SETTINGS.replace("enabled: true", "enabled: false"))
            self.assertEqual(settings.stat().st_mode & 0o777, 0o644)
            self.assertEqual(sorted(p.name for p in settings.parent.iterdir()), ["settings.yaml"])


class UbisoftCompositionTest(unittest.TestCase):
    def test_writes_through_wine_without_replacing_a_live_servers_registry(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp) / "pfx"
            (prefix / MODULE["UBISOFT_LAUNCHER"]).mkdir(parents=True)
            registry = prefix / "user.reg"
            registry.write_text("registry last saved by Wine\n")
            env = {"STEAM_COMPAT_DATA_PATH": tmp, "WINESERVER": "/selected/wineserver"}
            keys = []

            def write_registry(argv, **kwargs):
                self.assertEqual(argv[:4], ["/selected/proton", "runinprefix", "reg.exe", "add"])
                self.assertEqual(argv[5:], ["/v", "dcomp", "/t", "REG_SZ", "/d", "", "/f"])
                self.assertIs(kwargs["env"], env)
                self.assertTrue(kwargs["check"])
                keys.append(argv[4])
                registry.write_text("newer state saved by the active Wine server\n")
                return subprocess.CompletedProcess(argv, 0)

            with mock.patch("subprocess.run", side_effect=write_registry) as run:
                MODULE["ubisoft_composition_off"]("/selected/proton", env)
            self.assertEqual(run.call_count, 2)
            self.assertEqual(registry.read_text(), "newer state saved by the active Wine server\n")
            self.assertEqual(keys, [r"HKCU\Software\Wine\AppDefaults\%s\DllOverrides" % program
                                    for program in ("upc.exe", "UplayWebCore.exe")])
            self.assertEqual(list(prefix.glob(".ubisoft-*.reg")), [])

    def test_other_prefixes_and_uninitialized_registries_are_untouched(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp) / "pfx"
            prefix.mkdir()
            registry = prefix / "user.reg"
            registry.write_text("WINE REGISTRY Version 2\n")
            env = {"STEAM_COMPAT_DATA_PATH": tmp}
            with mock.patch("subprocess.run") as run:
                MODULE["ubisoft_composition_off"]("proton", env)
                self.assertEqual(registry.read_text(), "WINE REGISTRY Version 2\n")
                registry.unlink()
                (prefix / MODULE["UBISOFT_LAUNCHER"]).mkdir(parents=True)
                MODULE["ubisoft_composition_off"]("proton", env)
                self.assertFalse(registry.exists())
                run.assert_not_called()

    def test_failed_registry_write_keeps_the_game_launch_available(self):
        with tempfile.TemporaryDirectory() as tmp:
            prefix = Path(tmp) / "pfx"
            (prefix / MODULE["UBISOFT_LAUNCHER"]).mkdir(parents=True)
            (prefix / "user.reg").write_text("WINE REGISTRY Version 2\n")
            for failed_write in (0, 1):
                stderr = io.StringIO()
                results = [subprocess.CompletedProcess([], 0)] * failed_write
                results.append(subprocess.CalledProcessError(1, "proton"))
                with mock.patch("subprocess.run", side_effect=results) as run, mock.patch("sys.stderr", stderr):
                    MODULE["ubisoft_composition_off"]("proton", {"STEAM_COMPAT_DATA_PATH": tmp})
                self.assertEqual(run.call_count, failed_write + 1)
                self.assertIn("configuration failed", stderr.getvalue())
                self.assertNotIn("uses CEF", stderr.getvalue())
            self.assertEqual(list(prefix.glob(".ubisoft-*.reg")), [])



def pe_image(machine):
    head = bytearray(64)
    head[:2] = b"MZ"
    head[60:64] = (64).to_bytes(4, "little")
    return bytes(head) + b"PE\0\0" + machine.to_bytes(2, "little") + b"\0" * 32


def arm64ec_pe_image():
    image = bytearray(0x400)
    image[:2] = b"MZ"
    image[60:64] = (64).to_bytes(4, "little")
    image[64:68] = b"PE\0\0"
    coff = 68
    image[coff:coff + 2] = (0x8664).to_bytes(2, "little")
    image[coff + 2:coff + 4] = (1).to_bytes(2, "little")
    image[coff + 16:coff + 18] = (240).to_bytes(2, "little")
    optional = coff + 20
    image[optional:optional + 2] = (0x20B).to_bytes(2, "little")
    image[optional + 108:optional + 112] = (16).to_bytes(4, "little")
    directory = optional + 112 + 10 * 8
    image[directory:directory + 4] = (0x1000).to_bytes(4, "little")
    image[directory + 4:directory + 8] = (0xD0).to_bytes(4, "little")
    section = optional + 240
    image[section + 8:section + 12] = (0x200).to_bytes(4, "little")
    image[section + 12:section + 16] = (0x1000).to_bytes(4, "little")
    image[section + 16:section + 20] = (0x200).to_bytes(4, "little")
    image[section + 20:section + 24] = (0x200).to_bytes(4, "little")
    image[0x200:0x204] = (0xD0).to_bytes(4, "little")
    image[0x2C8:0x2D0] = (0x10000000).to_bytes(8, "little")
    return bytes(image)


def program_image(machine, imports):
    image = bytearray(0x400)
    image[:2] = b"MZ"
    image[60:64] = (64).to_bytes(4, "little")
    image[64:68] = b"PE\0\0"
    coff = 68
    image[coff:coff + 2] = machine.to_bytes(2, "little")
    image[coff + 2:coff + 4] = (1).to_bytes(2, "little")
    image[coff + 16:coff + 18] = (240).to_bytes(2, "little")
    optional = coff + 20
    image[optional:optional + 2] = (0x20B).to_bytes(2, "little")
    image[optional + 108:optional + 112] = (16).to_bytes(4, "little")
    image[optional + 120:optional + 124] = (0x1000).to_bytes(4, "little")
    image[optional + 124:optional + 128] = (20 * (len(imports) + 1)).to_bytes(4, "little")
    section = optional + 240
    image[section + 8:section + 12] = (0x200).to_bytes(4, "little")
    image[section + 12:section + 16] = (0x1000).to_bytes(4, "little")
    image[section + 16:section + 20] = (0x200).to_bytes(4, "little")
    image[section + 20:section + 24] = (0x200).to_bytes(4, "little")
    name = 20 * (len(imports) + 1)
    for index, dll in enumerate(imports):
        image[0x200 + index * 20 + 12:0x200 + index * 20 + 16] = (0x1000 + name).to_bytes(4, "little")
        image[0x200 + name:0x200 + name + len(dll)] = dll.encode()
        name += len(dll) + 1
    return bytes(image)


def bytes_path(folder, data):
    path = folder / "image.exe"
    path.write_bytes(data)
    return path


class ForeignSystemDllTest(unittest.TestCase):
    def prefix(self, tmp, arm=True):
        proton = Path(tmp) / "Proton"
        dist = proton / "files/lib/wine"
        if arm:
            (dist / "aarch64-unix").mkdir(parents=True)
        else:
            (dist / "x86_64-unix").mkdir(parents=True)
        for libdir, machine in (("aarch64-windows", 0xAA64), ("i386-windows", 0x14C)):
            (dist / libdir).mkdir(parents=True)
            for name in ("ucrtbase.dll", "rpcrt4.dll"):
                (dist / libdir / name).write_bytes(program_image(machine, []))
        (dist / "aarch64-windows/wineboot.exe").write_bytes(program_image(0xAA64, ["UCRTBASE.dll", "rpcrt4.dll"]))
        windows = Path(tmp) / "compat/pfx/drive_c/windows"
        for folder in ("system32", "syswow64"):
            (windows / folder).mkdir(parents=True)
        return proton / "proton", Path(tmp) / "compat", windows

    def run_repair(self, compat, proton):
        return MODULE["repair_foreign_system_dlls"](str(compat), str(proton))

    def test_zeroed_fex_copies_recover_from_this_proton_without_linking_back_to_it(self):
      with tempfile.TemporaryDirectory() as root:
        proton, compat, windows = self.prefix(root)
        builtins = proton.parent / "files/lib/wine/aarch64-windows"
        images = {"libarm64ecfex.dll": arm64ec_pe_image(), "libwow64fex.dll": pe_image(0xAA64)}
        for name, image in images.items():
          (builtins / name).write_bytes(image)
          (windows / "system32" / name).write_bytes(bytes(len(image) + 1))

        self.assertEqual(2, len(self.run_repair(compat, proton)))
        for name, image in images.items():
          target = windows / "system32" / name
          self.assertEqual(image, target.read_bytes())
          self.assertFalse(target.samefile(builtins / name))
        self.assertEqual([], self.run_repair(compat, proton))

    def test_a_zeroed_fex_copy_that_still_matches_the_record_is_repaired(self):
      for name, image in (("libarm64ecfex.dll", arm64ec_pe_image()), ("libwow64fex.dll", pe_image(0xAA64))):
        with self.subTest(name=name), tempfile.TemporaryDirectory() as root:
          proton, compat, windows = self.prefix(root)
          builtins = proton.parent / "files/lib/wine/aarch64-windows"
          (builtins / name).write_bytes(image)
          target = windows / "system32" / name
          target.write_bytes(image)
          other = windows / "system32/ucrtbase.dll"
          other.write_bytes((builtins / other.name).read_bytes())
          self.assertEqual([], self.run_repair(compat, proton))

          target.write_bytes(bytes(len(image)))
          stat = target.stat()
          store = compat / MODULE["SEEN_MACHINES"]
          record = json.loads(store.read_text())
          record["system32/" + name][:4] = [stat.st_ino, stat.st_size, stat.st_mtime_ns, stat.st_ctime_ns]
          store.write_text(json.dumps(record))

          reads = []
          scope = MODULE["SeenMachines"].machine.__globals__
          real = scope["pe_machine"]
          with patch.dict(scope, {"pe_machine": lambda path: reads.append(Path(path).name) or real(path)}):
            self.assertEqual(["system32/%s (zero-filled)" % name], self.run_repair(compat, proton))
          self.assertEqual(image, target.read_bytes())
          self.assertNotIn(other.name, reads)

    def test_disk_full_removes_the_partial_fex_copy_but_not_the_original(self):
      with tempfile.TemporaryDirectory() as root:
        proton, compat, windows = self.prefix(root)
        target = windows / "system32/libwow64fex.dll"
        target.write_bytes(bytes(64))
        source = proton.parent / "files/lib/wine/aarch64-windows" / target.name
        source.write_bytes(pe_image(0xAA64))
        original = open

        def partial_write(path, mode="r", *args, **kwargs):
          stream = original(path, mode, *args, **kwargs)
          if mode in ("wb", "xb"):
            stream.write(b"MZ")
            stream.write = mock.Mock(side_effect=OSError("disk full"))
          return stream

        with patch("builtins.open", side_effect=partial_write):
          self.assertEqual([], self.run_repair(compat, proton))
        self.assertEqual(bytes(64), target.read_bytes())
        self.assertEqual([target], list(target.parent.iterdir()))
        self.assertEqual(["system32/libwow64fex.dll (zero-filled)"], self.run_repair(compat, proton))

    def test_an_unreadable_or_unwritable_fex_copy_does_not_block_later_repairs(self):
      for operation in ("zeroed_fex_copy", "upscale_link"):
        with self.subTest(operation=operation), tempfile.TemporaryDirectory() as root:
          proton, compat, windows = self.prefix(root)
          name = "libarm64ecfex.dll"
          (proton.parent / "files/lib/wine/aarch64-windows" / name).write_bytes(arm64ec_pe_image())
          broken = windows / "system32" / name
          broken.write_bytes(bytes(128))
          later = windows / "system32/rpcrt4.dll"
          later.write_bytes(pe_image(0x8664))
          failure = mock.Mock(side_effect=PermissionError("access denied"))
          with patch.dict(MODULE["repair_foreign_system_dlls"].__globals__, {operation: failure}):
            self.assertEqual(["system32/rpcrt4.dll (machine 0x8664)"], self.run_repair(compat, proton))
          failure.assert_called_once()
          self.assertEqual(bytes(128), broken.read_bytes())
          self.assertEqual(0xAA64, MODULE["pe_machine"](later))

    def test_fex_repair_requires_only_zeros_and_a_compatible_source(self):
      with tempfile.TemporaryDirectory() as root:
        proton, compat, windows = self.prefix(root)
        builtins = proton.parent / "files/lib/wine/aarch64-windows"
        system = windows / "system32"
        (builtins / "libarm64ecfex.dll").write_bytes(pe_image(0x8664))
        (builtins / "libwow64fex.dll").write_bytes(pe_image(0xAA64))
        files = {"libarm64ecfex.dll": bytes(128), "libwow64fex.dll": bytes(65536) + b"user", "ucrtbase.dll": bytes(128)}
        for name, content in files.items():
          (system / name).write_bytes(content)

        self.assertEqual([], self.run_repair(compat, proton))
        for name, content in files.items():
          self.assertEqual(content, (system / name).read_bytes())

    def test_x64_dll_in_arm64_system32_is_replaced_by_the_builtin(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            (windows / "system32/UCRTBASE.DLL").write_bytes(pe_image(0x8664))
            (windows / "system32/rpcrt4.dll").write_bytes(pe_image(0xAA64))
            fixed = self.run_repair(compat, proton)
            self.assertEqual(["system32/UCRTBASE.DLL (machine 0x8664)"], fixed)
            self.assertTrue((windows / "system32/UCRTBASE.DLL").is_symlink())
            self.assertEqual(0xAA64, MODULE["pe_machine"](windows / "system32/UCRTBASE.DLL"))
            self.assertEqual(0x8664, MODULE["pe_machine"](windows / "system32/UCRTBASE.DLL.foreign-arch"))
            self.assertFalse((windows / "system32/rpcrt4.dll").is_symlink())
            self.assertEqual([], self.run_repair(compat, proton))

    def test_64_bit_dll_in_syswow64_is_replaced(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            (windows / "syswow64/ucrtbase.dll").write_bytes(pe_image(0xAA64))
            self.assertEqual(["syswow64/ucrtbase.dll (machine 0xaa64)"], self.run_repair(compat, proton))
            self.assertEqual(0x14C, MODULE["pe_machine"](windows / "syswow64/ucrtbase.dll"))

    def test_the_new_link_is_absolute_so_it_resolves_from_the_real_folder_of_a_mounted_library(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            card = Path(tmp) / "card/games/library"
            card.mkdir(parents=True)
            os.replace(compat, card / "compat")
            (Path(tmp) / "mounted").symlink_to(card)
            system32 = Path(tmp) / "mounted/compat/pfx/drive_c/windows/system32"
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0x8664))
            self.assertEqual(["system32/ucrtbase.dll (machine 0x8664)"], self.run_repair(Path(tmp) / "mounted/compat", proton))
            builtin = proton.parent / "files/lib/wine/aarch64-windows/ucrtbase.dll"
            self.assertEqual(str(builtin), os.readlink(system32 / "ucrtbase.dll"))
            self.assertTrue(os.path.samefile(card / "compat/pfx/drive_c/windows/system32/ucrtbase.dll", builtin))

    def test_a_relative_link_to_this_protons_dll_becomes_absolute(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtin = proton.parent / "files/lib/wine/aarch64-windows/ucrtbase.dll"
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").symlink_to(os.path.relpath(builtin, system32))
            (system32 / "ucrtbase.dll.foreign-arch").write_bytes(pe_image(0x8664))
            self.assertEqual(["system32/ucrtbase.dll (relative link)"], self.run_repair(compat, proton))
            self.assertEqual(str(builtin), os.readlink(system32 / "ucrtbase.dll"))
            self.assertEqual(["ucrtbase.dll", "ucrtbase.dll.foreign-arch"], sorted(p.name for p in system32.iterdir()))
            self.assertEqual([], self.run_repair(compat, proton))

    def test_a_relative_link_that_dangles_from_the_real_folder_is_rewritten(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            card = Path(tmp) / "card/games/library"
            card.mkdir(parents=True)
            os.replace(compat, card / "compat")
            (Path(tmp) / "mounted").symlink_to(card)
            system32 = Path(tmp) / "mounted/compat/pfx/drive_c/windows/system32"
            builtin = proton.parent / "files/lib/wine/aarch64-windows/ucrtbase.dll"
            (system32 / "ucrtbase.dll").symlink_to(os.path.relpath(builtin, system32))
            self.assertFalse((system32 / "ucrtbase.dll").exists())
            self.assertEqual(["system32/ucrtbase.dll (relative link)"], self.run_repair(Path(tmp) / "mounted/compat", proton))
            self.assertEqual(str(builtin), os.readlink(system32 / "ucrtbase.dll"))

    def test_a_stage_link_left_by_an_interrupted_launch_does_not_block_the_repair(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0x8664))
            (system32 / "ucrtbase.dll.dd-new").symlink_to("stale")
            self.assertEqual(["system32/ucrtbase.dll (machine 0x8664)"], self.run_repair(compat, proton))
            self.assertFalse(os.path.lexists(system32 / "ucrtbase.dll.dd-new"))

    def test_a_backup_cut_short_is_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0x8664))

            def disk_full(source, target):
                target.write(b"MZ")
                raise OSError(28, "No space left on device")

            with mock.patch("shutil.copyfileobj", side_effect=disk_full):
                self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(["ucrtbase.dll"], [p.name for p in system32.iterdir()])
            self.assertEqual(0x8664, MODULE["pe_machine"](system32 / "ucrtbase.dll"))

    def test_prefix_repairs_wait_for_one_another(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            held = os.open(compat / "pfx", os.O_RDONLY | os.O_DIRECTORY)
            fcntl.flock(held, fcntl.LOCK_EX)
            healer = threading.Thread(target=MODULE["heal_prefix"], args=(str(compat), str(proton), {}))
            with contextlib.redirect_stderr(io.StringIO()):
                healer.start()
                healer.join(0.3)
                self.assertFalse(dll.is_symlink())
                os.close(held)
                healer.join(5)
            self.assertTrue(dll.is_symlink())

    def test_the_backup_keeps_the_dlls_mode_and_time(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            dll.chmod(0o640)
            os.utime(dll, (1700000000, 1700000000))
            self.assertEqual(1, len(self.run_repair(compat, proton)))
            backup = (windows / "system32/ucrtbase.dll.foreign-arch").stat()
            self.assertEqual(0o640, backup.st_mode & 0o777)
            self.assertEqual(1700000000, int(backup.st_mtime))

    def test_the_backup_is_private_until_it_gets_the_dlls_mode(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            dll.chmod(0o640)
            umask = os.umask(0o022)
            try:
                with mock.patch("shutil.copystat"):
                    self.assertEqual(1, len(self.run_repair(compat, proton)))
            finally:
                os.umask(umask)
            backup = (windows / "system32/ucrtbase.dll.foreign-arch").stat()
            self.assertEqual(0o600, backup.st_mode & 0o777)

    def test_a_backup_another_repair_made_meanwhile_is_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            dll = system32 / "ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            real_symlink = os.symlink

            def other_repair_copies_first(target, link):
                (system32 / "ucrtbase.dll.foreign-arch").write_bytes(pe_image(0x8664) + b"other")
                real_symlink(target, link)

            with mock.patch("os.symlink", side_effect=other_repair_copies_first):
                self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(pe_image(0x8664) + b"other", (system32 / "ucrtbase.dll.foreign-arch").read_bytes())
            self.assertEqual(pe_image(0x8664), dll.read_bytes())
            self.assertFalse(os.path.lexists(system32 / "ucrtbase.dll.dd-new"))

    def test_a_broken_link_is_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").symlink_to("../../elsewhere/ucrtbase.dll")
            self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual("../../elsewhere/ucrtbase.dll", os.readlink(system32 / "ucrtbase.dll"))

    def test_a_failed_swap_keeps_the_dll_and_leaves_no_backup(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0x8664))
            with mock.patch("os.replace", side_effect=OSError("interrupted")):
                self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(["ucrtbase.dll"], [p.name for p in system32.iterdir()])
            self.assertEqual(0x8664, MODULE["pe_machine"](system32 / "ucrtbase.dll"))

    def test_a_relative_link_to_another_file_is_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            other = Path(tmp) / "other/ucrtbase.dll"
            other.parent.mkdir()
            other.write_bytes(pe_image(0xAA64))
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").symlink_to(os.path.relpath(other, system32))
            self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(os.path.relpath(other, system32), os.readlink(system32 / "ucrtbase.dll"))

    def test_matching_ec_symlinked_unknown_and_non_pe_files_are_left_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0xA641))
            (system32 / "userlib.dll").write_bytes(pe_image(0x8664))
            (system32 / "rpcrt4.dll").write_bytes(b"not a pe file")
            self.assertEqual([], self.run_repair(compat, proton))
            self.assertFalse((system32 / "ucrtbase.dll").is_symlink())
            self.assertEqual(0x8664, MODULE["pe_machine"](system32 / "userlib.dll"))

    def test_x64_dlls_proton_programs_do_not_import_are_kept_in_arm64_system32(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            (builtins / "explorer.exe").write_bytes(program_image(0xAA64, ["shell32.dll"]))
            (builtins / "shell32.dll").write_bytes(program_image(0xAA64, ["msvcp_win.dll"]))
            names = ("vulkan-1.dll", "msvcp140.dll", "VCRUNTIME140.dll", "concrt140.dll", "d3dcompiler_43.dll",
                     "winhttp.dll", "msvcp_win.dll")
            for name in names:
                (builtins / name.lower()).write_bytes(program_image(0xAA64, []))
                (windows / "system32" / name).write_bytes(pe_image(0x8664))
            self.assertEqual(["system32/msvcp_win.dll (machine 0x8664)"], self.run_repair(compat, proton))
            for name in names[:-1]:
                self.assertFalse((windows / "system32" / name).is_symlink())
                self.assertEqual(0x8664, MODULE["pe_machine"](windows / "system32" / name))

    def test_repaired_dll_proton_programs_do_not_import_gets_its_native_copy_back(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            (builtins / "vulkan-1.dll").write_bytes(pe_image(0xAA64))
            system32 = windows / "system32"
            for name in ("vulkan-1.dll", "ucrtbase.dll"):
                (system32 / name).symlink_to(builtins / name)
                (system32 / (name + ".foreign-arch")).write_bytes(pe_image(0x8664))
            (system32 / "vulkan-1.dll.foreign-arch.1").write_bytes(pe_image(0x8664) + b"newest")
            restore = MODULE["restore_compatible_system_dlls"]
            self.assertEqual(["system32/vulkan-1.dll (machine 0x8664)"], restore(str(compat), str(proton)))
            self.assertFalse((system32 / "vulkan-1.dll").is_symlink())
            self.assertTrue((system32 / "vulkan-1.dll").read_bytes().endswith(b"newest"))
            self.assertFalse((system32 / "vulkan-1.dll.foreign-arch.1").exists())
            self.assertTrue((system32 / "ucrtbase.dll").is_symlink())
            self.assertEqual([], restore(str(compat), str(proton)))
            self.assertEqual([], self.run_repair(compat, proton))

    def test_restore_does_not_stat_dlls_without_a_backup(self):
      with tempfile.TemporaryDirectory() as root:
        proton, compat, windows = self.prefix(root)
        builtins = proton.parent / "files/lib/wine/aarch64-windows"
        system = windows / "system32"
        (system / "ucrtbase.dll").symlink_to(builtins / "ucrtbase.dll")
        (system / "rpcrt4.dll").write_bytes(pe_image(0xAA64))
        (system / "rpcrt4.dll.foreign-arch.invalid").write_bytes(pe_image(0xAA64))
        (builtins / "saved.dll").write_bytes(pe_image(0xAA64))
        (system / "saved.dll").symlink_to(builtins / "saved.dll")
        (system / "saved.dll.foreign-arch.2").write_bytes(pe_image(0xAA64))

        with patch("os.stat", wraps=os.stat) as metadata, patch("os.lstat", wraps=os.lstat) as links:
          restored = MODULE["restore_compatible_system_dlls"](str(compat), str(proton))

        self.assertEqual(["system32/saved.dll (machine 0xaa64)"], restored)
        untouched = {"ucrtbase.dll", "rpcrt4.dll"}
        probes = metadata.call_args_list + links.call_args_list
        self.assertEqual([], [call.args[0] for call in probes if Path(call.args[0]).name in untouched])

    def test_restore_skips_proton_directories_when_no_dll_has_a_backup(self):
      with tempfile.TemporaryDirectory() as root:
        proton, compat, windows = self.prefix(root)
        (windows / "system32/ucrtbase.dll").write_bytes(pe_image(0xAA64))
        with patch("os.listdir", wraps=os.listdir) as listings:
          self.assertEqual([], MODULE["restore_compatible_system_dlls"](str(compat), str(proton)))
        self.assertCountEqual([windows / "system32", windows / "syswow64"],
                              [call.args[0] for call in listings.call_args_list])

    def test_prefix_backup_directory_is_listed_once_per_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            system32 = windows / "system32"
            for index in range(12):
                name = "native_%02d.dll" % index
                (builtins / name).write_bytes(pe_image(0xAA64))
                (system32 / name).symlink_to(os.path.relpath(builtins / name, system32))
                (system32 / (name + ".foreign-arch")).write_bytes(pe_image(0x8664))
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0x8664))
            original_listdir = os.listdir
            visited = []

            def counted_listdir(folder):
                if Path(folder) == system32:
                    visited.append(folder)
                return original_listdir(folder)

            with mock.patch("os.listdir", side_effect=counted_listdir):
                restored = MODULE["restore_compatible_system_dlls"](str(compat), str(proton))
                fixed = self.run_repair(compat, proton)
            self.assertEqual(12, len(restored))
            self.assertEqual(["system32/ucrtbase.dll (machine 0x8664)"], fixed)
            # One system32 listing for restore and one for repair, regardless
            # of the number of DLLs and backup files in the prefix.
            self.assertEqual(2, len(visited))

    def test_restore_takes_the_highest_backup_serial_across_gaps(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            (builtins / "vulkan-1.dll").write_bytes(pe_image(0xAA64))
            system32 = windows / "system32"
            (system32 / "vulkan-1.dll").symlink_to(os.path.relpath(builtins / "vulkan-1.dll", system32))
            (system32 / "vulkan-1.dll.foreign-arch.2").write_bytes(pe_image(0x8664) + b"two")
            (system32 / "vulkan-1.dll.foreign-arch.10").write_bytes(pe_image(0x8664) + b"ten")
            self.assertEqual(["system32/vulkan-1.dll (machine 0x8664)"],
                             MODULE["restore_compatible_system_dlls"](str(compat), str(proton)))
            self.assertTrue((system32 / "vulkan-1.dll").read_bytes().endswith(b"ten"))

    def test_unreadable_proton_program_keeps_the_conservative_rule(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            (builtins / "broken.exe").mkdir()
            (builtins / "vulkan-1.dll").write_bytes(pe_image(0xAA64))
            system32 = windows / "system32"
            (system32 / "concrt140.dll").write_bytes(pe_image(0x8664))
            (builtins / "concrt140.dll").write_bytes(pe_image(0xAA64))
            (system32 / "vulkan-1.dll").symlink_to(builtins / "vulkan-1.dll")
            (system32 / "vulkan-1.dll.foreign-arch").write_bytes(pe_image(0x8664))
            self.assertEqual([], MODULE["restore_compatible_system_dlls"](str(compat), str(proton)))
            self.assertTrue((system32 / "vulkan-1.dll").is_symlink())
            self.assertEqual(["system32/concrt140.dll (machine 0x8664)"], self.run_repair(compat, proton))

    def test_new_backup_goes_above_the_highest_existing_serial(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            system32 = windows / "system32"
            (system32 / "ucrtbase.dll").write_bytes(pe_image(0x8664) + b"newest")
            (system32 / "ucrtbase.dll.foreign-arch").write_bytes(pe_image(0x8664))
            (system32 / "ucrtbase.dll.foreign-arch.2").write_bytes(pe_image(0x8664))
            self.assertEqual(["system32/ucrtbase.dll (machine 0x8664)"], self.run_repair(compat, proton))
            self.assertTrue((system32 / "ucrtbase.dll.foreign-arch.3").read_bytes().endswith(b"newest"))
            self.assertFalse((system32 / "ucrtbase.dll.foreign-arch.1").exists())

    def test_truncated_import_table_keeps_the_conservative_rule(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            (builtins / "cut.exe").write_bytes(program_image(0xAA64, ["concrt140.dll"])[:0x20A])
            self.assertIsNone(MODULE["PE"]["pe_imports"](builtins / "cut.exe"))
            self.assertIsNone(MODULE["PE"]["pe_imports"](bytes_path(Path(tmp), program_image(0xAA64, ["a.dll"])[:200])))
            self.assertEqual(set(), MODULE["PE"]["pe_imports"](bytes_path(Path(tmp), program_image(0xAA64, []))))
            moved = bytearray(program_image(0xAA64, ["concrt140.dll"]))
            moved[208:212] = (0x3000).to_bytes(4, "little")
            self.assertIsNone(MODULE["PE"]["pe_imports"](bytes_path(Path(tmp), moved)))
            (builtins / "concrt140.dll").write_bytes(pe_image(0xAA64))
            (windows / "system32/concrt140.dll").write_bytes(pe_image(0x8664))
            self.assertEqual(["system32/concrt140.dll (machine 0x8664)"], self.run_repair(compat, proton))

    def test_restore_leaves_other_links_and_x64_proton_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            builtins = proton.parent / "files/lib/wine/aarch64-windows"
            (builtins / "vulkan-1.dll").write_bytes(pe_image(0xAA64))
            other = Path(tmp) / "other-vulkan-1.dll"
            other.write_bytes(pe_image(0xAA64))
            system32 = windows / "system32"
            (system32 / "vulkan-1.dll").symlink_to(other)
            (system32 / "vulkan-1.dll.foreign-arch").write_bytes(pe_image(0x8664))
            (system32 / "rpcrt4.dll").symlink_to(os.path.relpath(builtins / "rpcrt4.dll", system32))
            (system32 / "rpcrt4.dll.foreign-arch").write_bytes(pe_image(0x14C))
            self.assertEqual([], MODULE["restore_compatible_system_dlls"](str(compat), str(proton)))
            self.assertTrue((system32 / "vulkan-1.dll").is_symlink())
            self.assertTrue((system32 / "rpcrt4.dll").is_symlink())
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp, arm=False)
            dist = proton.parent / "files/lib/wine/x86_64-windows"
            dist.mkdir(parents=True)
            (dist / "vulkan-1.dll").write_bytes(pe_image(0x8664))
            system32 = windows / "system32"
            (system32 / "vulkan-1.dll").symlink_to(os.path.relpath(dist / "vulkan-1.dll", system32))
            (system32 / "vulkan-1.dll.foreign-arch").write_bytes(pe_image(0xAA64))
            self.assertEqual([], MODULE["restore_compatible_system_dlls"](str(compat), str(proton)))
            self.assertTrue((system32 / "vulkan-1.dll").is_symlink())

    def test_final_arm64ec_image_is_not_repaired_as_a_foreign_x64_dll(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(arm64ec_pe_image())
            self.assertEqual(0x8664, MODULE["pe_machine"](dll))
            self.assertTrue(MODULE["PE"]["machine_compatible"](dll, frozenset((0xAA64, 0xA641))))
            self.assertFalse(MODULE["PE"]["machine_compatible"](dll, frozenset((0x8664,))))
            self.assertEqual([], self.run_repair(compat, proton))
            self.assertFalse(dll.is_symlink())

    def test_component_owned_and_native_first_foreign_dlls_are_still_replaced(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            (windows / "system32/ucrtbase.dll").write_bytes(pe_image(0x8664))
            (windows / "system32/rpcrt4.dll").write_bytes(pe_image(0x8664))
            state = {"files": {"drive_c/windows/system32/ucrtbase.dll": {}}}
            (compat / ".droiddeck-wincomponents.json").write_text(json.dumps(state))
            reg = 'WINE REGISTRY Version 2\n\n[Software\\\\Wine\\\\DllOverrides] 1\n"RPCRT4.DLL"="native,builtin"\n'
            (compat / "pfx/user.reg").write_text(reg)
            env = {"WINEDLLOVERRIDES": "ucrtbase=n,b"}
            self.assertEqual(["system32/rpcrt4.dll (machine 0x8664)", "system32/ucrtbase.dll (machine 0x8664)"],
                             sorted(MODULE["repair_foreign_system_dlls"](str(compat), str(proton), env)))
            self.assertEqual(0xAA64, MODULE["pe_machine"](windows / "system32/ucrtbase.dll"))
            self.assertEqual(0xAA64, MODULE["pe_machine"](windows / "system32/rpcrt4.dll"))

    def test_newest_foreign_copy_is_the_only_backup_and_failed_final_replace_restores_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            backup = windows / "system32/ucrtbase.dll.foreign-arch"
            backup.write_bytes(pe_image(0x1234))
            self.assertEqual(["system32/ucrtbase.dll (machine 0x8664)"], self.run_repair(compat, proton))
            self.assertEqual(0x1234, MODULE["pe_machine"](backup))
            self.assertEqual(0x8664, MODULE["pe_machine"](backup.with_name(backup.name + ".1")))
            self.assertEqual(0xAA64, MODULE["pe_machine"](dll))
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            backup = windows / "system32/ucrtbase.dll.foreign-arch"
            backup.write_bytes(pe_image(0x1234))
            real = os.replace
            def flaky_with_backup(src, dst):
                if str(src).endswith(".dd-new"):
                    raise OSError("boom")
                return real(src, dst)
            with mock.patch("os.replace", side_effect=flaky_with_backup):
                self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(0x8664, MODULE["pe_machine"](dll))
            self.assertFalse((windows / "system32/ucrtbase.dll.foreign-arch.1").exists())
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp)
            dll = windows / "system32/ucrtbase.dll"
            dll.write_bytes(pe_image(0x8664))
            real = os.replace
            def flaky(src, dst):
                if str(src).endswith(".dd-new"):
                    raise OSError("boom")
                return real(src, dst)
            with mock.patch("os.replace", side_effect=flaky):
                self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(0x8664, MODULE["pe_machine"](dll))
            self.assertFalse(dll.is_symlink())
            self.assertFalse((windows / "system32/ucrtbase.dll.foreign-arch").exists())
            self.assertFalse((windows / "system32/ucrtbase.dll.dd-new").is_symlink())

    def test_non_arm64_proton_and_missing_prefix_are_untouched(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton, compat, windows = self.prefix(tmp, arm=False)
            (windows / "system32/ucrtbase.dll").write_bytes(pe_image(0x8664))
            self.assertEqual([], self.run_repair(compat, proton))
            self.assertEqual(0x8664, MODULE["pe_machine"](windows / "system32/ucrtbase.dll"))
            self.assertEqual([], self.run_repair(Path(tmp) / "missing", proton))


def wine_image(mark=b"Wine builtin DLL"):
    return pe_image(0xAA64)[:64] + mark + pe_image(0xAA64)[64 + len(mark):]


class OtherWineBuiltinTest(unittest.TestCase):
    def tool(self, root, name, libraries=("kernel32.dll", "winedmo.dll"), default_pfx=True):
        proton = Path(root) / name / "proton"
        lib = proton.parent / "files/lib/wine"
        for libdir in ("aarch64-windows", "i386-windows"):
            (lib / libdir).mkdir(parents=True)
            for library in libraries:
                (lib / libdir / library).write_bytes(wine_image())
        if default_pfx:
            for folder in ("system32", "syswow64"):
                system = proton.parent / "files/share/default_pfx_arm64/drive_c/windows" / folder
                system.mkdir(parents=True)
                for library in libraries:
                    (system / library).write_bytes(wine_image())
        return proton

    def prefix(self, tmp):
        compat = Path(tmp) / "compat"
        windows = compat / "pfx/drive_c/windows"
        for folder in ("system32", "syswow64"):
            (windows / folder).mkdir(parents=True)
        return compat, windows

    def run_removal(self, compat, proton, env=None):
        return MODULE["remove_other_wine_builtins"](str(compat), str(proton), env)

    def test_libraries_another_proton_left_are_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            other = self.tool(tmp, "GE-Proton", ("kernel32.dll", "winedmo.dll", "mpg4c32.dll", "ir50_32.dll"))
            compat, windows = self.prefix(tmp)
            other_lib = other.parent / "files/lib/wine"
            (windows / "system32/mpg4c32.dll").write_bytes(wine_image())
            (windows / "syswow64/mpg4c32.dll").symlink_to(other_lib / "i386-windows/mpg4c32.dll")
            (windows / "system32/IR50_32.DLL").symlink_to(Path(tmp) / "removed/files/lib/wine/aarch64-windows/ir50_32.dll")
            (windows / "syswow64/ir50_32.dll").write_bytes(wine_image(b"Wine placeholder DLL"))
            self.assertEqual(["system32/IR50_32.DLL", "system32/mpg4c32.dll", "syswow64/ir50_32.dll", "syswow64/mpg4c32.dll"],
                             self.run_removal(compat, proton))
            for folder in ("system32", "syswow64"):
                self.assertEqual([], os.listdir(windows / folder))
            self.assertTrue((other_lib / "i386-windows/mpg4c32.dll").is_file())
            self.assertEqual([], self.run_removal(compat, proton))

    def test_own_native_and_unrelated_files_are_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            files = proton.parent / "files"
            (files / "lib/wine/i386-windows/winsock.dll16").write_bytes(wine_image())
            (files / "share/default_pfx_arm64/drive_c/windows/syswow64/libvkd3d-1.dll").write_bytes(wine_image())
            compat, windows = self.prefix(tmp)
            kept = {
                "system32/winedmo.dll": wine_image(),
                "system32/KERNEL32.DLL": wine_image(),
                "syswow64/winsock.dll": wine_image(b"Wine placeholder DLL"),
                "syswow64/libvkd3d-1.dll": wine_image(),
                "system32/xgameruntime.dll": wine_image(b"DroidDeck native"),
                "system32/game_plugin.dll": pe_image(0x8664),
                "system32/mpg4c32.dll.foreign-arch": wine_image(),
                "system32/helper.exe": wine_image(),
                "system32/notes.txt": b"Wine builtin DLL",
            }
            for name, data in kept.items():
                (windows / name).write_bytes(data)
            (windows / "system32/d3d11.dll").symlink_to(Path(tmp) / "dxvk/x64/d3d11.dll")
            self.assertEqual([], self.run_removal(compat, proton))
            for name, data in kept.items():
                self.assertEqual(data, (windows / name).read_bytes())
            self.assertTrue((windows / "system32/d3d11.dll").is_symlink())

    def test_libraries_on_the_wine_dll_path_are_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            audio = Path(tmp) / "directaudio/lib/wine"
            (audio / "aarch64-windows").mkdir(parents=True)
            (audio / "aarch64-windows/winedirectaudio.drv").write_bytes(wine_image())
            compat, windows = self.prefix(tmp)
            link = windows / "system32/winedirectaudio.drv"
            link.symlink_to(audio / "aarch64-windows/winedirectaudio.drv")
            self.assertEqual([], self.run_removal(compat, proton, {"WINEDLLPATH": "%s:/missing" % audio}))
            self.assertTrue(link.is_symlink())

    def test_upscaler_bridges_and_directaudio_drivers_are_kept_whether_on_or_off(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            upscale = Path(tmp) / "droiddeck-upscale"
            bridges = upscale / "bridges/x86_64-windows"
            bridges.mkdir(parents=True)
            audio = Path(tmp) / "directaudio"
            drivers = audio / "linux-wine11/lib/wine/aarch64-windows"
            drivers.mkdir(parents=True)
            (drivers / "winedirectaudio.drv").write_bytes(wine_image())
            compat, windows = self.prefix(tmp)
            names = ("libxess.dll", "amd_fidelityfx_dx12.dll", "nvapi64.dll", "_nvngx.dll", "nvngx.dll", "nvngx_dlss.dll")
            for name in names:
                (bridges / name).write_bytes(wine_image())
                (windows / "system32" / name).write_bytes(wine_image())
            link = windows / "system32/winedirectaudio.drv"
            link.symlink_to(drivers / "winedirectaudio.drv")
            (windows / "system32/mpg4c32.dll").write_bytes(wine_image())
            on = {"WINEDLLPATH": "%s:%s" % (upscale / "bridges", audio / "linux-wine11/lib/wine"),
                  "DD_DIRECTAUDIO": str(audio)}
            roots = {"UPSCALE_ROOT": str(upscale), "DIRECTAUDIO_ROOT": str(audio)}
            with patch.dict(MODULE["remove_other_wine_builtins"].__globals__, roots):
                self.assertEqual(["system32/mpg4c32.dll"], self.run_removal(compat, proton, on))
                self.assertEqual([], self.run_removal(compat, proton, {}))
            for name in names:
                self.assertEqual(wine_image(), (windows / "system32" / name).read_bytes())
            self.assertTrue(link.is_symlink())

    def test_proton_without_a_default_prefix_leaves_the_prefix_alone(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "Unbuilt-Proton", default_pfx=False)
            compat, windows = self.prefix(tmp)
            (windows / "system32/mpg4c32.dll").write_bytes(wine_image())
            self.assertEqual([], self.run_removal(compat, proton))
            self.assertTrue((windows / "system32/mpg4c32.dll").is_file())
            self.assertEqual([], self.run_removal(Path(tmp) / "missing", self.tool(tmp, "DroidDeck-Proton")))

    def test_wine_copies_beside_the_controller_dlls_are_kept(self):
        copies = ("dd-directcontroller-wine-dinput.dll", "dd-directcontroller-wine-dinput8.dll",
                  "dd-directcontroller-wine-xinput.dll")
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            compat, windows = self.prefix(tmp)
            for folder in ("system32", "syswow64"):
                (windows / folder / "dinput8.dll").write_bytes(pe_image(0x8664) + b"dd-directcontroller")
                for name in copies:
                    (windows / folder / name).write_bytes(wine_image())
            self.assertEqual([], self.run_removal(compat, proton))
            (windows / "syswow64/dinput8.dll").write_bytes(pe_image(0x8664))
            self.assertEqual(["syswow64/%s" % name for name in copies], self.run_removal(compat, proton))
            self.assertEqual(sorted(("dinput8.dll", *copies)), sorted(os.listdir(windows / "system32")))

    def test_wine_ddraw_beside_d7vk_is_kept(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            compat, windows = self.prefix(tmp)
            (windows / "syswow64/ddraw_.dll").write_bytes(wine_image())
            (windows / "system32/ddraw_.dll").write_bytes(wine_image())
            self.assertEqual(["system32/ddraw_.dll"], self.run_removal(compat, proton))
            self.assertTrue((windows / "syswow64/ddraw_.dll").is_file())

    def test_prefix_heal_removes_libraries_another_proton_left(self):
        with tempfile.TemporaryDirectory() as tmp:
            proton = self.tool(tmp, "DroidDeck-Proton")
            compat, windows = self.prefix(tmp)
            (windows / "system32/mpg4c32.dll").write_bytes(wine_image())
            (windows / "system32/winedmo.dll").write_bytes(wine_image())
            log = io.StringIO()
            with contextlib.redirect_stderr(log):
                MODULE["heal_prefix"](str(compat), str(proton), {})
            self.assertEqual(["winedmo.dll"], os.listdir(windows / "system32"))
            self.assertIn("this Proton does not ship: system32/mpg4c32.dll", log.getvalue())


class SharedDataHealTest(unittest.TestCase):
    CURRENT = (21, 0x1234abcd, 0x5678ef01, os.getuid(), 1000)
    STALE = (21, 0x0badf00d, 0x0ddba11, 10122, 1000)

    def setUp(self):
        self.globals = MODULE["heal_shared_data"].__globals__
        self.old_machine_id = self.globals["MACHINE_ID"]
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.cleanup)
        machine_id = Path(self.tmp.name) / "machine-id"
        machine_id.write_text("1234abcd5678ef01%s\n" % ("0" * 16))
        self.globals["MACHINE_ID"] = str(machine_id)
        self.compat = Path(self.tmp.name) / "compat"
        self.root = self.compat / "pfx/drive_c/ProgramData"
        self.root.mkdir(parents=True)
        probe = self.root / "probe"
        probe.write_text("")
        try:
            os.setxattr(probe, "user.wine.sd", b"x")
        except OSError:
            self.skipTest("needs user xattrs")
        probe.unlink()

    def cleanup(self):
        self.globals["MACHINE_ID"] = self.old_machine_id
        for folder, dirs, files in os.walk(self.tmp.name):
            for name in dirs + files:
                path = os.path.join(folder, name)
                if not os.path.islink(path):
                    os.chmod(path, 0o700)
        self.tmp.cleanup()

    def own(self, path, subs, authority=5):
        sid = bytes([1, len(subs)]) + authority.to_bytes(6, "big") + struct.pack("<%dI" % len(subs), *subs)
        header = struct.pack("<BBHIIII", 1, 0, 0x8004, len(sid), 0, 0, 0)
        os.setxattr(path, "user.wine.sd", b"\x01\x00" + header + sid, follow_symlinks=False)

    def heal(self):
        return MODULE["heal_shared_data"](str(self.compat))

    def mode(self, path):
        return path.stat().st_mode & 0o777

    def test_entries_a_stale_owner_locked_are_unlocked_and_every_stale_owner_is_cleared(self):
        agent = self.root / "Vendor/Agent"
        (agent / "Logs").mkdir(parents=True)
        (agent / "Agent.dat").write_text("1")
        (agent / "Tools.exe").write_text("x")
        (agent / "Icons").mkdir()
        for path in (agent.parent, agent, agent / "Logs", agent / "Agent.dat", agent / "Tools.exe", agent / "Icons"):
            self.own(path, self.STALE)
        (agent / "Tools.exe").chmod(0o550)
        (agent / "Icons").chmod(0o500)
        (agent / "Agent.dat").chmod(0)
        (agent / "Logs").chmod(0)
        agent.chmod(0)
        self.assertEqual((["Vendor/Agent", "Vendor/Agent/Agent.dat", "Vendor/Agent/Logs"],
                          ["Vendor", "Vendor/Agent", "Vendor/Agent/Agent.dat", "Vendor/Agent/Icons",
                           "Vendor/Agent/Logs", "Vendor/Agent/Tools.exe"]), self.heal())
        self.assertEqual(0o500, self.mode(agent / "Icons"))
        self.assertEqual(0o700, self.mode(agent))
        self.assertEqual(0o700, self.mode(agent / "Logs"))
        self.assertEqual(0o600, self.mode(agent / "Agent.dat"))
        self.assertEqual(0o550, self.mode(agent / "Tools.exe"))
        self.assertEqual("1", (agent / "Agent.dat").read_text())
        (agent / "Logs/new").mkdir()
        for path in (agent.parent, agent, agent / "Logs", agent / "Agent.dat", agent / "Tools.exe", agent / "Icons"):
            self.assertNotIn("user.wine.sd", os.listxattr(path))
        self.assertEqual(([], []), self.heal())

    def test_current_and_well_known_owners_untagged_entries_and_links_are_left_alone(self):
        mine = self.root / "Mine"
        mine.mkdir(mode=0o755)
        self.own(mine, self.CURRENT)
        (mine / "settings.ini").write_text("x")
        self.own(mine / "settings.ini", self.CURRENT)
        (mine / "settings.ini").chmod(0o444)
        denied = self.root / "Denied"
        denied.mkdir()
        self.own(denied, self.CURRENT)
        denied.chmod(0)
        admins = self.root / "Admins"
        admins.mkdir()
        self.own(admins, (32, 544))
        admins.chmod(0o500)
        plain = self.root / "Plain"
        plain.mkdir()
        plain.chmod(0)
        outside = Path(self.tmp.name) / "outside"
        outside.mkdir()
        self.own(outside, self.STALE)
        outside.chmod(0o500)
        (self.root / "Link").symlink_to(outside)
        self.assertEqual(([], []), self.heal())
        self.assertEqual(0o755, self.mode(mine))
        self.assertEqual(0o444, self.mode(mine / "settings.ini"))
        self.assertEqual(0, self.mode(denied))
        self.assertEqual(0o500, self.mode(admins))
        self.assertEqual(0, self.mode(plain))
        self.assertEqual(0o500, self.mode(outside))
        for path in (mine, mine / "settings.ini", admins, outside):
            self.assertIn("user.wine.sd", os.listxattr(path))

    def test_a_locked_program_data_folder_is_healed_before_its_entries(self):
        (self.root / "Vendor").mkdir()
        self.own(self.root / "Vendor", self.STALE)
        (self.root / "Vendor").chmod(0)
        self.own(self.root, self.STALE)
        self.root.chmod(0)
        self.assertEqual(([".", "Vendor"], [".", "Vendor"]), self.heal())
        self.assertEqual(0o700, self.mode(self.root))
        self.assertEqual(0o700, self.mode(self.root / "Vendor"))

    def test_a_heal_waits_while_another_launch_heals_the_same_prefix(self):
        (self.root / "Vendor").mkdir()
        self.own(self.root / "Vendor", self.STALE)
        (self.root / "Vendor").chmod(0)
        results = []
        lock = os.open(self.compat / "pfx", os.O_RDONLY | os.O_DIRECTORY)
        try:
            fcntl.flock(lock, fcntl.LOCK_EX)
            worker = threading.Thread(target=lambda: results.append(self.heal()))
            worker.start()
            worker.join(0.3)
            self.assertTrue(worker.is_alive())
            self.assertEqual(0, self.mode(self.root / "Vendor"))
        finally:
            os.close(lock)
        worker.join(10)
        self.assertEqual([(["Vendor"], ["Vendor"])], results)

    def test_user_sid_follows_wine_for_a_missing_or_short_machine_id(self):
        sid = MODULE["wine_user_sid"]
        self.assertEqual(self.CURRENT, sid())
        self.globals["MACHINE_ID"] = str(Path(self.tmp.name) / "missing")
        self.assertEqual((21, 0, 0, 0, 1000), sid())
        short = Path(self.tmp.name) / "short"
        short.write_text("1234\n")
        self.globals["MACHINE_ID"] = str(short)
        self.assertEqual((21, 0, 0, 0, 1000), sid())
        binary = Path(self.tmp.name) / "binary"
        binary.write_bytes(b"\xff\xfe" + b"0" * 15)
        self.globals["MACHINE_ID"] = str(binary)
        self.assertEqual((21, 0, 0, os.getuid(), 1000), sid())
        signed = Path(self.tmp.name) / "signed"
        signed.write_text("+234abcd5678ef01\n")
        self.globals["MACHINE_ID"] = str(signed)
        self.assertEqual((21, 0x234abcd, 0x5678ef01, os.getuid(), 1000), sid())
        signed.write_text("-000000000000001\n")
        self.assertEqual((21, 0xffffffff, 0xffffffff, os.getuid(), 1000), sid())

    def test_prefix_without_shared_data_is_skipped(self):
        self.assertEqual(([], []), MODULE["heal_shared_data"](str(Path(self.tmp.name) / "missing")))


class DotLocalDllRedirectionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

    def test_adds_dot_local_dll_directory_to_winepath(self):
        exe = self.root / "Fahrenheit.exe"
        exe.write_bytes(b"MZ")
        local_dir = self.root / "Fahrenheit.exe.local"
        local_dir.mkdir()
        (local_dir / "Qt5Core.dll").write_bytes(b"MZ")

        env, extra, notes = MODULE["engine_fixes"](str(exe), [], "312840")
        expected = "Z:" + str(local_dir).replace("/", "\\")
        self.assertEqual(expected, env.get("WINEPATH"))
        self.assertEqual([], extra)
        self.assertTrue(any("Fahrenheit.exe.local" in n for n in notes))

    def test_matches_dot_local_directory_case_insensitively(self):
        exe = self.root / "Fahrenheit.exe"
        exe.write_bytes(b"MZ")
        local_dir = self.root / "fahrenheit.exe.local"
        local_dir.mkdir()
        (local_dir / "SDL2.DLL").write_bytes(b"MZ")

        env, _, _ = MODULE["engine_fixes"](str(exe), [], "312840")
        self.assertEqual("Z:" + str(local_dir).replace("/", "\\"), env.get("WINEPATH"))

    def test_ignores_empty_dir_file_and_non_exe(self):
        empty_exe = self.root / "Empty.exe"
        empty_exe.write_bytes(b"MZ")
        (self.root / "Empty.exe.local").mkdir()
        self.assertNotIn("WINEPATH", MODULE["engine_fixes"](str(empty_exe), [])[0])

        file_exe = self.root / "File.exe"
        file_exe.write_bytes(b"MZ")
        (self.root / "File.exe.local").write_text("")
        self.assertNotIn("WINEPATH", MODULE["engine_fixes"](str(file_exe), [])[0])

        linux_bin = self.root / "Game"
        linux_bin.write_bytes(b"\x7fELF")
        local_dir = self.root / "Game.local"
        local_dir.mkdir()
        (local_dir / "foo.dll").write_bytes(b"MZ")
        self.assertNotIn("WINEPATH", MODULE["engine_fixes"](str(linux_bin), [])[0])

    def test_resolves_dot_local_through_store_launcher_sidecar(self):
        launcher = self.root / MODULE["STORE_LAUNCHER"]
        launcher.write_text("@echo off\n")
        (self.root / MODULE["STORE_SIDECAR"]).write_text(json.dumps({"exe": "Fahrenheit.exe"}))
        exe = self.root / "Fahrenheit.exe"
        exe.write_bytes(b"MZ")
        local_dir = self.root / "Fahrenheit.exe.local"
        local_dir.mkdir()
        (local_dir / "Qt5Widgets.dll").write_bytes(b"MZ")

        env, _, _ = MODULE["engine_fixes"](str(launcher), [], "312840")
        self.assertEqual("Z:" + str(local_dir).replace("/", "\\"), env.get("WINEPATH"))

    def test_resolves_symlinks_before_converting_dot_local_dir(self):
        library = self.root / "library"
        sub = library / "sub"
        sub.mkdir(parents=True)
        local_dir = library / "Game.exe.local"
        local_dir.mkdir()
        (local_dir / "helper.dll").write_bytes(b"MZ")
        games = self.root / "games"
        games.mkdir()
        link = games / "link"
        link.symlink_to(sub)
        exe = str(games / "link" / ".." / "Game.exe")

        env, _, _ = MODULE["engine_fixes"](exe, [], "312840")
        expected = "Z:" + os.path.realpath(str(local_dir)).replace("/", "\\")
        self.assertEqual(expected, env.get("WINEPATH"))

    def test_apply_config_merges_and_deduplicates_winepath_and_respects_unset(self):
        fix_path = r"Z:\root\Kelvin\Fahrenheit.exe.local"
        config = {"version": 1, "shared": {"WINEPATH": r"C:\shared"}, "games": {"312840": {"WINEPATH": r"S:\custom"}}}
        got = MODULE["apply_config"]({}, config, "312840", {"WINEPATH": fix_path})
        self.assertEqual(r"S:\custom;" + fix_path, got["WINEPATH"])

        dedup = MODULE["apply_config"](
            {},
            {"version": 1, "games": {"312840": {"WINEPATH": fix_path.lower()}}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertEqual(fix_path.lower(), dedup["WINEPATH"])

        unset = MODULE["apply_config"](
            {},
            {"version": 1, "games": {"312840": {"WINEPATH": None}}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertNotIn("WINEPATH", unset)

        shared_unset = MODULE["apply_config"](
            {"WINEPATH": r"C:\inherited"},
            {"version": 1, "shared": {"WINEPATH": None}, "games": {}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertNotIn("WINEPATH", shared_unset)

        game_overrides_shared_unset = MODULE["apply_config"](
            {},
            {"version": 1, "shared": {"WINEPATH": None}, "games": {"312840": {"WINEPATH": r"S:\custom"}}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertEqual(r"S:\custom;" + fix_path, game_overrides_shared_unset["WINEPATH"])

    def test_apply_config_keeps_shared_winepath_when_merge_exceeds_limit(self):
        fix_path = r"Z:\root\Kelvin\Fahrenheit.exe.local"
        shared = "C:\\" + ("a" * 8180)
        got_shared = MODULE["apply_config"](
            {},
            {"version": 1, "shared": {"WINEPATH": shared}, "games": {}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertEqual(shared, got_shared["WINEPATH"])

        got_inherited = MODULE["apply_config"](
            {"WINEPATH": shared},
            {"version": 1, "shared": {}, "games": {}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertEqual(shared, got_inherited["WINEPATH"])

        oversized_inherited = "C:\\" + ("b" * 9000)
        got_oversized = MODULE["apply_config"](
            {"WINEPATH": oversized_inherited},
            {"version": 1, "shared": {}, "games": {}},
            "312840",
            {"WINEPATH": fix_path},
        )
        self.assertEqual(oversized_inherited, got_oversized["WINEPATH"])
        with self.assertRaises(ValueError):
            MODULE["apply_config"](
                {},
                {"version": 1, "shared": {"WINEPATH": oversized_inherited}, "games": {}},
                "312840",
                {"WINEPATH": fix_path},
            )


if __name__ == "__main__":
    unittest.main()


class ForceSsbsTest(unittest.TestCase):
    def test_libssbs_is_preloaded_only_when_asked_and_only_into_arm64_proton(self):
        with tempfile.TemporaryDirectory() as tmp:
            arm = Path(tmp) / "arm"
            (arm / "files/lib/wine/aarch64-unix").mkdir(parents=True)
            x86 = Path(tmp) / "x86"
            (x86 / "files/lib/wine/x86_64-unix").mkdir(parents=True)
            lib = Path(tmp) / "libssbs.so"
            lib.write_bytes(b"\x7fELF")
            g = MODULE["force_ssbs"].__globals__
            old = g["SSBS_LIB"]
            g["SSBS_LIB"] = str(lib)
            try:
                env = {"LD_PRELOAD": "/usr/local/lib/libddsession.so"}
                self.assertEqual(MODULE["force_ssbs"]([str(arm / "proton"), "waitforexitandrun"], env), env)
                on = dict(env, DROIDDECK_FORCE_SSBS="1")
                got = MODULE["force_ssbs"]([str(arm / "proton"), "waitforexitandrun"], on)
                self.assertEqual(got["LD_PRELOAD"], "/usr/local/lib/libddsession.so:" + str(lib))
                self.assertEqual(MODULE["force_ssbs"]([str(arm / "proton")], got)["LD_PRELOAD"], got["LD_PRELOAD"])
                self.assertEqual(MODULE["force_ssbs"]([str(x86 / "proton")], on), on)
            finally:
                g["SSBS_LIB"] = old


class UnreadableRegistryTest(unittest.TestCase):
    GOOD = b'WINE REGISTRY Version 2\n;; All keys relative to \\\\Machine\n\n#arch=win64\n\n'
    HIVES = ("system.reg", "userdef.reg", "user.reg")

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.compat = self.root / "compat"
        self.pfx = self.compat / "pfx"
        self.pfx.mkdir(parents=True)
        self.tool = self.root / "tool"
        self.env = {"DD_WINE_SERVER_BASE": str(self.root / "wine"), "PROTON_USE_ARM64": "0"}

    def template(self, folder="files/share/default_pfx"):
        target = self.tool / folder
        target.mkdir(parents=True)
        for name in self.HIVES:
            (target / name).write_bytes(self.GOOD + b'[Template]\n"MachineGuid"="shared"\n')

    def hives(self, content):
        for name in self.HIVES:
            (self.pfx / name).write_bytes(content)

    def guard(self):
        with contextlib.redirect_stderr(io.StringIO()) as output:
            MODULE["guard_registry"](str(self.compat), str(self.tool / "proton"), self.env)
            MODULE["guard_registry"](str(self.compat), str(self.tool / "proton"), self.env, keep=True)
        return output.getvalue()

    def kept(self, name):
        with zipfile.ZipFile(self.pfx / ".droiddeck-registry.zip") as copy:
            return copy.read(name)

    def test_the_last_good_copy_comes_back_after_the_files_are_lost(self):
        self.template()
        for lost in (b"", b"\0" * 9000):
            self.hives(self.GOOD + b"[Game settings]\n")
            (self.pfx / "winetricks.log").write_text("d3dx9\n")
            self.assertEqual("", self.guard())
            self.hives(lost)
            self.assertIn("system.reg (last good copy)", self.guard())
            for name in self.HIVES:
                self.assertEqual(self.GOOD + b"[Game settings]\n", (self.pfx / name).read_bytes())
                self.assertFalse((self.pfx / (name + ".damaged")).exists())
            self.assertTrue((self.pfx / "winetricks.log").exists())
            self.assertEqual("", self.guard())

    def test_a_prefix_without_a_copy_gets_protons_registry_and_runs_its_installers_again(self):
        for folder in ("files/share/default_pfx", "files/default_pfx"):
            with self.subTest(folder):
                self.tool = self.root / folder.replace("/", "-")
                self.template(folder)
                shutil.rmtree(self.pfx)
                self.pfx.mkdir()
                self.hives(b"\0" * 9000)
                save = self.pfx / "drive_c/save.dat"
                save.parent.mkdir()
                save.write_text("progress")
                records = ("winetricks.log", ".droiddeck-install-scripts", ".droiddeck-ea-guards", ".droiddeck-bionic")
                for record in records:
                    (self.pfx / record).write_text("done")
                self.assertIn("user.reg (Proton's own)", self.guard())
                text = (self.pfx / "system.reg").read_bytes()
                self.assertTrue(text.startswith(self.GOOD + b"[Template]\n"))
                self.assertNotIn(b"shared", text)
                self.assertEqual("progress", save.read_text())
                self.assertFalse(any((self.pfx / record).exists() for record in records))

    def test_only_the_unreadable_file_is_replaced_and_its_remains_are_kept(self):
        self.template()
        self.hives(self.GOOD + b"[Mine]\n")
        (self.pfx / "user.reg").write_bytes(b"\0" * 4096 + b"\n[Rest]\n")
        self.guard()
        self.assertIn(b"[Mine]", (self.pfx / "system.reg").read_bytes())
        self.assertIn(b"[Template]", (self.pfx / "user.reg").read_bytes())
        self.assertIn(b"[Rest]", (self.pfx / "user.reg.damaged").read_bytes())

    def test_a_file_that_lost_its_names_does_not_leave_nameless_values_aside(self):
        rows = b'WINE REGISTRY Version 2\n\n' + b"\0" * 40 + b'"=hex:01,02\n"Next"="kept nowhere"\n\n[Rest] 1\n"A"="1"\n'
        aside = MODULE["without_sign_in"](rows)
        self.assertEqual(b'WINE REGISTRY Version 2\n\n[Rest] 1\n"A"="1"\n', aside)

    def test_a_damaged_copy_is_never_used(self):
        self.template()
        self.hives(self.GOOD)
        self.guard()
        copy = self.pfx / ".droiddeck-registry.zip"
        copy.write_bytes(b"\0" * copy.stat().st_size)
        self.hives(b"")
        self.assertIn("system.reg (Proton's own)", self.guard())

    def test_a_prefix_in_use_a_new_one_and_one_without_a_template_are_left_alone(self):
        self.assertEqual("", self.guard())
        self.assertEqual([], list(self.pfx.iterdir()))
        self.hives(b"")
        self.assertIn("has no replacement", self.guard())
        self.assertEqual(b"", (self.pfx / "system.reg").read_bytes())
        self.template()
        st = self.pfx.stat()
        server = self.root / "wine" / ("server-%x-%x" % (st.st_dev, st.st_ino))
        server.mkdir(parents=True)
        (server / "socket").touch()
        self.assertEqual("", self.guard())
        self.assertEqual(b"", (self.pfx / "system.reg").read_bytes())
        self.hives(self.GOOD)
        self.guard()
        self.assertFalse((self.pfx / ".droiddeck-registry.zip").exists())

    def test_the_copy_is_renewed_only_when_the_registry_changed(self):
        self.hives(self.GOOD)
        self.guard()
        copy = self.pfx / ".droiddeck-registry.zip"
        first = copy.stat().st_ino
        self.guard()
        self.assertEqual(first, copy.stat().st_ino)
        reg = self.pfx / "system.reg"
        before = reg.stat()
        reg.write_bytes(self.GOOD.replace(b"win64", b"win32"))
        os.utime(reg, ns=(before.st_atime_ns, before.st_mtime_ns))
        self.guard()
        self.assertIn(b"win32", self.kept("system.reg"))

    def test_a_file_damaged_inside_never_replaces_the_copy_and_comes_back_from_it(self):
        self.template()
        whole = self.GOOD + b'[Mine]\n"A"="1"\n[Last]\n"B"="2"\n'
        for damaged in (whole[:-6], whole.replace(b'"A"="1"', b"\0" * 7)):
            with self.subTest(damaged):
                shutil.rmtree(self.pfx)
                self.pfx.mkdir()
                self.hives(damaged)
                self.assertEqual("", self.guard())
                self.assertEqual(damaged, (self.pfx / "user.reg").read_bytes())
                self.assertFalse((self.pfx / ".droiddeck-registry.zip").exists())
                self.hives(whole)
                self.guard()
                (self.pfx / "user.reg").write_bytes(damaged)
                self.assertIn("user.reg (last good copy)", self.guard())
                self.assertEqual(whole, (self.pfx / "user.reg").read_bytes())
                self.assertEqual(damaged.replace(b"\0" * 7 + b"\n", b""), (self.pfx / "user.reg.damaged").read_bytes())

    def test_a_registry_written_while_it_is_copied_does_not_replace_the_copy(self):
        self.hives(self.GOOD)
        self.guard()
        self.hives(self.GOOD + b"[Second]\n")
        written = zipfile.ZipFile.writestr

        def write(archive, *args):
            (self.pfx / "user.reg").write_bytes(self.GOOD + b"[Third]\n[Fourth]\n")
            return written(archive, *args)

        with mock.patch.object(zipfile.ZipFile, "writestr", write):
            self.guard()
        self.assertEqual(self.GOOD, self.kept("system.reg"))
        self.guard()
        self.assertIn(b"[Second]", self.kept("system.reg"))
        self.assertIn(b"[Fourth]", self.kept("user.reg"))

    def test_an_archive_that_cannot_be_read_does_not_stop_the_launch(self):
        self.template()
        for flag, method in ((1, 0), (0, 99)):
            with self.subTest(flag=flag, method=method):
                self.hives(self.GOOD)
                (self.pfx / ".droiddeck-registry.zip").unlink(missing_ok=True)
                self.guard()
                copy = self.pfx / ".droiddeck-registry.zip"
                data = bytearray(copy.read_bytes())
                for signature, at in ((b"PK\3\4", 6), (b"PK\1\2", 8)):
                    start = data.find(signature)
                    while start >= 0:
                        data[start + at] |= flag
                        if method:
                            data[start + at + 2] = method
                        start = data.find(signature, start + 4)
                copy.write_bytes(data)
                self.hives(b"")
                self.assertIn("system.reg (Proton's own)", self.guard())
                self.assertIn(b"[Template]", self.kept("system.reg"))

    def test_sign_in_values_of_one_launch_are_not_kept_or_brought_back(self):
        key = b"[Software\\\\Blizzard Entertainment\\\\Battle.net\\\\Launch Options\\\\Pro] 1\n\"WEB_TOKEN\"=\"earlier\"\n\n"
        signed_in = self.GOOD + key + b"[Mine]\n"
        self.hives(signed_in)
        self.guard()
        self.assertEqual(signed_in, (self.pfx / "user.reg").read_bytes())
        self.assertEqual(self.GOOD + b"[Mine]\n", self.kept("user.reg"))
        copy = self.pfx / ".droiddeck-registry.zip"
        first = copy.stat().st_ino
        self.guard()
        self.assertEqual(first, copy.stat().st_ino)
        with zipfile.ZipFile(copy, "w") as archive:
            for name in self.HIVES:
                archive.writestr(name, signed_in)
        (self.pfx / "user.reg").write_bytes(b"")
        self.assertIn("user.reg (last good copy)", self.guard())
        self.assertEqual(self.GOOD + b"[Mine]\n", (self.pfx / "user.reg").read_bytes())

    def test_the_copy_is_not_renewed_when_the_components_could_not_be_prepared(self):
        for settled, prepared, renewed in ((True, None, []), (True, "", [True]), (False, "", [])):
            with self.subTest(settled=settled, prepared=prepared):
                kept = []
                stubs = launch_stubs({
                    "win_components": lambda *args: prepared,
                    "guard_registry": lambda *args, keep=False: kept.append(keep) if keep else settled,
                    "start": lambda command, env, *args: 7,
                })
                environment = {"HOME": str(self.root), "SteamGameId": "42", "STEAM_COMPAT_DATA_PATH": str(self.root / "compatdata/42")}
                command = ["game-env", "/stock/proton", "waitforexitandrun", "/game/game.exe"]
                with patch.dict(os.environ, environment, clear=True), patch.object(sys, "argv", command), \
                        patch.dict(MODULE["main"].__globals__, stubs):
                    self.assertEqual(7, MODULE["main"]())
                self.assertEqual(renewed, kept)

    def test_a_prefix_set_in_the_game_profile_is_checked_and_kept_too(self):
        own, inherited = str(self.root / "own"), str(self.root / "compatdata/42")
        profile = self.root / ".config/droiddeck/game-environment.json"
        profile.parent.mkdir(parents=True)
        profile.write_text(json.dumps({"version": 1, "games": {"42": {"STEAM_COMPAT_DATA_PATH": own + "/"}}}))
        for damaged, kept in ((None, [inherited, own]), (own, [])):
            with self.subTest(damaged=damaged):
                seen = {False: [], True: []}
                stubs = launch_stubs({
                    "win_components": lambda *args: "",
                    "guard_registry": lambda path, *args, keep=False: seen[keep].append(path) or path != damaged,
                    "start": lambda *args: 7,
                })
                environment = {"HOME": str(self.root), "SteamGameId": "42", "STEAM_COMPAT_DATA_PATH": inherited}
                command = ["game-env", "/stock/proton", "waitforexitandrun", "/game/game.exe"]
                with patch.dict(os.environ, environment, clear=True), patch.object(sys, "argv", command), \
                        patch.dict(MODULE["main"].__globals__, stubs):
                    self.assertEqual(7, MODULE["main"]())
                self.assertEqual({False: [inherited, own], True: kept}, seen)

    def test_a_repair_another_launch_leaves_behind_is_finished_before_the_game_starts(self):
        for repairs, starts in ((True, ["guard", "components", "guard", "components", "keep", "start"]),
                                (False, ["guard", "components", "guard", "start"])):
            with self.subTest(repairs=repairs):
                steps = []
                compat = self.root / ("compatdata/%d" % (41 + repairs))
                (compat / "pfx").mkdir(parents=True)
                journal = compat / "pfx" / MODULE["HIVE_REPAIR"]

                def guard(*args, keep=False):
                    steps.append("keep" if keep else "guard")
                    if repairs:
                        journal.unlink(missing_ok=True)
                    return not journal.exists()

                def components(*args):
                    steps.append("components")
                    if steps.count("components") > 1:
                        return ""
                    journal.write_bytes(b"left")
                    return None

                stubs = launch_stubs({"win_components": components, "guard_registry": guard,
                                      "start": lambda *args: steps.append("start") or 7})
                environment = {"HOME": str(self.root), "SteamGameId": "42", "STEAM_COMPAT_DATA_PATH": str(compat)}
                command = ["game-env", "/stock/proton", "waitforexitandrun", "/game/game.exe"]
                with patch.dict(os.environ, environment, clear=True), patch.object(sys, "argv", command), \
                        patch.dict(MODULE["main"].__globals__, stubs):
                    self.assertEqual(7, MODULE["main"]())
                self.assertEqual(starts, steps)

    def test_the_records_go_back_with_the_registry_they_describe(self):
        self.template()
        self.hives(self.GOOD)
        guards, stamp = self.pfx / ".droiddeck-ea-guards", self.pfx / ".droiddeck-install-scripts"
        guards.write_text("seeded")
        self.guard()
        guards.unlink()
        stamp.write_text("done")
        (self.pfx / "user.reg").write_bytes(b"")
        self.guard()
        self.assertFalse(guards.exists())
        self.assertEqual("done", stamp.read_text())
        (self.pfx / ".droiddeck-registry.zip").unlink()
        guards.write_text("seeded")
        stamp.unlink()
        self.guard()
        guards.unlink()
        stamp.write_text("done")
        (self.pfx / "system.reg").write_bytes(b"")
        self.guard()
        self.assertEqual("seeded", guards.read_text())
        self.assertFalse(stamp.exists())

    def test_a_components_registry_record_goes_back_and_its_file_record_stays(self):
        self.template()
        state = self.compat / ".droiddeck-wincomponents.json"
        old = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}, "HKCU\tb\ty": {"prev": None, "hive": "HKCU"}}
        self.hives(self.GOOD)
        state.write_text(json.dumps({"files": {"a.dll": "a"}, "registry": old}))
        self.guard()
        state.write_text(json.dumps({"files": {}, "registry": {}}))
        (self.pfx / "system.reg").write_bytes(b"")
        self.guard()
        self.assertEqual({"files": {}, "registry": {"HKLM\ta\tx": old["HKLM\ta\tx"]}}, json.loads(state.read_text()))
        (self.pfx / ".droiddeck-registry.zip").unlink()
        (self.pfx / "system.reg").write_bytes(b"")
        self.guard()
        self.assertEqual({"files": {}, "registry": {}}, json.loads(state.read_text()))

    def test_a_lost_component_state_gets_the_ownership_of_the_restored_values_back(self):
        state = self.compat / ".droiddeck-wincomponents.json"
        machine = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}}
        for lost in (None, b"", b"[]", b'{"files": 1}'):
            with self.subTest(lost):
                self.hives(self.GOOD)
                state.write_text(json.dumps({"files": {"a.dll": "a"}, "registry": dict(machine, **{"HKCU\tb\ty": {}})}))
                self.guard()
                state.unlink() if lost is None else state.write_bytes(lost)
                (self.pfx / "system.reg").write_bytes(b"")
                self.guard()
                self.assertEqual({"files": {}, "registry": machine}, json.loads(state.read_text()))

    def test_a_prefix_without_components_gets_no_component_state(self):
        self.template()
        self.hives(b"")
        self.guard()
        self.assertFalse((self.compat / ".droiddeck-wincomponents.json").exists())

    def test_store_setup_runs_again_when_either_registry_file_was_replaced(self):
        self.template()
        cases = [(name, record) for name in ("system.reg", "user.reg")
                 for record in ("ea-registry-game", "ea-touchup-game", "ubisoft-setup-0-game")]
        for name, record in cases:
            marker = self.pfx / (".droiddeck-" + record)
            with self.subTest(name, record=record):
                self.hives(self.GOOD)
                marker.unlink(missing_ok=True)
                self.guard()
                marker.write_text("done")
                (self.pfx / name).write_bytes(b"")
                self.guard()
                self.assertFalse(marker.exists())

    def test_a_record_of_both_files_survives_one_loss_only_when_the_other_file_agrees(self):
        self.template()
        marker = self.pfx / ".droiddeck-ea-registry-game"
        for kept, current, expected in (("a", "a", "a"), ("a", "ab", "a"), ("a", "b", None), ("a", None, None)):
            with self.subTest(kept=kept, current=current):
                (self.pfx / ".droiddeck-registry.zip").unlink(missing_ok=True)
                self.hives(self.GOOD)
                marker.write_text(kept)
                self.guard()
                marker.unlink()
                if current is not None:
                    marker.write_text(current)
                (self.pfx / "user.reg").write_bytes(b"")
                self.guard()
                self.assertEqual(expected, marker.read_text() if marker.exists() else None)

    def test_the_set_aside_file_holds_no_sign_in(self):
        secret = b'[Software\\\\Blizzard Entertainment\\\\Battle.net\\\\Launch Options\\\\Game] 1\n"WEB_TOKEN"="secret"\n'
        self.hives(self.GOOD)
        self.guard()
        (self.pfx / "user.reg").write_bytes(self.GOOD + secret + b"[Rest]\n\"cut")
        self.guard()
        aside = (self.pfx / "user.reg.damaged").read_bytes()
        self.assertNotIn(b"secret", aside)
        self.assertIn(b"[Rest]", aside)

    def test_the_set_aside_file_holds_no_sign_in_when_zeros_cover_part_of_its_section(self):
        head = b"[Software\\\\Blizzard Entertainment\\\\Battle.net\\\\"
        section = head + b'Launch Options\\\\Game] 1\n"LOCALE"="deDE"\n"WEB_TOKEN"=hex:73,65,63,72,\\\n  65,74\n'
        whole = self.GOOD + head + b'Other] 1\n"Kept"="1"\n' + section + b'[Rest]\n"B"="2"\n'
        self.hives(self.GOOD)
        self.guard()
        start = whole.index(section)
        for first, last in ((0, 1), (1, 4), (len(head), len(head) + 3), (-3, 6), (len(section) - 34, len(section) - 24), (3, len(section) - 24)):
            with self.subTest(first=first, last=last):
                (self.pfx / "user.reg").write_bytes(whole[:start + first] + b"\0" * (last - first) + whole[start + last:])
                self.guard()
                aside = (self.pfx / "user.reg.damaged").read_bytes()
                self.assertNotIn(b"73,65", aside)
                self.assertNotIn(b"65,74", aside)
                self.assertIn(b'[Rest]\n"B"="2"\n', aside)

    def test_components_are_marked_unfinished_before_they_change_and_cleared_after_under_the_lock(self):
        note = self.pfx / ".droiddeck-components-unfinished"
        self.hives(self.GOOD)

        def apply(*_, **__):
            self.assertTrue(note.exists())
            if fails:
                raise OSError("stopped")
            return [], []

        cleared = []

        def overrides(_):
            cleared.append(note.exists())
            return ""

        module = {"wait_for_pending": lambda _: True, "apply": apply, "overrides_value": overrides}
        for fails, value in ((True, None), (False, "")):
            with self.subTest(fails=fails), \
                    mock.patch.object(MODULE["win_components"].__globals__["runpy"], "run_path", return_value=module):
                self.assertEqual(value, MODULE["win_components"](str(self.compat), "1"))
                self.assertEqual(fails, note.exists())
        self.assertEqual([True], cleared)

    def test_unfinished_components_hold_the_copy_back_until_they_are_done(self):
        self.hives(self.GOOD)
        self.guard()
        self.hives(self.GOOD + b"[Changed]\n")
        MODULE["note_components"](str(self.compat), False)
        self.guard()
        self.assertEqual(self.GOOD, self.kept("system.reg"))
        MODULE["note_components"](str(self.compat), True)
        self.guard()
        self.assertEqual(self.GOOD + b"[Changed]\n", self.kept("system.reg"))

    def test_the_record_of_copied_game_files_is_left_alone(self):
        self.template()
        marker = self.pfx / ".droiddeck-gog-support"
        self.hives(self.GOOD)
        self.guard()
        marker.write_text("done")
        self.hives(b"")
        self.guard()
        self.assertEqual("done", marker.read_text())

    def test_a_copy_that_went_bad_in_storage_is_written_again(self):
        self.hives(self.GOOD + b'"A"="1"\n' * 50)
        self.guard()
        copy = self.pfx / ".droiddeck-registry.zip"
        good = copy.read_bytes()
        with zipfile.ZipFile(copy) as kept:
            start = kept.infolist()[0].header_offset + 30 + len("system.reg")
        copy.write_bytes(good[:start + 20] + bytes([good[start + 20] ^ 0xFF]) + good[start + 21:])
        self.guard()
        self.assertEqual(good, copy.read_bytes())

    def test_components_are_applied_while_the_prefix_is_locked_and_waited_for_before(self):
        seen = []

        def locked():
            handle = os.open(self.pfx, os.O_RDONLY | os.O_DIRECTORY)
            try:
                fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
                return False
            except BlockingIOError:
                return True
            finally:
                os.close(handle)

        def apply(compat, app_id, wait=None, **_):
            seen.append(("apply", locked(), wait(app_id)))
            return [], []

        module = {"wait_for_pending": lambda app_id: seen.append(("wait", locked())) or "waited",
                  "apply": apply, "overrides_value": lambda names: ""}
        with mock.patch.object(MODULE["win_components"].__globals__["runpy"], "run_path", return_value=module):
            MODULE["win_components"](str(self.compat), "1")
        self.assertEqual([("wait", False), ("apply", True, "waited")], seen)
        self.assertFalse(locked())

    def test_components_wait_when_another_launch_leaves_a_repair_behind_before_the_prefix_is_locked(self):
        applied = []
        journal = self.pfx / MODULE["HIVE_REPAIR"]
        module = {"wait_for_pending": lambda _: journal.write_bytes(b"left") and True,
                  "apply": lambda *a, **k: applied.append(a) or ([], []), "overrides_value": lambda names: "d3d9=n"}
        self.hives(self.GOOD)
        with mock.patch.object(MODULE["win_components"].__globals__["runpy"], "run_path", return_value=module), \
                contextlib.redirect_stderr(io.StringIO()) as said:
            self.assertIsNone(MODULE["win_components"](str(self.compat), "1"))
            self.assertIn("registry waits for a repair", said.getvalue())
            self.assertFalse((self.pfx / MODULE["COMPONENTS_UNFINISHED"]).exists())
            self.assertEqual([], applied)
            journal.unlink()
            module["wait_for_pending"] = lambda _: True
            self.assertEqual("d3d9=n", MODULE["win_components"](str(self.compat), "1"))
        self.assertEqual(1, len(applied))

    def test_components_leave_a_damaged_registry_alone_when_nothing_can_repair_it(self):
        applied = []
        module = {"wait_for_pending": lambda _: True, "apply": lambda *a, **k: applied.append(a) or ([], []),
                  "overrides_value": lambda names: "d3d9=n"}
        self.hives(self.GOOD)
        damaged = self.GOOD[:-1] + b"[Cut"
        (self.pfx / "system.reg").write_bytes(damaged)
        with mock.patch.object(MODULE["win_components"].__globals__["runpy"], "run_path", return_value=module), \
                contextlib.redirect_stderr(io.StringIO()):
            self.assertIsNone(MODULE["win_components"](str(self.compat), "1"))
        self.assertEqual([], applied)
        self.assertEqual(damaged, (self.pfx / "system.reg").read_bytes())

    def test_components_wait_when_the_unfinished_mark_cannot_be_written(self):
        applied = []
        module = {"wait_for_pending": lambda _: True, "apply": lambda *a, **k: applied.append(a) or ([], []),
                  "overrides_value": lambda names: "d3d9=n"}
        with mock.patch.object(MODULE["win_components"].__globals__["runpy"], "run_path", return_value=module), \
                mock.patch.dict(MODULE["win_components"].__globals__, write_synced=mock.Mock(side_effect=OSError("full"))), \
                contextlib.redirect_stderr(io.StringIO()):
            self.assertIsNone(MODULE["win_components"](str(self.compat), "1"))
        self.assertEqual([], applied)

    def test_components_wait_when_their_change_cannot_be_noted_and_a_good_copy_exists(self):
        applied = []
        module = {"wait_for_pending": lambda _: True, "apply": lambda *a, **k: applied.append(a) or ([], []),
                  "overrides_value": lambda names: "d3d9=n"}
        self.hives(self.GOOD)
        self.guard()
        full = mock.patch.dict(MODULE["win_components"].__globals__, write_synced=mock.Mock(side_effect=OSError("full")))
        with mock.patch.object(MODULE["win_components"].__globals__["runpy"], "run_path", return_value=module), \
                contextlib.redirect_stderr(io.StringIO()):
            with full:
                self.assertIsNone(MODULE["win_components"](str(self.compat), "1"))
            self.assertEqual([], applied)
            self.assertEqual("d3d9=n", MODULE["win_components"](str(self.compat), "1"))
            with full:
                self.assertEqual("d3d9=n", MODULE["win_components"](str(self.compat), "1"))
        self.assertEqual(2, len(applied))

    def test_a_damaged_file_holds_the_components_back_while_wine_runs(self):
        args = (str(self.compat), str(self.tool / "proton"), self.env)
        self.hives(self.GOOD)
        self.guard()
        (self.pfx / "system.reg").write_bytes(self.GOOD + b'"cut')
        with mock.patch.dict(MODULE["restore_hives"].__globals__, _wineserver_running=lambda *_: True):
            self.assertFalse(MODULE["guard_registry"](*args))
        self.assertTrue(MODULE["guard_registry"](*args))
        self.assertEqual(self.GOOD, (self.pfx / "system.reg").read_bytes())

    def test_ownership_returns_even_when_wine_saved_the_replaced_file_first(self):
        state = self.compat / ".droiddeck-wincomponents.json"
        owned = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}}
        real = MODULE["write_synced"]
        self.hives(self.GOOD)
        state.write_text(json.dumps({"files": {}, "registry": owned}))
        self.guard()
        state.write_text(json.dumps({"files": {}, "registry": {}}))
        self.hives(b"")

        def full(path, data, mode):
            if path == state:
                raise OSError("no space")
            real(path, data, mode)

        args = (str(self.compat), str(self.tool / "proton"), self.env)
        with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=full), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(MODULE["guard_registry"](*args))
        saved = self.GOOD + b"[Saved by Wine]\n"
        self.hives(saved)
        self.assertTrue(MODULE["guard_registry"](*args))
        self.assertEqual(owned, json.loads(state.read_text())["registry"])
        self.assertEqual(saved, (self.pfx / "system.reg").read_bytes())
        self.assertFalse((self.pfx / ".droiddeck-registry-repair.zip").exists())

    def test_a_damaged_file_wine_saved_again_before_the_repair_gets_no_records_from_the_copy(self):
        state = self.compat / ".droiddeck-wincomponents.json"
        owned = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}}
        real = MODULE["write_synced"]
        self.hives(self.GOOD)
        state.write_text(json.dumps({"files": {}, "registry": owned}))
        self.guard()
        state.write_text(json.dumps({"files": {}, "registry": {}}))
        self.hives(b"")

        def full(path, data, mode):
            if path.name in self.HIVES:
                raise OSError("no space")
            real(path, data, mode)

        args = (str(self.compat), str(self.tool / "proton"), self.env)
        with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=full), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(MODULE["guard_registry"](*args))
        self.hives(self.GOOD + b"[Saved by Wine]\n")
        self.assertTrue(MODULE["guard_registry"](*args))
        self.assertEqual({}, json.loads(state.read_text())["registry"])

    def test_records_removed_for_a_file_wine_saved_again_come_back(self):
        record, other = self.pfx / ".droiddeck-ea-registry-1", self.pfx / "winetricks.log"
        real = MODULE["write_synced"]
        args = (str(self.compat), str(self.tool / "proton"), self.env)
        self.hives(self.GOOD)
        self.guard()
        for saved in (("system.reg", "user.reg", "userdef.reg"), ("user.reg",)):
            with self.subTest(saved):
                self.hives(b"")
                record.write_bytes(b"live")
                other.write_bytes(b"live")

                def full(path, data, mode):
                    if path.name in self.HIVES:
                        raise OSError("no space")
                    real(path, data, mode)

                with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=full), contextlib.redirect_stderr(io.StringIO()):
                    self.assertFalse(MODULE["guard_registry"](*args))
                self.assertFalse(record.exists())
                for name in saved:
                    (self.pfx / name).write_bytes(self.GOOD + b"[Saved by Wine]\n")
                with contextlib.redirect_stderr(io.StringIO()):
                    self.assertTrue(MODULE["guard_registry"](*args))
                self.assertEqual(len(saved) == 3, record.exists())
                self.assertEqual(len(saved) == 3, other.exists())
                self.assertFalse((self.pfx / ".droiddeck-registry-repair.zip").exists())

    def test_a_record_does_not_return_when_wine_saved_one_of_its_files_again(self):
        record = self.pfx / ".droiddeck-ea-registry-1"
        real = MODULE["write_synced"]
        args = (str(self.compat), str(self.tool / "proton"), self.env)
        self.hives(self.GOOD)
        record.write_bytes(b"done")
        self.guard()
        self.hives(b"")

        def only_system(path, data, mode):
            if path.name in ("user.reg", "userdef.reg"):
                raise OSError("no space")
            real(path, data, mode)

        with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=only_system), contextlib.redirect_stderr(io.StringIO()):
            self.assertFalse(MODULE["guard_registry"](*args))
        self.assertEqual(self.GOOD, (self.pfx / "system.reg").read_bytes())
        self.assertFalse(record.exists())
        (self.pfx / "user.reg").write_bytes(self.GOOD + b"[Saved by Wine]\n")
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertTrue(MODULE["guard_registry"](*args))
        self.assertFalse(record.exists())

    def test_a_copy_that_cannot_be_unpacked_is_passed_over(self):
        self.template()
        self.hives(self.GOOD)
        self.guard()
        self.hives(b"")
        with mock.patch.object(zipfile.ZipFile, "read", side_effect=lzma.LZMAError("corrupt")), \
                mock.patch.object(zipfile.ZipFile, "testzip", side_effect=lzma.LZMAError("corrupt")):
            self.assertIn("user.reg (Proton's own)", self.guard())

    def test_records_from_the_copy_return_only_after_every_hive(self):
        record = self.pfx / ".droiddeck-ea-registry-game"
        real = MODULE["write_synced"]
        self.hives(self.GOOD)
        record.write_text("done")
        self.guard()
        for allowed in range(3):
            with self.subTest(allowed):
                self.hives(b"")
                record.unlink(missing_ok=True)
                written = []

                def cut_short(path, data, mode):
                    if len(written) == allowed:
                        raise OSError("no space")
                    written.append(path)
                    real(path, data, mode)

                with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=cut_short):
                    self.guard()
                self.assertFalse(record.exists())
        for name in self.HIVES:
            (self.pfx / name).write_bytes(b"")
        self.guard()
        self.assertEqual("done", record.read_text())

    def test_a_repair_is_noted_before_the_first_change_and_the_note_goes_last(self):
        record = self.pfx / ".droiddeck-ea-registry-game"
        note = self.pfx / ".droiddeck-registry-repair.zip"
        real = MODULE["write_synced"]
        self.hives(self.GOOD)
        record.write_text("done")
        self.guard()
        self.hives(b"")
        written = []

        def spy(path, data, mode):
            written.append((path.name, note.exists()))
            real(path, data, mode)

        with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=spy):
            self.guard()
        self.assertEqual([(name + ".droiddeck-pending", False) for name in self.HIVES] + [(note.name, False)] + [(name, True) for name in (*self.HIVES, record.name)], written)
        self.assertFalse(note.exists())
        self.assertEqual([], list(self.pfx.glob("*.droiddeck-pending")))
        self.assertEqual("done", record.read_text())

    def test_components_keep_what_they_own_until_the_registry_file_is_replaced(self):
        state = self.compat / ".droiddeck-wincomponents.json"
        machine = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}}
        newer = {"HKLM\tb\ty": {"prev": None, "hive": "HKLM"}}
        real = MODULE["write_synced"]
        self.hives(self.GOOD)
        state.write_text(json.dumps({"files": {}, "registry": machine}))
        self.guard()

        def cut_short(path, data, mode):
            if path.name == "system.reg":
                raise OSError("no space")
            real(path, data, mode)

        for kept in (newer, {}):
            with self.subTest(kept):
                state.write_text(json.dumps({"files": {}, "registry": kept}))
                (self.pfx / "system.reg").write_bytes(b"")
                with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=cut_short):
                    self.assertIn("system.reg not replaced", self.guard())
                self.assertEqual(kept, json.loads(state.read_text())["registry"])
                self.guard()
                self.assertEqual(machine, json.loads(state.read_text())["registry"])

    def test_a_repair_cut_short_anywhere_is_finished_on_the_next_launch(self):
        class PowerLoss(BaseException):
            pass

        state = self.compat / ".droiddeck-wincomponents.json"
        owned = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}}
        records = [self.pfx / name for name in ("winetricks.log", ".droiddeck-ea-guards", ".droiddeck-gog-registry")]
        note, copy = self.pfx / ".droiddeck-registry-repair.zip", self.pfx / ".droiddeck-registry.zip"
        saved = {name: MODULE[name] for name in ("write_synced", "sync_folder")}
        self.hives(self.GOOD + b"[Good]\n")
        state.write_text(json.dumps({"files": {}, "registry": owned}, indent=1, sort_keys=True))
        for record in records:
            record.write_text("done")
        self.guard()
        archive = copy.read_bytes()
        stops = 0
        while True:
            steps = []

            def counted(name):
                def call(*args):
                    if len(steps) == stops:
                        raise PowerLoss
                    steps.append(name)
                    return saved[name](*args)
                return call

            self.hives(b"")
            state.write_text(json.dumps({"files": {}, "registry": {}}))
            for record in records:
                record.write_text("done, and more")
            with self.subTest(stops):
                try:
                    with mock.patch.dict(MODULE["restore_hives"].__globals__, {name: counted(name) for name in saved}):
                        MODULE["guard_registry"](str(self.compat), str(self.tool / "proton"), self.env)
                    finished = True
                except PowerLoss:
                    finished = False
                if note.exists():
                    MODULE["guard_registry"](str(self.compat), str(self.tool / "proton"), self.env, keep=True)
                    self.assertEqual(archive, copy.read_bytes())
                self.guard()
                self.assertFalse(note.exists())
                self.assertEqual(archive, copy.read_bytes())
                self.assertEqual(owned, json.loads(state.read_text())["registry"])
                self.assertEqual(["done"] * 3, [record.read_text() for record in records])
                for name in self.HIVES:
                    self.assertEqual(self.GOOD + b"[Good]\n", (self.pfx / name).read_bytes())
            if finished:
                break
            stops += 1
        self.assertGreater(stops, 8)

    def test_records_that_cannot_be_written_after_the_repair_hold_the_components_back(self):
        state = self.compat / ".droiddeck-wincomponents.json"
        owned = {"HKLM\ta\tx": {"prev": None, "hive": "HKLM"}}
        real = MODULE["write_synced"]
        self.hives(self.GOOD)
        state.write_text(json.dumps({"files": {}, "registry": owned}))
        self.guard()
        state.write_text(json.dumps({"files": {}, "registry": {}}))
        self.hives(b"")

        def full(path, data, mode):
            if path == state:
                raise OSError("no space")
            real(path, data, mode)

        args = (str(self.compat), str(self.tool / "proton"), self.env)
        with contextlib.redirect_stderr(io.StringIO()):
            with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=full):
                self.assertFalse(MODULE["guard_registry"](*args))
            with mock.patch.dict(MODULE["restore_hives"].__globals__, _wineserver_running=lambda *_: True):
                self.assertFalse(MODULE["guard_registry"](*args))
            self.assertTrue(MODULE["guard_registry"](*args))
        self.assertEqual(owned, json.loads(state.read_text())["registry"])

    def test_a_file_that_cannot_be_replaced_holds_the_components_back_and_keeps_the_record_for_the_next_launch(self):
        note = self.pfx / ".droiddeck-registry-repair.zip"
        record = self.pfx / next(name.replace("*", "1") for name, hives in MODULE["HIVE_RECORDS"].items() if len(hives) > 1)
        real = MODULE["write_synced"]
        args = (str(self.compat), str(self.tool / "proton"), self.env)
        self.hives(self.GOOD)
        record.write_bytes(b"done")
        self.guard()
        for stopped, noted in (("user.reg", True), (note.name, False)):
            with self.subTest(stopped):
                self.hives(b"")

                def full(path, data, mode):
                    if path.name == stopped:
                        raise OSError("no space")
                    real(path, data, mode)

                with contextlib.redirect_stderr(io.StringIO()):
                    with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=full):
                        self.assertFalse(MODULE["guard_registry"](*args))
                    self.assertEqual(noted, note.exists())
                    self.assertTrue(MODULE["guard_registry"](*args))
                self.assertFalse(note.exists())
                self.assertEqual(self.GOOD, (self.pfx / "user.reg").read_bytes())
                self.assertEqual(b"done", record.read_bytes())

    def test_a_record_over_several_files_waits_until_every_one_of_them_is_repaired(self):
        note = self.pfx / ".droiddeck-registry-repair.zip"
        record = self.pfx / ".droiddeck-ea-registry-1"
        real = MODULE["write_synced"]
        args = (str(self.compat), str(self.tool / "proton"), self.env)
        self.hives(self.GOOD)
        record.write_bytes(b"done")
        self.guard()
        self.hives(b"")

        def full(path, data, mode):
            if path.name == "user.reg":
                raise OSError("no space")
            real(path, data, mode)

        with contextlib.redirect_stderr(io.StringIO()):
            with mock.patch.dict(MODULE["restore_hives"].__globals__, write_synced=full):
                for _ in range(2):
                    self.assertFalse(MODULE["guard_registry"](*args))
                    self.assertEqual(self.GOOD, (self.pfx / "system.reg").read_bytes())
                    self.assertFalse(record.exists())
                    self.assertTrue(note.exists())
            self.assertTrue(MODULE["guard_registry"](*args))
        self.assertFalse(note.exists())
        self.assertEqual(b"done", record.read_bytes())

    def test_install_markers_are_not_added_to_a_registry_that_waits_for_a_repair(self):
        note = self.pfx / ".droiddeck-registry-repair.zip"
        guards = lambda _: [("HKEY_LOCAL_MACHINE\\Software\\Vendor", "Installed", 1)]
        reg = self.pfx / "system.reg"
        for content, noted in ((self.GOOD, True), (self.GOOD + b'"Cut"="val', False)):
            with self.subTest(noted):
                self.hives(content)
                note.write_bytes(b"") if noted else note.unlink(missing_ok=True)
                with contextlib.redirect_stderr(io.StringIO()):
                    self.assertFalse(MODULE["seed_install_guards"](self.pfx, guards, self.env))
                self.assertEqual(content, reg.read_bytes())
        self.hives(self.GOOD)
        self.assertTrue(MODULE["seed_install_guards"](self.pfx, guards, self.env))
        self.assertTrue(reg.read_bytes().startswith(self.GOOD))

    def test_a_file_that_cannot_be_read_holds_the_components_back_without_stopping_the_launch(self):
        self.hives(self.GOOD)
        real = MODULE["read_or_none"]

        def denied(path):
            if path.name == "user.reg":
                raise PermissionError("denied")
            return real(path)

        with contextlib.redirect_stderr(io.StringIO()):
            with mock.patch.dict(MODULE["guard_registry"].__globals__, read_or_none=denied):
                self.assertFalse(MODULE["guard_registry"](str(self.compat), str(self.tool / "proton"), self.env))
            self.assertTrue(MODULE["guard_registry"](str(self.compat), str(self.tool / "proton"), self.env))
        for name in self.HIVES:
            self.assertEqual(self.GOOD, (self.pfx / name).read_bytes())

    def test_steam_paths_are_left_alone_until_a_noted_repair_is_finished(self):
        marker = self.pfx / "drive_c/Program Files (x86)/Steam/steam.exe"
        marker.parent.mkdir(parents=True)
        marker.write_bytes(b"")
        old = self.GOOD + b'[Software\\\\Valve\\\\Steam]\n"SteamPath"="C:\\\\Program Files\\\\Steam"\n'
        self.hives(old)
        note = self.pfx / ".droiddeck-registry-repair.zip"
        note.write_bytes(b"")
        self.assertEqual(0, MODULE["heal_steam_registry"](str(self.compat), self.env))
        self.assertEqual(old, (self.pfx / "user.reg").read_bytes())
        note.unlink()
        self.assertGreater(MODULE["heal_steam_registry"](str(self.compat), self.env), 0)

    def test_a_registry_that_changed_after_a_repair_was_noted_is_left_alone(self):
        note = self.pfx / ".droiddeck-registry-repair.zip"
        self.hives(self.GOOD)
        self.guard()
        self.hives(b"")
        MODULE["plan_repair"](self.pfx, str(self.tool / "proton"), self.env)
        self.assertTrue(note.exists())
        self.hives(self.GOOD + b"[Newer]\n")
        self.assertEqual("", self.guard())
        self.assertFalse(note.exists())
        self.assertEqual(self.GOOD + b"[Newer]\n", (self.pfx / "user.reg").read_bytes())
        note.write_bytes(b"not an archive")
        self.assertEqual("", self.guard())
        self.assertFalse(note.exists())


class SteamRegistryHealTest(unittest.TestCase):
    def make_prefix(self, tmp, with_x86=True, with_x64=False):
        compat = Path(tmp) / "compat"
        pfx = compat / "pfx"
        pfx.mkdir(parents=True)
        if with_x86:
            steam = pfx / "drive_c/Program Files (x86)/Steam"
            steam.mkdir(parents=True)
            (steam / "steamclient.dll").write_bytes(b"MZ")
        if with_x64:
            steam64 = pfx / "drive_c/Program Files/Steam"
            steam64.mkdir(parents=True)
            (steam64 / "steamclient.dll").write_bytes(b"MZ")
        return compat, pfx

    def test_rewrites_mismatched_valve_steam_registry_paths_to_program_files_x86(self):
        with tempfile.TemporaryDirectory() as tmp:
            compat, pfx = self.make_prefix(tmp)
            (pfx / "system.reg").write_text(
                '[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n'
                '"InstallPath"="C:\\\\Program Files\\\\Steam"\n'
                '[Software\\\\Other\\\\App] 1\n'
                '"InstallPath"="C:\\\\Program Files\\\\Steam"\n'
            )
            (pfx / "user.reg").write_text(
                '[Software\\\\Valve\\\\Steam] 1\n'
                '"SteamExe"="C:\\\\Program Files\\\\Steam\\\\Steam.exe"\n'
                '"SteamPath"="c:/program files/steam"\n'
                '[Software\\\\Valve\\\\Steam\\\\ActiveProcess] 1\n'
                '"SteamClientDll"="C:\\\\Program Files\\\\Steam\\\\steamclient.dll"\n'
                '"SteamClientDll64"="C:\\\\Program Files (x86)\\\\Steam\\\\steamclient64.dll"\n'
                '"SteamPath"="C:\\\\Program Files\\\\Steam"\n'
                '"OtherKey"="C:\\\\Program Files\\\\Steam"\n'
            )
            env = {"DD_WINE_SERVER_BASE": str(Path(tmp) / "wine")}
            self.assertEqual(5, MODULE["heal_steam_registry"](str(compat), env))
            sys_reg = (pfx / "system.reg").read_text()
            self.assertIn('[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n"InstallPath"="C:\\\\Program Files (x86)\\\\Steam"\n', sys_reg)
            self.assertIn('[Software\\\\Other\\\\App] 1\n"InstallPath"="C:\\\\Program Files\\\\Steam"\n', sys_reg)
            user_reg = (pfx / "user.reg").read_text()
            self.assertIn('"SteamExe"="C:\\\\Program Files (x86)\\\\Steam\\\\Steam.exe"\n', user_reg)
            self.assertIn('"SteamPath"="c:/Program Files (x86)/steam"\n', user_reg)
            self.assertIn('"SteamClientDll"="C:\\\\Program Files (x86)\\\\Steam\\\\steamclient.dll"\n', user_reg)
            self.assertIn('"SteamClientDll64"="C:\\\\Program Files (x86)\\\\Steam\\\\steamclient64.dll"\n', user_reg)
            self.assertIn('"SteamPath"="C:\\\\Program Files (x86)\\\\Steam"\n', user_reg)
            self.assertIn('"OtherKey"="C:\\\\Program Files\\\\Steam"\n', user_reg)
            # Second pass is a no-op.
            self.assertEqual(0, MODULE["heal_steam_registry"](str(compat), env))

    def test_skips_when_program_files_steam_exists_or_x86_stub_missing_or_wineserver_running(self):
        with tempfile.TemporaryDirectory() as tmp:
            compat1, pfx1 = self.make_prefix(Path(tmp) / "a", with_x86=True, with_x64=True)
            (pfx1 / "system.reg").write_text('[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n"InstallPath"="C:\\\\Program Files\\\\Steam"\n')
            env = {"DD_WINE_SERVER_BASE": str(Path(tmp) / "wine")}
            self.assertEqual(0, MODULE["heal_steam_registry"](str(compat1), env))

            compat1b, pfx1b = self.make_prefix(Path(tmp) / "a-empty", with_x86=True, with_x64=False)
            (pfx1b / "drive_c/Program Files/Steam").mkdir(parents=True)
            (pfx1b / "system.reg").write_text('[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n"InstallPath"="C:\\\\Program Files\\\\Steam"\n')
            self.assertEqual(0, MODULE["heal_steam_registry"](str(compat1b), env))

            compat2, pfx2 = self.make_prefix(Path(tmp) / "b", with_x86=False, with_x64=False)
            (pfx2 / "system.reg").write_text('[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n"InstallPath"="C:\\\\Program Files\\\\Steam"\n')
            self.assertEqual(0, MODULE["heal_steam_registry"](str(compat2), env))

            compat3, pfx3 = self.make_prefix(Path(tmp) / "c", with_x86=True, with_x64=False)
            (pfx3 / "system.reg").write_text('[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n"InstallPath"="C:\\\\Program Files\\\\Steam"\n')
            st = os.stat(pfx3)
            sock = Path(tmp) / "wine" / ("server-%x-%x" % (st.st_dev, st.st_ino)) / "socket"
            sock.parent.mkdir(parents=True)
            sock.write_text("")
            self.assertEqual(0, MODULE["heal_steam_registry"](str(compat3), env))

    def test_heal_prefix_runs_steam_registry_repair_and_logs(self):
        with tempfile.TemporaryDirectory() as tmp:
            compat, pfx = self.make_prefix(tmp)
            (pfx / "system.reg").write_text('[Software\\\\Wow6432Node\\\\Valve\\\\Steam] 1\n"InstallPath"="C:\\\\Program Files\\\\Steam"\n')
            proton = Path(tmp) / "proton"
            proton.write_text("")
            err = io.StringIO()
            with contextlib.redirect_stderr(err):
                MODULE["heal_prefix"](str(compat), str(proton), {"DD_WINE_SERVER_BASE": str(Path(tmp) / "wine")})
            self.assertIn("pointed 1 Steam registry path(s) to Program Files (x86)", err.getvalue())
            self.assertIn('"InstallPath"="C:\\\\Program Files (x86)\\\\Steam"', (pfx / "system.reg").read_text())
