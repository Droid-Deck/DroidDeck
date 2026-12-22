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


TAKE = "        ddnatv_set_sigchld(left);\n"


def shim():
    signals = (HOOK / "signals.c").read_text()
    lookup = "static int (*get_real_sigaction(void))(int, const struct sigaction *, struct sigaction *) {"
    return "\n".join([
        SHIM_HEAD,
        (HOOK / "borrowed.c").read_text(),
        between(signals, lookup, "\n}\n") + "\n}\n",
        between(signals, "static struct sigaction g_app_sigchld;", "\nint sigprocmask("),
        SHIM_TAIL,
    ])


SHIM_HEAD = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <sched.h>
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

SHARING = COMMON + r"""
#include <sched.h>
#include <sys/resource.h>

typedef void (*handler_fn)(int);
static volatile int seen;
static pthread_once_t inner = PTHREAD_ONCE_INIT;
static struct sigaction old[3];
static char stack[65536] __attribute__((aligned(16)));

template <int N> static void on_child(int) {}

template <int N> static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child<N>;
  sigaction(SIGCHLD, &act, &old[N]);
}

static void nested() {
  install<1>();
  pthread_once(&inner, install<2>);
}

static void by_signal() { signal(SIGCHLD, on_child<0>); }

static handler_fn now() {
  struct sigaction act;
  sigaction(SIGCHLD, NULL, &act);
  return act.sa_handler;
}

static void reset() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  sigaction(SIGCHLD, &act, NULL);
}

static int ended(pid_t pid) {
  int status = 0;
  while (waitpid(pid, &status, 0) < 0) {}
  return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

static void in_a_child(pthread_once_t *once, void (*init)(void)) {
  pid_t pid = vfork();
  if (pid == 0) {
    pthread_once(once, init);
    _exit(0);
  }
  ended(pid);
}

static int resets(void *) {
  reset();
  return 0;
}

static long pages() {
  long size = 0;
  FILE *file = fopen("/proc/self/statm", "r");
  if (!file || fscanf(file, "%ld", &size) != 1) size = -1;
  if (file) fclose(file);
  return size;
}

int main() {
  static pthread_once_t once[8];

  pid_t pid = vfork();
  if (pid == 0) {
    pthread_once(&once[0], install<0>);
    pid_t below = clone(resets, stack + sizeof(stack), CLONE_VM | CLONE_VFORK | SIGCHLD, NULL);
    ended(below);
    _exit(0);
  }
  ended(pid);
  pthread_once(&once[0], install<0>);
  printf("grandchild\t%d\n", now() == on_child<0>);
  reset();

  in_a_child(&once[1], install<0>);
  pid = vfork();
  if (pid == 0) {
    pid_t copy = (pid_t)syscall(SYS_clone, SIGCHLD, NULL, NULL, NULL, 0);
    if (copy == 0) {
      pthread_once(&once[1], install<0>);
      _exit(now() == SIG_DFL);
    }
    seen = ended(copy);
    _exit(0);
  }
  ended(pid);
  printf("sibling_copy\t%d\n", seen);
  pthread_once(&once[1], install<0>);
  reset();

  in_a_child(&once[2], install<0>);
  in_a_child(&once[3], nested);
  pthread_once(&once[3], nested);
  printf("nested\t%d %d %d\n", old[1].sa_handler == on_child<0>, old[2].sa_handler == on_child<1>, now() == on_child<2>);
  reset();

  in_a_child(&once[4], by_signal);
  handler_fn before = signal(SIGCHLD, on_child<1>);
  pthread_once(&once[4], by_signal);
  printf("signal\t%d %d\n", before == on_child<0>, now() == on_child<1>);
  int (*rt)(int, const struct sigaction *, struct sigaction *, size_t) =
      (int (*)(int, const struct sigaction *, struct sigaction *, size_t))dlsym(RTLD_DEFAULT, "rt_sigaction");
  in_a_child(&once[5], install<0>);
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child<2>;
  int result = rt(SIGCHLD, &act, NULL, 8);
  pthread_once(&once[5], install<0>);
  printf("rt\t%d %d\n", result, now() == on_child<2>);
  reset();

  pid = vfork();
  if (pid == 0) {
    struct rlimit none = {1, 1};
    setrlimit(RLIMIT_AS, &none);
    pthread_once(&once[6], install<0>);
    _exit(0);
  }
  ended(pid);
  pthread_once(&once[6], install<0>);
  printf("no_memory\t%d\n", now() == on_child<0>);

  long size = pages();
  for (int i = 0; i < 500; i++) {
    pthread_once_t fresh = PTHREAD_ONCE_INIT;
    in_a_child(&fresh, install<0>);
    pthread_once(&fresh, install<0>);
    reset();
  }
  printf("grown\t%ld\n", pages() - size);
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
  int by_fork = in_a_copy(0, 1), by_clone = in_a_copy(1, 1);
  printf("parent\t%d %d\n", by_fork, by_clone);
  printf("asked\t%d\n", has_handler());
  pid = vfork();
  if (pid == 0) {
    struct sigaction act;
    memset(&act, 0, sizeof(act));
    sigaction(SIGCHLD, &act, NULL);
    pid_t copy = fork();
    if (copy == 0) _exit(has_handler());
    reset = result(copy);
    static pthread_once_t second = PTHREAD_ONCE_INIT;
    pthread_once(&second, install);
    sigaction(SIGCHLD, &act, NULL);
    for (int raw = 0; raw < 2; raw++) {
      copy = copied(raw);
      if (copy == 0) {
        pthread_once(&second, install);
        _exit(has_handler());
      }
      reset = reset * 10 + result(copy);
    }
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

CHAIN = COMMON + r"""
#include <utility>

