import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

from tools import mali_chromium_webgl as probe


GPU = {
    "auxAttributes": {"glRenderer": "ANGLE (ARM, Vulkan (Mali-G925), panvk)"},
    "featureStatus": {"vulkan": "enabled_on", "gpu_compositing": "enabled", "webgl": "enabled"},
}


class MaliChromiumTest(unittest.TestCase):
    def test_known_probe_failures_show_only_the_reason(self):
        for reason in ("No WebGL 2 context", "Page hidden", "WebGL context lost", "Read failed"):
            details = {"exception": {"description": "Error: " + reason + "\n    at file:///private/path"}}
            self.assertEqual(probe.probe_error(details), "WebGL probe did not complete: " + reason)

    def test_unknown_exception_stays_generic(self):
        for details in ({}, {"exception": {"description": "Error: Read failed file:///private/path"}}):
            self.assertEqual(probe.probe_error(details), "WebGL probe did not complete")

    def test_timing_threshold_before_rounding_and_nearest_rank(self):
        samples = [100.001, 100, 120] + [7] * 57
        self.assertEqual(probe.timing_ms(samples, 60), {"count": 60, "p95": 7, "max": 120, "over100": 2})

    def test_missing_or_invalid_timings_never_pass(self):
        for value in (None, False, "10", -1, float("nan"), float("inf")):
            with self.subTest(value=value), self.assertRaises(RuntimeError):
                probe.timing_ms([value], 1)
        with self.assertRaises(RuntimeError):
            probe.timing_ms([8] * 118, 119)

    def test_only_feature_selection_changes(self):
        profile = "/tmp/fresh profile"
        on = probe.command("/usr/bin/chromium", profile, True)
        off = probe.command("/usr/bin/chromium", profile, False)
        self.assertEqual(set(on) - set(off), {"--enable-features=Vulkan,VulkanFromANGLE"})
        self.assertEqual(set(off) - set(on), {"--enable-features=Vulkan", "--disable-features=VulkanFromANGLE"})
        for cmd in (on, off):
            self.assertEqual(cmd[-1], "about:blank")
            self.assertIn("--user-data-dir=" + profile, cmd)
            self.assertIn("--remote-debugging-pipe", cmd)
            self.assertFalse(any(a.startswith(("--no-sandbox", "--remote-debugging-port")) for a in cmd))

    def test_software_and_zink_are_inconclusive(self):
        for renderer in ("SwiftShader", "ANGLE (Mesa, zink Vulkan (Mali-G925 MESA_PANVK))"):
            with self.assertRaises(RuntimeError):
                probe.check_backend(dict(GPU, auxAttributes={"glRenderer": renderer}))
        for feature in GPU["featureStatus"]:
            status = {**GPU["featureStatus"], feature: "disabled_software"}
            with self.assertRaises(RuntimeError):
                probe.check_backend(dict(GPU, featureStatus=status))

    def test_incomplete_run_and_javascript_errors_never_pass(self):
        for evaluation in ({"result": {"value": {"reads": 479, "mismatches": 0}}}, {"exceptionDetails": {}}):
            pipe = Mock()
            pipe.call.side_effect = [
                {"targetInfos": [{"type": "page", "url": "about:blank", "targetId": "t"}]},
                {"sessionId": "s"}, {"product": "Chromium/123"}, {"processInfo": [{"type": "GPU", "id": 1}]},
                evaluation, {"gpu": GPU}, {"processInfo": [{"type": "GPU", "id": 1}]},
            ]
            with self.assertRaises(RuntimeError):
                probe.measure(pipe)

    def test_restart_is_inconclusive_even_when_all_reads_match(self):
        pipe = Mock()
        pipe.call.side_effect = [
            {"targetInfos": [{"type": "page", "url": "about:blank", "targetId": "t"}]},
            {"sessionId": "s"}, {"product": "Chromium/123"}, {"processInfo": [{"type": "GPU", "id": 1}]},
            {"result": {"value": {"reads": 480, "mismatches": 0}}}, {"gpu": GPU},
            {"processInfo": [{"type": "GPU", "id": 2}]},
        ]
        with self.assertRaisesRegex(RuntimeError, "restarted"):
            probe.measure(pipe)

    @patch.dict(os.environ, DISPLAY=":0")
    @patch.object(probe.shutil, "which", return_value="/usr/bin/chromium")
    @patch("builtins.print")
    def test_exit_codes_distinguish_mismatches_from_missing_coverage(self, emit, which):
        with patch.object(probe, "probe") as run:
            for flags, code in (([], 0), (["--control"], 1)):
                run.return_value = {"reads": 480, "mismatches": code * 3}
                with patch.object(sys, "argv", ["probe", *flags]):
                    self.assertEqual(probe.main(), code)
                run.assert_called_with(which.return_value, not flags)
            run.side_effect = TimeoutError("no GPU response")
            with patch.object(sys, "argv", ["probe"]):
                self.assertEqual(probe.main(), 2)
            self.assertEqual(emit.call_args.kwargs["file"], sys.stderr)

    @unittest.skipUnless(os.name == "posix", "Chromium debugging pipe uses POSIX file descriptors")
    def test_private_pipe_ignores_events_and_preserves_a_mismatch(self):
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "fake chromium"
            profile = Path(tmp) / "profile.txt"
            binary.write_text(f"""#!{sys.executable}
import json, os, sys
from pathlib import Path
Path({str(profile)!r}).write_text(sys.argv[1].split('=',1)[1])
responses = {{
    'Target.getTargets': {{'targetInfos':[{{'type':'page','url':'about:blank','targetId':'t'}}]}},
    'Target.attachToTarget': {{'sessionId':'s'}}, 'Browser.getVersion': {{'product':'Chromium/123'}},
    'SystemInfo.getProcessInfo': {{'processInfo':[{{'type':'GPU','id':1}}]}},
    'Runtime.evaluate': {{'result':{{'value':{{'reads':480,'mismatches':1,
        'batches':[120, 3] * 60, 'callbacks':[8] * 119}}}}}},
    'SystemInfo.getInfo': {{'gpu':{GPU!r}}}, 'Browser.close': {{}}
}}
while True:
    data = b''
    while not data.endswith(b'\\0'):
        block = os.read(3,1024)
        if not block: sys.exit(2)
        data += block
    req = json.loads(data[:-1])
    os.write(4,b'{{"method":"event"}}\\0')
    os.write(4,json.dumps(dict(id=req['id'],result=responses[req['method']])).encode()+b'\\0')
    if req['method']=='Browser.close':break
""")
            binary.chmod(0o700)
            result = probe.probe(str(binary), True)
            self.assertEqual(result["mismatches"], 1)
            self.assertEqual(result["timingMs"]["finishBatch"]["over100"], 60)
            self.assertEqual(result["timingMs"]["flushBatch"]["over100"], 0)
            self.assertEqual(result["timingMs"]["callbackInterval"]["count"], 119)
            self.assertEqual(result["browser"], "Chromium/123")
            self.assertFalse(Path(profile.read_text()).exists())


if __name__ == "__main__":
    unittest.main()
