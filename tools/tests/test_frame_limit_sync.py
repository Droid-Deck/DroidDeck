from pathlib import Path
import runpy
import subprocess
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
LIVE = runpy.run_path(str(BIN / "droiddeck-steam-compat"))

HARNESS = r"""
const assert = require('assert');
globalThis.window = globalThis;
globalThis.btoa = text => Buffer.from(text, 'binary').toString('base64');
let timers = new Map(), nextTimer = 0;
globalThis.setTimeout = (callback, ms) => { timers.set(++nextTimer, callback); return nextTimer; };
globalThis.clearTimeout = id => timers.delete(id);
globalThis.setInterval = () => 0;
const kept = new Map();
Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: {
  getItem: key => kept.has(key) ? kept.get(key) : null, setItem: (key, value) => kept.set(key, String(value)),
  removeItem: key => kept.delete(key) } });
const fire = async () => {
  const pending = [...timers.values()]; timers = new Map();
  for (const callback of pending) await callback();
};
let rates = [36, 48, 72, 144];
const notify = [];
let stateCalls = 0;
const service = {
  GetState: async () => { stateCalls++; return { BSuccess: () => true,
    Body: () => ({ toObject: () => ({ state: { active_display_info: { supported_frame_rates: rates } } }) }) }; },
  RegisterForNotifyStateChanged(callback) { notify.push(callback); return {}; },
  SetBlurParams() {},
};
const writes = [];
globalThis.settingsStore = { clientSettings: {
  gamescope_enable_app_target_framerate: true, gamescope_app_target_framerate: 120, gamescope_disable_framelimit: false } };
const varints = bytes => { const out = []; let value = 0, shift = 0;
  for (const b of bytes) { value += (b & 127) * 2 ** shift; shift += 7; if (b < 128) { out.push(value); value = 0; shift = 0; } }
  return out; };
globalThis.SteamClient = { Settings: { SetSetting(encoded) {
  const [key, value] = varints([...Buffer.from(encoded, 'base64')]);
  assert.strictEqual(key, 21002 * 8);
  writes.push(value);
  settingsStore.clientSettings.gamescope_app_target_framerate = value;
} } };
const modules = {
  1: { source: () => 'RegisterForNotifyStateChanged only', exports: { other: { GetState() {} } } },
  2: { source: () => 'n.MX.SetBlurParams(); n.MX.RegisterForNotifyStateChanged()', exports: { hooks: () => {} } },
  3: { source: () => 'SetBlurParams RegisterForNotifyStateChanged GetState', exports: { MX: service } },
};
const webpack = modules => { const require = id => modules[id].exports;
  require.m = Object.fromEntries(Object.entries(modules).map(([id, m]) => [id, { toString: m.source }]));
  return require; };
globalThis.webpackChunksteamui = { push([, , callback]) { callback(webpack(modules)); } };
const script = require('fs').readFileSync(process.argv[2], 'utf8');
const change = async next => { rates = next; notify.forEach(callback => callback()); };
(async () => {
  assert.strictEqual(eval(script), 'installed');
  assert.strictEqual(eval(script), 'present');
  settingsStore.clientSettings.gamescope_enable_app_target_framerate = false;
  await fire();
  assert.strictEqual(stateCalls, 0, 'disabled frame limiting does not query Gamescope');
  assert.deepStrictEqual(writes, []);
  settingsStore.clientSettings.gamescope_enable_app_target_framerate = true;
  window.__droiddeckFrameLimit.schedule();
  await fire();
  assert.strictEqual(stateCalls, 1);
  assert.deepStrictEqual(writes, [72], 'a remembered limit the panel does not offer moves to the highest offered rate below it');
  await fire();
  assert.deepStrictEqual(writes, [72], 'unchanged choices are not written again');
  await change([24, 30, 40, 60, 120]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120], 'the chosen limit comes back once the panel offers it again');
  settingsStore.clientSettings.gamescope_app_target_framerate = 72;
  await change([24, 30, 40, 60, 120]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60], '72 is not offered at 120 Hz: the cap is lowered to 60, not lifted');
  settingsStore.clientSettings.gamescope_app_target_framerate = 60;
  await change([12, 15, 20, 30, 60]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60], '60 is still offered at 60 Hz and is kept');
  await change([18, 24, 36, 72]);
  await change([24, 30, 40, 60, 120]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60], 'a passing rate during a mode switch is not acted on');
  settingsStore.clientSettings.gamescope_enable_app_target_framerate = false;
  settingsStore.clientSettings.gamescope_app_target_framerate = 72;
  await change([36, 48, 144]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60], 'nothing changes while Steam has the frame limit turned off');
  settingsStore.clientSettings.gamescope_enable_app_target_framerate = true;
  window.__droiddeckFrameLimit.schedule();
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60, 48], 'turning the limit on after a rate change lowers an unoffered value');
  settingsStore.clientSettings.gamescope_app_target_framerate = 72;
  const setSetting = SteamClient.Settings.SetSetting;
  SteamClient.Settings.SetSetting = () => { throw new Error('busy'); };
  window.__droiddeckFrameLimit.schedule();
  await fire();
  SteamClient.Settings.SetSetting = setSetting;
  window.__droiddeckFrameLimit.schedule();
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60, 48, 48], 'a failed write is tried again on the next check');
  settingsStore.clientSettings.gamescope_app_target_framerate = 72;
  SteamClient.Settings.SetSetting = () => Promise.reject(new Error('busy'));
  window.__droiddeckFrameLimit.schedule();
  await fire();
  SteamClient.Settings.SetSetting = setSetting;
  window.__droiddeckFrameLimit.schedule();
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60, 48, 48, 48], 'a rejected write is caught and tried again');
  settingsStore.clientSettings.gamescope_app_target_framerate = 60;
  await change([33, 55, 165]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60, 48, 48, 48, 55], 'a 60 fps limit on a panel held at 165 Hz becomes 55, not 165');
  await change([24, 30, 40, 60, 120]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60, 48, 48, 48, 55, 60], 'the 60 fps limit returns when 120 Hz is available again');
  settingsStore.clientSettings.gamescope_app_target_framerate = 20;
  await change([36, 48, 144]);
  await fire();
  assert.deepStrictEqual(writes, [72, 120, 60, 48, 48, 48, 55, 60, 36], 'a limit below every offered rate moves to the lowest one');
  const writesBeforeManual = writes.slice();
  settingsStore.clientSettings.gamescope_app_target_framerate = 48;
  await change([36, 48, 144]);
  await fire();
  settingsStore.clientSettings.gamescope_app_target_framerate = 36;
  await change([36, 48, 144]);
  await fire();
  assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, 36,
                     'a new manual selection equal to an old automatic write must stick');
  assert.deepStrictEqual(writes, writesBeforeManual);
  settingsStore.clientSettings.gamescope_app_target_framerate = 0;
  await change([36, 48, 144]);
  await fire();
  assert.deepStrictEqual(writes, [...writesBeforeManual, 144], 'an unset limit takes the panel rate, not the lowest one');
  for (const [wanted, offered, expected] of [[60, [24, 36, 48, 72, 144], 72], [30, [24, 36, 48, 72, 144], 36],
                                             [40, [30, 45, 90], 45], [60, [30, 45, 90], 45], [40, [20, 30, 60], 30],
                                             [20, [20, 24, 30, 60, 120], 20]]) {
    settingsStore.clientSettings.gamescope_app_target_framerate = wanted;
    await change(offered);
    await fire();
    assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, expected, `${wanted} at ${offered}`);
  }
  settingsStore.clientSettings.gamescope_app_target_framerate = 60;
  await change([30, 45, 90]);
  await fire();
  assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, 45);
  delete window.__droiddeckFrameLimit; notify.length = 0; timers.clear();
  assert.strictEqual(eval(script), 'installed');
  await change([24, 30, 40, 60, 120]);
  await fire();
  assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, 60, 'the chosen limit returns in the next session');
  delete window.__droiddeckFrameLimit; notify.length = 0; timers.clear();
  settingsStore.clientSettings.gamescope_app_target_framerate = 40;
  assert.strictEqual(eval(script), 'installed');
  await fire();
  assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, 40, 'a limit chosen since then is kept');
  settingsStore.clientSettings.gamescope_app_target_framerate = 120;
  await change([36, 48, 72, 144]);
  await fire();
  assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, 72);
  for (const chosen of [48, 72]) {
    settingsStore.clientSettings.gamescope_app_target_framerate = chosen;
    await change([36, 48, 72, 144]);
    await fire();
  }
  delete window.__droiddeckFrameLimit; notify.length = 0; timers.clear();
  assert.strictEqual(eval(script), 'installed');
  await change([24, 30, 40, 60, 120]);
  await fire();
  assert.strictEqual(settingsStore.clientSettings.gamescope_app_target_framerate, 60, 'a 72 the player chose stands for itself, not for the 120 before');
  delete window.__droiddeckFrameLimit; notify.length = 0; timers.clear();
  webpackChunksteamui.push = ([, , callback]) => callback(webpack({ 1: modules[1], 2: modules[2] }));
  assert.strictEqual(eval(script), 'unavailable');
})().catch(error => { console.error(error); process.exit(1); });
"""


