from pathlib import Path
import os
import re
import shutil
import subprocess
import tempfile
import unittest

HOOK = Path(__file__).resolve().parents[1] / "nativeguest/hook"


def between(text, start, end):
    begin = text.index(start)
    return text[begin:text.index(end, begin)]


RESET = "__atomic_store_n(control, PTHREAD_ONCE_INIT, __ATOMIC_SEQ_CST);"


def shim():
    signals = (HOOK / "signals.c").read_text()
    lookup = "static int (*get_real_sigaction(void))(int, const struct sigaction *, struct sigaction *) {"
    return "\n".join([
        SHIM_HEAD,
        (HOOK / "borrowed.c").read_text(),
        between(signals, lookup, "\n}\n") + "\n}\n",
        between(signals, "static struct sigaction g_app_sigchld;", "\nint rt_sigaction("),
        SHIM_TAIL,
    ])


SHIM_HEAD = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

static void ddnatv_sigsys_handler(int sig, siginfo_t *info, void *ctx) { (void)sig; (void)info; (void)ctx; }
static void remember_app_sigsys(const struct sigaction *act, struct sigaction *oldact) { (void)act; (void)oldact; }
"""

SHIM_TAIL = r"""
int ddnatv_test_started;
static void ddh_reap_unclaimed(void) {}
static int ddh_listed(const char *list, const char *name, char *const argv[]) { (void)list; (void)name; (void)argv; return 0; }
__attribute__((constructor)) static void start(void) {
  ddnatv_manage_sigchld();
  ddnatv_test_started = 1;
}
"""

COMMON = r"""
#include <dlfcn.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
"""

PARENT = COMMON + r"""
static pthread_once_t once = PTHREAD_ONCE_INIT;
static struct sigaction before;
static volatile sig_atomic_t calls;
static volatile int runs, shared;

static void on_child(int) { calls = calls + 1; }

static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  sigaction(SIGCHLD, &act, &before);
  runs = runs + 1;
}

static int calls_for_a_child() {
  int seen = calls;
  pid_t pid = fork();
  if (pid == 0) _exit(0);
  while (waitpid(pid, NULL, 0) < 0) {}
  return calls - seen;
}

static int runs_in_a_copy(int raw) {
  int status = 0;
  pthread_once_t own = PTHREAD_ONCE_INIT;
  pid_t pid = raw ? (pid_t)syscall(SYS_clone, SIGCHLD, NULL, NULL, NULL, 0) : fork();
  if (pid == 0) {
    int seen = runs;
    pthread_once(&own, install);
    pthread_once(&own, install);
    _exit(runs - seen);
  }
  while (waitpid(pid, &status, 0) < 0) {}
  return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

int main() {
  pid_t pid = vfork();
  if (pid == 0) {
    shared = 1;
    pthread_once(&once, install);
    int status = 0;
    pid_t copy = fork();
    if (copy == 0) {
      int seen = runs;
      pthread_once(&once, install);
      _exit(runs - seen);
    }
    while (waitpid(copy, &status, 0) < 0) {}
    _exit(status ? 1 : 0);
  }
  int status = -1;
  waitpid(pid, &status, 0);
  printf("shared\t%d\n", shared);
  printf("inherited\t%d\n", status);
  pthread_once(&once, install);
  pthread_once(&once, install);
  printf("runs\t%d\n", runs);
  printf("default\t%d\n", before.sa_handler == SIG_DFL);
  printf("handled\t%d\n", calls_for_a_child());
  pid = vfork();
  if (pid == 0) {
    struct sigaction act;
    memset(&act, 0, sizeof(act));
    sigaction(SIGCHLD, &act, NULL);
    _exit(0);
  }
  while (waitpid(pid, NULL, 0) < 0) {}
  printf("kept\t%d\n", calls_for_a_child());
  printf("copy\t%d\n", runs_in_a_copy(0));
  printf("raw\t%d\n", runs_in_a_copy(1));
  return 0;
}
"""

COPIES = COMMON + r"""
#include <sched.h>
#include <stdlib.h>

static pthread_once_t once = PTHREAD_ONCE_INIT;
static volatile int runs;
static volatile sig_atomic_t calls;
static char stack[65536] __attribute__((aligned(16)));

static void on_child(int) { calls = calls + 1; }

static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  sigaction(SIGCHLD, &act, NULL);
  runs = runs + 1;
}

