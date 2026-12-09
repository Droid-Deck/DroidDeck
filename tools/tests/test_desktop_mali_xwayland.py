import json
from pathlib import Path
import socket
import subprocess
import tempfile
import unittest


TOOLS = Path(__file__).resolve().parents[1]
HELPERS = TOOLS / "linuxfs/overlay/usr/local/bin"
DESKTOP = (TOOLS / "linuxfs/desktop/droiddeck-desktop").read_text()
BRIDGE = "/usr/local/share/vkbridge/droidbridge_icd.json"


class MaliXwaylandTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.env = dict(PATH=f"{self.root}:/usr/bin:/bin", XDG_RUNTIME_DIR=tmp.name,
                        DD_VKBRIDGE="1", VK_DRIVER_FILES=BRIDGE, DD_XWAYLAND_REDRAW="auto",
                        DD_XWAYLAND_KPAD="1", GPU="Mali-G925-Immortalis MC12",
                        DRIVER="PanVK-kbase (git-5a07217f03)", PANVK="MESA_PANVK", PROBE="ARM_PROPRIETARY",
                        XWL_VERSION="2:24.1.10-1", MESA_VERSION="26.0.8-1ubuntu1",
                        DD_VKBRIDGE_FALLBACK_ICD=str(self.root / "PanVK ICD.json"),
                        VKBRIDGE_SOCKET=str(self.root / "bridge.sock"))
        Path(self.env["DD_VKBRIDGE_FALLBACK_ICD"]).touch()
        sock = socket.socket(socket.AF_UNIX)
        self.addCleanup(sock.close)
        sock.bind(self.env["VKBRIDGE_SOCKET"])
        (self.root / "mali0").symlink_to("/dev/null")
        (self.root / "renderD128").symlink_to("/dev/null")
        self.program("dpkg-query", 'case "$*" in *xwayland) echo "$XWL_VERSION";; *) echo "$MESA_VERSION";; esac')
        self.program("vulkaninfo", '''test "$VK_DRIVER_FILES" = "$DD_VKBRIDGE_FALLBACK_ICD" || exit 1
test "$VK_ICD_FILENAMES" = "$VK_DRIVER_FILES" || exit 1
if [ -n "${VKBRIDGE_SOCKET:-}" ]; then id=$PANVK; else
    test -S "$XDG_RUNTIME_DIR/vkbridge.sock" || exit 1
    grep -Fq '"/usr/bin/vulkaninfo"' "${XDG_CONFIG_DIRS%%:*}/vulkan/loader_settings.d/vk_loader_settings.json" || exit 1
    id=$PROBE
fi
printf 'driverID = DRIVER_ID_%s\\ndeviceName = %s\\ndriverInfo = %s\\n' "$id" "$GPU" "$DRIVER"''')
        self.private = self.program("private-Xwayland", 'printf "private %s\\n" "${DD_XWAYLAND_PANVK_PRESENT:-}"')
        runtime = TOOLS / "mali-xwayland/runtime/linuxfs/usr/local/lib/droiddeck-x11-mesa-26.0.8"
        mesa = self.script("droiddeck-kwin-mesa").replace("/usr/local/lib/droiddeck-x11-mesa-26.0.8", str(runtime))
        self.mesa = self.program("mesa-helper", mesa)
        route = self.script("droiddeck-xwayland-redraw").replace("/dev/mali0", str(self.root / "mali0"))
        route = route.replace("/dev/dri/renderD", str(self.root / "renderD"))
        route = route.replace("/usr/bin/vulkaninfo --summary", f"{self.root}/vulkaninfo --summary")
        route = route.replace("/usr/local/libexec/droiddeck-panvk-x11/Xwayland", str(self.private))
        self.route = self.program("route", route.replace("/usr/local/bin/droiddeck-kwin-mesa", str(self.mesa)))

    def script(self, name):
        return (HELPERS / name).read_text()

    def program(self, name, text):
        path = self.root / name
        path.write_text(text if text.startswith("#!") else "#!/bin/sh\n" + text + "\n")
        path.chmod(0o755)
        return path

    def activate(self, **extra):
        return subprocess.run([self.route], env=self.env | extra, capture_output=True, timeout=10).returncode == 0

    def test_automatic_checks_device_gpu_driver_and_both_package_versions(self):
        for changed in ({"DD_XWAYLAND_KPAD": "0"}, {"GPU": "Mali-G610"}, {"DRIVER": "other build"},
                        {"DD_XWAYLAND_REDRAW": "off"}, {"DD_XWAYLAND_REDRAW": "unknown"}):
            with self.subTest(changed=changed):
                self.assertFalse(self.activate(**changed))
        self.assertTrue(self.activate())
        for changed in ({"DD_VKBRIDGE": "0"}, {"PANVK": "MESA_RADV"}, {"PROBE": "MESA_PANVK"},
                        {"XWL_VERSION": "2:24.1.10-2"}, {"MESA_VERSION": "26.2.0-1"}):
            with self.subTest(changed=changed):
                self.assertFalse(self.activate(DD_XWAYLAND_REDRAW="on", **changed))
        (self.root / "renderD129").symlink_to("/dev/zero")
        self.assertFalse(self.activate(DD_XWAYLAND_REDRAW="on"))

    def test_only_kwin_uses_bridge_after_manual_opt_in_on_another_mali(self):
        start = DESKTOP.index("  mkdir -p /run/droiddeck/kwin")
        end = DESKTOP.index("\nfi", start)
        block = DESKTOP[start:end].replace("/run/droiddeck/kwin", str(self.root / "bin"))
        block = block.replace("/usr/local/bin/droiddeck-xwayland-redraw", str(self.route))
        for mode in ("on", "off"):
            output = subprocess.check_output(["bash", "-eu", "-c", block + '\nprintf "%s\\n" "$VK_DRIVER_FILES" "${VKBRIDGE_SOCKET:-unset}"'],
                                             env=self.env | dict(DD_XWAYLAND_REDRAW=mode, DD_XWAYLAND_KPAD="0",
                                                                 GPU="Mali-G610", DRIVER="other build"), text=True)
            kwin = (self.root / "bin/kwin_wayland").read_text()
            if mode == "on":
                self.assertEqual(output.splitlines()[-2:], [self.env["DD_VKBRIDGE_FALLBACK_ICD"], "unset"])
                self.assertIn("DD_XWAYLAND_PANVK_ROUTE=1", kwin)
                profile = self.root / "droiddeck-xwayland-redraw/vulkan/loader_settings.d/vk_loader_settings.json"
                settings = json.loads(profile.read_text())["settings"]
                self.assertEqual(settings["app_keys"], ["/usr/bin/kwin_wayland"])
                self.assertEqual(settings["additional_drivers"], [{"path": BRIDGE}])
                self.assertTrue(settings["additional_drivers_use_exclusively"])
            else:
                self.assertEqual(output.splitlines()[-2:], [BRIDGE, self.env["VKBRIDGE_SOCKET"]])
                self.assertNotIn("DD_XWAYLAND_PANVK_ROUTE", kwin)

    def test_failed_probe_preserves_existing_socket_and_does_not_install_a_profile(self):
        self.assertFalse(self.activate(PROBE="MESA_PANVK"))
        endpoint = self.root / "vkbridge.sock"
        self.assertFalse(endpoint.is_symlink())
        endpoint.write_text("existing endpoint")
        self.assertFalse(self.activate())
        self.assertEqual(endpoint.read_text(), "existing endpoint")
        self.assertFalse(list(self.root.rglob("vk_loader_settings.json")))

    def test_only_rootless_kwin_server_gets_the_quirk_and_preserves_arguments(self):
        stock = self.program("stock-Xwayland", 'echo stock; printf "%s\\n" "$@"')
        self.private = self.program("private-Xwayland", 'printf "private %s\\n" "$DD_XWAYLAND_PANVK_PRESENT"; printf "%s\\n" "$@"')
        self.program("readlink", 'echo "$PARENT"')
        launcher = self.program("launch", 'exec "$@"')
        wrapper = self.script("droiddeck-xwayland").replace("/usr/bin/Xwayland", str(stock))
        wrapper = wrapper.replace("/usr/local/libexec/droiddeck-panvk-x11/Xwayland", str(self.private))
        path = self.program("wrapper", wrapper.replace("/usr/local/bin/droiddeck-kwin-mesa", str(launcher)))
        env = self.env | dict(PARENT="/data/test/linuxfs/usr/bin/kwin_wayland", DD_XWAYLAND_PANVK_ROUTE="1")
        for args, changed, expected in [
            ([":1", "-rootless", "-wm", "4"], {}, "private 1"),
            (["-rootless", "-glamor", "es"], {}, "stock"), (["-rootless", "-shm"], {}, "stock"),
            (["-version"], {}, "stock"), (["-rootless"], {"PARENT": "/usr/bin/gamescope"}, "stock"),
            (["-rootless"], {"XWAYLAND_NO_GLAMOR": "1"}, "stock"),
            (["-rootless"], {"DD_XWAYLAND_PANVK_ROUTE": "0"}, "stock"),
            (["-rootless"], {"XWL_VERSION": "newer"}, "stock"),
        ]:
            with self.subTest(args=args, changed=changed):
                got = subprocess.check_output([path, *args], env=env | changed, text=True,
                                              stderr=subprocess.DEVNULL).splitlines()
                self.assertEqual(got, [expected, *args])
