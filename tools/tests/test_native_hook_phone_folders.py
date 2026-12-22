import contextlib
import os
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest

from tools.tests.test_usr2_preload import runner, starts_programs

IDS = 32768
FILES = 524288
HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

PROGRAM = r"""
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <pthread.h>
#include <signal.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <unistd.h>
#include <wchar.h>

static const char *looked;
static volatile int looking = 1;
static void *look(void *arg) {
  struct stat st;
  while (looking) stat(looked, &st);
  return arg;
}
static FILE *moved;
static long wrote[2];
static void *buffered(void *arg) {
  while (looking) wrote[0] += fputs("bbbbbbbbbb", moved) >= 0 ? 10 : 0;
  return arg;
}
static void *raw_writes(void *arg) {
  while (looking) { ssize_t n = write((int)(long)arg, "r", 1); wrote[1] += n > 0 ? n : 0; }
  return NULL;
}
static void look_once(int sig) {
  struct stat st;
  int saved = errno;
  (void)sig;
  stat(looked, &st);
  errno = saved;
}

int main(int argc, char **argv) {
  const char *op = argv[1];
  if (!strcmp(op, "mkstemp")) {
    char t[512];
    snprintf(t, sizeof(t), "%s/tmpXXXXXX", argv[2]);
    int fd = mkstemp(t);
    if (fd < 0) { printf("fail %d\n", errno); return 1; }
    if (write(fd, "kept", 4) != 4) { printf("write %d\n", errno); return 1; }
    close(fd);
    printf("%s\n", strrchr(t, '/') + 1);
  } else if (!strcmp(op, "mkstemps")) {
    char t[512];
    snprintf(t, sizeof(t), "%s/tmpXXXXXX.sav", argv[2]);
    int fd = mkstemps(t, 4);
    if (fd < 0) { printf("fail %d\n", errno); return 1; }
    close(fd);
    printf("%s\n", strrchr(t, '/') + 1);
  } else if (!strcmp(op, "mkdtemp")) {
    char t[512];
    snprintf(t, sizeof(t), "%s/dirXXXXXX", argv[2]);
    if (!mkdtemp(t)) { printf("fail %d\n", errno); return 1; }
    printf("%s\n", strrchr(t, '/') + 1);
  } else if (!strcmp(op, "freopen")) {
    if (!freopen(argv[2], "w", stdout)) { fprintf(stderr, "fail %d\n", errno); return 1; }
    printf("redirected\n");
    fflush(stdout);
    fprintf(stderr, "ok\n");
  } else if (!strcmp(op, "rewide")) {
    FILE *f = fopen(argv[2], "w");
    if (!f || fwide(f, 1) <= 0 || fputwc(L'w', f) == WEOF) return 1;
    if (!(f = freopen(argv[3], "wx", f))) { printf("fail %d\n", errno); return 1; }
    int wide = fwide(f, 0);
    int put = fputs("bytes", f);
    printf("%d %d", wide, put >= 0);
    // and a stream that only read
    fclose(f);
    if (!(f = fopen(argv[2], "r")) || !(f = freopen(argv[3], "a", f))) return 1;
    put = fputs(" more", f);
    int closed = fclose(f);
    printf(" %d %d\n", put >= 0, closed);
  } else if (!strcmp(op, "opendir")) {
    printf("%d\n", open(argv[2], O_RDWR | O_CREAT | O_DIRECTORY, 0644) < 0 ? errno : 0);
  } else if (!strcmp(op, "rename")) {
    printf("%d\n", renameat2(AT_FDCWD, argv[2], AT_FDCWD, argv[3], atoi(argv[4])) == 0 ? 0 : errno);
  } else if (!strcmp(op, "many")) {
    static int fds[300];
    char p[512];
    int same = 0;
    for (int i = 0; i < 300; i++) {
      snprintf(p, sizeof(p), "%s/f%d", argv[2], i);
      if ((fds[i] = open(p, O_WRONLY | O_CREAT, 0644)) < 0) { printf("open %d %d\n", i, errno); return 1; }
    }
    for (int i = 0; i < 300; i++) {
      struct stat a, b;
      snprintf(p, sizeof(p), "%s/f%d", argv[2], i);
      if (fstat(fds[i], &a) || stat(p, &b)) return 1;
      same += a.st_dev == b.st_dev && a.st_ino == b.st_ino;
    }
    printf("%d\n", same);
  } else if (!strcmp(op, "truncate")) {
    if (chdir(argv[2]) != 0) { printf("chdir %d\n", errno); return 1; }
    printf("%d\n", truncate(argv[3], 3) == 0 ? 0 : errno);
  } else if (!strcmp(op, "special")) {
    char p[512];
    snprintf(p, sizeof(p), "%s/link", argv[2]);
    printf("%d ", symlink("target", p) == 0 ? 0 : errno);
    snprintf(p, sizeof(p), "%s/fifo", argv[2]);
    printf("%d ", mkfifo(p, 0644) == 0 ? 0 : errno);
    snprintf(p, sizeof(p), "%s/hard", argv[2]);
    printf("%d ", link("/etc/hostname", p) == 0 ? 0 : errno);
    if (chdir(argv[2]) != 0) return 1;
    int s = socket(AF_UNIX, SOCK_STREAM, 0);
    struct sockaddr_un sun = { .sun_family = AF_UNIX };
    strcpy(sun.sun_path, "sock");
    printf("%d\n", bind(s, (struct sockaddr *)&sun, sizeof(sun)) == 0 ? 0 : errno);
  } else if (!strcmp(op, "meta")) {
    char p[512], d[512];
    snprintf(p, sizeof(p), "%s/save.dat", argv[2]);
    snprintf(d, sizeof(d), "%s/sub", argv[2]);
    printf("%d ", chmod(p, 0644) == 0 ? 0 : errno);
    printf("%d ", chmod(p, 0600) == 0 ? 0 : errno);
    printf("%d ", chmod(d, 0755) == 0 ? 0 : errno);
    struct timespec ts[2] = {{1000000000, 0}, {1000000000, 0}};
    printf("%d ", utimensat(AT_FDCWD, p, ts, 0) == 0 ? 0 : errno);
    printf("%d\n", utimensat(AT_FDCWD, d, ts, 0) == 0 ? 0 : errno);
  } else if (!strcmp(op, "rawsyscall")) {
    if (chdir(argv[2]) != 0) return 1;
    long fd = syscall(SYS_openat, AT_FDCWD, "raw.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) { printf("open %d\n", errno); return 1; }
    if (write((int)fd, "raw", 3) != 3) return 1;
    close((int)fd);
    printf("%ld\n", syscall(SYS_mkdirat, AT_FDCWD, "rawdir", 0755) == 0 ? 0L : (long)errno);
  } else if (!strcmp(op, "writestat")) {
    int fd = open(argv[2], O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (fd < 0) { printf("open %d\n", errno); return 1; }
    char buf[1234];
    memset(buf, 'x', sizeof(buf));
    if (write(fd, buf, sizeof(buf)) != (ssize_t)sizeof(buf)) return 1;
    struct stat st;
    if (stat(argv[2], &st)) { printf("stat %d\n", errno); return 1; }
    printf("%lld ", (long long)st.st_size);
    close(fd);
    stat(argv[2], &st);
    printf("%lld\n", (long long)st.st_size);
  } else if (!strcmp(op, "writestatx")) {
    int fd = open(argv[2], O_WRONLY | O_CREAT | O_TRUNC, 0644);
    struct statx x;
    struct stat st;
    if (fd < 0 || write(fd, "12345", 5) != 5) return 1;
    if (fstat(fd, &st) || statx(AT_FDCWD, argv[2], 0, STATX_BASIC_STATS, &x)) return 1;
    printf("%llu %d ", (unsigned long long)x.stx_size, x.stx_mtime.tv_sec == st.st_mtim.tv_sec && x.stx_mtime.tv_nsec == st.st_mtim.tv_nsec);
    if (write(fd, "6789", 4) != 4) return 1;
    close(fd);
    if (statx(AT_FDCWD, argv[2], 0, STATX_BASIC_STATS, &x) || stat(argv[2], &st)) return 1;
    printf("%llu %d\n", (unsigned long long)x.stx_size, x.stx_mtime.tv_sec == st.st_mtim.tv_sec && x.stx_blocks == (unsigned long long)st.st_blocks);
  } else if (!strcmp(op, "identity")) {
    struct stat first;
    if (stat(argv[2], &first)) { printf("stat %d\n", errno); return 1; }
    int fd = open(argv[2], O_WRONLY | O_CREAT, 0644), other = open(argv[3], O_WRONLY | O_CREAT, 0644);
    if (fd < 0 || other < 0) { printf("open %d\n", errno); return 1; }
    for (int i = 0; i < 3; i++) {
      struct stat a, b, c;
      struct statx x;
      if (i && mkdir(argv[4], 0755) != 0) { printf("mkdir %d\n", errno); return 1; }
      if (fstat(fd, &a) || stat(argv[2], &b) || fstat(other, &c)) return 1;
      if (statx(AT_FDCWD, argv[2], 0, STATX_INO, &x)) return 1;
      printf("%d%d ", a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_ino == first.st_ino && x.stx_ino == first.st_ino,
             c.st_ino == b.st_ino);
    }
    if (write(fd, "123456", 6) != 6) return 1;
    struct stat st;
    stat(argv[2], &st);
    printf("%lld ", (long long)st.st_size);
    char dir[512], buf[8192];
    snprintf(dir, sizeof(dir), "%s", argv[2]);
    char *name = strrchr(dir, '/');
    *name++ = 0;
    ino_t seen[4] = {0};
    DIR *d = opendir(dir);
    for (struct dirent *e; (e = readdir(d));) if (!strcmp(e->d_name, name)) seen[0] = e->d_ino;
    rewinddir(d);
    for (long n; (n = getdents64(dirfd(d), buf, sizeof(buf))) > 0;)
      for (long at = 0; at < n; at += ((struct dirent *)(buf + at))->d_reclen)
        if (!strcmp(((struct dirent *)(buf + at))->d_name, name)) seen[1] = ((struct dirent *)(buf + at))->d_ino;
    lseek(dirfd(d), 0, SEEK_SET);
    for (long n; (n = syscall(SYS_getdents64, dirfd(d), buf, sizeof(buf))) > 0;)
      for (long at = 0; at < n; at += ((struct dirent *)(buf + at))->d_reclen)
        if (!strcmp(((struct dirent *)(buf + at))->d_name, name)) seen[2] = ((struct dirent *)(buf + at))->d_ino;
    struct dirent **list;
    for (int i = scandir(dir, &list, NULL, alphasort); i-- > 0;) if (!strcmp(list[i]->d_name, name)) seen[3] = list[i]->d_ino;
    for (int i = 0; i < 4; i++) printf("%d", seen[i] == first.st_ino);
    printf("\n");
  } else if (!strcmp(op, "others")) {
    alarm(60);
    int out = open(argv[2], O_WRONLY | O_CREAT | O_TRUNC, 0644);
    if (out < 0) return 1;
    for (int i = 0; i < 3; i++) {
      if (i < 2 && write(out, "12345", 5) != 5) return 1;
      if (i == 2) close(out);
      printf("ready\n");
      fflush(stdout);
      if (getchar() == EOF) return 1;
    }
  } else if (!strcmp(op, "freopens")) {
    char name[256];
    snprintf(name, sizeof(name), "%s/0", argv[2]);
    moved = fopen(name, "a");
    if (!moved) return 1;
    pthread_t threads[2];
    pthread_create(&threads[0], NULL, buffered, NULL);
    pthread_create(&threads[1], NULL, raw_writes, (void *)(long)fileno(moved));
    for (int i = 1; i <= 40; i++) {
      snprintf(name, sizeof(name), "%s/%d", argv[2], i % 5);
      if (freopen(name, "a", moved) != moved) { printf("fail %d\n", errno); return 1; }
    }
    looking = 0;
    for (int i = 0; i < 2; i++) pthread_join(threads[i], NULL);
    printf("%ld %ld\n", wrote[0], fclose(moved) ? -1 : wrote[1]);
  } else if (!strcmp(op, "infolder")) {
    int d = open(argv[3], O_RDONLY | O_DIRECTORY), r = -1;
    if (d < 0) return 1;
    if (!strcmp(argv[4], "cwd")) {
      if (fchdir(d)) return 1;
      d = AT_FDCWD;
    }
    if (!strcmp(argv[2], "create")) r = openat(d, "./sub/../new", O_WRONLY | O_CREAT | O_EXCL, 0644);
    if (!strcmp(argv[2], "truncate")) r = openat(d, "f", O_WRONLY | O_TRUNC);
    if (!strcmp(argv[2], "mkdir")) r = mkdirat(d, "new", 0755);
    if (!strcmp(argv[2], "unlink")) r = unlinkat(d, "f", 0);
    if (!strcmp(argv[2], "rename")) r = renameat(d, "f", d, "new");
    printf("%d\n", r < 0 ? errno : 0);
  } else if (!strcmp(op, "other")) {
    struct stat a, b;
    if (stat(argv[2], &a)) return 1;
    printf("%lld ", (long long)a.st_size);
    if (atoi(argv[3]) >= 0) printf("%d ", fstat(atoi(argv[3]), &b) == 0 && a.st_dev == b.st_dev && a.st_ino == b.st_ino);
  } else if (!strcmp(op, "forks") || !strcmp(op, "signals")) {
    struct stat st;
    int fd = open(argv[2], O_WRONLY | O_CREAT, 0644), done = 0;
    if (fd < 0) return 1;
    looked = argv[3];
    if (stat(looked, &st)) return 1;
    alarm(20);
    if (op[0] == 's') {
      signal(SIGPROF, look_once);
      setitimer(ITIMER_PROF, &(struct itimerval){ { 0, 5000 }, { 0, 5000 } }, NULL);
      for (time_t end = time(NULL) + 5; time(NULL) < end;) stat(looked, &st);
      printf("done\n");
      return 0;
    }
    pthread_t threads[4];
    for (int i = 0; i < 4; i++) pthread_create(&threads[i], NULL, look, NULL);
    for (int i = 0; i < 150; i++) {
      pid_t child = fork();
      if (child == 0) { alarm(5); stat(looked, &st); _exit(0); }
      int status;
      if (waitpid(child, &status, 0) == child && status == 0) done++;
      else fprintf(stderr, "child %d ended with status %d\n", i, status);
    }
    looking = 0;
    printf("%d\n", done);
  } else if (!strcmp(op, "race")) {
    struct stat first, a, b;
    long looks = 0, wrong = 0;
    if (stat(argv[2], &first)) return 1;
    int fd = open(argv[2], O_WRONLY | O_CREAT, 0644);
    if (fd < 0) return 1;
    for (time_t end = time(NULL) + 3; time(NULL) < end; looks++) {
      if (stat(argv[2], &a) || fstat(fd, &b)) { printf("gone %d\n", errno); return 1; }
      wrong += a.st_ino != first.st_ino || b.st_ino != first.st_ino;
    }
    printf("%ld %d\n", wrong, looks > 1000);
  }
  return 0;
}
"""