static const int count = 40;
static pthread_once_t controls[count];
static struct sigaction old[count];
static volatile sig_atomic_t calls;
static volatile int runs;

template <int N> static void handler(int sig) {
  calls = calls + 1;
  if (old[N].sa_handler != SIG_DFL && old[N].sa_handler != SIG_IGN) old[N].sa_handler(sig);
}

template <int N> static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = handler<N>;
  sigaction(SIGCHLD, &act, &old[N]);
  runs = runs + 1;
}

template <int... N> static void set_up(int each, std::integer_sequence<int, N...>) {
  static void (*const all[])() = {install<N>...};
  for (int i = 0; i < count; i += each) {
    pid_t pid = vfork();
    if (pid == 0) {
      for (int k = i; k < i + each; k++) pthread_once(&controls[k], all[k]);
      _exit(0);
    }
    while (waitpid(pid, NULL, 0) < 0) {}
  }
  pthread_once(&controls[0], all[0]);
}

int main(int, char **argv) {
  set_up(argv[1][0] == '1' ? 1 : count, std::make_integer_sequence<int, count>());
  int before = calls;
  raise(SIGCHLD);
  printf("runs\t%d\ncalls\t%d\n", runs, calls - before);
  return 0;
}
"""

HELD = COMMON + r"""
static pthread_once_t *once;

static void on_child(int) {}

static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  sigaction(SIGCHLD, &act, NULL);
}

static void *caller(void *) {
  pthread_once(once, install);
  return NULL;
}

int main() {
  int ended = 0;
  for (int i = 0; i < 100; i++) {
    pthread_once_t control = PTHREAD_ONCE_INIT;
    once = &control;
    pid_t pid = vfork();
    if (pid == 0) {
      pthread_once(once, install);
      _exit(0);
    }
    while (waitpid(pid, NULL, 0) < 0) {}
    pthread_t thread;
    pthread_create(&thread, NULL, caller, NULL);
    usleep((unsigned)(i * 10));
    pid = (pid_t)syscall(SYS_clone, SIGCHLD, NULL, NULL, NULL, 0);
    if (pid == 0) {
      alarm(5);
      pthread_once(once, install);
      struct sigaction own;
      _exit(sigaction(SIGCHLD, NULL, &own));
    }
    int status = 0;
    while (waitpid(pid, &status, 0) < 0) {}
    ended += WIFEXITED(status) && WEXITSTATUS(status) == 0;
    pthread_join(thread, NULL);
    struct sigaction none;
    memset(&none, 0, sizeof(none));
    sigaction(SIGCHLD, &none, NULL);
  }
  printf("ended\t%d\n", ended);
  return 0;
}
"""

INTERRUPTED = COMMON + r"""
#include <sys/time.h>

