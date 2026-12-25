import json
import os
import runpy
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

# Steam's shared context with a download whose pause Steam reports late, as it does under load.
DOWNLOAD_HARNESS = r"""
let now = 1000;
Date.now = () => now;
const calls = [], store = {}, steps = [];
let paused = false, reported = false, rate = 3000000, appid = 7, inputCb = null, overviewCb = null, page = "/routes/library/home", failRead = false, failRemove = false, failSet = false;
const entry = { get paused() { return reported; }, get update_appid() { return appid; },
  get update_network_bytes_per_second() { return rate; } };
globalThis.window = globalThis;
globalThis.localStorage = { getItem: k => { if (failRead) throw Error("blocked"); return store[k] ?? null; }, setItem: (k, v) => { if (failSet) throw Error("blocked"); store[k] = v; }, removeItem: k => { if (scenario === "storage-failure") throw Error("blocked"); if (scenario === "retry-marker" && calls.includes("resume:0") && !store.retryDone) { store.retryDone = "1"; throw Error("blocked"); } if (scenario === "live-resume-marker-failure" && calls.includes("resume:0")) throw Error("blocked"); if (failRemove) throw Error("blocked"); delete store[k]; } };
globalThis.downloadsStore = { m_DownloadOverview: { get: k => (k === "0" ? entry : null) } };
globalThis.g_PopupManager = { GetPopups: () => [{ window: { location: { get pathname() { return page; } } } }] };
globalThis.SteamClient = {
  Downloads: { EnableAllDownloads: (on, id) => { calls.push((on ? "resume:" : "pause:") + id); paused = !on; rate = on ? 3000000 : 0; },
    RegisterForDownloadOverview: cb => { overviewCb = cb; } },
  Input: { RegisterForControllerInputMessages: cb => { inputCb = cb; } },
};
const press = () => inputCb(0, 21, true);
const tick = () => (window.__droiddeckDlPauseRecovery || window.__droiddeckDlPause).tick();
const report = () => { reported = paused; };
// Steam's download update, then the microtask the script queues after it
const update = async () => { report(); overviewCb(); await null; await null; };
const [script, scenario, flag, prior] = process.argv.slice(1);
if (flag) store.droiddeckDownloadsPaused = "1";
(async () => {
if (scenario === "legacy-tick-read-failure") {
  const handler = { ours: true, stopped: false, tick() {
    this.ours = false;
    try { localStorage.removeItem("droiddeckDownloadsPaused"); } catch (e) {}
    return "left to the user";
  } };
  window.__droiddeckDlPause = handler;
  failRead = true; failRemove = true;
  const first = eval(require("fs").readFileSync(script, "utf8"));
  const fenced = !!window.__droiddeckDlPauseMarkerUnsafe;
  const detached = !window.__droiddeckDlPause;
  failRead = false; failRemove = false;
  const second = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ first, second, fenced, detached, calls,
    flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "owned-read-failure") {
  const first = eval(require("fs").readFileSync(prior, "utf8"));
  press(); report(); await update();
  now += 40000;
  failRead = true; failRemove = true;
  const state = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ first, state, calls, ours: window.__droiddeckDlPause?.ours ?? false,
    hasHandler: !!window.__droiddeckDlPause, hasRecovery: !!window.__droiddeckDlPauseRecovery,
    unsafe: !!window.__droiddeckDlPauseMarkerUnsafe, flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "live-resume-marker-failure") {
  const first = eval(require("fs").readFileSync(prior, "utf8"));
  press(); report(); await update();
  now += 40000;
  const resumed = tick();
  const state = eval(require("fs").readFileSync(script, "utf8"));
  const reinstalled = eval(require("fs").readFileSync(prior, "utf8"));
  console.log(JSON.stringify({ first, resumed, state, reinstalled, calls,
    unsafe: !!window.__droiddeckDlPauseMarkerUnsafe, flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "missing-marker-later-manual-pause") {
  const first = eval(require("fs").readFileSync(prior, "utf8"));
  failSet = true; press();
  reported = true; appid = 8; rate = 0;
  failSet = false;
  const state = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ first, state, calls, hasHandler: !!window.__droiddeckDlPause,
    flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "unowned-marker-failure") {
  const handler = { ours: false, stopped: false };
  window.__droiddeckDlPause = handler;
  failRemove = true;
  const state = eval(require("fs").readFileSync(script, "utf8"));
  const unsafeAfterCleanup = !!window.__droiddeckDlPauseMarkerUnsafe;
  const stoppedAfterCleanup = handler.stopped;
  const reinstalled = eval(require("fs").readFileSync(prior, "utf8"));
  console.log(JSON.stringify({ state, unsafeAfterCleanup, stoppedAfterCleanup, reinstalled, stopped: handler.stopped,
    hasHandler: window.__droiddeckDlPause === handler, hasFreshHandler: !!window.__droiddeckDlPause && window.__droiddeckDlPause !== handler, calls,
    unsafeAfterRollback: !!window.__droiddeckDlPauseMarkerUnsafe, flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "owned-state") {
  const handler = { ours: true, stopped: false, last: 42, tick: () => "paused" };
  window.__droiddeckDlPause = handler;
  const state = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ state, ours: handler.ours, stopped: handler.stopped, last: handler.last,
    hasHandler: window.__droiddeckDlPause === handler, hasRecovery: !!window.__droiddeckDlPauseRecovery,
    flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "superseded-recovery") {
  const active = { ours: false, stopped: false };
  const oldOwner = { ours: true, stopped: true };
  window.__droiddeckDlPause = active;
  window.__droiddeckDlPauseRecovery = oldOwner;
  const state = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ state, hasActive: window.__droiddeckDlPause === active,
    hasRecovery: !!window.__droiddeckDlPauseRecovery }));
  return;
}
if (scenario === "reactivate-existing") {
  const first = eval(require("fs").readFileSync(script, "utf8"));
  window.__droiddeckDlPause.stopped = true;
  const reactivated = eval(require("fs").readFileSync(script, "utf8"));
  press(); await update();
  console.log(JSON.stringify({ first, reactivated, calls, stopped: window.__droiddeckDlPause.stopped }));
  return;
}
if (scenario === "undo-existing") {
  const first = eval(require("fs").readFileSync(prior, "utf8"));
  press(); await update();
  const undone = eval(require("fs").readFileSync(script, "utf8"));
  const handler = window.__droiddeckDlPauseRecovery;
  now += 40000;
  const recovered = tick();
  if (recovered !== "paused" && window.__droiddeckDlPauseRecovery === handler) delete window.__droiddeckDlPauseRecovery;
  press(); await update();
  console.log(JSON.stringify({ first, undone, recovered, calls, left: handler.left, stopped: handler.stopped, hasHandler: !!window.__droiddeckDlPause, hasRecovery: !!window.__droiddeckDlPauseRecovery, flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
if (scenario === "undo-unowned") {
  const first = eval(require("fs").readFileSync(prior, "utf8"));
  press(); await update();
  paused = false; rate = 3000000; await update();
  const undone = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ first, undone, calls, stopped: window.__droiddeckDlPause?.stopped ?? true, hasHandler: !!window.__droiddeckDlPause, flag: store.droiddeckDownloadsPaused ?? null }));
  return;
}
const first = eval(require("fs").readFileSync(script, "utf8"));
if (scenario === "quick-resume") {
  press(); await update();
  paused = false; rate = 3000000; await update();
  now += 6000; steps.push(tick());
  press(); now += 40000; steps.push(tick());
} else if (scenario === "next-download") {
  press(); await update();
  paused = false; rate = 3000000; await update();
  appid = 8; press(); steps.push(tick());
} else if (scenario === "late-report") {
  press();
  now += 15000; steps.push(tick());
  report(); now += 5000; steps.push(tick());
  now += 31000; steps.push(tick());
} else if (scenario === "user-resumes") {
  press(); report(); now += 5000; steps.push(tick());
  paused = false; report(); now += 5000; steps.push(tick());
  rate = 3000000; press(); now += 40000; steps.push(tick());
} else if (scenario === "downloads-page") {
  page = "/routes/downloads"; press();
} else if (scenario === "leaves-for-downloads") {
  press(); report(); now += 2000; page = "/routes/downloads"; steps.push(tick());
} else if (scenario === "nothing-downloading") {
  appid = 0; press();
}
console.log(JSON.stringify({ first, calls, steps, flag: store.droiddeckDownloadsPaused ?? null }));
})();
"""

