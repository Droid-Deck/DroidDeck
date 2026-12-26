import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import unittest


TOOLS = Path(__file__).resolve().parents[1]
DESKTOP = (TOOLS / "linuxfs/desktop/droiddeck-desktop").read_text()
HELPER = (TOOLS / "linuxfs/overlay/usr/local/bin/droiddeck-kwin-vulkan").read_text()
BRIDGE = "/usr/local/share/vkbridge/droidbridge_icd.json"


class KWinVulkanTest(unittest.TestCase):
    def run_desktop(self, bridge="1", first="MESA_PANVK", profiled="ARM_PROPRIETARY",
                    socket_case="new", previous_profile=False, null_descriptor="true"):
        with tempfile.TemporaryDirectory() as folder, socket.socket(socket.AF_UNIX) as server:
            root = Path(folder)
            socket_path = root / "vkbridge.sock"
            endpoint = socket_path if socket_case == "standard" else root / "server.sock"
            server.bind(str(endpoint))
            conf = root / "droiddeck-kwin-vulkan/vulkan/loader_settings.d/vk_loader_settings.json"
            if socket_case == "occupied":
                socket_path.write_text("existing endpoint")
            if socket_case == "linked":
                socket_path.symlink_to(endpoint)
            if previous_profile:
                conf.parent.mkdir(parents=True)
                conf.write_text("previous profile")
            client = root / "selected driver.json"
            client.touch()
            stub = root / "vulkaninfo"
            stub.write_text("""#!/bin/sh
test "$VK_DRIVER_FILES" = "$DD_VKBRIDGE_FALLBACK_ICD" || exit 1
test "$VK_ICD_FILENAMES" = "$VK_DRIVER_FILES" || exit 1
if test -n "${VKBRIDGE_SOCKET:-}"; then id=$FIRST; else
  test -S "$XDG_RUNTIME_DIR/vkbridge.sock" || exit 1
  grep -Fq '"app_keys":["/usr/bin/vulkaninfo"]' "${XDG_CONFIG_DIRS%%:*}/vulkan/loader_settings.d/vk_loader_settings.json" || exit 1
  id=$PROFILED
fi
test "${1:-}" = --summary || test -z "$NULL_DESCRIPTOR" || echo " nullDescriptor = $NULL_DESCRIPTOR"
printf 'driverID = DRIVER_ID_%s\\n' "$id"
if test "$id" = MIXED; then printf 'driverID = DRIVER_ID_ARM_PROPRIETARY\\n'; fi
""")
            stub.chmod(0o755)
            helper = root / "helper"
            helper.write_text(HELPER.replace("timeout 8 /usr/bin/vulkaninfo", f'timeout 8 "{stub}"'))
            helper.chmod(0o755)
            start = DESKTOP.index("  mkdir -p /run/droiddeck/kwin")
            end = DESKTOP.index("\nfi", start)
            block = DESKTOP[start:end].replace("/run/droiddeck/kwin", str(root / "bin")).replace(
                "/usr/local/bin/droiddeck-kwin-vulkan", str(helper))
            block = block.replace("/usr/local/bin/droiddeck-xwayland-redraw", "/bin/false")
            script = block + '\nprintf "%s\\n" "$VK_DRIVER_FILES" "${VKBRIDGE_SOCKET:-unset}"'
            env = dict(os.environ, XDG_RUNTIME_DIR=folder, DD_VKBRIDGE=bridge,
                       VK_DRIVER_FILES=BRIDGE, VKBRIDGE_SOCKET=str(endpoint),
                       DD_VKBRIDGE_FALLBACK_ICD=str(client), FIRST=first, PROFILED=profiled,
                       NULL_DESCRIPTOR=null_descriptor)
            result = subprocess.run(["bash", "-eu", "-c", script], env=env,
                                    text=True, capture_output=True, check=True, timeout=10)
            route, sock = result.stdout.splitlines()[-2:]
            wrapper = (root / "bin/kwin_wayland").read_text()
            if route == str(client):
                self.assertIn("droiddeck-kwin-vulkan", wrapper)
                settings = json.loads(conf.read_text())["settings"]
                self.assertEqual(settings["app_keys"], ["/usr/bin/kwin_wayland"])
                self.assertTrue(settings["additional_drivers_use_exclusively"])
                self.assertEqual(settings["additional_drivers"], [{"path": BRIDGE}])
                self.assertEqual(sock, "unset")
                return "split"
            self.assertNotIn("XDG_CONFIG_DIRS", wrapper)
            self.assertEqual((route, sock), (BRIDGE, str(endpoint)))
            if socket_case == "occupied":
                self.assertEqual(socket_path.read_text(), "existing endpoint")
            elif socket_case == "linked":
                self.assertEqual(socket_path.readlink(), endpoint)
            else:
                self.assertFalse(socket_path.is_symlink())
            if previous_profile:
                self.assertEqual(conf.read_text(), "previous profile")
            else:
                self.assertFalse(conf.exists())
            return "original"

    def test_kwin_profile_does_not_match_the_probe_or_children(self):
        self.assertEqual(self.run_desktop(), "split")

    def test_disabled_bridge_or_other_client_driver_keeps_existing_route(self):
        self.assertEqual(self.run_desktop(bridge="0"), "original")
        self.assertEqual(self.run_desktop(first="MESA_RADV"), "original")

    def test_client_driver_without_null_descriptor_cannot_draw_opengl_and_is_not_used(self):
        self.assertEqual(self.run_desktop(null_descriptor="false"), "original")
        self.assertEqual(self.run_desktop(null_descriptor=""), "original")

    def test_loader_ignoring_per_executable_settings_keeps_existing_route(self):
        self.assertEqual(self.run_desktop(profiled="MESA_PANVK"), "original")

    def test_loader_exposing_an_extra_driver_keeps_existing_route(self):
        self.assertEqual(self.run_desktop(profiled="MIXED"), "original")

    def test_bridge_listening_at_its_default_socket_is_usable(self):
        self.assertEqual(self.run_desktop(socket_case="standard"), "split")

    def test_foreign_endpoint_is_preserved(self):
        self.assertEqual(self.run_desktop(socket_case="occupied"), "original")

    def test_failed_probe_preserves_previous_profile_and_socket(self):
        self.assertEqual(self.run_desktop(profiled="MESA_PANVK", socket_case="linked", previous_profile=True), "original")
