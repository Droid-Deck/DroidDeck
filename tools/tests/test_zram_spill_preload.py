import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"
HOOK = Path(__file__).resolve().parents[1] / "nativeguest/hook"

# Starts a program the way one starts in a session loaded from a save: under the filter for the clocks.
LOADED = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <ucontext.h>
#include <unistd.h>
#include "clockshift.c"

int main(int argc, char **argv) {
  if (argc < 2 || ddh_clock_shift(-162000000000LL, 0) != 0) return 90;
  execv(argv[1], argv + 1);
  return 91;
}
"""

PROGRAM = r"""
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define THREADS 4

struct shared {
  volatile long progress;
  volatile long errors;
  volatile int stop;
  volatile int quiet;  // readers leave the blocks alone (a page-out they would undo is being measured)
  volatile int quieted;  // readers that have stopped reading
  volatile long touched;  // pages readers have looked at, counted as they go
  volatile int masked;  // reader 0 has blocked every signal
};

static const char *ctl;
static size_t size;
static int block_urg;
static struct shared *shared;
static unsigned char *blocks[THREADS];

static void fill(unsigned char *p, size_t n, unsigned seed) {
  for (size_t i = 0; i < n; i++) p[i] = (unsigned char)((i * 2654435761u + seed) >> 7);
}

static int same(const unsigned char *p, size_t n, unsigned seed) {
  for (size_t i = 0, next = 0; i < n; i += 61) {
    if (i >= next) {
      __atomic_add_fetch(&shared->touched, 1, __ATOMIC_RELAXED);
      next = i + 4096;
    }
    if (p[i] != (unsigned char)((i * 2654435761u + seed) >> 7)) return 0;
  }
  return 1;
}

static void *work(void *arg) {
  long id = (long)arg;
  if (block_urg && id == 0) {
    sigset_t set;
    sigfillset(&set);
    pthread_sigmask(SIG_BLOCK, &set, NULL);
    __atomic_store_n(&shared->masked, 1, __ATOMIC_RELEASE);
  }
  unsigned seed = (unsigned)id * 77u + 1u;
  int idle = 0;
  while (!shared->stop) {
    if (shared->quiet) {
      if (!idle) {
        idle = 1;
        __atomic_add_fetch(&shared->quieted, 1, __ATOMIC_RELEASE);
      }
      continue;
    }
    if (idle) {
      idle = 0;
      __atomic_sub_fetch(&shared->quieted, 1, __ATOMIC_RELEASE);
    }
    if (!same(blocks[id], size, seed)) __atomic_add_fetch(&shared->errors, 1, __ATOMIC_RELAXED);
    __atomic_add_fetch(&shared->progress, 1, __ATOMIC_RELAXED);
  }
  return NULL;
}

