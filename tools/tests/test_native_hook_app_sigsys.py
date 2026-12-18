from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SIGNALS = Path(__file__).resolve().parents[1] / "nativeguest/hook/signals.c"


def forwarding_code():
    text = SIGNALS.read_text()
    start = text.index("#if defined(__aarch64__)\nstatic int sigsys_path_regs(")
    return text[start:text.index("\n// Intercept SECCOMP", start)]


PREAMBLE = r"""
#define _GNU_SOURCE
#include <limits.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <ucontext.h>

#define DDNATV_HOST_AUDIT_ARCH 0xC00000B7U

static struct sigaction g_app_sigsys;
static int g_mask_calls[4];
static int g_mask_count;

static long call_orig_syscall(long number, unsigned long a1, unsigned long a2, unsigned long a3, unsigned long a4,
                              unsigned long a5, unsigned long a6) {
  (void)a2; (void)a3; (void)a4; (void)a5; (void)a6;
  if (number == SYS_rt_sigprocmask && g_mask_count < 4) g_mask_calls[g_mask_count++] = (int)a1;
  return 0;
}

static const char *guest_path_of_host_dir(const char *dir, char *out, size_t size) {
  static const char root[] = "/host/root";
  if (strncmp(dir, root, sizeof(root) - 1) != 0 || dir[sizeof(root) - 1] != '/') return NULL;
  snprintf(out, size, "%s", dir + sizeof(root) - 1);
  return out;
}
"""

MAIN = r"""
static char g_seen[4][PATH_MAX];

static void app_handler(int sig, siginfo_t *info, void *ctx) {
  (void)sig; (void)info;
  unsigned long long *regs = ((ucontext_t *)ctx)->uc_mcontext.regs;
  for (int i = 0; i < 4; i++) snprintf(g_seen[i], PATH_MAX, "%s", regs[i] ? (const char *)regs[i] : "-");
  regs[0] = (unsigned long long)-13;
}

static char g_unix[] = "/proc/self/maps";

static void trap(const char *name, int nr, unsigned arch, const char *r0, const char *r1, const char *r2, const char *r3,
                 int flags) {
  g_app_sigsys.sa_sigaction = app_handler;
  g_app_sigsys.sa_flags = SA_SIGINFO | flags;
  g_mask_count = 0;
  siginfo_t info;
  memset(&info, 0, sizeof(info));
  info.si_signo = SIGSYS;
  info.si_code = 1;
  info.si_errno = 1;
  info.si_syscall = nr;
  info.si_arch = arch;
  ucontext_t uc;
  memset(&uc, 0, sizeof(uc));
  const char *in[4] = { r0, r1, r2, r3 };
  for (int i = 0; i < 4; i++) uc.uc_mcontext.regs[i] = (unsigned long long)in[i];
  call_app_sigsys(SIGSYS, &info, &uc);
  printf("%s seen=%s,%s,%s,%s", name, g_seen[0], g_seen[1], g_seen[2], g_seen[3]);
  printf(" kept=%d,%d,%d", uc.uc_mcontext.regs[1] == (unsigned long long)r1, uc.uc_mcontext.regs[2] == (unsigned long long)r2,
         uc.uc_mcontext.regs[3] == (unsigned long long)r3);
  printf(" x0=%lld mask=", (long long)uc.uc_mcontext.regs[0]);
  for (int i = 0; i < g_mask_count; i++) printf("%s%s", i ? "," : "", g_mask_calls[i] == SIG_UNBLOCK ? "unblock" : "block");
  printf("\n");
}

int main(void) {
  char font[] = "/host/root/usr/share/fonts/a.ttf", from[] = "/host/root/tmp/a", to[] = "/host/root/tmp/b";
  char target[] = "/host/root/etc/x", file[] = "/host/root/tmp/f";
  trap("openat", 56, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, 0);
  trap("statx", 291, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, 0);
  trap("renameat2", 276, DDNATV_HOST_AUDIT_ARCH, NULL, from, NULL, to, 0);
  trap("symlinkat", 36, DDNATV_HOST_AUDIT_ARCH, target, NULL, to, NULL, 0);
  trap("truncate", 45, DDNATV_HOST_AUDIT_ARCH, file, NULL, NULL, NULL, 0);
  trap("outside", 56, DDNATV_HOST_AUDIT_ARCH, NULL, g_unix, NULL, NULL, 0);
  trap("other-arch", 56, 0x40000028U, NULL, font, NULL, NULL, 0);
  trap("not-a-path", 64, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, 0);
  trap("nodefer", 56, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, SA_NODEFER);
  return 0;
}
"""


class AppSigsysForwardingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        (tmp / "probe.c").write_text(PREAMBLE + forwarding_code() + MAIN)
        probe = tmp / "probe"
        subprocess.run([cls.cc, "-O1", "-Wall", "-Werror", "-o", str(probe), str(tmp / "probe.c")], check=True)
        out = subprocess.run(list(cls.prefix) + [str(probe)], capture_output=True, text=True, timeout=120, check=True)
        cls.lines = {line.split(" ", 1)[0]: line.split(" ", 1)[1] for line in out.stdout.splitlines()}

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_a_sandbox_handler_sees_guest_paths(self):
        self.assertEqual("seen=-,/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=", self.lines["openat"])
        self.assertEqual("seen=-,/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=", self.lines["statx"])

    def test_both_paths_of_a_rename_are_mapped(self):
        self.assertEqual("seen=-,/tmp/a,-,/tmp/b kept=1,1,1 x0=-13 mask=", self.lines["renameat2"])

    def test_only_the_link_path_of_a_symlink_is_mapped(self):
        self.assertEqual("seen=/host/root/etc/x,-,/tmp/b,- kept=1,1,1 x0=-13 mask=", self.lines["symlinkat"])

    def test_a_path_in_the_first_register_keeps_the_handler_result(self):
        self.assertEqual("seen=/tmp/f,-,-,- kept=1,1,1 x0=-13 mask=", self.lines["truncate"])

    def test_paths_outside_the_root_other_arches_and_other_calls_are_unchanged(self):
        self.assertEqual("seen=-,/proc/self/maps,-,- kept=1,1,1 x0=-13 mask=", self.lines["outside"])
        self.assertEqual("seen=-,/host/root/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=", self.lines["other-arch"])
        self.assertEqual("seen=-,/host/root/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=", self.lines["not-a-path"])

    def test_a_nodefer_handler_can_take_nested_traps(self):
        self.assertEqual("seen=-,/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=unblock,block", self.lines["nodefer"])


if __name__ == "__main__":
    unittest.main()
