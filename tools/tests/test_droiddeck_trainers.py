import json
import os
import runpy
import subprocess
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
T = runpy.run_path(str(BIN / "droiddeck-trainers"))
G = T["main"].__globals__
GAME = "/root/Games/Game/Game.exe"


def processes(*found):
    """The given command lines as the processes of /proc, numbered from 100."""
    table = {str(100 + at): list(words) for at, words in enumerate(found)}
    return mock.patch.multiple("os", listdir=lambda path: list(table)), \
        mock.patch.dict(G, {"arguments": lambda pid: table[pid], "environment": lambda pid: {}, "POLL": 0.01, "GONE": 0.05})


class GameTest(unittest.TestCase):
    def pid(self, game, *found):
        listing, table = processes(*found)
        with listing, table:
            return game.pid()

    def test_what_only_carries_the_games_path_is_not_the_game(self):
        for words in (
            ["/usr/bin/env", "-i", "DD_TRAINER_GAME=" + GAME, "/usr/local/bin/droiddeck-session", "run"],
            ["/usr/bin/python3", "/root/proton/proton", "waitforexitandrun", GAME],
            ["/root/steam/reaper", "SteamLaunch", "AppId=1", "--", "/root/proton/proton", "waitforexitandrun", GAME],
            ["droiddeck-trainers", "/root/session/trainers.json", GAME],
            ["wineserver", "-p"],
            ["C:\\windows\\system32\\steam.exe", "Z:\\root\\Games\\Game\\Game.exe"],
            ["/root/proton/files/bin/wine64-preloader", "c:\\windows\\system32\\steam.exe", GAME],
            ["Z:\\root\\Games\\Game\\MyGame.exe"],
        ):
            self.assertIsNone(self.pid(T["Game"](GAME), words), words)

    def test_the_game_is_found_by_its_wine_process(self):
        for words in (["Z:\\root\\Games\\Game\\Game.exe", "-windowed"], ["Z:\\root\\Games\\Game\\GAME.EXE"],
                      ["/root/proton/files/bin/wine64-preloader", GAME]):
            self.assertEqual(self.pid(T["Game"](GAME), words), "100")

    def test_a_launcher_leaves_the_game_it_started(self):
        game = T["Game"](GAME, ["/root/Games/Game/Trainer.exe"])
        real = ["Z:\\root\\Games\\Game\\bin\\Real.exe"]
        self.assertIsNone(self.pid(game, real))
        self.assertEqual(self.pid(game, ["Z:\\root\\Games\\Game\\Game.exe"]), "100")
        self.assertEqual(self.pid(game, real), "100")
        self.assertIsNone(self.pid(game, ["Z:\\root\\Games\\Game\\Trainer.exe"]))

    def test_what_a_trainer_starts_is_not_the_game(self):
        game = T["Game"](GAME, ["/root/Games/Game/Trainer.exe"])
        self.pid(game, ["Z:\\root\\Games\\Game\\Game.exe"])
        listing, table = processes(["Z:\\root\\Games\\Game\\Helper.exe"])
        with listing, table:
            self.assertEqual(game.pid(), "100")
            with mock.patch.dict(G, {"environment": lambda pid: {G["MARK"]: "1"}}):
                self.assertIsNone(game.pid())

    def test_the_game_is_gone(self):
        game = T["Game"](GAME)
        listing, table = processes()
        with listing, table:
            self.assertFalse(game.lasts(0.2))


class MarkTest(unittest.TestCase):
    def test_droiddeck_bionic_keeps_the_mark(self):
        launch = (Path(__file__).resolve().parents[1] / "bionic-runtime/tool/launch.sh").read_text()
        self.assertTrue(G["MARK"].startswith("STEAM_COMPAT_"))
        self.assertIn("|STEAM_COMPAT_*)", launch)


