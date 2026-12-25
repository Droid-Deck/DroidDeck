import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parents[1]
PRELOAD = TOOLS / "linuxfs/preload"
WRAPPED = "pread64 statvfs fallocate sync_file_range fopen write pwrite64"

RESTORED = r"""
#include "zram.c"

int main(void) {
    memset(zr_maps, 0x5a, sizeof(zr_maps));
    dd_zram_restored();
    for (size_t i = 0; i < sizeof(zr_maps); i++)
        if (zr_maps[i] != 0x5a) return 1;
    return 0;
}
"""


@unittest.skipUnless(platform.system() == "Linux" and platform.machine() in ("x86_64", "aarch64") and shutil.which("gcc"),
                     "needs gcc on 64-bit Linux")
class DdspillTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(tmp.cleanup)
        cls.dir = Path(tmp.name)
        include = ["-I", str(TOOLS / "snapshot"), "-I", str(PRELOAD)]
        # On a busy machine the time limits would end a move that is fine.
        limits = ["-DDD_MOVE_HOLD_MS=3000", "-DLONGEST_WAIT=3000"]
        subprocess.run(["gcc", "-shared", "-fPIC", "-O2", "-Wall", *limits, "-o", str(cls.dir / "libddsession.so"),
                        "-pthread", str(PRELOAD / "memspill.c"), str(PRELOAD / "zram.c"), str(PRELOAD / "vmwrite.c"), "-ldl"], check=True)
        # The program also runs its own copy of the tool, whose calls below it changes.
        subprocess.run(["gcc", "-O1", "-w", "-U_FORTIFY_SOURCE", "-pthread", *limits, *include,
                        *(f"-Wl,--wrap={name}" for name in WRAPPED.split()),
                        "-o", str(cls.dir / "steamwebhelper"), str(TOOLS / "tests/ddspill_harness.c"), "-ldl"], check=True)
        subprocess.run(["gcc", "-O2", "-Wall", "-Wextra", *limits, *include, "-o", str(cls.dir / "ddspill"),
                        str(TOOLS / "snapshot/ddspill.c")], check=True)

    def run_mode(self, mode, *args, name="steamwebhelper", **more):
        files = Path(tempfile.mkdtemp(prefix="with space ", dir=self.dir))
        # The library takes requests only where the session has its control file.
        root = Path(tempfile.mkdtemp(dir=self.dir))
        (root / "tmp").mkdir()
        (root / "tmp/.dd-zram").write_text("2 0\n")
        (root / "tmp/.dd-zram.move").touch()
        env = {**os.environ, "LD_PRELOAD": str(self.dir / "libddsession.so"), "DDNATV_ROOT": str(root), **more}
        program = self.dir / name
        if not program.exists():
            shutil.copy(self.dir / "steamwebhelper", program)
        out = subprocess.run([str(program), mode, *args, str(files)], env=env, capture_output=True, text=True,
                             timeout=120)
        self.assertEqual([], list(files.iterdir()), "a file was left behind")
        return out.returncode, out.stdout + out.stderr

    def check_loaded(self, mode, how):
        code, text = self.run_mode(mode, LOADED=how)
        if code == 77:
            self.skipTest("no seccomp filter here")
        self.assertEqual(0, code, text)

    def check(self, mode, **more):
        code, text = self.run_mode(mode, **more)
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

    def test_a_write_that_cannot_take_the_lock_is_refused(self):
        self.check("refused")

    def test_memory_of_a_file_is_left_where_it_is(self):
        self.check("library")

    def test_a_program_with_one_thread(self):
        for mode in ("move", "again", "sleep", "signals", "silent", "tool-killed", "mover-killed"):
            with self.subTest(mode):
                self.check(mode, name="python3", LONE="1")

    def test_the_other_programs_of_the_session(self):
        for name in ("steam", "wine", "wine-preloader", "crashpad_handler"):
            with self.subTest(name):
                self.check("move", name=name)

    def test_a_program_others_wait_for_is_left_alone_when_its_stops_take_long(self):
        self.assertIn(" over 1e+03 ms", self.check("limit", LIMIT="1000"))
        self.assertIn("its stops take too long", self.check("limit", LIMIT="0.001"))

    def test_the_stop_that_arms_the_mover_says_how_long_it_lasted(self):
        self.check("armstop")

    def test_stops_a_little_over_the_limit_do_not_end_a_move(self):
        self.assertNotIn(" 0 over 50 ms", self.check("limit", LIMIT="50", SLOW="70"))

    def test_what_another_process_writes_during_a_move_is_not_lost(self):
        self.assertIn(" 0 of them lost", self.check("foreign"))

    def test_a_program_started_in_a_loaded_session(self):
        for mode in ("move", "again", "signals"):
            with self.subTest(mode):
                self.check_loaded(mode, "start")

    def test_a_program_that_was_loaded_from_a_save(self):
        for mode in ("move", "again", "signals"):
            with self.subTest(mode):
                self.check_loaded(mode, "restored")

    def test_a_restore_counts_the_filters_after_it_set_the_clock(self):
        source = (TOOLS / "snapshot/ddsnap.c").read_text()
        wake = source[source.index("static void wake_program("):source.index("static void restore_zombie(")]
        self.assertLess(wake.index("p->shift_addr)("), wake.index("p->arm_addr[a];"))
        arm = (PRELOAD / "pidmap.c").read_text().split("int dd_pidmap_arm(int fd) {")[1].split("\n}")[0]
        self.assertIn("dd_zram_restored()", arm)

    def test_a_restore_leaves_the_buffer_of_a_stopped_thread_alone(self):
        binary = self.dir / "restored-buffer"
        subprocess.run(["gcc", "-O2", "-w", "-pthread", "-I", str(PRELOAD), "-x", "c", "-", "-x", "none",
                        str(PRELOAD / "memspill.c"), "-o", str(binary), "-ldl"], input=RESTORED, text=True, check=True)
        self.assertEqual(0, subprocess.run([str(binary)], timeout=10).returncode)

    def test_a_stop_the_mover_ended_is_not_counted_until_the_tool_goes_on(self):
        self.assertLess(float(self.check("late").split("longest ")[1].split(" ms")[0]), 4000)

    def test_a_tool_that_falls_behind_writes_over_nothing(self):
        self.check("late")

    def test_a_new_table_is_in_use_before_the_old_one_and_its_list_go(self):
        self.check("publish")

    def test_moved_memory_that_cannot_be_read_during_a_second_run_stays_in_the_table(self):
        self.check("closed")

    def test_what_was_moved_does_not_fill_the_page_cache(self):
        code, text = self.run_mode("cache")
        if code == 77:
            self.skipTest("the temporary directory is in memory")
        self.assertEqual(0, code, text)

    def test_the_move_ends_when_storage_does_not_take_the_copy(self):
        self.assertIn("storage did not take all of it", self.check("unwritten"))

    def test_the_move_ends_when_the_session_asks(self):
        self.assertIn("stopped early", self.check("end"))

    def test_no_move_starts_once_the_session_has_asked_for_its_end(self):
        self.assertIn("not now", self.check("ended"))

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

    def test_what_changes_after_it_was_copied_stays(self):
        self.assertIn("1 used again meanwhile", self.check("changes"))

    def test_nothing_the_program_writes_during_a_move_is_lost(self):
        self.check("writers")

    def test_a_process_the_kernel_writes_to_on_its_own_is_left_alone(self):
        code, text = self.run_mode("aio")
        if code == 77:
            self.skipTest("no asynchronous I/O here")
        self.assertEqual(0, code, text)

    def test_the_move_ends_before_the_process_runs_out_of_mappings(self):
        self.assertIn("too many mappings", self.check("crowded"))

    def test_a_sleep_does_not_start_again_at_each_stop(self):
        self.check("sleep")

    def test_signals_that_arrive_meanwhile_are_not_lost(self):
        self.check("signals")

    def test_threads_that_start_and_end_all_the_time(self):
        self.check("threads")

    def test_the_process_goes_on_when_the_tool_is_killed(self):
        self.check("tool-killed")

    def test_the_process_goes_on_when_the_mover_is_killed(self):
        self.check("mover-killed")

    def test_a_thread_that_does_not_stop_lets_the_others_go_on(self):
        self.check("stuck")

    def test_the_process_goes_on_when_the_tool_falls_silent(self):
        self.check("silent")

    def test_the_tool_moves_the_memory_of_a_running_process(self):
        code, text = self.run_mode("whole", str(self.dir / "ddspill"))
        if code == 77:
            self.skipTest("nothing went to swap")
        self.assertEqual(0, code, text)

    def test_the_tool_finds_the_process_own_copy_of_the_library(self):
        second = self.dir / "restorer"
        second.mkdir()
        shutil.copy(self.dir / "libddsession.so", second)
        code, text = self.run_mode("whole", str(self.dir / "ddspill"), SECOND=str(second / "libddsession.so"))
        if code == 77:
            self.skipTest("nothing went to swap")
        self.assertEqual(0, code, text)


if __name__ == "__main__":
    unittest.main()
