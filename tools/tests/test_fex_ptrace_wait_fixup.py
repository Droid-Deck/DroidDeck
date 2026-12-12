import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PATCHES = REPO / "tools/fex/patches"
PATCH = PATCHES / "0031-ptrace-wait-fixups-for-waitid-and-32-bit-waits.patch"
SYSCALLS = "Source/Tools/LinuxEmulation/LinuxSyscalls/"

HARNESS = r"""
#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <sys/ptrace.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#define SYSCALL_DEF(name) SYS_##name
#define SYSCALL_ERRNO() return Result

namespace PtraceEmu {
static pid_t FakeStop = -1;
static pid_t FexSignal = -1;
static int Calls;
static int LastStatus;

bool FixupWaitStatus(pid_t Pid, int* Status) {
  ++Calls;
  LastStatus = *Status;
  if (Pid == FexSignal && WIFSTOPPED(*Status) && WSTOPSIG(*Status) == SIGSEGV) {
    ptrace(PTRACE_CONT, Pid, nullptr, nullptr);
    return true;
  }
  if (Pid == FakeStop && WIFSTOPPED(*Status) && WSTOPSIG(*Status) == SIGSTOP) {
    *Status = (*Status & ~0xff00) | (SIGSEGV << 8);
  }
  return false;
}

FIXUP_WAIT_INFO
}

static uint64_t Waitid(int which, pid_t upid, siginfo_t* info, int options, struct rusage* ru) {
WAITID_BODY
}

static pid_t Traced(int Signal, int Code) {
  pid_t Pid = fork();
  if (Pid == 0) {
    ptrace(PTRACE_TRACEME, 0, nullptr, nullptr);
    raise(Signal);
    _exit(Code);
  }
  return Pid;
}

int main(int argc, char** argv) {
  const char* Mode = argv[1];
  if (!strcmp(Mode, "convert")) {
    siginfo_t Info {};
    Info.si_code = atoi(argv[2]);
    Info.si_status = atoi(argv[3]);
    Info.si_pid = atoi(argv[4]);
    PtraceEmu::FakeStop = Info.si_pid;
    const bool Again = PtraceEmu::FixupWaitInfo(&Info);
    printf("%d %d %d %d\n", PtraceEmu::Calls, PtraceEmu::LastStatus, Info.si_status, Again);
    return 0;
  }
  if (!strcmp(Mode, "fake-stop")) {
    pid_t Pid = Traced(SIGSTOP, 7);
    PtraceEmu::FakeStop = Pid;
    siginfo_t Info {};
    uint64_t Result = Waitid(P_PID, Pid, &Info, WEXITED | WSTOPPED, nullptr);
    printf("%d %d %d\n", (int)Result, Info.si_code, Info.si_status);
    ptrace(PTRACE_CONT, Pid, nullptr, nullptr);
    Result = Waitid(P_PID, Pid, &Info, WEXITED, nullptr);
    printf("%d %d %d\n", (int)Result, Info.si_code, Info.si_status);
    return 0;
  }
  if (!strcmp(Mode, "fex-signal") || !strcmp(Mode, "fex-signal-null")) {
    pid_t Pid = Traced(SIGSEGV, 5);
    PtraceEmu::FexSignal = Pid;
    siginfo_t Info {};
    siginfo_t* Out = strcmp(Mode, "fex-signal") ? nullptr : &Info;
    uint64_t Result = Waitid(P_PID, Pid, Out, WEXITED | WSTOPPED, nullptr);
    printf("%d %d %d %d\n", (int)Result, Info.si_code, Info.si_status, PtraceEmu::Calls);
    printf("%d\n", waitpid(Pid, nullptr, WNOHANG) == -1 && errno == ECHILD);
    return 0;
  }
  return 2;
}
"""


def blocks():
    return {re.match(r"a/(\S+) ", block).group(1): block
            for block in re.split(r"^diff --git ", PATCH.read_text(), flags=re.M)[1:]}


def added(name):
    return [line[1:] for line in blocks()[SYSCALLS + name].splitlines() if line.startswith("+") and not line.startswith("+++")]


def fixup_wait_info():
    lines = added("PtraceEmu.cpp")
    start = lines.index("bool FixupWaitInfo(siginfo_t* Info) {")
    return "\n".join(lines[start:lines.index("}", start) + 1])


def waitid_body():
    lines = added("Syscalls/Passthrough.cpp")
    start = lines.index("      siginfo_t Local {};")
    return "\n".join(lines[start:lines.index("      SYSCALL_ERRNO();", start) + 1])


