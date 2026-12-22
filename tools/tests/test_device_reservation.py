import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import device_reservation as lease


class ReservationTest(unittest.TestCase):
    def setUp(self):
        self.state = {"boot": "a", "queue": []}
        self.take("windows")

    def take(self, key, queue=False):
        return lease.change(self.state, 100, 1000, key, "reserve",
                            info={"owner": key, "human": False}, queue=queue)

    def test_owner_only(self):
        for action in ("touch", "release", "hold", "hide"):
            with self.assertRaises(lease.LeaseError):
                lease.change(self.state, 105, 1005, "linux", action)
        self.assertFalse(self.take("linux"))
        self.assertNotIn("id", lease.public(self.state, 110, 900))

    @unittest.skipUnless(sys.platform.startswith("linux"), "executes the device guard with procfs")
    def test_bounded_dispatch_rechecks_revision_policy_boot_and_expiry(self):
        with tempfile.TemporaryDirectory() as root, patch.dict(lease.os.environ, DD_LEASE="owner"):
            policy = Path(root, "personal")
            saved = Path(root, "state")
            now = int(float(Path("/proc/uptime").read_text().split()[0]))
            self.state["boot"] = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
            self.state["lease"].update(id=lease.hashlib.sha256(b"owner").hexdigest(), until=now+100)
            with patch.object(lease, "ROOT", root), patch.object(lease, "CONTROL", str(policy)), \
                    patch.object(lease, "snapshot", return_value=("rev", self.state, now, 1000)), \
                    patch.object(lease.subprocess, "run") as dispatch:
                lease.bounded_shell("adb", "device", "echo 'ready'", 60)
                self.assertEqual(dispatch.call_args.kwargs["timeout"], 70)
                self.assertFalse(dispatch.call_args.kwargs["capture_output"])
                script = dispatch.call_args.args[0][-1]

            def run(text):
                return subprocess.run(["sh", "-c", text], capture_output=True, text=True).stdout

            saved.write_text("rev\n")
            self.assertEqual(run(script), "ready\n")
            saved.write_text("successor\n")
            self.assertEqual(run(script), "")
            saved.write_text("rev\n")
            policy.write_text("request")
            self.assertEqual(run(script), "")
            policy.unlink()
            self.assertEqual(run(script.replace(self.state["boot"], "old")), "")
            self.assertEqual(run(script.replace(f"-le {now+35}", "-le 0")), "")
            self.assertEqual(self.state["lease"]["beat"], 100)

    def test_new_work_refusal_leaves_expiry_and_heartbeat_alone(self):
        for reason in ({"_requested": True}, {"queue": [{"owner": "next"}]}, {"_personal": {}}):
            state = dict(self.state, **reason)
            before = dict(state["lease"])
            with self.assertRaises(lease.LeaseError):
                lease.change(state, 900, 1800, "windows", "admit")
            self.assertEqual(before, state["lease"])
        self.state["lease"]["human"] = True
        self.assertTrue(lease.change(self.state, 760, 1660, "windows", "admit", seconds=220))
        with self.assertRaisesRegex(lease.LeaseError, "ending soon"):
            lease.change(self.state, 760, 1660, "windows", "admit", seconds=480)
        self.assertEqual(self.state["lease"]["until"], 1000)
        for now in (761, 880, 910):
            with self.assertRaisesRegex(lease.LeaseError, "ending soon"):
                lease.change(self.state, now, now + 900, "windows", "admit", seconds=220)
            self.assertEqual(self.state["lease"]["until"], 1000)

    def test_watermark_shows_task_without_changing_cli_identity(self):
        self.state["lease"].update(owner="Claude@desktop/abc", purpose="  Library\nratings ", pr=4114, hidden=140)
        self.take("linux", queue=True)
        self.assertEqual({"owner": "#4114 · Library ratings", "pr": 4114, "until": 1000,
                          "claim": self.state["lease"]["claim"], "beat": 100, "generation": "",
                          "waiting": 1, "hidden": 140, "human": False}, lease.watermark(self.state))
        self.assertEqual("Claude@desktop/abc", lease.public(self.state, 110, 900)["owner"])

    def controlled(self, policy, now=110, boot=4):
        raw = f"{now} a 1000 pids:\nrev\n{json.dumps(self.state)}\ncontrol:{boot}\n{json.dumps(policy)}"
        with patch.object(lease, "shell", return_value=raw):
            return lease.snapshot("adb", "test")[1]

    def test_takeback_fences_old_token_even_after_release(self):
        for policy in ({"forever": True}, {"blocked": True}, {"boot": 4, "until": 120}):
            state = self.controlled(dict(policy, generation="new"))
            self.assertEqual("human", lease.public(state, 110, 1000)["status"])
            self.assertFalse(lease.change(state, 110, 1000, "linux", "reserve", adopt=True, queue=True))
        for boot in (4, 5):
            state = self.controlled({"boot": 4, "until": 120, "generation": "new"}, now=121, boot=boot)
            with self.assertRaises(lease.LeaseError):
                lease.change(state, 121, 1000, "windows", "touch")
            self.assertTrue(lease.change(state, 121, 1000, "linux", "reserve", info={"human": False}))
            self.assertEqual("new", state["lease"]["generation"])

    def test_handoff_beats_waiters_on_release_or_timeout(self):
        self.take("linux", queue=True)
        policy = {"request": self.state["lease"]["claim"]}
        state = self.controlled(policy)
        self.assertTrue(lease.public(state, 110, 1000)["handoffRequested"])
        lease.change(state, 120, 1000, "windows", "hold", seconds=3600)
        self.assertEqual(1000, state["lease"]["until"])
        lease.change(state, 130, 1000, "windows", "release")
        for held in (state, self.controlled(policy, now=1001)):
            self.assertEqual("human", lease.public(held, 1001, 1000)["status"])
            self.assertFalse(lease.change(held, 1001, 1000, "linux", "reserve"))

    def test_task_only_and_fallback_labels(self):
        data = self.state["lease"]
        data.update(purpose="Controller navigation")
        self.assertEqual("Controller navigation", lease.watermark(self.state)["owner"])
        data.update(pr=42, purpose="#42 " + "x" * 90)
        self.assertEqual("#42 " + "x" * 43 + "…", lease.watermark(self.state)["owner"])
        data.update(pr=None, purpose=" ", human=True)
        self.assertEqual("Personal use", lease.watermark(self.state)["owner"])
        lease.change(self.state, 110, 1010, "windows", "release")
        self.assertEqual({"waiting": 0}, lease.watermark(self.state))

    def test_fifo_and_release(self):
        for key in ("linux", "mac", "linux"):
            self.assertFalse(self.take(key, queue=True))
        lease.change(self.state, 110, 1010, "windows", "release")
        self.assertFalse(self.take("mac"))
        self.assertTrue(self.take("linux"))
        self.assertEqual(["mac"], lease.public(self.state, 110, 1010)["waiting"])

    def test_uptime_and_boot(self):
        self.take("linux", queue=True)
        for now, boot, expected in ((150, "a", "reserved"), (1000, "a", "available"), (1, "b", "available")):
            raw = f"{now} {boot} 42 pids:\nrev\n{json.dumps(self.state)}"
            with patch.object(lease, "shell", return_value=raw):
                status = lease.public(*lease.snapshot("adb", "test")[1:])
            self.assertEqual(expected, status["status"])
            self.assertFalse(status["waiting"])

    def test_cancel_only_drops_own_position(self):
        self.take("mac", queue=True)
        self.take("linux", queue=True)
        lease.change(self.state, 110, 1010, "mac", "cancel")
        status = lease.public(self.state, 110, 1010)
        self.assertEqual(["linux"], status["waiting"])
        self.assertEqual("windows", status["owner"])

    def test_session_service_survives_worker_exec(self):
        with patch.object(lease, "shell", return_value="110 a 1000 pids:ServiceRecord{abcd,\nempty"):
            _, state, now, wall = lease.snapshot("adb", "test")
        self.assertEqual("check-active-session", lease.public(state, now, wall)["status"])
        self.assertFalse(lease.change(state, now, wall, "other", "reserve"))

    def test_stale_snapshot_retries_before_starting_guarded_command(self):
        with patch.object(lease, "shell", return_value="retry") as shell:
            self.assertFalse(lease.commit("adb", "test", "revision", self.state, "pkg", 100))
        script = shell.call_args.args[2]
        self.assertLess(script.index("flock -x"), script.index("read up"))
        self.assertLess(script.index("read up"), script.index("mv next state"))
        self.assertIn("-gt 105", script)
        self.assertIn("-ge 1000", script)

    def test_hold_and_hidden_do_not_shorten_on_activity(self):
        for op, duration in (("hold", 1800), ("hide", 300), ("touch", 900)):
            lease.change(self.state, 120, 0, "windows", op, seconds=duration)
        status = lease.public(self.state, 130, 10)
        self.assertEqual(1790, status["remaining"])
        self.assertEqual(290, status["hiddenSeconds"])

    def test_lost_race_reads_winner_before_retry(self):
        first = ("empty", {"boot": "a", "queue": []}, 100, 1000)
        second = ("rev", self.state, 101, 1001)
        with patch.object(lease, "snapshot", side_effect=[first, second]), \
                patch.object(lease, "commit", return_value=False) as commit:
            self.assertIsNone(lease.update("adb", "test", "pkg", "linux", "reserve",
                                           info={"owner": "linux", "human": False}))
            commit.assert_called_once()

    def test_lost_acknowledgement_confirms_only_own_claim(self):
        first = ("empty", {"boot": "a", "queue": []}, 100, 1000)
        saved = ("new", first[1], 102, 1002)
        with patch.object(lease, "snapshot", side_effect=[first, saved]), \
                patch.object(lease, "commit", side_effect=lease.DeviceResolutionError("timeout")):
            status = lease.update("adb", "test", "pkg", "linux", "reserve",
                                  info={"owner": "linux", "human": False})
        self.assertEqual("linux", status["owner"])

    def test_disconnect_returns_recoverable_claim_without_releasing(self):
        first = ("empty", {"boot": "a", "queue": []}, 100, 1000)
        offline = lease.DeviceResolutionError("offline")
        with patch.object(lease, "snapshot", side_effect=[first, offline]), \
                patch.object(lease, "commit", side_effect=offline) as commit, \
                self.assertRaises(lease.UnconfirmedClaim) as caught:
            lease.update("adb", "test", "pkg", "claim-key", "reserve",
                         info={"owner": "linux", "human": False})
        self.assertEqual(("test", "claim-key"), (caught.exception.serial, caught.exception.token))
        commit.assert_called_once()

    def test_filters_and_unknown_devices(self):
        from argparse import Namespace
        args = Namespace(dual_screen=True, root=True, gpu="adreno", soc="8550", min_free=512)
        group = dict(serial="thor", screens=2, suPresent=True, soc="QCS8550", gpu="Adreno 740", freeMiB=1024)
        self.assertTrue(lease.matches(group, args))
        self.assertFalse(lease.matches(dict(group, screens=1), args))
        self.assertFalse(lease.matches({}, args))

    def test_new_game_after_release_needs_explicit_adoption(self):
        self.state["workers"] = ["123"]
        lease.change(self.state, 120, 1000, "windows", "release")
        self.assertEqual("available", lease.public(self.state, 121, 1001)["status"])
        self.state["workers"].append("456")
        self.assertFalse(self.take("linux"))
        self.assertTrue(lease.change(self.state, 122, 1002, "linux", "reserve", adopt=True,
                                     info={"owner": "linux", "human": False}))


