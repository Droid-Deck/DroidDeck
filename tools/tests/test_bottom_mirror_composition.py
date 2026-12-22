from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "app/src/main/cpp/waylandcomp/src"
APP = ROOT / "app/src/main/java/com/droiddeck/launcher"


class BottomMirrorCompositionTest(unittest.TestCase):
    def test_mirror_requests_composition_until_its_last_consumer_leaves(self):
        panel = (APP / "ui/BottomMirrorPage.kt").read_text()
        self.assertIn("actions.holdComposed(true)", panel)
        self.assertIn("onDispose { actions.holdComposed(false) }", panel)
        activity = (APP / "SessionActivity.kt").read_text()
        hold = activity.split("private fun holdComposedOutput(", 1)[1].split("private fun zeroCopyActive", 1)[0]
        self.assertIn("if (held == wasHeld) return", hold)
        self.assertIn("nativeSetMirrorCapture(held)", hold)
        self.assertIn("if (zeroCopyActive()) WaylandCompositor.nativeSetZeroCopy", hold)
        self.assertIn("CompositorHost.isStarted && !SessionState.hdr && SessionPrefs.zeroCopy", activity)
        self.assertIn("nativeSetZeroCopy(on || SessionPrefs.zeroCopy(this, mode) && composedOutputFree())", activity)
        self.assertIn("nativeSetZeroCopy(composedOutputFree())", hold)
        self.assertNotIn("SessionPrefs.set", hold)

    def test_compositor_selects_readable_surface_without_dropping_unimportable_hdr(self):
        jni = (NATIVE / "waylandcomp_jni.c").read_text()
        self.assertIn("droiddeck_host_mirror_capture(on ? 1 : 0);", jni)
        host = (NATIVE / "droiddeck_ext.c").read_text()
        self.assertIn("case HOST_MIRROR_CAPTURE:\n            droiddeck_set_mirror_capture(m->a);", host)
        compositor = (NATIVE / "compositor.c").read_text()
        self.assertIn("if (g_mirror_capture && hdr_route != 3 && hs.n_hdr > 0) {\n        hdr_route = 2;", compositor)
        self.assertIn("g_zero_copy && !g_mirror_capture && (!framegen || fg_layer)", compositor)
        self.assertIn("if (un && g_zero_copy)", compositor)
        self.assertIn("if (g_zero_copy && droiddeck_color_hdr_open()) note_hdr_unimported", compositor)
        self.assertNotIn("if (g_mirror_capture) ls = NULL", compositor)


if __name__ == "__main__":
    unittest.main()
