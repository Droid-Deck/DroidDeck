import contextlib
import io
import json
import runpy
import sys
import tempfile
import unittest
from pathlib import Path

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
MSI = runpy.run_path(str(BIN / "droiddeck-msi-install"))
COMPONENTS = runpy.run_path(str(BIN / "droiddeck-wincomponents"))


class FakePackage:

    def __init__(self, tables, summary=None):
        self.path = "fake.msi"
        self.tables = tables
        self.table_names = set(tables)
        self.summary = summary or {"template": "Intel;1033"}

    def table(self, name):
        return self.tables.get(name, [])

    def stream(self, name, target):
        raise AssertionError("no cabinets in a fake package")


def rows(columns, *values):
    names = columns.split()
    return [dict(zip(names, value)) for value in values]


def installer(tables, out="/tmp/unused", summary=None, native=()):
    return MSI["Installer"]("fake.msi", out, FakePackage(tables, summary), native=native)


class ChoosePackagesTest(unittest.TestCase):

    def choose(self, platforms):
        class Stub:
            def __init__(self, path):
                self.summary = {"template": platforms[Path(path).name] + ";1033"}

        root = Path(tempfile.mkdtemp())
        found = []
        for name in platforms:
            (root / name).write_bytes(b"")
            found.append(root / name)
        choose = MSI["choose_packages"]
        previous = choose.__globals__["Package"]
        choose.__globals__["Package"] = Stub
        try:
            return [entry.name for entry in choose(found, root)]
        finally:
            choose.__globals__["Package"] = previous

    def test_arm_packages_are_dropped_beside_native_ones(self):
        self.assertEqual(self.choose({"a.msi": "x64", "b.msi": "Arm64", "c.msi": "Intel"}), ["a.msi", "c.msi"])

    def test_an_all_arm64_bundle_is_kept(self):
        self.assertEqual(self.choose({"min.msi": "Arm64", "extra.msi": "Arm64"}), ["min.msi", "extra.msi"])


class InstallWrapperTest(unittest.TestCase):

    def wrap(self, count):
        wrap = MSI["install_wrapper"]
        names = wrap.__globals__
        saved = {key: names[key] for key in ("unpack_installer", "packages_in", "choose_packages", "Installer")}

        class Empty:
            def __init__(self, *args, **kwargs):
                pass

            def install(self):
                raise MSI["MsiError"]("the package installs nothing here")

        names["unpack_installer"] = lambda path, dest: "bundle"
        names["packages_in"] = lambda dest: []
        names["choose_packages"] = lambda found, root: [Path("p%d.msi" % index) for index in range(count)]
        names["Installer"] = Empty
        root = Path(tempfile.mkdtemp())
        try:
            return wrap(root / "setup.exe", root / "out")
        finally:
            names.update(saved)

    def test_a_bundle_whose_packages_all_install_nothing_is_rejected(self):
        with self.assertRaises(MSI["MsiError"]):
            self.wrap(2)

    def test_native_dlls_reach_every_package_and_the_command_line(self):
        wrap = MSI["install_wrapper"]
        names = wrap.__globals__
        saved = {key: names[key] for key in ("unpack_installer", "packages_in", "choose_packages", "Installer", "kind_of")}
        given = []

        class Recorder:
            def __init__(self, msi, out, package=None, span=None, native=()):
                given.append(list(native))

            def install(self):
                return {"product": "p", "version": "1", "counts": {"files": 1}, "notes": []}

        names["unpack_installer"] = lambda path, dest: "archive"
        names["packages_in"] = lambda dest: []
        names["choose_packages"] = lambda found, root: [Path("a.msi"), Path("b.msi")]
        names["Installer"] = Recorder
        names["kind_of"] = lambda path: "exe"
        root = Path(tempfile.mkdtemp())
        argv = sys.argv
        try:
            sys.argv = ["droiddeck-msi-install", "--native", "mscoree,msxml3", str(root / "setup.exe"), str(root / "out")]
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(MSI["main"](), 0)
            sys.argv = ["droiddeck-msi-install", str(root / "setup.exe"), str(root / "out")]
            with contextlib.redirect_stdout(io.StringIO()):
                self.assertEqual(MSI["main"](), 0)
        finally:
            sys.argv = argv
            names.update(saved)
        self.assertEqual(given, [["mscoree", "msxml3"], ["mscoree", "msxml3"], [], []])