class FrameLimitSyncTest(unittest.TestCase):
    def test_limit_is_kept_when_offered_and_moved_to_a_near_offered_rate_otherwise(self):
        with tempfile.TemporaryDirectory() as directory:
            script = Path(directory) / "frame_limit.js"
            script.write_text(LIVE["FRAME_LIMIT_JS"])
            test = Path(directory) / "test.js"
            test.write_text(HARNESS)
            result = subprocess.run(["node", str(test), str(script)], capture_output=True, text=True, timeout=20)
            self.assertEqual(result.returncode, 0, result.stderr)

    def test_install_is_retried_until_steam_is_ready_and_reported_once_per_state(self):
        helper = LIVE["Helper"]("/steam", 0)
        page = mock.Mock()
        page.evaluate.side_effect = ["unavailable", "unavailable", "installed"]
        helper.page = page
        said = []
        clock = [100.0]
        globals_ = LIVE["Helper"].sync_frame_limit.__globals__
        with mock.patch.dict(globals_, {"say": said.append}), mock.patch.object(globals_["time"], "monotonic", lambda: clock[0]):
            helper.sync_frame_limit()
            helper.sync_frame_limit()
            clock[0] += 10
            helper.sync_frame_limit()
            clock[0] += 10
            helper.sync_frame_limit()
            clock[0] += 10
            helper.sync_frame_limit()
        self.assertEqual(page.evaluate.call_count, 3)
        self.assertEqual(said, ["frame limit sync: unavailable", "frame limit sync: installed"])


if __name__ == "__main__":
    unittest.main()
