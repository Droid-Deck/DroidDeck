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

static pid_t ended(const char *name, int code, int by) {
  pid_t pid = fork();
  assert(pid >= 0);
  if (!pid) {
    prctl(PR_SET_NAME, name);
    if (by) kill(getpid(), by);
    _exit(code);
  }
  siginfo_t info;
  assert(waitid(P_PID, pid, &info, WEXITED | WNOWAIT) == 0);
  return pid;
}

static const struct snap_zombie *saved(pid_t pid) {
  for (int i = 0; i < nzombies; i++)
    if (zombies[i].vpid == pid) return &zombies[i];
  return NULL;
}

static void store(const char *dir, int with_ended) {
  snapdir = dir;
  set.magic = SNAP_MAGIC;
  set.nprocs = 1;
  procs = calloc(1, sizeof(*procs));
  int fd = open_out(dir, "set");
  write_all(fd, &set, sizeof(set));
  write_all(fd, procs, sizeof(*procs));
  if (with_ended) write_all(fd, zombies, sizeof(zombies[0]) * (size_t)nzombies);
  close(fd);
}

int main(int argc, char **argv) {
  assert(argc == 2);
  pid_t self = getpid();
  pid_t left = ended("left (7) Z 1 ", 7, 0), killed = ended("killed", 0, SIGTERM);
  pid_t running = fork();
  if (!running) for (;;) pause();
  collect_zombies(&running, 1);
  assert(nzombies == 0);
  collect_zombies(&self, 1);
  assert(nzombies == 2 && !saved(running));
  assert(saved(left) && WIFEXITED(saved(left)->status) && WEXITSTATUS(saved(left)->status) == 7);
  assert(!strcmp(saved(left)->comm, "left (7) Z 1 ") && saved(left)->vpgid == getpgrp() && saved(left)->parent == 0);
  assert(saved(killed) && WIFSIGNALED(saved(killed)->status) && WTERMSIG(saved(killed)->status) == SIGTERM);
  int status;
  assert(waitpid(left, &status, 0) == left && waitpid(killed, &status, 0) == killed);

  store(argv[1], 0);
  int kept = nzombies;
  load_set();
  assert(nzombies == 0);
  nzombies = kept;
  store(argv[1], 1);
  memset(zombies, 0, sizeof(zombies));
  load_set();
  assert(nzombies == 2 && saved(left) && saved(killed));

  struct rlimit files = {40000, 40000};
  setrlimit(RLIMIT_NOFILE, &files);
  int table = memfd_create("pidmap", 0);
  assert(table >= 0 && ftruncate(table, sizeof(struct pm_table)) == 0 && dup2(table, PIDMAP_FD) == PIDMAP_FD);
  const struct pm_table *map = mmap(NULL, sizeof(*map), PROT_READ, MAP_SHARED, table, 0);
  assert(map != MAP_FAILED);
  for (int i = 0; i < nzombies; i++) {
    restore_zombie(&zombies[i]);
    assert(map->count == i + 1 && map->e[i].virt == zombies[i].vpid);
    pid_t again = map->e[i].real, parent = 0;
    struct snap_zombie z;
    assert(read_zombie(again, &z, &parent) && parent == self && !strcmp(z.comm, zombies[i].comm));
    assert(waitpid(again, &status, WNOHANG) == again && status == zombies[i].status);
  }
  kill(running, SIGKILL);
  assert(waitpid(running, &status, 0) == running);
  return 0;
}
"""


class DdsnapZombiesTest(unittest.TestCase):
    def test_a_child_that_ended_before_the_save_still_waits_for_its_parent_after_the_load(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "zombies.c"
            src.write_text(PROGRAM)
            exe = Path(tmp) / "zombies"
            subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, src, "-o", exe], check=True)
            subprocess.run([*prefix, exe, tmp], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
