import os
from pathlib import Path
import re
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-steam-x64'
SOURCE = SCRIPT.read_text()
LIBRARY_LOOP = re.search(r'^for d in "\$STEAM_X64"/steamrt64/.*?^done\nFEX_ROOTFS=', SOURCE, re.M | re.S).group()
LIBRARY_LOOP = LIBRARY_LOOP[:LIBRARY_LOOP.rfind('\nFEX_ROOTFS=')]
HARFBUZZ_AND_DEDUP = re.search(r'^hb=\n.*?^  rm -f -- "\$\{_srt_stale\[@\]\}"\nfi', SOURCE, re.M | re.S).group()
PIN_HELPERS = re.search(r'^x64_cpus_allowed\(\) \{.*?^x64_pin_once\(\) \{\n.*?^\}', SOURCE, re.M | re.S).group()


class SteamX64RuntimeLibsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.steam = self.root / 'Steam'
        self.runtime = self.steam / 'steamrt64/pv-runtime/steam-runtime-steamrt'
        self.lib = self.runtime / 'steamrt3c_platform_a/files/lib/x86_64-linux-gnu'
        self.usr_lib = self.runtime / 'steamrt3c_platform_a/files/usr/lib/x86_64-linux-gnu'
        self.lib.mkdir(parents=True)
        self.usr_lib.mkdir(parents=True)
        self.dest = self.root / 'steamrt-libs'
        self.dest.mkdir()

    def run_loop(self):
        shell = 'srt_libs="$DEST"\n' + LIBRARY_LOOP
        env = dict(os.environ, STEAM_X64=str(self.steam), DEST=str(self.dest))
        return subprocess.run(['bash', '-eu', '-c', shell], env=env, capture_output=True, text=True, timeout=10)

    def test_empty_library_directory_is_skipped(self):
        (self.usr_lib / 'libexample.so.1').touch()
        result = self.run_loop()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((self.dest / 'libexample.so.1').is_symlink())

    def test_two_platform_versions_with_empty_lib_dirs_use_usr_lib(self):
        platform_b = self.runtime / 'steamrt3c_platform_b'
        (platform_b / 'files/lib/x86_64-linux-gnu').mkdir(parents=True)
        usr_lib_b = platform_b / 'files/usr/lib/x86_64-linux-gnu'
        usr_lib_b.mkdir(parents=True)
        (self.usr_lib / 'libexample.so.1').touch()
        (usr_lib_b / 'libother.so.1').touch()
        result = self.run_loop()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((self.dest / 'libexample.so.1').is_symlink())
        self.assertTrue((self.dest / 'libother.so.1').is_symlink())

    def test_stale_literal_glob_link_does_not_abort(self):
        (self.dest / '*.so*').symlink_to('/missing/*.so*')
        result = self.run_loop()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((self.dest / '*.so*').is_symlink())

    def test_existing_dangling_library_link_is_not_recreated(self):
        (self.lib / 'libexample.so.1').touch()
        (self.dest / 'libexample.so.1').symlink_to('/missing/libexample.so.1')
        result = self.run_loop()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual('/missing/libexample.so.1', os.readlink(self.dest / 'libexample.so.1'))

    def test_staging_and_dedup_avoid_basename_ls_head_and_batch_ln_rm(self):
        shims = self.root / 'shims'
        shims.mkdir()
        for banned in ('basename', 'ls', 'head'):
            shim = shims / banned
            shim.write_text('#!/bin/bash\necho "unexpected fork: ' + banned + '" >&2\nexit 99\n')
            shim.chmod(0o755)
        ln_log = self.root / 'ln.log'
        rm_log = self.root / 'rm.log'
        real_ln = subprocess.check_output(['bash', '-c', 'command -v ln'], text=True).strip()
        real_rm = subprocess.check_output(['bash', '-c', 'command -v rm'], text=True).strip()
        (shims / 'ln').write_text(f'#!/bin/bash\necho ln >> "{ln_log}"\nexec "{real_ln}" "$@"\n')
        (shims / 'ln').chmod(0o755)
        (shims / 'rm').write_text(f'#!/bin/bash\necho rm >> "{rm_log}"\nexec "{real_rm}" "$@"\n')
        (shims / 'rm').chmod(0o755)

        rootfs = self.root / 'rootfs'
        (rootfs / 'usr/lib/x86_64-linux-gnu').mkdir(parents=True)
        (rootfs / 'lib/x86_64-linux-gnu').mkdir(parents=True)
        sniper = self.root / 'sniper-compat'
        sniper.mkdir()
        (self.usr_lib / 'libharfbuzz.so.0.60000.0').touch()
        for i in range(300):
            name = f'libsample{i:03d}.so.1'
            (self.usr_lib / name).touch()
            if i < 270:
                (rootfs / 'usr/lib/x86_64-linux-gnu' / name).touch()
        (self.lib / 'libsample000.so.1').touch()

        shell = (
            'srt_libs="$DEST"\n'
            'sniper_compat="$SNIPER"\n'
            'ROOTFS="$ROOTFS_DIR"\n'
            'step() { :; }\n'
            + LIBRARY_LOOP + '\n'
            + HARFBUZZ_AND_DEDUP + '\n'
        )
        env = dict(
            os.environ,
            STEAM_X64=str(self.steam),
            DEST=str(self.dest),
            SNIPER=str(sniper),
            ROOTFS_DIR=str(rootfs),
            PATH=f"{shims}{os.pathsep}{os.environ['PATH']}",
        )
        result = subprocess.run(['bash', '-eu', '-c', shell], env=env, capture_output=True, text=True, timeout=15)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue((sniper / 'libharfbuzz.so.0').is_symlink())
        self.assertEqual(str(self.dest / 'libharfbuzz.so.0.60000.0'), os.readlink(sniper / 'libharfbuzz.so.0'))
        self.assertFalse((self.dest / 'libsample000.so.1').exists())
        self.assertTrue((self.dest / 'libsample299.so.1').is_symlink())
        self.assertEqual(str(self.usr_lib / 'libsample299.so.1'), os.readlink(self.dest / 'libsample299.so.1'))
        # 1 link from lib + 2 batches from usr/lib (300 items) + 1 harfbuzz link = 4 ln calls (vs 302)
        self.assertLessEqual(len(ln_log.read_text().splitlines()), 5)
        # 2 batches for 270 removed links = 2 rm calls (vs 270)
        self.assertLessEqual(len(rm_log.read_text().splitlines()), 3)

    def test_pin_loop_avoids_ps_awk_and_skips_already_pinned_processes(self):
        shims = self.root / 'pin-shims'
        shims.mkdir()
        for banned in ('ps', 'awk'):
            shim = shims / banned
            shim.write_text('#!/bin/bash\necho "unexpected fork: ' + banned + '" >&2\nexit 99\n')
            shim.chmod(0o755)
        proc = self.root / 'proc'
        proc.mkdir()
        calls = self.root / 'taskset.log'
        taskset = shims / 'taskset'
        taskset.write_text(f"""#!/bin/bash
pid="${{@: -1}}"
echo "$pid" >> "{calls}"
for st in "{proc}/$pid/status" "{proc}/$pid/task"/*/status; do
  [ -f "$st" ] || continue
  printf 'Name:\\tfake\\nCpus_allowed_list:\\t0-3\\n' > "$st"
done
""")
        taskset.chmod(0o755)

        def add_proc(pid, args, thread_masks):
            pdir = proc / str(pid)
            (pdir / 'task').mkdir(parents=True)
            (pdir / 'cmdline').write_bytes(b'\0'.join(a.encode() for a in args) + b'\0')
            (pdir / 'status').write_text(f'Name:\tfake\nCpus_allowed_list:\t{thread_masks[0]}\n')
            for idx, mask in enumerate(thread_masks):
                tdir = pdir / 'task' / str(pid + idx)
                tdir.mkdir()
                (tdir / 'status').write_text(f'Name:\tfake\nCpus_allowed_list:\t{mask}\n')

        add_proc(101, ['/usr/local/bin/FEX', '/x64/steamrt64/steam', '-silent'], ['0-7', '0-7'])
        add_proc(102, ['FEXInterpreter', '/x64/steamwebhelper', '--type=gpu'], ['0-7'])
        add_proc(103, ['/arm/steamrtarm64/steamwebhelper'], ['0-7'])
        add_proc(104, ['/arm/steamrtarm64/steamwebhelper --type=renderer --lang=en-US'], ['0-7'])
        add_proc(105, ['/usr/local/bin/FEX', '/games/foo.exe'], ['0-7'])
        add_proc(106, ['/usr/bin/python3', '/usr/local/bin/droiddeck-agent'], ['0-7'])
        (proc / '107').mkdir()  # missing cmdline (exiting process)

        shell = (
            PIN_HELPERS + '\n'
            '_x64_target_mask=\n'
            'x64_pin_once\n'
            'echo "---"\n'
            'x64_pin_once\n'
            'mkdir -p "$DD_PROC/101/task/199"\n'
            'printf "Name:\\tnew\\nCpus_allowed_list:\\t0-7\\n" > "$DD_PROC/101/task/199/status"\n'
            'x64_pin_once\n'
        )
        env = dict(
            os.environ,
            DD_PROC=str(proc),
            DD_CLIENT_CPUS='0,1,2,3',
            PATH=f"{shims}{os.pathsep}{os.environ['PATH']}",
        )
        result = subprocess.run(['bash', '-eu', '-c', shell], env=env, capture_output=True, text=True, timeout=15)
        self.assertEqual(0, result.returncode, result.stderr)
        pinned = calls.read_text().splitlines()
        # First pass pins 101, 102, 103, 104 (ignores 105, 106, 107); second pass skips all; third pass re-pins only 101.
        self.assertEqual(['101', '102', '103', '104', '101'], pinned)


if __name__ == '__main__':
    unittest.main()
