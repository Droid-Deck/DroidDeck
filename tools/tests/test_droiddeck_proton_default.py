import hashlib
import json
import runpy
import tempfile
import unittest
from pathlib import Path
from unittest import mock

BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
COMPAT = runpy.run_path(str(BIN / "steam-compatibility"))
TOOL = COMPAT["TOOL"]
OLD = {"name": "DroidDeck-Proton-11-11.2", "display": "DroidDeck-Proton 11-11.2", "dir": "DroidDeck-Proton 11-11.2", "valve": False}
NEW = {"name": "DroidDeck-Proton-11-11.4", "display": "DroidDeck-Proton 11-11.4", "dir": "DroidDeck-Proton 11-11.4", "valve": False}
VALVE = {"name": TOOL, "display": "Proton Experimental ARM64", "dir": COMPAT["SOURCES"][0], "valve": True}
VALVE_11 = {"name": COMPAT["TOOL_11"], "display": "Proton 11.0 ARM64", "dir": COMPAT["SOURCES"][1], "valve": True}
GE = {"name": "GE-Proton11-7", "display": "GE-Proton11-7", "dir": "GE-Proton11-7", "valve": False}
GE10 = {"name": "GE-Proton10-3", "display": "GE-Proton10-3", "dir": "GE-Proton10-3", "valve": False}
NEWER = {"name": "DroidDeck-Proton-11-12.1", "display": "DroidDeck-Proton 11-12.1", "dir": "DroidDeck-Proton 11-12.1", "valve": False}
X86 = {"name": "DroidDeck-Proton-11-14.2-x86_64", "display": "DroidDeck-Proton 11-14.2 x86-64", "dir": "DroidDeck-Proton 11-14.2 x86-64",
       "valve": False, "x86_64": True}


def config_text(entries):
    mapping = "".join('"%s" { "name" "%s" "config" "" "priority" "%s" }' % (app, name, "75" if app == "0" else "250") for app, name in entries)
    return '"InstallConfigStore" { "Software" { "Valve" { "Steam" { "CompatToolMapping" { %s } } } } }' % mapping


