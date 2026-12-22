from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

BIONIC = Path(__file__).resolve().parents[1] / "bionic-runtime"

HARNESS = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/ioctl.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

static int mode;
static int mock_dev = -1;
static int mock_sem = -1;
static int mock_mtx = -1;
static int mock_ev = -1;
static int openat_calls;

static long mock_syscall(long num, ...);
#define syscall(...) mock_syscall(__VA_ARGS__)
#include "execshim.c"
#undef syscall

void ddh_bionic_exec(const char *file, char *const args[], char *const envp[], const char *path, char *const argv[]) {
    (void)file; (void)args; (void)envp; (void)path; (void)argv;
}

static long mock_syscall(long num, ...) {
    va_list ap;
    va_start(ap, num);
    if (num == SYS_openat) {
        int dirfd = va_arg(ap, int);
        const char *path = va_arg(ap, const char *);
        int flags = va_arg(ap, int);
        int perm = va_arg(ap, int);
        va_end(ap);
        if (path && strcmp(path, "/dev/ntsync") == 0) {
            openat_calls++;
            mock_dev = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDONLY | O_CLOEXEC, 0);
            return mock_dev;
        }
        return syscall(num, dirfd, path, flags, perm);
    }
    if (num == SYS_close) {
        int fd = va_arg(ap, int);
        va_end(ap);
        return syscall(num, fd);
    }
    if (num == SYS_ioctl) {
        int fd = va_arg(ap, int);
        unsigned long req = va_arg(ap, unsigned long);
        void *arg = va_arg(ap, void *);
        va_end(ap);
        if (fd == mock_dev) {
            if (mode == 1) { errno = ENOTTY; return -1; }
            if (mode == 2 && req == DDB_NS_CREATE_SEM) return 0;
            if (mode == 3 && req == DDB_NS_CREATE_EVENT) { errno = ENOTTY; return -1; }
            if (req == DDB_NS_CREATE_SEM) {
                mock_sem = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDONLY | O_CLOEXEC, 0);
                return mock_sem;
            }
            if (req == DDB_NS_CREATE_MUTEX) {
                mock_mtx = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDONLY | O_CLOEXEC, 0);
                return mock_mtx;
            }
            if (req == DDB_NS_CREATE_EVENT) {
                mock_ev = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDONLY | O_CLOEXEC, 0);
                return mock_ev;
            }
            if (req == DDB_NS_WAIT_ANY) {
                struct ddb_ntsync_wait_args *w = (struct ddb_ntsync_wait_args *)arg;
                w->index = 0;
                return 0;
            }
            errno = ENOTTY;
            return -1;
        }
        if (fd == mock_sem && req == DDB_NS_SEM_READ) {
            struct ddb_ntsync_sem_args *s = (struct ddb_ntsync_sem_args *)arg;
            s->count = 1; s->max = 1;
            return 0;
        }
        if (fd == mock_mtx && req == DDB_NS_MUTEX_READ) {
            struct ddb_ntsync_mutex_args *m = (struct ddb_ntsync_mutex_args *)arg;
            m->owner = 1; m->count = 1;
            return 0;
        }
        if (fd == mock_ev && req == DDB_NS_EVENT_READ) {
            struct ddb_ntsync_event_args *e = (struct ddb_ntsync_event_args *)arg;
            e->manual = 1; e->signaled = 1;
            return 0;
        }
        return syscall(num, fd, req, arg);
    }
    va_end(ap);
    errno = ENOSYS;
    return -1;
}

int main(void) {
    setenv("WINENTSYNC", "1", 1);
    unsetenv("PROTON_NO_NTSYNC");
    int stdin_was_open = fcntl(0, F_GETFD) >= 0;

    /* Modes 1..3: ENOTTY on CREATE_SEM, legacy RFC 0 return, partial backport missing CREATE_EVENT */
    for (mode = 1; mode <= 3; mode++) {
        errno = 0;
        int fd = open("/dev/ntsync", O_RDONLY | O_CLOEXEC);
        if (fd != -1 || errno != ENOENT) { printf("FAIL open mode=%d fd=%d errno=%d\n", mode, fd, errno); return 1; }
        if (stdin_was_open && fcntl(0, F_GETFD) < 0) { printf("FAIL closed stdin mode=%d\n", mode); return 1; }
        if (fcntl(mock_dev, F_GETFD) >= 0) { printf("FAIL leaked mock_dev mode=%d\n", mode); return 1; }
        errno = 0;
        fd = __open_2("/dev/ntsync", O_RDONLY | O_CLOEXEC);
        if (fd != -1 || errno != ENOENT) { printf("FAIL __open_2 mode=%d fd=%d errno=%d\n", mode, fd, errno); return 1; }
        errno = 0;
        fd = __openat_2(AT_FDCWD, "/dev/ntsync", O_RDONLY | O_CLOEXEC);
        if (fd != -1 || errno != ENOENT) { printf("FAIL __openat_2 mode=%d fd=%d errno=%d\n", mode, fd, errno); return 1; }
    }

    /* Mode 4: compatible kernel /dev/ntsync passes through */
    mode = 4;
    errno = EAGAIN;
    int fd = open("/dev/ntsync", O_RDONLY | O_CLOEXEC);
    if (fd < 0 || fd != mock_dev || errno != EAGAIN) {
        printf("FAIL passthrough fd=%d mock=%d errno=%d\n", fd, mock_dev, errno);
        return 1;
    }
    close(fd);

    /* WINENTSYNC=0 and PROTON_NO_NTSYNC=1 hide /dev/ntsync without calling host openat */
    int before = openat_calls;
    setenv("WINENTSYNC", "0", 1);
    errno = 0;
    fd = openat(AT_FDCWD, "/dev/ntsync", O_RDONLY | O_CLOEXEC);
    if (fd != -1 || errno != ENOENT || openat_calls != before) {
        printf("FAIL winentsync=0 fd=%d errno=%d calls=%d/%d\n", fd, errno, openat_calls, before);
        return 1;
    }
    setenv("WINENTSYNC", "1", 1);
    setenv("PROTON_NO_NTSYNC", "1", 1);
    errno = 0;
    fd = open64("/dev/ntsync", O_RDONLY | O_CLOEXEC);
    if (fd != -1 || errno != ENOENT || openat_calls != before) {
        printf("FAIL proton_no_ntsync fd=%d errno=%d calls=%d/%d\n", fd, errno, openat_calls, before);
        return 1;
    }

    /* Ordinary files are unaffected */
    fd = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (fd < 0) { printf("FAIL ordinary open errno=%d\n", errno); return 1; }
    close(fd);

    printf("bionic execshim ntsync ok\n");
    return 0;
}
"""


class BionicExecshimNtsyncTest(unittest.TestCase):
    def test_kernel_ntsync_probe_hide_and_passthrough(self):
        if not shutil.which("cc"):
            self.skipTest("no compiler")
        with tempfile.TemporaryDirectory() as td:
            tmp = Path(td)
            src = tmp / "harness.c"
            src.write_text(HARNESS)
            binary = tmp / "harness"
            subprocess.run(["cc", "-O2", "-Wall", "-Wextra", "-I", str(BIONIC), "-o", str(binary), str(src), "-ldl"],
                           check=True)
            out = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
            self.assertEqual(out.returncode, 0, out.stdout + out.stderr)
            self.assertIn("bionic execshim ntsync ok", out.stdout)


if __name__ == "__main__":
    unittest.main()
