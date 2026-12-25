"""Reading a session back after a wake stops while the memory the request keeps free is still there."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#include "zram.c"
#include <stdio.h>

static void put(const char *path, const char *text) {
    FILE *f = fopen(path, "w");
    fputs(text, f);
    fclose(f);
}

static void step(const char *name, const char *request, const char *later, const char *free_kb) {
    unsigned long want;
    char text[200];
    if (free_kb) {
        snprintf(text, sizeof(text), "MemTotal: 16000000 kB\nMemFree: %s kB\nMemAvailable: 9000000 kB\n", free_kb);
        put(ZR_MEMINFO, text);
    } else {
        remove(ZR_MEMINFO);
    }
    put(ZR_CTL, request);
    zr_mode(&want);
    if (later) put(ZR_CTL, later);
    printf("%s %d\n", name, zr_may_read());
}

int main(void) {
    zr_paths();
    zr_page = 4096;
    step("room", "0 2000000", NULL, "2000000");
    step("full", "0 2000000", NULL, "1999999");
    step("no-limit", "0", NULL, "1000");
    step("withdrawn", "0 2000000", "2 0", "9000000");
    step("unreadable", "0 2000000", NULL, NULL);
    return 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux preload headers and cc")
class ZramReadBackTest(unittest.TestCase):
    def test_a_request_can_keep_memory_free(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "read-back"
            subprocess.run(["cc", "-O2", "-w", "-pthread", "-I", str(PRELOAD),
                            '-DZR_CTL="%s/ctl"' % tmp, '-DZR_MEMINFO="%s/meminfo"' % tmp,
                            "-x", "c", "-", str(PRELOAD / "memspill.c"), "-o", str(binary), "-ldl"], input=PROGRAM, text=True, check=True)
            done = subprocess.run([str(binary)], check=True, timeout=10, stdout=subprocess.PIPE, text=True)
        self.assertEqual({"room": "1", "full": "0", "no-limit": "1", "withdrawn": "0", "unreadable": "1"},
                         dict(line.split() for line in done.stdout.splitlines()))


if __name__ == "__main__":
    unittest.main()
