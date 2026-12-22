from pathlib import Path
import os
import runpy
import shutil
import subprocess
import tempfile
import time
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
        (compat / "1091500" / "machlator-76561198000000002" / "windows-cloud").mkdir(parents=True)
        (compat / "1091500" / "machlator-76561198000000002" / "windows-cloud" / "account").write_text("76561198000000002")
        (compat / "1091500" / "machlator.old" / "windows-cloud").mkdir(parents=True)
        (compat / "1091500" / "machlator.old" / "windows-cloud" / "account").write_text("76561198000000003")
        self.assertEqual(LIVE["machlator_cloud_dirs"](str(self.tmp)), {1091500: {
            "76561198000000001": str(compat / "1091500" / "machlator"),
            "76561198000000002": str(compat / "1091500" / "machlator-76561198000000002")}})

    @unittest.skipUnless(os.path.isdir("/proc/self"), "needs /proc")
    def test_the_saves_are_sent_once_a_games_launcher_is_gone_however_it_ended(self):
        started = []
        logs = self.tmp / "machlator" / "logs"
        logs.mkdir(parents=True)
        alive = logs / ("windows-cloud.playing.%d.%s" % (os.getpid(), LIVE["process_start"](os.getpid())))
        # The same pid with another start time is another process: that launcher was killed.
        gone = logs / ("windows-cloud.playing.%d.1" % os.getpid())
        data = str(self.tmp / "machlator")
        runs = []

        def start(data, appid):
            if not runs:
                return None
            started.append((data, appid))
            return runs.pop(0)

        script = LIVE["Helper"].cloud_sync.__globals__
        with mock.patch.dict(script, {"start_cloud_sync": start, "say": lambda message: None}):
            helper = LIVE["Helper"](str(self.tmp), 0)
            helper.cloud_dirs = {1091500: data}
            helper.sync_after_game(1091500, data)
            self.assertEqual(helper.cloud_wanted, {}, "no game was played")
            alive.touch()
            helper.sync_after_game(1091500, data)
            self.assertEqual(helper.cloud_wanted, {}, "the launcher still runs")
            gone.touch()
            helper.cloud_auto[1091500] = time.monotonic() + 300
            helper.sync_after_game(1091500, data)
            self.assertEqual((alive.exists(), gone.exists()), (True, False), "another launch's file stays")
            self.assertEqual(started, [], "the helper could not be started")
            self.assertGreater(helper.cloud_wanted[1091500][0], time.monotonic(), "so it is tried again later")
            restarted = LIVE["Helper"](str(self.tmp), 0)
            restarted.cloud_dirs = {1091500: data}
            restarted.sync_after_game(1091500, data)
            self.assertIn(1091500, restarted.cloud_wanted, "what is owed outlives this helper")
            helper.cloud_wanted[1091500] = (0, "the game ended", data)
            runs.extend(Run() for _ in range(4))
            helper.start_wanted(1091500)
            self.assertEqual(started, [(data, 1091500)])
            helper.sync_after_game(1091500, data)
            self.assertEqual((len(started), helper.cloud_wanted), (1, {}), "one sync for what is owed")
            self.assertTrue((logs / "windows-cloud.owed").exists())
            helper.cloud_runs[1091500].code = 0
            helper.start_wanted(1091500)
            self.assertFalse((logs / "windows-cloud.owed").exists(), "owed until a sync succeeded")
            helper.sync_after_game(1091500, data)
            self.assertEqual(len(started), 1)
            helper.cloud_sync(True, 1091500)
            self.assertEqual(len(started), 2)
            # Steam not signed in online, the saves held by a launch (75), a save held back: asked again, less often.
            for code, gap in ((1, 60), (75, 120)):
                helper.cloud_runs[1091500].code = code
                helper.start_wanted(1091500)
                due = helper.cloud_wanted[1091500][0] - time.monotonic()
                self.assertTrue(gap - 5 < due <= gap, due)
                helper.start_wanted(1091500)
                self.assertEqual(len(started), 2 + (gap > 60), "not before its time")
                helper.cloud_wanted[1091500] = (0, "again", data)
                helper.start_wanted(1091500)
            self.assertEqual(len(started), 4)
            helper.cloud_runs[1091500].code = 0
            helper.start_wanted(1091500)
            self.assertEqual((helper.cloud_wanted, helper.cloud_retry, helper.cloud_runs), ({}, {}, {}))
            # A request waits its turn only for the folder of the account that was signed in when it was made.
            helper.cloud_wanted[1091500] = (time.monotonic() + 60, "Steam reports it out of sync", data)
            helper.cloud_dirs = {1091500: data + "-second"}
            helper.cloud_wanted[1091500] = (0,) + helper.cloud_wanted[1091500][1:]
            helper.start_wanted(1091500)
            self.assertEqual((len(started), helper.cloud_wanted), (4, {}), "another account's folder is not synced for it")

    def test_a_short_second_launch_finishing_before_the_first_sync_is_polled(self):
        logs = self.tmp / "logs"
        logs.mkdir()
        data = str(self.tmp)
        first, second = Run(), Run()
        script = LIVE["Helper"].cloud_sync.__globals__
        with mock.patch.dict(script, start_cloud_sync=mock.Mock(side_effect=[first, second]),
                             process_start=lambda pid: None, say=lambda message: None):
            helper = LIVE["Helper"](data, 0)
            helper.cloud_dirs = {1091500: data}
            (logs / "windows-cloud.playing.10.1").touch()
            helper.sync_after_game(1091500, data)
            first.code = 0
            (logs / "windows-cloud.playing.11.2").touch()
            helper.sync_after_game(1091500, data)
            helper.start_wanted(1091500)
            helper.sync_after_game(1091500, data)
            self.assertIs(helper.cloud_runs.get(1091500), second)
            self.assertTrue((logs / "windows-cloud.owed").exists())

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
            helper.start_wanted(1091500)
            self.assertEqual(len(started), 2, "a retry asked for meanwhile follows the sync that ran")
            helper.cloud_runs[1091500].code = 0
            helper.cloud_sync(False, 1091500)
            helper.start_wanted(1091500)
            self.assertEqual(len(started), 2, "Steam reporting it again soon after starts nothing yet")
            helper.cloud_wanted[1091500] = (0,) + helper.cloud_wanted[1091500][1:]
            helper.start_wanted(1091500)
            self.assertEqual(len(started), 3, "it is followed once the gap has passed")
            helper.cloud_runs[1091500].code = 0
            helper.cloud_sync(False, 1091500)
            helper.cloud_sync(True, 1091500)
            self.assertEqual(len(started), 4, "the player's retry is followed at once")
            self.assertEqual(helper.cloud_wanted, {})


if __name__ == "__main__":
    unittest.main()
