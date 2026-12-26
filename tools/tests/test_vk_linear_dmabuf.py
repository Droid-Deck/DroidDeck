import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

from tools.tests.test_vk_external_image_sync import vulkan_include_args
from tools.tests.test_vk_pending_completion import function

TESTS = Path(__file__).resolve().parent
SRC = TESTS.parents[1] / "app/src/main/cpp/waylandcomp/src"

LAYER_HARNESS = r'''
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include <stdarg.h>
#include <vulkan/vulkan.h>
#include "vk_external_image_sync.h"
#include "vk_linear_dmabuf.h"

typedef struct AHardwareBuffer AHardwareBuffer;
enum vkp_image_source {
    VKP_IMAGE_SOURCE_NONE = 0,
    VKP_IMAGE_SOURCE_DMABUF,
    VKP_IMAGE_SOURCE_AHB_WLEGL,
    VKP_IMAGE_SOURCE_AHB_SOURCE,
    VKP_IMAGE_SOURCE_AHB_TARGET,
    VKP_IMAGE_SOURCE_SHM
};
%(image)s
struct vkp_draw {
    struct vkp_image *img;
    float sx, sy, sw, sh;
    int dx, dy, dw, dh;
    int blend;
};
struct draw_list { struct vkp_draw *d; int n, cap; };
static const uint32_t g_qfam = 2;
%(foreign)s
%(is_dmabuf)s
%(width)s
%(height)s
static int black_fill_below(const struct draw_list *dl, int n) { (void)dl; (void)n; return 0; }
#define LAYER_CANDIDATE_DIAGNOSTICS 32u
static unsigned g_layer_candidate_diag_count;
static int g_layer_candidate_diag_limit;
static void droiddeck_log(const char *tag, const char *fmt, ...) { (void)tag; (void)fmt; }
%(candidate_skip)s
%(candidate)s

static int candidate(struct vkp_image *img) {
    struct vkp_draw d = {.img = img, .sw = 1560, .sh = 720, .dw = 1560, .dh = 720};
    struct draw_list dl = {.d = &d, .n = 1, .cap = 1};
    return layer_candidate(&dl, 1560, 720);
}

static int foreign_pair(struct vkp_image *img) {
    struct vkp_external_client_barrier_pair pair;
    return vkp_external_client_barrier_pair(img->image, g_qfam, foreign_image(img), img->blit_dst, &pair);
}

int main(void) {
    struct vkp_image staged = {.w = 1560, .h = 720, .dmabuf = 1, .staged = 1};
    assert(candidate(&staged) == 0);
    assert(!foreign_pair(&staged));

    struct vkp_image client = {.w = 1560, .h = 720, .dmabuf = 1};
    assert(candidate(&client) == 0);
    assert(foreign_pair(&client));

    struct vkp_image shm = {.w = 1560, .h = 720};
    assert(candidate(&shm) == -1);
    assert(!foreign_pair(&shm));

    struct vkp_image layer = {.w = 1560, .h = 720, .dmabuf = 1, .blit_dst = 1};
    assert(candidate(&layer) == -1);
    assert(!foreign_pair(&layer));
    return 0;
}
'''


def compile_and_run(test, source, tmp, name):
    compiler = shutil.which(os.environ.get("CC", "cc"))
    if not compiler:
        test.fail("A C compiler is required for the linear dma-buf regression tests")
    program = Path(tmp) / name
    command = [
        compiler,
        "-std=c11",
        "-Wall",
        "-Wextra",
        "-Werror",
        "-UNDEBUG",
        "-I",
        str(SRC),
        *vulkan_include_args(),
        str(source),
        "-o",
        str(program),
    ]
    built = subprocess.run(command, capture_output=True, text=True)
    test.assertEqual(built.returncode, 0, built.stdout + built.stderr)
    ran = subprocess.run([str(program)], capture_output=True, text=True, timeout=30)
    test.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)


