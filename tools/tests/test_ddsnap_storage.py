from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define _GNU_SOURCE
#include <malloc.h>
#include <stdlib.h>
#include <time.h>
static int no_memory;
#define main ddsnap_main
#define nanosleep(...) 0
#define realloc(at, size) (no_memory ? NULL : realloc(at, size))
#include "ddsnap.c"
#undef realloc
#undef main
#include <assert.h>

int main(int argc, char **argv) {
  assert(argc == 3);
  pid_t self = getpid();
  struct { int32_t word[4]; uint64_t memory; } control = {{0}, 700ull << 20};
  uint64_t with = (uint64_t)(uintptr_t)&control, without = 0;
  uint64_t base = save_size(&self, &without, 1);
  assert(base > 0 && base < (512ull << 20));
  uint64_t seen = 0;
  struct iovec l = {&seen, sizeof(seen)}, r = {&control.memory, sizeof(seen)};
  if (process_vm_readv(self, &l, 1, &r, 1, 0) == sizeof(seen)) {
    uint64_t gpu = save_size(&self, &with, 1) - base;
    assert(gpu >= (690ull << 20) && gpu <= (710ull << 20));
  }
  int shared = (int)syscall(SYS_memfd_create, "shared", 0);
  assert(shared >= 0 && ftruncate(shared, 1ll << 30) == 0);
  char *block = calloc(1, 1 << 20);
  memset(block, 1, 1 << 20);
  for (int i = 0; i < 64; i++) assert(pwrite(shared, block, 1 << 20, (off_t)i << 21) == 1 << 20);
  assert(dup(shared) >= 0);
  pid_t twice[2] = {self, self};
  uint64_t files = shared_size(twice, 2);
  assert(files >= (64ull << 20) && files <= (72ull << 20));
  assert(save_size(&self, &without, 1) >= files);
  char kept[256];
  snprintf(kept, sizeof(kept), "%s/replaced", argv[1]);
  int replaced = open(kept, O_RDWR | O_CREAT, 0600);
  assert(replaced >= 0);
  for (int i = 0; i < 48; i++) assert(write(replaced, block, 1 << 20) == 1 << 20);
  void *view = mmap(NULL, 4 << 20, PROT_READ, MAP_PRIVATE, replaced, 0);
  assert(view != MAP_FAILED && unlink(kept) == 0);
  uint64_t held = shared_size(&self, 1);
  assert(held >= files + (48ull << 20) && held <= files + (52ull << 20));
  assert(close(replaced) == 0);
  uint64_t copied = shared_size(&self, 1);
  assert(copied >= files + (4ull << 20) && copied <= files + (8ull << 20));
  assert(munmap(view, 4 << 20) == 0);
  snprintf(kept, sizeof(kept), "%s/state", argv[1]);
  int state = open(kept, O_RDWR | O_CREAT, 0600);
  assert(state >= 0 && ftruncate(state, 4 << 20) == 0);
  uint64_t before = shared_size(&self, 1);
  assert(mmap(NULL, 4 << 20, PROT_READ | PROT_WRITE, MAP_SHARED, state, 0) != MAP_FAILED);
  assert(mmap(NULL, 4 << 20, PROT_READ, MAP_SHARED, state, 0) != MAP_FAILED);
  assert(shared_size(&self, 1) == before + (8ull << 20));
  char table[256], recorded[512];
  snprintf(recorded, sizeof(recorded), "%s/smaps", argv[1]);
  FILE *f = fopen(recorded, "w");
  assert(f);
  fputs("ffff000000001000-ffff000000009000 r--p 00002000 00:01 77 /memfd:kept (deleted)\nRss: 24 kB\nSwap: 4 kB\nSwapPss: 4 kB\n"
        "ffff000000009000-ffff00000000a000 r--p 00000000 00:01 77 /memfd:kept (deleted)\nRss: 4 kB\nSwap: 0 kB\n"
        "ffff00000000a000-ffff00000000c000 rw-s 00000000 00:01 78 /memfd:seen (deleted)\nRss: 8 kB\n"
        "d000-e000 r--p 00000000 08:01 79 /usr/lib/libc.so\nRss: 4 kB\n"
        "10000-14000 r--p 00000000 08:01 80 /usr/lib/old.so (deleted)\n"
        "100000-500000 rw-s 00000000 08:01 81 /var/state\n"
        "500000-900000 r--s 00000000 08:01 81 /var/state\n"
        "a00000-a01000 -w-s 00000000 08:01 82 /var/unread\n"
        "b00000-f01000 r--s 00000000 08:01 83 /var/large\n"
        "1000000-1001000 rw-s 00000000 00:05 84 /dev/kgsl-3d0\n"
        "1001000-1002000 rw-s 00000000 00:05 85 /dmabuf:frame\n", f);
  fclose(f);
  snprintf(table, sizeof(table), "../..%s", recorded);
  struct shared_files views = {0};
  uint64_t copies = 0;
  add_mapped_files(&views, self, table, &copies);
  assert(copies == (8 << 20) + (16 << 10));
  uint64_t system_page = (uint64_t)sysconf(_SC_PAGESIZE);
  assert(views.count == 2 && views.at[0].end == 40 << 10 && object_size(&views.at[0], 0) == 40 << 10);
  assert(views.at[1].size == (8 << 10) / system_page * SAVED_RECORD);
  free_shared_files(&views);
  f = fopen(recorded, "w");
  assert(f);
  fputs("ffff000000001000-ffff000000101000 r--p 00000000 00:01 77 /memfd:kept (deleted)\nRss: 4 kB\nSwap: 0 kB\n"
        "ffff000000101000-ffff000000201000 r--p 00000000 00:01 77 /memfd:kept (deleted)\nRss: 4 kB\nSwap: 0 kB\n"
        "ffff000000201000-ffff000000301000 rw-s 00000000 00:01 77 /memfd:kept (deleted)\nRss: 4 kB\nSwap: 0 kB\n"
        "ffff000000301000-ffff000000401000 rw-s 00000000 00:01 78 /memfd:seen (deleted)\nRss: 4 kB\nSwap: 0 kB\n"
        "ffff000000401000-ffff000000501000 r--p 00000000 00:01 78 /memfd:seen (deleted)\nRss: 4 kB\nSwap: 0 kB\n", f);
  fclose(f);
  views = (struct shared_files){0};
  copies = 0;
  add_mapped_files(&views, self, table, &copies);
  assert(views.count == 2 && copies == (4 << 10) / system_page * SAVED_RECORD);
  free_shared_files(&views);
  int whole = (int)syscall(SYS_memfd_create, "whole", 0);
  assert(whole >= 0 && ftruncate(whole, 8 << 20) == 0 && pwrite(whole, block, 1 << 20, 6 << 20) == 1 << 20);
  struct stat of;
  assert(fstat(whole, &of) == 0);
  note_shared_files(&self, 1);
  int again = held_descriptor(of.st_dev, of.st_ino);
  if (again >= 0) {
    struct snap_vma part = {.start = 0x1000, .end = 0x2000, .prot = PROT_READ, .path = "/memfd:whole (deleted)"};
    struct snap_obj kept_whole = {.dev = of.st_dev, .ino = of.st_ino};
    target = self;
    objdata = (int)syscall(SYS_memfd_create, "objects", 0);
    memfile_fill(&kept_whole, &part, block, 0);
    assert(kept_whole.flags == MEMFILE_SPARSE && kept_whole.size == 8 << 20 && objdata_off == kept_whole.data_len);
    assert(kept_whole.data_len >= 1 << 20 && kept_whole.data_len < (1 << 20) + 4096);
    memset(block, 1, 1 << 20);
    struct snap_obj viewed = {.dev = of.st_dev, .ino = of.st_ino};
    memfile_fill(&viewed, &part, block, 1);
    assert(viewed.flags == MEMFILE_SPARSE && viewed.size == 8 << 20 && viewed.data_len == kept_whole.data_len);
    memset(block, 1, 1 << 20);
  }
  snprintf(kept, sizeof(kept), "/proc/self/fd/%d", whole);
  int named = open(kept, O_PATH);
  assert(named >= 0 && can_read(whole) && !can_read(named) && close(named) == 0);
  snprintf(kept, sizeof(kept), "/proc/self/fd/%d", whole);
  int unread = open(kept, O_WRONLY), reread = open(kept, O_RDONLY);
  assert(unread >= 0 && reread > unread && close(whole) == 0);
  note_shared_files(&self, 1);
  int readable = held_descriptor(of.st_dev, of.st_ino);
  assert(again < 0 || close(again) == 0);
  assert((readable >= 0) == (again >= 0) && (readable < 0 || pread(readable, block, 1, 0) == 1));
  if (readable >= 0) assert(close(readable) == 0);
  struct shared_files listed = {0};
  add_open_files(&listed, self);
  int all = listed.count;
  free_shared_files(&listed);
  assert(close(reread) == 0);
  listed = (struct shared_files){0};
  add_open_files(&listed, self);
  assert(listed.count == all - 1);
  free_shared_files(&listed);
  note_shared_files(&self, 1);
  assert(held_descriptor(of.st_dev, of.st_ino) == -1);
  block[0] = 1;
  whole = unread;
  assert(close(whole) == 0 && held_descriptor(of.st_dev, of.st_ino) == -1);
  const uint64_t page = 1ull << 63 | 1ull << 61, private_copy = 1ull << 63, swapped = 1ull << 62, per_block = SAVED_BLOCK / system_page;
  const uint64_t first[] = {page, page, 0, private_copy, swapped}, second[] = {page, page, page}, own[] = {private_copy, 0, swapped};
  struct shared_file overlap = {.end = 1 << 20, .size = 4096};
  assert(hold_pages(&overlap, per_block, first, 2) && hold_pages(&overlap, per_block + 1, second, 1) && hold_pages(&overlap, 9 * per_block, second, 1));
  assert(object_size(&overlap, 0) == 4096 + 3 * SAVED_RECORD);
  overlap.end = 3 * 4096;
  assert(object_size(&overlap, 0) == 3 * 4096 && object_size(&overlap, 1) == 4096);
  free(overlap.held);
  struct shared_file written = {.end = 1 << 30};
  assert(hold_pages(&written, 0, own, 1) && hold_pages(&written, 8 * per_block, own + 1, 1) && hold_pages(&written, 16 * per_block, own + 2, 1));
  assert(object_size(&written, 0) == 2 * SAVED_RECORD);
  free(written.held);
  struct shared_file shifted = {.end = 1 << 30};
  assert(hold_pages(&shifted, per_block, first, 1) && hold_pages(&shifted, 2 * per_block - 1, first, 1));
  assert(object_size(&shifted, 0) == 2 * SAVED_RECORD);
  free(shifted.held);
  struct shared_file scattered = {.end = 1 << 30};
  for (uint64_t i = 0; i < 4400; i++) assert(hold_pages(&scattered, i * per_block, first, 1));
  assert(object_size(&scattered, 0) == 4400 * SAVED_RECORD);
  uint64_t *room = scattered.held;
  uint64_t span = scattered.words;
  assert(span * 64 > 4400 * per_block && span < 2 * (4400 * per_block / 64 + 1));
  assert(hold_pages(&scattered, span * 64 - 1, second + 2, 0) && scattered.held == room);
  assert(hold_pages(&scattered, 0, first, 1));
  assert(object_size(&scattered, 0) == 4400 * SAVED_RECORD);
  free(scattered.held);
  struct shared_file distant = {.end = UINT64_MAX};
  assert(hold_pages(&distant, 1ull << 40, first, 1) && distant.words == 1);
  assert(hold_pages(&distant, (1ull << 40) - 64 * per_block, first, 1) && distant.words == per_block + 1);
  assert(object_size(&distant, 0) == 2 * SAVED_RECORD);
  free(distant.held);
  for (int i = 0; i < 5000; i++) note_shared_file(1ull << 40, i, self, i);
  assert(shared_file(1ull << 40, 4999) && shared_files[nshared_files - 1].fd == 4999);
  pid_t scan = fork();
  if (!scan) {
    no_memory = 1;
    for (int i = 0;; i++) note_shared_file(1ull << 41, i, self, i);
  }
  int ended;
  assert(waitpid(scan, &ended, 0) == scan && WIFEXITED(ended) && WEXITSTATUS(ended) == EXIT_UNTOUCHED);
  scan = fork();
  if (!scan) {
    no_memory = vk_nasked = 1;
    vk_asked_pid[0] = -1;
    for (int i = 0;; i++) note_shared_file(1ull << 41, i, self, i);
  }
  assert(waitpid(scan, &ended, 0) == scan && WIFEXITED(ended) && WEXITSTATUS(ended) == 1);
  scan = fork();
  if (!scan) {
    no_memory = 1;
    struct shared_files none = {0};
    shared_file_of(&none, 1, 1);
    _exit(0);
  }
  assert(waitpid(scan, &ended, 0) == scan && WIFEXITED(ended) && WEXITSTATUS(ended) == EXIT_UNTOUCHED);
  for (int32_t left = -3; left <= 5; left++) {
    scan = fork();
    if (!scan) {
      control.word[1] = left;
      pid_t me = getpid();
      if (process_vm_readv(me, &l, 1, &r, 1, 0) != sizeof(seen)) _exit(77);
      end_without_gpu_state(&me, &with, 1);
      _exit(0);
    }
    assert(waitpid(scan, &ended, 0) == scan && WIFEXITED(ended));
    if (WEXITSTATUS(ended) == 77) {
      fputs("not tested: this system does not let a program read its own memory with process_vm_readv\n", stderr);
      break;
    }
    assert(WEXITSTATUS(ended) == (left == -1 || left == -2 || left == 5));
  }
  setrlimit(RLIMIT_NOFILE, &(struct rlimit){40000, 40000});
  int kept_partly = (int)syscall(SYS_memfd_create, "partly", 0);
  assert(kept_partly >= 0 && pwrite(kept_partly, "whole", 5, 0) == 5 && fstat(kept_partly, &of) == 0);
  snprintf(kept, sizeof(kept), "/proc/self/fd/%d", kept_partly);
  int only_written = open(kept, O_WRONLY);
  assert(only_written >= 0);
  objdata = (int)syscall(SYS_memfd_create, "objects", 0);
  objdata_off = 0;
  objs = calloc(MAX_OBJS, sizeof(*objs));
  int partly = classify(only_written, "/memfd:partly (deleted)", "", 0, 0);
  assert(partly >= 0 && (objs[partly].flags & MEMFILE_PARTIAL));
  objs[partly].data_len = 5;
  assert(classify(only_written, "/memfd:partly (deleted)", "", 0, 0) == partly && objs[partly].data_len == 5);
  assert(classify(kept_partly, "/memfd:partly (deleted)", "", 0, 0) == partly);
  assert(!(objs[partly].flags & MEMFILE_PARTIAL) && objs[partly].data_len == 16 + 5);
  refuse_without_room(argv[1], strtoull(argv[2], NULL, 10));
  return 0;
}
"""


class DdsnapStorageTest(unittest.TestCase):
    def test_a_save_that_does_not_fit_is_refused_before_the_session_is_touched(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "storage.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "storage"
            subprocess.run([cc, "-O1", "-I", SNAPSHOT, src, "-o", exe], check=True)
            fits = subprocess.run([*prefix, exe, tmp, "0"], capture_output=True, text=True, timeout=30)
            self.assertEqual(0, fits.returncode, fits.stderr)
            full = subprocess.run([*prefix, exe, tmp, str(1 << 60)], capture_output=True, text=True, timeout=30)
            self.assertEqual(76, full.returncode, full.stderr)
            self.assertIn("not enough storage to freeze", full.stderr)
            if "not tested:" in fits.stderr:
                self.skipTest(fits.stderr.strip())


if __name__ == "__main__":
    unittest.main()
