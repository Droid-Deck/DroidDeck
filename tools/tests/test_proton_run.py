import json
import os
from pathlib import Path
import runpy
import shlex
import shutil
import stat
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
RUN = runpy.run_path(str(BIN / "droiddeck-proton-run"))["main"].__globals__
GAME_ENV = runpy.run_path(str(BIN / "droiddeck-game-env"))


class Temp(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.root = self.tmp / "Steam"
        (self.root / "steamapps").mkdir(parents=True)
        patcher = mock.patch.dict(RUN, {"EXTRA_LIBRARIES": (), "SYSTEM_TOOLS": (), "STATE": str(self.tmp / "state.json")})
        patcher.start()
        self.addCleanup(patcher.stop)

    def write(self, relative, data, mode=0o644):
        path = self.tmp / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data if isinstance(data, bytes) else data.encode())
        path.chmod(mode)
        return path

    def pe_bytes(self, markers=(b"ISteamClient", b"ISteamApps"), managed=False, size=None, optional_size=224):
        data = bytearray(0x200)
        data[0:2] = b"MZ"
        struct.pack_into("<I", data, 0x3C, 0x40)
        data[0x40:0x44] = b"PE\0\0"
        struct.pack_into("<H", data, 0x40 + 20, optional_size)
        struct.pack_into("<H", data, 0x58, 0x10B)
        struct.pack_into("<I", data, 0x58 + 92, 16)
        if managed:
            struct.pack_into("<II", data, 0x58 + 96 + 14 * 8, 1, 1)
        content = bytes(data) + b"\0".join(markers)
        return content.ljust(size, b"\0") if size else content

    def dll(self, relative, markers=(b"ISteamClient", b"ISteamApps"), size=None):
        return self.write(relative, self.pe_bytes(markers, size=size))

    def pe_dll(self, relative, managed=False):
        return self.write(relative, self.pe_bytes(managed=managed))

    def managed_dll(self, relative):
        return self.pe_dll(relative, managed=True)

    def assert_no_fifo_reaches_fdopen(self, call):
        opened = []
        real_fdopen = os.fdopen

        def spy(descriptor, *args, **kwargs):
            if stat.S_ISFIFO(os.fstat(descriptor).st_mode):
                opened.append(descriptor)
            return real_fdopen(descriptor, *args, **kwargs)

        with mock.patch("builtins.open", side_effect=AssertionError("opened a non-regular file")), \
                mock.patch("os.fdopen", side_effect=spy):
            result = call()
        self.assertEqual(opened, [], "a FIFO descriptor reached os.fdopen")
        return result

    def target(self, install, start=None, appid="2150000000", kind="shortcut"):
        return RUN["Target"](appid, str(self.tmp / "compat"), str(install), str(self.root), kind,
                             str(start) if start else None)


