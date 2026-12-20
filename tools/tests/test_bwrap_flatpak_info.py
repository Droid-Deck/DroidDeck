import json
import os
import runpy
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

BWRAP = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-bwrap"

PROBE = """
import json, os
print(json.dumps({"pid": os.getpid(), "binds": os.environ.get("DDNATV_BINDS")}))
"""

INFO = b"[Application]\nname=org.example.App\n\n[Instance]\ninstance-id=42\n"


class BwrapFlatpakInfoInPlaceTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.rt = Path(self.tmp.name) / "rt"
        self.rt.mkdir(mode=0o700)

    def run_shim(self, env, script=PROBE):
        read, write = os.pipe()
        os.write(write, INFO)
        os.close(write)
        self.addCleanup(os.close, read)
        full = {k: v for k, v in os.environ.items()
                if not k.startswith("DDNATV_") and k not in ("XDG_RUNTIME_DIR", "TMPDIR")}
        full.update(env)
        out = subprocess.run([sys.executable, str(BWRAP), "--ro-bind-data", str(read), "/.flatpak-info", "--",
                              sys.executable, "-c", script], env=full, pass_fds=(read,), capture_output=True,
                             text=True, timeout=30)
        self.assertEqual(0, out.returncode, out.stderr)
        return out.stdout

    def file_bind(self, binds):
        entries = [e for e in (binds or "").split("|") if e.endswith(":/.flatpak-info")]
        self.assertEqual(1, len(entries))
        src = entries[0][:-len(":/.flatpak-info")]
        self.assertFalse(src.startswith("/proc/"), src)
        return src

    def test_a_native_program_run_in_place_sees_a_private_regular_flatpak_info(self):
        got = json.loads(self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "DDNATV_BINDS": f"{self.rt}:{self.rt}",
        }))
        src = Path(self.file_bind(got["binds"]))
        self.assertTrue(src.is_file(), src)
        self.assertEqual(INFO, src.read_bytes())
        self.assertEqual(0o400, stat.S_IMODE(src.lstat().st_mode))
        self.assertEqual(0o700, stat.S_IMODE(src.parent.lstat().st_mode))

    def test_the_session_binds_are_kept_in_front_and_prior_flatpak_info_is_replaced(self):
        got = json.loads(self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "DDNATV_BINDS": f"/proc:/proc|/sdcard:/media/sdcard|/old/info:/.flatpak-info|{self.rt}:{self.rt}",
        }))
        parts = got["binds"].split("|")
        self.assertEqual(["/proc:/proc", "/sdcard:/media/sdcard", f"{self.rt}:{self.rt}"], parts[:3])
        self.assertEqual(4, len(parts))
        src = self.file_bind(got["binds"])
        self.assertNotEqual("/old/info", src)

    def test_host_path_maps_through_bound_runtime_dir(self):
        got = json.loads(self.run_shim({
            "DDNATV_ROOT": "/data/user/0/com.droiddeck.launcher/files/linuxfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "DDNATV_BINDS": f"/data/user/0/com.droiddeck.launcher/files/rt:{self.rt}",
        }))
        src = self.file_bind(got["binds"])
        self.assertTrue(src.startswith("/data/user/0/com.droiddeck.launcher/files/rt/droiddeck-flatpak-info/info-"), src)
        written = list((self.rt / "droiddeck-flatpak-info").iterdir())
        self.assertEqual(1, len(written))
        self.assertEqual(INFO, written[0].read_bytes())

    def test_host_path_prefixes_rootfs_when_unbound(self):
        got = json.loads(self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
        }))
        src = self.file_bind(got["binds"])
        self.assertTrue(src.startswith(f"/data/rootfs{self.rt}/droiddeck-flatpak-info/info-"), src)

    def test_the_bound_file_outlives_exec_and_closing_inherited_fds(self):
        script = (
            "import os, sys; "
            "os.closerange(3, 1024); "
            "b = os.environ['DDNATV_BINDS'].split('|')[-1].split(':')[0]; "
            "sys.stdout.write(open(b, 'rb').read().decode())"
        )
        out = self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "DDNATV_BINDS": f"{self.rt}:{self.rt}",
        }, script=script)
        self.assertEqual(INFO.decode(), out)

    def test_stale_dead_pid_files_are_pruned_while_recent_ones_stay(self):
        folder = self.rt / "droiddeck-flatpak-info"
        folder.mkdir(mode=0o700)
        stale = folder / "info-99999999-deadbeef"
        recent = folder / "info-99999998-cafebabe"
        live = folder / f"info-{os.getpid()}-feedface"
        for f in (stale, recent, live):
            f.write_bytes(b"old")
        old_time = time.time() - 7200
        os.utime(stale, (old_time, old_time))
        self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "DDNATV_BINDS": f"{self.rt}:{self.rt}",
        })
        self.assertFalse(stale.exists())
        self.assertTrue(recent.exists())
        self.assertTrue(live.exists())

    def test_symlink_info_dir_is_skipped_in_favor_of_next_candidate(self):
        target = Path(self.tmp.name) / "elsewhere"
        target.mkdir()
        (self.rt / "droiddeck-flatpak-info").symlink_to(target)
        fallback = Path(self.tmp.name) / "tmp"
        fallback.mkdir(mode=0o700)
        got = json.loads(self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "TMPDIR": str(fallback),
            "DDNATV_BINDS": f"{self.rt}:{self.rt}|{fallback}:{fallback}",
        }))
        src = Path(self.file_bind(got["binds"]))
        self.assertEqual(fallback / "droiddeck-flatpak-info", src.parent)
        self.assertEqual([], list(target.iterdir()))

    def test_without_the_native_hook_nothing_is_added(self):
        got = json.loads(self.run_shim({"XDG_RUNTIME_DIR": str(self.rt)}))
        self.assertIsNone(got["binds"])
        self.assertFalse((self.rt / "droiddeck-flatpak-info").exists())

    def test_dev_shm_guest_path_maps_to_rootfs_tmp_shm_unless_explicitly_bound(self):
        mod = runpy.run_path(str(BWRAP), run_name="droiddeck_bwrap")
        native_host_path = mod["native_host_path"]
        self.assertEqual(
            "/data/rootfs/tmp/shm/droiddeck-flatpak-info/info-1-abcd",
            native_host_path({"DDNATV_ROOT": "/data/rootfs"}, "/dev/shm/droiddeck-flatpak-info/info-1-abcd"),
        )
        self.assertEqual(
            "/custom/shm/droiddeck-flatpak-info/info-1-abcd",
            native_host_path(
                {"DDNATV_ROOT": "/data/rootfs", "DDNATV_BINDS": "/custom/shm:/dev/shm"},
                "/dev/shm/droiddeck-flatpak-info/info-1-abcd",
            ),
        )
        self.assertEqual(
            "/dev/shm/droiddeck-flatpak-info/info-1-abcd",
            native_host_path(
                {"DDNATV_ROOT": "/data/rootfs", "DDNATV_BINDS": "/dev/shm:/run/runtime"},
                "/dev/shm/droiddeck-flatpak-info/info-1-abcd",
            ),
        )

    def test_stale_dead_pid_file_still_referenced_by_surviving_child_is_preserved(self):
        folder = self.rt / "droiddeck-flatpak-info"
        folder.mkdir(mode=0o700)
        in_use = folder / "info-99999999-aabbccdd"
        unused = folder / "info-99999998-11223344"
        for f in (in_use, unused):
            f.write_bytes(INFO)
            old_time = time.time() - 7200
            os.utime(f, (old_time, old_time))

        child_env = dict(os.environ)
        child_env["DDNATV_BINDS"] = f"{in_use}:/.flatpak-info"
        child = subprocess.Popen(
            [sys.executable, "-c", "import sys, time; sys.stdout.write('ready\\n'); sys.stdout.flush(); time.sleep(30)"],
            env=child_env, stdout=subprocess.PIPE, text=True,
        )
        try:
            self.assertEqual("ready\n", child.stdout.readline())
            self.run_shim({
                "DDNATV_ROOT": "/data/rootfs",
                "XDG_RUNTIME_DIR": str(self.rt),
                "DDNATV_BINDS": f"{self.rt}:{self.rt}",
            })
            self.assertTrue(in_use.exists())
            self.assertFalse(unused.exists())
        finally:
            child.terminate()
            child.wait(timeout=10)
            if child.stdout:
                child.stdout.close()

        self.run_shim({
            "DDNATV_ROOT": "/data/rootfs",
            "XDG_RUNTIME_DIR": str(self.rt),
            "DDNATV_BINDS": f"{self.rt}:{self.rt}",
        })
        self.assertFalse(in_use.exists())


if __name__ == "__main__":
    unittest.main()
