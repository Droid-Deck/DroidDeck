import os
from pathlib import Path
import struct
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

DDSNAP = Path(__file__).resolve().parents[1] / "snapshot/ddsnap.c"
IDS, FILES = 32768, 524288

HARNESS = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main

int main(int argc, char **argv) {
  (void)argc;
  int ready[2];
  pipe(ready);
  pid_t child = fork();
  if (child == 0) {
    close(1);
    close(2);
    int fd = -1;
    if (!strcmp(argv[1], "lock")) {
      fd = open(argv[2], O_RDWR | O_CREAT, 0600);
      flock(fd, LOCK_EX);
      write(ready[1], "r", 1);
      usleep(300000);
      write(ready[1], "d", 1);
      flock(fd, LOCK_UN);
      _exit(0);
    }
    fd = open(argv[2], O_RDONLY);
    if (!strcmp(argv[1], "mapped")) {
      mmap(NULL, 4096, PROT_READ, MAP_SHARED, fd, 0);
      close(fd);
    }
    write(ready[1], "r", 1);
    alarm(20);
    pause();
  }
  char c;
  close(ready[1]);
  read(ready[0], &c, 1);
  if (!strcmp(argv[1], "lock")) {
    take_hook_locks();
    // what it did under the lock is done by now
    fcntl(ready[0], F_SETFL, O_NONBLOCK);
    printf("%d\n", read(ready[0], &c, 1) == 1 && c == 'd');
    int fd = open(argv[2], O_RDWR);
    printf("%d\n", flock(fd, LOCK_EX | LOCK_NB) != 0);
    release_hook_locks();
    printf("%d\n", flock(fd, LOCK_EX | LOCK_NB) == 0);
    return 0;
  }
  refuse_phone_files(&child, 1);
  kill(child, SIGKILL);
  printf("none\n");
  return 0;
}
"""


class DdsnapPhoneFilesTest(unittest.TestCase):
    """A session is not saved while its programs have files in phone folders, or are inside a step of the hook's."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        cls.dir = Path(cls.tmp.name)
        (cls.dir / "harness.c").write_text(HARNESS)
        subprocess.run([cls.cc, "-O1", "-w", "-I", str(DDSNAP.parent), "-o", str(cls.dir / "harness"), str(cls.dir / "harness.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_harness(self, *args, **env):
        return subprocess.run([*(self.prefix or []), str(self.dir / "harness"), *map(str, args)], capture_output=True, text=True, timeout=30,
                              env={**os.environ, **env})

    def table(self, *files):
        table = self.dir / "phonefolders.ids"
        with open(table, "wb") as f:
            f.truncate(IDS * 16 + FILES * 32)
            for path, shown in files:
                st = path.stat()
                f.seek(IDS * 16 + (((st.st_ino * 0x9E3779B97F4A7C15) % 2**64) >> 45) * 32)
                f.write(struct.pack("<QQQQ", st.st_ino, st.st_dev, shown, 0))
        return str(table)

    def test_a_program_with_a_phone_file_open_or_mapped_is_not_saved(self):
        phone, other, placeholder = (self.dir / n for n in ("phone.dat", "other.dat", "placeholder.dat"))
        for path in (phone, other, placeholder):
            path.write_bytes(bytes(4096))
        table = self.table((phone, 77), (placeholder, 0))
        for how in ("open", "mapped"):
            with self.subTest(how=how):
                result = self.run_harness(how, phone, DDSNAP_PHONE_FILES=table)
                self.assertEqual(result.returncode, 76, result)
                self.assertIn("a file in a phone folder " + how, result.stderr)
                for path in (other, placeholder):
                    self.assertEqual(self.run_harness(how, path, DDSNAP_PHONE_FILES=table).stdout, "none\n")

    def test_a_session_without_phone_folders_is_saved(self):
        (self.dir / "plain.dat").write_bytes(bytes(4096))
        self.assertEqual(self.run_harness("open", self.dir / "plain.dat").stdout, "none\n")

    def test_it_is_not_guessed_when_the_table_cannot_be_read(self):
        (self.dir / "plain.dat").write_bytes(bytes(4096))
        self.assertEqual(self.run_harness("open", self.dir / "plain.dat", DDSNAP_PHONE_FILES=str(self.dir / "missing")).returncode, 76)

    def test_programs_are_stopped_once_none_is_inside_a_step(self):
        lock = self.dir / "var/lib/droiddeck-lent"
        lock.parent.mkdir(parents=True)
        result = self.run_harness("lock", lock, DDNATV_ROOT=str(self.dir))
        self.assertEqual(result.stdout.split(), ["1", "1", "1"], result)


if __name__ == "__main__":
    unittest.main()
