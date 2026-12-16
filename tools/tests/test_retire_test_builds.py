import base64
import contextlib
import io
import json
import os
import unittest
from http.client import IncompleteRead
from pathlib import Path
from unittest.mock import Mock, call, patch

from tools.release import retire_test_builds as retirement

from tools.release.update_catalog import ApiError, in_preview, iso_millis, keeps_test_build
from tools.release.retire_test_builds import retired

MERGED = "2026-11-14T20:00:00Z"
NOW = iso_millis(MERGED) + 3600_000


class FakeSource:
    def __init__(self, status=None):
        self.status = status
        self.asked = []

    def get(self, path):
        self.asked.append(path)
        if self.status is None:
            raise ApiError(404, "no")
        return {"status": self.status}


def pull(state="closed", merged_at=MERGED, draft=False, base="main"):
    return {"state": state, "merged_at": merged_at, "merge_commit_sha": "a" * 40, "draft": draft, "base": {"ref": base}}


class RetireTestBuildsTest(unittest.TestCase):
    def run_sweep(self, catalogs, *branches, ci_repo="example/ci", now=NOW, pr=None, configured="", pulls=None):
        source, ci = Mock(), Mock()
        if pulls is None:
            pulls = {17: pr or pull()}
        ci.get_all.return_value = [{"id": number + 26, "tag_name": f"pr-{number}"} for number in pulls]
        endpoint = f"/repos/{ci_repo}/contents/catalog.json"

        def read_catalog(path):
            branch = path.removeprefix(endpoint)
            row = catalogs[branch]
            if isinstance(row, Exception):
                raise row
            if row is None:
                raise retirement.ApiError(404, "missing catalog")
            if isinstance(row, str):
                row = {"schema": 1, "sourceRepo": "Example/App", "ciRepo": ci_repo, "preview": {"commit": row}}
            raw = row if isinstance(row, bytes) else json.dumps(row).encode()
            return {"content": base64.b64encode(raw).decode()}

        def source_get(path):
            if path.startswith("/repos/example/app/pulls/"):
                return pulls[int(path.rsplit("/", 1)[-1])]
            self.assertTrue(path.startswith("/repos/example/app/compare/" + "a" * 40 + "..."))
            return {"status": "behind" if path.endswith("c" * 40) else "ahead"}

        ci.get.side_effect = read_catalog
        source.get.side_effect = source_get
        args = ["retire_test_builds.py", "--source-repo", "example/app", "--ci-repo", ci_repo]
        for branch in branches:
            args.extend(["--branch", branch])
        with patch.dict(os.environ, CI_GITHUB_TOKEN="test", DROIDDECK_EXTRA_CATALOG_BRANCHES=configured), \
                patch("sys.argv", args), \
                patch.object(retirement, "GitHub", side_effect=[source, ci]), \
                patch("time.time", return_value=now / 1000), contextlib.redirect_stdout(io.StringIO()), \
                contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(0, retirement.main())
        self.assertEqual([call(endpoint + branch) for branch in catalogs], ci.get.call_args_list)
        return ci.request.call_args_list

    def test_official_catalog_uses_main_once(self):
        self.assertEqual([], self.run_sweep({"?ref=main": None}, "main", ci_repo="droid-deck/droiddeck-ci"))

    def test_all_bundled_retirement_steps_pass_the_same_repository_variable_as_data(self):
        workflows = Path(__file__).resolve().parents[2] / ".github/workflows"
        callers = []
        for path in workflows.glob("*.yml"):
            for step in path.read_text().split("\n      - "):
                if "tools/release/retire_test_builds.py" not in step:
                    continue
                callers.append(path.name)
                env, command = step.split("\n        run:", 1)
                self.assertIn("DROIDDECK_EXTRA_CATALOG_BRANCHES: ${{ vars.DROIDDECK_EXTRA_CATALOG_BRANCHES }}",
                              env.split("\n        env:", 1)[1])
                self.assertNotIn("DROIDDECK_EXTRA_CATALOG_BRANCHES", command)
        self.assertCountEqual(["build.yml", "pr-release-cleanup.yml", "pr-release-sweep.yml"], callers)

    def test_repository_feeds_are_additive_to_cli_and_implicit_feeds(self):
        configured = " main  dev\nrelease/mobile\n\ndev "
        feeds = ("?ref=main", "", "?ref=dev", "?ref=release%2Fmobile", "?ref=beta")
        for index, lagging in enumerate(feeds):
            with self.subTest(lagging=lagging):
                catalogs = dict.fromkeys(feeds[:index + 1], "b" * 40)
                catalogs[lagging] = "c" * 40
                self.assertEqual([], self.run_sweep(catalogs, "dev", "beta", configured=configured))

    def test_automatic_official_sweep_waits_for_configured_feeds(self):
        catalogs = {"?ref=main": "b" * 40, "?ref=dev": None}
        options = {"ci_repo": retirement.OFFICIAL_CI_REPO, "configured": "dev"}
        self.assertEqual([], self.run_sweep(catalogs, **options))
        catalogs["?ref=dev"] = "e" * 40
        self.assertEqual(2, len(self.run_sweep(catalogs, **options)))

    def test_staggered_fork_feeds_each_block_early_deletion(self):
        feeds = ("?ref=main", "", "?ref=dev", "?ref=release%2Fmobile")
        for index, lagging in enumerate(feeds):
            with self.subTest(lagging=lagging):
                catalogs = dict.fromkeys(feeds[:index + 1], "b" * 40)
                catalogs[lagging] = "c" * 40
                self.assertEqual([], self.run_sweep(catalogs, "dev", "release/mobile", "dev"))

    def test_all_fork_feeds_carrying_the_merge_allow_one_release_and_tag_deletion(self):
        catalogs = {"?ref=main": "b" * 40, "": "d" * 40, "?ref=dev": "e" * 40}
        self.assertEqual([
            call("DELETE", "/repos/example/ci/releases/43"),
            call("DELETE", "/repos/example/ci/git/refs/tags/pr-17"),
        ], self.run_sweep(catalogs, "dev"))

    def test_missing_or_malformed_default_feed_cannot_authorize_early_deletion(self):
        catalog = {"schema": 1, "sourceRepo": "example/app", "ciRepo": "example/ci", "preview": {"commit": "b" * 40}}
        for invalid in (None, b"{", [], {}, dict(catalog, schema=2), dict(catalog, ciRepo="other/ci"),
                        dict(catalog, sourceRepo="other/app"), dict(catalog, preview=True),
                        dict(catalog, preview={"commit": 17}), dict(catalog, preview={"commit": "main"})):
            with self.subTest(invalid=invalid):
                self.assertEqual([], self.run_sweep({"?ref=main": "b" * 40, "": invalid}))

    def test_mixed_feeds_keep_existing_grace_and_unmerged_pr_rules(self):
        catalogs = {"?ref=main": None}
        deadline = iso_millis(MERGED) + 3 * 86_400_000
        self.assertEqual([], self.run_sweep(catalogs, "dev", now=deadline))
        self.assertEqual(2, len(self.run_sweep({}, "dev", now=deadline + 1)))
        self.assertEqual([], self.run_sweep({}, "dev", now=deadline + 1, pr=pull("open", None)))
        self.assertEqual(2, len(self.run_sweep({}, "dev", pr=pull(merged_at=None))))
        self.assertEqual([], self.run_sweep({}, "dev", pulls={}))
        self.assertEqual([], self.run_sweep({}, "dev", pr=dict(pull(), merge_commit_sha=None)))

    def test_unavailable_feed_is_cached_and_only_holds_recent_merges(self):
        pulls = {
            17: pull(),
            18: pull(merged_at=None),
            19: pull("open", None),
            20: pull(merged_at="2026-11-01T00:00:00Z"),
            21: pull(),
        }
        for error in (retirement.ApiError(503, "unavailable"), retirement.ApiError(403, "forbidden"),
                      TimeoutError("timeout"), IncompleteRead(b"partial"), ValueError("invalid JSON")):
            with self.subTest(error=error):
                catalogs = {"?ref=main": "b" * 40, "": "e" * 40, "?ref=dev": error}
                self.assertEqual([
                    call("DELETE", "/repos/example/ci/releases/44"),
                    call("DELETE", "/repos/example/ci/git/refs/tags/pr-18"),
                    call("DELETE", "/repos/example/ci/releases/46"),
                    call("DELETE", "/repos/example/ci/git/refs/tags/pr-20"),
                ], self.run_sweep(catalogs, "dev", pulls=pulls))

    def test_an_open_pr_keeps_its_build(self):
        self.assertFalse(retired(pull(state="open", merged_at=None), FakeSource("ahead"), "o/r", "b" * 40))

    def test_a_closed_unmerged_pr_loses_it_at_once(self):
        self.assertTrue(retired(pull(merged_at=None), FakeSource(), "o/r", None))

    def test_a_merged_pr_keeps_it_until_a_preview_carries_the_merge(self):
        self.assertFalse(in_preview(FakeSource("behind"), "o/r", pull(), "b" * 40, NOW))
        self.assertFalse(in_preview(FakeSource(), "o/r", pull(), "b" * 40, NOW))
        self.assertFalse(in_preview(FakeSource("ahead"), "o/r", pull(), None, NOW))
        self.assertTrue(in_preview(FakeSource("ahead"), "o/r", pull(), "b" * 40, NOW))
        self.assertTrue(in_preview(FakeSource("identical"), "o/r", pull(), "a" * 40, NOW))

    def test_a_merge_no_preview_ever_carries_is_let_go_after_the_grace(self):
        self.assertTrue(in_preview(FakeSource(), "o/r", pull(), None, NOW + 4 * 86_400_000))

    def test_the_catalog_lists_open_and_merged_main_prs(self):
        self.assertTrue(keeps_test_build(pull(state="open", merged_at=None)))
        self.assertTrue(keeps_test_build(pull()))
        self.assertFalse(keeps_test_build(pull(merged_at=None)))
        self.assertFalse(keeps_test_build(pull(draft=True)))
        self.assertFalse(keeps_test_build(pull(base="release")))


if __name__ == "__main__":
    unittest.main()
