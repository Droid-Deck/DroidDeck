import contextlib
import io
import os
from pathlib import Path
import re
import subprocess
import textwrap
import unittest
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
    def sweep(self, releases, pulls, *options, now=NOW):
        source, ci = Mock(), Mock()
        releases = [{"updated_at": MERGED, "assets": [{"id": 100}], **release} for release in releases]
        ci.get_all.return_value = releases

        def ci_get(path):
            tag = path.rsplit("/", 1)[-1]
            if path == f"/repos/example/ci/git/ref/tags/{tag}":
                return {"ref": f"refs/tags/{tag}", "object": {"sha": "a" * 40}}
            self.assertEqual(f"/repos/example/ci/releases/tags/{tag}", path)
            release = next(item for item in releases if item["tag_name"] == tag)
            if call("DELETE", f"/repos/example/ci/releases/{release['id']}") in ci.request.call_args_list:
                raise retirement.ApiError(404, "deleted")
            return release

        ci.get.side_effect = ci_get

        def source_get(path):
            self.assertTrue(path.startswith("/repos/example/app/pulls/"))
            return pulls[int(path.rsplit("/", 1)[-1])]

        source.get.side_effect = source_get
        args = ["retire_test_builds.py", "--source-repo", "example/app", "--ci-repo", "example/ci", *options]
        with patch.dict(os.environ, CI_GITHUB_TOKEN="test", DROIDDECK_EXTRA_CATALOG_BRANCHES="dev beta"), \
                patch("sys.argv", args), patch.object(retirement, "GitHub", side_effect=[source, ci]), \
                patch("time.time", return_value=now / 1000), contextlib.redirect_stdout(io.StringIO()):
            self.assertEqual(0, retirement.main())
        ci.get_all.assert_called_once_with("/repos/example/ci/releases")
        return ci.request.call_args_list

    def test_shared_writer_lock_covers_only_mutation_jobs(self):
        workflows = Path(__file__).resolve().parents[2] / ".github/workflows"
        for path, job in (("build.yml", "retire-tests"), ("pr-release-publish.yml", "publish"),
                          ("pr-release-sweep.yml", "sweep"), ("pr-release-cleanup.yml", "cleanup")):
            with self.subTest(workflow=path):
                text = (workflows / path).read_text()
                self.assertEqual(1, text.count("group: droiddeck-test-release-writes"))
                selected = text.split(f"\n  {job}:\n", 1)[1]
                selected = re.split(r"\n  [a-z-]+:\n", selected, maxsplit=1)[0]
                self.assertIn("    concurrency:\n      group: droiddeck-test-release-writes\n"
                              "      cancel-in-progress: false\n      queue: max", selected)

    @patch("time.time", return_value=NOW / 1000)
    def test_reopened_pr_or_replaced_release_or_tag_preserves_the_shared_assets(self, _clock):
        listed = {"id": 42, "tag_name": "pr-17", "updated_at": MERGED, "assets": [{"id": 25}]}
        ref = {"ref": "refs/tags/pr-17", "object": {"sha": "a" * 40}}
        moved = dict(ref, object={"sha": "b" * 40})
        closed = pull(merged_at=None)
        opened = pull("open", None)
        missing = retirement.ApiError(404, "missing")
        for live, target, eligibility in (
                (listed, ref, opened), (listed, ref, pull()), (listed, moved, closed),
                (listed, missing, closed), (missing, ref, closed),
                (dict(listed, id=99), ref, closed), (dict(listed, tag_name="pr-18"), ref, closed),
                (dict(listed, body="another build"), ref, closed), (dict(listed, assets=[{}]), ref, closed),
                (dict(listed, updated_at="changed"), ref, closed), (dict(listed, assets=[{"id": 26}]), ref, closed)):
            with self.subTest(live=live, target=target, eligibility=eligibility):
                source, ci = Mock(), Mock()
                source.get.return_value = eligibility
                ci.get.side_effect = [ref, live, target]
                with contextlib.redirect_stdout(io.StringIO()):
                    retirement.retire_release(source, "/repos/example/app/pulls/17", ci, "example/ci", listed)
                ci.request.assert_not_called()

    def test_download_count_changes_do_not_prevent_expiry(self):
        listed = {"id": 42, "tag_name": "pr-17", "updated_at": MERGED, "assets": [{"id": 25, "download_count": 1}]}
        self.assertTrue(retirement.same_release(listed, dict(listed, assets=[{"id": 25, "download_count": 2}])))

    def test_tag_delete_rechecks_ref_pr_and_absence_of_a_new_release(self):
        listed = {"id": 42, "tag_name": "pr-17", "updated_at": MERGED, "assets": [{"id": 25}]}
        ref = {"ref": "refs/tags/pr-17", "object": {"sha": "a" * 40}}
        missing = retirement.ApiError(404, "deleted")
        closed = pull(merged_at=None)
        for release, target, eligibility in (
                (dict(listed, id=99), ref, closed),
                (missing, dict(ref, object={"sha": "b" * 40}), closed),
                (missing, ref, pull("open", None))):
            with self.subTest(release=release, target=target, eligibility=eligibility):
                source, ci = Mock(), Mock()
                source.get.side_effect = [closed, closed, eligibility]
                ci.get.side_effect = [ref, listed, ref, release, target]
                with contextlib.redirect_stdout(io.StringIO()):
                    retirement.retire_release(source, "/repos/example/app/pulls/17", ci, "example/ci", listed)
                ci.request.assert_called_once_with("DELETE", "/repos/example/ci/releases/42")

    def test_reopen_after_release_delete_leaves_a_logged_retry_and_reports_republication(self):
        source, ci = Mock(), Mock()
        listed = {"id": 42, "tag_name": "pr-17", "updated_at": MERGED, "assets": []}
        sha = "a" * 40
        ref = {"ref": "refs/tags/pr-17", "object": {"sha": sha}}
        source.get.side_effect = [pull(merged_at=None), pull("open", None)]
        ci.get.side_effect = [ref, listed, ref]
        with contextlib.redirect_stdout(io.StringIO()) as log:
            ci.request.side_effect = lambda *_: self.assertIn(f"--resume-tag pr-17@{sha}", log.getvalue())
            self.assertFalse(retirement.retire_release(source, "/repos/example/app/pulls/17", ci, "example/ci", listed))
        ci.request.assert_called_once_with("DELETE", "/repos/example/ci/releases/42")
        self.assertIn("::error::PR reopened", log.getvalue())
        self.assertIn("PR Release Publish", log.getvalue())

    def resume(self, token, pr, reads, status, delete_error=None):
        source, ci = Mock(), Mock()
        source.get.side_effect = [pr]
        ci.get.side_effect = reads
        ci.request.side_effect = delete_error
        args = ["retire_test_builds.py", "--ci-repo", "example/ci", "--source-repo", "example/app",
                "--resume-tag", token]
        with patch.dict(os.environ, CI_GITHUB_TOKEN="test"), patch("sys.argv", args), \
                patch.object(retirement, "GitHub", side_effect=[source, ci]), patch("time.time", return_value=NOW / 1000), \
                contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(status, retirement.main())
        ci.get_all.assert_not_called()
        source.request.assert_not_called()
        if source.get.called:
            source.get.assert_called_once_with("/repos/example/app/pulls/17")
        return ci

    def test_resuming_only_deletes_the_exact_orphan_after_reclose(self):
        for tag in ("pr-17", "pr-17.0"):
            with self.subTest(tag=tag):
                ref = {"ref": f"refs/tags/{tag}", "object": {"sha": "a" * 40}}
                ci = self.resume(tag + "@" + "a" * 40, pull(merged_at=None),
                                 [retirement.ApiError(404, "gone"), ref], 0)
                self.assertEqual([call(f"/repos/example/ci/releases/tags/{tag}"),
                                  call(f"/repos/example/ci/git/ref/tags/{tag}")], ci.get.call_args_list)
                ci.request.assert_called_once_with("DELETE", f"/repos/example/ci/git/refs/tags/{tag}")

    def test_recovery_keeps_moved_or_republished_tags_and_fails_closed_on_missing_evidence(self):
        ref = {"ref": "refs/tags/pr-17", "object": {"sha": "a" * 40}}
        gone = retirement.ApiError(404, "gone")
        closed = pull(merged_at=None)
        for pr, reads, status in (
                (closed, [gone, gone], 0), (closed, [gone, dict(ref, object={"sha": "b" * 40})], 1),
                (closed, [gone, dict(ref, ref="refs/tags/pr-18")], 1), (closed, [gone, None], 1),
                (closed, [{"id": 80, "tag_name": "pr-17"}], 1), (closed, [None], 1),
                (closed, [retirement.ApiError(403, "denied")], 1), (closed, [TimeoutError()], 1),
                (pull("open", None), [gone, ref], 1), (pull(), [gone, ref], 1), ({}, [gone, ref], 1),
                (retirement.ApiError(404, "unknown PR"), [gone, ref], 1)):
            with self.subTest(pr=pr, reads=reads):
                self.resume("pr-17@" + "a" * 40, pr, reads, status).request.assert_not_called()
        for after, status in ((ref, 1), (gone, 0)):
            self.resume("pr-17@" + "a" * 40, closed, [gone, ref, after], status, retirement.ApiError(422, "failed"))

    def test_invalid_recovery_input_never_starts_a_sweep(self):
        sha = "a" * 40
        for value in ("", " ", "pr-17", "pr-17@deadbeef", f"pr-17@{sha}\n", f"main@{sha}", f"pr-17.1@{sha}",
                      f"pr-0@{sha}", f"pr-17@{sha}@{sha}", f"pr-17/other@{sha}", "--pr=17"):
            with self.subTest(value=value), patch("sys.argv", ["retire", "--resume-tag=" + value]), \
                    patch.object(retirement, "GitHub") as github, contextlib.redirect_stderr(io.StringIO()), \
                    self.assertRaises(SystemExit) as stop:
                retirement.main()
            self.assertEqual(2, stop.exception.code)
            github.assert_not_called()

    def test_sweep_dispatch_passes_supplied_token_as_a_single_literal_argument(self):
        workflow = (Path(__file__).resolve().parents[2] / ".github/workflows/pr-release-sweep.yml").read_text()
        self.assertIn("RESUME_TAG: ${{ inputs.resume_tag }}", workflow)
        self.assertIn("if: ${{ always() && !inputs.resume_tag }}", workflow)
        script = textwrap.dedent(workflow.split("RESUME_TAG: ${{ inputs.resume_tag }}\n        run: |\n", 1)[1]
                                 .split("\n  catalog:", 1)[0])
        for token in ("", "pr-17@" + "a" * 40, " ", "--pr 17; exit 1"):
            result = subprocess.check_output(["bash", "-c", 'python3() { printf "%s\\n" "$@"; }\n' + script],
                                             env={"RESUME_TAG": token}, text=True, timeout=5)
            expected = ["tools/release/retire_test_builds.py"]
            if token:
                expected.append("--resume-tag=" + token)
            self.assertEqual(expected, result.splitlines())

    def test_published_merge_can_leave_the_catalog_but_keep_the_shared_release(self):
        merged = pull()
        self.assertTrue(in_preview(FakeSource("ahead"), "example/app", merged, "b" * 40, NOW))
        releases = [{"id": 42, "tag_name": "pr-17", "body": "VersionCode: 9"}]
        self.assertEqual([], self.sweep(releases, {17: merged}, "--branch", "dev", "--branch", "beta"))

    def test_release_and_tag_remain_through_the_full_three_day_boundary(self):
        deadline = iso_millis(MERGED) + 3 * 86_400_000
        releases = [{"id": 42, "tag_name": "pr-17"}]
        for instant in (deadline - 1, deadline):
            self.assertEqual([], self.sweep(releases, {17: pull()}, "--pr", "17", now=instant))
        self.assertEqual([
            call("DELETE", "/repos/example/ci/releases/42"),
            call("DELETE", "/repos/example/ci/git/refs/tags/pr-17"),
        ], self.sweep(releases, {17: pull()}, "--pr", "17", now=deadline + 1))

    def test_sweep_only_deletes_unmerged_closed_and_expired_merged_releases(self):
        pulls = {
            17: pull(),
            18: pull(merged_at=None),
            19: pull("open", None),
            20: pull(merged_at="2026-11-01T00:00:00Z"),
        }
        releases = [{"id": number, "tag_name": f"pr-{number}"} for number in pulls]
        releases.extend([{"id": 21, "tag_name": "pr-17.0"}, {"id": 22, "tag_name": "main-bbbbbbb"}])
        self.assertEqual([
            call("DELETE", "/repos/example/ci/releases/18"),
            call("DELETE", "/repos/example/ci/git/refs/tags/pr-18"),
            call("DELETE", "/repos/example/ci/releases/20"),
            call("DELETE", "/repos/example/ci/git/refs/tags/pr-20"),
        ], self.sweep(releases, pulls))
        self.assertEqual([], self.sweep(releases, {17: pulls[17]}, "--pr", "17"))

    def test_incomplete_merge_metadata_cannot_authorize_deletion(self):
        for record in ({"state": "closed"}, dict(pull(), merge_commit_sha=None), dict(pull(), merged_at=None, merged=True),
                       pull(merged_at="invalid-date"), pull(merged_at=123), pull(state="unknown", merged_at=None)):
            with self.subTest(record=record):
                self.assertFalse(retired(record, NOW + 4 * 86_400_000))

    def test_an_open_pr_keeps_its_build(self):
        self.assertFalse(retired(pull(state="open", merged_at=None), NOW))

    def test_a_closed_unmerged_pr_loses_it_at_once(self):
        self.assertTrue(retired(pull(merged_at=None), NOW))

    def test_a_merged_pr_can_leave_the_catalog_when_a_preview_carries_the_merge(self):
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
