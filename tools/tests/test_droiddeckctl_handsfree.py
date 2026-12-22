import argparse
import importlib.machinery
import importlib.util
import itertools
import subprocess
import sys
import unittest
import unittest.mock
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS))

import adb_device  # noqa: E402


def load(name):
    loader = importlib.machinery.SourceFileLoader(name.replace("-", "_") + "_handsfree", str(TOOLS / name))
    spec = importlib.util.spec_from_loader(loader.name, loader)
    module = importlib.util.module_from_spec(spec)
    loader.exec_module(module)
    return module


ctl = load("droiddeckctl")


class FakeProvider:
    """Answers provider_call by method and op, recording every request."""

    def __init__(self, answers):
        self.answers = answers
        self.calls = []

    def __call__(self, adb, serial, method, arg=None, request=None, timeout=30):
        self.calls.append((method, request))
        answer = self.answers.get((method, (request or {}).get("op")), self.answers.get(method))
        if callable(answer):
            return answer(request)
        if isinstance(answer, list):
            return answer.pop(0) if len(answer) > 1 else answer[0]
        return answer or {"ok": False, "error": {"code": "UNKNOWN_COMMAND", "message": method}}


def completed(stdout=b"", returncode=0, stderr=b""):
    return subprocess.CompletedProcess([], returncode, stdout, stderr)


class PrefsTypeTest(unittest.TestCase):
    def test_existing_type_wins(self):
        self.assertEqual(ctl.infer_pref_type(False, "true", True), "bool")
        self.assertEqual(ctl.infer_pref_type(30, "60", True, "int"), "int")
        self.assertEqual(ctl.infer_pref_type(5000, "1", True, "long"), "long")
        self.assertEqual(ctl.infer_pref_type(1, "2", True, "float"), "float")
        self.assertEqual(ctl.infer_pref_type("auto", "on", True), "string")

    def test_numbers_without_stored_type_need_an_explicit_type(self):
        for existing in (30, 2**40, 1.5):
            with self.assertRaises(ctl.ControlError) as caught:
                ctl.infer_pref_type(existing, "1", True)
            self.assertEqual(caught.exception.code, "INVALID_ARGUMENTS")

    def test_set_without_type_keeps_a_stored_long(self):
        provider = FakeProvider({
            ("prefs", "get"): {"ok": True, "values": {"position": 5000}, "types": {"position": "long"}},
            ("prefs", "set"): {"ok": True},
        })
        args = argparse.Namespace(file="soundtrack", key="position", value="7000", type=None)
        with unittest.mock.patch.object(ctl, "provider_call", provider):
            response = ctl.prefs_set("adb", "s", args)
        self.assertEqual(provider.calls[-1][1]["type"], "long")
        self.assertEqual(response["typeInferred"], "long")

    def test_new_keys_look_at_the_value(self):
        self.assertEqual(ctl.infer_pref_type(None, "True", False), "bool")
        self.assertEqual(ctl.infer_pref_type(None, "30", False), "string")

    def test_set_without_type_keeps_a_boolean_boolean(self):
        provider = FakeProvider({
            ("prefs", "get"): {"ok": True, "values": {"steam_offline": False}},
            ("prefs", "set"): lambda request: {"ok": True, "value": request["value"] == "true", "type": request["type"]},
        })
        args = argparse.Namespace(file="session", key="steam_offline", value="TRUE", type=None)
        with unittest.mock.patch.object(ctl, "provider_call", provider):
            response = ctl.prefs_set("adb", "s", args)
        self.assertEqual(provider.calls[-1][1], {"op": "set", "file": "session", "key": "steam_offline",
                                                 "type": "bool", "value": "true"})
        self.assertEqual(response["typeInferred"], "bool")

    def test_explicit_type_skips_the_lookup(self):
        provider = FakeProvider({("prefs", "set"): {"ok": True}})
        args = argparse.Namespace(file="session", key="k", value="1", type="int")
        with unittest.mock.patch.object(ctl, "provider_call", provider):
            ctl.prefs_set("adb", "s", args)
        self.assertEqual([c[1]["op"] for c in provider.calls], ["set"])


