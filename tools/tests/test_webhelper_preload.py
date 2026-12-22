import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

PRELOAD = Path(__file__).resolve().parents[1] / "linuxfs/preload"

PROGRAM = r"""
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
char *const *dd_webhelper_argv(const char *path, char *const argv[], char *const envp[]);
int main(int argc, char **argv, char **environ) {
  const char *mode = getenv("TEST_NODE_MODE_CHILD");
  static char node[64];
  snprintf(node, sizeof node, "ELECTRON_RUN_AS_NODE=%s", mode ? mode : "");
  const char *x = getenv("TEST_DISPLAY");
  static char display[64];
  snprintf(display, sizeof display, "DISPLAY=%s", x ? x : "");
  int count = 0, n = 0;
  while (environ[count]) count++;
  char *envp[count + 3];
  envp[n++] = mode ? node : "PATH=/usr/bin";
  if (x) envp[n++] = display;
  for (int i = 0; i < count; i++)
    if (!strncmp(environ[i], "TEST_CHILD_", 11)) envp[n++] = environ[i] + 11;
  envp[n] = NULL;
  char *const *out = dd_webhelper_argv(argv[1], argv + 1, envp);
  for (int i = 0; out[i]; i++) printf("%s\n", out[i]);
  return 0;
}
"""

WEBHELPER = "/root/.local/share/Steam/steamrtarm64/steamwebhelper"


