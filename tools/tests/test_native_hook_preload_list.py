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
    char *out = merge_preload_env(argv[1], argc > 3 && argv[3][0] ? argv[3] : NULL, argv[2]);
    if (!out) return 2;
    puts(out);
    free(out);
    return 0;
}
""")
        cls.probe = p / "probe"
        subprocess.run([os.environ.get("CC", "cc"), "-Wall", "-Wextra", "-Werror",
                        str(p / "probe.c"), "-o", str(cls.probe)], check=True)

    def merge(self, host, inherited, hook=""):
        return subprocess.check_output([self.probe, host, inherited, hook], text=True).strip()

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

    def test_blank_custom_chain_keeps_the_hook_after_the_host_chain(self):
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/fake.so:/r/hook.so",
                         self.merge("/r/session.so:/r/fake.so", "", "/r/hook.so"))

    def test_custom_chain_without_the_hook_keeps_the_hook_before_its_entries(self):
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/hook.so:/r/user.so",
                         self.merge("/r/session.so", "/r/user.so", "/r/hook.so"))

    def test_hook_with_no_host_chain_starts_the_list(self):
        self.assertEqual("LD_PRELOAD=/r/hook.so:user.so", self.merge("", "user.so", "/r/hook.so"))

    def test_chain_that_has_the_hook_keeps_its_order(self):
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/overlay.so:/r/hook.so",
                         self.merge("/r/session.so", "/r/overlay.so /r/hook.so", "/r/hook.so"))
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/hook.so:/r/overlay.so",
                         self.merge("/r/session.so:/r/hook.so", "/r/overlay.so", "/r/hook.so"))
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/hook.so:/r/overlay.so",
                         self.merge("/r/session.so", "/r/session.so:/r/hook.so:/r/overlay.so", "/r/hook.so"))

    def test_session_libraries_named_twice_stay_ahead_of_the_hook(self):
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/fake.so:/r/hook.so:/r/user.so",
                         self.merge("/r/session.so:/r/fake.so", "/r/session.so:/r/fake.so:/r/user.so", "/r/hook.so"))

    def test_similar_names_are_not_taken_for_the_hook(self):
        self.assertEqual("LD_PRELOAD=/r/session.so:/r/hook.so:/r/hook.so.extra",
                         self.merge("/r/session.so", "/r/hook.so.extra", "/r/hook.so"))
