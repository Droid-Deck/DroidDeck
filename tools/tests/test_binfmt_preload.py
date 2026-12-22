import errno
import os
import resource
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"
EXEC = PRELOAD.parent / "overlay/usr/local/bin/droiddeck-appimage-exec"

PROGRAM = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <spawn.h>
#include <sys/resource.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <signal.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static void print_lock(const char *file) {
  struct flock lock = {.l_type = F_WRLCK};
  if (!fork()) {
    fcntl(open(file, O_RDONLY), F_GETLK, &lock);
    printf("%s\n", lock.l_type == F_UNLCK ? "lost" : "held");
    fflush(stdout);
    _exit(0);
  }
  wait(NULL);
}

static void stay(void) { pause(); }

static void *cancelled_search(void *argv) {
  pthread_cancel(pthread_self());
  execvp(((char **)argv)[2], (char **)argv + 2);
  return NULL;
}

static void *cancelled(void *argv) {
  pid_t pid;
  int status;
  pthread_cancel(pthread_self());
  posix_spawn(&pid, ((char **)argv)[2], NULL, NULL, (char **)argv + 2, environ);
  pthread_setcancelstate(PTHREAD_CANCEL_DISABLE, NULL);
  waitpid(pid, &status, 0);
  return NULL;
}

int main(int argc, char **argv) {
  if (argc < 3) return 2;
  const char *how = argv[1], *file = argv[2];
  char *node_env[] = {"ELECTRON_RUN_AS_NODE=1", NULL};
  char *const *child_env = !strcmp(how, "execve-node") || !strcmp(how, "execvpe-node") ||
                           !strcmp(how, "spawn-node") || !strcmp(how, "spawnp-node") ? node_env : environ;
  char **args = argv + 2;
  if (!strcmp(how, "access")) {
    int result = access(file, X_OK);
    printf("access %d %d\n", result, result ? errno : 0);
    return 0;
  }
  if (!strcmp(how, "report")) {
    struct sigaction usr1, usr2;
    sigset_t mask;
    sigaction(SIGUSR1, NULL, &usr1);
    sigaction(SIGUSR2, NULL, &usr2);
    sigprocmask(SIG_SETMASK, NULL, &mask);
    printf("%d %d %d %d", usr1.sa_handler == SIG_DFL, usr2.sa_handler == SIG_IGN, sigismember(&mask, SIGHUP), getpgrp() == getpid());
    for (int fd = 3; fd < 2048; fd++) if (fcntl(fd, F_GETFD) >= 0) printf(" %d", fd);
    printf("\n");
    return 0;
  }
  if (!strcmp(how, "fd-execve")) {
    char path[64];
    int fd = open(file, O_RDONLY | O_CLOEXEC);
    snprintf(path, sizeof path, "/proc/self/fd/%d", fd);
    if (getenv("UNLINK")) unlink(file);
    execve(path, args, environ);
  }
  if (!strcmp(how, "lock-state")) {
    print_lock(file);
    return 0;
  }
  if (!strcmp(how, "execl")) execl(file, "App", "a", "b c", (char *)NULL);
  if (!strcmp(how, "execlp")) execlp(file, "App", "a", "b c", (char *)NULL);
  if (!strcmp(how, "execle")) execle(file, "App", "a", "b c", (char *)NULL, environ);
  if (!strncmp(how, "locked-", 7)) {
    struct flock lock = {.l_type = F_RDLCK};
    int held = open(file, O_RDONLY), status, spawned = !strcmp(how, "locked-spawn");
    if (fcntl(held, F_SETLK, &lock)) return 2;
    pid_t pid;
    if (!spawned) execve(file, args, environ);
    for (int i = 0; i < 3; i++)
      if (!posix_spawn(&pid, file, NULL, NULL, args, environ)) waitpid(pid, &status, 0);
    print_lock(file);
    int open_now = 0;
    for (int fd = 3; fd < 100; fd++) open_now += fcntl(fd, F_GETFD) >= 0;
    printf("%d\n", open_now);
    return 0;
  }
  if (!strncmp(how, "unseen-", 7) || !strcmp(how, "number-taken")) {
    posix_spawn_file_actions_t actions;
    pid_t pid;
    int status = 0;
    char log[4096];
    snprintf(log, sizeof log, "HANDLER_LOG=%s", getenv("HANDLER_LOG"));
    posix_spawn_file_actions_init(&actions);
    if (how[0] == 'n') {
      closefrom(3);
      posix_spawn_file_actions_addchdir_np(&actions, getenv("CHDIR"));
      posix_spawn_file_actions_adddup2(&actions, 3, 8);
    } else {
      posix_spawn_file_actions_addopen(&actions, 9, getenv("CHDIR"), O_RDONLY | O_DIRECTORY, 0);
      if (!strcmp(how, "unseen-chdir")) posix_spawn_file_actions_addchdir_np(&actions, "/proc/self/fd/9");
      else posix_spawn_file_actions_addfchdir_np(&actions, 9);
    }
    char *in_list[] = {"PATH=/usr/bin:/bin", log, NULL};
    int error = posix_spawn(&pid, file, &actions, NULL, args, !strcmp(how, "unseen-bare-env") ? in_list : environ);
    if (error) { printf("errno %d\n", error); return 3; }
    waitpid(pid, &status, 0);
    printf("exit %d\n", WEXITSTATUS(status));
    return 0;
  }
  if (!strcmp(how, "cancelled-search")) {
    pthread_t thread;
    pthread_create(&thread, NULL, cancelled_search, argv);
    pthread_join(thread, NULL);
    return 0;
  }
  if (!strcmp(how, "handlers")) {
    pid_t pid;
    int status;
    pthread_atfork(stay, NULL, NULL);
    pthread_t thread;
    void *result;
    pthread_create(&thread, NULL, cancelled, argv);
    pthread_join(thread, &result);
    printf("%d %d\n", result != PTHREAD_CANCELED, posix_spawn(&pid, file, NULL, NULL, args, environ));
    waitpid(pid, &status, 0);
    return 0;
  }
  if (!strncmp(how, "spawn-as-", 9)) {
    posix_spawnattr_t attr;
    pid_t pid;
    int status, real = !strncmp(how + 9, "root", 4) ? 0 : 65534;
    posix_spawnattr_init(&attr);
    if (strstr(how, "-reset")) posix_spawnattr_setflags(&attr, POSIX_SPAWN_RESETIDS);
    if (setresgid(real, 65534 - real, 0) || setresuid(real, 65534 - real, 0)) return 9;
    int error = posix_spawn(&pid, file, NULL, &attr, args, environ);
    if (error) printf("%d\n", error);
    else waitpid(pid, &status, 0);
    return 0;
  }
  if (!strcmp(how, "execve-empty")) {
    char *none[] = {NULL};
    execve(file, none, environ);
  }
  if (!strcmp(how, "chmod-execve")) {
    printf("access %d\n", access(file, X_OK));
    fflush(stdout);
    if (chmod(file, 0644)) return 2;
    execve(file, args, environ);
  }
  if (!strcmp(how, "spawn") || !strcmp(how, "spawnp") || !strcmp(how, "spawn-node") ||
      !strcmp(how, "spawnp-node") || !strcmp(how, "spawnp-excl") || !strcmp(how, "spawn-excl") || !strcmp(how, "spawnp-chdir") || !strcmp(how, "spawn-chdir") || !strcmp(how, "spawnp-write") ||
      !strcmp(how, "spawn-chdir-twice") || !strcmp(how, "spawn-report") || !strcmp(how, "spawn-full") || !strcmp(how, "spawnp-written-before") || !strcmp(how, "spawnp-chdir-write") || !strncmp(how, "spawn-fchdir", 12) ||
      !strncmp(how, "spawn-write", 11) || strstr(how, "-opened")) {
    pid_t pid;
    int spawnp = !strcmp(how, "spawnp") || !strcmp(how, "spawnp-node") || !strncmp(how, "spawnp-", 7);
    posix_spawn_file_actions_t actions, *fa = NULL;
    if (!strcmp(how, "spawnp-excl") || !strcmp(how, "spawn-excl")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 9, getenv("EXCL_OUT"), O_WRONLY | O_CREAT | O_EXCL, 0644);
      fa = &actions;
    }
    if (!strcmp(how, "spawnp-write")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 9, getenv("WRITTEN"), O_WRONLY | O_APPEND, 0);
      fa = &actions;
    }
    if (!strcmp(how, "spawnp-written-before")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 9, getenv("WRITTEN"), O_WRONLY | O_APPEND, 0);
      posix_spawn_file_actions_destroy(&actions);
      posix_spawn_file_actions_init(&actions);
      fa = &actions;
    }
    if (!strcmp(how, "spawnp-chdir") || !strcmp(how, "spawn-chdir")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addchdir_np(&actions, getenv("CHDIR"));
      fa = &actions;
    }
    if (!strcmp(how, "spawnp-chdir-write")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addchdir_np(&actions, getenv("CHDIR"));
      posix_spawn_file_actions_addopen(&actions, 9, getenv("WRITTEN"), O_WRONLY | O_APPEND, 0);
      fa = &actions;
    }
    if (!strncmp(how, "spawn-fchdir", 12)) {
      posix_spawn_file_actions_init(&actions);
      int dir = open(getenv("CHDIR"), O_RDONLY | O_DIRECTORY), at = open(".", O_RDONLY | O_DIRECTORY);
      if (!strcmp(how, "spawn-fchdir-dup")) posix_spawn_file_actions_adddup2(&actions, dir, at);
      if (!strcmp(how, "spawn-fchdir-open")) posix_spawn_file_actions_addopen(&actions, at, getenv("CHDIR"), O_RDONLY | O_DIRECTORY, 0);
      posix_spawn_file_actions_addfchdir_np(&actions, how[12] ? at : dir);
      fa = &actions;
    }
    if (!strcmp(how, "spawn-write-failing")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 8, getenv("EXCL_OUT"), O_WRONLY | O_CREAT | O_EXCL, 0644);
      posix_spawn_file_actions_addopen(&actions, 9, "/nonexistent/file", O_RDONLY, 0);
      posix_spawn_file_actions_addopen(&actions, 9, file, O_WRONLY | O_APPEND, 0);
      fa = &actions;
    }
    if (strstr(how, "-opened")) {
      const char *with = strchr(how, ':');
      int flags = strchr(with, 'w') ? O_WRONLY : O_RDONLY;
      if (strchr(with, 't')) flags |= O_TRUNC;
      if (strchr(with, 'c')) flags |= O_CREAT;
      if (strchr(with, 'm')) umask(0111);
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 9, getenv("WRITTEN"), flags, strchr(with, 'x') ? 0755 : 0644);
      if (!strchr(with, 'k')) posix_spawn_file_actions_addclose(&actions, 9);
      fa = &actions;
    }
    if (!strncmp(how, "spawn-write", 11) && !fa) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 9, getenv("WRITTEN"), O_WRONLY | O_APPEND, 0);
      if (!strcmp(how, "spawn-write-dup")) posix_spawn_file_actions_adddup2(&actions, 9, 10);
      if (how[11]) posix_spawn_file_actions_addclose(&actions, 9);
      fa = &actions;
    }
    if (!strcmp(how, "spawn-chdir-twice")) {
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addchdir_np(&actions, getenv("CHDIR"));
      posix_spawn_file_actions_addchdir_np(&actions, "/");
      fa = &actions;
    }
    posix_spawnattr_t attributes, *attr = NULL;
    if (!strcmp(how, "spawn-report")) {
      if (getenv("LEAKED")) dup2(1, 1100);
      sigset_t none, blocked;
      signal(SIGUSR1, SIG_IGN);
      signal(SIGUSR2, SIG_IGN);
      sigemptyset(&none);
      sigaddset(&none, SIGUSR1);
      sigemptyset(&blocked);
      sigaddset(&blocked, SIGHUP);
      posix_spawnattr_init(&attributes);
      posix_spawnattr_setsigdefault(&attributes, &none);
      posix_spawnattr_setsigmask(&attributes, &blocked);
      posix_spawnattr_setflags(&attributes, POSIX_SPAWN_SETSIGDEF | POSIX_SPAWN_SETSIGMASK | POSIX_SPAWN_SETPGROUP);
      attr = &attributes;
      int null = open("/dev/null", O_RDONLY | O_CLOEXEC);
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 5, "/dev/null", O_RDONLY, 0);
      posix_spawn_file_actions_adddup2(&actions, null, null);
      posix_spawn_file_actions_adddup2(&actions, 5, 1000);
      posix_spawn_file_actions_addclose(&actions, 5);
      posix_spawn_file_actions_addopen(&actions, 6, "/dev/null", O_RDONLY, 0);
      posix_spawn_file_actions_addclosefrom_np(&actions, 1001);
      fa = &actions;
    }
    if (!strcmp(how, "spawn-full")) {
      struct rlimit limit = {40, 40};
      setrlimit(RLIMIT_NOFILE, &limit);
      while (dup(1) >= 0) {}
      close(10);
      close(11);
      posix_spawn_file_actions_init(&actions);
      posix_spawn_file_actions_addopen(&actions, 10, "/dev/null", O_RDONLY, 0);
      posix_spawn_file_actions_addclosefrom_np(&actions, 20);
      fa = &actions;
    }
    if (getenv("BUSY") && open(getenv("BUSY"), O_WRONLY | O_APPEND | O_CLOEXEC) < 0) return 2;
    int error = spawnp ? posix_spawnp(&pid, file, fa, attr, args, child_env)
                       : posix_spawn(&pid, file, fa, attr, args, child_env);
    if (error) { printf("errno %d\n", error); return 3; }
    int status;
    waitpid(pid, &status, 0);
    printf("exit %d\n", WEXITSTATUS(status));
    return 0;
  }
  if (!strcmp(how, "execve") || !strcmp(how, "execve-node")) execve(file, args, (char *const *)child_env);
  else if (!strcmp(how, "execvpe-node")) execvpe(file, args, (char *const *)child_env);
  else if (!strcmp(how, "execv")) execv(file, args);
  else if (!strcmp(how, "execvp")) execvp(file, args);
  else if (!strcmp(how, "execvpe")) execvpe(file, args, environ);
  printf("errno %d\n", errno);
  return 3;
}
"""

HANDLER = "#!/bin/sh\nprintf '%s\\n' \"$@\" > \"$HANDLER_LOG\"\nexit 7\n"
APPIMAGE_HANDLER = """#!/bin/sh
[ -z "${DD_APPIMAGE_SEARCH+x}" ] || exec /usr/bin/python3 -I %s "$@"
printf '%%s\\n' appimage "$DD_APPIMAGE_CHECKED" "$@" > "$HANDLER_LOG"
[ -z "${THEN:-}" ] || exec /usr/bin/python3 -I "$THEN" "$@"
exit 7
"""


@unittest.skipUnless(shutil.which("gcc") and os.uname().machine == "x86_64", "needs gcc on an x86-64 host")
class BinfmtPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        cls.handler = cls.tmp / "handler"
        cls.handler.write_text(HANDLER)
        cls.handler.chmod(0o755)
        cls.appimage_handler = cls.tmp / "appimage-handler"
        launcher = cls.tmp / "launcher"  # where the other user of some tests can read it
        shutil.copy(EXEC, launcher)
        cls.appimage_handler.write_text(APPIMAGE_HANDLER % launcher)
        cls.appimage_handler.chmod(0o755)
        cls.library = cls.tmp / "libbinfmt.so"
        subprocess.run(["gcc", "-shared", "-fPIC", "-O2", "-Wall", "-Wextra", "-Werror", "-DBINFMT_TEST",
                        '-DBINFMT_HANDLER="%s"' % cls.handler, '-DAPPIMAGE_HANDLER="%s"' % cls.appimage_handler, "-o", str(cls.library),
                        "-pthread"] + [str(PRELOAD / name) for name in ("binfmt.c", "net.c", "udevmon.c", "pathcache.c", "perms.c", "webhelper.c")]
                       + [str(Path(__file__).with_name("netlink_stubs.c")), "-ldl"],
                       check=True)
        source = cls.tmp / "program.c"
        source.write_text(PROGRAM)
        cls.program = cls.tmp / "program"
        subprocess.run(["gcc", "-O2", "-pthread", "-o", str(cls.program), str(source)], check=True)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, True)

    def setUp(self):
        self.dir = Path(tempfile.mkdtemp(dir=self.tmp))
        self.log = self.dir / "handler.log"

    def file(self, name, data, mode=0o755):
        path = self.dir / name
        path.write_bytes(data)
        path.chmod(mode)
        return path

    def x86(self, name="tool", mode=0o755):
        path = self.dir / name
        shutil.copyfile(shutil.which("true"), path)
        path.chmod(mode)
        return path

    def chromium_script(self):
        folder = self.dir / "vscode"
        folder.mkdir()
        executable = folder / "code"
        executable.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\"\n")
        executable.chmod(0o755)
        (folder / "chrome-sandbox").touch()
        return executable

    def environment(self, desktop=True, **extra):
        env = {"PATH": "%s:/usr/bin:/bin" % self.dir, "LD_PRELOAD": str(self.library), "HANDLER_LOG": str(self.log)}
        if desktop:
            env["DD_DESKTOP"] = "1"
        env.update(extra)
        return env

    def handed(self):
        """What the handler was given; the file it was given open is in `seen`"""
        given = self.log.read_text().splitlines() if self.log.exists() else None
        self.seen = None
        if given and given[0] == "appimage":
            device, inode = given.pop(1).split(":")[:2]
            self.seen = "%d:%d" % (int(device, 16), int(inode, 16))
        return given

    def identity(self, path):
        st = path.stat()
        return "%d:%d" % (st.st_dev, st.st_ino)

    def run_program(self, how, target, *args, desktop=True, **extra):
        done = subprocess.run([str(self.program), how, str(target)] + list(args), env=self.environment(desktop, **extra),
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=30)
        self.said = done.stderr
        return done.returncode, done.stdout.strip(), self.handed()

    def assertLauncherFailed(self, ran, error):
        """The launcher looked in the place of the spawn, whose program it says could not start"""
        self.assertEqual(ran, (0, "exit %d" % (127 if error == errno.ENOENT else 126), None))
        self.assertIn(os.strerror(error), self.said)

    def test_an_x86_program_goes_to_the_handler_before_it_is_executed(self):
        tool = self.x86()
        for how in ("execve", "execv"):
            self.log.unlink(missing_ok=True)
            self.assertEqual(self.run_program(how, tool, "a", "b c"), (7, "", ["--exec", str(tool), "a", "b c"]))

    def test_outside_the_desktop_nothing_changes(self):
        self.assertEqual(self.run_program("execve", self.x86(), desktop=False), (0, "", None))

    def test_a_program_without_execute_permission_stays_refused(self):
        tool = self.x86(mode=0o644)
        self.assertEqual(self.run_program("execve", tool), (3, "errno %d" % errno.EACCES, None))

    def test_a_native_program_the_kernel_cannot_run_keeps_its_error(self):
        arm64 = bytearray(64)
        arm64[0:4], arm64[4], arm64[5], arm64[18] = b"\x7fELF", 2, 1, 183
        program = self.file("arm64", bytes(arm64))
        self.assertEqual(self.run_program("execve", program), (3, "errno %d" % errno.ENOEXEC, None))

    def arm64_appimage(self, name, filesystem, interpreter=None):
        image = bytearray(160)
        image[0:4], image[4], image[5], image[8:11], image[18] = b"\x7fELF", 2, 1, b"AI\x02", 183
        image[0x28:0x30] = (64).to_bytes(8, "little")
        image[0x3A:0x3C], image[0x3C:0x3E] = (32).to_bytes(2, "little"), (1).to_bytes(2, "little")
        image[96:102] = filesystem
        if filesystem.startswith(b"hsqs"):
            image[136:144] = (64).to_bytes(8, "little")  # bytes_used
        if interpreter:
            # a PT_INTERP after the filesystem
            name_at = 160 + 56
            image[0x20:0x28] = (160).to_bytes(8, "little")
            image[0x36:0x38], image[0x38:0x3A] = (56).to_bytes(2, "little"), (1).to_bytes(2, "little")
            header = bytearray(56)
            header[0:4] = (3).to_bytes(4, "little")
            header[8:16] = name_at.to_bytes(8, "little")
            header[32:40] = (len(interpreter) + 1).to_bytes(8, "little")
            image += header + interpreter + b"\0"
        return self.file(name, bytes(image))

    def test_an_arm64_appimage_goes_to_the_handler(self):
        program = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        for how in ("execve", "execvp"):
            self.log.unlink(missing_ok=True)
            target = program if how == "execve" else program.name
            self.assertEqual(self.run_program(how, target, "--x"), (7, "", ["--exec", str(program), "--x"]))
        self.log.unlink()
        self.assertEqual(self.run_program("spawn", program, "y"), (0, "exit 7", ["--exec", str(program), "y"]))

    def test_a_steam_session_sends_an_appimage_to_its_launcher(self):
        program = self.arm64_appimage("App.AppImage", b"DWARFS")
        for how in ("execve", "execv", "execvp", "execvpe"):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                target = program if how in ("execve", "execv") else program.name
                self.assertEqual(self.run_program(how, target, "--x", desktop=False, DD_APPIMAGE_EXEC="1"),
                                 (7, "", ["appimage", str(program), "--x"]))
        for how in ("spawn", "spawnp"):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                target = program if how == "spawn" else program.name
                self.assertEqual(self.run_program(how, target, "y", desktop=False, DD_APPIMAGE_EXEC="1"),
                                 (0, "exit 7", ["appimage", str(program), "y"]))

    def test_an_appimage_that_is_being_written_is_refused_as_any_program_is(self):
        program = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        for how in ("execve", "execv", "execvp", "execvpe", "spawn", "spawnp"):
            with self.subTest(how=how), program.open("ab"):
                target = program.name if how in ("execvp", "execvpe", "spawnp") else program
                self.assertEqual(self.run_program(how, target, desktop=False, DD_APPIMAGE_EXEC="1"),
                                 (3, "errno %d" % errno.ETXTBSY, None))

    def test_an_appimage_that_is_still_being_copied_is_refused_whoever_owns_it(self):
        complete = self.arm64_appimage("App.AppImage", b"hsqs\0\0").read_bytes()
        busy = (3, "errno %d" % errno.ETXTBSY, None)
        for size, started in ((len(complete), True), (len(complete) + 4096, True), (len(complete) - 1, False), (120, False)):
            for how in ("execve", "execvp", "spawn", "spawnp"):
                with self.subTest(size=size, how=how):
                    self.log.unlink(missing_ok=True)
                    program = self.file("App.AppImage", complete[:size].ljust(size, b"\0"))
                    target = program.name if how in ("execvp", "spawnp") else program
                    ran = self.run_program(how, target, desktop=False, DD_APPIMAGE_EXEC="1")
                    self.assertEqual(["appimage", str(program)] if started else None, ran[2])
                    if not started:
                        self.assertEqual(busy, ran)

    def test_a_dwarfs_appimage_is_not_measured_as_squashfs(self):
        program = self.arm64_appimage("App.AppImage", b"DWARFS")
        data = bytearray(program.read_bytes())
        data[102:] = b"\xff" * (len(data) - 102)
        for size in (len(data), 110):
            with self.subTest(size=size):
                self.log.unlink(missing_ok=True)
                self.file("App.AppImage", bytes(data[:size]))
                self.assertEqual((7, "", ["appimage", str(program)]),
                                 self.run_program("execve", program, desktop=False, DD_APPIMAGE_EXEC="1"))

    def test_an_appimage_the_child_itself_writes_is_refused_as_any_program_is(self):
        program = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        other = self.dir / "other"
        other.write_text("")
        for how in ("spawn-write", "spawn-write-dup", "spawnp-write"):
            with self.subTest(how=how):
                target = program.name if how == "spawnp-write" else program
                self.assertLauncherFailed(self.run_program(how, target, desktop=False, DD_APPIMAGE_EXEC="1", WRITTEN=str(program)), errno.ETXTBSY)
        # closed again before the start, or another file
        for how, written in (("spawn-write-closed", program), ("spawn-write", other)):
            with self.subTest(how=how, written=written):
                self.log.unlink(missing_ok=True)
                self.assertEqual(self.run_program(how, program, desktop=False, DD_APPIMAGE_EXEC="1", WRITTEN=str(written)),
                                 (0, "exit 7", ["appimage", str(program)]))

    def test_a_search_goes_on_past_a_broken_program_while_the_child_writes_another_file(self):
        first, second = self.path_dirs(2)
        broken = first / "tool"
        broken.write_text("#!/nonexistent/interpreter\n")
        broken.chmod(0o755)
        other = self.dir / "other"
        other.write_text("")
        other.chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp-write", "tool", desktop=False, DD_APPIMAGE_EXEC="1", WRITTEN=str(other),
                                          PATH="%s:%s:/usr/bin:/bin" % (first, second)), (0, "exit 7", ["appimage", str(image)]))

    def test_a_search_sees_the_files_the_child_empties_and_creates(self):
        first, second = self.path_dirs(2)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        (self.dir / "alias").symlink_to(first)
        broken = first / "tool"
        # w: for writing, t: O_TRUNC, c: O_CREAT, x: executable, k: kept open, m: a umask that takes execution away
        for with_, there, error in (("wt", True, errno.ENOEXEC), ("wtk", True, errno.ETXTBSY), ("w", True, None),
                                    ("cx", False, errno.ENOEXEC), ("wcxk", False, errno.ETXTBSY), ("wcx", False, errno.ENOEXEC),
                                    ("wc", False, None), ("wcxm", False, None), ("cx", True, None)):
            for written in (broken, self.dir / "alias/tool"):
                with self.subTest(with_=with_, there=there, written=written):
                    def prepare():
                        self.log.unlink(missing_ok=True)
                        broken.unlink(missing_ok=True)
                        if there:
                            broken.write_text("#!/nonexistent/interpreter\n")
                            broken.chmod(0o755)
                    how = "spawnp-opened:" + with_
                    if error:
                        prepare()
                        self.assertEqual(self.run_program(how, "tool", desktop=False, PATH=path, WRITTEN=str(written)),
                                         (3, "errno %d" % error, None))
                    prepare()
                    ran = self.run_program(how, "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path, WRITTEN=str(written))
                    if error:
                        self.assertLauncherFailed(ran, error)
                    else:
                        self.assertEqual(ran, (0, "exit 7", ["appimage", str(image)]))

    def test_the_file_actions_of_a_program_they_write_are_carried_out_once(self):
        self.assertEqual(self.run_program("spawn-write-failing", self.x86(), EXCL_OUT=str(self.dir / "out")),
                         (3, "errno %d" % errno.ENOENT, None))

    def test_an_appimage_the_child_empties_is_refused_as_any_program_is(self):
        program = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        self.assertLauncherFailed(self.run_program("spawn-opened:wt", program, desktop=False, DD_APPIMAGE_EXEC="1", WRITTEN=str(program)), errno.ENOEXEC)

    def test_a_search_finds_an_appimage_in_the_folder_the_child_changes_to(self):
        there, = self.path_dirs(1)
        (there / "bin").mkdir()
        self.arm64_appimage("tool", b"hsqs\0\0").rename(there / "bin/tool")
        self.assertEqual(self.run_program("spawnp-chdir", "tool", desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(there),
                                          PATH="bin:/usr/bin:/bin"), (0, "exit 7", ["appimage", "bin/tool"]))

    def test_an_appimage_named_like_an_option_is_told_apart(self):
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(self.dir)
        self.arm64_appimage("--seen", b"hsqs\0\0")
        for how in ("execve", "spawn"):
            self.log.unlink(missing_ok=True)
            self.assertEqual(self.run_program(how, "--seen", "x", "y", desktop=False, DD_APPIMAGE_EXEC="1")[2],
                             ["appimage", "--seen", "x", "y"])

    def test_the_appimage_launcher_leaves_other_programs_alone(self):
        self.assertEqual(self.run_program("execve", self.x86(), desktop=False, DD_APPIMAGE_EXEC="1"), (0, "", None))
        runtime = self.arm64_appimage("uruntime", bytes(6))
        self.assertEqual(self.run_program("execve", runtime, desktop=False, DD_APPIMAGE_EXEC="1"),
                         (3, "errno %d" % errno.ENOEXEC, None))

    def test_an_appimage_without_execute_permission_is_only_reported(self):
        program = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        program.chmod(0o644)
        launch = self.dir / "launch"
        for how in ("execve", "execvp", "spawn", "spawnp"):
            with self.subTest(how=how):
                launch.mkdir()
                target = program.name if how in ("execvp", "spawnp") else program
                # the caller keeps its process and its error; the app is told
                self.assertEqual(self.run_program(how, target, desktop=False, DD_APPIMAGE_EXEC="1", DD_LAUNCH_DIR=str(launch)),
                                 (3, "errno %d" % errno.EACCES, None))
                notices = sorted(launch.glob("appimage-denied-*.notice"))
                self.assertEqual([os.readlink(n) for n in notices], [str(program)])
                self.assertEqual(sorted(launch.glob("*.tmp")), [])
                shutil.rmtree(launch)

    def test_a_denied_appimage_is_reported_wherever_along_path_it_is(self):
        first, second = self.path_dirs(2)
        (first / "tool").write_text("no program\n")
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        image.chmod(0o644)
        launch = self.dir / "launch"
        for how in ("execvp", "execvpe", "spawnp"):
            with self.subTest(how=how):
                launch.mkdir()
                ran = self.run_program(how, "tool", desktop=False, DD_APPIMAGE_EXEC="1", DD_LAUNCH_DIR=str(launch),
                                       PATH="%s:%s:/usr/bin:/bin" % (first, second))
                if how == "spawnp":
                    self.assertLauncherFailed(ran, errno.EACCES)
                else:
                    self.assertEqual(ran, (3, "errno %d" % errno.EACCES, None))
                self.assertEqual([os.readlink(n) for n in launch.iterdir()], [str(image)])
                shutil.rmtree(launch)

    def test_an_appimage_is_found_through_what_the_child_opens(self):
        there, = self.path_dirs(1)
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0").rename(there / "App.AppImage")
        for folder in ("/proc/self/fd/9", "/proc/thread-self/fd/9", "/dev/fd/9"):
            with self.subTest(folder=folder):
                self.log.unlink(missing_ok=True)
                target = folder + "/App.AppImage"
                self.assertEqual(self.run_program("spawn-opened:rk", target, "y", desktop=False, DD_APPIMAGE_EXEC="1", WRITTEN=str(there)),
                                 (0, "exit 7", ["appimage", target, "y"]))
                self.assertEqual(self.identity(image), self.seen)
        for folder in ("/proc/self/cwd", "/proc/thread-self/cwd"):
            with self.subTest(folder=folder):
                self.log.unlink(missing_ok=True)
                target = folder + "/App.AppImage"
                self.assertEqual(self.run_program("spawn-chdir", target, desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(there)),
                                 (0, "exit 7", ["appimage", target]))
        # closed again: the child does not find it
        self.log.unlink()
        native = self.run_program("spawn-opened:r", "/proc/self/fd/9/App.AppImage", desktop=False, WRITTEN=str(there))
        self.assertEqual((3, "errno %d" % errno.ENOENT, None), native)
        self.assertEqual(native, self.run_program("spawn-opened:r", "/proc/self/fd/9/App.AppImage", desktop=False, DD_APPIMAGE_EXEC="1",
                                                  WRITTEN=str(there)))

    def test_an_appimage_on_noexec_storage_is_judged_by_every_group_of_the_user(self):
        source = self.dir / "groups.c"
        source.write_text("""#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/statvfs.h>
