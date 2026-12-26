from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
from pathlib import Path
import runpy
import select
import shutil
import subprocess
import tempfile
import unittest


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"), run_name="steam_compatibility")
SETUP = COMPAT["DD_ANTICHEAT_SETUP"]


class AntiCheatRoutingTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.steam = self.root / "Steam"
        self.common = self.steam / "steamapps" / "common"
        self.tools = self.steam / "compatibilitytools.d"
        self.game = self.common / "Some Game"
        self.game.mkdir(parents=True)
        self.tools.mkdir(parents=True)
        self.record = self.root / "record.json"
        self.scanner = BIN / "droiddeck-anticheat-scan"
        self.limit = 45
        self.fex = self.root / "droiddeck-fex"
        self.fex.write_text("#!/bin/bash\nif [ \"$1\" = update ]; then echo \"$1\" >> \"$DD_RECORD.update\"; "
                            "[ -n \"${DD_UPDATED_PATCHES:-}\" ] && printf '%s\\n' \"$DD_UPDATED_PATCHES\" > \"$DD_PATCHES\"; exit 0; fi\n"
                            "python3 -c 'import json,os,sys; json.dump({\"argv\": sys.argv[2:], "
                            "\"eac\": os.environ.get(\"PROTON_EAC_RUNTIME\"), \"be\": os.environ.get(\"PROTON_BATTLEYE_RUNTIME\"), "
                            "\"pipewire\": os.environ.get(\"PROTON_USE_PIPEWIRE\"), \"ld\": os.environ.get(\"LD_LIBRARY_PATH\")}, "
                            "open(sys.argv[1], \"w\"))' \"$DD_RECORD\" \"$@\"\n")
        self.fex.chmod(0o755)
        self.patches = self.root / "fex-patches"
        self.patches.write_text("openat2-enosys-fallback\nfixed-guest-memory-above-host-address-limit\n")
        self.requests = self.root / ".dd-proton-extra"

    def tool(self, name, x86_64=True):
        tool = self.tools / name
        (tool / "files" / "lib" / "wine" / ("x86_64-unix" if x86_64 else "aarch64-unix")).mkdir(parents=True)
        if not x86_64:
            (tool / "files" / "bin-arm64").mkdir()
        (tool / "proton").write_text("#!/bin/sh\n")
        (tool / "proton").chmod(0o755)
        return tool

    def runtime(self, name, library):
        folder = self.common / name / "v2" / "lib64"
        folder.mkdir(parents=True)
        (folder / library).write_text("")
        return self.common / name

    def file(self, relative):
        path = self.game / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}")

    def launch(self, verb="waitforexitandrun", extra=None, program=None, cwd=None):
        script = SETUP.replace("/usr/local/bin/droiddeck-fex", str(self.fex)).replace(
            "/usr/local/bin/droiddeck-anticheat-scan", str(self.scanner)).replace(
            "/usr/local/share/fex-emu/.droiddeck-patches", str(self.patches)).replace(
            "/root/.dd-proton-extra", str(self.requests)).replace('dd_anticheat_files "$game" 45', 'dd_anticheat_files "$game" %d' % self.limit) + (
            "dd_game_cpus() { :; }\n"
            "verb=$1; shift\n"
            "dd_anticheat \"$@\"\n"
            "echo stayed\n")
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root), "DD_RECORD": str(self.record), "DD_PATCHES": str(self.patches),
               "STEAM_COMPAT_INSTALL_PATH": str(self.game), "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.steam)}
        env.update(extra or {})
        result = subprocess.run(["bash", "-c", script, "launcher", verb, str(program or self.game / "game.exe")],
                                env=env, capture_output=True, text=True, timeout=30, cwd=cwd)
        routed = json.loads(self.record.read_text()) if self.record.exists() else None
        return result, routed

    def test_eos_easy_anti_cheat_runs_the_newest_x86_64_build_under_fex(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        newest = self.tool("DroidDeck-Proton-11.0-10-x86_64")
        self.tool("DroidDeck-Proton-11.0-20", x86_64=False)
        runtime = self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch()
        self.assertNotIn("stayed", result.stdout)
        self.assertEqual(routed["argv"], ["proton", str(newest / "proton"), "waitforexitandrun", str(self.game / "game.exe")])
        self.assertEqual(routed["eac"], str(runtime))
        self.assertIn("running DroidDeck-Proton-11.0-10-x86_64 under FEX", result.stderr)

    def test_a_shortcut_without_an_install_path_is_found_from_its_program(self):
        self.file("EasyAntiCheat/Settings.json")
        newest = self.tool("DroidDeck-Proton-11.0-10-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""})
        self.assertEqual(routed["argv"][1], str(newest / "proton"))
        self.assertIn("running DroidDeck-Proton-11.0-10-x86_64 under FEX", result.stderr)

    def test_a_shortcut_without_an_install_path_or_markers_stays_on_arm64(self):
        self.tool("DroidDeck-Proton-11.0-10-x86_64")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""})
        self.assertIsNone(routed)
        self.assertIn("stayed", result.stdout)

    def test_a_store_shortcut_without_an_install_path_is_searched_below_its_root(self):
        self.file("Binaries/Win64/EasyAntiCheat/Settings.json")
        (self.game / "Tools").mkdir()
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        programs = (self.game / ".droiddeck-launch.bat", self.game / "Tools/start.exe")
        for program in programs:
            _, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
            self.assertIsNone(routed)
        (self.game / ".droiddeck-store.json").write_text("{}")
        for program in programs:
            with self.subTest(program=program.name):
                self.record.unlink(missing_ok=True)
                result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
                self.assertEqual(routed["argv"][1], str(tool / "proton"))
                self.assertIn("anti-cheat files in Binaries/Win64/EasyAntiCheat/Settings.json", result.stderr)

    def test_an_unfinished_search_only_affects_shortcuts_and_stays_on_arm64(self):
        self.file("Data/Bin/x64/EasyAntiCheat/Settings.json")
        (self.game / ".droiddeck-store.json").write_text("{}")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        self.limit = 0
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""})
        self.assertIsNone(routed)
        self.assertIn("stayed", result.stdout)
        self.assertIn("search unfinished", result.stderr)
        result, routed = self.launch()
        self.assertIsNotNone(routed)
        self.assertNotIn("search unfinished", result.stderr)

    def test_an_unfinished_search_still_finds_files_near_the_program(self):
        self.file("Data/Bin/x64/BattlEye/BEClient_x64.so")
        (self.game / ".droiddeck-store.json").write_text("{}")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
        self.limit = 0
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=self.game / "Data/Bin/x64/game.exe")
        self.assertIsNotNone(routed)
        self.assertIn("search unfinished", result.stderr)

    def test_an_unfinished_search_adds_to_the_files_near_the_program(self):
        self.file("Data/Bin/x64/EasyAntiCheat/Settings.json")
        self.file("BattlEye/BEClient_x64.so")
        (self.game / ".droiddeck-store.json").write_text("{}")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        runtime = self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        self.limit = 0
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=self.game / "Data/Bin/x64/game.exe")
        self.assertIn("search unfinished", result.stderr)
        self.assertIsNotNone(routed)
        self.assertEqual(routed["eac"], str(runtime))

    def test_a_store_game_folder_reached_through_a_link_is_searched(self):
        self.file("Data/Bin/x64/EasyAntiCheat/Settings.json")
        (self.game / ".droiddeck-store.json").write_text("{}")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        link = self.root / "moved"
        link.symlink_to(self.game)
        _, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=link / ".droiddeck-launch.bat")
        self.assertIsNotNone(routed)

    @unittest.skipIf(os.geteuid() == 0, "root can list every folder")
    def test_the_search_near_the_program_does_not_list_other_folders(self):
        self.file("BattlEye/BEClient_x64.so")
        closed = self.game / "Data"
        closed.mkdir()
        closed.chmod(0)
        self.addCleanup(closed.chmod, 0o755)
        result = subprocess.run(["bash", "-c", SETUP + 'dd_anticheat_root_files "$1"', "bash", str(self.game)], capture_output=True, text=True)
        self.assertEqual((result.returncode, result.stdout.split("\n")[0]), (0, str(self.game / "BattlEye/BEClient_x64.so")))

    def test_files_beside_the_program_do_not_hide_the_store_root(self):
        self.file("Binaries/Win64/BEClient_x64.so")
        self.file("EasyAntiCheat/Settings.json")
        (self.game / ".droiddeck-store.json").write_text("{}")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        runtime = self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        _, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=self.game / "Binaries/Win64/game.exe")
        self.assertEqual((routed["argv"][1], routed["eac"]), (str(tool / "proton"), str(runtime)))

    def test_a_parent_folder_name_does_not_decide_the_anti_cheat_kind(self):
        for path in (None, "", "/"):
            with self.subTest(path=path):
                self.setUp()
                self.game = self.root / "easyanticheat/Game"
                self.file("BattlEye/BEClient_x64.so")
                (self.game / "Binaries/Win64").mkdir(parents=True)
                tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
                runtime = self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
                install = "" if path is None else str(self.game) + path
                _, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": install},
                                        program=self.game / "Binaries/Win64/game.exe")
                self.assertEqual((routed["argv"][1], routed["be"]), (str(tool / "proton"), str(runtime)))

    def test_a_folder_name_inside_the_game_does_not_decide_the_anti_cheat_kind(self):
        self.file("easyanticheat_tools/BattlEye/BEClient_x64.so")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        runtime = self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        _, routed = self.launch()
        self.assertEqual((routed["argv"][1], routed["be"]), (str(tool / "proton"), str(runtime)))

    def test_a_loose_easy_anti_cheat_library_uses_its_own_runtime(self):
        self.file("Binaries/Win64/EasyAntiCheat_x64.so")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        runtime = self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        _, routed = self.launch()
        self.assertEqual((routed["argv"][1], routed["eac"]), (str(tool / "proton"), str(runtime)))

    def test_a_nested_program_finds_anti_cheat_files_at_its_game_root(self):
        self.file("EasyAntiCheat/Settings.json")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        newest = self.tool("DroidDeck-Proton-11.0-10-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=self.game / "Binaries/Win64/game.exe")
        self.assertEqual(routed["argv"][1], str(newest / "proton"))
        self.assertIn("anti-cheat files in EasyAntiCheat/Settings.json", result.stderr)

    def test_a_nested_program_under_a_prefix_finds_anti_cheat_files_at_its_game_root(self):
        self.game = self.root / "compatdata/3894039885/pfx/drive_c/Games/Some Game"
        self.game.mkdir(parents=True)
        self.file("EasyAntiCheat/Settings.json")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=self.game / "Binaries/Win64/game.exe")
        self.assertEqual(routed["argv"][1], str(tool / "proton"))

    def test_a_nested_program_keeps_anti_cheat_files_beside_itself(self):
        self.file("Binaries/Win64/EasyAntiCheat/Settings.json")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=self.game / "Binaries/Win64/game.exe")
        self.assertEqual(routed["argv"][1], str(tool / "proton"))
        self.assertIn("anti-cheat files in EasyAntiCheat/Settings.json", result.stderr)

    def test_a_program_does_not_take_anti_cheat_files_from_a_neighbouring_game(self):
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        sibling = self.common / "Other Game" / "EasyAntiCheat" / "Settings.json"
        sibling.parent.mkdir(parents=True)
        sibling.write_text("{}")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        for program in (self.game / "game.exe", self.game / "Binaries/Win64/game.exe"):
            result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
            self.assertIsNone(routed)
            self.assertIn("stayed", result.stdout)

    def test_a_bracketed_parent_folder_does_not_take_a_neighbouring_games_marker(self):
        games = self.root / "compatdata/3894039885/pfx/drive_c/Games [2024]"
        self.game = games / "Some Game"
        (self.game / "Binaries/Win64").mkdir(parents=True)
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        sibling = games / "Other Game" / "easyanticheat_x64.so"
        sibling.parent.mkdir(parents=True)
        sibling.write_text("")
        for program in (self.game / "game.exe", self.game / "Binaries/Win64/game.exe"):
            result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
            self.assertIsNone(routed)
            self.assertIn("stayed", result.stdout)

    def test_a_program_in_a_prefix_does_not_take_anti_cheat_files_from_a_neighbouring_game(self):
        games = self.root / "compatdata/3894039885/pfx/drive_c/Games"
        self.game = games / "Some Game"
        self.game.mkdir(parents=True)
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        sibling = games / "Other Game" / "EasyAntiCheat" / "Settings.json"
        sibling.parent.mkdir(parents=True)
        sibling.write_text("{}")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        for program in (self.game / "game.exe", self.game / "Binaries/Win64/game.exe"):
            result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
            self.assertIsNone(routed)
            self.assertIn("stayed", result.stdout)

    def test_a_program_in_a_linked_directory_finds_anti_cheat_files_at_the_target(self):
        self.file("EasyAntiCheat/Settings.json")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        link = self.root / "Shortcuts" / "Game"
        link.parent.mkdir()
        link.symlink_to(self.game)
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        for program in (link / "game.exe", link / "Binaries/Win64/game.exe"):
            self.record.unlink(missing_ok=True)
            result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
            self.assertEqual(routed["argv"][1], str(tool / "proton"))
            self.assertIn(program.name, routed["argv"][-1])

    def test_a_nested_program_finds_a_battleye_folder_at_the_game_root(self):
        self.file("BattlEye/BEClient_x64.so")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""},
                                     program=self.game / "Binaries/Win64/game.exe")
        self.assertEqual(routed["argv"][1], str(tool / "proton"))

    def test_a_relative_program_path_finds_anti_cheat_files_at_its_game_root(self):
        self.file("EasyAntiCheat/Settings.json")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program="Win64/game.exe",
                                     cwd=self.game / "Binaries")
        self.assertEqual(routed["argv"][1], str(tool / "proton"))

    def test_a_program_does_not_take_a_neighbouring_games_root_level_marker(self):
        games = self.root / "compatdata/3894039885/pfx/drive_c/Games"
        self.game = games / "Some Game"
        self.game.mkdir(parents=True)
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
        sibling = games / "Other Game" / "BEClient_x64.so"
        sibling.parent.mkdir(parents=True)
        sibling.write_text("")
        (self.game / "Binaries/Win64").mkdir(parents=True)
        for program in (self.game / "game.exe", self.game / "Binaries/Win64/game.exe"):
            result, routed = self.launch(extra={"STEAM_COMPAT_INSTALL_PATH": ""}, program=program)
            self.assertIsNone(routed)
            self.assertIn("stayed", result.stdout)

    def test_a_failing_scanner_falls_back_to_find(self):
        self.file("Game/Binaries/Win64/EasyAntiCheat/Settings.json")
        newest = self.tool("DroidDeck-Proton-11.0-10-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        self.assertNotIn("scan failed", self.launch()[0].stderr)
        broken = self.root / "broken"
        broken.write_text("#!/bin/sh\necho 'OSError: card is gone' >&2\nexit 3\n")
        broken.chmod(0o755)
        for scanner, status, reason in ((self.root / "missing", 127, "missing"), (broken, 3, "OSError: card is gone")):
            with self.subTest(scanner=scanner.name):
                self.record.unlink(missing_ok=True)
                self.scanner = scanner
                result, routed = self.launch()
                self.assertEqual(routed["argv"][1], str(newest / "proton"))
                self.assertIn("anti-cheat scan failed with status %d;" % status, result.stderr)
                self.assertIn(reason, result.stderr)

    def test_battleye_sets_its_own_runtime(self):
        self.file("BattlEye/BEClient_x64.so")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        runtime = self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
        _, routed = self.launch()
        self.assertEqual((routed["argv"][1], routed["be"], routed["eac"]), (str(tool / "proton"), str(runtime), None))

    def test_anti_cheat_in_an_unreal_binaries_folder_is_found(self):
        for found in ("Project/Binaries/Win64/BattlEye/BEService_x64.exe", "Project/Binaries/Win64/EasyAntiCheat/Settings.json"):
            with self.subTest(found=found):
                self.setUp()
                self.file(found)
                tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
                self.runtime("Proton BattlEye Runtime", "beclient_x64.so")
                self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
                _, routed = self.launch()
                self.assertEqual(routed["argv"][1], str(tool / "proton"))

    def test_a_game_with_both_kinds_uses_whichever_runtime_is_installed(self):
        for installed, key in (("Proton BattlEye Runtime", "be"), ("Proton EasyAntiCheat Runtime", "eac")):
            with self.subTest(installed=installed):
                self.setUp()
                self.file("BattlEye/BEService_x64.exe")
                self.file("Project/Binaries/Win64/EasyAntiCheat/Settings.json")
                tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
                runtime = self.runtime(installed, "beclient_x64.so" if key == "be" else "easyanticheat_x64.so")
                _, routed = self.launch()
                self.assertEqual((routed["argv"][1], routed[key]), (str(tool / "proton"), str(runtime)))

    def test_a_runtime_already_set_with_files_is_kept(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        own = self.root / "own-eac"
        (own / "v2").mkdir(parents=True)
        (own / "v2" / "easyanticheat_x64.so").write_text("")
        _, routed = self.launch(extra={"PROTON_EAC_RUNTIME": str(own)})
        self.assertEqual(routed["eac"], str(own))

    def test_games_without_anti_cheat_files_stay_on_arm64(self):
        self.file("Data/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch()
        self.assertIsNone(routed)
        self.assertIn("stayed", result.stdout)
        self.assertEqual(result.stderr, "")

    def test_without_an_x86_64_build_the_launch_stays_on_arm64(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-20", x86_64=False)
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch()
        self.assertIsNone(routed)
        self.assertIn("stayed", result.stdout)
        self.assertIn("no x86-64 DroidDeck-Proton is installed", result.stderr)

    def test_without_an_x86_64_build_the_launch_queues_it_once(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-20", x86_64=False)
        self.requests.write_text("ge\n")
        for verb in ("run", "waitforexitandrun"):
            result, routed = self.launch(verb=verb)
            self.assertIsNone(routed)
            self.assertIn("the x86-64 build is queued for download", result.stderr)
        self.assertEqual(self.requests.read_text(), "ge\nanticheat\n")

    def test_a_shortcut_without_an_install_path_queues_the_x86_64_build_once(self):
        self.file("Binaries/Win64/EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-20", x86_64=False)
        self.requests.write_text("ge\n")
        program = self.game / "Binaries" / "Win64" / "game.exe"
        for verb in ("run", "waitforexitandrun"):
            result, routed = self.launch(verb=verb, program=program, extra={"STEAM_COMPAT_INSTALL_PATH": ""})
            self.assertIsNone(routed)
            self.assertIn("the x86-64 build is queued for download", result.stderr)
        self.assertEqual(self.requests.read_text(), "ge\nanticheat\n")

    def test_only_a_launch_that_needs_the_x86_64_build_queues_it(self):
        def case(name, files=("EasyAntiCheat/Settings.json",), x86_64=False, runtime=False, patches=True, verb="waitforexitandrun",
                 extra=None):
            with self.subTest(name):
                self.setUp()
                for found in files:
                    self.file(found)
                self.tool("DroidDeck-Proton-11.0-1-x86_64" if x86_64 else "DroidDeck-Proton-11.0-20", x86_64=x86_64)
                if runtime:
                    self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
                if not patches:
                    self.patches.write_text("openat2-enosys-fallback\n")
                self.launch(verb=verb, extra=extra)
                self.assertFalse(self.requests.exists())

        case("no anti-cheat files", files=("Data/Settings.json",))
        case("x86-64 build installed", x86_64=True, runtime=True)
        case("x86-64 build installed without the runtime", x86_64=True)
        case("another tool chosen", extra={"DD_AC_TOOL": "GE-Proton11-15-aarch64"})
        case("routing turned off", extra={"DROIDDECK_ANTICHEAT": "off"})
        case("FEX cannot run anti-cheat", patches=False)
        case("another verb", verb="getcompatpath")

    def test_without_the_runtime_files_the_launch_stays_on_arm64(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        (self.common / "Proton EasyAntiCheat Runtime").mkdir(parents=True)
        result, routed = self.launch()
        self.assertIsNone(routed)
        self.assertIn("its Proton runtime is not installed", result.stderr)

    def test_the_user_can_turn_routing_off(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(extra={"DROIDDECK_ANTICHEAT": "off"})
        self.assertIsNone(routed)
        self.assertIn("stayed", result.stdout)

    def test_a_tool_the_user_chose_is_kept(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        for chosen in ("GE-Proton11-15-aarch64", "DroidDeck-Bionic-14.1-r85", "proton_experimental"):
            result, routed = self.launch(extra={"DD_AC_TOOL": chosen})
            self.assertIsNone(routed)
            self.assertIn("stayed", result.stdout)
            self.assertIn("%s was chosen for this game, so it runs as chosen" % chosen, result.stderr)

    def test_droiddeck_proton_builds_still_route(self):
        self.file("EasyAntiCheat/Settings.json")
        newest = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        for own in ("DroidDeck-Proton 11-14.1", "DroidDeck-Proton-11-14.2"):
            self.record.unlink(missing_ok=True)
            result, routed = self.launch(extra={"DD_AC_TOOL": own})
            self.assertEqual(routed["argv"][1], str(newest / "proton"))

    def test_a_fex_build_without_high_guest_memory_stays_on_arm64(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        for patches in ("openat2-enosys-fallback\n", None):
            if patches is None:
                self.patches.unlink()
            else:
                self.patches.write_text(patches)
            result, routed = self.launch()
            self.assertIsNone(routed)
            self.assertIn("stayed", result.stdout)
            self.assertIn("the installed FEX build cannot run anti-cheat", result.stderr)

    def test_an_older_fex_build_is_updated_before_routing(self):
        self.file("EasyAntiCheat/Settings.json")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        self.patches.unlink()
        result, routed = self.launch(extra={"DD_UPDATED_PATCHES": "fixed-guest-memory-above-host-address-limit"})
        self.assertEqual(routed["argv"][1], str(tool / "proton"))
        self.assertNotIn("cannot run anti-cheat", result.stderr)
        self.assertTrue((self.root / "record.json.update").exists())

    def test_games_without_anti_cheat_files_do_not_update_fex(self):
        self.file("Data/Settings.json")
        self.launch()
        self.assertFalse((self.root / "record.json.update").exists())

    def test_choices_are_kept_the_same_with_an_older_fex_build(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        self.patches.unlink()
        result, routed = self.launch(extra={"DD_AC_TOOL": "GE-Proton11-15-aarch64"})
        self.assertIsNone(routed)
        self.assertIn("GE-Proton11-15-aarch64 was chosen for this game, so it runs as chosen", result.stderr)
        result, routed = self.launch(extra={"DROIDDECK_ANTICHEAT": "off"})
        self.assertIsNone(routed)
        self.assertEqual(result.stderr, "")

    def test_the_fex_build_lists_its_patches(self):
        build = (BIN.parents[4] / "fex" / "build-in-arch.sh").read_text()
        self.assertIn("> out/usr/local/share/fex-emu/.droiddeck-patches", build)
        names = {p.stem.split("-", 1)[1] for p in (BIN.parents[4] / "fex" / "patches").glob("*.patch")}
        self.assertIn("fixed-guest-memory-above-host-address-limit", names)

    def test_adopted_tools_pass_their_own_folder_name(self):
        wrapper = COMPAT["extra_wrapper_sh"]("proton")
        self.assertIn('DD_AC_TOOL=$(basename "$(cd "$here" && pwd -P)") dd_anticheat "$@"', wrapper)
        self.assertNotIn("DD_AC_TOOL=", COMPAT["LAUNCHER_SH"])

    def test_other_verbs_are_left_alone(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        result, routed = self.launch(verb="getcompatpath")
        self.assertIsNone(routed)
        self.assertIn("stayed", result.stdout)

    def test_launchers_check_before_arm64_setup_and_x86_64_tools_run_under_fex(self):
        launcher = COMPAT["LAUNCHER_SH"]
        self.assertLess(launcher.index('dd_anticheat "$@"'), launcher.index('dd_components "$depot"'))
        wrapper = COMPAT["extra_wrapper_sh"]("proton")
        x86_exec = wrapper.index('droiddeck-fex proton "$here/proton"')
        self.assertLess(wrapper.index("dd_x86_64_proton() {"), wrapper.index("dd_fallback="))
        self.assertLess(wrapper.index('dd_x86_64_proton "$here"'), wrapper.index('dd_components "$here"'))
        self.assertLess(wrapper.index('dd_components "$here"'), x86_exec)
        self.assertLess(wrapper.index('dd_libpath'), x86_exec)
        self.assertLess(x86_exec, wrapper.index('DD_AC_TOOL='))
        self.assertLess(wrapper.index('DD_AC_TOOL='), wrapper.rindex('dd_components "$here"'))
        self.assertIn('! dd_x86_64_proton "$d"', wrapper)
        branch = wrapper[wrapper.index('if dd_x86_64_proton "$here"; then'):]
        branch = branch[:branch.index('\nfi\n')]
        self.assertIn('dd_arm64_store_proton "$here"', branch)
        self.assertIn('dd_store_launch "$@"', branch)
        self.assertLess(branch.index('dd_arm64_store_proton "$here"'), branch.index('dd_store_launch "$@"'))
        self.assertIn('dd_run "${DD_TASKSET[@]}" /usr/local/bin/droiddeck-fex proton "$here/proton"', branch)

    def test_routed_store_shortcut_runs_store_launch_and_exit_callback(self):
        store_game = self.root / "Stores" / "Epic" / "Rocket League"
        (store_game / "Binaries" / "Win64" / "EasyAntiCheat").mkdir(parents=True)
        (store_game / ".droiddeck-store.json").write_text('{"store": "epic", "id": "Sugar"}')
        launcher_bat = store_game / ".droiddeck-launch.bat"
        launcher_bat.write_text("@echo off\n")
        (store_game / "Binaries" / "Win64" / "EasyAntiCheat" / "Settings.json").write_text("{}")
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        trace = self.root / "trace.log"
        hook = self.root / "store-launch"
        hook.write_text(
            "#!/bin/bash\n"
            f"echo \"store:$*\" >> \"{trace}\"\n"
            "if [ \"$1\" = --exited ]; then exit 0; fi\n"
            "exit 10\n"
        )
        hook.chmod(0o755)
        self.fex.write_text(
            "#!/bin/bash\n"
            "if [ \"$1\" = update ]; then exit 0; fi\n"
            f"echo \"fex:$*\" >> \"{trace}\"\n"
            "exit 0\n"
        )
        store_setup = COMPAT["DD_STORE_SETUP"].replace("/usr/local/bin/droiddeck-store-launch", str(hook))
        ac_setup = SETUP.replace("/usr/local/bin/droiddeck-fex", str(self.fex)).replace(
            "/usr/local/share/fex-emu/.droiddeck-patches", str(self.patches))
        script = store_setup + ac_setup + (
            "dd_game_cpus() { :; }\n"
            "verb=$1; shift\n"
            "dd_anticheat \"$@\"\n"
            "echo stayed\n")
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root),
               "STEAM_COMPAT_INSTALL_PATH": str(store_game), "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.steam)}
        result = subprocess.run(["bash", "-c", script, "launcher", "waitforexitandrun", str(launcher_bat)],
                                env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn("stayed", result.stdout)
        lines = trace.read_text().splitlines()
        self.assertEqual(len(lines), 3, lines)
        self.assertEqual(lines[0], f"store:{launcher_bat}")
        self.assertIn(f"fex:proton {tool / 'proton'} waitforexitandrun {launcher_bat}", lines[1])
        self.assertEqual(lines[2], f"store:--exited --code 0 {launcher_bat}")

    def test_loose_program_beside_another_games_anti_cheat_stays_on_arm64(self):
        folder = self.root / "Games"
        (folder / "Other" / "EasyAntiCheat").mkdir(parents=True)
        (folder / "Other" / "EasyAntiCheat" / "Settings.json").write_text("{}")
        loose = folder / "tool.exe"
        loose.write_text("")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")
        script = SETUP.replace("/usr/local/bin/droiddeck-fex", str(self.fex)).replace(
            "/usr/local/share/fex-emu/.droiddeck-patches", str(self.patches)) + (
            "dd_game_cpus() { :; }\n"
            "verb=$1; shift\n"
            "dd_anticheat \"$@\"\n"
            "echo stayed\n")
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root), "DD_RECORD": str(self.record),
               "STEAM_COMPAT_INSTALL_PATH": "", "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.steam)}
        result = subprocess.run(["bash", "-c", script, "launcher", "waitforexitandrun", str(loose)],
                                env=env, capture_output=True, text=True, timeout=30)
        self.assertIn("stayed", result.stdout, result.stderr)
        self.assertFalse(self.record.exists())

    def test_direct_x86_64_wrapper_exports_arm64_store_proton_before_store_hook(self):
        x64_tool = self.tool("DroidDeck-Proton-11.0-1-x86_64")
        bionic = self.steam / "compatibilitytools.d" / "DroidDeck-Proton-12.0-bionic"
        (bionic / "files" / "bin-arm64").mkdir(parents=True)
        (bionic / "bionic").mkdir(parents=True)
        (bionic / "bionic" / "launch.sh").write_text("#!/bin/sh\n")
        (bionic / "proton").write_text("#!/bin/sh\n")
        (bionic / "proton").chmod(0o755)
        arm64_tool = self.steam / "compatibilitytools.d" / "DroidDeck-Proton-11.0-1"
        (arm64_tool / "files" / "bin-arm64").mkdir(parents=True)
        (arm64_tool / "proton").write_text("#!/bin/sh\n")
        (arm64_tool / "proton").chmod(0o755)
        valve_depot = self.steam / "steamapps" / "common" / "Proton Experimental (ARM64)"
        (valve_depot / "files" / "bin-arm64").mkdir(parents=True)
        (valve_depot / "proton").write_text("#!/bin/sh\n")
        (valve_depot / "proton").chmod(0o755)

        trace = self.root / "x64-trace.log"
        hook = self.root / "store-launch"
        hook.write_text(
            "#!/bin/bash\n"
            f"echo \"store:${{DD_STORE_PROTON:-}}:$*\" >> \"{trace}\"\n"
            "if [ \"$1\" = --exited ]; then exit 0; fi\n"
            "exit 10\n"
        )
        hook.chmod(0o755)
        self.fex.write_text(
            "#!/bin/bash\n"
            f"echo \"fex:$*\" >> \"{trace}\"\n"
            "exit 0\n"
        )
        wrapper_path = x64_tool / "droiddeck-proton-wrap"
        wrapper_text = (
            COMPAT["extra_wrapper_sh"]("proton")
            .replace("/usr/local/bin/droiddeck-store-launch", str(hook))
            .replace("/usr/local/bin/droiddeck-fex", str(self.fex))
            .replace("/usr/local/bin/droiddeck-steamvr-flat", str(self.root / "no-steamvr"))
            .replace("/usr/local/bin/droiddeck-open-url", str(self.root / "no-open-url"))
            .replace("/usr/local/lib/libfakeinput.so", str(self.root / "no-fakeinput"))
            .replace("/usr/local/lib/libddsession.so", str(self.root / "no-ddsession"))
            .replace("/usr/local/lib/libddaudit.so", str(self.root / "no-ddaudit"))
        )
        wrapper_path.write_text(wrapper_text)
        wrapper_path.chmod(0o755)

        env = {"PATH": os.environ["PATH"], "HOME": str(self.root),
               "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.steam)}
        result = subprocess.run([str(wrapper_path), "waitforexitandrun", "/game/run.bat"],
                                env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        lines = trace.read_text().splitlines()
        self.assertEqual(lines[0], f"store:{arm64_tool.resolve() / 'proton'}:/game/run.bat")
        self.assertIn(f"fex:proton {x64_tool / 'proton'} waitforexitandrun /game/run.bat", lines[1])
        self.assertEqual(lines[2], f"store:{arm64_tool.resolve() / 'proton'}:--exited --code 0 /game/run.bat")

        shutil.rmtree(arm64_tool)
        trace.unlink()
        result = subprocess.run([str(wrapper_path), "waitforexitandrun", "/game/run.bat"],
                                env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        lines = trace.read_text().splitlines()
        self.assertEqual(lines[0], f"store:{valve_depot / 'proton'}:/game/run.bat")

    def test_anticheat_routing_disables_pipewire_by_default_and_calls_libpath(self):
        self.file("EasyAntiCheat/Settings.json")
        self.tool("DroidDeck-Proton-11.0-1-x86_64")
        self.runtime("Proton EasyAntiCheat Runtime", "easyanticheat_x64.so")

        _, routed = self.launch()
        self.assertEqual(routed["pipewire"], "0")
        _, routed = self.launch(extra={"PROTON_USE_PIPEWIRE": ""})
        self.assertEqual(routed["pipewire"], "0")
        _, routed = self.launch(extra={"PROTON_USE_PIPEWIRE": "1"})
        self.assertEqual(routed["pipewire"], "1")

        script = (COMPAT["DD_LIBPATH_SETUP"] + SETUP).replace("/usr/local/bin/droiddeck-fex", str(self.fex)).replace(
            "/usr/local/share/fex-emu/.droiddeck-patches", str(self.patches)) + (
            "dd_game_cpus() { :; }\nverb=$1; shift\ndd_anticheat \"$@\"\n")
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root), "DD_RECORD": str(self.record),
               "DD_PATCHES": str(self.patches), "STEAM_COMPAT_INSTALL_PATH": str(self.game),
               "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.steam),
               "LD_LIBRARY_PATH": "/opt/steamrtarm64/lib:/usr/local/lib"}
        subprocess.run(["bash", "-c", script, "launcher", "waitforexitandrun", str(self.game / "game.exe")],
                       env=env, check=True, timeout=30)
        routed = json.loads(self.record.read_text())
        self.assertEqual((routed["pipewire"], routed["ld"]), ("0", "/usr/local/lib"))

    def test_x86_64_component_selection_is_exclusive_until_fex_exits(self):
      tool = self.tool("Proton x86_64")
      (tool / "version").write_text("1 build\n")
      wrapper = tool / "droiddeck-proton-wrap"
      wrapper.write_text(COMPAT["extra_wrapper_sh"]("proton").replace("/usr/local/bin/droiddeck-fex", str(self.fex)))
      wrapper.chmod(0o755)
      self.fex.write_text("#!/bin/bash\necho ready\nread -r release\n")
      component = "files/lib/wine/dxvk/x86_64-windows/dxgi.dll"
      state = self.root / ".local/share/droiddeck-components"
      state.mkdir(parents=True)
      with (state / "desired.tsv").open("w") as selections:
        for app in ("101", "202"):
          source = state / app
          source.write_text(app)
          digest = hashlib.sha256(app.encode()).hexdigest()
          selections.write(f"{app}\t{tool.name}\tbuild\tdxvk\t{component}\t{digest}\t{source}\n")
      twin = shutil.copytree(tool, self.root / "other" / tool.name)
      alias = self.root / "alias" / tool.name
      alias.parent.mkdir()
      alias.symlink_to(tool)

      def environment(app):
        return {"PATH": os.environ["PATH"], "HOME": str(self.root), "STEAM_COMPAT_DATA_PATH": f"/compatdata/{app}"}

      def launch(folder, app="202", verb="waitforexitandrun"):
        return subprocess.run([folder / wrapper.name, verb, "game.exe"], env=environment(app),
                              input="release\n", capture_output=True, text=True, timeout=10)

      @contextmanager
      def running(app, verb):
        with subprocess.Popen([wrapper, verb, "game.exe"], env=environment(app),
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True) as first:
          try:
            self.assertTrue(select.select([first.stdout], [], [], 10)[0])
            self.assertEqual("ready\n", first.stdout.readline())
            yield
          finally:
            first.communicate("release\n", timeout=10)
          self.assertEqual(0, first.returncode)

      def assert_busy(result):
        self.assertNotEqual(0, result.returncode)
        self.assertIn("busy", result.stderr)
        self.assertEqual("", result.stdout)

      with running("101", "waitforexitandrun"):
        assert_busy(launch(alias))
        assert_busy(launch(tool, verb="run"))
        assert_busy(launch(tool, app="303"))
        self.assertEqual(0, launch(twin).returncode)
        self.assertEqual("202", (twin / component).read_text())
        self.assertEqual("101", (tool / component).read_text())
      for app, verb in [("303", "waitforexitandrun"), ("303", "run")]:
        with running(app, verb):
          self.assertEqual(0, launch(tool, app="303").returncode)
          assert_busy(launch(alias))
          self.assertEqual("101", (tool / component).read_text())
      self.assertEqual(0, launch(tool).returncode)
      self.assertEqual("202", (tool / component).read_text())
      with ExitStack() as attachment:
        with running("101", "run"):
          attachment.enter_context(running("101", "runinprefix"))
          self.assertEqual(0, launch(alias, app="101", verb="runinprefix").returncode)
          assert_busy(launch(alias))
        # The attached command still uses this selection after the game exits.
        self.assertEqual("101", (tool / component).read_text())
        assert_busy(launch(alias))
      self.assertEqual(0, launch(alias).returncode)
      self.assertEqual("202", (tool / component).read_text())

    def test_standalone_x86_selection_does_not_depend_on_a_numeric_directory_name(self):
      tool = self.tool("Proton x86_64")
      (tool / "version").write_text("1 build\n")
      wrapper = tool / "droiddeck-proton-wrap"
      wrapper.write_text(COMPAT["extra_wrapper_sh"]("proton").replace("/usr/local/bin/droiddeck-fex", str(self.fex)))
      wrapper.chmod(0o755)
      runner = runpy.run_path(str(BIN / "droiddeck-proton-run"))
      state = self.root / ".local/share/droiddeck-components"
      state.mkdir(parents=True)
      dll = "files/lib/wine/dxvk/x86_64-windows/dxgi.dll"
      with (state / "desired.tsv").open("w") as table:
        for app in ("101", "2733369024", "2733369025", "*"):
          source = state / ("stock" if app == "*" else app)
          source.write_text(app)
          digest = hashlib.sha256(app.encode()).hexdigest()
          table.write(f"{app}\t{tool.name}\tbuild\tdxvk\t{dll}\t{digest}\t{source}\n")
      self.file("game.exe")
      program = str(self.game / "game.exe")
      base = {"PATH": os.environ["PATH"], "HOME": str(self.root), "DD_RECORD": str(self.record)}
      other_shortcut = str(2733369025 << 32 | 0x02000000)
      cases = (
        ("custom prefix", "101", None, "101"),
        ("custom prefix", "2733369024", None, "2733369024"),
        ("custom prefix", "202", None, "*"),
        ("custom prefix", "2733369024", "7", "2733369024"),
        ("compatdata/0", "101", None, "101"),
        ("compatdata/0-private", "202", None, "*"),
        ("compatdata/0-private", "2733369024", "7", "2733369024"),
        ("custom/0", "101", None, "101"),
        ("compatdata/101", "202", None, "101"),
        ("compatdata/2929927072", "2733369024", other_shortcut, "2733369024"),
      )
      for verb in ("run", "waitforexitandrun"):
        for prefix, app, game_id, expected in cases:
          with self.subTest(verb=verb, app=app, game_id=game_id, prefix=prefix):
            target = runner["fixed"](program, str(self.steam), app, str(self.root / prefix))
            env = runner["environment"](base, target, str(tool), str(self.steam), game_id=game_id)
            (tool / dll).unlink(missing_ok=True)
            if game_id:
              self.assertEqual(game_id, env["SteamGameId"])
            result = subprocess.run([wrapper, verb, program],
                                    env=env, capture_output=True, text=True, timeout=10)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertTrue((tool / dll).is_file(), result.stderr)
            self.assertEqual(expected, (tool / dll).read_text())
        for invalid in ("0", "0-probe", "4294967296"):
          (tool / dll).write_text("*")
          env = dict(base, STEAM_COMPAT_DATA_PATH=f"/compatdata/{invalid}", SteamAppId="101")
          subprocess.run([wrapper, verb, program], env=env, check=True, capture_output=True, timeout=10)
          self.assertEqual("*", (tool / dll).read_text())

    def test_x86_64_failed_component_batch_cannot_reach_fex_until_repaired(self):
      tool = self.tool("Proton x86_64")
      (tool / "version").write_text("1 build\n")
      wrapper = tool / "droiddeck-proton-wrap"
      wrapper.write_text(COMPAT["extra_wrapper_sh"]("proton").replace("/usr/local/bin/droiddeck-fex", str(self.fex)))
      wrapper.chmod(0o755)
      state = self.root / ".local/share/droiddeck-components"
      state.mkdir(parents=True)
      digest = hashlib.sha256(b"new").hexdigest()
      (state / "source").write_bytes(b"new")
      graphics = "files/lib/wine/dxvk/x86_64-windows"
      (state / "desired.tsv").write_text("".join(
        f"101\t{tool.name}\tbuild\tdxvk\t{graphics}/{name}\t{digest}\t{state}/source\n"
        for name in ("first.dll", "second.dll")))
      second = tool / graphics / "second.dll"
      second.mkdir(parents=True)

      def launch(verb):
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root), "DD_RECORD": str(self.record),
               "STEAM_COMPAT_DATA_PATH": "/compatdata/101"}
        return subprocess.run([wrapper, verb, "game.exe"], env=env, capture_output=True, timeout=10)

      self.assertNotEqual(0, launch("waitforexitandrun").returncode)
      self.assertNotEqual(0, launch("run").returncode)
      pending, = state.glob("*.pending")
      for contents in (b"", pending.read_bytes()):
        pending.write_bytes(contents)
        refused = launch("runinprefix")
        self.assertNotEqual(0, refused.returncode)
        self.assertIn(b"incomplete selection", refused.stderr)
      self.assertFalse(self.record.exists())
      second.rmdir()
      (state / "source").write_bytes(b"corrupt")
      self.assertNotEqual(0, launch("waitforexitandrun").returncode)
      self.assertFalse(second.exists())
      self.assertFalse(self.record.exists())
      (state / "source").write_bytes(b"new")
      self.assertEqual(0, launch("waitforexitandrun").returncode)
      self.assertEqual(b"new", second.read_bytes())
      self.assertEqual(b"new", (tool / graphics / "first.dll").read_bytes())
      self.assertEqual(0, launch("run").returncode)

      android = tool / ".droiddeck-dxvk.pending"
      android.write_text(f"{graphics}/first.dll\n{graphics}/aux.dll\n")
      self.assertIn(b"incomplete selection", launch("runinprefix").stderr)
      self.assertIn(b"incomplete selection", launch("run").stderr)
      self.assertTrue(android.exists())
      with (state / "desired.tsv").open("a") as selections:
        selections.write(f"101\t{tool.name}\tbuild\tdxvk\t{graphics}/aux.dll\t-\t-\n")
      self.assertEqual(0, launch("run").returncode)
      self.assertFalse(android.exists())
      self.assertEqual(0, launch("runinprefix").returncode)

      for unrelated in ("files/lib/wine/x86_64-windows/kernel32.dll",
                        "files/lib/wine/vkd3d-proton/i386-windows/d3d12.dll", f"{graphics}/../other.dll"):
        with self.subTest(unrelated=unrelated):
          (state / "desired.tsv").write_text(f"101\t{tool.name}\tbuild\tdxvk\t{unrelated}\t{digest}\t{state}/source\n")
          self.assertNotEqual(0, launch("run").returncode)
          self.assertFalse((tool / unrelated).exists())

    def test_a_powervr_setting_cannot_clear_or_skip_a_pending_dxvk_repair_under_fex(self):
      tool = self.tool("Proton x86_64")
      (tool / "version").write_text("1 build\n")
      wrapper = tool / "droiddeck-proton-wrap"
      wrapper.write_text(COMPAT["extra_wrapper_sh"]("proton").replace("/usr/local/bin/droiddeck-fex", str(self.fex)))
      state = self.root / ".local/share/droiddeck-components"
      state.mkdir(parents=True)
      dxvk = "files/lib/wine/dxvk/x86_64-windows/dxgi.dll"
      vkd3d = "files/lib/wine/vkd3d-proton/x86_64-windows/d3d12.dll"
      digest = hashlib.sha256(b"new").hexdigest()
      (state / "vkd3d").write_bytes(b"new")
      desired = state / "desired.tsv"
      desired.write_text(f"101\t{tool.name}\tbuild\tdxvk\t{dxvk}\t{digest}\t{state}/dxvk\n")

      def launch(verb, **extra):
        env = dict(extra, PATH=os.environ["PATH"], HOME=str(self.root), DD_RECORD=str(self.record),
                   STEAM_COMPAT_DATA_PATH="/compatdata/101")
        return subprocess.run(["bash", wrapper, verb, "game.exe"], env=env, capture_output=True, timeout=10)

      (state / "dxvk").write_bytes(b"new")
      for verb in ("run", "waitforexitandrun"):
        target = tool / dxvk
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(b"previous")
        self.assertEqual(0, launch(verb, DROIDDECK_POWERVR_RUNTIME="1").returncode)
        self.assertEqual(b"new", target.read_bytes())
      target.unlink()
      (state / "dxvk").unlink()
      self.record.unlink()
      self.assertNotEqual(0, launch("waitforexitandrun").returncode)
      pending, = state.glob("*.pending")
      with desired.open("a") as rows:
        rows.write(f"101\t{tool.name}\tbuild\tvkd3d\t{vkd3d}\t{digest}\t{state}/vkd3d\n")
      for verb in ("run", "waitforexitandrun"):
        with self.subTest(verb=verb):
          blocked = launch(verb, DROIDDECK_POWERVR_RUNTIME="1")
          self.assertNotEqual(0, blocked.returncode)
          self.assertIn(b"dxvk source missing", blocked.stderr)
          self.assertEqual({dxvk, vkd3d}, set(pending.read_text().splitlines()))
          self.assertFalse(self.record.exists())
          self.assertFalse((tool / vkd3d).exists())
      (state / "dxvk").write_bytes(b"new")
      self.assertEqual(0, launch("waitforexitandrun", DROIDDECK_POWERVR_RUNTIME="1").returncode)
      self.assertEqual(b"new", (tool / dxvk).read_bytes())
      self.assertEqual(b"new", (tool / vkd3d).read_bytes())
      self.assertFalse(pending.exists())
      self.assertEqual(0, launch("run").returncode)

    def test_x86_64_wrapper_applies_components_cleans_libpath_and_disables_pipewire(self):
        tool = self.tool("DroidDeck-Proton-11.0-1-x86_64", x86_64=True)
        (tool / "version").write_text("1700000000 build-1\n")
        target = tool / "files/lib/wine/dxvk/x86_64-windows/dxgi.dll"
        target.parent.mkdir(parents=True)
        target.write_bytes(b"old")
        src = self.root / "dxgi-replacement.dll"
        src.write_bytes(b"new-dxvk")
        digest = hashlib.sha256(b"new-dxvk").hexdigest()
        cm_dir = self.root / ".local/share/droiddeck-components"
        cm_dir.mkdir(parents=True)
        (cm_dir / "desired.tsv").write_text(
            "581320\tDroidDeck-Proton-11.0-1-x86_64\tbuild-1\tdxvk\tfiles/lib/wine/dxvk/x86_64-windows/dxgi.dll\t%s\t%s\n"
            % (digest, src)
        )
        wrapper = tool / "droiddeck-proton-wrap"
        wrapper.write_text(COMPAT["extra_wrapper_sh"]("proton").replace("/usr/local/bin/droiddeck-fex", str(self.fex)))
        wrapper.chmod(0o755)
        compat = self.steam / "steamapps/compatdata/581320"
        compat.mkdir(parents=True)
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root), "DD_RECORD": str(self.record),
               "STEAM_COMPAT_DATA_PATH": str(compat), "STEAM_COMPAT_INSTALL_PATH": str(self.game),
               "LD_LIBRARY_PATH": "/opt/steamrtarm64/lib:/usr/local/lib"}
        subprocess.run([str(wrapper), "waitforexitandrun", str(self.game / "InsurgencyEAC.exe")],
                       env=env, check=True, timeout=30)
        routed = json.loads(self.record.read_text())
        self.assertEqual(target.read_bytes(), b"new-dxvk")
        self.assertEqual((routed["pipewire"], routed["ld"]), ("0", "/usr/local/lib"))
        self.assertEqual(routed["argv"][0], "proton")
        self.assertTrue((tool / "proton").samefile(routed["argv"][1]))
        self.assertEqual(routed["argv"][2], "waitforexitandrun")

        subprocess.run([str(wrapper), "waitforexitandrun", str(self.game / "InsurgencyEAC.exe")],
                       env=dict(env, PROTON_USE_PIPEWIRE="1"), check=True, timeout=30)
        self.assertEqual(json.loads(self.record.read_text())["pipewire"], "1")


if __name__ == "__main__":
    unittest.main()
