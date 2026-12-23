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
        self.proc = self.root / "proc"
        self.proc.mkdir()

    # On a device the hook shows the app's user to the shell as root, while /proc/<pid>/status gives its real id.
    APP_UID = 10123

    def add_process(self, pid, maps, uid=APP_UID, argv=("x",)):
        """A stand-in /proc entry; maps=None gives one whose map cannot be read, even by root."""
        entry = self.proc / str(pid)
        entry.mkdir()
        (entry / "status").write_text("Name:\tx\nUid:\t%d\t%d\t%d\t%d\n" % (uid, uid, uid, uid))
        (entry / "cmdline").write_bytes(b"".join(a.encode() + b"\0" for a in argv))
        if maps is None:
            # As in /proc, the open itself fails.
            (entry / "maps").symlink_to(entry / "gone")
        else:
            (entry / "maps").write_text(maps)
        return entry

    def loader_environment(self, inherited=None):
        job = decky_job()
        self.assertIsNotNone(job, "droiddeck-session has no _dd_job_decky()")
        self.assertNotIn(" /tmp/", job, "the cleanup must only reach TMPDIR, which the test isolates")
        job = job.replace("/var/lib/droiddeck-snapshots", shlex.quote(str(self.slots)))
        self.assertIn("/proc/[0-9]*", job)
        job = job.replace("/proc/[0-9]*", shlex.quote(str(self.proc)) + "/[0-9]*")
        self.assertIn("/proc/self/status", job)
        me = self.root / "self-status"
        me.write_text("Name:\tbash\nUid:\t%d\t%d\t%d\t%d\n" % ((self.APP_UID,) * 4))
        job = job.replace("/proc/self/status", shlex.quote(str(me)))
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

    def test_an_extraction_a_running_loader_maps_is_kept_until_it_is_saved(self):
        live = self.tmp / "_MEIlive"
        (live / "decky_loader").mkdir(parents=True)
        (self.tmp / "_MEIstale" / "decky_loader").mkdir(parents=True)
        self.add_process(41, "7f00-7f10 r-xp 00000000 fd:00 12 %s/libpython3.11.so.1.0\n" % live)
        self.loader_environment()
        self.assertEqual(["_MEIlive"], sorted(p.name for p in self.tmp.iterdir()))

    def test_nothing_is_removed_while_a_process_of_this_user_hides_its_map(self):
        (self.tmp / "_MEIstale" / "decky_loader").mkdir(parents=True)
        hidden = self.add_process(41, None)
        self.loader_environment()
        self.assertEqual(["_MEIstale"], sorted(p.name for p in self.tmp.iterdir()))
        shutil.rmtree(hidden)
        self.loader_environment()
        self.assertEqual([], sorted(p.name for p in self.tmp.iterdir()))

    def test_another_users_unreadable_map_does_not_stop_the_cleanup(self):
        (self.tmp / "_MEIstale" / "decky_loader").mkdir(parents=True)
        self.add_process(41, None, uid=os.getuid() + 1)
        self.add_process(42, "7f00-7f10 r-xp 00000000 fd:00 12 /usr/lib/libc.so.6\n")
        self.loader_environment()
        self.assertEqual([], sorted(p.name for p in self.tmp.iterdir()))

    def test_a_staged_save_finished_or_abandoned_counts_as_a_slot(self):
        (self.tmp / "_MEIfrozen" / "decky_loader").mkdir(parents=True)
        (self.tmp / "_MEIstale" / "decky_loader").mkdir(parents=True)
        staged = self.slots / "slot-1.new"
        staged.mkdir()
        (staged / "p41.idx").write_bytes(b"\0" * 8 + b"/x/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 64)
        self.loader_environment()
        self.assertEqual(["_MEIfrozen"], sorted(p.name for p in self.tmp.iterdir()))
        (self.tmp / "_MEIstale" / "decky_loader").mkdir(parents=True)
        staged.rename(self.slots / "slot-1")
        self.loader_environment()
        self.assertEqual(["_MEIfrozen"], sorted(p.name for p in self.tmp.iterdir()))

    def test_an_extraction_a_save_outside_the_slots_maps_is_kept(self):
        for name in ("_MEIfrozen", "_MEIstale"):
            (self.tmp / name / "decky_loader").mkdir(parents=True)
        save = self.root / "my saves"
        save.mkdir()
        (save / "p41.idx").write_bytes(b"\0" * 8 + b"/x/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 64)
        (self.slots / ".outside").write_text("\0%s\0\0%s\0" % (self.root / "deleted", save))
        self.loader_environment()
        self.assertEqual(["_MEIfrozen"], sorted(p.name for p in self.tmp.iterdir()))

    def test_an_unreadable_index_does_not_authorize_removal(self):
        (self.tmp / "_MEIfrozen/decky_loader").mkdir(parents=True)
        slot = self.slots / "slot-1"
        slot.mkdir()
        (slot / "p41.idx").write_bytes(b"/tmp/_MEIfrozen/libpython.so")
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        (bin_dir / "grep").write_text("#!/bin/sh\nexit 2\n")
        (bin_dir / "grep").chmod(0o755)
        self.loader_environment({"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", "/usr/bin:/bin")})
        self.assertTrue((self.tmp / "_MEIfrozen/decky_loader").is_dir())

    def test_nothing_is_removed_while_a_dump_runs(self):
        (self.tmp / "_MEIsaving/decky_loader").mkdir(parents=True)
        staged = self.slots / "slot-1.new"
        staged.mkdir()
        (staged / "p40.idx").write_bytes(b"/tmp/other")
        # as the guest runs it, through its loader
        dump = self.add_process(41, "", argv=("/lib/ld-linux-aarch64.so.1", "/usr/local/bin/ddsnap", "dump",
                                              "/var/lib/droiddeck-snapshots/slot-1.new", "--kill", "--session"))
        self.loader_environment()
        self.assertTrue((self.tmp / "_MEIsaving/decky_loader").is_dir())
        shutil.rmtree(dump)
        self.loader_environment()
        self.assertEqual([], sorted(p.name for p in self.tmp.iterdir()))

    def test_a_dump_of_another_user_does_not_stop_the_cleanup(self):
        (self.tmp / "_MEIstale/decky_loader").mkdir(parents=True)
        self.add_process(41, "", uid=self.APP_UID + 1, argv=("/usr/local/bin/ddsnap", "dump", "/x"))
        self.loader_environment()
        self.assertEqual([], sorted(p.name for p in self.tmp.iterdir()))

    def test_an_extraction_a_save_in_the_slots_folder_itself_maps_is_kept(self):
        (self.tmp / "_MEIfrozen/decky_loader").mkdir(parents=True)
        (self.slots / "p41.idx").write_bytes(b"\0" * 8 + b"/x/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 64)
        self.loader_environment()
        self.assertTrue((self.tmp / "_MEIfrozen/decky_loader").is_dir())

    def test_a_folder_saved_to_many_times_is_read_once(self):
        for name in ("_MEIfrozen", "_MEIstale"):
            (self.tmp / name / "decky_loader").mkdir(parents=True)
        save = self.root / "my saves"
        save.mkdir()
        for pid in range(200):
            (save / ("p%d.idx" % pid)).write_bytes(b"\0" * 8 + b"/x/tmp/_MEIother/libpython3.11.so.1.0" + b"\0" * 64)
        (save / "p999.idx").write_bytes(b"\0" * 8 + b"/x/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 64)
        # far more arguments than one grep accepts, were every copy passed
        (self.slots / ".outside").write_text(("\0%s\0" % save) * 5000 + ("\0%s/\0" % save))
        self.loader_environment()
        self.assertEqual(["_MEIfrozen"], sorted(p.name for p in self.tmp.iterdir()))

    def test_a_special_file_named_like_an_index_is_not_read(self):
        (self.tmp / "_MEIstale/decky_loader").mkdir(parents=True)
        slot = self.slots / "slot-1"
        slot.mkdir()
        os.mkfifo(slot / "p41.idx")
        self.loader_environment()
        self.assertEqual([], sorted(p.name for p in self.tmp.iterdir()))

    def test_nothing_is_removed_while_a_save_folder_cannot_be_listed(self):
        if os.geteuid() == 0:
            self.skipTest("root lists any folder")
        (self.tmp / "_MEIfrozen/decky_loader").mkdir(parents=True)
        save = self.root / "my saves"
        save.mkdir()
        (save / "p41.idx").write_bytes(b"\0" * 8 + b"/x/tmp/_MEIfrozen/libpython3.11.so.1.0" + b"\0" * 64)
        (self.slots / ".outside").write_text("%s\0" % save)
        save.chmod(0o100)
        self.addCleanup(save.chmod, 0o700)
        self.loader_environment()
        self.assertTrue((self.tmp / "_MEIfrozen/decky_loader").is_dir())

    def test_only_the_decky_job_sets_live_reload(self):
        text = SESSION.read_text()
        job = decky_job()
        self.assertEqual(1, text.count("LIVE_RELOAD"))
        self.assertIn("export LIVE_RELOAD=0", job)


if __name__ == "__main__":
    unittest.main()
