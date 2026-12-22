from pathlib import Path
import re
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
DESKTOP = ROOT / "tools/linuxfs/desktop/droiddeck-desktop"
SOURCE = ROOT / "app/src/main/cpp/waylandcomp/src/display_buffers.c"


class DesktopDisplayBuffersTest(unittest.TestCase):
    def test_clearing_the_runtime_directory_keeps_what_the_compositor_serves(self):
        socket = re.search(r'#define DISPLAY_BUFFERS_SOCKET "([^"]+)"', SOURCE.read_text()).group(1)
        lines = [line for line in DESKTOP.read_text().splitlines() if line.startswith('find "$XDG_RUNTIME_DIR"')]
        self.assertEqual(len(lines), 1)
        with tempfile.TemporaryDirectory() as directory:
            runtime = Path(directory) / "runtime"
            (runtime / "dbus-1").mkdir(parents=True)
            kept = ["wayland-0", "wayland-0.lock", "keymap.xkb", "xkb", socket]
            for name in kept + ["wayland-1", "pipewire-0", "dbus-1/session"]:
                (runtime / name).write_text("")
            subprocess.run(["bash", "-c", lines[0]], env={"XDG_RUNTIME_DIR": str(runtime), "PATH": "/usr/bin:/bin"},
                           check=True, timeout=20)
            self.assertEqual(sorted(path.name for path in runtime.iterdir()), sorted(kept))

    def test_cap_refuses_without_evicting_live_registrations(self):
        source = re.sub(r"/\*.*?\*/|//[^\n]*", "", SOURCE.read_text(), flags=re.S)
        self.assertRegex(source, r"#define DISPLAY_BUFFERS_MAX_PER_CLIENT\s+4096\b")
        self.assertRegex(source, r"#define DISPLAY_BUFFERS_MAX_BYTES_PER_CLIENT\s+\(2ull\s*<<\s*30\)")
        self.assertRegex(source, r"const\s+int\s+over_cap\s*=\s*p->count\s*>=\s*DISPLAY_BUFFERS_MAX_PER_CLIENT\s*\|\|\s*"
                                 r"p->bytes\s*\+\s*q->size\s*>\s*DISPLAY_BUFFERS_MAX_BYTES_PER_CLIENT\s*;")
        self.assertRegex(source, r"if\s*\(sane\s*&&\s*wanted\s*&&\s*!over_cap\s*&&\s*ahb_swapchain_advertised\(\)\)\s*\{")
        self.assertRegex(source, r"over_cap\s*\?\s*5u")
        self.assertRegex(source, r"reason\s*==\s*5\s*\?\s*\"per-client allocation limit reached\"")
        self.assertRegex(source, r"e->peer->bytes\s*-=\s*e->bytes\s*;")
        self.assertNotIn("peer_evict_oldest", source)


if __name__ == "__main__":
    unittest.main()
