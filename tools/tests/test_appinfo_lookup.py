import contextlib
import gc
import io
import json
import os
from pathlib import Path
import runpy
import struct
import sys
import tempfile
import unittest
from unittest import mock
import weakref


BIN = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin"
SOURCE = BIN / "steam-compatibility"
COMPAT = runpy.run_path(str(SOURCE))
RUN = runpy.run_path(str(BIN / "droiddeck-proton-run"))["main"].__globals__
APPINFO = runpy.run_path(str(Path(__file__).with_name("test_droiddeck_fex.py")))["AppInfoTest"].appinfo
FORMATS = (0x07564427, 0x07564428, 0x07564429)


def entry(name):
    return {
        "common": {"type": "Game", "oslist": "windows,linux", "osarch": "64",
                   "steam_deck_compatibility": {"configuration": {"recommended_runtime": "proton_experimental"}}},
        "config": {"launch": {
            "0": {"executable": name + ".exe", "arguments": "--profile default", "workingdir": ".",
                  "type": "default", "config": {"oslist": "windows"}},
            "1": {"executable": name + ".x86_64", "config": {"oslist": "linux"}},
        }},
    }


@contextlib.contextmanager
def decoded_sections():
    calls = []
    previous = sys.getprofile()

    def profile(frame, event, _arg):
        if event == "call" and frame.f_code.co_name == "section" and frame.f_code.co_filename == str(SOURCE):
            calls.append(1)

    sys.setprofile(profile)
    try:
        yield calls
    finally:
        sys.setprofile(previous)


class AppInfoLookupTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.path = Path(self.temp.name) / "appinfo.vdf"
        COMPAT["APPINFO_CACHE"].clear()
        self.addCleanup(COMPAT["APPINFO_CACHE"].clear)

    def write(self, records, magic=FORMATS[-1]):
        self.path.write_bytes(APPINFO(records, magic))

    def lookup(self, wanted=None):
        return COMPAT["appinfo_entries"](str(self.path), wanted=wanted)

    def test_full_lookup_releases_the_input_without_cyclic_collection(self):
        class Buffer(bytearray):
            pass

        class Reader(io.BytesIO):
            def read(self):
                data = Buffer(super().read())
                self.buffer_ref = weakref.ref(data)
                return data

        self.write({1: entry("One"), 2: entry("Two")})
        for partial in (False, True):
            with self.subTest(partial=partial):
                COMPAT["APPINFO_CACHE"].clear()
                source = Reader(self.path.read_bytes())
                enabled = gc.isenabled()
                gc.disable()
                try:
                    with mock.patch("builtins.open", return_value=source):
                        if partial:
                            self.lookup({"1"})
                            self.assertIsNotNone(source.buffer_ref())
                        self.assertEqual(set(self.lookup()), {"1", "2"})
                        self.assertIsNone(source.buffer_ref())
                finally:
                    if enabled:
                        gc.enable()

    def test_requested_metadata_matches_complete_results_in_each_format(self):
        for magic in FORMATS:
            for wanted in ({"1"}, {"2", "3"}, {"9"}, {"1", "9"}, set()):
                with self.subTest(magic=magic, wanted=wanted):
                    self.write({1: entry("One"), 2: entry("Two"), 3: entry("Three")}, magic)
                    COMPAT["APPINFO_CACHE"].clear()
                    full = self.lookup()
                    COMPAT["APPINFO_CACHE"].clear()
                    selected = self.lookup(wanted)
                    self.assertEqual(selected, {app: full[app] for app in wanted if app in full})
                    if "1" in selected:
                        self.assertEqual(selected["1"]["oslist"], {"windows", "linux"})
                        self.assertEqual(selected["1"]["launch"], ["one.exe", "one.x86_64"])
                        self.assertEqual(selected["1"]["launch_options"][0]["arguments"], "--profile default")

    def test_partial_then_complete_query_returns_every_entry(self):
        self.write({1: entry("One"), 2: entry("Two"), 3: entry("Three")})
        first = self.lookup({"1"})
        self.assertIsInstance(COMPAT["APPINFO_CACHE"][str(self.path)][3], bytes)
        with mock.patch("builtins.open", side_effect=AssertionError("snapshot must be reused")):
            full = self.lookup()
            self.assertEqual(set(full), {"1", "2", "3"})
            self.assertEqual(full["1"], first["1"])
            self.assertEqual(self.lookup({"2"}), {"2": full["2"]})
        self.assertIsNone(COMPAT["APPINFO_CACHE"][str(self.path)][3])

    def test_complete_then_partial_query_uses_the_complete_cache(self):
        self.write({1: entry("One"), 2: entry("Two")})
        full = self.lookup()
        with mock.patch("builtins.open", side_effect=AssertionError("cached lookup must not open the file")):
            with decoded_sections() as calls:
                self.assertEqual(self.lookup({"2"}), {"2": full["2"]})
                self.assertEqual(self.lookup({"9"}), {})
            self.assertEqual(calls, [])

    def test_partial_hits_missing_ids_and_overlapping_queries_are_cached(self):
        self.write({1: entry("One"), 2: entry("Two"), 3: entry("Three")})
        one = self.lookup({"1"})
        with mock.patch("builtins.open", side_effect=AssertionError("partial snapshot must be reused")):
            with decoded_sections() as calls:
                two = self.lookup({"2"})
            self.assertTrue(calls)
            with decoded_sections() as calls:
                self.assertEqual(self.lookup({"1", "2"}), {**one, **two})
                self.assertEqual(self.lookup({"9"}), {})
                self.assertEqual(self.lookup({"1", "9"}), one)
            self.assertEqual(calls, [])
            with decoded_sections() as calls:
                three = self.lookup({"2", "3"})
            self.assertTrue(calls)
            self.assertEqual(set(three), {"2", "3"})
            with decoded_sections() as calls:
                self.assertEqual(self.lookup({"3"}), {"3": three["3"]})
            self.assertEqual(calls, [])

    def test_partial_queries_share_one_snapshot_until_the_stamp_changes(self):
        self.write({1: entry("OldOne"), 2: entry("OldTwo")})
        old_stamp = self.path.stat().st_mtime_ns
        old_one = self.lookup({"1"})
        self.write({1: entry("NewOne"), 2: entry("NewTwo"), 3: entry("NewThree")})
        os.utime(self.path, ns=(old_stamp, old_stamp))
        with mock.patch("builtins.open", side_effect=AssertionError("must not mix snapshots")):
            old_two = self.lookup({"2"})
            self.assertEqual(old_two["2"]["launch"][0], "oldtwo.exe")
            full = self.lookup()
            self.assertEqual(set(full), {"1", "2"})
            self.assertEqual(full["1"], old_one["1"])
        os.utime(self.path, ns=(old_stamp + 1_000_000_000, old_stamp + 1_000_000_000))
        self.assertEqual(self.lookup({"1"})["1"]["launch"][0], "newone.exe")
        self.assertEqual(self.lookup()["3"]["launch"][0], "newthree.exe")

    def test_file_changes_invalidate_partial_complete_and_missing_entries(self):
        for complete in (False, True):
            with self.subTest(complete=complete):
                COMPAT["APPINFO_CACHE"].clear()
                self.write({1: entry("Old")})
                self.lookup(None if complete else {"1", "2"})
                stamp = self.path.stat().st_mtime_ns
                self.write({1: entry("New"), 2: entry("Added")})
                os.utime(self.path, ns=(stamp + 1_000_000_000, stamp + 1_000_000_000))
                selected = self.lookup({"1", "2"})
                self.assertEqual(selected["1"]["launch"][0], "new.exe")
                self.assertEqual(selected["2"]["launch"][0], "added.exe")

    def test_duplicate_records_keep_the_last_valid_metadata_in_all_formats(self):
        for magic in FORMATS:
            for corrupt_last in (False, True):
                with self.subTest(magic=magic, corrupt_last=corrupt_last):
                    self.write([(1, entry("First")), (2, entry("Other")),
                                (1, entry("Last")), (1, entry("Final"))], magic)
                    if corrupt_last:
                        data = bytearray(self.path.read_bytes())
                        offset = 16 if magic == 0x07564429 else 8
                        payload = None
                        while offset + 8 <= len(data):
                            app, size = struct.unpack_from("<II", data, offset)
                            if app == 0:
                                break
                            if app == 1:
                                payload = offset + 8 + (60 if magic >= 0x07564428 else 40)
                            offset += 8 + size
                        assert payload is not None
                        data[payload] = 0xFF
                        self.path.write_bytes(data)
                    COMPAT["APPINFO_CACHE"].clear()
                    full = self.lookup()
                    COMPAT["APPINFO_CACHE"].clear()
                    selected = self.lookup({"1"})
                    self.assertEqual(selected, {"1": full["1"]})
                    self.assertEqual(selected["1"]["launch"][0], "last.exe" if corrupt_last else "final.exe")

    def test_requested_steam_play_manifest_keeps_extended_mappings(self):
        manifests = COMPAT["STEAM_PLAY_MANIFESTS"]
        record = {"common": {"type": "Tool"}, "extended": {"app_mappings": {
            "0": {"appid": "42", "tool": "proton_experimental"},
        }}}
        for magic in FORMATS:
            with self.subTest(magic=magic):
                COMPAT["APPINFO_CACHE"].clear()
                self.write({1: entry("One"), manifests: record}, magic)
                self.assertEqual(self.lookup({str(manifests)})[str(manifests)]["app_mappings"],
                                 {"42": "proton_experimental"})

    def test_empty_requests_do_not_read_or_stat_the_file(self):
        with mock.patch("builtins.open", side_effect=AssertionError("no file should be read")):
            with mock.patch.object(COMPAT["os"], "stat", side_effect=AssertionError("no stat is needed")):
                self.assertEqual(self.lookup(set()), {})
        self.assertEqual(COMPAT["APPINFO_CACHE"], {})

    def test_missing_and_invalid_files_keep_empty_results(self):
        self.assertEqual(self.lookup({"1"}), {})
        for data in (b"", b"\x29", struct.pack("<II", 0, 1),
                     struct.pack("<IIqI", 0x07564429, 1, 16, 1)):
            with self.subTest(data=data):
                self.path.write_bytes(data)
                COMPAT["APPINFO_CACHE"].clear()
                self.assertEqual(self.lookup({"1"}), {})
                self.assertEqual(self.lookup(), {})

    def test_unrelated_records_are_not_structurally_decoded(self):
        counts = []
        for magic in FORMATS:
            for count in (16, 512):
                with self.subTest(magic=magic, count=count):
                    self.write({app: entry("Game" + str(app)) for app in range(1, count + 1)}, magic)
                    COMPAT["APPINFO_CACHE"].clear()
                    with decoded_sections() as calls:
                        result = self.lookup({str(count)})
                    self.assertEqual(set(result), {str(count)})
                    self.assertGreater(len(calls), 0)
                    self.assertLessEqual(len(calls), 16)
                    counts.append(len(calls))
        self.assertEqual(len(set(counts)), 1)


