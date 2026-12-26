from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

TOOLS = Path(__file__).resolve().parents[1]

PROGRAM = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#undef NDEBUG
#include <assert.h>

static const char *name_of(int fd) {
  static char link[64], name[PATH_LEN];
  snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
  ssize_t n = readlink(link, name, sizeof(name) - 1);
  name[n > 0 ? n : 0] = 0;
  return name;
}

#define TABLE_SIZE (64 + 1024 * 64)

static const struct {
  int32_t magic;
  uint64_t size, at;
  int sparse, table;
} saved[] = {
    {0x6464686f, TABLE_SIZE, 0, 1, 1},
    {0x6464686f, TABLE_SIZE, 0, 0, 1},
    {0x6464686f, TABLE_SIZE, 4096, 1, 0},
    {0x6464686f, TABLE_SIZE + 1, 0, 1, 0},
    {0x12345678, TABLE_SIZE, 0, 1, 0},
};
#define SAVED (int)(sizeof(saved) / sizeof(saved[0]))

static int holds(int i) {
  int32_t magic = 0;
  return pread(obj_fd(i), &magic, sizeof(magic), saved[i].at) == sizeof(magic) && magic == saved[i].magic;
}

int main(int argc, char **argv) {
  if (argc == 3) {
    // executed again by the restorer, with the hook loaded
    for (int i = 0; i < SAVED; i++) assert(holds(i) == (atoi(argv[2]) || !saved[i].table));
    return 0;
  }
  struct rlimit files = {40000, 40000};
  setrlimit(RLIMIT_NOFILE, &files);
  snapdir = argv[1];
  int data = open_out(snapdir, "objects.data");
  objs = calloc(SAVED, sizeof(*objs));
  for (int i = 0; i < SAVED; i++) {
    uint64_t head[2] = {saved[i].at, sizeof(saved[i].magic)};
    objs[i] = (struct snap_obj){.id = i, .kind = OBJ_MEMFILE, .deleted = 1, .size = saved[i].size};
    objs[i].flags = saved[i].sparse ? MEMFILE_SPARSE : 0;
    objs[i].data_off = lseek(data, 0, SEEK_END);
    if (saved[i].sparse) write_all(data, head, sizeof(head));
    write_all(data, &saved[i].magic, sizeof(saved[i].magic));
    objs[i].data_len = lseek(data, 0, SEEK_END) - objs[i].data_off;
    snprintf(objs[i].path, sizeof(objs[i].path), "/memfd:ddsnap (deleted)");
  }
  close(data);
  set.nobjs = SAVED;
  create_objects();
  for (int i = 0; i < SAVED; i++) {
    assert(holds(i));
    assert(!strcmp(name_of(obj_fd(i)), saved[i].table ? "/memfd:ddnatv-handoff (deleted)" : "/memfd:ddsnap (deleted)"));
  }
  for (int restorer = 1; restorer >= 0; restorer--) {
    if (restorer) setenv("DDSNAP_COORD", "ddsnap-restore-1", 1);
    else unsetenv("DDSNAP_COORD");
    pid_t pid = fork();
    if (!pid) {
      for (int i = 0; i < SAVED; i++) fcntl(obj_fd(i), F_SETFD, 0);
      EXEC(argv[0], argv[1], restorer ? "1" : "0");
      _exit(126);
    }
    int status;
    assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
  }
  return 0;
}
"""


class DdsnapHandoffTableTest(unittest.TestCase):
    def test_the_handoff_table_keeps_its_name_and_outlives_the_restorers_execs(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            hook = Path(tmp) / "hook.so"
            subprocess.run(["bash", TOOLS / "nativeguest/build.sh", hook, cc], check=True, capture_output=True)
            if prefix:
                command = [*prefix, "-E", f"LD_PRELOAD={hook}", "-E", "DDNATV_ROOT=/"]
                again = 'execlp("%s", %s, a, b, c, (char *)NULL)' % (prefix[0], ", ".join(f'"{arg}"' for arg in command))
            else:
                again = f'(setenv("LD_PRELOAD", "{hook}", 1), setenv("DDNATV_ROOT", "/", 1), execl(a, a, b, c, (char *)NULL))'
            src = Path(tmp) / "table.c"
            src.write_text(f"#define EXEC(a, b, c) {again}\n{PROGRAM}")
            exe = Path(tmp) / "table"
            subprocess.run([cc, "-O1", "-w", "-I", TOOLS / "snapshot", src, "-o", exe], check=True)
            subprocess.run([*prefix, exe, tmp], check=True, timeout=60)


if __name__ == "__main__":
    unittest.main()
