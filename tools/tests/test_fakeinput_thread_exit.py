from pathlib import Path
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "app/src/main/cpp/fakeinput_steam.cpp"
BUILDS = ["tools/components/build-arm64-preloads.sh", "tools/linuxfs/build-x86-preloads.sh",
          "tools/build_local.sh", "tools/bionic-runtime/build.sh"]
FLAGS = ["-shared", "-fPIC", "-O2", "-Wno-attributes", "-pthread", "-std=c++17", "-fno-exceptions",
         "-static-libstdc++", "-static-libgcc", "-Wl,--exclude-libs,ALL"]

# Wine ends a thread by calling pthread_exit from a signal handler; the thread may be waiting in poll() through
# fakeinput's hook, which the forced unwind then has to pass.
PROGRAM = r"""
#define _GNU_SOURCE
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <unistd.h>

static int fds[2];

static void quit(int sig) {
    (void)sig;
    pthread_exit(NULL);
}

static void *waiter(void *arg) {
    (void)arg;
    struct pollfd p = {fds[0], POLLIN, 0};
    poll(&p, 1, -1);
    return NULL;
}

int main(void) {
    signal(SIGQUIT, quit);
    if (pipe(fds) != 0) return 2;
    pthread_t t;
    pthread_create(&t, NULL, waiter, NULL);
    usleep(200000);
    pthread_kill(t, SIGQUIT);
    pthread_join(t, NULL);
    puts("ok");
    return 0;
}
"""


class FakeinputBuildFlagsTest(unittest.TestCase):
    def test_every_build_compiles_without_exceptions(self):
        for build in BUILDS:
            lines = (ROOT / build).read_text().splitlines()
            commands = [" ".join(lines[max(0, i - 2):i + 1]) for i, line in enumerate(lines)
                        if "fakeinput_steam.cpp" in line and not line.lstrip().startswith("echo")]
            commands = [c for c in commands if "-shared" in c]
            self.assertTrue(commands, build)
            for command in commands:
                self.assertIn("-fno-exceptions", command, build)


@unittest.skipUnless(sys.platform == "linux" and shutil.which("gcc") and shutil.which("g++"),
                     "needs Linux, gcc and g++")
class FakeinputThreadExitTest(unittest.TestCase):
    def test_a_thread_ended_while_it_waits_in_poll_does_not_abort_the_process(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp)
            (path / "program.c").write_text(PROGRAM)
            subprocess.run(["gcc", "-pthread", "-o", str(path / "program"), str(path / "program.c")], check=True)
            subprocess.run(["g++", *FLAGS, "-o", str(path / "libfakeinput.so"), str(SOURCE), "-ldl"], check=True)
            result = subprocess.run([str(path / "program")],
                                    env=dict(os.environ, LD_PRELOAD=str(path / "libfakeinput.so")),
                                    capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout, "ok\n")


if __name__ == "__main__":
    unittest.main()
