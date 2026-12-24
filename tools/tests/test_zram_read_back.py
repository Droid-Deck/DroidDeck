"""Reading a session back after a wake must not run the device out of free memory or add up memory stalls."""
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

static void pressure(long us) {
    char text[200];
    snprintf(text, sizeof(text), "some avg10=1.00 avg60=1.00 avg300=1.00 total=99999999\n"
             "full avg10=0.00 avg60=0.13 avg300=0.17 total=%ld\n", us);
    put(ZR_PRESSURE, text);
}

static void step(const char *name) {
    long start = zr_now_ms();
    int may = zr_may_read();
    printf("%s %d %d\n", name, may, zr_now_ms() - start >= 100);
}

int main(void) {
    zr_paths();
    zr_page = 4096;
    zr_visits = ZR_FAILED;
    put(ZR_CTL, "0");
    put(ZR_MEMINFO, "MemTotal:       16000000 kB\nMemFree:         1000001 kB\nMemAvailable:    9000000 kB\n");
    pressure(5000000);
    step("first");
    pressure(5009000);
    step("calm");
    pressure(5090000);
    step("stalled");
    step("after");
    zr_visits = ZR_INLINE_CHUNKS;
    pressure(5900000);
    step("inline");
    zr_visits = ZR_FAILED;
    put(ZR_CTL, "2 0");
    step("withdrawn");
    put(ZR_CTL, "0");
    remove(ZR_PRESSURE);
    step("unknown");
    put(ZR_MEMINFO, "MemTotal:       16000000 kB\nMemFree:          999999 kB\nMemAvailable:    9000000 kB\n");
    step("low");
    remove(ZR_MEMINFO);
    step("unreadable");
    return 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux preload headers and cc")
class ZramReadBackTest(unittest.TestCase):
    def test_it_waits_out_stalls_and_stops_at_low_free_memory(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "read-back"
            names = {"ZR_CTL": "ctl", "ZR_MEMINFO": "meminfo", "ZR_PRESSURE": "pressure"}
            subprocess.run(["cc", "-O2", "-pthread", "-I", str(PRELOAD),
                            *('-D%s="%s/%s"' % (macro, tmp, name) for macro, name in names.items()),
                            "-x", "c", "-", "-o", str(binary)], input=PROGRAM, text=True, check=True)
            done = subprocess.run([str(binary)], check=True, timeout=10, stdout=subprocess.PIPE, text=True)
        steps = {}
        for line in done.stdout.splitlines():
            name, may, waited = line.split()
            steps[name] = (int(may), int(waited))
        self.assertEqual({
            "first": (1, 0), "calm": (1, 0), "stalled": (1, 1), "after": (1, 0), "inline": (1, 0),
            "withdrawn": (0, 0), "unknown": (1, 0), "low": (0, 0), "unreadable": (1, 0),
        }, steps)


if __name__ == "__main__":
    unittest.main()
