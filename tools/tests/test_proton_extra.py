import contextlib
import hashlib
import io
import json
import os
import re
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


def write_proton_executable(directory):
    executable = directory / "proton"
    executable.write_text("#!/bin/sh\nexit 0\n")
    executable.chmod(0o755)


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

    def test_a_top_folder_with_a_space_is_installed_under_its_own_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "src" / "DroidDeck-Proton 11-7.5"
            (src / "files/bin").mkdir(parents=True)
            write_proton_executable(src)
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

    def test_archive_count_limit_checks_entries_without_loading_the_full_list(self):
        class Archive:
            def __enter__(self):
                return self

            def __exit__(self, *exc):
                return False

            def __iter__(self):
                yield tarfile.TarInfo("one")
                yield tarfile.TarInfo("two")
                raise AssertionError("read beyond limit")

        with mock.patch.dict(GLOBALS, MAX_ENTRIES=1), mock.patch.object(tarfile, "open", return_value=Archive()):
            with self.assertRaisesRegex(SystemExit, "archive has too many entries"):
                EXTRA["validate_archive"]("unused")

    def test_provenance_is_committed_before_the_modern_tool_is_registered(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "Custom-Proton-aarch64"
            src.mkdir()
            write_proton_executable(src)
            (src / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton %verb%" }')
            (src / "compatibilitytool.vdf").write_text('"compatibilitytools" { "compat_tools" { "Custom" { "install_path" "." } } }')
            tarball = Path(tmp) / "build.tar.gz"
            with tarfile.open(tarball, "w:gz") as archive:
                archive.add(src, arcname=src.name)
            steam = Path(tmp) / "Steam"
            repo = "example/proton"
            source_id = hashlib.sha256(repo.encode()).hexdigest()
            digest = hashlib.sha256(tarball.read_bytes()).hexdigest()
            prefix = "Custom-Proton"
            real = subprocess.call
            with mock.patch.object(GLOBALS["subprocess"], "call", lambda args: real(args) if args[0] == "tar" else self.fail(args)):
                for tool in ("source-ge", "source-manifest", "source-ge"):
                    identity = "-".join((source_id, digest, hashlib.sha256((tool + ":" + prefix).encode()).hexdigest()))
                    receipt = {"schema": 1, "toolId": tool, "baseId": tool, "sourceId": source_id, "repository": repo,
                               "sha256": digest, "toolPrefix": prefix}
                    argv = ["droiddeck-proton-extra", str(steam), str(tarball), "--identity", identity, "--prefix", prefix,
                            "--receipt", json.dumps(receipt)]
                    with mock.patch.object(GLOBALS["sys"], "argv", argv), contextlib.redirect_stdout(io.StringIO()):
                        EXTRA["main"]()
                    final = steam / "compatibilitytools.d/.droiddeck-pending" / EXTRA["qualified_name"](src.name, identity)
                    self.assertEqual(json.loads((final / ".droiddeck-source.json").read_text()), receipt)
            tools = steam / "compatibilitytools.d"
            pending = list((tools / ".droiddeck-pending").iterdir())
            self.assertEqual({json.loads((tool / ".droiddeck-source.json").read_text())["toolId"]
                              for tool in pending}, {"source-ge", "source-manifest"})
            self.assertEqual(len(pending), 2)
            self.assertEqual(EXTRA["installed"](str(tools)), [])

    def test_x64_default_orders_official_arm64_receipts_with_legacy_directories(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tools = root / ".local/share/Steam/compatibilitytools.d"
            mirrors = root / ".droiddeck-x64/.local/share/Steam/compatibilitytools.d"
            env = dict(os.environ, HOME=tmp, XDG_DATA_HOME=str(root / ".local/share"),
                       DD_X64_HOME=str(root / ".droiddeck-x64"))

            def default():
                return subprocess.check_output(["bash", str(BIN / "droiddeck-steam-x64"), "--default-tool"],
                                               env=env, text=True, timeout=10).strip()

            def build(version, digest=None, repo="droid-deck/droiddeck-proton"):
                tag = "DroidDeck-Proton-" + version
                name = "DroidDeck-Proton " + version
                if digest:
                    source_id = hashlib.sha256(repo.encode()).hexdigest()
                    name = f"DroidDeck-Proton-aarch64--dd-{source_id}-{digest * 64}"
                path = tools / name
                path.mkdir(parents=True)
                if digest:
                    receipt = dict(schema=1, toolId="droiddeck", baseId="droiddeck", repository=repo,
                                   sourceId=source_id, sha256=digest * 64, tag=tag)
                    (path / ".droiddeck-source.json").write_text(json.dumps(receipt))
                mirror = mirrors / name
                mirror.mkdir(parents=True)
                (mirror / ".droiddeck-arm64-proton").touch()
                (mirror / "compatibilitytool.vdf").write_text('"compatibilitytools"\n"compat_tools"\n"%s"\n' % tag)
                return path

            build("11-8", "f")
            newer = build("11-10", "0")
            build("99-1", "a", repo="example/proton")
            self.assertEqual(default(), "DroidDeck-Proton-11-10")
            build("11-9")
            self.assertEqual(default(), "DroidDeck-Proton-11-10")
            for marker in (".droiddeck-registration-pending", ".droiddeck-publication-pending"):
                with self.subTest(marker=marker):
                    (newer / marker).symlink_to("missing")
                    self.assertEqual(default(), "DroidDeck-Proton-11-9")
                    (newer / marker).unlink()
            build("11-11")
            self.assertEqual(default(), "DroidDeck-Proton-11-11")

    def test_x64_startup_uses_only_runnable_ge_and_orders_by_release_tag(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            arm = root / ".local/share/Steam"
            tools = arm / "compatibilitytools.d"
            tools.mkdir(parents=True)
            mirrors = root / ".droiddeck-x64/.local/share/Steam/compatibilitytools.d"
            env = dict(os.environ, HOME=tmp, XDG_DATA_HOME=str(root / ".local/share"), DD_X64_HOME=str(root / ".droiddeck-x64"))
            command = ["bash", str(BIN / "droiddeck-steam-x64")]

            def has_ge():
                return subprocess.run(command + ["--has-arm64-ge", str(arm)], env=env).returncode == 0

            def default():
                return subprocess.check_output(command + ["--default-tool"], env=env, text=True).strip()

            def build(name, tag=None, digest=None):
                if digest:
                    name += "--dd-" + "-".join(["a" * 64, digest * 64, "c" * 64])
                path = tools / name
                path.mkdir()
                write_proton_executable(path)
                (path / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton %verb%" }')
                (path / "compatibilitytool.vdf").write_text('"compatibilitytools" { "compat_tools" { "GE" {} } }')
                mirror = mirrors / name
                mirror.mkdir(parents=True)
                (mirror / ".droiddeck-arm64-proton").touch()
                (mirror / "compatibilitytool.vdf").write_text('"compatibilitytools"\n"compat_tools"\n"%s"\n' % (tag or name))
                if digest:
                    (path / ".droiddeck-source.json").write_text(json.dumps(
                        dict(schema=1, sourceId="a" * 64, sha256=digest * 64, tag=tag)))
                return path

            build("GE-Proton99-x86_64")
            self.assertFalse(has_ge())
            older = build("GE-Proton11-aarch64", "GE-Proton11-8", "f")
            newer = build("GE-Proton11-aarch64", "GE-Proton11-10", "b")
            self.assertTrue(has_ge())
            self.assertEqual(default(), "GE-Proton11-10")
            (newer / "proton").unlink()
            self.assertEqual(default(), "GE-Proton11-8")
            (older / ".droiddeck-registration-pending").touch()
            self.assertFalse(has_ge())
            legacy = build("GE-Proton9-aarch64")
            self.assertTrue(has_ge())
            self.assertEqual(default(), legacy.name)
            (legacy / "toolmanifest.vdf.droiddeck-orig").write_text((legacy / "toolmanifest.vdf").read_text())
            (legacy / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/droiddeck-proton-wrap %verb%" }')
            (legacy / "droiddeck-proton-wrap").write_text("#!/bin/sh")
            (legacy / "droiddeck-proton-wrap").chmod(0o755)
            self.assertTrue(has_ge())
            (legacy / "proton").unlink()
            self.assertFalse(has_ge())

    def test_guest_blocks_a_hidden_source_before_a_latest_or_tagged_lookup(self):
        for args in (["ge"], ["ge", "--tag", "GE-Proton11-4"]):
            with self.subTest(args=args), tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.dict(os.environ, DD_HIDDEN_PROTON_TOOLS="ge:cachyos"), \
                    mock.patch.dict(GLOBALS, fetch_json=mock.Mock(side_effect=AssertionError("metadata requested"))), \
                    mock.patch.object(GLOBALS["sys"], "argv", ["droiddeck-proton-extra", tmp, *args]):
                with self.assertRaisesRegex(SystemExit, "source is hidden for ge"):
                    EXTRA["main"]()

    def test_x64_startup_keeps_hidden_queue_entries_without_installing_or_auto_queueing_them(self):
        session = (BIN / "droiddeck-session").read_text()
        visible = re.search(r"^proton_source_visible\(\) \{\n.*?^\}", session, re.M | re.S).group()
        start = session.index("    _dd_proton_root=$steam_root\n")
        queue = session.index('    if [ -s "$HOME/.dd-proton-extra" ]; then', start)
        end = session.index("\n    fi\n", queue) + len("\n    fi\n")
        script = visible + "\n" + r'''
set -e
steam_root="$HOME/x64"
steam_x64=1
XDG_DATA_HOME="$HOME/share"
step() { :; }
droiddeck-proton-extra() { printf '%s\n' "${*:2}"; }
droiddeck-steam-x64() {
    case "$1" in
      --has-arm64-ge) [ -n "$MOCK_INSTALLED_GE" ] ;;
      --prepare) return 0 ;;
      *) return 2 ;;
    esac
}
''' + session[start:end]
        for hidden, queue, installed, calls, remaining in (
                ("ge", "", "", [], ""),
                ("ge", "ge --tag GE-Proton11-4\ncachyos\n", "", ["cachyos"], "ge --tag GE-Proton11-4\n"),
                ("", "", "", ["ge"], ""),
                ("", "  ge --tag GE-Proton11-4\n", "", ["ge --tag GE-Proton11-4"], ""),
                ("", "", "1", [], "")):
            with self.subTest(hidden=hidden, queue=queue, installed=installed), tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / ".dd-proton-extra"
                if queue:
                    path.write_text(queue)
                env = dict(os.environ, HOME=tmp, DD_HIDDEN_PROTON_TOOLS=hidden, MOCK_INSTALLED_GE=installed)
                result = subprocess.run(["bash", "-c", script], env=env, text=True, capture_output=True, check=True, timeout=10)
                self.assertEqual(result.stdout.splitlines(), calls)
                self.assertEqual(path.read_text() if path.exists() else "", remaining)

    def test_archive_accepts_root_directories_and_counts_them_toward_the_limit(self):
        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "root.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                for name in (".", "./", "./GE-Proton11-aarch64"):
                    entry = tarfile.TarInfo(name)
                    entry.type = tarfile.DIRTYPE
                    entry.mode = 0o755
                    tar.addfile(entry)
            self.assertEqual(Path(EXTRA["extract"](str(tarball), str(Path(tmp) / "out"))).name, "GE-Proton11-aarch64")
            with mock.patch.dict(GLOBALS, MAX_ENTRIES=2), self.assertRaisesRegex(SystemExit, "too many entries"):
                EXTRA["validate_archive"](str(tarball))

    def test_archive_rejects_root_files_root_links_and_escaping_directories(self):
        for name, kind in ((".", tarfile.REGTYPE), ("./", tarfile.SYMTYPE), ("../outside", tarfile.DIRTYPE)):
            with self.subTest(name=name, kind=kind), tempfile.TemporaryDirectory() as tmp:
                tarball = Path(tmp) / "unsafe.tar.gz"
                with tarfile.open(tarball, "w:gz") as tar:
                    entry = tarfile.TarInfo(name)
                    entry.type = kind
                    if kind == tarfile.SYMTYPE:
                        entry.linkname = "elsewhere"
                    tar.addfile(entry)
                with self.assertRaisesRegex(SystemExit, "unsafe or duplicate archive path"):
                    EXTRA["validate_archive"](str(tarball))

    def test_archive_rejects_a_link_escaping_the_staging_tree(self):
        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "unsafe.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                link = tarfile.TarInfo("Proton/link")
                link.type = tarfile.SYMTYPE
                link.linkname = "../../outside"
                tar.addfile(link)
            with self.assertRaisesRegex(SystemExit, "unsafe archive link"):
                EXTRA["validate_archive"](str(tarball))

    def test_archive_rejects_a_hard_link_escaping_the_archive_root(self):
        for target in ("../outside", "a/../../outside"):
            with self.subTest(target=target), tempfile.TemporaryDirectory() as tmp:
                tarball = Path(tmp) / "unsafe.tar.gz"
                with tarfile.open(tarball, "w:gz") as tar:
                    link = tarfile.TarInfo("a/b/c/link")
                    link.type = tarfile.LNKTYPE
                    link.linkname = target
                    tar.addfile(link)
                with self.assertRaisesRegex(SystemExit, "unsafe archive link"):
                    EXTRA["validate_archive"](str(tarball))

    def test_archive_accepts_a_hard_link_relative_to_the_archive_root(self):
        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "safe.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                target = tarfile.TarInfo("Proton/files/bin/tool")
                target.size = 4
                tar.addfile(target, io.BytesIO(b"tool"))
                link = tarfile.TarInfo("Proton/files/bin/link")
                link.type = tarfile.LNKTYPE
                link.linkname = target.name
                tar.addfile(link)
            EXTRA["validate_archive"](str(tarball))

    def test_archive_accepts_a_symlink_relative_to_its_parent_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "safe.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                link = tarfile.TarInfo("Proton/bin/tool")
                link.type = tarfile.SYMTYPE
                link.linkname = "../files/tool"
                tar.addfile(link)
            EXTRA["validate_archive"](str(tarball))

    def test_archive_rejects_an_entry_below_a_link(self):
        with tempfile.TemporaryDirectory() as tmp:
            tarball = Path(tmp) / "unsafe.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                link = tarfile.TarInfo("Proton/files")
                link.type = tarfile.SYMTYPE
                link.linkname = "real-files"
                tar.addfile(link)
                child = tarfile.TarInfo("Proton/files/compatibilitytool.vdf")
                child.size = 4
                tar.addfile(child, io.BytesIO(b"tool"))
            with self.assertRaisesRegex(SystemExit, "link used as a directory"):
                EXTRA["validate_archive"](str(tarball))

    def test_source_identity_namespaces_the_internal_steam_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            tree = Path(tmp) / "GE-Proton"
            tree.mkdir()
            config = tree / "compatibilitytool.vdf"
            config.write_text('"compatibilitytools" { "compat_tools" { "GE-Proton" { "install_path" "." } } }')
            identity = "%s-%s" % ("a" * 64, "b" * 64)
            EXTRA["namespace_tool"](str(tree), identity)
            rewritten = config.read_text()
            self.assertIn('"GE-Proton--dd-%s"' % identity, rewritten)
            self.assertNotIn('"GE-Proton" {', rewritten)

    def test_namespacing_rejects_a_tool_that_resolves_outside_staging(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "staging"
            outside = Path(tmp) / "installed"
            root.mkdir()
            outside.mkdir()
            (outside / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "GE-Proton" { "install_path" "." } } }')
            (root / "GE-Proton").symlink_to(outside, target_is_directory=True)
            with self.assertRaisesRegex(SystemExit, "escapes the staging tree"):
                EXTRA["namespace_tool"](str(root / "GE-Proton"), "a" * 64 + "-" + "b" * 64, str(root))
            self.assertIn('"GE-Proton"', (outside / "compatibilitytool.vdf").read_text())

    def test_namespacing_rejects_metadata_symlinked_to_a_staging_sibling(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "staging"
            tool = root / "GE-Proton"
            sibling = root / "sibling"
            tool.mkdir(parents=True)
            sibling.mkdir()
            config = sibling / "compatibilitytool.vdf"
            config.write_text('"compatibilitytools" { "compat_tools" { "GE-Proton" { "install_path" "." } } }')
            (tool / "compatibilitytool.vdf").symlink_to(config)
            with self.assertRaisesRegex(SystemExit, "escapes the staging tree"):
                EXTRA["namespace_tool"](str(tool), "a" * 64 + "-" + "b" * 64, str(root))
            self.assertIn('"GE-Proton"', config.read_text())

    def test_reinstalling_the_same_source_archive_adopts_the_existing_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            identity = "a" * 64 + "-" + "b" * 64
            source = Path(tmp) / "source" / "GE-Proton"
            source.mkdir(parents=True)
            write_proton_executable(source)
            (source / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton %verb%" }')
            (source / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "GE-Proton" { "install_path" "." } } }')
            tarball = Path(tmp) / "GE-Proton.tar.gz"
            with tarfile.open(tarball, "w:gz") as tar:
                tar.add(source, arcname=source.name)
            steam = Path(tmp) / "Steam"
            final = steam / "compatibilitytools.d" / ("GE-Proton--dd-" + identity)
            final.mkdir(parents=True)
            write_proton_executable(final)
            original_manifest = '// previously installed\n"manifest" { "commandline" "/proton %verb%" }\n'
            (final / "toolmanifest.vdf").write_text(original_manifest)
            (final / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "GE-Proton--dd-%s" { "install_path" "." } } }' % identity)
            (final / ".droiddeck-source.json").write_text(json.dumps({
                "schema": 1, "sourceId": "a" * 64, "sha256": "b" * 64, "toolPrefix": "GE-Proton",
            }))
            (final / "keep-me").write_text("existing")
            real = subprocess.call
            fake = lambda args, **kw: 0 if args[0] == "steam-compatibility" else real(args, **kw)
            argv = ["droiddeck-proton-extra", str(steam), str(tarball),
                    "--identity", identity, "--prefix", "GE-Proton"]
            with mock.patch.object(GLOBALS["subprocess"], "call", fake), \
                    mock.patch.object(GLOBALS["sys"], "argv", argv), \
                    contextlib.redirect_stdout(io.StringIO()) as said:
                EXTRA["main"]()
            self.assertEqual("existing", (final / "keep-me").read_text())
            self.assertEqual(original_manifest, (final / "toolmanifest.vdf").read_text())
            self.assertIn("droiddeck-proton-extra: adopted " + final.name, said.getvalue())

    def test_reinstall_rejects_a_mismatched_existing_receipt_without_deleting_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            identity = "a" * 64 + "-" + "b" * 64
            final = Path(tmp) / ("GE-Proton--dd-" + identity)
            final.mkdir(parents=True)
            (final / "toolmanifest.vdf").write_text("old")
            (final / "compatibilitytool.vdf").write_text(
                '"compatibilitytools" { "compat_tools" { "GE-Proton--dd-%s" { "install_path" "." } } }' % identity)
            receipt = final / ".droiddeck-source.json"
            receipt.write_text(json.dumps({
                "schema": 1, "sourceId": "c" * 64, "sha256": "b" * 64, "toolPrefix": "GE-Proton",
            }))
            with self.assertRaisesRegex(SystemExit, "receipt does not match"):
                EXTRA["validate_adopted_tool"](str(final), identity, "GE-Proton")
            self.assertTrue(final.is_dir())
            self.assertEqual("c" * 64, json.loads(receipt.read_text())["sourceId"])


if __name__ == "__main__":
    unittest.main()
