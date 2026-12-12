from pathlib import Path
import os
import shutil
import subprocess
import sys
import tempfile
import unittest


NATIVE = Path(__file__).resolve().parents[2] / "app/src/main/cpp/sdnative/sdnative.c"


@unittest.skipUnless(sys.platform.startswith("linux") and shutil.which("javac") and shutil.which("cc"), "needs Linux, JDK and cc")
class PageCacheNativeTest(unittest.TestCase):
    def test_raw_paths_and_linked_root(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            include = Path(shutil.which("javac")).resolve().parents[1] / "include"
            subprocess.run(["cc", "-shared", "-fPIC", "-I", include, "-I", include / "linux",
                            NATIVE, "-o", work / "libsdnative.so"], check=True)
            root = work / "root"
            sub = root / "nested"
            sub.mkdir(parents=True)
            (work / "alias").symlink_to(root)
            (root / "loop").symlink_to(root)
            (root / "small").write_bytes(b"123")
            (root / "large").write_bytes(b"1234")
            (sub / "link").symlink_to(root / "large")
            with open(os.fsencode(sub) + b"/bad\xff", "wb") as f:
                f.write(b"12345")
            source = work / "PageCacheNative.java"
            source.write_text("""
package com.droiddeck.launcher.session;
import java.util.ArrayList;

class PageCacheNative {
    static native boolean collect(byte[] root, long minimum, ArrayList<byte[]> results, java.util.function.BooleanSupplier active);
    static native int fadviseDontNeed(byte[] path);

    public static void main(String[] args) {
        System.loadLibrary("sdnative");
        ArrayList<byte[]> paths = new ArrayList<>();
        if (!collect("alias".getBytes(), 4, paths, () -> false) || !paths.isEmpty()) throw new AssertionError();
        if (!collect("alias".getBytes(), 4, paths, () -> true) || paths.size() != 2) throw new AssertionError();
        boolean raw = false;
        for (byte[] path : paths) {
            if (fadviseDontNeed(path) != 0) throw new AssertionError();
            raw |= path[path.length - 1] == -1;
        }
        if (!raw) throw new AssertionError();
    }
}
""")
            subprocess.run(["javac", "-d", work, source], check=True)
            subprocess.run(["java", "-Djava.library.path=.", "com.droiddeck.launcher.session.PageCacheNative"],
                           cwd=work, check=True, timeout=10)
