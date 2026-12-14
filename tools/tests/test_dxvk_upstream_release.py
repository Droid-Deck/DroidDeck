import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]

PATCH = '''--- a/a.txt
+++ b/a.txt
@@ -1 +1 @@
-old
+new
'''

FAKE_GH = '''#!/bin/sh
echo "$*" >> "$CALLS"
case "$*" in
  api*dxvk/releases/latest*) echo "$DXVK_LATEST" ;;
  api*vkd3d-proton/releases/latest*) echo "$VKD3D_LATEST" ;;
  issue\\ list*) [ -z "$ISSUES_FAIL" ] || exit 1; printf '%s' "$ISSUES" ;;
  issue\\ create*) shift 2; while [ "$1" != --body ]; do shift; done; printf '%s' "$2" > "$BODY" ;;
esac
'''

FAKE_GIT = '''#!/bin/sh
echo "git $*" >> "$CALLS"
for last; do :; done
mkdir -p "$last"
printf '%s\\n' "$SOURCE" > "$last/a.txt"
'''


class UpstreamReleaseTest(unittest.TestCase):
    def run_watch(self, dxvk_latest='v1', source='old', issues='', issues_fail='', ok=True):
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            (d / 'tools/components').mkdir(parents=True)
            for f in ('upstream-release.sh', 'apply-series.sh'):
                shutil.copy(ROOT / 'tools/components' / f, d / 'tools/components' / f)
            for name in ('dxvk', 'vkd3d-proton'):
                series = d / 'tools' / name / 'patches'
                series.mkdir(parents=True)
                (series / 'release').write_text('v1\n')
                (series / '0001-change.patch').write_text(PATCH)
            (d / 'bin').mkdir()
            for tool, body in (('gh', FAKE_GH), ('git', FAKE_GIT)):
                (d / 'bin' / tool).write_text(body)
                (d / 'bin' / tool).chmod(0o755)
            env = {'PATH': f"{d / 'bin'}:/usr/bin:/bin", 'CALLS': str(d / 'calls'), 'BODY': str(d / 'body'),
                   'DXVK_LATEST': dxvk_latest, 'VKD3D_LATEST': 'v1', 'SOURCE': source, 'ISSUES': issues,
                   'GITHUB_REPOSITORY': 'o/r', 'TMPDIR': str(d), 'ISSUES_FAIL': issues_fail}
            run = subprocess.run(['bash', str(d / 'tools/components/upstream-release.sh')], env=env,
                                 capture_output=True, text=True)
            self.assertEqual(run.returncode == 0, ok, run.stderr)
            calls = (d / 'calls').read_text()
            body = (d / 'body').read_text() if (d / 'body').exists() else None
            return calls, body

    def test_pinned_latest_release_does_nothing(self):
        calls, body = self.run_watch()
        self.assertIsNone(body)
        self.assertNotIn('git clone', calls)
        self.assertNotIn('issue', calls)

    def test_new_release_opens_an_issue_saying_the_series_applies(self):
        calls, body = self.run_watch(dxvk_latest='v2')
        self.assertIn('issue create -R o/r --title dxvk v2 is out', calls)
        self.assertIn('--branch v2 https://github.com/doitsujin/dxvk.git', calls)
        self.assertIn('`tools/dxvk/patches` applies to v2', body)
        self.assertIn('DroidDeck builds v1', body)

    def test_new_release_reports_a_series_that_no_longer_applies(self):
        _, body = self.run_watch(dxvk_latest='v2', source='rewritten')
        self.assertIn('does not apply to v2', body)
        self.assertIn('0001-change.patch', body)

    def test_a_release_with_an_issue_is_not_reported_again(self):
        calls, body = self.run_watch(dxvk_latest='v2', issues='dxvk v2 is out\n')
        self.assertIsNone(body)
        self.assertNotIn('git clone', calls)

    def test_an_older_latest_release_is_not_reported(self):
        calls, body = self.run_watch(dxvk_latest='v0.9')
        self.assertIsNone(body)
        self.assertNotIn('issue', calls)

    def test_a_failed_issue_lookup_stops_without_opening_an_issue(self):
        calls, body = self.run_watch(dxvk_latest='v2', issues_fail='1', ok=False)
        self.assertIsNone(body)
        self.assertNotIn('issue create', calls)


if __name__ == '__main__':
    unittest.main()
