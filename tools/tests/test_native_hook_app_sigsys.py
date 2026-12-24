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
#include <errno.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <limits.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <sys/syscall.h>
#include <ucontext.h>
#include <unistd.h>

#define DDNATV_HOST_AUDIT_ARCH 0xC00000B7U

static struct sigaction g_app_sigsys;
static int g_app_sigsys_set = 1;
static int g_mask_calls[4];
static int g_mask_count;

static long call_orig_syscall(long number, unsigned long a1, unsigned long a2, unsigned long a3, unsigned long a4,
                              unsigned long a5, unsigned long a6) {
  if (number != SYS_rt_sigprocmask) return syscall(number, a1, a2, a3, a4, a5, a6);
  if (g_mask_count < 4) g_mask_calls[g_mask_count++] = (int)a1;
  return 0;
}

static const char *guest_path_of_host_dir(const char *dir, char *out, size_t size) {
  static const char root[] = "/host/root";
  if (strncmp(dir, "/t/", 3) == 0) {
    int n = snprintf(out, size, "/longer%s", dir + 2);
    return n > 0 && (size_t)n < size ? out : NULL;
  }
  if (strncmp(dir, root, sizeof(root) - 1) != 0 || dir[sizeof(root) - 1] != '/') return NULL;
  size_t n = strlen(dir + sizeof(root) - 1);
  if (n >= size) return NULL;
  memcpy(out, dir + sizeof(root) - 1, n + 1);
  return out;
}
"""

MAIN = r"""
static char g_seen[4][PATH_MAX];
static int g_nest;
static int g_edit;
static char g_edited[] = "/edited";
static unsigned long long g_last_r1;
static char *g_orig;

static void show(char *out, unsigned long long reg) {
  if (reg < 4096) snprintf(out, PATH_MAX, "-");
  else snprintf(out, PATH_MAX, "%s", (const char *)reg);
}

static void call_inner(void);

static void app_handler(int sig, siginfo_t *info, void *ctx) {
  (void)sig; (void)info;
  unsigned long long *regs = ((ucontext_t *)ctx)->uc_mcontext.regs;
  if (g_nest == 1) {
    g_nest = 2;
    call_inner();
  } else if (g_nest == 2) {
    regs[0] = (unsigned long long)-2;
    return;
  }
  for (int i = 0; i < 4; i++) show(g_seen[i], regs[i]);
  if (g_edit == 1) regs[1] = (unsigned long long)g_edited;
  if (g_edit == 2) regs[1] += 5;
  if (g_edit == 3) regs[1] += 8;
  if (g_edit == 4) regs[1] = regs[3];
  if (g_edit == 5) {
    g_orig[strlen(g_orig) - 1] = 'x';
    regs[1] += 1;
  }
  regs[0] = (unsigned long long)-13;
}

static char g_unix[] = "/proc/self/maps";

static void call_inner(void) {
  static char other[] = "/host/root/tmp/inner-path-that-is-longer";
  siginfo_t info;
  memset(&info, 0, sizeof(info));
  info.si_syscall = 56;
  info.si_arch = DDNATV_HOST_AUDIT_ARCH;
  ucontext_t uc;
  memset(&uc, 0, sizeof(uc));
  uc.uc_mcontext.regs[1] = (unsigned long long)other;
  call_app_sigsys(SIGSYS, &info, &uc);
}