static volatile sig_atomic_t ticks;

static void on_child(int) {}

static void on_tick(int) {
  struct sigaction now;
  sigaction(SIGCHLD, NULL, &now);
  ticks = ticks + 1;
}

static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  sigaction(SIGCHLD, &act, NULL);
}

int main() {
  struct sigaction act, now;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_tick;
  act.sa_flags = SA_RESTART;
  sigaction(SIGALRM, &act, NULL);
  struct itimerval every = {{0, 150}, {0, 150}};
  setitimer(ITIMER_REAL, &every, NULL);
  int right = 0;
  for (int i = 0; i < 100; i++) {
    pthread_once_t control = PTHREAD_ONCE_INIT;
    pid_t pid = vfork();
    if (pid == 0) {
      pthread_once(&control, install);
      _exit(0);
    }
    while (waitpid(pid, NULL, 0) < 0) {}
    pthread_once(&control, install);
    right += sigaction(SIGCHLD, NULL, &now) == 0 && now.sa_handler == on_child;
    memset(&now, 0, sizeof(now));
    sigaction(SIGCHLD, &now, NULL);
  }
  printf("right\t%d\nticked\t%d\n", right, ticks > 0);
  return 0;
}
"""

UNRELATED = COMMON + r"""
static volatile int kept, set;

static void on_child(int) {}

static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  sigaction(SIGCHLD, &act, NULL);
}

static void nothing() {}

int main() {
  static pthread_once_t first = PTHREAD_ONCE_INIT, second = PTHREAD_ONCE_INIT;
  pid_t pid = vfork();
  if (pid == 0) {
    pthread_once(&first, install);
    _exit(0);
  }
  while (waitpid(pid, NULL, 0) < 0) {}
  pid = vfork();
  if (pid == 0) {
    struct sigaction none, now;
    memset(&none, 0, sizeof(none));
    none.sa_handler = SIG_IGN;
    sigaction(SIGCHLD, &none, NULL);
    pthread_once(&second, nothing);
    sigaction(SIGCHLD, NULL, &now);
    kept = now.sa_handler == SIG_IGN;
    _exit(0);
  }
  while (waitpid(pid, NULL, 0) < 0) {}
  pthread_once(&first, install);
  struct sigaction now;
  sigaction(SIGCHLD, NULL, &now);
  set = now.sa_handler == on_child;
  printf("kept\t%d\nset\t%d\n", kept, set);
  return 0;
}
"""

THREADS = COMMON + r"""
#include <stdlib.h>

static pthread_once_t *once;
static volatile int runs, child_runs, early;
static __thread volatile sig_atomic_t calls;
static pthread_barrier_t gate;

static void on_child(int) { calls = calls + 1; }

static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child;
  act.sa_flags = SA_RESTART;
  sigaction(SIGCHLD, &act, NULL);
  usleep((unsigned)(rand() & 127));
  __atomic_add_fetch(&runs, 1, __ATOMIC_SEQ_CST);
  if ((pid_t)syscall(SYS_getpid) != getpgrp()) __atomic_add_fetch(&child_runs, 1, __ATOMIC_SEQ_CST);
}

static void *starter(void *delay) {
  pthread_barrier_wait(&gate);
  if (delay) usleep((unsigned)(size_t)delay);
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
  if (delay) usleep((unsigned)(size_t)delay);
  pthread_once(once, install);
  int before = calls;
  raise(SIGCHLD);
  if (calls == before) __atomic_add_fetch(&early, 1, __ATOMIC_SEQ_CST);
  return NULL;
}

