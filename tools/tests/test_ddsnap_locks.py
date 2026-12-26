from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define _GNU_SOURCE
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>
#include <sys/mman.h>

static int noted(void *page) {
  nlocks = 0;
  note_locks((uintptr_t)page, page, 8192);
  return nlocks;
}

static void *make(char *at, int type) {
  pthread_mutexattr_t a;
  pthread_mutexattr_init(&a);
  pthread_mutexattr_settype(&a, type);
  pthread_mutex_init((pthread_mutex_t *)at, &a);
  return at;
}

int main(void) {
  char *page = mmap(NULL, 8192, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  int32_t self = (int32_t)syscall(SYS_gettid);
  nthreads = 2;
  threads[0].tid = self + 1;
  threads[0].ctid = 8;
  threads[1].tid = self;
  threads[1].ctid = 8;
  vmas = calloc(1, sizeof(*vmas));
  vmas[0].start = (uintptr_t)page;
  vmas[0].end = vmas[0].start + 8192;
  vmas[0].prot = PROT_READ | PROT_WRITE;
  nvmas = 1;

  pthread_mutex_t *recursive = make(page + 64, PTHREAD_MUTEX_RECURSIVE);
  pthread_mutex_t *checked = make(page + 256, PTHREAD_MUTEX_ERRORCHECK);
  pthread_mutex_t *plain = make(page + 512, PTHREAD_MUTEX_NORMAL);
  pthread_rwlock_t *rw = (pthread_rwlock_t *)(page + 1024);
  pthread_rwlock_init(rw, NULL);
  assert(noted(page) == 0);

  pthread_mutex_lock(plain);
  assert(noted(page) == 0);
  pthread_mutex_lock(recursive);
  pthread_mutex_lock(recursive);
  pthread_mutex_lock(checked);
  pthread_rwlock_wrlock(rw);
  assert(noted(page) == 3);
  for (int i = 0; i < nlocks; i++) {
    assert(locks[i].thread == 1);
    assert(*(int32_t *)locks[i].owner == self);
    *(int32_t *)locks[i].owner = self + 7;
  }
  new_tids[0] = self + 9;
  new_tids[1] = self;
  hand_over_locks();

  assert(pthread_mutex_trylock(recursive) == 0);
  for (int i = 0; i < 3; i++) assert(pthread_mutex_unlock(recursive) == 0);
  assert(pthread_mutex_lock(checked) == EDEADLK);
  assert(pthread_mutex_unlock(checked) == 0);
  assert(pthread_rwlock_unlock(rw) == 0);
  assert(pthread_rwlock_tryrdlock(rw) == 0);
  assert(noted(page) == 0);

  pthread_mutex_lock(recursive);
  threads[1].ctid = 0;
  assert(noted(page) == 0);
  return 0;
}
"""

OWN_TIDS = r"""
#define _GNU_SOURCE
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>
#include <fcntl.h>
#include <sys/mman.h>

static int gate[2];

static void *thread(void *at) {
  struct snap_thread *t = at;
  t->tls = (uintptr_t)__builtin_thread_pointer();
  t->tid = (int32_t)syscall(SYS_gettid);
  char c;
  write(gate[1], "x", 1);
  while (t->tid) usleep(1000);
  return NULL;
}

int main(void) {
  target = getpid();
  mem_fd = open("/proc/self/mem", O_RDONLY);
  assert(mem_fd >= 0 && pipe(gate) == 0);
  threads[0].tls = (uintptr_t)__builtin_thread_pointer();
  threads[0].tid = target;
  pthread_t p;
  assert(pthread_create(&p, NULL, thread, &threads[1]) == 0);
  char c;
  assert(read(gate[0], &c, 1) == 1);
  nthreads = 2;
  assign_ctids();
  uint64_t main_word = threads[0].ctid, other_word = threads[1].ctid;
  assert(main_word && *(int32_t *)main_word == target);
  assert(other_word && *(int32_t *)other_word == threads[1].tid);

  // A thread made without glibc has its id nowhere near its thread pointer.
  long page = sysconf(_SC_PAGESIZE);
  char *bare = mmap(NULL, 2 * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  threads[0].ctid = threads[1].ctid = 0;
  threads[2].tid = target + 100;
  threads[2].tls = (uintptr_t)bare + 2 * CTID_WINDOW - 16;
  nthreads = 3;
  assign_ctids();
  assert(threads[0].ctid == main_word && threads[1].ctid == other_word && !threads[2].ctid);

  // Alone with the main thread, a word that looks like its id does not win.
  ((int32_t *)(threads[2].tls))[-1] = threads[2].tid;
  threads[0].ctid = threads[2].ctid = 0;
  int32_t other = threads[1].tid;
  threads[1].tid = other + 1;
  assign_ctids();
  assert(threads[0].ctid == main_word && !threads[2].ctid);

  // A glibc thread whose block names another thread is still joined; a bare one has no join state.
  threads[0].ctid = threads[1].ctid = 0;
  assign_ctids();
  assert(!threads[1].ctid);
  int32_t *state = (int32_t *)(threads[1].tls - 0x2f8), was = *state;
  *state = 2;
  assign_cleartids(0x2f8);
  assert(threads[1].ctid == other_word && threads[1].cleartid == (uintptr_t)state);
  assert(threads[0].cleartid == threads[0].tls - 0x2f8 && !threads[2].ctid && !threads[2].cleartid);
  *state = was;

  // Nothing mapped before the page the block is in.
  threads[0].tid = target;
  threads[0].tls = (uintptr_t)bare + page + 1024;
  *(int32_t *)(threads[0].tls - 512) = target;
  munmap(bare, page);
  nthreads = 1;
  threads[0].ctid = 0;
  assign_ctids();
  assert(threads[0].ctid == threads[0].tls - 512);
  threads[1].tid = 0;
  pthread_join(p, NULL);
  return 0;
}
"""


class DdsnapLocksTest(unittest.TestCase):
    def test_a_lock_held_across_a_save_still_belongs_to_its_thread(self):
        self.check(PROGRAM)

    def test_a_thread_without_glibc_does_not_hide_where_the_others_keep_their_ids(self):
        self.check(OWN_TIDS)

    def check(self, program):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "locks.c"
            src.write_text(program)
            exe = Path(tmp) / "locks"
            subprocess.run([cc, "-O1", "-w", "-pthread", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
