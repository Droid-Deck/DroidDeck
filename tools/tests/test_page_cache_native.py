import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


class PageCacheNativeTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temp = tempfile.TemporaryDirectory()
        cls.root = Path(cls.temp.name)
        javac = shutil.which("javac")
        if not javac:
            raise unittest.SkipTest("javac headers unavailable")
        include = Path(javac).resolve().parents[1] / "include"
        source = Path("app/src/main/cpp/sdnative/sdnative.c").resolve()
        harness = cls.root / "harness.c"
        harness.write_text(
            '#include <stdio.h>\n'
            f'#include "{source}"\n'
            'static const char *get(JNIEnv *e, jstring s, jboolean *b) {\n'
            '    (void)e; (void)b; return (const char *)s;\n}\n'
            'static void release(JNIEnv *e, jstring s, const char *c) {\n'
            '    (void)e; (void)s; (void)c;\n}\n'
            'int main(int argc, char **argv) {\n'
            '    if (argc != 2) return 2;\n'
            '    struct JNINativeInterface_ table = {0};\n'
            '    table.GetStringUTFChars = get;\n'
            '    table.ReleaseStringUTFChars = release;\n'
            '    JNIEnv env = &table;\n'
            '    printf("%d", Java_com_droiddeck_launcher_session_PageCacheNative_fadviseDontNeed(\n'
            '        &env, NULL, (jstring)argv[1]));\n'
            '    return 0;\n}\n'
        )
        cls.binary = cls.root / "native-check"
        subprocess.run([
            "cc", "-D_GNU_SOURCE", "-std=c11", "-Wall", "-Wextra", "-Werror",
            f"-I{include}", f"-I{include / 'linux'}", str(harness), "-o", str(cls.binary),
        ], check=True, capture_output=True, text=True)

    @classmethod
    def tearDownClass(cls):
        cls.temp.cleanup()

    def advise(self, path):
        return int(subprocess.check_output([str(self.binary), str(path)], timeout=3))

    def test_regular_file_preserves_contents(self):
        path = self.root / "large"
        with path.open("wb") as handle:
            handle.write(b"payload")
            handle.truncate(8 << 20)
        self.assertEqual(0, self.advise(path))
        with path.open("rb") as handle:
            self.assertEqual(b"payload", handle.read(7))
        self.assertEqual(8 << 20, path.stat().st_size)

    def test_replacement_fifo_does_not_block(self):
        path = self.root / "fifo"
        os.mkfifo(path)
        self.assertNotEqual(0, self.advise(path))

    def test_rejects_small_file_directory_missing_and_relative_path(self):
        path = self.root / "small"
        path.write_text("small")
        for candidate in [path, self.root, self.root / "missing", "relative"]:
            with self.subTest(candidate=candidate):
                self.assertNotEqual(0, self.advise(candidate))
        self.assertEqual("small", path.read_text())

    def test_rejects_final_and_parent_symlink_replacements(self):
        outside = self.root / "outside"
        outside.mkdir()
        payload = outside / "payload"
        with payload.open("wb") as handle:
            handle.truncate(8 << 20)
        final = self.root / "final"
        final.symlink_to(payload)
        parent = self.root / "parent"
        parent.symlink_to(outside, target_is_directory=True)
        self.assertNotEqual(0, self.advise(final))
        self.assertNotEqual(0, self.advise(parent / "payload"))
        self.assertNotEqual(0, self.advise(str(outside) + "/../outside/payload"))