@unittest.skipUnless(shutil.which("cc"), "needs cc")
class WebhelperPreloadTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = Path(tempfile.mkdtemp())
        source = cls.tmp / "program.c"
        source.write_text(PROGRAM)
        cls.program = cls.tmp / "program"
        subprocess.run(["cc", "-O2", "-Wall", "-Werror", "-o", str(cls.program), str(source),
                        str(PRELOAD / "webhelper.c")], check=True)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.tmp, ignore_errors=True)

    def argv(self, *args, spec=None, node_child=False, parent_node=False, display=None, session=None):
        env = {k: v for k, v in os.environ.items() if k not in ("DD_WEBHELPER_ARGS", "TEST_DISPLAY")}
        env = {k: v for k, v in env.items() if not k.startswith("TEST_CHILD_")}
        env.update({"TEST_CHILD_" + key: value for key, value in (session or {}).items()})
        if display is not None:
            env["TEST_DISPLAY"] = display
        env.pop("ELECTRON_RUN_AS_NODE", None)
        if spec is not None:
            env["DD_WEBHELPER_ARGS"] = spec
        if node_child is not False:
            env["TEST_NODE_MODE_CHILD"] = "1" if node_child is True else node_child
        else:
            env.pop("TEST_NODE_MODE_CHILD", None)
        if parent_node:
            env["ELECTRON_RUN_AS_NODE"] = "1"
        result = subprocess.run([str(self.program), *args], env=env, capture_output=True, text=True, check=True)
        return result.stdout.splitlines()

    def chromium(self, directory, name):
        root = self.tmp / directory
        root.mkdir(exist_ok=True)
        executable = root / name
        executable.touch()
        (root / "chrome-sandbox").touch()
        return str(executable)

    def test_the_browser_process_keeps_its_helpers_in_process(self):
        out = self.argv(WEBHELPER, "-lang=en_US", "--enable-features=A", "--no-sandbox", "--disable-features=B,C")
        self.assertEqual(out, [WEBHELPER, "-lang=en_US", "--no-sandbox", "--no-zygote", "--in-process-gpu",
                               "--enable-features=A", "--disable-features=B,C,AudioServiceOutOfProcess"])

    def test_feature_lists_are_added_when_steam_passes_none(self):
        out = self.argv(WEBHELPER, spec="+X -Y")
        self.assertEqual(out, [WEBHELPER, "--enable-features=X", "--disable-features=Y"])

    def test_child_processes_and_other_programs_are_left_alone(self):
        child = [WEBHELPER, "--type=renderer", "--enable-features=A"]
        self.assertEqual(self.argv(*child), child)
        other = ["/usr/bin/steam", "--enable-features=A"]
        self.assertEqual(self.argv(*other), other)

    def test_node_mode_from_the_child_environment_skips_sandbox_injection(self):
        code = self.chromium("vscode", "code")
        self.assertEqual(self.argv(code, node_child=True), [code])

    def test_any_nonempty_node_mode_value_skips_sandbox_injection(self):
        code = self.chromium("vscode-true", "code")
        for value in ("true", "0", "yes"):
            self.assertEqual(self.argv(code, node_child=value), [code])

    def test_empty_node_mode_value_still_gets_sandbox_flag(self):
        chrome = self.chromium("chromium-empty-mode", "chrome")
        self.assertEqual(self.argv(chrome, node_child=""), [chrome, "--no-sandbox"])

    def test_non_browser_helper_beside_chrome_sandbox_skips_injection_in_node_mode(self):
        helper = self.chromium("vscode-helper", "remote-cli")
        self.assertEqual(self.argv(helper, node_child=True), [helper])

    def test_chromium_gui_launch_still_gets_sandbox_flag_from_explicit_environment(self):
        chrome = self.chromium("chromium", "chrome")
        self.assertEqual(self.argv(chrome), [chrome, "--no-sandbox"])

    def test_parent_node_mode_does_not_override_the_explicit_child_environment(self):
        chrome = self.chromium("chromium-parent-mode", "chrome")
        self.assertEqual(self.argv(chrome, parent_node=True), [chrome, "--no-sandbox"])

    def test_a_link_to_an_electron_app_gets_the_sandbox_flag(self):
        app = self.chromium("vesktop", "vesktop")
        link = self.tmp / "bin-vesktop"
        link.symlink_to(app)
        self.assertEqual(self.argv(str(link), "%U"), [str(link), "--no-sandbox", "%U"])

    def test_an_app_whose_sandbox_helper_is_one_folder_up_gets_the_flag(self):
        root = self.tmp / "nested"
        (root / "bin").mkdir(parents=True)
        (root / "chrome-sandbox").touch()
        (root / "bin/app").touch()
        self.assertEqual(self.argv(str(root / "bin/app")), [str(root / "bin/app"), "--no-sandbox"])

    def test_a_chromium_app_starting_a_program_from_its_own_folder_leaves_it_alone(self):
        handler = self.chromium("chrome-app", "chrome_crashpad_handler")
        browser = self.tmp / "chrome-app/chrome"
        shutil.copy(self.program, browser)
        out = subprocess.run([str(browser), handler, "--database=/tmp/x"], env={"TEST_DISPLAY": ":0", "ELECTRON_RUN_AS_NODE": "1"},
                             capture_output=True, text=True, check=True).stdout.splitlines()
        self.assertEqual([handler, "--database=/tmp/x"], out)

    def test_a_chromium_app_starting_another_chromium_app_still_flags_it(self):
        other = self.chromium("other-app", "chrome")
        editor = self.tmp / "editor-app/code"
        self.chromium("editor-app", "code")
        shutil.copy(self.program, editor)
        out = subprocess.run([str(editor), other], env={"ELECTRON_RUN_AS_NODE": "1"},
                             capture_output=True, text=True, check=True).stdout.splitlines()
        self.assertEqual([other, "--no-sandbox"], out)

    def test_with_an_x_display_chromium_apps_use_x11(self):
        chrome = self.chromium("chromium-x11", "chrome")
        self.assertEqual(self.argv(chrome, "--new-window", display=":0"),
                         [chrome, "--no-sandbox", "--ozone-platform=x11", "--new-window"])
        self.assertEqual(self.argv(chrome, "--no-sandbox", display=":0"),
                         [chrome, "--ozone-platform=x11", "--no-sandbox"])

    def test_an_explicit_platform_and_sandbox_choice_is_kept(self):
        chrome = self.chromium("chromium-own-flags", "chrome")
        own = [chrome, "--no-sandbox", "--ozone-platform=wayland"]
        self.assertEqual(self.argv(*own, display=":0"), own)

    def test_other_programs_with_an_x_display_are_left_alone(self):
        self.assertEqual(self.argv("/usr/bin/steam", display=":0"), ["/usr/bin/steam"])

    def test_mali_desktop_chromium_uses_wayland_without_probing_the_standin(self):
        chrome = self.chromium("mali-browser", "chrome")
        desktop = {"DD_MALI_RENDER_STANDIN": "1", "XDG_SESSION_TYPE": "wayland", "WAYLAND_DISPLAY": "wayland-1"}
        wayland, node = "--ozone-platform=wayland", "--render-node-override="
        for args, added in [
            ([], [wayland, node]),
            ([wayland], [node]),
            (["--render-node-override=/dev/custom"], [wayland]),
            ([wayland, node], []),
            (["--ozone-platform=x11"], []),
            (["--headless=new"], []),
            (["--", "--ozone-platform=x11"], [wayland, node]),
        ]:
            with self.subTest(args=args):
                self.assertEqual(self.argv(chrome, "--no-sandbox", *args, display=":0", session=desktop),
                                 [chrome, *added, "--no-sandbox", *args])
        self.assertEqual(self.argv(chrome, "--type=renderer", session=desktop), [chrome, "--type=renderer"])
        self.assertEqual(self.argv(chrome, session=desktop, node_child=True), [chrome])
        self.assertEqual(self.argv("/usr/bin/true", session=desktop), ["/usr/bin/true"])

    def test_process_marker_after_option_terminator_does_not_enable_injection(self):
        chrome = self.chromium("positional-marker", "chromium")
        args = [chrome, "--", "--type=renderer"]
        self.assertEqual(self.argv(*args), args)
        session = {"DD_MALI_RENDER_STANDIN": "1", "XDG_SESSION_TYPE": "wayland", "WAYLAND_DISPLAY": "wayland-1"}
        self.assertEqual(self.argv(*args, session=session), args)

    def test_kpad_native_chromium_keeps_webgl_on_the_auto_wayland_route(self):
        app = self.chromium("kpad", "chromium")
        desktop = {"DD_MALI_RENDER_STANDIN": "1", "XDG_SESSION_TYPE": "wayland", "WAYLAND_DISPLAY": "wayland-1",
                   "DD_OPEN_DRIVER": "1", "DD_DEVICE_NAME": "25079RPDCC"}
        flag = "--disable-gpu-compositing"
        out = self.argv(app, "--new-window", session=desktop)
        self.assertIn(flag, out)
        self.assertIn("--ozone-platform=wayland", out)
        self.assertIn("--render-node-override=", out)
        self.assertNotIn("--disable-gpu", out)
        self.assertEqual(self.argv(app, flag, session=desktop).count(flag), 1)
        for override in ("--ozone-platform=x11", "--ozone-platform=wayland", "--render-node-override=/dev/dri/renderD129",
                         "--headless", "--type=gpu-process", "--use-angle=vulkan", "--use-gl=desktop",
                         "--disable-gpu", "--enable-gpu-compositing", "--disable-software-rasterizer"):
            with self.subTest(override=override):
                out = self.argv(app, override, session=desktop)
                self.assertNotIn(flag, out)
                self.assertIn(override, out)
        for change in ({"DD_DEVICE_NAME": "other"}, {"DD_OPEN_DRIVER": "0"}, {"DD_MALI_RENDER_STANDIN": "0"},
                       {"GAMESCOPE_WAYLAND_DISPLAY": "gamescope-0"}, {"DD_DESKTOP_GPU_CHILD": "1"}):
            with self.subTest(change=change):
                self.assertNotIn(flag, self.argv(app, session={**desktop, **change}))
        self.assertNotIn(flag, self.argv(self.chromium("other", "electron"), session=desktop))

    def test_nested_sessions_and_desktops_without_a_wayland_socket_keep_x11(self):
        chrome = self.chromium("mali-nested", "chrome")
        session = {"DD_MALI_RENDER_STANDIN": "1", "XDG_SESSION_TYPE": "wayland"}
        for extra in ({}, {"WAYLAND_DISPLAY": "w", "GAMESCOPE_WAYLAND_DISPLAY": "g"},
                      {"WAYLAND_DISPLAY": "w", "DD_INSIDE": "1"}, {"WAYLAND_DISPLAY": "w", "DD_DESKTOP_GPU_CHILD": "1"}):
            with self.subTest(extra=extra):
                self.assertEqual(self.argv(chrome, display=":0", session={**session, **extra}),
                                 [chrome, "--no-sandbox", "--ozone-platform=x11"])

    def test_stock_turns_it_off(self):
        args = [WEBHELPER, "--enable-features=A"]
        self.assertEqual(self.argv(*args, spec="stock"), args)

    def test_angle_switches_are_appended_with_the_gpu_process_kept_out_of_process(self):
        out = self.argv(WEBHELPER, "-lang=en_US", "--enable-features=A", spec="--use-gl=angle --use-angle=vulkan")
        self.assertEqual(out, [WEBHELPER, "-lang=en_US", "--use-gl=angle", "--use-angle=vulkan",
                               "--enable-features=A"])
        self.assertNotIn("--in-process-gpu", out)

    def test_vulkan_compositing_features_join_steams_feature_list(self):
        out = self.argv(WEBHELPER, "--enable-features=PlatformHEVCDecoderSupport,V4L2VideoDecode",
                        spec="--use-gl=angle --use-angle=vulkan +Vulkan +VulkanFromANGLE +DefaultANGLEVulkan")
        self.assertEqual(out, [WEBHELPER, "--use-gl=angle", "--use-angle=vulkan",
                               "--enable-features=PlatformHEVCDecoderSupport,V4L2VideoDecode,"
                               "Vulkan,VulkanFromANGLE,DefaultANGLEVulkan"])

    def gamescope_layer_setting(self, name, *args):
        folder = Path(tempfile.mkdtemp(dir=self.tmp))
        source = folder / "layer.c"
        source.write_text("#include <stdio.h>@#include <stdlib.h>@int main(void) { const char *v = "
                          "getenv(LAYER); puts(v ? v : EMPTY); return 0; }@".replace("@", chr(10)))
        program = folder / name
        subprocess.run(["cc", '-DLAYER="DISABLE_GAMESCOPE_WSI"', '-DEMPTY=""', "-o", str(program), str(source),
                        str(PRELOAD / "webhelper.c")], check=True)
        env = {k: v for k, v in os.environ.items() if k != "DISABLE_GAMESCOPE_WSI"}
        return subprocess.run([str(program), *args], env=env, capture_output=True, text=True, check=True).stdout.strip()

    def test_a_web_helper_on_vulkan_does_without_gamescopes_layer(self):
        self.assertEqual(self.gamescope_layer_setting("steamwebhelper", "--type=gpu-process", "--use-angle=vulkan"), "1")

    def test_other_web_helpers_and_programs_keep_gamescopes_layer(self):
        self.assertEqual(self.gamescope_layer_setting("steamwebhelper", "--use-angle=gl"), "")
        self.assertEqual(self.gamescope_layer_setting("steamwebhelper"), "")
        self.assertEqual(self.gamescope_layer_setting("game", "--use-angle=vulkan"), "")

    def test_an_empty_setting_means_the_default(self):
        self.assertIn("--no-zygote", self.argv(WEBHELPER, spec=""))


if __name__ == "__main__":
    unittest.main()