class FakeBridge:
    """The app's side (PhoneFolderBridge.kt) for one chosen folder: `real` served as the tree `shadow`."""

    def __init__(self, name, base, real):
        self.base, self.real = base, real
        self.sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        self.sock.bind("\0" + name)
        self.sock.listen(16)
        self.seen = []
        self.unhooked = []
        self.refused = []
        self.arrives = None  # a file another app makes just before a RENAME is carried out
        self.replace = None  # the file whose placeholder each MKDIR replaces, in place of making a folder
        self.broken = 0  # the errno each REFRESH is answered with
        self.swap = None  # two folders that change names once the app was asked for a change, before it is made
        self.ids, self.held = {}, []
        self.states = {}  # of placeholders, as in the table
        self.folders = threading.RLock()
        self.answering = threading.Lock()
        with open(str(base) + ".ids", "wb") as f:
            f.truncate(IDS * 16 + FILES * 32)
        os.chmod(str(base) + ".ids", 0o644)
        self.accepting = threading.Thread(target=self.serve, daemon=True)
        self.accepting.start()

    def close(self):
        # its thread has left accept() before the next bridge's socket can have the same number
        self.sock.shutdown(socket.SHUT_RDWR)
        self.accepting.join()
        self.sock.close()
        for fd in self.held:
            os.close(fd)

    def paths(self, host):
        rel = os.path.relpath(host, self.base).split("/", 1)
        rest = rel[1] if len(rel) > 1 else ""
        return self.real / rest, self.base / rel[0] / rest

    @contextlib.contextmanager
    def opened(self, folder):
        # the folder's mode refuses this helper too, unless it runs as root
        with self.folders:
            mode = folder.stat().st_mode & 0o7777
            folder.chmod(mode | 0o700)
            try:
                yield
            finally:
                folder.chmod(mode)

    def placeholder(self, real, shadow):
        with self.opened(shadow.parent):
            self.make_placeholder(real, shadow)

    def make_placeholder(self, real, shadow):
        if real.is_dir():
            shadow.mkdir(mode=0o555, exist_ok=True)
            return
        if not shadow.exists():
            shadow.touch(mode=0)
        st = real.stat()
        if os.geteuid() != 0:
            os.chmod(shadow, 0o600)
        os.truncate(shadow, st.st_size)
        os.utime(shadow, ns=(st.st_atime_ns, st.st_mtime_ns))
        os.chmod(shadow, 0)

    def note(self, ino, dev, shown=None, state=None):
        """PhoneFolderIds.opened and written"""
        slot = ((ino * 0x9E3779B97F4A7C15) % 2**64) >> 45
        with open(str(self.base) + ".ids", "r+b") as f:
            while True:
                at = IDS * 16 + slot * 32
                f.seek(at)
                key = struct.unpack("<QQ", f.read(16))
                if key[0] == 0 or key == (ino, dev):
                    break
                slot = (slot + 1) % FILES
            f.seek(at + 8)
            f.write(struct.pack("<Q", dev))
            for offset, value in ((16, shown), (24, state)):
                if value is not None:
                    f.seek(at + offset)
                    f.write(struct.pack("<Q", value))
            f.flush()
            f.seek(at)
            f.write(struct.pack("<Q", ino))
        if state is not None:
            self.states[ino] = state

    def replaced(self, shadow):
        """PhoneFolderBridge.putInPlace, with PhoneFolderIds.put"""
        with self.opened(shadow.parent):
            self.put_in_place(shadow)

    def put_in_place(self, shadow):
        part = shadow.with_name(".dd-part-new")
        part.touch(mode=0)
        old, new = (os.open(p, os.O_PATH) for p in (shadow, part))
        self.held += [old, new]
        dev, old, new = os.fstat(old).st_dev, os.fstat(old).st_ino, os.fstat(new).st_ino
        writing = self.states.get(old) == 1
        if writing:
            self.note(new, dev, state=1)
        self.note(old, dev, state=1 if writing else 2)
        self.ids[new] = self.ids.get(old, old)
        slot = ((new * 0x9E3779B97F4A7C15) % 2**64) >> 49
        with open(str(self.base) + ".ids", "r+b") as f:
            while True:
                f.seek(slot * 16)
                if f.read(8) == bytes(8):
                    break
                slot = (slot + 1) % IDS
            f.seek(slot * 16)
            f.write(struct.pack("<QQ", new, self.ids[new]))
        part.rename(shadow)

    def answer(self, fields, folders=()):
        op = fields[0]
        self.seen.append(op)
        if op == "UNHOOKED":
            self.unhooked.append(fields[1])
            return 0, None
        if self.swap and op not in ("LIST", "REFRESH"):
            (a, b), self.swap = self.swap, None
            for folder in (self.real, self.base / "k"):
                with self.opened(folder):
                    for old, new in ((a, "swapping"), (b, a), ("swapping", b)):
                        mode = (folder / old).stat().st_mode & 0o7777
                        (folder / old).rename(folder / new)
                        (folder / new).chmod(mode)
        # PhoneFolderBridge.named
        folders = iter(folders)
        for i in range(1, len(fields)):
            if fields[i].startswith("@"):
                fields[i] = "%s/%s" % (os.readlink("/proc/self/fd/%d" % next(folders)), fields[i][1:])
        # PhoneFolderBridge.locate: plain names only
        if {".", ".."} & set(fields[1].split("/")):
            self.refused.append(fields[1])
            return 13, None
        real, shadow = self.paths(fields[1])
        if op == "LIST":
            if not real.exists():
                return 2, None
            if not real.is_dir():
                return 20, None
            for entry in real.iterdir():
                self.placeholder(entry, shadow / entry.name)
            return 0, None
        if op == "OPEN":
            flags = int(fields[2]) & (os.O_ACCMODE | os.O_CREAT | os.O_EXCL | os.O_TRUNC)
            try:
                fd = os.open(real, flags, 0o644)
            except OSError as e:
                return e.errno, None
            if flags & os.O_ACCMODE or not shadow.exists():
                self.placeholder(real, shadow)
            file, placeholder = os.fstat(fd), shadow.lstat()
            if flags & os.O_ACCMODE:
                self.note(placeholder.st_ino, placeholder.st_dev, state=1)
            self.note(file.st_ino, file.st_dev, shown=self.ids.get(placeholder.st_ino, placeholder.st_ino))
            return 0, fd
        if op == "MKDIR" and self.replace:
            self.replaced(self.base / self.replace)
            return 0, None
        if op == "MKDIR":
            try:
                real.mkdir()
            except OSError as e:
                return e.errno, None
            self.placeholder(real, shadow)
            return 0, None
        if op in ("RENAME", "RENAME_NOREPLACE"):
            to, to_shadow = self.paths(fields[2])
            if self.arrives:
                (self.real / self.arrives).write_text("another app's")
            if op == "RENAME_NOREPLACE" and to.exists():
                return 17, None
            real.rename(to)
            with self.opened(shadow.parent):
                shadow.unlink(missing_ok=True)
            self.placeholder(to, to_shadow)
            return 0, None
        if op == "UNLINK":
            try:
                real.unlink()
            except OSError as e:
                return e.errno, None
            with self.opened(shadow.parent):
                shadow.unlink(missing_ok=True)
            return 0, None
        if op == "REFRESH" and self.broken:
            return self.broken, None
        if op == "REFRESH":
            self.placeholder(real, shadow)
            return 0, None
        return 38, None

    def serve(self):
        while True:
            try:
                conn, _ = self.sock.accept()
            except OSError:
                return
            # as in the app: a program whose signal handler asks too has not sent its first request yet
            threading.Thread(target=self.serve_one, args=(conn,), daemon=True).start()

    def serve_one(self, conn):
        with conn:
            data, folders = b"", []
            while not data.endswith(b"\n"):
                chunk, came, _, _ = socket.recv_fds(conn, 4096, 2)
                folders += came
                if not chunk:
                    break
                data += chunk
            if not data:
                return
            with self.answering:
                errno, fd = self.answer(data.decode().rstrip("\n").split("\t"), folders)
            for folder in folders:
                os.close(folder)
            reply = b"%d\n" % errno
            if fd is None:
                conn.sendall(reply)
            else:
                socket.send_fds(conn, [reply], [fd])
                os.close(fd)


