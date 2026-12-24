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
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fts.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

FILE *__real_fopen(const char *, const char *);
FILE *__wrap_fopen(const char *path, const char *mode) {
  if (!strcmp(path, "/proc/sys/fs/inotify/max_user_watches")) {
    if (!access("test-limit", F_OK)) return __real_fopen("test-limit", mode);
    if (!access("deny-limit", F_OK)) { errno = EACCES; return NULL; }
  }
  return __real_fopen(path, mode);
}

struct dirent *__real_readdir(DIR *);
struct dirent *__wrap_readdir(DIR *dir) {
  struct dirent *entry = __real_readdir(dir);
  if (entry && !strcmp(entry->d_name, "ioerror")) { errno = EIO; return NULL; }
  if (entry && !strcmp(entry->d_name, "disappeared")) unlinkat(dirfd(dir), entry->d_name, 0);
  if (entry && !strncmp(entry->d_name, "unknown", 7)) entry->d_type = DT_UNKNOWN;
  return entry;
}

int __real_openat(int, const char *, int, ...);
int __wrap_openat(int fd, const char *name, int flags, ...) {
  if (!strcmp(name, "unreadable")) { errno = EACCES; return -1; }
  if (!strcmp(name, "exhausted")) { errno = EMFILE; return -1; }
  if (!strcmp(name, "swapped")) {
    if (unlinkat(fd, name, AT_REMOVEDIR) || symlinkat("../outside", fd, name)) _exit(91);
  }
  return __real_openat(fd, name, flags);
}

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
                            NATIVE, fault, "-Wl,--wrap=fts_read,--wrap=openat,--wrap=readdir,--wrap=fopen",
                            "-o", work / "libsdnative.so"], check=True)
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
            wide = work / "wide"
            wide.mkdir()
            for i in range(1100):
                (wide / str(i)).write_bytes(b"1234")
            source = work / "PageCacheNative.java"
            source.write_text("""
package com.droiddeck.launcher.session;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;

class PageCacheNative {
    static final int FALLBACK = 0, COMPLETE = 1, PARTIAL = 2;
    static native int collect(byte[] root, long minimum, ArrayList<byte[]> results, java.util.function.BooleanSupplier active, int[] watch, boolean paced);
    static native boolean unchanged(int[] watch, byte[] root, long minimum);
    static native void closeWatch(int fd);
    static int collect(byte[] root, long minimum, ArrayList<byte[]> results, java.util.function.BooleanSupplier active) {
        return collect(root, minimum, results, active, null);
    }
    static int collect(byte[] root, long minimum, ArrayList<byte[]> results, java.util.function.BooleanSupplier active, int[] watch) {
        return collect(root, minimum, results, active, watch, false);
    }
    static native int fadviseDontNeed(byte[] path, long minimum);

    static void expect(String root, int status, String... expected) {
        ArrayList<byte[]> paths = new ArrayList<>();
        int actual = collect(root.getBytes(), 4, paths, () -> true);
        Set<String> found = new HashSet<>();
        for (byte[] p : paths) found.add(new String(p));
        if (actual != status || paths.size() != expected.length || !found.equals(Set.of(expected)))
            throw new AssertionError(root + " status " + actual + " paths " + found);
    }

    static long openCount() throws Exception {
        try (var files = Files.list(Path.of("/proc/self/fd"))) { return files.count(); }
    }

    static boolean canWatch(Path... paths) {
        try (var limit = Files.newBufferedReader(Path.of("/proc/sys/fs/inotify/max_user_watches"));
             var watcher = Path.of(".").getFileSystem().newWatchService()) {
            int quota = Integer.parseInt(limit.readLine());
            if (quota / 8 < paths.length) return false;
            for (var path : paths) path.register(watcher, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
            return true;
        } catch (java.io.IOException | NumberFormatException | UnsupportedOperationException e) {
            return false;
        }
    }

    static void testWatch() throws Exception {
        Files.createFile(Path.of("deny-limit"));
        Path capped = Files.createDirectory(Path.of("capped"));
        int[] limited = {-1, 0, 0};
        if (collect("capped".getBytes(), 4, new ArrayList<>(), () -> true, limited) != COMPLETE || limited[0] >= 0)
            throw new AssertionError("blocked sysctl must disable watches");
        Files.delete(Path.of("deny-limit"));
        Files.writeString(Path.of("test-limit"), "32");
        for (int i = 0; i < 4; i++) Files.createDirectory(capped.resolve("d" + i));
        Files.writeString(capped.resolve("large"), "1234");
        var full = new ArrayList<byte[]>();
        if (collect("capped".getBytes(), 4, full, () -> true, limited) != COMPLETE || limited[0] >= 0 || full.size() != 1)
            throw new AssertionError("watch budget must fall back to a full list");
        Files.delete(Path.of("test-limit"));
        Path apps = Files.createDirectories(Path.of("card/steamapps"));
        Path dir = Files.createDirectories(apps.resolve("common/game"));
        Path small = Files.writeString(dir.resolve("small"), "1");
        Path manifest = apps.resolve("appmanifest.acf");
        byte[] card = "card".getBytes();
        for (String change : new String[]{"grow", "new", "rename", "inPlace", "manifest", "remove", "moveRoot"}) {
            int[] watch = {-1, 0, 0};
            if (collect(card, 4, new ArrayList<>(), () -> true, watch) != COMPLETE)
                throw new AssertionError("incomplete walk");
            if (watch[0] < 0) {
                if (canWatch(Path.of("card"), apps, dir.getParent(), dir))
                    throw new AssertionError("incomplete watch on a capable host");
                System.out.println("Skipping watch scenarios: no inotify coverage on this host");
                return;
            }
            try {
                if (!unchanged(watch, card, 4)) throw new AssertionError("idle " + change);
                Files.writeString(manifest, "a");
                Files.move(manifest, apps.resolve("temp"));
                Files.delete(apps.resolve("temp"));
                if (!unchanged(watch, card, 4)) throw new AssertionError("small manifest");
                Files.move(Files.writeString(apps.resolve("temp"), "a"), manifest);
                if (!unchanged(watch, card, 4)) throw new AssertionError("atomic manifest");
                switch (change) {
                    case "grow" -> Files.writeString(small, "1234");
                    case "new" -> Files.writeString(dir.resolve("extra"), "1234");
                    case "rename" -> Files.move(dir.resolve("extra"), dir.resolve("other"));
                    case "inPlace" -> Files.writeString(manifest, "ab");
                    case "manifest" -> Files.move(Files.writeString(apps.resolve("temp"), "1234"),
                            manifest, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    case "remove" -> Files.delete(small);
                    case "moveRoot" -> Files.move(Path.of("card"), Path.of("old"));
                }
                if (unchanged(watch, card, 4)) throw new AssertionError(change);
            } finally {
                closeWatch(watch[0]);
                Files.deleteIfExists(manifest);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        System.loadLibrary("sdnative");
        ArrayList<byte[]> paths = new ArrayList<>();
        if (collect(new byte[0], 4, paths, () -> true) != FALLBACK) throw new AssertionError("bad root");
        if (collect("alias".getBytes(), 4, paths, () -> true) != COMPLETE || paths.size() != 2) throw new AssertionError("complete");
        boolean raw = false;
        for (byte[] path : paths) {
            if (fadviseDontNeed(path, 4) != 0) throw new AssertionError();
            raw |= path[path.length - 1] == -1;
        }
        if (!raw) throw new AssertionError();
        Path target = Path.of("root/large");
        byte[] retained = "alias/large".getBytes();
        Files.delete(target);
        if (fadviseDontNeed(retained, 4) == 0) throw new AssertionError("missing file");
        Files.writeString(target, "123");
        long beforeAdvice = openCount();
        if (fadviseDontNeed(retained, 4) == 0) throw new AssertionError("smaller replacement");
        Files.delete(target);
        Files.createDirectory(target);
        if (fadviseDontNeed(retained, 4) == 0) throw new AssertionError("directory replacement");
        Files.delete(target);
        Files.writeString(target, "1234");
        if (fadviseDontNeed(retained, 4) != 0) throw new AssertionError("recovered file at threshold");
        if (openCount() != beforeAdvice) throw new AssertionError("advice descriptor leak");
        Files.createDirectory(Path.of("root/unreadable"));
        Files.writeString(Path.of("root/unreadable/hidden"), "12345");
        paths.clear();
        if (collect("alias".getBytes(), 4, paths, () -> true) != PARTIAL || paths.size() != 2)
            throw new AssertionError("a failed subtree must not discard readable siblings or count as a complete walk");
        paths.clear();
        if (collect("alias".getBytes(), 4, paths, () -> false) != PARTIAL || !paths.isEmpty()) throw new AssertionError("cancelled");

        Files.createDirectories(Path.of("outside"));
        Files.writeString(Path.of("outside/hidden"), "1234");
        Files.createDirectories(Path.of("tree/swapped"));
        Files.createDirectories(Path.of("tree/unknownDir"));
        Files.writeString(Path.of("tree/unknownDir/unknownFile"), "1234");
        Files.createSymbolicLink(Path.of("tree/unknownLink"), Path.of("../outside"));
        expect("tree", PARTIAL, "tree/unknownDir/unknownFile");
        if (!Files.isSymbolicLink(Path.of("tree/swapped"))) throw new AssertionError("openat not exercised");
        expect("tree/", COMPLETE, "tree/unknownDir/unknownFile");

        Files.createDirectories(Path.of("faults/dir"));
        Files.writeString(Path.of("faults/dir/ioerror"), "1234");
        Files.writeString(Path.of("faults/sibling"), "1234");
        expect("faults", PARTIAL, "faults/sibling");
        Files.delete(Path.of("faults/dir/ioerror"));
        Files.writeString(Path.of("faults/disappeared"), "1234");
        expect("faults", PARTIAL, "faults/sibling");

        Files.createDirectories(Path.of("fallback/exhausted"));
        Files.writeString(Path.of("fallback/before"), "1234");
        Files.writeString(Path.of("fallback/exhausted/after"), "1234");
        expect("fallback", COMPLETE, "fallback/before", "fallback/exhausted/after");
        Path deep = Path.of("deep/" + "sub/".repeat(48));
        Files.createDirectories(deep);
        Files.writeString(deep.resolve("leaf"), "1234");
        Files.writeString(Path.of("deep/first"), "1234");
        expect("deep", COMPLETE, "deep/first", deep.resolve("leaf").toString());
        Files.createDirectory(Path.of("deep/unreadable"));
        expect("deep", PARTIAL, "deep/first", deep.resolve("leaf").toString());

        long fds = openCount();
        Files.writeString(Path.of("test-limit"), "0");
        int[] disabled = {-1, 0, 0};
        var unmonitored = new ArrayList<byte[]>();
        if (collect("outside".getBytes(), 4, unmonitored, () -> true, disabled) != COMPLETE ||
                disabled[0] >= 0 || unmonitored.size() != 1) throw new AssertionError("zero watch budget");
        Files.delete(Path.of("test-limit"));
        testWatch();
        Files.writeString(Path.of("faults/disappeared"), "1234");
        for (String rootName : new String[]{"deep", "fallback", "faults"}) {
            int[] watch = {-1, 0, 0};
            collect(rootName.getBytes(), 4, new ArrayList<>(), () -> true, watch);
            if (watch[0] >= 0) throw new AssertionError("partial or fallback watch " + rootName);
        }
        for (int i = 0; i < 4; i++) {
            paths.clear();
            int[] calls = {0};
            if (collect("wide".getBytes(), 4, paths, () -> ++calls[0] == 1) != PARTIAL ||
                    calls[0] != 2 || paths.isEmpty() || paths.size() >= 1100) throw new AssertionError("mid-walk cancel");
            expect("fallback", COMPLETE, "fallback/before", "fallback/exhausted/after");
        }
        paths.clear();
        int[] asked = {0};
        if (collect("wide".getBytes(), 4, paths, () -> ++asked[0] > 0, null, true) != COMPLETE ||
                paths.size() != 1100 || asked[0] < 1100) throw new AssertionError("paced walk asked " + asked[0] + " times");
        paths.clear();
        asked[0] = 0;
        if (collect("wide".getBytes(), 4, paths, () -> ++asked[0] < 10, null, true) != PARTIAL ||
                asked[0] != 10 || paths.size() >= 10) throw new AssertionError("paced cancel after " + paths.size());
        paths.clear();
        asked[0] = 0;
        if (collect("fallback".getBytes(), 4, paths, () -> ++asked[0] > 0, null, true) != COMPLETE ||
                paths.size() != 2 || asked[0] < 6) throw new AssertionError("paced fallback asked " + asked[0] + " times");
        if (openCount() != fds) throw new AssertionError("descriptor leak");
    }
}
""")
            subprocess.run(["javac", "-d", work, source], check=True)
            subprocess.run(["java", "-Xcheck:jni", "-Djava.library.path=.", "com.droiddeck.launcher.session.PageCacheNative"],
                           cwd=work, check=True, timeout=10)

    def test_thread_signals_ignore_signal_across_exec(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            include = Path(shutil.which("javac")).resolve().parents[1] / "include"
            subprocess.run(["cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
                            "-I", include, "-I", include / "linux",
                            NATIVE, "-o", work / "libsdnative.so"], check=True)
            source = work / "ThreadSignals.java"
            source.write_text("""
package com.droiddeck.launcher.session;

class ThreadSignals {
    static native int ignoreSignal(int signal);

    public static void main(String[] args) throws Exception {
        System.loadLibrary("sdnative");
        if (ignoreSignal(0) == 0 || ignoreSignal(9) == 0 || ignoreSignal(65) == 0)
            throw new AssertionError("invalid signal accepted");
        int rc = ignoreSignal(36);
        if (rc != 0) throw new AssertionError("ignoreSignal(36) failed: " + rc);
        Process child = new ProcessBuilder(
            "python3", "-c",
            "import signal; assert signal.getsignal(36) == signal.SIG_IGN, signal.getsignal(36)"
        ).inheritIO().start();
        if (child.waitFor() != 0) throw new AssertionError("SIG_IGN not inherited across exec");
    }
}
""")
            subprocess.run(["javac", "-d", work, source], check=True)
            subprocess.run(["java", "-Xcheck:jni", "-Djava.library.path=.", "com.droiddeck.launcher.session.ThreadSignals"],
                           cwd=work, check=True, timeout=10)

    @unittest.skipUnless(hasattr(os, "sched_getaffinity") and len(os.sched_getaffinity(0)) >= 3, "needs three cores")
    def test_a_worker_keeps_cores_that_are_parked_when_it_is_handed_a_program(self):
        source = NATIVE.read_text()
        start = source.index("#define MAX_AFFINITY_BYTES")
        code = source[start:source.index("JNIEXPORT", start)]
        cores = sorted(os.sched_getaffinity(0))[:3]
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            (work / "parked.c").write_text("""
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
""" + code + """
int main(int argc, char **argv) {
    unsigned char cpus[MAX_AFFINITY_BYTES] = {0};
    int awake = atoi(argv[1]);
    cpus[awake / 8] = 1u << (awake % 8);
    add_parked_cpus(argc > 2 ? getpid() : 0, cpus, sizeof cpus);
    for (int cpu = 0; cpu < MAX_AFFINITY_BYTES * 8; cpu++) if (cpus[cpu / 8] >> (cpu % 8) & 1) printf("%d ", cpu);
    return 0;
}
""")
            online = work / "online"
            subprocess.run(["cc", "-Wall", "-Wextra", "-Werror", f'-DCPUS_ONLINE="{online}"',
                            work / "parked.c", "-o", work / "parked"], check=True)

            def ask(allowed, on, *pid):
                online.write_text(",".join(map(str, on)) + "\n")
                return [int(cpu) for cpu in subprocess.run(
                    [work / "parked", str(cores[0]), *pid], check=True, capture_output=True, text=True,
                    preexec_fn=lambda: os.sched_setaffinity(0, allowed)).stdout.split()]

            self.assertEqual(ask(cores, cores), cores)
            self.assertEqual(ask(cores, cores, "pid"), cores)
            self.assertEqual(ask(cores[:2], cores), cores[:2])
            self.assertEqual(ask(cores, cores[:2]), cores[:2])
            online.unlink()
            self.assertEqual(ask(cores, []), cores[:1])

    def test_thread_signals_affinity_propagates_from_peer_across_exec(self):
        with tempfile.TemporaryDirectory() as temp:
            work = Path(temp)
            include = Path(shutil.which("javac")).resolve().parents[1] / "include"
            subprocess.run(["cc", "-shared", "-fPIC", "-Wall", "-Wextra", "-Werror",
                            "-I", include, "-I", include / "linux",
                            NATIVE, "-o", work / "libsdnative.so"], check=True)
            source = work / "ThreadSignals.java"
            source.write_text("""
package com.droiddeck.launcher.session;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.Arrays;

class ThreadSignals {
    static native byte[] getAffinity(int pid);
    static native int setAffinity(byte[] mask);

    static int firstAllowedCpu(byte[] mask) {
        for (int i = 0; i < mask.length; i++) {
            int b = mask[i] & 0xff;
            if (b != 0) return i * 8 + Integer.numberOfTrailingZeros(b);
        }
        return -1;
    }

    static int secondAllowedCpu(byte[] mask, int first) {
        for (int cpu = first + 1; cpu < mask.length * 8; cpu++) {
            if (((mask[cpu / 8] & 0xff) & (1 << (cpu % 8))) != 0) return cpu;
        }
        return first;
    }

    public static void main(String[] args) throws Exception {
        System.loadLibrary("sdnative");
        if (getAffinity(-1) != null || getAffinity(Integer.MAX_VALUE) != null)
            throw new AssertionError("invalid pid accepted");
        if (setAffinity(null) == 0 || setAffinity(new byte[0]) == 0 || setAffinity(new byte[3]) == 0
                || setAffinity(new byte[8]) == 0 || setAffinity(new byte[136]) == 0)
            throw new AssertionError("invalid affinity mask accepted");

        byte[] original = getAffinity(0);
        if (original == null || original.length == 0)
            throw new AssertionError("getAffinity(0) failed");
        int first = firstAllowedCpu(original);
        int target = secondAllowedCpu(original, first);

        // Pin a peer process to a single CPU, read its mask via getAffinity(peerPid), apply it to
        // ourselves with setAffinity(), and verify an exec'd child inherits that exact CPU.
        Process peer = new ProcessBuilder(
            "python3", "-c",
            "import os, sys; os.sched_setaffinity(0, {" + target + "}); print('ready', flush=True); sys.stdin.read()"
        ).start();
        try {
            String ready = new BufferedReader(new InputStreamReader(peer.getInputStream())).readLine();
            if (!"ready".equals(ready)) throw new AssertionError("peer did not start: " + ready);
            byte[] peerMask = getAffinity((int) peer.pid());
            if (peerMask == null) throw new AssertionError("getAffinity(peer) returned null");
            byte[] expected = new byte[peerMask.length];
            expected[target / 8] = (byte) (1 << (target % 8));
            if (!Arrays.equals(expected, peerMask))
                throw new AssertionError("peer mask mismatch: " + Arrays.toString(peerMask));

            int rc = setAffinity(peerMask);
            if (rc != 0) throw new AssertionError("setAffinity(peerMask) failed: " + rc);
            try {
                if (!Arrays.equals(peerMask, getAffinity(0)))
                    throw new AssertionError("self mask did not update");
                Process child = new ProcessBuilder(
                    "python3", "-c",
                    "import os; cpus = os.sched_getaffinity(0); assert cpus == {" + target + "}, cpus"
                ).inheritIO().start();
                if (child.waitFor() != 0) throw new AssertionError("affinity not inherited across exec");
            } finally {
                if (setAffinity(original) != 0) throw new AssertionError("restore affinity failed");
            }
            if (!Arrays.equals(original, getAffinity(0)))
                throw new AssertionError("restored mask mismatch");
        } finally {
            peer.destroyForcibly();
            peer.waitFor();
        }
    }
}
""")
            subprocess.run(["javac", "-d", work, source], check=True)
            subprocess.run(["java", "-Xcheck:jni", "-Djava.library.path=.", "com.droiddeck.launcher.session.ThreadSignals"],
                           cwd=work, check=True, timeout=10)
