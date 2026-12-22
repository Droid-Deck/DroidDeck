import os
from pathlib import Path
import subprocess
import tempfile
import unittest

PLATFORM = Path(__file__).resolve().parents[1] / "docker_platform.sh"


class LocalCrossImageTest(unittest.TestCase):
    def configure(self, *args, **settings):
        with tempfile.TemporaryDirectory() as tmp:
            docker = Path(tmp) / "docker"
            docker.write_text(
                '#!/bin/sh\necho "$*" >> "$LOG"\n'
                'if [ "$1" = image ] && [ "$2" = inspect ]; then echo "No such image" >&2; exit 1; fi\n'
            )
            docker.chmod(0o755)
            log = Path(tmp) / "calls"
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"], LOG=str(log))
            env.pop("DROIDDECK_BUILD_IMAGE", None)
            env.update(DROIDDECK_DOCKER_PLATFORM="linux/amd64")
            env.update(settings)
            script = 'set -eu; . "$0" "$@"; echo "$DROIDDECK_BUILD_IMAGE"'
            image = subprocess.check_output(["bash", "-c", script, PLATFORM, *args], env=env, text=True).strip()
            return image, log.read_text().splitlines() if log.exists() else []

    def test_a_missing_default_image_is_built_for_the_selected_platform(self):
        for platform in ("linux/amd64", "linux/arm64"):
            with self.subTest(platform=platform):
                image, calls = self.configure("--prepare", DROIDDECK_DOCKER_PLATFORM=platform)
                self.assertIn("image inspect " + image, calls)
                self.assertTrue(calls[-1].startswith(f"build --platform {platform} -t {image} -f "))
                self.assertIn("tools/local-cross.Dockerfile", calls[-1])

    def test_selecting_the_platform_alone_needs_no_docker(self):
        _, calls = self.configure()
        self.assertEqual([], calls)

    def test_a_custom_image_is_left_to_the_caller(self):
        self.assertEqual(("custom:local", []), self.configure("--prepare", DROIDDECK_BUILD_IMAGE="custom:local"))
