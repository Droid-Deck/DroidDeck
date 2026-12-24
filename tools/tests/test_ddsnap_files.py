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
  char path[PATH_LEN];
  struct stat st;
  snprintf(path, sizeof(path), "%s/cache/metrics/shared.pma", argv[1]);
  long fd = make_again(path);
  assert(fd >= 0 && write((int)fd, "kept", 4) == 4 && close((int)fd) == 0);
  assert(stat(path, &st) == 0 && st.st_size == 4 && (st.st_mode & 0777) == 0600);
  assert(make_again(path) == -EEXIST);
  assert(stat(path, &st) == 0 && st.st_size == 4);

  snprintf(path, sizeof(path), "%s/cache/metrics/shared.pma/below", argv[1]);
  assert(make_again(path) == -ENOTDIR);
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