class SteamLibraryTest(Temp):
    def game(self):
        folder = self.tmp / "Game"
        folder.mkdir()
        (folder / "Game.exe").write_bytes(b"MZ")
        return folder

    def test_a_library_beside_the_exe_is_found(self):
        folder = self.game()
        self.dll("Game/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"steam_api64"})

    def test_a_library_in_a_game_subfolder_is_found(self):
        folder = self.game()
        self.dll("Game/bin/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"steam_api64"})

    def test_a_library_under_bin_x64_is_found(self):
        folder = self.game()
        self.dll("Game/bin/x64/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"steam_api64"})

    def test_a_library_in_another_container_under_the_start_is_not_counted(self):
        folder = self.tmp / "Game"
        (folder / "bin").mkdir(parents=True)
        (folder / "bin/Game.exe").write_bytes(b"MZ")
        self.dll("Game/x64/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder / "bin", folder)), set())

    def test_a_library_beside_a_sibling_game_is_not_counted(self):
        start = self.tmp / "Shelf"
        folder = start / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/B/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder, start)), set())

    def test_a_five_mebibyte_library_is_found(self):
        folder = self.game()
        self.dll("Game/steamclient64.dll", size=5 * 1024 * 1024)
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"steamclient64"})

    def test_a_library_without_steam_in_its_name_is_found(self):
        folder = self.game()
        self.pe_dll("Game/Client.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"Client"})

    def test_a_managed_assembly_is_not_a_library(self):
        folder = self.game()
        self.managed_dll("Game/Managed.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())

    def test_a_non_regular_library_is_not_opened(self):
        folder = self.game()
        os.mkfifo(str(folder / "steam_api64.dll"))
        self.assertEqual(self.assert_no_fifo_reaches_fdopen(
            lambda: RUN["steam_libraries"](self.target(folder))), set())

    def test_a_non_pe_file_is_not_a_library(self):
        folder = self.game()
        self.write("Game/steam_notes.dll", b"ISteamClient ISteamApps")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())

    def test_both_interfaces_are_required(self):
        folder = self.game()
        self.write("Game/steam_api64.dll", b"MZISteamClient")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())

    def test_a_plain_game_has_no_library(self):
        self.assertEqual(RUN["steam_libraries"](self.target(self.game())), set())

    def test_a_flat_export_does_not_hide_a_separate_interface_marker(self):
        flat = b"SteamAPI_" + b"A" * (2 << 20) + b"_ISteamClient_GetISteamApps"
        self.assertFalse(RUN["steam_interface"](flat, b"ISteamClient"))
        self.assertTrue(RUN["steam_interface"](flat + b"\0ISteamClient", b"ISteamClient"))
        self.assertFalse(RUN["steam_interface"](
            b"SteamAPI_ISteamClient_GetISteamApps", b"ISteamApps"))

    def test_a_symlinked_start_does_not_adopt_a_sibling_library(self):
        start = self.tmp / "Shelf"
        folder = start / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/B/steam_api64.dll")
        link = self.tmp / "start"
        os.symlink(start, link)
        self.assertEqual(RUN["steam_libraries"](self.target(folder, link)), set())

    def test_an_unrelated_start_does_not_adopt_a_sibling_library(self):
        install = self.tmp / "Games/A"
        install.mkdir(parents=True)
        (install / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/B/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(install, self.tmp / "Shelf")), set())

    def test_a_sibling_library_in_a_known_folder_under_the_start_is_not_counted(self):
        start = self.tmp / "Shelf"
        folder = start / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/bin/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder, start)), set())

    def test_a_stock_wrapper_keeps_the_client_on_the_machine(self):
        folder = self.game()
        self.write("Game/steam_api64.dll",
                   self.pe_bytes((b"SteamAPI_ISteamClient_GetISteamApps SteamAPI_Init",)))
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())

    def test_a_file_with_interface_markers_but_an_invalid_pe_header_is_not_a_library(self):
        folder = self.game()
        self.write("Game/steam_api64.dll", b"MZ" + b"\0" * 0x40 + b"ISteamClient\0ISteamApps")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())
        self.write("Game/steam_api64.dll", self.pe_bytes(optional_size=0))
        self.assertFalse(RUN["valid_pe"](self.pe_bytes(optional_size=0)))
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())

    def test_a_folder_link_into_a_sibling_game_is_not_searched(self):
        start = self.tmp / "Shelf"
        folder = start / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        (start / "B").mkdir()
        self.dll("Shelf/B/steam_api64.dll")
        os.symlink(start / "B", folder / "vendor")
        self.assertEqual(RUN["steam_libraries"](self.target(folder, start)), set())

    def test_a_folder_link_inside_the_game_is_still_searched(self):
        folder = self.game()
        (folder / "redist").mkdir()
        self.dll("Game/redist/steam_api64.dll")
        os.symlink(folder / "redist", folder / "vendor")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"steam_api64"})

    def test_a_library_file_link_from_a_subfolder_to_another_game_folder_is_not_counted(self):
        folder = self.game()
        (folder / "bin").mkdir()
        other = self.tmp / "Other"
        other.mkdir()
        self.dll("Other/steam_api64.dll")
        os.symlink(other / "steam_api64.dll", folder / "bin/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())

    def test_a_library_file_link_inside_the_game_from_a_subfolder_is_found(self):
        folder = self.game()
        (folder / "bin").mkdir()
        (folder / "assets").mkdir()
        self.write("Game/assets/client.payload", self.pe_bytes())
        os.symlink(folder / "assets/client.payload", folder / "bin/steamclient64.dll")
        self.assertEqual(RUN["steam_state"](self.target(folder)), ({"steamclient64"}, False, True))

    def test_a_settings_folder_link_inside_the_game_from_a_subfolder_names_an_emulator(self):
        folder = self.game()
        (folder / "bin").mkdir()
        (folder / "assets/settings").mkdir(parents=True)
        os.symlink(folder / "assets/settings", folder / "bin/steam_settings")
        self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_family_library_alias_inside_the_game_from_a_subfolder_is_found(self):
        folder = self.game()
        (folder / "bin").mkdir()
        (folder / "assets").mkdir()
        self.write("Game/assets/client.payload", b"ISteamClient")
        os.symlink(folder / "assets/client.payload", folder / "bin/steamclient.dll")
        self.assertEqual(RUN["steam_family"](self.target(folder)), {"steamclient"})

    def test_a_shared_start_root_library_counts_only_when_stored_there_or_in_the_game(self):
        for reach, expected in (("neighbor", set()), ("root", {"steam_api64"}),
                                ("game", {"steam_api64"})):
            with self.subTest(reach=reach):
                start = self.tmp / ("Shelf-" + reach)
                folder = start / "A"
                folder.mkdir(parents=True)
                (folder / "A.exe").write_bytes(b"MZ")
                if reach == "neighbor":
                    self.dll("Shelf-neighbor/B/steam_api64.dll")
                    self.write("Shelf-neighbor/B/steamclient.dll", b"MZ")
                    os.symlink(start / "B/steam_api64.dll", start / "steam_api64.dll")
                    os.symlink(start / "B/steamclient.dll", start / "steamclient.dll")
                elif reach == "root":
                    self.dll("Shelf-root/steam_api64.dll")
                else:
                    self.dll("Shelf-game/A/assets/deep/steam_api64.dll")
                    os.symlink(folder / "assets/deep/steam_api64.dll", start / "steam_api64.dll")
                target = self.target(folder, start)
                self.assertEqual(RUN["steam_libraries"](target), expected)
                if reach == "neighbor":
                    self.assertEqual(RUN["steam_family"](target), set())
                    self.assertEqual(RUN["steam_state"](target), (set(), False, False))

    def test_a_library_file_link_into_another_game_is_not_counted(self):
        folder = self.game()
        other = self.tmp / "Other"
        other.mkdir()
        self.dll("Other/steam_api64.dll")
        os.symlink(other / "steam_api64.dll", folder / "steam_api64.dll")
        target = self.target(folder)
        self.assertEqual(RUN["steam_state"](target), (set(), False, False))
        inherited = {"SteamAppId": "999", "SteamGameId": "999", "SteamOverlayGameId": "999"}
        env = RUN["environment"](inherited, target, "/tool", str(self.root))
        RUN["prefer_game_steam_client"](env, RUN["steam_state"](target))
        self.assertEqual(env["SteamAppId"], "0")
        for name in ("SteamGameId", "SteamOverlayGameId"):
            self.assertIn(name, env)
        self.assertNotIn("WINEDLLOVERRIDES", env)

    def test_a_library_file_link_inside_the_game_is_still_found(self):
        folder = self.game()
        (folder / "redist").mkdir()
        self.dll("Game/redist/steam_api64.dll")
        os.symlink(folder / "redist/steam_api64.dll", folder / "steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder)), {"steam_api64"})

    def test_a_library_swapped_after_containment_is_not_read_from_outside(self):
        folder = self.game()
        (folder / "assets").mkdir()
        self.write("Game/assets/client.payload", self.pe_bytes())
        link = folder / "steam_api64.dll"
        os.symlink(folder / "assets/client.payload", link)
        outside = self.write("Other/steam_api64.dll", self.pe_bytes())
        real_game_folder = RUN["game_folder"]
        swapped = []

        def swap(root, path):
            found = real_game_folder(root, path)
            if path == str(folder / "steam_api64.dll") and found and not swapped:
                swapped.append(True)
                os.unlink(path)
                os.symlink(outside, path)
            return found

        with mock.patch.dict(RUN, {"game_folder": swap}):
            self.assertEqual(RUN["steam_state"](self.target(folder)), (set(), False, False))

    def test_a_self_referential_symlink_does_not_stop_the_folder_walk(self):
        folder = self.game()
        os.symlink("loop", folder / "loop")
        self.assertEqual(RUN["steam_folders"](self.target(folder)), [str(folder.resolve())])
        self.assertFalse(RUN["steam_emulator"](self.target(folder)))

    def test_a_sibling_below_a_container_on_the_way_to_the_exe_is_not_searched(self):
        start = self.tmp / "Shelf"
        folder = start / "bin" / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        (start / "bin" / "B").mkdir()
        self.dll("Shelf/bin/B/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder, start)), set())

    def test_an_intermediate_container_link_into_a_sibling_is_not_counted(self):
        start = self.tmp / "Shelf"
        container = start / "bin"
        folder = container / "A"
        sibling = container / "B"
        folder.mkdir(parents=True)
        sibling.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/bin/B/steam_api64.dll")
        self.write("Shelf/bin/B/steamclient.dll", b"MZ")
        self.write("Shelf/bin/B/steam_appid.txt", "456")
        self.write("Shelf/bin/B/steam_settings/steam_appid.txt", "456")
        self.write("Shelf/bin/B/steam_emu.ini", "AppId=456")
        for name in ("steam_api64.dll", "steamclient.dll", "steam_appid.txt", "steam_settings"):
            os.symlink(sibling / name, container / name)
        target = self.target(folder, start)
        self.assertEqual(RUN["steam_libraries"](target), set())
        self.assertEqual(RUN["steam_family"](target), set())
        self.assertFalse(RUN["steam_emulator"](target))
        self.assertEqual(RUN["steam_state"](target), (set(), False, False))

    def test_intermediate_container_stored_and_game_linked_files_count(self):
        start = self.tmp / "Shelf-direct"
        container = start / "bin"
        folder = container / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf-direct/bin/steam_api64.dll")
        self.write("Shelf-direct/bin/steam_appid.txt", "123")
        self.write("Shelf-direct/bin/steam_settings/steam_appid.txt", "123")
        target = self.target(folder, start)
        self.assertEqual(RUN["steam_libraries"](target), {"steam_api64"})
        self.assertTrue(RUN["own_steam_id"](target))
        self.assertEqual(RUN["steam_state"](target), ({"steam_api64"}, True, True))

    def test_intermediate_container_links_into_the_game_count(self):
        start = self.tmp / "Shelf-links"
        container = start / "bin"
        folder = container / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.write("Shelf-links/bin/A/assets/deep/steam_api64.dll", self.pe_bytes())
        self.write("Shelf-links/bin/A/assets/steam_appid.txt", "123")
        os.symlink(folder / "assets/deep/steam_api64.dll", container / "steam_api64.dll")
        os.symlink(folder / "assets/steam_appid.txt", container / "steam_appid.txt")
        (container / "steam_settings").mkdir()
        os.symlink(folder / "assets/steam_appid.txt", container / "steam_settings/steam_appid.txt")
        target = self.target(folder, start)
        self.assertEqual(RUN["steam_libraries"](target), {"steam_api64"})
        self.assertTrue(RUN["own_steam_id"](target))
        self.assertTrue(RUN["steam_emulator"](target))
        self.assertEqual(RUN["steam_state"](target), ({"steam_api64"}, True, True))

    def test_the_folder_cap_includes_the_start_root(self):
        start = self.tmp / "Shelf"
        install = self.tmp / "Install"
        start.mkdir()
        install.mkdir()
        (install / "Game.exe").write_bytes(b"MZ")
        for index in range(63):
            (install / ("dir%02d" % index)).mkdir()
        folders = RUN["steam_folders"](self.target(install, start))
        self.assertLessEqual(len(folders), RUN["STEAM_SCAN_FOLDERS"])
        self.assertNotIn(str(start.resolve()), folders)

    def test_a_neighboring_games_container_under_a_shared_start_is_not_searched(self):
        start = self.tmp / "Shelf"
        folder = start / "bin" / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/x64/B/steam_api64.dll")
        self.write("Shelf/x64/B/steam_emu.ini", "AppId=456")
        target = self.target(folder, start)
        self.assertEqual(RUN["steam_state"](target), (set(), False, False))
        env = RUN["environment"]({"SteamAppId": "999", "SteamGameId": "999", "SteamOverlayGameId": "999"},
                                 target, "/tool", str(self.root))
        self.assertIn("SteamGameId", env)
        self.assertEqual(env["STEAM_COMPAT_APP_ID"], "0")

    def test_a_folder_below_the_container_the_exe_sits_in_is_searched(self):
        start = self.tmp / "Shelf"
        folder = start / "bin" / "A"
        (folder / "plugins").mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.dll("Shelf/bin/A/plugins/steam_api64.dll")
        self.assertEqual(RUN["steam_libraries"](self.target(folder, start)), {"steam_api64"})

    def test_the_detectors_share_one_folder_discovery(self):
        folder = self.game()
        self.write("Game/steam_emu.ini", "AppId=123")
        folders = RUN["steam_folders"]
        calls = []

        def counted(target, entries=None):
            calls.append(target)
            return folders(target, entries)

        with mock.patch.dict(RUN, {"steam_folders": counted}):
            RUN["steam_state"](self.target(folder))
        self.assertEqual(len(calls), 1)

    def test_a_listed_folder_is_not_listed_again_against_the_allowance(self):
        folder = self.game()
        for i in range(3):
            (folder / ("%d.dat" % i)).write_bytes(b"")
        self.dll("Game/steam_api64.dll")
        with mock.patch.dict(RUN, {"STEAM_SCAN_ENTRIES": 6}):
            libraries, own_id, emulator = RUN["steam_state"](self.target(folder))
        self.assertEqual(libraries, {"steam_api64"})

    def test_one_entry_budget_covers_the_whole_scan(self):
        folder = self.game()
        for i in range(6):
            (folder / ("%d.dat" % i)).write_bytes(b"")
        other = self.tmp / "Other"
        other.mkdir()
        (other / "steam_api64.dll").write_bytes(b"MZ")
        budget = RUN["ScanBudget"](4)
        RUN["scan_entries"](folder, budget)
        self.assertEqual(RUN["scan_entries"](other, budget), [])

    def test_the_scan_stops_at_the_stated_number_of_folders(self):
        folder = self.game()
        (folder / "a").mkdir()
        (folder / "b").mkdir()
        with mock.patch.dict(RUN, {"STEAM_SCAN_FOLDERS": 1}):
            self.assertEqual(len(RUN["steam_folders"](self.target(folder))), 1)

    def test_the_scan_stops_at_the_stated_number_of_entries(self):
        folder = self.game()
        for i in range(3):
            (folder / ("%d.dat" % i)).write_bytes(b"")
        with mock.patch.dict(RUN, {"STEAM_SCAN_ENTRIES": 2}):
            self.assertEqual(len(RUN["scan_entries"](str(folder))), 2)

    def test_the_scan_stops_at_the_stated_number_of_libraries(self):
        folder = self.game()
        for i in range(3):
            self.dll("Game/%d.dll" % i)
        with mock.patch.dict(RUN, {"STEAM_SCAN_FILES": 2}):
            self.assertEqual(len(RUN["steam_libraries"](self.target(folder))), 2)

    def test_the_scan_stops_at_the_stated_byte_budget(self):
        folder = self.game()
        self.dll("Game/one.dll", size=1024)
        with mock.patch.dict(RUN, {"STEAM_SCAN_BYTES": 1}):
            self.assertEqual(RUN["steam_libraries"](self.target(folder)), set())


class OwnSteamIdTest(Temp):
    def game(self, app_id="123"):
        folder = self.tmp / "Game"
        folder.mkdir()
        (folder / "Game.exe").write_bytes(b"MZ")
        if app_id is not None:
            self.write("Game/steam_appid.txt", app_id)
        return folder

    def test_an_app_id_beside_the_exe_counts(self):
        self.assertTrue(RUN["own_steam_id"](self.target(self.game())))

    def test_a_steam_settings_app_id_counts(self):
        folder = self.game(app_id=None)
        self.write("Game/steam_settings/steam_appid.txt", "123")
        self.assertTrue(RUN["own_steam_id"](self.target(folder)))

    def test_a_truncated_app_id_token_does_not_count(self):
        folder = self.game(" " * 61 + "620x")
        self.assertIsNone(RUN["steam_app_id"](str(folder / "steam_appid.txt")))
        self.assertFalse(RUN["own_steam_id"](self.target(folder)))
        self.assertEqual(RUN["steam_app_id"](str(self.write("Game/steam_appid.txt", " " * 61 + "620"))), 620)

    def test_a_shared_start_root_app_id_link_follows_the_game_boundary(self):
        for reach in ("neighbor", "game", "root"):
            with self.subTest(reach=reach):
                start = self.tmp / ("Shelf-" + reach)
                folder = start / "A"
                folder.mkdir(parents=True)
                (folder / "A.exe").write_bytes(b"MZ")
                if reach == "neighbor":
                    self.write("Shelf-neighbor/B/steam_appid.txt", "456")
                    os.symlink(start / "B/steam_appid.txt", start / "steam_appid.txt")
                    expected = False
                elif reach == "game":
                    self.write("Shelf-game/A/assets/steam_appid.txt", "123")
                    os.symlink(folder / "assets/steam_appid.txt", start / "steam_appid.txt")
                    expected = True
                else:
                    (start / "steam_appid.txt").write_text("123")
                    expected = True
                self.assertEqual(RUN["own_steam_id"](self.target(folder, start)), expected)

    def test_a_shared_start_root_settings_link_follows_the_game_boundary(self):
        for reach in ("neighbor", "game", "root", "inner-neighbor", "inner-game"):
            with self.subTest(reach=reach):
                start = self.tmp / ("Shelf-" + reach)
                folder = start / "A"
                folder.mkdir(parents=True)
                (folder / "A.exe").write_bytes(b"MZ")
                if reach.startswith("neighbor"):
                    self.write("Shelf-%s/B/steam_settings/steam_appid.txt" % reach, "456")
                if reach == "inner-neighbor":
                    self.write("Shelf-inner-neighbor/B/steam_settings/steam_appid.txt", "456")
                if reach == "neighbor":
                    os.symlink(start / "B/steam_settings", start / "steam_settings")
                    expected = False
                elif reach == "game":
                    self.write("Shelf-game/A/assets/settings/steam_appid.txt", "123")
                    os.symlink(folder / "assets/settings", start / "steam_settings")
                    expected = True
                elif reach == "root":
                    self.write("Shelf-root/steam_settings/steam_appid.txt", "123")
                    expected = True
                elif reach == "inner-neighbor":
                    self.write("Shelf-inner-neighbor/steam_settings/keep", "")
                    os.symlink(start / "B/steam_settings/steam_appid.txt", start / "steam_settings/steam_appid.txt")
                    expected = False
                else:
                    self.write("Shelf-inner-game/A/assets/steam_appid.txt", "123")
                    (start / "steam_settings").mkdir()
                    os.symlink(folder / "assets/steam_appid.txt", start / "steam_settings/steam_appid.txt")
                    expected = True
                self.assertEqual(RUN["own_steam_id"](self.target(folder, start)), expected)

    def test_an_app_id_between_the_exe_and_the_start_folder_counts(self):
        start = self.tmp / "Shelf"
        folder = start / "bin" / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.write("Shelf/bin/steam_appid.txt", "123")
        self.assertTrue(RUN["own_steam_id"](self.target(folder, start)))

    def test_a_sibling_games_app_id_does_not_count(self):
        start = self.tmp / "Shelf"
        folder = start / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.write("Shelf/B/steam_appid.txt", "456")
        self.assertFalse(RUN["own_steam_id"](self.target(folder, start)))

    def test_a_steam_settings_link_out_of_the_game_does_not_count(self):
        folder = self.game(app_id=None)
        other = self.tmp / "Other"
        other.mkdir()
        self.write("Other/steam_settings/steam_appid.txt", "456")
        (folder / "steam_settings").symlink_to(other / "steam_settings")
        self.assertFalse(RUN["own_steam_id"](self.target(folder)))

    def test_a_zero_app_id_does_not_count(self):
        self.assertFalse(RUN["own_steam_id"](self.target(self.game("0"))))

    def test_spacewar_does_not_count(self):
        self.assertFalse(RUN["own_steam_id"](self.target(self.game("480"))))

    def test_a_non_numeric_app_id_does_not_count(self):
        self.assertFalse(RUN["own_steam_id"](self.target(self.game("123abc"))))

    def test_an_app_id_with_a_non_ascii_digit_does_not_count(self):
        folder = self.game("\u00b2")
        self.assertIsNone(RUN["steam_app_id"](str(folder / "steam_appid.txt")))
        self.assertFalse(RUN["own_steam_id"](self.target(folder)))
        self.assertEqual(RUN["steam_app_id"](str(self.write("Game/steam_appid.txt", "620"))), 620)

    def test_a_plain_game_has_no_app_id(self):
        self.assertFalse(RUN["own_steam_id"](self.target(self.game(None))))

    def test_a_non_regular_app_id_is_not_opened(self):
        folder = self.game(app_id=None)
        os.mkfifo(str(folder / "steam_appid.txt"))
        self.assertFalse(self.assert_no_fifo_reaches_fdopen(
            lambda: RUN["own_steam_id"](self.target(folder))))

    def test_an_app_id_file_swapped_after_containment_is_not_read_from_outside(self):
        folder = self.game()
        outside = self.write("Other/steam_appid.txt", "456")
        path = folder / "steam_appid.txt"
        real_game_folder = RUN["game_folder"]
        swapped = []

        def swap(root, candidate):
            found = real_game_folder(root, candidate)
            if found == str(path) and not swapped:
                swapped.append(True)
                os.unlink(found)
                os.symlink(outside, found)
            return found

        with mock.patch.dict(RUN, {"game_folder": swap}):
            self.assertFalse(RUN["own_steam_id"](self.target(folder)))

    def test_a_native_guest_rootfs_file_is_compared_in_the_guest_path(self):
        rootfs = self.tmp / "linuxfs"
        folder = rootfs / "root/Games/Game"
        folder.mkdir(parents=True)
        (folder / "Game.exe").write_bytes(b"MZ")
        app_id = folder / "steam_appid.txt"
        app_id.write_text("620")
        client = folder / "steamclient64.dll"
        client.write_bytes(self.pe_bytes())
        other = rootfs / "root/Games/Other/steam_appid.txt"
        other.parent.mkdir(parents=True)
        other.write_text("456")
        with mock.patch.dict(os.environ, {"DDNATV_ROOT": str(rootfs)}):
            self.assertEqual(RUN["steam_app_id"](str(app_id), "/root/Games/Game"), 620)
            matched, _ = RUN["implements_steam_client"](mock.Mock(path=str(client)), 1 << 20, "/root/Games/Game")
            self.assertTrue(matched)
            self.assertIsNone(RUN["steam_app_id"](str(other), "/root/Games/Game"))

    def test_a_native_guest_rootfs_file_through_the_android_user_alias_is_accepted(self):
        folder = self.game("620")
        kernel = "/data/data/com.droiddeck.launcher/files/linuxfs/root/Games/Game/steam_appid.txt"
        with mock.patch.dict(os.environ, {"DDNATV_ROOT": "/data/user/0/com.droiddeck.launcher/files/linuxfs"}), \
                mock.patch.object(RUN["os"], "readlink", return_value=kernel):
            self.assertEqual(RUN["steam_app_id"](str(folder / "steam_appid.txt"), "/root/Games/Game"), 620)


class SteamEmulatorTest(Temp):
    def game(self):
        folder = self.tmp / "Game"
        folder.mkdir()
        (folder / "Game.exe").write_bytes(b"MZ")
        return folder

    def test_a_bundled_settings_file_names_an_emulator(self):
        folder = self.game()
        self.write("Game/steam_emu.ini", "AppId=123")
        self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_goldberg_settings_folder_names_an_emulator(self):
        folder = self.game()
        self.write("Game/steam_settings/configs.appid", "123")
        self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_client_library_names_an_emulator_without_interface_strings(self):
        folder = self.game()
        self.write("Game/steamclient.dll", b"MZ with no interface strings at all")
        self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_loader_names_an_emulator(self):
        folder = self.game()
        (folder / "ColdClientLoader.exe").write_bytes(b"MZ")
        self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_directory_named_like_an_emulator_settings_file_names_no_emulator(self):
        folder = self.game()
        (folder / "steam_emu.ini").mkdir()
        self.assertFalse(RUN["steam_emulator"](self.target(folder)))

    def test_a_dangling_link_named_like_an_emulator_loader_names_no_emulator(self):
        folder = self.game()
        (folder / "ColdClientLoader.exe").symlink_to(folder / "missing.exe")
        self.assertFalse(RUN["steam_emulator"](self.target(folder)))

    def test_a_directory_or_dangling_link_with_a_family_dll_name_is_not_a_library(self):
        for name in ("steam_api64.dll", "steamclient.dll"):
            with self.subTest(name=name):
                folder = self.tmp / ("Family-" + name)
                folder.mkdir()
                (folder / "Game.exe").write_bytes(b"MZ")
                (folder / "steam_appid.txt").write_text("123")
                if name == "steam_api64.dll":
                    (folder / name).mkdir()
                else:
                    (folder / name).symlink_to(folder / "missing.dll")
                target = self.target(folder)
                self.assertEqual(RUN["steam_family"](target), set())
                self.assertEqual(RUN["steam_state"](target), (set(), True, False))

    def test_a_settings_folder_link_inside_the_game_names_an_emulator(self):
        folder = self.game()
        (folder / "settings").mkdir()
        (folder / "steam_settings").symlink_to(folder / "settings")
        self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_settings_folder_at_the_top_of_the_start_folder_names_an_emulator(self):
        for link in (False, True):
            with self.subTest(link=link):
                start = self.tmp / ("Shelf-link" if link else "Shelf-folder")
                folder = start / "A"
                folder.mkdir(parents=True)
                (folder / "A.exe").write_bytes(b"MZ")
                (start / "settings").mkdir()
                if link:
                    (start / "steam_settings").symlink_to(start / "settings")
                else:
                    (start / "steam_settings").mkdir()
                self.assertTrue(RUN["steam_emulator"](self.target(folder, start)))

    def test_a_settings_folder_link_from_a_start_inside_the_game_uses_the_game_boundary(self):
        folder = self.game()
        (folder / "bin").mkdir()
        (folder / "assets/settings").mkdir(parents=True)
        os.symlink(folder / "assets/settings", folder / "bin/steam_settings")
        self.assertTrue(RUN["steam_emulator"](self.target(folder, folder / "bin")))

    def test_a_settings_folder_link_out_of_the_exe_folder_names_no_emulator(self):
        for reach in ("B", "B/settings", "settings"):
            with self.subTest(reach=reach):
                start = self.tmp / ("Shelf-" + reach.replace("/", "-"))
                folder = start / "A"
                folder.mkdir(parents=True)
                (folder / "A.exe").write_bytes(b"MZ")
                (start / reach).mkdir(parents=True)
                (folder / "steam_settings").symlink_to(os.path.join("..", reach))
                target = self.target(folder, start)
                self.assertEqual(RUN["steam_state"](target), (set(), False, False))
                inherited = {"SteamAppId": "999", "SteamGameId": "999", "SteamOverlayGameId": "999"}
                env = RUN["environment"](inherited, target, "/tool", str(self.root))
                self.assertEqual(env["SteamAppId"], "0")
                for name in ("SteamGameId", "SteamOverlayGameId"):
                    self.assertIn(name, env)
                overrides = {}
                RUN["prefer_game_steam_client"](overrides, (set(), False, False))
                self.assertNotIn("WINEDLLOVERRIDES", overrides)

    def test_a_settings_folder_link_out_of_the_game_names_no_emulator(self):
        folder = self.game()
        other = self.tmp / "Other"
        other.mkdir()
        (folder / "steam_settings").symlink_to(other)
        target = self.target(folder)
        self.assertEqual(RUN["steam_state"](target), (set(), False, False))
        inherited = {"SteamAppId": "999", "SteamGameId": "999", "SteamOverlayGameId": "999"}
        env = RUN["environment"](inherited, target, "/tool", str(self.root))
        self.assertEqual(env["SteamAppId"], "0")
        for name in ("SteamGameId", "SteamOverlayGameId"):
            self.assertIn(name, env)
        overrides = {}
        RUN["prefer_game_steam_client"](overrides, (set(), False, False))
        self.assertNotIn("WINEDLLOVERRIDES", overrides)

    def test_a_loader_or_client_names_an_emulator_by_its_program_extension(self):
        for name in ("SteamClient.exe", "steamclient_loader.exe", "steamclient.dll", "steamclient64.dll"):
            with self.subTest(name=name):
                folder = self.tmp / ("Case-" + name)
                folder.mkdir()
                (folder / "Game.exe").write_bytes(b"MZ")
                (folder / name).write_bytes(b"MZ")
                self.assertTrue(RUN["steam_emulator"](self.target(folder)))

    def test_a_program_name_with_another_extension_names_no_emulator(self):
        for name in ("steamclient.log", "steamclient.txt", "steamclient_loader.log", "steamclient"):
            with self.subTest(name=name):
                folder = self.tmp / ("Case-" + name)
                folder.mkdir()
                (folder / "Game.exe").write_bytes(b"MZ")
                (folder / name).write_bytes(b"nothing of a program")
                self.assertEqual(RUN["steam_state"](self.target(folder)), (set(), False, False))

    def test_a_steamworks_wrapper_is_not_an_emulator(self):
        folder = self.game()
        self.write("Game/steam_api64.dll", b"MZ SteamAPI_Init")
        self.assertFalse(RUN["steam_emulator"](self.target(folder)))

    def test_a_stock_wrapper_does_not_disable_the_bridge(self):
        folder = self.game()
        self.write("Game/steam_api64.dll",
                   self.pe_bytes((b"SteamAPI_ISteamClient_GetISteamApps SteamAPI_Init",)))
        self.assertEqual(RUN["steam_state"](self.target(folder)), (set(), False, False))

    def test_a_stock_wrapper_with_an_app_id_keeps_the_machine_bridge(self):
        folder = self.game()
        self.write("Game/steam_api64.dll",
                   self.pe_bytes((b"SteamAPI_ISteamClient_GetISteamApps SteamAPI_Init",)))
        self.write("Game/steam_appid.txt", "123")
        state = RUN["steam_state"](self.target(folder))
        self.assertEqual(state, (set(), True, False))
        env = {}
        RUN["prefer_game_steam_client"](env, state)
        self.assertNotIn("lsteamclient=d", env.get("WINEDLLOVERRIDES", ""))

    def test_an_own_app_id_with_a_replacement_client_still_disables_the_bridge(self):
        folder = self.game()
        self.pe_dll("Game/steam_api64.dll")
        self.write("Game/steam_appid.txt", "123")
        state = RUN["steam_state"](self.target(folder))
        self.assertEqual(state, ({"steam_api64"}, True, True))
        env = {}
        RUN["prefer_game_steam_client"](env, state)
        self.assertIn("lsteamclient=d", env["WINEDLLOVERRIDES"])

    def test_a_replacement_client_disables_the_bridge(self):
        folder = self.game()
        self.write("Game/steamclient64.dll", self.pe_bytes((b"ISteamClient020", b"ISteamApps008")))
        self.assertEqual(RUN["steam_state"](self.target(folder)), ({"steamclient64"}, False, True))

    def test_a_steam_title_never_reports_an_emulator(self):
        folder = self.game()
        self.write("Game/steam_emu.ini", "AppId=123")
        self.assertEqual(RUN["steam_state"](self.target(folder, kind="steam")), (set(), False, False))

    def test_an_emulator_puts_the_libraries_it_replaced_first(self):
        folder = self.game()
        self.write("Game/steam_emu.ini", "AppId=123")
        self.write("Game/steam_api64.dll", b"MZ SteamAPI_Init")
        libraries, own_id, emulator = RUN["steam_state"](self.target(folder))
        self.assertEqual(libraries, {"steam_api64"})
        self.assertTrue(emulator)
        env = {}
        RUN["prefer_game_steam_client"](env, (libraries, own_id, emulator))
        self.assertEqual(env["WINEDLLOVERRIDES"], "steam_api64=n,b;lsteamclient=d")

    def test_an_emulator_without_an_app_id_file_drops_the_steam_ids(self):
        folder = self.game()
        self.write("Game/LumaEmu.ini", "[SteamClient]")
        env = RUN["environment"]({"SteamAppId": "999", "SteamGameId": "999"}, self.target(folder),
                                 "/tool", str(self.root))
        for name in ("SteamAppId", "SteamGameId", "SteamOverlayGameId"):
            self.assertNotIn(name, env)
        self.assertEqual(env["STEAM_COMPAT_APP_ID"], "0")


class EnvironmentTest(Temp):
    def game(self):
        folder = self.tmp / "Game"
        folder.mkdir()
        (folder / "Game.exe").write_bytes(b"MZ")
        return folder

    def inherited(self):
        return {"SteamAppId": "999", "SteamGameId": "999", "SteamOverlayGameId": "999", "STEAM_COMPAT_APP_ID": "999"}

    def test_own_libraries_remove_inherited_steam_ids(self):
        folder = self.game()
        self.dll("Game/steam_api64.dll")
        source = self.inherited()
        env = RUN["environment"](source, self.target(folder), "/tool", str(self.root))
        for name in ("SteamAppId", "SteamGameId", "SteamOverlayGameId"):
            self.assertNotIn(name, env)
        self.assertEqual(env["STEAM_COMPAT_APP_ID"], "0")
        self.assertEqual(source["SteamAppId"], "999")

    def test_own_app_id_removes_inherited_steam_ids(self):
        folder = self.game()
        self.write("Game/steam_appid.txt", "123")
        env = RUN["environment"](self.inherited(), self.target(folder), "/tool", str(self.root))
        for name in ("SteamAppId", "SteamGameId", "SteamOverlayGameId"):
            self.assertNotIn(name, env)
        self.assertEqual(env["STEAM_COMPAT_APP_ID"], "0")

    def test_a_plain_shortcut_keeps_the_plain_environment(self):
        appid = "2150000000"
        env = RUN["environment"](self.inherited(), self.target(self.game(), appid=appid), "/tool", str(self.root))
        game = str(int(appid) << 32 | 0x02000000)
        self.assertEqual((env["SteamAppId"], env["STEAM_COMPAT_APP_ID"]), ("0", "0"))
        self.assertEqual((env["SteamGameId"], env["SteamOverlayGameId"]), (game, game))

    def test_a_plain_shortcut_beside_another_games_app_id_keeps_the_plain_environment(self):
        start = self.tmp / "Shelf"
        folder = start / "A"
        folder.mkdir(parents=True)
        (folder / "A.exe").write_bytes(b"MZ")
        self.write("Shelf/B/steam_appid.txt", "456")
        env = RUN["environment"](self.inherited(), self.target(folder, start), "/tool", str(self.root))
        self.assertEqual(env["SteamAppId"], "0")
        self.assertIn("SteamGameId", env)

    def test_a_steam_title_keeps_its_own_ids(self):
        env = RUN["environment"](self.inherited(), self.target(self.game(), appid="480", kind="steam"),
                                 "/tool", str(self.root))
        self.assertEqual((env["SteamAppId"], env["SteamGameId"], env["SteamOverlayGameId"]), ("480", "480", "480"))

    def test_a_non_shortcut_program_keeps_the_old_environment(self):
        folder = self.game()
        self.write("Game/steam_appid.txt", "123")
        env = RUN["environment"](self.inherited(), self.target(folder, kind="own"),
                                 "/tool", str(self.root))
        self.assertEqual(env["SteamAppId"], "0")
        self.assertIn("SteamGameId", env)

    def test_own_library_keeps_the_title_identity_for_a_shared_prefix(self):
        folder = self.game()
        self.dll("Game/steam_api64.dll")
        target = RUN["Target"]("2150000000", str(self.tmp / "compatdata/2929927072"), str(folder),
                               str(self.root), "shortcut", None)
        env = RUN["environment"](self.inherited(), target, "/tool", str(self.root))
        for name in ("SteamAppId", "SteamGameId", "SteamOverlayGameId"):
            self.assertNotIn(name, env)
        self.assertEqual(env["STEAM_COMPAT_APP_ID"], "0")
        self.assertEqual(GAME_ENV["game_id"](env), "2150000000")

    def test_an_explicit_game_id_still_wins(self):
        folder = self.game()
        self.dll("Game/steam_api64.dll")
        env = RUN["environment"](self.inherited(), self.target(folder), "/tool", str(self.root),
                                 game_id="777")
        self.assertNotIn("SteamAppId", env)
        self.assertEqual((env["SteamGameId"], env["SteamOverlayGameId"]), ("777", "777"))


class OverrideTest(Temp):
    def game(self):
        folder = self.tmp / "Game"
        folder.mkdir()
        (folder / "Game.exe").write_bytes(b"MZ")
        return folder

    def state(self):
        folder = self.game()
        self.dll("Game/steam_api64.dll")
        return RUN["steam_state"](self.target(folder))

    def test_one_entry_per_dll_with_the_last_value_winning(self):
        self.assertEqual(RUN["merge_overrides"]("foo=n;foo=b"), "foo=b")

    def test_comma_separated_names_are_split(self):
        self.assertEqual(RUN["merge_overrides"]("steam_api64,lsteamclient=b"), "steam_api64=b;lsteamclient=b")

    def test_quoted_entries_are_ignored(self):
        self.assertEqual(RUN["merge_overrides"]('foo="bad";bar=d'), "bar=d")

    def test_game_libraries_and_the_bridge_are_added_once(self):
        env = {}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "steam_api64=n,b;lsteamclient=d")

    def test_caller_entries_are_kept(self):
        env = {"WINEDLLOVERRIDES": "foo=n"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "foo=n;steam_api64=n,b;lsteamclient=d")

    def test_a_caller_comma_list_is_not_overridden(self):
        env = {"WINEDLLOVERRIDES": "steam_api64,lsteamclient=b"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "steam_api64,lsteamclient=b")

    def test_a_caller_lsteamclient_is_not_duplicated(self):
        env = {"WINEDLLOVERRIDES": "lsteamclient=n,b"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "lsteamclient=n,b;steam_api64=n,b")

    def test_compact_overrides_stay_below_the_exec_string_limit(self):
        names = ",".join("s%07d" % i for i in range(11000)) + "=n,b"
        env = {"WINEDLLOVERRIDES": names}
        RUN["prefer_game_steam_client"](env, ({"steam_api64"}, False, True))
        value = env["WINEDLLOVERRIDES"]
        self.assertTrue(value.startswith(names + ";"))
        self.assertIn("steam_api64=n,b", value)
        self.assertIn("lsteamclient=d", value)
        self.assertLessEqual(len(("WINEDLLOVERRIDES=" + value + "\0").encode()), 131072)

    def test_a_long_compact_group_is_passed_compact_to_the_stored_merge(self):
        names = ",".join("dll%05d" % i for i in range(700)) + "=n,b"
        self.assertGreater(len(RUN["merge_overrides"](names, "steam_api64=n,b;lsteamclient=d")), 8192)
        env = {"WINEDLLOVERRIDES": names}
        RUN["prefer_game_steam_client"](env, ({"steam_api64"}, False, True))
        self.assertEqual(env["WINEDLLOVERRIDES"], names + ";steam_api64=n,b;lsteamclient=d")
        self.assertLessEqual(len(env["WINEDLLOVERRIDES"]), 8192)
        result = GAME_ENV["apply_config"](
            env, {"version": 1, "games": {"2150000000": {"WINEDLLOVERRIDES": "foo=n"}}}, "2150000000")
        overrides = result["WINEDLLOVERRIDES"]
        self.assertIn(names, overrides)
        self.assertIn("lsteamclient=d", overrides)
        self.assertTrue(overrides.endswith(";foo=n"))
        self.assertLessEqual(len(overrides), 8192)

    def test_an_automatic_shortcut_default_does_not_satisfy_the_keyboard_helper_opt_out(self):
        env = {}
        RUN["prefer_game_steam_client"](env, ({"tabtip.exe"}, False, True))
        self.assertIn("tabtip.exe=n,b", env["WINEDLLOVERRIDES"])
        self.assertIn("tabtip.exe", env["DROIDDECK_AUTOMATIC_OVERRIDES"].split(";"))
        note = GAME_ENV["keyboard_helper_off"](env)
        self.assertIsNotNone(note)
        self.assertTrue(env["WINEDLLOVERRIDES"].endswith("tabtip.exe=d"))
        explicit = {"WINEDLLOVERRIDES": "tabtip.exe=b"}
        RUN["prefer_game_steam_client"](explicit, ({"tabtip.exe"}, False, True))
        self.assertEqual(explicit["WINEDLLOVERRIDES"], "tabtip.exe=b;lsteamclient=d")
        self.assertIsNone(GAME_ENV["keyboard_helper_off"](explicit))

    def test_a_compact_override_that_cannot_take_defaults_keeps_the_caller_value(self):
        names = ",".join("s%07d" % i for i in range(14561)) + "=n,b"
        self.assertLessEqual(len(("WINEDLLOVERRIDES=" + names + "\0").encode()), 131072)
        env = {"WINEDLLOVERRIDES": names}
        RUN["prefer_game_steam_client"](env, (set(), False, True))
        self.assertEqual(env["WINEDLLOVERRIDES"], names)

    def test_runner_defaults_leave_room_for_the_keyboard_append(self):
        names = "a" * 131017
        self.assertEqual(len(("WINEDLLOVERRIDES=" + names + "\0").encode()), 131035)
        env = {"WINEDLLOVERRIDES": names}
        RUN["prefer_game_steam_client"](env, ({"steam_api64"}, False, True))
        self.assertEqual(env["WINEDLLOVERRIDES"], names)
        self.assertIsNotNone(GAME_ENV["keyboard_helper_off"](env))
        self.assertLessEqual(len(("WINEDLLOVERRIDES=" + env["WINEDLLOVERRIDES"] + "\0").encode()), 131072)

    def test_an_explicit_empty_mode_is_kept_by_both_parsers(self):
        for parser in (RUN["merge_overrides"], GAME_ENV["merge_overrides"]):
            with self.subTest(parser=parser):
                self.assertEqual(parser("foo=b", "steam_api64="), "foo=b;steam_api64=")
                self.assertEqual(parser("steam_api64=", "foo=b"), "steam_api64=;foo=b")
                self.assertEqual(parser('foo="bad";bar=d'), "bar=d")
                self.assertEqual(parser("d3d11=b", 'd3d11=n"unused"'), 'd3d11=n"unused"')
                self.assertEqual(parser('d3d11=n"unused"'), 'd3d11=n"unused"')
        env = {"WINEDLLOVERRIDES": "steam_api64="}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "steam_api64=;lsteamclient=d")

    def test_a_double_dll_automatic_key_does_not_cover_an_explicit_key(self):
        folder = self.game()
        self.dll("Game/tabtip.exe.dll.dll")
        state = RUN["steam_state"](self.target(folder))
        self.assertEqual(state[0], {"tabtip.exe.dll"})
        env = {"WINEDLLOVERRIDES": "tabtip.exe=b"}
        RUN["prefer_game_steam_client"](env, state)
        self.assertIn("tabtip.exe.dll", env["DROIDDECK_AUTOMATIC_OVERRIDES"].split(";"))
        self.assertNotIn("tabtip.exe", env["DROIDDECK_AUTOMATIC_OVERRIDES"].split(";"))
        self.assertIn("tabtip.exe.dll.dll=n,b", env["WINEDLLOVERRIDES"])
        self.assertIsNone(GAME_ENV["keyboard_helper_off"](env))
        self.assertIn("tabtip.exe=b", env["WINEDLLOVERRIDES"])

    def test_a_wildcard_opt_out_survives_runner_defaults(self):
        env = {"WINEDLLOVERRIDES": "*tabtip.exe=b"}
        RUN["prefer_game_steam_client"](env, ({"tabtip.exe"}, False, True))
        self.assertIn("*tabtip.exe=b", env["WINEDLLOVERRIDES"])
        self.assertIn("tabtip.exe=n,b", env["WINEDLLOVERRIDES"])
        self.assertIn("tabtip.exe", env["DROIDDECK_AUTOMATIC_OVERRIDES"].split(";"))
        self.assertNotIn("*tabtip.exe", env["DROIDDECK_AUTOMATIC_OVERRIDES"].split(";"))
        self.assertIsNone(GAME_ENV["keyboard_helper_off"](env))

    def test_a_bare_name_list_still_gets_the_defaults(self):
        env = {"WINEDLLOVERRIDES": "steam_api64;lsteamclient"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"],
                         "steam_api64;lsteamclient;steam_api64=n,b;lsteamclient=d")

    def test_a_caller_dll_suffix_keeps_its_mode(self):
        env = {"WINEDLLOVERRIDES": "steam_api64.dll, lsteamclient=b"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "steam_api64.dll, lsteamclient=b")

    def test_a_dll_suffix_alias_keeps_the_last_assignment(self):
        env = {"WINEDLLOVERRIDES": "d3d11.dll=b;d3d11=n;d3d11.dll=b"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"], "d3d11=b;steam_api64=n,b;lsteamclient=d")

    def test_an_apostrophe_in_an_inherited_override_is_preserved(self):
        env = {"WINEDLLOVERRIDES": r"C:\Bob'sGame\dinput8=n"}
        RUN["prefer_game_steam_client"](env, self.state())
        self.assertEqual(env["WINEDLLOVERRIDES"],
                         r"c:\bob'sgame\dinput8=n;steam_api64=n,b;lsteamclient=d")

    def test_a_double_dll_suffix_keeps_its_target(self):
        self.assertEqual(RUN["merge_overrides"]("foo.dll=n"), "foo=n")
        self.assertEqual(RUN["merge_overrides"]("dxgi=n", "foo.dll.dll=n"), "dxgi=n;foo.dll.dll=n")

    def test_a_discovered_name_with_override_syntax_cannot_replace_a_rule(self):
        folder = self.game()
        self.dll("Game/evil;dinput8=b.dll")
        state = RUN["steam_state"](self.target(folder))
        self.assertIn("evil;dinput8=b", state[0])
        env = {"WINEDLLOVERRIDES": "dinput8=n"}
        RUN["prefer_game_steam_client"](env, state)
        self.assertEqual(env["WINEDLLOVERRIDES"], "dinput8=n;lsteamclient=d")

    def test_a_double_dll_library_already_named_keeps_the_callers_setting(self):
        folder = self.game()
        self.dll("Game/foo.dll.dll")
        state = RUN["steam_state"](self.target(folder))
        self.assertEqual(state[0], {"foo.dll"})
        env = {"WINEDLLOVERRIDES": "foo=b;foo.dll.dll=b;lsteamclient=n,b"}
        RUN["prefer_game_steam_client"](env, state)
        self.assertEqual(env["WINEDLLOVERRIDES"], "foo=b;foo.dll.dll=b;lsteamclient=n,b")

    def test_a_double_dll_library_is_added_under_the_key_that_parses_back(self):
        folder = self.game()
        self.dll("Game/foo.dll.dll")
        state = RUN["steam_state"](self.target(folder))
        env = {"WINEDLLOVERRIDES": "foo=b"}
        RUN["prefer_game_steam_client"](env, state)
        self.assertEqual(env["WINEDLLOVERRIDES"], "foo=b;foo.dll.dll=n,b;lsteamclient=d")

    def test_the_two_override_parsers_agree(self):
        for value in ("o'clock.dll=n", "a;b=n", "dxgi=n;o'clock=n", "foo.dll.dll=n"):
            self.assertEqual(RUN["merge_overrides"](value), GAME_ENV["merge_overrides"](value))
        for values in (("foo=b", "foo.dll.dll=n,b"), ("foo=b;foo.dll.dll=b", "lsteamclient=n,b")):
            self.assertEqual(RUN["merge_overrides"](*values), GAME_ENV["merge_overrides"](*values))

    def test_mixed_quoted_groups_keep_unquoted_assignments(self):
        for parser in (RUN["merge_overrides"], GAME_ENV["merge_overrides"]):
            with self.subTest(parser=parser):
                self.assertEqual(parser("dxgi=b", 'dxgi,"d3d11"=n'), "dxgi=n")
                self.assertEqual(parser('dxgi,"d3d11"=n'), "dxgi=n")
                self.assertEqual(parser("dxgi=b", 'dxgi, "d3d11"\td3d9=n'), "dxgi=n;d3d9=n")
                self.assertEqual(parser('foo="bad";bar=d'), "bar=d")

    def test_a_nul_free_mode_is_kept_when_another_token_is_quoted(self):
        for parser in (RUN["merge_overrides"], GAME_ENV["merge_overrides"]):
            with self.subTest(parser=parser):
                self.assertEqual(parser('d3d11=n,"unused"'), 'd3d11=n,"unused"')
                self.assertEqual(parser("d3d11=b", 'd3d11=n,"unused"'), 'd3d11=n,"unused"')

    def test_a_stored_override_is_appended_once(self):
        result = GAME_ENV["apply_config"](
            {"WINEDLLOVERRIDES": "steam_api64=n,b;lsteamclient=d"},
            {"version": 1, "shared": {"WINEDLLOVERRIDES": "libsentry=d"}},
            "2150000000",
        )
        self.assertEqual(result["WINEDLLOVERRIDES"], "steam_api64=n,b;lsteamclient=d;libsentry=d")

    def test_a_game_override_wins_and_is_not_duplicated(self):
        result = GAME_ENV["apply_config"](
            {"WINEDLLOVERRIDES": "steam_api64=n,b;lsteamclient=d"},
            {"version": 1, "shared": {"WINEDLLOVERRIDES": "foo=d"},
             "games": {"2150000000": {"WINEDLLOVERRIDES": "foo=b"}}},
            "2150000000",
        )
        self.assertEqual(result["WINEDLLOVERRIDES"], "steam_api64=n,b;lsteamclient=d;foo=b")
        self.assertEqual(result["WINEDLLOVERRIDES"].count("foo"), 1)

    def test_fixes_are_merged_without_duplicates(self):
        result = GAME_ENV["apply_config"](
            {"WINEDLLOVERRIDES": "steam_api64=n,b;lsteamclient=d"},
            {"version": 1, "shared": {"WINEDLLOVERRIDES": "foo=d"}},
            "2150000000",
            {"WINEDLLOVERRIDES": "foo=b;bar=d"},
        )
        self.assertEqual(result["WINEDLLOVERRIDES"], "steam_api64=n,b;lsteamclient=d;foo=b;bar=d")


TOOL_VDF = '''"compatibilitytools"
{
  "compat_tools"
  {
    "test"
    {
      "install_path" "."
      "from_oslist" "windows"
      "to_oslist" "linux"
    }
  }
}
'''

CONFIG_VDF = '''"InstallConfigStore"
{
  "Software"
  {
    "Valve"
    {
      "Steam"
      {
        "CompatToolMapping"
        {
          "2150000000"
          {
            "name" "test"
            "config" ""
            "priority" "250"
          }
        }
      }
    }
  }
}
'''


class ChainTest(Temp):
    def chain(self, appid, install, start, config=None, extra_env=None, verb="waitforexitandrun"):
        tool = self.root / "compatibilitytools.d/test"
        tool.mkdir(parents=True)
        (tool / "compatibilitytool.vdf").write_text(TOOL_VDF)
        (tool / "toolmanifest.vdf").write_text('"manifest"\n{\n "commandline" "/run %verb%"\n}\n')
        (self.root / "config").mkdir()
        (self.root / "config/config.vdf").write_text(CONFIG_VDF)
        probe = self.tmp / "final-env.json"
        probe_script = self.tmp / "probe.py"
        probe_script.write_text("import json, os\njson.dump(dict(os.environ), open("
                                + repr(str(probe)) + ', "w"))\n')
        proton = self.tmp / "fake-proton"
        proton.write_text("#!/bin/sh\nexec " + shlex.quote(sys.executable) + " "
                          + shlex.quote(str(probe_script)) + "\n")
        proton.chmod(0o755)
        runner = tool / "run"
        runner.write_text("#!/bin/sh\nexec " + shlex.quote(sys.executable) + " "
                          + shlex.quote(str(BIN / "droiddeck-game-env")) + " "
                          + shlex.quote(str(proton)) + ' "$@"\n')
        runner.chmod(0o755)
        settings = self.tmp / ".config/droiddeck/game-environment.json"
        if config is not None:
            settings.parent.mkdir(parents=True)
            settings.write_text(json.dumps(config))
        env = {**os.environ, "HOME": str(self.tmp), "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.root),
               "SteamAppId": "999", "SteamGameId": "999", "SteamOverlayGameId": "999"}
        env.update(extra_env or {})
        result = subprocess.run(
            [sys.executable, str(BIN / "droiddeck-proton-run"), "--verb", verb, "--app", appid,
             "--dir", str(start), "--", str(install)],
            env=env, text=True, capture_output=True, timeout=30,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        return json.loads(probe.read_text())

    def test_the_chain_runs_with_a_python_path_that_has_a_space(self):
        game = self.tmp / "Game"
        game.mkdir()
        (game / "Game.exe").write_bytes(b"MZ")
        self.dll("Game/steam_api64.dll")
        link = self.tmp / "py thon/python"
        link.parent.mkdir()
        link.symlink_to(os.path.realpath(sys.executable))
        with mock.patch.object(sys, "executable", str(link)):
            env = self.chain("2150000000", game / "Game.exe", game)
        for name in ("SteamAppId", "SteamGameId", "SteamOverlayGameId"):
            self.assertNotIn(name, env)

    def test_the_chain_keeps_a_bundled_library_once_and_drops_the_ids(self):
        game = self.tmp / "Game"
        (game / "bin").mkdir(parents=True)
        (game / "bin/Game.exe").write_bytes(b"MZ")
        self.dll("Game/bin/steam_api64.dll")
        env = self.chain("2150000000", game / "bin/Game.exe", game,
                         {"version": 1, "games": {"2150000000": {"WINEDLLOVERRIDES": "lsteamclient=n"}}},
                         {"WINEDLLOVERRIDES": "caller=n"})
        for name in ("SteamAppId", "SteamGameId", "SteamOverlayGameId"):
            self.assertNotIn(name, env)
        self.assertEqual(env["STEAM_COMPAT_APP_ID"], "0")
        overrides = env["WINEDLLOVERRIDES"].split(";")
        self.assertIn("steam_api64=n,b", overrides)
        self.assertIn("lsteamclient=n", overrides)
        self.assertNotIn("lsteamclient=d", overrides)
        self.assertEqual((env["WINEDLLOVERRIDES"].count("steam_api64"), env["WINEDLLOVERRIDES"].count("lsteamclient")), (1, 1))

    def test_the_chain_keeps_a_plain_shortcuts_old_environment(self):
        start = self.tmp / "Shelf"
        game = start / "A"
        game.mkdir(parents=True)
        (game / "A.exe").write_bytes(b"MZ")
        self.write("Shelf/B/steam_appid.txt", "456")
        self.dll("Shelf/B/steam_api64.dll")
        env = self.chain("2150000000", game / "A.exe", start)
        game_id = str(2150000000 << 32 | 0x02000000)
        self.assertEqual((env["SteamAppId"], env["STEAM_COMPAT_APP_ID"]), ("0", "0"))
        self.assertEqual((env["SteamGameId"], env["SteamOverlayGameId"]), (game_id, game_id))

    def test_the_chain_keeps_a_plain_shortcut_plain_through_a_symlinked_start(self):
        start = self.tmp / "Shelf"
        game = start / "A"
        game.mkdir(parents=True)
        (game / "A.exe").write_bytes(b"MZ")
        self.write("Shelf/B/steam_appid.txt", "456")
        self.dll("Shelf/B/steam_api64.dll")
        link = self.tmp / "start"
        os.symlink(start, link)
        env = self.chain("2150000000", game / "A.exe", link)
        game_id = str(2150000000 << 32 | 0x02000000)
        self.assertEqual((env["SteamAppId"], env["STEAM_COMPAT_APP_ID"]), ("0", "0"))
        self.assertEqual((env["SteamGameId"], env["SteamOverlayGameId"]), (game_id, game_id))

    def test_the_run_verb_keeps_the_launcher_overrides(self):
        game = self.tmp / "Game"
        game.mkdir()
        (game / "Game.exe").write_bytes(b"MZ")
        self.dll("Game/steam_api64.dll")
        env = self.chain("2150000000", game / "Game.exe", game,
                         {"version": 1, "games": {"2150000000": {"WINEDLLOVERRIDES": "lsteamclient=n"}}},
                         {"WINEDLLOVERRIDES": "caller=n"}, verb="run")
        overrides = env["WINEDLLOVERRIDES"]
        parts = overrides.split(";")
        self.assertIn("steam_api64=n,b", parts)
        self.assertIn("lsteamclient=n", parts)
        self.assertNotIn("lsteamclient=d", parts)
        self.assertEqual((overrides.count("steam_api64"), overrides.count("lsteamclient")), (1, 1))
        self.assertIn("caller=n", overrides)


if __name__ == "__main__":
    unittest.main()