TIMESTATS = "".join(
    f"displayRefreshRate = 60 fps\nlayerName = {name}\ntotalFrames = {frames}\n"
    f"present2present histogram is as below:\n16ms={frames}\n"
    for name, frames in [("droiddeck_wayland_game#1", 50), ("com.example.player/MainActivity#4", 600)]
)


class PacingLayerTest(unittest.TestCase):
    def test_default_is_the_game_layer(self):
        self.assertEqual(ctl.pacing_summary(TIMESTATS)["frames"], 50)

    def test_any_layer_by_substring(self):
        summary = ctl.pacing_summary(TIMESTATS, layer="EXAMPLE.player")
        self.assertEqual(summary["frames"], 600)
        self.assertEqual(summary["layers"], ["com.example.player/MainActivity"])

    def test_wait_frames_polls_until_enough(self):
        dumps = [TIMESTATS.replace("totalFrames = 50", "totalFrames = 10"), TIMESTATS]
        calls = []

        def run(adb, serial, *args, **kwargs):
            calls.append(args)
            return completed(dumps.pop(0).encode() if "-dump" in args else b"")
        with unittest.mock.patch.object(ctl, "run_adb", run), unittest.mock.patch.object(ctl, "wait_sleep"):
            result = ctl.wait_frames("adb", "s", 40, 30, None)
        self.assertEqual(result["frames"], 50)
        self.assertIn("-disable", calls[-1])


class SteamSummaryTest(unittest.TestCase):
    def test_offline_account_and_skipped_cloud(self):
        summary = ctl.steam_summary({
            "wantsOfflineMode": True,
            "connectionLog": ["[2026-12-09 08:36:30] [Logged On, 4, 7] [U:1:1] RecvMsgClientLogOnResponse()",
                              "[2026-12-09 08:39:04] [Logged Off, 4, 0] [U:1:1] Sending SteamServersDisconnected_t"],
            "cloudLog": ["[2026-12-09 03:00:00] [AppID 7] Successfully synced to ChangeNumber 0",
                         "[2026-12-09 03:13:08] [AppID 241100] Failed sync for 'AC Exit,Sync Disabled,' [login=false][offlineMode=false]"],
        })
        self.assertFalse(summary["signedIn"])
        self.assertEqual(summary["signIn"]["state"], "Logged Off")
        self.assertTrue(summary["cloud"]["failing"])
        self.assertEqual(len(summary["warnings"]), 2)
        self.assertIn("login=false", summary["warnings"][1])

    def test_signed_in_and_syncing(self):
        summary = ctl.steam_summary({
            "wantsOfflineMode": False,
            "connectionLog": ["[2026-12-09 08:38:18] [Logged On, 4, 15] [U:1:1] RecvMsgClientLogOnResponse()"],
            "cloudLog": ["[2026-12-09 03:13:08] [AppID 1] Failed sync for 'x' [login=false][offlineMode=false]",
                         "[2026-12-09 08:38:18] [AppID 7] Successfully synced to ChangeNumber 0"],
        })
        self.assertTrue(summary["signedIn"])
        self.assertFalse(summary["cloud"]["failing"])
        self.assertEqual(summary["warnings"], [])

    def test_modes_map_to_offline_mode(self):
        provider = FakeProvider({"steam": lambda request: {"ok": True, "request": request}})
        leases = unittest.mock.patch.multiple(ctl.leases, claim_online=lambda *_: [], guard=lambda *_: None)
        holder = unittest.mock.patch.object(ctl, "online_record", return_value={})
        with leases, holder, unittest.mock.patch.object(ctl, "provider_call", provider):
            self.assertEqual(ctl.steam("adb", "s", "online")["request"], {"op": "set", "mode": "off"})
            self.assertEqual(ctl.steam("adb", "s", "offline")["request"], {"op": "set", "mode": "on"})
            self.assertEqual(ctl.steam("adb", "s", "status")["request"], {"op": "status"})