class LaunchLookupTest(unittest.TestCase):
    def test_launch_resolution_and_membership_decode_only_the_target(self):
        for magic in FORMATS:
            with self.subTest(magic=magic), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp) / "Steam"
                cache = root / "appcache/appinfo.vdf"
                cache.parent.mkdir(parents=True)
                cache.write_bytes(APPINFO({app: entry("Game" + str(app)) for app in range(1, 129)}, magic))
                install = root / "steamapps/common/Fixture"
                install.mkdir(parents=True)
                program = install / "Game128.exe"
                program.write_bytes(b"MZ")
                (root / "steamapps/appmanifest_128.acf").write_text(
                    '"AppState" { "appid" "128" "installdir" "Fixture" }')
                COMPAT["APPINFO_CACHE"].clear()
                with mock.patch.dict(RUN, _compat=COMPAT, EXTRA_LIBRARIES=()):
                    with decoded_sections() as calls:
                        target, selected, args = RUN["steam_launch"]("128", str(root))
                    self.assertLessEqual(len(calls), 16)
                    self.assertEqual(target.appid, "128")
                    self.assertEqual(selected, str(program))
                    self.assertEqual(args, ["--profile", "default"])
                    self.assertEqual(target.start, str(install))
                    with decoded_sections() as calls:
                        self.assertTrue(RUN["steam_launches"](target, str(program), str(root)))
                        self.assertFalse(RUN["steam_launches"](target, str(install / "other.exe"), str(root)))
                    self.assertEqual(calls, [])
                COMPAT["APPINFO_CACHE"].clear()


