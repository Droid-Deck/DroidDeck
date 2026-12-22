"""Frames sent to the GPU without a wait: vk_present.c and sc_layer.c as they are, without a GPU or a display."""
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

if __package__:
    from .test_vk_pending_completion import function
    from .test_vk_terminal_callers import vulkan_include
else:
    from test_vk_pending_completion import function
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


@unittest.skipUnless(sys.platform.startswith('linux'), 'requires Linux eventfd, timerfd and sync files')
class FramegenQueueTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        headers = vulkan_include()
        compiler = shutil.which(os.environ.get('CC', 'cc'))
        if headers is None or not compiler:
            raise unittest.SkipTest('A host C compiler and Vulkan headers (NDK or system) are required')
        cls.tmp = tempfile.TemporaryDirectory(prefix='droiddeck-framegen-queue-')
        cls.addClassCleanup(cls.tmp.cleanup)
        tmp = Path(cls.tmp.name)
        for name, text in HEADERS.items():
            (tmp / name).parent.mkdir(parents=True, exist_ok=True)
            (tmp / name).write_text(text)
        compositor = (SRC / 'compositor.c').read_text()
        begin = compositor.index('enum { QUEUE_FEEDBACK_SLOTS')
        end = compositor.index('static void presentation_destroy(', begin)
        (tmp / 'queued_feedback.inc').write_text(function(compositor, 'nominal_refresh_ns') + '\n' +
                                                 function(compositor, 'feedback_refresh_ns') + '\n' +
                                                 compositor[begin:end] +
                                                 function(compositor, 'cancel_layer_tree') + '\n' +
                                                 function(compositor, 'framegen_composed_pass') + '\n' +
                                                 function(compositor, 'watch_queued_frames') + '\n' +
                                                 function(compositor, 'on_pictures_finished'))
        objects = []
        for part in ('PRESENT', 'LAYER', 'CASES'):
            objects.append(str(tmp / f'{part}.o'))
            built = subprocess.run([compiler, '-std=gnu11', '-g', '-Wall', '-Wno-unused-function', '-UNDEBUG',
                                    f'-DPART_{part}', '-I', str(tmp), '-idirafter', str(headers), '-I', str(SRC), '-c',
                                    str(Path(__file__).with_name('framegen_queue_harness.c')), '-o', objects[-1]],
                                   capture_output=True, text=True)
            if built.returncode:
                raise AssertionError(built.stdout + built.stderr)
        cls.binary = tmp / 'framegen-queue'
        linked = subprocess.run([compiler, *objects, '-pthread', '-lm', '-ldl', '-o', str(cls.binary)],
                                capture_output=True, text=True)
        if linked.returncode:
            raise AssertionError(linked.stdout + linked.stderr)

    def check(self, case):
        ran = subprocess.run([str(self.binary), case], capture_output=True, text=True, timeout=30)
        self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)

    def test_frames_are_shown_in_order_and_nothing_waits_for_the_gpu(self):
        for case in ('order', 'effects', 'behind'):
            self.check(case)

    def test_fifo_handoff_waits_for_the_first_child_and_reports_only_the_real_picture(self):
        self.check('fifo-handoff')

    def test_shortened_group_keeps_its_colour_and_uses_consecutive_refreshes(self):
        self.check('cut-colour')

    def test_queued_feedback_follows_the_real_picture_even_when_framegen_is_switched_off(self):
        self.check('feedback')
        self.check('feedback-drop')
        self.check('feedback-backlog')

    def test_a_previous_windows_backlog_cannot_suppress_the_new_windows_original(self):
        self.check('backlog-handoff')
        self.check('backlog-reuse')

    def test_remapping_with_an_empty_gpu_queue_starts_a_fresh_display_backlog(self):
        for name in ('backlog-remap', 'backlog-parent', 'backlog-reselect', 'backlog-reshow'):
            with self.subTest(name=name):
                self.check(name)

    def test_destroying_a_surface_cancels_only_its_own_pictures_even_without_feedback(self):
        self.check('surface-gone')

    def test_generated_pictures_cannot_complete_feedback_if_the_real_submission_fails(self):
        self.check('feedback-refused')

    def test_mode_changes_invalidate_only_outstanding_refresh_predictions(self):
        self.check('display-mode-switch')

    def test_display_completion_waits_for_the_present_fence_and_ignores_late_callbacks(self):
        self.check('display-completion')

    def test_failed_present_fence_copy_uses_only_latched_android_completion(self):
        self.check('display-fence-copy')

    def test_latched_completion_estimates_time_if_fence_information_or_both_watches_fail(self):
        self.check('display-estimate')

    def test_failed_display_watch_rechecks_the_fence_without_another_render(self):
        self.check('display-watch-failure')

    def test_eventfd_failure_collects_android_completion_on_the_retry_timer(self):
        self.check('display-wake-unavailable')

    def test_no_timer_or_wake_source_keeps_the_update_for_full_scene_composition(self):
        self.check('display-unavailable')
        scene = function((SRC / 'compositor.c').read_text(), 'render_scene')
        fallback = scene[scene.index('if (fg_pass && ls && generated >= 0)'):]
        self.assertIn('r = generated >= 0 ? 0 : -1;', fallback)
        self.assertIn('vkp_render(w, h, dl.d, dl.n)', fallback)
        self.assertIn('feedback_present_all(&s->feedback', fallback)

    def test_retry_timer_failure_waits_for_the_gpu_and_recovers(self):
        self.check('display-retry-unavailable')

    def test_switching_to_a_waited_engine_releases_the_unused_feedback_reservation(self):
        self.check('display-unused')

    def test_destroying_a_surface_during_android_fence_handoff_keeps_the_result(self):
        self.check('display-handoff-destroy')
        self.check('display-disconnect')

    def test_teardown_preserves_displayed_pictures_before_wayland_dispatch(self):
        self.check('display-teardown')
        destroy = function((SRC / 'compositor.c').read_text(), 'surface_resource_destroy')
        self.assertLess(destroy.index('unmap_toplevel(s)'), destroy.index('detach_display_feedback(s)'))

    def test_shutdown_flushes_completed_feedback_even_before_watch_dispatch(self):
        self.check('display-shutdown')
        run = function((SRC / 'compositor.c').read_text(), 'droiddeck_wayland_run')
        end = run[run.index('finish_display_feedback();'):run.index('wl_display_destroy(display);')]
        self.assertIn('wl_display_flush_clients(display);', end)

    def test_failed_sync_file_query_checks_the_matching_vulkan_output_fence(self):
        self.check('gpu-query')

    def test_readable_sync_file_with_pending_vulkan_fence_retries_without_another_render(self):
        self.check('gpu-pending')
        self.check('gpu-pending-no-request')
        self.check('gpu-pending-cancel')

    def test_a_failed_gpu_fence_discards_the_group_before_display(self):
        self.check('gpu-failure')

    def test_a_new_window_gets_feedback_even_if_previous_display_fences_stall(self):
        self.check('display-handoff')

    def test_full_feedback_pool_preserves_waited_fences_and_falls_back_to_composition(self):
        self.check('display-full')

    def test_reusing_a_feedback_slot_honours_the_fence_before_wayland_dispatch(self):
        self.check('display-ready')
        self.check('display-failed')
        self.check('display-two')
        self.check('display-three')
        self.check('display-many')

    def test_feedback_leaves_the_surface_before_the_backdrop_can_complete_it(self):
        text = (SRC / 'compositor.c').read_text()
        scene = function(text, 'render_scene')
        call = scene.index('sc_layer_present_generated(&dl.d[li]')
        backdrop = scene.index('rendered = vkp_child_backdrop', call)
        self.assertIn('&submission', scene[call:backdrop])
        self.assertIn('reserve_layer_feedback(ls, &submission', scene[:call])
        self.assertIn('layer_feedback(ls, submission, reserved)', scene[call:backdrop])
        self.assertIn('framegen_composed_pass(fx_pass, queues, over)', scene[:call])

    def test_unmap_and_detach_cancel_the_same_pictures_as_destruction(self):
        text = (SRC / 'compositor.c').read_text()
        for name in ('surface_resource_destroy', 'xdg_toplevel_resource_destroy'):
            self.assertIn('unmap_toplevel(s)', function(text, name))
        for name in ('unmap_toplevel', 'detach_from_parent'):
            self.assertIn('cancel_layer_tree(s, 0)', function(text, name))
        apply = function(text, 'surface_state_apply')
        self.assertIn('cancel_layer_tree(s, 0)', apply[apply.index('if (!buffer)'):apply.index('else if (!db)')])

    def test_layer_uses_the_draw_source_when_surfaces_share_a_buffer(self):
        text = (SRC / 'compositor.c').read_text()
        add = function(text, 'add_surface')
        self.assertLess(add.index('dl->below = dl->top'), add.index('dl->top = s'))
        self.assertIn('over ? dl.below : dl.top', function(text, 'render_scene'))

    def test_new_fullscreen_owner_cancels_the_old_pictures_before_pumping(self):
        self.check('handoff')
        scene = function((SRC / 'compositor.c').read_text(), 'render_scene')
        self.assertLess(scene.index('sc_layer_select_surface(NULL)'), scene.index('sc_layer_present_generated(dl.d,'))
        self.assertLess(scene.index('sc_layer_select_surface(framegen && li >= 0 ? ls : NULL)'),
                        scene.index('sc_layer_present_generated(&dl.d[li]'))

    def test_ready_fence_cannot_show_an_original_after_off_or_null_attach(self):
        self.check('watch-off')
        self.check('watch-null')

    def test_gpu_fence_callback_presents_and_watches_the_next_picture(self):
        self.check('watch-dispatch')

    def test_a_reused_descriptor_gets_a_new_fence_watch(self):
        self.check('watch-reuse')

    def test_failed_gpu_watch_presents_the_queue_without_another_draw(self):
        self.check('watch')

    def test_gpu_watch_retry_does_not_require_feedback_and_stops_on_recovery(self):
        self.check('watch-no-feedback')

    def test_gpu_watch_fallback_is_reserved_before_submission_without_feedback(self):
        self.check('reserve-no-feedback')

    def test_no_gpu_watch_or_timer_still_presents_ready_pictures_and_protects_busy_slots(self):
        self.check('watch-no-timer')

    def test_overlay_uses_the_direct_copy_without_queuing_the_game_pass(self):
        self.check('overlay')

    def test_lost_device_after_failed_fence_export_does_not_present(self):
        self.check('export-lost')

    def test_every_picture_has_a_refresh_of_its_own(self):
        self.check('uneven')

    def test_a_gpu_that_does_not_keep_up_holds_the_next_frame_up(self):
        self.check('slow')
        self.check('no-room')

    def test_history_only_submissions_propagate_failure_with_no_slot_or_a_clipped_output(self):
        for case in ('history-full', 'history-clipped', 'history-full-fail', 'history-clipped-fail'):
            with self.subTest(case=case):
                self.check(case)

    def test_a_frame_that_is_waited_for_never_overtakes_one_that_is_queued(self):
        self.check('mixed')

    def test_nothing_on_its_way_is_shown_after_frame_generation_goes_off(self):
        self.check('stopped')

    def test_nothing_of_it_runs_while_no_frame_is_queued(self):
        self.check('off')

    def test_a_frame_recorded_with_another_engine_is_waited_for(self):
        self.check('zerofg')

    def test_a_pass_sent_the_direct_way_is_waited_for(self):
        self.check('direct')

    def test_an_hdr_picture_on_the_layer_is_waited_for(self):
        self.check('hdr')

    def test_pictures_without_a_copy_of_their_fence_stay_taken_until_it_signals(self):
        self.check('no-copy')

    def test_a_client_picture_is_marked_until_the_gpu_has_read_it(self):
        self.check('marks')

    def test_export_and_idle_failure_quarantines_the_pending_pass(self):
        self.check('export-unknown')

    def test_gpu_export_failure_still_waits_for_the_android_display_outcome(self):
        self.check('export-feedback')
        self.check('export-unlatched')

    def test_gpu_export_failure_does_not_disable_a_later_npu_queue(self):
        self.check('export-switch')
        self.check('export-replacement-failed')

    def test_frames_are_waited_for_after_the_gpu_refuses_one(self):
        self.check('refused-pass')
        self.check('refused-fence')

    def test_zoom_changes_are_presented_even_with_the_same_buffer_and_scene_geometry(self):
        self.check('redraw-zoom')

    def test_redraw_preserves_crop_and_destination_changes_while_an_original_is_pending(self):
        self.check('redraw-queued')
        self.check('redraw-waited')
        self.check('redraw-no-request')

    def test_backlog_retries_the_latest_crop_until_a_slot_opens_or_the_surface_goes_away(self):
        self.check('backlog-crop')
        self.check('backlog-cancel')

    def test_first_accepted_picture_retires_the_older_waiting_original(self):
        for case in ('backlog-none', 'backlog-partial', 'backlog-all', 'backlog-original'):
            with self.subTest(case=case):
                self.check(case)

    def test_a_serial_from_before_a_device_recovery_does_not_name_a_new_fence(self):
        self.check('gpu-query-recovered')

    def test_failed_replacement_keeps_a_completed_crop_unless_both_are_cancelled(self):
        self.check('backlog-replacement')
        self.check('backlog-cancel-both')

    def test_generation_cadence_tracks_selected_draws_instead_of_hud_commits(self):
        scene = function((SRC / 'compositor.c').read_text(), 'render_scene')
        budget = scene[scene.index('const float room =', scene.index('tell_overlay_planes(')):
                       scene.index('sc_layer_present_generated(&dl.d[li]')]
        self.assertIn('framegen_room(&ls->fg_cadence, scene_id, ls->content_serial', budget)
        apply = function((SRC / 'compositor.c').read_text(), 'surface_state_apply')
        self.assertIn('if (buffer) s->content_serial++;', apply[apply.index('if (st->attach)'):apply.index('if (!buffer)')])
        self.assertNotIn('g_content_fps', budget)
        self.assertIn('vkp_framegen_set_room(room)', budget)
        self.check('redraw')
        source = '''#include "framegen_fit.h"
#include <assert.h>
int main(void) {
    struct framegen_cadence game = {0}, menu = {0};
    float left = 0;
    int generated = 0;
    uint64_t scene = 0, content = 0;
    for (int tick = 0; tick < 60; tick++) {
        if (!(tick % 2)) content++;
        float room = framegen_room(&game, ++scene, content, tick * 1000000000LL / 60, 60000);
        if (tick % 2) {
            assert(room == FRAMEGEN_REDRAW);
        } else {
            assert(!tick || (room > 1.99f && room < 2.01f));
            generated += framegen_fit(1, room, &left);
        }
    }
    assert(generated == 30);
    assert(framegen_room(&menu, ++scene, 1, 1000000000LL, 60000) == 0);
    assert(framegen_room(&game, ++scene, content, 1016666667LL, 60000) == 0);
    for (int i = 1; i <= 20; i++) {
        float room = framegen_room(&game, ++scene, ++content, 1016666667LL + i * 16666667LL, 60000);
        assert(room > 0.99f && room < 1.01f);
    }
    assert(framegen_room(&game, ++scene, ++content, 4000000000LL, 60000) == 0);
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            binary = Path(tmp) / 'cadence'
            subprocess.run([os.environ.get('CC', 'cc'), '-std=gnu11', '-I', str(SRC), '-x', 'c', '-', '-o', str(binary)],
                           input=source, text=True, check=True)
            subprocess.run([str(binary)], check=True)

    def test_no_more_images_than_the_panel_has_refreshes(self):
        source = '''#include "framegen_fit.h"
