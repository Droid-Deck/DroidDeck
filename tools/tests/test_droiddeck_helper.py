"""droiddeck-helper, which runs the session helpers that stay."""
from pathlib import Path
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

    def test_an_edited_script_replaces_its_bytecode(self):
        self.assertEqual(self.run_script('print("old")\n').stdout, 'old\n')
        self.script.write_text('print("newer")\n')
        done = subprocess.run([sys.executable, str(BIN / 'droiddeck-helper'), str(self.script)], stdout=subprocess.PIPE, text=True)
        self.assertEqual(done.stdout, 'newer\n')

    def test_the_helpers_that_stay_use_it(self):
        for name in ('droiddeck-agent', 'droiddeck-login1', 'droiddeck-pace-cores', 'droiddeck-steam-compat', 'droiddeck-text-input',
                     'droiddeck-documents'):
            with self.subTest(name):
                self.assertEqual((BIN / name).read_text(encoding='utf-8').splitlines()[0], SHEBANG)


if __name__ == '__main__':
    unittest.main()
