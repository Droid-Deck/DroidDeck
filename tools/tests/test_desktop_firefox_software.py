import os
from pathlib import Path
import subprocess
import unittest


DESKTOP = (Path(__file__).resolve().parents[1] / 'linuxfs/desktop/droiddeck-desktop').read_text()
SESSION = (Path(__file__).resolve().parents[1] / 'linuxfs/overlay/usr/local/bin/droiddeck-session').read_text()
START = 'if [ "$(cat /usr/share/droiddeck/kwin-compositor 2>/dev/null)" = opengl ]; then'
LINE = '\n  [ "${DD_STEAM_GL_PRESENT:-}" = 1 ] || [ "${DD_FIREFOX_SOFTWARE_RENDER:-}" = 1 ] && export MOZ_ACCELERATED=0\n'


class DesktopFirefoxSoftwareTest(unittest.TestCase):
    def firefox_environment(self, gl_present=None, firefox_software=None):
        head = DESKTOP[:DESKTOP.index('\n', DESKTOP.index('export MOZ_ENABLE_WAYLAND=1'))]
        head = head[head.rindex('\n') + 1:]
        block = DESKTOP[DESKTOP.index(START):]
        block = block[block.index('\n') + 1:block.index('\n  if [ -z "${KWIN_RENDER_NODES:-}" ]')]
        environment = {key: value for key, value in os.environ.items()
                       if key not in ('DD_STEAM_GL_PRESENT', 'DD_FIREFOX_SOFTWARE_RENDER', 'MOZ_ENABLE_WAYLAND', 'MOZ_ACCELERATED')}
        if gl_present is not None:
            environment['DD_STEAM_GL_PRESENT'] = gl_present
        if firefox_software is not None:
            environment['DD_FIREFOX_SOFTWARE_RENDER'] = firefox_software
        script = head + '\n' + block + '\nsh -c \'echo "wayland:${MOZ_ENABLE_WAYLAND:-unset} accelerated:${MOZ_ACCELERATED:-unset}"\''
        result = subprocess.run(['bash', '-c', script], env=environment, capture_output=True,
                                text=True, timeout=5)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.strip().splitlines()[-1]

    def test_system_powervr_desktop_runs_firefox_on_wayland_with_software_rendering(self):
        self.assertEqual('wayland:1 accelerated:0', self.firefox_environment('1'))

    def test_xclipse_radv_mesa_runs_firefox_on_wayland_with_software_rendering(self):
        self.assertEqual('wayland:1 accelerated:0', self.firefox_environment(None, '1'))

    def test_other_drivers_keep_firefox_hardware_rendering(self):
        self.assertEqual('wayland:1 accelerated:unset', self.firefox_environment(None))
        self.assertEqual('wayland:1 accelerated:unset', self.firefox_environment('0'))
        self.assertEqual('wayland:1 accelerated:unset', self.firefox_environment('0', '0'))

    def test_override_is_set_before_plasma(self):
        self.assertLess(DESKTOP.index(LINE), DESKTOP.index('droiddeck-session-bus -- startplasma-wayland'))

    def mali_after_driver_selection(self, standin="1", driver="1", bridge=None, release=None, override=None):
        start = DESKTOP.index('  export PATH=/run/droiddeck/kwin:$PATH')
        block = DESKTOP[start:DESKTOP.index('\nfi', start)]
        env = dict(PATH=os.defpath, MOZ_ENABLE_WAYLAND="1", KWIN_COMPOSE="O2")
        for name, value in (("DD_MALI_RENDER_STANDIN", standin), ("DD_OPEN_DRIVER", driver), ("DD_VKBRIDGE", bridge),
                            ("DD_VKBRIDGE_MALI_RELEASE", release), ("MOZ_ACCELERATED", override)):
            if value is not None:
                env[name] = value
        result = subprocess.run(
            ["bash", "-eu", "-c", block + "\n/usr/bin/env"], env=env, check=True,
            text=True, capture_output=True, timeout=5,
        )
        settings = dict(line.split("=", 1) for line in result.stdout.splitlines())
        self.assertEqual("1", settings["MOZ_ENABLE_WAYLAND"])
        self.assertEqual("O2", settings["KWIN_COMPOSE"])
        self.assertNotIn("LIBGL_ALWAYS_SOFTWARE", settings)
        return settings.get("MOZ_ACCELERATED")

    def test_open_mali_driver_uses_software_webrender(self):
        self.assertEqual("0", self.mali_after_driver_selection())

    def test_bridge_uses_software_webrender_before_dual_source_blending(self):
        bridge = dict(bridge="1", driver=None)
        self.assertEqual("0", self.mali_after_driver_selection(release="27", **bridge))
        self.assertEqual("0", self.mali_after_driver_selection(release="44", **bridge))
        self.assertIsNone(self.mali_after_driver_selection(release="49", **bridge))
        self.assertIsNone(self.mali_after_driver_selection(release="54", **bridge))
        self.assertIsNone(self.mali_after_driver_selection(**bridge))

    def test_split_session_follows_the_applications_driver(self):
        self.assertEqual("0", self.mali_after_driver_selection(bridge="0", release="54"))

    def test_keep_other_drivers_and_explicit_firefox_choices(self):
        self.assertIsNone(self.mali_after_driver_selection(standin=None))
        self.assertIsNone(self.mali_after_driver_selection(driver="0"))
        self.assertIsNone(self.mali_after_driver_selection(standin=None, driver=None))
        self.assertEqual("1", self.mali_after_driver_selection(override="1"))
        self.assertEqual("1", self.mali_after_driver_selection(bridge="1", release="27", override="1"))

    def test_session_reads_the_arm_driver_release(self):
        function = SESSION[SESSION.index("dd_vkbridge_mali_release() {"):]
        function = function[:function.index("}") + 1]
        def release(text):
            return subprocess.run(["bash", "-c", function + "; dd_vkbridge_mali_release"], input=text, check=True,
                                  text=True, capture_output=True, timeout=5).stdout.strip()
        self.assertEqual("27", release("  driverName  = Mali-G52\n\tdriverInfo         = v1.r27p0-01eac0.0123 (vkbridge)\n"))
        self.assertEqual("54", release("driverInfo = v1.r54p1-11eac0 (vkbridge)"))
        self.assertEqual("", release("driverInfo = Mesa 26.0.8"))
        self.assertEqual("", release(""))


if __name__ == '__main__':
    unittest.main()
