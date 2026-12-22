import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

if __package__:
    from .test_output_refresh import SOURCE, extract_function
else:
    from test_output_refresh import SOURCE, extract_function


@unittest.skipUnless(shutil.which("cc"), "requires a C compiler")
class OverlayPlanesTest(unittest.TestCase):
    def test_combined_frames_do_not_immediately_reopen_the_overlay(self):
        source = SOURCE.read_text()
        header = SOURCE.with_name("sc_layer.h").read_text()
        results = header[header.index("enum sc_overlay_result "):].split(";", 1)[0] + ";"
        helpers = "\n".join(extract_function(source, name)
                            for name in ("note_overlay_result", "tell_overlay_planes"))
        program = """
#include <assert.h>
#include <stdint.h>
#include <stddef.h>
struct surface { int resource; };
struct vkp_image { struct surface *owner; };
static struct surface *surface_for_image(const struct vkp_image *image) { return image->owner; }
static int wl_resource_get_client(int resource) { return resource / 10; }
static int g_zero_copy = 1, g_display_buffer_driver = 1, g_overlay_planes_told = -1;
static int g_overlay_retry_pending;
static int affordable = 1, changes, applied;
static int sc_layer_overlay_affordable(void) { return affordable; }
static void droiddeck_on_overlay_planes(int planes) { changes++; applied = planes; }
static int hides;
static void sc_layer_hide_overlay(void) { hides++; }
""" + results + helpers + """
int main(void) {
    const int64_t ms = 1000000;
    tell_overlay_planes(ms);
    assert(changes == 1 && applied == 1);
    affordable = 0;
    tell_overlay_planes(2*ms);
    assert(changes == 2 && applied == 0);
    for (int i = 3; i < 60000; i += 10) {
        affordable = !applied;
        tell_overlay_planes(i*ms);
    }
    assert(changes == 4 && applied == 0);
    affordable = 1;
    tell_overlay_planes(63000*ms);
    assert(changes == 5 && applied == 1);
    assert(g_overlay_retry_pending);
    // The command is retried twice while Gamescope still shows the combined image.
    tell_overlay_planes(67000*ms);
    affordable = 0;
    tell_overlay_planes(67100*ms);
    affordable = 1;
    tell_overlay_planes(67200*ms);
    tell_overlay_planes(70200*ms);
    assert(applied == 0);
    tell_overlay_planes(127200*ms);
    assert(applied == 1);
    struct surface game = {10}, split = {11}, host = {20};
    struct vkp_image overlay = {&split}, unrelated = {&host};
    note_overlay_result(SC_OVERLAY_SHOWN, &game, &unrelated);
    assert(g_overlay_retry_pending && !hides);
    note_overlay_result(SC_OVERLAY_DROPPED, &game, &overlay);
    assert(g_overlay_retry_pending && !hides);
    note_overlay_result(SC_OVERLAY_NONE, &game, NULL);
    assert(g_overlay_retry_pending && hides == 1);
    note_overlay_result(SC_OVERLAY_SHOWN, &game, &overlay);
    assert(!g_overlay_retry_pending && hides == 1);
    affordable = 0;
    tell_overlay_planes(127300*ms);
    affordable = 1;
    tell_overlay_planes(127400*ms);
    affordable = 0;
    tell_overlay_planes(128400*ms);
    affordable = 1;
    tell_overlay_planes(129400*ms);
    assert(applied == 0);
    tell_overlay_planes(131400*ms);
    assert(applied == 1);
    affordable = 0;
    tell_overlay_planes(131500*ms);
    g_zero_copy = 0;
    tell_overlay_planes(131600*ms);
    assert(applied == -1 && !g_overlay_retry_pending);
    g_zero_copy = affordable = 1;
    tell_overlay_planes(131700*ms);
    assert(applied == 1);
    g_display_buffer_driver = 0;
    tell_overlay_planes(131800*ms);
    assert(applied == -1);
}
"""
        with tempfile.TemporaryDirectory() as folder:
            binary = Path(folder) / "planes"
            subprocess.run(["cc", "-std=c11", "-Wall", "-Werror", "-x", "c", "-", "-o", binary],
                           input=program, text=True, check=True)
            subprocess.run([binary], check=True)