class DroidDeckProtonDefaultTest(unittest.TestCase):
    def run_default(self, state, mapping, catalog, apps=(), request=None, settle=True, owned=None, games=None, builds=None):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            (directory / "state.json").write_text(json.dumps(state))
            if request is not None:
                (directory / "request.json").write_text(json.dumps(request))
            if games is not None:
                (directory / "games.json").write_text(json.dumps({"version": 1, "games": games}))
            if builds is not None:
                (directory / "builds.json").write_text(json.dumps(builds))
            config = directory / "config.vdf"
            config.write_text(config_text(mapping))
            with mock.patch.dict(COMPAT["register_default"].__globals__, steam_running=lambda: False):
                default = COMPAT["register_default"](str(config), list(apps), catalog=catalog, directory=str(directory),
                                                     settle=settle, owned=owned)
            return default, COMPAT["read_config_mapping"](str(config)), json.loads((directory / "state.json").read_text())

    def test_qualified_build_uses_the_receipt_not_the_directory_prefix_for_defaults(self):
        with tempfile.TemporaryDirectory() as tmp:
            tools = Path(tmp) / "compatibilitytools.d"
            entries = {}
            for repo, version, tool_id in (("droid-deck/droiddeck-proton", "11-18", "droiddeck"),
                                           ("example/proton", "99-99", "source-droiddeck")):
                source_id = hashlib.sha256(repo.encode()).hexdigest()
                digest = "a" * 64
                name = "DroidDeck-Proton-%s-aarch64--dd-%s-%s" % (version, source_id, digest)
                entry = tools / name
                entry.mkdir(parents=True)
                receipt = {"schema": 1, "repository": repo, "sourceId": source_id, "sha256": digest,
                           "toolId": tool_id, "baseId": "droiddeck"}
                (entry / ".droiddeck-source.json").write_text(json.dumps(receipt))
                entries[tool_id] = name
            catalog = COMPAT["tool_catalog"](tmp, entries)
            default, _, _ = self.run_default({"default": TOOL}, [("0", TOOL)], catalog)
            self.assertEqual(default, "droiddeck")
            default, _, _ = self.run_default({"default": TOOL}, [("0", TOOL)], catalog,
                                              request={"name": "source-droiddeck", "seq": 1})
            self.assertEqual(default, "source-droiddeck")

    def test_qualified_default_and_replacement_rank_receipt_tags_over_archive_hashes(self):
        with tempfile.TemporaryDirectory() as tmp:
            entries = {}
            for key, version, byte in (("older", "11-9", "f"), ("newer", "11-10", "0"), ("fork", "99", "a")):
                repo = "example/proton" if key == "fork" else COMPAT["OWN_PROTON_REPO"]
                source = hashlib.sha256(repo.encode()).hexdigest()
                digest = byte * 64
                name = f"DroidDeck-Proton-aarch64--dd-{source}-{digest}"
                root = Path(tmp) / "compatibilitytools.d" / name
                root.mkdir(parents=True)
                receipt = {"schema": 1, "repository": repo, "sourceId": source, "sha256": digest,
                           "toolId": "droiddeck", "baseId": "droiddeck", "tag": "DroidDeck-Proton-" + version}
                (root / ".droiddeck-source.json").write_text(json.dumps(receipt))
                entries[key] = name
            catalog = COMPAT["tool_catalog"](tmp, entries)
            row = next(item for item in catalog if item["name"] == "fork")
            self.assertFalse(row["builtInOwn"])
            self.assertNotIn("tag", row)
            self.assertEqual("newer", COMPAT["own_proton_moves"]({}, catalog)[0])
            (Path(tmp) / "builds.json").write_text(json.dumps({"dirs": list(entries.values())}))
            self.assertEqual("newer", COMPAT["replacement_build"](catalog, tmp))

    def test_automatic_successor_is_usable_before_settlement_and_remains_automatic(self):
        before = {"default": OLD["name"], "source": "update", "applied": 1, "written": OLD["name"], "tools": [VALVE, OLD]}
        request = {"seq": 2, "automatic": True, "valve": False, "dir": NEW["dir"]}
        for settle in (False, True):
            with self.subTest(settle=settle):
                default, mapping, state = self.run_default(before, [("0", OLD["name"])], [VALVE, NEW],
                                                           request=request, settle=settle)
                self.assertEqual((NEW["name"], NEW["name"], "update", 2),
                                 (default, mapping["0"], state["source"], state["applied"]))
        default, _, state = self.run_default(before, [("0", TOOL)], [VALVE, NEW], request=request)
        self.assertEqual((TOOL, "steam"), (default, state["source"]))
        # Live reconciliation waits for the client to enumerate the successor.
        _, waiting = COMPAT["choose_default"](OLD["name"], before, request, [VALVE, NEW],
                                                apply_request=False, listed=[TOOL])
        self.assertEqual(1, waiting["applied"])
        default, applied = COMPAT["choose_default"](TOOL, waiting, request, [VALVE, NEW], listed=[TOOL, NEW["name"]])
        self.assertEqual((NEW["name"], "update"), (default, applied["source"]))

    def test_only_official_qualified_bionic_counts_as_own_proton_for_native_guest(self):
        with tempfile.TemporaryDirectory() as tmp:
            entries = {}
            for repo in ("droid-deck/droiddeck-proton", "example/proton"):
                source_id = hashlib.sha256(repo.encode()).hexdigest()
                digest = "b" * 64
                name = "DroidDeck-Bionic-14.1-aarch64--dd-%s-%s" % (source_id, digest)
                path = Path(tmp) / "compatibilitytools.d" / name
                path.mkdir(parents=True)
                receipt = {"schema": 1, "repository": repo, "sourceId": source_id, "sha256": digest,
                           "toolId": "bionic", "baseId": "bionic"}
                (path / ".droiddeck-source.json").write_text(json.dumps(receipt))
                entries[repo] = name
            catalog = COMPAT["tool_catalog"](tmp, entries)
            self.assertEqual([], COMPAT["own_builds"](catalog))
            self.assertEqual(["droid-deck/droiddeck-proton"],
                             [tool["name"] for tool in COMPAT["own_builds"](catalog, bionic=True)])

    def test_a_replacement_seen_while_steam_runs_still_moves_the_default_later(self):
        _, mapping, state = self.run_default(
            {"default": OLD["name"], "own_proton": True, "tools": [VALVE, OLD]}, [("0", OLD["name"])], [VALVE, NEW], settle=False)
        self.assertEqual(state["tools"], [VALVE, NEW])
        self.assertIn(OLD["name"], state["own_builds"])
        default, mapping, state = self.run_default(state, [("0", OLD["name"])], [VALVE, NEW])
        self.assertEqual(default, NEW["name"])
        self.assertEqual(mapping, {"0": NEW["name"]})

    def test_a_valve_default_picked_in_steam_after_a_replacement_is_kept(self):
        default, mapping, _ = self.run_default(
            {"default": OLD["name"], "own_proton": True, "tools": [VALVE, OLD]}, [("0", TOOL)], [VALVE, NEW])
        self.assertEqual(default, TOOL)
        self.assertEqual(mapping, {"0": TOOL})

    def test_the_first_start_with_droiddeck_proton_makes_it_the_default_for_following_titles(self):
        default, mapping, state = self.run_default(
            {"default": TOOL, "auto": {"42": TOOL}}, [("0", TOOL), ("42", TOOL), ("43", TOOL)], [VALVE, NEW], ["42", "43"])
        self.assertEqual(default, NEW["name"])
        self.assertEqual(mapping, {"0": NEW["name"], "42": NEW["name"], "43": TOOL})
        self.assertEqual((state["default"], state["source"], state["written"]), (NEW["name"], "update", NEW["name"]))

    def test_a_default_picked_after_the_switch_is_kept(self):
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "own_proton": True, "applied": 1, "tools": [VALVE, NEW]},
            [("0", NEW["name"])], [VALVE, NEW], request={"seq": 2, "valve": True, "dir": VALVE["dir"]})
        self.assertEqual(default, TOOL)
        self.assertEqual(mapping, {"0": TOOL})
        default, mapping, state = self.run_default(state, [("0", TOOL)], [VALVE, NEW])
        self.assertEqual(default, TOOL)
        self.assertEqual(mapping, {"0": TOOL})

    def test_a_replaced_build_moves_its_default_and_titles_to_the_newest(self):
        default, mapping, state = self.run_default(
            {"default": OLD["name"], "own_proton": True, "auto": {"42": OLD["name"]}, "tools": [VALVE, OLD, GE]},
            [("0", OLD["name"]), ("42", OLD["name"]), ("43", OLD["name"]), ("44", GE["name"]), ("45", TOOL)],
            [VALVE, NEW, GE], ["42", "43", "44", "45"])
        self.assertEqual(default, NEW["name"])
        self.assertEqual(mapping, {"0": NEW["name"], "42": NEW["name"], "43": NEW["name"], "44": GE["name"], "45": TOOL})
        self.assertEqual(state["auto"], {"42": NEW["name"]})

    def test_a_replaced_build_does_not_override_a_valve_default(self):
        default, mapping, _ = self.run_default(
            {"default": TOOL, "source": "app", "written": TOOL, "tools": [VALVE, OLD]}, [("0", TOOL), ("43", OLD["name"])], [VALVE, NEW], ["43"])
        self.assertEqual(default, TOOL)
        self.assertEqual(mapping, {"0": TOOL, "43": NEW["name"]})

    def test_nothing_changes_without_droiddeck_proton(self):
        default, mapping, state = self.run_default({"default": TOOL}, [("0", TOOL)], [VALVE, GE])
        self.assertEqual(default, TOOL)
        self.assertEqual(mapping, {"0": TOOL})
        self.assertNotIn("own_proton", state)

    def test_a_fresh_state_with_steam_on_proton_experimental_moves_to_the_newest_build(self):
        default, mapping, state = self.run_default({}, [("0", TOOL)], [VALVE, OLD, NEW])
        self.assertEqual((default, mapping), (NEW["name"], {"0": NEW["name"]}))
        default, mapping, state = self.run_default(state, [("0", NEW["name"])], [VALVE, OLD, NEW])
        self.assertEqual((default, state["source"]), (NEW["name"], "update"))

    def test_a_default_adopted_from_steam_by_an_earlier_build_recovers(self):
        default, mapping, state = self.run_default(
            {"default": TOOL, "source": "steam", "seq": 5, "own_proton": True, "tools": [VALVE, NEW]}, [("0", TOOL)], [VALVE, NEW])
        self.assertEqual((default, mapping, state["source"]), (NEW["name"], {"0": NEW["name"]}, "update"))
        self.assertNotIn("own_proton", state)

    def test_a_request_applied_without_a_change_still_moves_to_the_newest_build(self):
        for request in ({"seq": 5, "valve": True, "dir": VALVE["dir"]}, {"seq": 5, "valve": False, "dir": GE["dir"]}):
            default, mapping, state = self.run_default({"default": TOOL, "applied": 1}, [("0", TOOL)], [VALVE, NEW], request=request)
            self.assertEqual((default, mapping, state["applied"]), (NEW["name"], {"0": NEW["name"]}, 5))

    def test_a_default_that_is_not_installed_falls_back_without_counting_as_a_pick(self):
        default, mapping, state = self.run_default(
            {"default": GE["name"], "source": "app", "seq": 9, "written": GE["name"]}, [("0", GE["name"])], [VALVE])
        self.assertEqual((default, mapping), (TOOL, {"0": TOOL}))
        self.assertEqual((state["source"], state["seq"]), ("fallback", 9))
        default, _, state = self.run_default(state, [("0", TOOL)], [VALVE, NEW])
        self.assertEqual((default, state["source"]), (NEW["name"], "update"))

    def test_proton_experimental_asked_for_in_the_app_stays(self):
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "written": NEW["name"], "applied": 1}, [("0", NEW["name"])], [VALVE, NEW],
            request={"seq": 2, "valve": True, "dir": VALVE["dir"]})
        self.assertEqual((default, state["source"]), (TOOL, "app"))
        for catalog in ([VALVE, NEW], [VALVE, NEW, NEWER], [VALVE, NEWER]):
            default, mapping, state = self.run_default(state, [("0", TOOL)], catalog)
            self.assertEqual((default, mapping, state["source"]), (TOOL, {"0": TOOL}, "app"))

    def test_proton_experimental_picked_in_steam_stays(self):
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "written": NEW["name"], "source": "update"}, [("0", TOOL)], [VALVE, NEW])
        self.assertEqual((default, state["source"], state["written"]), (TOOL, "steam", TOOL))
        for catalog in ([VALVE, NEW], [VALVE, NEW, NEWER]):
            default, mapping, state = self.run_default(state, [("0", TOOL)], catalog)
            self.assertEqual((default, mapping, state["source"]), (TOOL, {"0": TOOL}, "steam"))

    def test_steam_echoing_the_written_default_is_not_a_pick(self):
        default, _, state = self.run_default(
            {"default": NEW["name"], "written": TOOL, "source": "update"}, [("0", TOOL)], [VALVE, NEW])
        self.assertEqual((default, state["source"]), (NEW["name"], "update"))

    def test_a_default_the_running_client_does_not_list_is_kept(self):
        state = {"default": NEW["name"], "written": NEW["name"], "seq": 1, "source": "update"}
        default, state = COMPAT["choose_default"](TOOL, state, {}, [VALVE, NEW], listed=[TOOL])
        self.assertEqual((default, state["default"], state["source"], state["seq"]), (TOOL, NEW["name"], "update", 1))
        default, state = COMPAT["choose_default"](GE["name"], dict(state, written=TOOL), {}, [VALVE, NEW, GE])
        self.assertEqual((default, state["source"]), (GE["name"], "steam"))

    def test_owned_shortcuts_follow_the_default_and_explicit_picks_stay(self):
        owned = ["3000000001", "3000000002", "3000000003", "3000000004"]
        catalog = [VALVE, NEW, GE, GE10]
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "written": NEW["name"], "source": "update", "auto": {}},
            [("0", NEW["name"]), ("3000000001", NEW["name"]), ("3000000002", TOOL), ("3000000003", GE["name"]),
             ("3000000004", NEW["name"]), ("42", GE["name"]), ("44", NEW["name"])],
            catalog, ["42", "44"] + owned, settle=False, owned=owned, games={"44": {"valve": False, "dir": GE["dir"]}})
        self.assertEqual(mapping, {"0": NEW["name"], "3000000001": NEW["name"], "3000000002": NEW["name"],
                                   "3000000003": GE["name"], "3000000004": NEW["name"], "42": GE["name"], "44": GE["name"]})
        mapping["3000000001"] = TOOL
        default, mapping, state = self.run_default(state, sorted(mapping.items()), catalog, ["42", "44"] + owned,
                                                   settle=False, owned=owned)
        self.assertEqual(mapping["3000000001"], TOOL)
        default, mapping, state = self.run_default(state, sorted(mapping.items()), catalog, ["42", "44"] + owned,
                                                   request={"seq": 1, "valve": False, "dir": GE10["dir"]})
        self.assertEqual(default, GE10["name"])
        self.assertEqual(mapping, {"0": GE10["name"], "3000000001": TOOL, "3000000002": GE10["name"],
                                   "3000000003": GE["name"], "3000000004": GE10["name"], "42": GE["name"], "44": GE["name"]})

    def test_proton_experimental_picked_for_a_game_in_steam_stays(self):
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "written": NEW["name"], "source": "update",
             "auto": {"42": NEW["name"], "43": NEW["name"], "45": NEW["name"]}},
            [("0", NEW["name"]), ("42", "proton_experimental"), ("43", NEW["name"]), ("45", TOOL)], [VALVE, NEW],
            ["42", "43", "44", "45"])
        self.assertEqual(default, NEW["name"])
        self.assertEqual(mapping, {"0": NEW["name"], "42": TOOL, "43": NEW["name"], "44": NEW["name"], "45": TOOL})
        self.assertEqual(state["auto"], {"43": NEW["name"], "44": NEW["name"]})
        self.assertTrue({"42", "45"} <= set(state["picked"]))
        default, mapping, state = self.run_default(state, sorted(mapping.items()), [VALVE, NEWER], ["42", "43", "44", "45"])
        self.assertEqual(default, NEWER["name"])
        self.assertEqual(mapping, {"0": NEWER["name"], "42": TOOL, "43": NEWER["name"], "44": NEWER["name"], "45": TOOL})

    def test_a_steam_pick_of_a_valve_proton_moves_to_the_build_made_from_it(self):
        catalog = [VALVE, VALVE_11, NEW]
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "written": NEW["name"], "source": "update", "auto": {"42": TOOL, "43": NEW["name"]},
             "picked": ["44"]},
            [("0", NEW["name"]), ("42", "proton-experimental-arm64"), ("43", "proton_11"), ("44", "proton_11-arm64"),
             ("45", "proton_9")], catalog, ["42", "43", "44", "45"])
        self.assertEqual(mapping, {"0": NEW["name"], "42": TOOL, "43": VALVE_11["name"], "44": VALVE_11["name"], "45": NEW["name"]})
        self.assertEqual(state["auto"], {"45": NEW["name"]})
        _, mapping, _ = self.run_default(state, sorted(mapping.items()), catalog, ["42", "43", "44", "45"],
                                         request={"seq": 1, "valve": False, "dir": GE["dir"]})
        self.assertEqual(mapping, {"0": NEW["name"], "42": TOOL, "43": VALVE_11["name"], "44": VALVE_11["name"], "45": NEW["name"]})

    def test_proton_experimental_picked_as_steams_default_stays(self):
        default, mapping, state = self.run_default(
            {"default": NEW["name"], "written": NEW["name"], "source": "update"}, [("0", "proton_experimental")], [VALVE, NEW])
        self.assertEqual((default, mapping, state["source"]), (TOOL, {"0": TOOL}, "steam"))
        default, mapping, state = self.run_default(state, [("0", TOOL)], [VALVE, NEW, NEWER])
        self.assertEqual((default, mapping), (TOOL, {"0": TOOL}))

    def test_titles_of_a_replaced_build_move_to_the_apps_build_not_a_newer_custom_one(self):
        custom = dict(NEW, name="mine", dir="DroidDeck-Proton 11-20.1")
        state = {"default": TOOL, "source": "app", "tools": [VALVE, OLD, custom], "auto": {"43": OLD["name"]}}
        picks = [("0", TOOL), ("42", OLD["name"]), ("44", "mine")]
        _, mapping, after = self.run_default(state, picks, [VALVE, NEW, custom], builds={"dirs": [NEW["dir"]]})
        self.assertEqual((mapping["42"], mapping["44"]), (NEW["name"], "mine"))
        self.assertNotIn(OLD["name"], after["auto"].values())
        for builds in (None, [], {"dirs": "x"}, {"dirs": ["DroidDeck-Proton 11-1.1"]}):
            _, mapping, _ = self.run_default(state, picks, [VALVE, NEW, custom], builds=builds)
            self.assertEqual((mapping["42"], mapping["44"]), ("mine", "mine"))

    def test_a_pick_made_after_the_automatic_one_survives_the_replacement(self):
        state = {"default": TOOL, "source": "app", "tools": [VALVE, OLD, NEW], "auto": {"42": OLD["name"], "43": OLD["name"]}}
        picks = [("0", TOOL), ("42", NEW["name"]), ("43", OLD["name"])]
        _, mapping, _ = self.run_default(state, picks, [VALVE, NEW], apps=("42", "43"), builds={"dirs": [NEW["dir"]]})
        self.assertEqual(mapping["42"], NEW["name"])
        self.assertNotEqual(mapping.get("43"), OLD["name"])

    def test_the_newest_build_is_found_by_version(self):
        newest, gone = COMPAT["own_proton_moves"]({"tools": [OLD]}, [dict(NEW, name="a", dir="DroidDeck-Proton 11-9.10"), dict(NEW, name="b", dir="DroidDeck-Proton 11-11.1")])
        self.assertEqual(newest, "b")
        self.assertEqual(gone, {OLD["name"]})

    def test_an_x86_64_build_never_becomes_the_automatic_default(self):
        default, mapping, state = self.run_default(
            {"default": TOOL, "auto": {"42": TOOL}}, [("0", TOOL), ("42", TOOL)], [VALVE, NEW, X86], ["42"])
        self.assertEqual((default, mapping["0"]), (NEW["name"], NEW["name"]))
        default, mapping, _ = self.run_default({"default": TOOL}, [("0", TOOL)], [VALVE, X86])
        self.assertEqual((default, mapping), (TOOL, {"0": TOOL}))

    def test_an_automatic_x86_64_default_moves_back_to_arm64(self):
        default, mapping, state = self.run_default(
            {"default": X86["name"], "written": X86["name"], "source": "update"}, [("0", X86["name"])], [VALVE, NEW, X86])
        self.assertEqual((default, mapping, state["source"]), (NEW["name"], {"0": NEW["name"]}, "update"))
        default, mapping, _ = self.run_default(
            {"default": X86["name"], "written": X86["name"], "source": "update"}, [("0", X86["name"])], [VALVE, X86])
        self.assertEqual((default, mapping), (TOOL, {"0": TOOL}))

    def test_titles_an_older_app_moved_to_the_x86_64_build_return_to_arm64(self):
        arm = dict(NEW, name="DroidDeck-Proton-11-14.2", display="DroidDeck-Proton 11-14.2", dir="DroidDeck-Proton 11-14.2")
        unflagged = {k: v for k, v in X86.items() if k != "x86_64"}
        left = {"default": X86["name"], "written": X86["name"], "source": "update", "owned": ["2596113170"],
                "own_builds": [arm["name"], X86["name"]], "tools": [VALVE, unflagged],
                "auto": {"42": X86["name"], "2596113170": X86["name"]}}
        mapping = [("0", X86["name"]), ("42", X86["name"]), ("2596113170", X86["name"]), ("44", X86["name"]), ("45", GE["name"])]
        default, mapping, state = self.run_default(left, mapping, [VALVE, X86, GE], ["42", "44", "45"])
        self.assertEqual(default, TOOL)
        self.assertEqual(mapping, {"0": TOOL, "42": TOOL, "2596113170": TOOL, "44": X86["name"], "45": GE["name"]})
        default, mapping, state = self.run_default(state, [(app, name) for app, name in mapping.items()], [VALVE, arm, X86, GE],
                                                   ["42", "44", "45"])
        self.assertEqual(default, arm["name"])
        self.assertEqual(mapping, {"0": arm["name"], "42": arm["name"], "2596113170": arm["name"], "44": X86["name"], "45": GE["name"]})

    def test_an_x86_64_default_the_user_picked_is_kept(self):
        for source in ("app", "steam"):
            default, mapping, _ = self.run_default(
                {"default": X86["name"], "written": X86["name"], "source": source}, [("0", X86["name"])], [VALVE, NEW, X86])
            self.assertEqual((default, mapping), (X86["name"], {"0": X86["name"]}))

    def test_a_request_for_the_automatic_x86_64_default_keeps_it(self):
        default, mapping, state = self.run_default(
            {"default": X86["name"], "written": X86["name"], "source": "update", "applied": 1}, [("0", X86["name"])],
            [VALVE, NEW, X86], request={"seq": 2, "name": X86["name"]})
        self.assertEqual((default, mapping, state["source"]), (X86["name"], {"0": X86["name"]}, "app"))
        default, mapping, state = self.run_default(state, [("0", X86["name"])], [VALVE, NEW, X86],
                                                   request={"seq": 2, "name": X86["name"]})
        self.assertEqual((default, mapping, state["source"]), (X86["name"], {"0": X86["name"]}, "app"))

    def test_x86_64_layouts_are_marked_in_the_catalog(self):
        with tempfile.TemporaryDirectory() as tmp:
            tools = Path(tmp) / "compatibilitytools.d"
            for entry, arm in (("DroidDeck-Proton 11-14.2 x86-64", False), ("DroidDeck-Proton 11-14.2", True)):
                (tools / entry / "files" / "lib" / "wine" / ("aarch64-unix" if arm else "x86_64-unix")).mkdir(parents=True)
                if arm:
                    (tools / entry / "files" / "bin-arm64").mkdir()
                (tools / entry / COMPAT["EXTRA_WRAPPER"]).write_text("")
            catalog = {t["dir"]: t for t in COMPAT["tool_catalog"](tmp) if not t["valve"]}
            self.assertTrue(catalog["DroidDeck-Proton 11-14.2 x86-64"].get("x86_64"))
            self.assertNotIn("x86_64", catalog["DroidDeck-Proton 11-14.2"])
            newest, _ = COMPAT["own_proton_moves"]({}, list(catalog.values()))
            self.assertEqual(newest, catalog["DroidDeck-Proton 11-14.2"]["name"])


if __name__ == "__main__":
    unittest.main()
