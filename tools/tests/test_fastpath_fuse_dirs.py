import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

def tmpfs_mountable():
    if shutil.which("unshare") is None:
        return False
    with tempfile.TemporaryDirectory() as probe:
        return subprocess.run(["unshare", "-Urm", "mount", "-t", "tmpfs", "tmpfs", probe], capture_output=True).returncode == 0


USERNS = tmpfs_mountable()

FASTPATH = Path(__file__).resolve().parents[1] / "proot/fastpath/fastpath.c"

PROGRAM = r"""
#include "fastpath.c"
#include <sys/mount.h>

static const char *race_from, *race_to;
static dev_t race_dev;
static ino_t race_ino;

static long trapped_nr = -1, unsupported_nr = -1;
static int no_path_mnt_id;
static int no_mnt_id;
static int card_is_fuse;
static const char *not_fuse;

static long host_sys(long nr, long a, long b, long c, long d, long e, long f) {
  if (nr == trapped_nr || (nr == unsupported_nr && a != -1)) return -ENOSYS;
  long r = syscall(nr, a, b, c, d, e, f);
  if (r == 0 && nr == SYS_statx) {
    struct statx *sx = (struct statx *)(uintptr_t)e;
    if (no_mnt_id || (no_path_mnt_id && !(c & AT_EMPTY_PATH))) sx->stx_mask &= ~STATX_MNT_ID;
  }
  if (r == 0 && nr == SYS_fstatfs && card_is_fuse) {
    char link[40], out[PATH_MAX];
    snprintf(link, sizeof link, "/proc/self/fd/%ld", a);
    long n = syscall(SYS_readlinkat, AT_FDCWD, link, out, sizeof out - 1);
    out[n > 0 ? n : 0] = 0;
    if (under(out, binds[0].host, strlen(binds[0].host)) && !(not_fuse && under(out, not_fuse, strlen(not_fuse))))
      ((struct statfs *)(uintptr_t)b)->f_type = 0x65735546;
  }
  struct stat fs;
  if (r >= 0 && nr == SYS_fcntl && b == F_DUPFD_CLOEXEC && c == DIR_FD_FLOOR && race_from
      && syscall(SYS_fstat, a, &fs) == 0 && fs.st_dev == race_dev && fs.st_ino == race_ino) {
    syscall(SYS_renameat, AT_FDCWD, race_from, AT_FDCWD, race_to);
    race_from = NULL;
  }
  return r < 0 ? -errno : r;
}

static void show(long r) {
  if (r == FP_SLOW) puts("SLOW");
  else if (r < 0) printf("E%ld\n", -r);
  else puts("ok");
}

static int held_under(const char *dir) {
  int n = 0;
  for (int fd = DIR_FD_FLOOR; fd < DIR_FD_FLOOR + 4 * DIRS; fd++) {
    char link[40], out[PATH_MAX];
    snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
    long len = syscall(SYS_readlinkat, AT_FDCWD, link, out, sizeof out - 1);
    if (len <= 0) continue;
    out[len] = 0;
    if (under(out, dir, strlen(dir))) n++;
  }
  return n;
}

static int high_fds(void) {
  int n = 0;
  for (int fd = DIR_FD_FLOOR; fd < DIR_FD_FLOOR + 4 * DIRS; fd++)
    if (fcntl(fd, F_GETFD) >= 0) n++;
  return n;
}

int main(int argc, char **argv) {
  static char hosts[MAX_BINDS][PATH_MAX], guests[MAX_BINDS][512];
  static int taken[DIRS];
  int ntaken = 0;
  fp_sys = host_sys;
  snprintf(root, sizeof root, "%s", argv[1]);
  rootlen = strlen(root);
  int i = 2;
  for (; i + 1 < argc && strcmp(argv[i], "--"); i += 2) {
    struct bind *bd = &binds[nbinds];
    bd->host = hosts[nbinds];
    bd->guest = guests[nbinds];
    snprintf(bd->host, PATH_MAX, "%s", argv[i]);
    snprintf(bd->guest, sizeof guests[0], "%s", argv[i + 1]);
    bd->hlen = strlen(bd->host);
    bd->glen = strlen(bd->guest);
    nbinds++;
  }
  pthread_once(&init_once, fp_init);
  fp_on = 1;
  for (i++; i < argc; i++) {
    const char *op = argv[i];
    if (!strcmp(op, "fuse")) {
      for (int b = 0; b < nbinds; b++) binds[b].fuse = 1;
      card_is_fuse = 1;
    } else if (!strcmp(op, "not-fuse")) {
      not_fuse = argv[++i];
    } else if (!strcmp(op, "held")) {
      printf("%d\n", held_under(argv[++i]));
    } else if (!strcmp(op, "mount-id-support")) {
      struct statx sx;
      long fd = syscall(SYS_openat, AT_FDCWD, argv[++i], O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0);
      if (fd < 0 || syscall(SYS_statx, fd, "", AT_EMPTY_PATH, STATX_MNT_ID, &sx) != 0) return 5;
      puts(sx.stx_mask & STATX_MNT_ID ? "present" : "absent");
    } else if (!strcmp(op, "touch")) {
      long fd = fp_open(AT_FDCWD, argv[++i], O_CREAT | O_WRONLY | O_CLOEXEC, 0644);
      if (fd >= 0) close((int)fd);
      show(fd);
    } else if (!strcmp(op, "stat")) {
      struct stat st;
      show(fp_stat(AT_FDCWD, argv[++i], AT_SYMLINK_NOFOLLOW, &st));
    } else if (!strcmp(op, "symlink")) {
      long r = fp_symlink("target", AT_FDCWD, argv[++i]);
      if (refused()) puts("REFUSED");
      else show(r);
    } else if (!strcmp(op, "trap-symlink")) {
      trapped_nr = SYS_symlinkat;
    } else if (!strcmp(op, "no-symlinks")) {
      unsupported_nr = SYS_symlinkat;
    } else if (!strcmp(op, "on")) {
      printf("%d\n", fp_ready());
    } else if (!strcmp(op, "no-folders")) {
      unsupported_nr = SYS_mkdirat;
    } else if (!strcmp(op, "no-path-mnt-id")) {
      no_path_mnt_id = 1;
    } else if (!strcmp(op, "no-mnt-id")) {
      no_mnt_id = 1;
    } else if (!strcmp(op, "busy-cache")) {
      pthread_mutex_lock(&dir_lock);
    } else if (!strcmp(op, "mkdir")) {
      long r = fp_mkdir(AT_FDCWD, argv[++i], 0755);
      if (refused()) puts("REFUSED");
      else show(r);
    } else if (!strcmp(op, "mv")) {
      show(fp_rename(AT_FDCWD, argv[i + 1], AT_FDCWD, argv[i + 2], 0));
      i += 2;
    } else if (!strcmp(op, "rm")) {
      show(fp_unlink(AT_FDCWD, argv[++i], 0));
    } else if (!strcmp(op, "host-mv")) {
      show(host_sys(SYS_renameat, AT_FDCWD, (long)argv[i + 1], AT_FDCWD, (long)argv[i + 2], 0, 0));
      i += 2;
    } else if (!strcmp(op, "race-mv")) {
      struct stat rs;
      race_from = argv[i + 1];
      race_to = argv[i + 2];
      i += 2;
      show(host_sys(SYS_newfstatat, AT_FDCWD, (long)race_from, (long)&rs, 0, 0, 0));
      race_dev = rs.st_dev;
      race_ino = rs.st_ino;
    } else if (!strcmp(op, "host-rmdir")) {
      show(host_sys(SYS_unlinkat, AT_FDCWD, (long)argv[++i], AT_REMOVEDIR, 0, 0, 0));
    } else if (!strcmp(op, "host-mkdir")) {
      show(host_sys(SYS_mkdirat, AT_FDCWD, (long)argv[++i], 0755, 0, 0, 0));
    } else if (!strcmp(op, "clobber")) {
      long null = host_sys(SYS_openat, AT_FDCWD, (long)"/dev/null", O_RDONLY, 0, 0, 0);
      for (int fd = DIR_FD_FLOOR; fd < DIR_FD_FLOOR + DIRS; fd++) host_sys(SYS_dup3, null, fd, 0, 0, 0, 0);
      host_sys(SYS_close, null, 0, 0, 0, 0, 0);
      puts("ok");
    } else if (!strcmp(op, "same-dir-takeover")) {
      const char *dir = argv[++i];
      struct near first, second;
      long fd = host_sys(SYS_openat, AT_FDCWD, (long)dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0, 0, 0);
      if (fd < 0 || dir_keep(dir, fd, &first) < 0 || first.slot < 0) return 2;
      int target = (int)first.fd;
      near_put(&first);
      fd = host_sys(SYS_openat, AT_FDCWD, (long)dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0, 0, 0);
      if (fd < 0 || host_sys(SYS_dup3, fd, target, O_CLOEXEC, 0, 0, 0) < 0) return 3;
      host_sys(SYS_close, fd, 0, 0, 0, 0, 0);
      fd = host_sys(SYS_openat, AT_FDCWD, (long)dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC, 0, 0, 0);
      if (fd < 0 || dir_keep(dir, fd, &second) < 0) return 4;
      puts(fcntl(target, F_GETFD) < 0 ? "closed" : "open");
      near_put(&second);
    } else if (!strcmp(op, "first-fd")) {
      char link[40], out[PATH_MAX];
      snprintf(link, sizeof link, "/proc/self/fd/%d", DIR_FD_FLOOR);
      long n = host_sys(SYS_readlinkat, AT_FDCWD, (long)link, (long)out, sizeof out - 1, 0, 0);
      out[n > 0 ? n : 0] = 0;
      puts(out);
    } else if (!strcmp(op, "fds")) {
      printf("%d\n", high_fds());
    } else if (!strcmp(op, "ttl")) {
      ttl_ns = atoll(argv[++i]) * 1000000LL;
    } else if (!strcmp(op, "sleep")) {
      usleep(atoi(argv[++i]) * 1000);
    } else if (!strcmp(op, "chmod")) {
      show(fp_chmod(AT_FDCWD, argv[i + 1], strtol(argv[i + 2], NULL, 8), 0));
      i += 2;
    } else if (!strcmp(op, "host-chmod")) {
      show(host_sys(SYS_fchmodat, AT_FDCWD, (long)argv[i + 1], strtol(argv[i + 2], NULL, 8), 0, 0, 0));
      i += 2;
    } else if (!strcmp(op, "host-mount")) {
      show(mount("tmpfs", argv[++i], "tmpfs", 0, NULL) == 0 ? 0 : -errno);
    } else if (!strcmp(op, "host-bind-ro")) {
      const char *dir = argv[++i];
      struct statfs vfs;
      unsigned long keep = 0;
      if (host_sys(SYS_statfs, (long)dir, (long)&vfs, 0, 0, 0, 0) == 0) {
        if (vfs.f_flags & ST_NOSUID) keep |= MS_NOSUID;
        if (vfs.f_flags & ST_NODEV) keep |= MS_NODEV;
        if (vfs.f_flags & ST_NOEXEC) keep |= MS_NOEXEC;
        if (vfs.f_flags & ST_NOATIME) keep |= MS_NOATIME;
        if (vfs.f_flags & ST_NODIRATIME) keep |= MS_NODIRATIME;
        if (vfs.f_flags & ST_RELATIME) keep |= MS_RELATIME;
      }
      int bound = mount(dir, dir, NULL, MS_BIND, NULL) == 0
                  && mount(NULL, dir, NULL, MS_BIND | MS_REMOUNT | MS_RDONLY | keep, NULL) == 0;
      show(bound ? 0 : -errno);
    } else if (!strcmp(op, "take-over")) {
      for (int fd = DIR_FD_FLOOR; fd < DIR_FD_FLOOR + DIRS; fd++) {
        char link[40], out[PATH_MAX];
        snprintf(link, sizeof link, "/proc/self/fd/%d", fd);
        long n = host_sys(SYS_readlinkat, AT_FDCWD, (long)link, (long)out, sizeof out - 1, 0, 0);
        if (n <= 0) continue;
        out[n] = 0;
        long mine = host_sys(SYS_openat, AT_FDCWD, (long)out, O_RDONLY | O_DIRECTORY, 0, 0, 0);
        host_sys(SYS_dup3, mine, fd, 0, 0, 0, 0);
        host_sys(SYS_close, mine, 0, 0, 0, 0, 0);
        taken[ntaken++] = fd;
      }
      puts("ok");
    } else if (!strcmp(op, "taken")) {
      int open_fds = 0;
      for (int t = 0; t < ntaken; t++)
        if (lseek(taken[t], 0, SEEK_CUR) == 0) open_fds++;
      printf("%d/%d\n", open_fds, ntaken);
    }
  }
  return 0;
}
"""


class FastPathFuseDirsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if shutil.which("gcc") is None:
            raise unittest.SkipTest("gcc is not available")
        cls.build = tempfile.TemporaryDirectory()
        source = Path(cls.build.name) / "fuse_dirs.c"
        source.write_text(PROGRAM)
        cls.program = Path(cls.build.name) / "fuse_dirs"
        subprocess.run(["gcc", "-O1", "-Wall", "-Wextra", "-Werror", "-Wno-format-truncation", "-pthread", "-iquote", str(FASTPATH.parent), "-o", str(cls.program), str(source), "-ldl"], check=True)
        probe = subprocess.run([str(cls.program), cls.build.name, "--", "mount-id-support", cls.build.name], capture_output=True, text=True, timeout=20, check=True).stdout.strip()
        if probe not in ("present", "absent"):
            raise RuntimeError(f"mount id probe failed: {probe!r}")
        cls.mount_ids = probe == "present"

    @classmethod
    def tearDownClass(cls):
        cls.build.cleanup()

    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        base = Path(self.temp.name)
        self.root = base / "root"
        (self.root / "mnt").mkdir(parents=True)
        self.card = base / "card"
        (self.card / "Games/steamapps/common/Game/Data").mkdir(parents=True)

    def need_cached_handles(self):
        if not self.mount_ids:
            self.skipTest("the kernel reports no mount id, so no folder handle is cached")

    def ask(self, *ops, wrap=(), binds=()):
        argv = [*wrap, str(self.program), str(self.root), str(self.card), "/mnt/card", *binds, "--", *ops]
        return subprocess.run(argv, capture_output=True, text=True, timeout=20, check=True).stdout.split()

    def test_files_deep_in_a_fuse_library_are_created_renamed_and_removed(self):
        self.need_cached_handles()
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "touch", f"{data}/a.tmp", "mv", f"{data}/a.tmp", f"{data}/a.idx",
                       "stat", f"{data}/a.idx", "stat", f"{data}/a.tmp", "rm", f"{data}/a.idx",
                       "stat", f"{data}/a.idx", "fds")
        self.assertEqual(["ok", "ok", "ok", "E2", "ok", "E2"], out[:-1])
        self.assertGreater(int(out[-1]), 0)
        self.assertEqual([], list((self.card / "Games/steamapps/common/Game/Data").iterdir()))

    def test_a_folder_renamed_behind_the_cache_is_not_reused(self):
        game = self.card / "Games/steamapps/common/Game"
        (game / "Data/keep").write_text("x")
        out = self.ask("fuse", "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "host-mv", str(game), str(game.parent / "Moved"),
                       "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "stat", "/mnt/card/Games/steamapps/common/Moved/Data/keep")
        self.assertEqual(["ok", "ok", "E2", "ok"], out)

    def test_a_folder_renamed_while_it_is_opened_is_not_used_under_its_old_name(self):
        self.need_cached_handles()
        game = self.card / "Games/steamapps/common/Game"
        (game / "Data/keep").write_text("x")
        out = self.ask("fuse", "race-mv", str(game / "Data"), str(game / "Moved"),
                       "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/new", "fds")
        self.assertEqual(["ok", "E2", "E2"], out[:3])
        self.assertEqual(["keep"], [p.name for p in (game / "Moved").iterdir()])
        self.assertLessEqual(int(out[-1]), 64)

    def test_a_folder_deleted_and_made_again_is_looked_up_fresh(self):
        data = self.card / "Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "touch", "/mnt/card/Games/steamapps/common/Game/Data/old",
                       "rm", "/mnt/card/Games/steamapps/common/Game/Data/old",
                       "host-rmdir", str(data), "host-mkdir", str(data),
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/new")
        self.assertEqual(["ok"] * 5, out)
        self.assertEqual(["new"], [p.name for p in data.iterdir()])

    def test_folders_deleted_and_made_again_many_times_keep_descriptors_bounded(self):
        data = self.card / "Games/steamapps/common/Game/Data"
        ops = ["fuse"]
        for _ in range(200):
            ops += ["touch", "/mnt/card/Games/steamapps/common/Game/Data/x",
                    "rm", "/mnt/card/Games/steamapps/common/Game/Data/x",
                    "host-rmdir", str(data), "host-mkdir", str(data)]
        out = self.ask(*ops, "fds")
        self.assertEqual(["ok"] * 800, out[:-1])
        self.assertLessEqual(int(out[-1]), 64)

    def test_descriptors_the_program_takes_over_are_left_alone(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "touch", f"{data}/a", "clobber", "touch", f"{data}/b",
                       "stat", f"{data}/a", "first-fd")
        self.assertEqual(["ok", "ok", "ok", "ok", "/dev/null"], out)
        self.assertEqual({"a", "b"}, {p.name for p in (self.card / "Games/steamapps/common/Game/Data").iterdir()})

    def test_a_folder_the_program_opened_itself_stays_open_when_the_cache_moves_on(self):
        self.need_cached_handles()
        data = self.card / "Games/steamapps/common/Game/Data"
        ops = ["fuse", "touch", "/mnt/card/Games/steamapps/common/Game/Data/a", "take-over"]
        for n in range(200):
            (data / f"d{n}").mkdir()
            ops += ["touch", f"/mnt/card/Games/steamapps/common/Game/Data/d{n}/x"]
        out = self.ask(*ops, "taken")
        self.assertEqual(["ok"] * 202, out[:-1])
        opened, total = map(int, out[-1].split("/"))
        self.assertGreater(total, 0)
        self.assertEqual(total, opened)
        self.assertEqual(200, len(list(data.glob("d*/x"))))

    @unittest.skipIf(os.geteuid() == 0, "root passes folder permissions")
    def test_a_parent_folder_closed_by_the_program_stops_cached_access_at_once(self):
        game = self.card / "Games/steamapps/common/Game"
        (game / "Data/keep").write_text("x")
        self.addCleanup(os.chmod, game, 0o755)
        out = self.ask("fuse", "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "chmod", "/mnt/card/Games/steamapps/common/Game", "000",
                       "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/new")
        self.assertEqual(["ok", "ok"], out[:2])
        self.assertNotIn("ok", out[2:])
        os.chmod(game, 0o755)
        self.assertEqual(["keep"], [p.name for p in (game / "Data").iterdir()])

    @unittest.skipIf(os.geteuid() == 0, "root passes folder permissions")
    def test_external_permission_change_stops_access_before_ttl_expires(self):
        game = self.card / "Games/steamapps/common/Game"
        (game / "Data/keep").write_text("x")
        self.addCleanup(os.chmod, game, 0o755)
        out = self.ask("fuse", "ttl", "60000", "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "host-chmod", str(game), "000",
                       "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/new",
                       "host-chmod", str(game), "755",
                       "stat", "/mnt/card/Games/steamapps/common/Game/Data/keep",
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/new")
        self.assertEqual(["ok", "ok", "E13", "E13", "ok", "ok", "ok"], out)
        self.assertEqual({"keep", "new"}, {p.name for p in (game / "Data").iterdir()})

    @unittest.skipUnless(USERNS, "mount namespaces are not available")
    def test_a_mount_placed_over_a_cached_folder_receives_later_writes(self):
        data = self.card / "Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "ttl", "60000", "touch", "/mnt/card/Games/steamapps/common/Game/Data/under",
                       "host-mount", str(data),
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/over",
                       "stat", "/mnt/card/Games/steamapps/common/Game/Data/under", wrap=("unshare", "-Urm"))
        self.assertEqual(["ok", "ok", "ok", "E2"], out)
        self.assertEqual(["under"], [p.name for p in data.iterdir()])

    @unittest.skipUnless(USERNS, "mount namespaces are not available")
    def test_a_read_only_bind_over_a_cached_folder_is_not_bypassed(self):
        data = self.card / "Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "ttl", "60000", "touch", "/mnt/card/Games/steamapps/common/Game/Data/before",
                       "host-bind-ro", str(data),
                       "touch", "/mnt/card/Games/steamapps/common/Game/Data/after", wrap=("unshare", "-Urm"))
        self.assertEqual(["ok", "ok", "E30"], out)
        self.assertEqual(["before"], [p.name for p in data.iterdir()])

    def test_a_bind_that_does_not_cover_the_path_does_not_stop_cached_lookups(self):
        self.need_cached_handles()
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "touch", f"{data}/a", "fds",
                       binds=(str(self.card.parent / "missing"), "/mnt/missing"))
        self.assertEqual("ok", out[0])
        self.assertGreater(int(out[1]), 0)

    def test_a_bind_that_failed_canonicalization_while_unrelated_does_not_block_its_own_cached_lookups(self):
        self.need_cached_handles()
        stale = self.card.parent / "stale"
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse",
                       "touch", f"{data}/a",
                       "host-mkdir", str(stale),
                       "touch", "/mnt/stale/b", "fds",
                       binds=(str(stale), "/mnt/stale"))
        self.assertEqual(["ok", "ok", "ok"], out[:3])
        self.assertGreater(int(out[3]), 1)

    def test_a_non_fuse_folder_behind_an_alias_bind_is_not_held_through_the_outer_bind(self):
        self.need_cached_handles()
        nested = self.card / "Games/steamapps/common/Game/Data"
        alias = self.card.parent / "alias"
        alias.symlink_to(nested)
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "not-fuse", str(nested),
                       "touch", f"{data}/a", "mv", f"{data}/a", f"{data}/b", "stat", f"{data}/b",
                       "touch", f"{data}/c", "held", str(nested), "held", str(self.card),
                       binds=(str(alias), "/mnt/alias"))
        self.assertEqual(["ok", "ok", "ok", "ok", "0"], out[:-1])
        self.assertGreater(int(out[-1]), 0)
        self.assertEqual(["b", "c"], sorted(p.name for p in nested.iterdir()))

    def test_a_call_the_filesystem_does_not_implement_leaves_the_fast_path_on(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "no-symlinks", "touch", f"{data}/a", "symlink", f"{data}/link", "on",
                       "stat", f"{data}/a", "symlink", f"{data}/link", "on", "touch", f"{data}/b")
        self.assertEqual(["ok", "REFUSED", "1", "ok", "REFUSED", "1", "ok"], out)
        self.assertEqual(["a", "b"], sorted(p.name for p in (self.card / "Games/steamapps/common/Game/Data").iterdir()))

    def test_repeated_unsupported_calls_close_the_folders_they_opened(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        ops = [op for n in range(40) for op in ("mkdir", f"{data}/new{n}")]
        out = self.ask("fuse", "no-folders", "busy-cache", *ops, "on", "fds")
        self.assertEqual(["REFUSED"] * 40 + ["1", "0"], out)

    def test_a_trapped_call_still_stops_the_fast_path_for_the_process(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "trap-symlink", "symlink", f"{data}/link", "on")
        self.assertEqual(["REFUSED", "0"], out)

    def test_a_symlink_is_made_where_the_filesystem_allows_it(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "symlink", f"{data}/link", "on")
        self.assertEqual(["ok", "1"], out)
        self.assertEqual("target", os.readlink(self.card / "Games/steamapps/common/Game/Data/link"))

    def test_same_directory_takeover_survives_slot_reuse(self):
        self.need_cached_handles()
        self.assertEqual(["open"], self.ask("fuse", "same-dir-takeover", str(self.card)))

    def test_cached_lookups_work_when_path_statx_omits_mount_id(self):
        self.need_cached_handles()
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "no-path-mnt-id", "touch", f"{data}/a", "mv", f"{data}/a", f"{data}/b",
                       "stat", f"{data}/b", "rm", f"{data}/b", "fds")
        self.assertEqual(["ok", "ok", "ok", "ok"], out[:-1])
        self.assertGreater(int(out[-1]), 0)

    def test_no_mount_id_falls_back_to_absolute_paths(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "no-mnt-id", "touch", f"{data}/a", "mv", f"{data}/a", f"{data}/b",
                       "stat", f"{data}/b", "rm", f"{data}/b", "fds")
        self.assertEqual(["ok", "ok", "ok", "ok", "0"], out)

    def test_disabling_the_cache_keeps_absolute_paths_and_opens_no_folders(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("fuse", "ttl", "0", "touch", f"{data}/a", "mv", f"{data}/a", f"{data}/b",
                       "stat", f"{data}/b", "rm", f"{data}/b", "fds")
        self.assertEqual(["ok", "ok", "ok", "ok", "0"], out)

    def test_other_filesystems_keep_absolute_paths_and_open_no_folders(self):
        data = "/mnt/card/Games/steamapps/common/Game/Data"
        out = self.ask("touch", f"{data}/a", "mv", f"{data}/a", f"{data}/b", "rm", f"{data}/b", "fds")
        self.assertEqual(["ok", "ok", "ok", "0"], out)


if __name__ == "__main__":
    unittest.main()
