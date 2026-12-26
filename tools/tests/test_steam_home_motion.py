import json
import runpy
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

# A window with two pictures on top of each other, each in a frame that zooms for 50 seconds, as on Steam's home screen.
HARNESS = r"""
let now = 0;
globalThis.performance = { now: () => now };
const observers = [];
const listeners = {};
const DEFAULT_ORIGIN = "400px 200px";
class Animation {
  constructor(name, target, duration, frames) {
    Object.assign(this, { animationName: name, target, playState: "running", at: 0, since: now, frames });
    this.effect = {
      getComputedTiming: () => ({ activeDuration: duration, endTime: duration }),
      getKeyframes: () => this.frames,
      setKeyframes: frames => { this.frames = frames; },
    };
  }
  get currentTime() { return this.playState === "running" ? this.at + now - this.since : this.at; }
  set currentTime(at) { this.at = at; this.since = now; }
  pause() { this.at = this.currentTime; this.playState = "paused"; }
  play() { this.since = now; this.playState = "running"; }
  finish() { this.at = 50000; this.playState = "finished"; }
}
const zoomFrames = (last = {}) => [
  { computedOffset: 0, offset: 0, easing: "ease", composite: "auto", transform: "scale(1)", transformOrigin: "0% 100%" },
  { computedOffset: 1, offset: 1, easing: "ease", composite: "auto", transform: "scale(1.1)", transformOrigin: DEFAULT_ORIGIN, ...last },
];
const element = parent => ({ parentElement: parent, children: [], offsetWidth: 800, offsetHeight: 400, opacity: "1", animations: [],
  getAnimations() { return this.animations; }, getClientRects() { return [{}]; } });
const slot = () => {
  const frame = element(null), picture = element(frame);
  frame.children.push(picture);
  return { frame, picture };
};
const popup = { document: { addEventListener: (type, f) => { (listeners[type] ||= []).push(f); } },
  getComputedStyle: e => ({ opacity: e.opacity, transformOrigin: DEFAULT_ORIGIN }),
  MutationObserver: class {
    constructor(f) { this.f = f; }
    observe(target, options) { this.target = target; this.options = options; observers.push(this); }
    disconnect() { observers.splice(observers.indexOf(this), 1); }
  } };
const send = (type, target, animationName) => (listeners[type] || []).forEach(f => f({ type, target, animationName, pseudoElement: "" }));
const start = (target, name, duration, frames) => {
  const a = new Animation(name, target, duration, frames);
  target.animations = [a];
  send("animationstart", target, name);
  return a;
};
const fade = (s, opacity) => { s.picture.opacity = opacity; send("animationend", s.picture, "fade"); };
const touch = (s, attribute) => observers.filter(o => o.target === s.frame && (!o.options.attributeFilter || o.options.attributeFilter.includes(attribute)))
  .forEach(o => o.f());
const [script, scenario] = process.argv.slice(1);
const source = require("fs").readFileSync(script, "utf8");
globalThis.window = globalThis;
const out = {};
if (scenario === "early") {
  out.first = eval(source);
} else {
  globalThis.g_PopupManager = { GetPopups: () => [{ window: popup }], AddPopupCreatedCallback: f => { out.watching = true; } };
  out.first = eval(source);
  out.second = eval(source);
  const s = slot();
  if (scenario === "path") {
    out.frames = start(s.frame, "zoom", 50000, zoomFrames()).frames;
  } else if (scenario === "others") {
    out.short = start(s.frame, "zoom", 400, zoomFrames()).frames.length;
    out.coloured = start(s.frame, "zoom", 50000, zoomFrames({ color: "red" })).frames.length;
    out.turning = start(s.frame, "zoom", 50000, zoomFrames({ transform: "rotate(10deg)" })).frames.length;
    out.endless = start(s.frame, "spin", Infinity, zoomFrames()).frames.length;
  } else {
    const a = start(s.frame, "zoom", 50000, zoomFrames());
    if (scenario === "sibling") s.frame.children.push(element(s.frame));
    now = 4000;
    fade(s, scenario === "fades-in" ? "1" : "0");
    out.hidden = a.playState;
    now = 6000;
    touch(s, "name");
    out.rerender = a.playState;
    now = scenario === "late" ? 90000 : 9000;
    touch(s, "class");
    out.shown = a.playState;
    out.at = a.currentTime;
    out.observers = observers.length;
  }
}
console.log(JSON.stringify(out));
"""