def build_rich_appinfo(records, magic=0x07564429):
    """Build an appinfo.vdf supporting dict(0), str(1), int32(2), and uint64(7) values."""
    strings = []
    index = {}

    def key_bytes(name):
        if magic != 0x07564429:
            return name.encode("utf-8") + b"\0"
        idx = index.get(name)
        if idx is None:
            idx = len(strings)
            strings.append(name)
            index[name] = idx
        return struct.pack("<I", idx)

    def encode_dict(items):
        out = bytearray()
        for name, value in items.items():
            if isinstance(value, dict):
                out += b"\x00" + key_bytes(name) + encode_dict(value)
            elif isinstance(value, tuple) and len(value) == 2 and value[0] in (2, 7):
                tag, num = value
                fmt = "<i" if tag == 2 else "<Q"
                out += bytes([tag]) + key_bytes(name) + struct.pack(fmt, num)
            else:
                out += b"\x01" + key_bytes(name) + str(value).encode("utf-8") + b"\0"
        out += b"\x08"
        return bytes(out)

    body = bytearray()
    header = struct.pack("<IIQ", 2, 0, 0) + b"\0" * 20 + struct.pack("<I", 1) + (
        b"\0" * 20 if magic >= 0x07564428 else b""
    )
    items = records.items() if isinstance(records, dict) else records
    for app, rec in items:
        payload = encode_dict({"appinfo": rec})
        body += struct.pack("<II", app, len(header) + len(payload)) + header + payload
    body += struct.pack("<I", 0)
    if magic != 0x07564429:
        return struct.pack("<II", magic, 1) + bytes(body)
    table_at = 16 + len(body)
    table = struct.pack("<I", len(strings)) + b"".join(s.encode("utf-8") + b"\0" for s in strings)
    return struct.pack("<IIq", magic, 1, table_at) + bytes(body) + table


def reference_full_parse(data):
    """Unoptimized full-tree reference parser mirroring the pre-optimization logic."""
    if len(data) < 8:
        return {}
    magic = struct.unpack_from("<I", data, 0)[0]
    if magic not in FORMATS:
        return {}
    offset = 8
    strings = None
    try:
        if magic == 0x07564429:
            table = struct.unpack_from("<q", data, offset)[0]
            offset += 8
            count = struct.unpack_from("<I", data, table)[0]
            pos = table + 4
            strings = []
            for _ in range(count):
                end = data.index(b"\0", pos)
                strings.append(data[pos:end].decode("utf-8", "replace"))
                pos = end + 1
    except (ValueError, IndexError, struct.error):
        return {}
    header = 4 + 4 + 8 + 20 + 4 + (20 if magic >= 0x07564428 else 0)

    def read_sec(pos):
        out = {}
        while True:
            kind = data[pos]
            pos += 1
            if kind == 8:
                return out, pos
            if strings is not None:
                key = strings[struct.unpack_from("<I", data, pos)[0]]
                pos += 4
            else:
                end = data.index(b"\0", pos)
                key = data[pos:end].decode("utf-8", "replace")
                pos = end + 1
            if kind == 0:
                out[key], pos = read_sec(pos)
            elif kind == 1:
                end = data.index(b"\0", pos)
                out[key] = data[pos:end].decode("utf-8", "replace")
                pos = end + 1
            elif kind == 2:
                out[key] = struct.unpack_from("<i", data, pos)[0]
                pos += 4
            elif kind == 7:
                out[key] = struct.unpack_from("<Q", data, pos)[0]
                pos += 8
            else:
                raise ValueError("unknown type %d" % kind)

    found = {}
    while offset + 8 <= len(data):
        app, size = struct.unpack_from("<II", data, offset)
        if app == 0:
            break
        start = offset + 8
        offset = start + size
        try:
            info = read_sec(start + header)[0].get("appinfo", {})
        except (ValueError, IndexError, struct.error):
            continue
        if not isinstance(info, dict):
            continue
        found[str(app)] = COMPAT["_build_appinfo_entry"](app, info)
    return found


class AppInfoEquivalenceAndPlatformsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.path = self.root / "appinfo.vdf"
        self.cache_home = self.root / "xdg-cache"
        patcher = mock.patch.dict(os.environ, XDG_CACHE_HOME=str(self.cache_home))
        patcher.start()
        self.addCleanup(patcher.stop)
        COMPAT["APPINFO_CACHE"].clear()
        self.addCleanup(COMPAT["APPINFO_CACHE"].clear)

    def rich_records(self):
        manifests = COMPAT["STEAM_PLAY_MANIFESTS"]
        return {
            10: {
                "appid": (2, 10),
                "common": {
                    "name": "Alpha",
                    "type": "Game",
                    "oslist": "windows, linux",
                    "osarch": "64",
                    "metacritic_score": (2, -5),
                    "store_tags": {"0": "19", "1": "21"},
                    "steam_deck_compatibility": {
                        "category": (2, 3),
                        "configuration": {"recommended_runtime": "proton_experimental", "extra": (7, 1 << 40)},
                    },
                },
                "config": {
                    "installdir": "AlphaDir",
                    "contenttype": (2, 3),
                    "launch": {
                        "0": {"executable": "bin\\Alpha.exe", "arguments": "--fast", "workingdir": "bin",
                              "type": "default", "config": {"oslist": "windows"}},
                        "1": {"executable": "alpha.x86_64", "config": {"oslist": "linux", "betakey": "beta"}},
                    },
                },
                "depots": {
                    "11": {
                        "maxsize": (7, 1 << 35),
                        "depotfromapp": (2, 10),
                        "manifests": {"public": {"gid": "1234567890123456789", "size": (2, 999)}},
                    },
                    "branches": {"public": {"buildid": (2, 42)}},
                },
                "ufs": {"quota": (2, 1048576), "savefiles": {"0": {"path": "saves", "recursive": (2, 1)}}},
                "localization": {"english": {"title": "Alpha"}},
                "billing": {"type": (2, 1)},
                "extended": {"developer": "Studio", "app_mappings": {"0": {"appid": "99", "tool": "ignored"}}},
            },
            20: {
                "appid": (2, 20),
                "common": {"name": "Tool20", "type": "Tool", "oslist": "linux", "osarch": "arm64"},
                "config": {"installdir": "Tool20Dir"},
                "depots": {"21": {"size": (7, 5000000000)}},
            },
            manifests: {
                "appid": (2, manifests),
                "common": {"name": "Steam Play Manifests", "type": "Config"},
                "extended": {
                    "app_mappings": {
                        "0": {"appid": "10", "tool": "proton_experimental"},
                        "1": {"appid": (2, 20), "tool": "proton_11"},
                    },
                },
            },
        }

    def test_selective_parser_matches_reference_across_all_magics_and_types(self):
        records = self.rich_records()
        for magic in FORMATS:
            with self.subTest(magic=magic):
                blob = build_rich_appinfo(records, magic)
                self.path.write_bytes(blob)
                expected = reference_full_parse(blob)
                COMPAT["APPINFO_CACHE"].clear()
                actual = COMPAT["appinfo_entries"](str(self.path))
                self.assertEqual(actual, expected)
                self.assertNotIn("app_mappings", actual["10"])
                self.assertEqual(actual[str(COMPAT["STEAM_PLAY_MANIFESTS"])]["app_mappings"],
                                 {"10": "proton_experimental", "20": "proton_11"})

    def test_corrupt_type_tag_inside_skipped_depots_subtree_skips_entry(self):
        for magic in FORMATS:
            with self.subTest(magic=magic):
                records = self.rich_records()
                blob = bytearray(build_rich_appinfo(records, magic))
                # Corrupt the type tag right before the uint64 value inside app 10's depots
                marker = struct.pack("<Q", 1 << 35)
                idx = blob.index(marker)
                # Key precedes value: 4 bytes for v29, or "maxsize\0" (8 bytes) for v27/v28
                key_len = 4 if magic == 0x07564429 else len(b"maxsize\0")
                tag_pos = idx - key_len - 1
                self.assertEqual(blob[tag_pos], 7)
                blob[tag_pos] = 0xFE
                self.path.write_bytes(bytes(blob))
                expected = reference_full_parse(bytes(blob))
                self.assertNotIn("10", expected)
                self.assertIn("20", expected)
                COMPAT["APPINFO_CACHE"].clear()
                actual = COMPAT["appinfo_entries"](str(self.path))
                self.assertEqual(actual, expected)

    def test_truncated_v29_string_table_returns_empty(self):
        blob = build_rich_appinfo(self.rich_records(), 0x07564429)
        self.path.write_bytes(blob[:-3])
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(COMPAT["appinfo_entries"](str(self.path)), {})
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(COMPAT["appinfo_entries"](str(self.path), wanted={"10"}), {})

    def test_appinfo_platforms_honors_wanted_and_skips_unrelated_apps(self):
        records = {app: {"common": {"name": "G%d" % app, "type": "Game", "oslist": "linux", "osarch": "64"},
                         "depots": {"1": {"size": (7, 1 << 34)}}}
                   for app in range(1, 101)}
        self.path.write_bytes(build_rich_appinfo(records, 0x07564429))
        COMPAT["APPINFO_CACHE"].clear()
        with decoded_sections() as calls:
            platforms = COMPAT["appinfo_platforms"](str(self.path), {"42", "999"})
        self.assertEqual(platforms, {"42": ({"linux"}, "64", "game")})
        self.assertGreater(len(calls), 0)
        self.assertLessEqual(len(calls), 8)
        # Missing / non-numeric / non-ASCII digit / leading-zero / >uint32 / oversized IDs return empty without decoding
        COMPAT["APPINFO_CACHE"].clear()
        with decoded_sections() as calls:
            self.assertEqual(
                COMPAT["appinfo_platforms"](str(self.path), {"042", "abc", "\u00b2", "4294967296", "9" * 5000, "999"}), {})
        self.assertEqual(calls, [])
        # Oversized ID alongside a valid ID ignores the oversized string without raising ValueError
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(
            COMPAT["appinfo_platforms"](str(self.path), {"42", "9" * 5000}),
            {"42": ({"linux"}, "64", "game")})
        # Single-use iterator for wanted must not be consumed twice
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(COMPAT["appinfo_platforms"](str(self.path), iter(["42"])),
                         {"42": ({"linux"}, "64", "game")})
        # wanted=None returns all apps
        COMPAT["APPINFO_CACHE"].clear()
        all_platforms = COMPAT["appinfo_platforms"](str(self.path))
        self.assertEqual(len(all_platforms), 100)
        self.assertEqual(all_platforms["42"], ({"linux"}, "64", "game"))

    def test_corrupt_v29_key_index_inside_skipped_depots_subtree_skips_entry(self):
        blob = bytearray(build_rich_appinfo(self.rich_records(), 0x07564429))
        marker = struct.pack("<Q", 1 << 35)
        idx = blob.index(marker)
        # 4-byte v29 string table key index immediately precedes the uint64 value
        blob[idx - 4:idx] = struct.pack("<I", 0xFFFFFFFF)
        self.path.write_bytes(bytes(blob))
        expected = reference_full_parse(bytes(blob))
        self.assertNotIn("10", expected)
        self.assertIn("20", expected)
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(COMPAT["appinfo_entries"](str(self.path)), expected)


class AppInfoDiskCacheTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.path = self.root / "appinfo.vdf"
        self.cache_home = self.root / "xdg-cache"
        patcher = mock.patch.dict(os.environ, XDG_CACHE_HOME=str(self.cache_home))
        patcher.start()
        self.addCleanup(patcher.stop)
        COMPAT["APPINFO_CACHE"].clear()
        self.addCleanup(COMPAT["APPINFO_CACHE"].clear)

    def write(self, records, magic=0x07564429):
        self.path.write_bytes(APPINFO(records, magic))

    def cache_file(self):
        return Path(COMPAT["appinfo_cache_path"](str(self.path)))

    def test_full_scan_writes_disk_cache_and_fresh_process_hits_without_decoding(self):
        self.write({1: entry("One"), 2: entry("Two"), 3: entry("Three")})
        first = COMPAT["appinfo_entries"](str(self.path))
        self.assertTrue(self.cache_file().is_file())
        real_open = open

        class NoFullRead:
            def __init__(self, f, msg):
                self._f = f
                self._msg = msg

            def fileno(self):
                return self._f.fileno()

            def read(self, *args, **kwargs):
                raise AssertionError(self._msg)

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return self._f.__exit__(*args)

        # Simulate a fresh process by clearing in-memory cache
        COMPAT["APPINFO_CACHE"].clear()
        with mock.patch("builtins.open", side_effect=lambda p, *a, **kw: NoFullRead(
                real_open(p, *a, **kw), "disk cache hit must not read appinfo.vdf")):
            with decoded_sections() as calls:
                second = COMPAT["appinfo_entries"](str(self.path))
            self.assertEqual(calls, [])
            self.assertEqual(second, first)
        # Fresh process targeted lookup also hits the full disk cache
        COMPAT["APPINFO_CACHE"].clear()
        with mock.patch("builtins.open", side_effect=lambda p, *a, **kw: NoFullRead(
                real_open(p, *a, **kw), "targeted lookup must hit full disk cache")):
            with decoded_sections() as calls:
                targeted = COMPAT["appinfo_entries"](str(self.path), wanted={"2", "99"})
            self.assertEqual(calls, [])
            self.assertEqual(targeted, {"2": first["2"]})

    def test_partial_miss_never_writes_or_poisons_disk_cache(self):
        self.write({1: entry("One"), 2: entry("Two")})
        selected = COMPAT["appinfo_entries"](str(self.path), wanted={"1"})
        self.assertEqual(set(selected), {"1"})
        self.assertFalse(self.cache_file().exists())
        COMPAT["APPINFO_CACHE"].clear()
        full = COMPAT["appinfo_entries"](str(self.path))
        self.assertEqual(set(full), {"1", "2"})
        self.assertTrue(self.cache_file().is_file())

    def test_partial_then_full_in_same_process_promotes_disk_cache(self):
        self.write({1: entry("One"), 2: entry("Two")})
        selected = COMPAT["appinfo_entries"](str(self.path), wanted={"1"})
        self.assertEqual(set(selected), {"1"})
        self.assertFalse(self.cache_file().exists())
        # Promote partial snapshot to full scan in the same process
        full = COMPAT["appinfo_entries"](str(self.path))
        self.assertEqual(set(full), {"1", "2"})
        self.assertTrue(self.cache_file().is_file())
        # Fresh process hits the promoted disk cache without decoding
        COMPAT["APPINFO_CACHE"].clear()
        with decoded_sections() as calls:
            self.assertEqual(COMPAT["appinfo_entries"](str(self.path)), full)
        self.assertEqual(calls, [])

    def test_disk_cache_invalidates_on_size_mtime_ctime_inode_and_same_size_content_change(self):
        self.write({1: entry("Alpha")})
        COMPAT["appinfo_entries"](str(self.path))
        self.assertTrue(self.cache_file().is_file())
        # 1. Same-size, same-mtime in-place content mutation (caught by fingerprint & ctime_ns)
        st = self.path.stat()
        self.write({1: entry("Bravo")})
        os.utime(self.path, ns=(st.st_mtime_ns, st.st_mtime_ns))
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(COMPAT["appinfo_entries"](str(self.path))["1"]["launch"][0], "bravo.exe")
        # 2. Size change
        self.write({1: entry("Charlie"), 2: entry("Delta")})
        COMPAT["APPINFO_CACHE"].clear()
        self.assertEqual(set(COMPAT["appinfo_entries"](str(self.path))), {"1", "2"})
        # 3. Atomic replacement with identical bytes & restored mtime_ns (new inode, same size & fingerprint)
        raw_bytes = self.path.read_bytes()
        st = self.path.stat()
        tmp_vdf = self.root / "appinfo.vdf.new"
        tmp_vdf.write_bytes(raw_bytes)
        os.utime(tmp_vdf, ns=(st.st_mtime_ns, st.st_mtime_ns))
        tmp_vdf.replace(self.path)
        self.assertNotEqual(self.path.stat().st_ino, st.st_ino)
        COMPAT["APPINFO_CACHE"].clear()
        with decoded_sections() as calls:
            self.assertEqual(set(COMPAT["appinfo_entries"](str(self.path))), {"1", "2"})
        self.assertTrue(calls)
        # 4. Changing only ino or only ctime_ns in cached JSON metadata forces a cache miss
        for field in ("ino", "ctime_ns"):
            with self.subTest(field=field):
                payload = json.loads(self.cache_file().read_text())
                payload[field] = payload[field] + 1
                self.cache_file().write_text(json.dumps(payload))
                COMPAT["APPINFO_CACHE"].clear()
                with decoded_sections() as calls:
                    self.assertEqual(set(COMPAT["appinfo_entries"](str(self.path))), {"1", "2"})
                self.assertTrue(calls)

    def test_corrupt_or_invalid_schema_disk_cache_recovers_cleanly(self):
        self.write({1: entry("One"), 2: entry("Two")})
        expected = COMPAT["appinfo_entries"](str(self.path))
        valid_payload = json.loads(self.cache_file().read_text())

        bad_entries_type = json.loads(json.dumps(valid_payload))
        bad_entries_type["entries"] = "bad"
        bad_key = json.loads(json.dumps(valid_payload))
        bad_key["entries"]["01"] = bad_key["entries"].pop("1")
        bad_nonnumeric = json.loads(json.dumps(valid_payload))
        bad_nonnumeric["entries"]["abc"] = bad_nonnumeric["entries"].pop("1")
        bad_oversized_key = json.loads(json.dumps(valid_payload))
        bad_oversized_key["entries"]["9" * 5000] = bad_oversized_key["entries"].pop("1")
        bad_launch_opt_null = json.loads(json.dumps(valid_payload))
        bad_launch_opt_null["entries"]["1"][7] = [None]
        bad_launch_opt_shape = json.loads(json.dumps(valid_payload))
        bad_launch_opt_shape["entries"]["1"][7] = [{"key": "0", "executable": 123}]

        deep_json = ("[" * 2000 + "]" * 2000).encode("utf-8")
        for bad in (
            b"{not-json",
            b'{"v": 999, "entries": {}}',
            json.dumps(bad_entries_type).encode("utf-8"),
            b"",
            deep_json,
            json.dumps(bad_key).encode("utf-8"),
            json.dumps(bad_nonnumeric).encode("utf-8"),
            json.dumps(bad_oversized_key).encode("utf-8"),
            json.dumps(bad_launch_opt_null).encode("utf-8"),
            json.dumps(bad_launch_opt_shape).encode("utf-8"),
        ):
            with self.subTest(bad=bad[:40]):
                self.cache_file().write_bytes(bad)
                COMPAT["APPINFO_CACHE"].clear()
                with decoded_sections() as calls:
                    actual = COMPAT["appinfo_entries"](str(self.path))
                self.assertTrue(calls)
                self.assertEqual(actual, expected)

    def test_fifo_cache_file_falls_back_without_blocking(self):
        if not hasattr(os, "mkfifo"):
            self.skipTest("mkfifo unavailable")
        self.write({1: entry("One")})
        cache_path = self.cache_file()
        cache_path.parent.mkdir(parents=True, exist_ok=True)
        os.mkfifo(cache_path)
        COMPAT["APPINFO_CACHE"].clear()
        with decoded_sections() as calls:
            result = COMPAT["appinfo_entries"](str(self.path))
        self.assertTrue(calls)
        self.assertEqual(result["1"]["launch"][0], "one.exe")

    def test_replaced_source_between_stat_and_open_does_not_reuse_stale_disk_cache(self):
        # > 64 KiB file where first & last 4 KiB stay identical when middle record changes
        pad_a = {"common": {"name": "A" * 5000}}
        pad_z = {"common": {"name": "Z" * 5000}}
        middle_a = {i: entry(f"Mid{i:04d}A") for i in range(2, 400)}
        middle_b = {i: entry(f"Mid{i:04d}A") for i in range(2, 400)}
        middle_b[200] = entry("Mid0200B")
        self.write({1: pad_a, **middle_a, 999: pad_z})
        self.assertGreater(self.path.stat().st_size, 65536)
        initial = COMPAT["appinfo_entries"](str(self.path))
        self.assertEqual(initial["200"]["launch"][0], "mid0200a.exe")
        st_a = self.path.stat()

        # Prepare replacement file B with identical size & sampled head/tail 4 KiB
        alt = self.root / "appinfo-b.vdf"
        alt.write_bytes(APPINFO({1: pad_a, **middle_b, 999: pad_z}, magic=0x07564429))
        self.assertEqual(alt.stat().st_size, st_a.st_size)
        os.utime(alt, ns=(st_a.st_mtime_ns, st_a.st_mtime_ns))

        # Simulate a stale os.stat(path) returning A while open() opens replacement B
        alt.replace(self.path)
        self.assertNotEqual(self.path.stat().st_ino, st_a.st_ino)
        COMPAT["APPINFO_CACHE"].clear()
        with mock.patch("os.stat", return_value=st_a), decoded_sections() as calls:
            reloaded = COMPAT["appinfo_entries"](str(self.path))
        self.assertTrue(calls)
        self.assertEqual(reloaded["200"]["launch"][0], "mid0200b.exe")

    def test_readonly_cache_dir_falls_back_silently(self):
        self.write({1: entry("One")})
        ro_dir = self.root / "readonly-cache"
        ro_dir.mkdir()
        (ro_dir / "droiddeck").mkdir()
        ro_dir.chmod(0o555)
        self.addCleanup(lambda: ro_dir.chmod(0o755))
        with mock.patch.dict(os.environ, XDG_CACHE_HOME=str(ro_dir)), \
             mock.patch("tempfile.mkstemp", side_effect=PermissionError) as mkstemp:
            COMPAT["APPINFO_CACHE"].clear()
            result = COMPAT["appinfo_entries"](str(self.path))
        mkstemp.assert_called_once()
        self.assertEqual(result["1"]["launch"][0], "one.exe")


if __name__ == "__main__":
    unittest.main()
