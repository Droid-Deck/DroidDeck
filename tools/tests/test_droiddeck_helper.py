"""droiddeck-helper, which runs DroidDeck's scripts from bytecode."""
import json
import os
from pathlib import Path
import py_compile
import subprocess
import sys
import tempfile
import unittest

BIN = Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin'
SHEBANG = '#!/usr/bin/python3 /usr/local/bin/droiddeck-helper'


class LauncherTest(unittest.TestCase):

    def run_script(self, text, *args):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.script = Path(directory.name, 'droiddeck-example')
        self.script.write_text(text)
        return subprocess.run([sys.executable, str(BIN / 'droiddeck-helper'), str(self.script), *args],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=20)

    def test_the_script_sees_itself_as_the_program(self):
        done = self.run_script('import sys, __main__\nclass Here: pass\n'
                               'print(__name__, __file__, sys.argv, __main__.Here is Here)\nsys.exit(7)\n', 'a', 'b c')
        name = str(self.script)
        self.assertEqual(done.stdout.strip(), "__main__ %s %s True" % (name, [name, 'a', 'b c']))
        self.assertEqual(done.returncode, 7)

    def test_a_failure_names_the_script_and_line(self):
        done = self.run_script('x = 1\nraise RuntimeError("no")\n')
        self.assertEqual(done.returncode, 1)
        self.assertIn('File "%s", line 2' % self.script, done.stderr)

    def helper(self, *args, **options):
        return subprocess.run([sys.executable, str(BIN / 'droiddeck-helper'), *map(str, args)],
                              stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=20, **options)

    def folder(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        return Path(directory.name)

    def caches(self, folder):
        return sorted((folder / '__pycache__').glob('*'))

    def test_an_edited_script_replaces_its_bytecode(self):
        self.assertEqual(self.run_script('print("old")\n').stdout, 'old\n')
        self.script.write_text('print("newer")\n')
        self.assertEqual(self.helper(self.script).stdout, 'newer\n')

    def test_a_changed_script_with_the_same_size_and_date_is_compiled_again(self):
        self.assertEqual(self.run_script('print("one")\n').stdout, 'one\n')
        before = self.script.stat()
        self.script.write_text('print("two")\n')
        os.utime(self.script, ns=(before.st_atime_ns, before.st_mtime_ns))
        after = self.script.stat()
        self.assertEqual((before.st_size, before.st_mtime_ns), (after.st_size, after.st_mtime_ns))
        self.assertEqual(self.helper(self.script).stdout, 'two\n')

    def test_a_script_written_again_unchanged_keeps_its_bytecode(self):
        self.run_script('print("same")\n')
        cache, = self.caches(self.script.parent)
        before = cache.stat().st_mtime_ns, cache.stat().st_ino
        self.script.write_text('print("same")\n')
        os.utime(self.script, (1, 1))
        self.assertEqual(self.helper(self.script).stdout, 'same\n')
        self.assertEqual((cache.stat().st_mtime_ns, cache.stat().st_ino), before)

    def test_bytecode_that_another_loader_wrote_by_date_is_replaced(self):
        self.run_script('print("one")\n')
        before = self.script.stat()
        cache, = self.caches(self.script.parent)
        py_compile.compile(str(self.script), str(cache), invalidation_mode=py_compile.PycInvalidationMode.TIMESTAMP)
        self.script.write_text('print("two")\n')
        os.utime(self.script, ns=(before.st_atime_ns, before.st_mtime_ns))
        self.assertEqual(self.helper(self.script).stdout, 'two\n')

    def test_damaged_bytecode_does_not_stop_the_script(self):
        self.run_script('print("fine")\n')
        cache, = self.caches(self.script.parent)
        good = cache.read_bytes()
        for bad in (b'', good[:10], good[:16], good[:-5], good[:16] + bytes(len(good) - 16), good[:16] + b'N'):
            with self.subTest(len(bad)):
                cache.write_bytes(bad)
                done = self.helper(self.script)
                self.assertEqual((done.returncode, done.stdout), (0, 'fine\n'), done.stderr)
                self.assertEqual(cache.read_bytes(), good)

    @unittest.skipIf(not hasattr(os, 'geteuid') or os.geteuid() == 0, 'root writes to a read-only folder')
    def test_a_read_only_folder_runs_the_script_without_bytecode(self):
        folder = self.folder()
        script = folder / 'droiddeck-example'
        script.write_text('print("fine")\n')
        folder.chmod(0o555)
        self.addCleanup(folder.chmod, 0o755)
        for _ in range(2):
            done = self.helper(script)
            self.assertEqual((done.returncode, done.stdout, done.stderr), (0, 'fine\n', ''))
        self.assertEqual([p.name for p in folder.iterdir()], ['droiddeck-example'])

    def test_several_starts_at_once_leave_one_whole_file(self):
        script = self.folder() / 'droiddeck-example'
        script.write_text('print("fine")\n' + 'x = 1\n' * 3000)
        runs = [subprocess.Popen([sys.executable, str(BIN / 'droiddeck-helper'), str(script)], stdout=subprocess.PIPE, text=True)
                for _ in range(8)]
        self.assertEqual([run.communicate(timeout=30)[0] for run in runs], ['fine\n'] * 8)
        self.assertEqual(len(self.caches(script.parent)), 1)

    def test_scripts_it_loads_come_from_bytecode_as_runpy_loads_them(self):
        folder = self.folder()
        (folder / 'droiddeck-part').write_text(
            'import sys\nVALUE = 1\ndef bump():\n    global VALUE\n    VALUE += 1\n    return VALUE\n'
            'SEEN = [__name__, __file__, __package__, __spec__, sys.argv, __name__ in sys.modules]\nSEEN[4] = list(sys.argv)\n')
        script = folder / 'droiddeck-example'
        script.write_text(
            'import json, runpy, sys\nfrom pathlib import Path\n'
            'part = runpy.run_path(str(Path(__file__).with_name("droiddeck-part")), {"GIVEN": 3})\n'
            'print(json.dumps([part["SEEN"], part["GIVEN"], part["bump"](), part["bump"](), part["VALUE"], sorted(n for n in part if n[0] != "_"), sys.argv,\n'
            '                  "<run_path>" in sys.modules]))\n')
        plain = subprocess.run([sys.executable, str(script), 'a'], stdout=subprocess.PIPE, text=True, timeout=20)
        for _ in range(2):
            done = self.helper(script, 'a')
            self.assertEqual(json.loads(done.stdout), json.loads(plain.stdout), done.stderr)
        self.assertEqual(len(self.caches(folder)), 2)

    def test_a_script_it_loads_that_fails_leaves_nothing_behind(self):
        folder = self.folder()
        (folder / 'droiddeck-part').write_text('raise ValueError("no")\n')
        done = self.run_script('import runpy, sys\ntry:\n    runpy.run_path(%r)\nexcept ValueError:\n'
                               '    print("<run_path>" in sys.modules, sys.argv)\n' % str(folder / 'droiddeck-part'))
        self.assertEqual(done.stdout, "False ['%s']\n" % self.script, done.stderr)

    def test_a_game_launch_uses_it(self):
        for name in ('droiddeck-game-env', 'droiddeck-store-launch', 'droiddeck-proton-run'):
            with self.subTest(name):
                self.assertEqual((BIN / name).read_text(encoding='utf-8').splitlines()[0], SHEBANG)

    def test_the_helpers_that_stay_use_it(self):
        for name in ('droiddeck-agent', 'droiddeck-login1', 'droiddeck-pace-cores', 'droiddeck-steam-compat', 'droiddeck-text-input',
                     'droiddeck-documents'):
            with self.subTest(name):
                self.assertEqual((BIN / name).read_text(encoding='utf-8').splitlines()[0], SHEBANG)


if __name__ == '__main__':
    unittest.main()
