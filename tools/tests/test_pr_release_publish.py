import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import textwrap
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/pr-release-publish.yml"
HEAD = "b" * 40
APK = "DroidDeck-PR.17-bbbbbbb.apk"
SHA = "c" * 64
PACK = "pack-runtime-bbbb.tar.zst"
MOCK_COMMANDS = r"""
sleep() { [[ $1 == 300 ]]; }
gh() {
    case "${!#}" in
        repos/Droid-Deck/DroidDeck-CI/contents/catalog.json?ref=main) echo "$CATALOG" ;;
        repos/Droid-Deck/DroidDeck-CI/releases/tags/pr-17) echo "$RELEASE" ;;
        repos/Droid-Deck/DroidDeck-CI/branches?per_page=2)
            [[ "$BRANCHES" != null ]] || return 1
            echo "$BRANCHES" ;;
        repos/Droid-Deck/DroidDeck-CI/releases/assets/*)
            [[ "$*" == "api --method DELETE "* ]] || return 1
            echo "${!#}" >> "$DELETED" ;;
        *) return 1 ;;
    esac
}
"""


@unittest.skipUnless(shutil.which("bash") and shutil.which("jq"), "requires bash and jq")
class PrReleasePublishTest(unittest.TestCase):
    def setUp(self):
        self.entry = {"tag": "pr-17", "pr": 17, "commit": HEAD, "apks": {"example.app": {"name": APK, "sha256": SHA}}}
        self.release = {"id": 50, "tag_name": "pr-17", "body": f"Commit: {HEAD}\nVersionCode: 5", "assets": [
            {"id": 1, "name": "DroidDeck-PR.17-aaaaaaa.apk"},
            {"id": 2, "name": "pack-runtime-aaaa.tar.zst"},
            {"id": 3, "name": APK, "digest": "sha256:" + SHA},
            {"id": 4, "name": PACK},
        ]}

    def prune(self, branches=("main",), tests=None):
        step = WORKFLOW.read_text().split("      - name: Remove the previous push's files\n", 1)[1]
        script = textwrap.dedent(step.split("        run: |\n", 1)[1])
        with tempfile.TemporaryDirectory() as directory:
            # Only the local JSON parser is reachable. GitHub and sleep are shell stubs.
            (Path(directory) / "jq").symlink_to(shutil.which("jq"))
            deleted = Path(directory) / "deleted"
            deleted.touch()
            env = dict(PATH=directory, DELETED=str(deleted), PR_NUMBER="17", HEAD_SHA=HEAD,
                       BEFORE=json.dumps({"release": 50, "ids": [1, 2]}), KEEP=json.dumps([APK, PACK]),
                       BRANCHES=json.dumps(None if branches is None else [{"name": name} for name in branches]),
                       CATALOG=json.dumps({"tests": tests if tests is not None else [self.entry]}),
                       RELEASE=json.dumps(self.release))
            subprocess.run([shutil.which("bash"), "-c", MOCK_COMMANDS + script],
                           check=True, timeout=10, env=env, capture_output=True, text=True)
            return [int(line.rsplit("/", 1)[1]) for line in deleted.read_text().splitlines()]

    def test_only_verified_single_main_can_prune_old_apks_and_packs(self):
        self.assertEqual([1, 2], self.prune())
        for branches in (("main", "mobile/dev"), ("preview", "main"), ("dev",), (), None):
            with self.subTest(branches=branches):
                self.assertEqual([], self.prune(branches))

    def test_a_stale_or_missing_catalog_cannot_authorize_cleanup(self):
        for tests in ([], [dict(self.entry, commit="a" * 40)], [dict(self.entry, apks={})],
                      [self.entry, self.entry]):
            with self.subTest(tests=tests):
                self.assertEqual([], self.prune(tests=tests))

    def test_delayed_jobs_cannot_delete_assets_from_later_publications(self):
        self.release["id"] = 51
        self.assertEqual([], self.prune())
        self.release["id"] = 50
        self.release["body"] = "Commit: " + "d" * 40
        self.assertEqual([], self.prune())
        self.release["body"] = "Commit: " + HEAD
        self.release["assets"][2]["digest"] = "sha256:" + "d" * 64
        self.assertEqual([], self.prune())
        self.release["assets"][2]["digest"] = "sha256:" + SHA
        self.release["assets"].append({"id": 5, "name": "DroidDeck-PR.17-eeeeeee.apk"})
        self.assertEqual([], self.prune())


if __name__ == "__main__":
    unittest.main()
