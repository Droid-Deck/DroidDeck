"""Focused worker-grant contract; no Android or guest boot required."""
import os
import sys
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT=Path(__file__).resolve().parents[2]
SRC=ROOT/'app/src/main/cpp/waylandcomp/src'
JAVA=ROOT/'app/src/main/java/com/droiddeck/launcher'


class FrameAcquirePeerGateTest(unittest.TestCase):
    def test_app_issued_identity_and_executable_mapping(self):
        with tempfile.TemporaryDirectory() as tmp:
            image=Path(tmp)/'probe'
            subprocess.run([os.environ.get('CC','cc'), '-std=c11','-Wall','-Wextra','-Werror',
                            '-I',str(SRC),str(Path(__file__).with_name('frame_worker_peer_test.c')),
                            '-o',str(image)],check=True)
            subprocess.run([str(image)],check=True,timeout=10)

    @unittest.skipUnless(sys.platform.startswith("linux"), "Requires Linux procfs and pidfd")
    def test_live_worker_mapping_starttime_and_revocation(self):
        with tempfile.TemporaryDirectory() as tmp:
            image = Path(tmp) / "probe"
            subprocess.run([os.environ.get("CC", "cc"), "-std=c11", "-Wall", "-Wextra", "-Werror",
                            "-I", str(SRC), str(Path(__file__).with_name("frame_worker_peer_live_test.c")),
                            "-o", str(image)], check=True)
            subprocess.run([str(image)], check=True, timeout=10)

    def test_publish_before_worker_go_and_require_map_at_bind(self):
        workers=(JAVA/'runtime/GuestWorkers.kt').read_text()
        match=workers.index('val testWorker = FrameAcquireWorkerProbe.match')
        confirmation=workers.index('}, confirmed = {',match)
        publish=workers.index('FrameAcquireWorkerProbe.publish',confirmation)
        self.assertLess(publish,workers.index('}, commit = { started ->',confirmation))
        self.assertIn('confirmed() && Os.write(go[1]',workers)
        self.assertIn('if (pid <= 0 && testWorker != null && worker > 1) FrameAcquireWorkerProbe.revoke',workers)
        comp=(SRC/'compositor.c').read_text()
        bind=comp.split('static void bind_frame_acquire',1)[1].split('#endif',1)[0]
        self.assertIn('frame_acquire_peer_allowed(client, true)',bind)
        self.assertIn('poll(&alive, 1, 0) == 0',comp)
