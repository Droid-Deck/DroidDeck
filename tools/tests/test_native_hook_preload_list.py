import os
from pathlib import Path
import subprocess
import tempfile
import unittest


ENV = Path(__file__).resolve().parents[1] / "nativeguest/hook/env.c"


class NativeHookPreloadListTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.tmp.cleanup)
        p = Path(cls.tmp.name)
        env = ENV.read_text()
        helpers = env[env.index("static int preload_has_entry("):env.index("// Filter the LSE")]
        (p / "probe.c").write_text("""
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
""" + helpers + """
int main(int argc, char **argv) {
    (void)argc;
    char *out = merge_preload_env(argv[1], argv[2]);
    if (!out) return 2;
    puts(out);
    free(out);
    return 0;
}
""")
        cls.probe = p / "probe"
        subprocess.run([os.environ.get("CC", "cc"), "-Wall", "-Wextra", "-Werror",
                        str(p / "probe.c"), "-o", str(cls.probe)], check=True)

    def merge(self, host, inherited):
        return subprocess.check_output([self.probe, host, inherited], text=True).strip()

    def test_nested_exec_keeps_the_same_multi_entry_chain(self):
        host = "/root/session.so:/root/hook.so"
        original = host + ":user.so"
        for _ in range(3):
            original = self.merge(host, original).removeprefix("LD_PRELOAD=")
        self.assertEqual(host + ":user.so", original)

    def test_partial_chain_keeps_host_order_and_exact_matches(self):
        self.assertEqual("LD_PRELOAD=/root/session.so:/root/hook.so:/root/hook.so.extra:custom.so",
                         self.merge("/root/session.so:/root/hook.so",
                                    "/root/hook.so.extra /root/session.so:custom.so"))

    def test_empty_custom_chain_keeps_only_the_host_chain(self):
        self.assertEqual("LD_PRELOAD=host.so", self.merge("host.so", ""))