#include <unistd.h>
int access(const char *path, int mode) { (void)path, (void)mode; errno = EACCES; return -1; }
int faccessat(int at, const char *path, int mode, int flags) { (void)at, (void)path, (void)mode, (void)flags; errno = EACCES; return -1; }
int fstatvfs(int fd, struct statvfs *vfs) { (void)fd; vfs->f_flag = ST_NOEXEC; return 0; }
uid_t geteuid(void) { return 4000000; }
gid_t getegid(void) { return 4000000; }
int getgroups(int size, gid_t *groups) {
  if (getenv("NO_GROUPS") || (size && size < 300)) { errno = EINVAL; return -1; }
  for (int i = 0; i < size; i++) groups[i] = i == 299 ? (gid_t)atoi(getenv("IMAGE_GROUP")) : 5000000u + i;
  return 300;
}
ssize_t fgetxattr(int fd, const char *name, void *value, size_t size) {
  (void)fd, (void)name, (void)size;
  const char *list = getenv("ACL");
  if (!list) { errno = getenv("NO_LIST") ? EIO : ENODATA; return -1; }
  size_t n = 0;
  for (unsigned byte; sscanf(list + 2 * n, "%2x", &byte) == 1; n++) ((unsigned char *)value)[n] = (unsigned char)byte;
  return (ssize_t)n;
}
""")
        stubs = self.dir / "groups.so"
        subprocess.run(["gcc", "-shared", "-fPIC", "-o", str(stubs), str(source)], check=True)
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        extra = {"LD_PRELOAD": "%s:%s" % (self.library, stubs), "IMAGE_GROUP": str(image.stat().st_gid), "DD_APPIMAGE_EXEC": "1"}
        group = image.stat().st_gid
        def acl(user=None, owning=0, named=None, mask=None, other=0):
            entries = [(1, 7, -1)] + ([(2, user, 4000000)] if user is not None else []) + [(4, owning, -1)]
            entries += [(8, named, group)] if named is not None else []
            entries += ([(16, mask, -1)] if mask is not None else []) + [(32, other, -1)]
            return {"ACL": (struct.pack("<I", 2) + b"".join(struct.pack("<HHi", *entry) for entry in entries)).hex()}
        for mode, more, routed in ((0o650, {}, True), (0o641, {}, False), (0o651, {"NO_GROUPS": "1"}, False), (0o655, {"NO_LIST": "1"}, False),
                                   (0o755, acl(user=4, owning=5, mask=5, other=5), False), (0o750, acl(user=5, mask=5), True),
                                   (0o745, acl(user=5, mask=4, other=5), False), (0o750, acl(named=5, mask=5), True),
                                   (0o755, acl(named=4, owning=4, mask=5, other=5), False)):
            with self.subTest(mode=oct(mode), more=more):
                self.log.unlink(missing_ok=True)
                image.chmod(mode)
                self.run_program("execve", image, desktop=False, **extra, **more)
                self.assertEqual(routed, self.log.exists())

    def test_a_search_goes_on_past_a_32_bit_program_whose_interpreter_is_missing(self):
        first, second = self.path_dirs(2)
        name = b"/nonexistent/ld-linux.so.2\0"
        program = struct.pack("<16sHHIIIIIHHHHHH", b"\x7fELF\1\1\1", 2, 3, 1, 0x8048000, 52, 0, 0, 52, 32, 1, 0, 0, 0)
        program += struct.pack("<8I", 3, 84, 0, 0, len(name), len(name), 4, 1) + name
        (first / "tool").write_bytes(program)
        (first / "tool").chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        for how, result in (("spawnp", (0, "exit 7")), ("execvp", (7, ""))):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                self.assertEqual(self.run_program(how, "tool", "y", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path),
                                 (*result, ["appimage", str(image), "y"]))

    def test_a_search_ends_at_a_32_bit_program_the_kernel_refuses(self):
        first, second = self.path_dirs(2)
        name = b"/nonexistent/ld-linux.so.2\0"
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        for kind, headers in ((0, 1), (2, 9)):
            with self.subTest(kind=kind, headers=headers):
                self.log.unlink(missing_ok=True)
                program = struct.pack("<16sHHIIIIIHHHHHH", b"\x7fELF\1\1\1", kind, 3, 1, 0x8048000, 52, 0, 0, 52, 32, headers, 0, 0, 0)
                (first / "tool").write_bytes(program + struct.pack("<8I", 3, 84, 0, 0, len(name), len(name), 4, 1) + name)
                (first / "tool").chmod(0o755)
                self.assertLauncherFailed(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path), errno.ENOEXEC)

    def test_an_appimage_replaced_by_an_executable_one_is_judged_by_its_own_mode(self):
        source = self.dir / "swap.c"
        source.write_text("""#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