int main(int, char **argv) {
  setpgid(0, 0);
  int rounds = atoi(argv[1]), wrong = 0, borrowed = 0;
  for (int i = 0; i < rounds; i++) {
    pthread_once_t control = PTHREAD_ONCE_INIT;
    once = &control;
    runs = child_runs = 0;
    pthread_t threads[6];
    pthread_barrier_init(&gate, NULL, 6);
    for (int t = 0; t < 6; t++)
      pthread_create(&threads[t], NULL, t < 2 ? starter : caller, (void *)(size_t)(t * (i % 100) * (t == 1 ? 8 : 1)));
    for (int t = 0; t < 6; t++) pthread_join(threads[t], NULL);
    wrong += runs != 1;
    borrowed += child_runs;
    pthread_barrier_destroy(&gate);
    struct sigaction none;
    memset(&none, 0, sizeof(none));
    sigaction(SIGCHLD, &none, NULL);
  }
  printf("early\t%d\nwrong\t%d\n", early, wrong);
  fprintf(stderr, "%d of %d in a child\n", borrowed, rounds);
  return borrowed * 10 > rounds ? 0 : 1;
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
        slow = shim().replace(TAKE, "        usleep(400);\n" + TAKE + "        usleep(400);\n")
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
        out = subprocess.run([str(program), *map(str, args)], env=env, capture_output=True, text=True, timeout=40)
        self.assertEqual(0, out.returncode, out.stdout + out.stderr)
        return dict(line.split("\t", 1) for line in out.stdout.splitlines() if "\t" in line)

    def test_a_handler_set_up_in_a_vfork_child_reaches_the_parent(self):
        program = self.build("parent", PARENT)
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"shared": "1", "inherited": "0", "runs": "1", "default": "1", "handled": "1", "kept": "1",
                                  "copy": "1", "raw": "1"}, self.run_probe(program, parents=parents))

    def test_a_copy_of_the_child_keeps_its_handler_and_a_copy_of_the_parent_sets_it_up(self):
        program = self.build("copies", COPIES)
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"child": "11 11 11 11", "parent": "11 11", "asked": "1", "reset": "0", "signals": "1 1"},
                                 self.run_probe(program, parents=parents))

    def test_setup_left_by_an_exception_or_a_cancelled_thread_can_be_tried_again(self):
        self.assertEqual({"caught": "2", "tries": "3", "cancelled": "1", "after": "1"},
                         self.run_probe(self.build("leaving", LEAVING)))

    def test_setup_works_before_the_hook_starts_and_while_a_library_loads(self):
        early = self.build("early.so", EARLY_LIB, "-shared", "-fPIC", "-Wl,-Bsymbolic")
        late = shutil.copy(early, self.dir / "late.so")
        self.assertEqual({"early_started": "0", "early_runs": "1", "early_result": "0", "loaded": "0 1 0"},
                         self.run_probe(self.build("early", EARLY), late, preload=(early,)))

    def test_every_process_that_shares_or_copies_the_memory_sees_the_right_action(self):
        program = self.build("sharing", SHARING)
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"grandchild": "1", "sibling_copy": "1", "nested": "1 1 1", "signal": "1 1", "rt": "0 1",
                                  "no_memory": "1", "grown": "0"}, self.run_probe(program, parents=parents))

    def test_every_handler_of_a_long_chain_reaches_the_parent(self):
        program = self.build("chain", CHAIN)
        for children in ("one", "1 each"):
            for parents in (True, False):
                with self.subTest(children=children, parents=parents):
                    self.assertEqual({"runs": "40", "calls": "40"}, self.run_probe(program, children, parents=parents))

    def test_a_raw_copy_made_while_another_thread_takes_the_handler_does_not_wait_for_it(self):
        self.assertEqual({"ended": "100"}, self.run_probe(self.build("held", HELD), hook=self.slow_hook))

    def test_a_signal_handler_may_ask_for_the_action_while_its_thread_takes_it(self):
        self.assertEqual({"right": "100", "ticked": "1"},
                         self.run_probe(self.build("interrupted", INTERRUPTED), hook=self.slow_hook))

    def test_an_unrelated_setup_leaves_the_childs_own_action_alone(self):
        program = self.build("unrelated", UNRELATED)
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"kept": "1", "set": "1"}, self.run_probe(program, parents=parents))

    def test_no_thread_returns_before_the_parent_has_the_handler_and_setup_runs_once(self):
        program = self.build("threads", THREADS)
        for hook in (self.hook, self.slow_hook):
            for parents in (True, False):
                with self.subTest(hook=hook.name, parents=parents):
                    self.assertEqual({"early": "0", "wrong": "0"}, self.run_probe(program, 2000, hook=hook, parents=parents))


if __name__ == "__main__":
    unittest.main()
