from pathlib import Path
import os
import select
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

PROGRAM = r"""
#define VK_WRITEV(pid, local, remote) write(1, (local)->iov_base, (local)->iov_len)
#define main ddsnap_main
#include "ddsnap.c"
#undef main
#include <assert.h>

// QEMU user mode cannot trace a child. The host stops the guest before passing its pid.
long __wrap_ptrace(int request, pid_t tid, long addr, void *data) {
  assert(request == PTRACE_DETACH && !addr && !data);
  return kill(tid, SIGCONT);
}

static int interrupt_poll, interrupt_read, fail_calloc_after;
void *__real_calloc(size_t, size_t);
void *__wrap_calloc(size_t n, size_t size) {
  if (fail_calloc_after > 0 && --fail_calloc_after == 0) return NULL;
  return __real_calloc(n, size);
}

int __real_poll(struct pollfd *, nfds_t, int);
int __wrap_poll(struct pollfd *fds, nfds_t n, int timeout) {
  int ready = __real_poll(fds, n, timeout);
  if (interrupt_poll && ready > 0) {
    interrupt_poll = 0;
    raise(SIGTERM);
    errno = EINTR;
    return -1;
  }
  return ready;
}

ssize_t __real_read(int, void *, size_t);
ssize_t __wrap_read(int fd, void *buf, size_t size) {
  ssize_t n = __real_read(fd, buf, size);
  if (interrupt_read && fd == STDIN_FILENO && n == 1) raise(SIGTERM);
  return n;
}

static void queues(const char *mode) {
  int pair[2];
  assert(!socketpair(AF_UNIX, SOCK_STREAM, 0, pair));
  objdata = (int)syscall(SYS_memfd_create, "queue", 0);
  assert(objdata >= 0);
  objs = calloc(3, sizeof(*objs));
  set.nobjs = 2;
  for (int i = 0; i < 2; i++) {
    sock_dups[i] = dup(pair[i]);
    objs[i] = (struct snap_obj){.kind = OBJ_UNIX, .sotype = SOCK_STREAM, .peer = -1};
  }
  char data[] = "hello";
  struct iovec iov = {data, 5};
  union { struct cmsghdr h; char space[CMSG_SPACE(sizeof(int))]; } ctl = {0};
  struct msghdr m = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = &ctl, .msg_controllen = sizeof(ctl)};
  ctl.h = (struct cmsghdr){.cmsg_level = SOL_SOCKET, .cmsg_type = SCM_RIGHTS, .cmsg_len = CMSG_LEN(sizeof(int))};
  memcpy(CMSG_DATA(&ctl.h), &objdata, sizeof(int));
  int external = !strcmp(mode, "external"), probe = !strcmp(mode, "probe"), half = !strcmp(mode, "half"),
      oom = !strcmp(mode, "oom");
  if (!probe) assert(sendmsg(pair[0], &m, 0) == 5);
  if (external || probe) sock_dups[0] = -1;
  if (external) assert(!shutdown(pair[1], SHUT_WR));
  if (half) assert(!shutdown(pair[0], SHUT_WR));
  if (!external && !probe) assert(send(pair[1], "reply", 5, 0) == 5);
  if (oom) fail_calloc_after = 2;
  pair_sockets();
  assert(queues_tainted == (external || probe || half));
  if (external || probe) {
    assert(objs[1].peer < 0 && objs[1].data_len == (probe ? 0 : 5));
    return;
  }
  assert(objs[0].peer == 1 && objs[1].peer == 0);
  assert(objs[0].data_len == 5 && objs[1].data_len == 5);
  assert(recv(pair[0], data, 5, MSG_DONTWAIT) == 5 && !memcmp(data, "reply", 5));
  if (half) return;
  assert(recvmsg(pair[1], &m, MSG_DONTWAIT) == 5 && !memcmp(data, "hello", 5));
  assert(CMSG_FIRSTHDR(&m) && ctl.h.cmsg_type == SCM_RIGHTS);
  int received;
  memcpy(&received, CMSG_DATA(&ctl.h), sizeof(int));
  assert(received != objdata && pread(received, data, 5, 0) == 5 && !memcmp(data, "reply", 5));
}

static void stage_paths(const char *base) {
  char from_a[PATH_LEN], from_aside[PATH_LEN], want[PATH_LEN], dst_dir[PATH_LEN], got[PATH_LEN];
  snprintf(from_a, sizeof(from_a), "%s/slotA/vk/42.bin", base);
  snprintf(from_aside, sizeof(from_aside), "%s/slotB.stage/42.bin", base);
  snprintf(want, sizeof(want), "%s/vk/42.bin", base);
  snprintf(dst_dir, sizeof(dst_dir), "%s/slotB.new", base);
  snapdir = dst_dir;
  assert(canonical_stage_path(from_a, got, sizeof(got)) && !strcmp(got, want));
  assert(canonical_stage_path(from_aside, got, sizeof(got)) && !strcmp(got, want));
  assert(!canonical_stage_path("/tmp/unrelated/file.bin", got, sizeof(got)));
  long fd1 = open_saved(want, O_RDONLY);
  assert(fd1 >= 0);
  char buf[16] = {0};
  assert(read((int)fd1, buf, sizeof(buf)) == 8 && !memcmp(buf, "gpustate", 8));
  close((int)fd1);
  long fd2 = open_saved(from_a, O_RDONLY);
  assert(fd2 >= 0);
  memset(buf, 0, sizeof(buf));
  assert(read((int)fd2, buf, sizeof(buf)) == 8 && !memcmp(buf, "gpustate", 8));
  close((int)fd2);
}

int main(int argc, char **argv) {
  if (argc == 1) {
    queues("normal");
    return 0;
  }
  if (argc == 2 && !strcmp(argv[1], "oom")) {
    queues("oom");
    return 0;
  }
  if (argc == 3 && !strcmp(argv[1], "stage")) {
    stage_paths(argv[2]);
    return 0;
  }
  enum dump_mode mode = !strcmp(argv[2], "cli") ? KILL_AFTER : COMMIT_STDIN;
  if (!strcmp(argv[2], "external") || !strcmp(argv[2], "half") || !strcmp(argv[2], "probe")) queues(argv[2]);
  else objs = calloc(1, sizeof(*objs));
  objs[set.nobjs].kind = OBJ_SOCKET;
  sock_dups[set.nobjs++] = atoi(argv[3]);
  interrupt_poll = !strcmp(argv[2], "queued");
  interrupt_read = !strcmp(argv[2], "read");
  start_dump(mode);
  pid_t guest = atoi(argv[1]);
  assert(guest > 1);
  seized[nseized++] = guest;
  vk_asked_pid[vk_nasked++] = guest;
  pending_slot = open("fresh", O_DIRECTORY | O_RDONLY);
  assert(pending_slot >= 0);
  unfinished_file = "partial";
  if (!strcmp(argv[2], "during")) {
    fprintf(stderr, "dumping\n");
    while (!dump_cancelled) usleep(1000);
    vk_await(&guest, NULL, 0);
    return 2;
  }
  finish_dump(&guest, 1, mode);
  raise(SIGTERM);
  check_dump_cancelled();
  return dump_committed ? 0 : 3;
}
"""


class DdsnapCommitTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc, cls.prefix = runner()
        if cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        cls.exe = Path(cls.tmp.name, "dump")
        subprocess.run([cc, "-O1", "-w", "-I", SNAPSHOT, "-Wl,--wrap=ptrace,--wrap=poll,--wrap=read,--wrap=calloc", "-x", "c", "-", "-o", cls.exe],
                       input=PROGRAM, text=True, check=True)

    def exercise(self, mode, command=None):
        with tempfile.TemporaryDirectory() as tmp, socket.socket() as tcp:
            partial = Path(tmp, "partial")
            partial.touch()
            slot = Path(tmp, "fresh")
            slot.mkdir()
            (slot / "set").touch()
            guest = subprocess.Popen([sys.executable, "-c", "print(input(), flush=True)"],
                                     stdin=subprocess.PIPE, stdout=subprocess.PIPE)
            try:
                guest.send_signal(signal.SIGSTOP)
                self.assertTrue(os.WIFSTOPPED(os.waitpid(guest.pid, os.WUNTRACED)[1]))
                dump = subprocess.Popen([*self.prefix, self.exe, str(guest.pid), mode, str(tcp.fileno())],
                                        pass_fds=(tcp.fileno(),), cwd=tmp, stdin=subprocess.PIPE,
                                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0)
                try:
                    if mode != "cli":
                        for expected in [b"ddsnap: cancellable", b"dumping" if mode == "during" else b"ddsnap: ready"]:
                            self.assertTrue(select.select([dump.stderr], [], [], 5)[0])
                            self.assertTrue(dump.stderr.readline().startswith(expected))
                        self.assertIsNone(guest.poll())
                        slot = slot.rename(Path(tmp, "published"))
                        if mode in ("during", "signal"):
                            dump.terminate()
                            dump.wait(timeout=5)
                    out, err = dump.communicate(command, timeout=5)
                    committed = command == b"K" or mode == "cli"
                    linger = struct.unpack("ii", tcp.getsockopt(socket.SOL_SOCKET, socket.SO_LINGER, 8))
                    self.assertEqual(linger, (int(committed), 0), err)
                    if committed:
                        self.assertEqual(dump.returncode, 0, err)
                        self.assertEqual(guest.wait(timeout=5), -signal.SIGKILL)
                        self.assertTrue((slot / "set").exists())
                        self.assertEqual(out, b"")
                    else:
                        self.assertEqual(dump.returncode, 77 if mode in ("half", "external", "probe") else 75, err)
                        self.assertIn(b"ddsnap: save cancelled", err)
                        self.assertEqual(out, bytes([3, 0, 0, 0, 5, 0, 0, 0]))
                        self.assertFalse(partial.exists())
                        self.assertFalse((slot / "set").exists())
                        self.assertEqual(guest.communicate(b"running\n", timeout=5)[0], b"running\n")
                finally:
                    if dump.poll() is None:
                        dump.kill()
                    dump.communicate()
            finally:
                if guest.poll() is None:
                    guest.kill()
                guest.communicate()

    def test_pairing_keeps_pending_data_and_descriptors_for_the_live_guest(self):
        subprocess.run([*self.prefix, self.exe], timeout=5, check=True)

    def test_oom_after_draining_a_queue_exits_incomplete(self):
        result = subprocess.run([*self.prefix, self.exe, "oom"], capture_output=True, timeout=5)
        self.assertEqual(result.returncode, 77, result.stderr)

    def test_cross_slot_stage_paths_normalize_and_restore_after_origin_purge(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            slot_a_vk = base / "slotA" / "vk"
            slot_b_vk = base / "slotB" / "vk"
            slot_a_vk.mkdir(parents=True)
            slot_b_vk.mkdir(parents=True)
            origin = slot_a_vk / "42.bin"
            origin.write_bytes(b"gpustate")
            os.link(origin, slot_b_vk / "42.bin")
            (base / "vk").symlink_to(slot_b_vk)
            origin.unlink()
            slot_a_vk.rmdir()
            (base / "slotA").rmdir()
            subprocess.run([*self.prefix, self.exe, "stage", str(base)], timeout=5, check=True)

    def test_sigterm_during_dump_and_wait(self):
        for mode in ("during", "signal"):
            with self.subTest(mode=mode):
                self.exercise(mode)

    def test_commit_wins_over_sigterm_while_queued_or_read(self):
        for mode in ("queued", "read"):
            with self.subTest(mode=mode):
                self.exercise(mode, b"K")

    def test_damaged_live_queues_only_prevent_an_untouched_abort(self):
        for mode in ("half", "external", "probe"):
            for command in (b"K", b"A"):
                with self.subTest(mode=mode, command=command):
                    self.exercise(mode, command)

    def test_only_commit_kills(self):
        for command in (b"K", b"A", None, b"?"):
            with self.subTest(command=command):
                self.exercise("ready", command)
        self.exercise("cli")