class ToolsTest(unittest.TestCase):
    def test_the_tools_find_their_own_libraries(self):
        paths = MSI["tool_env"]()["LD_LIBRARY_PATH"].split(":")
        self.assertEqual(paths[0], str(MSI["TOOLS"]))


class ConditionsTest(unittest.TestCase):
    def evaluate(self, text, props=None, default="default"):
        return MSI["Conditions"](props or {"VersionNT": "603", "VersionNT64": "603"}).evaluate(text, default)

    def test_windows_10_64_bit_passes_the_usual_checks(self):
        self.assertTrue(self.evaluate("(VersionNT > 501) OR (VersionNT = 501 AND ServicePackLevel >= 2)"))
        self.assertTrue(self.evaluate("VersionNT64"))
        self.assertTrue(self.evaluate("VersionNT AND (VersionNT >= 500)"))
        self.assertFalse(self.evaluate("(VersionNT < 501) or Version9X"))
        self.assertFalse(self.evaluate("(VersionNT < 600) or Version9X"))

    def test_unset_properties_are_false_and_not_inverts(self):
        self.assertFalse(self.evaluate("NEWERVERSIONDETECTED"))
        self.assertTrue(self.evaluate("NOT Installed"))
        self.assertFalse(self.evaluate("Installed AND NOT REINSTALL"))

    def test_strings_and_case_folding(self):
        props = {"A": "Hello"}
        self.assertTrue(self.evaluate('A = "Hello"', props))
        self.assertFalse(self.evaluate('A = "hello"', props))
        self.assertTrue(self.evaluate('A ~= "hello"', props))
        self.assertTrue(self.evaluate('A >< "ell"', props))

    def test_component_and_feature_states(self):
        conditions = MSI["Conditions"]({}, lambda f: 3 if f == "Main" else None, lambda c: 3 if c == "Dll" else None)
        self.assertTrue(conditions.evaluate("&Main = 3"))
        self.assertTrue(conditions.evaluate("$Dll = 3"))
        self.assertFalse(conditions.evaluate("$Other = 3"))

    def test_nonsense_gives_the_default(self):
        self.assertEqual(self.evaluate("(VersionNT >"), "default")