class OnlineClaimTest(unittest.TestCase):
    """Two devices whose stored state lives in memory. Only the adb round trip is replaced."""

    def setUp(self):
        self.stored = {name: {"boot": "a", "queue": [], "workers": []} for name in ("fit", "thor")}
        self.now = 100
        self.unreachable = set()
        self.real_snapshot, self.real_commit = lease.snapshot, lease.commit
        self.after_commit = None
        for name, value in (("devices", self.devices), ("snapshot", self.snapshot), ("commit", self.commit),
                            ("unavailable", lambda adb: [])):
            patcher = patch.object(lease, name, side_effect=value)
            patcher.start()
            self.addCleanup(patcher.stop)
        for name in self.stored:
            lease.change(self.stored[name], 100, 1000, self.key(name), "reserve",
                         info={"owner": name + "-agent", "purpose": "Test " + name, "human": False})

    @staticmethod
    def key(name):
        return lease.hashlib.sha256(name.encode()).hexdigest()

    def devices(self, adb):
        return [{"model": name.upper(), "transports": [name]} for name in self.stored]

    def snapshot(self, adb, serial):
        if serial in self.unreachable:
            raise lease.DeviceResolutionError("offline")
        state = json.loads(json.dumps(self.stored[serial]))
        raw = "0 a 1000 pids:" + ",".join(state["workers"]) + chr(10) + "rev" + chr(10) + json.dumps(state)
        with patch.object(lease, "shell", return_value=raw.replace("0", str(self.now), 1)):
            return self.real_snapshot(adb, serial)

    def commit(self, adb, serial, revision, state, package, sampled):
        self.stored[serial] = state
        if self.after_commit:
            hook, self.after_commit = self.after_commit, None
            hook()
        return True

    def act(self, name, action, **options):
        with patch.dict(lease.os.environ, DD_LEASE=name):
            return lease.guard("adb", name, "package", action, **options)

    def claim(self, name, **options):
        with patch.dict(lease.os.environ, DD_LEASE=name):
            return lease.claim_online("adb", name, "package", **options)

    def test_second_device_defers_until_the_first_goes_offline(self):
        self.assertEqual([], self.claim("fit"))
        self.assertEqual([], self.claim("fit"))
        with self.assertRaisesRegex(lease.OnlineBusy, "FIT is the online device .fit-agent: Test fit"):
            self.claim("thor")
        self.assertNotIn("online", self.stored["thor"])
        self.act("fit", "offline")
        self.claim("thor")
        self.assertIn("online", self.stored["thor"])

    def test_simultaneous_claims_step_back(self):
        def thor_claims_too():
            lease.change(self.stored["thor"], 100, 1000, self.key("thor"), "online")
        self.after_commit = thor_claims_too
        with self.assertRaises(lease.OnlineBusy):
            self.claim("fit")
        self.assertNotIn("online", self.stored["fit"])

    def test_unconfirmed_claim_expires(self):
        def connection_drops():
            self.unreachable.add("fit")
        self.after_commit = connection_drops
        with self.assertRaises(lease.DeviceResolutionError):
            self.claim("fit")
        self.unreachable.clear()
        self.assertIn("online", self.stored["fit"])
        with self.assertRaises(lease.OnlineBusy):
            self.claim("thor")
        self.now += 60
        self.claim("thor")
        with self.assertRaisesRegex(lease.LeaseError, "expired before it was confirmed"):
            self.act("fit", "confirm-online")

    @unittest.skipUnless(sys.platform.startswith("linux"), "runs the device's commit script")
    def test_confirming_is_refused_on_the_device_after_the_deadline(self):
        state = self.stored["fit"]
        state["boot"] = Path("/proc/sys/kernel/random/boot_id").read_text().strip()
        lease.change(state, 100, 1000, self.key("fit"), "online")
        lease.change(state, 158, 1058, self.key("fit"), "confirm-online")
        for uptime, saved in ((158, True), (160, False), (164, False)):
            with tempfile.TemporaryDirectory() as root, patch.object(lease, "ROOT", root + "/state-dir"):
                clock = Path(root, "uptime")
                clock.write_text(f"{uptime}.50 1.00\n")

                def run(adb, serial, script):
                    script = script.replace("/proc/uptime", str(clock))
                    return subprocess.run(["sh", "-c", script], capture_output=True, text=True).stdout.strip()

                with patch.object(lease, "shell", side_effect=run):
                    self.assertEqual(saved, self.real_commit("adb", "fit", "empty", state, "package", 158))
                self.assertEqual(saved, Path(root, "state-dir", "state").exists())

    def test_confirmed_claim_lasts_as_long_as_the_lease(self):
        self.claim("fit")
        self.now += 800
        with self.assertRaises(lease.OnlineBusy):
            self.claim("thor")

    def test_waiter_claims_once_the_device_is_free(self):
        self.claim("fit")
        with patch.object(lease.time, "sleep", side_effect=lambda _: self.act("fit", "offline")):
            self.claim("thor", wait=60)
        self.assertIn("online", self.stored["thor"])

    def test_unreachable_device_is_named(self):
        self.unreachable.add("thor")
        with self.assertRaisesRegex(lease.OnlineBusy, "THOR did not answer") as caught:
            self.claim("fit")
        self.assertEqual("ONLINE_UNCHECKED", caught.exception.code)
        self.assertNotIn("online", self.stored["fit"])
        self.assertEqual(["THOR"], self.claim("fit", ignore_unreachable=True))

    def test_commands_sharing_a_lease_do_not_withdraw_a_confirmed_claim(self):
        def sibling_confirms_then_thor_claims():
            self.act("fit", "confirm-online", attempt=self.stored["fit"]["online"]["attempt"])
            lease.change(self.stored["thor"], 100, 1000, self.key("thor"), "online")
        self.after_commit = sibling_confirms_then_thor_claims
        self.assertEqual([], self.claim("fit"))
        self.assertNotIn("pending", self.stored["fit"]["online"])
        with self.assertRaises(lease.OnlineBusy):
            self.claim("thor")

    def test_only_the_attempt_that_checked_the_others_confirms_or_withdraws(self):
        self.act("fit", "online", attempt="old")
        self.act("fit", "online", attempt="new")
        with self.assertRaisesRegex(lease.LeaseError, "expired before it was confirmed"):
            self.act("fit", "confirm-online", attempt="old")
        self.act("fit", "withdraw-online", attempt="old")
        self.act("fit", "confirm-online", attempt="new")
        self.assertNotIn("pending", self.stored["fit"]["online"])

    def test_inherited_claim_that_ended_meanwhile_is_claimed_again(self):
        self.claim("fit")
        real, calls = self.snapshot, []

        def session_ends_after_the_first_look(adb, serial):
            calls.append(serial)
            if len(calls) == 2:
                self.stored["fit"].pop("online")
            return real(adb, serial)
        with patch.object(lease, "snapshot", side_effect=session_ends_after_the_first_look):
            self.claim("fit")
        self.assertNotIn("pending", self.stored["fit"]["online"])

    def test_second_build_cannot_reuse_a_confirmed_claim(self):
        self.claim("fit")
        with patch.dict(lease.os.environ, DD_LEASE="fit"):
            with self.assertRaisesRegex(lease.LeaseError, "already online in package"):
                lease.claim_online("adb", "fit", "other")

    def test_second_build_does_not_share_a_claim_confirmed_meanwhile(self):
        def other_build_confirms(thor_too):
            with patch.dict(lease.os.environ, DD_LEASE="fit"):
                lease.guard("adb", "fit", "other", "online", attempt="other")
                lease.guard("adb", "fit", "other", "confirm-online", attempt="other")
            if thor_too:
                lease.change(self.stored["thor"], 100, 1000, self.key("thor"), "online")
        for thor_too in (False, True):
            self.stored["fit"].pop("online", None)
            self.after_commit = lambda: other_build_confirms(thor_too)
            with self.assertRaisesRegex(lease.LeaseError, "already online in other"):
                self.claim("fit")
            self.assertEqual("other", self.stored["fit"]["online"]["package"])

    def test_unidentified_transport_of_the_same_device_is_not_another_holder(self):
        alias = [{"model": "FIT", "transports": ["fit"]}, {"model": None, "transports": ["fit-alias"]}]
        real = self.snapshot
        with patch.object(lease, "devices", return_value=alias):
            with patch.object(lease, "snapshot", side_effect=lambda adb, serial: real(adb, "fit")):
                self.assertEqual([], self.claim("fit"))

    def test_offline_transports_are_named(self):
        with patch.object(lease, "unavailable", return_value=["192.0.2.1:5555"]):
            self.assertEqual(["192.0.2.1:5555"], self.claim("fit"))
            self.assertEqual(["192.0.2.1:5555"], self.claim("fit"))
        listing = subprocess.CompletedProcess([], 0, chr(10).join(
            ("List of devices attached", "a (2)._adb" + chr(9) + "offline", "b" + chr(9) + "device", "")), "")
        with patch("adb_device._run", return_value=listing):
            self.assertEqual(["a (2)._adb"], lease.sys.modules["adb_device"].unavailable("adb"))
        with patch("adb_device._run", side_effect=lease.DeviceResolutionError("adb timed out")):
            self.assertEqual([], lease.sys.modules["adb_device"].unavailable("adb"))

    def test_adopting_an_online_device_takes_its_claim_over(self):
        self.claim("fit")
        state = self.stored["fit"]
        state["workers"] = ["session"]
        state.pop("lease")
        lease.change(state, 100, 1000, self.key("next"), "reserve", adopt=True,
                     info={"owner": "next-agent", "purpose": "Next", "human": False})
        state["workers"] = []  # Stopping the session does not end the new owner's duty to sign out.
        claim = self.snapshot("adb", "fit")[1]["online"]
        self.assertEqual((self.key("next"), "next-agent", "package"), (claim["id"], claim["owner"], claim["package"]))
        self.assertNotIn("pending", claim)
        with patch.dict(lease.os.environ, DD_LEASE="next"):
            self.assertEqual([], lease.claim_online("adb", "fit", "package"))

    def test_adopting_does_not_take_an_unconfirmed_claim_over(self):
        self.act("fit", "online", attempt="old")
        state = self.stored["fit"]
        state["workers"] = ["session"]
        state.pop("lease")
        lease.change(state, 100, 1000, self.key("next"), "reserve", adopt=True, info={"owner": "next", "human": False})
        self.assertNotIn("online", state)

    @unittest.skipUnless(sys.platform.startswith("linux"), "runs the device's commit script")
    def test_taking_a_claim_over_is_refused_on_the_device_once_the_session_ended(self):
        self.claim("fit")
        state = self.stored["fit"]
        state.update(boot=Path("/proc/sys/kernel/random/boot_id").read_text().strip(), workers=["7"])
        del state["lease"], state["_deadline"]
        now = int(float(Path("/proc/uptime").read_text().split()[0]))
        lease.change(state, now, 1000, self.key("next"), "reserve", adopt=True, info={"owner": "next", "human": False})
        for name, saved in (("com.droiddeck.launcher:g1", True), ("com.other", False)):
            with tempfile.TemporaryDirectory() as root, patch.object(lease, "ROOT", root + "/state-dir"):
                for tool, line in (("ps", "7 " + name), ("dumpsys", "")):
                    Path(root, tool).write_text(chr(10).join(("#!/bin/sh", "echo '" + line + "'", "")))
                    Path(root, tool).chmod(0o755)

                def run(adb, serial, script):
                    path = root + ":" + lease.os.environ["PATH"]
                    return subprocess.run(["sh", "-c", script], capture_output=True, text=True,
                                          env=dict(lease.os.environ, PATH=path)).stdout.strip()

                with patch.object(lease, "shell", side_effect=run):
                    self.assertEqual(saved, self.real_commit("adb", "fit", "empty", state, "package", now))
                self.assertEqual(saved, Path(root, "state-dir", "state").exists())

    def test_going_online_again_keeps_the_sign_out_baseline(self):
        self.claim("fit")
        self.act("fit", "signing-out", baseline={"state": "Logged Off"})
        self.claim("fit")
        self.assertEqual({"state": "Logged Off"}, self.stored["fit"]["online"]["before"])

    def test_claim_needs_the_lease_and_no_handoff(self):
        with self.assertRaises(lease.LeaseError):
            lease.change(self.stored["fit"], 100, 1000, "stranger", "online")
        self.stored["fit"]["_requested"] = True
        with self.assertRaisesRegex(lease.LeaseError, "handoff"):
            self.claim("fit")

    def test_claim_outlives_its_lease_only_while_a_session_runs(self):
        self.claim("fit")
        state = self.stored["fit"]
        shown = lease.public(state, 100, 1000)["online"]
        self.assertEqual({"owner": "fit-agent", "purpose": "Test fit", "since": 1000, "leaseEnded": False,
                          "confirmed": True}, shown)
        state.pop("lease")
        self.assertNotIn("online", lease.public(state, 100, 1000))
        state["workers"] = ["session"]
        self.assertTrue(lease.public(state, 100, 1000)["online"]["leaseEnded"])
        with self.assertRaisesRegex(lease.OnlineBusy, "lease ended"):
            self.claim("thor")