class StartTest(unittest.TestCase):
    def start(self, children, entry, *more):
        calls = []

        def popen(argv, **options):
            calls.append((argv, options["env"]))
            return children[min(len(calls), len(children)) - 1]
        with mock.patch("subprocess.Popen", side_effect=popen), mock.patch("os.path.isfile", return_value=True), \
             mock.patch("time.sleep"):
            return G["start"](entry, *more), calls

    def test_a_trainer_joins_its_game_with_its_arguments_and_settings(self):
        runs = mock.Mock(wait=mock.Mock(side_effect=subprocess.TimeoutExpired("trainer", 2)))
        child, calls = self.start([runs], {"exe": "/root/Games/Game/Trainer.exe", "args": "-hotkeys", "app": 2147483648,
                                           "dir": "/root/Games/Game"}, "/data/1", {"PROTON_NO_ESYNC": "1"})
        self.assertIs(child, runs)
        self.assertEqual(calls[0][0], [
            G["RUNNER"], "--attach", "2147483648", "--compatdata", "/data/1", "--dir", "/root/Games/Game",
            "--", "/root/Games/Game/Trainer.exe", "-hotkeys",
        ])
        self.assertEqual(calls[0][1]["PROTON_NO_ESYNC"], "1")

    def test_one_that_fails_at_once_is_tried_again(self):
        runs = mock.Mock(wait=mock.Mock(side_effect=subprocess.TimeoutExpired("trainer", 2)))
        child, calls = self.start([mock.Mock(wait=mock.Mock(return_value=1)), runs], {"exe": "/g/Trainer.exe", "app": "1"})
        self.assertIs(child, runs)
        self.assertEqual(len(calls), 2)

    def test_the_games_prefix_and_proton_settings_are_taken_from_its_process(self):
        found = {"STEAM_COMPAT_DATA_PATH": "/data/1", "PROTON_NO_FSYNC": "1", "PATH": "/bin"}
        with mock.patch.dict(G, {"environment": lambda pid: found}):
            self.assertEqual(G["joined"]("7"), ("/data/1", {"PROTON_NO_FSYNC": "1"}))

    def test_a_trainer_does_not_outlive_its_game(self):
        mark = {**os.environ, G["MARK"]: str(os.getpid())}
        child = subprocess.Popen(["sleep", "60"], env=mark)
        other = subprocess.Popen(["sleep", "60"], env={**os.environ, G["MARK"]: "1"})
        try:
            G["stop"]()
            self.assertIsNotNone(child.wait(5))
            self.assertIsNone(other.poll())
        finally:
            other.kill()
            other.wait()

    def test_a_program_the_trainer_left_behind_ends_too(self):
        mark = {**os.environ, G["MARK"]: str(os.getpid())}
        with subprocess.Popen(["sh", "-c", "setsid sleep 60 >/dev/null 2>&1 & echo $!"], env=mark,
                              stdout=subprocess.PIPE, text=True) as starter:
            starter.stdout.readline()
        self.assertEqual(starter.returncode, 0)
        for _ in range(50):
            if G["running"]():
                break
            time.sleep(0.05)
        self.assertTrue(G["running"]())
        G["stop"]()
        self.assertEqual(G["running"](), [])


class MainTest(unittest.TestCase):
    def run_list(self, entries, lasts=True):
        with tempfile.TemporaryDirectory() as folder:
            listing = os.path.join(folder, "trainers.json")
            Path(listing).write_text(json.dumps(entries))
            started, stopped = [], []

            def stop():
                stopped.append(len(started))
            alive = iter(["7"] * 4)

            class Game:
                name = "game.exe"

                def __init__(self, path, trainers):
                    pass

                def wait(self, seconds):
                    return next(alive, None)

                def pid(self):
                    return next(alive, None)

                def lasts(self, seconds):
                    return lasts
            with mock.patch("os.access", return_value=True), mock.patch("time.sleep"), \
                 mock.patch.dict(os.environ, {"DD_LAUNCH_DIR": folder}), \
                 mock.patch.dict(G, {"Game": Game, "joined": lambda pid: ("", {}), "stop": stop, "running": lambda: list(started),
                                     "start": lambda entry, *more: started.append(entry["exe"])}):
                self.assertEqual(G["main"]([listing, GAME]), 0)
            return started, stopped

    def test_they_start_in_order_and_end_with_the_game(self):
        self.assertEqual(self.run_list([{"exe": "/g/A.exe", "delay": 0, "app": "1"}, "junk", {"exe": "/g/B.exe", "delay": 0, "app": "1"}]),
                         (["/g/A.exe", "/g/B.exe"], [2]))

    def test_none_start_once_the_game_is_gone(self):
        self.assertEqual(self.run_list([{"exe": "/g/A.exe", "app": "1"}], lasts=False), ([], [0]))


if __name__ == "__main__":
    unittest.main()
