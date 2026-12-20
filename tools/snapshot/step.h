#pragma once

#include <errno.h>
#include <signal.h>
#include <stdint.h>
#include <sys/ptrace.h>
#include <sys/wait.h>

// On arm64, stepping a syscall can stop in Linux's user_single_step_report(), which uses
// SI_USER with no sender. A SIGTRAP queued by the application must go back to the thread.
static int step_trap(const siginfo_t *info) {
  return info->si_code > 0 || (info->si_code == SI_USER && info->si_pid == 0);
}

#define STEP_MASK_LOST (-2)

// Linux resets the process-wide handler to SIG_DFL when it forces a single-step trap on a thread
// blocking SIGTRAP. Leave it unblocked only for the step, even when another signal stops it first.
// Returns 1 for a step, 0 for a signal to give back or a negative value on failure.
static int step_stopped(pid_t tid, int *status) {
  const uint64_t trap = 1ULL << (SIGTRAP - 1);
  uint64_t mask;
  if (ptrace(PTRACE_GETSIGMASK, tid, sizeof(mask), &mask) != 0) return -1;
  uint64_t during = mask & ~trap;
  if (mask != during && ptrace(PTRACE_SETSIGMASK, tid, sizeof(during), &during) != 0) return -1;

  int result = -1;
  if (ptrace(PTRACE_SINGLESTEP, tid, 0, 0) == 0) {
    pid_t stopped;
    do {
      stopped = waitpid(tid, status, __WALL);
    } while (stopped < 0 && errno == EINTR);
    if (stopped == tid && WIFSTOPPED(*status)) {
      result = WSTOPSIG(*status) == SIGTRAP;
      if (result) {
        siginfo_t info;
        result = ptrace(PTRACE_GETSIGINFO, tid, 0, &info) == 0 ? step_trap(&info) : -1;
      }
    } else if (stopped == tid) {
      errno = ESRCH;
    }
  }
  if (mask != during && ptrace(PTRACE_SETSIGMASK, tid, sizeof(mask), &mask) != 0) return STEP_MASK_LOST;
  return result;
}
