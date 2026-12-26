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


TAKE = "        if (ddnatv_memory_owner() || ddnatv_keeps_sigchld()) ddnatv_set_sigchld(&left);\n"
LEAVE = "            get_real_sigaction()(SIGCHLD, NULL, &slot->act);\n"
LEAVE_IN_HALVES = """    struct sigaction act;
    get_real_sigaction()(SIGCHLD, NULL, &act);
    slot->act.sa_handler = act.sa_handler;
    ddnatv_test_halfway();
    slot->act.sa_mask = act.sa_mask;
    slot->act.sa_flags = act.sa_flags;
"""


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
void ddnatv_test_fill(int busy) {
  for (int i = 0; i < DDNATV_LEFT_SLOTS; i++) g_left[i].busy = busy;
}
static void ddh_reap_unclaimed(void) {}
static void ddnatv_interrupt_wait(void) {}
static int ddh_listed(const char *list, const char *name, char *const argv[]) { (void)list; (void)name; (void)argv; return 0; }
__attribute__((constructor)) static void start(void) {
  ddnatv_manage_sigchld();
  ddnatv_test_started = 1;
}
"""

COMMON = r"""
#include <dlfcn.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

typedef void (*handler_fn)(int);
static char stack[65536] __attribute__((aligned(16)));

static handler_fn handle(handler_fn handler, int flags = 0) {
  struct sigaction act, old;
  memset(&act, 0, sizeof(act));
  act.sa_handler = handler;
  act.sa_flags = flags;
  return sigaction(SIGCHLD, &act, &old) == 0 ? old.sa_handler : SIG_ERR;
}

static handler_fn now() {
  struct sigaction act;
  return sigaction(SIGCHLD, NULL, &act) == 0 ? act.sa_handler : SIG_ERR;
}

static pid_t copied(int raw) { return raw ? (pid_t)syscall(SYS_clone, SIGCHLD, NULL, NULL, NULL, 0) : fork(); }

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
"""

PARENT = COMMON + r"""
static pthread_once_t once = PTHREAD_ONCE_INIT;
static handler_fn before;
static volatile sig_atomic_t calls;
static volatile int runs, shared, inherited;

static void on_child(int) { calls = calls + 1; }

static void install() {
  before = handle(on_child);
  runs = runs + 1;
}

static int calls_for_a_child() {
  int seen = calls;
  pid_t pid = fork();
  if (pid == 0) _exit(0);
  ended(pid);
  return calls - seen;
}

static int runs_in_a_copy(int raw, pthread_once_t *control) {
  pid_t pid = copied(raw);
  if (pid == 0) {
    int seen = runs;
    pthread_once(control, install);
    pthread_once(control, install);
    _exit(runs - seen);
  }
  return ended(pid);
}

int main() {
  pid_t pid = vfork();
  if (pid == 0) {
    shared = 1;
    pthread_once(&once, install);
    inherited = runs_in_a_copy(0, &once);
    _exit(0);
  }
  ended(pid);
  pthread_once(&once, install);
  pthread_once(&once, install);
  printf("shared\t%d\ninherited\t%d\nruns\t%d\n", shared, inherited, runs);
  printf("default\t%d\nhandled\t%d\n", before == SIG_DFL, calls_for_a_child());
  pid = vfork();
  if (pid == 0) {
    handle(SIG_DFL);
    _exit(0);
  }
  ended(pid);
  printf("kept\t%d\n", calls_for_a_child());
  pthread_once_t fresh = PTHREAD_ONCE_INIT;
  printf("copy\t%d\n", runs_in_a_copy(0, &fresh));
  printf("raw\t%d\n", runs_in_a_copy(1, &fresh));
  return 0;
}
"""

SHARING = COMMON + r"""
#include <sys/resource.h>

static volatile int seen, kept;
static pthread_once_t inner = PTHREAD_ONCE_INIT;
static handler_fn old[3];

template <int N> static void on_child(int) {}

template <int N> static void install() { old[N] = handle(on_child<N>); }

