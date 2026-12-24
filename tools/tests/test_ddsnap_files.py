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
