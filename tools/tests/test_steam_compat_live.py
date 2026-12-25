import json
import os
from pathlib import Path
import runpy
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))
COMPAT = LIVE["COMPAT"]
TOOL = COMPAT["TOOL"]
TOOL_11 = COMPAT["TOOL_11"]

FAKE_STEAM = r"""
const dec = new TextDecoder(), enc = new TextEncoder();
function readVarint(b, at) { let r = 0n, s = 0n, x; do { x = b[at.i++]; r |= BigInt(x & 0x7f) << s; s += 7n; } while (x & 0x80); return r; }
function fields(b) {
  const f = {}, at = { i: 0 };
  while (at.i < b.length) {
    const k = Number(readVarint(b, at)), n = k >> 3, w = k & 7; let v;
    if (w === 0) v = readVarint(b, at);
    else if (w === 1) { v = 0n; for (let j = 0; j < 8; j++) v |= BigInt(b[at.i + j]) << BigInt(8 * j); at.i += 8; }
    else if (w === 2) { const len = Number(readVarint(b, at)); v = b.slice(at.i, at.i + len); at.i += len; }
    else throw new Error("wire " + w);
    (f[n] = f[n] || []).push(v);
  }
  return f;
}
function vint(n, out) { n = BigInt(n); do { let x = Number(n & 0x7fn); n >>= 7n; if (n) x |= 0x80; out.push(x); } while (n); }
function lenField(n, bytes, out) { vint(n * 8 + 2, out); vint(bytes.length, out); for (const x of bytes) out.push(x); }
function reply(eresult, jobid, body, name) {
  const h = [];
  if (jobid !== null) { vint(11 * 8 + 1, h); let n = jobid; for (let i = 0; i < 8; i++) { h.push(Number(n & 0xffn)); n >>= 8n; } }
  if (name) lenField(12, enc.encode(name), h);
  vint(13 * 8, h); vint(eresult, h);
  const out = new Uint8Array(8 + h.length + body.length), dv = new DataView(out.buffer);
  dv.setUint32(0, (0x80000000 | 147) >>> 0, true); dv.setUint32(4, h.length, true);
  out.set(h, 8); out.set(body, 8 + h.length);
  return out.buffer;
}
const state = { mapping: JSON.parse(process.argv[2]), known: JSON.parse(process.argv[3]), log: [], authed: false, notify: [] };
class FakeSocket {
  constructor(url) { this.url = url; this.readyState = 0; state.socket = this; setTimeout(() => { this.readyState = 1; this.onopen(); }, 0); }
  send(buffer) {
    const b = new Uint8Array(buffer), dv = new DataView(buffer.buffer || buffer);
    if (dv.getUint32(0, true) !== ((0x80000000 | 146) >>> 0)) throw new Error("bad emsg");
    const hl = dv.getUint32(4, true), h = fields(b.slice(8, 8 + hl)), body = fields(b.slice(8 + hl));
    const method = dec.decode(h[12][0]), jobid = h[10][0];
    let out = [], result = 1;
    if (method === "TransportAuth.Authenticate#1") {
      state.authed = dec.decode(h[40][0]) === "secret" && dec.decode(body[1][0]) === "secret";
      result = state.authed ? 1 : 5;
    } else if (!state.authed) result = 5;
    else if (method === "CompatManager.GetCompatTools#1" && ["16", "128"].includes(String(body[1][0]))) result = Number(body[1][0]);
    else if (method === "CompatManager.GetCompatTools#1") {
      const app = String(body[1] ? body[1][0] : 0n);
      for (const name of state.known) { const t = []; lenField(1, enc.encode(name), t); lenField(2, enc.encode(name + " shown"), t); lenField(1, t, out); }
      lenField(3, enc.encode(state.mapping[app] || ""), out);
      lenField(4, enc.encode("proton_experimental"), out);
    } else if (method === "CompatManager.SpecifyCompatTool#1") {
      const app = String(body[1] ? body[1][0] : 0n), name = body[2] ? dec.decode(body[2][0]) : "";
      if (app === "17") { setTimeout(() => this.onclose(), 0); return; }
      state.mapping[app] = name; state.log.push(app + "=" + name);
      setTimeout(() => this.onmessage({ data: reply(1, null, new Uint8Array(0), "CompatManager.NotifyStateChanged#1") }), 0);
    } else result = 2;
    const delay = method === "CompatManager.GetCompatTools#1" && result !== 16 ? 8 - Number(jobid % 8n) : 0;
    setTimeout(() => this.onmessage({ data: reply(result, jobid, Uint8Array.from(out)) }), delay);
  }
  close() {}
}
globalThis.window = globalThis;
globalThis.WebSocket = FakeSocket;
globalThis.SteamClient = { WebUITransport: { GetTransportInfo: async () => ({ portClientdll: 4242, authKeyClientdll: "secret" }) } };
window.droiddeckCompatChanged = (n) => state.notify.push(n);
const install = require("fs").readFileSync(process.argv[4], "utf8");
(async () => {
  if (eval(install) !== "installed" || eval(install) !== "present") throw new Error("install is not idempotent");
  const c = window.__droiddeckCompat;
  const before = await c.get(0);
  const sendAssignment = state.socket.send.bind(state.socket);
  let overlap = false;
  state.socket.send = data => { if (c.pending.size > 1) overlap = true; sendAssignment(data); };
  const assigning = c.set(0, "droiddeck-proton-11-arm64", "assigned");
  if ((await c.resume()).receipt !== "assigned") throw new Error("missing assignment receipt");
  await assigning;
  if (overlap) throw new Error("reattachment read before the assignment settled");
  state.socket.send = sendAssignment;
  await c.set(42, "", "cleared");
  const after = await c.many(["0", "42", "43", "128"]);
  const ids = Array.from({length: 19}, (_, i) => String(200 + i));
  for (const id of ids) state.mapping[id] = "tool-" + id;
  let peak = 0;
  const send = state.socket.send.bind(state.socket);
  state.socket.send = data => { peak = Math.max(peak, c.pending.size); send(data); };
  const selected = await c.many(ids);
  if (peak !== 8 || c.pending.size || ids.some(id => selected[id] !== state.mapping[id]))
    throw new Error("incorrect batching or reply attribution");
  const timedOut = await c.many(["16", ...ids]).then(() => null, (e) => e.eresult);
  if (c.pending.size) throw new Error("a failed batch left sibling reads in flight");
  const abandoned = c.many(ids).then(() => false, () => true);
  await Promise.resolve();
  if (c.pending.size !== 8) throw new Error("abandoned page did not start");
  const seq = c.seq;
  await c.resume();
  if (!await abandoned || c.pending.size || c.seq !== seq + 1 || peak > 8)
    throw new Error("reattachment overlapped or continued an abandoned page");
  if (await c.set(17, "missing-reply", "lost") !== false || c.pending.size || (await c.resume()).receipt !== "cleared")
    throw new Error("closed transport did not report an uncertain assignment");
  if (!await c.offers(42, state.known[0]) || await c.offers(42, "missing") || await c.offers(128, state.known[0]) ||
      await c.offers(16, state.known[0]).then(() => 0, (e) => e.eresult) !== 16)
    throw new Error("wrong answer to whether a game lists a tool");
  delete c.resume;
  delete c.offers;
  if (eval(install) !== "present" || window.__droiddeckCompat !== c || (await c.resume()).selected !== state.mapping[0] ||
      !await c.offers(42, state.known[0]))
    throw new Error("could not reattach to the previous transport");
  await new Promise((r) => setTimeout(r, 10));
  console.log(JSON.stringify({ before, after, timedOut, log: state.log, notify: state.notify, url: state.socket.url }));
})().catch((e) => { console.error(e.stack || String(e)); process.exit(1); });
"""


