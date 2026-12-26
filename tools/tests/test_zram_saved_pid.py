from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#include "zram.c"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>

static int offset;
int dd_pid_virtual(int real) { return real + offset; }

static void put(const char *suffix, int session, long pid, const char *text) {
    char path[ZR_PATH + 40];
    zr_path(path, suffix, session, pid);
    FILE *f = fopen(path, "w");
    assert(f && fputs(text, f) >= 0 && fclose(f) == 0);
}

static long get(const char *suffix, int session, long pid) {
    char path[ZR_PATH + 40], text[24] = "";
    zr_path(path, suffix, session, pid);
    return zr_read_text(path, text, sizeof(text) - 1) > 0 ? atol(text) : -1;
}

int main(int argc, char **argv) {
    unsigned long want;
    long pid = getpid(), saved = pid + 1000;
    (void)argc;
    snprintf(zr_ctl, sizeof(zr_ctl), "%s/.dd-zram", argv[1]);
    zr_page = 4096;

    offset = 0;
    put(".hold.", 1, saved, "4 7");
    assert(zr_mode(&want) == -1);

    // The app's request for the program that has this one's saved number by now is not this one's.
    offset = 1000;
    put(".hold.", 0, saved, "1");
    assert(zr_mode(&want) == 4 && zr_request_arg == 7);
    zr_ack(9, ".ack.");
    assert(get(".ack.", 1, saved) == 9);
    assert(get(".ack.", 0, pid) == -1 && get(".ack.", 0, saved) == -1 && get(".ack.", 1, pid) == -1);

    put(".hold.", 0, pid, "1");
    assert(zr_mode(&want) == 1);
    zr_ack(5, ".ack.");
    assert(get(".ack.", 0, pid) == 5 && get(".ack.", 1, saved) == 9);

    // A worker that a load brought back has no word for the kernel to clear.
    dd_zram_restored();
    zr_stack = mmap(NULL, ZR_STACK, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    assert(zr_stack != MAP_FAILED);
    uint64_t desc[4] = {0};
    zr_requests = 1;
    __atomic_store_n(&zr_stack_busy, 1, __ATOMIC_RELEASE);
    assert(zr_clone(ZR_THREAD & ~CLONE_CHILD_CLEARTID, zr_stack + ZR_STACK, NULL, &zr_tid, zr_tls(desc)) > 0);
    for (int i = 0; i < 2000 && __atomic_load_n(&zr_stack_busy, __ATOMIC_ACQUIRE); i++) usleep(1000);
    assert(!__atomic_load_n(&zr_stack_busy, __ATOMIC_ACQUIRE));
    return 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux preload headers and cc")
class ZramSavedPidTest(unittest.TestCase):
    def test_a_loaded_program_answers_the_session_and_the_app_apart(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "pids"
            subprocess.run(["cc", "-O2", "-pthread", "-I", str(PRELOAD), "-x", "c", "-",
                            str(PRELOAD / "memspill.c"), "-o", str(binary), "-ldl"], input=PROGRAM, text=True, check=True)
            subprocess.run([str(binary), tmp], check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