class VkLinearDmabufTest(unittest.TestCase):
    def test_linear_dmabuf_copy(self):
        with tempfile.TemporaryDirectory(prefix="droiddeck-vk-linear-") as tmp:
            compile_and_run(self, TESTS / "vk_linear_dmabuf_test.c", tmp, "vk-linear-dmabuf")

    def test_readback_orders_general_transition_after_staging_copy(self):
        body = function((SRC / "vk_present.c").read_text(), "vkp_image_readback")
        stage = body.index("stage_linear_dmabuf(cmd, src);")
        barrier = body.index("vkp_linear_dmabuf_readback_stage(src->in_general)")
        self.assertLess(stage, barrier)
        self.assertIn(".srcAccessMask = vkp_linear_dmabuf_readback_access(src->in_general)", body[stage:barrier])
        self.assertNotIn("CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT", body)

    def test_modifier_query_needs_drm_modifier_extension(self):
        body = function((SRC / "vk_present.c").read_text(), "vkp_image_import_dmabuf")
        query = re.search(r"const int modifier_sampled = (.*?);", body, re.S)
        self.assertIsNotNone(query, "modifier_sampled not found in vkp_image_import_dmabuf")
        terms = [t.strip() for t in query.group(1).split("&&")]
        self.assertIn("g_drm_modifiers", terms)
        self.assertLess(terms.index("g_drm_modifiers"), terms.index("modifier_importable(img->fmt, modifier, sampled_usage)"))
        self.assertIn("!as_blit_dst", terms)
        self.assertIn("g_vk.GetPhysicalDeviceImageFormatProperties2", terms)

    def test_client_imports_are_not_refused_by_the_layer_guard(self):
        body = function((SRC / "vk_present.c").read_text(), "vkp_image_import_dmabuf")
        self.assertEqual(body.count("vkp_dmabuf_layout_describable("), 1)
        self.assertIn("as_blit_dst && !vkp_dmabuf_layout_describable(", body)

    def test_undescribable_layout_is_refused_before_any_image_is_made(self):
        body = function((SRC / "vk_present.c").read_text(), "vkp_image_import_dmabuf")
        guard = body.index("if (as_blit_dst && !vkp_dmabuf_layout_describable(g_drm_modifiers, modifier))")
        self.assertLess(body.index("dev_init()"), guard)
        self.assertIn("return NULL;", body[guard:body.index("drm_to_vk(drm_format)")])
        self.assertLess(guard, body.index("calloc(1, sizeof(*img))"))
        self.assertLess(guard, body.index("VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT"))

    def test_implicit_client_buffer_takes_the_linear_path_without_drm_modifiers(self):
        body = function((SRC / "vk_present.c").read_text(), "vkp_image_import_dmabuf")
        keep = body.index("const uint64_t client_modifier = modifier;")
        decide = body.index(
            "const int implicit_linear = vkp_implicit_dmabuf_reads_linear(g_drm_modifiers, g_ahb_import,\n"
            "                                                                 modifier == MOD_INVALID, as_blit_dst);")
        relabel = body.index("if (implicit_linear) modifier = VKP_MOD_LINEAR;")
        self.assertLess(keep, decide)
        self.assertLess(decide, relabel)
        refuse = body.index("if (modifier == MOD_INVALID) return NULL;")
        self.assertEqual(body.count("MOD_INVALID"), 2)
        self.assertLess(body.index("dev_init()"), relabel)
        self.assertLess(relabel, refuse)
        self.assertLess(refuse, body.index("as_blit_dst && !vkp_dmabuf_layout_describable("))
        self.assertLess(refuse, body.index("vkp_linear_dmabuf_through_buffer(g_drm_modifiers, modifier, as_blit_dst)"))
        self.assertLess(refuse, body.index("if (stride == 0 && modifier == 0)"))
        self.assertLess(refuse, body.index("image_track_dmabuf(img, fd, drm_format, client_modifier, stride, offset);"))

    def test_implicit_relabel_requires_the_enabled_foreign_queue_family(self):
        vk = (SRC / "vk_present.c").read_text()
        init = vk.index("g_ahb_import = has_ext(exts, ne, VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME) &&")
        self.assertIn("has_ext(exts, ne, VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME);", vk[init:init + 200])
        enable = vk.index("dev_exts[n_dev_exts++] = VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME;")
        self.assertIn("if (g_ahb_import) {", vk[init:enable])
        self.assertIn("return implicit && !drm_modifiers && queue_foreign && !blit_dst;",
                      (SRC / "vk_linear_dmabuf.h").read_text())

    def test_implicit_client_buffer_never_reaches_modifier_tiling_when_the_buffer_copy_fails(self):
        body = function((SRC / "vk_present.c").read_text(), "vkp_image_import_dmabuf")
        bail = body.index("if (padded_target || implicit_linear) { free(img); return NULL; }")
        self.assertEqual(body.count("implicit_linear"), 3)
        self.assertLess(body.index("import_linear_dmabuf(img, fd, &linear_copy, linear_size) == 0"), bail)
        self.assertLess(bail, body.index("img->sampled = modifier_sampled;"))
        self.assertLess(bail, body.index("VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT"))
        self.assertLess(bail, body.index("g_vk.CreateImage(g_dev, &ici, NULL, &img->image)"))

    def test_recovery_reimports_an_implicit_client_buffer_as_implicit(self):
        vk = (SRC / "vk_present.c").read_text()
        body = function(vk, "vkp_image_import_dmabuf")
        self.assertEqual(body.count("image_track_dmabuf("), 2)
        self.assertEqual(body.count("image_track_dmabuf(img, fd, drm_format, client_modifier, stride, offset);"), 2)
        self.assertLess(body.index("const uint64_t client_modifier = modifier;"),
                        body.index("if (implicit_linear) modifier = VKP_MOD_LINEAR;"))
        restore = function(vk, "restore_client_image")
        self.assertIn("vkp_image_import_dmabuf(img->source_fd, img->source_drm_format, img->source_modifier,", restore)
        self.assertIn("img->source_modifier = modifier;", function(vk, "image_track_dmabuf"))

    def test_staged_client_image_stays_layer_candidate(self):
        vk = (SRC / "vk_present.c").read_text()
        comp = (SRC / "compositor.c").read_text()
        image = re.search(r"^struct vkp_image \{.*?^\};", vk, re.M | re.S)
        self.assertIsNotNone(image, "struct vkp_image not found in vk_present.c")
        harness = LAYER_HARNESS % {
            "image": image.group(0),
            "foreign": function(vk, "foreign_image"),
            "is_dmabuf": function(vk, "vkp_image_is_dmabuf"),
            "width": function(vk, "vkp_image_width"),
            "height": function(vk, "vkp_image_height"),
            "candidate_skip": function(comp, "note_layer_candidate_skip"),
            "candidate": function(comp, "layer_candidate"),
        }
        with tempfile.TemporaryDirectory(prefix="droiddeck-vk-linear-layer-") as tmp:
            source = Path(tmp) / "layer_candidate_test.c"
            source.write_text(harness)
            compile_and_run(self, source, tmp, "vk-linear-layer")

    def test_layer_import_failure_requests_compositor_fallback(self):
        source = (SRC / "sc_layer.c").read_text()
        game = function(source, "sc_layer_present")
        self.assertRegex(game, r"if \(idx < 0\) \{\s*log_drop\(l\);\s*if \(g_alloc_failed\) return -1;")
        self.assertRegex(function(source, "overlay_slot"),
                         r"if \(\*idx < 0\) \{ log_drop\(l\); return g_alloc_failed \? -1 : 0; \}")
        self.assertIn("overlay_slot(", function(source, "sc_layer_present_overlay"))

    def test_layer_blits_use_the_imported_output_row_pitch(self):
        source = (SRC / "vk_present.c").read_text()
        blit = function(source, "blit_to_layer")
        copy = blit.index("CmdCopyImageToBuffer")
        self.assertLess(blit.index("VkBufferImageCopy copy = dst->linear_copy"), copy)
        self.assertLess(blit.index("VK_ACCESS_TRANSFER_WRITE_BIT, 1"), copy)
        self.assertGreater(blit.index("VK_ACCESS_TRANSFER_WRITE_BIT, 0"), copy)
        for name in ("vkp_blit_images", "pass_finish"):
            self.assertIn("blit_to_layer(", function(source, name))


if __name__ == "__main__":
    unittest.main()
