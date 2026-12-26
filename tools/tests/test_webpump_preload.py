import os
from pathlib import Path
import platform
import shutil
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"


def runner():
    if platform.machine() in ("aarch64", "arm64") and shutil.which("gcc"):
        return "gcc", []
    if shutil.which("aarch64-linux-gnu-gcc") and shutil.which("qemu-aarch64") and Path("/usr/aarch64-linux-gnu").is_dir():
        return "aarch64-linux-gnu-gcc", ["qemu-aarch64", "-cpu", "neoverse-n1", "-L", "/usr/aarch64-linux-gnu"]
    return None, None

FAKE_CEF = r"""
#define _GNU_SOURCE
#include <fcntl.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static pthread_mutex_t m = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
static int64_t due = -1;
static int xfds[2];
static bool (*watch)(void *, void *);

static int64_t now(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static int post(int64_t delay_ns) {
  pthread_mutex_lock(&m);
  due = now() + delay_ns;
  pthread_cond_signal(&cv);
  pthread_mutex_unlock(&m);
  return 1;
}

int cef_post_delayed_task(int thread, void *task, int64_t ms) { (void)thread; (void)task; return post(ms * 1000000LL); }
int cef_post_task(int thread, void *task) { (void)thread; (void)task; return post(0); }

typedef struct { char *str; size_t length; void (*dtor)(char *); } cef_string;
int cef_string_utf8_cmp(const cef_string *a, const cef_string *b) {
  int differs = memcmp(a->str, b->str, a->length < b->length ? a->length : b->length);
  return differs ? differs : (int)a->length - (int)b->length;
}

int fake_pushes;
void TSQueueBase_Push(void *queue, void *node) { (void)queue; (void)node; __atomic_add_fetch(&fake_pushes, 1, __ATOMIC_SEQ_CST); }

void fake_loop(void (*run)(void), int64_t ms) {
  int64_t until = now() + ms * 1000000LL;
  for (;;) {
    pthread_mutex_lock(&m);
    while (due < 0 || now() < due) {
      int64_t wake = due < 0 || due > until ? until : due;
      if (now() >= until) { pthread_mutex_unlock(&m); return; }
      struct timespec ts;
      clock_gettime(CLOCK_MONOTONIC, &ts);
      int64_t left = wake - now();
      if (left < 0) left = 0;
      ts.tv_sec += left / 1000000000LL;
      ts.tv_nsec += left % 1000000000LL;
      if (ts.tv_nsec >= 1000000000L) ts.tv_sec++, ts.tv_nsec -= 1000000000L;
      pthread_cond_timedwait(&cv, &m, &ts);
    }
    due = -1;
    pthread_mutex_unlock(&m);
    run();
  }
}

void **SDL_GetWindows(int *count) { void **w = malloc(sizeof *w); w[0] = (void *)1; *count = 1; return w; }
uint32_t SDL_GetWindowProperties(void *window) { (void)window; return 1; }
void *SDL_GetPointerProperty(uint32_t props, const char *name, void *fallback) { (void)props; (void)name; (void)fallback; return (void *)2; }
void SDL_free(void *p) { free(p); }
bool SDL_AddEventWatch(bool (*f)(void *, void *), void *user) { (void)user; watch = f; return true; }
int XConnectionNumber(void *display) { (void)display; return xfds[0]; }
void fake_x_traffic(void) { if (write(xfds[1], "x", 1) < 0) {} }
void fake_x_drain(void) { char b[64]; while (read(xfds[0], b, sizeof b) > 0) {} }
void fake_sdl_event(uint32_t type) { if (watch) watch(NULL, &type); }

__attribute__((constructor)) static void init(void) {
  pthread_condattr_t a;
  pthread_condattr_init(&a);
  pthread_condattr_setclock(&a, CLOCK_MONOTONIC);
  pthread_cond_init(&cv, &a);
  if (pipe2(xfds, O_NONBLOCK)) abort();
}
"""

WEBHELPER = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

int cef_post_delayed_task(int thread, void *task, int64_t ms);
void TSQueueBase_Push(void *queue, void *node);
void fake_loop(void (*run)(void), int64_t ms);
void fake_x_traffic(void);
void fake_x_drain(void);
void fake_sdl_event(uint32_t type);
extern int fake_pushes;

static int task, runs;
static int64_t mark, hit;

