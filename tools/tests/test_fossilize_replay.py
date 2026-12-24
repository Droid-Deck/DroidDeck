"""Set FOSSILIZE_CLI to the host CLI build directory and use glslc and a Vulkan 1.3 ICD.

Set CAP_DRIVER to a Mesa Vulkan driver library to test a GPU with an older API version than the recording.
"""
import json
import os
from pathlib import Path
import re
import shutil
import signal
import struct
import subprocess
import tempfile
import time
import unittest
import zlib


def set_profile(archive, minor, key, application=None):
    data = archive.read_bytes()
    assert data[:16] == b"\x81FOSSILIZEDB\0\0\0\x06"
    assert int(data[16:40], 16) == 0
    length, encoding, _, _ = struct.unpack_from("<4I", data, 56)
    record = data[72:72 + length]
    profile = json.loads(zlib.decompress(record) if encoding == 2 else record)
    profile["applicationInfo"]["apiVersion"] = (1 << 22) | (minor << 12)
    if application is not None:
        profile["applicationInfo"]["applicationVersion"] = application
    record = json.dumps(profile).encode()
    # The first 24 hex digits select the resource tag. The next 16 determine replay order.
    entry = b"0" * 24 + f"{key:016x}".encode() + struct.pack("<4I", len(record), 1, zlib.crc32(record), len(record))
    archive.write_bytes(data[:16] + entry + record + data[72 + length:])


def add_sets(archive, used=0, empty=0, dynamic=0, flags=0):
    empty_set, dynamic_set = f"{0xe:016x}", f"{0xd:016x}"
    data = archive.read_bytes()
    output = data[:16]

    def write(key, record):
        nonlocal output
        record = json.dumps(record).encode()
        output += key + struct.pack("<4I", len(record), 1, zlib.crc32(record), len(record)) + record

    offset = 16
    while offset < len(data):
        length, encoding, _, _ = struct.unpack_from("<4I", data, offset + 40)
        end = offset + 56 + length
        key, record = data[offset:offset + 40], data[offset + 56:end]
        tag = int(key[:24], 16)
        if tag in (2, 3):
            state = json.loads(zlib.decompress(record) if encoding == 2 else record)
        if tag == 2:
            info = next(iter(state["setLayouts"].values()))
            for name, bindings in ((empty_set, []), (dynamic_set, [{**info["bindings"][0], "descriptorType": 8}])):
                write(key[:24] + name.encode(), {**state, "setLayouts": {name: {**info, "bindings": bindings}}})
        if tag == 3:
            for layout in state["pipelineLayouts"].values():
                layout["setLayouts"] += layout["setLayouts"][:1] * used + [empty_set] * empty + [dynamic_set] * dynamic
                layout["flags"] = flags
            write(key, state)
        else:
            output += data[offset:end]
        offset = end
    archive.write_bytes(output)