// A private file mapping as the engine's relocated data and ddspill's files are: the first half written, so a private
// copy, and the second half only read, so still the file's pages.
static unsigned char *copied(const char *name, size_t n, unsigned seed) {
  char path[512];
  snprintf(path, sizeof(path), "%s", ctl);
  char *slash = strrchr(path, '/');
  snprintf(slash, sizeof(path) - (size_t)(slash - path), "/%s", name);
  int fd = open(path, O_RDWR | O_CREAT | O_TRUNC, 0600);
  if (fd < 0 || ftruncate(fd, (off_t)(2 * n)) != 0) _exit(5);
  unsigned char *p = mmap(NULL, 2 * n, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
  close(fd);
  if (p == MAP_FAILED) _exit(6);
  fill(p, n, seed);
  volatile unsigned char sink = 0;
  for (size_t i = n; i < 2 * n; i += 4096) sink ^= p[i];
  return p;
}

static void put(const char *suffix, const char *text) {
  char path[512];
  snprintf(path, sizeof(path), "%s%s", ctl, suffix);
  FILE *f = fopen(path, "w");
  if (!f) exit(20);
  fputs(text, f);
  fclose(f);
}

static long get(const char *suffix, pid_t pid) {
  char path[512], text[32] = {0};
  snprintf(path, sizeof(path), "%s%s%d", ctl, suffix, pid);
  FILE *f = fopen(path, "r");
  if (!f) return -2;
  size_t n = fread(text, 1, sizeof(text) - 1, f);
  fclose(f);
  return n == 0 ? -1 : atol(text);
}

static long rss_kb(pid_t pid) {
  char path[64], line[256];
  long kb = -1;
  snprintf(path, sizeof(path), "/proc/%d/status", pid);
  FILE *f = fopen(path, "r");
  while (f && fgets(line, sizeof(line), f))
    if (!strncmp(line, "VmRSS:", 6)) kb = atol(line + 6);
  if (f) fclose(f);
  return kb;
}

static void nap(long ms) {
  struct timespec t = {ms / 1000, ms % 1000 * 1000000};
  nanosleep(&t, NULL);
}

static long wait_for(const char *suffix, pid_t pid, long ms) {
  for (long waited = 0; waited < ms; waited += 20) {
    long v = get(suffix, pid);
    if (v >= 0) return v;
    nap(20);
  }
  return -3;
}

static pid_t find_helper(pid_t owner) {
  DIR *proc = opendir("/proc");
  struct dirent *entry;
  while (proc && (entry = readdir(proc)) != NULL) {
    pid_t pid = (pid_t)atoi(entry->d_name);
    if (pid <= 0) continue;
    char path[64], text[512];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    FILE *f = fopen(path, "r");
    if (!f) continue;
    size_t n = fread(text, 1, sizeof(text) - 1, f);
    fclose(f);
    text[n] = 0;
    char *close = strrchr(text, ')');
    int ppid = 0;
    if (strstr(text, "(zr-spill)") && close && sscanf(close + 2, "%*c %d", &ppid) == 1 && ppid == owner) {
      closedir(proc);
      return pid;
    }
  }
  if (proc) closedir(proc);
  return -1;
}

static int thread_in_state(pid_t pid, char state) {
  char path[64];
  snprintf(path, sizeof(path), "/proc/%d/task", pid);
  DIR *tasks = opendir(path);
  struct dirent *entry;
  int found = 0;
  while (tasks && !found && (entry = readdir(tasks)) != NULL) {
    if (atoi(entry->d_name) <= 0) continue;
    char stat[64], text[512];
    snprintf(stat, sizeof(stat), "/proc/%d/task/%s/stat", pid, entry->d_name);
    FILE *f = fopen(stat, "r");
    if (!f) continue;
    size_t n = fread(text, 1, sizeof(text) - 1, f);
    fclose(f);
    text[n] = 0;
    char *close = strrchr(text, ')');
    found = close && close[1] == ' ' && close[2] == state;
  }
  if (tasks) closedir(tasks);
  return found;
}

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "probe")) {
    // whether a child may seize its parent, as the spill helper does (Yama's ptrace_scope 1 refuses)
    pid_t parent = getpid(), probe = fork();
    if (probe == 0) _exit(ptrace(PTRACE_SEIZE, parent, 0, 0) == 0 ? 0 : 1);
    if (probe < 0) return 1;
    int status = 0;
    pid_t done;
    while ((done = waitpid(probe, &status, 0)) < 0 && errno == EINTR) {
    }
    return done == probe && WIFEXITED(status) ? WEXITSTATUS(status) : 1;
  }
  if (argc > 1 && !strcmp(argv[1], "pageout")) {
    // whether this host pages anonymous memory out at all (swap, and a kernel that is not emulated)
    size_t n = 128u << 20;
    unsigned char *p = mmap(NULL, n, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return 1;
    fill(p, n, 3);
    long before = rss_kb(getpid());
    madvise(p, n, 21 /* MADV_PAGEOUT */);
    long after = rss_kb(getpid());
    return before >= 0 && after >= 0 && after < before - 64 * 1024 ? 0 : 1;
  }
  ctl = argv[1];
  size = (size_t)atol(argv[2]) << 20;
  block_urg = argc > 3 && !strcmp(argv[3], "block");
  int undumpable = argc > 3 && !strcmp(argv[3], "undumpable");
  int copies = argc > 3 && !strcmp(argv[3], "copies");
  if (undumpable) prctl(PR_SET_DUMPABLE, 0);
  shared = mmap(NULL, sizeof(*shared), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  if (shared == MAP_FAILED) return 2;
  char resume[512];
  snprintf(resume, sizeof(resume), "%s.resume", ctl);
  unlink(resume);
  put(".hold", "");
  pid_t child = fork();
  if (child == 0) {
    // the blocks are the child's alone: a page-out skips pages another process still maps
    for (int i = 0; i < THREADS; i++) {
      if (copies && (i == 0 || i == 2)) {
        blocks[i] = copied(i ? ".dd-spill-test" : "libcef.so", size, (unsigned)i * 77u + 1u);
        continue;
      }
      blocks[i] = i % 2 ? malloc(size) : mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
      if (!blocks[i] || blocks[i] == MAP_FAILED) _exit(3);
      fill(blocks[i], size, (unsigned)i * 77u + 1u);
    }
    if (mprotect(blocks[2], size, PROT_READ) != 0) _exit(4);
    pthread_t t[THREADS];
    for (long i = 0; i < THREADS; i++) pthread_create(&t[i], NULL, work, (void *)i);
    for (int i = 0; i < THREADS; i++) pthread_join(t[i], NULL);
    _exit(0);
  }
  while (shared->progress < 50) nap(10);
  // the request must find reader 0 with every signal blocked already
  for (int waited = 0; block_urg && !__atomic_load_n(&shared->masked, __ATOMIC_ACQUIRE); waited += 10) {
    if (waited >= 5000) {
      shared->stop = 1;
      kill(child, SIGKILL);
      waitpid(child, NULL, 0);
      return 6;
    }
    nap(10);
  }
  long before = rss_kb(child);
  if (undumpable) {
    shared->quiet = 1;
    for (int waited = 0; __atomic_load_n(&shared->quieted, __ATOMIC_ACQUIRE) < THREADS && waited < 5000; waited += 1) nap(1);
    if (__atomic_load_n(&shared->quieted, __ATOMIC_ACQUIRE) < THREADS) {
      // a reader still scanning would fault pages back in before the resident set is measured
      shared->stop = 1;
      kill(child, SIGKILL);
      waitpid(child, NULL, 0);
      return 5;
    }
  }
  int stale = argc > 3 && !strcmp(argv[3], "stale");
  long stale_ack = 0, stale_ran = 0;
  if (stale) {
    put(".resume", "1");  // resumed already: this request comes too late
    put(".hold", "4 0");
    kill(child, SIGURG);
    for (long waited = 0; waited < 2000 && !stale_ack; waited += 20) {
      char path[512];
      snprintf(path, sizeof(path), "%s.ack.%d", ctl, child);
      stale_ack = access(path, F_OK) == 0;  // any acknowledgement, even an empty or cancelled one
      nap(20);
    }
    long at = shared->progress;
    nap(500);
    stale_ran = shared->progress - at;
  }
  // a request asked under the current count, which the same handler answers
  put(".hold", stale ? "4 1" : "4 0");
  kill(child, SIGURG);
  if (argc > 3 && (!strncmp(argv[3], "killspill", 9) || !strncmp(argv[3], "killrestore", 11))) {
    // The helper dies while it writes the pages out or reads them back: no owner thread may run after that.
    // "-running" leaves the owner's worker running, so nothing but the helper's own state holds the readers.
    int restore = !strncmp(argv[3], "killrestore", 11);
    int stop_owner = strstr(argv[3], "-running") == NULL;
    long low = before, caught = 0;
    if (restore) {
      if (wait_for(".ack.", child, 20000) > 0) low = rss_kb(child);
      put(".resume", "1");
    }
    for (int waited = 0; !caught && waited < 20000; waited++) {
      if ((restore ? get(".restored.", child) : get(".ack.", child)) >= 0) break;  // finished before it was caught
      long rss = rss_kb(child);
      if (restore ? rss > low + 16 * 1024 : rss < low - 16 * 1024) caught = 1;
      else nap(1);
    }
    // The helper is stopped inside the phase and the phase is checked again before it is killed, so it cannot
    // finish in between.
    // The owner's worker is stopped too, as in killhelper: only the kernel's exit kill can end the owner.
    pid_t helper = caught ? find_helper(child) : -1;
    int stopped = 0;
    if (helper > 0) {
      if (stop_owner) kill(child, SIGSTOP);
      for (int waited = 0; stop_owner && !stopped && waited < 1000; waited++) {
        stopped = thread_in_state(child, 'T');
        if (!stopped) nap(1);
      }
      kill(helper, SIGSTOP);
      int held = 0;
      for (int waited = 0; !held && waited < 1000; waited++) {
        held = thread_in_state(helper, 'T');
        if (!held) nap(1);
      }
      long rss = rss_kb(child);
      int done = (restore ? get(".restored.", child) : get(".ack.", child)) >= 0;
      // Some pages have moved and at least a 64 MB block has not: the helper is inside the phase, not past it.
      caught = held && !done && (restore ? rss > low + 16 * 1024 && rss < low + 192 * 1024
                                         : rss < low - 16 * 1024 && rss > low - 192 * 1024);
    }
    long at = shared->touched, errors = shared->errors;
    if (helper > 0) kill(helper, SIGKILL);
    int status = 0, waited = 0, died;
    while (!(died = waitpid(child, &status, WNOHANG) == child) && waited < 2000) {
      nap(1);
      waited += 1;
    }
    if (!died) {
      kill(child, SIGKILL);
      waitpid(child, &status, 0);
    }
    printf("caught=%ld helper=%d stopped=%d died=%d exit=%d moved=%ld errors=%ld\n", caught, (int)helper, stopped, died,
           WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status), shared->touched - at,
           shared->errors - errors);
    return 0;
  }
  long spilled = wait_for(".ack.", child, 20000);
  if (argc > 3 && !strcmp(argv[3], "killhelper")) {
    // the helper dies holding pages it dropped: the owner must die with it rather than run without them
    // The owner's worker, the one thread the helper does not trace, is group-stopped first: it cannot reap the
    // helper and kill the owner itself, so only the kernel's PTRACE_O_EXITKILL can end the owner.
    pid_t helper = find_helper(child);
    kill(child, SIGSTOP);
    int stopped = 0;
    for (int waited = 0; !stopped && waited < 1000; waited += 10) {
      stopped = thread_in_state(child, 'T');
      if (!stopped) nap(10);
    }
    if (helper > 0) kill(helper, SIGKILL);
    int status = 0, waited = 0, died;
    while (!(died = waitpid(child, &status, WNOHANG) == child) && waited < 2000) {
      nap(10);
      waited += 10;
    }
    if (!died) {
      kill(child, SIGKILL);
      waitpid(child, &status, 0);
    }
    printf("spilled=%ld helper=%d stopped=%d waited=%d died=%d exit=%d\n", spilled, (int)helper, stopped, waited,
           died, WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status));
    return 0;
  }
  long after = rss_kb(child);
  shared->quiet = 0;
  long frozen_at = shared->progress;
  nap(500);
  long frozen_now = shared->progress;
  put(".resume", stale ? "2" : "1");
  long restored = spilled > 0 ? wait_for(".restored.", child, 20000) : 0;
  for (int waited = 0; shared->progress == frozen_now && waited < 10000; waited += 10) nap(10);
  long resumed = shared->progress;
  long back = rss_kb(child);
  shared->stop = 1;
  int status = 0;
  waitpid(child, &status, 0);
  printf("before=%ld after=%ld back=%ld spilled=%ld restored=%ld frozen=%ld resumed=%ld errors=%ld exit=%d "
         "stale=%ld stale_ran=%ld\n",
         before, after, back, spilled, restored, frozen_now - frozen_at, resumed - frozen_now, shared->errors,
         WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status), stale_ack, stale_ran);
  return 0;
}
"""


def _fields(text):
    return {k: int(v) for k, v in (part.split("=") for part in text.split())}


def _child_can_trace_parent():
    """Whether a child may seize its parent, as the spill helper does (Yama's ptrace_scope 1 refuses it)."""
    import ctypes

    libc = ctypes.CDLL(None, use_errno=True)
    parent = os.getpid()
    child = os.fork()
    if child == 0:
        ok = libc.ptrace(0x4206, parent, None, None) == 0  # PTRACE_SEIZE
        if ok:
            libc.ptrace(17, parent, None, None)  # PTRACE_DETACH
        os._exit(0 if ok else 1)
    _, status = os.waitpid(child, 0)
    return os.waitstatus_to_exitcode(status) == 0


@unittest.skipUnless(platform.machine() == "aarch64" and shutil.which("cc"), "the spill runs only on arm64")
class ZramSpillPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.dir = Path(tempfile.mkdtemp())
        cls.ctl = cls.dir / "ctl"
        lib = cls.dir / "libzram.so"
        prog = cls.dir / "spill"
        (cls.dir / "spill.c").write_text(PROGRAM)
        subprocess.run(["cc", "-O2", "-shared", "-fPIC", f'-DZR_CTL="{cls.ctl}"', "-o", str(lib),
                        str(PRELOAD / "zram.c"), str(PRELOAD / "memspill.c"), "-ldl"], check=True)
        subprocess.run(["cc", "-O2", "-pthread", "-o", str(prog), str(cls.dir / "spill.c")], check=True)
        (cls.dir / "loaded.c").write_text(LOADED)
        subprocess.run(["cc", "-O2", "-w", "-I", str(HOOK), "-o", str(cls.dir / "loaded"), str(cls.dir / "loaded.c"), "-ldl"],
                       check=True)
        cls.lib, cls.prog = lib, prog
        cls.can_trace = subprocess.run([str(prog), "probe"]).returncode == 0
        cls.can_page_out = subprocess.run([str(prog), "pageout"]).returncode == 0

    def need_tracing(self):
        if not self.can_trace:
            self.skipTest("this host does not let a child seize its parent (Yama ptrace_scope)")

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.dir, ignore_errors=True)

    def run_spill(self, *extra, start=()):
        self.ctl.write_text("0")
        env = dict(os.environ, LD_PRELOAD=str(self.lib))
        env.pop("DDNATV_ROOT", None)
        out = subprocess.run([*start, str(self.prog), str(self.ctl), "64", *extra], env=env, check=True,
                             capture_output=True, text=True, timeout=90).stdout
        return _fields(out)

    def require_tracing(self):
        if not self.can_trace:
            self.skipTest("this host does not let a child trace its parent")

    def test_spills_to_disk_holds_every_thread_and_restores_intact(self):
        self.need_tracing()
        r = self.run_spill()
        self.assertEqual(r["exit"], 0)
        self.assertGreater(r["spilled"], 200 * 1024)
        self.assertLess(r["after"], r["before"] - 200 * 1024)
        self.assertEqual(r["frozen"], 0)
        self.assertGreaterEqual(r["restored"], 0)
        self.assertGreater(r["resumed"], 0)
        self.assertEqual(r["errors"], 0)

    def test_a_program_started_in_a_loaded_session_spills_too(self):
        self.need_tracing()
        r = self.run_spill(start=[str(self.dir / "loaded")])
        self.assertEqual(r["exit"], 0)
        self.assertGreater(r["spilled"], 200 * 1024)
        self.assertEqual(r["frozen"], 0)
        self.assertGreater(r["resumed"], 0)
        self.assertEqual(r["errors"], 0)

    def test_private_copies_in_libcef_and_spill_files_go_and_come_back(self):
        self.need_tracing()
        r = self.run_spill("copies")
        self.assertEqual(r["exit"], 0)
        # All four blocks, two of them in file mappings (one read-only by then), and none of the unwritten halves.
        self.assertGreater(r["spilled"], 200 * 1024)
        self.assertLess(r["spilled"], 320 * 1024)
        self.assertEqual(r["errors"], 0)

    def test_a_thread_that_blocks_every_signal_is_held_too(self):
        self.need_tracing()
        r = self.run_spill("block")
        self.assertEqual(r["exit"], 0)
        self.assertGreater(r["spilled"], 200 * 1024)
        self.assertEqual(r["frozen"], 0)
        self.assertGreater(r["resumed"], 0)
        self.assertEqual(r["errors"], 0)

    def test_a_request_that_arrives_after_the_resume_is_dropped(self):
        r = self.run_spill("stale")
        self.assertEqual(r["exit"], 0)
        self.assertEqual(r["stale"], 0)  # no acknowledgement of any kind: nothing was held or written
        self.assertGreater(r["stale_ran"], 0)  # it kept running throughout
        # the next request, asked under the current count, is answered by the same handler
        self.assertGreaterEqual(r["spilled"], 0)
        self.assertGreater(r["resumed"], 0)
        self.assertEqual(r["errors"], 0)

    def test_an_owner_dies_with_a_helper_that_dies_holding_its_pages(self):
        self.need_tracing()
        r = self.run_spill("killhelper")
        self.assertGreater(r["spilled"], 0)
        self.assertGreater(r["helper"], 0)
        # the worker was stopped before the helper died, so the kernel, not the worker, ended the owner
        self.assertEqual(r["stopped"], 1)
        self.assertEqual(r["died"], 1)
        self.assertEqual(r["exit"], 128 + 9)

    def test_no_owner_thread_runs_after_its_helper_dies_mid_spill(self):
        self.need_tracing()
        r = self.run_spill("killspill")
        self.assertEqual(r["caught"], 1)  # the helper was killed while it was still writing
        self.assertEqual(r["stopped"], 1)
        self.assertEqual(r["died"], 1)
        self.assertEqual(r["exit"], 128 + 9)
        self.assertEqual(r["moved"], 0)
        self.assertEqual(r["errors"], 0)

    def test_no_running_owner_thread_runs_after_its_helper_dies_mid_spill(self):
        self.need_tracing()
        r = self.run_spill("killspill-running")
        self.assertEqual(r["caught"], 1)
        self.assertEqual(r["died"], 1)
        self.assertEqual(r["exit"], 128 + 9)
        self.assertEqual(r["moved"], 0)
        self.assertEqual(r["errors"], 0)

    def test_no_running_owner_thread_runs_after_its_helper_dies_mid_read_back(self):
        self.need_tracing()
        r = self.run_spill("killrestore-running")
        self.assertEqual(r["caught"], 1)
        self.assertEqual(r["died"], 1)
        self.assertEqual(r["exit"], 128 + 9)
        self.assertEqual(r["moved"], 0)
        self.assertEqual(r["errors"], 0)

    def test_no_owner_thread_runs_after_its_helper_dies_mid_read_back(self):
        self.need_tracing()
        r = self.run_spill("killrestore")
        self.assertEqual(r["caught"], 1)  # the helper was killed while it was still reading back
        self.assertEqual(r["stopped"], 1)
        self.assertEqual(r["died"], 1)
        self.assertEqual(r["exit"], 128 + 9)
        self.assertEqual(r["moved"], 0)
        self.assertEqual(r["errors"], 0)

    def test_a_process_that_cannot_be_traced_falls_back_to_zram(self):
        r = self.run_spill("undumpable")
        self.assertEqual(r["exit"], 0)
        self.assertEqual(r["spilled"], 0)
        # the fallback pages out to zram before it answers: where the host can page out, the resident set
        # has shrunk by then
        if self.can_page_out:
            self.assertLess(r["after"], r["before"] - 64 * 1024)
        self.assertGreater(r["resumed"], 0)
        self.assertEqual(r["errors"], 0)


if __name__ == "__main__":
    unittest.main()
