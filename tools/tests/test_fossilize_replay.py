"""Set FOSSILIZE_CLI to the host CLI build directory and use glslc and a Vulkan 1.3 ICD."""
import json
import os
from pathlib import Path
import re
import shutil
import struct
import subprocess
import tempfile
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


@unittest.skipUnless(os.environ.get("FOSSILIZE_CLI"), "requires a host Fossilize build")
class RecordedApplicationTest(unittest.TestCase):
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
    def synthesize(path, version, count):
        shader = path.with_suffix(".spv")
        source = """#version 450
layout(local_size_x=1) in;
layout(constant_id=0) const uint value=1;
layout(set=0,binding=0) buffer Data { uint result; };
void main() { result = value; }
"""
        subprocess.run(["glslc", "--target-env=vulkan" + version, "-fshader-stage=compute",
                        "-O", "-o", shader, "-"], input=source, text=True, check=True)
        synth = Path(os.environ["FOSSILIZE_CLI"]) / "fossilize-synth"
        subprocess.run([synth, "--comp", shader, "--spec", "0", "u32", "8",
                        "--multi-spec", "0", str(count - 1), "--output", path], check=True)

    def replay(self, *files):
        tool = Path(os.environ["FOSSILIZE_CLI"]) / "fossilize-replay"
        args = [tool, "--progress", "--num-threads", "2", "--timeout-seconds", "8",
                "--replayer-cache", self.root / "replayed", *files]
        run = subprocess.run(args, env=dict(os.environ, MESA_SHADER_CACHE_DIR=str(self.root)),
                             text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=30, check=True)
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

    def test_unsupported_recording_falls_back_to_the_original_profile(self):
        set_profile(self.local, 127, (1 << 64) - 1)
        self.assertEqual(self.replay(self.download, self.local), (3, 11, 8, 0))


if __name__ == "__main__":
    unittest.main()
