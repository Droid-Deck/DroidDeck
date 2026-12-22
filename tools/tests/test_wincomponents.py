import json
import os
import runpy
import shutil
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
MODULE = runpy.run_path(str(BIN / "droiddeck-wincomponents"))
GAME_ENV = runpy.run_path(str(BIN / "droiddeck-game-env"))


class WinComponentsTest(unittest.TestCase):
    NET4_CONFIG = ('<configuration><startup><supportedRuntime version="v4.0"/><supportedRuntime version="v2.0.50727"/></startup><runtime>'
                   '<assemblyBinding xmlns="urn:schemas-microsoft-com:asm.v1"><probing privatePath="bin"/></assemblyBinding>'
                   '</runtime></configuration>')

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.store = root / "store"
        self.compat = root / "compatdata/2571976725"
        self.selection = root / "wincomponents.json"
        self.pfx = self.compat / "pfx/drive_c/windows"
        self.mono_proton = root / "mono-proton"

    def tearDown(self):
        self.tmp.cleanup()

    def component(self, cid, overrides, files):
        folder = self.store / cid
        folder.mkdir(parents=True, exist_ok=True)
        for rel, data in files.items():
            path = folder / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
        (folder / "component.json").write_text(json.dumps({"id": cid, "overrides": overrides}))

    def pick(self, *ids):
        self.selection.write_text(json.dumps({"version": 1, "games": {"2571976725": list(ids)}}))

    def mono(self, *names, home="files/share/wine/mono/wine-mono"):
        for name in names:
            (self.mono_proton / home / "lib/mono/gac" / name / "4.0.0.0__b77a5c561934e089").mkdir(parents=True)

    def apply(self, proton=None, env=None):
        return MODULE["apply"](self.compat, "2571976725", self.selection, self.store, proton=proton or self.mono_proton / "proton", env=env)

    def proton(self, arm=True):
        root = Path(self.tmp.name) / ("arm-proton" if arm else "x64-proton")
        (root / "files/lib/wine" / ("aarch64-unix" if arm else "x86_64-unix")).mkdir(parents=True)
        builtins = root / "files/lib/wine/aarch64-windows"
        builtins.mkdir(parents=True)
        (builtins / "wineboot.exe").write_bytes(self.program_image(0xAA64, ["ucrtbase.dll"]))
        (builtins / "steam.exe").write_bytes(self.program_image(0x8664, ["vulkan-1.dll"]))
        (builtins / "d3dx9_43.dll").write_bytes(self.program_image(0xAA64, ["d3dcompiler_43.dll"]))
        return root / "proton"

    def program_image(self, machine, imports):
        image = bytearray(0x400)
        image[:2] = b"MZ"
        image[60:64] = (64).to_bytes(4, "little")
        image[64:68] = b"PE\0\0"
        image[68:70] = machine.to_bytes(2, "little")
        image[70:72] = (1).to_bytes(2, "little")
        image[84:86] = (240).to_bytes(2, "little")
        image[88:90] = (0x20B).to_bytes(2, "little")
        image[196:200] = (16).to_bytes(4, "little")
        image[208:212] = (0x1000).to_bytes(4, "little")
        image[212:216] = (20 * (len(imports) + 1)).to_bytes(4, "little")
        section = 88 + 240
        image[section + 8:section + 12] = (0x200).to_bytes(4, "little")
        image[section + 12:section + 16] = (0x1000).to_bytes(4, "little")
        image[section + 16:section + 20] = (0x200).to_bytes(4, "little")
        image[section + 20:section + 24] = (0x200).to_bytes(4, "little")
        name = 20 * (len(imports) + 1)
        for index, dll in enumerate(imports):
            image[0x200 + index * 20 + 12:0x200 + index * 20 + 16] = (0x1000 + name).to_bytes(4, "little")
            image[0x200 + name:0x200 + name + len(dll)] = dll.encode()
            name += len(dll) + 1
        return bytes(image)

    def pe_image(self, machine):
        head = bytearray(64)
        head[:2] = b"MZ"
        head[60:64] = (64).to_bytes(4, "little")
        return bytes(head) + b"PE\0\0" + machine.to_bytes(2, "little") + b"\0" * 32

    def arm64ec_pe_image(self):
        image = bytearray(0x400)
        image[:2] = b"MZ"
        image[60:64] = (64).to_bytes(4, "little")
        image[64:68] = b"PE\0\0"
        coff = 68
        image[coff:coff + 2] = (0x8664).to_bytes(2, "little")
        image[coff + 2:coff + 4] = (1).to_bytes(2, "little")
        image[coff + 16:coff + 18] = (240).to_bytes(2, "little")
        optional = coff + 20
        image[optional:optional + 2] = (0x20B).to_bytes(2, "little")
        image[optional + 108:optional + 112] = (16).to_bytes(4, "little")
        directory = optional + 112 + 10 * 8
        image[directory:directory + 4] = (0x1000).to_bytes(4, "little")
        image[directory + 4:directory + 8] = (0xD0).to_bytes(4, "little")
        section = optional + 240
        image[section + 8:section + 12] = (0x200).to_bytes(4, "little")
        image[section + 12:section + 16] = (0x1000).to_bytes(4, "little")
        image[section + 16:section + 20] = (0x200).to_bytes(4, "little")
        image[section + 20:section + 24] = (0x200).to_bytes(4, "little")
        image[0x200:0x204] = (0xD0).to_bytes(4, "little")
        image[0x2C8:0x2D0] = (0x10000000).to_bytes(8, "little")
        return bytes(image)

    def test_foreign_component_dll_is_skipped_and_override_dropped(self):
        proton = self.proton()
        self.component("vc", ["ucrtbase"], {"system32/ucrtbase.dll": self.pe_image(0x8664)})
        self.pick("vc")
        names, _ = self.apply(proton)
        self.assertEqual(names, [])
        self.assertFalse((self.pfx / "system32/ucrtbase.dll").exists())
        names, notes = self.apply(proton)
        self.assertEqual(names, [])
        self.assertEqual(notes, [])

    def test_component_final_arm64ec_dll_is_placed_and_keeps_its_override(self):
        proton = self.proton()
        self.component("vc", ["ucrtbase"], {"system32/ucrtbase.dll": self.arm64ec_pe_image()})
        self.pick("vc")
        names, _ = self.apply(proton)
        self.assertEqual(names, ["ucrtbase"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/ucrtbase.dll"), 0x8664)

    def test_x64_dlls_proton_programs_do_not_import_are_placed_in_arm64_system32(self):
        proton = self.proton()
        names = ["concrt140", "d3dcompiler_43", "msvcp140", "vcruntime140_1", "vulkan-1"]
        self.component("vc", names, {"system32/%s.dll" % name: self.pe_image(0x8664) for name in names})
        self.pick("vc")
        placed, _ = self.apply(proton)
        self.assertEqual(placed, names)
        for name in names:
            self.assertEqual(MODULE["pe_machine"](self.pfx / ("system32/%s.dll" % name)), 0x8664)

    def test_x64_d3dx9_and_its_compiler_stay_placed_on_every_launch(self):
        proton = self.proton()
        self.component("d3dx9", ["d3dx9_43"], {"system32/d3dx9_43.dll": self.pe_image(0x8664)})
        self.component("d3dcompiler", ["d3dcompiler_43"], {"system32/d3dcompiler_43.dll": self.pe_image(0x8664)})
        self.pick("d3dx9", "d3dcompiler")
        for _ in range(2):
            placed, _ = self.apply(proton)
            self.assertEqual(placed, ["d3dx9_43", "d3dcompiler_43"])
            self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/d3dx9_43.dll"), 0x8664)
            self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/d3dcompiler_43.dll"), 0x8664)

    def test_x64_compiler_alone_is_placed_although_a_builtin_dll_imports_it(self):
        proton = self.proton()
        self.component("d3dcompiler", ["d3dcompiler_43"], {"system32/d3dcompiler_43.dll": self.pe_image(0x8664)})
        self.pick("d3dcompiler")
        placed, _ = self.apply(proton)
        self.assertEqual(placed, ["d3dcompiler_43"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/d3dcompiler_43.dll"), 0x8664)

    def test_x64_proton_program_imports_do_not_make_a_dll_foreign(self):
        proton = self.proton()
        self.component("vk", ["vulkan-1"], {"system32/vulkan-1.dll": self.pe_image(0x8664)})
        self.pick("vk")
        placed, _ = self.apply(proton)
        self.assertEqual(placed, ["vulkan-1"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/vulkan-1.dll"), 0x8664)

    def test_x64_openal_is_placed_beside_the_x86_copy_in_an_arm64_prefix(self):
        proton = self.proton()
        self.component("openal", ["openal32"], {
            "system32/OpenAL32.dll": self.pe_image(0x8664),
            "syswow64/OpenAL32.dll": self.pe_image(0x14C),
        })
        self.pick("openal")
        for _ in range(2):
            names, _ = self.apply(proton)
            self.assertEqual(names, ["openal32"])
            self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/openal32.dll"), 0x8664)
            self.assertEqual(MODULE["pe_machine"](self.pfx / "syswow64/openal32.dll"), 0x14C)

    def test_partly_installed_x64_visual_cpp_runtime_stays_x64(self):
        proton = self.proton()
        self.pfx.joinpath("system32").mkdir(parents=True)
        self.pfx.joinpath("system32/vcruntime140.dll").write_bytes(self.pe_image(0x8664))
        self.component("vc", ["msvcp140"], {"system32/msvcp140.dll": self.pe_image(0x8664)})
        self.pick("vc")
        placed, _ = self.apply(proton)
        self.assertEqual(placed, ["msvcp140"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/msvcp140.dll"), 0x8664)
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/vcruntime140.dll"), 0x8664)

    def test_deselected_component_restores_the_saved_x64_dll(self):
        proton = self.proton()
        self.pfx.joinpath("system32").mkdir(parents=True)
        self.pfx.joinpath("system32/d3dx9_43.dll").write_bytes(self.pe_image(0x8664))
        self.component("d3dx9", ["d3dx9_43"], {"system32/d3dx9_43.dll": self.program_image(0xAA64, [])})
        self.pick("d3dx9")
        self.apply(proton)
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/d3dx9_43.dll"), 0xAA64)
        self.pick()
        self.apply(proton)
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/d3dx9_43.dll"), 0x8664)

    def test_compatible_copy_keeps_override_when_other_architecture_copy_is_skipped(self):
        proton = self.proton()
        self.component("vc", ["ucrtbase"], {
            "system32/ucrtbase.dll": self.pe_image(0x8664),
            "syswow64/ucrtbase.dll": self.pe_image(0x14C),
        })
        self.pick("vc")
        names, _ = self.apply(proton)
        self.assertEqual(names, ["ucrtbase"])
        self.assertFalse((self.pfx / "system32/ucrtbase.dll").exists())
        self.assertEqual(MODULE["pe_machine"](self.pfx / "syswow64/ucrtbase.dll"), 0x14C)

    def test_existing_foreign_component_dll_is_removed_for_repair(self):
        proton = self.proton()
        self.component("vc", ["ucrtbase"], {"system32/ucrtbase.dll": self.pe_image(0x8664)})
        self.pick("vc")
        self.pfx.joinpath("system32").mkdir(parents=True)
        self.pfx.joinpath("system32/ucrtbase.dll").write_bytes(self.pe_image(0x8664))
        self.compat.joinpath(".droiddeck-wincomponents.json").write_text(json.dumps({
            "files": {"drive_c/windows/system32/ucrtbase.dll": "vc"}, "components": ["vc"]}))
        self.apply(proton)
        self.assertFalse((self.pfx / "system32/ucrtbase.dll").exists())
        self.assertEqual([], GAME_ENV["repair_foreign_system_dlls"](str(self.compat), str(proton)))
        self.assertEqual([], GAME_ENV["repair_foreign_system_dlls"](str(self.compat), str(proton)))

    def test_foreign_component_restore_does_not_override_repair_with_native_override(self):
        proton = self.proton()
        builtin = Path(self.tmp.name) / "arm-proton/files/lib/wine/aarch64-windows/ucrtbase.dll"
        builtin.parent.mkdir(parents=True, exist_ok=True)
        builtin.write_bytes(self.pe_image(0xAA64))
        system32 = self.pfx / "system32"
        system32.mkdir(parents=True)
        dll = system32 / "ucrtbase.dll"
        dll.write_bytes(self.pe_image(0x8664))
        backup = self.compat / ".droiddeck-wincomponents-backup/drive_c/windows/system32/ucrtbase.dll"
        backup.parent.mkdir(parents=True)
        backup.write_bytes(self.pe_image(0x8664))
        self.compat.joinpath(".droiddeck-wincomponents.json").write_text(json.dumps({
            "files": {"drive_c/windows/system32/ucrtbase.dll": "vc"}, "components": ["vc"]}))
        self.compat.joinpath("pfx/user.reg").parent.mkdir(parents=True, exist_ok=True)
        self.compat.joinpath("pfx/user.reg").write_text(
            'WINE REGISTRY Version 2\n\n[Software\\\\Wine\\\\DllOverrides] 1\n"ucrtbase"="native,builtin"\n')
        fixed = GAME_ENV["repair_foreign_system_dlls"](str(self.compat), str(proton))
        self.assertEqual(["system32/ucrtbase.dll (machine 0x8664)"], fixed)
        self.apply(proton)
        self.assertTrue(dll.is_symlink())
        self.assertEqual(0xAA64, MODULE["pe_machine"](dll))

    def test_matching_component_dll_is_placed(self):
        proton = self.proton()
        self.component("vc", ["ucrtbase"], {"system32/ucrtbase.dll": self.pe_image(0xAA64)})
        self.pick("vc")
        names, _ = self.apply(proton)
        self.assertEqual(names, ["ucrtbase"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/ucrtbase.dll"), 0xAA64)

    def test_x64_proton_places_x64_component_dll(self):
        proton = self.proton(arm=False)
        self.component("vc", ["ucrtbase"], {"system32/ucrtbase.dll": self.pe_image(0x8664)})
        self.pick("vc")
        names, _ = self.apply(proton)
        self.assertEqual(names, ["ucrtbase"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/ucrtbase.dll"), 0x8664)

    def test_arm_proton_with_x64_selection_places_x64_component_dll(self):
        proton = self.proton()
        self.component("vc", ["ucrtbase"], {"system32/ucrtbase.dll": self.pe_image(0x8664)})
        self.pick("vc")
        names, _ = self.apply(proton, {"PROTON_USE_ARM64": "0"})
        self.assertEqual(names, ["ucrtbase"])
        self.assertEqual(MODULE["pe_machine"](self.pfx / "system32/ucrtbase.dll"), 0x8664)

    def test_places_files_before_the_prefix_exists_and_returns_overrides(self):
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86", "system32/OpenAL32.dll": b"x64"})
        self.pick("openal")
        names, notes = self.apply()
        self.assertEqual(names, ["openal32"])
        self.assertEqual((self.pfx / "syswow64/openal32.dll").read_bytes(), b"x86")
        self.assertEqual((self.pfx / "system32/openal32.dll").read_bytes(), b"x64")
        self.assertIn("2 file(s) placed", notes[-1])
        self.assertEqual(MODULE["overrides_value"](names + names), "openal32=n,b")

    def test_second_launch_copies_nothing(self):
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
        self.pick("openal")
        self.apply()
        _, notes = self.apply()
        self.assertEqual(notes, [])

    def test_a_file_two_components_ship_is_copied_once_and_the_later_one_wins(self):
        self.pfx.joinpath("system32").mkdir(parents=True)
        (self.pfx / "system32/shared.dll").write_bytes(b"the game's own")
        self.component("dotnet40", [], {"system32/shared.dll": b"older", "system32/only40.dll": b"40"})
        self.component("dotnet48", [], {"system32/shared.dll": b"newer one", "system32/only48.dll": b"48"})
        self.pick("dotnet40", "dotnet48")
        self.assertIn("3 file(s) placed", " ".join(self.apply()[1]))
        self.assertEqual((self.pfx / "system32/shared.dll").read_bytes(), b"newer one")
        before = (self.pfx / "system32/shared.dll").stat().st_ino
        self.assertNotIn("placed", " ".join(self.apply()[1]))
        self.assertEqual((self.pfx / "system32/shared.dll").stat().st_ino, before)
        self.pick("dotnet40")
        self.apply()
        self.assertEqual((self.pfx / "system32/shared.dll").read_bytes(), b"older")
        self.pick()
        self.apply()
        self.assertEqual((self.pfx / "system32/shared.dll").read_bytes(), b"the game's own")

    def test_a_file_two_components_spell_differently_is_one_file(self):
        folder = self.pfx / "Microsoft.NET"
        folder.mkdir(parents=True)
        (folder / "System.Configuration.dll").write_bytes(b"the game's own")
        self.component("dotnet40", [], {"drive_c/windows/Microsoft.NET/System.configuration.dll": b"older"})
        self.component("dotnet48", [], {"drive_c/windows/Microsoft.NET/System.Configuration.dll": b"newer one"})
        for picks, data in ((("dotnet40", "dotnet48"), b"newer one"), (("dotnet40",), b"older"),
                            (("dotnet40", "dotnet48"), b"newer one"), (("dotnet48",), b"newer one"), ((), b"the game's own")):
            with self.subTest(picks=picks):
                self.pick(*picks)
                self.apply()
                self.assertEqual([(f.name, f.read_bytes()) for f in folder.iterdir()], [("System.Configuration.dll", data)])
                self.assertNotIn("placed", " ".join(self.apply()[1]))

    def test_a_file_recorded_under_two_spellings_survives_removing_one_component(self):
        folder = self.pfx / "Microsoft.NET"
        folder.mkdir(parents=True)
        (folder / "System.configuration.dll").write_bytes(b"newer one")
        self.component("dotnet40", [], {"drive_c/windows/Microsoft.NET/System.configuration.dll": b"older"})
        self.component("dotnet48", [], {"drive_c/windows/Microsoft.NET/System.Configuration.dll": b"newer one"})
        MODULE["save_state"](self.compat, {"files": {
            "drive_c/windows/Microsoft.NET/System.configuration.dll": "dotnet40",
            "drive_c/windows/Microsoft.NET/System.Configuration.dll": "dotnet48"}, "components": ["dotnet40", "dotnet48"]})
        self.pick("dotnet40")
        self.apply()
        self.assertEqual([(f.name, f.read_bytes()) for f in folder.iterdir()], [("System.configuration.dll", b"older")])

    def shared(self, own, older="drive_c/windows/Net/Shared.dll", newer="drive_c/windows/Net/Shared.dll"):
        folder = self.pfx / "Net"
        folder.mkdir(parents=True)
        self.component("dotnet40", [], {older: b"older"})
        self.component("dotnet48", [], {newer: b"newer one"})
        for cid, rel in (("dotnet40", older), ("dotnet48", newer)):
            os.utime(self.store / cid / rel, (1000, 1000))
        (folder / "Shared.dll").write_bytes(own)
        os.utime(folder / "Shared.dll", (1000, 1000))
        return folder

    def fresh(self):
        self.tearDown()
        self.setUp()

    def test_the_players_own_file_comes_back_whichever_component_goes_first(self):
        spellings = ("drive_c/windows/Net/Shared.dll", "drive_c/windows/Net/shared.dll")
        for own in (b"the player's", b"older", b"newer one"):
            for older, newer in ((spellings[0], spellings[0]), spellings, spellings[::-1]):
                for kept, left in (("dotnet40", b"older"), ("dotnet48", b"newer one")):
                    with self.subTest(own=own, older=older, newer=newer, kept=kept):
                        self.fresh()
                        folder = self.shared(own, older, newer)
                        for picks, data in ((("dotnet40", "dotnet48"), b"newer one"), ((kept,), left), ((), own)):
                            self.pick(*picks)
                            self.apply()
                            self.assertEqual([(f.name, f.read_bytes()) for f in folder.iterdir()], [("Shared.dll", data)])

    def test_the_players_own_file_comes_back_after_one_component(self):
        folder = self.shared(b"older")
        for picks in (("dotnet40",), ()):
            self.pick(*picks)
            self.apply()
        self.assertEqual((folder / "Shared.dll").read_bytes(), b"older")

    def test_an_earlier_record_with_two_spellings_gives_the_players_file_back(self):
        for own_name, copy_name in (("Shared.dll", "shared.dll"), ("shared.dll", "Shared.dll")):
            with self.subTest(own=own_name):
                self.fresh()
                net = "drive_c/windows/Net/"
                folder = self.shared(b"the player's", net + own_name, net + copy_name)
                (folder / "Shared.dll").write_bytes(b"newer one")
                backup = self.compat / MODULE["BACKUP"] / net
                backup.mkdir(parents=True)
                (backup / own_name).write_bytes(b"the player's")
                (backup / copy_name).write_bytes(b"older")
                MODULE["save_state"](self.compat, {"files": {net + own_name: "dotnet40", net + copy_name: "dotnet48"},
                                                   "components": ["dotnet40", "dotnet48"]})
                self.pick()
                self.apply()
                self.assertEqual([(f.name, f.read_bytes()) for f in folder.iterdir()], [("Shared.dll", b"the player's")])

    def test_a_backup_goes_back_when_its_folder_is_spelled_differently_or_gone(self):
        for spelling in ("net", None):
            with self.subTest(folder=spelling):
                self.fresh()
                windows = self.compat / "pfx/drive_c/windows"
                (windows / (spelling or "")).mkdir(parents=True, exist_ok=True)
                rel = "drive_c/windows/%s/Shared.dll"
                saved = self.compat / MODULE["BACKUP"] / (rel % "net")
                saved.parent.mkdir(parents=True)
                saved.write_bytes(b"the player's")
                MODULE["save_state"](self.compat, {"files": {rel % "NET": "dotnet40", rel % "net": "dotnet48"},
                                                   "components": ["dotnet40", "dotnet48"]})
                self.pick()
                self.apply()
                self.assertEqual([p.read_bytes() for p in windows.glob("[nN][eE][tT]/Shared.dll")], [b"the player's"])
                self.assertFalse(saved.is_file())

    def earlier_record(self, own, own_name, copy_name, copy=b"older"):
        net = "drive_c/windows/Net/"
        folder = self.shared(own, net + own_name, net + copy_name)
        (folder / "Shared.dll").write_bytes(b"newer one")
        backup = self.compat / MODULE["BACKUP"] / net
        backup.mkdir(parents=True)
        (backup / own_name).write_bytes(own)
        (backup / copy_name).write_bytes(copy)
        MODULE["save_state"](self.compat, {"files": {net + own_name: "dotnet40", net + copy_name: "dotnet48"},
                                           "components": ["dotnet40", "dotnet48"]})
        return folder

    def test_an_earlier_record_follows_component_order_when_both_backups_are_package_copies(self):
        for names in (("Shared.dll", "shared.dll"), ("shared.dll", "Shared.dll")):
            with self.subTest(names=names):
                self.fresh()
                folder = self.earlier_record(b"newer one", *names)
                self.pick()
                self.apply()
                self.assertEqual((folder / "Shared.dll").read_bytes(), b"newer one")

    def test_an_earlier_record_keeps_every_backup_it_cannot_identify(self):
        for gone in (("dotnet40",), ("dotnet48",), ("dotnet40", "dotnet48")):
            for names in (("Shared.dll", "shared.dll"), ("shared.dll", "Shared.dll")):
                for own in (b"the player's", b"newer one"):
                    with self.subTest(gone=gone, names=names, own=own):
                        self.fresh()
                        folder = self.earlier_record(own, *names)
                        for cid in gone:
                            shutil.rmtree(self.store / cid)
                        self.pick("dotnet40", "dotnet48")
                        self.apply()
                        self.pick()
                        self.apply()
                        self.assertEqual((folder / "Shared.dll").read_bytes(), own)

    def test_a_second_backup_nobody_can_identify_is_set_aside(self):
        net = "drive_c/windows/Net/"
        folder = self.earlier_record(b"the player's", "Shared.dll", "shared.dll", b"another one")
        self.pick("dotnet40", "dotnet48")
        self.apply()
        self.assertEqual((self.compat / MODULE["EXTRA"] / net / "shared.dll").read_bytes(), b"another one")
        self.pick()
        self.apply()
        (folder / "Shared.dll").write_bytes(b"the player's next one")
        for picks in (("dotnet40", "dotnet48"), ()):
            self.pick(*picks)
            self.apply()
        self.assertEqual((folder / "Shared.dll").read_bytes(), b"the player's next one")
        self.assertEqual((self.compat / MODULE["EXTRA"] / net / "shared.dll").read_bytes(), b"another one")

    def test_a_missing_component_keeps_a_file_another_one_spelled_differently(self):
        for gone, names in (("dotnet40", ("Shared.dll", "shared.dll")), ("dotnet48", ("shared.dll", "Shared.dll"))):
            with self.subTest(gone=gone):
                self.fresh()
                folder = self.earlier_record(b"the player's", *names)
                shutil.rmtree(self.store / gone)
                state = MODULE["load_state"](self.compat)
                MODULE["save_state"](self.compat, dict(state, requires={}))
                self.pick(gone)
                for _ in range(2):
                    self.apply()
                    self.assertEqual((folder / "Shared.dll").read_bytes(), b"newer one")
                self.pick()
                self.apply()
                self.assertEqual((folder / "Shared.dll").read_bytes(), b"the player's")

    def test_backing_up_one_file_leaves_every_other_backup_alone(self):
        net = "drive_c/windows/Net/"
        names = (".Shared.dll.droiddeck", "Shared.dll")
        self.component("dotnet40", [], {net + name: b"new " + name.encode() for name in names})
        folder = self.pfx / "Net"
        folder.mkdir(parents=True)
        for name in names:
            (folder / name).write_bytes(b"own " + name.encode())
        self.pick("dotnet40")
        self.apply()
        self.assertEqual({f.name for f in (self.compat / MODULE["BACKUP"] / net).iterdir()}, set(names))
        for name in names:
            self.assertEqual((self.compat / MODULE["BACKUP"] / net / name).read_bytes(), b"own " + name.encode())
        self.assertFalse((self.compat / (MODULE["BACKUP"] + ".tmp")).exists())

    def test_a_kept_backup_moves_into_a_folder_that_does_not_exist_yet(self):
        first, second = "drive_c/windows/NET/Shared.dll", "drive_c/windows/net/Shared.dll"
        self.component("dotnet40", [], {first: b"older"})
        self.component("dotnet48", [], {second: b"newer one"})
        folder = self.pfx / "NET"
        folder.mkdir(parents=True)
        (folder / "Shared.dll").write_bytes(b"newer one")
        backup = self.compat / MODULE["BACKUP"] / second
        backup.parent.mkdir(parents=True)
        backup.write_bytes(b"older")
        MODULE["save_state"](self.compat, {"files": {first: "dotnet40", second: "dotnet48"},
                                           "components": ["dotnet40", "dotnet48"]})
        self.pick("dotnet40", "dotnet48")
        self.assertNotIn("Traceback", " ".join(self.apply()[1]))
        self.assertEqual((folder / "Shared.dll").read_bytes(), b"newer one")

    def test_a_file_of_the_same_size_and_time_is_still_replaced(self):
        folder = self.shared(b"own bytes")
        self.pick("dotnet40", "dotnet48")
        self.apply()
        self.assertEqual((folder / "Shared.dll").read_bytes(), b"newer one")
        self.pick()
        self.apply()
        self.assertEqual((folder / "Shared.dll").read_bytes(), b"own bytes")

    def test_a_restore_cut_short_at_any_write_loses_nothing(self):
        replace = os.replace
        for then in ((), ("dotnet40",)):
            stop, finished = 0, False
            while not finished:
                with self.subTest(then=then, stop=stop):
                    self.fresh()
                    folder = self.shared(b"the player's")
                    self.pick("dotnet40")
                    self.apply()
                    self.pick()
                    calls = []

                    def cut(source, target):
                        if len(calls) == stop:
                            raise KeyboardInterrupt
                        calls.append(target)
                        return replace(source, target)

                    try:
                        with mock.patch("os.replace", cut):
                            self.apply()
                        finished = True
                    except KeyboardInterrupt:
                        pass
                    for picks in (then, ()):
                        self.pick(*picks)
                        self.apply()
                    self.assertEqual((folder / "Shared.dll").read_bytes(), b"the player's")
                stop += 1
            self.assertGreater(stop, 2)

    def test_a_launch_cut_short_at_any_write_loses_nothing(self):
        copy, replace = shutil.copy2, os.replace
        for own in (b"the player's", b"newer one", b"own bytes", None):
            stop, finished = 0, False
            while not finished:
                with self.subTest(own=own, stop=stop):
                    self.fresh()
                    folder = self.shared(own or b"")
                    if own is None:
                        (folder / "Shared.dll").unlink()
                    calls = []

                    def cut(work, partial):
                        def run(source, target):
                            if len(calls) == stop:
                                if partial:
                                    Path(target).write_bytes(b"new")
                                raise KeyboardInterrupt
                            calls.append(target)
                            return work(source, target)
                        return run

                    self.pick("dotnet40", "dotnet48")
                    try:
                        with mock.patch("shutil.copy2", cut(copy, True)), mock.patch("os.replace", cut(replace, False)):
                            self.apply()
                        finished = True
                    except KeyboardInterrupt:
                        pass
                    self.apply()
                    self.assertEqual((folder / "Shared.dll").read_bytes(), b"newer one")
                    self.pick()
                    self.apply()
                    left = {f.name: f.read_bytes() for f in folder.iterdir() if f.name[0] != "."}
                    self.assertEqual(left, {"Shared.dll": own} if own else {})
                stop += 1
            self.assertGreater(stop, 2)

    def test_replaces_a_proton_builtin_symlink_and_keeps_the_prefix_spelling(self):
        self.component("xaudio", ["xaudio2_7"], {"syswow64/xaudio2_7.dll": b"native"})
        builtin = Path(self.tmp.name) / "proton/lib/wine/i386-windows/xaudio2_7.dll"
        builtin.parent.mkdir(parents=True)
        builtin.write_bytes(b"builtin")
        (self.pfx / "syswow64").mkdir(parents=True)
        (self.pfx / "syswow64/XAudio2_7.dll").symlink_to(builtin)
        self.pick("xaudio")
        self.apply()
        placed = self.pfx / "syswow64/XAudio2_7.dll"
        self.assertFalse(placed.is_symlink())
        self.assertEqual(placed.read_bytes(), b"native")
        self.assertEqual(builtin.read_bytes(), b"builtin")
        self.assertEqual(os.listdir(self.pfx / "syswow64"), ["XAudio2_7.dll"])

    def test_restores_a_file_an_older_proton_deleted(self):
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
        self.pick("openal")
        self.apply()
        (self.pfx / "syswow64/openal32.dll").unlink()
        _, notes = self.apply()
        self.assertTrue((self.pfx / "syswow64/openal32.dll").is_file())
        self.assertIn("1 file(s) placed", notes[-1])

    def test_turning_a_component_off_removes_its_files_and_forgets_protons_config(self):
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
        self.pick("openal")
        self.apply()
        (self.compat / "config_info").write_text("cached")
        self.pick()
        names, notes = self.apply()
        self.assertEqual(names, [])
        self.assertFalse((self.pfx / "syswow64/openal32.dll").exists())
        self.assertFalse((self.compat / "config_info").exists())
        self.assertIn("1 removed", notes[-1])

    def test_a_file_of_someone_elses_is_kept_and_put_back_when_turned_off(self):
        self.component("vc", ["msvcp100"], {"syswow64/msvcp100.dll": b"ours"})
        installer = self.pfx / "syswow64/MSVCP100.dll"
        installer.parent.mkdir(parents=True)
        installer.write_bytes(b"from a real installer")
        self.pick("vc")
        self.apply()
        self.assertEqual(installer.read_bytes(), b"ours")
        self.apply()
        self.pick()
        names, notes = self.apply()
        self.assertEqual(installer.read_bytes(), b"from a real installer")
        self.assertIn("1 put back as they were", notes[-1])
        self.assertFalse((self.compat / ".droiddeck-wincomponents-backup/drive_c/windows/syswow64/msvcp100.dll").exists())

    def test_protons_own_dlls_and_our_earlier_copy_get_no_backup(self):
        self.component("vc", ["msvcp100"], {"syswow64/msvcp100.dll": b"ours v1", "system32/msvcp100.dll": b"ours 64"})
        builtin = self.pfx / "system32/msvcp100.dll"
        builtin.parent.mkdir(parents=True)
        builtin.write_bytes(b"MZ" + b"\0" * 62 + b"Wine builtin DLL")
        self.pick("vc")
        self.apply()
        (self.store / "vc/syswow64/msvcp100.dll").write_bytes(b"ours v2")
        os.utime(self.store / "vc/syswow64/msvcp100.dll", (1, 1))
        self.apply()
        self.assertFalse((self.compat / ".droiddeck-wincomponents-backup").exists())

    def test_missing_component_is_skipped(self):
        self.pick("physx")
        names, notes = self.apply()
        self.assertEqual(names, [])
        self.assertEqual(notes, ["physx is not installed; skipped"])

    def test_a_component_gone_from_the_store_keeps_what_it_placed(self):
        self.component("dmband", ["dmband"], {"syswow64/dmband.dll": b"band"})
        meta = self.store / "directmusic"
        meta.mkdir(parents=True)
        (meta / "component.json").write_text(json.dumps({"id": "directmusic", "overrides": [], "requires": ["dmband"]}))
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
        self.pick("directmusic", "openal")
        self.apply()
        for cid in ("dmband", "directmusic", "openal"):
            for path in sorted((self.store / cid).rglob("*"), reverse=True):
                path.rmdir() if path.is_dir() else path.unlink()
            (self.store / cid).rmdir()
        names, notes = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "dmband=n,b;openal32=n,b")
        self.assertEqual((self.pfx / "syswow64/dmband.dll").read_bytes(), b"band")
        self.assertEqual((self.pfx / "syswow64/openal32.dll").read_bytes(), b"x86")
        self.assertTrue(all("kept the files it placed" in note for note in notes), notes)
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86 v2"})
        os.utime(self.store / "openal/syswow64/OpenAL32.dll", (1, 1))
        names, _ = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "dmband=n,b;openal32=n,b")
        self.assertEqual((self.pfx / "syswow64/openal32.dll").read_bytes(), b"x86 v2")
        self.pick()
        self.apply()
        self.assertFalse((self.pfx / "syswow64/dmband.dll").exists())
        self.assertFalse((self.pfx / "syswow64/openal32.dll").exists())

    def test_state_from_before_the_update_keeps_a_missing_bundles_parts(self):
        self.component("dmband", ["dmband"], {"syswow64/dmband.dll": b"band"})
        meta = self.store / "directmusic"
        meta.mkdir(parents=True)
        (meta / "component.json").write_text(json.dumps({"id": "directmusic", "overrides": [], "requires": ["dmband"]}))
        self.pick("directmusic")
        self.apply()
        state_file = self.compat / ".droiddeck-wincomponents.json"
        state = json.loads(state_file.read_text())
        rel = next(iter(state["files"]))
        state_file.write_text(json.dumps({"files": state["files"], "components": state["components"], "registry": {}}))
        for cid in ("dmband", "directmusic"):
            for path in sorted((self.store / cid).rglob("*"), reverse=True):
                path.rmdir() if path.is_dir() else path.unlink()
            (self.store / cid).rmdir()
        dll = self.compat / "pfx" / rel
        for _ in range(2):
            names, notes = self.apply()
            self.assertEqual(MODULE["overrides_value"](names), "dmband=n,b")
            self.assertEqual(dll.read_bytes(), b"band")
            self.assertEqual(len(notes), 2)
            saved = json.loads(state_file.read_text())
            self.assertEqual(saved["guessed"], ["directmusic"])
            self.assertNotIn("directmusic", saved["requires"])
        self.component("dmband", ["dmband"], {"syswow64/dmband.dll": b"band2"})
        names, _ = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "dmband=n,b")
        self.assertEqual(dll.read_bytes(), b"band2")
        self.assertEqual(json.loads(state_file.read_text())["guessed"], ["directmusic"])
        self.pick()
        self.apply()
        self.assertFalse(dll.exists())

    def test_a_missing_legacy_bundle_with_its_own_files_keeps_its_parts_and_their_registry(self):
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text('WINE REGISTRY Version 2\n\n[Software\\\\Test] 1700000000\n"Mode"="ours"\n')
        ident = "HKCU\tsoftware\\test\tmode"
        own = self.compat / "pfx/drive_c/windows/syswow64/bundle.dll"
        part = self.compat / "pfx/drive_c/windows/syswow64/part.dll"
        for path in (own, part):
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(b"x")
        self.compat.joinpath(".droiddeck-wincomponents.json").write_text(json.dumps({
            "files": {"drive_c/windows/syswow64/bundle.dll": "bundle", "drive_c/windows/syswow64/part.dll": "part"},
            "components": ["bundle", "part", "tweak"],
            "registry": {ident: {"prev": None, "cid": "tweak", "hive": "HKCU", "key": "Software\\Test", "name": "Mode"}}}))
        self.pick("bundle")
        names, _ = self.apply()
        self.assertEqual(set(MODULE["overrides_value"](names).split(";")), {"bundle=n,b", "part=n,b"})
        self.assertTrue(own.exists() and part.exists())
        self.assertIn('"Mode"="ours"', user.read_text())
        saved = json.loads((self.compat / ".droiddeck-wincomponents.json").read_text())
        self.assertEqual(saved["guessed"], ["bundle"])
        self.assertIn(ident, saved["registry"])

    def test_a_missing_component_that_only_set_registry_values_keeps_them(self):
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text('WINE REGISTRY Version 2\n\n[Software\\\\Test] 1700000000\n"Mode"="ours"\n')
        ident = "HKCU\tsoftware\\test\tmode"
        self.compat.joinpath(".droiddeck-wincomponents.json").write_text(json.dumps({
            "files": {}, "components": ["tweak"], "requires": {}, "overrides": {"tweak": []},
            "registry": {ident: {"prev": None, "cid": "tweak", "hive": "HKCU", "key": "Software\\Test", "name": "Mode"}}}))
        self.pick("tweak")
        _, notes = self.apply()
        self.assertIn('"Mode"="ours"', user.read_text())
        self.assertIn("tweak is not in the store; kept the files it placed until it is installed again", notes)
        self.assertIn(ident, json.loads((self.compat / ".droiddeck-wincomponents.json").read_text())["registry"])

    def test_no_selection_touches_nothing(self):
        self.assertEqual(self.apply(), ([], []))
        self.assertFalse(self.compat.exists())

    def test_bad_selection_is_refused(self):
        self.selection.write_text(json.dumps({"version": 1, "games": {"2571976725": ["a/../etc"]}}))
        with self.assertRaises(ValueError):
            self.apply()

    def test_game_env_puts_component_overrides_before_the_games_own(self):
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
        self.pick("openal")
        globals_ = GAME_ENV["win_components"].__globals__
        real = runpy.run_path(str(BIN / "droiddeck-wincomponents"))
        real["apply"].__defaults__ = (self.selection, self.store, self.selection.parent / "no-pending.json", None, None, None, None)
        with mock.patch.dict(globals_, {"runpy": mock.Mock(run_path=lambda _path: real)}):
            self.assertEqual(GAME_ENV["win_components"](str(self.compat) + "/", "2571976725"), "openal32=n,b")
            self.assertEqual(GAME_ENV["win_components"]("", "2571976725"), "")

    def test_game_env_hands_proton_to_the_mono_check(self):
        self.component("framework", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4/System.dll": b"system",
        })
        self.mono("System")
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text("WINE REGISTRY Version 2\n")
        self.pick("framework")
        globals_ = GAME_ENV["win_components"].__globals__
        real = runpy.run_path(str(BIN / "droiddeck-wincomponents"))
        real["apply"].__defaults__ = (self.selection, self.store, self.selection.parent / "no-pending.json", None, None, None, None)
        with mock.patch.dict(globals_, {"runpy": mock.Mock(run_path=lambda _path: real)}):
            self.assertEqual(GAME_ENV["win_components"](str(self.compat), "2571976725", str(self.mono_proton / "proton")),
                             "mscoree=n,b")
        registry = MODULE["RegistryFile"](user)
        self.assertEqual(registry.get("Software\\Wine\\Mono\\AsmOverrides", "System"), '"System"="Gac=n"')

    def test_bundle_brings_its_parts_and_catalog_names_with_dots_work(self):
        self.component("dmband", ["dmband"], {"syswow64/dmband.dll": b"band"})
        self.component("dsound", ["dsound=n"], {"syswow64/dsound.dll": b"ds"})
        meta = self.store / "directmusic"
        meta.mkdir(parents=True)
        (meta / "component.json").write_text(json.dumps({"id": "directmusic", "overrides": [], "requires": ["dmband", "dsound"]}))
        self.component("xaudio2.7", ["xaudio2_7"], {"system32/xaudio2_7.dll": b"xa"})
        self.pick("directmusic", "xaudio2.7")
        names, _ = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "dmband=n,b;dsound=n,b;xaudio2_7=n,b")
        self.assertEqual((self.pfx / "syswow64/dmband.dll").read_bytes(), b"band")
        self.assertEqual(json.loads((self.compat / ".droiddeck-wincomponents.json").read_text())["components"],
                         ["dmband", "dsound", "directmusic", "xaudio2.7"])

    def test_files_one_level_down_are_placed(self):
        self.component("gmdls", [], {"system32/drivers/GM.DLS": b"dls"})
        self.pick("gmdls")
        self.apply()
        self.assertEqual((self.pfx / "system32/drivers/gm.dls").read_bytes(), b"dls")

    def test_overrides_value_last_word_wins_and_refuses_junk(self):
        self.assertEqual(MODULE["overrides_value"](["a", "b=n", "a=b", "bad;name", "c=x"]), "b=n;a=b")


    def prefix_dll(self, arch, name, data=None, link=None):
        path = self.pfx / arch / name
        path.parent.mkdir(parents=True, exist_ok=True)
        if link is not None:
            link.parent.mkdir(parents=True, exist_ok=True)
            link.write_bytes(b"MZ" + b"\0" * 126)
            path.symlink_to(link)
        else:
            path.write_bytes(data)

    def test_a_native_only_override_without_a_native_dll_falls_back_to_builtin(self):
        self.component("dotnet48", ["mscoree=n"], {"drive_c/windows/Microsoft.NET/Framework64/clr.dll": b"clr"})
        dist = Path(self.tmp.name) / "proton/lib/wine"
        self.prefix_dll("system32", "mscoree.dll", link=dist / "aarch64-windows/mscoree.dll")
        self.prefix_dll("syswow64", "mscoree.dll", link=dist / "i386-windows/mscoree.dll")
        self.pick("dotnet48")
        names, notes = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "mscoree=n,b")
        self.assertIn("mscoree=n has no native DLL in the prefix; using n,b", notes)

    def clr_image(self, version):
        image = bytearray(0x400)
        image[:2] = b"MZ"
        image[60:64] = (64).to_bytes(4, "little")
        image[64:68] = b"PE\0\0"
        image[68:70] = (0x14C).to_bytes(2, "little")
        image[70:72] = (1).to_bytes(2, "little")
        image[84:86] = (224).to_bytes(2, "little")
        image[88:90] = (0x10B).to_bytes(2, "little")
        image[180:184] = (16).to_bytes(4, "little")
        section = 88 + 224
        for at, value in ((8, 0x200), (12, 0x2000), (16, 0x200), (20, 0x200)):
            image[section + at:section + at + 4] = value.to_bytes(4, "little")
        if version:
            image[296:300] = (0x2000).to_bytes(4, "little")
            image[0x208:0x20C] = (0x2050).to_bytes(4, "little")
            image[0x250:0x254] = b"BSJB"
            image[0x25C:0x260] = (12).to_bytes(4, "little")
            image[0x260:0x260 + len(version)] = version
        return bytes(image)

    def loader(self, major):
        return b"MZ" + b"\0" * 62 + b"\xbd\x04\xef\xfe" + b"\0\0\1\0" + b"\0\0" + major.to_bytes(2, "little") + b"\0" * 8

    def game(self, **files):
        folder = Path(self.tmp.name) / "game"
        folder.mkdir(exist_ok=True)
        for name, data in files.items():
            (folder / name.replace("_", ".")).write_bytes(data)
        return str(folder / "Game.exe")

    def loader_for(self, program, *ids):
        self.component("dotnet35", ["mscoree", "mscorwks"], {"drive_c/windows/syswow64/mscoree.dll": self.loader(2)})
        self.component("dotnet48", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/Framework/v4.0.30319/clr.dll": b"clr"})
        self.pick(*(ids or ("dotnet35",)))
        names, _ = MODULE["apply"](self.compat, "2571976725", self.selection, self.store, program=program)
        value = MODULE["overrides_value"](names)
        return dict(item.split("=") for item in value.split(";") if item).get("mscoree")

    def test_a_net4_program_gets_the_builtin_loader_over_an_older_one(self):
        program = self.game(Game_exe=self.clr_image(b"v4.0.30319"))
        for ids in (("dotnet35",), ("dotnet35", "dotnet48"), ("dotnet48", "dotnet35")):
            self.assertEqual(self.loader_for(program, *ids), "b", ids)
        self.assertEqual((self.pfx / "syswow64/mscoree.dll").read_bytes(), self.loader(2))

    def test_a_net2_program_keeps_the_older_loader(self):
        program = self.game(Game_exe=self.clr_image(b"v2.0.50727"), Tool_exe=self.clr_image(b"v4.0.30319"))
        self.assertEqual(self.loader_for(program), "n,b")
        self.assertEqual(self.loader_for(program, "dotnet35", "dotnet48"), "n,b")

    def test_the_runtime_a_program_config_asks_for_first_decides(self):
        program = self.game(Game_exe=self.clr_image(b"v2.0.50727"))
        config = Path(program + ".config")
        config.write_text('<configuration><startup><supportedRuntime version="v4.0"/></startup></configuration>')
        self.assertEqual(self.loader_for(program), "b")
        config.write_text('<configuration><!-- <startup><supportedRuntime version="v4.0"/></startup> --><startup>'
                          '<supportedRuntime version="v2.0.50727"/><supportedRuntime version="v4.0"/></startup></configuration>')
        self.assertEqual(self.loader_for(program), "n,b")

    def loader_with_config(self, data, name="Game.exe.config"):
        program = self.game(Game_exe=self.clr_image(b"v2.0.50727"))
        for old in Path(program).parent.glob("*.[cC]onfig"):
            old.unlink()
        Path(program).with_name(name).write_bytes(data)
        return self.loader_for(program)

    def test_a_program_config_is_found_whatever_its_case(self):
        self.assertEqual(self.loader_with_config(self.NET4_CONFIG.encode(), "game.EXE.Config"), "b")

    def inside_a_folder(self):
        folder = Path(self.tmp.name) / "relative"
        (folder / "bin").mkdir(parents=True)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(folder)

    def test_a_program_given_by_a_relative_path_is_read(self):
        self.inside_a_folder()
        for program in ("Game.exe", "./Game.exe", "bin/Game.exe"):
            with self.subTest(program):
                Path(program).write_bytes(self.clr_image(b"v2.0.50727"))
                self.assertEqual(self.loader_for(program), "n,b")
                config = Path(program).with_name("game.EXE.Config")
                config.write_text(self.NET4_CONFIG)
                self.assertEqual(self.loader_for(program), "b")
                config.unlink()

    def test_a_relative_folder_is_found_whatever_its_case(self):
        self.inside_a_folder()
        Path("bin/Data").mkdir()
        Path("bin/Data/Game.exe.config").write_text(self.NET4_CONFIG)
        self.assertEqual(MODULE["existing"](Path("BIN/data/game.exe.CONFIG")), Path("bin/Data/Game.exe.config"))

    def test_a_relative_path_keeps_the_other_overrides_of_the_launch(self):
        self.inside_a_folder()
        Path("Game.exe").write_bytes(self.clr_image(b"v2.0.50727"))
        self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
        self.loader_for(None, "dotnet35", "openal")
        globals_ = GAME_ENV["win_components"].__globals__
        real = runpy.run_path(str(BIN / "droiddeck-wincomponents"))
        real["apply"].__defaults__ = (self.selection, self.store, self.selection.parent / "no-pending.json", None, None, None, None)
        with mock.patch.dict(globals_, {"runpy": mock.Mock(run_path=lambda _path: real)}):
            for program in ("Game.exe", "./Game.exe"):
                self.assertEqual(GAME_ENV["win_components"](str(self.compat), "2571976725", program=program),
                                 "mscoree=n,b;mscorwks=n,b;openal32=n,b")

    def test_a_program_config_is_read_in_its_own_encoding(self):
        utf16 = '<?xml version="1.0" encoding="utf-16"?>' + self.NET4_CONFIG
        for data in (utf16.encode("utf-16"), self.NET4_CONFIG.encode("utf-16"), b"\xfe\xff" + utf16.encode("utf-16-be"),
                     ('<?xml version="1.0" encoding="utf-8"?>' + self.NET4_CONFIG).encode("utf-8-sig")):
            self.assertEqual(self.loader_with_config(data), "b", data[:8])

    def test_unclosed_comments_in_a_program_config_do_not_stall_the_launch(self):
        started = time.monotonic()
        self.assertEqual(self.loader_with_config(b"<!--" * 50000), "n,b")
        self.assertLess(time.monotonic() - started, 1)

    def test_an_absurd_runtime_version_is_skipped(self):
        config = '<configuration><startup><supportedRuntime version="v%s"/></startup></configuration>'
        self.assertEqual(self.loader_with_config((config % ("9" * 5000)).encode()), "n,b")

    def test_a_program_config_with_a_doctype_or_over_the_limit_or_broken_is_ignored(self):
        for data in (b'<!DOCTYPE configuration [<!ENTITY a "v4.0">]>' + self.NET4_CONFIG.encode(),
                     self.NET4_CONFIG.encode() + b" " * (1 << 20),
                     self.NET4_CONFIG.encode()[:-5], b"", b"\xff\xfe<", b'<?xml version="1.0" encoding="nope"?>' + self.NET4_CONFIG.encode()):
            self.assertEqual(self.loader_with_config(data), "n,b", data[:40])

    def test_a_program_without_net_follows_its_neighbours_and_packages(self):
        native = self.clr_image(None)
        program = self.game(Game_exe=native, Helper_exe=self.clr_image(b"v2.0.50727"))
        self.assertEqual(self.loader_for(program), "n,b")
        self.assertEqual(self.loader_for(program, "dotnet35", "dotnet48"), "b")
        self.game(Net4_exe=self.clr_image(b"v4.0.30319"))
        self.assertEqual(self.loader_for(program), "b")

    def test_an_unreadable_program_keeps_the_older_loader(self):
        for data in (b"", b"MZ", self.clr_image(b"v4.0.30319")[:0x240], self.clr_image(b"garbage")):
            self.assertEqual(self.loader_for(self.game(Game_exe=data)), "n,b")
        self.assertEqual(self.loader_for("/missing/Game.exe"), "n,b")
        self.assertEqual(self.loader_for(None), "n,b")

    def test_programs_are_not_read_without_an_older_loader(self):
        program = self.game(Game_exe=self.clr_image(b"v4.0.30319"))
        with mock.patch.dict(MODULE["apply"].__globals__, {"program_clr_version": mock.Mock(side_effect=AssertionError)}):
            self.assertEqual(self.loader_for(program, "dotnet48"), "n,b")
            self.component("openal", ["openal32"], {"syswow64/OpenAL32.dll": b"x86"})
            self.pick("openal")
            names, _ = MODULE["apply"](self.compat, "2571976725", self.selection, self.store, program=program)
            self.assertEqual(names, ["openal32"])

    def test_a_newer_native_loader_is_left_alone(self):
        self.component("framework", ["mscoree"], {"drive_c/windows/syswow64/mscoree.dll": self.loader(4)})
        self.pick("framework")
        names, _ = MODULE["apply"](self.compat, "2571976725", self.selection, self.store,
                                   program=self.game(Game_exe=self.clr_image(b"v4.0.30319")))
        self.assertEqual(names, ["mscoree"])

    def test_framework_gac_component_disables_windows_gac_for_mono(self):
        self.component("dotnet48", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4.0_4.0.0.0__b77a5c561934e089/System.dll": b"system",
        })
        self.mono("System")
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text("WINE REGISTRY Version 2\n")
        self.pick("dotnet48")
        self.apply()
        self.assertIn(
            '"System"="Gac=n"',
            user.read_text(),
        )
        self.pick()
        self.apply()
        self.assertNotIn('"System"="Gac=n"', user.read_text())

    def test_msi_clr2_and_unsuffixed_gac_assemblies_disable_windows_gac_for_mono(self):
        self.component("dotnet", ["mscoree=n"], {
            "drive_c/windows/assembly/GAC_MSIL/System/v2.0.0.0__b77a5c561934e089/System.dll": b"system",
            "drive_c/windows/assembly/GAC/Legacy/v1.0.0.0__1234567890abcdef/Legacy.dll": b"legacy",
        })
        self.mono("System", "Legacy", home="dist/share/wine/mono/wine-mono-7.4.0")
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text("WINE REGISTRY Version 2\n")
        self.pick("dotnet")
        self.apply()
        registry = MODULE["RegistryFile"](user)
        key = "Software\\Wine\\Mono\\AsmOverrides"
        self.assertEqual(registry.get(key, "System"), '"System"="Gac=n"')
        self.assertEqual(registry.get(key, "Legacy"), '"Legacy"="Gac=n"')

    def test_framework_gac_override_keeps_other_assemblies_and_explicit_component_values(self):
        self.component("framework", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4/System.dll": b"system",
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System.Core/v4/System.Core.dll": b"core",
        })
        self.mono("System", "System.Core")
        key = "Software\\Wine\\Mono\\AsmOverrides"
        (self.store / "framework/registry.json").write_text(json.dumps({"values": [
            {"hive": "HKCU", "key": key, "name": "System", "type": "sz", "data": "Gac=y"},
        ]}))
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        original = ('WINE REGISTRY Version 2\n\n' + MODULE["reg_key_line"](key)
                    + ' 1\n"*"="Gac=y"\n"Microsoft.Xna.Framework"="Gac=y"\n')
        user.write_text(original)
        self.pick("framework")
        names, _ = self.apply()
        self.assertEqual(names, ["mscoree=n,b"])
        registry = MODULE["RegistryFile"](user)
        self.assertEqual(registry.get(key, "System"), '\"System\"=\"Gac=y\"')
        self.assertEqual(registry.get(key, "System.Core"), '\"System.Core\"=\"Gac=n\"')
        self.assertEqual(registry.get(key, "*"), '\"*\"=\"Gac=y\"')
        self.assertEqual(registry.get(key, "Microsoft.Xna.Framework"),
                         '\"Microsoft.Xna.Framework\"=\"Gac=y\"')
        self.pick()
        self.apply()
        registry = MODULE["RegistryFile"](user)
        self.assertIsNone(registry.get(key, "System"))
        self.assertIsNone(registry.get(key, "System.Core"))
        self.assertEqual(registry.get(key, "*"), '\"*\"=\"Gac=y\"')

    def test_explicit_registry_value_in_earlier_component_wins_over_later_generated_gac_override(self):
        key = "Software\\Wine\\Mono\\AsmOverrides"
        self.component("first", [], {})
        (self.store / "first/registry.json").write_text(json.dumps({"values": [
            {"hive": "HKCU", "key": key, "name": "System", "type": "sz", "data": "Gac=y"},
        ]}))
        self.component("second", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4/System.dll": b"system",
        })
        self.mono("System")
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text("WINE REGISTRY Version 2\n")
        self.pick("first", "second")
        self.apply()
        registry = MODULE["RegistryFile"](user)
        self.assertEqual(registry.get(key, "System"), '"System"="Gac=y"')

    def test_unselected_framework_and_non_framework_components_do_not_change_mono(self):
        gac = "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4/System.dll"
        self.component("framework", ["mscoree=n"], {gac: b"system"})
        self.component("other", ["other=n"], {gac: b"other"})
        self.mono("System")
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        original = "WINE REGISTRY Version 2\n"
        user.write_text(original)
        self.pick("other")
        self.apply()
        self.assertEqual(user.read_text(), original)
        self.pick()
        self.apply()
        self.assertEqual(user.read_text(), original)

    def test_gac_assemblies_missing_from_mono_keep_the_windows_gac(self):
        self.component("framework", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4.0_4.0.0.0__b77a5c561934e089/System.dll": b"system",
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/Vendor.Engine/v4.0_1.0.0.0__0123456789abcdef/Vendor.Engine.dll": b"vendor",
            "drive_c/windows/assembly/GAC/stdole/7.0.3300.0__b03f5f7f11d50a3a/stdole.dll": b"stdole",
        })
        self.mono("System")
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text("WINE REGISTRY Version 2\n")
        self.pick("framework")
        self.apply()
        registry = MODULE["RegistryFile"](user)
        key = "Software\\Wine\\Mono\\AsmOverrides"
        self.assertEqual(registry.get(key, "System"), '"System"="Gac=n"')
        self.assertIsNone(registry.get(key, "Vendor.Engine"))
        self.assertIsNone(registry.get(key, "stdole"))

    def test_no_mono_runtime_found_leaves_mono_settings_alone(self):
        self.component("framework", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4.0_4.0.0.0__b77a5c561934e089/System.dll": b"system",
        })
        (self.mono_proton / "files/share/wine/mono/wine-mono/lib/mono/gac").mkdir(parents=True)
        self.pfx.parent.mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        original = "WINE REGISTRY Version 2\n"
        user.write_text(original)
        self.pick("framework")
        names, _ = self.apply()
        self.assertEqual(names, ["mscoree=n,b"])
        self.assertEqual(user.read_text(), original)

    def test_a_prefix_mono_install_is_used_before_protons(self):
        self.component("framework", ["mscoree=n"], {
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System/v4/System.dll": b"system",
            "drive_c/windows/Microsoft.NET/assembly/GAC_MSIL/System.Core/v4/System.Core.dll": b"core",
        })
        self.mono("System", "System.Core")
        (self.pfx / "Mono/mono-2.0/lib/mono/gac/System/4.0.0.0__b77a5c561934e089").mkdir(parents=True)
        user = self.compat / "pfx/user.reg"
        user.write_text("WINE REGISTRY Version 2\n")
        self.pick("framework")
        self.apply()
        registry = MODULE["RegistryFile"](user)
        key = "Software\\Wine\\Mono\\AsmOverrides"
        self.assertEqual(registry.get(key, "System"), '"System"="Gac=n"')
        self.assertIsNone(registry.get(key, "System.Core"))

    def test_a_wine_placeholder_file_is_not_a_native_dll(self):
        self.component("dotnet48", ["mscoree=n"], {})
        for arch in ("system32", "syswow64"):
            self.prefix_dll(arch, "MSCOREE.DLL", b"MZ" + b"\0" * 62 + b"Wine placeholder DLL")
        self.pick("dotnet48")
        names, _ = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "mscoree=n,b")

    def test_a_native_only_override_stays_native_when_the_native_dll_is_there(self):
        self.component("dotnet48", ["mscoree=n"], {})
        for arch in ("system32", "syswow64"):
            self.prefix_dll(arch, "mscoree.dll", b"MZ" + b"\0" * 62 + b"Microsoft .NET runtime")
        self.pick("dotnet48")
        names, notes = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "mscoree=n")
        self.assertFalse([n for n in notes if "has no native DLL" in n])

    def test_a_native_only_override_with_one_architecture_missing_keeps_the_other_native(self):
        self.component("physx", ["physxloader=n"], {"system32/PhysXLoader.dll": b"MZ native64"})
        self.pick("physx")
        names, _ = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "physxloader=n,b")

    def test_other_override_modes_are_left_alone(self):
        self.component("mix", ["openal32", "xinput1_3=b", "d3dx9_43=n,b"], {})
        self.pick("mix")
        names, notes = self.apply()
        self.assertEqual(MODULE["overrides_value"](names), "openal32=n,b;xinput1_3=b;d3dx9_43=n,b")
        self.assertFalse([n for n in notes if "has no native DLL" in n])


class PendingWaitTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        root = Path(self.tmp.name)
        self.store = root / "store"
        self.pending = root / "pending.json"
        self.slept = []

    def tearDown(self):
        self.tmp.cleanup()

    def install(self, cid, revision=0):
        folder = self.store / cid
        folder.mkdir(parents=True, exist_ok=True)
        metadata = {"id": cid, "overrides": []}
        if revision is not None:
            metadata["revision"] = revision
        (folder / "component.json").write_text(json.dumps(metadata))

    def clock(self):
        return len(self.slept) * 0.5

    def wait(self, timeout=10.0, on_sleep=None):
        def sleep(seconds):
            self.slept.append(seconds)
            if on_sleep:
                on_sleep(len(self.slept))
        return MODULE["wait_for_pending"]("1262580", self.pending, self.store, timeout, sleep, self.clock)

    def test_nothing_pending_means_no_wait(self):
        self.assertIsNone(self.wait())
        self.pending.write_text(json.dumps({"games": {"999": ["d3dx9"]}}))
        self.assertIsNone(self.wait())
        self.install("d3dx9")
        self.pending.write_text(json.dumps({"games": {"1262580": ["d3dx9"]}}))
        self.assertIsNone(self.wait())
        self.install("d3dx9", revision=None)
        self.assertIsNone(self.wait())
        self.assertEqual([], self.slept)

    def test_waits_until_the_component_lands(self):
        self.pending.write_text(json.dumps({"games": {"1262580": ["vcredist2019_dll"]}}))
        note = self.wait(on_sleep=lambda n: self.install("vcredist2019_dll") if n == 3 else None)
        self.assertEqual(3, len(self.slept))
        self.assertEqual("wincomp: 1262580 waited 1500ms for vcredist2019_dll", note)

    def test_gives_up_cleanly_after_the_timeout(self):
        self.pending.write_text(json.dumps({"games": {"1262580": ["vcredist2019_dll", "d3dx9"]}}))
        self.install("d3dx9")
        note = self.wait(timeout=2.0)
        self.assertEqual(4, len(self.slept))
        self.assertEqual("wincomp: 1262580 launched without vcredist2019_dll (not ready)", note)

    def test_an_existing_old_revision_waits_until_the_repair_lands(self):
        self.install("vcredist2010_dll", revision=0)
        self.pending.write_text(json.dumps({"games": {"1262580": ["vcredist2010_dll"]},
                                           "revisions": {"vcredist2010_dll": 1}}))
        note = self.wait(on_sleep=lambda n: self.install("vcredist2010_dll", revision=1) if n == 3 else None)
        self.assertEqual(3, len(self.slept))
        self.assertEqual(note, "wincomp: 1262580 waited 1500ms for vcredist2010_dll")

    def test_an_old_revision_does_not_satisfy_a_pending_repair(self):
        self.install("vcredist2010_dll", revision=1)
        self.pending.write_text(json.dumps({"games": {"1262580": ["vcredist2010_dll"]},
                                           "revisions": {"vcredist2010_dll": 2}}))
        self.assertEqual(self.wait(timeout=1.0), "wincomp: 1262580 launched without vcredist2010_dll (not ready)")
        self.assertEqual(2, len(self.slept))

    def test_a_damaged_pending_file_is_no_wait(self):
        self.pending.write_text("{not json")
        self.assertIsNone(self.wait())


if __name__ == "__main__":
    unittest.main()