@unittest.skipUnless(os.environ.get("FOSSILIZE_CLI"), "requires a host Fossilize build")
class RecordedApplicationTest(unittest.TestCase):
    environment = {}

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.download = self.root / "steam_pipeline_cache.foz"
        self.local = self.root / "steamapprun_pipeline_cache.abc" / "steamapp_pipeline_cache.foz"
        self.local.parent.mkdir()
        self.synthesize(self.download, "1.1", 3)
        set_profile(self.download, 1, 1)
        self.synthesize(self.local, "1.3", 8)

    @staticmethod
    def synthesize(path, version, count, extension="", value="value"):
        shader = path.with_suffix(".spv")
        source = f"""#version 450
{extension}
layout(local_size_x=1) in;
layout(constant_id=0) const uint value=1;
layout(set=0,binding=0) buffer Data {{ uint result; }};
void main() {{ result = uint({value}); }}
"""
        subprocess.run(["glslc", "--target-env=vulkan" + version, "-fshader-stage=compute",
                        "-O", "-o", shader, "-"], input=source, text=True, check=True)
        synth = Path(os.environ["FOSSILIZE_CLI"]) / "fossilize-synth"
        subprocess.run([synth, "--comp", shader, "--spec", "0", "u32", "8",
                        "--multi-spec", "0", str(count - 1), "--output", path], check=True)

    def run_replay(self, *files, timeout=8, **environment):
        tool = Path(os.environ["FOSSILIZE_CLI"]) / "fossilize-replay"
        args = [tool, "--progress", "--num-threads", "2", "--timeout-seconds", str(timeout),
                "--replayer-cache", self.root / "replayed", *files]
        return subprocess.run(args, env=dict(os.environ, MESA_SHADER_CACHE_DIR=str(self.root),
                                             **{**self.environment, **environment}),
                              text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30)

    def cache_entries(self):
        return {str(path.relative_to(self.root)) for path in self.root.glob("mesa_shader_cache*/**/*")
                if path.is_file() and path.name not in ("index", "marker")}

    def replay(self, *files):
        run = self.run_replay(*files)
        self.assertEqual(run.returncode, 0, run.stdout)
        counts = re.search(r"Compile compute\s+(\d+) / (\d+), skipped (\d+), cached (\d+)", run.stdout)
        self.assertIsNotNone(counts, run.stdout)
        return tuple(map(int, counts.groups()))

    def application(self, *files):
        tool = Path(os.environ["FOSSILIZE_CLI"]) / "fossilize-replay"
        run = subprocess.run([tool, "--num-threads", "1", *files], text=True,
                             stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30, check=True)
        found = re.search(r"applicationVersion: (\d+)", run.stdout)
        self.assertIsNotNone(found, run.stdout)
        return int(found.group(1))

    def test_all_pipelines_compile_then_reuse(self):
        self.assertEqual(self.replay(self.download, self.local), (11, 11, 0, 0))
        self.assertEqual(self.replay(self.download, self.local), (0, 11, 0, 11))

    def test_flat_recording_before_download(self):
        flat = self.root / "steamapprun_pipeline_cache.abc.1.foz"
        self.local.rename(flat)
        self.assertEqual(self.replay(flat, self.download), (11, 11, 0, 0))

    def test_recording_with_the_most_pipelines_selects_the_profile(self):
        other = self.root / "steamapprun_pipeline_cache.def.1.foz"
        shutil.copyfile(self.download, other)
        self.assertEqual(self.replay(self.local, self.download, other), (11, 11, 0, 0))

    def test_recording_without_pipelines_does_not_select_the_profile(self):
        helper = self.root / "steamapprun_pipeline_cache.def.1.foz"
        data = self.local.read_bytes()
        helper.write_bytes(data[:72 + struct.unpack_from("<I", data, 56)[0]])
        set_profile(helper, 4, 2, application=5)
        set_profile(self.local, 3, (1 << 64) - 1, application=9)
        self.assertEqual(self.application(self.download, helper, self.local), 9)
        self.assertEqual(self.replay(self.download, helper, self.local), (11, 11, 0, 0))

    def test_recording_with_two_profiles_uses_the_newest(self):
        data = self.download.read_bytes()
        record = data[16:72 + struct.unpack_from("<I", data, 56)[0]]
        set_profile(self.local, 3, (1 << 64) - 1, application=9)
        local = self.local.read_bytes()
        self.local.write_bytes(local[:16] + record.replace(b"0" * 39 + b"1", b"0" * 39 + b"2", 1) + local[16:])
        self.assertEqual(self.application(self.download, self.local), 9)
        self.assertEqual(self.replay(self.download, self.local), (11, 11, 0, 0))

    def test_download_by_itself(self):
        self.assertEqual(self.replay(self.download), (3, 3, 0, 0))

    def test_recover_skipped_pipelines_without_clearing_the_cache(self):
        unmarked = self.root / "unmarked.foz"
        shutil.copyfile(self.local, unmarked)
        self.assertEqual(self.replay(self.download, unmarked), (3, 11, 8, 0))
        self.assertEqual(self.replay(self.download, self.local), (8, 11, 0, 3))
        self.assertEqual(self.replay(self.download, self.local), (0, 11, 0, 11))

    def test_older_recording_cannot_downgrade_the_download(self):
        newer = self.local.read_bytes()
        self.local.write_bytes(self.download.read_bytes())
        set_profile(self.local, 1, (1 << 64) - 1)
        self.download.write_bytes(newer)
        self.assertEqual(self.replay(self.download, self.local), (11, 11, 0, 0))

    def test_equal_versions_replay_the_recording(self):
        set_profile(self.download, 3, 1, application=7)
        set_profile(self.local, 3, (1 << 64) - 1, application=9)
        self.assertEqual(self.application(self.download, self.local), 9)
        self.assertEqual(self.replay(self.download, self.local), (11, 11, 0, 0))

    def test_recording_newer_than_the_loader_is_capped(self):
        set_profile(self.local, 127, (1 << 64) - 1)
        self.assertEqual(self.replay(self.download, self.local), (11, 11, 0, 0))

    def test_no_driver_reports_why_the_workers_exited(self):
        manifest = self.root / "missing.json"
        manifest.write_text("{}")
        run = self.run_replay(self.download, VK_DRIVER_FILES=str(manifest))
        self.assertEqual(run.returncode, 1, run.stdout)
        self.assertRegex(run.stdout, r"ERROR: Worker exited with code 1 \| .*Failed to create Vulkan device")

    def test_skipped_pipelines_report_one_reason_for_all_workers(self):
        self.synthesize(self.download, "1.3", 3000)
        set_profile(self.download, 1, 1)
        run = self.run_replay(self.download)
        self.assertEqual(run.returncode, 0, run.stdout)
        messages = [line for line in run.stdout.splitlines() if "Worker" in line]
        self.assertTrue(messages, run.stdout)
        self.assertLess(sum(map(len, messages)), 2500)
        self.assertIn("SPIR-V 1.6 is only supported in Vulkan 1.3", messages[0])

    def test_complete_replay_reports_no_worker(self):
        self.assertNotIn("Worker", self.run_replay(self.download, self.local).stdout)


