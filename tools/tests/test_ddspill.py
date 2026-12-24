import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parents[1]
PRELOAD = TOOLS / "linuxfs/preload"
WRAPPED = "ptrace waitpid pread64 statvfs fallocate sync_file_range"


@unittest.skipUnless(platform.system() == "Linux" and platform.machine() in ("x86_64", "aarch64") and shutil.which("gcc"),
                     "needs gcc on 64-bit Linux")
class DdspillTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.dir = Path(tmp.name)
        include = ["-I", str(TOOLS / "snapshot"), "-I", str(PRELOAD)]
        subprocess.run(["gcc", "-shared", "-fPIC", "-O2", "-Wall", "-o", str(cls.dir / "libddsession.so"),
                        str(PRELOAD / "memspill.c"), "-ldl"], check=True)
        # The program also runs its own copy of the tool, whose calls below it plays or watches.
        subprocess.run(["gcc", "-O1", "-w", "-U_FORTIFY_SOURCE", "-pthread", *include,
                        *(f"-Wl,--wrap={name}" for name in WRAPPED.split()),
                        "-o", str(cls.dir / "steamwebhelper"), str(TOOLS / "tests/ddspill_harness.c"), "-ldl"], check=True)
        subprocess.run(["gcc", "-O2", "-Wall", "-Wextra", *include, "-o", str(cls.dir / "ddspill"),
                        str(TOOLS / "snapshot/ddspill.c")], check=True)

    def run_mode(self, mode, *args):
        files = Path(tempfile.mkdtemp(dir=self.dir))
        env = {**os.environ, "LD_PRELOAD": str(self.dir / "libddsession.so")}
        out = subprocess.run([str(self.dir / "steamwebhelper"), mode, *args, str(files)], env=env, capture_output=True, text=True,
                             timeout=120)
        self.assertEqual([], list(files.iterdir()), "a file was left behind")
        return out.returncode, out.stdout + out.stderr

    def check(self, mode):
        code, text = self.run_mode(mode)
        self.assertEqual(0, code, text)
        return text

    def test_runs_of_swapped_pages_are_found(self):
        self.check("find")

    def test_guard_pages_are_left_out(self):
        self.check("guards")

    def test_the_table_covers_old_and_new_runs(self):
        self.check("table")

    def test_swapped_memory_moves_and_a_discard_still_gives_zeroes(self):
        self.check("move")

    def test_a_second_run_keeps_what_the_first_moved(self):
        self.check("again")

    def test_moved_memory_that_cannot_be_read_during_a_second_run_stays_in_the_table(self):
        self.check("closed")

    def test_two_runs_that_do_not_fit_one_stop_get_two(self):
        self.check("budget")

    def test_what_was_moved_does_not_fill_the_page_cache(self):
        code, text = self.run_mode("cache")
        if code == 77:
            self.skipTest("the temporary directory is in memory")
        self.assertEqual(0, code, text)

    def test_what_changes_after_it_was_copied_stays(self):
        self.assertIn("1 used again meanwhile", self.check("changes"))

    def test_data_the_loader_wrote_to_is_moved_too(self):
        self.check("library")

    def test_a_process_the_kernel_writes_to_on_its_own_is_left_alone(self):
        code, text = self.run_mode("aio")
        if code == 77:
            self.skipTest("no asynchronous I/O here")
        self.assertEqual(0, code, text)

    def test_the_move_ends_when_storage_does_not_take_the_copy(self):
        self.assertIn("storage did not take all of it", self.check("unwritten"))

    def test_the_move_ends_when_the_session_asks(self):
        self.assertIn("stopped early", self.check("end"))

    def test_an_x86_client_is_left_alone(self):
        self.check("x86")

    def test_too_little_storage_changes_nothing(self):
        self.assertIn("not enough storage", self.check("storage"))
        self.assertIn("not enough storage", self.check("no-room"))

    def test_a_process_with_another_status_is_left_alone(self):
        self.check("status")

    def test_a_busy_process_is_tried_again(self):
        self.check("busy")
        self.check("busy-ends")

    def test_a_thread_inside_the_old_function_puts_the_move_off(self):
        self.check("inside")

    def test_the_page_the_kernel_writes_to_stays(self):
        self.check("rseq")

    def test_a_signal_for_the_first_thread_does_not_stop_the_move(self):
        self.check("signal")

    def test_a_thread_stopped_at_the_target_of_an_indirect_branch(self):
        self.check("branch")

    def test_signals_that_arrive_meanwhile_are_sent_again_once(self):
        self.check("signals")

    def test_a_signal_for_one_thread_reaches_that_thread(self):
        self.check("thread-signal")

    def test_the_tool_ends_when_the_process_is_killed_during_a_call(self):
        self.check("killed")

    @unittest.skipUnless(platform.machine() == "aarch64", "the tool changes arm64 registers")
    def test_calls_on_a_real_thread(self):
        for mode in ("real-signal", "real-overflow", "real-branch"):
            with self.subTest(mode):
                code, text = self.run_mode(mode)
                self.assertIn(code, (0, 77), text)

    @unittest.skipUnless(platform.machine() == "aarch64", "the tool changes arm64 registers")
    def test_the_tool_moves_the_memory_of_a_running_process(self):
        code, text = self.run_mode("whole", str(self.dir / "ddspill"))
        if code == 77:
            self.skipTest("nothing went to swap")
        self.assertEqual(0, code, text)


if __name__ == "__main__":
    unittest.main()
