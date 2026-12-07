import os
from pathlib import Path
import platform
import shutil
import signal
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/mman.h>

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  int fd = open(argv[1], O_RDONLY);
  void *code = mmap(NULL, 4096, PROT_READ | PROT_EXEC, MAP_PRIVATE, fd, 0);
  printf("map %d\n", code == MAP_FAILED ? errno : 0);
  void *data = mmap(NULL, 4096, PROT_READ, MAP_PRIVATE, fd, 0);
  printf("protect %d\n", mprotect(data, 4096, PROT_READ | PROT_EXEC) ? errno : 0);
  printf("read %c\n", code == MAP_FAILED ? '-' : *(char *)code);
  return 0;
}
"""

IMAGE = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>

static void run(const char *name, void *code, size_t len, int prot) {
  int error = mprotect(code, len, prot) ? errno : 0;
  printf("%s %d %d\n", name, error, error ? -1 : ((int (*)(void))code)());
}

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(argv[1], O_RDONLY);
  run("private", mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0), page, PROT_READ | PROT_EXEC);
  run("hidden", mmap(NULL, page, PROT_NONE, MAP_PRIVATE, fd, 0), page, PROT_READ | PROT_EXEC);
  char *mixed = mmap(NULL, 2 * page, PROT_READ, MAP_PRIVATE, fd, 0);
  if (mixed == MAP_FAILED || mmap(mixed + page, page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != mixed + page)
    return 3;
  run("mixed", mixed, page + 1, PROT_READ | PROT_EXEC);
  char *past = mmap(NULL, 3 * page, PROT_NONE, MAP_PRIVATE, fd, 0);
  if (past == MAP_FAILED || mmap(past + page, page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != past + page ||
      mmap(past + 2 * page, page, PROT_READ, MAP_PRIVATE | MAP_FIXED, fd, page) != past + 2 * page)
    return 3;
  int error = mprotect(past, 3 * page, PROT_READ | PROT_EXEC) ? errno : 0;
  past[page] = 7;
  printf("past %d %d\n", error, past[page]);
  error = mprotect(mmap(NULL, page, PROT_READ, MAP_SHARED, fd, 0), page, PROT_READ | PROT_EXEC) ? errno : 0;
  printf("shared %d\n", error);
  return 0;
}
"""

FAILURES = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <sys/mman.h>
#include <stdlib.h>

static void *destination;
static int fixed_calls, remap_calls, protect_calls;
void arm(void *addr) { destination = addr; }
int counts(int which) { return which == 0 ? fixed_calls : which == 1 ? remap_calls : protect_calls; }
int mprotect(void *addr, size_t len, int prot) {
  int (*next)(void *, size_t, int) = dlsym(RTLD_NEXT, "mprotect");
  if (addr == destination && (prot & PROT_EXEC)) {
    protect_calls++;
    errno = EACCES;
    return -1;
  }
  if (destination && (prot & PROT_EXEC) && getenv("FAIL_COPY")) {
    errno = EACCES;
    return -1;
  }
  return next(addr, len, prot);
}
void *mremap(void *addr, size_t old, size_t size, int flags, ...) {
  remap_calls++;
  errno = ENOMEM;
  return MAP_FAILED;
}
void *mmap(void *addr, size_t len, int prot, int flags, int fd, off_t offset) {
  void *(*next)(void *, size_t, int, int, int, off_t) = dlsym(RTLD_NEXT, "mmap");
  if (addr == destination && (flags & MAP_FIXED)) {
    void (*window)(void) = dlsym(RTLD_DEFAULT, "copy_window");
    if (window) window();
    fixed_calls++;
    if (fd >= 0 && !getenv("ALLOW_FIXED")) {
      errno = ENOMEM;
      return MAP_FAILED;
    }
  }
  return next(addr, len, prot, flags, fd, offset);
}
"""

FAILURE_IMAGE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

static void mapping(void *addr, char *out) {
  FILE *maps = fopen("/proc/self/maps", "r");
  char line[1024];
  unsigned long lo, hi;
  out[0] = 0;
  while (fgets(line, sizeof line, maps))
    if (sscanf(line, "%lx-%lx", &lo, &hi) == 2 && (uintptr_t)addr >= lo && (uintptr_t)addr < hi) {
      strcpy(out, line);
      break;
    }
  fclose(maps);
}
int main(int argc, char **argv) {
  if (argc < 2) return 2;
  int anonymous = argc > 2;
  size_t page = sysconf(_SC_PAGESIZE);
  int fd = open(argv[1], O_RDONLY);
  char *addr = anonymous ? mmap(NULL, page * 2, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0)
                         : mmap(NULL, page * 2, PROT_NONE, MAP_PRIVATE, fd, 0);
  if (addr == MAP_FAILED || (!anonymous && mmap(addr + page, page, PROT_READ | PROT_WRITE,
      MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) != addr + page)) return 3;
  addr[page] = 73;
  char before[1024], after[1024], tail_before[1024], tail_after[1024];
  mapping(addr, before);
  mapping(addr + page, tail_before);
  void (*arm)(void *) = dlsym(RTLD_DEFAULT, "arm");
  int (*counts)(int) = dlsym(RTLD_DEFAULT, "counts");
  if (!arm || !counts) return 4;
  arm(addr);
  int result = mprotect(addr, 2 * page, PROT_READ | PROT_EXEC);
  int error = errno;
  mapping(addr, after);
  mapping(addr + page, tail_after);
  printf("result %d %d preserved %d %d tail %d calls %d %d %d\n", result, error,
      !strcmp(before, after), !strcmp(tail_before, tail_after), addr[page], counts(0), counts(1), counts(2));
  if (!result) printf("execute %d\n", ((int (*)(void))addr)());
  return 0;
}
"""