static int64_t now(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void pump(void) {
  runs++;
  int64_t m = __atomic_load_n(&mark, __ATOMIC_SEQ_CST);
  if (m && !hit) hit = now();
  fake_x_drain();
  cef_post_delayed_task(0, &task, 16);
}

static int run(int ms) {
  int before = runs;
  fake_loop(pump, ms);
  return runs - before;
}

static void *push(void *arg) {
  (void)arg;
  usleep(200000);
  __atomic_store_n(&mark, now(), __ATOMIC_SEQ_CST);
  int queue, node;
  TSQueueBase_Push(&queue, &node);
  return NULL;
}

static void *x_traffic(void *arg) {
  (void)arg;
  usleep(200000);
  __atomic_store_n(&mark, now(), __ATOMIC_SEQ_CST);
  fake_x_traffic();
  return NULL;
}

static long latency_ms(void *(*act)(void *)) {
  pthread_t t;
  mark = 0;
  hit = 0;
  pthread_create(&t, NULL, act, NULL);
  run(700);
  pthread_join(t, NULL);
  if (!mark || !hit) return -1;
  return (long)((hit - mark) / 1000000);
}

typedef struct { char *str; size_t length; void (*dtor)(char *); } cef_string;
int cef_string_utf8_cmp(const cef_string *a, const cef_string *b);

static int is(char *type, char *wanted) {
  cef_string a = {type, strlen(type), NULL}, b = {wanted, strlen(wanted), NULL};
  return cef_string_utf8_cmp(&a, &b) == 0;
}

static int counts(void) {
  int (*restored)(int) = (int (*)(int))dlsym(RTLD_DEFAULT, "dd_pidmap_arm");
  if (!restored) return 2;
  printf("started %d\n", is("gpu-process", "gpu-process"));
  restored(-1);
  printf("renderer %d\n", is("renderer", "gpu-process"));
  printf("other %d\n", is("disabled", "disabled"));
  printf("loaded %d\n", is("gpu-process", "gpu-process"));
  printf("crashed %d\n", is("gpu-process", "gpu-process"));
  restored(-1);
  printf("loaded_again %d\n", is("gpu-process", "gpu-process"));
  printf("crashed_again %d\n", is("gpu-process", "gpu-process"));
  return 0;
}

int main(int argc, char **argv) {
  if (argc > 1 && !strcmp(argv[1], "counts")) return counts();
  pump();
  run(1600);
  printf("idle %d\n", run(2000));
  printf("push_ms %ld\n", latency_ms(push));
  run(1400);
  printf("x_ms %ld\n", latency_ms(x_traffic));
  run(1400);
  fake_sdl_event(0x400);
  printf("event %d\n", run(500));
  printf("pushes %d\n", fake_pushes);
  if (argc > 1) run(atoi(argv[1]));
  return 0;
}
"""

TIER = r"""
int pushed;
void TSQueueBase_Push(void *queue, void *node) { (void)queue; (void)node; pushed++; }
"""

CALLER = r"""
void TSQueueBase_Push(void *queue, void *node);
extern int pushed;
int call_push(void) { int q, n; TSQueueBase_Push(&q, &n); return pushed; }
"""

STEAM = r"""
#include <dlfcn.h>
#include <stdio.h>
int main(int argc, char **argv) {
  (void)argc;
  void *lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!lib) return 2;
  int (*call)(void) = (int (*)(void))dlsym(lib, "call_push");
  printf("pushed %d\n", call());
  return 0;
}
"""


class WebpumpPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        for name, text in (("fakecef.c", FAKE_CEF), ("webhelper.c", WEBHELPER), ("tier.c", TIER),
                           ("caller.c", CALLER), ("steam.c", STEAM)):
            (tmp / name).write_text(text)
        cc = cls.cc

        def build(*args):
            subprocess.run([cc, "-O2", "-Wall", *args], check=True)

        build("-shared", "-fPIC", "-pthread", "-o", str(tmp / "libddsession.so"),
              *sorted(str(p) for p in PRELOAD.glob("*.c")), "-ldl")
        build("-shared", "-fPIC", "-pthread", "-o", str(tmp / "libfakecef.so"), str(tmp / "fakecef.c"))
        (tmp / "lazy").mkdir()
        for name, binding in (("steamwebhelper", "now"), ("otherhelper", "now"), ("lazy/steamwebhelper", "lazy")):
            build("-fPIE", "-pie", f"-Wl,-z,{binding},-z,relro", "-pthread", "-o", str(tmp / name),
                  str(tmp / "webhelper.c"), str(tmp / "libfakecef.so"), "-Wl,-rpath," + str(tmp))
        build("-shared", "-fPIC", "-o", str(tmp / "libtier.so"), str(tmp / "tier.c"))
        build("-shared", "-fPIC", "-o", str(tmp / "libcaller.so"), str(tmp / "caller.c"), str(tmp / "libtier.so"),
              "-Wl,-rpath," + str(tmp))
        build("-o", str(tmp / "steam"), str(tmp / "steam.c"), "-ldl")
        cls.dir = tmp

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_program(self, name, *args, **env):
        environ = {k: v for k, v in os.environ.items() if not k.startswith("DD_WEBPUMP")}
        environ.update(env)
        command = [*self.prefix]
        if self.prefix:
            command += ["-E", "LD_PRELOAD=" + str(self.dir / "libddsession.so")]
        else:
            environ["LD_PRELOAD"] = str(self.dir / "libddsession.so")
        for key, value in env.items():
            if self.prefix:
                command += ["-E", f"{key}={value}"]
        result = subprocess.run(command + [str(self.dir / name), *args], env=environ, capture_output=True, text=True,
                                timeout=60)
        self.assertEqual(result.returncode, 0, result.stderr)
        return dict(line.split() for line in result.stdout.splitlines())

    def paced(self):
        if not hasattr(type(self), "browser"):
            type(self).browser = self.run_program("steamwebhelper")
        out = type(self).browser
        self.assertGreaterEqual(int(out["idle"]), 5)
        self.assertGreaterEqual(int(out["idle"]), 5)
        self.assertLess(int(out["idle"]), 20)
        return out

    def test_an_idle_browser_runs_its_frame_task_four_times_a_second(self):
        out = self.paced()
        self.assertGreaterEqual(int(out["idle"]), 5)

    def assert_woken(self, out, key):
        self.assertIn(int(out[key]), range(0, 60))

    def test_a_queue_push_runs_the_held_frame_task_at_once(self):
        out = self.paced()
        self.assert_woken(out, "push_ms")
        self.assertEqual(out["pushes"], "1")

    def test_traffic_on_sdl_connection_runs_the_task_at_the_stock_cadence(self):
        self.assert_woken(self.paced(), "x_ms")

    def test_a_lazily_bound_browser_is_paced_through_its_real_imports(self):
        out = self.run_program("lazy/steamwebhelper")
        self.assertGreaterEqual(int(out["idle"]), 5)
        self.assertLess(int(out["idle"]), 20)
        self.assert_woken(out, "push_ms")
        self.assertEqual(out["pushes"], "1")

    def test_the_gpu_process_a_restored_browser_starts_is_not_counted_as_a_restart(self):
        for name, env in (("steamwebhelper", {}), ("lazy/steamwebhelper", {}), ("steamwebhelper", {"DD_WEBPUMP": "0"})):
            with self.subTest(name=name, env=env):
                out = self.run_program(name, "counts", **env)
                self.assertEqual({"started": "1", "renderer": "0", "other": "1", "loaded": "0", "crashed": "1",
                                  "loaded_again": "0", "crashed_again": "1"}, out)
        self.assertEqual("1", self.run_program("otherhelper", "counts")["loaded"])

    def test_a_stats_file_nobody_reads_does_not_hold_the_frame_task(self):
        fifo = self.dir / "stats.fifo"
        if not fifo.exists():
            os.mkfifo(fifo)
        out = self.run_program("steamwebhelper", DD_WEBPUMP_STATS=str(fifo))
        self.assertGreaterEqual(int(out["idle"]), 5)
        self.assertLess(int(out["idle"]), 20)
        self.assert_woken(out, "push_ms")

    def test_a_stats_file_holds_only_the_latest_snapshot(self):
        stats = self.dir / "stats.txt"
        stats.write_text("old " * 100 + "\n")
        self.run_program("steamwebhelper", "4000", DD_WEBPUMP_STATS=str(stats))
        lines = stats.read_text().splitlines()
        self.assertEqual(1, len(lines), lines)
        record = dict(zip(lines[0].split()[::2], map(int, lines[0].split()[1::2])))
        self.assertGreater(record["ticks"], 0)

    def test_an_sdl_event_restores_the_stock_cadence(self):
        self.assertGreater(int(self.paced()["event"]), 18)

    def test_dd_webpump_0_keeps_the_stock_cadence(self):
        out = self.run_program("steamwebhelper", DD_WEBPUMP="0")
        self.assertGreater(int(out["idle"]), 80)

    def test_other_programs_keep_the_stock_cadence(self):
        out = self.run_program("otherhelper")
        self.assertGreater(int(out["idle"]), 80)

    def test_a_locally_loaded_library_still_reaches_its_own_queue(self):
        out = self.run_program("steam", str(self.dir / "libcaller.so"))
        self.assertEqual(out["pushed"], "1")


if __name__ == "__main__":
    unittest.main()
