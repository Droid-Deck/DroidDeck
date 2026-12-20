from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

INTERRUPTED_CALL = r"""
#define main ddsnap_main
#include "ddsnap.c"
#undef main

static volatile sig_atomic_t attempts, restored, lose_mask;

long __wrap_ptrace(int request, pid_t tid, long addr, void *data) {
  switch (request) {
    case PTRACE_GETREGSET: memset(((struct iovec *)data)->iov_base, 0, sizeof(struct user_pt_regs)); break;
    case PTRACE_SETREGSET:
      if (objdata < 0 || access("objects.data", F_OK)) _exit(8);
      restored = ((struct user_pt_regs *)((struct iovec *)data)->iov_base)->pc == 0;
      break;
    case PTRACE_GETSIGMASK: *(uint64_t *)data = lose_mask ? (1ULL << (SIGTRAP - 1)) : 0; break;
    case PTRACE_SETSIGMASK:
      if (*(uint64_t *)data) { errno = EIO; return -1; }
      break;
    case PTRACE_SINGLESTEP:
      if (++attempts == 2) { errno = EIO; return -1; }
      break;
    case PTRACE_GETSIGINFO:
      *(siginfo_t *)data = (siginfo_t){.si_signo = SIGTRAP, .si_code = SI_USER};
      ((siginfo_t *)data)->si_pid = lose_mask ? 0 : getpid();
      break;
    default: _exit(4);
  }
  return 0;
}

pid_t __wrap_waitpid(pid_t tid, int *status, int options) {
  *status = (SIGTRAP << 8) | 0x7f;
  return tid;
}

static void received(int sig) { _exit(restored && attempts == 2 ? 0 : 5); }

int main(int argc, char **argv) {
  lose_mask = argc > 1;
  target = getpid();
  svc_addr = 4;
  dump_dir = ".";
  uint32_t svc = SVC_0;
  struct user_pt_regs regs = {0};
  uint64_t hook[][2] = {{0, 4}};
  mem_fd = open("code", O_RDWR | O_CREAT | O_TRUNC, 0600);
  if (mem_fd < 0 || write(mem_fd, &svc, sizeof(svc)) != sizeof(svc)) return 7;
  step_to_call(target, &regs, hook, 1);
  if (objdata >= 0 || !access("objects.data", F_OK)) return 9;
  signal(SIGTRAP, received);
  inject(target, SYS_getpid, 0, 0, 0, 0);
  return 6;
}
"""

HARNESS = r"""
#define _GNU_SOURCE
#include <sys/ptrace.h>
#include <sys/prctl.h>
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

static int fail_step;
#define ptrace(op, ...) ((op) == PTRACE_SINGLESTEP && fail_step ? (errno = EIO, -1L) : ptrace(op, __VA_ARGS__))
#include "step.h"
#undef ptrace

static void handler(int sig) { (void)sig; }

int main(int argc, char **argv) {
  alarm(10);
  if (argc != 4) return 1;
  siginfo_t syscall_stop = {.si_signo = SIGTRAP, .si_code = SI_USER};
  if (!step_trap(&syscall_stop)) return 15;
  syscall_stop.si_pid = getpid();
  if (step_trap(&syscall_stop)) return 16;
  int blocked = atoi(argv[1]), pending = atoi(argv[2]);
  fail_step = atoi(argv[3]);
  pid_t child = fork();
  if (child < 0) return 2;
  if (!child) {
    prctl(PR_SET_PDEATHSIG, SIGKILL);
    struct sigaction act = {.sa_handler = handler};
    sigset_t mask;
    sigemptyset(&mask);
    sigaddset(&mask, SIGUSR2);
    if (blocked) sigaddset(&mask, SIGTRAP);
    if (sigaction(SIGTRAP, &act, NULL) || sigprocmask(SIG_SETMASK, &mask, NULL)) _exit(3);
    if (ptrace(PTRACE_TRACEME, 0, 0, 0)) _exit(errno == EPERM ? 77 : 4);
    raise(SIGSTOP);
    if (sigaction(SIGTRAP, NULL, &act) || act.sa_handler != handler) _exit(5);
    if (sigprocmask(SIG_SETMASK, NULL, &mask) || sigismember(&mask, SIGTRAP) != blocked ||
        !sigismember(&mask, SIGUSR2)) _exit(6);
    _exit(0);
  }
  int status;
  if (waitpid(child, &status, 0) != child) return 7;
  if (WIFEXITED(status)) return WEXITSTATUS(status);
  if (!WIFSTOPPED(status) || WSTOPSIG(status) != SIGSTOP) return 8;
  if (pending && kill(child, pending)) return 9;
  int stepped = step_stopped(child, &status);
  if (fail_step) {
    if (stepped != -1 || errno != EIO) return 10;
  } else if (pending) {
    if (stepped != 0 || WSTOPSIG(status) != pending) return 11;
  } else if (stepped != 1) return 12;
  if (ptrace(PTRACE_DETACH, child, 0, 0)) return 13;
  if (waitpid(child, &status, 0) != child || !WIFEXITED(status)) return 14;
  return WEXITSTATUS(status);
}
"""


@unittest.skipUnless(sys.platform == "linux" and shutil.which("cc"), "needs a native Linux compiler")
class DdsnapStepTest(unittest.TestCase):
    def test_interrupted_call_gives_back_the_signal_if_the_next_step_fails(self):
        from tools.tests.test_usr2_preload import runner

        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "interrupted"
            subprocess.run([cc, "-O1", "-w", "-I", str(SNAPSHOT),
                            "-Wl,--wrap=ptrace,--wrap=waitpid", "-x", "c", "-", "-o", str(exe)],
                           input=INTERRUPTED_CALL, text=True, check=True)
            subprocess.run([*prefix, exe], cwd=tmp, timeout=15, check=True)
            (Path(tmp) / "objects.data").unlink()
            result = subprocess.run([*prefix, exe, "lose-mask"], cwd=tmp, timeout=15, capture_output=True)
            self.assertEqual(result.returncode, 77, result.stderr)

    def test_step_preserves_the_handler_and_original_thread_mask(self):
        import signal

        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "step"
            subprocess.run(["cc", "-O2", "-Wall", "-Werror", "-I", str(SNAPSHOT), "-x", "c", "-", "-o", str(exe)],
                           input=HARNESS, text=True, check=True)
            for blocked, pending, fail in [(0, 0, 0), (1, 0, 0), (1, signal.SIGUSR1, 0),
                                           (0, signal.SIGTRAP, 0), (1, signal.SIGTRAP, 0), (1, 0, 1)]:
                with self.subTest(blocked=blocked, pending=pending, fail=fail):
                    result = subprocess.run([exe, str(blocked), str(int(pending)), str(fail)], timeout=15)
                    if result.returncode == 77:
                        self.skipTest("kernel denies tracing a child")
                    self.assertEqual(result.returncode, 0)
