import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import textwrap
import unittest


WORKFLOW = Path(__file__).resolve().parents[2] / ".github/workflows/pr-release-publish.yml"
APK = "DroidDeck-PR.17-bbbbbbb.apk"
PACK = "pack-runtime-aaaa.tar.zst"
MOCK_GH = r"""
gh() {
    case "$1 $2" in
        "release view") echo "$RELEASE" ;;
        "release upload") printf '%s\n' "$*" >> uploads ;;
        "release edit") return 0 ;;
        *) exit 1 ;;
    esac
}
"""


@unittest.skipUnless(shutil.which("bash") and shutil.which("jq"), "requires bash and jq")
class PrReleasePublishTest(unittest.TestCase):
    def publish(self, packs):
        workflow = WORKFLOW.read_text()
        self.assertNotIn("\n  prune:\n", workflow)
        step = workflow.split("      - name: Publish to DroidDeck-CI\n", 1)[1].split("\n      - name:", 1)[0]
        script = textwrap.dedent(step.split("        run: |\n", 1)[1])
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            for program in ("jq", "sha256sum", "cut", "awk", "cat", "ls", "rm"):
                (root / program).symlink_to(shutil.which(program))
            (root / "notes-head.md").write_text("PR #17")
            (root / "signed").mkdir()
            (root / "signed/SHA256SUMS-standard.txt").write_text("checksums")
            (root / "signed" / APK).write_bytes(b"new APK")
            (root / "pr-packs").mkdir()
            for name, data in packs.items():
                (root / "pr-packs" / name).write_bytes(data)
            release = {"tagName": "pr-17", "assets": [
                {"name": "DroidDeck-PR.17-aaaaaaa.apk"},
                {"name": PACK, "digest": "sha256:" + hashlib.sha256(b"existing").hexdigest()},
            ]}
            env = dict(PATH=directory, PR_NUMBER="17", HEAD_SHA="b" * 40, BASE_SHA="c" * 40, VERSION_CODE="5",
                       RELEASE=json.dumps(release), GITHUB_REPOSITORY="example/app", GITHUB_OUTPUT="outputs",
                       GITHUB_SERVER_URL="https://github.com")
            subprocess.run([shutil.which("bash"), "-c", MOCK_GH + script], check=True, cwd=root,
                           timeout=10, env=env, capture_output=True, text=True)
            self.assertIn(f"/pr-17/{APK}", (root / "outputs").read_text())
            return (root / "uploads").read_text().splitlines()

    def test_new_push_keeps_old_assets_and_reuses_shared_packs(self):
        uploads = self.publish({PACK: b"existing", "pack-runtime-bbbb.tar.zst": b"new"})
        self.assertEqual(2, len(uploads))
        self.assertIn("pr-packs/pack-runtime-bbbb.tar.zst", uploads[0])
        self.assertNotIn("--clobber", uploads[0])
        self.assertNotIn(PACK, " ".join(uploads))
        self.assertNotIn("DroidDeck-PR.17-aaaaaaa.apk", " ".join(uploads))
        self.assertIn("signed/" + APK, uploads[1])

    def test_no_extra_packs_still_publishes_the_current_apk(self):
        uploads = self.publish({})
        self.assertEqual(1, len(uploads))
        self.assertIn("signed/" + APK, uploads[0])


if __name__ == "__main__":
    unittest.main()
