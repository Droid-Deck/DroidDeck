from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

SNAPSHOT = Path(__file__).resolve().parents[1] / "snapshot"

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
