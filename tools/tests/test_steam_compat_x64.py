import os
from pathlib import Path
import runpy
import tempfile
import unittest

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))

CONFIG = '''"InstallConfigStore"
{
\t"Software"
\t{
\t\t"Valve"
\t\t{
\t\t\t"Steam"
\t\t\t{
\t\t\t\t"CompatToolMapping"
\t\t\t\t{
\t\t\t\t\t"550"
\t\t\t\t\t{
\t\t\t\t\t\t"name"\t\t"proton_experimental"
\t\t\t\t\t\t"config"\t\t""
\t\t\t\t\t\t"priority"\t\t"250"
\t\t\t\t\t}
\t\t\t\t\t"620"
\t\t\t\t\t{
\t\t\t\t\t\t"name"\t\t"proton-cachyos-a64"
\t\t\t\t\t\t"config"\t\t""
\t\t\t\t\t\t"priority"\t\t"250"
\t\t\t\t\t}
\t\t\t\t\t"880"
\t\t\t\t\t{
\t\t\t\t\t\t"name"\t\t"droiddeck-proton-arm64"
\t\t\t\t\t\t"config"\t\t""
\t\t\t\t\t\t"priority"\t\t"250"
\t\t\t\t\t}
\t\t\t\t\t"730"
\t\t\t\t\t{
\t\t\t\t\t\t"name"\t\t"steamlinuxruntime"
\t\t\t\t\t\t"config"\t\t""
\t\t\t\t\t\t"priority"\t\t"250"
\t\t\t\t\t}
\t\t\t\t}
\t\t\t}
\t\t}
\t}
}
'''


