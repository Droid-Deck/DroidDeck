from concurrent.futures import ThreadPoolExecutor
import contextlib
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import tempfile
import time
import unittest


SCAN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-anticheat-scan"
FIND = ["-maxdepth", "5", "(", "-ipath", "*/easyanticheat/settings.json", "-o", "-iname", "easyanticheat_x64.so",
        "-o", "-iname", "beclient_x64.so", "-o", "-iname", "beservice_x64.exe", ")", "-print"]


class AntiCheatScanTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.library = self.root / "steamapps"
        self.game = self.library / "common" / "Some Game"
        self.game.mkdir(parents=True)
        self.cache = self.root / ".cache/droiddeck/anticheat-scan"

    def file(self, relative):
        path = self.game / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}")
        return path

    def settle(self):
        past = time.time() - 60
        for folder, _, _ in os.walk(self.root, topdown=False):
            os.utime(folder, (past, past))

    def manifest(self, name, files, encrypted=False, folders=()):
        def varint(value):
            out = b""
            while value > 0x7F:
                out, value = out + bytes([value & 0x7F | 0x80]), value >> 7
            return out + bytes([value])

        def part(magic, data):
            return magic.to_bytes(4, "little") + len(data).to_bytes(4, "little") + data

        content = b""
        for file in [*files, *folders]:
            path = file.replace("/", "\\").encode()
            flags = b"\x18" + varint(64) if file in folders else b""
            mapping = b"\x0a" + varint(len(path)) + path + b"\x10" + varint(70000) + flags + b"\x22\x14" + bytes(20)
            content += b"\x0a" + varint(len(mapping)) + mapping
        info = b"\x08\x01\x20" + bytes([encrypted])
        path = self.root / "Steam/depotcache" / (name + ".manifest")
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(part(0x71F617D0, content) + part(0x1F4812BE, info) + (0x32C415AB).to_bytes(4, "little"))
        return path

    def install(self, *depots, app=480, state=4, folder="Some Game", downloaded=0, staged=0, target=()):
        text, waiting = ("".join('\t\t"%s"\n\t\t{\n\t\t\t"manifest"\t\t"%s"\n\t\t\t"size"\t\t"9"\n\t\t}\n' % tuple(depot.split("_"))
                       if "_" in depot else '\t\t"%s"\n\t\t{\n\t\t\t"size"\t\t"9"\n\t\t}\n' % depot for depot in listed) for listed in (depots, target))
        (self.library / ("appmanifest_%d.acf" % app)).write_text(
            '"AppState"\n{\n\t"appid"\t\t"%d"\n\t"StateFlags"\t\t"%d"\n\t"installdir"\t\t"%s"\n\t"BytesDownloaded"\t\t"%d"\n\t"BytesStaged"\t\t"%d"\n'
            '\t"StagedDepots"\n\t{\n%s\t}\n\t"InstalledDepots"\n\t{\n%s\t}\n\t"SharedDepots"\n\t{\n\t\t"1"\t\t"2"\n\t}\n}\n' % (app, state, folder, downloaded, staged, waiting, text))

    def scan(self, folder=None):
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root), "STEAM_COMPAT_CLIENT_INSTALL_PATH": str(self.root / "Steam")}
        result = subprocess.run([str(SCAN), str(folder or self.game)], env=env, capture_output=True, text=True, timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        return result.stdout.splitlines()

    def assertSameAsFind(self, folder=None):
        folder = str(folder or self.game)
        expected = subprocess.run(["find", folder, *FIND], capture_output=True, text=True).stdout.splitlines()
        self.assertEqual(sorted(self.scan(folder)), sorted(expected))
        return expected

    def listed(self, known, now):
        module = runpy.run_path(str(SCAN), run_name="scan")
        module["scan"].__globals__["time"] = type("Clock", (), {"time_ns": staticmethod(lambda: now)})
        listed = []
        original = os.scandir

        def scandir(path):
            listed.append(os.path.relpath(path, self.game))
            return original(path)

        module["os"].scandir = scandir
        self.addCleanup(setattr, os, "scandir", original)
        found, _ = module["scan"](str(self.game), known, set())
        os.scandir = original
        return found, sorted(listed)

    def test_matches_find_in_every_layout(self):
        layouts = ("EasyAntiCheat/Settings.json", "a/b/c/EASYANTICHEAT/settings.JSON", "a/b/c/d/EasyAntiCheat_x64.so",
                   "a/b/c/d/e/easyanticheat_x64.so", "BattlEye/BEClient_x64.so", "Game/Binaries/Win64/BattlEye/BEService_x64.exe",
                   "x/BEClient_x64.dll", "settings.json", "Other/Settings.json", "name with spaces/BEService_x64.exe")
        for layout in layouts:
            with self.subTest(layout=layout):
                self.file(layout)
                self.assertSameAsFind()
        self.assertEqual(len(self.assertSameAsFind()), 6)
        self.assertSameAsFind(str(self.game) + "/")

    def test_links_are_not_followed_below_the_game_folder(self):
        other = self.root / "Elsewhere" / "EasyAntiCheat"
        other.mkdir(parents=True)
        (other / "Settings.json").write_text("{}")
        (self.game / "link").symlink_to(self.root / "Elsewhere")
        self.assertEqual(self.assertSameAsFind(), [])
        linked = self.root / "Linked"
        linked.symlink_to(self.root / "Elsewhere")
        self.assertEqual(self.assertSameAsFind(linked), [])
        self.assertEqual(len(self.assertSameAsFind(str(linked) + "/")), 1)

    def test_a_file_added_later_is_found(self):
        (self.game / "a/b/c/d").mkdir(parents=True)
        self.settle()
        self.assertEqual(self.scan(), [])
        added = self.file("a/b/c/d/BEClient_x64.so")
        self.assertEqual(self.scan(), [str(added)])
        added.unlink()
        self.assertEqual(self.scan(), [])

    def test_a_file_added_with_the_old_folder_time_is_found(self):
        (self.game / "a").mkdir()
        self.settle()
        before = os.stat(self.game / "a")
        self.assertEqual(self.scan(), [])
        added = self.file("a/BEClient_x64.so")
        os.utime(self.game / "a", ns=(before.st_atime_ns, before.st_mtime_ns))
        self.assertEqual(self.scan(), [str(added)])

    def test_only_changed_folders_are_listed_again(self):
        for name in ("a/b", "c/d", "e"):
            (self.game / name).mkdir(parents=True)
        later = time.time_ns() + 60_000_000_000
        known, listed = self.listed({}, later)
        self.assertEqual(listed, [".", "a", "a/b", "c", "c/d", "e"])
        self.assertEqual(self.listed(known, later), (known, []))
        self.file("c/d/BEClient_x64.so")
        found, listed = self.listed(known, later)
        self.assertEqual(listed, ["c/d"])
        self.assertEqual(found["c/d"][2], ["BEClient_x64.so"])

    def test_a_folder_changed_during_the_scan_is_listed_again(self):
        (self.game / "a").mkdir()
        now = time.time_ns()
        known, _ = self.listed({}, now)
        self.assertEqual(self.listed(known, now)[1], [".", "a"])

    def test_the_installed_builds_file_list_answers_without_deep_listings(self):
        deep = self.file("Game/Binaries/Win64/EasyAntiCheat/Settings.json")
        self.install("481_1", "482_2")
        self.manifest("481_1", ["Game/Binaries/Win64/game.exe"])
        self.manifest("482_2", ["Game/Binaries/Win64/EasyAntiCheat/Settings.json", "a/b/c/d/e/BEClient_x64.so"])
        self.assertEqual(self.scan(), [str(deep)])
        saved = json.loads(next(self.cache.glob("*.json")).read_text())
        self.assertEqual(sorted(saved["folders"]), ["", "Game"])

    def test_an_update_that_adds_anti_cheat_files_is_found(self):
        self.install("481_1")
        self.manifest("481_1", ["Game/Binaries/Win64/game.exe"])
        (self.game / "Game/Binaries/Win64").mkdir(parents=True)
        self.settle()
        self.assertEqual(self.scan(), [])
        added = self.file("Game/Binaries/Win64/BattlEye/BEService_x64.exe")
        self.settle()
        self.install("481_3")
        self.manifest("481_3", ["Game/Binaries/Win64/game.exe", "Game/Binaries/Win64/BattlEye/BEService_x64.exe"])
        self.assertEqual(self.scan(), [str(added)])

    def test_files_added_by_hand_near_the_top_are_found(self):
        self.install("481_1")
        self.manifest("481_1", ["game.exe"])
        self.assertEqual(self.scan(), [])
        added = self.file("BattlEye/BEClient_x64.so")
        self.assertEqual(self.scan(), [str(added)])

    def test_folders_no_manifest_mentions_are_searched_to_the_full_depth(self):
        for name, marker in (("eac", "EasyAntiCheat/Settings.json"), ("battleye", "BattlEye/BEClient_x64.so")):
            for top in ("Download %s/Game/Win64/", "Launcher/Download %s/Win64/"):
                with self.subTest(marker=name, top=top):
                    self.install("481_1")
                    self.manifest("481_1", ["Launcher/bin/start.exe"])
                    self.file("Launcher/bin/start.exe")
                    added = self.file(top % name + marker)
                    self.assertEqual(self.scan(), [str(added)])
                    self.settle()
                    self.assertEqual(self.scan(), [str(added)])
                    added.unlink()
                    self.assertEqual(self.scan(), [])

    def test_a_shipped_empty_folder_filled_later_is_searched(self):
        self.install("481_1")
        self.manifest("481_1", ["start.exe"], folders=["Game", "Game/Data"])
        added = self.file("Game/Data/Win64/BattlEye/BEService_x64.exe")
        self.assertEqual(self.scan(), [str(added)])

    def test_shipped_folders_are_matched_whatever_their_case(self):
        self.install("481_1")
        self.manifest("481_1", ["GAME/Binaries/Win64/game.exe"])
        self.file("Game/binaries/win64/game.exe")
        self.assertEqual(self.scan(), [])
        saved = json.loads(next(self.cache.glob("*.json")).read_text())
        self.assertEqual(sorted(saved["folders"]), ["", "Game"])
        other = self.file("Game/BINARIES/a/BEClient_x64.so")
        self.assertEqual(self.scan(), [str(other)])

    def test_only_the_manifest_of_the_installed_build_counts(self):
        deep = self.file("Game/Binaries/Win64/BattlEye/BEClient_x64.so")
        self.manifest("481_1", ["Game/Binaries/Win64/game.exe"])
        self.install("481_2")
        self.assertEqual(self.scan(), [str(deep)])
        self.manifest("481_2", ["Game/Binaries/Win64/game.exe", "Game/Binaries/Win64/BattlEye/BEClient_x64.so"])
        self.assertEqual(self.scan(), [str(deep)])

    def test_one_missing_manifest_of_several_depots_lists_the_folders(self):
        deep = self.file("Game/Binaries/Win64/EasyAntiCheat/Settings.json")
        self.install("481_1", "482_2", "483_3")
        self.manifest("481_1", ["Game/Binaries/Win64/game.exe"])
        self.manifest("483_3", ["Game/Content/data.pak"])
        self.assertEqual(self.scan(), [str(deep)])

    def test_files_added_deep_inside_a_shipped_folder_are_not_searched_for(self):
        self.install("481_1")
        self.manifest("481_1", ["Game/Binaries/Win64/game.exe"])
        self.file("Game/Binaries/Win64/BEClient_x64.so")
        self.assertEqual(self.scan(), [])

    def test_every_app_in_the_folder_counts(self):
        deep = self.file("a/b/c/BEClient_x64.so")
        self.install("481_1")
        self.manifest("481_1", ["game.exe"])
        self.install("491_1", app=490)
        self.manifest("491_1", ["a/b/c/BEClient_x64.so"])
        self.assertEqual(self.scan(), [str(deep)])

    def test_a_waiting_update_is_answered_by_the_installed_build(self):
        deep = self.file("a/b/c/BEClient_x64.so")
        self.manifest("481_1", ["a/b/c/game.exe", "a/b/c/BEClient_x64.so"])
        self.manifest("481_9", ["a/b/c/game.exe"])
        self.install("481_1", state=4 | 512, target=("481_9",))
        self.assertEqual(self.scan(), [str(deep)])
        self.install("481_9", state=4 | 512, target=("481_1",))
        self.assertEqual(self.scan(), [])

    def test_an_unclear_file_list_lists_the_folders(self):
        deep = self.file("a/b/c/BEClient_x64.so")
        files = ["a/b/c/game.exe"]

        def complete(**changes):
            self.install("481_1", **changes)
            return self.manifest("481_1", files)

        def cut():
            path = complete()
            path.write_bytes(path.read_bytes()[:12])

        cases = {
            "no app manifest": lambda: None,
            "another folder": lambda: complete(folder="Other Game"),
            "no depots": lambda: self.install(),
            "a depot without a manifest": lambda: (complete(), self.install("481_1", "482")),
            "a manifest that is not there": lambda: (complete(), self.install("481_1", "482_7")),
            "encrypted names": lambda: (complete(), self.manifest("481_1", files, encrypted=True)),
            "a cut-off manifest": cut,
            "an empty manifest": lambda: complete().write_bytes(b""),
            "an update under way": lambda: complete(state=4 | 2 | 1024),
            "a paused update with downloaded files": lambda: complete(state=4 | 512, downloaded=9),
            "a paused update with staged files": lambda: complete(state=4 | 512, staged=9),
            "a listed file that is gone": lambda: (complete(), self.manifest("481_1", files + ["x/BEClient_x64.so"])),
        }
        for name, prepare in cases.items():
            with self.subTest(name=name):
                prepare()
                self.assertEqual(self.scan(), [str(deep)])
        for state in (4, 6, 68, 516):
            with self.subTest(state=state):
                complete(state=state)
                self.assertEqual(self.scan(), [])

    def test_a_broken_cache_lists_everything(self):
        marker = self.file("a/BEClient_x64.so")
        self.assertEqual(self.scan(), [str(marker)])
        saved = next(self.cache.glob("*.json"))
        for broken in ("", "{", "[]", '{"folder": 1}', saved.read_text().replace('"folders":{', '"folders":{"a":7,"b":')):
            with self.subTest(broken=broken[:12]):
                saved.write_text(broken)
                self.assertEqual(self.scan(), [str(marker)])
        saved.write_text(json.dumps({"folder": str(self.game), "build": [],
                                     "folders": {"": [[1], "a", None], "a": [None, [1], []]}}))
        self.assertEqual(self.scan(), [str(marker)])

    def limited(self, limit, delay=0.02, meanwhile=None, repeat=0, settled=None):
        module = runpy.run_path(str(SCAN), run_name="scan")
        scope = module["scan"].__globals__
        read = module["read_folder"]
        scope["CACHE"] = self.cache
        scope["SETTLED_NS"] = scope["SETTLED_NS"] if settled is None else settled
        scope["read_folder"] = lambda folder, relative, known, now: time.sleep(repeat if known else delay) or read(folder, relative, known, now)
        if meanwhile:
            search = module["scan"]
            scope["scan"] = lambda *given: (search(*given), meanwhile())[0]
        with contextlib.redirect_stderr(io.StringIO()) as log:
            found = module["anticheat_files"](str(self.game), limit)
        return found, "search unfinished" in log.getvalue()

    def test_a_limited_search_still_covers_the_top_folders(self):
        top = self.file("BattlEye/BEClient_x64.so")
        self.file("a/b/c/BEClient_x64.so")
        self.settle()
        self.assertEqual(self.limited(0), ([str(top)], True))

    def test_an_unfinished_search_continues_until_it_finds_deep_files(self):
        for number in range(40):
            self.file("Data/%02d/x/y" % number)
        deep = self.file("Data/39/x/BEClient_x64.so")
        self.settle()
        rounds = [self.limited(0.12) for _ in range(12)]
        self.assertEqual(rounds[0], ([], True))
        self.assertEqual(rounds[-1], ([str(deep)], False))
        first = next(at for at, (found, _) in enumerate(rounds) if found)
        self.assertTrue(all(found == [str(deep)] for found, _ in rounds[first:]))
        self.assertTrue(all(unfinished for found, unfinished in rounds[:first]))

    def test_checking_known_folders_does_not_hold_up_an_unfinished_search(self):
        for number in range(40):
            (self.game / ("Data/%02d/x/y" % number)).mkdir(parents=True)
        deep = self.file("Data/39/x/BEClient_x64.so")
        self.settle()
        counts = []
        for _ in range(12):
            found, _ = self.limited(0.12, repeat=0.02)
            counts.append(len(json.loads(next(self.cache.glob("*.json")).read_text())["folders"]))
        self.assertEqual(counts, sorted(counts))
        self.assertEqual((found, counts[-1]), ([str(deep)], 122))

    def test_an_unfinished_search_keeps_what_an_earlier_one_found(self):
        deep = self.file("a/b/c/BEClient_x64.so")
        self.settle()
        self.assertEqual(self.limited(None), ([str(deep)], False))
        self.assertEqual(self.limited(0), ([str(deep)], True))
        deep.unlink()
        self.assertEqual(self.limited(0), ([], True))
        self.assertEqual(self.limited(None), ([], False))

    def test_a_folder_changed_after_an_unfinished_search_is_searched(self):
        (self.game / "a/b").mkdir(parents=True)
        self.settle()
        self.assertEqual(self.limited(0), ([], True))
        added = self.file("a/b/c/BEClient_x64.so")
        self.assertEqual(self.limited(None), ([str(added)], False))

    def test_a_folder_moved_away_during_an_unfinished_search_and_back_is_read_again(self):
        marker = self.file("a/b/c/BEClient_x64.so")
        (self.game / "d/e/f").mkdir(parents=True)
        self.settle()
        self.assertEqual(self.limited(None, settled=0), ([str(marker)], False))
        (self.game / "a").rename(self.root / "away")
        self.assertEqual(self.limited(0, settled=0), ([], True))
        (self.root / "away").rename(self.game / "a")
        self.assertEqual(self.limited(None, settled=0), ([str(marker)], False))

    def test_a_folder_replaced_by_a_link_after_an_unfinished_search_does_not_count(self):
        self.file("a/b/c/BEClient_x64.so")
        self.file("d/e/f/g/BEClient_x64.so")
        self.settle()
        self.assertEqual(len(self.limited(None)[0]), 2)
        saved = next(self.cache.glob("*.json"))
        state = json.loads(saved.read_text())
        del state["folders"]["d/e/f/g"]
        saved.write_text(json.dumps(state))
        for name in ("a", "d"):
            moved = self.root / ("moved-" + name)
            (self.game / name).rename(moved)
            (self.game / name).symlink_to(moved)
        for limit in (0, None):
            self.assertEqual(self.limited(limit)[0], [])

    def test_a_game_in_a_linked_library_is_searched(self):
        self.file("a/b/c/BEClient_x64.so")
        self.settle()
        linked = self.root / "card"
        linked.symlink_to(self.library)
        folder = linked / "common/Some Game"
        self.assertEqual(self.scan(folder), [str(folder / "a/b/c/BEClient_x64.so")])
        self.assertEqual(self.scan(folder), [str(folder / "a/b/c/BEClient_x64.so")])

    def test_a_damaged_unfinished_state_starts_over(self):
        deep = self.file("a/b/BEClient_x64.so")
        self.settle()
        self.assertEqual(self.limited(0), ([], True))
        saved = next(self.cache.glob("*.json"))
        for broken in ("", "{", saved.read_text()[:-9], json.dumps({"folder": str(self.game), "build": [], "folders": {"": None, "a": 3}})):
            with self.subTest(broken=broken[:12]):
                saved.write_text(broken)
                self.assertEqual(self.limited(None), ([str(deep)], False))

    def test_an_unfinished_search_keeps_what_another_one_saved_meanwhile(self):
        deep = self.file("a/b/c/BEClient_x64.so")
        self.settle()
        self.assertEqual(self.limited(0, meanwhile=self.scan), ([str(deep)], True))
        self.assertEqual(self.limited(0), ([str(deep)], True))

    def test_two_limited_searches_at_once_leave_a_usable_state(self):
        deep = self.file("a/b/BEClient_x64.so")
        for number in range(30):
            (self.game / ("a/%02d/x" % number)).mkdir(parents=True)
        self.settle()
        with ThreadPoolExecutor(2) as pool:
            self.assertEqual([code for code, _ in pool.map(lambda _: self.limited_process(0.001), range(2))], [0, 0])
        self.assertEqual(len(list(self.cache.iterdir())), 1)
        json.loads(next(self.cache.glob("*.json")).read_text())
        self.assertEqual(self.scan(), [str(deep)])

    def limited_process(self, limit):
        env = {"PATH": os.environ["PATH"], "HOME": str(self.root)}
        result = subprocess.run([str(SCAN), str(self.game), str(limit)], env=env, capture_output=True, text=True, timeout=30)
        return result.returncode, result.stdout

    def test_works_without_a_writable_cache(self):
        (self.root / ".cache").write_text("")
        marker = self.file("BattlEye/BEService_x64.exe")
        self.assertEqual(self.scan(), [str(marker)])

    def test_the_cache_of_a_removed_game_goes_and_an_absent_library_stays(self):
        old = self.library / "common" / "Old Game"
        away = self.root / "card" / "common" / "Away Game"
        for folder in (old, away):
            folder.mkdir(parents=True)
            self.scan(folder)
        old.rmdir()
        away.rmdir()
        away.parent.rmdir()
        self.scan()
        folders = {json.loads(path.read_text())["folder"] for path in self.cache.glob("*.json")}
        self.assertEqual(folders, {str(away), str(self.game)})

    def test_a_missing_folder_fails(self):
        result = subprocess.run([str(SCAN), str(self.root / "none")], env={"PATH": os.environ["PATH"], "HOME": str(self.root)},
                                capture_output=True, text=True)
        self.assertNotEqual(result.returncode, 0)


if __name__ == "__main__":
    unittest.main()