static void nothing() {}

static void nested() {
  install<1>();
  pthread_once(&inner, install<2>);
}

static void by_signal() { signal(SIGCHLD, on_child<0>); }

static int resets(void *) {
  handle(SIG_DFL);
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
  static pthread_once_t once[9];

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
  handle(SIG_DFL);

  in_a_child(&once[1], install<0>);
  pid = vfork();
  if (pid == 0) {
    pid_t copy = copied(1);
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
  handle(SIG_DFL);

  in_a_child(&once[2], install<0>);
  in_a_child(&once[3], nested);
  pthread_once(&once[3], nested);
  printf("nested\t%d %d %d\n", old[1] == on_child<0>, old[2] == on_child<1>, now() == on_child<2>);
  handle(SIG_DFL);

  in_a_child(&once[7], install<0>);
  pid = vfork();
  if (pid == 0) {
    handle(SIG_IGN);
    pthread_once(&once[8], nothing);
    kept = now() == SIG_IGN;
    _exit(0);
  }
  ended(pid);
  pthread_once(&once[7], install<0>);
  printf("unrelated\t%d %d\n", kept, now() == on_child<0>);
  handle(SIG_DFL);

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
  handle(SIG_DFL);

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
    handle(SIG_DFL);
  }
  printf("grown\t%ld\n", pages() - size);
  return 0;
}
"""

COPIES = COMMON + r"""

static pthread_once_t once = PTHREAD_ONCE_INIT;
static volatile int runs;
static volatile sig_atomic_t calls;

static void on_child(int) { calls = calls + 1; }

static void install() {
  handle(on_child);
  runs = runs + 1;
}

static int has_handler() { return now() == on_child; }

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
    ended(child);
    _exit((runs - seen) * 100 + handler * 10 + (calls - before));
  }
  return ended(pid);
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
  ended(pid);
  printf("child\t%d %d %d %d\n", from_child[0], from_child[1], from_child[2], from_child[3]);
  int by_fork = in_a_copy(0, 1), by_clone = in_a_copy(1, 1);
  printf("parent\t%d %d\n", by_fork, by_clone);
  printf("asked\t%d\n", has_handler());
  pid = vfork();
  if (pid == 0) {
    handle(SIG_DFL);
    pid_t copy = fork();
    if (copy == 0) _exit(has_handler());
    reset = ended(copy);
    static pthread_once_t second = PTHREAD_ONCE_INIT;
    pthread_once(&second, install);
    handle(SIG_DFL);
    for (int raw = 0; raw < 2; raw++) {
      copy = copied(raw);
      if (copy == 0) {
        pthread_once(&second, install);
        _exit(has_handler());
      }
      reset = reset * 10 + ended(copy);
    }
    _exit(0);
  }
  ended(pid);
  pid = clone(shares_signals, stack + sizeof(stack), CLONE_VM | CLONE_SIGHAND | SIGCHLD, NULL);
  ended(pid);
  int before = calls, shared = has_handler();
  pid = fork();
  if (pid == 0) _exit(0);
  ended(pid);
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
static handler_fn old[count];
static volatile sig_atomic_t calls;
static volatile int runs;

template <int N> static void handler(int sig) {
  calls = calls + 1;
  if (old[N] != SIG_DFL && old[N] != SIG_IGN) old[N](sig);
}

