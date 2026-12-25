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

static void check(unsigned long page, unsigned long stride, unsigned long count) {
    zr_page = page;
    memset(zr_slots, 0, sizeof(zr_slots));
    for (unsigned long i = 1; i <= count; i++) {
        struct zr_slot *s = zr_slot(i * stride, 1);
        s->pushed = i % 64 + 1;
        s->skip = ZR_SKIP;
    }
    for (unsigned long i = 1; i <= count; i++) {
        struct zr_slot *s = zr_slot(i * stride, 0);
        assert(s && s->pushed == i % 64 + 1 && s->skip == ZR_SKIP);
        assert(!zr_slot(i * stride + page, 0));
    }
}

int main(void) {
    check(4096, ZR_CHUNK, 3072);
    if (sizeof(unsigned long) >= 8) {
        check(4096, ZR_CHUNK, 12288);
        check(16384, ZR_CHUNK, 12288);
        check(4096, 128 * ZR_CHUNK, 512);
    }
    return 0;
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs Linux preload headers and cc")
class ZramSlotTest(unittest.TestCase):
    def test_aligned_chunks_keep_their_page_out_history(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "slots"
            subprocess.run(["cc", "-O2", "-pthread", "-I", str(PRELOAD), "-x", "c", "-", str(PRELOAD / "memspill.c"), "-o", str(binary), "-ldl"],
                           input=PROGRAM, text=True, check=True)
            subprocess.run([str(binary)], check=True, timeout=10)
