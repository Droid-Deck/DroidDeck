#!/usr/bin/env python3
"""While the session holds Steam's pages, the helper watches what the client sends them and stops the download feeds."""
import json
import os
from pathlib import Path
import runpy
import shutil
import struct
import subprocess
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))
KEYBOARD, *OTHERS = LIVE["GAME_REQUESTS"]


def ring(path, start, data, size=256, waiting=None):
    body = bytearray(size)
    for i, byte in enumerate(data):
        body[(start + i) % size] = byte
    end = (start + len(data)) % size
    path.write_bytes(struct.pack("<4I", start, end, size, len(data) if waiting is None else waiting) + bytes(body))
    return end


class RingTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.path = Path(self.tmp.name) / "u0-Shm_1"

    def test_reads_what_waits_and_then_only_what_is_new(self):
        end = ring(self.path, 10, b"focus")
        self.assertEqual(LIVE["ring_news"](str(self.path), None), (end, 5, b"focus"))
        ring(self.path, 10, b"focus" + KEYBOARD)
        self.assertEqual(LIVE["ring_news"](str(self.path), end)[2], KEYBOARD)

    def test_follows_a_message_over_the_end(self):
        ring(self.path, 250, KEYBOARD)
        self.assertEqual(LIVE["ring_news"](str(self.path), None)[2], KEYBOARD)

    def test_leaves_other_shared_memory_alone(self):
        self.path.write_bytes(struct.pack("<4I", 1347375684, 10, 0, 0) + bytes(64))
        self.assertIsNone(LIVE["ring_news"](str(self.path), None))
        self.path.write_bytes(b"short")
        self.assertIsNone(LIVE["ring_news"](str(self.path), None))


class HoldTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.hold = os.path.join(self.tmp.name, "zram")
        self.path = Path(self.tmp.name) / "u0-Shm_1"
        self.helper = LIVE["Helper"].__new__(LIVE["Helper"])
        self.helper.page = mock.Mock()
        namespace = LIVE["Helper"].sync_hold.__globals__
        patch = mock.patch.dict(namespace, HOLD=self.hold, RING_LIMIT=100, message_rings=lambda pids: [str(self.path)])
        patch.start()
        self.addCleanup(patch.stop)

    def file(self, name):
        return Path(self.hold + name)

    def held(self):
        self.file(".asleep").write_text("7 8")
        self.file(".resume").write_text("4")

    def test_a_keyboard_request_wakes_them(self):
        self.held()
        ring(self.path, 0, b"x" + KEYBOARD)
        self.helper.sync_hold()
        self.assertEqual(self.file(".resume").read_text(), "5")
        self.assertFalse(self.file(".asleep").exists() or self.file(".loud").exists())
        self.helper.page.evaluate.assert_not_called()

    def test_so_does_everything_else_a_game_asks_for(self):
        for request in OTHERS:
            self.held()
            ring(self.path, 0, b"x" + request)
            self.helper.sync_hold()
            self.assertFalse(self.file(".asleep").exists(), request)

    def test_the_first_wake_of_a_session_has_no_count_yet(self):
        self.held()
        self.file(".resume").unlink()
        ring(self.path, 0, KEYBOARD)
        self.helper.sync_hold()
        self.assertFalse(self.file(".asleep").exists())
        self.assertEqual(self.file(".resume").read_text(), "1")

    def test_a_backlog_wakes_them_and_says_so(self):
        self.held()
        ring(self.path, 0, b"x" * 101)
        self.helper.sync_hold()
        self.assertEqual(self.file(".resume").read_text(), "5")
        self.assertTrue(self.file(".loud").exists())

    def test_the_feeds_stop_before_the_session_is_told(self):
        self.held()
        ring(self.path, 0, KEYBOARD)
        self.file(".quiet").touch()
        self.helper.page.evaluate.side_effect = lambda script: self.assertTrue(self.file(".quiet").exists())
        self.helper.sync_hold()
        self.assertIn("pause(", self.helper.page.evaluate.call_args[0][0])
        self.assertFalse(self.file(".quiet").exists())


@unittest.skipUnless(shutil.which("node"), "needs node")
class FeedsTest(unittest.TestCase):
    def test_a_pause_drops_the_subscriptions_and_the_timer_brings_them_back(self):
        script = """
const live = new Set(), window = globalThis;
const register = (listener) => { const entry = { listener }; live.add(entry); return { unregister: () => live.delete(entry) }; };
globalThis.SteamClient = { Downloads: { RegisterForDownloadOverview: register, RegisterForDownloadItems: register } };
%s;
const seen = [], first = SteamClient.Downloads.RegisterForDownloadOverview(() => {});
SteamClient.Downloads.RegisterForDownloadItems(() => {});
seen.push(live.size, window.__droiddeckFeeds.pause(20), live.size);
first.unregister();
setTimeout(() => { seen.push(live.size); console.log(JSON.stringify(seen)); }, 60);
""" % LIVE["DOWNLOAD_FEEDS_JS"].strip()
        run = subprocess.run(["node", "-e", script], capture_output=True, text=True, timeout=30)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(json.loads(run.stdout), [2, 2, 0, 1])


if __name__ == "__main__":
    unittest.main()