int access(const char *path, int mode) {
  int (*real)(const char *, int) = (int (*)(const char *, int))dlsym(RTLD_NEXT, "access");
  rename(getenv("LATER"), getenv("IMAGE"));
  return real(path, mode);
}
""")
        swap = self.dir / "swap.so"
        subprocess.run(["gcc", "-shared", "-fPIC", "-o", str(swap), str(source), "-ldl"], check=True)
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        image.chmod(0o644)
        later = self.file("later", b"#!/bin/sh\nexit 5\n")
        self.assertIsNone(self.run_program("execve", image, desktop=False, DD_APPIMAGE_EXEC="1", LATER=str(later), IMAGE=str(image),
                                           LD_PRELOAD=f"{self.library} {swap}")[2])

    def test_an_appimage_started_without_any_arguments_reaches_the_launcher(self):
        checked = self.dir / "checked.so"
        subprocess.run(["gcc", "-shared", "-fPIC", "-O1", "-fsanitize=bounds", "-fsanitize-undefined-trap-on-error", "-DBINFMT_TEST",
                        '-DAPPIMAGE_HANDLER="%s"' % self.appimage_handler, "-o", str(checked), "-pthread"]
                       + [str(PRELOAD / name) for name in ("binfmt.c", "net.c", "udevmon.c", "pathcache.c", "perms.c", "webhelper.c")]
                       + [str(Path(__file__).with_name("netlink_stubs.c")), "-ldl"], check=True)
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        self.assertEqual((7, "", ["appimage", str(image)]),
                         self.run_program("execve-empty", image, desktop=False, DD_APPIMAGE_EXEC="1", LD_PRELOAD=str(checked)))

    def test_descriptors_are_closed_where_close_range_is_refused(self):
        refusing = self.dir / "refusing.so"
        source = self.dir / "refusing.c"
        source.write_text("#include <errno.h>\nint close_range(unsigned a, unsigned b, int c) { (void)a, (void)b, (void)c; errno = ENOSYS; return -1; }\n")
        subprocess.run(["gcc", "-shared", "-fPIC", "-o", str(refusing), str(source)], check=True)
        launcher = self.file("launcher", b"#!/bin/sh\nexec %s report x\n" % bytes(self.program))
        extra = {"DD_APPIMAGE_EXEC": "1", "LEAKED": "1"}
        native = self.run_program("spawn-report", launcher, desktop=False, LEAKED="1")
        self.assertNotIn(" 1100", native[1])
        self.assertEqual(native, self.run_program("spawn-report", launcher, desktop=False, LD_PRELOAD=f"{self.library} {refusing}", **extra))

    def test_a_spawn_with_every_descriptor_in_use_closes_them_and_starts(self):
        refusing = self.dir / "refusing.so"
        source = self.dir / "refusing.c"
        source.write_text("#include <errno.h>\nint close_range(unsigned a, unsigned b, int c) { (void)a, (void)b, (void)c; errno = ENOSYS; return -1; }\n")
        subprocess.run(["gcc", "-shared", "-fPIC", "-o", str(refusing), str(source)], check=True)
        launcher = self.file("launcher", b"#!/bin/sh\nexit 5\n")
        for preload in (str(self.library), f"{self.library} {refusing}"):
            with self.subTest(preload=preload):
                self.assertEqual("exit 5", self.run_program("spawn-full", launcher, desktop=False, DD_APPIMAGE_EXEC="1", LD_PRELOAD=preload)[1])

    def test_a_spawn_finds_a_descriptor_for_its_report_below_the_ones_in_use(self):
        launcher = self.file("launcher", b"#!/bin/sh\nexec %s report x\n" % bytes(self.program))
        limit = lambda: resource.setrlimit(resource.RLIMIT_NOFILE, (1001, 1001))
        done = subprocess.run([str(self.program), "spawn-report", str(launcher)], env=self.environment(False, DD_APPIMAGE_EXEC="1"),
                              stdout=subprocess.PIPE, text=True, timeout=30, preexec_fn=limit)
        self.assertTrue(done.stdout.startswith("1 1 1 1 "), done)

    def test_a_refused_spawn_does_not_wait_for_a_reader_of_its_output(self):
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        image.chmod(0o644)
        read, write = os.pipe()
        self.addCleanup(os.close, read)
        os.set_blocking(write, False)
        try:
            while os.write(write, b"x" * 4096):
                pass
        except BlockingIOError:
            pass
        os.set_blocking(write, True)
        with os.fdopen(write, "wb", closefd=True) as full:
            done = subprocess.run([str(self.program), "spawn", str(image)], env=self.environment(False, DD_APPIMAGE_EXEC="1"),
                                  stdout=subprocess.PIPE, stderr=full, text=True, timeout=10)
        self.assertEqual("errno %d\n" % errno.EACCES, done.stdout)

    def test_an_appimage_named_by_a_descriptor_the_start_closes_is_still_started(self):
        for unlink in (False, True):
            with self.subTest(unlink=unlink):
                image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
                identity = self.identity(image)
                then = self.file("then", EXEC.read_bytes().replace(b"/usr/local/bin/droiddeck-fex", str(self.dir / "fex").encode()))
                self.file("fex", b"#!/bin/sh\nmkdir squashfs-root && printf '#!/bin/sh\\necho \"$APPIMAGE\" %s\\n' $(stat -Lc %d:%i \"$2\") > squashfs-root/AppRun\n"
                                 b"chmod +x squashfs-root/AppRun\n")
                code, out, given = self.run_program("fd-execve", image, desktop=False, DD_APPIMAGE_EXEC="1", THEN=str(then),
                                                    XDG_CACHE_HOME=str(self.dir / "cache"),
                                                    **({"UNLINK": "1"} if unlink else {}))
                self.assertEqual((0, "appimage", identity), (code, given[0], self.seen))
                self.assertEqual("%s %s" % (image, identity), out.splitlines()[-1])

    def test_a_spawned_program_gets_the_signals_group_and_descriptors_it_was_given(self):
        launcher = self.file("launcher", b"#!/bin/sh\nexec %s report x\n" % bytes(self.program))
        native = self.run_program("spawn-report", launcher, desktop=False)
        self.assertTrue(native[1].startswith("1 1 1 1 "), native)
        self.assertIn(" 1000", native[1])
        self.assertEqual(native, self.run_program("spawn-report", launcher, desktop=False, DD_APPIMAGE_EXEC="1"))

    def test_a_spawn_runs_no_fork_handlers_and_is_no_cancellation_point(self):
        for target in (self.x86(), self.arm64_appimage("App.AppImage", b"hsqs\0\0")):
            with self.subTest(target=target.name):
                self.assertEqual((0, "1 0"), self.run_program("handlers", target, desktop=False, DD_APPIMAGE_EXEC="1")[:2])

    def test_a_search_that_is_cancelled_still_reports_a_denied_appimage(self):
        self.arm64_appimage("tool", b"hsqs\0\0").chmod(0o644)
        launch = self.dir / "launch"
        launch.mkdir()
        self.run_program("cancelled-search", "tool", desktop=False, DD_APPIMAGE_EXEC="1", DD_LAUNCH_DIR=str(launch))
        self.assertEqual(1, len(list(launch.glob("appimage-denied-*.notice"))))

    def test_an_appimage_in_a_folder_only_the_child_opens_is_started(self):
        there, = self.path_dirs(1)
        self.arm64_appimage("App", b"hsqs\0\0").rename(there / "App")
        for how, target in (("unseen-fchdir", "App"), ("unseen-fchdir", "./App"), ("unseen-chdir", "./App"), ("unseen-bare-env", "./App")):
            with self.subTest(how=how, target=target):
                self.log.unlink(missing_ok=True)
                self.assertEqual((0, "exit 7", ["appimage", "./App", "y"]),
                                 self.run_program(how, target, "y", desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(there)))

    def test_a_look_at_a_folder_leaves_the_number_it_took_free(self):
        there, = self.path_dirs(1)
        self.arm64_appimage("App", b"hsqs\0\0").rename(there / "App")
        for program in (self.x86("true"), there / "App"):
            for desktop in (False, True):
                with self.subTest(program=program.name, desktop=desktop):
                    if program.parent != there:
                        program = program.rename(there / program.name)
                    self.assertEqual((3, "errno %d" % errno.EBADF, None),
                                     self.run_program("number-taken", "./" + program.name, desktop=desktop, DD_APPIMAGE_EXEC="1", CHDIR=str(there)))

    def test_a_look_at_a_file_keeps_the_locks_the_program_has_on_it(self):
        for target in (self.file("tool", b"#!/bin/sh\nexit 0\n"), self.arm64_appimage("App.AppImage", b"hsqs\0\0")):
            with self.subTest(target=target.name):
                # the descriptor with the lock, and one more however often it is started
                self.assertEqual((0, "held\n2"), self.run_program("locked-spawn", target, desktop=False, DD_APPIMAGE_EXEC="1")[:2])
        program = self.dir / "program"
        shutil.copy(self.program, program)
        self.assertEqual((0, "held"), self.run_program("locked-execve", program, "lock-state", str(program), desktop=False, DD_APPIMAGE_EXEC="1")[:2])

    def test_the_calls_that_list_arguments_reach_the_launcher(self):
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        for how in ("execl", "execle", "execlp"):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                self.assertEqual((7, "", ["appimage", str(image), "a", "b c"]),
                                 self.run_program(how, image.name if how == "execlp" else image, desktop=False, DD_APPIMAGE_EXEC="1"))

    def test_a_denied_appimage_is_reported_each_time_one_process_tries(self):
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        image.chmod(0o644)
        launch = self.dir / "launch"
        launch.mkdir()
        subprocess.run(["bash", "-c", 'shopt -s execfail; exec "$1"; exec "$0" execve "$1"', str(self.program), str(image)],
                       env=self.environment(False, DD_APPIMAGE_EXEC="1", DD_LAUNCH_DIR=str(launch)), capture_output=True, timeout=30)
        self.assertEqual(2, len(list(launch.glob("appimage-denied-*.notice"))))

    def test_an_appimage_started_by_an_appimage_reaches_the_launcher_too(self):
        outer, inner = self.arm64_appimage("outer", b"hsqs\0\0"), self.arm64_appimage("inner", b"hsqs\0\0")
        self.file("fex", ('#!/bin/bash\nmkdir squashfs-root\nif [ "$2" -ef "%s" ]; then echo %s; else echo "echo inner runs"; fi > squashfs-root/AppRun\n'
                          'sed -i "1i #!/bin/sh" squashfs-root/AppRun\nchmod +x squashfs-root/AppRun\n' % (outer, inner)).encode())
        then = self.file("then", EXEC.read_bytes().replace(b"/usr/local/bin/droiddeck-fex", str(self.dir / "fex").encode()))
        self.assertEqual((0, "inner runs"), self.run_program("execve", outer, desktop=False, DD_APPIMAGE_EXEC="1", THEN=str(then),
                                                             XDG_CACHE_HOME=str(self.dir / "cache"))[:2])

    def test_the_appimage_launcher_keeps_path_search_for_other_programs(self):
        first, second = self.dir / "a", self.dir / "b"
        first.mkdir()
        second.mkdir()
        broken = first / "tool"
        broken.write_text("#!/nonexistent/interpreter\n")
        broken.chmod(0o755)
        working = second / "tool"
        working.write_text("#!/bin/sh\nexit 7\n")
        working.chmod(0o755)
        self.assertEqual(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1",
                                          PATH="%s:%s:/usr/bin:/bin" % (first, second)),
                         (0, "exit 7", None))

    def test_the_appimage_launcher_routes_an_appimage_found_after_a_failing_program(self):
        first, second = self.dir / "a", self.dir / "b"
        first.mkdir()
        second.mkdir()
        broken = first / "tool"
        broken.write_text("#!/nonexistent/interpreter\n")
        broken.chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0")
        image = image.rename(second / "tool")
        self.assertEqual(self.run_program("spawnp", "tool", "y", desktop=False, DD_APPIMAGE_EXEC="1",
                                          PATH="%s:%s:/usr/bin:/bin" % (first, second)),
                         (0, "exit 7", ["appimage", str(image), "y"]))

    def test_execvp_reaches_an_appimage_after_a_failing_program(self):
        first, second = self.path_dirs(2)
        (first / "tool").write_text("#!/nonexistent/interpreter\n")
        (first / "tool").chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        for how in ("execvp", "execvpe"):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                self.assertEqual(self.run_program(how, "tool", "y", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path),
                                 (7, "", ["appimage", str(image), "y"]))
        # a program that starts, or that execvp gives to the shell, comes first
        for script, code in (("#!/bin/sh\nexit 5\n", 5), ("exit 6\n", 6)):
            (first / "tool").write_text(script)
            for how in ("execvp", "execvpe"):
                with self.subTest(how=how, script=script):
                    self.log.unlink(missing_ok=True)
                    self.assertEqual(self.run_program(how, "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path), (code, "", None))

    def test_an_appimage_made_unexecutable_is_refused_whatever_access_said_before(self):
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        # the name pathcache.c is on for
        done = subprocess.run([str(self.dir / "steamrtarm64/steam"), "chmod-execve", str(image)], executable=str(self.program),
                              env=self.environment(False, DD_APPIMAGE_EXEC="1"), stdout=subprocess.PIPE, text=True, timeout=30)
        self.assertEqual((done.returncode, done.stdout.strip(), self.handed()), (3, "access 0\nerrno %d" % errno.EACCES, None))

    def test_the_appimage_launcher_does_not_wait_on_a_fifo(self):
        fifo = self.dir / "pipe"
        os.mkfifo(fifo)
        fifo.chmod(0o755)
        self.assertEqual(self.run_program("spawn", fifo, desktop=False, DD_APPIMAGE_EXEC="1"),
                         (3, "errno %d" % errno.EACCES, None))

    def test_the_appimage_launcher_carries_out_file_actions_once(self):
        first, second = self.dir / "a", self.dir / "b"
        first.mkdir()
        second.mkdir()
        broken = first / "tool"
        broken.write_text("#!/nonexistent/interpreter\n")
        broken.chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp-excl", "tool", "y", desktop=False, DD_APPIMAGE_EXEC="1",
                                          EXCL_OUT=str(self.dir / "out"), PATH="%s:%s:/usr/bin:/bin" % (first, second)),
                         (0, "exit 7", ["appimage", str(image), "y"]))

    def test_the_appimage_launcher_starts_a_program_found_before_an_appimage(self):
        first, second, third = self.dir / "a", self.dir / "b", self.dir / "c"
        for d in (first, second, third):
            d.mkdir()
        working = second / "tool"
        working.write_text("#!/bin/sh\nexit 5\n")
        working.chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(third / "tool")
        self.assertEqual(self.run_program("spawnp-excl", "tool", desktop=False, DD_APPIMAGE_EXEC="1",
                                          EXCL_OUT=str(self.dir / "out"), PATH="%s:%s:%s:/usr/bin:/bin" % (first, second, third)),
                         (0, "exit 5", None))

    def path_dirs(self, count):
        dirs = [self.dir / chr(ord("a") + i) for i in range(count)]
        for d in dirs:
            d.mkdir()
        return dirs

    def test_the_appimage_launcher_stops_where_posix_spawnp_stops(self):
        first, second = self.path_dirs(2)
        # "#!" with no interpreter: ENOEXEC, which ends the search
        (first / "tool").write_text("#!\n")
        (first / "tool").chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertLauncherFailed(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1",
                                                   PATH="%s:%s:/usr/bin:/bin" % (first, second)), errno.ENOEXEC)

    def test_the_appimage_launcher_stops_at_what_ends_the_native_search(self):
        def loop(tool):
            (tool.parent / "self").symlink_to("self")
            tool.write_text("#!%s/self\n" % tool.parent)

        def itself(tool):
            tool.symlink_to(tool.name)

        def long_name(tool):
            tool.write_text("#!/" + "x" * 260 + "\n")

        def program():
            return bytearray(Path(shutil.which("true")).resolve().read_bytes())

        def table(tool):
            data = program()
            data[56:58] = (1025).to_bytes(2, "little")  # e_phnum: goes on past the file's end
            tool.write_bytes(data.replace(b"/lib64/ld-linux-x86-64.so.2", b"/lib64/no-linux-x86-64.so.2"))

        def entry(tool):
            data = program()
            data[54:56] = (64).to_bytes(2, "little")  # e_phentsize
            tool.write_bytes(data.replace(b"/lib64/ld-linux-x86-64.so.2", b"/lib64/no-linux-x86-64.so.2"))

        def foreign(tool):
            data = program()
            data[18:20] = (43).to_bytes(2, "little")  # SPARC: no emulator is likely to be registered for it
            tool.write_bytes(data.replace(b"/lib64/ld-linux-x86-64.so.2", b"/lib64/no-linux-x86-64.so.2"))

        def unterminated(tool):
            data = program()
            at = data.index(b"/lib64/ld-linux-x86-64.so.2\0")
            data[at:at + 28] = b"/lib64/no-linux-x86-64.so.2x"
            tool.write_bytes(data)

        def seven_scripts(tool):
            self.chain(tool, 7)

        for number, (make, error) in enumerate(((loop, errno.ELOOP), (seven_scripts, errno.ELOOP), (unterminated, errno.ENOEXEC), (itself, errno.ELOOP), (long_name, errno.ENOEXEC),
                                                (foreign, errno.ENOEXEC), (table, errno.ENOEXEC), (entry, errno.ENOEXEC))):
            with self.subTest(make=make.__name__):
                self.log.unlink(missing_ok=True)
                first, second = self.dir / f"first{number}", self.dir / f"second{number}"
                first.mkdir()
                second.mkdir()
                make(first / "tool")
                if not (first / "tool").is_symlink():
                    (first / "tool").chmod(0o755)
                self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
                path = "%s:%s:/usr/bin:/bin" % (first, second)
                native = self.run_program("spawnp", "tool", desktop=False, PATH=path)
                self.assertEqual(native[2], None)
                self.assertIn(str(error), native[1])
                self.assertLauncherFailed(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path), error)

    def chain(self, tool, count):
        """`count` scripts, each the interpreter of the one before; the last one's is missing"""
        paths = [tool] + [tool.with_name(f"script{i}") for i in range(1, count)] + [Path("/nonexistent/interpreter")]
        for script, interpreter in zip(paths, paths[1:]):
            script.write_text(f"#!{interpreter}\n")
            script.chmod(0o755)

    def test_the_appimage_launcher_follows_as_many_interpreters_as_the_kernel(self):
        first, second = self.path_dirs(2)
        self.chain(first / "tool", 6)
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        self.assertEqual(self.run_program("spawnp", "tool", desktop=False, PATH=path), (3, "errno %d" % errno.ENOENT, None))
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path),
                         (0, "exit 7", ["appimage", str(image)]))

    def test_the_appimage_launcher_stops_at_a_program_being_written(self):
        first, second = self.path_dirs(2)
        busy = first / "tool"
        busy.write_text("#!/nonexistent/interpreter\n")
        busy.chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        native = self.run_program("spawnp", "tool", desktop=False, PATH=path, BUSY=str(busy))
        self.assertEqual(native, (3, "errno %d" % errno.ETXTBSY, None))
        self.assertLauncherFailed(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path, BUSY=str(busy)), errno.ETXTBSY)

    def test_the_appimage_launcher_leaves_a_folder_the_child_changes_to_the_child(self):
        first, second = self.path_dirs(2)
        (first / "bin").mkdir()
        (first / "bin/tool").write_text("#!/bin/sh\nexit 5\n")
        (first / "bin/tool").chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp-chdir", "tool", desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(first),
                                          PATH="bin:%s:/usr/bin:/bin" % second), (0, "exit 5", None))

    def test_the_appimage_launcher_leaves_a_program_the_child_writes_to_the_child(self):
        first, second = self.path_dirs(2)
        busy = first / "tool"
        busy.write_text("#!/nonexistent/interpreter\n")
        busy.chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        native = self.run_program("spawnp-write", "tool", desktop=False, PATH=path, WRITTEN=str(busy))
        self.assertEqual(native, (3, "errno %d" % errno.ETXTBSY, None))
        self.assertLauncherFailed(self.run_program("spawnp-write", "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path, WRITTEN=str(busy)), errno.ETXTBSY)

    def test_the_appimage_launcher_forgets_what_earlier_file_actions_wrote(self):
        first, second = self.path_dirs(2)
        broken = first / "tool"
        broken.write_text("#!/nonexistent/interpreter\n")
        broken.chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp-written-before", "tool", desktop=False, DD_APPIMAGE_EXEC="1",
                                          PATH="%s:%s:/usr/bin:/bin" % (first, second), WRITTEN=str(broken)),
                         (0, "exit 7", ["appimage", str(image)]))

    def test_a_file_changed_while_it_is_looked_at_goes_to_the_handler_it_was_found_to_need(self):
        source = self.dir / "swap.c"
        source.write_text("""#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
int access(const char *path, int mode) {
  int (*real)(const char *, int) = (int (*)(const char *, int))dlsym(RTLD_NEXT, "access");
  int result = real(path, mode);
  if (strstr(path, "/proc/self/fd/")) rename(getenv("LATER"), getenv("IMAGE"));
  return result;
}
""")
        swap = self.dir / "swap.so"
        subprocess.run(["gcc", "-shared", "-fPIC", "-o", str(swap), str(source), "-ldl"], check=True)
        for how in ("execve", "spawn"):
            with self.subTest(how):
                self.log.unlink(missing_ok=True)
                image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
                looked_at = self.identity(image)
                later = self.file("later", b"#!/bin/sh\necho later \"$@\"\n")
                ran = self.run_program(how, image, "y", desktop=False, DD_APPIMAGE_EXEC="1", LATER=str(later), IMAGE=str(image),
                                       LD_PRELOAD=f"{self.library} {swap}")
                self.assertEqual(["appimage", str(image), "y"], self.handed())
                self.assertEqual(looked_at, self.seen)
                self.assertNotIn("later", ran[1])

    def test_a_relative_path_is_the_file_in_the_folder_the_child_changes_to(self):
        here, there = self.path_dirs(2)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(here)
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0").rename(there / "App.AppImage")
        for how in ("spawn-chdir", "spawnp-chdir", "spawn-fchdir", "spawn-fchdir-dup", "spawn-fchdir-open"):
            for folder in (there, "../b"):
                with self.subTest(how=how, folder=folder):
                    self.log.unlink(missing_ok=True)
                    self.assertEqual(self.run_program(how, "./App.AppImage", "y", desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(folder)),
                                     (0, "exit 7", ["appimage", "./App.AppImage", "y"]))
                    self.assertEqual(self.identity(image), self.seen)
        # only in the folder of the program that starts it: the child does not find it
        self.log.unlink()
        image.rename(here / "App.AppImage")
        for how in ("spawn-chdir", "spawnp-chdir", "spawn-fchdir", "spawn-fchdir-dup", "spawn-fchdir-open"):
            with self.subTest(how=how, missing=True):
                ran = self.run_program(how, "./App.AppImage", desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(there))
                if how in ("spawn-fchdir-dup", "spawn-fchdir-open"):
                    self.assertLauncherFailed(ran, errno.ENOENT)
                else:
                    self.assertEqual(ran, (3, "errno %d" % errno.ENOENT, None))

    def test_the_desktop_opens_a_foreign_program_in_the_folder_the_child_changes_to(self):
        there, = self.path_dirs(1)
        self.arm64_appimage("App.AppImage", b"hsqs\0\0").rename(there / "App.AppImage")
        for how in ("spawn-chdir", "spawn-fchdir"):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                self.assertEqual(self.run_program(how, "./App.AppImage", "y", CHDIR=str(there)),
                                 (0, "exit 7", ["--exec", "./App.AppImage", "y"]))

    def test_the_appimage_launcher_leaves_a_program_written_in_the_childs_folder_to_the_child(self):
        first, second = self.path_dirs(2)
        busy = first / "tool"
        busy.write_text("#!/nonexistent/interpreter\n")
        busy.chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        extra = {"PATH": "%s:%s:/usr/bin:/bin" % (first, second), "CHDIR": str(first), "WRITTEN": "tool"}
        native = self.run_program("spawnp-chdir-write", "tool", desktop=False, **extra)
        self.assertEqual(native, (3, "errno %d" % errno.ETXTBSY, None))
        self.assertLauncherFailed(self.run_program("spawnp-chdir-write", "tool", desktop=False, DD_APPIMAGE_EXEC="1", **extra), errno.ETXTBSY)

    def test_the_appimage_launcher_leaves_a_relative_interpreter_to_the_child(self):
        first, second = self.path_dirs(2)
        there = first / "there"
        (there / "bin").mkdir(parents=True)
        (there / "bin/interpreter").symlink_to("/bin/sh")
        (first / "tool").write_text("#!bin/interpreter\nexit 5\n")
        (first / "tool").chmod(0o755)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        path = "%s:%s:/usr/bin:/bin" % (first, second)
        self.assertEqual(self.run_program("spawnp-chdir", "tool", desktop=False, DD_APPIMAGE_EXEC="1", CHDIR=str(there), PATH=path),
                         (0, "exit 5", None))
        # without a change of folder it cannot start, and the search goes on
        self.assertEqual(self.run_program("spawnp", "tool", desktop=False, DD_APPIMAGE_EXEC="1", PATH=path)[:2], (0, "exit 7"))

    @unittest.skipUnless(os.getuid() == 0 and shutil.which("setpriv"), "needs root, to run the program as another user")
    def test_an_appimage_its_owner_may_not_execute_is_refused(self):
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        image.chmod(0o641)
        os.chown(image, 65534, 65534)
        for d in (self.tmp, self.dir):
            d.chmod(0o777 if d == self.dir else 0o755)
        for how in ("execve", "spawn"):
            done = subprocess.run(["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", str(self.program), how, str(image)],
                                  env=self.environment(False, DD_APPIMAGE_EXEC="1"), capture_output=True, text=True, timeout=30)
            self.assertIn(str(errno.EACCES), done.stdout, (how, done))
            self.assertIsNone(self.handed())

    @unittest.skipUnless(os.getuid() == 0, "needs root, to run the program as two users")
    def test_an_appimage_started_with_its_ids_reset_is_judged_for_the_user_it_runs_as(self):
        image = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        for d in (self.tmp, self.dir):
            d.chmod(0o777 if d == self.dir else 0o755)
        image.chmod(0o744)
        # the real user is the one named, the effective one the other
        for how, routed in (("spawn-as-nobody", True), ("spawn-as-nobody-reset", False), ("spawn-as-root", False), ("spawn-as-root-reset", True)):
            with self.subTest(how=how):
                self.log.unlink(missing_ok=True)
                _, out, handed = self.run_program(how, image, desktop=False, DD_APPIMAGE_EXEC="1")
                self.assertEqual("" if routed else str(errno.EACCES), out)
                self.assertEqual(routed, handed is not None)

    def test_the_appimage_launcher_goes_past_a_program_whose_interpreter_cannot_start(self):
        first, second = self.path_dirs(2)
        interpreter = self.file("interpreter", b"#!/nonexistent/interpreter\n")
        (first / "tool").write_text("#!%s\n" % interpreter)
        (first / "tool").chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp", "tool", "y", desktop=False, DD_APPIMAGE_EXEC="1",
                                          PATH="%s:%s:/usr/bin:/bin" % (first, second)),
                         (0, "exit 7", ["appimage", str(image), "y"]))

    def test_the_appimage_launcher_routes_an_appimage_whose_interpreter_this_system_lacks(self):
        first, second = self.path_dirs(2)
        (first / "tool").write_text("#!/nonexistent/interpreter\n")
        (first / "tool").chmod(0o755)
        image = self.arm64_appimage("tool", b"hsqs\0\0", interpreter=b"/nonexistent/ld-linux-aarch64.so.1").rename(second / "tool")
        self.assertEqual(self.run_program("spawnp", "tool", "y", desktop=False, DD_APPIMAGE_EXEC="1",
                                          PATH="%s:%s:/usr/bin:/bin" % (first, second)),
                         (0, "exit 7", ["appimage", str(image), "y"]))

    @unittest.skipUnless(os.getuid() == 0 and shutil.which("setpriv"), "needs root, to run the program as another user")
    def test_the_appimage_launcher_starts_an_execute_only_program_found_before_an_appimage(self):
        first, second = self.path_dirs(2)
        source = self.dir / "five.c"
        source.write_text("int main(void) { return 5; }\n")
        subprocess.run(["gcc", "-O1", "-o", str(first / "tool"), str(source)], check=True)
        (first / "tool").chmod(0o111)
        self.arm64_appimage("tool", b"hsqs\0\0").rename(second / "tool")
        for d in (self.tmp, self.dir, first, second):
            d.chmod(0o777 if d == self.dir else 0o755)
        done = subprocess.run(["setpriv", "--reuid=65534", "--regid=65534", "--clear-groups", str(self.program), "spawnp", "tool"],
                              env=self.environment(False, DD_APPIMAGE_EXEC="1", PATH="%s:%s:/usr/bin:/bin" % (first, second)),
                              stdout=subprocess.PIPE, text=True, timeout=30)
        self.assertEqual((done.returncode, done.stdout.strip(), self.handed()), (0, "exit 5", None))

    def test_the_desktop_keeps_its_own_appimage_handler(self):
        program = self.arm64_appimage("App.AppImage", b"hsqs\0\0")
        self.assertEqual(self.run_program("execve", program, DD_APPIMAGE_EXEC="1"), (7, "", ["--exec", str(program)]))

    def test_an_appimage_runtime_without_a_filesystem_keeps_its_error(self):
        runtime = self.arm64_appimage("uruntime", bytes(6))
        self.assertEqual(self.run_program("execve", runtime), (3, "errno %d" % errno.ENOEXEC, None))

    def test_a_script_runs_as_itself(self):
        script = self.file("script.sh", b"#!/bin/sh\nexit 5\n")
        self.assertEqual(self.run_program("execve", script), (5, "", None))

    def test_a_windows_program_found_on_path_goes_to_the_handler(self):
        program = self.file("setup.exe", b"MZ" + bytes(62))
        for how in ("execvp", "execvpe"):
            self.log.unlink(missing_ok=True)
            self.assertEqual(self.run_program(how, "setup.exe", "/S"), (7, "", ["--exec", str(program), "/S"]))

    def test_a_spawned_x86_program_goes_to_the_handler(self):
        tool = self.x86()
        self.assertEqual(self.run_program("spawn", tool, "x"), (0, "exit 7", ["--exec", str(tool), "x"]))
        self.log.unlink()
        self.assertEqual(self.run_program("spawnp", "tool", "y"), (0, "exit 7", ["--exec", str(tool), "y"]))

    def test_access_keeps_the_kernels_answer_off_noexec_storage(self):
        self.assertEqual(self.run_program("access", self.x86(mode=0o644)), (0, "access -1 %d" % errno.EACCES, None))
        self.assertEqual(self.run_program("access", self.x86()), (0, "access 0 0", None))

    def test_a_program_on_noexec_storage_passes_access(self):
        storage = next((d for d in (os.environ.get("XDG_RUNTIME_DIR"), "/dev/shm", "/run/user/%d" % os.getuid())
                        if d and os.path.isdir(d) and os.access(d, os.W_OK) and os.statvfs(d).f_flag & os.ST_NOEXEC), None)
        if storage is None:
            self.skipTest("no writable noexec mount here")
        folder = Path(tempfile.mkdtemp(dir=storage))
        self.addCleanup(shutil.rmtree, folder, True)
        tool = folder / "tool"
        shutil.copyfile(shutil.which("true"), tool)
        notes = folder / "notes.txt"
        notes.write_text("hello\n")
        self.assertEqual(self.run_program("access", tool), (0, "access 0 0", None))
        self.assertEqual(self.run_program("access", notes), (0, "access -1 %d" % errno.EACCES, None))
        self.assertEqual(self.run_program("access", tool, desktop=False), (0, "access -1 %d" % errno.EACCES, None))

    def test_a_spawned_native_script_is_left_alone(self):
        self.file("script.sh", b"#!/bin/sh\nexit 5\n")
        self.assertEqual(self.run_program("spawnp", "script.sh"), (0, "exit 5", None))

    def test_explicit_node_child_environment_skips_injection_for_execve_and_spawn(self):
        code = self.chromium_script()
        self.assertEqual(self.run_program("execve-node", code, "--version"), (0, "--version", None))
        self.assertEqual(self.run_program("execvpe-node", code, "--version"), (0, "--version", None))
        self.assertEqual(self.run_program("spawn-node", code, "--version"), (0, "--version\nexit 0", None))
        self.assertEqual(self.run_program("spawnp-node", code, "--version"), (0, "--version\nexit 0", None))

    def test_chromium_gui_launch_without_node_mode_still_receives_no_sandbox(self):
        code = self.chromium_script()
        self.assertEqual(self.run_program("execve", code, "--version"), (0, "--no-sandbox\n--version", None))

    def test_a_chromium_app_named_on_path_receives_no_sandbox(self):
        (self.dir / "code").symlink_to(self.chromium_script())
        for how in ("execvp", "execvpe", "spawnp"):
            out = self.run_program(how, "code", "--version")
            self.assertEqual(out[1].splitlines()[:2], ["--no-sandbox", "--version"], how)

    def test_a_path_match_that_cannot_run_does_not_decide_the_flags(self):
        stale = self.dir / "stale"
        stale.mkdir()
        (stale / "util").write_text("#!/bin/sh\n")
        (stale / "chrome-sandbox").touch()
        util = self.dir / "util"
        util.write_text("#!/bin/sh\nprintf '%s\\n' \"$@\"\n")
        util.chmod(0o755)
        for how in ("execvp", "execvpe", "spawnp"):
            out = self.run_program(how, "util", "--version", PATH=f"{stale}:{self.dir}:/usr/bin:/bin")
            self.assertEqual(out[1].splitlines()[:1], ["--version"], how)

    def test_the_hand_off_switch_works_without_the_desktop(self):
        tool = self.x86()
        for how in ("execve", "execvp"):
            self.log.unlink(missing_ok=True)
            self.assertEqual(self.run_program(how, tool, "a", desktop=False, DD_BINFMT="1"), (7, "", ["--exec", str(tool), "a"]))
        self.log.unlink()
        self.assertEqual(self.run_program("spawnp", "tool", "b", desktop=False, DD_BINFMT="1"), (0, "exit 7", ["--exec", str(tool), "b"]))

    def test_only_the_value_one_switches_the_hand_off_on(self):
        for value in ("0", "", "11", "yes"):
            with self.subTest(value=value):
                self.assertEqual(self.run_program("execve", self.x86(), desktop=False, DD_BINFMT=value), (0, "", None))

    def test_the_desktop_hands_off_whatever_the_switch_says(self):
        tool = self.x86()
        for value in ("0", ""):
            with self.subTest(value=value):
                self.log.unlink(missing_ok=True)
                self.assertEqual(self.run_program("execve", tool, DD_BINFMT=value), (7, "", ["--exec", str(tool)]))

    def script_child(self, *lines, **extra):
        script = self.file("start.sh", ("#!/bin/bash\ncd \"${0%%/*}\"\n%s\n" % "\n".join(lines)).encode())
        done = subprocess.run([str(script)], env=self.environment(**extra), stdout=subprocess.PIPE, text=True, timeout=30)
        return done.returncode, done.stdout.strip(), self.handed()

    @unittest.skipUnless(os.path.exists("/bin/bash"), "needs bash")
    def test_an_x86_program_a_native_script_runs_goes_to_the_handler(self):
        tool = self.x86()
        self.assertEqual(self.script_child("./tool one", "echo after $?", desktop=False, DD_BINFMT="1"),
                         (0, "after 7", ["--exec", "./tool", "one"]))
        self.log.unlink()
        self.assertEqual(self.script_child("exec ./tool two", desktop=False, DD_BINFMT="1"), (7, "", ["--exec", str(tool), "two"]))

    @unittest.skipUnless(os.path.exists("/bin/bash"), "needs bash")
    def test_native_children_of_a_script_run_as_themselves(self):
        self.file("child.sh", b"#!/bin/sh\nexit 5\n")
        self.assertEqual(self.script_child("./child.sh", "echo $?", desktop=False, DD_BINFMT="1"), (0, "5", None))

    @unittest.skipUnless(os.path.exists("/bin/bash"), "needs bash")
    def test_outside_the_desktop_and_script_runs_a_scripts_children_are_untouched(self):
        self.x86()
        self.assertEqual(self.script_child("./tool", "echo $?", desktop=False), (0, "0", None))


