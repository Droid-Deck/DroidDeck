import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner


HOOK_DIR = Path(__file__).resolve().parents[1] / "nativeguest"
HOOK_BUILD = HOOK_DIR / "build.sh"
POSIX_SHM = HOOK_DIR / "hook/posix_shm.c"
EXEC_C = HOOK_DIR / "hook/exec.c"

SHOWCWD = r"""
#include <stdio.h>
#include <unistd.h>

int main(void) {
  char cwd[4096];
  if (!getcwd(cwd, sizeof(cwd))) return 2;
  puts(cwd);
  return 0;
}
"""

PROBE = r"""
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <spawn.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static int run_case(const char *label, const char *exe, const char *dir1, const char *dir2,
                    const char *out_path, int out_flags) {
  posix_spawn_file_actions_t fa;
  if (posix_spawn_file_actions_init(&fa) != 0) return 1;
  errno = EEXIST;
  if (dir1 && posix_spawn_file_actions_addchdir_np(&fa, dir1) != 0) {
    posix_spawn_file_actions_destroy(&fa);
    return 2;
  }
  if (errno != EEXIST) {
    fprintf(stderr, "%s: addchdir clobbered errno=%d\n", label, errno);
    posix_spawn_file_actions_destroy(&fa);
    return 3;
  }
  if (dir2 && posix_spawn_file_actions_addchdir_np(&fa, dir2) != 0) {
    posix_spawn_file_actions_destroy(&fa);
    return 4;
  }
  errno = ENOENT;
  if (out_path && posix_spawn_file_actions_addopen(&fa, 1, out_path, out_flags, 0644) != 0) {
    posix_spawn_file_actions_destroy(&fa);
    return 5;
  }
  if (errno != ENOENT) {
    fprintf(stderr, "%s: addopen clobbered errno=%d\n", label, errno);
    posix_spawn_file_actions_destroy(&fa);
    return 6;
  }
  pid_t pid = 0;
  char *argv[] = {(char *)exe, NULL};
  int rc = posix_spawn(&pid, exe, &fa, NULL, argv, environ);
  posix_spawn_file_actions_destroy(&fa);
  int st = 0;
  int code = -1;
  if (rc == 0 && waitpid(pid, &st, 0) == pid && WIFEXITED(st)) code = WEXITSTATUS(st);
  printf("%s\t%d\t%d\n", label, rc, code);
  return 0;
}

int main(void) {
  int rw = O_WRONLY | O_CREAT | O_TRUNC;
  if (run_case("abs", "/bin/showcwd", "/root/work", NULL, "/root/work/abs.txt", rw)) return 1;
  if (run_case("chained", "/bin/showcwd", "/root/work", "sub", "chained.txt", rw)) return 1;
  if (run_case("link", "/bin/showcwd", "/root/link", NULL, "/root/link/link.txt", rw)) return 1;
  if (run_case("bind", "/bin/showcwd", "/mnt/card/proj", NULL, "bind.txt", rw)) return 1;
  if (run_case("relexe", "./local_showcwd", "/root/work", NULL, "relexe.txt", rw)) return 1;
  if (run_case("nofollow", "/bin/showcwd", "/root/work", NULL, "/root/filelink", O_RDONLY | O_NOFOLLOW)) return 1;
  return 0;
}
"""