def ease(x):
    low, high = 0.0, 1.0
    for _ in range(60):
        t = (low + high) / 2
        if 3 * (1 - t) ** 2 * t * .25 + 3 * (1 - t) * t * t * .25 + t ** 3 < x:
            low = t
        else:
            high = t
    return 3 * (1 - low) ** 2 * low * .1 + 3 * (1 - low) * low * low + low ** 3


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class MotionScriptTest(unittest.TestCase):
    def run_script(self, scenario):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "motion.js"
            script.write_text(LIVE["MOTION_JS"])
            harness = Path(tmp) / "harness.js"
            harness.write_text(HARNESS)
            result = subprocess.run(["node", "-e", harness.read_text(), str(script), scenario], capture_output=True, text=True, timeout=60)
            self.assertEqual(result.returncode, 0, result.stderr)
            return json.loads(result.stdout)

    def test_waits_for_steams_windows_and_installs_once(self):
        self.assertEqual(self.run_script("early"), {"first": "unavailable"})
        out = self.run_script("hides")
        self.assertEqual((out["first"], out["second"], out["watching"]), ("installed", "present", True))

    def test_the_new_path_puts_every_point_where_steams_zoom_puts_it(self):
        frames = self.run_script("path")["frames"]
        self.assertEqual(len(frames), 101)
        width, height = 800, 400
        for frame in frames:
            self.assertNotIn("transformOrigin", frame)
            self.assertEqual(frame["easing"], "linear")
            p = ease(frame["offset"])
            scale = 1 + .1 * p
            origin = (p * width / 2, height - p * height / 2)
            move, size = frame["transform"][len("translate("):].split("%) scale(")
            x, y = (float(part.strip(" %")) for part in move.split(","))
            size = float(size.rstrip(")"))
            for corner in ((0, 0), (width, height)):
                stock = [o + (c - o) * scale for o, c in zip(origin, corner)]
                ours = [m / 100 * full + full / 2 + (c - full / 2) * size for m, full, c in zip((x, y), (width, height), corner)]
                for a, b in zip(stock, ours):
                    self.assertAlmostEqual(a, b, delta=.01)

    def test_other_animations_keep_their_keyframes(self):
        out = self.run_script("others")
        self.assertEqual([out[k] for k in ("short", "coloured", "turning", "endless")], [2, 2, 2, 2])

    def test_a_faded_out_picture_stops_and_returns_where_it_would_have_been(self):
        out = self.run_script("hides")
        self.assertEqual((out["hidden"], out["shown"], out["at"], out["observers"]), ("paused", "running", 9000, 0))

    def test_a_render_that_shows_nothing_leaves_it_stopped(self):
        self.assertEqual(self.run_script("hides")["rerender"], "paused")

    def test_a_picture_shown_after_its_zoom_would_have_ended_is_finished(self):
        out = self.run_script("late")
        self.assertEqual((out["hidden"], out["shown"]), ("paused", "finished"))

    def test_a_visible_picture_is_never_stopped(self):
        for scenario in ("fades-in", "sibling"):
            self.assertEqual(self.run_script(scenario)["hidden"], "running", scenario)


class Socket:
    """The client's side of the connection: messages it has sent wait in `inbox`."""
    def __init__(self):
        self.sent, self.inbox = [], []

    def send(self, text, deadline=None):
        self.sent.append(json.loads(text))

    def recv(self, deadline=None):
        return json.dumps(self.inbox.pop(0))

    def pending(self):
        return bool(self.inbox)


class MotionInstallTest(unittest.TestCase):
    def setUp(self):
        self.page = object.__new__(LIVE["Page"])
        self.page.ws, self.page.next_id, self.page.events, self.page.posted = Socket(), 0, [], {}
        self.helper = LIVE["Helper"]("/steam", 1)
        self.helper.page = self.page
        idle = mock.patch.object(LIVE["select"], "select", side_effect=lambda read, write, *_: ([], list(write) if self.writable else [], []))
        self.writable = True
        idle.start()
        self.addCleanup(idle.stop)

    def answers(self, value=None, **result):
        self.page.ws.inbox.append({"id": self.page.ws.sent[-1]["id"], "result": {"result": {"value": value}, **result}})

    def test_it_asks_again_until_steams_windows_exist(self):
        for value, installed in (("unavailable", False), ("installed", True)):
            self.helper.motion_retry = 0
            self.helper.sync_motion()
            self.answers(value)
            self.helper.drain()
            self.helper.sync_motion()
            self.assertEqual(self.helper.motion_installed, installed)
            self.helper.sync_motion()
        self.assertEqual(len(self.page.ws.sent), 2)

    def test_a_client_that_does_not_answer_holds_up_nothing(self):
        for _ in range(3):
            self.helper.motion_retry = 0
            self.helper.sync_motion()
        self.assertEqual(len(self.page.ws.sent), 1)
        self.assertFalse(self.helper.motion_installed)
        request = {"method": "Runtime.bindingCalled", "params": {"name": "other", "payload": "1"}}
        self.page.ws.inbox.append(request)
        self.assertEqual(self.helper.drain(), [request])

    def test_an_answer_that_comes_in_during_another_call_is_kept(self):
        self.helper.sync_motion()
        self.answers("installed")
        self.page.ws.inbox.append({"id": 2, "result": {"result": {"value": "other"}}})
        self.assertEqual(self.page.evaluate("other"), "other")
        self.helper.sync_motion()
        self.assertTrue(self.helper.motion_installed)

    def test_nothing_is_sent_while_the_connection_cannot_take_it(self):
        self.writable = False
        self.helper.sync_motion()
        self.assertEqual(self.page.ws.sent, [])
        self.writable = True
        self.helper.sync_motion()
        self.assertEqual(len(self.page.ws.sent), 1)

    def test_a_script_error_does_not_stop_the_helper(self):
        self.helper.sync_motion()
        self.answers(exceptionDetails={"text": "changed"})
        self.helper.drain()
        self.helper.sync_motion()
        self.assertTrue(self.helper.motion_installed)
        self.assertEqual(self.page.posted, {})


if __name__ == "__main__":
    unittest.main()