# A page with Steam's kinds of rules: a long decorative animation, a long and a short one on one rule, a spinner,
# a short transition, one inside @media, and the blur.
LITE_HARNESS = r"""
class CSSStyleRule { constructor(selectorText, style) { this.selectorText = selectorText; this.style = style; } }
class CSSMediaRule { constructor(conditionText, cssRules) { this.conditionText = conditionText; this.cssRules = cssRules; } }
class CSSSupportsRule { constructor(conditionText, cssRules) { this.conditionText = conditionText; this.cssRules = cssRules; } }
class CSSKeyframesRule { constructor() { this.cssRules = [new CSSStyleRule("from", { animationName: "x", animationDuration: "99s", animationIterationCount: "1" })]; } }
Object.assign(globalThis, { CSSStyleRule, CSSMediaRule, CSSSupportsRule, CSSKeyframesRule, window: globalThis });
const anim = (name, duration, count) => ({ animationName: name, animationDuration: duration, animationIterationCount: count });
const elements = {};
const head = { appendChild: n => { elements[n.id] = n; } };
globalThis.MutationObserver = class { observe() {} };
globalThis.document = {
  head, documentElement: head,
  styleSheets: [{ ownerNode: { id: "" }, cssRules: [
    new CSSStyleRule(".hero", anim("zoom", "25s", "2")),
    new CSSStyleRule(".focus", anim("pulse, lift", "1.2s, 0.2s", "20, 1")),
    new CSSStyleRule(".spinner", anim("spin", "1s", "infinite")),
    new CSSStyleRule(".toast", anim("slide", "300ms", "1")),
    new CSSStyleRule(".plain", anim("none", "0s", "1")),
    new CSSMediaRule("(max-width: 800px)", [new CSSStyleRule(".narrow", anim("drift", "12s", "1"))]),
    new CSSSupportsRule("(display: grid)", [new CSSMediaRule("(hover: none)", [new CSSStyleRule(".deep", anim("sway", "15s", "1"))])]),
    new CSSStyleRule(".mixed", anim("zoom, spin", "25s", "20, infinite")),
    new CSSKeyframesRule(),
  ] }],
  getElementById: id => elements[id] || null,
  createElement: () => ({ id: "", textContent: "" }),
  addEventListener() {},
};
const script = require("fs").readFileSync(process.argv[1], "utf8");
const first = eval(script), second = eval(script);
console.log(JSON.stringify({ first, second, blur: elements["droiddeck-lite-blur"].textContent,
  anim: elements["droiddeck-lite-anim"].textContent.split("\n") }));
"""


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class ScriptTest(unittest.TestCase):
    def node(self, harness, source, *args):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "script.js")
            Path(path).write_text(source)
            out = subprocess.run(["node", "-e", harness, "--", path, *args], capture_output=True, text=True, check=True)
        return json.loads(out.stdout)

    def download(self, scenario, flag=""):
        return self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_JS"], scenario, flag)

    def test_a_late_report_is_not_taken_for_the_user_resuming(self):
        r = self.download("late-report")
        self.assertEqual(r["first"], "installed")
        self.assertEqual(r["calls"], ["pause:0", "resume:0"])
        self.assertEqual(r["steps"], ["paused", "paused", "resumed"])
        self.assertIsNone(r["flag"])

    def test_a_download_the_user_resumed_is_left_alone(self):
        r = self.download("user-resumes")
        self.assertEqual(r["calls"], ["pause:0"])
        self.assertEqual(r["steps"], ["paused", "left to the user", ""])

    def test_never_on_the_downloads_page(self):
        self.assertEqual(self.download("downloads-page")["calls"], [])

    def test_opening_the_downloads_page_resumes_at_once(self):
        r = self.download("leaves-for-downloads")
        self.assertEqual(r["calls"], ["pause:0", "resume:0"])
        self.assertEqual(r["steps"], ["resumed"])

    def test_a_resume_between_two_ticks_is_seen(self):
        r = self.download("quick-resume")
        self.assertEqual(r["calls"], ["pause:0"])
        self.assertEqual(r["steps"], ["left to the user", ""])
        self.assertIsNone(r["flag"])

    def test_the_next_download_pauses_again(self):
        r = self.download("next-download")
        self.assertEqual(r["calls"], ["pause:0", "pause:0"])
        self.assertEqual(r["steps"], ["left to the user"])

    def test_nothing_happens_without_a_download(self):
        self.assertEqual(self.download("nothing-downloading")["calls"], [])

    def test_a_pause_left_by_a_restart_is_undone(self):
        r = self.download("none", flag="1")
        self.assertEqual(r["calls"], ["resume:0"])
        self.assertIsNone(r["flag"])

    def test_auto_reactivates_a_stopped_handler_after_software_is_confirmed(self):
        r = self.download("reactivate-existing")
        self.assertEqual((r["first"], r["reactivated"]), ("installed", "present"))
        self.assertEqual(r["calls"], ["pause:0"])
        self.assertFalse(r["stopped"])

    def test_with_the_pause_off_only_a_leftover_pause_is_undone(self):
        left = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "none", "1")
        self.assertEqual((left["first"], left["calls"], left["flag"]), ("resumed", ["resume:0"], None))
        clean = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "none", "")
        self.assertEqual((clean["first"], clean["calls"]), ("", []))

    def test_cleanup_can_resume_if_removing_the_marker_fails(self):
        harness = DOWNLOAD_HARNESS
        r = self.node(harness, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "storage-failure", "1")
        self.assertEqual(r["first"], "unavailable")
        self.assertEqual(r["calls"], ["resume:0"])
        self.assertEqual(r["flag"], "1")

    def test_cleanup_retries_marker_removal_without_resuming_twice(self):
        harness = DOWNLOAD_HARNESS
        retry = """if (scenario === "retry-marker") {
  const first = eval(require("fs").readFileSync(script, "utf8"));
  const second = eval(require("fs").readFileSync(script, "utf8"));
  console.log(JSON.stringify({ first, second, calls, flag: store.droiddeckDownloadsPaused ?? null }));
  process.exit(0);
}
"""
        harness = harness.replace('if (scenario === "reactivate-existing") {', retry + 'if (scenario === "reactivate-existing") {')
        r = self.node(harness, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "retry-marker", "1")
        self.assertEqual((r["first"], r["second"]), ("unavailable", "resumed"))
        self.assertEqual(r["calls"], ["resume:0"])
        self.assertIsNone(r["flag"])

    def test_cleanup_keeps_marker_if_resume_fails(self):
        harness = DOWNLOAD_HARNESS.replace(
            'EnableAllDownloads: (on, id) => { calls.push((on ? "resume:" : "pause:") + id); paused = !on; rate = on ? 3000000 : 0; },',
            'EnableAllDownloads: (on, id) => { if (scenario === "resume-failure") throw Error("blocked"); calls.push((on ? "resume:" : "pause:") + id); paused = !on; rate = on ? 3000000 : 0; },')
        r = self.node(harness, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "resume-failure", "1")
        self.assertEqual(r["first"], "unavailable")
        self.assertEqual(r["calls"], [])
        self.assertEqual(r["flag"], "1")

    def test_legacy_tick_read_failure_fences_leftover_marker(self):
        r = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_UNDO_JS"],
                      "legacy-tick-read-failure", "1")
        self.assertEqual(r["first"], "left to the user")
        self.assertTrue(r["fenced"])
        self.assertTrue(r["detached"])
        self.assertEqual(r["second"], "resumed")
        self.assertEqual(r["calls"], [])
        self.assertIsNone(r["flag"])

    def test_decided_cleanup_resumes_owned_pause_when_marker_read_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            prior = Path(tmp, "pause.js")
            prior.write_text(LIVE["DOWNLOAD_PAUSE_JS"])
            r = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "owned-read-failure", "",
                          str(prior))
        self.assertEqual(r["state"], "resumed")
        self.assertEqual(r["calls"], ["pause:0", "resume:0"])
        self.assertFalse(r["ours"])
        self.assertFalse(r["hasHandler"])
        self.assertFalse(r["hasRecovery"])
        self.assertTrue(r["unsafe"])
        self.assertEqual(r["flag"], "1")

    def test_live_resume_marker_failure_cannot_authorize_a_second_resume(self):
        harness = DOWNLOAD_HARNESS
        with tempfile.TemporaryDirectory() as tmp:
            prior = Path(tmp, "pause.js")
            prior.write_text(LIVE["DOWNLOAD_PAUSE_JS"])
            r = self.node(harness, LIVE["DOWNLOAD_PAUSE_OWNED_STATE_JS"], "live-resume-marker-failure", "",
                          str(prior))
        self.assertEqual(r["first"], "installed")
        self.assertEqual(r["resumed"], "resumed")
        self.assertEqual(r["state"], "")
        self.assertEqual(r["reinstalled"], "installed")
        self.assertEqual(r["calls"], ["pause:0", "resume:0"])
        self.assertTrue(r["unsafe"])
        self.assertEqual(r["flag"], "1")

    def test_invalid_file_dialog_options_do_not_consume_a_valid_request_id(self):
        helper = object.__new__(LIVE["Helper"])
        events = [
            {"method": "Runtime.bindingCalled", "params": {"name": LIVE["FILE_BINDING"],
             "payload": json.dumps({"id": 17, "options": []})}},
            {"method": "Runtime.bindingCalled", "params": {"name": LIVE["FILE_BINDING"],
             "payload": json.dumps({"id": 17, "options": {}})}},
        ]
        helper.page = mock.Mock()
        helper.page.drain.return_value = events
        helper.open_chooser = mock.Mock(side_effect=lambda payload: isinstance(
            json.loads(payload).get("options"), dict))
        helper.vr_launch = None
        helper.drain()
        self.assertEqual(helper.open_chooser.call_count, 2)
        self.assertEqual(json.loads(helper.open_chooser.call_args_list[1].args[0])["options"], {})
    def test_auto_defers_a_stale_marker_until_ownership_is_known(self):
        script = LIVE["DOWNLOAD_PAUSE_UNDO_JS"].replace("const deferOwned = false;", "const deferOwned = true;")
        r = self.node(DOWNLOAD_HARNESS, script, "none", "1")
        self.assertEqual(r["first"], "deferred")
        self.assertEqual(r["calls"], [])

    def test_undecided_auto_stops_new_pauses_without_extending_idle_deadline(self):
        script = LIVE["DOWNLOAD_PAUSE_UNDO_JS"].replace("const deferOwned = false;", "const deferOwned = true;")
        r = self.node(DOWNLOAD_HARNESS, script, "owned-state", "1")
        self.assertEqual(r["state"], "owned")
        self.assertTrue(r["stopped"])
        self.assertEqual(r["last"], 42)
        self.assertTrue(r["hasHandler"])
        self.assertFalse(r["hasRecovery"])
        self.assertEqual(r["flag"], "1", "Auto must preserve the live owner's marker until the compositor decision")

    def test_missing_marker_does_not_resume_a_later_manual_pause(self):
        with tempfile.TemporaryDirectory() as tmp:
            enabled = Path(tmp, "enabled.js")
            enabled.write_text(LIVE["DOWNLOAD_PAUSE_JS"])
            r = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_UNDO_JS"],
                          "missing-marker-later-manual-pause", "", str(enabled))
        self.assertEqual(r["first"], "installed")
        self.assertEqual(r["state"], "unavailable")
        self.assertEqual(r["calls"], ["pause:0"])
        self.assertFalse(r["hasHandler"])
        self.assertIsNone(r["flag"])

    def test_failed_stale_marker_cleanup_retires_callback_for_enabled_rollback(self):
        with tempfile.TemporaryDirectory() as tmp:
            enabled = Path(tmp, "enabled.js")
            enabled.write_text(LIVE["DOWNLOAD_PAUSE_JS"])
            r = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_UNDO_JS"],
                          "unowned-marker-failure", "1", str(enabled))
        self.assertEqual(r["state"], "unavailable")
        self.assertEqual(r["reinstalled"], "installed")
        self.assertTrue(r["stoppedAfterCleanup"])
        self.assertTrue(r["stopped"])
        self.assertFalse(r["hasHandler"])
        self.assertTrue(r["hasFreshHandler"], "an enabled rollback must install a fresh callback")
        self.assertEqual(r["calls"], [])
        self.assertTrue(r["unsafeAfterCleanup"])
        self.assertTrue(r["unsafeAfterRollback"])
        self.assertEqual(r["flag"], "1")

    def test_failed_marker_read_does_not_let_stale_marker_resume_downloads(self):
        harness = DOWNLOAD_HARNESS.replace(
            'if (scenario === "unowned-marker-failure") {',
            'if (scenario === "unowned-read-failure") {\n'
            '  const handler = { ours: false, stopped: false };\n'
            '  window.__droiddeckDlPause = handler; failRead = true;\n'
            '  const first = eval(require("fs").readFileSync(script, "utf8"));\n'
            '  const fenced = !!window.__droiddeckDlPauseMarkerUnsafe;\n'
            '  const detached = !window.__droiddeckDlPause;\n'
            '  failRead = false;\n'
            '  const second = eval(require("fs").readFileSync(script, "utf8"));\n'
            '  console.log(JSON.stringify({ first, second, fenced, detached, calls, flag: store.droiddeckDownloadsPaused ?? null }));\n'
            '  return;\n'
            '}\n'
            'if (scenario === "unowned-marker-failure") {')
        r = self.node(harness, LIVE["DOWNLOAD_PAUSE_UNDO_JS"], "unowned-read-failure", "1")
        self.assertEqual(r["first"], "unavailable")
        self.assertTrue(r["fenced"])
        self.assertTrue(r["detached"])
        self.assertEqual(r["second"], "resumed")
        self.assertEqual(r["calls"], [])
        self.assertIsNone(r["flag"])

    def test_pause_undo_stops_and_recovers_the_existing_handler(self):
        with tempfile.TemporaryDirectory() as tmp:
            undo = Path(tmp, "undo.js")
            pause = Path(tmp, "pause.js")
            undo.write_text(LIVE["DOWNLOAD_PAUSE_UNDO_JS"])
            pause.write_text(LIVE["DOWNLOAD_PAUSE_JS"])
            r = self.node(DOWNLOAD_HARNESS, undo.read_text(), "undo-existing", "", str(pause))
        self.assertEqual(r["first"], "installed")
        self.assertEqual(r["undone"], "owned")
        self.assertEqual(r["recovered"], "resumed")
        self.assertEqual(r["calls"], ["pause:0", "resume:0"])
        self.assertEqual(r["left"], 0, "the stopped handler must not claim the resumed app")
        self.assertTrue(r["stopped"])
        self.assertFalse(r["hasHandler"], "an older helper must be able to install a fresh handler after rollback")
        self.assertFalse(r["hasRecovery"])
        self.assertIsNone(r["flag"])

    def test_pause_undo_stops_an_unowned_handler_without_resuming(self):
        with tempfile.TemporaryDirectory() as tmp:
            undo = Path(tmp, "undo.js")
            pause = Path(tmp, "pause.js")
            undo.write_text(LIVE["DOWNLOAD_PAUSE_UNDO_JS"])
            pause.write_text(LIVE["DOWNLOAD_PAUSE_JS"])
            r = self.node(DOWNLOAD_HARNESS, undo.read_text(), "undo-unowned", "", str(pause))
        self.assertEqual(r["first"], "installed")
        self.assertEqual(r["undone"], "")
        self.assertEqual(r["calls"], ["pause:0"])
        self.assertTrue(r["stopped"])
        self.assertFalse(r["hasHandler"])
        self.assertIsNone(r["flag"])

    def test_the_lighter_ui_stops_long_animations_only(self):
        r = self.node(LITE_HARNESS, LIVE["UI_LITE_JS"])
        self.assertEqual((r["first"], r["second"]), ("installed", "present"))
        self.assertIn("backdrop-filter:none!important", r["blur"])
        self.assertIn("filter:none!important", r["blur"])
        self.assertEqual(sorted(r["anim"]), sorted([
            ".hero{animation:none!important}",
            ".focus{animation-play-state:paused,running!important}",
            "@media (max-width: 800px){.narrow{animation:none!important}}",
            "@supports (display: grid){@media (hover: none){.deep{animation:none!important}}}",
            ".mixed{animation-play-state:paused,running!important}",
        ]))


    def test_owned_pause_state_script_preserves_the_active_handler(self):
        r = self.node(DOWNLOAD_HARNESS, LIVE["DOWNLOAD_PAUSE_OWNED_STATE_JS"], "owned-state")
        self.assertEqual(r["state"], "paused")
        self.assertTrue(r["ours"])
        self.assertFalse(r["stopped"])
        self.assertTrue(r["hasHandler"])
        self.assertFalse(r["hasRecovery"])

    def test_install_retires_a_superseded_recovery_owner(self):
        r = self.download("superseded-recovery")
        self.assertEqual(r["state"], "present")
        self.assertTrue(r["hasActive"])
        self.assertFalse(r["hasRecovery"])

