import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
SESSION = BIN / "droiddeck-session"
COMPAT = BIN / "steam-compatibility"
SEED_REDISTS = BIN / "droiddeck-seed-redists"
HELPER_SHEBANG = "#!/usr/bin/python3 /usr/local/bin/droiddeck-helper"


class SteamLaunchSpeedupsTest(unittest.TestCase):
    def test_steam_startup_python_scripts_use_bytecode_helper(self):
        for name in (
            "steam-compatibility",
            "droiddeck-esync",
            "droiddeck-steam-library",
            "droiddeck-steam-ui-scale",
            "droiddeck-steam-shortcuts",
            "droiddeck-steam-language",
            "droiddeck-steam-games",
            "droiddeck-steam-shaders",
            "droiddeck-spawn",
            "droiddeck-netmanager",
        ):
            with self.subTest(name):
                first_line = (BIN / name).read_text(encoding="utf-8").splitlines()[0]
                self.assertEqual(first_line, HELPER_SHEBANG)

    def test_prepare_session_runs_library_compat_seed_scale_shortcuts_and_language_in_one_process(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            home = root / "home"
            steam = home / ".local/share/Steam"
            (steam / "config").mkdir(parents=True)
            (steam / "steamapps").mkdir(parents=True)
            (steam / "userdata/100/config").mkdir(parents=True)
            (steam / "config/config.vdf").write_text(
                '"InstallConfigStore"\n{\n\t"Software"\n\t{\n\t\t"Valve"\n\t\t{\n\t\t\t"Steam"\n\t\t\t{\n\t\t\t}\n\t\t}\n\t}\n}\n',
                encoding="utf-8",
            )
            (steam / "config/loginusers.vdf").write_text(
                '"users"\n{\n\t"76561197960265828"\n\t{\n\t\t"MostRecent"\t\t"1"\n\t}\n}\n',
                encoding="utf-8",
            )
            game_exe = root / "Games/TestGame/game.exe"
            game_exe.parent.mkdir(parents=True)
            game_exe.write_text("exe", encoding="utf-8")
            listing = root / "added.json"
            listing.write_text(json.dumps([{
                "appid": 2147483649,
                "name": "Test Game",
                "exe": str(game_exe),
                "folder": str(game_exe.parent),
                "dir": str(game_exe.parent),
            }]), encoding="utf-8")
            libs = root / "libs.json"
            libs.write_text("[]", encoding="utf-8")
            env = dict(
                os.environ,
                HOME=str(home),
                XDG_DATA_HOME=str(home / ".local/share"),
                XDG_CACHE_HOME=str(home / ".cache"),
                DD_STEAM_LIBRARIES=str(libs),
                DD_VALVE_PROTON="0",
            )
            res = subprocess.run(
                [
                    sys.executable, str(COMPAT), str(steam),
                    "--seed-arm64-tools", "--prepare-session",
                    "--ui-scale", "1920", "1080",
                    "--shortcuts", str(listing),
                    "--language", str(home), "english",
                ],
                env=env,
                capture_output=True,
                text=True,
                timeout=30,
            )
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertEqual(res.stderr, "")
            self.assertTrue((steam / "compatibilitytools.d").is_dir())
            self.assertTrue((steam / "userdata/100/config/shortcuts.vdf").is_file())
            self.assertTrue((home / ".steam/registry.vdf").is_file())
            self.assertIn('"language"\t\t"english"', (home / ".steam/registry.vdf").read_text(encoding="utf-8"))
            self.assertIn("ScaleFactor", (steam / "config/config.vdf").read_text(encoding="utf-8"))
            self.assertTrue((steam / "steamapps/appmanifest_1826330.acf").is_file())

    def test_seed_unavailable_arm64_tools_skips_appinfo_when_all_tools_installed(self):
        import runpy
        compat = runpy.run_path(str(COMPAT))
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            steamapps = steam / "steamapps"
            steamapps.mkdir(parents=True)
            for app, display in compat["ARM64_TOOL_DEPENDENCIES"]:
                (steamapps / f"appmanifest_{app}.acf").write_text(
                    compat["manifest_text"](app, display, display, True),
                    encoding="utf-8",
                )
            with mock.patch.dict(
                compat["seed_unavailable_arm64_tools"].__globals__,
                {"appinfo_entries": mock.MagicMock(side_effect=AssertionError("should not read appinfo"))},
            ):
                self.assertEqual(compat["seed_unavailable_arm64_tools"](str(steam)), [])

    def test_seed_redists_fast_stamp_skips_repeat_and_invalidates_on_change(self):
        with tempfile.TemporaryDirectory() as tmp:
            steam = Path(tmp) / "Steam"
            reg = steam / "steamapps/compatdata/1234/pfx/system.reg"
            reg.parent.mkdir(parents=True)
            reg.write_text("WINE REGISTRY Version 2\n", encoding="utf-8")
            user = reg.with_name("user.reg")
            user.write_text("WINE REGISTRY Version 2\n", encoding="utf-8")
            env = dict(os.environ, DROIDDECK_LIBRARIES="")

            first = subprocess.run(["bash", str(SEED_REDISTS), str(steam)], env=env, capture_output=True, text=True, check=True)
            self.assertIn("seeded redist markers", first.stdout)
            stamp = steam / ".droiddeck-redists-fast-stamp"
            self.assertTrue(stamp.is_file())

            mtime_before = reg.stat().st_mtime_ns
            second = subprocess.run(["bash", str(SEED_REDISTS), str(steam)], env=env, capture_output=True, text=True, check=True)
            self.assertEqual("", second.stdout)
            self.assertEqual(mtime_before, reg.stat().st_mtime_ns)

            reg.write_text("WINE REGISTRY Version 2\n", encoding="utf-8")
            third = subprocess.run(["bash", str(SEED_REDISTS), str(steam)], env=env, capture_output=True, text=True, check=True)
            self.assertIn("seeded redist markers", third.stdout)

    def test_prepare_locale_skips_dpkg_query_when_stamp_newer_than_dpkg_status(self):
        source = SESSION.read_text(encoding="utf-8")
        fn = re.search(r"^prepare_locale\(\) \{\n.*?^\}\n", source, re.M | re.S).group(0)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            locale_dir = root / "usr/lib/locale"
            dpkg_dir = root / "var/lib/dpkg"
            locale_dir.mkdir(parents=True)
            dpkg_dir.mkdir(parents=True)
            status = dpkg_dir / "status"
            status.write_text("Package: libc6\n", encoding="utf-8")
            os.utime(status, (1000, 1000))
            archive = locale_dir / "locale-archive"
            archive.write_text("archive", encoding="utf-8")
            os.utime(archive, (2000, 2000))
            stamp = locale_dir / ".droiddeck-archive"
            stamp.write_text("libc6-2.39\n", encoding="utf-8")
            os.utime(stamp, (3000, 3000))

            bin_dir = root / "bin"
            bin_dir.mkdir()
            marker = root / "dpkg-called"
            dpkg = bin_dir / "dpkg-query"
            dpkg.write_text(f"#!/bin/sh\ntouch {marker}\necho 2.39\n", encoding="utf-8")
            dpkg.chmod(0o755)

            patched = (
                fn.replace("/usr/lib/locale", str(locale_dir))
                .replace("/var/lib/pacman/local", str(root / "no-pacman"))
                .replace("/var/lib/dpkg/status", str(status))
            )
            env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}")
            subprocess.run(["bash", "-c", patched + "\nprepare_locale\n"], env=env, check=True)
            self.assertFalse(marker.exists())

            os.utime(status, (4000, 4000))
            subprocess.run(["bash", "-c", patched + "\nprepare_locale\n"], env=env, check=True)
            self.assertTrue(marker.exists())

    def test_parallel_arm_worker_enables_for_valve_proton_on_demand(self):
        source = SESSION.read_text(encoding="utf-8")
        self.assertIn('[ -f "$steam_root/steamapps/appmanifest_4427310.acf" ] || [ "${DD_VALVE_PROTON:-1}" = 0 ]', source)
        self.assertIn("DD_PRE_SYSTEM_BUS", source)
        self.assertIn("DD_PRE_IBUS_PID", source)

    def test_vdf_tokenizers_stay_linear_on_trailing_whitespace(self):
        import runpy
        import time
        sample = '"Registry"\n{\n\t"language"\t\t"english"\n}\n' + (" " * 16384)
        for path in (BIN / "droiddeck-steam-language", COMPAT):
            with self.subTest(path.name):
                mod = runpy.run_path(str(path))
                start = time.monotonic()
                tokens = mod["tokenize"](sample)
                elapsed = time.monotonic() - start
                self.assertEqual(tokens, ['"Registry"', "{", '"language"', '"english"', "}"])
                self.assertLess(elapsed, 0.5)

    def test_fonts_dir_stamp_does_not_advance_when_fc_cache_fails(self):
        source = SESSION.read_text(encoding="utf-8")
        start = source.index("fonts_stamp=/var/cache/fontconfig/.droiddeck-android-fonts")
        end = source.index("_dd_wl_sock=", start)
        block = source[start:end]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fonts_dir = root / "fonts/android"
            cache_dir = root / "cache"
            bin_dir = root / "bin"
            fonts_dir.mkdir(parents=True)
            cache_dir.mkdir(parents=True)
            bin_dir.mkdir(parents=True)
            (fonts_dir / "a.ttf").write_text("font", encoding="utf-8")
            (cache_dir / ".droiddeck-android-fonts").write_text("stale-hash\n", encoding="utf-8")
            fc = bin_dir / "fc-cache"
            fc.write_text("#!/bin/sh\nexit 1\n", encoding="utf-8")
            fc.chmod(0o755)
            fm = bin_dir / "fc-match"
            fm.write_text("#!/bin/sh\necho Noto\n", encoding="utf-8")
            fm.chmod(0o755)

            patched = block.replace("/var/cache/fontconfig", str(cache_dir))
            script = f"device_fonts={fonts_dir}\n" + patched.rsplit("  fi\n", 1)[0]
            env = dict(os.environ, PATH=f"{bin_dir}:{os.environ['PATH']}")
            subprocess.run(["bash", "-c", script], env=env, check=True)
            self.assertFalse((cache_dir / ".droiddeck-android-fonts-dir").exists())

            fc.write_text("#!/bin/sh\nexit 0\n", encoding="utf-8")
            subprocess.run(["bash", "-c", script], env=env, check=True)
            self.assertTrue((cache_dir / ".droiddeck-android-fonts-dir").is_file())


if __name__ == "__main__":
    unittest.main()