template <int N> static void install() {
  old[N] = handle(handler<N>);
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
    ended(pid);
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
static void install() { handle(on_child); }

static void *caller(void *) {
  pthread_once(once, install);
  return NULL;
}

int main() {
  int right = 0;
  for (int i = 0; i < 100; i++) {
    pthread_once_t control = PTHREAD_ONCE_INIT;
    once = &control;
    in_a_child(once, install);
    pthread_t thread;
    pthread_create(&thread, NULL, caller, NULL);
    usleep((unsigned)(i * 10));
    pid_t pid = copied(1);
    if (pid == 0) {
      alarm(5);
      pthread_once(once, install);
      handler_fn own = now();
      _exit(own == on_child || own == SIG_DFL ? 0 : 1);
    }
    right += ended(pid) == 0;
    pthread_join(thread, NULL);
    handle(SIG_DFL);
  }
  printf("right\t%d\n", right);
  return 0;
}
"""

INTERRUPTED = COMMON + r"""
#include <sys/time.h>

static volatile sig_atomic_t ticks;

static void on_child(int) {}
static void install() { handle(on_child); }

static void on_tick(int) {
  now();
  ticks = ticks + 1;
}

int main() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_tick;
  act.sa_flags = SA_RESTART;
  sigaction(SIGALRM, &act, NULL);
  struct itimerval every = {{0, 150}, {0, 150}};
  setitimer(ITIMER_REAL, &every, NULL);
  int right = 0;
  for (int i = 0; i < 100; i++) {
    pthread_once_t control = PTHREAD_ONCE_INIT;
    in_a_child(&control, install);
    pthread_once(&control, install);
    right += now() == on_child;
    handle(SIG_DFL);
  }
  printf("right\t%d\nticked\t%d\n", right, ticks > 0);
  return 0;
}
"""
RAW = COMMON + r"""
static pthread_once_t first = PTHREAD_ONCE_INIT, second = PTHREAD_ONCE_INIT;
static volatile int ran, inherited;

template <int N> static void on_child(int) { ran = N; }
template <int N> static void install() { handle(on_child<N>); }

static int runs_now() {
  ran = 9;
  raise(SIGCHLD);
  return ran;
}

int main() {
  handle(on_child<0>);
  in_a_child(&first, install<1>);
  pid_t pid = copied(1);
  if (pid == 0) {
    pthread_once(&first, install<1>);
    _exit(runs_now());
  }
  printf("waiting\t%d\n", ended(pid));
  pthread_once(&first, install<1>);
  pid = vfork();
  if (pid == 0) {
    pid_t copy = copied(1);
    if (copy == 0) {
      in_a_child(&second, install<2>);
      pthread_once(&second, install<2>);
      _exit(runs_now());
    }
    inherited = ended(copy);
    _exit(0);
  }
  ended(pid);
  printf("own_child\t%d\n", inherited);
  return 0;
}
"""

LAPPED = COMMON + r"""
static pthread_once_t held = PTHREAD_ONCE_INIT, full = PTHREAD_ONCE_INIT, others[40];
static volatile int paused, go, runs;
static volatile pid_t writer;

template <int N> static void on_child(int) {}

template <int N> static void install() {
  struct sigaction act;
  memset(&act, 0, sizeof(act));
  act.sa_handler = on_child<N>;
  sigaddset(&act.sa_mask, N);
  sigaction(SIGCHLD, &act, NULL);
}

extern "C" void ddnatv_test_halfway() {
  if ((pid_t)syscall(SYS_getpid) != writer) return;
  paused = 1;
  while (!go) usleep(200);
}

static void *starter(void *) {
  pid_t pid = vfork();
  if (pid == 0) {
    writer = (pid_t)syscall(SYS_getpid);
    pthread_once(&held, install<SIGUSR1>);
    _exit(0);
  }
  ended(pid);
  return NULL;
}

static void counted() {
  install<SIGUSR1>();
  runs = runs + 1;
}

int main() {
  void (*fill)(int) = (void (*)(int))dlsym(RTLD_DEFAULT, "ddnatv_test_fill");
  alarm(20);
  fill(1);
  in_a_child(&full, counted);
  pthread_once(&full, counted);
  printf("full\t%d %d\n", runs, now() == SIG_DFL);
  fill(0);
  pthread_t thread;
  pthread_create(&thread, NULL, starter, NULL);
  while (!paused) usleep(200);
  for (auto &other : others) in_a_child(&other, install<SIGUSR2>);
  go = 1;
  pthread_join(thread, NULL);
  struct sigaction act;
  sigaction(SIGCHLD, NULL, &act);
  int first = act.sa_handler == on_child<SIGUSR1>;
  printf("whole\t%d\n", (first || act.sa_handler == on_child<SIGUSR2>) &&
         sigismember(&act.sa_mask, first ? SIGUSR1 : SIGUSR2) && !sigismember(&act.sa_mask, first ? SIGUSR2 : SIGUSR1));
  return 0;
}
"""

THREADS = COMMON + r"""
static pthread_once_t *once;
static volatile int runs, child_runs, early;
static __thread volatile sig_atomic_t calls;
static pthread_barrier_t gate;