class Target:
    def __init__(self, ident, url, kind="page"):
        self.data = {"id": ident, "type": kind, "url": url, "title": ident,
                     "webSocketDebuggerUrl": "ws://127.0.0.1:1/devtools/page/" + ident}


class HelperTest(unittest.TestCase):
    def test_gpu_compositing_status_requires_an_explicit_answer(self):
        parse = LIVE["gpu_compositing_status"]
        self.assertTrue(parse({"gpu_compositing": "enabled"}))
        self.assertTrue(parse({"gpu_compositing": "enabled_on"}))
        self.assertFalse(parse({"gpu_compositing": "disabled_software"}))
        self.assertFalse(parse({"gpu_compositing": "unavailable_software"}))
        self.assertIsNone(parse({"gpu_compositing": "disabled_off"}))
        self.assertIsNone(parse({}))

    def helper(self, **env):
        with mock.patch.dict(os.environ, env, clear=True):
            return LIVE["Helper"]("/steam", 1)

    def assert_idle(self, helper, software=None):
        """Neither feature starts; returns the scripts run in the shared context (twice, six seconds apart)."""
        helper.page = mock.Mock(evaluate=mock.Mock(return_value="resumed"))
        with mock.patch.dict(helper.sync_ui_lite.__globals__, {"http_get": mock.Mock(side_effect=AssertionError),
                                                               "software_ui": mock.Mock(return_value=software), "say": mock.Mock(),
                                                               "gpu_compositing": mock.Mock(return_value=True)}):
            for _ in range(2):
                helper.sync_ui_lite()
                helper.sync_download_pause()
                helper.lite_retry = helper.download_pause_next = 0
                self.finish_probe(helper)
        return [c.args[0] for c in helper.page.evaluate.call_args_list]

    def finish_probe(self, helper):
        if helper.compositing_probe is not None:
            helper.compositing_probe[0].join(5)

    def test_off_when_the_user_turns_them_off(self):
        ran = self.assert_idle(self.helper(DD_STEAM_UI_LITE="0", DD_STEAM_DOWNLOAD_PAUSE="0"), software=True)
        self.assertEqual(ran, [LIVE["DOWNLOAD_PAUSE_UNDO_JS"]], "a pause an earlier session left is undone, once")

    def test_the_leftover_check_waits_for_the_downloads_api(self):
        helper = self.helper(DD_STEAM_DOWNLOAD_PAUSE="0")
        helper.page = mock.Mock(evaluate=mock.Mock(side_effect=["unavailable", "resumed"]))
        with mock.patch.dict(helper.sync_download_pause.__globals__, {"say": mock.Mock()}):
            for _ in range(3):
                helper.sync_download_pause()
                helper.download_pause_next = 0
        self.assertEqual(helper.page.evaluate.call_count, 2)
        self.assertTrue(helper.download_pause_undone)

    def test_undecided_auto_retries_pause_recovery(self):
        helper = self.helper()
        helper.page = mock.Mock(evaluate=mock.Mock(side_effect=["owned", "owned:paused"]))
        helper.software_ui = None
        with mock.patch.dict(helper.sync_download_pause.__globals__, {"say": mock.Mock(), "software_ui": mock.Mock(return_value=None)}):
            helper.sync_download_pause()
        self.assertFalse(helper.download_pause_undone)
        self.assertEqual(helper.page.evaluate.call_count, 2)
        self.assertIn("const deferOwned = true;", helper.page.evaluate.call_args_list[0].args[0])
        self.assertEqual(helper.page.evaluate.call_args_list[1].args[0], LIVE["DOWNLOAD_PAUSE_OWNED_STATE_JS"])

    def test_recovery_keeps_handler_when_a_different_app_is_still_owned(self):
        helper = self.helper(DD_STEAM_DOWNLOAD_PAUSE="0")
        helper.page = mock.Mock(evaluate=mock.Mock(side_effect=["owned", "owned:left to the user"]))
        helper.software_ui = True
        with mock.patch.dict(helper.sync_download_pause.__globals__, {"say": mock.Mock(), "software_ui": mock.Mock(return_value=True)}):
            helper.sync_download_pause()
        self.assertFalse(helper.download_pause_undone)
        self.assertEqual(helper.download_pause_state, "left to the user")

    def test_inline_cleanup_keeps_retrying_when_its_tick_still_owns_a_pause(self):
        helper = self.helper(DD_STEAM_DOWNLOAD_PAUSE="0")
        helper.page = mock.Mock(evaluate=mock.Mock(return_value="owned:paused"))
        helper.software_ui = True
        with mock.patch.dict(helper.sync_download_pause.__globals__, {"say": mock.Mock(), "software_ui": mock.Mock(return_value=True)}):
            helper.sync_download_pause()
        self.assertFalse(helper.download_pause_undone)
        self.assertEqual(helper.download_pause_state, "paused")
        self.assertEqual(helper.page.evaluate.call_count, 1)

    def test_auto_stays_off_on_the_gpu_and_until_the_web_helper_runs(self):
        self.assertEqual(self.assert_idle(self.helper(), software=False), [LIVE["DOWNLOAD_PAUSE_UNDO_JS"]])
        self.assertEqual(self.assert_idle(self.helper(), software=None),
                         [LIVE["DOWNLOAD_PAUSE_UNDO_JS"].replace("const deferOwned = false;", "const deferOwned = true;")] * 2,
                         "recovery stays pending while Auto is undecided")

    def test_auto_turns_both_on_for_a_software_web_helper(self):
        helper = self.helper()
        with mock.patch.dict(helper.wants.__globals__, {"software_ui": mock.Mock(return_value=True), "say": mock.Mock()}):
            self.assertTrue(helper.wants(helper.ui_lite))
            self.assertTrue(helper.wants(helper.download_pause))
        self.assertTrue(helper.wants("auto"), "the answer is kept once the web helper has run")

    def test_auto_turns_both_on_when_chrome_composites_on_the_cpu(self):
        helper = self.helper()
        said = mock.Mock()
        with mock.patch.dict(helper.wants.__globals__, {"software_ui": mock.Mock(return_value=False), "say": said,
                                                        "gpu_compositing": mock.Mock(return_value=False)}):
            self.assertFalse(helper.wants(helper.ui_lite), "undecided while Chrome is being asked")
            self.finish_probe(helper)
            self.assertTrue(helper.wants(helper.ui_lite))
            self.assertTrue(helper.wants(helper.download_pause))
        self.assertIn(mock.call("Steam's web helper runs on the GPU but composites on the CPU"), said.call_args_list)

    def test_auto_stays_off_when_chrome_composites_on_the_gpu(self):
        helper = self.helper()
        with mock.patch.dict(helper.wants.__globals__, {"software_ui": mock.Mock(return_value=False), "say": mock.Mock(),
                                                        "gpu_compositing": mock.Mock(return_value=True)}):
            self.assertFalse(helper.wants(helper.ui_lite))
            self.finish_probe(helper)
            self.assertFalse(helper.wants(helper.ui_lite))
        self.assertIs(helper.software_ui, False)

    def test_auto_asks_chrome_again_until_it_answers(self):
        helper = self.helper()
        answers = mock.Mock(side_effect=[None, False])
        with mock.patch.dict(helper.wants.__globals__, {"software_ui": mock.Mock(return_value=False), "say": mock.Mock(),
                                                        "gpu_compositing": answers}):
            self.assertFalse(helper.wants(helper.ui_lite))
            self.finish_probe(helper)
            self.assertFalse(helper.wants(helper.ui_lite))
            self.assertIsNone(helper.software_ui, "undecided while DevTools gives no answer")
            self.assertFalse(helper.wants(helper.download_pause))
            self.assertEqual(answers.call_count, 1, "not asked again within five seconds")
            helper.compositing_next = 0
            self.assertFalse(helper.wants(helper.ui_lite))
            self.finish_probe(helper)
            self.assertTrue(helper.wants(helper.ui_lite))
        self.assertEqual(answers.call_count, 2)

    def test_auto_decides_again_for_a_new_browser_only(self):
        helper = self.helper()
        a, b = ({"webSocketDebuggerUrl": "ws://127.0.0.1:1/devtools/browser/" + i} for i in "ab")
        version = mock.Mock(side_effect=[a, a, OSError("refused"), TimeoutError("trickled"), b])
        answers = mock.Mock(side_effect=[False, True])
        old = mock.Mock()
        with mock.patch.dict(helper.wants.__globals__, {"http_get": version, "software_ui": mock.Mock(return_value=False),
                                                        "say": mock.Mock(), "gpu_compositing": answers}):
            helper.note_browser()
            self.assertFalse(helper.wants(helper.ui_lite))
            self.finish_probe(helper)
            self.assertTrue(helper.wants(helper.ui_lite), "the first browser composites on the CPU")
            helper.lite_pages, helper.download_pause_undone = {"w": old}, True
            helper.note_browser()
            helper.note_browser()
            helper.note_browser()
            self.assertTrue(helper.software_ui, "kept for the same browser, and while DevTools gives no answer in time")
            self.assertEqual(helper.lite_pages, {"w": old})
            helper.note_browser()
            self.assertIsNone(helper.software_ui, "Steam started a new browser")
            self.assertEqual(helper.lite_pages, {})
            old.ws.close.assert_called_once()
            self.assertFalse(helper.download_pause_undone, "a leftover pause is checked again")
            self.assertFalse(helper.wants(helper.ui_lite))
            self.finish_probe(helper)
            self.assertFalse(helper.wants(helper.ui_lite), "the new browser composites on the GPU")
            self.assertTrue(helper.wants("1"))
        self.assertEqual(answers.call_count, 2)
        for call in version.call_args_list:
            self.assertEqual(call.args[1], "/json/version")
            self.assertLessEqual(call.args[2] - time.monotonic(), 5, "a trickling DevTools cannot hold attach")

    def test_the_serve_loops_do_not_wait_for_chrome(self):
        helper = self.helper()
        entered, release = threading.Event(), threading.Event()

        def silent(port):
            entered.set()
            release.wait(5)
            return False

        slow = mock.Mock(side_effect=silent)
        try:
            with mock.patch.dict(helper.wants.__globals__, {"software_ui": mock.Mock(return_value=False), "say": mock.Mock(),
                                                            "gpu_compositing": slow}):
                start = time.monotonic()
                for _ in range(3):
                    self.assertFalse(helper.wants(helper.ui_lite))
                    self.assertFalse(helper.wants(helper.download_pause))
                self.assertLess(time.monotonic() - start, 1, "both features answer while Chrome is silent")
                self.assertTrue(entered.wait(5), "the probe asks Chrome")
                self.assertEqual(slow.call_count, 1, "one question shared by both features")
                release.set()
                self.finish_probe(helper)
                self.assertTrue(helper.wants(helper.ui_lite))
        finally:
            release.set()
            self.finish_probe(helper)

    def trickle(self, start):
        """A DevTools that sends `start`, then one header byte every 50 ms and never ends its headers."""
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        stop = threading.Event()

        def serve():
            try:
                conn, _ = server.accept()
            except OSError:
                return
            with conn:
                try:
                    conn.sendall(start)
                    while not stop.wait(0.05):
                        conn.sendall(b"x")
                except OSError:
                    pass

        thread = threading.Thread(target=serve, daemon=True)
        thread.start()

        def close():
            stop.set()
            server.close()
            thread.join(5)

        self.addCleanup(close)
        return server.getsockname()[1]

    def test_slow_discovery_ends_at_the_deadline(self):
        port = self.trickle(b"HTTP/1.1 200 OK\r\nX: ")
        start = time.monotonic()
        with self.assertRaises(OSError):
            LIVE["http_get"](port, "/json/version", time.monotonic() + 0.3)
        self.assertLess(time.monotonic() - start, 2)

    def test_a_slow_handshake_ends_at_the_deadline_and_closes(self):
        port = self.trickle(b"HTTP/1.1 101 Switching Protocols\r\nX: ")
        opened = []
        real = LIVE["connect"]
        start = time.monotonic()
        with mock.patch.dict(LIVE["WebSocket"].__init__.__globals__,
                             {"connect": lambda *a: opened.append(real(*a)) or opened[-1]}):
            with self.assertRaises(LIVE["Closed"]):
                LIVE["WebSocket"](port, "/devtools/browser/x", time.monotonic() + 0.3)
        self.assertLess(time.monotonic() - start, 2)
        self.assertEqual(opened[0].fileno(), -1, "the connection is closed")

    def test_a_half_sent_answer_ends_at_the_deadline(self):
        ours, chrome = socket.socketpair()
        try:
            ws = LIVE["WebSocket"].__new__(LIVE["WebSocket"])
            ws.sock, ws.buffer = ours, b""
            chrome.sendall(bytes([0x81, 126, 0x01]))  # a text frame whose length never finishes
            start = time.monotonic()
            with self.assertRaises(LIVE["Closed"]):
                ws.recv(time.monotonic() + 0.3)
            self.assertLess(time.monotonic() - start, 2)
        finally:
            ours.close()
            chrome.close()

    def test_chromes_compositing_status_is_read_from_devtools(self):
        version = {"webSocketDebuggerUrl": "ws://127.0.0.1:8080/devtools/browser/abc"}
        cases = {"enabled": True, "enabled_on": True, "disabled_software": False, "unavailable_software": False}
        for value, expected in cases.items():
            page = mock.Mock()
            page.call.return_value = {"gpu": {"featureStatus": {"gpu_compositing": value}}}
            get, opened = mock.Mock(return_value=version), mock.Mock(return_value=page)
            with mock.patch.dict(LIVE["gpu_compositing"].__globals__, {"http_get": get, "Page": opened}):
                self.assertIs(LIVE["gpu_compositing"](8080), expected, value)
            deadline = get.call_args.args[2]
            self.assertEqual(opened.call_args.args, (8080, "/devtools/browser/abc", deadline), "one deadline throughout")
            self.assertEqual(page.call.call_args.args, ("SystemInfo.getInfo",))
            self.assertTrue(0 < page.call.call_args.kwargs["timeout"] <= 10)
            page.ws.close.assert_called_once()

    def test_chromes_compositing_status_is_unknown_without_an_answer(self):
        page = mock.Mock()
        page.call.return_value = {"gpu": {"featureStatus": {}}}
        g = LIVE["gpu_compositing"].__globals__
        with mock.patch.dict(g, {"http_get": mock.Mock(side_effect=OSError("refused"))}):
            self.assertIsNone(LIVE["gpu_compositing"](8080))
        with mock.patch.dict(g, {"http_get": mock.Mock(return_value={}), "Page": mock.Mock(return_value=page)}):
            self.assertIsNone(LIVE["gpu_compositing"](8080))
        with mock.patch.dict(g, {"http_get": mock.Mock(return_value={"webSocketDebuggerUrl": "ws://127.0.0.1:1/devtools/browser/x"}),
                                 "Page": mock.Mock(return_value=page)}):
            self.assertIsNone(LIVE["gpu_compositing"](8080))
        page.call.side_effect = RuntimeError("SystemInfo.getInfo: not found")
        with mock.patch.dict(g, {"http_get": mock.Mock(return_value={"webSocketDebuggerUrl": "ws://127.0.0.1:1/devtools/browser/x"}),
                                 "Page": mock.Mock(return_value=page)}):
            self.assertIsNone(LIVE["gpu_compositing"](8080))

    def test_every_steam_ui_window_gets_the_lighter_ui(self):
        helper = self.helper(DD_STEAM_UI_LITE="1")
        targets = [Target("shared", "https://steamloopback.host/routes/library/home").data,
                   Target("bpm", "about:blank?createflags=6292738&minwidth=853").data,
                   Target("qam", "about:blank?browserviewpopup=1&requestid=2").data,
                   Target("store", "https://store.steampowered.com/app/1").data,
                   Target("worker", "https://steamloopback.host/sw.js", kind="service_worker").data]
        pages = {}

        def page(port, path):
            pages[path] = mock.Mock(evaluate=mock.Mock(return_value="installed"))
            return pages[path]

        with mock.patch.dict(helper.sync_ui_lite.__globals__, {"http_get": mock.Mock(return_value=targets), "Page": page, "say": mock.Mock()}):
            helper.sync_ui_lite()
        self.assertEqual(sorted(pages), ["/devtools/page/bpm", "/devtools/page/qam", "/devtools/page/shared"])
        for p in pages.values():
            p.evaluate.assert_called_once_with(LIVE["UI_LITE_JS"], timeout=5)

    def test_a_closed_window_is_forgotten(self):
        helper = self.helper(DD_STEAM_UI_LITE="1")
        gone = mock.Mock()
        helper.lite_pages = {"old": gone}
        with mock.patch.dict(helper.sync_ui_lite.__globals__, {"http_get": mock.Mock(return_value=[])}):
            helper.sync_ui_lite()
        self.assertEqual(helper.lite_pages, {})
        gone.ws.close.assert_called_once()

    def test_the_download_pause_is_installed_then_ticked(self):
        helper = self.helper(DD_STEAM_DOWNLOAD_PAUSE="1")
        helper.page = mock.Mock(evaluate=mock.Mock(side_effect=["installed", "", "present", "resumed"]))
        said = mock.Mock()
        with mock.patch.dict(helper.sync_download_pause.__globals__, {"say": said}):
            helper.sync_download_pause()
            helper.download_pause_next = 0
            helper.sync_download_pause()
        self.assertEqual([c.args[0] for c in helper.page.evaluate.call_args_list],
                         [LIVE["DOWNLOAD_PAUSE_JS"], LIVE["DOWNLOAD_PAUSE_TICK_JS"]] * 2)
        self.assertIn(mock.call("download pause: resumed"), said.call_args_list)