SIGNALS = r"""
#include <signal.h>

int dd_fault_sigaction(const struct sigaction *act, struct sigaction *old);
int sigaction(int sig, const struct sigaction *act, struct sigaction *old) {
  if (sig == SIGSEGV) return dd_fault_sigaction(act, old);
  extern int __sigaction(int, const struct sigaction *, struct sigaction *);
  return __sigaction(sig, act, old);
}
"""

WRITERS = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define THREADS 4
static volatile long *slots;
static long written[THREADS];
static atomic_long started[THREADS], progress[THREADS];
static int windows;
static atomic_int stop, running;
static sigjmp_buf escape;
static volatile int faults;

static void *writer(void *arg) {
  long self = (long)arg, count = 0;
  atomic_fetch_add(&running, 1);
  while (!atomic_load(&stop)) {
    atomic_store(&started[self], count + 1);
    slots[self * 64]++;
    count++;
    atomic_store_explicit(&progress[self], count, memory_order_relaxed);
  }
  written[self] = count;
  return NULL;
}

static atomic_int forked;
static int stuck;

void copy_window(void) {
  struct timespec pause = {0, 200000};
  long before[THREADS];
  for (long t = 0; t < THREADS; t++) before[t] = atomic_load(&started[t]);
  for (;;) {
    for (long t = 0; t < THREADS; t++) {
      long attempt = atomic_load(&started[t]);
      if (attempt > before[t]) {
        windows++;
        return;
      }
      if (attempt > atomic_load(&progress[t])) {
        nanosleep(&pause, NULL);
        if (atomic_load(&started[t]) == attempt && attempt > atomic_load(&progress[t])) {
          windows++;
          return;
        }
      }
    }
    sched_yield();
  }
}

static void *forker(void *arg) {
  while (!atomic_load(&stop)) {
    int status = 0;
    pid_t child = fork();
    if (!child) {
      struct sigaction current;
      alarm(5);
      sigaction(SIGSEGV, NULL, &current);
      slots[THREADS * 64]++;
      _exit(0);
    }
    if (child < 0 || waitpid(child, &status, 0) != child || status) stuck++;
    atomic_fetch_add(&forked, 1);
  }
  return arg;
}

static void on_fault(int sig, siginfo_t *info, void *context) {
  faults++;
  siglongjmp(escape, 1);
}

static void once(int sig, siginfo_t *info, void *context) {
  struct sigaction again = {0};
  if (!faults) {
    again.sa_sigaction = once;
    again.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigaction(SIGSEGV, &again, NULL);
  }
  faults++;
  siglongjmp(escape, 1);
}