@unittest.skipUnless(os.environ.get("CAP_DRIVER"), "requires a Vulkan driver library to cap")
class OlderDriverTest(RecordedApplicationTest):
    def setUp(self):
        super().setUp()
        library = self.root / "libcap.so"
        subprocess.run(["cc", "-shared", "-fPIC", "-o", library, Path(__file__).with_name("vulkan_version_cap.c"),
                        "-ldl"], check=True)
        manifest = self.root / "cap.json"
        manifest.write_text(json.dumps({"file_format_version": "1.0.1",
                                        "ICD": {"library_path": str(library), "api_version": "1.4.0"}}))
        self.environment = {"VK_DRIVER_FILES": str(manifest), "CAP_MINOR": "3"}

    def large_layouts(self):
        calls = self.root / "calls"
        lines = calls.read_text().splitlines() if calls.exists() else []
        return [int(line.split()[1], 16) for line in lines if line.startswith("large_layout")]

    def assert_layouts(self, mode, compiled, probes, *files):
        run = self.run_replay(*(files or (self.local,)), CAP_LAYOUTS=mode, CAP_CALLS=str(self.root / "calls"))
        self.assertEqual(run.returncode, 0, run.stdout)
        self.assertRegex(run.stdout, r"Clean crashes 0")
        self.assertRegex(run.stdout, r"Compile compute\s+%d / 8, skipped %d," % (compiled, 8 - compiled))
        self.assertEqual(self.large_layouts()[:len(probes)], probes)
        return self.large_layouts()[len(probes):]

    def test_mapping_driver_replays_recorded_layouts(self):
        add_sets(self.local, empty=30, dynamic=1)
        self.assertEqual(set(self.assert_layouts("map", 8, [9, 32])), {32})

    def test_mapping_driver_never_sees_an_oversized_layout(self):
        for extra in ({"used": 8}, {"empty": 32}, {"empty": 8, "flags": 2}):
            with self.subTest(**extra):
                (self.root / "calls").unlink(missing_ok=True)
                self.synthesize(self.local, "1.3", 8)
                add_sets(self.local, **extra)
                self.assertEqual(self.assert_layouts("map", 0, [9, 32]), [])

    def test_other_drivers_keep_the_limit(self):
        add_sets(self.local, empty=30)
        for mode, probes in (("refuse", [9, 32]), ("accept", [9]), ("crash_mapped", [9, 32]), ("exit", [9]),
                             (str(int(signal.SIGSEGV)), [9]), (str(int(signal.SIGKILL)), [9]), ("hang", [9])):
            with self.subTest(mode=mode):
                (self.root / "calls").unlink(missing_ok=True)
                started = time.monotonic()
                self.assertEqual(self.assert_layouts(mode, 0, probes), [])
                self.assertLess(time.monotonic() - started, 15)

    def test_normal_layouts_compile_when_the_probe_dies(self):
        self.assert_layouts(str(int(signal.SIGSEGV)), 8, [9])

    def test_download_keeps_the_limit(self):
        shutil.copy(self.local, self.download)
        add_sets(self.download, empty=30)
        self.assertEqual(self.assert_layouts("map", 0, [], self.download), [])

    def test_probe_writes_no_cache(self):
        self.replay(self.local)
        entries = self.cache_entries()
        for path in [self.root / entry for entry in entries] + list(self.root.glob("**/replayed*")):
            path.unlink()
        self.assert_layouts("map", 8, [9, 32])
        self.assertEqual(self.cache_entries(), entries)

    def test_hung_pipeline_is_stopped(self):
        self.synthesize(self.local, "1.3", 3000)
        started = time.monotonic()
        run = self.run_replay(self.local, timeout=2, CAP_HANG_AT="40")
        self.assertRegex(run.stdout, r"crashed or hung")
        self.assertLess(time.monotonic() - started, 25)

    def test_download_newer_than_the_driver(self):
        set_profile(self.download, 3, 1)
        self.environment["CAP_MINOR"] = "2"
        self.assertEqual(self.replay(self.download), (3, 3, 0, 0))

    def driver_calls(self, *files):
        for path in self.root.glob("replayed*"):
            path.unlink()
        calls = self.root / "calls"
        calls.write_text("")
        counts = self.replay(*files)
        lines = calls.read_text().splitlines()
        return counts, {line for line in lines if line.startswith("module")}, \
            sum(int(line.split()[1], 16) for line in lines if line.startswith("pipelines"))

    def assert_skipped(self, archive):
        self.environment["CAP_CALLS"] = str(self.root / "calls")
        self.assertEqual(self.driver_calls(self.download)[0], (3, 3, 0, 0))
        entries = self.cache_entries()
        counts, modules, pipelines = self.driver_calls(self.download)
        self.assertEqual((len(modules), pipelines), (1, 3))
        self.assertEqual(self.driver_calls(self.download, archive), ((3, 11, 8, 0), modules, pipelines))
        self.assertEqual(self.cache_entries(), entries)
        run = self.run_replay(self.download, archive)
        self.assertRegex(run.stdout, r"Clean crashes 0\n.*Dirty crashes 0\n")
        self.assertRegex(run.stdout, r"WARN: Worker finished with messages \| .*[Ss]upported")

    def test_newer_shaders_are_skipped_one_by_one(self):
        set_profile(self.download, 3, 1)
        self.environment["CAP_MINOR"] = "2"
        self.assert_skipped(self.local)

    def test_missing_feature_or_extension_is_skipped_one_by_one(self):
        self.environment["CAP_MINOR"] = "2"
        self.environment["CAP_NO_FLOAT64"] = "1"
        for name, shader in (("feature", {"value": "sqrt(double(value))"}),
                             ("extension", {"extension": "#extension GL_NV_shader_sm_builtins : require",
                                            "value": "value + gl_SMIDNV"})):
            with self.subTest(missing=name):
                archive = self.root / f"steamapprun_pipeline_cache.{name}.1.foz"
                self.synthesize(archive, "1.1", 8, **shader)
                set_profile(archive, 3, 2)
                self.assert_skipped(archive)

    def test_cache_entries_match_a_driver_that_supports_the_recording(self):
        set_profile(self.download, 3, 1)
        self.environment["CAP_MINOR"] = "2"
        self.assertEqual(self.replay(self.download), (3, 3, 0, 0))
        entries = self.cache_entries()
        self.assertTrue(entries, "CAP_DRIVER must be a Mesa driver")
        for path in self.root.glob("replayed*"):
            path.unlink()
        self.environment["CAP_MINOR"] = "3"
        self.assertEqual(self.replay(self.download), (3, 3, 0, 0))
        self.assertEqual(self.cache_entries(), entries)

    def test_dead_worker_reports_the_signal(self):
        for number, message in ((9, "killed by signal 9"), (11, "crashed with signal 11")):
            with self.subTest(signal=number):
                run = self.run_replay(self.download, CAP_SIGNAL=str(number))
                self.assertEqual(run.returncode, 1, run.stdout)
                self.assertRegex(run.stdout, "Worker " + message)

    def test_long_messages_keep_the_reason_of_every_dead_worker(self):
        self.environment["CAP_FILL_STDERR"] = "1"
        for number, message in ((9, "killed by signal 9"), (11, "crashed with signal 11")):
            with self.subTest(signal=number):
                run = self.run_replay(self.download, CAP_SIGNAL=str(number))
                self.assertEqual(run.returncode, 1, run.stdout)
                self.assertRegex(run.stdout, rf"Worker {message} \| \w+")
                self.assertRegex(run.stdout, rf"Worker {message}\n")
                self.assertNotIn("exited with", run.stdout)


if __name__ == "__main__":
    unittest.main()
