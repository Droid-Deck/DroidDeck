"""Frames sent to the GPU without a wait: vk_present.c and sc_layer.c as they are, without a GPU or a display."""
import itertools
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

if __package__:
    from .test_vk_terminal_callers import vulkan_include
else:
    from test_vk_terminal_callers import vulkan_include

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / 'app/src/main/cpp/waylandcomp/src'

HEADERS = {
    'android/native_window.h': '''#pragma once
#include <stdint.h>
typedef struct ANativeWindow ANativeWindow;
int32_t ANativeWindow_getWidth(ANativeWindow *);
int32_t ANativeWindow_getHeight(ANativeWindow *);
void ANativeWindow_release(ANativeWindow *);
''',
    'android/rect.h': '''#pragma once
#include <stdint.h>
typedef struct ARect { int32_t left, top, right, bottom; } ARect;
''',
    'android/hardware_buffer.h': '''#pragma once
#include <stdint.h>
#include <stdbool.h>
#include <android/rect.h>
typedef struct AHardwareBuffer AHardwareBuffer;
typedef struct AHardwareBuffer_Desc { uint32_t width, height, layers, format; uint64_t usage; uint32_t stride, rfu0; uint64_t rfu1; } AHardwareBuffer_Desc;
#define AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM 1
#define AHARDWAREBUFFER_FORMAT_R10G10B10A2_UNORM 0x2b
#define AHARDWAREBUFFER_USAGE_CPU_READ_RARELY 2ULL
#define AHARDWAREBUFFER_USAGE_CPU_WRITE_RARELY 32ULL
#define AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE (1ULL << 8)
#define AHARDWAREBUFFER_USAGE_GPU_COLOR_OUTPUT (1ULL << 9)
#define AHARDWAREBUFFER_USAGE_COMPOSER_OVERLAY (1ULL << 11)
#define AHARDWAREBUFFER_USAGE_PROTECTED_CONTENT (1ULL << 14)
#define AHARDWAREBUFFER_USAGE_GPU_MIPMAP_COMPLETE (1ULL << 26)
int AHardwareBuffer_allocate(const AHardwareBuffer_Desc *, AHardwareBuffer **);
void AHardwareBuffer_describe(const AHardwareBuffer *, AHardwareBuffer_Desc *);
int AHardwareBuffer_lock(AHardwareBuffer *, uint64_t, int32_t, const ARect *, void **);
int AHardwareBuffer_unlock(AHardwareBuffer *, int32_t *);
void AHardwareBuffer_acquire(AHardwareBuffer *);
void AHardwareBuffer_release(AHardwareBuffer *);
''',
    'android/log.h': '''#pragma once
#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_ERROR 6
int __android_log_print(int, const char *, const char *, ...);
''',
    'sys/system_properties.h': '''#pragma once
#define PROP_VALUE_MAX 92
static inline int __system_property_get(const char *name, char *value) { (void)name; value[0] = 0; return 0; }
''',
    'wayland-server.h': 'struct wl_display; struct wl_resource; struct wl_client;\n',
}


class QueuedFramesTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        headers = vulkan_include()
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if headers is None or not compiler:
            raise unittest.SkipTest('A host C compiler and Vulkan headers (NDK or system) are required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-queued-frames-')
        cls.addClassCleanup(cls.tmp.cleanup)
        tmp = Path(cls.tmp.name)
        for name, text in HEADERS.items():
            (tmp / name).parent.mkdir(parents=True, exist_ok=True)
            (tmp / name).write_text(text)
        objects = []
        for part in ('PRESENT', 'LAYER', 'CASES'):
            objects.append(str(tmp / f'{part}.o'))
            built = subprocess.run([compiler, '-std=gnu11', '-g', '-Wall', '-Wno-unused-function', '-UNDEBUG',
                                    f'-DPART_{part}', '-I', str(tmp), '-idirafter', str(headers), '-I', str(SRC), '-c',
                                    str(Path(__file__).with_name('queued_frames_harness.c')), '-o', objects[-1]],
                                   capture_output=True, text=True)
            if built.returncode:
                raise AssertionError(built.stdout + built.stderr)
        cls.binary = tmp / 'queued-frames'
        linked = subprocess.run([compiler, *objects, '-pthread', '-lm', '-ldl', '-o', str(cls.binary)],
                                capture_output=True, text=True)
        if linked.returncode:
            raise AssertionError(linked.stdout + linked.stderr)

    def check(self, case):
        ran = subprocess.run([str(self.binary), case], capture_output=True, text=True, timeout=30)
        self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)

    def test_frames_leave_in_order_and_nothing_waits_for_the_gpu(self):
        self.check('order')

    def test_every_picture_has_a_refresh_of_its_own(self):
        self.check('uneven')

    def test_ordinary_frames_share_no_target_when_a_refresh_is_spare(self):
        self.check('ordinary-targets')

    def test_a_slow_games_frame_close_behind_another_asks_for_no_time(self):
        self.check('close-frames')

    def test_a_light_filter_upscales_every_picture_when_it_is_shown(self):
        self.check('upscale')

    def test_tier1_direct_compose_and_direct_generate_skip_redundant_blits(self):
        self.check('direct-tier1')

    def test_direct_generate_lands_in_the_new_buffers_after_a_pause(self):
        self.check('direct-after-a-pause')

    def test_tier2_presents_directly_with_zero_second_gpu_pass(self):
        self.check('tier2')

    def test_tier2_frees_its_input_slots_when_the_npu_changes_hands(self):
        self.check('tier2-npu-shared')

    def test_tier2_portrait_prerotation_preserves_zoom_crop(self):
        self.check('tier2-rot-crop')

    def test_tier2_falls_back_cleanly_to_tier1_and_post_upscale(self):
        self.check('tier2-fallback')

    def test_a_gpu_that_is_behind_holds_the_next_frame_up(self):
        self.check('slow-gpu')
        self.check('no-engine')

    def test_a_frame_that_is_not_queued_never_overtakes_one_that_is(self):
        self.check('mixed')

    def test_nothing_on_its_way_is_shown_after_frame_generation_goes_off(self):
        self.check('stopped')

    def test_the_layer_counts_as_arriving_until_its_own_first_frame_completes(self):
        self.check('arriving')

    def test_a_replaced_layer_arrives_again_and_a_failed_replacement_keeps_its_state(self):
        self.check('swapping')

    def test_a_queued_frame_dropped_by_a_hide_is_not_arriving(self):
        self.check('queued-then-hidden')

    def test_nothing_of_it_runs_while_no_frame_is_queued(self):
        self.check('off')

    def test_a_client_picture_is_marked_until_the_gpu_has_read_it(self):
        self.check('marks')

    def test_frames_are_waited_for_after_the_gpu_refuses_one(self):
        for what in ('frame', 'pass', 'fence'):
            self.check('refused-' + what)

    def test_nothing_is_drawn_to_the_screen_once_a_failed_wait_quarantines_the_gpu(self):
        self.check('scene-quarantine')
        self.check('framegen-resize-quarantine')
        self.check('begin-frame-quarantine')
        self.check('queued-begin-frame-quarantine')

    def test_a_frame_sent_in_two_halves_never_keeps_the_games_image(self):
        for how in (1, 2, 3, 4, 5):
            with self.subTest(how=how):
                self.check(f'split-{how}')
        self.check('split-shm')

    def test_an_unsent_pass_leaves_shared_memory_images_in_their_layout(self):
        self.check('moved-images')
        self.check('moved-images-abandoned')

    def test_invalid_queued_recording_is_not_submitted(self):
        self.check('recording-refused')

    def test_a_frame_not_shown_still_updates_the_engines_pictures(self):
        self.check('undrawable')

    def test_a_frame_that_leaves_an_image_out_shows_the_rest_back_to_back_and_the_next_starts_one_refresh_sooner(self):
        # x4 and x3 at 30 fps, x3 at 40 and x2 at 60, on a display that reports a picture 1 to 4 refreshes after its
        # refresh. One frame late (by its step, or a refresh less), or one game frame more, can leave the queue deeper
        # than the rule allows; before the change the rule then acts every third frame at x4, or at two frames in three,
        # as counted on the device; after it, steady + rise - 5 times (the harness's cut case says what each is), a
        # count that grows with the report delay: none at x3 and 30 fps reported 1 or 2 refreshes late, four at x4 after
        # one game frame more reported 4 late. After a late frame the next frame's start comes from the even cadence;
        # after the extra frame, from the picture before it. Either way it is one refresh before the even step, at every
        # multiplier: at x3 and 30 fps a frame that leaves an image out shows its two pictures on refreshes 0 and 1 and
        # the next starts on 3.
        cases = ((3, 4, (3, 4)), (2, 4, (3, 4)), (2, 3, (2, 3)), (1, 2, (1, 2)))
        for tier in (1, 2):
            for gens, gap, lates in cases:
                for delay, (late, extra) in itertools.product((1, 2, 3, 4), [(k, 0) for k in lates] + [(0, 1)]):
                    with self.subTest(tier=tier, gens=gens, gap=gap, delay=delay, late=late, extra=extra):
                        self.check(f'cut-{tier}-{gens}-{gap}-{delay}-{late}-{extra}')

    def test_after_a_stall_the_next_frame_is_not_asked_for_a_refresh_it_cannot_make(self):
        # The game's next frame comes 1 to 6, or 14, refreshes late: up to 3 it still starts a refresh sooner; from 4
        # on that refresh has passed and it starts on the first one it can make.
        for tier in (1, 2):
            for stall in (1, 2, 3, 4, 5, 6, 14):
                with self.subTest(tier=tier, stall=stall):
                    self.check(f'cut-stall-{tier}-{stall}')

    def test_the_earlier_start_is_not_used_for_a_frame_shown_without_the_queue(self):
        self.check('cut-direct')

    def test_a_frame_that_leaves_an_image_out_never_asks_for_a_refresh_passed_or_taken(self):
        for tier in (1, 2):
            with self.subTest(tier=tier):
                self.check(f'cut-floor-{tier}')

    def test_where_no_image_is_left_out_the_schedule_is_unchanged(self):
        for tier in (1, 2):
            for gens, gap in ((1, 4), (2, 4), (3, 4), (1, 2), (2, 3)):
                with self.subTest(tier=tier, gens=gens, gap=gap):
                    self.check(f'unchanged-{tier}-{gens}-{gap}')


if __name__ == '__main__':
    unittest.main()