int main(int argc, char **argv) {
  if (argc < 2) return 2;
  size_t page = (size_t)sysconf(_SC_PAGESIZE);
  int fd = open(argv[1], O_RDONLY);
  char *addr = mmap(NULL, page, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
  void (*arm)(void *) = dlsym(RTLD_DEFAULT, "arm");
  struct sigaction mine = {0}, seen;
  if (addr == MAP_FAILED || !arm) return 3;
  mine.sa_sigaction = on_fault;
  mine.sa_flags = SA_SIGINFO;
  if (argc > 2) sigaction(SIGSEGV, &mine, NULL);
  slots = (volatile long *)addr;
  for (long i = 0; i < THREADS; i++) slots[i * 64] = 0;
  arm(addr);
  pthread_t threads[THREADS];
  for (long i = 0; i < THREADS; i++)
    if (pthread_create(&threads[i], NULL, writer, (void *)i)) return 4;
  while (atomic_load(&running) < THREADS) sched_yield();
  int forking = argc > 2 && !strcmp(argv[2], "fork");
  pthread_t extra;
  if (forking && pthread_create(&extra, NULL, forker, NULL)) return 4;
  int failed = 0;
  long last[THREADS] = {0};
  for (int i = 0; i < 3000; i++) {
    for (long t = 0; t < THREADS; t++) {
      while (atomic_load(&progress[t]) == last[t]) sched_yield();
      last[t] = atomic_load(&progress[t]);
    }
    failed += mprotect(addr, page, PROT_READ | PROT_WRITE) || mprotect(addr, page, PROT_READ | PROT_WRITE | PROT_EXEC);
  }
  while (forking && !atomic_load(&forked)) sched_yield();
  atomic_store(&stop, 1);
  long lost = 0;
  if (forking) pthread_join(extra, NULL);
  for (long i = 0; i < THREADS; i++) {
    pthread_join(threads[i], NULL);
    lost += written[i] - slots[i * 64];
  }
  if (argc <= 2) sigaction(SIGSEGV, &mine, NULL);
  sigaction(SIGSEGV, NULL, &seen);
  arm(NULL);
  mprotect(addr, page, PROT_READ);
  if (!sigsetjmp(escape, 1)) addr[0] = 1;
  printf("failed %d lost %ld windows %d handler %d faults %d", failed, lost, windows, seen.sa_sigaction == on_fault, faults);
  if (forking) printf(" forked %d stuck %d", atomic_load(&forked) > 0, stuck);
  printf("\n");
  if (argc > 2 && !strcmp(argv[2], "oneshot")) {
    struct sigaction one = {0}, after;
    faults = 0;
    one.sa_sigaction = once;
    one.sa_flags = SA_SIGINFO | SA_RESETHAND;
    sigaction(SIGSEGV, &one, NULL);
    if (!sigsetjmp(escape, 1)) addr[0] = 1;
    if (!sigsetjmp(escape, 1)) addr[0] = 1;
    sigaction(SIGSEGV, NULL, &after);
    printf("oneshot %d reset %d\n", faults, after.sa_handler == SIG_DFL && !(after.sa_flags & SA_SIGINFO));
    fflush(stdout);
    addr[0] = 1;
  }
  return 0;
}
"""

RETURN_42 = {"x86_64": bytes.fromhex("b82a000000c3"), "aarch64": bytes.fromhex("40058052c0035fd6")}


def noexec_folder():
    for folder in ("/run/lock", "/dev/shm", "/run/user/%d" % os.getuid()):
        try:
            if os.access(folder, os.W_OK) and os.statvfs(folder).f_flag & os.ST_NOEXEC:
                return folder
        except OSError:
            pass
    return None


@unittest.skipUnless(shutil.which("cc"), "needs cc")
class NoexecPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        cls.lib = cls.tmp / "libnoexec.so"
        (cls.tmp / "signals.c").write_text(SIGNALS)
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", "-fPIC", "-shared", "-pthread", "-DNOEXEC_TEST", "-o", str(cls.lib),
                        str(PRELOAD / "noexec.c"), str(PRELOAD / "fsync.c"), str(PRELOAD / "robust.c"), str(PRELOAD / "writewatch.c"), str(PRELOAD / "clockpause.c"), str(cls.tmp / "signals.c"), "-ldl"], check=True)
        source = cls.tmp / "program.c"
        source.write_text(PROGRAM)
        for name in ("FEX", "game"):
            subprocess.run(["cc", "-O2", "-o", str(cls.tmp / name), str(source)], check=True)
        image = cls.tmp / "image.c"
        image.write_text(IMAGE)
        subprocess.run(["cc", "-O2", "-o", str(cls.tmp / "wine"), str(image)], check=True)
        failures = cls.tmp / "failures.c"
        failures.write_text(FAILURES)
        cls.failures = cls.tmp / "failures.so"
        subprocess.run(["cc", "-Wall", "-Werror", "-shared", "-fPIC", "-o", str(cls.failures), str(failures), "-ldl"], check=True)
        failure_image = cls.tmp / "failure_image.c"
        failure_image.write_text(FAILURE_IMAGE)
        subprocess.run(["cc", "-Wall", "-Werror", "-o", str(cls.tmp / "failure_image"), str(failure_image), "-ldl"], check=True)
        writers = cls.tmp / "writers.c"
        writers.write_text(WRITERS)
        subprocess.run(["cc", "-O1", "-Wall", "-Werror", "-pthread", "-rdynamic", "-o", str(cls.tmp / "writers"), str(writers), "-ldl"], check=True)
        cls.target = Path(tempfile.mkdtemp(dir=noexec_folder())) / "Game.x86_64"
        cls.target.write_bytes(b"\x7fELF" + bytes(4092))
        cls.code = cls.target.parent / "game.exe"
        cls.code.write_bytes(RETURN_42.get(platform.machine(), b"").ljust(os.sysconf("SC_PAGE_SIZE"), b"\0"))

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)
        shutil.rmtree(cls.target.parent, ignore_errors=True)

    def run_as(self, name, preload=True, target=None, lines=3):
        env = dict(os.environ, LD_PRELOAD=str(self.lib)) if preload else {k: v for k, v in os.environ.items() if k != "LD_PRELOAD"}
        result = subprocess.run([str(self.tmp / name), str(target or self.target)], env=env, capture_output=True, text=True, check=True)
        return result.stdout.split("\n")[:lines]

    def test_failed_replacement_preserves_original_mappings_and_permissions(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code)], env=env,
                                capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.strip(), "result -1 13 preserved 1 1 tail 73 calls 1 0 1")

    def test_failed_copy_protection_preserves_original_mappings(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", FAIL_COPY="1")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code)], env=env,
                                capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.strip(), "result -1 13 preserved 1 1 tail 73 calls 0 0 1")

    def test_anonymous_memory_is_never_replaced(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code), "anonymous"], env=env,
                                capture_output=True, text=True, check=True)
        self.assertEqual(result.stdout.strip(), "result -1 13 preserved 1 1 tail 73 calls 0 0 1")

    @unittest.skipUnless(platform.machine() in RETURN_42, "needs a known host instruction set")
    def test_replacement_installs_executable_pages_without_final_mprotect(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        result = subprocess.run([str(self.tmp / "failure_image"), str(self.code)], env=env,
                                capture_output=True, text=True, check=True)
        self.assertIn("preserved 0 0 tail 73 calls 1 0 1", result.stdout)
        self.assertEqual(result.stdout.splitlines()[-1], "execute 42")

    def writers(self, *args):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        return subprocess.run([str(self.tmp / "writers"), str(self.code), *args], env=env, capture_output=True, text=True, check=True, timeout=120).stdout.strip()

    def test_stores_from_other_threads_survive_the_replacement(self):
        self.assertEqual(self.writers(), "failed 0 lost 0 windows 3000 handler 1 faults 1")

    def test_a_handler_installed_before_the_first_copy_keeps_its_faults(self):
        self.assertEqual(self.writers("early"), "failed 0 lost 0 windows 3000 handler 1 faults 1")

    def test_a_one_shot_handler_that_registers_itself_again_runs_once_per_registration(self):
        env = dict(os.environ, LD_PRELOAD=f"{self.lib}:{self.failures}", ALLOW_FIXED="1")
        result = subprocess.run([str(self.tmp / "writers"), str(self.code), "oneshot"], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout.splitlines()[-1], "oneshot 2 reset 1")
        self.assertEqual(result.returncode, -signal.SIGSEGV)

    def test_a_child_forked_during_a_replacement_is_not_left_waiting(self):
        self.assertEqual(self.writers("fork"), "failed 0 lost 0 windows 3000 handler 1 faults 1 forked 1 stuck 0")

    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_fex_maps_a_program_on_noexec_storage(self):
        self.assertEqual(self.run_as("FEX"), ["map 0", "protect 0", "read \x7f"])

    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_the_kernel_still_refuses_everyone_else(self):
        refused = self.run_as("FEX", preload=False)
        self.assertIn(refused[0], ("map 1", "map 13"))
        self.assertEqual(refused[1:], ["protect 13", "read -"])
        self.assertIn(self.run_as("game")[0], ("map 1", "map 13"))

    @unittest.skipUnless(platform.machine() in RETURN_42, "needs a known host instruction set")
    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_private_image_pages_become_executable_copies(self):
        self.assertEqual(self.run_as("wine", target=self.code, lines=5), ["private 0 42", "hidden 0 42", "mixed 0 42", "past 13 7", "shared 13"])

    @unittest.skipUnless(platform.machine() in RETURN_42, "needs a known host instruction set")
    @unittest.skipUnless(noexec_folder(), "needs a writable noexec mount")
    def test_image_pages_stay_refused_without_the_preload(self):
        self.assertEqual(self.run_as("wine", preload=False, target=self.code, lines=5),
                         ["private 13 -1", "hidden 13 -1", "mixed 13 -1", "past 13 7", "shared 13"])


if __name__ == "__main__":
    unittest.main()
