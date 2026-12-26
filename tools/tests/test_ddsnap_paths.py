from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

DDSNAP = Path(__file__).resolve().parents[1] / "snapshot/ddsnap.c"

# A process in another mount namespace of the app reads its files without the data directory
# ("/files/linuxfs/tmp/x" for "<app>/files/linuxfs/tmp/x"); heal_app_path() gives the name a restore can open.
HARNESS = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main

static void show(const char *label, const char *given) {
  char path[PATH_LEN];
  snprintf(path, sizeof(path), "%s", given);
  heal_app_path(path, sizeof(path));
  printf("%s %s\n", label, path);
}

int main(int argc, char **argv) {
  char root[PATH_LEN];
  snprintf(root, sizeof(root), "%s/app/files/linuxfs", argv[1]);
  setenv("DDNATV_ROOT", root, 1);
  show("cut", "/files/linuxfs/tmp/seen");
  show("elsewhere", "/no_backup/guest-runtime/shm/seen");
  char full[PATH_LEN];
  snprintf(full, sizeof(full), "%s/tmp/seen", root);
  show("full", full);
  show("gone", "/files/linuxfs/tmp/missing");
  show("other", "/usr/lib/libc.so.6");
  show("sibling", "/files/linuxfs-other/tmp/seen");
  show("bare", "/files/linuxfs");
  snprintf(full, sizeof(full), "%s/var", root);
  mkdir(full, 0700);
  snprintf(full, sizeof(full), "%s/var/lib", root);
  mkdir(full, 0700);
  printf("slot %d\n", note_outside_dump(host_path("/var/lib/droiddeck-snapshots/slot-1.new")));
  note_outside_dump(host_path("/var/lib/droiddeck-snapshots/manual/save"));
  note_outside_dump(host_path("/var/lib/droiddeck-snapshots/.manual"));
  snprintf(full, sizeof(full), "%s/var/lib/droiddeck-snapshots/.outside", root);
  FILE *cut = fopen(full, "ae");
  if (!cut) return 3;
  fputs("/fragment", cut);
  fclose(cut);
  note_outside_dump(host_path("/root/my save"));
  note_outside_dump(host_path("/root/two\nlines"));
  if (chdir(root) == 0) note_outside_dump("relative");
  snprintf(full, sizeof(full), "%s/var/lib/droiddeck-snapshots/.outside", root);
  chmod(full, 0400);
  printf("unwritable %d\n", access(full, W_OK) ? note_outside_dump(host_path("/root/later")) : -9);
  chmod(full, 0600);
  // a relative save from a folder whose name is longer than PATH_LEN is listed in full
  for (int i = 0; i < 6; i++) {
    char part[101];
    memset(part, 'd', 100);
    part[100] = 0;
    if (mkdir(part, 0700) && errno != EEXIST) return 4;
    if (chdir(part)) return 5;
  }
  printf("deep %d\n", note_outside_dump("relative"));
  // a folder that fits PATH_MAX but whose index names would not is refused as well
  char here[PATH_MAX];
  for (;;) {
    if (!getcwd(here, sizeof(here))) return 8;
    long left = PATH_MAX - 8 - (long)strlen(here) - (long)strlen("/relative");
    if (left < 2) break;
    char part[201];
    size_t len = left - 1 > 200 ? 200 : (size_t)(left - 1);
    memset(part, 'f', len);
    part[len] = 0;
    if (mkdir(part, 0700) && errno != EEXIST) return 9;
    if (chdir(part)) return 10;
  }
  printf("edge %d\n", note_outside_dump("relative"));
  // one past PATH_MAX could not be opened by the session script, so it is refused
  for (int i = 0; i < 40; i++) {
    char part[101];
    memset(part, 'e', 100);
    part[100] = 0;
    if (mkdir(part, 0700) && errno != EEXIST) return 6;
    if (chdir(part)) return 7;
  }
  printf("too_deep %d\n", note_outside_dump("relative"));
  return 0;
}
"""


class DdsnapPathsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        (tmp / "app/files/linuxfs/tmp").mkdir(parents=True)
        (tmp / "app/files/linuxfs/tmp/seen").write_text("x")
        (tmp / "app/no_backup/guest-runtime/shm").mkdir(parents=True)
        (tmp / "app/no_backup/guest-runtime/shm/seen").write_text("x")
        (tmp / "harness.c").write_text(HARNESS)
        cls.harness = tmp / "harness"
        subprocess.run([cls.cc, "-O1", "-w", "-I", str(DDSNAP.parent), "-o", str(cls.harness), str(tmp / "harness.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_a_path_missing_its_data_directory_is_named_in_full_only_where_that_file_exists(self):
        out = subprocess.run(list(self.prefix or []) + [str(self.harness), self.tmp.name], capture_output=True, text=True, timeout=120)
        self.assertEqual(out.returncode, 0, out.stderr)
        seen = dict(line.split(" ", 1) for line in out.stdout.splitlines())
        self.assertEqual(f"{self.tmp.name}/app/files/linuxfs/tmp/seen", seen["cut"])
        self.assertEqual(f"{self.tmp.name}/app/no_backup/guest-runtime/shm/seen", seen["elsewhere"])
        # a name that already is under the data directory is left as it is
        self.assertEqual(f"{self.tmp.name}/app/files/linuxfs/tmp/seen", seen["full"])
        self.assertEqual("/files/linuxfs/tmp/missing", seen["gone"])
        self.assertEqual("/usr/lib/libc.so.6", seen["other"])
        self.assertEqual("/files/linuxfs-other/tmp/seen", seen["sibling"])
        self.assertEqual(f"{self.tmp.name}/app/files/linuxfs", seen["bare"])
        # only the saves the session script would not find as slots are listed, each ended by a NUL
        root = f"{self.tmp.name}/app/files/linuxfs"
        self.assertEqual("0", seen["slot"])
        listed = Path(root, "var/lib/droiddeck-snapshots/.outside").read_bytes().decode()
        self.assertTrue(listed.endswith("\0"))
        self.assertEqual([f"{root}/var/lib/droiddeck-snapshots/manual/save", f"{root}/var/lib/droiddeck-snapshots/.manual",
                          "/fragment", f"{root}/root/my save", f"{root}/root/two\nlines", f"{root}/relative",
                          "/".join([root] + ["d" * 100] * 6 + ["relative"])],
                         [entry for entry in listed.split("\0") if entry])
        # a list that cannot be written stops the save (root writes it anyway, so that case is not seen)
        self.assertIn(seen["unwritable"], ("-1", "-9"))
        self.assertEqual("0", seen["deep"])
        self.assertEqual("-1", seen["edge"])
        self.assertEqual("-1", seen["too_deep"])


if __name__ == "__main__":
    unittest.main()
