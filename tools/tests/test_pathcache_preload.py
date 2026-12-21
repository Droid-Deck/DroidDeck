import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"


def compiler():
    return shutil.which("cc") or shutil.which("gcc") or shutil.which("clang")


HARNESS_C = r"""
#define _GNU_SOURCE
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

/* Stubs required by pathcache.c when compiled standalone for unit testing. */
int dd_binfmt_runnable(const char *path, int mode) {
  (void)path;
  (void)mode;
  return 0;
}
int dd_writable_access(int dirfd, const char *path, int mode, int flags) {
  (void)dirfd;
  (void)path;
  (void)mode;
  (void)flags;
  return 0;
}

/* Override clock_gettime for deterministic TTL tests. */
static long long fake_now_ns = 10000000000LL;
#define clock_gettime fake_clock_gettime
static int fake_clock_gettime(clockid_t clk, struct timespec *ts) {
  (void)clk;
  ts->tv_sec = (time_t)(fake_now_ns / 1000000000LL);
  ts->tv_nsec = (long)(fake_now_ns % 1000000000LL);
  return 0;
}

#include "pathcache.c"
#undef clock_gettime

static int real_calls = 0;
static int fail_real = 0;

static char *fake_realpath(const char *path, char *out) {
  real_calls++;
  if (fail_real) {
    errno = ENOENT;
    return NULL;
  }
  snprintf(out, PATH_MAX, "/resolved%s", path);
  return out;
}

static int fake_access_calls = 0;
static int fake_access_rc = 0;
static int fake_check(const char *path, int mode, int flags) {
  (void)path;
  (void)mode;
  (void)flags;
  fake_access_calls++;
  if (fake_access_rc != 0) errno = ENOENT;
  return fake_access_rc;
}

static unsigned set_idx(unsigned h) {
  return (h ^ (h >> 16)) & (PATH_CACHE_SETS - 1);
}

int main(void) {
  /* Enable pathcache as if running inside steamrtarm64/steam. */
  program_invocation_short_name = "steam";
  program_invocation_name = "/opt/steamrtarm64/steam";
  unsetenv("DD_NO_PATH_CACHE");

  /* 1. Basic realpath hit/miss with both caller-supplied buffer and NULL allocation. */
  char buf[PATH_MAX];
  char *r1 = dd_cached_realpath("/a/b/c", buf, fake_realpath);
  assert(r1 == buf && strcmp(buf, "/resolved/a/b/c") == 0 && real_calls == 1);

  char *r2 = dd_cached_realpath("/a/b/c", NULL, fake_realpath);
  assert(r2 != NULL && strcmp(r2, "/resolved/a/b/c") == 0 && real_calls == 1);
  free(r2);

  /* 2. Oversized paths (>= PATH_CACHE_KEY_MAX) and relative paths bypass cache cleanly. */
  char long_path[PATH_CACHE_KEY_MAX + 32];
  long_path[0] = '/';
  memset(long_path + 1, 'x', PATH_CACHE_KEY_MAX + 10);
  long_path[PATH_CACHE_KEY_MAX + 11] = '\0';
  int before = real_calls;
  assert(dd_cached_realpath(long_path, buf, fake_realpath) == buf);
  assert(dd_cached_realpath(long_path, buf, fake_realpath) == buf);
  assert(real_calls == before + 2);
  assert(dd_cached_realpath("rel/path", buf, fake_realpath) == buf);
  assert(real_calls == before + 3);

  /* 3. TTL expiration refreshes in place without duplicating entries in the same set. */
  fake_now_ns += PATH_CACHE_TTL_NS + 1;
  assert(dd_cached_realpath("/a/b/c", buf, fake_realpath) == buf);
  assert(real_calls == before + 4);
  unsigned h_abc = 0;
  size_t len_abc = 0;
  assert(prepare_key("/a/b/c", KIND_REALPATH, 0, 0, &h_abc, &len_abc));
  struct entry *s = set_for(h_abc);
  int matches = 0;
  for (int i = 0; i < PATH_CACHE_WAYS; i++) {
    if (s[i].stamp != 0 && s[i].key_len == len_abc && memcmp(s[i].key, "/a/b/c", len_abc) == 0) matches++;
  }
  assert(matches == 1);

  /* 4. 4-way set eviction: find 5 distinct keys mapping to set 0, insert them with ascending timestamps,
        verify the oldest (k[0]) is evicted while k[1..4] hit without calling fake_realpath. */
  char keys[5][64];
  int found = 0;
  for (int n = 0; found < 5; n++) {
    char cand[64];
    snprintf(cand, sizeof cand, "/set-evict/path-%d", n);
    unsigned h = 0;
    size_t l = 0;
    assert(prepare_key(cand, KIND_REALPATH, 0, 0, &h, &l));
    if (set_idx(h) == 0) {
      strcpy(keys[found++], cand);
    }
  }
  real_calls = 0;
  for (int i = 0; i < 5; i++) {
    fake_now_ns += 1000;
    assert(dd_cached_realpath(keys[i], buf, fake_realpath) == buf);
  }
  assert(real_calls == 5);
  /* k[1..4] must hit */
  for (int i = 1; i < 5; i++) {
    assert(dd_cached_realpath(keys[i], buf, fake_realpath) == buf);
  }
  assert(real_calls == 5);
  /* k[0] was oldest and must have been evicted */
  assert(dd_cached_realpath(keys[0], buf, fake_realpath) == buf);
  assert(real_calls == 6);

  /* 5. cached_access caches positive checks by (path, mode, flags) and never caches failures. */
  fake_access_calls = 0;
  fake_access_rc = 0;
  assert(cached_access("/game/bin", R_OK, 0, fake_check) == 0);
  assert(cached_access("/game/bin", R_OK, 0, fake_check) == 0);
  assert(fake_access_calls == 1);
  assert(cached_access("/game/bin", X_OK, 0, fake_check) == 0);
  assert(cached_access("/game/bin", R_OK, AT_EACCESS, fake_check) == 0);
  assert(fake_access_calls == 3);

  fake_access_rc = -1;
  assert(cached_access("/game/missing", F_OK, 0, fake_check) == -1);
  assert(errno == ENOENT);
  assert(cached_access("/game/missing", F_OK, 0, fake_check) == -1);
  assert(fake_access_calls == 5);

  /* 6. after_fork clears the cache cleanly. */
  pid_t pid = fork();
  assert(pid >= 0);
  if (pid == 0) {
    real_calls = 0;
    assert(dd_cached_realpath(keys[4], buf, fake_realpath) == buf);
    _exit(real_calls == 1 ? 0 : 1);
  }
  int status = 0;
  assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);

  /* Clean up heap allocations for LeakSanitizer. */
  for (int i = 0; i < PATH_CACHE_SLOTS; i++) {
    free(table[i].value);
    table[i].value = NULL;
  }
  return 0;
}
"""


@unittest.skipUnless(compiler(), "needs a C compiler")
class PathcachePreloadTest(unittest.TestCase):
    def compile_and_run(self, extra_flags=(), allow_missing_sanitizer=False):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            harness = root / "harness.c"
            binary = root / "harness"
            harness.write_text(HARNESS_C)
            flags = ["-O2", "-Wall", "-Wextra", "-Werror", *extra_flags, "-I", str(PRELOAD),
                     str(harness), "-o", str(binary), "-pthread", "-ldl"]
            build = subprocess.run([compiler(), *flags], capture_output=True, text=True)
            if build.returncode != 0:
                if allow_missing_sanitizer:
                    self.skipTest(f"sanitizer build unavailable: {build.stderr.strip()}")
                self.fail(build.stderr)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=30)
            self.assertEqual(run.returncode, 0, run.stderr)

    def test_set_associative_cache_semantics(self):
        self.compile_and_run()

    def test_set_associative_cache_sanitizers(self):
        self.compile_and_run(
            extra_flags=("-fsanitize=address,undefined", "-fno-sanitize-recover=undefined"),
            allow_missing_sanitizer=True,
        )


if __name__ == "__main__":
    unittest.main()
