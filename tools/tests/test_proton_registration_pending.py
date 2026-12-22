import contextlib
import hashlib
import io
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest import mock


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
EXTRA = runpy.run_path(str(BIN / "droiddeck-proton-extra"))
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))
RUN = runpy.run_path(str(BIN / "droiddeck-proton-run"))
PENDING = ".droiddeck-registration-pending"


def staged(tool):
    return tool.parent / COMPAT["PENDING_DIR"] / tool.name


def write_tool(directory, executable=True):
    directory.mkdir(parents=True)
    (directory / "toolmanifest.vdf").write_text(
        '// a nested command must not win\n'
        '"manifest"\n{\n  "other" { "commandline" "/wrong" }\n'
        '  "commandline" "\\\"/bin/my proton\\\" %verb%"\n}\n   \n'
    )
    (directory / "compatibilitytool.vdf").write_text(
        '"compatibilitytools" { "compat_tools" { "Pending Proton" '
        '{ "from_oslist" "windows" "to_oslist" "linux" } } }\n'
    )
    entry = directory / "bin/my proton"
    entry.parent.mkdir()
    entry.write_text("#!/bin/sh\nexit 0\n")
    entry.chmod(0o755 if executable else 0o644)
    return entry


class ProtonRegistrationPendingTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        home = mock.patch.dict(os.environ, HOME=folder.name, XDG_DATA_HOME=str(Path(folder.name) / ".local/share"))
        home.start()
        self.addCleanup(home.stop)
        state = mock.patch.dict(COMPAT["adopt_extras"].__globals__, {"COMPAT_DIR": folder.name})
        state.start()
        self.addCleanup(state.stop)
        guest = mock.patch.dict(EXTRA["compat"]()["locked"].__init__.__globals__, {"COMPAT_DIR": folder.name})
        guest.start()
        self.addCleanup(guest.stop)

    def test_descriptor_rewrite_does_not_touch_archive_temp_entries(self):
        for collision in ("file", "link", "self"):
            with self.subTest(collision=collision), tempfile.TemporaryDirectory() as tmp:
                tool = Path(tmp) / "tool"
                entry = write_tool(tool)
                public = tool / "compatibilitytool.vdf"
                public.chmod(0o640)
                decoy = tool / "compatibilitytool.vdf.tmp"
                if collision == "file":
                    decoy.write_text("untouched")
                else:
                    decoy.symlink_to(entry if collision == "link" else public)
                original = entry.read_bytes()
                EXTRA["namespace_tool"](str(tool), "identity")
                self.assertIn("Pending Proton--dd-identity", public.read_text())
                self.assertFalse(public.is_symlink())
                self.assertEqual(0o640, public.stat().st_mode & 0o777)
                self.assertEqual(original, entry.read_bytes())
                if collision == "file":
                    self.assertEqual("untouched", decoy.read_text())
                else:
                    self.assertTrue(decoy.is_symlink())

    def test_failed_descriptor_rewrite_removes_only_its_temporary_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            tool = Path(tmp) / "tool"
            write_tool(tool)
            public = tool / "compatibilitytool.vdf"
            original = public.read_bytes()
            names = set(tool.iterdir())
            with mock.patch.object(os, "replace", side_effect=OSError("failed")), self.assertRaises(OSError):
                EXTRA["namespace_tool"](str(tool), "identity")
            self.assertEqual(names, set(tool.iterdir()))
            self.assertEqual(original, public.read_bytes())

    def test_both_wrapper_paths_use_the_literal_manifest_executable(self):
        entry = "bin/John's $HOME proton"
        wrapper = COMPAT["extra_wrapper_sh"](entry)
        fex = next(line for line in wrapper.splitlines() if 'droiddeck-fex proton "$here"' in line)
        store = next(line for line in wrapper.splitlines() if line.startswith("DD_STORE_PROTON="))
        script = [
            'here="/a directory"',
            'set -- ' + fex.split("droiddeck-fex proton ", 1)[1],
            store,
            'printf "%s\\n" "$1" "$DD_STORE_PROTON"',
        ]
        paths = subprocess.check_output(["bash", "-c", "\n".join(script)], text=True).splitlines()
        self.assertEqual(paths, ["/a directory/" + entry] * 2)

    def make_archive(self, root):
        name = "GE-Proton-test"
        source = root / "export" / name
        write_tool(source)
        archive = root / "build.tar.gz"
        with tarfile.open(archive, "w:gz") as tar:
            tar.add(source, arcname=name)
        repo = "example/proton"
        receipt = {"schema": 1, "sourceId": hashlib.sha256(repo.encode()).hexdigest(),
                   "sha256": hashlib.sha256(archive.read_bytes()).hexdigest(), "repository": repo,
                   "toolPrefix": "GE-Proton", "toolId": "ge", "baseId": "ge", "tag": "1.0"}
        identity = "-".join((receipt["sourceId"], receipt["sha256"], hashlib.sha256(b"ge:GE-Proton").hexdigest()))
        steam = root / "Steam"
        target = steam / "compatibilitytools.d" / EXTRA["qualified_name"](name, identity)

        def install(tag):
            argv = ["droiddeck-proton-extra", str(steam), str(archive), "--identity", identity,
                    "--prefix", receipt["toolPrefix"], "--receipt", json.dumps(dict(receipt, tag=tag))]
            with mock.patch.object(sys, "argv", argv), mock.patch.dict(EXTRA["main"].__globals__, {"NEED_BYTES": 0}), \
                    contextlib.redirect_stdout(io.StringIO()) as output:
                EXTRA["main"]()
            return output.getvalue()
        return install, target, identity

    def authorize(self, tool):
        with mock.patch.object(sys, "stdin", io.StringIO("authorize " + tool.name + "\n")):
            adopted = COMPAT["adopt_extras"](str(tool.parent), tool.name)
        self.assertIn(tool.name, adopted.values())

    def commit(self, tool):
        # Model the final atomic publication by Android after its policy check.
        self.assertFalse(tool.exists())
        self.assertFalse((staged(tool) / PENDING).exists())
        self.assertIn('"from_oslist"', (staged(tool) / "compatibilitytool.vdf").read_text())
        staged(tool).rename(tool)

    def assert_invisible_to_old_guest(self, tool):
        # A pre-marker guest adopts any direct child with a manifest and can
        # route to an executable even if compatibilitytool.vdf is absent.
        self.assertFalse(tool.exists())
        self.assertTrue((staged(tool) / "toolmanifest.vdf").is_file())
        for name in ("toolmanifest.vdf", "proton", "droiddeck-proton-wrap", "compatibilitytool.vdf"):
            self.assertEqual([], list(tool.parent.glob("*/" + name)))

    def test_staged_tool_is_private_and_cannot_run_without_final_acknowledgment(self):
        with tempfile.TemporaryDirectory() as temporary:
            install, tool, _ = self.make_archive(Path(temporary))
            install("1.0")
            config = tool / "compatibilitytool.vdf"
            wrapper = staged(tool) / COMPAT["EXTRA_WRAPPER"]
            self.assert_invisible_to_old_guest(tool)
            for response in ("", "authorize unrelated\n"):
                with mock.patch.object(sys, "stdin", io.StringIO(response)):
                    self.assertEqual({}, COMPAT["adopt_extras"](str(tool.parent), tool.name))
                self.assertFalse(config.exists())
            self.authorize(tool)
            self.assertFalse(config.exists())
            self.assert_invisible_to_old_guest(tool)
            prepared = (staged(tool) / "compatibilitytool.vdf").read_bytes()
            self.assertTrue(prepared)
            self.assertEqual({}, COMPAT["adopt_extras"](str(tool.parent)))
            self.assertFalse(config.exists())
            self.assertEqual(prepared, (staged(tool) / "compatibilitytool.vdf").read_bytes())
            self.assertEqual([], EXTRA["installed"](str(tool.parent)))
            # Android died after granting approval but before receiving confirmation.
            result = subprocess.run(["bash", str(wrapper), "run"], capture_output=True, text=True)
            self.assertEqual(1, result.returncode)
            self.assertIn("registration is still pending", result.stderr)
            self.assertIn("adopted " + tool.name, install("1.0"))
            self.authorize(tool)
            self.commit(tool)
            COMPAT["quarantine_pending"](str(tool.parent), tool.name)  # Stale observer after publication.
            self.assertEqual(prepared, config.read_bytes())
            self.assertIn(tool.name, EXTRA["installed"](str(tool.parent)))

    def test_legacy_pending_tools_are_quarantined_before_a_scan_or_rejected_retry(self):
        for wrapped in ("unwrapped", "legacy", "guarded"):
            with self.subTest(wrapped=wrapped), tempfile.TemporaryDirectory() as temporary:
                tools = Path(temporary) / "compatibilitytools.d"
                tool = tools / "Legacy"
                write_tool(tool)
                wrapper = tool / COMPAT["EXTRA_WRAPPER"]
                if wrapped != "unwrapped":
                    manifest = tool / "toolmanifest.vdf"
                    manifest.rename(tool / "toolmanifest.vdf.droiddeck-orig")
                    manifest.write_text(COMPAT["EXTRA_MANIFEST_VDF"])
                    wrapper.write_text(COMPAT["extra_wrapper_sh"]("bin/my proton") if wrapped == "guarded"
                                       else "#!/bin/bash\nexit 0\n")
                    wrapper.chmod(0o755)
                (tool / PENDING).touch()
                self.assertEqual({}, COMPAT["adopt_extras"](str(tools)))
                self.assert_invisible_to_old_guest(tool)
                wrapper = staged(tool) / COMPAT["EXTRA_WRAPPER"]
                self.assertEqual(1, subprocess.run(["bash", str(wrapper), "run"], capture_output=True).returncode)
                with mock.patch.object(sys, "stdin", io.StringIO("")):
                    self.assertEqual({}, COMPAT["adopt_extras"](str(tools), tool.name))
                self.assertFalse((tool / "compatibilitytool.vdf").exists())
                self.authorize(tool)
                self.assertFalse((tool / "compatibilitytool.vdf").exists())
                self.assertEqual({}, COMPAT["adopt_extras"](str(tools)))
                self.assertFalse((tool / "compatibilitytool.vdf").exists())
                self.commit(tool)
                self.assertTrue((tool / "compatibilitytool.vdf").is_file())

    def test_private_tree_rejects_symlinks_and_never_replaces_a_committed_tool(self):
        for kind in ("root", "child", "collision"):
            with self.subTest(kind=kind), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                tool = root / "tools/DroidDeck-Proton-12"
                tool.parent.mkdir()
                dest = staged(tool)
                outside = root / "external"
                write_tool(outside)
                if kind == "root":
                    dest.parent.symlink_to(outside)
                elif kind == "child":
                    dest.parent.mkdir()
                    dest.symlink_to(outside)
                else:
                    write_tool(tool)
                    write_tool(dest)
                with self.assertRaises((OSError, SystemExit)):
                    EXTRA["placement"](str(tool.parent), tool.name)
                with mock.patch.object(sys, "stdin", io.StringIO("authorize " + tool.name + "\n")):
                    self.assertEqual({}, COMPAT["adopt_extras"](str(tool.parent), tool.name))
                self.assertFalse((outside / COMPAT["EXTRA_WRAPPER"]).exists())
                if kind == "collision":
                    self.assertTrue((tool / "bin/my proton").is_file())
                    self.assertFalse((tool / COMPAT["EXTRA_WRAPPER"]).exists())

    def test_interrupted_migration_resumes_from_the_private_tree_under_its_final_name(self):
        with tempfile.TemporaryDirectory() as tmp:
            tool = Path(tmp) / "compatibilitytools.d/DroidDeck-Proton-12"
            private = staged(tool)
            write_tool(private)
            (private / PENDING).touch()
            (private / "compatibilitytool.vdf").rename(private / COMPAT["PENDING_COMPAT"])
            (private / "files/lib/wine/x86_64-unix").mkdir(parents=True)
            with mock.patch.object(sys, "stdin", io.StringIO("authorize " + tool.name + "\n")):
                adopted = COMPAT["adopt_extras"](str(tool.parent), tool.name)
            self.assertEqual({"Pending Proton": tool.name}, adopted)
            self.assertFalse(any(not r["valve"] for r in COMPAT["tool_catalog"](tmp, adopted)))
            self.assert_invisible_to_old_guest(tool)
            self.commit(tool)
            row, = [r for r in COMPAT["tool_catalog"](tmp, adopted) if not r["valve"]]
            self.assertEqual(tool.name, row["dir"])
            self.assertTrue(row["x86_64"])

    def test_reinstall_preserves_committed_and_pending_legacy_placements(self):
        with tempfile.TemporaryDirectory() as temporary:
            install, current, identity = self.make_archive(Path(temporary))
            install("1.0")
            self.assert_invisible_to_old_guest(current)
            self.authorize(current)
            self.commit(current)
            self.assertIn("adopted " + current.name, install("2.0"))
            self.assertFalse(staged(current).exists())
            self.assertIn(current.name, EXTRA["installed"](str(current.parent)))

            old_identity = identity.rsplit("-", 1)[0]
            legacy = current.with_name(EXTRA["qualified_name"]("GE-Proton-test", old_identity))
            current.rename(legacy)
            config = legacy / "compatibilitytool.vdf"
            config.write_text(config.read_text().replace(identity, old_identity))
            self.assertIn("adopted " + legacy.name, install("2.0"))
            self.assertFalse((legacy / PENDING).exists())
            (legacy / PENDING).touch()
            self.assertIn("adopted " + legacy.name, install("2.0"))
            self.assert_invisible_to_old_guest(legacy)
            self.assertFalse(current.exists())
            (staged(legacy) / "bin/my proton").unlink()
            self.assertIn("installed " + legacy.name, install("2.0"))
            self.assertTrue(os.access(staged(legacy) / "bin/my proton", os.X_OK))
            self.assertIn("--dd-" + old_identity + '"', (staged(legacy) / "compatibilitytool.vdf").read_text())
            self.assertFalse(current.exists())

    def test_reinstall_repairs_wrapped_tool_with_missing_original_executable(self):
        with tempfile.TemporaryDirectory() as temporary:
            install, current, _ = self.make_archive(Path(temporary))
            install("1.0")
            self.authorize(current)
            self.commit(current)
            wrapper = staged(current) / "droiddeck-proton-wrap"
            (current / "user_settings.py").write_text("custom = True")
            (current / "bin/my proton").unlink()

            self.assertIn("installed " + current.name, install("2.0"))
            self.assertTrue(os.access(staged(current) / "bin/my proton", os.X_OK))
            self.assertIn("registration is still pending", wrapper.read_text())
            self.assert_invisible_to_old_guest(current)
            self.assertEqual("2.0", json.loads((staged(current) / ".droiddeck-source.json").read_text())["tag"])
            backup = current.parent / ".droiddeck-repair" / current.name
            for directory in (backup, staged(current)):
                self.assertEqual("custom = True", (directory / "user_settings.py").read_text())
            with mock.patch.object(sys, "stdin", io.StringIO("")):
                self.assertEqual({}, COMPAT["adopt_extras"](str(current.parent), current.name))
            self.assertTrue(backup.is_dir())
            self.assertIn("adopted " + current.name, install("2.0"))
            self.assertTrue(backup.is_dir())

    def test_cancelling_a_repair_preserves_settings_for_a_later_reinstall(self):
        with tempfile.TemporaryDirectory() as temporary:
            install, current, _ = self.make_archive(Path(temporary))
            install("1.0")
            self.authorize(current)
            self.commit(current)
            (current / "user_settings.py").write_text("custom = True")
            (current / "bin/my proton").unlink()
            install("2.0")
            self.authorize(current)
            self.commit(current)
            (current / COMPAT["PUBLICATION_PENDING"]).touch()
            # Android moves the unconfirmed tree away without exposing the broken original.
            current.rename(Path(temporary) / "cancelled")
            backup = current.parent / ".droiddeck-repair" / current.name
            self.assertEqual("custom = True", (backup / "user_settings.py").read_text())
            self.assertNotIn(current.name, EXTRA["installed"](str(current.parent)))
            self.assertIn("installed " + current.name, install("2.0"))
            self.assertEqual("custom = True", (staged(current) / "user_settings.py").read_text())
            self.assertTrue(os.access(staged(current) / "bin/my proton", os.X_OK))

    def test_repair_preserves_user_edits_over_archive_defaults_and_keeps_the_backup(self):
        with tempfile.TemporaryDirectory() as temporary:
            tools = Path(temporary)
            tree, current = tools / "new", tools / "build"
            for root, value in ((tree, "archive"), (current, "user")):
                root.mkdir()
                (root / "user_settings.py").write_text(value)
            staged(current).parent.mkdir()
            EXTRA["replace_incomplete"](tree, current, tools, staged(current))
            self.assertEqual("user", (staged(current) / "user_settings.py").read_text())
            staged(current).rename(tree)
            restored = Path(EXTRA["placement"](str(tools), current.name))
            self.assertEqual(staged(current), restored)
            self.assertEqual("user", (restored / "user_settings.py").read_text())

    def test_repair_settings_replace_archive_links_without_writing_through_them(self):
        with tempfile.TemporaryDirectory() as tmp:
            original = Path(tmp) / "original"
            replacement = Path(tmp) / "replacement"
            original.mkdir()
            replacement.mkdir()
            (original / "user_settings.py").write_bytes(b"my preferences\n")
            other = replacement / "proton"
            other.write_bytes(b"launcher")
            settings = replacement / "user_settings.py"
            settings.symlink_to(other.name)
            EXTRA["preserve_repair_settings"](str(original), str(replacement))
            self.assertFalse(settings.is_symlink())
            self.assertEqual(b"my preferences\n", settings.read_bytes())
            self.assertEqual(b"launcher", other.read_bytes())

    def test_failed_repair_restores_previous_tree(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            tree, final = root / "new", root / "final"
            tree.mkdir()
            final.mkdir()
            (final / "old").touch()
            rename = os.rename

            def fail_publishing(source, target):
                if Path(source) == tree:
                    raise OSError("publication failed")
                rename(source, target)

            with mock.patch.object(os, "rename", fail_publishing), self.assertRaisesRegex(OSError, "publication failed"):
                EXTRA["replace_incomplete"](tree, final, root)
            self.assertTrue((final / "old").exists())
            self.assertTrue(tree.exists())

    def test_manifest_parser_is_bounded_and_honors_the_manifest_commandline(self):
        with tempfile.TemporaryDirectory() as temporary:
            tool = Path(temporary) / "tool"
            write_tool(tool)
            self.assertEqual("bin/my proton", EXTRA["manifest_entry_point"](str(tool / "toolmanifest.vdf")))
            self.assertEqual("bin/my proton", COMPAT["manifest_entry_point"](str(tool / "toolmanifest.vdf")))

            (tool / "toolmanifest.vdf").write_text('"manifest" { "commandline" "/proton" }' + " " * (256 * 1024))
            self.assertIsNone(EXTRA["manifest_entry_point"](str(tool / "toolmanifest.vdf")))
            self.assertIsNone(COMPAT["manifest_entry_point"](str(tool / "toolmanifest.vdf")))

    def test_placement_requires_an_executable_manifest_entry(self):
        with tempfile.TemporaryDirectory() as temporary:
            tool = Path(temporary) / "tool"
            entry = write_tool(tool, executable=False)
            with self.assertRaises(SystemExit):
                EXTRA["validate_runnable_tool"](str(tool))
            entry.chmod(0o755)
            EXTRA["validate_runnable_tool"](str(tool))

    def test_pending_placement_is_hidden_until_exact_adoption(self):
        with tempfile.TemporaryDirectory() as temporary:
            tools = Path(temporary) / "compatibilitytools.d"
            tool = tools / "Pending Build"
            write_tool(tool)
            (tool / PENDING).touch()

            self.assertEqual([], EXTRA["installed"](str(tools)))
            self.assertEqual({}, COMPAT["adopt_extras"](str(tools)))
            with mock.patch.object(sys, "stdin", io.StringIO("authorize " + tool.name + "\n")):
                adopted = COMPAT["adopt_extras"](str(tools), tool.name)
            self.assertEqual({"Pending Proton": tool.name}, adopted)
            self.assert_invisible_to_old_guest(tool)
            def catalog_extras(extras=None):
                return [row["dir"] for row in COMPAT["tool_catalog"](str(tools.parent), extras) if not row["valve"]]
            self.assertEqual([], catalog_extras())
            self.assertEqual([], catalog_extras(adopted))
            self.commit(tool)
            self.assertEqual([tool.name], catalog_extras())

    def test_direct_launcher_does_not_enumerate_pending_placement(self):
        with tempfile.TemporaryDirectory() as temporary:
            steam = Path(temporary) / "Steam"
            good = steam / "compatibilitytools.d/GE-Proton11-1"
            pending = steam / "compatibilitytools.d/GE-Proton11-2"
            write_tool(good)
            write_tool(pending)
            (pending / PENDING).touch()
            compatibility = {
                "TOOL": "droiddeck-proton-arm64",
                "LAUNCHER": "droiddeck-proton",
                "local_tools": lambda root: {"droiddeck-proton-arm64"},
                "find_source": lambda *args, **kwargs: None,
                "manifest_entry_point": COMPAT["manifest_entry_point"],
                "first_key": COMPAT["first_key"],
            }
            globals_ = RUN["tools"].__globals__
            with mock.patch.dict(globals_, {"compat": lambda: compatibility, "SYSTEM_TOOLS": ()}):
                available = RUN["tools"](str(steam))
            self.assertEqual({"Pending Proton": (str(good), "bin/my proton")}, available)

    def test_first_run_preserves_a_config_created_by_steam_during_publication(self):
        with tempfile.TemporaryDirectory() as temporary:
            config = Path(temporary) / "Steam/config/config.vdf"
            existing = '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "UserSetting" "saved" } } } }'
            run_command = subprocess.run

            def steam_starts(argv, **kwargs):
                config.write_text(existing)
                run_command(argv, **kwargs)
                # Some coreutils versions report a skipped -n move as an error.
                if kwargs.get("check"):
                    raise subprocess.CalledProcessError(1, argv)
                return subprocess.CompletedProcess(argv, 1)

            with mock.patch.object(subprocess, "run", side_effect=steam_starts):
                self.assertTrue(COMPAT["initialize_config"](str(config)))
            self.assertEqual(existing, config.read_text())

    def test_executable_symlinks_must_resolve_to_runnable_files_inside_the_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tool = root / "tools/Linked"
            entry = write_tool(tool)
            entry.rename(tool / "proton")
            entry.symlink_to("../proton")
            EXTRA["validate_runnable_tool"](str(tool))
            (tool / PENDING).touch()
            self.authorize(tool)
            self.commit(tool)
            outside = root / "elsewhere"
            outside.write_text("#!/bin/sh\nexit 0\n")
            outside.chmod(0o755)
            for target in (outside, tool, tool / "missing", tool / "compatibilitytool.vdf"):
                with self.subTest(target=target):
                    entry.unlink()
                    entry.symlink_to(target)
                    with self.assertRaises(SystemExit):
                        EXTRA["validate_runnable_tool"](str(tool))
                    self.assertEqual({}, COMPAT["adopt_extras"](str(tool.parent), tool.name))

    def register(self, steam, tool, **overrides):
        args = ["steam-compatibility", str(steam)]
        if tool is not None:
            args.extend(["--require-extra", tool.name])
        replacements = {
            "build_tool": lambda *args: None,
            "build_fex_tool": lambda *args: None,
            "place_mac_tool": lambda *args: False,
            "find_source": lambda *args, **kwargs: None,
            "live_helper_running": lambda *args: False,
            "steam_running": lambda: False,
            "installed_apps": lambda *args: set(),
            "valve_picks": lambda *args: set(),
            **overrides,
        }
        with mock.patch.dict(COMPAT["main"].__globals__, replacements), mock.patch.object(sys, "argv", args), \
                mock.patch.object(sys, "stdin", io.StringIO("authorize " + tool.name + "\n" if tool else "")), \
                contextlib.redirect_stdout(io.StringIO()) as output, contextlib.redirect_stderr(io.StringIO()):
            status = COMPAT["main"]()
        return status, output.getvalue()

    def test_exact_registration_confirms_only_after_catalog_publication(self):
        with tempfile.TemporaryDirectory() as temporary:
            steam = Path(temporary) / "Steam"
            tool = steam / "compatibilitytools.d/DroidDeck-Proton-12"
            write_tool(tool)
            (tool / PENDING).touch()
            config = steam / "config/config.vdf"
            state = Path(COMPAT["state_path"]("state.json"))
            for live in (False, True):
                status, output = self.register(steam, tool, live_helper_running=lambda: live)
                self.assertIsNone(status)
                self.assertIn("registration prepared for " + tool.name, output)
                self.assertNotIn("registration confirmed", output)
                self.assertFalse(config.exists())
                self.assertFalse(state.exists())
                self.assert_invisible_to_old_guest(tool)
            self.commit(tool)
            marker = tool / COMPAT["PUBLICATION_PENDING"]
            marker.touch()
            self.assertEqual({}, COMPAT["adopt_extras"](str(tool.parent)))
            self.assertEqual([], EXTRA["installed"](str(tool.parent)))
            self.assertFalse(any(not row["valve"] for row in COMPAT["tool_catalog"](str(steam))))
            status, output = self.register(steam, tool)
            self.assertIsNone(status)
            self.assertIn("registration confirmed for " + tool.name, output)
            self.assertTrue(config.is_file())
            self.assertIn(tool.name, [r["dir"] for r in json.loads(state.read_text())["tools"]])
            self.assertNotIn("Pending Proton", config.read_text())
            self.assertNotIn("default", json.loads(state.read_text()))
            # A stopped Android writer leaves the marker and its retry cannot
            # consume an active default or a pending per-game mapping.
            before = config.read_text()
            state.write_text(json.dumps({"default": COMPAT["TOOL"], "source": "update"}))
            for live in (False, True):
                status, _ = self.register(steam, tool, live_helper_running=lambda: live)
                self.assertIsNone(status)
                self.assertEqual(before, config.read_text())
                self.assertEqual(COMPAT["TOOL"], json.loads(state.read_text())["default"])
            marker.unlink()
            self.assertEqual([tool.name], EXTRA["installed"](str(tool.parent)))
            status, _ = self.register(steam, None)
            self.assertIsNone(status)
            self.assertEqual("Pending Proton", json.loads(state.read_text())["default"])
            self.assertEqual("Pending Proton", COMPAT["read_config_mapping"](str(config))["0"])

    def test_stopped_retry_requires_complete_config_but_not_an_existing_mapping(self):
        with tempfile.TemporaryDirectory() as temporary:
            steam = Path(temporary) / "Steam"
            tool = steam / "compatibilitytools.d/Committed"
            write_tool(tool)
            marker = tool / COMPAT["PUBLICATION_PENDING"]
            marker.touch()
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            start = '"InstallConfigStore" { "Software" { "Valve" { "Steam" {'
            end = ' } } } }'
            for text in (start, start + ' "CompatToolMapping" {} } } }', start + end + '}',
                         start + ' "orphan"' + end, start + end + ' "unterminated'):
                with self.subTest(invalid=text):
                    config.write_text(text)
                    status, output = self.register(steam, tool)
                    self.assertEqual(1, status)
                    self.assertNotIn("registration confirmed", output)
                    self.assertEqual(text, config.read_text())
                    self.assertTrue(marker.exists())
                    self.assertFalse(Path(COMPAT["state_path"]("state.json")).exists())
            for contents in ('', ' "CompatToolMapping" {}'):
                with self.subTest(valid=contents):
                    text = start + contents + end
                    config.write_text(text)
                    status, output = self.register(steam, tool)
                    self.assertIsNone(status)
                    self.assertIn("registration confirmed for " + tool.name, output)
                    self.assertEqual(text, config.read_text())

    def test_stopped_retry_can_recreate_config_after_operator_preserves_invalid_file(self):
        with tempfile.TemporaryDirectory() as temporary:
            steam = Path(temporary) / "Steam"
            tool = steam / "compatibilitytools.d/Committed"
            write_tool(tool)
            marker = tool / COMPAT["PUBLICATION_PENDING"]
            marker.touch()
            config = steam / "config/config.vdf"
            config.parent.mkdir()
            invalid = b'"InstallConfigStore" { "UserSetting" "preserve me" }'
            config.write_bytes(invalid)

            status, output = self.register(steam, tool)
            self.assertEqual(1, status)
            self.assertNotIn("registration confirmed", output)
            self.assertEqual(invalid, config.read_bytes())
            self.assertTrue(marker.exists())

            backup = Path(tempfile.mkdtemp(dir=config.parent)) / config.name
            config.rename(backup)
            status, output = self.register(steam, tool)
            self.assertIsNone(status)
            self.assertIn("registration confirmed for " + tool.name, output)
            self.assertTrue(COMPAT["config_can_publish_tools"](str(config)))
            self.assertEqual(invalid, backup.read_bytes())
            self.assertTrue(marker.exists())  # Only Android may commit the placement.

    def test_missing_steam_block_and_missing_live_catalog_cannot_confirm_registration(self):
        with tempfile.TemporaryDirectory() as temporary:
            steam = Path(temporary) / "Steam"
            tool = steam / "compatibilitytools.d/Committed"
            write_tool(tool)
            config = steam / "config/config.vdf"
            self.assertTrue(COMPAT["initialize_config"](str(config)))

            for invalid in ('"InstallConfigStore" {}', '"InstallConfigStore" { "Software" { "Valve" { "Steam" {'):
                def replace_config(path):
                    config.write_text(invalid)
                    return True

                status, output = self.register(steam, tool, config_can_publish_tools=replace_config)
                self.assertEqual(1, status)
                self.assertNotIn("registration confirmed", output)
                self.assertEqual(invalid, config.read_text())
            status, output = self.register(steam, tool, live_helper_running=lambda: True, write_json=lambda *_: False)
            self.assertEqual(1, status)
            self.assertNotIn("registration confirmed", output)
            status, output = self.register(steam, tool, live_helper_running=lambda: True)
            self.assertIsNone(status)
            self.assertIn("registration confirmed for " + tool.name, output)


if __name__ == "__main__":
    unittest.main()
