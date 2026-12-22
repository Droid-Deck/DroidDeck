import mmap
import os
import pathlib
import signal
import struct
import subprocess
import tempfile
import time
import unittest


MAGIC = 0x44445744
VERSION = 1
MAX_WORKERS = 128
MAX_EXTRA = 64
TOTAL_SLOTS = MAX_WORKERS + MAX_EXTRA
HEADER_FMT = "<IIiIQI" + "I"
SLOT_FMT = "<QiI"
HEADER_BYTES = struct.calcsize(HEADER_FMT)
SLOT_BYTES = struct.calcsize(SLOT_FMT)
TABLE_BYTES = HEADER_BYTES + TOTAL_SLOTS * SLOT_BYTES


def read_start_ticks(pid: int) -> int:
    stat = pathlib.Path(f"/proc/{pid}/stat").read_text()
    tail = stat[stat.rindex(")") + 2 :].split()
    return int(tail[19])


def wait_exited(pid: int, timeout: float = 3.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            got, _ = os.waitpid(pid, os.WNOHANG)
            if got == pid:
                return True
        except ChildProcessError:
            try:
                os.kill(pid, 0)
            except ProcessLookupError:
                return True
        time.sleep(0.02)
    return False


def make_table(path: pathlib.Path, host_pid: int, host_uid: int, host_start: int):
    with open(path, "wb") as f:
        f.write(b"\x00" * TABLE_BYTES)
    f = open(path, "r+b")
    mm = mmap.mmap(f.fileno(), TABLE_BYTES)
    struct.pack_into(HEADER_FMT, mm, 0, MAGIC, VERSION, host_pid, host_uid, host_start, TOTAL_SLOTS, 0)
    return f, mm


def set_slot(mm: mmap.mmap, index: int, pid: int, start_ticks: int):
    off = HEADER_BYTES + index * SLOT_BYTES
    struct.pack_into("<i", mm, off + 8, 0)
    struct.pack_into("<Q", mm, off, start_ticks)
    struct.pack_into("<i", mm, off + 8, pid)


def write_fake_proc(root: pathlib.Path, pid: int, comm: str, state: str, ppid: int, start_ticks: int, cgroup: str):
    pdir = root / str(pid)
    pdir.mkdir(parents=True, exist_ok=True)
    fields = [state, str(ppid)] + ["0"] * 17 + [str(start_ticks)]
    (pdir / "stat").write_text(f"{pid} ({comm}) " + " ".join(fields) + "\n")
    (pdir / "cgroup").write_text(cgroup)


class HostWatchdogTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls._tmpdir = tempfile.TemporaryDirectory()
        cls.binary = pathlib.Path(cls._tmpdir.name) / "ddwatchdog"
        src = pathlib.Path("app/src/main/cpp/watchdog/ddwatchdog.c")
        subprocess.run(
            ["cc", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror", str(src), "-o", str(cls.binary)],
            check=True,
        )

    @classmethod
    def tearDownClass(cls):
        cls._tmpdir.cleanup()

    def _spawn_sleeper(self, new_session: bool = True):
        return subprocess.Popen(
            ["python3", "-c", "import time; time.sleep(60)"],
            start_new_session=new_session,
        )

    def _spawn_parent_with_child(self):
        script = (
            "import os, subprocess, sys, time\n"
            "child = subprocess.Popen([sys.executable, '-c', 'import time; time.sleep(60)'])\n"
            "print(child.pid, flush=True)\n"
            "time.sleep(60)\n"
        )
        proc = subprocess.Popen(
            ["python3", "-c", script],
            stdout=subprocess.PIPE,
            text=True,
            start_new_session=True,
        )
        child_pid = int(proc.stdout.readline().strip())
        proc.stdout.close()
        return proc, child_pid

    def test_clean_quit_leaves_workers_alive(self):
        with tempfile.TemporaryDirectory() as folder:
            table = pathlib.Path(folder) / "watchdog.bin"
            f, mm = make_table(table, host_pid=999999, host_uid=os.getuid(), host_start=1)
            worker, child_pid = self._spawn_parent_with_child()
            try:
                set_slot(mm, 0, worker.pid, read_start_ticks(worker.pid))
                wd = subprocess.Popen(
                    [str(self.binary), "--table", str(table)],
                    stdin=subprocess.PIPE,
                )
                time.sleep(0.1)
                self.assertEqual(os.getsid(wd.pid), wd.pid)
                wd.stdin.write(b"Q")
                wd.stdin.flush()
                wd.stdin.close()
                self.assertEqual(0, wd.wait(timeout=3))
                self.assertIsNone(worker.poll())
                os.kill(child_pid, 0)
            finally:
                for p in (child_pid, worker.pid):
                    try:
                        os.kill(p, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                worker.wait(timeout=3)
                mm.close()
                f.close()

    def test_pipe_eof_kills_dynamic_workers_children_and_stopped_processes_only(self):
        with tempfile.TemporaryDirectory() as folder:
            table = pathlib.Path(folder) / "watchdog.bin"
            f, mm = make_table(table, host_pid=999999, host_uid=os.getuid(), host_start=1)
            worker_a, child_a = self._spawn_parent_with_child()
            worker_stopped = self._spawn_sleeper(new_session=True)
            worker_cleared = self._spawn_sleeper(new_session=True)
            worker_reused_guard = self._spawn_sleeper(new_session=True)
            unrelated = self._spawn_sleeper(new_session=True)
            worker_dynamic = None
            try:
                set_slot(mm, 0, worker_a.pid, read_start_ticks(worker_a.pid))
                set_slot(mm, 1, worker_stopped.pid, read_start_ticks(worker_stopped.pid))
                set_slot(mm, 2, worker_cleared.pid, read_start_ticks(worker_cleared.pid))
                set_slot(mm, 3, worker_reused_guard.pid, read_start_ticks(worker_reused_guard.pid) + 9999)
                os.kill(worker_stopped.pid, signal.SIGSTOP)

                wd = subprocess.Popen(
                    [str(self.binary), "--table", str(table)],
                    stdin=subprocess.PIPE,
                )
                time.sleep(0.1)

                # Register a worker after the watchdog is already blocked in poll(), and clear slot 2.
                worker_dynamic = self._spawn_sleeper(new_session=True)
                set_slot(mm, 4, worker_dynamic.pid, read_start_ticks(worker_dynamic.pid))
                set_slot(mm, 2, 0, 0)

                # Simulate abrupt host process death by closing the pipe without 'Q'.
                wd.stdin.close()
                self.assertEqual(0, wd.wait(timeout=5))

                self.assertTrue(wait_exited(worker_a.pid), "worker_a should be killed")
                self.assertTrue(wait_exited(child_a), "descendant of worker_a should be killed")
                self.assertTrue(wait_exited(worker_stopped.pid), "SIGSTOP-frozen worker should be killed")
                self.assertTrue(wait_exited(worker_dynamic.pid), "dynamically registered worker should be killed")

                self.assertIsNone(worker_cleared.poll(), "cleared slot must not be killed")
                self.assertIsNone(worker_reused_guard.poll(), "mismatched start_ticks must not be killed")
                self.assertIsNone(unrelated.poll(), "unrelated process must not be killed")
            finally:
                for proc in (worker_a, worker_stopped, worker_cleared, worker_reused_guard, unrelated, worker_dynamic):
                    if proc is not None:
                        try:
                            os.kill(proc.pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                        proc.wait(timeout=3)
                try:
                    os.kill(child_a, signal.SIGKILL)
                except ProcessLookupError:
                    pass
                mm.close()
                f.close()

    def test_synthetic_proc_cgroups_daemons_and_pid_reuse(self):
        with tempfile.TemporaryDirectory() as folder:
            root = pathlib.Path(folder)
            proc_root = root / "proc"
            proc_root.mkdir()
            table = root / "watchdog.bin"

            uid = 10148
            # Dead main app pid=1000 (start=100)
            f, mm = make_table(table, host_pid=1000, host_uid=uid, host_start=100)
            try:
                # Worker 2000 (live, start=200), worker 3000 (dead, start=300), worker 4000 (PID reused, old start=400),
                # worker 5000 (unknown start=0, PID reused by live process), worker 6000 (unknown start=0, dead)
                set_slot(mm, 0, 2000, 200)
                set_slot(mm, 1, 3000, 300)
                set_slot(mm, 2, 4000, 400)
                set_slot(mm, 3, 5000, 0)
                set_slot(mm, 4, 6000, 0)

                # Surviving double-forked child of dead host app (cgroup v2)
                write_fake_proc(proc_root, 1050, "proot-orphan", "S", 1, 150, f"0::/uid_{uid}/pid_1000\n")
                # Live worker 2000 + double-forked wineserver daemon in same cgroup (OEM prefix) + zombie
                write_fake_proc(proc_root, 2000, "wineserver", "S", 1, 200, f"0::/apps/uid_{uid}/pid_2000\n")
                write_fake_proc(proc_root, 2050, "wine (daemon)", "S", 1, 220, f"0::/apps/uid_{uid}/pid_2000/sub\n")
                write_fake_proc(proc_root, 2099, "zombie", "Z", 2000, 230, f"0::/apps/uid_{uid}/pid_2000\n")
                # Dead worker 3000 left orphan in cgroup v1
                write_fake_proc(proc_root, 3050, "audio-relay", "S", 1, 350, f"4:cpuacct:/uid_{uid}/pid_3000\n")
                # Reused PID 4000 (new start=900) + its new child 4060 (start=950) vs pre-reuse orphan 4050 (start=450)
                write_fake_proc(proc_root, 4000, "reused-app", "S", 1, 900, f"0::/uid_{uid}/pid_4000\n")
                write_fake_proc(proc_root, 4060, "reused-child", "S", 4000, 950, f"0::/uid_{uid}/pid_4000\n")
                write_fake_proc(proc_root, 4050, "old-orphan", "S", 1, 450, f"0::/uid_{uid}/pid_4000\n")
                # Unknown-start worker 5000: live process at 5000 must not be killed by PID alone, only pre-reuse orphan 5050
                write_fake_proc(proc_root, 5000, "unrelated-5000", "S", 1, 900, f"0::/uid_{uid}/pid_5000\n")
                write_fake_proc(proc_root, 5060, "unrelated-child", "S", 5000, 950, f"0::/uid_{uid}/pid_5000\n")
                write_fake_proc(proc_root, 5050, "old-5000-orphan", "S", 1, 250, f"0::/uid_{uid}/pid_5000\n")
                # Unknown-start dead worker 6000: orphan after host_start killed, process predating host_start spared
                write_fake_proc(proc_root, 6050, "dead-6000-orphan", "S", 1, 250, f"0::/uid_{uid}/pid_6000\n")
                write_fake_proc(proc_root, 6040, "pre-host-proc", "S", 1, 50, f"0::/uid_{uid}/pid_6000\n")
                # Unrelated processes: newly restarted DroidDeck main app & different UID
                write_fake_proc(proc_root, 9000, "new-droiddeck", "S", 1, 1000, f"0::/uid_{uid}/pid_9000\n")
                write_fake_proc(proc_root, 9100, "other-uid", "S", 1, 250, "0::/uid_10149/pid_2000\n")

                res = subprocess.run(
                    [str(self.binary), "--table", str(table), "--proc", str(proc_root), "--dry-run"],
                    input=b"",
                    capture_output=True,
                    check=True,
                    timeout=5,
                )
                killed = {int(line) for line in res.stdout.decode().splitlines() if line.strip()}
                self.assertEqual({1050, 2000, 2050, 3050, 4050, 5050, 6050}, killed)
            finally:
                mm.close()
                f.close()


if __name__ == "__main__":
    unittest.main()
