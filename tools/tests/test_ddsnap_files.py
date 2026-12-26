from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define _GNU_SOURCE
#include <stdio.h>
static unsigned rename_how = 1;
#undef RENAME_NOREPLACE
#define RENAME_NOREPLACE rename_how
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>

static void holds(const char *path, const char *text, off_t size) {
  struct stat st;
  char got[16] = "";
  int fd = open(path, O_RDONLY);
  assert(fd >= 0 && fstat(fd, &st) == 0 && st.st_size == size && (st.st_mode & 0777) == 0600);
  assert(pread(fd, got, strlen(text), size - (off_t)strlen(text)) == (ssize_t)strlen(text) && !strcmp(got, text) && !close(fd));
}

static long remake(const char *path, char *unfinished, const char *text, uint64_t off) {
  struct stat st;
  long fd = make_again(path, unfinished, PATH_LEN + 32);
  assert(fd >= 0);
  fill_file((int)fd, text, strlen(text), off, unfinished);
  assert(stat(unfinished, &st) == 0);
  return fd;
}

int main(int argc, char **argv) {
  char path[PATH_LEN], unfinished[PATH_LEN + 32], other[PATH_LEN + 32];
  struct stat st, now;
  for (rename_how = 1; rename_how; rename_how = rename_how == 1 ? 1u << 20 : 0) {
    uint64_t off = 3 << 20;
    char name[256];
    memset(name, 'a' + (rename_how == 1), 255);
    name[255] = 0;
    snprintf(path, sizeof(path), "%s/%u/metrics/%s", argv[1], rename_how, name);
    long fd = remake(path, unfinished, "kept", off);
    long late = remake(path, other, "late", off);
    assert(strcmp(unfinished, other) && stat(path, &st) != 0);
    fd = put_in_place((int)fd, unfinished, path);
    assert(fd >= 0 && fstat((int)fd, &st) == 0 && stat(path, &now) == 0 && st.st_ino == now.st_ino);
    late = put_in_place((int)late, other, path);
    assert(late >= 0 && fstat((int)late, &now) == 0 && st.st_ino == now.st_ino);
    assert(stat(unfinished, &st) != 0 && stat(other, &st) != 0 && !close((int)fd) && !close((int)late));
    holds(path, "kept", (off_t)off + 4);

    snprintf(other, sizeof(other), "%s/mine", argv[1]);
    int mine = open(other, O_WRONLY | O_CREAT | O_TRUNC, 0600);
    assert(mine >= 0 && write(mine, "mine", 4) == 4 && !close(mine) && !symlink(other, unfinished));
    char next[PATH_LEN + 32];
    fd = remake(path, next, "new", 0);
    assert(strcmp(next, unfinished) && !close((int)fd) && !unlink(next) && !unlink(unfinished));
    holds(other, "mine", 4);

    snprintf(path, sizeof(path), "%s/%u/dangling", argv[1], rename_how);
    fd = remake(path, next, "late", 0);
    assert(!symlink("nowhere", path) && put_in_place((int)fd, next, path) == -ENOENT);
    assert(lstat(path, &now) == 0 && S_ISLNK(now.st_mode) && lstat(next, &now) != 0);

    pid_t child = fork();
    if (!child) {
      remake(path, next, "half", 0);
      close(2);
      die("given up");
    }
    int status = 0;
    snprintf(next, sizeof(next), "%.*s/.ddsnap.%d.0", (int)(strrchr(path, '/') - path), path, (int)child);
    assert(child > 0 && waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 1);
    assert(lstat(next, &now) != 0);

    snprintf(path, sizeof(path), "%s/%u/pieces/ring", argv[1], rename_how);
    int data = (int)syscall(SYS_memfd_create, "pages", 0);
    assert(data >= 0 && pwrite(data, "headtail", 8, 0) == 8);
    vmas = calloc(4, sizeof(*vmas));
    runs = calloc(2, sizeof(*runs));
    nvmas = 4;
    for (int i = 0; i < 4; i++) {
      vmas[i].kind = i == 3 ? VMA_FILE_PRIVATE : VMA_FILE_SHARED;
      vmas[i].start = 0x100000 * (uint64_t)(i + 1);
      vmas[i].end = vmas[i].start + 4096;
      snprintf(vmas[i].path, sizeof(vmas[i].path), "%s", i == 2 ? "/elsewhere" : path);
    }
    vmas[1].offset = 1ull << 30;
    vmas[3].offset = 2ull << 30;
    vmas[0].run_count = vmas[1].run_count = 1;
    vmas[1].run_first = 1;
    runs[0].addr = vmas[0].start;
    runs[1].addr = vmas[1].start + 4092;
    runs[1].data_off = 4;
    runs[0].len = runs[1].len = 4;
    fd = make_again(path, unfinished, sizeof(unfinished));
    assert(fd >= 0);
    fill_saved((int)fd, data, path, unfinished);
    fd = put_in_place((int)fd, unfinished, path);
    assert(fd >= 0 && fstat((int)fd, &st) == 0 && st.st_blocks < 2048 && !close((int)fd));
    holds(path, "tail", (1ll << 30) + 4096);
    fd = open(path, O_RDONLY);
    assert(pread((int)fd, next, 4, 0) == 4 && !memcmp(next, "head", 4) && !close((int)fd));

    child = fork();
    if (!child) {
      close(2);
      fill_saved(open("/dev/null", O_RDWR), data, path, unfinished);
      _exit(0);
    }
    assert(child > 0 && waitpid(child, &status, 0) == child && WIFEXITED(status) && WEXITSTATUS(status) == 1);

    strcat(path, "/below");
    assert(make_again(path, unfinished, sizeof(unfinished)) == -ENOTDIR);
  }
  return 0;
}
"""


class DdsnapFilesTest(unittest.TestCase):
    def test_a_shared_file_comes_back_when_its_folder_is_gone(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "files.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "files"
            subprocess.run([cc, "-O1", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe, tmp], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
