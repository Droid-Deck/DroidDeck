import os
import re
import subprocess
import unittest
from pathlib import Path

SESSION = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-session"
KEYS = ("DD_VKBRIDGE_WEBHELPER_ARGS", "DD_VKBRIDGE_CEF_ANGLE", "DD_VKBRIDGE_CEF_VULKAN", "DD_VKBRIDGE_MALI_ARCH")
BASE = "--no-zygote --in-process-gpu -AudioServiceOutOfProcess"


def layout_function():
    match = re.search(r"^dd_webhelper_layout\(\) \{\n.*?^\}\n", SESSION.read_text(), re.M | re.S)
    return match.group(0) if match else None


def arch_function():
    match = re.search(r"^dd_vkbridge_mali_arch\(\) \{\n.*?^\}\n", SESSION.read_text(), re.M | re.S)
    return match.group(0) if match else None


def bridge_defaults():
    """The Steam block's two default lines, as the session has them."""
    match = re.search(r'^ *if \[ "\$\{DD_VKBRIDGE_MALI_ARCH:-0\}" -ge \d+ \].*\n *: "\$\{DD_VKBRIDGE_CEF_ANGLE=vulkan\}".*\n',
                      SESSION.read_text(), re.M)
    return match.group(0) if match else None


def adapter_line(vendor, device, shown_vendor=None, shown_device=None):
    return ('== vkbridge: vkbridge info [droiddeck-vkbri 1]: adapter: shown name="GPU" vendor=%s device=%s type=1 '
            'api=1.3.305 | real name="GPU" vendor=%s device=%s | spoof=off'
            % (shown_vendor or vendor, shown_device or device, vendor, device))


