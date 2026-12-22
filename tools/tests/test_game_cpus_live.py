import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))


class LiveGameCpusTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        base = Path(self.temp.name)
        self.live = base / "game-cores"
        tools = base / "tools"
        tools.mkdir()
        for name, body in (("taskset", "exit 0"), ("nproc", "echo 8")):
            tool = tools / name
            tool.write_text("#!/bin/sh\n" + body + "\n")
            tool.chmod(0o755)
        self.path = str(tools) + os.pathsep + os.environ.get("PATH", "")

    def run_setup(self, live=None, **extra):
        if live is not None:
            self.live.write_bytes(live.encode())
        setup = COMPAT["DD_GAME_CPUS_SETUP"].replace("/root/.config/droiddeck/game-cores", str(self.live))
        script = setup + '\ndd_game_cpus\nif (( ${#DD_TASKSET[@]} )); then echo "taskset=taskset -c ${DD_TASKSET[4]}"; else echo "taskset="; fi\necho "cpus=${DD_GAME_CPUS-unset}"\n'
        env = {key: value for key, value in os.environ.items() if not key.startswith("DD_")}
        env.update(PATH=self.path, **extra)
        result = subprocess.run(["bash", "-c", script], env=env, capture_output=True, text=True, check=True)
        return result.stdout.splitlines()

    def test_launched_program_receives_requested_or_inherited_affinity(self):
        real_taskset = shutil.which("taskset")
        self.assertIsNotNone(real_taskset)
        inherited = sorted(os.sched_getaffinity(0))
        self.assertGreater(len(inherited), 1)
        chosen = str(inherited[0])
        taskset = Path(self.path.split(os.pathsep)[0]) / "taskset"
        probe = Path(self.temp.name) / "probe.py"
        probe.write_text('import json, os, sys\nprint(json.dumps([sorted(os.sched_getaffinity(0)), sys.argv[1:]]))\nsys.exit(37)\n')
        setup = COMPAT["DD_GAME_CPUS_SETUP"].replace("/root/.config/droiddeck/game-cores", str(self.live))
        script = setup + '\ndd_game_cpus\n"${DD_TASKSET[@]}" "$@"\n'
        for refused in (False, True):
            with self.subTest(refused=refused):
                taskset.unlink()
                if refused:
                    taskset.write_text("#!/bin/sh\nexit 1\n")
                    taskset.chmod(0o755)
                else:
                    taskset.symlink_to(real_taskset)
                env = {key: value for key, value in os.environ.items() if not key.startswith("DD_")}
                env.update(PATH=self.path, DD_GAME_CPUS=chosen)
                result = subprocess.run(["bash", "-c", script, "--", sys.executable, str(probe),
                                         "first argument", "", "*; second"],
                                        env=env, capture_output=True, text=True, timeout=10)
                self.assertEqual(result.returncode, 37, result.stderr)
                self.assertEqual(json.loads(result.stdout),
                                 [inherited if refused else [inherited[0]], ["first argument", "", "*; second"]])
                self.assertEqual("CPU affinity refused" in result.stderr, refused)

    def test_every_launcher_expands_the_affinity_command_as_an_array(self):
        self.assertNotIn("${DD_TASKSET:-}", (BIN / "steam-compatibility").read_text())
        through_fex = '"${DD_TASKSET[@]}" /usr/local/bin/droiddeck-fex proton '
        self.assertIn('dd_run ' + through_fex + '"$tool/proton"', COMPAT["DD_ANTICHEAT_SETUP"])
        self.assertIn('exec ' + through_fex + '"$tool/proton"', COMPAT["DD_ANTICHEAT_SETUP"])
        self.assertIn('dd_run ' + through_fex + '"$here"/', COMPAT["EXTRA_WRAPPER_SH"])
        machlator = COMPAT["MAC_LAUNCHER_SH"]
        self.assertEqual(machlator.count('"${DD_TASKSET[@]}" ' + COMPAT["MAC_RUNTIME"]), 2)
        subprocess.run(["bash", "-n"], input=machlator, text=True, check=True)

    def test_a_change_made_during_the_session_wins_over_the_session_value(self):
        self.assertEqual(self.run_setup("6,7\n", DD_GAME_CPUS="3,4,5,6,7"),
                         ["taskset=taskset -c 6,7", "cpus=6,7"])

    def test_every_core_chosen_during_the_session_drops_the_session_pin(self):
        self.assertEqual(self.run_setup("\n", DD_GAME_CPUS="3,4,5,6,7"), ["taskset=", "cpus=unset"])

    def test_every_core_with_a_pinned_client_still_frees_the_game_from_the_client_cores(self):
        self.assertEqual(self.run_setup("\n", DD_GAME_CPUS="0-7", DD_CLIENT_CPUS="0"),
                         ["taskset=taskset -c 0-7", "cpus=0-7"])

    def test_without_the_live_file_the_session_value_is_used(self):
        self.assertEqual(self.run_setup(DD_GAME_CPUS="3,4,5,6,7"),
                         ["taskset=taskset -c 3,4,5,6,7", "cpus=3,4,5,6,7"])
        self.assertEqual(self.run_setup(), ["taskset=", "cpus=unset"])

    def test_a_file_caught_mid_write_keeps_the_session_value(self):
        for partial in ("", "6,7", "6"):
            self.assertEqual(self.run_setup(partial, DD_GAME_CPUS="4,5"), ["taskset=taskset -c 4,5", "cpus=4,5"], partial)

    def test_an_unreadable_value_keeps_the_session_value(self):
        for bad in ("3;rm\n", "6-\n", "-3\n", "3,,4\n", "3,\n", "3\n4\n", "3\n4", "\n3\n", "3\0,4\n", "\0\n"):
            self.assertEqual(self.run_setup(bad, DD_GAME_CPUS="4,5"), ["taskset=taskset -c 4,5", "cpus=4,5"], bad)

    def test_the_file_is_found_whatever_home_the_client_runs_with(self):
        self.assertEqual(self.run_setup("6,7\n", DD_GAME_CPUS="3,4,5,6,7", HOME="/root/.droiddeck-x64"),
                         ["taskset=taskset -c 6,7", "cpus=6,7"])
        self.assertIn("live=/root/.config/droiddeck/game-cores ", COMPAT["DD_GAME_CPUS_SETUP"])


if __name__ == "__main__":
    unittest.main()
