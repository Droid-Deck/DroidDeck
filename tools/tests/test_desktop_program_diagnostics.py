import contextlib
import errno
import io
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tempfile
import time
import types
import unittest
from unittest import mock


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
DEBUG = runpy.run_path(str(BIN / "droiddeck-game-debug"))


class LogOs:
    def __init__(self, **calls):
        self.__dict__.update(calls)

    def __getattr__(self, name):
        return getattr(os, name)


class ProtonLogCapTest(unittest.TestCase):
    def test_only_an_enabled_proton_log_is_watched(self):
        self.assertEqual(DEBUG["proton_log_paths"]({"PROTON_LOG": "0", "SteamGameId": "1"}), [])
        self.assertEqual(DEBUG["proton_log_paths"]({"SteamGameId": "1"}), [])
        self.assertEqual(DEBUG["proton_log_paths"]({"PROTON_LOG": "1", "PROTON_LOG_DIR": "/logs", "SteamGameId": "584400"}),
                         ["/logs/steam-584400.log", "/logs/steam-proton.log"])
        self.assertEqual(DEBUG["proton_log_paths"]({"PROTON_LOG": "+seh", "HOME": "/root"}), ["/root/steam-proton.log"])

    def test_the_watcher_outlives_nothing_but_the_launcher(self):
        calls = []
        DEBUG["cap_proton_log"]({"PROTON_LOG": "1", "PROTON_LOG_DIR": "/logs", "SteamGameId": "7"}, pid=42,
                                popen=lambda argv, **kw: calls.append((argv, kw)))
        argv, kw = calls[0]
        self.assertEqual(argv[3:], ["42", str(DEBUG["PROTON_LOG_CAP"]), str(DEBUG["PROTON_LOG_CHECK_S"]),
                                    "/logs/steam-7.log", "/logs/steam-proton.log"])
        self.assertTrue(kw["start_new_session"])
        self.assertIsNone(DEBUG["cap_proton_log"]({"PROTON_LOG": "0"}, popen=lambda *a, **k: self.fail("spawned")))

    MARKER = b"\n<Proton log cut while the game ran: start and latest output retained>\n"

    def watch(self, folder, game, limit, seconds=3):
        launcher = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(%d)" % seconds])
        watcher = DEBUG["cap_proton_log"]({"PROTON_LOG": "1", "PROTON_LOG_DIR": folder, "SteamGameId": game},
                                          pid=launcher.pid, limit=limit, every=0.05)
        self.addCleanup(watcher.wait, timeout=10)
        self.addCleanup(launcher.wait)
        return launcher

    def wait_for(self, log, condition):
        deadline = time.monotonic() + 5
        while not condition(log.read_bytes()) and time.monotonic() < deadline:
            time.sleep(0.02)
        return log.read_bytes()

    @staticmethod
    def lines(first, count):
        return b"".join(b"line %06d\n" % number for number in range(first, first + count))

    def test_a_flooding_log_keeps_its_start_and_newest_lines_and_appends_continue(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-9.log"
            with open(log, "ab") as proton:
                proton.write(b"Proton: header\n" + self.lines(0, 25_000) + b"err: the last line before the exit\n")
                proton.flush()
                self.watch(folder, "9", limit=4000)
                kept = self.wait_for(log, lambda data: len(data) <= 4000)
                self.assertLessEqual(len(kept), 4000)
                self.assertEqual(kept.count(self.MARKER), 1)
                head, tail = kept.split(self.MARKER)
                self.assertEqual(head, b"Proton: header\n" + self.lines(0, (len(head) - 15) // 12))
                self.assertGreater(len(head), 900)
                self.assertTrue(tail.endswith(b"line 024999\nerr: the last line before the exit\n"))
                self.assertTrue(tail.startswith(b"line "))
                self.assertGreater(len(tail), 500)
                proton.write(b"after the cut\n")
                proton.flush()
            self.assertEqual(log.read_bytes(), kept + b"after the cut\n")

    def test_later_cuts_keep_the_same_start_and_move_the_tail_forward(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-5.log"
            with open(log, "ab") as proton:
                proton.write(b"Proton: header\n" + self.lines(0, 10_000))
                proton.flush()
                self.watch(folder, "5", limit=4000)
                first = self.wait_for(log, lambda data: len(data) <= 4000)
                head = first.split(self.MARKER)[0]
                proton.write(self.lines(50_000, 10_000) + b"newest\n")
                proton.flush()
                second = self.wait_for(log, lambda data: len(data) <= 4000 and data.endswith(b"newest\n"))
            self.assertLessEqual(len(second), 4000)
            self.assertEqual(second.count(self.MARKER), 1)
            self.assertEqual(second.split(self.MARKER)[0], head)
            tail = second.split(self.MARKER)[1]
            self.assertTrue(tail.endswith(b"line 059999\nnewest\n"))
            self.assertNotIn(b"line 009999\n", tail)

    def test_a_log_within_the_limit_is_left_as_written(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-4.log"
            written = b"Proton: header\n" + self.lines(0, 300)
            log.write_bytes(written)
            launcher = self.watch(folder, "4", limit=4000, seconds=1)
            launcher.wait()
            self.assertEqual(log.read_bytes(), written)

    @staticmethod
    def watch_scope(limit, os_module=os):
        scope = {}
        with mock.patch.object(sys, "argv", ["-c", "0", str(limit), "1"]):
            exec(DEBUG["CAP_WATCH"], scope)
        scope["os"] = os_module
        return scope

    @classmethod
    def compactor(cls, limit, os_module=os, collapse=None):
        scope = cls.watch_scope(limit, os_module)
        scope["collapse"] = collapse
        return scope["compact"]

    def kernel_collapse(self, folder):
        collapse = self.watch_scope(1)["collapse"]
        block = os.statvfs(folder).f_bsize
        probe = Path(folder) / "probe"
        probe.write_bytes(b"x" * 3 * block)
        try:
            with open(probe, "r+b") as handle:
                collapse(handle.fileno(), block, block)
        except (OSError, TypeError):
            self.skipTest("the test filesystem cannot collapse file ranges")
        finally:
            probe.unlink()
        return collapse, block

    def split_cut(self, kept):
        self.assertEqual(kept.count(self.MARKER[:-1]), 1)
        head, rest = kept.split(self.MARKER[:-1])
        padding, tail = rest.split(b"\n", 1)
        self.assertEqual(padding.strip(b" "), b"")
        return head, padding, tail

    def test_a_collapsed_cut_never_truncates_and_keeps_output_written_during_it(self):
        with tempfile.TemporaryDirectory() as folder:
            kernel, block = self.kernel_collapse(folder)
            log = Path(folder) / "steam-1.log"
            start = b"Proton: header\n" + self.lines(0, 30_000)
            log.write_bytes(start)
            late = []

            def collapse(fd, offset, length):
                late.append(b"err: written while the range collapsed %d\n" % len(late))
                with open(log, "ab") as proton:
                    proton.write(late[-1])
                kernel(fd, offset, length)

            limit = 64 * 1024
            compact = self.compactor(limit, LogOs(ftruncate=lambda fd, size: self.fail("truncated")), collapse)
            compact(str(log))
            first = log.read_bytes()
            head, padding, tail = self.split_cut(first)
            self.assertLessEqual(len(first), limit)
            self.assertEqual((len(head) + len(self.MARKER) - 1 + len(padding)) % block, 0)
            self.assertEqual(head, b"Proton: header\n" + self.lines(0, (len(head) - 15) // 12))
            self.assertGreater(len(head), limit // 4 - 100)
            self.assertTrue(tail.startswith(b"line "))
            self.assertTrue(tail.endswith(b"line 029999\n" + late[0]))
            self.assertTrue((start + late[0]).endswith(tail))
            self.assertGreater(len(tail), limit // 4 - 100)

            more = self.lines(100_000, 20_000) + b"newest\n"
            with open(log, "ab") as proton:
                proton.write(more)
            compact(str(log))
            second = log.read_bytes()
            self.assertLessEqual(len(second), limit)
            self.assertEqual(self.split_cut(second)[0], head)
            self.assertTrue(self.split_cut(second)[2].endswith(b"line 119999\nnewest\n" + late[1]))
            self.assertEqual(len(late), 2)

    def test_a_filesystem_without_range_collapse_falls_back_to_copying(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-1.log"
            start = b"Proton: header\n" + self.lines(0, 30_000) + b"err: the last line before the exit\n"
            log.write_bytes(start)
            refused = []

            def collapse(fd, offset, length):
                refused.append(offset)
                raise OSError(errno.EOPNOTSUPP, os.strerror(errno.EOPNOTSUPP))

            limit = 64 * 1024
            fixed = LogOs(fstatvfs=lambda fd: types.SimpleNamespace(f_bsize=4096))
            self.compactor(limit, fixed, collapse)(str(log))
            kept = log.read_bytes()
            head, padding, tail = self.split_cut(kept)
            self.assertEqual(len(refused), 1)
            self.assertLessEqual(len(kept), limit)
            self.assertTrue(start.startswith(head))
            self.assertTrue(tail.startswith(b"line "))
            self.assertTrue(tail.endswith(b"line 029999\nerr: the last line before the exit\n"))
            self.assertTrue(start.endswith(tail))

    def test_limits_too_small_for_a_block_are_cut_without_padding(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-1.log"
            log.write_bytes(b"Proton: header\n" + self.lines(0, 30_000))
            fixed = LogOs(fstatvfs=lambda fd: types.SimpleNamespace(f_bsize=4096))
            self.compactor(4000, fixed, lambda fd, offset, length: self.fail("collapsed"))(str(log))
            kept = log.read_bytes()
            self.assertLessEqual(len(kept), 4000)
            self.assertEqual(kept.count(self.MARKER), 1)

    def test_limits_too_small_for_the_marker_never_copy_past_the_end(self):
        with tempfile.TemporaryDirectory() as folder:
            writes = []

            def pwrite(fd, data, offset):
                writes.append(offset)
                if len(writes) > 100:
                    self.fail("the cut kept copying its own output")
                return os.pwrite(fd, data, offset)

            short, long = Path(folder) / "steam-1.log", Path(folder) / "steam-2.log"
            short.write_bytes(b"x" * 20)
            written = b"Proton: header\n" + self.lines(0, 1000) + b"err: the last line before the exit\n"
            long.write_bytes(written)
            compact = self.compactor(10, LogOs(pwrite=pwrite))
            compact(str(short))
            compact(str(long))
            self.assertEqual(short.read_bytes(), b"x" * 20)
            kept = long.read_bytes()
            self.assertLessEqual(len(kept), 4 * len(self.MARKER))
            self.assertEqual(kept.count(self.MARKER), 1)
            head, tail = kept.split(self.MARKER)
            self.assertTrue(written.startswith(head))
            self.assertTrue(tail.endswith(b"err: the last line before the exit\n"))
            self.assertTrue(written.endswith(tail))

    def test_output_appended_while_a_cut_copies_is_kept(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-1.log"
            start = b"Proton: header\n" + self.lines(0, 1000)
            log.write_bytes(start)
            appends = [self.lines(100_000 + 3 * number, 3) for number in range(20)]
            pending = list(appends)

            def fstat(fd):
                if pending:
                    with open(log, "ab") as proton:
                        proton.write(pending.pop(0))
                return os.fstat(fd)

            self.compactor(4000, LogOs(fstat=fstat))(str(log))
            kept = log.read_bytes()
            self.assertEqual(pending, [])
            self.assertEqual(kept.count(self.MARKER), 1)
            head, tail = kept.split(self.MARKER)
            self.assertTrue(start.startswith(head))
            self.assertTrue((start + b"".join(appends)).endswith(tail))
            self.assertTrue(tail.endswith(b"".join(appends)))

    def test_short_writes_still_copy_the_whole_tail(self):
        with tempfile.TemporaryDirectory() as folder:
            written = b"Proton: header\n" + self.lines(0, 1000) + b"err: the last line before the exit\n"
            whole, short = Path(folder) / "steam-1.log", Path(folder) / "steam-2.log"
            whole.write_bytes(written)
            short.write_bytes(written)
            self.compactor(4000)(str(whole))
            self.compactor(4000, LogOs(pwrite=lambda fd, data, offset: os.pwrite(fd, data[:5], offset)))(str(short))
            self.assertLess(len(whole.read_bytes()), 4000)
            self.assertEqual(short.read_bytes(), whole.read_bytes())

    def test_a_failed_write_leaves_the_log_uncut(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-1.log"
            written = b"Proton: header\n" + self.lines(0, 1000)
            log.write_bytes(written)
            with self.assertRaises(OSError):
                self.compactor(4000, LogOs(pwrite=lambda fd, data, offset: 0))(str(log))
            self.assertEqual(log.read_bytes(), written)

    def test_cuts_fall_on_line_ends_past_lines_longer_than_a_read(self):
        with tempfile.TemporaryDirectory() as folder:
            log = Path(folder) / "steam-1.log"
            mib = 1 << 20
            log.write_bytes(b"Proton: header\n" + b"y" * (3 * mib) + b"\n" + b"z" * (3 * mib) + b"\n"
                            + b"w" * (3 * mib) + b"\nerr: the last line before the exit\n")
            self.compactor(8 * mib)(str(log))
            self.assertEqual(log.read_bytes(),
                             b"Proton: header\n" + self.MARKER + b"err: the last line before the exit\n")

    def test_symlinks_are_left_alone(self):
        with tempfile.TemporaryDirectory() as folder:
            target = Path(folder) / "other"
            target.write_bytes(b"y" * 5000)
            (Path(folder) / "steam-3.log").symlink_to(target)
            launcher = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(0.5)"])
            watcher = DEBUG["cap_proton_log"]({"PROTON_LOG": "1", "PROTON_LOG_DIR": folder, "SteamGameId": "3"},
                                              pid=launcher.pid, limit=10, every=0.1)
            launcher.wait()
            watcher.wait(timeout=5)
            self.assertEqual(target.stat().st_size, 5000)


class DesktopProgramDiagnosticsTest(unittest.TestCase):
    def launch(self, folder, desktop=True, **settings):
        env = dict(os.environ, DD_DEBUG_DIR=folder, WINEDEBUG="-all", PROTON_LOG="0")
        env.pop("DROIDDECK_DESKTOP_PROGRAM", None)
        if desktop:
            env["DROIDDECK_DESKTOP_PROGRAM"] = "managed.exe"
        env.update(settings)
        child = "import os,sys; print(os.environ['WINEDEBUG']); sys.stderr.write('err:mscoree:CLRRuntimeInfo_GetRuntimeHost Wine Mono is not installed\\n'); sys.exit(7)"
        wrapper = "import runpy,sys; g=runpy.run_path(sys.argv[1]); sys.exit(g['start']([sys.executable,'-c',sys.argv[2]],dict(__import__('os').environ),None))"
        return subprocess.run([sys.executable, "-c", wrapper, str(BIN / "droiddeck-game-env"), child],
                              env=env, capture_output=True, text=True, timeout=15)

    def test_desktop_failure_keeps_reason_and_exit_status(self):
        with tempfile.TemporaryDirectory() as folder:
            result = self.launch(folder)
            self.assertEqual(result.returncode, 7)
            self.assertEqual(result.stdout.strip(), "-all,err+all,+mscoree,+loaddll")
            logs = list(Path(folder).glob("desktop-program-*.log"))
            self.assertEqual(len(logs), 1)
            self.assertIn("Wine Mono is not installed", logs[0].read_text())
            self.assertIn("Wine Mono is not installed", result.stderr)
            self.assertIn("exited with status 7", result.stderr)

    def test_games_and_explicit_debug_settings_stay_unchanged(self):
        with tempfile.TemporaryDirectory() as folder:
            ordinary = self.launch(folder, desktop=False)
            self.assertEqual(ordinary.stdout.strip(), "-all")
            self.assertEqual(list(Path(folder).glob("*.log")), [])
            opted_in = self.launch(folder, PROTON_LOG="1", WINEDEBUG="+relay")
            self.assertEqual(opted_in.stdout.strip(), "+relay")
            self.assertEqual(list(Path(folder).glob("*.log")), [])
            explicit = self.launch(folder, WINEDEBUG="-all,err+module")
            self.assertEqual(explicit.stdout.strip(), "-all,err+module")

    def test_unavailable_log_directory_does_not_stop_program(self):
        with tempfile.TemporaryDirectory() as folder:
            result = self.launch(str(Path(folder) / "missing"))
            self.assertEqual(result.returncode, 7)
            self.assertEqual(result.stdout.strip(), "-all")
            self.assertIn("diagnostics unavailable", result.stderr)

    def test_capped_log_drains_after_limit_and_preserves_following_output(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "program.log"
            output, thread = DEBUG["capped_log"](str(path), 1024)
            try:
                child = subprocess.Popen([sys.executable, "-c",
                    "import os; os.write(2,b'x'*2097152); print('completed')"],
                    stderr=output, stdout=subprocess.PIPE, text=True)
                stdout, _ = child.communicate(timeout=10)
                self.assertEqual(child.returncode, 0)
                self.assertEqual(stdout.strip(), "completed")
            finally:
                os.close(output)
                thread.join(timeout=2)
            self.assertFalse(thread.is_alive())
            self.assertEqual(path.read_bytes(), b"x" * 1024)

    def test_capped_log_continues_mirroring_after_file_limit_and_survives_mirror_errors(self):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "mirrored.log"
            mirrored = io.StringIO()
            with contextlib.redirect_stderr(mirrored):
                output, thread = DEBUG["capped_log"](str(path), 4, mirror=True)
                try:
                    os.write(output, b"abcdef")
                finally:
                    os.close(output)
                    thread.join(timeout=2)
            self.assertEqual(path.read_bytes(), b"abcd")
            self.assertEqual(mirrored.getvalue(), "abcdef")

    def test_desktop_logs_have_unique_names_and_a_hard_byte_limit(self):
        with tempfile.TemporaryDirectory() as folder, contextlib.redirect_stderr(io.StringIO()):
            env = {"DROIDDECK_DESKTOP_PROGRAM": "managed.exe", "DD_DEBUG_DIR": folder}
            for _ in range(2):
                with DEBUG["desktop_program_logs"](env) as (launch_env, output):
                    self.assertNotIn("DROIDDECK_DESKTOP_PROGRAM", launch_env)
                    child = subprocess.Popen([sys.executable, "-c", "import os; os.write(2,b'x'*2097152)"], stderr=output)
                    self.assertEqual(child.wait(timeout=10), 0)
            logs = list(Path(folder).glob("desktop-program-*.log"))
            self.assertEqual(len(logs), 2)
            self.assertTrue(all(path.stat().st_size == 1048576 for path in logs))

    def test_broken_stderr_does_not_abort_launch_or_replace_exit_status(self):
        class BrokenStderr:
            def write(self, data):
                raise BrokenPipeError("closed")

            def flush(self):
                raise BrokenPipeError("closed")

        game_env = runpy.run_path(str(BIN / "droiddeck-game-env"))
        with tempfile.TemporaryDirectory() as folder:
            env = dict(os.environ, DD_DEBUG_DIR=folder, WINEDEBUG="-all", PROTON_LOG="0",
                       DROIDDECK_DESKTOP_PROGRAM="managed.exe")
            with contextlib.redirect_stderr(BrokenStderr()):
                code = game_env["start"](
                    [sys.executable, "-c", "import sys; sys.stderr.write('err:child_line\\n'); sys.exit(7)"],
                    env,
                    None,
                )
            self.assertEqual(code, 7)
            logs = list(Path(folder).glob("desktop-program-*.log"))
            self.assertEqual(len(logs), 1)
            self.assertIn("err:child_line", logs[0].read_text())
