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

static void put(const char *suffix, long pid, const char *text) {
    char path[ZR_PATH + 40];
    zr_path(path, suffix, pid);
    FILE *f = fopen(path, "w");
    assert(f && fputs(text, f) >= 0 && fclose(f) == 0);
}

static long get(const char *suffix, long pid) {
    char path[ZR_PATH + 40], text[24] = "";
    zr_path(path, suffix, pid);
    return zr_read_text(path, text, sizeof(text) - 1) > 0 ? atol(text) : -1;
}

int main(int argc, char **argv) {
    unsigned long want;
    long pid = getpid();
    (void)argc;
    snprintf(zr_ctl, sizeof(zr_ctl), "%s/.dd-zram", argv[1]);
    zr_page = 4096;

    offset = 0;
    put(".hold.", pid + 1000, "4 7");
    assert(zr_mode(&want) == -1);
    zr_ack(5, ".ack.");
    assert(get(".ack.", pid) == 5 && get(".ack.", pid + 1000) == -1);

    offset = 1000;
    assert(zr_mode(&want) == 4 && zr_request_arg == 7);
    zr_ack(9, ".ack.");
    assert(get(".ack.", pid) == 9 && get(".ack.", pid + 1000) == 9);
    put(".hold.", pid, "1");
    assert(zr_mode(&want) == 1);
    return 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux preload headers and cc")
class ZramSavedPidTest(unittest.TestCase):
    def test_a_loaded_program_is_reached_by_its_saved_and_its_own_number(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "pids"
            subprocess.run(["cc", "-O2", "-pthread", "-I", str(PRELOAD), "-x", "c", "-",
                            str(PRELOAD / "memspill.c"), "-o", str(binary), "-ldl"], input=PROGRAM, text=True, check=True)
            subprocess.run([str(binary), tmp], check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
