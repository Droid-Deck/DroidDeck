import json
from pathlib import Path
import socket
import shlex
import subprocess
import tempfile
import time
import threading
import unittest


TOOLS = Path(__file__).resolve().parents[1]
HELPERS = TOOLS / "linuxfs/overlay/usr/local/bin"
DESKTOP = (TOOLS / "linuxfs/desktop/droiddeck-desktop").read_text()
BRIDGE = "/usr/local/share/vkbridge/droidbridge_icd.json"


class MaliXwaylandTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory(prefix="dd mali ")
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
printf 'driverID = DRIVER_ID_%s\\ndeviceName = %s\\ndriverInfo = %s\\nnullDescriptor = true\\n' "$id" "$GPU" "$DRIVER"''')
        self.private = self.program("private-Xwayland", 'printf "private %s\\n" "${DD_XWAYLAND_PANVK_PRESENT:-}"')
        runtime = self.root / "private-mesa"
        for name in ("libEGL_mesa.so.0", "libGLX_mesa.so.0", "libgbm.so.1", "libgallium-26.0.8.so",
                     "dri/zink_dri.so", "gbm/dri_gbm.so", "libdroiddeck-server-env.so"):
            path = runtime / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()
        mesa = self.script("droiddeck-kwin-mesa").replace("/usr/local/lib/droiddeck-x11-mesa-26.0.8", shlex.quote(str(runtime)))
        self.mesa = self.program("mesa-helper", mesa)
        route = self.script("droiddeck-xwayland-redraw").replace("/dev/mali0", shlex.quote(str(self.root / "mali0")))
        route = route.replace("/dev/dri/renderD", shlex.quote(str(self.root / "renderD")))
        route = route.replace("/usr/bin/vulkaninfo --summary", f"{shlex.quote(str(self.root / 'vulkaninfo'))} --summary")
        route = route.replace("/usr/local/libexec/droiddeck-panvk-x11/Xwayland", shlex.quote(str(self.private)))
        self.wrapper = self.program("path-wrapper", "exit 0")
        route = route.replace("/usr/local/libexec/droiddeck-kwin/Xwayland", shlex.quote(str(self.wrapper)))
        self.route = self.program("route", route.replace("/usr/local/bin/droiddeck-kwin-mesa", shlex.quote(str(self.mesa))))

    def script(self, name):
        return (HELPERS / name).read_text()

    def program(self, name, text):
        path = self.root / name
        path.write_text(text if text.startswith("#!") else "#!/bin/sh\n" + text + "\n")
        path.chmod(0o755)
        return path

    def activate(self, **extra):
        return subprocess.run([self.route], env=self.env | extra, capture_output=True, timeout=10).returncode == 0

    def test_redraw_needs_the_private_path_wrapper(self):
        self.wrapper.chmod(0o644)
        self.assertFalse(self.activate())
        self.wrapper.unlink()
        self.assertFalse(self.activate(DD_XWAYLAND_REDRAW="on"))
        state, kwin = self.run_desktop()
        self.assertIn("droiddeck-kwin-vulkan", kwin)
        self.assertNotIn("DD_XWAYLAND_PANVK_ROUTE=1", kwin)
        self.assertEqual(state, [self.env["DD_VKBRIDGE_FALLBACK_ICD"], "unset"])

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

    def run_desktop(self, **settings):
        start = DESKTOP.index("  mkdir -p /run/droiddeck/kwin")
        end = DESKTOP.index("\nfi", start)
        block = DESKTOP[start:end].replace("/run/droiddeck/kwin", shlex.quote(str(self.root / "bin")))
        block = block.replace("/usr/local/bin/droiddeck-xwayland-redraw", shlex.quote(str(self.route)))
        helper = self.script("droiddeck-kwin-vulkan").replace("timeout 8 /usr/bin/vulkaninfo",
                                                            f"timeout 8 {shlex.quote(str(self.root / 'vulkaninfo'))}")
        block = block.replace("/usr/local/bin/droiddeck-kwin-vulkan", shlex.quote(str(self.program("standard", helper))))
        output = subprocess.check_output(
            ["bash", "-eu", "-c", block + '\nprintf "%s\\n" "$VK_DRIVER_FILES" "${VKBRIDGE_SOCKET:-unset}"'],
            env=self.env | settings, text=True, timeout=10)
        return output.splitlines()[-2:], (self.root / "bin/kwin_wayland").read_text()

    def test_only_kwin_uses_bridge_after_manual_opt_in_on_another_mali(self):
        state, kwin = self.run_desktop(DD_XWAYLAND_REDRAW="on", DD_XWAYLAND_KPAD="0",
                                       GPU="Mali-G610", DRIVER="other build")
        self.assertEqual(state, [self.env["DD_VKBRIDGE_FALLBACK_ICD"], "unset"])
        self.assertIn("DD_XWAYLAND_PANVK_ROUTE=1", kwin)
        self.assertNotIn("droiddeck-kwin-vulkan", kwin)
        self.assertFalse((self.root / "droiddeck-kwin-vulkan").exists())
        profile = self.root / "droiddeck-xwayland-redraw/vulkan/loader_settings.d/vk_loader_settings.json"
        settings = json.loads(profile.read_text())["settings"]
        self.assertEqual(settings["app_keys"], ["/usr/bin/kwin_wayland"])
        self.assertEqual(settings["additional_drivers"], [{"path": BRIDGE}])
        self.assertTrue(settings["additional_drivers_use_exclusively"])

    def test_declined_redraw_keeps_the_standard_kwin_split(self):
        for settings in (dict(DD_XWAYLAND_REDRAW="off"), dict(DD_XWAYLAND_KPAD="0"),
                         dict(XWL_VERSION="2:24.1.10-2"), dict(DD_XWAYLAND_REDRAW="on", MESA_VERSION="26.2.0-1")):
            with self.subTest(settings=settings):
                state, kwin = self.run_desktop(**settings)
                self.assertEqual(state, [self.env["DD_VKBRIDGE_FALLBACK_ICD"], "unset"])
                self.assertIn("droiddeck-kwin-vulkan", kwin)
                self.assertNotIn("DD_XWAYLAND_PANVK_ROUTE=1", kwin)
                self.assertNotIn("droiddeck-kwin-mesa", kwin)

    def test_neither_route_works_keeps_the_inherited_driver(self):
        state, kwin = self.run_desktop(PROBE="MESA_PANVK")
        self.assertEqual(state, [BRIDGE, self.env["VKBRIDGE_SOCKET"]])
        self.assertNotIn("DD_XWAYLAND_PANVK_ROUTE=1", kwin)
        self.assertNotIn("XDG_CONFIG_DIRS", kwin)

    def bottom_launcher(self):
        top = self.root / "top session"
        top.mkdir()
        bridge = self.root / "bridge.json"
        bridge.touch()
        smoke = self.program("smoke", '''printf '%s\n' "$VK_DRIVER_FILES" "$VK_ICD_FILENAMES" "$1" >> "$SMOKE_LOG"