static int has_handler() {
  struct sigaction own;
  return sigaction(SIGCHLD, NULL, &own) == 0 && own.sa_handler == on_child;
}

static pid_t copied(int raw) { return raw ? (pid_t)syscall(SYS_clone, SIGCHLD, NULL, NULL, NULL, 0) : fork(); }

static int result(pid_t pid) {
  int status = 0;
  while (waitpid(pid, &status, 0) < 0) {}
  return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

static int in_a_copy(int raw, int once_first) {
  pid_t pid = copied(raw);
  if (pid == 0) {
    int seen = runs;
    if (once_first) pthread_once(&once, install);
    int handler = has_handler();
    pthread_once(&once, install);
    int before = calls;
    pid_t child = fork();
    if (child == 0) _exit(0);
    result(child);
    _exit((runs - seen) * 100 + handler * 10 + (calls - before));
  }
  return result(pid);
}

static int shares_signals(void *) {
  install();
  return 0;
}

int main() {
  static volatile int from_child[4], reset;
  pid_t pid = vfork();
  if (pid == 0) {
    pthread_once(&once, install);
    for (int i = 0; i < 4; i++) from_child[i] = in_a_copy(i & 1, i >> 1);
    _exit(0);
  }
  result(pid);
  printf("child\t%d %d %d %d\n", from_child[0], from_child[1], from_child[2], from_child[3]);
  printf("untouched\t%d\n", has_handler());
  printf("parent\t%d %d\n", in_a_copy(0, 1), in_a_copy(1, 1));
  pid = vfork();
  if (pid == 0) {
    struct sigaction act;
    memset(&act, 0, sizeof(act));
    sigaction(SIGCHLD, &act, NULL);
    pid_t copy = fork();
    if (copy == 0) _exit(has_handler());
    reset = result(copy);
    _exit(0);
  }
  result(pid);
  pid = clone(shares_signals, stack + sizeof(stack), CLONE_VM | CLONE_SIGHAND | SIGCHLD, NULL);
  result(pid);
  int before = calls, shared = has_handler();
  pid = fork();
  if (pid == 0) _exit(0);
  result(pid);
  printf("reset\t%d\nsignals\t%d %d\n", reset, shared, calls - before);
  return 0;
}
"""

LEAVING = COMMON + r"""
#include <mutex>
#include <stdexcept>

static std::once_flag flag;
static pthread_once_t once = PTHREAD_ONCE_INIT;
static int tries, ran;
static volatile int inside;

static void hang() {
  inside = 1;
  for (;;) pause();
}

static void finish() { ran++; }

static void *stuck(void *) {
  pthread_once(&once, hang);
  return NULL;
}

int main() {
  int caught = 0;
  for (int i = 0; i < 3; i++) {
    try {
      std::call_once(flag, [] { if (++tries < 3) throw std::runtime_error("again"); });
    } catch (const std::runtime_error &) {
      caught++;
    }
  }
  std::call_once(flag, [] { tries++; });
  printf("caught\t%d\ntries\t%d\n", caught, tries);
  pthread_t thread;
  void *result = NULL;
  pthread_create(&thread, NULL, stuck, NULL);
  while (!inside) usleep(1000);
  pthread_cancel(thread);
  pthread_join(thread, &result);
  printf("cancelled\t%d\n", result == PTHREAD_CANCELED);
  pthread_once(&once, finish);
  pthread_once(&once, finish);
  printf("after\t%d\n", ran);
  return 0;
}
"""

EARLY_LIB = COMMON + r"""
static pthread_once_t once = PTHREAD_ONCE_INIT;
int early_runs, early_result = -1, early_started = -1;
static void setup() { early_runs++; }
__attribute__((constructor)) static void start() {
  int *started = (int *)dlsym(RTLD_DEFAULT, "ddnatv_test_started");
  early_started = started ? *started : -1;
  early_result = pthread_once(&once, setup) | pthread_once(&once, setup);
}
"""

EARLY = COMMON + r"""
#include <initializer_list>
extern int early_runs __attribute__((weak));
static pthread_once_t once = PTHREAD_ONCE_INIT;
static void *late;
static const char *path;
static void load() { late = dlopen(path, RTLD_NOW | RTLD_LOCAL); }

int main(int, char **argv) {
  for (const char *name : {"early_started", "early_runs", "early_result"}) {
    int *value = (int *)dlsym(RTLD_DEFAULT, name);
    printf("%s\t%d\n", name, value ? *value : -9);
  }
  path = argv[1];
  int result = pthread_once(&once, load);
  int *runs = late ? (int *)dlsym(late, "early_runs") : NULL;
  int *inner = late ? (int *)dlsym(late, "early_result") : NULL;
  printf("loaded\t%d %d %d\n", result, runs ? *runs : -9, inner ? *inner : -9);
  return 0;
}
"""

THREADS = COMMON + r"""
#include <stdlib.h>

static pthread_once_t *once;
static volatile int busy, overlaps, child_runs, parent_runs, early;
static volatile pid_t set_up_for;
static pthread_barrier_t gate;

static void on_child(int) {}

static void install() {
  if (__atomic_add_fetch(&busy, 1, __ATOMIC_SEQ_CST) != 1) __atomic_add_fetch(&overlaps, 1, __ATOMIC_SEQ_CST);
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  act.sa_flags = SA_RESTART;
  sigaction(SIGCHLD, &act, NULL);
  usleep(200);
  pid_t me = (pid_t)syscall(SYS_getpid);
  set_up_for = me;
  __atomic_add_fetch(me == getpgrp() ? &parent_runs : &child_runs, 1, __ATOMIC_SEQ_CST);
  __atomic_sub_fetch(&busy, 1, __ATOMIC_SEQ_CST);
}

static void *starter(void *delay) {
  pthread_barrier_wait(&gate);
  usleep((unsigned)(size_t)delay);
  pid_t pid = vfork();
  if (pid == 0) {
    pthread_once(once, install);
    _exit(0);
  }
  while (waitpid(pid, NULL, 0) < 0) {}
  return NULL;
}

static void *caller(void *delay) {
  pthread_barrier_wait(&gate);
  usleep((unsigned)(size_t)delay);
  pthread_once(once, install);
  if (set_up_for != getpid()) __atomic_add_fetch(&early, 1, __ATOMIC_SEQ_CST);
  return NULL;
}

int main(int, char **argv) {
  setpgid(0, 0);
  int rounds = atoi(argv[1]), wrong = 0, borrowed = 0;
  for (int i = 0; i < rounds; i++) {
    pthread_once_t control = PTHREAD_ONCE_INIT;
    once = &control;
    set_up_for = 0;
    child_runs = parent_runs = 0;
    pthread_t threads[6];
    pthread_barrier_init(&gate, NULL, 6);
    for (int t = 0; t < 6; t++)
      pthread_create(&threads[t], NULL, t < 2 ? starter : caller, (void *)(size_t)(t * (i % 100) * (t == 1 ? 8 : 1)));
    for (int t = 0; t < 6; t++) pthread_join(threads[t], NULL);
    pthread_once(once, install);
    wrong += parent_runs != 1;
    borrowed += child_runs > 0;
    pthread_barrier_destroy(&gate);
  }
  printf("overlaps\t%d\nearly\t%d\nwrong\t%d\nborrowed\t%d\n", overlaps, early, wrong, borrowed > 0);
  return 0;
}
"""


class NativeHookVforkOnceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.cxx = shutil.which("gcc"), shutil.which("g++")
        if not cls.cc or not cls.cxx:
            raise unittest.SkipTest("no host compiler")
        flags = re.search(r'"\$cc" (.*?) -Wl', (HOOK.parent / "build.sh").read_text(), re.S).group(1)
        cls.flags = flags.replace("\\\n", " ").split()
        cls.tmp = tempfile.TemporaryDirectory()
        cls.dir = Path(cls.tmp.name)
        (cls.dir / "shim.c").write_text(shim())
        cls.hook = cls.dir / "shim.so"
        cls.slow_hook = cls.dir / "slow.so"
        slow = shim().replace(RESET, "{ " + RESET + " usleep(400); }")
        assert slow != shim()
        (cls.dir / "slow.c").write_text(slow)
        for out, source in ((cls.hook, "shim.c"), (cls.slow_hook, "slow.c")):
            subprocess.run([cls.cc, *cls.flags, "-o", str(out), str(cls.dir / source), "-ldl"], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def build(self, name, source, *flags):
        (self.dir / (name + ".cpp")).write_text(source)
        out = self.dir / name
        subprocess.run([self.cxx, "-std=c++17", "-O1", "-pthread", *flags, "-o", str(out), str(self.dir / (name + ".cpp")),
                        "-ldl"], check=True)
        return out

    def run_probe(self, program, *args, preload=(), parents=True, hook=None):
        env = {k: v for k, v in os.environ.items() if k != "DD_PARENTS"}
        env["LD_PRELOAD"] = ":".join(map(str, (hook or self.hook, *preload)))
        if parents:
            env["DD_PARENTS"] = "/none"
        out = subprocess.run([str(program), *map(str, args)], env=env, capture_output=True, text=True, timeout=120)
        self.assertEqual(0, out.returncode, out.stdout + out.stderr)
        return dict(line.split("\t", 1) for line in out.stdout.splitlines() if "\t" in line)

    def test_a_handler_set_up_in_a_vfork_child_reaches_the_parent(self):
        program = self.build("parent", PARENT)
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"shared": "1", "inherited": "0", "runs": "2", "default": "1", "handled": "1", "kept": "1",
                                  "copy": "1", "raw": "1"}, self.run_probe(program, parents=parents))

    def test_a_copy_of_the_child_keeps_its_handler_and_a_copy_of_the_parent_sets_it_up(self):
        program = self.build("copies", COPIES)
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"child": "11 11 11 11", "untouched": "0", "parent": "111 111", "reset": "0", "signals": "1 1"},
                                 self.run_probe(program, parents=parents))

    def test_setup_left_by_an_exception_or_a_cancelled_thread_can_be_tried_again(self):
        self.assertEqual({"caught": "2", "tries": "3", "cancelled": "1", "after": "1"},
                         self.run_probe(self.build("leaving", LEAVING)))

    def test_setup_works_before_the_hook_starts_and_while_a_library_loads(self):
        early = self.build("early.so", EARLY_LIB, "-shared", "-fPIC", "-Wl,-Bsymbolic")
        late = shutil.copy(early, self.dir / "late.so")
        self.assertEqual({"early_started": "0", "early_runs": "1", "early_result": "0", "loaded": "0 1 0"},
                         self.run_probe(self.build("early", EARLY), late, preload=(early,)))

    def test_threads_never_run_setup_together_or_return_before_the_parent_has_it(self):
        program = self.build("threads", THREADS)
        for hook in (self.hook, self.slow_hook):
            with self.subTest(hook=hook.name):
                self.assertEqual({"overlaps": "0", "early": "0", "wrong": "0", "borrowed": "1"},
                                 self.run_probe(program, 2000, hook=hook))


if __name__ == "__main__":
    unittest.main()
