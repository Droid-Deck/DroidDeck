import contextlib
import hashlib
import io
import os
from pathlib import Path
import runpy
import subprocess
import tarfile
import tempfile
import unittest
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
EXTRA = runpy.run_path(str(BIN / "droiddeck-proton-extra"))
GLOBALS = EXTRA["pick_asset"].__globals__


def asset(name):
    return {"name": name, "browser_download_url": "https://github.com/o/r/releases/download/t/" + name}


def droiddeck_release(ver, prerelease=False, draft=False):
    stem = "DroidDeck-Proton-%s-aarch64" % ver
    return {"tag_name": "DroidDeck-Proton-" + ver, "prerelease": prerelease, "draft": draft,
            "assets": [asset(stem + ".build-info.json"), asset(stem + ".sha512sum"), asset(stem + ".tar.gz")]}


class ProtonExtraTest(unittest.TestCase):
    def test_sources_and_their_arm64_assets(self):
        self.assertEqual(list(EXTRA["SOURCES"]), ["ge", "cachyos", "droiddeck", "bionic", "anticheat"])
        repo, pattern = EXTRA["SOURCES"]["droiddeck"]
        self.assertEqual(repo, "Droid-Deck/DroidDeck-Proton")
        self.assertTrue(pattern.search("DroidDeck-Proton-11-7.5-aarch64.tar.gz"))
        self.assertTrue(pattern.search("DroidDeck-Proton-11-8-aarch64.tar.xz"))
        self.assertFalse(pattern.search("DroidDeck-Proton-11-7.5-aarch64.sha512sum"))
        self.assertFalse(pattern.search("DroidDeck-Proton-11-7.5-aarch64.build-info.json"))
        self.assertFalse(pattern.search("DroidDeck-Bionic-12.8-r3-aarch64.tar.xz"))
        repo, pattern = EXTRA["SOURCES"]["bionic"]
        self.assertEqual(repo, "Droid-Deck/DroidDeck-Proton")
        self.assertTrue(pattern.search("DroidDeck-Bionic-12.8-r3-aarch64.tar.xz"))
        self.assertFalse(pattern.search("DroidDeck-Proton-11-7.5-aarch64.tar.gz"))

    def test_the_anticheat_source_takes_the_x86_64_build_of_the_same_release(self):
        repo, pattern = EXTRA["SOURCES"]["anticheat"]
        self.assertEqual(repo, "Droid-Deck/DroidDeck-Proton")
        self.assertTrue(pattern.search("DroidDeck-Proton-11-14.5-x86_64.tar.gz"))
        self.assertTrue(pattern.search("DroidDeck-Proton-11-14.5-x86_64.tar.xz"))
        self.assertFalse(pattern.search("DroidDeck-Proton-11-14.5-x86_64.sha512sum"))
        self.assertFalse(pattern.search("DroidDeck-Proton-11-14.5-aarch64.tar.gz"))
        release = droiddeck_release("11-14.5")
        stem = "DroidDeck-Proton-11-14.5-x86_64"
        release["assets"] += [asset(stem + ".sha512sum"), asset(stem + ".tar.gz")]
        with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: [release]}):
            tag, url, sums = EXTRA["pick_asset"]("anticheat")
            self.assertEqual((tag, url.rsplit("/", 1)[1], sums.rsplit("/", 1)[1]),
                             ("DroidDeck-Proton-11-14.5", stem + ".tar.gz", stem + ".sha512sum"))
            self.assertEqual(EXTRA["pick_asset"]("droiddeck")[1].rsplit("/", 1)[1], "DroidDeck-Proton-11-14.5-aarch64.tar.gz")

    def test_an_asset_past_the_first_page_of_releases_is_found(self):
        older = droiddeck_release("11-14.1")
        stem = "DroidDeck-Proton-11-14.1-x86_64"
        older["assets"] += [asset(stem + ".sha512sum"), asset(stem + ".tar.gz")]
        pages = [[droiddeck_release("11-%d" % i) for i in range(15)], [older]]
        asked = []
        with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: asked.append(url) or pages[len(asked) - 1]}):
            self.assertEqual(EXTRA["pick_asset"]("anticheat")[0], "DroidDeck-Proton-11-14.1")
        self.assertEqual([url.rsplit("?", 1)[1] for url in asked], ["per_page=15&page=1", "per_page=15&page=2"])

    def test_no_published_build_has_its_own_exit_code_after_five_pages(self):
        asked = []
        full = [droiddeck_release("11-%d" % i) for i in range(15)]
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()):
            with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: asked.append(url) or full}):
                with mock.patch.object(GLOBALS["sys"], "argv", ["droiddeck-proton-extra", tmp, "anticheat"]):
                    with self.assertRaises(SystemExit) as raised:
                        EXTRA["main"]()
        self.assertEqual((raised.exception.code, len(asked)), (3, 5))

    def test_bionic_takes_its_prerelease(self):
        stem = "DroidDeck-Bionic-12.8-r3-aarch64"
        releases = [{"tag_name": "DroidDeck-Bionic-12.8-r3", "prerelease": True, "draft": False,
                     "assets": [asset(stem + ".sha512sum"), asset(stem + ".tar.xz")]}, droiddeck_release("11-7.5")]
        with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: releases}):
            self.assertEqual(EXTRA["pick_asset"]("bionic")[0], "DroidDeck-Bionic-12.8-r3")
            self.assertEqual(EXTRA["pick_asset"]("droiddeck")[0], "DroidDeck-Proton-11-7.5")

    def test_the_newest_full_release_with_its_sha512_file(self):
        releases = [droiddeck_release("11-8", prerelease=True), droiddeck_release("11-7.9", draft=True), droiddeck_release("11-7.5")]
        with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: releases}):
            tag, url, sums = EXTRA["pick_asset"]("droiddeck")
        self.assertEqual(tag, "DroidDeck-Proton-11-7.5")
        self.assertTrue(url.endswith("/DroidDeck-Proton-11-7.5-aarch64.tar.gz"))
        self.assertTrue(sums.endswith("/DroidDeck-Proton-11-7.5-aarch64.sha512sum"))
        with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: [droiddeck_release("11-8", prerelease=True)]}):
            self.assertEqual(EXTRA["pick_asset"]("droiddeck"), (None, None, None))

    def test_a_tagged_release_is_fetched_by_its_tag(self):
        asked = []
        with mock.patch.dict(GLOBALS, {"fetch_json": lambda url: asked.append(url) or droiddeck_release("11-7.5")}):
            tag, url, sums = EXTRA["release_asset"]("droiddeck", "DroidDeck-Proton-11-7.5")
        self.assertEqual(asked, ["https://api.github.com/repos/Droid-Deck/DroidDeck-Proton/releases/tags/DroidDeck-Proton-11-7.5"])
        self.assertTrue(url.endswith(".tar.gz") and sums.endswith(".sha512sum"))

    def test_a_ge_style_sha512_file_verifies_the_download(self):
        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "DroidDeck-Proton-11-7.5-aarch64.tar.gz"
            tarball.write_bytes(b"tarball")
            line = "%s  %s\n" % (hashlib.sha512(b"tarball").hexdigest(), tarball.name)

            class Reply(io.BytesIO):
                def __exit__(self, *exc):
                    return False

            with mock.patch.object(GLOBALS["urllib"].request, "urlopen", lambda req, timeout: Reply(line.encode())), \
                    contextlib.redirect_stdout(io.StringIO()) as said:
                EXTRA["verify"](str(tarball), "https://example/sums")
            self.assertIn("checksum ok", said.getvalue())
            self.assertTrue(tarball.exists())
            bad = "%s  %s\n" % ("0" * 128, tarball.name)
            with mock.patch.object(GLOBALS["urllib"].request, "urlopen", lambda req, timeout: Reply(bad.encode())), \
                    contextlib.redirect_stdout(io.StringIO()), self.assertRaises(SystemExit):
                EXTRA["verify"](str(tarball), "https://example/sums")
            self.assertFalse(tarball.exists())

    def test_mirrors_are_only_used_when_the_download_can_be_checked(self):
        url = "https://github.com/o/r/releases/download/t/a.tar.gz"
        probed = []
        fake = {"measure": lambda candidate: probed.append(candidate) or 0.0}
        with mock.patch.dict(GLOBALS, fake), mock.patch.dict(os.environ), contextlib.redirect_stdout(io.StringIO()):
            os.environ.pop("DD_DIRECT_DOWNLOADS", None)
            self.assertEqual(EXTRA["ranked"](url, False), [url])
            self.assertEqual(len(EXTRA["ranked"](url, True)), 1 + len(EXTRA["MIRRORS"]))
            probed.clear()
            os.environ["DD_DIRECT_DOWNLOADS"] = "1"
            self.assertEqual(EXTRA["ranked"](url, True), [url])
        self.assertEqual(probed, [])

    def test_a_mirrored_download_is_not_kept_without_its_checksum(self):
        def unreachable(req, timeout):
            raise OSError("offline")

        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "a.tar.gz"
            tarball.write_bytes(b"tarball")
            with mock.patch.object(GLOBALS["urllib"].request, "urlopen", unreachable), \
                    contextlib.redirect_stdout(io.StringIO()):
                EXTRA["verify"](str(tarball), "https://example/sums")
                self.assertTrue(tarball.exists())
                with self.assertRaises(SystemExit):
                    EXTRA["verify"](str(tarball), "https://example/sums", required=True)
            self.assertFalse(tarball.exists())

    def test_a_top_folder_with_a_space_is_installed_under_its_own_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "src" / "DroidDeck-Proton 11-7.5"
            (src / "files/bin").mkdir(parents=True)
            (src / "proton").write_text("#!/usr/bin/python3\n")
            (src / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton %verb%" }')
            (src / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "DroidDeck-Proton-11-7.5" { "install_path" "." '
                '"display_name" "DroidDeck-Proton 11-7.5" } } }')
            (src / "version").write_text("1791000000 DroidDeck-Proton-11-7.5\n")
            tarball = Path(tmp) / "DroidDeck-Proton-11-7.5-aarch64.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                tar.add(src, arcname=src.name)
            steam = Path(tmp) / "Steam"
            adopted = []
            real = subprocess.call
            fake = lambda args, **kw: adopted.append(args) or 0 if args[0] == "steam-compatibility" else real(args, **kw)
            with mock.patch.object(GLOBALS["subprocess"], "call", fake), contextlib.redirect_stdout(io.StringIO()) as said:
                with mock.patch.object(GLOBALS["sys"], "argv", ["droiddeck-proton-extra", str(steam), str(tarball)]):
                    EXTRA["main"]()
            tools = steam / "compatibilitytools.d"
            self.assertEqual(sorted(os.listdir(tools)), [".droiddeck-download", "DroidDeck-Proton 11-7.5"])
            self.assertTrue((tools / "DroidDeck-Proton 11-7.5" / "toolmanifest.vdf").is_file())
            self.assertEqual(adopted, [["steam-compatibility", str(steam)]])
            self.assertIn("droiddeck-proton-extra: installed DroidDeck-Proton 11-7.5\n", said.getvalue())
            self.assertEqual(EXTRA["installed"](str(tools)), ["DroidDeck-Proton 11-7.5"])


if __name__ == "__main__":
    unittest.main()
