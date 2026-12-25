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
  for (int bad = 0; bad < 4; bad++) {
    int32_t *count = bad & 1 ? &set.nepoll : &set.nobjs;
    *count = bad & 2 ? -1 : (bad & 1 ? MAX_EPOLL : MAX_OBJS) + 1;
    store(argv[1], 0);
    int told[2];
    char why[256] = "";
    assert(pipe(told) == 0);
    pid_t loader = fork();
    if (!loader) {
      dup2(told[1], 2);
      load_set();
      _exit(0);
    }
    close(told[1]);
    size_t len = 0;
    for (ssize_t n; (n = read(told[0], why + len, sizeof(why) - 1 - len)) > 0;) len += n;
    close(told[0]);
    assert(waitpid(loader, &status, 0) == loader && WIFEXITED(status) && WEXITSTATUS(status) != 0);
    assert(strstr(why, bad & 1 ? "invalid snapshot epoll" : "invalid snapshot object"));
    *count = 0;
  }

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

  pid_t leader = fork();
  if (!leader) {
    usleep(200000);
    setpgid(0, 0);
    for (;;) pause();
  }
  procs[0].vpid = procs[0].vpgid = 5000;
  pm_register(5000, leader);
  struct snap_zombie group[] = {
      {.vpid = 6001, .vpgid = 6002, .vsid = 1, .status = 3 << 8},
      {.vpid = 6002, .vpgid = 6002, .vsid = 1, .status = 4 << 8},
      {.vpid = 6003, .vpgid = 5000, .vsid = 1, .status = 5 << 8},
      {.vpid = 6004, .vpgid = 7000, .vsid = 1, .status = 6 << 8},
      {.vpid = 6005, .vpgid = 6005, .vsid = 1, .parent = 1, .status = 7 << 8},
  };
  nzombies = 5;
  memcpy(zombies, group, sizeof(group));
  restore_zombies(0, 0);
  pid_t first = restored_pid(6001), second = restored_pid(6002);
  assert(getpgid(first) == second && getpgid(second) == second);
  assert(waitpid(-second, &status, WNOHANG) > 0 && waitpid(-second, &status, WNOHANG) > 0);
  assert(waitpid(-leader, &status, WNOHANG) == restored_pid(6003) && WEXITSTATUS(status) == 5);
  assert(waitpid(-getpgrp(), &status, WNOHANG) == restored_pid(6004) && WEXITSTATUS(status) == 6);
  pid_t member = fork();
  if (!member) {
    pm_register(6006, getpid());
    join_saved_group(6006, 5000, "member");
    join_saved_group(6006, 7000, "member");
    _exit(getpgrp() == leader ? 8 : 9);
  }
  assert(waitpid(member, &status, 0) == member && WEXITSTATUS(status) == 8);
  kill(leader, SIGKILL);
  assert(waitpid(leader, &status, 0) == leader && waitpid(-1, &status, WNOHANG) == -1);

  char program[512];
  snprintf(program, sizeof(program), "%s/restored", argv[1]);
  FILE *script = fopen(program, "w");
  assert(script && fputs("#!/bin/sh\nexec sleep 20\n", script) >= 0 && fchmod(fileno(script), 0700) == 0 && fclose(script) == 0);
  snprintf(self_path, sizeof(self_path), "%s", program);
  bar = mmap(NULL, sizeof(struct barrier), PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  assert(bar != MAP_FAILED);
  set.nprocs = 8;
  procs = calloc(8, sizeof(*procs));
  procs[0] = (struct snap_proc){.vpid = 100, .vpgid = 100, .vsid = 100, .parent = -1};
  procs[1] = (struct snap_proc){.vpid = 101, .vpgid = 101, .vsid = 100, .parent = 0};
  procs[2] = (struct snap_proc){.vpid = 102, .vpgid = 50, .vsid = 50, .parent = 0};
  procs[3] = (struct snap_proc){.vpid = 103, .vpgid = 103, .vsid = 103, .parent = 0};
  procs[4] = (struct snap_proc){.vpid = 104, .vpgid = 101, .vsid = 100, .parent = 1};
  procs[5] = (struct snap_proc){.vpid = 105, .vpgid = 105, .vsid = 105, .parent = 0};
  procs[6] = (struct snap_proc){.vpid = 106, .vpgid = 106, .vsid = 106, .parent = 5};
  procs[7] = (struct snap_proc){.vpid = 107, .vpgid = 50, .vsid = 50, .parent = 6};
  struct snap_zombie across[] = {
      {.vpid = 201, .vpgid = 102, .vsid = 50, .parent = 0, .status = 3 << 8},
      {.vpid = 202, .vpgid = 202, .vsid = 100, .parent = 0, .status = 4 << 8},
      {.vpid = 203, .vpgid = 50, .vsid = 50, .parent = 3, .status = 5 << 8},
  };
  procs[2].vpgid = 102;
  nzombies = 2;
  memcpy(zombies, across, sizeof(across));
  assert(session_at_fork(3) == 0);
  nzombies = 3;
  assert(session_at_fork(3) == 50);
  zombies[2] = (struct snap_zombie){.vpid = 204, .vpgid = 106, .vsid = 106, .parent = 5, .status = 6 << 8};
  assert(!ended_in_earlier_session(&zombies[2], &procs[5]));
  zombies[2].vsid = 103;
  assert(ended_in_earlier_session(&zombies[2], &procs[5]));
  nzombies = 2;
  pid_t peer = fork();
  if (!peer) {
    setpgid(0, 0);
    for (;;) pause();
  }
  pm_register(102, peer);
  pid_t before = getsid(0), session = fork();
  if (!session) {
    restore_session_and_children(0);
    restore_zombies(0, 0);
    pid_t earlier = restored_pid(201), own = restored_pid(202);
    set.root = 0;
    struct pollfd watched = {.fd = (int)reopen_pidfd(201), .events = POLLIN};
    assert(watched.fd >= 0 && poll(&watched, 1, 0) == 1 && close(watched.fd) == 0);
    assert(getsid(earlier) == before && getpgid(earlier) == peer);
    assert(getsid(own) == getpid() && getpgid(own) == own);
    assert(waitpid(-peer, &status, WNOHANG) == earlier && WEXITSTATUS(status) == 3);
    assert(getsid(0) == getpid() && !bar->children[4]);
    assert(getsid(bar->children[1]) == getpid() && getsid(bar->children[2]) == before && getsid(bar->children[3]) == getpid());
    assert(getsid(bar->children[5]) == before && !bar->children[6] && !bar->children[7]);
    pid_t late = ended("late", 0, 0);
    assert(setpgid(late, 0) == 0 && getsid(late) == getpid());
    for (int c = 1; c < 6; c++)
      if (bar->children[c]) kill(bar->children[c], SIGKILL);
    _exit(0);
  }
  assert(waitpid(session, &status, 0) == session && WIFEXITED(status) && WEXITSTATUS(status) == 0);
  kill(peer, SIGKILL);
  assert(waitpid(peer, &status, 0) == peer);

  struct pm_table ids = {0};
  keep_fresh_clear(&ids, 4000);
  assert(ids.fresh == 0);
  keep_fresh_clear(&ids, PM_FRESH_BASE + 7);
  keep_fresh_clear(&ids, PM_FRESH_BASE);
  assert(ids.fresh > 7);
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