@unittest.skipUnless(os.path.exists("/bin/bash") and not os.path.exists("/usr/local/bin/droiddeck-fex"),
                     "needs bash and no droiddeck-fex on this host")
class ScriptRunTest(unittest.TestCase):
    def run_app(self, env, fex=None):
        tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tmp, True)
        (tmp / "app/files").mkdir(parents=True)
        (tmp / "app/entry").write_text("go.sh")
        if fex:
            (tmp / "app/fex").write_text(fex)
        (tmp / "app/files/go.sh").write_text("#!/bin/bash\necho \"${DD_BINFMT-unset} ${DD_DESKTOP-unset}\"\n")
        runner = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-script-run"
        base = {"PATH": "/usr/bin:/bin", "DBUS_SESSION_BUS_ADDRESS": "unix:path=/nonexistent"}
        done = subprocess.run(["/bin/bash", str(runner), str(tmp / "app")], stdout=subprocess.PIPE, text=True, timeout=60,
                              env=dict(base, **env))
        return done.returncode, done.stdout.strip().splitlines()[-1]

    def test_a_script_run_switches_the_hand_off_on_for_its_children_only(self):
        self.assertEqual(self.run_app({}), (0, "1 unset"))
        self.assertEqual(self.run_app({"DD_BINFMT": "0", "DD_DESKTOP": "1"}), (0, "1 1"))
        self.assertEqual(self.run_app({}, fex="on"), (0, "1 unset"))

    def test_fex_off_keeps_x86_children_away_from_the_hand_off(self):
        self.assertEqual(self.run_app({}, fex="off"), (0, "unset unset"))
        self.assertEqual(self.run_app({"DD_BINFMT": "1"}, fex="off"), (0, "unset unset"))


if __name__ == "__main__":
    unittest.main()
