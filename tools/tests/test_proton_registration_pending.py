import contextlib
import io
import os
from pathlib import Path
import runpy
import sys
import tempfile
import unittest
from unittest import mock


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
EXTRA = runpy.run_path(str(BIN / "droiddeck-proton-extra"))
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))
RUN = runpy.run_path(str(BIN / "droiddeck-proton-run"))
PENDING = ".droiddeck-registration-pending"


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
            adopted = COMPAT["adopt_extras"](str(tools), tool.name)
            self.assertEqual({"Pending Proton": tool.name}, adopted)
            self.assertTrue((tool / PENDING).is_file())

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

    def test_exact_registration_confirms_only_after_catalog_publication(self):
        with tempfile.TemporaryDirectory() as temporary:
            steam = Path(temporary) / "Steam"
            tool = steam / "compatibilitytools.d/Pending Build"
            write_tool(tool)
            (tool / PENDING).touch()
            globals_ = COMPAT["main"].__globals__
            replacements = {
                "build_tool": lambda *args: None,
                "build_fex_tool": lambda *args: None,
                "find_source": lambda *args: None,
                "live_helper_running": lambda *args: False,
            }
            argv = ["steam-compatibility", str(steam), "--require-extra", tool.name]
            with mock.patch.dict(globals_, replacements), mock.patch.object(sys, "argv", argv), \
                    contextlib.redirect_stdout(io.StringIO()) as output, contextlib.redirect_stderr(io.StringIO()):
                self.assertEqual(1, COMPAT["main"]())
            self.assertNotIn("registration confirmed", output.getvalue())

            config = steam / "config/config.vdf"
            config.parent.mkdir()
            config.write_text(
                '"InstallConfigStore" { "Software" { "Valve" { "Steam" '
                '{ "CompatToolMapping" {} } } } }\n'
            )
            replacements.update({
                "register_default": lambda *args, **kwargs: "Pending Proton",
                "installed_apps": lambda *args: set(),
                "valve_picks": lambda *args: set(),
            })
            with mock.patch.dict(globals_, replacements), mock.patch.object(sys, "argv", argv), \
                    contextlib.redirect_stdout(io.StringIO()) as output:
                self.assertIsNone(COMPAT["main"]())
            self.assertIn("registration confirmed for Pending Build", output.getvalue())


if __name__ == "__main__":
    unittest.main()