class FakePage:
    def __init__(self, mapping, known, refused=(), own=()):
        self.mapping = dict(mapping)
        self.known = list(known)
        self.own = list(own)  # listed for a game, never among the general tools
        self.refused = set(refused)
        self.receipt = None
        self.sets = []

    def compat(self, call):
        name, _, args = call.partition("(")
        args = json.loads("[%s]" % args[:-1])
        if name == "resume":
            return dict(self.compat("get(0)"), receipt=self.receipt)
        if name == "get":
            if args[0] and str(args[0]) in self.refused:
                raise RuntimeError("GetCompatTools %s failed (128)" % args[0])
            return {"selected": self.mapping.get(str(args[0]), ""), "fallback": "proton_experimental",
                    "tools": self.known}
        if name == "offers":
            return str(args[0]) not in self.refused and args[1] in self.known + self.own
        if name == "many":
            return {app: self.mapping.get(app, "") for app in args[0] if app not in self.refused}
        if name == "set":
            if str(args[0]) in self.refused:
                raise RuntimeError("SpecifyCompatTool %s failed (128)" % args[0])
            self.mapping[str(args[0])] = args[1]
            self.receipt = args[2] if len(args) > 2 else None
            self.sets.append((str(args[0]), args[1]))
            return True
        raise AssertionError(call)


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class PageScriptTest(unittest.TestCase):
    def test_vr_games_wait_for_steamvr_and_preserve_the_original_launch(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "vr.js"
            script.write_text(LIVE["VR_JS"])
            harness = Path(__file__).with_name("steam_vr_launch_harness.js")
            result = subprocess.run(["node", str(harness), str(script)],
                                    capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_tool_installs_skip_only_their_own_install_dialog(self):
        harness_source = r"""
const assert = require('assert');
globalThis.window = globalThis;
const script = require('fs').readFileSync(process.argv[2], 'utf8');
globalThis.SteamClient = { Installs: {}, Downloads: {} };
assert.throws(() => eval(script), /install calls are not ready/);
const opened = [], queued = [];
let wizard = null, continued = 0;
globalThis.SteamClient = {
  Installs: {
    OpenInstallWizard(apps, client) { opened.push([apps, client]); },
    RegisterForShowInstallWizard(callback) { assert.strictEqual(wizard, null); wizard = callback; return { unregister() {} }; },
    ContinueInstall() { continued++; },
  },
  Downloads: { QueueAppUpdate(app, client) { queued.push([app, client]); } },
};
assert.strictEqual(eval(script), 'installed');
assert.strictEqual(eval(script), 'present');
const tools = window.__droiddeckTools;
wizard({ eInstallState: 7, currentAppID: 4183110 });
assert.strictEqual(continued, 0);
tools.install(4183110);
assert.deepStrictEqual(opened, [[[4183110], '0']]);
wizard({ eInstallState: 8, currentAppID: 4183110 });
wizard({ eInstallState: 7, currentAppID: 892970 });
assert.strictEqual(continued, 0);
wizard({ eInstallState: 7, currentAppID: 4183110 });
wizard({ eInstallState: 7, currentAppID: 4183110 });
assert.strictEqual(continued, 1);
tools.install(3127680, 1628350, 4183110);
assert.deepStrictEqual(opened.slice(1), [[[3127680, 1628350, 4183110], '0']]);
wizard({ eInstallState: 5, currentAppID: 3127680 });
wizard({ eInstallState: 7, currentAppID: 3127680 });
assert.strictEqual(continued, 2);
wizard({ eInstallState: 7, currentAppID: 1628350 });
wizard({ eInstallState: 7, currentAppID: 4183110 });
assert.strictEqual(continued, 2);
tools.update(4427310);
assert.deepStrictEqual(queued, [[4427310, '0']]);
"""
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "tools.js"
            script.write_text(LIVE["TOOLS_JS"])
            harness = Path(tmp) / "harness.js"
            harness.write_text(harness_source)
            result = subprocess.run(["node", str(harness), str(script)], capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_steamvr_library_launch_uses_binding_and_other_games_pass_through(self):
        harness_source = r"""
const assert = require('assert');
globalThis.window = globalThis;
const calls = [], requests = [];
const apps = { RunGame(...args) { assert.strictEqual(this, apps); calls.push(args); return 'native'; } };
globalThis.SteamClient = { Apps: apps };
window.droiddeckLaunchSteamVr = id => requests.push(id);
const script = require('fs').readFileSync(process.argv[2], 'utf8');
assert.strictEqual(eval(script), 'installed');
assert.strictEqual(eval(script), 'present');
assert.strictEqual(apps.RunGame('250820', '', -1, 100), undefined);
apps.RunGame(250820, '', -1, 100);
assert.deepStrictEqual(requests, ['250820', '250820']);
assert.deepStrictEqual(calls, []);
assert.strictEqual(apps.RunGame('611670', 'custom args', -1, 100), 'native');
assert.strictEqual(apps.RunGame('2508200', '', -1, 100), 'native');
delete window.droiddeckLaunchSteamVr;
assert.strictEqual(apps.RunGame('250820', '', -1, 100), 'native');
assert.deepStrictEqual(calls, [['611670', 'custom args', -1, 100], ['2508200', '', -1, 100], ['250820', '', -1, 100]]);
"""
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "vr.js"
            script.write_text(LIVE["VR_JS"])
            harness = Path(tmp) / "test.js"
            harness.write_text(harness_source)
            result = subprocess.run(["node", str(harness), str(script)],
                                    capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_transport_framing_auth_and_notifications(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "install.js"
            script.write_text(LIVE["INSTALL_JS"])
            harness = Path(tmp) / "harness.js"
            harness.write_text(FAKE_STEAM)
            result = subprocess.run(["node", str(harness), json.dumps({"0": TOOL, "42": "proton_experimental"}),
                                     json.dumps([TOOL, TOOL_11, "proton_experimental"]), str(script)],
                                    capture_output=True, text=True, timeout=60)
            self.assertEqual(result.returncode, 0, result.stderr)
            out = json.loads(result.stdout)
            self.assertEqual(out["url"], "ws://127.0.0.1:4242/transportsocket/")
            self.assertEqual(out["before"], {"selected": TOOL, "fallback": "proton_experimental", "tools": [TOOL, TOOL_11, "proton_experimental"]})
            self.assertEqual(out["after"], {"0": TOOL_11, "42": "", "43": ""})
            self.assertEqual(out["timedOut"], 16)
            self.assertEqual(out["log"], ["0=" + TOOL_11, "42="])
            self.assertEqual(out["notify"], ["1", "2"])


class DevtoolsHttpTest(unittest.TestCase):
    def test_call_deadline_bounds_a_partial_websocket_frame(self):
        import socket
        left, right = socket.socketpair()
        with left, right:
            left.settimeout(1)
            ws = LIVE["WebSocket"].__new__(LIVE["WebSocket"])
            ws.sock, ws.buffer = left, b""
            page = LIVE["Page"].__new__(LIVE["Page"])
            page.ws, page.events, page.next_id = ws, [], 0
            right.sendall(b"\x81\x7e\x00\x80{")
            with self.assertRaisesRegex(LIVE["Closed"], "timed out"):
                page.call("Runtime.evaluate", timeout=0.05)

    def test_a_kept_alive_answer_is_read_to_its_length(self):
        import socket
        import threading
        server = socket.socket()
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        port = server.getsockname()[1]
        body = json.dumps([{"title": "other"}, {"title": "SharedJSContext", "webSocketDebuggerUrl": "ws://127.0.0.1:%d/devtools/page/AB" % port}]).encode()
        done = threading.Event()

        def answer():
            conn, _ = server.accept()
            conn.recv(4096)
            conn.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: %d\r\n\r\n" % len(body) + body)
            done.wait(10)
            conn.close()
            server.close()

        thread = threading.Thread(target=answer)
        thread.start()
        try:
            self.assertEqual(LIVE["shared_context"](port), "/devtools/page/AB")
        finally:
            done.set()
            thread.join()


class ReconcileTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        base = Path(self.tmp.name)
        self.steam = base / "Steam"
        for name in COMPAT["SOURCES"]:
            (self.steam / "steamapps/common" / name / "files/bin-arm64").mkdir(parents=True)
        for app in ("10", "11"):
            (self.steam / ("steamapps/appmanifest_%s.acf" % app)).write_text("")
        self.state = base / "compat"
        self.state.mkdir()
        COMPAT["main"].__globals__["COMPAT_DIR"] = str(self.state)
        COMPAT["main"].__globals__["LABEL_FILE"] = str(base / "no-label")
        self.addCleanup(COMPAT["main"].__globals__.__setitem__, "COMPAT_DIR", COMPAT["COMPAT_DIR"])
        self.helper = LIVE["Helper"](str(self.steam), 1)

    def reconcile(self, page):
        self.helper.page = page
        self.helper.reconcile()
        return json.loads((self.state / "state.json").read_text())

    def test_new_install_gets_the_default_live(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": "proton_experimental"}, [TOOL, TOOL_11])
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("11", TOOL)])
        self.assertEqual(state["auto"], {"10": TOOL, "11": TOOL})
        self.assertTrue(state["live"])
        self.assertEqual(self.helper.installed, ["10", "11"])

    def test_library_metadata_is_dropped_only_while_a_game_runs(self):
        helper_class = LIVE["Helper"]
        cache = LIVE["COMPAT"]["APPINFO_CACHE"]
        self.addCleanup(cache.clear)
        for running in (False, True):
            helper = helper_class(self.steam, 1)
            helper.valve_names = None
            cache["/appinfo.vdf"] = (0, {}, None, None)
            with mock.patch.dict(LIVE["COMPAT"], game_running=lambda: running, valve_proton_needed=lambda *_: [],
                                 tool_downloads=lambda *_: []):
                helper.ensure_tools()
            self.assertEqual(bool(cache), not running)

    def test_large_library_reads_all_pages_before_writing(self):
        apps = [str(i) for i in range(10000, 10300)]
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        reads = []
        original = page.compat

        def compat(call):
            if call.startswith("many("):
                self.assertEqual(page.sets, [])
                reads.append(json.loads(call[5:-1]))
            return original(call)

        page.compat = compat
        with mock.patch.dict(COMPAT, valve_picks=lambda root: apps):
            self.reconcile(page)
        self.assertEqual([len(batch) for batch in reads], [128, 128, 46])
        self.assertEqual([app for batch in reads for app in batch], ["10", "11"] + apps)
        self.assertTrue(page.sets)

    def test_slow_page_does_not_overwrite_a_new_steam_selection(self):
        page = FakePage({"0": TOOL, "11": "proton_experimental"}, [TOOL, TOOL_11])
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            if call.startswith("many(") and "11" not in json.loads(call[5:-1]):
                page.mapping["11"] = TOOL_11
                clock.monotonic.return_value = 31
            return original(call)

        page.compat = compat
        apps = [str(i) for i in range(10000, 10128)]
        with mock.patch.dict(COMPAT, valve_picks=lambda root: apps), mock.patch.dict(
                self.helper.reconcile.__globals__, time=clock):
            self.helper.page = page
            self.assertIs(self.helper.reconcile(), False)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping["11"], TOOL_11)
        self.assertFalse((self.state / "state.json").exists())
        page.compat = original
        state = self.reconcile(page)
        self.assertEqual(state["auto"], {"10": TOOL})
        self.assertEqual(page.mapping["11"], TOOL_11)

    def test_failed_later_read_does_not_apply_a_partial_library(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": "proton_experimental"}, [TOOL, TOOL_11])
        original = page.compat
        pages = []

        def compat(call):
            if call.startswith("many("):
                pages.append(call)
                if len(pages) == 2:
                    raise TimeoutError("second page")
            return original(call)

        page.compat = compat
        apps = [str(i) for i in range(10000, 10128)]
        with mock.patch.dict(COMPAT, valve_picks=lambda root: apps):
            with self.assertRaisesRegex(TimeoutError, "second page"):
                self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertFalse((self.state / "state.json").exists())

    def test_slow_page_rechecks_default_and_all_writes_before_assigning(self):
        apps = [str(i) for i in range(10000, 10128)]
        page = FakePage({"0": TOOL}, [TOOL, TOOL_11])
        calls = []
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            if call.startswith("many("):
                self.assertEqual(page.sets, [])
                calls.append(json.loads(call[5:-1]))
                clock.monotonic.return_value = 31
                if len(calls) == 4:
                    page.mapping["0"] = TOOL_11
            return original(call)

        page.compat = compat
        with mock.patch.dict(COMPAT, valve_picks=lambda root: apps), mock.patch.dict(
                self.helper.reconcile.__globals__, time=clock):
            self.helper.page = page
            self.assertIs(self.helper.reconcile(), False)
        self.assertEqual([len(ids) for ids in calls], [128, 2, 128, 3])
        self.assertEqual(page.sets, [])
        self.assertFalse((self.state / "state.json").exists())

    def test_a_linux_store_shortcut_stays_on_the_linux_tool_live(self):
        listing = Path(self.tmp.name) / "added.json"
        listing.write_text(json.dumps([{"appid": 3723230429, "exe": "/root/Games/Stores/Humble/W/W.x86", "linux": True},
                                       {"appid": 2147483650, "exe": "/root/Games/Stores/Humble/E/E.exe"}]))
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, "3723230429": "droiddeck-fex", "2147483650": TOOL}, [TOOL, TOOL_11])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL, "3723230429": TOOL, "2147483650": TOOL}}))
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(listing)}):
            self.reconcile(page)
        self.assertEqual(page.mapping["3723230429"], "droiddeck-fex")
        self.assertEqual(page.mapping["2147483650"], TOOL)
        self.assertNotIn(("3723230429", TOOL), page.sets)

    def test_a_linux_shortcut_set_to_proton_goes_back_to_the_linux_tool(self):
        listing = Path(self.tmp.name) / "added.json"
        listing.write_text(json.dumps([{"appid": 3723230429, "exe": "/x/W.x86", "linux": True}]))
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, "3723230429": TOOL}, [TOOL, TOOL_11])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL, "3723230429": TOOL}}))
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(listing)}):
            self.reconcile(page)
        self.assertEqual(page.mapping["3723230429"], "droiddeck-fex")

    def test_a_shortcut_switched_from_its_linux_build_goes_back_to_proton(self):
        listing = Path(self.tmp.name) / "added.json"
        listing.write_text(json.dumps([{"appid": 3723230429, "exe": "/x/W.exe"}]))
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, "3723230429": "droiddeck-fex", "4000": "droiddeck-fex"}, [TOOL, TOOL_11])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "linux": ["3723230429"]}))
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(listing)}):
            state = self.reconcile(page)
        self.assertEqual(page.mapping["3723230429"], TOOL)
        self.assertEqual(page.mapping["4000"], "droiddeck-fex")
        self.assertEqual(state["linux"], [])
        self.assertEqual(state["auto"].get("3723230429"), TOOL)

    def test_a_refused_linux_shortcut_keeps_its_record_until_steam_answers(self):
        listing = Path(self.tmp.name) / "added.json"
        listing.write_text(json.dumps([{"appid": 3723230429, "exe": "/x/W.exe"}]))
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "linux": ["3723230429"]}))
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(listing)}):
            refused = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, "3723230429": "droiddeck-fex"}, [TOOL, TOOL_11], refused={"3723230429"})
            state = self.reconcile(refused)
            self.assertEqual(state["linux"], ["3723230429"])
            page = FakePage(refused.mapping, [TOOL, TOOL_11])
            state = self.reconcile(page)
        self.assertEqual(page.mapping["3723230429"], TOOL)
        self.assertEqual(state["linux"], [])

    def test_without_a_listing_the_linux_record_is_kept(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, "3723230429": "droiddeck-fex"}, [TOOL, TOOL_11])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "linux": ["3723230429"]}))
        with mock.patch.dict(os.environ, {}, clear=False):
            os.environ.pop("DD_ADDED_GAMES", None)
            state = self.reconcile(page)
        self.assertEqual(page.mapping["3723230429"], "droiddeck-fex")
        self.assertEqual(state["linux"], ["3723230429"])

    def mac_reconcile(self, listed, mapping, own=("machlator",), refused=(), **state):
        listing = Path(self.tmp.name) / "added.json"
        listing.write_text(json.dumps([dict({"appid": 3723230429, "exe": "/x/Game"}, **listed)]))
        page = FakePage(dict({"0": TOOL, "10": TOOL, "11": TOOL}, **mapping), [TOOL, TOOL_11], refused=refused, own=own)
        (self.state / "state.json").write_text(json.dumps(dict({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}}, **state)))
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(listing)}):
            return page, self.reconcile(page)

    def test_a_macos_build_runs_under_machlator_whatever_was_picked_before(self):
        for before in (TOOL, TOOL_11, "machlator"):
            page, state = self.mac_reconcile({"mac": True}, {"3723230429": before})
            self.assertEqual(page.mapping["3723230429"], "machlator")
            self.assertEqual(state["mac"], ["3723230429"])

    def test_a_macos_build_runs_under_machlator_over_the_proton_saved_for_the_game(self):
        (self.state / "games.json").write_text(json.dumps({"version": 1, "games": {"3723230429": {"valve": True, "dir": "Proton 11.0 (ARM64)"}}}))
        page, _ = self.mac_reconcile({"mac": True}, {"3723230429": TOOL_11})
        self.assertEqual(page.mapping["3723230429"], "machlator")
        page.sets.clear()
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(Path(self.tmp.name) / "added.json")}):
            self.reconcile(page)
        self.assertEqual(page.sets, [])

    def test_a_macos_build_the_client_refuses_does_not_fail_the_sync(self):
        page, _ = self.mac_reconcile({"mac": True}, {"3723230429": TOOL}, refused={"3723230429"})
        self.assertEqual(page.mapping["3723230429"], TOOL)

    def test_a_shortcut_switched_from_its_macos_build_goes_back_to_proton(self):
        page, state = self.mac_reconcile({}, {"3723230429": "machlator", "4000": "machlator"}, mac=["3723230429"])
        self.assertEqual(page.mapping["3723230429"], TOOL)
        self.assertEqual(page.mapping["4000"], "machlator")
        self.assertEqual(state["mac"], [])

    def test_a_macos_assignment_made_before_a_later_write_failed_is_still_released(self):
        listing = Path(self.tmp.name) / "added.json"
        games = [{"appid": app, "exe": "/x/Game"} for app in (3723230429, 3723230430)]
        listing.write_text(json.dumps([dict(game, mac=True) for game in games]))
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, "3723230429": TOOL, "3723230430": TOOL}, [TOOL, TOOL_11], own=["machlator"])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}}))
        original = page.compat

        def compat(call):
            if call.startswith("set(3723230430,"):
                raise LIVE["Closed"]("gone")
            return original(call)

        page.compat = compat
        with mock.patch.dict(os.environ, {"DD_ADDED_GAMES": str(listing)}):
            with self.assertRaises(LIVE["Closed"]):
                self.reconcile(page)
            self.assertEqual(page.mapping["3723230429"], "machlator")
            listing.write_text(json.dumps(games))
            page.compat = original
            state = self.reconcile(page)
        self.assertEqual(page.mapping["3723230429"], TOOL)
        self.assertEqual(state["mac"], [])

    def test_a_client_that_does_not_know_machlator_yet_is_not_told_to_use_it(self):
        page, _ = self.mac_reconcile({"mac": True}, {"3723230429": TOOL}, own=())
        self.assertEqual(page.mapping["3723230429"], TOOL)

    def test_an_app_the_client_refuses_is_dropped_instead_of_failing_the_sync(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": "proton_experimental"}, [TOOL, TOOL_11], refused={"1628350"})
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "1628350": TOOL}}))
        (self.state / "games.json").write_text(json.dumps({"version": 1, "games": {"1628350": {"valve": True, "dir": "Proton 11.0 (ARM64)"}}}))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("11", TOOL)])
        self.assertEqual(state["auto"], {"10": TOOL, "11": TOOL})

    def test_a_refused_apps_native_choice_is_kept(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11], refused={"20"})
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["20"]}))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(state["native_choices"], ["20"])

    def test_app_request_moves_the_default_and_followers(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": "GE-Proton11-7"}, [TOOL, TOOL_11])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL}}))
        (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("0", TOOL_11), ("10", TOOL_11)])
        self.assertEqual((state["default"], state["source"], state["applied"]), (TOOL_11, "app", 7))
        self.assertEqual(page.mapping["11"], "GE-Proton11-7")

    def test_rejected_first_write_keeps_the_default_request_pending(self):
        page = FakePage({"0": TOOL, "10": TOOL}, [TOOL, TOOL_11], ["0"])
        (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        with self.assertRaisesRegex(RuntimeError, "SpecifyCompatTool 0"):
            self.reconcile(page)
        page.refused.clear()
        state = self.reconcile(page)
        self.assertEqual((page.mapping["0"], page.mapping["10"], state["applied"]), (TOOL_11, TOOL_11, 7))

    def test_failed_later_write_keeps_inferred_followers_for_retry(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                raise RuntimeError("last write")
            return original(call)

        page.compat = compat
        with self.assertRaisesRegex(RuntimeError, "last write"):
            self.reconcile(page)
        self.assertEqual(json.loads((self.state / "state.json").read_text())["auto"], {"10": TOOL_11, "11": TOOL})
        page.compat = original
        state = self.reconcile(page)
        self.assertEqual(state["auto"], {"10": TOOL_11, "11": TOOL_11})
        self.assertEqual(page.sets, [("0", TOOL_11), ("10", TOOL_11), ("11", TOOL_11)])

    def test_lost_assignment_reply_rechecks_ownership_after_reattaching(self):
        for failed, error in (("10", TimeoutError), ("11", LIVE["Closed"]), ("11", ConnectionResetError)):
            with self.subTest(failed=failed, error=error):
                (self.state / "state.json").unlink(missing_ok=True)
                (self.state / "request.json").unlink(missing_ok=True)
                page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
                self.reconcile(page)
                (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
                original = page.compat

                def compat(call):
                    result = original(call)
                    if call.startswith("set(" + failed + ","):
                        raise error("reply lost")
                    return result

                page.compat = compat
                with self.assertRaisesRegex(error, "reply lost"):
                    self.reconcile(page)
                self.assertEqual(page.mapping[failed], TOOL_11)
                resumed = FakePage(page.mapping, page.known)
                resumed.receipt = page.receipt
                state = self.reconcile(resumed)
                self.assertEqual(state["auto"], {"10": TOOL_11, "11": TOOL_11})
                self.assertNotIn((failed, TOOL_11), resumed.sets)
                resumed.mapping["0"] = TOOL
                self.reconcile(resumed)
                self.assertEqual((resumed.mapping["10"], resumed.mapping["11"]), (TOOL, TOOL))

    def test_unconfirmed_assignment_that_never_arrived_is_retried(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.reconcile(page)
        (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        original = page.compat
        page.compat = lambda call: False if call.startswith("set(11,") else original(call)
        with self.assertRaises(LIVE["Closed"]):
            self.reconcile(page)
        page.compat = original
        self.assertEqual(page.mapping["11"], TOOL)
        self.assertEqual(self.reconcile(page)["auto"]["11"], TOOL_11)
        self.assertEqual(page.sets.count(("11", TOOL_11)), 1)

    def test_recovery_survives_a_refused_selection_and_an_unrelated_write(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.reconcile(page)
        page.mapping["0"] = TOOL_11
        original = page.compat

        def compat(call):
            result = original(call)
            if call.startswith("set(10,"):
                raise TimeoutError("reply lost")
            return result

        page.compat = compat
        with self.assertRaisesRegex(TimeoutError, "reply lost"):
            self.helper.reconcile()
        page.compat = original
        page.refused.add("10")
        self.reconcile(page)
        self.assertEqual(page.mapping["11"], TOOL_11)
        page.refused.clear()
        self.assertEqual(self.reconcile(page)["auto"]["10"], TOOL_11)
        page.mapping["0"] = TOOL
        self.reconcile(page)
        self.assertEqual(page.mapping["10"], TOOL)

    def test_a_manual_pin_equal_to_a_failed_first_assignment_is_not_owned(self):
        page = FakePage({"0": TOOL_11, "11": TOOL_11}, [TOOL, TOOL_11])
        original = page.compat
        page.compat = lambda call: False if call.startswith("set(10,") else original(call)
        with self.assertRaises(LIVE["Closed"]):
            self.reconcile(page)
        page.compat = original
        page.mapping["10"] = TOOL_11
        self.assertNotIn("10", self.reconcile(page)["auto"])
        page.mapping["0"] = TOOL
        self.reconcile(page)
        self.assertEqual(page.mapping["10"], TOOL_11)

    def test_failed_assignment_does_not_take_ownership_of_a_different_selection(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11, "GE-Proton11-7"])
        self.reconcile(page)
        (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                raise TimeoutError("reply lost")
            return original(call)

        page.compat = compat
        with self.assertRaisesRegex(TimeoutError, "reply lost"):
            self.reconcile(page)
        page.compat = original
        page.mapping["11"] = "GE-Proton11-7"
        state = self.reconcile(page)
        self.assertNotIn("11", state["auto"])
        self.assertEqual(page.mapping["11"], "GE-Proton11-7")
        page.mapping.update({"11": TOOL_11, "0": TOOL})
        self.reconcile(page)
        self.assertEqual(page.mapping["11"], TOOL_11)

    def test_timeout_after_first_assignment_retries_without_losing_ownership(self):
        page = FakePage({"0": TOOL}, [TOOL, TOOL_11])
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            if call.startswith("set(10,"):
                clock.monotonic.return_value = 32
            if call.startswith("many(") and json.loads(call[5:-1]) == ["11", "0"]:
                raise TimeoutError("Steam is busy")
            return original(call)

        self.helper.page = page
        page.compat = compat
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            self.assertIs(self.helper.reconcile(), False)
        self.assertEqual(page.sets, [("10", TOOL)])
        self.assertEqual(json.loads((self.state / "state.json").read_text())["auto"], {"10": TOOL})
        page.compat = original
        self.assertEqual(self.reconcile(page)["auto"], {"10": TOOL, "11": TOOL})

    def test_planning_time_counts_toward_validation(self):
        page = FakePage({"0": TOOL}, [TOOL, TOOL_11])
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        plan = COMPAT["plan_mapping"]

        def slow_plan(*args, **kwargs):
            clock.monotonic.return_value = 31
            page.mapping["11"] = TOOL_11
            return plan(*args, **kwargs)

        with mock.patch.dict(COMPAT, plan_mapping=slow_plan), mock.patch.dict(
                self.helper.reconcile.__globals__, time=clock):
            self.helper.page = page
            self.assertIs(self.helper.reconcile(), False)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping["11"], TOOL_11)

    def test_slow_recheck_detects_selection_changed_after_first_validation_page(self):
        page = FakePage({"0": TOOL}, [TOOL, TOOL_11])
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        batches = []

        def compat(call):
            if call.startswith("many("):
                batches.append(json.loads(call[5:-1]))
                clock.monotonic.return_value = 31
                if len(batches) == 4:
                    page.mapping["10"] = TOOL_11
            return original(call)

        page.compat = compat
        apps = [str(i) for i in range(10000, 10128)]
        with mock.patch.dict(COMPAT, valve_picks=lambda root: apps), mock.patch.dict(
                self.helper.reconcile.__globals__, time=clock):
            self.helper.page = page
            self.assertIs(self.helper.reconcile(), False)
        self.assertEqual(page.mapping["10"], TOOL_11)
        self.assertEqual(page.sets, [])

    def test_slow_follower_rechecks_the_default_after_an_earlier_write(self):
        page = FakePage({"0": TOOL}, [TOOL, TOOL_11])
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            result = original(call)
            if call.startswith("many("):
                clock.monotonic.return_value = 31
            if call.startswith("set(10,"):
                page.mapping["0"] = TOOL_11
            return result

        page.compat = compat
        self.helper.page = page
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            self.assertFalse(self.helper.reconcile())
        self.assertEqual(page.sets, [("10", TOOL)])
        self.assertEqual(self.reconcile(page)["auto"], {"10": TOOL_11, "11": TOOL_11})

    def test_slow_follower_accepts_an_acknowledged_default_change(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.reconcile(page)
        (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        clock = mock.Mock()
        clock.monotonic.side_effect = [0, 31]
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            self.assertTrue(self.helper.reconcile())
        self.assertEqual(page.sets, [("0", TOOL_11), ("10", TOOL_11), ("11", TOOL_11)])

    def test_a_steam_menu_change_is_mirrored(self):
        page = FakePage({"0": TOOL_11, "10": TOOL}, [TOOL, TOOL_11])
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"10": TOOL}}))
        state = self.reconcile(page)
        self.assertEqual((state["default"], state["source"]), (TOOL_11, "steam"))
        self.assertEqual(page.sets, [("10", TOOL_11), ("11", TOOL_11)])

    def test_a_tool_the_client_has_not_loaded_waits_for_a_restart(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL])
        (self.state / "request.json").write_text(json.dumps({"seq": 3, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual((state["pending"], state.get("applied", 0)), (TOOL_11, 0))
        self.assertTrue(self.helper.request_waiting())

    def test_per_game_customize_and_inherit_apply_live(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL_11}, [TOOL, TOOL_11])
        (self.state / "games.json").write_text(json.dumps({
            "version": 1,
            "games": {
                "10": {"valve": True, "dir": "Proton 11.0 (ARM64)"},
                "11": None,
            },
        }))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("10", TOOL_11), ("11", TOOL)])
        self.assertEqual(state["auto"], {"11": TOOL})

    def test_native_arm64_title_drops_auto_proton_once_and_keeps_explicit_choices(self):
        (self.steam / "steamapps/appmanifest_11.acf").unlink()
        (self.state / "state.json").write_text(json.dumps({
            "default": TOOL,
            "auto": {"10": TOOL},
        }))
        page = FakePage({"0": TOOL, "10": TOOL}, [TOOL, TOOL_11])
        original_native_targets = COMPAT["native_targets"]
        COMPAT["native_targets"] = lambda _root, _apps: {"10": None}
        try:
            state = self.reconcile(page)
            self.assertEqual(page.sets, [("10", "")])
            self.assertEqual(page.mapping["10"], "")
            self.assertEqual(state["auto"], {})

            page.sets.clear()
            self.reconcile(page)
            self.assertEqual(page.sets, [])

            (self.state / "games.json").write_text(json.dumps({
                "version": 1,
                "games": {"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}},
            }))
            state = self.reconcile(page)
            self.assertEqual(page.sets, [("10", TOOL_11)])
            self.assertEqual(page.mapping["10"], TOOL_11)
            self.assertEqual(state["auto"], {})
            (self.state / "games.json").unlink()

            page.sets.clear()
            page.mapping["10"] = "steamlinuxruntime_arm64"
            self.reconcile(page)
            self.assertEqual(page.mapping["10"], "steamlinuxruntime_arm64")
            self.assertEqual(page.sets, [])

            page.mapping["10"] = TOOL_11
            self.reconcile(page)
            self.assertEqual(page.mapping["10"], TOOL_11)
            self.assertEqual(page.sets, [])

            page.mapping["10"] = COMPAT["FEX_TOOL"]
            self.reconcile(page)
            self.assertEqual(page.mapping["10"], COMPAT["FEX_TOOL"])
            self.assertEqual(page.sets, [])

            page.mapping["10"] = "GE-Proton11-7"
            self.reconcile(page)
            self.assertEqual(page.mapping["10"], "GE-Proton11-7")
            self.assertEqual(page.sets, [])
        finally:
            COMPAT["native_targets"] = original_native_targets

    def test_factorio_native_choice_survives_inherited_live_selection_and_restart(self):
        app = "427520"
        (self.steam / ("steamapps/appmanifest_%s.acf" % app)).write_text("")
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        (self.state / "state.json").write_text(json.dumps({
            "default": TOOL,
            "auto": {app: TOOL},
        }))

        original_native_targets = COMPAT["native_targets"]
        COMPAT["native_targets"] = lambda _root, apps: {
            app: COMPAT["NATIVE_CHOICE"]
        } if app in apps else {}
        try:
            page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, app: "proton"}, [TOOL, TOOL_11])
            state = self.reconcile(page)
            self.assertEqual(page.sets, [])
            self.assertEqual(state["auto"], {})
            self.assertEqual(state["native_choices"], [app])
            self.assertEqual(COMPAT["read_config_mapping"](str(config)), {"0": TOOL})

            page.sets.clear()
            state = self.reconcile(page)
            self.assertEqual(page.sets, [])
            self.assertEqual(state["native_choices"], [app])
            restarted = LIVE["Helper"](str(self.steam), 1)
            restarted.page = page
            restarted.reconcile()
            state = json.loads((self.state / "state.json").read_text())
            self.assertEqual(page.sets, [])
            self.assertEqual(state["native_choices"], [app])

            config.write_text(
                '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
                '"CompatToolMapping" { "0" { "name" "%s" } '
                '"%s" { "name" "GE-Proton11-7" } } } } } }' % (TOOL, app))
            page.mapping[app] = "GE-Proton11-7"
            state = self.reconcile(page)
            self.assertEqual(page.mapping[app], "GE-Proton11-7")
            self.assertEqual(page.sets, [])
            self.assertEqual(state["native_choices"], [])

            for choice in ("steamlinuxruntime", COMPAT["FEX_TOOL"], TOOL_11):
                (self.state / "state.json").write_text(json.dumps({
                    "default": TOOL,
                    "auto": {},
                    "native_choices": [app],
                }))
                config.write_text(
                    '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
                    '"CompatToolMapping" { "0" { "name" "%s" } '
                    '"%s" { "name" "%s" } } } } } }' % (TOOL, app, choice))
                page.mapping[app] = choice
                page.sets.clear()
                state = self.reconcile(page)
                self.assertEqual(page.mapping[app], choice)
                self.assertEqual(page.sets, [])
                self.assertEqual(state["native_choices"], [], choice)
        finally:
            COMPAT["native_targets"] = original_native_targets

    def test_saved_native_choice_survives_live_restart_without_manifest_or_appinfo(self):
        app = "452280"
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        (self.state / "state.json").write_text(json.dumps({
            "default": TOOL,
            "auto": {},
            "native_choices": [app],
        }))

        original_native_targets = COMPAT["native_targets"]
        COMPAT["native_targets"] = lambda _root, _apps: {}
        try:
            page = FakePage({"0": TOOL, app: "proton"}, [TOOL, TOOL_11])
            state = self.reconcile(page)
            self.assertNotIn(app, self.helper.installed)
            self.assertEqual(state["native_choices"], [app])
            self.assertNotIn(app, state["auto"])
            self.assertNotIn((app, TOOL), page.sets)
            self.assertEqual(COMPAT["read_config_mapping"](str(config)), {"0": TOOL})

            config.write_text('"InstallConfigStore" { "Software" { "Other" {} } }')
            state = self.reconcile(page)
            self.assertEqual(state["native_choices"], [app])
            self.assertNotIn((app, TOOL), page.sets)

            config.write_text(
                '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
                '"CompatToolMapping" { "0" { "name" "%s" } '
                '"%s" { "name" "GE-Proton11-7" } } } } } }' % (TOOL, app))
            page.mapping[app] = "proton"
            state = self.reconcile(page)
            self.assertEqual(state["native_choices"], [])
            self.assertNotIn((app, TOOL), page.sets)
            self.assertEqual(COMPAT["read_config_mapping"](str(config))[app], "GE-Proton11-7")
        finally:
            COMPAT["native_targets"] = original_native_targets

    def dual_platform_game(self, state):
        app = "892970"
        (self.steam / ("steamapps/appmanifest_%s.acf" % app)).write_text("")
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        (self.state / "state.json").write_text(json.dumps(state))
        patcher = mock.patch.dict(COMPAT, {"native_targets": lambda _root, apps: {
            app: COMPAT["NATIVE_CHOICE"]
        } if app in apps else {}})
        patcher.start()
        self.addCleanup(patcher.stop)
        return app, FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])

    def test_unmapped_dual_platform_game_gets_the_default_live(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}})
        state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, TOOL)])
        self.assertEqual(state["auto"][app], TOOL)
        self.assertEqual(state["native_choices"], [])

        page.mapping[app] = ""
        page.sets.clear()
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(state["native_choices"], [app])

    def test_a_cleared_dual_platform_game_whose_steam_default_is_valve_proton_gets_the_default(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        page.mapping[app] = ""
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: [app]}):
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, TOOL)])
            self.assertEqual(state["auto"][app], TOOL)
            self.assertEqual(state["native_choices"], [])

            page.mapping[app] = ""
            page.sets.clear()
            state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, TOOL)])
        self.assertEqual(state["native_choices"], [])

    def test_a_tool_picked_live_for_a_cleared_valve_proton_game_is_kept_before_the_client_writes_its_config(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        page.known.append(COMPAT["FEX_TOOL"])
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: [app]}):
            for config in (True, False):
                if not config:
                    (self.steam / "config/config.vdf").unlink()
                    (self.state / "state.json").write_text(json.dumps(
                        {"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": [app]}))
                page.mapping[app] = COMPAT["FEX_TOOL"]
                page.sets.clear()
                self.reconcile(page)
                self.assertEqual(page.sets, [], config)
                self.assertEqual(page.mapping[app], COMPAT["FEX_TOOL"], config)

    def test_a_custom_proton_named_tool_picked_live_for_a_cleared_valve_proton_game_is_kept(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        build = "proton-cachyos-10.0-arm64"
        (self.steam / "compatibilitytools.d" / build).mkdir(parents=True)
        (self.steam / "compatibilitytools.d" / build / COMPAT["EXTRA_WRAPPER"]).write_text("")
        page.known.append(build)
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: [app]}):
            for config in (True, False):
                if not config:
                    (self.steam / "config/config.vdf").unlink()
                (self.state / "state.json").write_text(json.dumps(
                    {"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": [app]}))
                page.mapping[app] = build
                page.sets.clear()
                state = self.reconcile(page)
                self.assertEqual(page.sets, [], config)
                self.assertEqual(page.mapping[app], build, config)
                self.assertNotIn(app, state["auto"], config)
                self.assertEqual(state["native_choices"], [], config)

    def test_the_default_picked_live_for_a_cleared_valve_proton_game_stays_picked_and_does_not_follow(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: [app]}):
            for config in (True, False):
                if not config:
                    (self.steam / "config/config.vdf").unlink()
                (self.state / "state.json").write_text(json.dumps(
                    {"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": [app]}))
                page.mapping[app] = TOOL
                page.sets.clear()
                state = self.reconcile(page)
                self.assertEqual(page.sets, [], config)
                self.assertNotIn(app, state["auto"], config)
                self.assertEqual(state["native_choices"], [], config)
                self.assertIn(app, state["picked"], config)

    def test_a_cleared_game_without_a_valve_proton_pick_showing_the_default_stays_native(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        (self.steam / "config/config.vdf").unlink()
        page.mapping[app] = TOOL
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: ["10"]}):
            state = self.reconcile(page)
        self.assertNotIn(app, state["auto"])
        self.assertEqual(state["native_choices"], [app])

    def test_a_cleared_valve_proton_game_showing_its_inherited_valve_proton_gets_the_default(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        page.known.append("proton_11")
        page.mapping[app] = "proton_11"
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: [app]}):
            state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, TOOL)])
        self.assertEqual(state["native_choices"], [])

    def test_a_cleared_dual_platform_game_without_a_valve_proton_pick_stays_native(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        page.mapping[app] = ""
        with mock.patch.dict(COMPAT, {"valve_proton_picks": lambda _root: ["10"]}):
            state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(state["native_choices"], [app])

    def test_clearing_a_tool_picked_in_steam_keeps_the_native_build(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}})
        page.known.append(COMPAT["FEX_TOOL"])
        page.mapping[app] = COMPAT["FEX_TOOL"]
        config = self.steam / "config/config.vdf"
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } "%s" { "name" "%s" } } } } } }' % (TOOL, app, COMPAT["FEX_TOOL"]))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertNotIn(app, state["auto"])

        page.mapping[app] = ""
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(state["native_choices"], [app])

        restarted = LIVE["Helper"](str(self.steam), 1)
        restarted.page = page
        restarted.reconcile()
        self.assertEqual(page.sets, [])

    def test_a_new_tool_for_a_picked_game_is_kept_before_the_client_writes_its_config(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "picked": ["892970"]})
        page.mapping[app] = TOOL_11
        with mock.patch.dict(COMPAT, {"native_targets": lambda _root, apps: {app: COMPAT["FEX_TOOL"]} if app in apps else {}}):
            state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping[app], TOOL_11)
        self.assertIn(app, state["picked"])

    def test_a_cleared_picked_game_showing_a_stale_inherited_tool_stays_native(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "picked": ["892970"]})
        page.mapping[app] = "proton"
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(state["native_choices"], [app])

    def test_a_clear_saved_after_the_helper_stopped_is_kept_at_the_next_start(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}})
        page.known.append(COMPAT["FEX_TOOL"])
        page.mapping[app] = COMPAT["FEX_TOOL"]
        config = self.steam / "config/config.vdf"
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } "%s" { "name" "%s" } } } } } }' % (TOOL, app, COMPAT["FEX_TOOL"]))
        state = self.reconcile(page)
        self.assertIn(app, state["picked"])

        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        with mock.patch.dict(COMPAT["register_default"].__globals__, {"native_targets": COMPAT["native_targets"]}):
            COMPAT["register_default"](str(config), ["10", "11", app], settle=True, directory=str(self.state))
        self.assertNotIn(app, COMPAT["read_config_mapping"](str(config)))
        state = json.loads((self.state / "state.json").read_text())
        self.assertEqual(state["native_choices"], [app])
        self.assertNotIn(app, state["picked"])

    def test_a_native_choice_with_an_x86_linux_build_is_sent_to_fex_once(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        fex = COMPAT["FEX_TOOL"]
        with mock.patch.dict(COMPAT, {"linux_build_needs_fex": lambda _root, game: game == app}):
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, fex)])
            self.assertEqual(state["native_choices"], [app])
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, fex)])
            (self.steam / "config/config.vdf").write_text(
                '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
                '"CompatToolMapping" { "0" { "name" "%s" } "%s" { "name" "%s" } } } } } }' % (TOOL, app, fex))
            state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, fex)])
        self.assertNotIn(app, state["auto"])
        self.assertEqual(state["native_choices"], [app])

    def test_a_tool_picked_live_for_a_native_choice_needing_fex_is_kept(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        page.mapping[app] = TOOL_11
        with mock.patch.dict(COMPAT, {"linux_build_needs_fex": lambda _root, game: game == app}):
            self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping[app], TOOL_11)

    def test_a_native_choice_with_an_arm64_linux_build_stays_native(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native_choices": ["892970"]})
        with mock.patch.dict(COMPAT, {"linux_build_needs_fex": lambda _root, _game: False}):
            state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(state["native_choices"], [app])

    def test_unmapped_dual_platform_game_gets_the_default_without_a_readable_config(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL}, "native_choices": ["11"]})
        (self.steam / "config/config.vdf").unlink()
        page.mapping["11"] = ""
        state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, TOOL)])
        self.assertEqual(state["auto"][app], TOOL)
        self.assertEqual(state["native_choices"], ["11"])

    def test_a_tool_set_live_is_kept_before_the_client_writes_its_config(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL, "892970": TOOL}})
        page.known.append(COMPAT["FEX_TOOL"])
        page.mapping[app] = TOOL
        config = self.steam / "config/config.vdf"
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } "%s" { "name" "%s" } } } } } }' % (TOOL, app, TOOL))
        with mock.patch.dict(COMPAT, {"native_targets": lambda _root, apps: {app: COMPAT["FEX_TOOL"]} if app in apps else {}}):
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, COMPAT["FEX_TOOL"])])
            state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, COMPAT["FEX_TOOL"])])
        self.assertEqual(state["auto"][app], COMPAT["FEX_TOOL"])

    def test_native_list_from_earlier_builds_is_not_trusted(self):
        app, page = self.dual_platform_game({"default": TOOL, "auto": {"10": TOOL, "11": TOOL}, "native": ["892970"]})
        state = self.reconcile(page)
        self.assertEqual(page.sets, [(app, TOOL)])
        self.assertNotIn("native", state)
        self.assertEqual(state["native_choices"], [])

    def test_factorio_without_prior_auto_state_uses_the_default_proton(self):
        app = "427520"
        (self.steam / ("steamapps/appmanifest_%s.acf" % app)).write_text("")
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {}}))
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, app: "proton"}, [TOOL, TOOL_11])
        original_native_targets = COMPAT["native_targets"]
        COMPAT["native_targets"] = lambda _root, apps: {
            app: COMPAT["NATIVE_CHOICE"]
        } if app in apps else {}
        try:
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, TOOL)])
            self.assertEqual(state["auto"], {app: TOOL})
            self.assertEqual(state["native_choices"], [])
            self.assertEqual(COMPAT["read_config_mapping"](str(config)), {"0": TOOL})
        finally:
            COMPAT["native_targets"] = original_native_targets

    def test_factorio_defaults_to_fex_live_and_migrates_auto_proton(self):
        app = "427520"
        fex = COMPAT["FEX_TOOL"]
        (self.steam / ("steamapps/appmanifest_%s.acf" % app)).write_text("")
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        config.write_text(
            '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
            '"CompatToolMapping" { "0" { "name" "%s" } } } } } }' % TOOL)
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {}}))

        platforms = {app: ({"linux", "macos", "windows"}, "", "game")}
        with mock.patch.dict(COMPAT["native_targets"].__globals__, {
            "appinfo_platforms": lambda _path, wanted: {a: m for a, m in platforms.items() if a in wanted},
        }):
            page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, app: "proton"}, [TOOL, TOOL_11, fex])
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, fex)])
            self.assertEqual(state["auto"][app], fex)

            config.write_text(
                '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
                '"CompatToolMapping" { "0" { "name" "%s" } "%s" { "name" "%s" } } } } } }' % (TOOL, app, TOOL))
            (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {app: TOOL}}))
            page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, app: TOOL}, [TOOL, TOOL_11, fex])
            state = self.reconcile(page)
            self.assertEqual(page.sets, [(app, fex)])
            self.assertEqual(state["auto"][app], fex)

            config.write_text(
                '"InstallConfigStore" { "Software" { "Valve" { "Steam" { '
                '"CompatToolMapping" { "0" { "name" "%s" } "%s" { "name" "GE-Proton11-7" } } } } } }' % (TOOL, app))
            (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {}}))
            page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL, app: "GE-Proton11-7"}, [TOOL, TOOL_11, fex])
            state = self.reconcile(page)
            self.assertEqual(page.sets, [])
            self.assertEqual(page.mapping[app], "GE-Proton11-7")

    def test_missing_per_game_proton_stays_deferred_live(self):
        page = FakePage({"0": TOOL, "10": "GE-Proton9-1", "11": TOOL_11}, [TOOL, TOOL_11])
        (self.state / "games.json").write_text(json.dumps({
            "version": 1,
            "games": {
                "10": {"valve": False, "dir": "GE-Proton9-1"},
                "11": None,
            },
        }))
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("11", TOOL)])
        self.assertEqual(page.mapping["10"], "GE-Proton9-1")
        self.assertEqual(state["auto"], {"11": TOOL})

    def games(self):
        return json.loads((self.state / "games.json").read_text())["games"]

    def write_games(self, games):
        (self.state / "games.json").write_text(json.dumps({"version": 1, "games": games}))

    def test_a_steam_pick_after_the_app_choice_is_kept_live(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11, COMPAT["FEX_TOOL"]])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("10", TOOL_11)])
        self.assertEqual(state["games_applied"], {"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})

        page.sets.clear()
        page.mapping["10"] = COMPAT["FEX_TOOL"]
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping["10"], COMPAT["FEX_TOOL"])
        self.assertEqual(self.games(), {})
        self.assertEqual(state["games_applied"], {})

        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        self.reconcile(page)
        self.assertEqual(page.sets, [("10", TOOL_11)])

    def test_conflict_retries_on_same_page_and_preserves_chooser(self):
        helper = mock.Mock(port=1, files_only=False, windows={}, chooser=("id", mock.Mock()))
        helper.reconcile.side_effect = [False, True]
        helper.page.ws.pending.return_value = False
        helper.page.events = []
        helper.drain.return_value = []
        watcher = mock.Mock()
        watcher.fileno.return_value = -1
        watcher.changed.return_value = False
        poll = mock.Mock()
        poll.select.side_effect = [([], [], []), StopIteration]
        with mock.patch.dict(self.helper.serve.__globals__, select=poll, time=mock.Mock()):
            with self.assertRaises(StopIteration):
                LIVE["Helper"].serve(helper, watcher)
        self.assertEqual(helper.reconcile.call_count, 2)
        self.assertEqual(helper.ensure_tools.call_args_list, [mock.call(refresh=True), mock.call(refresh=False)])
        helper.close_chooser.assert_not_called()
        helper.page.ws.close.assert_not_called()

    def test_repeated_retries_yield_to_the_event_loop_until_a_change(self):
        helper = mock.Mock(port=1, files_only=False, windows={}, chooser=None)
        helper.reconcile.side_effect = [False, False, True]
        helper.page.ws.pending.return_value = False
        helper.page.events = []
        helper.drain.return_value = []
        watcher = mock.Mock()
        watcher.fileno.return_value = -1
        watcher.changed.side_effect = [False, False, False, True]
        poll, clock = mock.Mock(), mock.Mock()
        clock.monotonic.return_value = 1
        poll.select.side_effect = [([], [], [])] * 4 + [StopIteration]
        with mock.patch.dict(self.helper.serve.__globals__, select=poll, time=clock):
            with self.assertRaises(StopIteration):
                LIVE["Helper"].serve(helper, watcher)
        self.assertEqual(helper.ensure_tools.call_args_list, [mock.call(refresh=x) for x in (True, True, True, True, False)])

    def test_partial_assignment_tracks_only_completed_game_requests(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        old = {"valve": True, "dir": "Proton Experimental (ARM64)"}
        pick = {"valve": True, "dir": "Proton 11.0 (ARM64)"}
        self.write_games({"10": old, "11": old})
        self.reconcile(page)
        self.write_games({"10": pick, "11": pick})
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                self.write_games({"10": old, "11": pick})
                raise RuntimeError("last write")
            return original(call)

        page.compat = compat
        with self.assertRaisesRegex(RuntimeError, "last write"):
            self.helper.reconcile()
        applied = json.loads((self.state / "state.json").read_text())["games_applied"]
        self.assertEqual(applied, {"10": pick, "11": old})
        page.compat = original
        self.reconcile(page)
        self.assertEqual((page.mapping["10"], page.mapping["11"]), (TOOL, TOOL_11))

    def test_linux_release_does_not_consume_a_different_game_request(self):
        pick = {"valve": True, "dir": "Proton 11.0 (ARM64)"}
        for partial in (False, True):
            with self.subTest(partial=partial), mock.patch.dict(COMPAT, linux_shortcuts=lambda: {}):
                page = FakePage({"0": TOOL, "10": "droiddeck-fex"}, [TOOL, TOOL_11])
                (self.state / "state.json").write_text(json.dumps({"linux": ["10"], "games_applied": {}}))
                self.write_games({"10": pick})
                original = page.compat

                def compat(call):
                    if call.startswith("set(11,"):
                        raise RuntimeError("later write")
                    return original(call)

                if partial:
                    page.compat = compat
                    with self.assertRaisesRegex(RuntimeError, "later write"):
                        self.reconcile(page)
                    page.compat = original
                else:
                    self.reconcile(page)
                self.assertEqual(page.mapping["10"], TOOL)
                state = json.loads((self.state / "state.json").read_text())
                self.assertNotIn("10", state["games_applied"])
                self.assertEqual(self.reconcile(page)["games_applied"]["10"], pick)
                self.assertEqual(page.mapping["10"], TOOL_11)

    def test_partial_exit_preserves_legacy_choices_until_the_mirror_runs(self):
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "tools": []}))
        self.write_games({"12": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        page = FakePage({"0": TOOL, "12": TOOL}, [TOOL, TOOL_11])
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                raise RuntimeError("last write")
            return original(call)

        page.compat = compat
        with self.assertRaisesRegex(RuntimeError, "last write"):
            self.reconcile(page)
        self.assertEqual(json.loads((self.state / "state.json").read_text())["games_applied"], self.games())
        page.compat = original
        self.reconcile(page)
        self.assertEqual(page.mapping["12"], TOOL)

    def test_partial_exit_does_not_seed_an_unavailable_legacy_choice(self):
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "tools": []}))
        self.write_games({"12": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        page = FakePage({"0": TOOL, "12": TOOL}, [TOOL])
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                raise RuntimeError("last write")
            return original(call)

        page.compat = compat
        with self.assertRaisesRegex(RuntimeError, "last write"):
            self.reconcile(page)
        self.assertNotIn("12", json.loads((self.state / "state.json").read_text())["games_applied"])
        page.compat = original
        self.reconcile(page)
        page.known.append(TOOL_11)
        self.reconcile(page)
        self.assertEqual(page.mapping["12"], TOOL_11)

    def test_partial_exit_tracks_the_live_default_even_if_already_selected(self):
        for selected in (TOOL, TOOL_11):
            with self.subTest(selected=selected):
                page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
                (self.state / "request.json").unlink(missing_ok=True)
                (self.state / "state.json").unlink(missing_ok=True)
                self.reconcile(page)
                page.mapping["0"] = selected
                (self.state / "request.json").write_text(json.dumps({"seq": 7, "valve": True, "dir": "Proton 11.0 (ARM64)"}))
                original = page.compat

                def compat(call):
                    if call.startswith("set(11,"):
                        raise RuntimeError("last write")
                    return original(call)

                page.compat = compat
                with self.assertRaisesRegex(RuntimeError, "last write"):
                    self.reconcile(page)
                page.compat = original
                page.mapping["0"] = TOOL
                state = self.reconcile(page)
                self.assertEqual((page.mapping["0"], state["source"]), (TOOL, "steam"))

    def test_failed_mirror_keeps_the_last_tool_check(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        self.reconcile(page)
        page.mapping["10"] = TOOL
        needed = mock.Mock(return_value=True)
        with mock.patch.dict(COMPAT, write_game_requests=lambda *a: False, game_running=lambda: False,
                             valve_proton_needed=needed, tool_downloads=lambda *a: []):
            for _ in range(3):
                self.assertFalse(self.helper.reconcile())
                self.helper.ensure_tools(refresh=True)
        needed.assert_called_once_with(str(self.steam), None)

    def test_failed_mirror_does_not_replay_a_legacy_reset(self):
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "tools": []}))
        self.write_games({"12": None})
        page = FakePage({"0": TOOL, "12": COMPAT["FEX_TOOL"]}, [TOOL, TOOL_11, COMPAT["FEX_TOOL"]])
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                page.mapping["12"] = TOOL_11
            return original(call)

        page.compat = compat
        self.helper.page = page
        self.assertFalse(self.helper.reconcile())
        self.assertEqual(self.games(), {"12": None})
        page.compat = original
        self.assertTrue(self.helper.reconcile())
        self.assertEqual(page.mapping["12"], TOOL_11)
        self.assertEqual(self.games(), {})

    def test_steam_edit_during_other_assignment_invalidates_a_pending_mirror(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        pick = {"valve": True, "dir": "Proton 11.0 (ARM64)"}
        self.write_games({"10": pick})
        self.reconcile(page)
        page.mapping.update({"10": TOOL, "11": ""})
        original = page.compat

        def compat(call):
            if call.startswith("set(11,"):
                page.mapping["10"] = TOOL_11
            return original(call)

        page.compat = compat
        self.assertFalse(self.helper.reconcile())
        self.assertEqual(self.games(), {"10": pick})
        self.assertEqual(json.loads((self.state / "state.json").read_text())["auto"]["11"], TOOL)
        page.compat = original
        self.assertTrue(self.helper.reconcile())
        self.assertEqual(page.mapping["10"], TOOL_11)

    def test_slow_scan_conflict_leaves_both_request_and_state_alone(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        state = self.reconcile(page)
        page.sets.clear()
        page.mapping.update({"10": TOOL, "11": ""})
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            result = original(call)
            if call.startswith("many(") and not clock.monotonic.return_value:
                page.mapping.update({"10": TOOL_11, "11": TOOL_11})
                clock.monotonic.return_value = 31
            return result

        page.compat = compat
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            self.assertIs(self.helper.reconcile(), False)
        self.assertEqual(self.games(), state["games_applied"])
        self.assertEqual(json.loads((self.state / "state.json").read_text()), state)
        self.assertEqual(page.sets, [])
        page.compat = original
        self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping["10"], TOOL_11)

    def test_validation_timeout_retries_and_drains_the_previous_read(self):
        page = FakePage({"0": TOOL}, [TOOL, TOOL_11])
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0
        calls = []

        def compat(call):
            calls.append(call)
            if call.startswith("many("):
                if clock.monotonic.return_value == 31:
                    clock.monotonic.return_value = 32
                    raise TimeoutError("validation")
                clock.monotonic.return_value = 31
            return original(call)

        page.compat = compat
        self.helper.page = page
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            self.assertFalse(self.helper.reconcile())
            self.assertEqual(page.sets, [])
            self.assertFalse((self.state / "state.json").exists())
            calls.clear()
            self.assertTrue(self.helper.reconcile())
        self.assertEqual(calls[0], "resume()")
        self.assertTrue(page.sets)

    def test_failed_steam_write_does_not_commit_a_slow_mirror(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        state = self.reconcile(page)
        page.mapping.update({"10": TOOL, "11": ""})
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            if call.startswith("many("):
                clock.monotonic.return_value = 31
            if call.startswith("set("):
                raise RuntimeError("assignment")
            return original(call)

        page.compat = compat
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            with self.assertRaisesRegex(RuntimeError, "assignment"):
                self.helper.reconcile()
        self.assertEqual(self.games(), state["games_applied"])
        page.compat = original
        page.mapping["10"] = TOOL_11
        self.reconcile(page)
        self.assertEqual(page.mapping["10"], TOOL_11)

    def test_edit_during_steam_write_preserves_the_edit_and_completed_assignments(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        picked = {"valve": True, "dir": "Proton 11.0 (ARM64)"}
        self.write_games({"10": picked})
        self.reconcile(page)
        page.mapping.update({"10": TOOL, "11": ""})
        original = page.compat
        clock = mock.Mock()
        clock.monotonic.return_value = 0

        def compat(call):
            if call.startswith("many("):
                clock.monotonic.return_value = 31
            if call.startswith("set("):
                self.write_games({"11": picked})
            return original(call)

        page.compat = compat
        with mock.patch.dict(self.helper.reconcile.__globals__, time=clock):
            self.assertFalse(self.helper.reconcile())
        self.assertEqual(self.games(), {"11": picked})
        self.assertEqual(json.loads((self.state / "state.json").read_text())["auto"]["11"], TOOL)
        page.compat = original
        state = self.reconcile(page)
        self.assertEqual(state["games_applied"], self.games())
        self.assertEqual(page.mapping["11"], TOOL_11)

    def test_a_steam_pick_of_our_proton_becomes_the_app_choice_live(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        self.reconcile(page)
        page.sets.clear()
        page.mapping["10"] = TOOL
        state = self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(self.games(), {"10": {"valve": True, "dir": "Proton Experimental (ARM64)"}})
        self.assertEqual(state["games_applied"], self.games())

    def test_use_the_default_applies_once_then_steam_picks_stand_live(self):
        page = FakePage({"0": TOOL, "10": TOOL_11, "11": TOOL}, [TOOL, TOOL_11, COMPAT["FEX_TOOL"]])
        self.write_games({"10": None})
        self.reconcile(page)
        self.assertEqual(page.sets, [("10", TOOL)])

        page.sets.clear()
        self.reconcile(page)
        self.assertEqual(self.games(), {})
        page.mapping["10"] = COMPAT["FEX_TOOL"]
        self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping["10"], COMPAT["FEX_TOOL"])

    def test_choices_an_earlier_build_applied_give_way_to_steam_picks_live(self):
        (self.state / "state.json").write_text(json.dumps({"default": TOOL, "auto": {"11": TOOL}, "tools": []}))
        self.write_games({"10": None, "11": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        page = FakePage({"0": TOOL, "10": COMPAT["FEX_TOOL"], "11": "steamlinuxruntime_sniper"},
                        [TOOL, TOOL_11, COMPAT["FEX_TOOL"]])
        self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(self.games(), {})

    def test_an_app_choice_written_during_a_sync_is_not_overwritten(self):
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        requests, text = COMPAT["read_game_requests"]()
        self.write_games({"10": {"valve": True, "dir": "Proton Experimental (ARM64)"}})
        self.assertFalse(COMPAT["write_game_requests"]({}, text))
        self.assertEqual(self.games(), {"10": {"valve": True, "dir": "Proton Experimental (ARM64)"}})

    def test_an_app_the_client_briefly_refuses_keeps_its_applied_choice_live(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11, COMPAT["FEX_TOOL"]])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        self.reconcile(page)
        page.refused = {"10"}
        state = self.reconcile(page)
        self.assertEqual(state["games_applied"], {"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        page.refused = set()
        page.sets.clear()
        page.mapping["10"] = COMPAT["FEX_TOOL"]
        self.reconcile(page)
        self.assertEqual(page.sets, [])
        self.assertEqual(page.mapping["10"], COMPAT["FEX_TOOL"])

    def test_picker_cannot_replace_games_between_compare_and_rename(self):
        self.write_games({"10": None})
        original = COMPAT["read_game_requests"]()[1]
        probe = """
import fcntl, sys
with open(sys.argv[1], "a") as lock:
    try:
        fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        sys.exit(7)
"""

        def try_lock():
            return subprocess.run([sys.executable, "-c", probe, str(self.state / "games.lock")],
                                  timeout=5).returncode

        def write_json(path, value):
            self.assertEqual(try_lock(), 7)
            return COMPAT["write_json"](path, value)

        write = COMPAT["write_game_requests"]
        with mock.patch.dict(write.__globals__, write_json=write_json):
            self.assertTrue(write({}, original))
        self.assertEqual(try_lock(), 0)
        self.assertEqual(self.games(), {})

    def test_an_app_rewriting_its_choices_during_mirroring_applies_none_of_them_live(self):
        page = FakePage({"0": TOOL, "10": TOOL, "11": TOOL}, [TOOL, TOOL_11, COMPAT["FEX_TOOL"]])
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        self.reconcile(page)
        page.sets.clear()
        page.mapping["10"] = COMPAT["FEX_TOOL"]
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}, "11": None})
        with mock.patch.dict(COMPAT, write_game_requests=lambda *_: False):
            self.assertIs(self.helper.reconcile(), False)
        state = json.loads((self.state / "state.json").read_text())
        self.assertEqual(page.sets, [])
        self.assertEqual(state["games_applied"], {"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})

    def test_a_steam_pick_is_kept_at_the_next_start(self):
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        vdf = '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }'
        entry = '"%s" { "name" "%s" "config" "" "priority" "250" }'
        catalog = COMPAT["tool_catalog"](str(self.steam))
        self.write_games({"10": {"valve": True, "dir": "Proton 11.0 (ARM64)"}})
        config.write_text(vdf % (entry % ("0", TOOL) + entry % ("10", TOOL)))
        with mock.patch.dict(COMPAT["register_default"].__globals__, steam_running=lambda: False):
            COMPAT["register_default"](str(config), ["10"], catalog=catalog, directory=str(self.state), settle=True)
            self.assertIn(entry % ("10", TOOL_11), " ".join(config.read_text().split()))
            config.write_text(vdf % (entry % ("0", TOOL) + entry % ("10", COMPAT["FEX_TOOL"])))
            COMPAT["register_default"](str(config), ["10"], catalog=catalog, directory=str(self.state), settle=True)
        self.assertIn(entry % ("10", COMPAT["FEX_TOOL"]), " ".join(config.read_text().split()))
        self.assertEqual(self.games(), {})

    def test_our_default_the_client_does_not_list_survives_to_the_next_start(self):
        build = "DroidDeck-Proton 11-11.4"
        (self.steam / "compatibilitytools.d" / build).mkdir(parents=True)
        (self.steam / "compatibilitytools.d" / build / COMPAT["EXTRA_WRAPPER"]).write_text("")
        (self.state / "state.json").write_text(json.dumps({"default": build, "written": build, "source": "update", "auto": {"10": build}}))
        page = FakePage({"0": TOOL, "10": build}, [TOOL, TOOL_11])
        state = self.reconcile(page)
        self.assertEqual((state["default"], state["source"], state["written"]), (build, "update", TOOL))
        self.assertEqual(page.sets, [("10", TOOL), ("11", TOOL)])
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        vdf = '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }'
        entry = '"%s" { "name" "%s" "config" "" "priority" "250" }'
        config.write_text(vdf % "".join(entry % (app, page.mapping[app]) for app in ("0", "10", "11")))
        with mock.patch.dict(COMPAT["register_default"].__globals__, steam_running=lambda: False):
            default = COMPAT["register_default"](str(config), ["10", "11"], catalog=COMPAT["tool_catalog"](str(self.steam)),
                                                 directory=str(self.state), settle=True)
        self.assertEqual(default, build)
        self.assertEqual(COMPAT["read_config_mapping"](str(config)), {"0": build, "10": build, "11": build})

    def test_proton_experimental_picked_for_a_game_in_steam_is_kept_and_mirrored(self):
        build = "DroidDeck-Proton 11-12.3"
        (self.steam / "compatibilitytools.d" / build).mkdir(parents=True)
        (self.steam / "compatibilitytools.d" / build / COMPAT["EXTRA_WRAPPER"]).write_text("")
        (self.state / "state.json").write_text(json.dumps(
            {"default": build, "written": build, "source": "update", "auto": {"11": build}, "picked": ["10", "11"], "tools": [],
             "games_applied": {"10": {"valve": False, "dir": build}}}))
        self.write_games({"10": {"valve": False, "dir": build}})
        page = FakePage({"0": build, "10": "proton_experimental", "11": build}, [TOOL, TOOL_11, build, "proton_experimental"])
        state = self.reconcile(page)
        self.assertEqual(page.sets, [("10", TOOL)])
        self.assertEqual(state["auto"], {"11": build})
        self.assertEqual(self.games(), {"10": {"valve": True, "dir": COMPAT["SOURCES"][0]}})
        config = self.steam / "config/config.vdf"
        config.parent.mkdir(parents=True)
        vdf = '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }'
        entry = '"%s" { "name" "%s" "config" "" "priority" "250" }'
        config.write_text(vdf % "".join(entry % (app, page.mapping[app]) for app in ("0", "10", "11")))
        with mock.patch.dict(COMPAT["register_default"].__globals__, steam_running=lambda: False):
            default = COMPAT["register_default"](str(config), ["10", "11"], catalog=COMPAT["tool_catalog"](str(self.steam)),
                                                 directory=str(self.state), settle=True)
        self.assertEqual(default, build)
        self.assertEqual(COMPAT["read_config_mapping"](str(config)), {"0": build, "10": TOOL, "11": build})
        page.sets.clear()
        self.write_games({"10": {"valve": True, "dir": COMPAT["SOURCES"][1]}})
        self.reconcile(page)
        self.assertEqual(page.sets, [("10", TOOL_11)])

    def test_file_mode_defers_to_the_live_helper(self):
        (self.state / "live.pid").write_text("%d\n" % os.getpid())
        self.assertTrue(COMPAT["live_helper_running"]())
        LIVE["detach"]()
        self.assertFalse(COMPAT["live_helper_running"]())


SWITCH_HARNESS = r"""
const sent = [], asked = [];
class FakeSocket { send(data) { sent.push(data); } }
globalThis.window = globalThis;
globalThis.WebSocket = FakeSocket;
window.droiddeckSwitchToDesktop = (x) => asked.push(x);
const install = require("fs").readFileSync(process.argv[2], "utf8");
const frame = (method) => {
  const name = new TextEncoder().encode(method), h = [0x51, 1, 0, 0, 0, 0, 0, 0, 0, 0x62, name.length, ...name];
  const out = new Uint8Array(8 + h.length), dv = new DataView(out.buffer);
  dv.setUint32(0, (0x80000000 | 146) >>> 0, true); dv.setUint32(4, h.length, true); out.set(h, 8);
  return out;
};
if (eval(install) !== "installed" || eval(install) !== "present") throw new Error("install is not idempotent");
const ws = new FakeSocket();
ws.send(frame("CompatManager.GetCompatTools#1"));
ws.send(frame("SteamOSManager.SwitchToDesktop#1").buffer);
ws.send(frame("SteamOSManager.SwitchToDesktop#1"));
ws.send("SteamOSManager.SwitchToDesktop#1");
console.log(JSON.stringify({ sent: sent.length, asked: asked.length }));
"""


class ToolPage(FakePage):
    def __init__(self, fail=False):
        super().__init__({"0": TOOL}, [TOOL])
        self.calls = []
        self.fail = fail

    def tools(self, call):
        self.calls.append(call)
        if self.fail:
            raise RuntimeError("the client's install calls are not ready")
        return True


class ToolDownloadTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.steam = Path(tmp.name) / "Steam"
        (self.steam / "steamapps").mkdir(parents=True)
        self.helper = LIVE["Helper"](str(self.steam), 1)
        self.now = [1000.0]
        self.running = [False]
        self.requested = []
        patcher = mock.patch.dict(COMPAT, {
            "game_running": lambda: self.running[0],
            "request_fex": lambda root, asked: self.requested.append(root) or ["3127680"],
        })
        patcher.start()
        self.addCleanup(patcher.stop)
        clock = mock.patch.object(LIVE["time"], "monotonic", lambda: self.now[0])
        clock.start()
        self.addCleanup(clock.stop)

    def manifest(self, app, flags):
        (self.steam / ("steamapps/appmanifest_%s.acf" % app)).write_text('"AppState" { "StateFlags" "%s" }' % flags)

    def test_missing_tools_are_installed_and_deferred_ones_queued(self):
        self.manifest("4427310", "6")
        self.manifest("3127680", "4")
        self.manifest("1628350", "1026")
        self.helper.page = page = ToolPage()
        self.helper.ensure_tools()
        self.assertEqual(page.calls, ["update(4427310)", "update(1628350)", "install(4183110)"])
        self.now[0] += 30
        self.helper.ensure_tools()
        self.now[0] += 60
        self.helper.ensure_tools()
        self.assertEqual(len(page.calls), 3)
        self.now[0] += 300
        self.manifest("4427310", "4")
        self.helper.ensure_tools()
        self.assertEqual(page.calls[3:], ["update(1628350)", "install(4183110)"])
        self.assertEqual(self.requested, [])

    def test_nothing_is_queued_while_a_game_runs(self):
        self.running[0] = True
        self.helper.page = page = ToolPage()
        self.helper.ensure_tools()
        self.assertEqual(page.calls, [])
        self.running[0] = False
        self.now[0] += 60
        self.helper.ensure_tools()
        self.assertEqual(page.calls, ["install(4427310, 3127680, 1628350, 4183110)"])

    def test_a_tool_missing_later_is_asked_for_without_the_ones_already_asked(self):
        for app in ("4427310", "1628350"):
            self.manifest(app, "4")
        self.helper.page = page = ToolPage()
        self.helper.ensure_tools()
        self.assertEqual(page.calls, ["install(3127680, 4183110)"])
        (self.steam / "steamapps/appmanifest_1628350.acf").unlink()
        self.now[0] += 60
        self.helper.ensure_tools()
        self.assertEqual(page.calls[1:], ["install(1628350)"])
        self.now[0] += 300
        self.helper.ensure_tools()
        self.assertEqual(page.calls[2:], ["install(3127680, 1628350, 4183110)"])

    def test_an_install_falls_back_to_the_steam_url(self):
        for app in ("4427310", "1628350", "4183110"):
            self.manifest(app, "4")
        self.helper.page = page = ToolPage(fail=True)
        self.helper.ensure_tools()
        self.assertEqual(page.calls, ["install(3127680)"])
        self.assertEqual(self.requested, [str(self.steam)])


@unittest.skipUnless(shutil.which("node"), "node is not installed")
class SwitchScriptTest(unittest.TestCase):
    def test_the_request_is_reported_and_still_sent(self):
        with tempfile.TemporaryDirectory() as tmp:
            script = Path(tmp) / "switch.js"
            script.write_text(LIVE["SWITCH_JS"])
            harness = Path(tmp) / "harness.js"
            harness.write_text(SWITCH_HARNESS)
            result = subprocess.run(["node", str(harness), str(script)], capture_output=True, text=True, timeout=60)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(json.loads(result.stdout), {"sent": 4, "asked": 2})


class AttachPage:
    def __init__(self, port, path):
        self.calls, self.scripts = [], []
        self.ws = mock.Mock()

    def evaluate(self, expression, timeout=30):
        self.scripts.append(expression)
        return True

    def call(self, method, params=None, timeout=30):
        self.calls.append((method, (params or {}).get("name")))
        return {}

    def compat(self, call):
        return {"selected": "", "fallback": "", "tools": []}


class TourFailurePage(AttachPage):
    def evaluate(self, expression, timeout=30):
        self.scripts.append(expression)
        if expression == LIVE["TOUR_JS"]:
            raise RuntimeError("SteamClient.Settings.SetSetting is unavailable")
        return True


class SwitchToDesktopTest(unittest.TestCase):
    def setUp(self):
        self.globals = LIVE["Helper"].attach.__globals__
        patcher = mock.patch.dict(self.globals, {"shared_context": lambda port: "/devtools/page/1", "Page": AttachPage})
        patcher.start()
        self.addCleanup(patcher.stop)

    def test_only_a_client_without_its_steamos_manager_is_watched(self):
        helper = LIVE["Helper"]("/steam", 1, steamos=False)
        helper.attach()
        self.assertIn(("Runtime.addBinding", LIVE["SWITCH_BINDING"]), helper.page.calls)
        self.assertIn(LIVE["SWITCH_JS"], helper.page.scripts)
        helper = LIVE["Helper"]("/steam", 1, steamos=True)
        helper.attach()
        self.assertNotIn(("Runtime.addBinding", LIVE["SWITCH_BINDING"]), helper.page.calls)
        self.assertNotIn(LIVE["SWITCH_JS"], helper.page.scripts)

    def test_vr_bridge_is_installed_for_both_steam_ui_modes(self):
        for steamos in (False, True):
            helper = LIVE["Helper"]("/steam", 1, steamos=steamos)
            helper.attach()
            self.assertIn(("Runtime.addBinding", LIVE["VR_BINDING"]), helper.page.calls)
            self.assertIn(LIVE["VR_JS"], helper.page.scripts)

    def test_missing_optional_tour_setting_does_not_block_attach(self):
        with mock.patch.dict(self.globals, {"shared_context": lambda port: "/devtools/page/1", "Page": TourFailurePage}):
            helper = LIVE["Helper"]("/steam", 1)
            self.assertTrue(helper.attach())
            self.assertIn(LIVE["VR_JS"], helper.page.scripts)
            self.assertIn(LIVE["TOUR_JS"], helper.page.scripts)
            self.assertIsNotNone(helper.page)

    def test_vr_bridge_accepts_only_steamvr_and_coalesces_requests(self):
        helper = LIVE["Helper"]("/steam", 1)
        helper.page = mock.Mock()
        event = lambda payload: {"method": "Runtime.bindingCalled", "params": {
            "name": LIVE["VR_BINDING"], "payload": payload}}
        with mock.patch.dict(self.globals, {"launch_steamvr": mock.Mock()}) as patched:
            launch = patched["launch_steamvr"]
            helper.page.drain.return_value = [event("0"), event("250820; touch /tmp/wrong"),
                                            event("-1"), event("01"), event("18446744073709551616"),
                                            event("\u0661"), event(None), event({})]
            helper.drain()
            launch.assert_not_called()
            helper.page.drain.return_value = [event("250820"), event("250820")]
            helper.drain()
            launch.assert_called_once_with()

    def test_vr_game_requests_share_an_in_progress_helper_and_retry_after_it_exits(self):
        helper = LIVE["Helper"]("/steam", 1)
        helper.page = mock.Mock()
        event = lambda app: {"method": "Runtime.bindingCalled", "params": {
            "name": LIVE["VR_BINDING"], "payload": app}}
        child = mock.Mock()
        child.poll.return_value = None
        with mock.patch.dict(self.globals, {"launch_steamvr": mock.Mock(return_value=child)}) as patched:
            helper.page.drain.return_value = [event("611670"), event("620980")]
            helper.drain()
            helper.drain()
            patched["launch_steamvr"].assert_called_once_with()
            child.poll.return_value = 0
            helper.drain()
            self.assertEqual(patched["launch_steamvr"].call_count, 2)

    def test_vr_launch_runs_helper_without_shell_in_background(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, {"HOME": tmp}):
            with mock.patch.object(self.globals["subprocess"], "Popen") as popen:
                LIVE["launch_steamvr"]()
                self.assertEqual(popen.call_args.args, ([LIVE["VR_HELPER"], "launch"],))
                self.assertTrue(popen.call_args.kwargs["start_new_session"])
                self.assertNotIn("shell", popen.call_args.kwargs)
                self.assertEqual(popen.call_args.kwargs["stdout"].name,
                                 str(Path(tmp) / ".local/share/Steam/logs/droiddeck-steamvr-launch.log"))
            self.assertTrue((Path(tmp) / ".local/share/Steam/logs/droiddeck-steamvr-launch.log").exists())

    def test_vr_launch_continues_without_its_log(self):
        with mock.patch.object(self.globals["os"], "makedirs", side_effect=OSError("read-only")):
            with mock.patch.object(self.globals["subprocess"], "Popen") as popen:
                LIVE["launch_steamvr"]()
                popen.assert_called_once()
                self.assertEqual(popen.call_args.kwargs["stdout"].name, os.devnull)

    def test_the_request_goes_to_steamos_session_select(self):
        helper = LIVE["Helper"]("/steam", 1)
        helper.page = mock.Mock()
        helper.page.drain.return_value = [
            {"method": "Runtime.bindingCalled", "params": {"name": LIVE["BINDING"], "payload": "1"}},
            {"method": "Runtime.bindingCalled", "params": {"name": LIVE["SWITCH_BINDING"], "payload": ""}},
        ]
        with mock.patch.object(self.globals["subprocess"], "call", return_value=0) as call:
            events = helper.drain()
        call.assert_called_once_with(["/usr/bin/steamos-session-select", "plasma"])
        self.assertTrue(any(LIVE["called"](e, LIVE["BINDING"]) for e in events))
        helper.page.drain.return_value = [{"method": "Runtime.bindingCalled", "params": {"name": LIVE["BINDING"]}}]
        with mock.patch.object(self.globals["subprocess"], "call") as call:
            helper.drain()
        call.assert_not_called()


if __name__ == "__main__":
    unittest.main()
