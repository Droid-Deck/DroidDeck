import os
from pathlib import Path
import subprocess
import tempfile
import unittest

from tools.tests.test_usr2_preload import runner

HOOK_BUILD = Path(__file__).resolve().parents[1] / "nativeguest/build.sh"

# Like bash: its own setenv and getenv, and once setenv has run before main, getenv ignores the environment.
PROGRAM = r"""
#include <string.h>

extern char **environ;
static int own_table;

int setenv(const char *name, const char *value, int overwrite) {
  (void)name, (void)value, (void)overwrite;
  own_table = 1;
  return 0;
}

char *getenv(const char *name) {
  size_t n = strlen(name);
  for (char **e = environ; !own_table && *e; e++)
    if (!strncmp(*e, name, n) && (*e)[n] == '=') return *e + n + 1;
  return 0;
}

int main(void) { return 0; }
"""

# A library the program loads ahead of the hook, so its constructor runs after the hook's.
LATER = r"""
#include <stdio.h>
#include <stdlib.h>

__attribute__((constructor)) static void later(void) {
  const char *snapshots = getenv("DD_SNAPSHOTS"), *certificates = getenv("SSL_CERT_FILE");
  printf("%s\n%s\n", snapshots ? snapshots : "(unset)", certificates ? certificates : "(unset)");
}
"""


class NativeHookProgramSetenvTest(unittest.TestCase):
    def test_libraries_after_the_hook_still_read_the_environment(self):
        cc, prefix = runner()
        if cc is None:
            self.skipTest("no aarch64 compiler and runner")
        with tempfile.TemporaryDirectory(dir="/tmp") as name:
            tmp = Path(name)
            hook = tmp / "hook.so"
            subprocess.run(["bash", str(HOOK_BUILD), str(hook), cc], check=True, capture_output=True)
            (tmp / "program.c").write_text(PROGRAM)
            subprocess.run([cc, "-O1", "-rdynamic", "-o", str(tmp / "program"), str(tmp / "program.c")], check=True)
            (tmp / "later.c").write_text(LATER)
            subprocess.run([cc, "-shared", "-fPIC", "-O1", "-o", str(tmp / "later.so"), str(tmp / "later.c")], check=True)

            # the variables a session's first program is started without
            env = {"PATH": os.environ["PATH"]}
            guest = {"DDNATV_ROOT": str(tmp), "DD_SNAPSHOTS": "1", "LD_PRELOAD": f"{tmp / 'later.so'}:{hook}"}
            if prefix:
                cmd = list(prefix) + [arg for key, value in guest.items() for arg in ("-E", f"{key}={value}")]
            else:
                cmd = []
                env.update(guest)
            out = subprocess.run(cmd + [str(tmp / "program")], env=env, capture_output=True, text=True, timeout=120,
                                 check=True)
            self.assertEqual(["1", f"{tmp}/etc/ssl/certs/ca-certificates.crt"], out.stdout.splitlines())


if __name__ == "__main__":
    unittest.main()
