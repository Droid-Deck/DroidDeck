from pathlib import Path
import subprocess
import tempfile
import unittest

HEADER_DIR = Path(__file__).resolve().parents[1] / "nativeguest"
PROBE = """
#include <assert.h>
#include <string.h>
#include "root_alias.h"
int main(void) {
    const char *real = "/data/data/com.example/files/linuxfs";
    const char *lexical = "/data/user/0/com.example/files/linuxfs";
    const char *shell = ddnatv_root_alias_suffix(
        "/data/user/0/com.example/files/linuxfs/usr/bin/bash", real);
    assert(shell && strcmp(shell, "/usr/bin/bash") == 0);
    shell = ddnatv_root_alias_suffix("/data/data/com.example/files/linuxfs/usr/bin/bash", lexical);
    assert(shell && strcmp(shell, "/usr/bin/bash") == 0);
    const char *same_dir = ddnatv_root_alias_suffix(lexical, real);
    assert(same_dir && *same_dir == 0);
    assert(!ddnatv_root_alias_suffix("/data/user/10/com.example/files/linuxfs/usr/bin/bash", real));
    assert(!ddnatv_root_alias_suffix("/data/user/0/com.other/files/linuxfs/usr/bin/bash", real));
    assert(!ddnatv_root_alias_suffix("/data/user/0/com.example/files/linuxfs2/usr/bin/bash", real));
    assert(!ddnatv_root_alias_suffix("/data/user/0/com.example/files/linuxfs/../other", real));
    assert(!ddnatv_root_alias_suffix("/usr/bin/bash", real));
    assert(!ddnatv_root_alias_suffix("/data/user/0/com.example/files/linuxfs/usr/bin/bash", "/data/data/"));
}
"""


class NativeRootAliasTest(unittest.TestCase):
    def test_only_the_same_primary_user_root_is_aliased(self):
        with tempfile.TemporaryDirectory() as tmp:
            exe = Path(tmp) / "probe"
            subprocess.run(
                ["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-I", str(HEADER_DIR),
                 "-x", "c", "-o", str(exe), "-"],
                input=PROBE, text=True, check=True,
            )
            subprocess.run([str(exe)], check=True)