static void trap(const char *name, int nr, unsigned arch, const char *r0, const char *r1, const char *r2, const char *r3,
                 int flags) {
  g_app_sigsys.sa_sigaction = app_handler;
  g_app_sigsys.sa_flags = SA_SIGINFO | (flags & ~0x10000);
  sigemptyset(&g_app_sigsys.sa_mask);
  if (flags & 0x10000) sigaddset(&g_app_sigsys.sa_mask, SIGSYS);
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
  g_last_r1 = uc.uc_mcontext.regs[1];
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
  trap("masked", 56, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, SA_NODEFER | 0x10000);
  g_nest = 1;
  trap("nested", 56, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, SA_NODEFER);
  g_nest = 0;
  g_edit = 1;
  trap("edited", 56, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, 0);
  printf("edited-r1 %d\n", g_last_r1 == (unsigned long long)g_edited);
  trap("edited-outside", 56, DDNATV_HOST_AUDIT_ARCH, NULL, g_unix, NULL, NULL, 0);
  printf("edited-outside-r1 %d\n", g_last_r1 == (unsigned long long)g_edited);
  g_edit = 2;
  trap("advanced", 56, DDNATV_HOST_AUDIT_ARCH, NULL, font, NULL, NULL, 0);
  printf("advanced-r1 %s\n", (const char *)g_last_r1);
  printf("advanced-in-caller %d\n", g_last_r1 >= (unsigned long long)font && g_last_r1 < (unsigned long long)font + sizeof(font));
  char bound[] = "/t/f";
  trap("expanded-prefix", 56, DDNATV_HOST_AUDIT_ARCH, NULL, bound, NULL, NULL, 0);
  printf("expanded-prefix-r1 %s %d\n", (const char *)g_last_r1,
         g_last_r1 >= (unsigned long long)bound && g_last_r1 < (unsigned long long)bound + sizeof(bound));
  g_edit = 3;
  trap("expanded-suffix", 56, DDNATV_HOST_AUDIT_ARCH, NULL, bound, NULL, NULL, 0);
  printf("expanded-suffix-r1 %s %d\n", (const char *)g_last_r1,
         g_last_r1 >= (unsigned long long)bound && g_last_r1 < (unsigned long long)bound + sizeof(bound));
  g_edit = 0;
  {
    long page = sysconf(_SC_PAGESIZE);
    char *map = mmap(NULL, 2 * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    mprotect(map + page, page, PROT_NONE);
    char edge[] = "/host/root/tmp/f";
    char *at = map + page - sizeof(edge);
    memcpy(at, edge, sizeof(edge));
    errno = 77;
    trap("page-edge", 56, DDNATV_HOST_AUDIT_ARCH, NULL, at, NULL, NULL, 0);
    printf("page-edge-errno %d\n", errno);
  }
  trap("unreadable", 56, DDNATV_HOST_AUDIT_ARCH, NULL, (const char *)1, NULL, NULL, 0);
  g_edit = 5;
  g_orig = file;
  trap("mutated", 56, DDNATV_HOST_AUDIT_ARCH, NULL, file, NULL, NULL, 0);
  printf("mutated-r1 %d\n", g_last_r1 == (unsigned long long)file + 11);
  g_edit = 4;
  trap("swapped", 276, DDNATV_HOST_AUDIT_ARCH, NULL, from, NULL, to, 0);
  printf("swapped-r1 %d\n", g_last_r1 == (unsigned long long)to);
  g_edit = 0;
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

    def test_a_handler_that_masks_sigsys_itself_stays_masked(self):
        self.assertEqual("seen=-,/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=", self.lines["masked"])

    def test_a_nested_trap_leaves_the_outer_path_intact(self):
        self.assertEqual("seen=-,/usr/share/fonts/a.ttf,-,- kept=1,1,1 x0=-13 mask=unblock,unblock,block,block",
                         self.lines["nested"])

    def test_a_handler_that_rewrites_a_path_register_keeps_its_value(self):
        self.assertEqual("1", self.lines["edited-r1"])
        self.assertEqual("1", self.lines["edited-outside-r1"])

    def test_a_handler_that_advances_a_path_pointer_lands_in_the_callers_string(self):
        self.assertEqual("share/fonts/a.ttf", self.lines["advanced-r1"])
        self.assertEqual("1", self.lines["advanced-in-caller"])

    def test_a_pointer_advanced_into_an_expanded_bind_prefix_stays_in_the_callers_string(self):
        self.assertEqual("/f 1", self.lines["expanded-prefix-r1"])

    def test_a_pointer_advanced_past_an_expanded_bind_prefix_maps_to_the_same_character(self):
        self.assertEqual("f 1", self.lines["expanded-suffix-r1"])

    def test_an_unreadable_path_pointer_reaches_the_handler_unchanged(self):
        self.assertEqual("seen=-,-,-,- kept=1,1,1 x0=-13 mask=", self.lines["unreadable"])

    def test_a_path_ending_at_the_edge_of_readable_memory_is_still_mapped(self):
        self.assertEqual("seen=-,/tmp/f,-,- kept=1,1,1 x0=-13 mask=", self.lines["page-edge"])

    def test_the_applications_errno_survives_the_hook_probes(self):
        self.assertEqual("77", self.lines["page-edge-errno"])

    def test_a_handler_that_edits_the_original_path_keeps_the_pointer_mapping(self):
        self.assertEqual("1", self.lines["mutated-r1"])

    def test_a_path_register_pointed_at_the_other_path_is_restored(self):
        self.assertEqual("1", self.lines["swapped-r1"])


if __name__ == "__main__":
    unittest.main()
