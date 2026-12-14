from pathlib import Path
import re
import unittest

SOURCE = Path(__file__).resolve().parents[2] / "app/src/main/cpp/fakeinput_steam.cpp"


def code_only(text):
    """The source without its comments and string literals."""
    text = re.sub(r"/\*.*?\*/", " ", text, flags=re.S)
    text = re.sub(r"//[^\n]*", " ", text)
    return re.sub(r'"(?:\\.|[^"\\\n])*"', '""', text)


class FakeinputBionicTest(unittest.TestCase):
    # DroidDeck-Bionic preloads this library into its Wine processes (tools/bionic-runtime/build.sh). bionic
    # exports no __chk_fail: a library that names it there cannot be loaded, so no Wine program starts
    # ("cannot locate symbol "__chk_fail"").
    def test_glibcs_fortify_failure_is_named_only_off_bionic(self):
        code = code_only(SOURCE.read_text())
        guarded = re.compile(r"#if defined\(__BIONIC__\)\n(?P<bionic>.*?)#else\n(?P<glibc>.*?)#endif\n", re.S)
        blocks = [m for m in guarded.finditer(code) if "__chk_fail" in m.group("glibc")]
        self.assertTrue(blocks, "the glibc-only __chk_fail is behind #if defined(__BIONIC__) ... #else")
        for block in blocks:
            self.assertNotIn("__chk_fail", block.group("bionic"))
        self.assertNotIn("__chk_fail", guarded.sub("", code))


if __name__ == "__main__":
    unittest.main()
