import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "release/virustotal-scan.sh"
FAKE_CURL = """#!/usr/bin/env python3
import json
import os
import sys

args = sys.argv[1:]
url = args[-1]
if "-w" in args:
    print(os.environ.get("FIXTURE_LOOKUP", "200"), end="")
elif url.endswith("/upload_url"):
    print(json.dumps({"data": "https://fixture.invalid/upload"}))
elif url.endswith("/upload"):
    print(json.dumps({"data": {"id": "fixture-id"}}))
elif "/analyses/" in url:
    print(json.dumps({"data": {"attributes": {"status": os.environ.get("FIXTURE_STATUS", "completed")}}}))
else:
    print(os.environ["FIXTURE_REPORT"])
"""


class VirusTotalScanTest(unittest.TestCase):
    def scan(self, stats, *, strict=True, lookup="200", status="completed", artifact=True):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake = root / "curl"
            fake.write_text(FAKE_CURL)
            fake.chmod(0o755)
            apk = root / "test.apk"
            apk.write_bytes(b"fixture, not a real binary")
            summary = root / "summary"
            env = {
                **os.environ,
                "PATH": str(root) + os.pathsep + os.environ["PATH"],
                "VT_API": "https://fixture.invalid/v3",
                "VT_API_KEY": "fixture-key",
                "FAIL_ON_DETECTION": str(int(strict)),
                "GITHUB_STEP_SUMMARY": str(summary),
                "POLL_SECONDS": "0",
                "TIMEOUT_SECONDS": "0",
                "FIXTURE_LOOKUP": lookup,
                "FIXTURE_STATUS": status,
                "FIXTURE_REPORT": json.dumps({"data": {"attributes": {
                    "last_analysis_stats": stats,
                    "last_analysis_results": {},
                }}}),
            }
            args = [str(apk)] if artifact else []
            result = subprocess.run(["bash", str(SCRIPT), *args], env=env,
                                    capture_output=True, text=True, timeout=10)
            return result, summary.read_text() if summary.exists() else ""

    def test_completed_zero_detection_passes(self):
        result, summary = self.scan({"malicious": 0, "suspicious": 0, "undetected": 67, "timeout": 1})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("| 0 | 68 | none |", summary)

    def test_either_kind_of_detection_fails(self):
        for category in ("malicious", "suspicious"):
            with self.subTest(category=category):
                stats = {"malicious": 0, "suspicious": 0, "undetected": 67}
                stats[category] = 1
                result, summary = self.scan(stats)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn("| 1 | 68 |", summary)

    def test_incomplete_or_malformed_reports_are_not_clean(self):
        for stats in (None, {}, {"malicious": 0, "undetected": 65},
                      {"malicious": 0, "suspicious": 0, "timeout": 8},
                      {"malicious": 0, "suspicious": 0, "undetected": -1}):
            with self.subTest(stats=stats):
                result, summary = self.scan(stats)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn("| unavailable |", summary)

    def test_pending_upload_fails_closed(self):
        result, summary = self.scan({}, lookup="404", status="queued")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("| pending |", summary)

    def test_no_apk_is_a_failure(self):
        result, _ = self.scan({}, artifact=False)
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("no APKs", result.stdout)

    def test_advisory_scan_still_warns_without_failing(self):
        result, summary = self.scan({"malicious": 1, "suspicious": 0, "undetected": 67}, strict=False)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("| 1 | 68 |", summary)
        self.assertIn("::warning", result.stdout)
