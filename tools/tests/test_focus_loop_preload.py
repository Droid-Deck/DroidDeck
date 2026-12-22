from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

FAKE_XCB = r"""
#include <stdint.h>
#include <stdio.h>
#include <sys/uio.h>
unsigned int xcb_send_request(void *c, int flags, struct iovec *vector, const void *request) {
  static unsigned int sequence;
  uint8_t *b = vector[0].iov_base;
  uint32_t window = b[4] | b[5] << 8 | b[6] << 16 | (uint32_t)b[7] << 24;
  vector[-1].iov_len = vector[-2].iov_len = 0;
  printf("%d %d %x\n", b[0], b[2] | b[3] << 8, window);
  return ++sequence;
}
"""

# arguments: <opcode>:<window>:<ms to wait first>
MAIN = r"""
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/uio.h>
#include <unistd.h>
unsigned int xcb_send_request(void *, int, struct iovec *, const void *);
int main(int argc, char **argv) {
  struct { size_t count; void *ext; uint8_t opcode, isvoid; } request = {1, NULL, 42, 1};
  for (int i = 1; i < argc; i++) {
    unsigned opcode, window, wait;
    sscanf(argv[i], "%u:%x:%u", &opcode, &window, &wait);
    usleep(wait * 1000);
    uint8_t body[12] = {opcode, 2, 3, 0};
    memcpy(body + 4, &window, 4);
    struct iovec parts[3] = {{0}, {0}, {body, 12}};
    if (xcb_send_request(NULL, 2, parts + 2, &request) != (unsigned)i) return 1;
  }
}
"""

FOCUS = "42 3 "
NOTHING = "127 3 0"


@unittest.skipUnless(shutil.which("cc"), "cc is required")
class FocusLoopPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        d = cls.dir = Path(cls.tmp.name)
        (d / "xcb.c").write_text(FAKE_XCB)
        (d / "main.c").write_text(MAIN)
        cc = ["cc", "-O1", "-Wall"]
        subprocess.run(cc + ["-shared", "-fPIC", "-Wl,-soname,libxcb.so.1", "-o", d / "libxcb.so.1", d / "xcb.c"], check=True)
        subprocess.run(cc + ["-shared", "-fPIC", "-pthread", "-o", d / "preload.so",
                             PRELOAD / "focusloop.c", PRELOAD / "realsym.c", "-ldl"], check=True)
        subprocess.run(cc + ["-o", d / "steamwebhelper", d / "main.c", "-L", d, "-l:libxcb.so.1",
                             "-Wl,-rpath," + str(d)], check=True)
        shutil.copy(d / "steamwebhelper", d / "chromium")

    def sent(self, requests, program="steamwebhelper"):
        result = subprocess.run([self.dir / program, *requests], env={"LD_PRELOAD": str(self.dir / "preload.so")},
                                capture_output=True, text=True, timeout=20)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.splitlines(), result.stderr

    @staticmethod
    def trade(times, wait=5):
        return [f"42:{'a' if i % 2 == 0 else 'b'}:{wait}" for i in range(times)]

    def test_a_loop_ends_and_leaves_the_focus_with_one_view(self):
        lines, said = self.sent(self.trade(40))
        self.assertEqual([FOCUS + "a", FOCUS + "b"] * 4, lines[:8])
        self.assertEqual([NOTHING, FOCUS + "b"] * 16, lines[8:])
        self.assertEqual(1, said.count("kept taking the focus"))

    def test_a_view_gets_the_focus_again_once_the_loop_has_stopped(self):
        lines, _ = self.sent(self.trade(12) + ["42:a:260"])
        self.assertIn(NOTHING, lines)
        self.assertEqual(FOCUS + "a", lines[-1])

    def test_another_view_gets_the_focus_during_a_loop(self):
        lines, _ = self.sent(self.trade(12) + ["42:c:5"])
        self.assertIn(NOTHING, lines)
        self.assertEqual(FOCUS + "c", lines[-1])

    def test_slow_changes_and_repeats_pass(self):
        requests = self.trade(10, 220) + ["42:b:1"] * 20
        lines, said = self.sent(requests)
        self.assertNotIn(NOTHING, lines)
        self.assertEqual(("", len(requests)), (said, len(lines)))

    def test_other_requests_and_other_programs_pass(self):
        lines, _ = self.sent([r.replace("42:", "15:") for r in self.trade(30)])
        self.assertEqual({"15 3 a", "15 3 b"}, set(lines))
        lines, _ = self.sent(self.trade(30), "chromium")
        self.assertNotIn(NOTHING, lines)


if __name__ == "__main__":
    unittest.main()