class WebhelperLayoutTest(unittest.TestCase):
    def layout(self, **settings):
        function = layout_function()
        self.assertIsNotNone(function, "droiddeck-session lacks dd_webhelper_layout()")
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        env.update(settings)
        return subprocess.run(["bash", "-c", "set -u\n" + function + "dd_webhelper_layout\n"], env=env,
                              capture_output=True, text=True, check=True).stdout.strip()

    def test_unset_keeps_steams_own_layout(self):
        self.assertEqual(self.layout(), "stock")

    def test_angle_on_vulkan_brings_chromiums_vulkan_compositing(self):
        self.assertEqual(self.layout(DD_VKBRIDGE_CEF_ANGLE="vulkan"),
                         BASE + " --use-gl=angle --use-angle=vulkan +Vulkan +VulkanFromANGLE +DefaultANGLEVulkan")

    def test_vulkan_compositing_can_be_left_off_without_zygotes(self):
        self.assertEqual(self.layout(DD_VKBRIDGE_CEF_ANGLE="vulkan", DD_VKBRIDGE_CEF_VULKAN="0"),
                         BASE + " --use-gl=angle --use-angle=vulkan")

    def test_other_angle_backends_get_only_the_angle_switches(self):
        self.assertEqual(self.layout(DD_VKBRIDGE_CEF_ANGLE="gl"), BASE + " --use-gl=angle --use-angle=gl")

    def test_explicit_layout_wins(self):
        self.assertEqual(self.layout(DD_VKBRIDGE_CEF_ANGLE="vulkan", DD_VKBRIDGE_WEBHELPER_ARGS="--x +Y"),
                         "--x +Y")

    def test_the_steam_block_uses_it(self):
        self.assertIn("DD_WEBHELPER_ARGS=$(dd_webhelper_layout)", SESSION.read_text())

    def test_the_gpu_ui_on_the_bridge_defaults_to_angle_on_vulkan_without_vulkan_compositing(self):
        text = SESSION.read_text()
        gpu = text.index('elif [ "${_dd_cef[0]}" = -cef-force-gpu ]; then')
        software = text.rindex('_dd_cef=(-cef-disable-gpu -cef-disable-gpu-compositing)', 0, gpu)
        defaults = text.index(': "${DD_VKBRIDGE_CEF_ANGLE=vulkan}" "${DD_VKBRIDGE_CEF_VULKAN=0}"', gpu)
        self.assertLess(software, gpu)
        self.assertLess(defaults, text.index("DD_WEBHELPER_ARGS=$(dd_webhelper_layout)", gpu))
        self.assertLess(defaults, text.index("\n      fi\n", gpu))

    def test_the_defaults_give_way_to_settings(self):
        script = ': "${DD_VKBRIDGE_CEF_ANGLE=vulkan}" "${DD_VKBRIDGE_CEF_VULKAN=0}"\n' + layout_function() + "dd_webhelper_layout\n"
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        run = lambda **s: subprocess.run(["bash", "-c", "set -u\n" + script], env={**env, **s},
                                         capture_output=True, text=True, check=True).stdout.strip()
        self.assertEqual(run(), BASE + " --use-gl=angle --use-angle=vulkan")
        self.assertEqual(run(DD_VKBRIDGE_CEF_VULKAN="1"),
                         BASE + " --use-gl=angle --use-angle=vulkan +Vulkan +VulkanFromANGLE +DefaultANGLEVulkan")
        self.assertEqual(run(DD_VKBRIDGE_CEF_ANGLE="gl"), BASE + " --use-gl=angle --use-angle=gl")

    def test_empty_settings_are_kept_as_set(self):
        script = ': "${DD_VKBRIDGE_CEF_ANGLE=vulkan}" "${DD_VKBRIDGE_CEF_VULKAN=0}"\n' + layout_function() + "dd_webhelper_layout\n"
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        run = lambda **s: subprocess.run(["bash", "-c", "set -u\n" + script], env={**env, **s},
                                         capture_output=True, text=True, check=True).stdout.strip()
        self.assertEqual(run(DD_VKBRIDGE_CEF_ANGLE=""), "stock")
        self.assertEqual(run(DD_VKBRIDGE_CEF_VULKAN=""),
                         BASE + " --use-gl=angle --use-angle=vulkan +Vulkan +VulkanFromANGLE +DefaultANGLEVulkan")

    def arch(self, text):
        function = arch_function()
        self.assertIsNotNone(function, "droiddeck-session lacks dd_vkbridge_mali_arch()")
        return subprocess.run(["bash", "-c", "set -u\n" + function + "dd_vkbridge_mali_arch\n"], input=text,
                              capture_output=True, text=True, check=True).stdout.strip()

    def test_the_mali_architecture_comes_from_the_real_adapter(self):
        smoke = "PASS instance\n" + adapter_line("0x13b5", "0xe8800010") + "\nPASS physical device: Mali-G1-Ultra MC12\n"
        self.assertEqual(self.arch(smoke), "14")
        self.assertEqual(self.arch(adapter_line("0x13b5", "0x92020010")), "9")
        self.assertEqual(self.arch(adapter_line("0x13b5", "0xa8620010")), "10")
        self.assertEqual(self.arch(adapter_line("0x13b5", "0xd8300010")), "13")
        self.assertEqual(self.arch(adapter_line("0x13b5", "0xe8800010", "0x1002", "0x73bf")), "14", "a spoofed id is ignored")
        self.assertEqual(self.arch(adapter_line("0x13b5", "0x92020010", "0x13b5", "0xe8800010")), "9")

    def test_no_architecture_without_a_mali_adapter_line(self):
        self.assertEqual(self.arch(""), "")
        self.assertEqual(self.arch("FAIL physical device\n"), "")
        self.assertEqual(self.arch(adapter_line("0x5143", "0x43050a01")), "", "not a Mali")
        self.assertEqual(self.arch(adapter_line("0x13b5", "0x1234")), "", "not a full device id")

    def test_the_session_exports_the_architecture_after_the_self_test(self):
        text = SESSION.read_text()
        smoke = text.index("dd_vkb_smoke=$(timeout 60 /usr/local/bin/droiddeck-vkbridge-smoke 2>&1)")
        read = text.index('DD_VKBRIDGE_MALI_ARCH=$(printf \'%s\\n\' "$dd_vkb_smoke" | dd_vkbridge_mali_arch)', smoke)
        self.assertLess(read, text.index("unset dd_vkb_smoke", smoke))
        self.assertLess(text.index("dd_vkbridge_mali_arch() {"), smoke, "defined before the self-test runs")

    def bridge_layout(self, **settings):
        defaults = bridge_defaults()
        self.assertIsNotNone(defaults, "the Steam block lacks the architecture default")
        env = {k: v for k, v in os.environ.items() if k not in KEYS}
        env.update(settings)
        return subprocess.run(["bash", "-c", "set -u\n" + defaults + layout_function() + "dd_webhelper_layout\n"], env=env,
                              capture_output=True, text=True, check=True).stdout.strip()

    def test_mali_architecture_13_and_later_default_to_angle_on_gl(self):
        self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH="13"), BASE + " --use-gl=angle --use-angle=gl")
        self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH="14"), BASE + " --use-gl=angle --use-angle=gl")
        self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH="15"), BASE + " --use-gl=angle --use-angle=gl")

    def test_older_or_unknown_malis_keep_angle_on_vulkan(self):
        for arch in ("9", "10", "11", "12", "", "x"):
            self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH=arch), BASE + " --use-gl=angle --use-angle=vulkan", arch)
        self.assertEqual(self.bridge_layout(), BASE + " --use-gl=angle --use-angle=vulkan")

    def test_settings_still_win_over_the_architecture_default(self):
        self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH="14", DD_VKBRIDGE_CEF_ANGLE="vulkan"),
                         BASE + " --use-gl=angle --use-angle=vulkan")
        self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH="14", DD_VKBRIDGE_CEF_ANGLE=""), "stock")
        self.assertEqual(self.bridge_layout(DD_VKBRIDGE_MALI_ARCH="14", DD_VKBRIDGE_WEBHELPER_ARGS="--x"), "--x")

    def turnip_layout(self, angle, driver, **settings):
        match = re.search(r"^dd_webhelper_turnip_layout[(][)] [{]$.*?^[}]$", SESSION.read_text(), re.M | re.S)
        self.assertIsNotNone(match, "droiddeck-session lacks dd_webhelper_turnip_layout()")
        env = {k: v for k, v in os.environ.items() if k != "DD_STEAM_UI_VULKAN"}
        env.update(settings)
        script = "set -u;" + match.group(0) + ";dd_webhelper_turnip_layout " + chr(34) + "$1" + chr(34) + " " + chr(34) + "$2" + chr(34)
        return subprocess.run(["bash", "-c", script, "bash", angle, driver], env=env, capture_output=True, text=True)

    def test_turnip_draws_steams_ui_with_vulkan_in_its_own_gpu_process(self):
        for driver in ("/drivers/DD-Turnip_v1.8.0/libvulkan_freedreno.so",
                       '"library_path": "/usr/lib/aarch64-linux-gnu/libvulkan_freedreno.so"'):
            layout = self.turnip_layout("vulkan", driver).stdout.split()
            self.assertIn("--use-angle=vulkan", layout)
            self.assertIn("+DefaultANGLEVulkan", layout)
            self.assertIn("+PurgeOldCacheEntriesOnTimer", layout)
            self.assertIn("--no-zygote", layout)
            self.assertNotIn("--in-process-gpu", layout, "Chromium has no Vulkan in the browser process")

    def test_other_drivers_and_the_off_switch_keep_the_default_layout(self):
        turnip = "/usr/lib/libvulkan_freedreno.so"
        for angle, driver, settings in (("vulkan", "/usr/lib/libvulkan_panfrost.so", {}), ("vulkan", "", {}),
                                        ("gl", turnip, {}), ("vulkan", turnip, {"DD_STEAM_UI_VULKAN": "0"})):
            result = self.turnip_layout(angle, driver, **settings)
            self.assertEqual((result.returncode, result.stdout), (1, ""), (angle, driver, settings))


if __name__ == "__main__":
    unittest.main()