class SoftwareUiTest(unittest.TestCase):
    def proc(self, *processes):
        root = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, root)
        os.makedirs(os.path.join(root, "self"))
        for pid, args in enumerate(processes, 100):
            os.makedirs(os.path.join(root, str(pid)))
            Path(root, str(pid), "cmdline").write_bytes(b"\0".join(a.encode() for a in args) + b"\0")
        return LIVE["software_ui"](root)

    HELPER = "/root/.local/share/Steam/steamrtarm64/steamwebhelper"

    def test_the_browser_process_decides(self):
        self.assertTrue(self.proc([self.HELPER, "--disable-gpu-compositing", "--disable-gpu"],
                                  [self.HELPER, "--type=renderer"]))
        self.assertFalse(self.proc([self.HELPER, "--disable-gpu-compositing", "--use-angle=vulkan"]))

    def test_children_and_other_programs_do_not_count(self):
        self.assertIsNone(self.proc([self.HELPER, "--type=gpu-process", "--disable-gpu"], ["/usr/bin/python3", "steamwebhelper"]))

    def test_the_x86_64_helper_runs_under_fex(self):
        self.assertTrue(self.proc(["/usr/bin/FEXInterpreter", "/root/.droiddeck-x64/steamwebhelper", "--disable-gpu"]))


if __name__ == "__main__":
    unittest.main()