@unittest.skipUnless(sys.platform.startswith("linux"), "needs Linux waitid and ptrace")
class PtraceWaitFixupTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        compiler = shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            raise unittest.SkipTest("no C++ compiler")
        cls.tmp = tempfile.TemporaryDirectory()
        source = Path(cls.tmp.name) / "wait.cpp"
        source.write_text(HARNESS.replace("FIXUP_WAIT_INFO", fixup_wait_info()).replace("WAITID_BODY", waitid_body()))
        cls.binary = Path(cls.tmp.name) / "wait"
        subprocess.run([compiler, "-std=c++20", "-O1", "-o", str(cls.binary), str(source)], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def run_mode(self, *args):
        out = subprocess.run([str(self.binary), *map(str, args)], capture_output=True, text=True, check=True, timeout=30).stdout
        return [[int(value) for value in line.split()] for line in out.splitlines()]

    def convert(self, code, si_status, pid=4242):
        calls, status, si_status, again = self.run_mode("convert", code, si_status, pid)[0]
        return calls, status, si_status, again

    def test_exits_reach_the_fixup_as_wait_statuses(self):
        calls, status, _, _ = self.convert(os.CLD_EXITED, 3)
        self.assertEqual(1, calls)
        self.assertTrue(os.WIFEXITED(status))
        self.assertEqual(3, os.WEXITSTATUS(status))
        _, status, _, _ = self.convert(os.CLD_KILLED, 9)
        self.assertTrue(os.WIFSIGNALED(status))
        self.assertEqual(9, os.WTERMSIG(status))
        self.assertFalse(os.WCOREDUMP(status))
        _, status, _, _ = self.convert(os.CLD_DUMPED, 11)
        self.assertEqual(11, os.WTERMSIG(status))
        self.assertTrue(os.WCOREDUMP(status))

    def test_ptrace_stops_keep_their_event_bits(self):
        _, status, si_status, again = self.convert(os.CLD_TRAPPED, 0x405)
        self.assertTrue(os.WIFSTOPPED(status))
        self.assertEqual(5, os.WSTOPSIG(status))
        self.assertEqual(4, status >> 16)
        self.assertEqual(0x405, si_status)
        self.assertEqual(0, again)

    def test_a_rewritten_stop_signal_goes_back_into_the_siginfo(self):
        _, _, si_status, again = self.convert(os.CLD_TRAPPED, 19)
        self.assertEqual(11, si_status)
        self.assertEqual(0, again)

    def test_job_control_and_empty_results_skip_the_fixup(self):
        self.assertEqual(0, self.convert(os.CLD_STOPPED, 19)[0])
        self.assertEqual(0, self.convert(os.CLD_CONTINUED, 18)[0])
        self.assertEqual(0, self.convert(os.CLD_TRAPPED, 19, pid=0)[0])

    def test_the_tracer_sees_the_guest_signal_instead_of_the_fake_stop(self):
        first, second = self.run_mode("fake-stop")
        self.assertEqual([0, os.CLD_TRAPPED, 11], first)
        self.assertEqual([0, os.CLD_EXITED, 7], second)

    def test_fex_signals_are_continued_without_reaching_the_tracer(self):
        (result, code, si_status, calls), (reaped,) = self.run_mode("fex-signal")
        self.assertEqual([0, os.CLD_EXITED, 5, 2], [result, code, si_status, calls])
        self.assertEqual(1, reaped)

    def test_a_null_siginfo_still_goes_through_the_fixup(self):
        (result, _, _, calls), (reaped,) = self.run_mode("fex-signal-null")
        self.assertEqual([0, 2], [result, calls])
        self.assertEqual(1, reaped)


class PtraceWaitFixupPatchTest(unittest.TestCase):
    def test_every_i386_wait_call_goes_through_the_fixup(self):
        body = added("x32/Thread.cpp")
        self.assertIn("    } while (static_cast<int64_t>(Result) > 0 && FEX::HLE::PtraceEmu::FixupWaitStatus(static_cast<pid_t>(Result), status));", body)
        self.assertIn("    } while (static_cast<int64_t>(Result) > 0 && FEX::HLE::PtraceEmu::FixupWaitStatus(static_cast<pid_t>(Result), wstatus));", body)
        self.assertIn("                              } while (Result == 0 && FEX::HLE::PtraceEmu::FixupWaitInfo(&info64));", body)
        self.assertIn("                                Result = ::syscall(SYSCALL_DEF(waitid), which, upid, &info64, options, usage64_p);", body)

    def test_only_the_wait_handlers_and_ptrace_emulation_change(self):
        names = {"PtraceEmu.cpp", "PtraceEmu.h", "Syscalls/Passthrough.cpp", "x32/Thread.cpp"}
        self.assertEqual({SYSCALLS + name for name in names}, set(blocks()))

    def test_patch_applies_after_the_ptrace_emulation_patches(self):
        names = sorted(path.name for path in PATCHES.glob("*.patch"))
        index = names.index(PATCH.name)
        self.assertLess(names.index("0021-anticheat-ptrace-seccomp-and-proc-emulation.patch"), index)
        self.assertLess(names.index("0025-ptrace-state-across-exec.patch"), index)
        self.assertNotIn("Fixed-upstream", PATCH.read_text())

    def test_no_comments_are_added(self):
        lines = [line for name in blocks() for line in added(name.removeprefix(SYSCALLS))]
        self.assertFalse([line for line in lines if line.strip().startswith(("//", "/*"))])


if __name__ == "__main__":
    unittest.main()