#include <stdio.h>
static float left;
static int rate(int planned, int fps, int seconds) {
    long images = 0;
    for (int i = 0; i < fps * seconds; i++) images += 1 + framegen_fit((uint32_t)planned, 120.0f / (float)fps, &left);
    return (int)(images / seconds);
}
int main(void) {
    printf("%d %d ", rate(2, 40, 5), rate(1, 60, 5));
    printf("%d %d ", rate(2, 200, 60), rate(2, 50, 2));
    printf("%d %d", rate(3, 45, 5), rate(2, 30, 5));
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            program = Path(tmp) / 'fit'
            (Path(tmp) / 'fit.c').write_text(source)
            subprocess.run([os.environ.get('CC', 'cc'), '-std=gnu11', '-I', str(SRC), str(Path(tmp) / 'fit.c'), '-o', str(program)], check=True)
            at40, at60, menu, after_menu, at45, at30 = map(int, subprocess.run([str(program)], capture_output=True, text=True, check=True).stdout.split())
        self.assertEqual((at40, at60, menu, at30), (120, 120, 200, 90))
        self.assertTrue(118 <= after_menu <= 126 and 118 <= at45 <= 126, (after_menu, at45))

    def test_each_route_that_generates_on_the_layer_sets_its_own_budget(self):
        # A source check: render_scene needs the whole compositor. The budget is kept between frames, so a route that
        # generates frames on the game's layer without setting it would use the one the last route left.
        text = (SRC / 'compositor.c').read_text()
        scene = function(text, 'render_scene')
        calls = []
        for opener, budget in (('if (hdr_route == 1) {', 'vkp_framegen_set_room(0.0f)'),
                               ('} else if (hdr_route == 0 || hdr_route == 3) {', 'vkp_framegen_set_room(')):
            begin = scene.index(opener)
            call = scene.index('sc_layer_present_generated(', begin)
            calls.append(call)
            self.assertIn(budget, scene[begin:call], opener)
        self.assertEqual(scene.count('sc_layer_present_generated('), len(calls))


if __name__ == '__main__':
    unittest.main()