exit "${SMOKE_STATUS:-0}"''')
        selector = self.route.read_text().replace(BRIDGE, shlex.quote(str(bridge)))
        selector = selector.replace("/usr/local/bin/droiddeck-vkbridge-smoke", shlex.quote(str(smoke)))
        selector = self.program("bottom-selector", selector)
        start = DESKTOP.index("  mkdir -p /run/droiddeck/kwin")
        block = DESKTOP[start:DESKTOP.index("\nfi", start)]
        block = block.replace("/run/droiddeck/kwin", shlex.quote(str(self.root / "kwin")))
        block = block.replace("/usr/local/bin/droiddeck-xwayland-redraw", shlex.quote(str(selector)))
        desktop = self.program("desktop", "#!/bin/bash\n" + block +
                               '\nprintf "%s\\n" "${VK_DRIVER_FILES:-unset}" "$VK_ICD_FILENAMES" "${VKBRIDGE_SOCKET:-unset}"\n')
        launcher = self.program("bottom-desktop", self.script("droiddeck-bottom-desktop").replace(
            "/usr/local/bin/droiddeck-desktop", shlex.quote(str(desktop))))
        self.program("wayland-info", "exit 0")
        self.program("pgrep", "exit 0")
        self.program("renice", "exit 0")
        env = self.env | dict(DD_XWAYLAND_TOP_SESSION_DIR=str(top), SMOKE_LOG=str(self.root / "smoke.log"),
                              VK_ICD_FILENAMES="/inherited/icd.json")
        del env["VK_DRIVER_FILES"]
        return launcher, env, top, bridge

    def test_bottom_kde_uses_the_confirmed_bridge_without_changing_the_inherited_loader(self):
        launcher, env, top, bridge = self.bottom_launcher()
        (top / "vkbridge-smoke-passed").touch()
        cases = [
            ({"DD_XWAYLAND_REDRAW": "auto"}, True),
            ({"DD_XWAYLAND_REDRAW": "on", "DD_XWAYLAND_KPAD": "0", "GPU": "Mali-G610"}, True),
            ({"DD_XWAYLAND_REDRAW": "auto", "DD_XWAYLAND_KPAD": "0"}, False),
            ({"DD_XWAYLAND_REDRAW": "off"}, False),
            ({"DD_VKBRIDGE": "0"}, False),
            ({"VK_DRIVER_FILES": "/explicit/icd.json"}, False),
            ({"PROBE": "MESA_PANVK"}, False),
        ]
        for overrides, active in cases:
            with self.subTest(overrides=overrides):
                output = subprocess.check_output([launcher], env=env | overrides, timeout=10, text=True)
                kwin = (self.root / "kwin/kwin_wayland").read_text()
                self.assertEqual("DD_XWAYLAND_PANVK_ROUTE=1" in kwin, active)
                if active:
                    self.assertEqual(output.splitlines()[-3:], [env["DD_VKBRIDGE_FALLBACK_ICD"]] * 2 + ["unset"])
                    profile = self.root / "droiddeck-xwayland-redraw/vulkan/loader_settings.d/vk_loader_settings.json"
                    settings = json.loads(profile.read_text())["settings"]
                    self.assertEqual(settings["app_keys"], ["/usr/bin/kwin_wayland"])
                    self.assertEqual(settings["additional_drivers"], [{"path": str(bridge)}])
                else:
                    self.assertEqual(output.splitlines()[-3:], [overrides.get("VK_DRIVER_FILES", "unset"),
                                                                env["VK_ICD_FILENAMES"], env["VKBRIDGE_SOCKET"]])
        self.assertFalse(Path(env["SMOKE_LOG"]).exists())

    def test_bottom_kde_checks_the_bridge_when_the_top_has_no_successful_probe(self):
        launcher, env, top, bridge = self.bottom_launcher()
        for status in ("1", "0"):
            with self.subTest(status=status):
                subprocess.run([launcher], env=env | {"SMOKE_STATUS": status}, check=True, timeout=10,
                               stdout=subprocess.DEVNULL)
                kwin = (self.root / "kwin/kwin_wayland").read_text()
                self.assertEqual("DD_XWAYLAND_PANVK_ROUTE=1" in kwin, status == "0")
        log = Path(env["SMOKE_LOG"])
        self.assertEqual(log.read_text().splitlines(), [str(bridge), str(bridge), "--quiet"] * 2)
        log.unlink()
        (top / "vkbridge-fallback").write_text(env["DD_VKBRIDGE_FALLBACK_ICD"] + "\nmemory\n")
        (top / "vkbridge-smoke-passed").touch()
        output = subprocess.check_output([launcher], env=env, timeout=10, text=True)
        self.assertEqual(output.splitlines()[-3:], ["unset", env["VK_ICD_FILENAMES"], env["VKBRIDGE_SOCKET"]])
        self.assertFalse(log.exists())

    def test_top_session_publishes_only_its_current_successful_smoke_result(self):
        session = self.script("droiddeck-session")
        start = session.index('step "vkbridge self-test"')
        block = session[start:session.index("      dd_vkb_why=", start)]
        smoke = self.program("top-smoke", 'echo "probe result $STATUS"; exit "$STATUS"')
        block = block.replace("/usr/local/bin/droiddeck-vkbridge-smoke", shlex.quote(str(smoke)))
        marker = self.root / "vkbridge-smoke-passed"
        for status in ("0", "1"):
            with self.subTest(status=status):
                output = subprocess.check_output(["bash", "-eu", "-c", "step() { :; }\n" + block],
                                                 env=self.env | dict(DD_DEBUG_DIR=str(self.root), STATUS=status),
                                                 timeout=5, text=True)
                self.assertEqual(marker.exists(), status == "0")
                self.assertIn("== vkbridge: probe result " + status, output)

    def test_bottom_kde_waits_for_the_starting_bridge_socket(self):
        launcher, env, top, _ = self.bottom_launcher()
        (top / "vkbridge-smoke-passed").touch()
        late = str(self.root / "starting.sock")
        with socket.socket(socket.AF_UNIX) as sock:
            timer = threading.Timer(0.3, sock.bind, args=(late,))
            timer.start()
            try:
                output = subprocess.check_output([launcher], env=env | {"VKBRIDGE_SOCKET": late}, timeout=12, text=True)
            finally:
                timer.join()
        self.assertEqual(output.splitlines()[-3:], [env["DD_VKBRIDGE_FALLBACK_ICD"]] * 2 + ["unset"])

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
        wrapper = self.script("droiddeck-xwayland").replace("/usr/bin/Xwayland", shlex.quote(str(stock)))
        wrapper = wrapper.replace("/usr/local/libexec/droiddeck-panvk-x11/Xwayland", shlex.quote(str(self.private)))
        path = self.program("wrapper", wrapper.replace("/usr/local/bin/droiddeck-kwin-mesa", shlex.quote(str(launcher))))
        env = self.env | dict(PARENT="/data/test/linuxfs/usr/bin/kwin_wayland", DD_XWAYLAND_PANVK_ROUTE="1")
        for args, changed, expected in [
            ([":1", "-rootless", "-wm", "4"], {}, "private 1"),
            (["-rootless", "-glamor", "es"], {}, "stock"), (["-rootless", "-shm"], {}, "stock"),
            (["-version"], {}, "stock"), (["-rootless"], {"PARENT": "/usr/bin/gamescope"}, "stock"),
            (["-rootless"], {"XWAYLAND_NO_GLAMOR": "1"}, "stock"),
            (["-rootless"], {"DD_XWAYLAND_PANVK_ROUTE": "0"}, "stock"),
            (["-rootless"], {"XWL_VERSION": "newer"}, "stock"),
        ]:
            with self.subTest(args=args, changed=changed), tempfile.TemporaryDirectory() as runtime:
                got = subprocess.check_output([path, *args], env=env | {"XDG_RUNTIME_DIR": runtime} | changed, text=True,
                                              stderr=subprocess.DEVNULL).splitlines()
                self.assertEqual(got, [expected, *args])

    def test_a_server_that_keeps_ending_draws_in_software_for_that_compositor_only(self):
        stock = self.program("stock-Xwayland", 'echo "stock ${XWAYLAND_NO_GLAMOR:-gpu}"')
        path = self.program("wrapper", self.script("droiddeck-xwayland").replace(
            "/usr/bin/Xwayland", shlex.quote(str(stock))))
        compositor = 'for start in 1 2 3 4; do "$0" "$@"; done; exit 0'
        record = self.root / "starts"

        def starts(*args, **changed):
            return subprocess.check_output(["sh", "-c", compositor, path, *args], text=True,
                                           env=self.env | {"DD_XWAYLAND_STARTS": str(record)} | changed,
                                           stderr=subprocess.DEVNULL, timeout=10).splitlines()

        for _ in range(2):
            record.unlink(missing_ok=True)
            self.assertEqual(starts(":1", "-rootless"), ["stock gpu"] * 2 + ["stock 1"] * 2)
        self.assertEqual(starts("-version"), ["stock gpu"] * 4)
        self.assertEqual(starts("-rootless", DD_XWAYLAND_STARTS=str(self.root / "missing/starts")), ["stock gpu"] * 4)
        self.assertEqual(starts("-rootless", DD_XWAYLAND_STARTS=""), ["stock gpu"] * 4)
        record.write_text("%d\n" % (time.time() - 700) * 5)
        self.assertEqual(starts("-rootless"), ["stock gpu"] + ["stock 1"] * 3)
        record.write_text("%d\n" % (time.time() - 700))
        self.assertEqual(starts("-rootless"), ["stock gpu"] + ["stock 1"] * 3)

    def test_each_compositor_starts_its_own_count_and_a_declined_redraw_drops_an_inherited_route(self):
        for settings, route in ((dict(DD_XWAYLAND_REDRAW="off"), "unset"),
                                (dict(DD_XWAYLAND_REDRAW="on"), "1")):
            with self.subTest(settings=settings):
                _, kwin = self.run_desktop(**settings)
                report = shlex.quote(str(self.program("report-kwin",
                    'printf "%s\\n" "${DD_XWAYLAND_PANVK_ROUTE-unset}" "$DD_XWAYLAND_STARTS" "$$"; echo 1 >"$DD_XWAYLAND_STARTS"')))
                launcher = self.program("launch-kwin", kwin.replace(
                    "/usr/local/bin/droiddeck-kwin-mesa /usr/bin/kwin_wayland", report).replace(
                    "/usr/bin/kwin_wayland", report))
                env = self.env | {"DD_XWAYLAND_PANVK_ROUTE": "1", "XDG_RUNTIME_DIR": str(self.root)}
                seen, record, pid = subprocess.check_output([launcher], env=env, text=True, timeout=10).splitlines()
                self.assertEqual(seen, route)
                self.assertEqual(record, str(self.root / ("droiddeck-xwayland-starts." + pid)))
                self.assertIn('rm -f "$DD_XWAYLAND_STARTS"', kwin)

    def test_every_desktop_starts_the_display_server_through_the_fallback(self):
        launcher = next(line for line in DESKTOP.splitlines() if "GALLIUM_THREAD=0 exec /usr/bin/kwin_wayland" in line)
        self.assertIn("/usr/local/libexec/droiddeck-kwin:$PATH", launcher)