def check_swapped_folders(test, bridge, real, run, guest):
    """A program opens a folder, which changes names with another before the app acts: the open one is changed."""
    for i, (action, way) in enumerate((a, w) for a in ("create", "truncate", "mkdir", "unlink", "rename") for w in ("fd", "cwd")):
        with test.subTest(action=action, way=way):
            opened, other = "open%d" % i, "other%d" % i
            for name in (opened, other):
                (real / name / "sub").mkdir(parents=True)
                (real / name / "f").write_text(name)
            bridge.swap = (opened, other)
            for folder in ("", opened, other):
                bridge.answer(["LIST", str(bridge.base / "k" / folder)])
            result = run(action, "%s/%s" % (guest, opened), way)
            test.assertEqual(result.stdout, "0\n", result)
            test.assertIsNone(bridge.swap)
            # the other one has its name now
            test.assertEqual((sorted(p.name for p in (real / opened).iterdir()), (real / opened / "f").read_text()), (["f", "sub"], other))
            now = {p.name: p.read_text() if p.is_file() else None for p in (real / other).iterdir()}
            expected = {"create": {"new": "", "f": opened}, "truncate": {"f": ""}, "mkdir": {"new": None, "f": opened},
                        "unlink": {}, "rename": {"new": opened}}[action]
            test.assertEqual(now, {"sub": None, **expected})


