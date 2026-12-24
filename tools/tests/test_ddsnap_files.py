from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>

int main(int argc, char **argv) {
  char path[PATH_LEN], unfinished[PATH_LEN + 32];
  struct stat st;
  snprintf(path, sizeof(path), "%s/cache/metrics/shared.pma", argv[1]);
  long fd = make_again(path, unfinished, sizeof(unfinished));
  assert(fd >= 0);
  fill_file((int)fd, "kept", 4, 0, unfinished);
  assert(stat(path, &st) != 0 && stat(unfinished, &st) == 0 && st.st_size == 4);
  assert(put_in_place(unfinished, path) == 0 && close((int)fd) == 0);
  assert(stat(unfinished, &st) != 0 && stat(path, &st) == 0 && st.st_size == 4 && (st.st_mode & 0777) == 0600);

  fd = make_again(path, unfinished, sizeof(unfinished));
  assert(fd >= 0 && close((int)fd) == 0);
  assert(put_in_place(unfinished, path) == -EEXIST);
  assert(stat(unfinished, &st) != 0 && stat(path, &st) == 0 && st.st_size == 4);

  snprintf(path, sizeof(path), "%s/cache/metrics/shared.pma/below", argv[1]);
  assert(make_again(path, unfinished, sizeof(unfinished)) == -ENOTDIR);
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
