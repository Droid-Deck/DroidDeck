import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path


PATCH = Path(__file__).resolve().parents[1] / "gamescope/patches/0999-forward-opaque-swapchains.patch"


def added():
    return "\n".join(line[1:] for line in PATCH.read_text().splitlines()
                     if line.startswith("+") and not line.startswith("+++"))


PROBE = r"""
#include <cassert>
#include <cstdint>
#include <cmath>
using std::ceil;

enum class GamescopeUpscaleFilter { LINEAR, NEAREST, FSR, NIS, PIXEL, SGSR };
bool g_bOutputHDREnabled = false;
uint32_t g_uCompositeDebug = 0;
constexpr uint32_t g_nOutputWidth = 1920, g_nOutputHeight = 1080;
constexpr int g_zposBase = 0;
struct CWaylandFb {
    bool client = true, imported = true, attached = true;
    bool ShowsClientBuffer() const { return client; }
    bool GetHostBuffer() const { return attached; }
    CWaylandFb *EnsureImported() { return imported ? this : nullptr; }
};
struct Texture {
    CWaylandFb *fb;
    uint32_t w = 1920, h = 1080;
    uint32_t width() const { return w; }
    uint32_t height() const { return h; }
    CWaylandFb *GetBackendFb() const { return fb; }
};
struct Layer {
    Texture *tex;
    uint32_t uOpaqueSwapchainImages = 4;
    int zpos = 0;
    float opacity = 1;
    struct { float x, y; } scale{1, 1}, offset{0, 0};
    bool yuv = false, hdr_metadata_blob = false, ctm = false;
    bool blackBorder = true;
    GamescopeUpscaleFilter filter = GamescopeUpscaleFilter::LINEAR;
    bool isYcbcr() const { return yuv; }
};
struct FrameInfo_t {
    struct {
        Layer layer;
        int n = 1;
        int count() const { return n; }
        const Layer &get(int i) const { assert(i == 0 && n == 1); return layer; }
    } layers;
};
@predicate@
int main() {
    CWaylandFb fb;
    Texture texture{&fb};
    FrameInfo_t frame{{{&texture}}};
    auto &layer = frame.layers.layer;
    assert(CanForwardOpaqueSwapchain(frame));
    for (unsigned n : {0u, 1u, 2u, 3u}) {
        layer.uOpaqueSwapchainImages = n;
        assert(!CanForwardOpaqueSwapchain(frame));
    }
    layer.uOpaqueSwapchainImages = 8;
    assert(CanForwardOpaqueSwapchain(frame));
#define REJECT(field, value) do { auto old = (field); field = value; assert(!CanForwardOpaqueSwapchain(frame)); field = old; } while (0)
    REJECT(frame.layers.n, 0);
    REJECT(frame.layers.n, 2);
    REJECT(g_uCompositeDebug, 1);
    REJECT(g_bOutputHDREnabled, true);
    REJECT(layer.tex, nullptr);
    REJECT(layer.zpos, 1);
    REJECT(layer.opacity, 0.99f);
    REJECT(layer.yuv, true);
    REJECT(layer.hdr_metadata_blob, true);
    REJECT(layer.ctm, true);
    REJECT(layer.scale.x, 0.5f);
    REJECT(layer.scale.y, 1.5f);
    REJECT(layer.offset.x, 1.0f);
    REJECT(layer.offset.y, -0.5f);
    REJECT(texture.w, 1919);
    REJECT(texture.h, 1081);
    REJECT(texture.fb, nullptr);
    REJECT(fb.imported, false);
    REJECT(fb.client, false);
    REJECT(fb.attached, false);
    texture.w = 848;
    texture.h = 480;
    layer.scale = {1.f / 2.25f, 1.f / 2.25f};
    layer.offset.x = -6;
    assert(CanForwardOpaqueSwapchain(frame));
    REJECT(layer.uOpaqueSwapchainImages, 3);
    REJECT(layer.blackBorder, false);
    REJECT(layer.offset.x, -5.75f);
    REJECT(layer.offset.x, -7.f);
    REJECT(layer.offset.x, 6.f);
    REJECT(layer.offset.y, -1.f);
    REJECT(layer.scale.x, 0.5f);
    REJECT(layer.scale.y, NAN);
    REJECT(fb.attached, false);
    REJECT(fb.client, false);
    for (auto f : {GamescopeUpscaleFilter::NEAREST, GamescopeUpscaleFilter::FSR,
                   GamescopeUpscaleFilter::NIS, GamescopeUpscaleFilter::PIXEL,
                   GamescopeUpscaleFilter::SGSR}) {
        REJECT(layer.filter, f);
    }
    texture.w = 960;
    texture.h = 540;
    layer.offset.x = 0;
    layer.scale = {0.5f, 0.5f};
    layer.blackBorder = false;
    assert(CanForwardOpaqueSwapchain(frame));
    for (float scale : {0.0f, -1.0f, 0.49999f, 0.50001f, 1.0001f, NAN, INFINITY}) {
        layer.scale = {scale, scale};
        assert(!CanForwardOpaqueSwapchain(frame));
    }
    layer.scale = {0.5f, 0.5f};
    layer.blackBorder = true;
    texture.h = 510;
    layer.offset.y = -30.f;
    assert(CanForwardOpaqueSwapchain(frame));
    REJECT(layer.offset.y, -30.5f);
    REJECT(layer.offset.y, INFINITY);
    REJECT(layer.offset.y, NAN);
    REJECT(texture.w, 961);
    REJECT(texture.w, 959);
}
"""


class OpaqueSwapchainTest(unittest.TestCase):
    def test_forwarding_requires_an_imported_client_swapchain_and_exact_destination(self):
        compiler = shutil.which("g++") or shutil.which("clang++")
        if not compiler:
            self.skipTest("no C++ compiler")
        source = added()
        start = source.index("static bool CanForwardOpaqueSwapchain")
        end = source.index("\n    }", start) + 6
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / "predicate"
            probe = PROBE.replace("@predicate@", source[start:end])
            subprocess.run([compiler, "-std=c++20", "-Wall", "-Wextra", "-Werror", "-include", "initializer_list",
                            "-x", "c++", "-", "-o", str(binary)], input=probe, text=True, check=True)
            subprocess.run([str(binary)], check=True, timeout=10)

    def test_metadata_is_per_commit_and_does_not_override_other_composition_reasons(self):
        code = added()
        for required in ("m_Layers[m_nCount].uOpaqueSwapchainImages = 0", "flags & PaintWindowFlag::BasePlane",
                         "!lastCommit->is_steam", "layer->tex == lastCommit->vulkanTex",
                         "VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR", "VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR",
                         "VK_COLOR_SPACE_SRGB_NONLINEAR_KHR", "bEarlyRelease && !bNeedsFullComposite &&",
                         "bNeedsFullComposite |= bEarlyRelease && !bForwardOpaque"):
            self.assertIn(required, code)


if __name__ == "__main__":
    unittest.main()
