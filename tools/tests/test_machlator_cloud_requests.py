from pathlib import Path
import runpy
import shutil
import subprocess
import tempfile
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[2]
BIN = ROOT / "tools/linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

HARNESS = r"""
const assert = require('assert');
globalThis.window = globalThis;
const told = [], retried = [], listeners = new Map();
globalThis.SteamClient = {
  Cloud: { RetryAppSync(appid) { retried.push(appid); return 'native'; } },
  Apps: { RegisterForAppDetails(appid, callback) { listeners.set(appid, callback); return { unregister() {} }; } },
};
window.droiddeckCloudSync = value => told.push(value);
const script = require('fs').readFileSync(process.argv[2], 'utf8');
assert.strictEqual(eval(script), 'installed');
assert.strictEqual(eval(script), 'present');
const bridge = window.__droiddeckCloud;
assert.strictEqual(bridge.watch([1091500]), 1);
assert.strictEqual(bridge.watch([1091500]), 1, 'an app is registered once');
assert.deepStrictEqual([...listeners.keys()], [1091500]);
const report = status => listeners.get(1091500)({ eCloudStatus: status });
report(3);
assert.deepStrictEqual(told, [], 'an app in step asks for nothing');
report(5);
assert.deepStrictEqual(told, ['status:1091500']);
report(5);
assert.deepStrictEqual(told, ['status:1091500'], 'the same state reported again is not a new request');
report(4);
report(5);
assert.deepStrictEqual(told, ['status:1091500', 'status:1091500'], 'out of sync again after a check asks again');
assert.strictEqual(SteamClient.Cloud.RetryAppSync(1091500), 'native');
assert.deepStrictEqual(told.slice(2), ['retry:1091500']);
assert.strictEqual(SteamClient.Cloud.RetryAppSync(570), 'native');
assert.deepStrictEqual(told.length, 3, 'a retry for another game is left to Steam alone');
assert.deepStrictEqual(retried, [1091500, 570], "Steam's own retry still runs");
assert.strictEqual(bridge.settle(1091500), false, 'nothing of Steam failed: nothing to send again');
report(8);
assert.deepStrictEqual(told.slice(3), ['status:1091500'], "a failed upload of Steam's own asks for a sync");
assert.strictEqual(bridge.settle(1091500), true);
assert.deepStrictEqual(retried.slice(2), [1091500], 'after it, Steam sends what it could not');
assert.strictEqual(told.length, 4, 'and that retry asks for no further sync');
"""


class Run:
    def __init__(self):
        self.code = None

    def poll(self):
        return self.code


class CloudRequestTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, ignore_errors=True)

    def test_steam_reports_and_retries_reach_the_helper(self):
        if shutil.which("node") is None:
            self.skipTest("needs node")
        (self.tmp / "cloud.js").write_text(LIVE["CLOUD_JS"])
        (self.tmp / "harness.js").write_text(HARNESS)
        subprocess.run(["node", str(self.tmp / "harness.js"), str(self.tmp / "cloud.js")], check=True)

    def test_only_games_whose_windows_saves_were_synced_at_a_launch_are_followed(self):
        compat = self.tmp / "steamapps" / "compatdata"
        (compat / "1091500" / "machlator" / "windows-cloud").mkdir(parents=True)
        (compat / "1091500" / "machlator" / "windows-cloud" / "account").write_text("76561198000000001\n")
        (compat / "870780" / "machlator" / "home").mkdir(parents=True)
        (compat / "0-old" / "machlator" / "windows-cloud").mkdir(parents=True)
        (compat / "0-old" / "machlator" / "windows-cloud" / "account").write_text("x\n")
        self.assertEqual(LIVE["machlator_cloud_dirs"](str(self.tmp)),
                         {1091500: str(compat / "1091500" / "machlator")})

    def test_a_request_names_who_asked_and_one_app(self):
        request = LIVE["cloud_request"]
        self.assertEqual(request("retry:1091500"), (True, 1091500))
        self.assertEqual(request("status:1091500"), (False, 1091500))
        for bad in ("1091500", "retry:", "retry:1091500;rm", "other:5", "retry:99999999999", None, 5):
            self.assertIsNone(request(bad))

    def test_a_retry_is_always_followed_and_a_repeated_report_is_not(self):
        started = []

        def start(data, appid):
            started.append((data, appid))
            return Run()

        # run_path hands back a copy of the script's globals; its functions read the original.
        script = LIVE["Helper"].cloud_sync.__globals__
        with mock.patch.dict(script, {"start_cloud_sync": start, "say": lambda message: None}):
            helper = LIVE["Helper"](str(self.tmp), 0)
            helper.cloud_dirs = {1091500: "/data"}
            helper.cloud_sync(False, 570)
            self.assertEqual(started, [], "a game without synced Windows saves is not synced")
            helper.cloud_sync(False, 1091500)
            self.assertEqual(started, [("/data", 1091500)])
            helper.cloud_sync(True, 1091500)
            self.assertEqual(len(started), 1, "one sync at a time")
            helper.cloud_runs[1091500].code = 0
            helper.cloud_sync(False, 1091500)
            self.assertEqual(len(started), 1, "Steam reporting it again soon after starts nothing")
            helper.cloud_sync(True, 1091500)
            self.assertEqual(len(started), 2, "the player's retry does")


if __name__ == "__main__":
    unittest.main()
