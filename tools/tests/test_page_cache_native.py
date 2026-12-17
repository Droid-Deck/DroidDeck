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
            # Permission bits alone cannot force an unreadable subtree when tests run as root.
            fault = work / "unreadable.c"
            fault.write_text("""
#include <errno.h>
#include <fts.h>
#include <string.h>

FTSENT *__real_fts_read(FTS *tree);
FTSENT *__wrap_fts_read(FTS *tree) {
  FTSENT *entry = __real_fts_read(tree);
  if (entry && entry->fts_info == FTS_D && !strcmp(entry->fts_name, "unreadable")) {
    static FTSENT denied = { .fts_info = FTS_DNR, .fts_errno = EACCES };
    fts_set(tree, entry, FTS_SKIP);
    return &denied;
  }
  return entry;
}
""")
            subprocess.run(["cc", "-shared", "-fPIC", "-I", include, "-I", include / "linux",
                            NATIVE, fault, "-Wl,--wrap=fts_read", "-o", work / "libsdnative.so"], check=True)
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

class PageCacheNative {
    static final int FALLBACK = 0, COMPLETE = 1, PARTIAL = 2;
    static native int collect(byte[] root, long minimum, ArrayList<byte[]> results, java.util.function.BooleanSupplier active);
    static native int fadviseDontNeed(byte[] path);

    public static void main(String[] args) throws Exception {
        System.loadLibrary("sdnative");
        ArrayList<byte[]> paths = new ArrayList<>();
        if (collect(new byte[0], 4, paths, () -> true) != FALLBACK) throw new AssertionError("bad root");
        if (collect("alias".getBytes(), 4, paths, () -> true) != COMPLETE || paths.size() != 2) throw new AssertionError("complete");
        boolean raw = false;
        for (byte[] path : paths) {
            if (fadviseDontNeed(path) != 0) throw new AssertionError();
            raw |= path[path.length - 1] == -1;
        }
        if (!raw) throw new AssertionError();
        Files.createDirectory(Path.of("root/unreadable"));
        Files.writeString(Path.of("root/unreadable/hidden"), "12345");
        paths.clear();
        if (collect("alias".getBytes(), 4, paths, () -> true) != PARTIAL || paths.size() != 2)
            throw new AssertionError("a failed subtree must not discard readable siblings or count as a complete walk");
        paths.clear();
        if (collect("alias".getBytes(), 4, paths, () -> false) != PARTIAL || !paths.isEmpty()) throw new AssertionError("cancelled");
    }
}
""")
            subprocess.run(["javac", "-d", work, source], check=True)
            subprocess.run(["java", "-Djava.library.path=.", "com.droiddeck.launcher.session.PageCacheNative"],
                           cwd=work, check=True, timeout=10)