static void on_child(int) { calls = calls + 1; }

static void install() {
  handle(on_child, SA_RESTART);
  usleep((unsigned)(rand() & 127));
  __atomic_add_fetch(&runs, 1, __ATOMIC_SEQ_CST);
  if ((pid_t)syscall(SYS_getpid) != getpgrp()) __atomic_add_fetch(&child_runs, 1, __ATOMIC_SEQ_CST);
}

static void *starter(void *delay) {
  pthread_barrier_wait(&gate);
  if (delay) usleep((unsigned)(size_t)delay);
  in_a_child(once, install);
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
    handle(SIG_DFL);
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
        source = shim()
        assert source.count(TAKE) == source.count(LEAVE) == 1
        cls.hook = cls.build_hook("shim", source)
        cls.slow_hook = cls.build_hook("slow", source.replace(TAKE, "        usleep(400);\n" + TAKE + "        usleep(400);\n"))
        cls.halfway_hook = cls.build_hook("halfway", "void ddnatv_test_halfway(void);\n" + source.replace(LEAVE, LEAVE_IN_HALVES))

    @classmethod
    def build_hook(cls, name, source):
        (cls.dir / (name + ".c")).write_text(source)
        out = cls.dir / (name + ".so")
        subprocess.run([cls.cc, *cls.flags, "-o", str(out), str(cls.dir / (name + ".c")), "-ldl"], check=True)
        return out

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
                                  "unrelated": "1 1", "no_memory": "1", "grown": "0"}, self.run_probe(program, parents=parents))

    def test_every_handler_of_a_long_chain_reaches_the_parent(self):
        program = self.build("chain", CHAIN)
        for children in ("one", "1 each"):
            for parents in (True, False):
                with self.subTest(children=children, parents=parents):
                    self.assertEqual({"runs": "40", "calls": "40"}, self.run_probe(program, children, parents=parents))

    def test_a_raw_copy_made_during_a_hand_over_finishes_with_the_new_or_the_default_action(self):
        self.assertEqual({"right": "100"}, self.run_probe(self.build("held", HELD), hook=self.slow_hook))

    def test_a_signal_handler_may_ask_for_the_action_while_its_thread_takes_it(self):
        self.assertEqual({"right": "100", "ticked": "1"},
                         self.run_probe(self.build("interrupted", INTERRUPTED), hook=self.slow_hook))

    def test_a_raw_copy_ends_with_the_action_it_would_have_without_the_hand_over(self):
        program = self.build("raw", RAW)
        for parents, waiting, own_child in ((True, "1", "2"), (False, "0", "1")):
            with self.subTest(parents=parents):
                self.assertEqual({"waiting": waiting, "own_child": own_child}, self.run_probe(program, parents=parents))

    def test_paused_and_lost_writers_neither_mix_actions_nor_block_a_setup(self):
        program = self.build("lapped", LAPPED, "-rdynamic")
        for parents in (True, False):
            with self.subTest(parents=parents):
                self.assertEqual({"full": "1 1", "whole": "1"}, self.run_probe(program, hook=self.halfway_hook, parents=parents))

    def test_no_thread_returns_before_the_parent_has_the_handler_and_setup_runs_once(self):
        program = self.build("threads", THREADS)
        for hook in (self.hook, self.slow_hook):
            for parents in (True, False):
                with self.subTest(hook=hook.name, parents=parents):
                    self.assertEqual({"early": "0", "wrong": "0"}, self.run_probe(program, 2000, hook=hook, parents=parents))


if __name__ == "__main__":
    unittest.main()