class NativeHookSpawnActionsHostTest(unittest.TestCase):
    """Host-runnable checks of posix_spawn file-action path rewriting and relative exe resolution."""

    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        cls.addClassCleanup(cls.tmp.cleanup)
        p = Path(cls.tmp.name)
        shm = POSIX_SHM.read_text()
        add_helpers = shm[
            shm.index("static const char *rewrite_spawn_action_path("):
            shm.index("int posix_spawn_file_actions_adddup2(")
        ]
        exec_src = EXEC_C.read_text()
        abs_start = exec_src.index("struct ddh_spawn_action {")
        abs_helpers = exec_src[
            abs_start:
            exec_src.index("static int ddnatv_posix_spawn(", abs_start)
        ]
        (p / "host_probe.c").write_text(r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;

static char g_root[PATH_MAX];
static int g_follow_calls, g_nofollow_calls, g_noted_fd = -1;

static void ddnatv_copy_cstr(char *dst, size_t size, const char *src) {
  if (!size) return;
  if (!src) { dst[0] = '\0'; return; }
  size_t len = strnlen(src, size - 1);
  memcpy(dst, src, len);
  dst[len] = '\0';
}

static int is_proc_self_exe(const char *path) { (void)path; return 0; }
static const char *absolutize_exec_path(const char *path, char *buf, size_t size) {
  (void)buf; (void)size; return path;
}
static ssize_t (*real_readlinkat_fn(void))(int, const char *, char *, size_t) { return readlinkat; }
static int real_fstatat(int dirfd, const char *path, struct stat *st, int flags) {
  return fstatat(dirfd, path, st, flags);
}

static const char *rewrite_stub(const char *path, char *buf, size_t size, int follow) {
  errno = ENOENT; // ensure wrapper preserves caller errno
  if (follow) g_follow_calls++; else g_nofollow_calls++;
  if (!path || path[0] != '/') return path;
  if (strncmp(path, "/proc/", 6) == 0 || strncmp(path, "/dev/", 5) == 0) return path;
  if (strncmp(path, g_root, strlen(g_root)) == 0) return path;
  snprintf(buf, size, "%s%s", g_root, path);
  return buf;
}

static const char *rewrite_path(const char *path, char *buf, size_t size) {
  return rewrite_stub(path, buf, size, 0);
}
static const char *rewrite_path_follow(const char *path, char *buf, size_t size) {
  return rewrite_stub(path, buf, size, 1);
}
static void closefrom_note_target(posix_spawn_file_actions_t *actions, int fd) {
  (void)actions; g_noted_fd = fd;
}

""" + add_helpers + "\n" + abs_helpers + r"""

int main(int argc, char **argv) {
  if (argc != 3) return 1;
  ddnatv_copy_cstr(g_root, sizeof(g_root), argv[1]);
  const char *showcwd = argv[2];

  posix_spawn_file_actions_t fa;
  if (posix_spawn_file_actions_init(&fa) != 0) return 2;

  errno = EEXIST;
  if (posix_spawn_file_actions_addchdir_np(&fa, "/root/work") != 0) return 3;
  if (errno != EEXIST) return 4;
  if (posix_spawn_file_actions_addchdir_np(&fa, "sub") != 0) return 5;
  errno = ENOTDIR;
  if (posix_spawn_file_actions_addopen(&fa, 1, "out.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644) != 0) return 6;
  if (errno != ENOTDIR || g_noted_fd != 1) return 7;

  char abs_buf[PATH_MAX];
  const char *resolved = absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf));
  printf("resolved\t%s\n", resolved);

  pid_t pid = 0;
  char *args[] = {(char *)showcwd, NULL};
  int rc = posix_spawn(&pid, showcwd, &fa, NULL, args, environ);
  posix_spawn_file_actions_destroy(&fa);
  int st = 0;
  if (rc != 0 || waitpid(pid, &st, 0) != pid || !WIFEXITED(st) || WEXITSTATUS(st) != 0) return 8;

  // Absolute addopen: plain uses follow, O_NOFOLLOW and O_CREAT|O_EXCL use nofollow
  g_follow_calls = 0;
  g_nofollow_calls = 0;
  if (posix_spawn_file_actions_init(&fa) != 0) return 9;
  if (posix_spawn_file_actions_addopen(&fa, 1, "/root/work/a.txt", O_WRONLY | O_CREAT | O_TRUNC, 0644) != 0) return 10;
  if (posix_spawn_file_actions_addopen(&fa, 2, "/root/work/b.txt", O_RDONLY | O_NOFOLLOW, 0) != 0) return 11;
  if (posix_spawn_file_actions_addopen(&fa, 3, "/root/work/c.txt", O_WRONLY | O_CREAT | O_EXCL, 0644) != 0) return 12;
  printf("follow\t%d\n", g_follow_calls);
  printf("nofollow\t%d\n", g_nofollow_calls);
  posix_spawn_file_actions_destroy(&fa);

  // dup2(fdB, fdA) followed by fchdir(fdA) must resolve relative exe against fdB
  char dir_a[PATH_MAX + 32], dir_b[PATH_MAX + 32];
  snprintf(dir_a, sizeof(dir_a), "%s/root/work", g_root);
  snprintf(dir_b, sizeof(dir_b), "%s/root/work/sub", g_root);
  int fda = open(dir_a, O_RDONLY | O_DIRECTORY);
  int fdb = open(dir_b, O_RDONLY | O_DIRECTORY);
  if (fda < 0 || fdb < 0) return 13;
  if (posix_spawn_file_actions_init(&fa) != 0) return 14;
  if (posix_spawn_file_actions_adddup2(&fa, fdb, fda) != 0) return 15;
  if (posix_spawn_file_actions_addfchdir_np(&fa, fda) != 0) return 16;
  printf("dup_fchdir\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);
  close(fda);
  close(fdb);

  // open(fd, dir) followed by fchdir(fd) must resolve against the opened path
  if (posix_spawn_file_actions_init(&fa) != 0) return 17;
  if (posix_spawn_file_actions_addopen(&fa, 10, "/root/work/sub", O_RDONLY | O_DIRECTORY, 0) != 0) return 18;
  if (posix_spawn_file_actions_addfchdir_np(&fa, 10) != 0) return 19;
  printf("open_fchdir\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  // Repeated relative open+fchdir pairs must resolve in linear time (no exponential replay)
  if (posix_spawn_file_actions_init(&fa) != 0) return 20;
  if (posix_spawn_file_actions_addchdir_np(&fa, "/root/work/sub") != 0) return 21;
  for (int k = 0; k < 30; k++) {
    if (posix_spawn_file_actions_addopen(&fa, 10, ".", O_RDONLY | O_DIRECTORY, 0) != 0) return 22;
    if (posix_spawn_file_actions_addfchdir_np(&fa, 10) != 0) return 23;
  }
  printf("repeat_fchdir\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  // Empty open path followed by fchdir must fail resolution cleanly without uninitialized reads
  if (posix_spawn_file_actions_init(&fa) != 0) return 24;
  if (posix_spawn_file_actions_addopen(&fa, 10, "", O_RDONLY, 0) != 0) return 25;
  if (posix_spawn_file_actions_addfchdir_np(&fa, 10) != 0) return 26;
  printf("empty_open_fchdir\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  // Non-canonical /proc and /dev fd alias spellings must be rejected (fallback to ./helper)
  if (posix_spawn_file_actions_init(&fa) != 0) return 27;
  if (posix_spawn_file_actions_addchdir_np(&fa, "/proc/self/./fd/4") != 0) return 28;
  printf("dot_proc_fd\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  if (posix_spawn_file_actions_init(&fa) != 0) return 29;
  if (posix_spawn_file_actions_addchdir_np(&fa, "/proc/1234/fd/4") != 0) return 30;
  printf("pid_proc_fd\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  // A later absolute CHDIR after a rejected proc-fd alias must restore directory resolution
  if (posix_spawn_file_actions_init(&fa) != 0) return 31;
  if (posix_spawn_file_actions_addchdir_np(&fa, "/proc/self/fd/4") != 0) return 32;
  if (posix_spawn_file_actions_addchdir_np(&fa, "/root/work/sub") != 0) return 33;
  printf("recover_abs\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  // Ordinary paths with >64 components must not be misclassified as descriptor aliases
  char deep[512];
  deep[0] = '\0';
  for (int k = 0; k < 70; k++) strcat(deep, "/a");
  if (posix_spawn_file_actions_init(&fa) != 0) return 34;
  if (posix_spawn_file_actions_addchdir_np(&fa, deep) != 0) return 35;
  printf("deep_dir\t%s\n", absolutize_spawn_path("./helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);

  // An open fd whose directory was removed must be treated as unknown (fallback to ../helper)
  char gone_dir[PATH_MAX + 32];
  snprintf(gone_dir, sizeof(gone_dir), "%s/root/work/gone", g_root);
  if (mkdir(gone_dir, 0755) != 0) return 36;
  int fd_gone = open(gone_dir, O_RDONLY | O_DIRECTORY);
  if (fd_gone < 0) return 37;
  if (rmdir(gone_dir) != 0) return 38;
  if (posix_spawn_file_actions_init(&fa) != 0) return 39;
  if (posix_spawn_file_actions_addfchdir_np(&fa, fd_gone) != 0) return 40;
  printf("deleted_fchdir\t%s\n", absolutize_spawn_path("../helper", &fa, abs_buf, sizeof(abs_buf)));
  posix_spawn_file_actions_destroy(&fa);
  close(fd_gone);
  return 0;
}
""")
        (p / "showcwd.c").write_text(SHOWCWD)
        cls.probe = p / "host_probe"
        cls.showcwd = p / "showcwd"
        cc = os.environ.get("CC", "cc")
        subprocess.run([cc, "-Wall", "-Wextra", "-Werror", "-Wno-nonnull-compare",
                        str(p / "host_probe.c"), "-o", str(cls.probe), "-ldl"], check=True)
        subprocess.run([cc, "-O1", str(p / "showcwd.c"), "-o", str(cls.showcwd)], check=True)

    def test_addchdir_and_addopen_rewrite_guest_paths_and_keep_relative_paths(self):
        with tempfile.TemporaryDirectory(dir="/tmp") as td:
            root = Path(td) / "root"
            target = root / "root/work/sub"
            target.mkdir(parents=True)
            out = subprocess.run([str(self.probe), str(root), str(self.showcwd)],
                                 capture_output=True, text=True, check=True, timeout=15)
            rows = dict(line.split("\t", 1) for line in out.stdout.splitlines() if "\t" in line)
            self.assertEqual(f"{target}/./helper", rows.get("resolved"))
            self.assertEqual("1", rows.get("follow"))
            self.assertEqual("2", rows.get("nofollow"))
            self.assertEqual(f"{target}/./helper", rows.get("dup_fchdir"))
            self.assertEqual(f"{target}/./helper", rows.get("open_fchdir"))
            self.assertTrue((rows.get("repeat_fchdir") or "").startswith(f"{target}/") and
                            (rows.get("repeat_fchdir") or "").endswith("/./helper"), rows.get("repeat_fchdir"))
            self.assertEqual("./helper", rows.get("empty_open_fchdir"))
            self.assertEqual("./helper", rows.get("dot_proc_fd"))
            self.assertEqual("./helper", rows.get("pid_proc_fd"))
            self.assertEqual(f"{target}/./helper", rows.get("recover_abs"))
            self.assertEqual(f"{root}" + "/a" * 70 + "/./helper", rows.get("deep_dir"))
            self.assertEqual("../helper", rows.get("deleted_fchdir"))
            self.assertEqual(str(target), (target / "out.txt").read_text().strip())


class NativeHookSpawnActionsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.cc, cls.prefix = runner()
        if cls.cc is None:
            raise unittest.SkipTest("no aarch64 compiler and runner")
        cls.tmp = tempfile.TemporaryDirectory(dir="/tmp")
        tmp = Path(cls.tmp.name)
        cls.hook = tmp / "hook.so"
        subprocess.run(["bash", str(HOOK_BUILD), str(cls.hook), cls.cc], check=True, capture_output=True)
        cls.root = tmp / "root"
        (cls.root / "bin").mkdir(parents=True)
        (cls.root / "root/work/sub").mkdir(parents=True)
        (cls.root / "opt/target").mkdir(parents=True)
        os.symlink("/opt/target", cls.root / "root/link")
        (cls.root / "opt/realfile").write_text("hi\n")
        os.symlink("/opt/realfile", cls.root / "root/filelink")
        cls.card = tmp / "card"
        (cls.card / "proj").mkdir(parents=True)
        (tmp / "showcwd.c").write_text(SHOWCWD)
        subprocess.run([cls.cc, "-static", "-O1", "-o", str(cls.root / "bin/showcwd"), str(tmp / "showcwd.c")], check=True)
        subprocess.run([cls.cc, "-static", "-O1", "-o", str(cls.root / "root/work/local_showcwd"), str(tmp / "showcwd.c")], check=True)
        (tmp / "probe.c").write_text(PROBE)
        cls.probe = tmp / "probe"
        subprocess.run([cls.cc, "-O1", "-o", str(cls.probe), str(tmp / "probe.c")], check=True)

        # Skip on qemu-user setups without binfmt_misc where a posix_spawn child cannot exec an aarch64 target.
        check_src = tmp / "can_spawn.c"
        check_src.write_text(
            "#include <spawn.h>\n#include <sys/wait.h>\nextern char **environ;\n"
            "int main(int c, char **v) { pid_t p; char *a[]={v[1],0}; int s=0;\n"
            "  return posix_spawn(&p, v[1], 0, 0, a, environ) || waitpid(p, &s, 0) != p || !WIFEXITED(s) || WEXITSTATUS(s); }\n"
        )
        subprocess.run([cls.cc, "-static", "-O1", "-o", str(tmp / "can_spawn"), str(check_src)], check=True)
        probe = subprocess.run(list(cls.prefix or []) + [str(tmp / "can_spawn"), str(cls.root / "bin/showcwd")],
                               capture_output=True, text=True, timeout=60)
        if probe.returncode != 0:
            cls.tmp.cleanup()
            raise unittest.SkipTest("this runner cannot exec an aarch64 program from a posix_spawn() child")

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_posix_spawn_file_actions_translate_guest_paths(self):
        hook_env = {
            "DDNATV_ROOT": str(self.root),
            "DDNATV_BINDS": f"{self.card}:/mnt/card",
            "LD_PRELOAD": str(self.hook),
        }
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin")}
        if self.prefix:
            cmd = list(self.prefix) + [arg for k, v in hook_env.items() for arg in ("-E", f"{k}={v}")]
        else:
            cmd = []
            env.update(hook_env)
        out = subprocess.run(cmd + [str(self.probe)], env=env, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, out.returncode, out.stdout + out.stderr)
        rows = {}
        for line in out.stdout.splitlines():
            parts = line.split("\t")
            if len(parts) == 3:
                rows[parts[0]] = (int(parts[1]), int(parts[2]))
        for name in ("abs", "chained", "link", "bind", "relexe"):
            self.assertEqual((0, 0), rows.get(name), f"{name}: {out.stdout}{out.stderr}")
        self.assertEqual(str(self.root / "root/work"), (self.root / "root/work/abs.txt").read_text().strip())
        self.assertEqual(str(self.root / "root/work/sub"), (self.root / "root/work/sub/chained.txt").read_text().strip())
        self.assertEqual(str(self.root / "opt/target"), (self.root / "opt/target/link.txt").read_text().strip())
        self.assertEqual(str(self.card / "proj"), (self.card / "proj/bind.txt").read_text().strip())
        self.assertEqual(str(self.root / "root/work"), (self.root / "root/work/relexe.txt").read_text().strip())
        # O_NOFOLLOW on a symlink must fail (ELOOP via posix_spawn or child exit 127 under qemu-user)
        nofollow_rc, nofollow_code = rows["nofollow"]
        self.assertTrue(nofollow_rc != 0 or nofollow_code == 127, rows["nofollow"])


if __name__ == "__main__":
    unittest.main()
