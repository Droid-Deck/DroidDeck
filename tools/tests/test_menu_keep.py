from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

HARNESS = r"""
const assert = require('assert');
globalThis.window = globalThis;
let now = 1000;
Object.defineProperty(globalThis, 'performance', { configurable: true, value: { now: () => now } });
const script = require('fs').readFileSync(process.argv[2], 'utf8');
assert.strictEqual(eval(script), 'unavailable');
class Source { OnButtonDown(...args) { got.push(args); } }
class Gamepad extends Source { HandleControllerInputMessages() {} }
let got = [];
const mouse = new Source(), pad = new Gamepad();
globalThis.FocusNavController = { m_rgGamepadInputSources: [mouse, pad] };
assert.strictEqual(eval(script), 'installed');
assert.strictEqual(eval(script), 'present');
const press = (at, ...args) => { now = at; got = []; pad.OnButtonDown(...args); return got; };
assert.deepStrictEqual(press(2000, 2, 15), [[2, 15]], 'B closes a menu');
for (const menu of [27, 28]) {
  assert.deepStrictEqual(press(5000, menu, 15), [[menu, 15]]);
  assert.deepStrictEqual(press(5160, 2, 15), [], 'the repeated B does not close the menu that just opened');
  assert.deepStrictEqual(press(5200, 1, 15), [[1, 15]], 'other buttons pass');
  assert.deepStrictEqual(press(5400, 2, 15), [[2, 15]], 'a B pressed afterwards closes it');
}
now = 5000; pad.OnButtonDown(27, 15); now = 5100; got = []; mouse.OnButtonDown(2);
assert.deepStrictEqual(got, [[2]], 'other input sources are left alone');
"""


class MenuKeepTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("node"), "node is not installed")
    def test_a_repeated_b_does_not_close_the_menu(self):
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "menu_keep.js"
            script.write_text(LIVE["MENU_KEEP_JS"])
            test = Path(directory) / "test.js"
            test.write_text(HARNESS)
            result = subprocess.run(["node", str(test), str(script)], capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_install_is_retried_until_steam_is_ready(self):
        helper = LIVE["Helper"]("/steam", 0)
        helper.page = mock.Mock()
        helper.page.evaluate.side_effect = ["unavailable", "installed"]
        said = []
        clock = [100.0]
        globals_ = LIVE["Helper"].sync_menu_keep.__globals__
        with mock.patch.dict(globals_, {"say": said.append}), mock.patch.object(globals_["time"], "monotonic", lambda: clock[0]):
            for _ in range(3):
                helper.sync_menu_keep()
                helper.sync_menu_keep()
                clock[0] += 10
        self.assertEqual(helper.page.evaluate.call_count, 2)
        self.assertEqual(said, ["Steam menu keeps open: unavailable", "Steam menu keeps open: installed"])


if __name__ == "__main__":
    unittest.main()
