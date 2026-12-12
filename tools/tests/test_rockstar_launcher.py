import pathlib
import subprocess
import unittest


class RockstarLauncherTest(unittest.TestCase):
    def test_protocol_and_process_lifecycle(self):
        root = pathlib.Path(__file__).resolve().parents[2]
        subprocess.run(
            [
                "cargo",
                "test",
                "--locked",
                "--manifest-path",
                "tools/rockstar-launcher/Cargo.toml",
            ],
            cwd=root,
            check=True,
            timeout=180,
        )
