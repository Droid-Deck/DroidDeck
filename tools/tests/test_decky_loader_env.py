import os
import re
import shlex
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"


def decky_job():
    match = re.search(r"^ *_dd_job_decky\(\) \{\n.*?^ {8}\}\n", SESSION.read_text(), re.M | re.S)
    return match.group(0) if match else None


class DeckyLoaderEnvironmentTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        (self.root / "homebrew/services").mkdir(parents=True)
        self.tmp = self.root / "tmp"
        self.tmp.mkdir()
        self.slots = self.root / "snapshots"
        self.slots.mkdir()

    def loader_environment(self, inherited=None):
        job = decky_job()
        self.assertIsNotNone(job, "droiddeck-session has no _dd_job_decky()")
        self.assertNotIn(" /tmp/", job, "the cleanup must only reach TMPDIR, which the test isolates")
        job = job.replace("/var/lib/droiddeck-snapshots", shlex.quote(str(self.slots)))
        seen = self.root / "seen.env"
        loader = self.root / "PluginLoader"
        loader.write_text("#!/bin/sh\nenv > %s\nexit 1\n" % shlex.quote(str(seen)))
        loader.chmod(0o755)
        script = "sleep() { :; }\n" + job
        script += "decky_arch=arm64\ndecky_loader=%s\n_dd_job_decky\n" % shlex.quote(str(loader))
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"), "HOME": str(self.root), "TMPDIR": str(self.tmp)}
        env.update(inherited or {})
        out = subprocess.run(["bash", "-c", script], capture_output=True, text=True, timeout=30, env=env, check=True).stdout
        self.assertIn("stopped after 5 loader exits", out)
        return dict(line.split("=", 1) for line in seen.read_text().splitlines() if "=" in line)

    def test_the_loader_runs_without_its_file_watcher(self):
        self.assertEqual("0", self.loader_environment().get("LIVE_RELOAD"))

    def test_a_live_reload_from_the_session_environment_does_not_reach_the_loader(self):
        self.assertEqual("0", self.loader_environment({"LIVE_RELOAD": "1"}).get("LIVE_RELOAD"))

    def test_the_loader_still_runs_as_root_and_keeps_its_plugin_permission_fixes(self):
        env = self.loader_environment()
        self.assertEqual("root", env.get("UNPRIVILEGED_USER"))
        self.assertNotIn("CHOWN_PLUGIN_PATH", env)

    def test_extractions_left_by_a_killed_loader_are_removed_before_it_starts_again(self):
        for path in ("_MEIstale1/decky_loader/static", "_MEIstale2/decky_loader", "_MEIother/someapp", "keep/decky_loader"):
            (self.tmp / path).mkdir(parents=True)
        self.loader_environment()
        self.assertEqual(["_MEIother", "keep"], sorted(p.name for p in self.tmp.iterdir()))

    def test_an_extraction_a_frozen_session_still_maps_is_kept(self):
        for name in ("_MEIfrozen", "_MEIstale"):
            (self.tmp / name / "decky_loader").mkdir(parents=True)
        slot = self.slots / "slot-1"
        slot.mkdir()
        record = b"\0" * 40 + b"/data/data/x/linuxfs/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 200
        (slot / "p41.idx").write_bytes(record)
        self.loader_environment()
        self.assertEqual(["_MEIfrozen"], sorted(p.name for p in self.tmp.iterdir()))

    def test_an_extraction_is_kept_when_its_slot_is_moved_into_place_during_the_check(self):
        (self.tmp / "_MEIfrozen" / "decky_loader").mkdir(parents=True)
        staged = self.slots / "slot-1.new"
        staged.mkdir()
        (staged / "p41.idx").write_bytes(b"\0" * 8 + b"/x/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 64)
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        real_grep = shutil.which("grep")
        # The first check's file names were taken before the save renamed the slot, as in a real overlap.
        (bin_dir / "grep").write_text(
            "#!/bin/sh\n[ -d %s ] && mv %s %s\nexec %s \"$@\"\n" % (
                shlex.quote(str(staged)), shlex.quote(str(staged)), shlex.quote(str(self.slots / "slot-1")),
                shlex.quote(real_grep)))
        (bin_dir / "grep").chmod(0o755)
        self.loader_environment({"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", "/usr/bin:/bin")})
        self.assertTrue((self.slots / "slot-1" / "p41.idx").exists())
        self.assertEqual(["_MEIfrozen"], sorted(p.name for p in self.tmp.iterdir()))

    def test_only_the_decky_job_sets_live_reload(self):
        text = SESSION.read_text()
        job = decky_job()
        self.assertEqual(1, text.count("LIVE_RELOAD"))
        self.assertIn("export LIVE_RELOAD=0", job)


if __name__ == "__main__":
    unittest.main()