class OnlineDeviceTest(unittest.TestCase):
    CLAIM = {"device": "FIT", "owner": "agent", "purpose": "Demo", "leaseEnded": False}

    def setUp(self):
        self.status = {"ok": True, "steamRunning": True, "offlineNow": False}
        self.sign_in("Logged On")
        self.requests, self.held, self.session, self.record = [], [], {}, {"id": "any"}
        self.alive = False
        self.log_after_switch = None
        self.guard = unittest.mock.Mock(return_value={"status": "available"})
        self.claim = unittest.mock.Mock(return_value=[])
        clock = itertools.count(0, 20)
        for owner, name, value in ((ctl, "provider_call", self.provider), (ctl.leases, "guard", self.guard),
                                   (ctl.leases, "claim_online", self.claim), (ctl.time, "sleep", lambda _: None),
                                   (ctl.time, "monotonic", lambda: next(clock)),
                                   (ctl, "online_record", lambda *_: self.record),
                                   (ctl, "open_game_link", lambda *_: None),
                                   (ctl, "steam_alive", lambda *_: self.alive),
                                   (ctl.leases, "online_elsewhere", lambda *_: (self.held, []))):
            patcher = unittest.mock.patch.object(owner, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

    def sign_in(self, state, at="08:38:18"):
        self.status["connectionLog"] = [f"[2026-12-09 {at}] [{state}, 4, 15] [U:1:1] x"] if state else []

    def provider(self, adb, serial, method, request=None, **_):
        request = request or {}
        self.requests.append(request.get("mode") or request.get("op") or method)
        if method == "state":
            return {"ok": True, "session": self.session}
        if method == "library":
            return {"ok": True, "games": [{"id": "1", "name": "One", "source": "epic", "withoutSteam": False},
                                          {"id": "2", "name": "Two", "source": "epic", "withoutSteam": True},
                                          {"id": "3", "name": "Three", "source": "epic"}]}
        if request.get("mode") and self.log_after_switch:
            self.sign_in(*self.log_after_switch)
        return dict(self.status)

    def actions(self):
        return [call.args[3] if len(call.args) > 3 else "touch" for call in self.guard.call_args_list]

    def run_command(self, command, **options):
        args = argparse.Namespace(command=command, app_id=None, game=None, wait=False, timeout=1)
        vars(args).update(options)
        return ctl.execute(args, "adb", "s")

    def test_online_claims_before_it_switches(self):
        self.claim.side_effect = ctl.leases.online_refusal([self.CLAIM])
        with self.assertRaisesRegex(ctl.leases.OnlineBusy, "FIT is the online device"):
            ctl.steam("adb", "s", "online")
        self.assertEqual(["status"], self.requests)

    def test_app_that_refuses_steam_commands_is_not_claimed(self):
        self.status = {"ok": False, "error": {"code": "DISABLED", "message": "developer commands are off"}}
        with self.assertRaises(ctl.ControlError):
            ctl.steam("adb", "s", "online")
        self.claim.assert_not_called()

    def test_failed_switch_keeps_the_claim(self):
        def connection_drops(*_):
            self.status = {"ok": False, "error": {"code": "ADB_FAILED", "message": "timed out"}}
            return []
        self.claim.side_effect = connection_drops
        with self.assertRaises(ctl.ControlError):
            ctl.steam("adb", "s", "online")
        self.claim.assert_called_once()
        self.assertEqual([], self.actions())

    def test_auto_claims_only_when_steam_runs(self):
        ctl.steam("adb", "s", "auto")
        self.claim.assert_called_once()
        self.status["steamRunning"] = False
        ctl.steam("adb", "s", "auto")
        self.claim.assert_called_once()

    def test_offline_and_release_wait_for_steam_to_confirm_signing_out(self):
        for state in ("Logged On", "Logging Off", None):
            self.sign_in(state)
            for command in (ctl.steam_offline, ctl.release):
                with self.assertRaisesRegex(ctl.ControlError, "not confirmed signing out"):
                    command("adb", "s")
        self.assertLessEqual(set(self.actions()), {"touch", "signing-out"})
        self.record = {"id": "any"}
        self.sign_in("Logged On")
        self.log_after_switch = ("Logged Off", "08:39:00")
        ctl.steam("adb", "s", "offline")
        self.assertEqual("offline", self.actions()[-1])

    def test_a_sign_out_from_before_the_switch_counts_only_if_steam_was_offline(self):
        self.sign_in("Logged Off")
        with self.assertRaisesRegex(ctl.ControlError, "not confirmed signing out"):
            ctl.steam_offline("adb", "s")
        self.record = {"id": "any"}
        self.status["offlineNow"] = True
        ctl.steam_offline("adb", "s")

    def test_a_retry_still_needs_a_sign_out_newer_than_the_first_attempt(self):
        self.sign_in("Logged Off")
        for _ in range(2):
            with self.assertRaisesRegex(ctl.ControlError, "not confirmed signing out"):
                ctl.steam_offline("adb", "s")
            self.status["offlineNow"] = True
        self.sign_in("Logged Off", "08:39:00")
        ctl.steam_offline("adb", "s")
        self.assertEqual("offline", self.actions()[-1])
        self.assertEqual(1, self.actions().count("signing-out"))
        self.status["offlineNow"] = False  # Online again since: the earlier baseline no longer applies.
        with self.assertRaisesRegex(ctl.ControlError, "not confirmed signing out"):
            ctl.steam_offline("adb", "s")

    def test_a_steam_client_that_is_still_exiting_is_not_signed_out_yet(self):
        self.status["steamRunning"] = False
        self.alive = True
        for phase in ("STOPPING", "READY", "IDLE", "FAILED"):
            self.session = {"phase": phase, "mode": "lxqt"}
            with self.assertRaisesRegex(ctl.ControlError, "not confirmed signing out"):
                ctl.release("adb", "s")
        self.alive = False
        self.session = {"phase": "READY", "mode": "lxqt"}
        self.assertTrue(ctl.release("adb", "s")["steamOffline"])

    def test_claim_made_in_another_build_is_not_cleared_through_this_one(self):
        self.record = {"id": "any", "package": "com.droiddeck.other"}
        with self.assertRaisesRegex(ctl.ControlError, "com.droiddeck.other"):
            ctl.release("adb", "s")
        self.assertEqual([], self.requests)

    def test_other_devices_go_offline_without_waiting(self):
        self.record = {}
        ctl.steam("adb", "s", "offline")
        self.assertEqual(["on"], self.requests)

    def test_release_takes_only_the_online_device_offline(self):
        self.status["steamRunning"] = False
        self.assertTrue(ctl.release("adb", "s")["steamOffline"])
        self.assertEqual(["touch", "signing-out", "offline", "release"], self.actions())
        self.guard.reset_mock()
        self.record = {}
        self.assertNotIn("steamOffline", ctl.release("adb", "s"))
        self.assertEqual(["release"], self.actions())

    def test_only_what_can_sign_steam_in_defers(self):
        self.held = [self.CLAIM]
        for options in ({"app_id": 7}, {"game": "1"}, {"game": "3"}):
            with self.assertRaises(ctl.leases.OnlineBusy):
                self.run_command("launch", **options)
        self.run_command("launch", game="2")
        self.session = {"running": True, "mode": "steam", "suspended": True}
        with self.assertRaises(ctl.leases.OnlineBusy):
            self.run_command("resume")
        for change in ({"suspended": False}, {"mode": "lxqt"}):
            self.session = {"running": True, "mode": "steam", "suspended": True, **change}
            self.run_command("resume")
        self.status["offlineNow"] = True
        self.run_command("launch", app_id=7)


class SteamAliveTest(unittest.TestCase):
    @unittest.skipUnless(sys.platform.startswith("linux"), "runs the device's script")
    def test_only_the_client_itself_counts(self):
        wrapper = "gamescopereaper -- /data/x/bin/droiddeck-session steam"
        for lines, alive in ((["steam -gamepadui -steamdeck"], True), (["FEX /root/steamrt64/steam -silent"], True),
                             ([wrapper, "python3 /data/x/steam-compatibility /root/Steam"], False)):
            def run(adb, serial, script):
                table = "ps() { cat <<'EOF'" + chr(10) + chr(10).join(lines) + chr(10) + "EOF" + chr(10) + "}" + chr(10)
                return subprocess.run(["sh", "-c", table + script], capture_output=True, text=True, check=True).stdout.strip()
            with unittest.mock.patch.object(ctl.leases, "shell", side_effect=run):
                self.assertEqual(alive, ctl.steam_alive("adb", "s"), lines)


DUMP = {"ok": True, "windows": [
    {"display": 0, "window": "DecorView", "nodes": [
        {"id": 1, "tag": "drawer-tab-hud", "description": "HUD page", "bounds": [10, 20, 30, 40]},
        {"id": 2, "tag": "setting-fpsLimit", "text": "30 fps", "clickable": True, "bounds": [0, 0, 100, 50]}]},
    {"display": 3, "window": "DecorView", "nodes": [
        {"id": 7, "text": "Second screen", "bounds": [100, 200, 300, 260]}]},
]}


class UiTest(unittest.TestCase):
    def test_matches_by_tag_text_and_display(self):
        self.assertEqual([n["id"] for n in ctl.ui_matches(DUMP, "drawer-tab-", None, prefix=True)], [1])
        self.assertEqual([n["id"] for n in ctl.ui_matches(DUMP, None, "second")], [7])
        self.assertEqual([n["id"] for n in ctl.ui_matches(DUMP, None, None, display=3)], [7])

    def test_compact_dump(self):
        args = argparse.Namespace(tag=None, match=None, compact=True)
        nodes = ctl.filter_dump(DUMP, args, None)["nodes"]
        self.assertEqual(nodes[1], {"tag": "setting-fpsLimit", "text": "30 fps", "display": 0, "bounds": [0, 0, 100, 50]})

    def test_tap_touches_the_node_on_its_display(self):
        shell = []
        args = argparse.Namespace(tag=None, match="Second screen", index=0)
        with unittest.mock.patch.object(ctl, "ui_dump", return_value=DUMP), \
                unittest.mock.patch.object(ctl, "run_adb", lambda adb, serial, *a, **k: shell.append(a) or completed()):
            result = ctl.ui_tap("adb", "s", args)
        self.assertEqual(shell, [("shell", "input", "-d", "3", "tap", "200", "230")])
        self.assertEqual(result["point"], [200, 230])

    def test_wait_until_gone(self):
        dumps = [DUMP, {"windows": []}]
        args = argparse.Namespace(tag="drawer-tab-hud", match=None, gone=True, timeout=5)
        with unittest.mock.patch.object(ctl, "ui_dump", lambda *a: dumps.pop(0)), \
                unittest.mock.patch.object(ctl, "wait_sleep"):
            self.assertEqual(ctl.ui_wait("adb", "s", args)["found"], 0)


class SettingsTest(unittest.TestCase):
    def test_opens_the_settings_page_when_not_on_screen(self):
        missing = {"ok": False, "error": {"code": "NO_SUCH_SETTING", "message": "no"}}
        found = {"ok": True, "setting": {"kind": "switch", "value": True}, "changed": True}
        entry = {"title": "Steam offline mode", "place": "settings", "section": "overview", "opens": True,
                 "path": ["Settings", "Overview", "Steam offline mode"]}
        provider = FakeProvider({
            ("settings", "set"): [missing, found],
            ("settings", "list"): {"ok": True, "settings": [entry]},
            ("settings", "open"): {"ok": True},
        })
        shell = []
        with unittest.mock.patch.object(ctl, "provider_call", provider), \
                unittest.mock.patch.object(ctl, "run_adb", lambda adb, serial, *a, **k: shell.append(a) or completed()), \
                unittest.mock.patch.object(ctl, "wait_sleep"):
            result = ctl.setting_control("adb", "s", "steam offline mode", None, "on")
        self.assertTrue(result["changed"])
        self.assertIn("droiddeck://settings/overview", shell[0])
        self.assertEqual([c[1]["op"] for c in provider.calls], ["set", "list", "list", "open", "set"])

    def test_walks_drawer_pages_its_own_first_and_expands_its_section(self):
        missing = {"ok": False, "error": {"code": "NO_SUCH_SETTING", "message": "no"}}
        found = {"ok": True, "setting": {"kind": "choice", "value": "Linear"}}
        sections = {"ok": True, "windows": [{"display": 0, "nodes": [
            {"tag": "drawer-section-display", "description": "Display", "state": "Collapsed"},
            {"tag": "drawer-section-display-scaling", "description": "Image scaling", "state": "Collapsed"}]}]}
        provider = FakeProvider({
            ("settings", "get"): [missing, missing, found],
            ("settings", "list"): {"ok": True, "settings": [
                {"title": "Scaling filter", "place": "drawer", "opens": False, "path": ["In-game menu", "Display", "Scaling filter"]}]},
            ("drawer", "state"): {"ok": True, "open": False, "pages": ["controller", "hud", "display"]},
            ("drawer", "page"): {"ok": True},
            ("ui", "dump"): sections,
            ("ui", "click"): {"ok": True},
        })
        with unittest.mock.patch.object(ctl, "provider_call", provider), unittest.mock.patch.object(ctl, "wait_sleep"):
            result = ctl.setting_control("adb", "s", "Scaling filter", None, None)
        self.assertEqual(result["drawerPage"], "display")
        clicks = [c[1]["tag"] for c in provider.calls if c[0] == "ui" and c[1]["op"] == "click"]
        self.assertEqual(clicks, ["drawer-section-display"])

    def test_opens_the_steam_sheet_for_sheet_settings(self):
        missing = {"ok": False, "error": {"code": "NO_SUCH_SETTING", "message": "no"}}
        found = {"ok": True, "setting": {"kind": "choice", "value": "Auto"}}
        provider = FakeProvider({
            ("settings", "get"): [missing, found],
            ("settings", "list"): {"ok": True, "settings": [
                {"title": "Offline mode", "place": "sheet", "opens": False,
                 "path": ["Steam or Desktop options (swipe up)", "Steam", "Offline mode"]}]},
            ("ui", "click"): {"ok": True},
        })
        with unittest.mock.patch.object(ctl, "provider_call", provider), \
                unittest.mock.patch.object(ctl, "run_adb", lambda *a, **k: completed()), \
                unittest.mock.patch.object(ctl, "wait_sleep"):
            self.assertTrue(ctl.setting_control("adb", "s", "Offline mode", None, None)["ok"])
        clicks = [c[1]["tag"] for c in provider.calls if c[0] == "ui"]
        self.assertEqual(clicks, ["rail-steam", "sheet-open"])

    def test_here_does_not_navigate(self):
        provider = FakeProvider({("settings", "get"): {"ok": False, "error": {"code": "NO_SUCH_SETTING", "message": "x"}}})
        with unittest.mock.patch.object(ctl, "provider_call", provider):
            with self.assertRaises(ctl.ControlError):
                ctl.setting_control("adb", "s", "Frame limit", None, None, navigate=False)
        self.assertEqual(len(provider.calls), 1)


class ScreenTest(unittest.TestCase):
    def test_display_names(self):
        self.assertEqual(ctl.display_arg("4"), 4)
        self.assertEqual(ctl.display_arg("Bottom"), "second")
        self.assertEqual(ctl.display_arg("top"), "main")
        with self.assertRaises(argparse.ArgumentTypeError):
            ctl.display_arg("left")

    def test_second_display_is_the_lowest_other_id(self):
        found = [{"display": 0}, {"display": 5}, {"display": 3}]
        with unittest.mock.patch.object(ctl, "displays", return_value=found):
            self.assertEqual(ctl.logical_display("adb", "s", "second"), 3)
            self.assertEqual(ctl.logical_display("adb", "s", "main"), 0)

    def test_screenshot_defaults_to_a_temp_file(self):
        path = ctl.default_capture_path(3)
        self.assertTrue(path.endswith("-d3.png"))
        self.assertIn("droiddeckctl", path)

    def test_screen_change(self):
        frames = [b"a", b"a", b"b"]
        with unittest.mock.patch.object(ctl, "run_adb", lambda *a, **k: completed(frames.pop(0))), \
                unittest.mock.patch.object(ctl, "physical_display", return_value=None), \
                unittest.mock.patch.object(ctl, "wait_sleep"):
            self.assertTrue(ctl.wait_screen_change("adb", "s", None, 5)["changed"])

    def test_wait_change_reports_an_unchanged_screen(self):
        args = argparse.Namespace(wait_change=True, watch_display=None, change_timeout=0)
        with unittest.mock.patch.object(ctl, "run_adb", lambda *a, **k: completed(b"same")), \
                unittest.mock.patch.object(ctl, "physical_display", return_value=None), \
                unittest.mock.patch.object(ctl, "logical_display", return_value=None):
            result = ctl.with_screen_change("adb", "s", args, lambda: {"ok": True})
        self.assertFalse(result["screenChanged"])

    def test_wait_change_keeps_the_input_result_when_capture_fails(self):
        args = argparse.Namespace(wait_change=True, watch_display=None, change_timeout=5)
        frames = [completed(b"before"), completed(b"", returncode=1, stderr=b"screencap died")]
        with unittest.mock.patch.object(ctl, "run_adb", lambda *a, **k: frames.pop(0)), \
                unittest.mock.patch.object(ctl, "physical_display", return_value=None), \
                unittest.mock.patch.object(ctl, "logical_display", return_value=None):
            result = ctl.with_screen_change("adb", "s", args, lambda: {"ok": True, "sent": "a"})
        self.assertTrue(result["ok"])
        self.assertEqual(result["sent"], "a")
        self.assertIsNone(result["screenChanged"])
        self.assertEqual(result["observationError"]["code"], "SCREENSHOT_FAILED")


class ParserTest(unittest.TestCase):
    def parse(self, *argv):
        return ctl.build_parser().parse_args(list(argv))

    def test_hands_off_commands(self):
        self.assertEqual(self.parse("setting", "set", "Frame limit", "30").command, "settings")
        self.assertEqual(self.parse("screenshot", "-o", "x.png").out, "x.png")
        self.assertIsNone(self.parse("screenshot").path)
        self.assertEqual(self.parse("drawer", "page", "hud").page, "hud")
        self.assertEqual(self.parse("prefs", "get", "session", "orientation").keys, ["orientation"])
        self.assertIsNone(self.parse("prefs", "set", "session", "k", "v").type)
        self.assertTrue(self.parse("input", "gamepad", "a", "--wait-change").wait_change)
        self.assertEqual(self.parse("android", "key", "BACK", "--display", "bottom").display, "second")
        self.assertEqual(self.parse("pacing", "--layer", "Surface").layer, "Surface")

    def test_android_keys(self):
        self.assertEqual(ctl.android_key("back"), "KEYCODE_BACK")
        self.assertEqual(ctl.android_key("KEYCODE_HOME"), "KEYCODE_HOME")
        self.assertEqual(ctl.android_key("4"), "4")


DEVICES = (b"List of devices attached\n"
           b"192.168.0.96:5555      device product:sun model:Retroid_Pocket_Duo device:sun transport_id:5\n"
           b"adb-7956-x._adb-tls-connect._tcp device product:sun model:Retroid_Pocket_Duo device:sun transport_id:6\n"
           b"10.0.0.2:5555          device product:kalama model:AYN_Thor device:kalama transport_id:7\n")


class DeviceTest(unittest.TestCase):
    def fake_run(self, dead=()):
        def run(adb, *args, timeout=15):
            if args[:2] == ("devices", "-l"):
                return subprocess.CompletedProcess(args, 0, DEVICES.decode(), "")
            serial = args[1]
            if args[2:4] == ("shell", "getprop"):
                return subprocess.CompletedProcess(args, 0, "7956\n" if "96" in serial or "7956" in serial else "thor\n", "")
            if args[2:] == ("shell", "echo", "ok"):
                return subprocess.CompletedProcess(args, 1 if serial in dead else 0, "" if serial in dead else "ok\n", "")
            if args[2:] == ("get-state",):
                return subprocess.CompletedProcess(args, 1, "", "not found")
            raise AssertionError(args)
        return run

    def test_groups_transports_per_device(self):
        with unittest.mock.patch.object(adb_device, "_run", self.fake_run()):
            found = adb_device.devices("adb")
        self.assertEqual([(d["model"], len(d["transports"])) for d in found], [("Retroid_Pocket_Duo", 2), ("AYN_Thor", 1)])

    def test_several_devices_fail_loudly_with_models(self):
        with unittest.mock.patch.object(adb_device, "_run", self.fake_run()), \
                unittest.mock.patch.dict("os.environ", {}, clear=True):
            with self.assertRaises(adb_device.DeviceResolutionError) as raised:
                adb_device.resolve_serial("adb")
        self.assertIn("Retroid_Pocket_Duo via", str(raised.exception))
        self.assertIn("AYN_Thor", str(raised.exception))

    def test_model_name_picks_a_transport_that_answers(self):
        dead = {"adb-7956-x._adb-tls-connect._tcp"}
        with unittest.mock.patch.object(adb_device, "_run", self.fake_run(dead)), \
                unittest.mock.patch.dict("os.environ", {}, clear=True):
            self.assertEqual(adb_device.resolve_serial("adb", "retroid"), "192.168.0.96:5555")



class AppFrontTest(unittest.TestCase):
    RUNNING = {"ok": True, "session": {"running": True, "suspended": False}}
    FRONT = {"ok": True, "command": "resume", "front": True}
    SESSION_TOP = b"  topResumedActivity=ActivityRecord{1 u0 com.droiddeck.launcher/.SessionActivity t5}"
    OTHER_TOP = b"  topResumedActivity=ActivityRecord{1 u0 com.other.app/.Main t9}"

    def run_front(self, answers, tops=()):
        shell = []
        tops = list(tops)

        def adb(adb, serial, *a, **k):
            shell.append(a)
            if a[-1:] == ("dumpsys activity activities | grep topResumedActivity",):
                return completed(tops.pop(0) if len(tops) > 1 else (tops[0] if tops else b""))
            return completed()

        provider = FakeProvider(answers)
        with unittest.mock.patch.object(ctl, "provider_call", provider), \
                unittest.mock.patch.object(ctl, "run_adb", adb), \
                unittest.mock.patch.object(ctl.time, "sleep", lambda s: None), \
                unittest.mock.patch.object(ctl.time, "monotonic", itertools.count().__next__):
            ctl.app_control("adb", "s", "front")
        return provider, [a for a in shell if "am" in a]

    def test_a_running_session_comes_back_instead_of_the_launcher(self):
        provider, starts = self.run_front({"state": self.RUNNING, "resume": self.FRONT}, [self.SESSION_TOP])
        self.assertEqual([c[0] for c in provider.calls], ["state", "resume"])
        self.assertEqual(starts, [])

    def test_a_blocked_start_retries_with_the_launcher_visible(self):
        provider, starts = self.run_front({"state": self.RUNNING, "resume": self.FRONT},
                                          [self.OTHER_TOP] * 5 + [self.SESSION_TOP])
        self.assertEqual([c[0] for c in provider.calls], ["state", "resume", "resume"])
        self.assertEqual(len(starts), 1)

    def test_a_session_that_never_comes_to_the_front_is_an_error(self):
        with self.assertRaises(ctl.ControlError) as caught:
            self.run_front({"state": self.RUNNING, "resume": self.FRONT}, [self.OTHER_TOP])
        self.assertEqual(caught.exception.code, "SESSION_NOT_FRONT")

    def test_a_package_variant_names_the_session_in_full(self):
        top = b"  topResumedActivity=ActivityRecord{1 u0 com.example.variant/com.droiddeck.launcher.SessionActivity t5}"
        with unittest.mock.patch.object(ctl, "PACKAGE", "com.example.variant"):
            provider, starts = self.run_front({"state": self.RUNNING, "resume": self.FRONT}, [top])
        self.assertEqual(starts, [])

    def test_a_session_that_stays_behind_exits_with_the_session_code(self):
        self.assertEqual(ctl.exit_code(ctl.ControlError("x", "SESSION_NOT_FRONT")),
                         ctl.exit_code(ctl.ControlError("x", "NO_ACTIVE_SESSION")))

    def test_a_suspended_session_is_not_resumed_and_the_launcher_opens(self):
        provider, starts = self.run_front({"state": {"ok": True, "session": {"running": True, "suspended": True}}})
        self.assertEqual([c[0] for c in provider.calls], ["state"])
        self.assertEqual(len(starts), 1)
        self.assertIn(f"{ctl.PACKAGE}/{ctl.FRONT_END}", starts[0])

    def test_without_a_session_the_launcher_opens(self):
        provider, starts = self.run_front({"state": {"ok": True, "session": {"running": False}}})
        self.assertEqual(len(starts), 1)
        self.assertIn(f"{ctl.PACKAGE}/{ctl.FRONT_END}", starts[0])


if __name__ == "__main__":
    unittest.main()