class X64RepointTest(unittest.TestCase):

    def setUp(self):
        self.home = tempfile.TemporaryDirectory()
        self.root = Path(self.home.name) / "Steam"
        (self.root / "config").mkdir(parents=True)
        (self.root / "config" / "config.vdf").write_text(CONFIG)
        own = self.root / "compatibilitytools.d" / "proton-cachyos-a64"
        own.mkdir(parents=True)
        (own / "compatibilitytool.vdf").write_text('"compatibilitytools"\n{\n\t"compat_tools"\n\t{\n\t\t"proton-cachyos-a64"\n\t\t{\n\t\t}\n\t}\n}\n')
        self.old_home = os.environ.get("HOME")
        os.environ["HOME"] = self.home.name

    def tearDown(self):
        if self.old_home is None:
            os.environ.pop("HOME", None)
        else:
            os.environ["HOME"] = self.old_home
        self.home.cleanup()

    def mapping(self):
        tokens = COMPAT["tokenize"]((self.root / "config" / "config.vdf").read_text())
        return COMPAT["read_mapping"](tokens, COMPAT["mapping_block"](tokens))

    def test_repoints_valve_proton_only(self):
        moved = COMPAT["x64_repoint"](str(self.root), "GE-Proton11-7-a64")
        self.assertEqual(moved, ["550", "880"])
        m = self.mapping()
        self.assertEqual(m["550"], "GE-Proton11-7-a64")
        self.assertEqual(m["620"], "proton-cachyos-a64")
        self.assertEqual(m["730"], "steamlinuxruntime")
        self.assertEqual(m["880"], "GE-Proton11-7-a64")
        self.assertEqual(m["0"], "GE-Proton11-7-a64")

    def test_repoints_arm64_name_even_with_its_stray_tool(self):
        stray = self.root / "compatibilitytools.d" / "droiddeck-proton-arm64"
        stray.mkdir(parents=True)
        (stray / "compatibilitytool.vdf").write_text('"compatibilitytools"\n{\n\t"compat_tools"\n\t{\n\t\t"droiddeck-proton-arm64"\n\t\t{\n\t\t}\n\t}\n}\n')
        self.assertIn("880", COMPAT["x64_repoint"](str(self.root), "GE-Proton11-7-a64"))
        self.assertEqual(self.mapping()["880"], "GE-Proton11-7-a64")

    def arm_root_with(self, *depots):
        arm = Path(self.home.name) / "arm" / "Steam"
        for depot in depots:
            files = arm / "steamapps" / "common" / depot
            (files / "files" / "bin-arm64").mkdir(parents=True)
            (files / "proton").write_text("#!/bin/sh\n")
            (files / "proton").chmod(0o755)
        (arm / "steamapps").mkdir(parents=True, exist_ok=True)
        return str(arm)

    def map_own_wrappers(self):
        config = self.root / "config" / "config.vdf"
        tokens = COMPAT["tokenize"](config.read_text())
        mapping = COMPAT["mapping_block"](tokens)
        COMPAT["set_mappings"](tokens, mapping, {"3405340": "droiddeck-proton-a64", "13210": "droiddeck-proton-11-a64"})
        config.write_text(COMPAT["serialize"](tokens))
        for name in ("droiddeck-proton-a64", "droiddeck-proton-11-a64"):
            wrapper = self.root / "compatibilitytools.d" / name.replace("a64", "arm64")
            wrapper.mkdir(parents=True)
            (wrapper / "compatibilitytool.vdf").write_text(
                '"compatibilitytools"\n{\n\t"compat_tools"\n\t{\n\t\t"%s"\n\t\t{\n\t\t}\n\t}\n}\n' % name)

    def test_own_arm64_wrapper_without_its_depot_moves_to_the_default(self):
        self.map_own_wrappers()
        moved = COMPAT["x64_repoint"](str(self.root), "DroidDeck-Proton-11-14.8", arm_root=self.arm_root_with())
        self.assertIn("3405340", moved)
        self.assertIn("13210", moved)
        m = self.mapping()
        self.assertEqual(m["3405340"], "DroidDeck-Proton-11-14.8")
        self.assertEqual(m["13210"], "DroidDeck-Proton-11-14.8")
        self.assertEqual(m["620"], "proton-cachyos-a64")
        self.assertEqual(m["730"], "steamlinuxruntime")

    def test_own_arm64_wrapper_with_its_depot_stays(self):
        self.map_own_wrappers()
        moved = COMPAT["x64_repoint"](str(self.root), "DroidDeck-Proton-11-14.8",
                                      arm_root=self.arm_root_with("Proton Experimental (ARM64)"))
        self.assertNotIn("3405340", moved)
        self.assertIn("13210", moved)
        m = self.mapping()
        self.assertEqual(m["3405340"], "droiddeck-proton-a64")
        self.assertEqual(m["13210"], "DroidDeck-Proton-11-14.8")

    def test_depot_without_a_runnable_proton_counts_as_missing(self):
        self.map_own_wrappers()
        arm = self.arm_root_with("Proton Experimental (ARM64)")
        (Path(arm) / "steamapps" / "common" / "Proton Experimental (ARM64)" / "proton").chmod(0o644)
        COMPAT["x64_repoint"](str(self.root), "DroidDeck-Proton-11-14.8", arm_root=arm)
        self.assertEqual(self.mapping()["3405340"], "DroidDeck-Proton-11-14.8")

    def test_default_on_the_own_wrapper_stays_when_it_is_the_x64_default(self):
        self.map_own_wrappers()
        COMPAT["x64_repoint"](str(self.root), "droiddeck-proton-a64", arm_root=self.arm_root_with())
        self.assertEqual(self.mapping()["3405340"], "droiddeck-proton-a64")

    def test_live_notes_pending_restart(self):
        COMPAT["x64_repoint"](str(self.root), "GE-Proton11-7-a64", live=True)
        self.assertEqual((Path(self.home.name) / ".dd-compat-pending").read_text(), "550\n880\n")

    def test_no_tool_changes_nothing(self):
        before = (self.root / "config" / "config.vdf").read_text()
        self.assertEqual(COMPAT["x64_repoint"](str(self.root), None), [])
        self.assertEqual((self.root / "config" / "config.vdf").read_text(), before)

    def test_new_owned_shortcut_gets_the_x64_default_and_explicit_choice_stays(self):
        app = "2350879490"
        chosen = "proton-cachyos-a64"
        config = self.root / "config" / "config.vdf"
        state = self.root / "droiddeck-compat"
        self.assertEqual(COMPAT["register_default"](
            str(config), apps=[app], protect={chosen: "proton-cachyos-a64"},
            default="GE-Proton11-7-a64", directory=str(state),
            linux_tool="droiddeck-direct", owned=[app]), "GE-Proton11-7-a64")
        self.assertEqual(self.mapping()[app], "GE-Proton11-7-a64")
        self.assertEqual(COMPAT["register_default"](
            str(config), apps=[app], protect={chosen: "proton-cachyos-a64"},
            default="GE-Proton11-7-a64", directory=str(state),
            linux_tool="droiddeck-direct", owned=[app]), "GE-Proton11-7-a64")
        self.assertEqual(self.mapping()[app], "GE-Proton11-7-a64")
        tokens = COMPAT["tokenize"](config.read_text())
        mapping = COMPAT["mapping_block"](tokens)
        COMPAT["set_mapping"](tokens, mapping, app, chosen)
        config.write_text(COMPAT["serialize"](tokens))
        COMPAT["register_default"](
            str(config), apps=[app], protect={chosen: "proton-cachyos-a64"},
            default="GE-Proton11-7-a64", directory=str(state),
            linux_tool="droiddeck-direct", owned=[app])
        self.assertEqual(self.mapping()[app], chosen)


if __name__ == "__main__":
    unittest.main()
