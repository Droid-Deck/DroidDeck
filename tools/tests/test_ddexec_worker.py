import fcntl
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_ddexec_reexec import SOURCE, SYSROOT, ndk_clang
from tools.tests.test_usr2_preload import runner

PROGRAM = r"""
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 3) return 1;
    int source = atoi(argv[1]);
    if (fcntl(source, F_GETFD) != -1 || errno != EBADF) return 2;
    char text[32];
    ssize_t n = read(5, text, sizeof(text));
    if (n <= 0) return 3;
    if (write(1, text, n) != n) return 4;
    printf("|%s|%s\n", argv[2], getenv("WORKER_PROBE"));
    return 0;
}
"""


class DdexecWorkerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cc, cls.prefix = runner()
        clang = ndk_clang()
        if not cc or not clang or not SYSROOT.is_dir():
            raise unittest.SkipTest("no ARM64 toolchain or runner")
        cls.tmp = tempfile.TemporaryDirectory()
        tmp = Path(cls.tmp.name)
        cls.loader = tmp / "libddexec.so"
        subprocess.run(
            [clang, "--target=aarch64-linux-android29", "-isystem", str(SYSROOT / "include"),
             "-shared", "-fPIC", "-O2", "-ffreestanding", "-fno-builtin",
             "-fno-stack-protector", "-fno-asynchronous-unwind-tables", "-nostdlib",
             "-Wl,-e,_start", "-Wl,-z,noexecstack", "-Wl,--no-undefined",
             "-Wl,-Bsymbolic", "-o", str(cls.loader), str(SOURCE)],
            check=True,
        )
        (tmp / "probe.c").write_text(PROGRAM)
        cls.program = tmp / "probe"
        subprocess.run([cc, "-O1", "-o", str(cls.program), str(tmp / "probe.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def launch(self, mapping, args=(), descriptors=()):
        env = {k: v for k, v in os.environ.items() if not k.startswith(("DDNATV_", "LD_", "QEMU_"))}
        env["WORKER_PROBE"] = "kept value"
        return subprocess.run(
            self.prefix + [str(self.loader), "--worker", mapping] + list(args),
            env=env, pass_fds=descriptors, capture_output=True, text=True, timeout=20,
        )

    def test_remaps_after_exec_and_closes_the_staged_descriptor(self):
        read_fd, write_fd = os.pipe()
        try:
            source = fcntl.fcntl(read_fd, fcntl.F_DUPFD, 1200)
            try:
                os.write(write_fd, b"forwarded")
                args = [str(self.loader), str(SYSROOT / "lib/ld-linux-aarch64.so.1"), "ld.so",
                        "--library-path", str(SYSROOT / "lib"), str(self.program), str(source), "a b"]
                result = self.launch(f"{source}:5", args, (source,))
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual("forwarded|a b|kept value\n", result.stdout)
            finally:
                os.close(source)
        finally:
            os.close(read_fd)
            os.close(write_fd)

    def test_empty_mapping_executes_a_host_program(self):
        result = self.launch("", ["/bin/echo", "a b"])
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("a b\n", result.stdout)

    def test_multiple_mappings_preserve_forwarded_stdout(self):
        read_fd, write_fd = os.pipe()
        output_read, output_write = os.pipe()
        source = fcntl.fcntl(read_fd, fcntl.F_DUPFD, 1200)
        output_source = fcntl.fcntl(output_write, fcntl.F_DUPFD, 1200)
        try:
            os.write(write_fd, b"forwarded")
            args = [str(self.loader), str(SYSROOT / "lib/ld-linux-aarch64.so.1"), "ld.so",
                    "--library-path", str(SYSROOT / "lib"), str(self.program), str(source), "a b"]
            result = self.launch(f"{source}:5,{output_source}:1", args, (source, output_source))
        finally:
            for fd in (read_fd, write_fd, source, output_source, output_write):
                os.close(fd)
        try:
            output = os.read(output_read, 4096).decode()
        finally:
            os.close(output_read)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stdout)
        self.assertEqual("forwarded|a b|kept value\n", output)

    def test_invalid_mapping_refuses_to_run_the_program(self):
        for mapping in ("x:5", "1200", "1200:x", "2147483648:5"):
            with self.subTest(mapping=mapping):
                result = self.launch(mapping, ["/bin/echo", "should not run"])
                self.assertEqual(127, result.returncode)
                self.assertIn("invalid worker fd map", result.stderr)
                self.assertEqual("", result.stdout)

    def test_missing_source_refuses_to_run_the_program(self):
        result = self.launch("1200:5", ["/bin/echo", "should not run"])
        self.assertEqual(127, result.returncode)
        self.assertIn("cannot place worker fd", result.stderr)
        self.assertEqual("", result.stdout)

    def test_missing_command_fails_cleanly(self):
        result = self.launch("")
        self.assertEqual(127, result.returncode)
        self.assertIn("usage", result.stderr)


if __name__ == "__main__":
    unittest.main()