class LayoutTest(unittest.TestCase):
    def test_folders_resolve_as_on_64_bit_windows(self):
        inst = installer({
            "Directory": rows("Directory Directory_Parent DefaultDir",
                              ("TARGETDIR", "", "SourceDir"),
                              ("ProgramFilesFolder", "TARGETDIR", "PFiles"),
                              ("INSTALLDIR", "ProgramFilesFolder", "xendvbfk|Microsoft XNA"),
                              ("Same", "INSTALLDIR", "."),
                              ("SystemFolder", "TARGETDIR", "SysFldr"),
                              ("TempFolder", "TARGETDIR", "TmpFldr"),
                              ("Temp2", "TempFolder", "x")),
        })
        self.assertEqual(inst.directory("INSTALLDIR"), "drive_c/Program Files (x86)/Microsoft XNA")
        self.assertEqual(inst.directory("Same"), "drive_c/Program Files (x86)/Microsoft XNA")
        self.assertEqual(inst.directory("SystemFolder"), "drive_c/windows/syswow64")
        self.assertIsNone(inst.directory("Temp2"))

    def test_a_folder_set_by_a_custom_action_wins(self):
        inst = installer({
            "Directory": rows("Directory Directory_Parent DefaultDir",
                              ("TARGETDIR", "", "SourceDir"),
                              ("WinVC", "TARGETDIR", "Win"),
                              ("SysVC", "WinVC", "System")),
            "CustomAction": rows("Action Type Source Target",
                                 ("SetSys", "51", "SysVC", "[SystemFolder]"),
                                 ("RunIt", "3154", "File", "/silent")),
            "InstallExecuteSequence": rows("Action Condition Sequence", ("SetSys", "", "2"), ("RunIt", "NOT Installed", "6000")),
        })
        inst.run_set_actions()
        self.assertEqual(inst.directory("SysVC"), "drive_c/windows/syswow64")
        self.assertIn("RunIt", inst.notes[0])

    def test_conditions_pick_components_and_features(self):
        inst = installer({
            "Feature": rows("Feature Feature_Parent Level", ("Main", "", "1"), ("X64", "", "0"), ("Off", "", "0")),
            "Condition": rows("Feature_ Level Condition", ("X64", "1", "VersionNT64")),
            "Component": rows("Component Directory_ Attributes Condition",
                              ("Up", "TARGETDIR", "0", "(VersionNT >= 600)"),
                              ("Down", "TARGETDIR", "0", "(VersionNT < 600) or Version9X"),
                              ("Wide", "TARGETDIR", "256", ""),
                              ("Never", "TARGETDIR", "0", "")),
            "FeatureComponents": rows("Feature_ Component_", ("Main", "Up"), ("Main", "Down"), ("X64", "Wide"), ("Off", "Never")),
        })
        inst.select()
        self.assertEqual(inst.included_components, {"Up", "Wide"})

    def runtime_package(self, native, out="/tmp/unused"):
        return installer({
            "Feature": rows("Feature Feature_Parent Level", ("Core", "", "1"), ("Off", "", "0")),
            "Component": rows("Component Directory_ Attributes Condition",
                              ("Shim", "TARGETDIR", "256", ""),
                              ("Loader", "TARGETDIR", "264", "VersionNT < 600"),
                              ("LoaderOff", "TARGETDIR", "264", "VersionNT < 600"),
                              ("Strings", "TARGETDIR", "280", "VersionNT < 600"),
                              ("Legacy", "TARGETDIR", "256", "(VersionNT < 600) AND Version9X"),
                              ("Ancient", "TARGETDIR", "256", "VersionNT < 500")),
            "FeatureComponents": rows("Feature_ Component_", ("Core", "Shim"), ("Core", "Loader"), ("Off", "LoaderOff"),
                                      ("Core", "Strings"), ("Core", "Legacy"), ("Core", "Ancient")),
            "File": rows("File Component_ FileName",
                         ("shim", "Shim", "mscoreei.dll"),
                         ("loader", "Loader", "mscoree.dll"),
                         ("loaderoff", "LoaderOff", "mscoree.dll"),
                         ("strings", "Strings", "mscorees.dll"),
                         ("legacy", "Legacy", "mscoree.dll"),
                         ("ancient", "Ancient", "abcd|mscoree.dll")),
        }, out=out, summary={"template": "x64;1033"}, native=native)

    def install_runtime(self, native, cabinet):
        with tempfile.TemporaryDirectory() as tmp:
            unpacked = {}
            for key in cabinet:
                unpacked[key] = Path(tmp) / "cab" / key
                unpacked[key].parent.mkdir(exist_ok=True)
                unpacked[key].write_bytes(b"MZ")
            out = Path(tmp) / "out"
            inst = self.runtime_package(native, out=str(out))
            inst.select()
            inst.install_files(unpacked)
            placed = sorted(str(path.relative_to(out)) for path in out.rglob("*") if path.is_file())
            return inst, placed

    def test_a_native_only_dll_that_windows_ships_from_vista_on_is_placed(self):
        inst, placed = self.install_runtime(["MSCOREE.dll"], ["shim", "loader"])
        self.assertEqual(inst.included_components, {"Shim", "Loader"})
        self.assertEqual(placed, ["drive_c/mscoree.dll", "drive_c/mscoreei.dll"])
        self.assertEqual(inst.notes, ["placed for an older Windows, which did not ship them: mscoree.dll"])

    def test_a_native_dll_missing_from_the_cabinets_is_not_reported_as_placed(self):
        inst, placed = self.install_runtime(["mscoree"], ["shim"])
        self.assertEqual(inst.included_components, {"Shim", "Loader"})
        self.assertEqual(placed, ["drive_c/mscoreei.dll"])
        self.assertEqual(inst.notes, ["1 file(s) were not in the package's cabinets"])

    def test_version_gated_files_stay_out_unless_asked_for_native(self):
        for native in ((), ["mscorees.dll_other"], ["vcruntime140"]):
            inst = self.runtime_package(native)
            inst.select()
            self.assertEqual(inst.included_components, {"Shim"})
            self.assertEqual(inst.notes, [])

    def architecture_package(self, platform, key="SYSTEM\\CurrentControlSet\\Control\\Session Manager\\Environment", name="PROCESSOR_ARCHITECTURE"):
        return installer({
            "Feature": rows("Feature Feature_Parent Level", ("Main", "", "1")),
            "AppSearch": rows("Property Signature_", ("ARM64CHECK", "arch"), ("OTHER", "unrelated")),
            "RegLocator": rows("Signature_ Root Key Name Type",
                               ("arch", "2", key, name, "2"),
                               ("unrelated", "2", "SOFTWARE\\Vendor", "Path", "2")),
            "Component": rows("Component Directory_ Attributes Condition",
                              ("Native", "TARGETDIR", "256", 'ARM64CHECK = "ARM64"'),
                              ("Always", "TARGETDIR", "256", "")),
            "FeatureComponents": rows("Feature_ Component_", ("Main", "Native"), ("Main", "Always")),
        }, summary={"template": "%s;1033" % platform})

    def test_the_architecture_lookup_enables_arm64_components_in_an_arm64_package(self):
        inst = self.architecture_package("Arm64")
        inst.run_app_search()
        inst.select()
        self.assertEqual(inst.included_components, {"Native", "Always"})
        self.assertNotIn("OTHER", inst.props)

    def test_the_architecture_lookup_ignores_registry_name_case(self):
        inst = self.architecture_package("Arm64", "System\\CurrentControlSet\\Control\\Session Manager\\Environment\\", "Processor_Architecture")
        inst.run_app_search()
        inst.select()
        self.assertEqual(inst.props["ARM64CHECK"], "ARM64")
        self.assertEqual(inst.included_components, {"Native", "Always"})

    def test_the_architecture_lookup_leaves_other_packages_alone(self):
        inst = self.architecture_package("x64")
        inst.run_app_search()
        inst.select()
        self.assertEqual(inst.included_components, {"Always"})

    def test_a_duplicate_onto_the_file_itself_is_skipped(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "cab" / "dotnet.exe"
            src.parent.mkdir()
            src.write_bytes(b"MZ")
            out = Path(tmp) / "out"
            inst = installer({
                "Directory": rows("Directory Directory_Parent DefaultDir",
                                  ("TARGETDIR", "", "SourceDir"),
                                  ("ProgramFilesFolder", "TARGETDIR", "PFiles"),
                                  ("DOTNETHOME", "ProgramFilesFolder", "dotnet"),
                                  ("DOTNETHOME_X86", "ProgramFilesFolder", "dotnet")),
                "Component": rows("Component Directory_ Attributes Condition KeyPath",
                                  ("Host", "DOTNETHOME", "0", "", "DotnetExe")),
                "Feature": rows("Feature Feature_Parent Level", ("Main", "", "1")),
                "FeatureComponents": rows("Feature_ Component_", ("Main", "Host")),
                "File": rows("File Component_ FileName", ("DotnetExe", "Host", "dotnet.exe")),
                "DuplicateFile": rows("FileKey Component_ File_ DestName DestFolder",
                                      ("Dup", "Host", "DotnetExe", "", "DOTNETHOME_X86")),
            }, out=str(out))
            inst.select()
            inst.install_files({"DotnetExe": src})
            placed = out / "drive_c/Program Files (x86)/dotnet/dotnet.exe"
            self.assertEqual(placed.read_bytes(), b"MZ")
            self.assertEqual(inst.counts["files"], 1)

    def test_global_assembly_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            dll = Path(tmp) / "a.dll"
            dll.write_bytes(b"MZ....BSJB" + b"\0" * 8 + (12).to_bytes(4, "little") + b"v4.0.30319\0\0")
            inst = installer({})
            folder = inst.gac_folder({"name": "Microsoft.Xna.Framework", "version": "4.0.0.00000", "culture": "neutral",
                                      "publickeytoken": "842CF8BE1DE50553", "processorarchitecture": "x86"}, dll)
            self.assertEqual(folder, "drive_c/windows/Microsoft.NET/assembly/GAC_32/Microsoft.Xna.Framework/v4.0_4.0.0.0__842cf8be1de50553")
            dll.write_bytes(b"MZ....BSJB" + b"\0" * 8 + (12).to_bytes(4, "little") + b"v2.0.50727\0\0")
            folder = inst.gac_folder({"name": "Old", "version": "1.0.0.0", "publickeytoken": "AB", "processorarchitecture": "MSIL"}, dll)
            self.assertEqual(folder, "drive_c/windows/assembly/GAC_MSIL/Old/1.0.0.0__ab")

    def test_side_by_side_names_follow_wines_winsxs(self):
        names = MSI["Installer"].sxs_names
        ident = {"name": "Microsoft.VC80.CRT", "publickeytoken": "1fc8b3b9a1e18e3b", "version": "8.0.50727.762",
                 "processorarchitecture": "x86", "type": "win32"}
        self.assertEqual(names(ident), ("assembly", "x86_microsoft.vc80.crt_1fc8b3b9a1e18e3b_8.0.50727.762_none_deadbeef", "8.0.50727.762"))
        policy = dict(ident, name="policy.8.0.Microsoft.VC80.CRT", type="win32-policy")
        self.assertEqual(names(policy)[1], "drive_c/windows/winsxs/policies/x86_microsoft.vc80.crt_1fc8b3b9a1e18e3b_none_deadbeef")

    def test_registry_values_go_to_the_32_bit_view_for_32_bit_components(self):
        inst = installer({
            "Directory": rows("Directory Directory_Parent DefaultDir", ("TARGETDIR", "", "SourceDir"),
                              ("CommonV2Dir", "TARGETDIR", "XNA")),
            "Component": rows("Component Directory_ Attributes Condition", ("C32", "TARGETDIR", "0", ""),
                              ("C64", "TARGETDIR", "256", "")),
            "Registry": rows("Registry Root Key Name Value Component_",
                             ("r1", "2", "Software\\Microsoft\\XNA\\Framework\\v4.0", "Installed", "#1", "C32"),
                             ("r2", "2", "Software\\Microsoft\\XNA\\Framework\\v4.0", "NativeLibraryPath", "[CommonV2Dir]", "C32"),
                             ("r3", "0", "CLSID\\{X}\\InprocServer32", "", "a[~]b", "C32"),
                             ("r4", "2", "SOFTWARE\\AGEIA", "Bin", "#x0A0b", "C64"),
                             ("r5", "2", "Software\\Keys", "+", "", "C64")),
            "Environment": rows("Environment Name Value Component_", ("e", "=-*PATH", "[CommonV2Dir];[~]", "C32")),
        })
        inst.select()
        inst.install_registry()
        got = {(v["key"], v["name"]): (v["type"], v["data"]) for v in inst.registry}
        self.assertEqual(got[("Software\\Wow6432Node\\Microsoft\\XNA\\Framework\\v4.0", "Installed")], ("dword", 1))
        self.assertEqual(got[("Software\\Wow6432Node\\Microsoft\\XNA\\Framework\\v4.0", "NativeLibraryPath")], ("sz", "C:\\XNA\\"))
        self.assertEqual(got[("Software\\Wow6432Node\\Classes\\CLSID\\{X}\\InprocServer32", "")], ("multi_sz", ["a", "b"]))
        self.assertEqual(got[("SOFTWARE\\AGEIA", "Bin")], ("binary", "0a0b"))
        self.assertEqual(got[("Software\\Keys", None)], ("key", None))
        env = [v for v in inst.registry if v["name"] == "PATH"][0]
        self.assertEqual((env["key"], env["type"], env["data"]),
                         ("System\\CurrentControlSet\\Control\\Session Manager\\Environment", "prepend", "C:\\XNA\\"))


SYSTEM_REG = '''WINE REGISTRY Version 2
;; All keys relative to REGISTRY\\\\Machine

#arch=win64

[Software\\\\Classes\\\\Wow6432Node\\\\CLSID] 1791145014
#time=1dd543d4c84d0a2

[Software\\\\Wow6432Node\\\\Classes] 1791145014
#time=1dd543d4c84d0a2
#link
"SymbolicLinkValue"=hex(6):5c,00,52,00,65,00,67,00,69,00,73,00,74,00,72,00,79,00,\\
  5c,00,4d,00,61,00,63,00,68,00,69,00,6e,00,65,00,5c,00,53,00,6f,00,66,00,74,00,\\
  77,00,61,00,72,00,65,00,5c,00,43,00,6c,00,61,00,73,00,73,00,65,00,73,00,5c,00,\\
  57,00,6f,00,77,00,36,00,34,00,33,00,32,00,4e,00,6f,00,64,00,65,00

[Software\\\\Wow6432Node\\\\Old] 1791145014
#time=1dd543d4c84d0a2
"Kept"="mine"
"Version"="1.0"

[System\\\\ControlSet001\\\\Control\\\\Session Manager\\\\Environment] 1791169864
#time=1dd547728528ad2
"PATH"=str(2):"%SystemRoot%\\\\system32;%SystemRoot%"

[System\\\\CurrentControlSet] 1791145014
#time=1dd543d4c84d0a2
#link
"SymbolicLinkValue"=hex(6):5c,00,52,00,65,00,67,00,69,00,73,00,74,00,72,00,79,00,\\
  5c,00,4d,00,61,00,63,00,68,00,69,00,6e,00,65,00,5c,00,53,00,79,00,73,00,74,00,\\
  65,00,6d,00,5c,00,43,00,6f,00,6e,00,74,00,72,00,6f,00,6c,00,53,00,65,00,74,00,\\
  30,00,30,00,31,00
'''


class RegistryApplyTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.store = root / "store"
        self.compat = root / "compatdata/42"
        self.pfx = self.compat / "pfx"
        self.selection = root / "sel.json"
        folder = self.store / "xna40"
        (folder / "drive_c/Program Files (x86)/Microsoft XNA").mkdir(parents=True)
        (folder / "drive_c/Program Files (x86)/Microsoft XNA/xna.dll").write_bytes(b"xna")
        (folder / "component.json").write_text(json.dumps({"id": "xna40", "overrides": []}))
        (folder / "registry.json").write_text(json.dumps({"version": 1, "values": [
            {"hive": "HKLM", "key": "Software\\Wow6432Node\\Old", "name": "Version", "type": "sz", "data": "4.0"},
            {"hive": "HKLM", "key": "Software\\Wow6432Node\\Classes\\CLSID\\{X}", "name": "", "type": "sz", "data": "Thing"},
            {"hive": "HKLM", "key": "Software\\Wow6432Node\\New", "name": "Installed", "type": "dword", "data": 1},
            {"hive": "HKLM", "key": "System\\CurrentControlSet\\Control\\Session Manager\\Environment", "name": "PATH",
             "type": "prepend", "data": "C:\\PhysX", "separator": ";"},
            {"hive": "HKCU", "key": "Software\\Game", "name": "Opt", "type": "dword", "data": 2},
        ]}))

    def tearDown(self):
        self.tmp.cleanup()

    def make_prefix(self):
        (self.pfx / "drive_c/program files (x86)").mkdir(parents=True)
        (self.pfx / "system.reg").write_text(SYSTEM_REG)
        (self.pfx / "user.reg").write_text("WINE REGISTRY Version 2\n;; All keys relative to REGISTRY\\\\User\\\\S-1-5-21\n\n#arch=win64\n")

    def apply(self, *ids):
        self.selection.write_text(json.dumps({"version": 1, "games": {"42": list(ids)}}))
        return COMPONENTS["apply"](self.compat, "42", self.selection, self.store)

    def test_values_follow_wines_links_and_come_out_again(self):
        self.make_prefix()
        self.apply("xna40")
        text = (self.pfx / "system.reg").read_text()
        self.assertIn('"Version"="4.0"', text)
        self.assertIn('"Kept"="mine"', text)
        self.assertIn('[Software\\\\Classes\\\\Wow6432Node\\\\CLSID\\\\{X}]', text)
        self.assertNotIn('[Software\\\\Wow6432Node\\\\Classes\\\\CLSID', text)
        self.assertIn('"PATH"=str(2):"C:\\\\PhysX;%SystemRoot%\\\\system32;%SystemRoot%"', text)
        self.assertNotIn("[System\\\\CurrentControlSet\\\\", text)
        self.assertIn('"Opt"=dword:00000002', (self.pfx / "user.reg").read_text())
        self.assertTrue((self.pfx / "drive_c/program files (x86)/Microsoft XNA/xna.dll").is_file())
        self.assertFalse((self.pfx / "drive_c/Program Files (x86)").exists())

        before = (self.pfx / "system.reg").read_text()
        _, notes = self.apply("xna40")
        self.assertEqual((self.pfx / "system.reg").read_text(), before)
        self.assertEqual(notes, [])

        self.apply()
        text = (self.pfx / "system.reg").read_text()
        self.assertIn('"Version"="1.0"', text)
        self.assertNotIn('"Installed"=dword:00000001', text)
        self.assertNotIn("Thing", text)
        self.assertIn('"PATH"=str(2):"%SystemRoot%\\\\system32;%SystemRoot%"', text)
        self.assertNotIn('"Opt"', (self.pfx / "user.reg").read_text())
        self.assertFalse((self.pfx / "drive_c/program files (x86)/Microsoft XNA/xna.dll").exists())

    def test_turning_off_keeps_what_others_added_to_path_since(self):
        self.make_prefix()
        self.apply("xna40")
        reg = self.pfx / "system.reg"
        reg.write_text(reg.read_text().replace("C:\\\\PhysX;", "C:\\\\PhysX;C:\\\\Other;"))
        self.apply()
        self.assertIn('"PATH"=str(2):"C:\\\\Other;%SystemRoot%\\\\system32;%SystemRoot%"', reg.read_text())

    def test_values_wait_for_a_prefix_proton_has_not_made(self):
        _, notes = self.apply("xna40")
        self.assertTrue(any("wait for the prefix" in note for note in notes))
        self.assertFalse((self.pfx / "system.reg").exists())
        self.make_prefix()
        self.apply("xna40")
        self.assertIn('"Version"="4.0"', (self.pfx / "system.reg").read_text())

    def test_registry_lines_round_trip(self):
        line = COMPONENTS["reg_value_line"]('we"ird\\', "sz", 'a"b\\c\u00e9')
        self.assertEqual(line, '"we\\"ird\\\\"="a\\"b\\\\c\\x00e9"')
        self.assertEqual(COMPONENTS["reg_string"](line), 'a"b\\c\u00e9')
        self.assertEqual(COMPONENTS["reg_value_line"]("m", "multi_sz", ["a", "b"]), '"m"=str(7):"a\\0b\\0"')
        self.assertEqual(COMPONENTS["reg_value_line"]("", "binary", "0a0b"), "@=hex:0a,0b")


if __name__ == "__main__":
    unittest.main()
