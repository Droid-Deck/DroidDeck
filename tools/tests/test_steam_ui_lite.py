import json
import os
import re
import runpy
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
SESSION = BIN / "droiddeck-session"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

# Steam's shared context with a download whose pause Steam reports late, as it does under load.
DOWNLOAD_HARNESS = r"""
let now = 1000;
Date.now = () => now;
const calls = [], store = {}, steps = [];
let paused = false, reported = false, rate = 3000000, appid = 7, inputCb = null, page = "/routes/library/home";
const entry = { get paused() { return reported; }, get update_appid() { return appid; },
  get update_network_bytes_per_second() { return rate; } };
globalThis.window = globalThis;
globalThis.localStorage = { getItem: k => store[k] ?? null, setItem: (k, v) => { store[k] = v; }, removeItem: k => { delete store[k]; } };
globalThis.downloadsStore = { m_DownloadOverview: { get: k => (k === "0" ? entry : null) } };
globalThis.g_PopupManager = { GetPopups: () => [{ window: { location: { get pathname() { return page; } } } }] };
globalThis.SteamClient = {
  Downloads: { EnableAllDownloads: (on, id) => { calls.push((on ? "resume:" : "pause:") + id); paused = !on; rate = on ? 3000000 : 0; } },
  Input: { RegisterForControllerInputMessages: cb => { inputCb = cb; } },
};
const press = () => inputCb(0, 21, true);
const tick = () => window.__droiddeckDlPause.tick();
const report = () => { reported = paused; };
const [script, scenario, flag] = process.argv.slice(1);
if (flag) store.droiddeckDownloadsPaused = "1";
const first = eval(require("fs").readFileSync(script, "utf8"));
if (scenario === "late-report") {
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

    def test_nothing_happens_without_a_download(self):
        self.assertEqual(self.download("nothing-downloading")["calls"], [])

    def test_a_pause_left_by_a_restart_is_undone(self):
        r = self.download("none", flag="1")
        self.assertEqual(r["calls"], ["resume:0"])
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
        ]))


class Target:
    def __init__(self, ident, url, kind="page"):
        self.data = {"id": ident, "type": kind, "url": url, "title": ident,
                     "webSocketDebuggerUrl": "ws://127.0.0.1:1/devtools/page/" + ident}


class HelperTest(unittest.TestCase):
    def helper(self, **env):
        with mock.patch.dict(os.environ, env):
            return LIVE["Helper"]("/steam", 1)

    def test_off_unless_the_session_asks(self):
        helper = self.helper()
        self.assertFalse(helper.ui_lite)
        self.assertFalse(helper.download_pause)
        with mock.patch.dict(helper.sync_ui_lite.__globals__, {"http_get": mock.Mock(side_effect=AssertionError)}):
            helper.sync_ui_lite()
        helper.page = mock.Mock(evaluate=mock.Mock(side_effect=AssertionError))
        helper.sync_download_pause()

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


class SessionTest(unittest.TestCase):
    def software_ui(self, *args):
        function = re.search(r"^dd_software_ui\(\) \{\n.*?^\}\n", SESSION.read_text(), re.M | re.S).group(0)
        return subprocess.run(["bash", "-c", function + 'dd_software_ui "$@"', "-", *args],
                              capture_output=True, text=True, check=True).stdout.strip()

    def test_automatic_follows_the_browser_ui(self):
        self.assertEqual(self.software_ui("-cef-disable-gpu", "-cef-disable-gpu-compositing"), "1")
        self.assertEqual(self.software_ui("-cef-force-gpu", "-cef-use-gl=angle", "-cef-use-angle=vulkan"), "0")
        self.assertEqual(self.software_ui("-cef-force-gpu", "-cef-disable-gpu-compositing"), "0")

    def test_the_helper_starts_after_the_decision(self):
        text = SESSION.read_text()
        decided = text.index('_dd_soft_ui=$(dd_software_ui "${_dd_cef[@]}")')
        self.assertLess(text.index("-cef-disable-gpu -cef-disable-gpu-compositing)"), decided)
        self.assertGreater(text.index('droiddeck-steam-compat "$steam_root"'), decided)
        self.assertIn("DD_STEAM_UI_LITE=${DD_STEAM_UI_LITE:-$_dd_soft_ui}", text)


if __name__ == "__main__":
    unittest.main()