class NativeHookPhoneFoldersTest(unittest.TestCase):
    """Calls on a chosen folder go to the app; nothing is written in its shadow tree by the program."""

    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        if os.getuid() == 0 and not shutil.which("setpriv"):
            raise unittest.SkipTest("needs setpriv, to run the program as an ordinary user")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name).resolve()
        tmp.chmod(0o755)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        cls.hook.chmod(0o755)
        (tmp / "program.c").write_text(PROGRAM)
        cls.program = tmp / "program"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.program), str(tmp / "program.c")], check=True)
        (tmp / "launcher.c").write_text("#include <unistd.h>\nint main(int c, char **v) { execv(v[1], v + 1); return 127; }\n")
        cls.launcher = tmp / "launcher"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.launcher), str(tmp / "launcher.c")], check=True)
        (tmp / "hello.c").write_text("#include <stdio.h>\nint main(void) { puts(\"ran\"); return 0; }\n")
        cls.static = tmp / "static-hello"
        built = subprocess.run([cls.cc, "-O1", "-static", "-o", str(cls.static), str(tmp / "hello.c")], capture_output=True)
        cls.static = cls.static if built.returncode == 0 else None
        cls.dynamic = tmp / "dynamic-hello"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.dynamic), str(tmp / "hello.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def setUp(self):
        tmp = Path(self.tmp.name).resolve()
        self.root = Path(tempfile.mkdtemp(dir=tmp))
        self.root.chmod(0o755)
        self.base = self.root / "phone"
        self.base.mkdir(mode=0o755)
        (self.base / "k").mkdir(mode=0o555)
        self.real = Path(tempfile.mkdtemp(dir=tmp))
        self.name = "ddtest-%d-%s" % (os.getpid(), self.id().rsplit(".", 1)[1])
        self.bridge = FakeBridge(self.name, self.base, self.real)
        self.addCleanup(self.bridge.close)
        self.addCleanup(shutil.rmtree, self.root, True)

    def launch(self, program):
        """`program`, copied into the root, started by a program the hook is in"""
        if not starts_programs(self.cc):
            self.skipTest("the kernel here cannot start an aarch64 program (no binfmt_misc)")
        inside = self.root / "usr/bin" / program.name
        inside.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(program, inside)
        os.chmod(self.root / "usr", 0o777)
        for d in (self.root / "usr", self.root / "usr/bin"):
            d.chmod(0o777)
        program, self.program = self.program, self.launcher
        try:
            return inside, self.run_program(str(inside))
        finally:
            self.program = program

    def test_a_program_the_hook_is_not_in_is_reported_to_the_app(self):
        if self.static is None:
            self.skipTest("no static aarch64 C library")
        inside, result = self.launch(self.static)
        self.assertEqual(result.stdout, "ran\n", result)
        # the user is told it cannot use the phone folders
        self.assertEqual(self.bridge.unhooked, [str(inside)])

    def test_a_go_program_is_reported_only_when_it_could_not_be_given_the_code(self):
        if not shutil.which("go"):
            self.skipTest("no Go toolchain")
        src = self.root / "src"
        src.mkdir()
        (src / "go.mod").write_text("module probe\n\ngo 1.19\n")
        (src / "main.go").write_text('package main\n\nimport "os"\n\nfunc main() { os.Stdout.WriteString("ran\\n") }\n')
        env = {**os.environ, "GOOS": "linux", "GOARCH": "arm64", "GOCACHE": str(src / "gocache"), "GOPATH": str(src / "gopath"),
               "GOFLAGS": "-buildvcs=false", "GOTOOLCHAIN": "local", "CGO_ENABLED": "0"}
        subprocess.run(["go", "build", "-o", str(src / "go-hello"), "."], cwd=src, check=True, capture_output=True, env=env)
        # no folder for its copy can be made: it starts as it is
        (self.root / "var").touch()
        inside, result = self.launch(src / "go-hello")
        self.assertEqual(result.stdout, "ran\n", result)
        self.assertEqual(self.bridge.unhooked, [str(inside)])
        (self.root / "var").unlink()
        (self.root / "var").mkdir()
        (self.root / "var").chmod(0o777)
        self.assertEqual(self.launch(src / "go-hello")[1].stdout, "ran\n")
        self.assertEqual(self.bridge.unhooked, [str(inside)])

    def test_a_program_the_hook_is_in_is_not_reported(self):
        # started through the root's ld.so, as the hook starts dynamic programs
        libs = Path(self.prefix[self.prefix.index("-L") + 1]) / "lib" if self.prefix else Path("/lib/aarch64-linux-gnu")
        (self.root / "lib/aarch64-linux-gnu").mkdir(parents=True)
        for name in ("libc.so.6", "ld-linux-aarch64.so.1"):
            source = next(p for p in (libs / name, Path("/lib") / name) if p.exists())
            shutil.copy(source, self.root / "lib/aarch64-linux-gnu" / name)
        shutil.copy(self.root / "lib/aarch64-linux-gnu/ld-linux-aarch64.so.1", self.root / "lib/ld-linux-aarch64.so.1")
        inside, result = self.launch(self.dynamic)
        self.assertEqual(result.stdout, "ran\n", result)
        self.assertEqual(self.bridge.unhooked, [])

    def command(self, *args):
        env = {"LD_PRELOAD": str(self.hook), "DDNATV_ROOT": str(self.root),
               "DDNATV_PHONE_BRIDGE": "%s|%s" % (self.name, self.base)}
        cmd = ["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups"] if os.getuid() == 0 else []
        if self.prefix:
            cmd += list(self.prefix) + [a for k, v in env.items() for a in ("-E", "%s=%s" % (k, v))]
        else:
            # for the program only: setpriv still changes the user as root
            cmd += ["env"] + ["%s=%s" % (k, v) for k, v in env.items()]
        return cmd + [str(self.program), *args]

    def run_program(self, *args, **options):
        return subprocess.run(self.command(*args), capture_output=True, text=True, timeout=120, **options)

    def shadow_written(self):
        """Files of the shadow tree that are not the app's mode-0 placeholders"""
        return [p for p in (self.base / "k").rglob("*") if p.is_file() and p.stat().st_mode & 0o777]

    def test_mkstemp_makes_the_file_through_the_app(self):
        result = self.run_program("mkstemp", "/phone/k")
        name = result.stdout.strip()
        self.assertTrue(name.startswith("tmp") and name != "tmpXXXXXX", result)
        self.assertEqual((self.real / name).read_bytes(), b"kept")
        self.assertEqual(self.shadow_written(), [])

    def test_mkstemps_keeps_the_suffix(self):
        result = self.run_program("mkstemps", "/phone/k")
        name = result.stdout.strip()
        self.assertTrue(name.endswith(".sav") and name != "tmpXXXXXX.sav", result)
        self.assertTrue((self.real / name).is_file())

    def test_mkdtemp_makes_the_folder_through_the_app(self):
        result = self.run_program("mkdtemp", "/phone/k")
        name = result.stdout.strip()
        self.assertTrue(name.startswith("dir") and name != "dirXXXXXX", result)
        self.assertTrue((self.real / name).is_dir())

    def test_freopen_sends_the_stream_to_the_app_s_file(self):
        result = self.run_program("freopen", "/phone/k/log.txt")
        self.assertEqual(result.stderr, "ok\n")
        self.assertEqual((self.real / "log.txt").read_text(), "redirected\n")

    def test_freopen_makes_the_stream_new(self):
        result = self.run_program("rewide", "/phone/k/wide.txt", "/phone/k/log.txt")
        self.assertEqual(result.stdout, "0 1 1 0\n", result)
        self.assertEqual((self.real / "wide.txt").read_text(), "w")
        self.assertEqual((self.real / "log.txt").read_text(), "bytes more")

    def test_a_rename_that_may_not_replace_leaves_a_file_another_app_just_made(self):
        (self.real / "a.txt").write_text("mine")
        self.bridge.arrives = "b.txt"
        result = self.run_program("rename", "/phone/k/a.txt", "/phone/k/b.txt", "1")
        self.assertEqual(result.stdout, "17\n", result)
        self.assertEqual((self.real / "a.txt").read_text(), "mine")
        self.assertEqual((self.real / "b.txt").read_text(), "another app's")
        result = self.run_program("rename", "/phone/k/a.txt", "/phone/k/b.txt", "0")
        self.assertEqual(result.stdout, "0\n", result)
        self.assertEqual((self.real / "b.txt").read_text(), "mine")

    def test_a_folder_is_not_made_as_a_file(self):
        self.assertEqual(self.run_program("opendir", "/phone/k/new").stdout, "22\n")
        self.assertEqual(list(self.real.iterdir()), [])

    def test_hundreds_of_open_files_are_each_still_their_name(self):
        self.assertEqual(self.run_program("many", "/phone/k").stdout, "300\n")

    def test_truncate_of_a_relative_name(self):
        (self.real / "save.dat").write_bytes(b"0123456789")
        self.assertEqual(self.run_program("truncate", "/phone/k", "save.dat").stdout, "0\n")
        self.assertEqual((self.real / "save.dat").read_bytes(), b"012")

    def test_modes_that_cannot_be_kept_are_refused_and_times_are_set(self):
        (self.real / "save.dat").write_bytes(b"data")
        (self.real / "sub").mkdir()
        if os.getuid() == 0:  # the program runs as another user then
            for p in (self.real / "save.dat", self.real / "sub"):
                os.chown(p, 65534, 65534)
        result = self.run_program("meta", "/phone/k")
        # the mode files are shown with, one they cannot have, a folder's; the times of a file, a folder's
        self.assertEqual(result.stdout, "0 1 0 0 1\n", result)
        self.assertEqual((self.real / "save.dat").stat().st_mtime, 1000000000)
        self.assertEqual((self.base / "k" / "save.dat").stat().st_mtime, 1000000000)

    def test_links_pipes_and_sockets_are_refused(self):
        result = self.run_program("special", "/phone/k")
        self.assertEqual(result.stdout, "1 1 1 1\n", result)
        self.assertEqual(sorted(p.name for p in (self.base / "k").iterdir()), [])
        self.assertEqual(list(self.real.iterdir()), [])

    def test_raw_system_calls_go_to_the_app(self):
        result = self.run_program("rawsyscall", "/phone/k")
        self.assertEqual(result.stdout, "0\n", result)
        self.assertEqual((self.real / "raw.txt").read_text(), "raw")
        self.assertTrue((self.real / "rawdir").is_dir())
        self.assertEqual(self.shadow_written(), [])

    def test_an_open_file_is_still_its_name_when_its_placeholder_was_replaced(self):
        self.bridge.replace = "k/save.dat"
        (self.real / "save.dat").touch()
        result = self.run_program("identity", "/phone/k/save.dat", "/phone/k/other.dat", "/phone/k/again")
        self.assertEqual(result.stdout, "10 10 10 6 1111\n", result)

    def test_a_file_has_one_number_while_its_placeholder_is_being_replaced(self):
        (self.real / "save.dat").touch()
        self.bridge.placeholder(self.real / "save.dat", self.base / "k/save.dat")
        done = threading.Event()

        def replace():
            while not done.is_set() and len(self.bridge.held) < 800:
                self.bridge.replaced(self.base / "k/save.dat")
                time.sleep(0.005)

        replacing = threading.Thread(target=replace)
        replacing.start()
        try:
            result = self.run_program("race", "/phone/k/save.dat")
        finally:
            done.set()
            replacing.join()
        self.assertEqual(result.stdout, "0 1\n", result)
        self.assertGreater(len(self.bridge.ids), 50)

    def test_statx_after_writing_shows_the_file_s_size_and_times(self):
        result = self.run_program("writestatx", "/phone/k/new.bin")
        self.assertEqual(result.stdout, "5 1 9 1\n", result)

    def test_other_programs_see_what_was_written_at_once(self):
        writer = subprocess.Popen(self.command("others", "/phone/k/new.bin"), stdin=subprocess.PIPE, stdout=subprocess.PIPE, text=True)
        self.addCleanup(lambda: (writer.stdin.close(), writer.wait(), writer.stdout.close()))
        for size in (5, 10, 10):
            self.assertEqual(writer.stdout.readline(), "ready\n")
            # with a descriptor of the file, as one it was started with
            with open(self.real / "new.bin", "rb") as inherited:
                result = self.run_program("other", "/phone/k/new.bin", str(inherited.fileno()), pass_fds=[inherited.fileno()])
            self.assertEqual(result.stdout, "%d 1 " % size, result)
            writer.stdin.write("\n")
            writer.stdin.flush()

    def test_a_child_can_look_at_files_whatever_other_threads_did_at_the_fork(self):
        (self.real / "still.dat").write_bytes(b"data")
        command = self.command("forks", "/phone/k/new.bin", "/phone/k/still.dat")
        if self.prefix:
            # qemu takes a lock of its own to look a path up under its -L folder, which a child can inherit held
            at, libs = command.index("-L"), Path(command[command.index("-L") + 1]) / "lib"
            command[at + 1] = "/"
            program = command.index(str(self.program))
            command[program:program] = [str(libs / "ld-linux-aarch64.so.1"), "--library-path", str(libs)]
        result = subprocess.run(command, capture_output=True, text=True, timeout=120)
        self.assertEqual(result.stdout, "150\n", result)

    def test_a_signal_handler_can_look_at_files(self):
        (self.real / "still.dat").write_bytes(b"data")
        result = self.run_program("signals", "/phone/k/new.bin", "/phone/k/still.dat")
        self.assertEqual(result.stdout, "done\n", result)

    def test_a_change_is_made_in_the_folder_that_is_open_whatever_has_its_name(self):
        check_swapped_folders(self, self.bridge, self.real, lambda *args: self.run_program("infolder", *args), "/phone/k")

    def test_nothing_written_while_a_stream_is_given_another_file_is_lost(self):
        result = self.run_program("freopens", "/phone/k")
        text = b"".join(p.read_bytes() for p in self.real.iterdir())
        self.assertEqual(result.stdout.split(), [str(text.count(b"b")), str(text.count(b"r"))], result)

    def test_stat_fails_when_the_size_cannot_be_told(self):
        self.bridge.broken = 5
        result = self.run_program("writestat", "/phone/k/new.bin")
        self.assertEqual(result.stdout, "stat 5\n", result)

    def test_stat_after_writing_shows_the_file_s_size(self):
        result = self.run_program("writestat", "/phone/k/new.bin")
        self.assertEqual(result.stdout, "1234 1234\n", result)
        self.assertIn("REFRESH", self.bridge.seen)


if __name__ == "__main__":
    unittest.main()
