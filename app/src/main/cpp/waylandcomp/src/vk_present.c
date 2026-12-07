    int history_staged = 0;
    int timing_submitted = 0;
    VkImage gens[VKP_FG_MAX_GENERATIONS] = {VK_NULL_HANDLE};
    VkImage result = scene_img;
    int rw = input_w, rh = input_h;
    if (!pass) {
        VkImageMemoryBarrier b_present = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_images[img],
            .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                0, 0, NULL, 0, NULL, 1, &b_present);
    } else {
        VkImageLayout result_layout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
        if (fx) {
            int mapped_w = (int)(scene_w * g_map.kx + 0.5f), mapped_h = (int)(scene_h * g_map.ky + 0.5f);
            if (fg && !vkp_effects_sharpening()) { mapped_w = scene_w; mapped_h = scene_h; }
            if (post_upscale) { mapped_w = input_w; mapped_h = input_h; }
            vkp_effects_set_formats(scene_fmt, scene_fmt, hdr_how == 1 || hdr_unconverted);
            result = post_upscale
                         ? vkp_effects_run_before_generated(cmd, scene_img, input_w, input_h, &rw, &rh)
                         : vkp_effects_run(cmd, scene_img, input_w, input_h, mapped_w, mapped_h, &rw, &rh);
            effects_overlay_draws(cmd, result, rw, rh, scene_w, scene_h,
                                  draws ? draws + overlay_start : NULL, n - overlay_start);
            release_external_client_draws(cmd, draws, n);
            result_layout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
        }
        VkImageMemoryBarrier b_general = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = result_layout,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = result, .subresourceRange = range,
            .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                0, 0, NULL, 0, NULL, 1, &b_general);

        if (fg) {
            vkp_framegen_set_layer_timing(0);
            history_staged = 1;
            ngen = vkp_framegen_run(cmd, result, VK_NULL_HANDLE, rw, rh, scene_fmt, gens);
            if (ngen < 0) ngen = 0;
            if (ngen > VKP_FG_MAX_GENERATIONS) ngen = VKP_FG_MAX_GENERATIONS;
        }

        VkImage screen = ngen ? gens[0] : result;
        int screen_w = rw, screen_h = rh;
        if (post_upscale)
            screen = vkp_effects_run_generated(cmd, screen, rw, rh, upscale_w, upscale_h,
                                               0, &screen_w, &screen_h);
        record_screen_blit(cmd, screen, screen_w, screen_h, scene_w, scene_h, img, blit_filter, cb);
    }
    g_vk.EndCommandBuffer(cmd);

    const int presents = 1 + ngen;
    int fence_submitted = 0, presented_gen = 0;
    VkResult pr = VK_SUCCESS;
    g_vk.ResetFences(g_dev, 1, &g_fence);
    for (int k = 0; k < presents; k++) {
        if (k > 0) {
            VkResult ark;
            if (acquire_image(k, 0, &img, &ark) != 0) {
                /* Teardown may have retained this frame's pending work, or
                 * acquire may have reported real device loss. Neither permits
                 * a completion-marker submit or another fence wait. */
                if (g_dev_state != 1) {
                    if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
                    return -1;
                }
                droiddeck_log("framegen", "present %d/%d: no swapchain image; the frame ends early", k + 1, presents);
                pr = VK_ERROR_OUT_OF_DATE_KHR;
                break;
            }
            if (ark == VK_SUBOPTIMAL_KHR) ar = ark;
            VkCommandBuffer ck = g_cmds[k];
            g_vk.ResetCommandBuffer(ck, 0);
            g_vk.BeginCommandBuffer(ck, &bi);
            VkImage screen = k < ngen ? gens[k] : result;
            int screen_w = rw, screen_h = rh;
            if (post_upscale)
                screen = vkp_effects_run_generated(ck, screen, rw, rh, upscale_w, upscale_h,
                                                   k, &screen_w, &screen_h);
            record_screen_blit(ck, screen, screen_w, screen_h, scene_w, scene_h, img, blit_filter, cb);
            g_vk.EndCommandBuffer(ck);
        }
        const int last = (k + 1 == presents);
        VkPipelineStageFlags wait = VK_PIPELINE_STAGE_TRANSFER_BIT;
        /* A present-wait semaphore is reused only after this exact swapchain image
         * has been acquired again; a frame-slot fence cannot prove present completion. */
        if (img >= g_rnd_count || !g_rnds[img]) {
            droiddeck_log("error", "present: image index %u exceeds semaphore count %u",
                          img, g_rnd_count);
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
            destroy_swapchain();
            return -1;
        }
        VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .waitSemaphoreCount = 1,
                           .pWaitSemaphores = &g_acqs[k], .pWaitDstStageMask = &wait, .commandBufferCount = 1,
                           .pCommandBuffers = &g_cmds[k], .signalSemaphoreCount = 1, .pSignalSemaphores = &g_rnds[img]};
        VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, last ? g_fence : VK_NULL_HANDLE);
        if (qr != VK_SUCCESS) {
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
            if (qr == VK_ERROR_DEVICE_LOST) device_lost("submit");
            else LOGE("present: submit %d/%d failed (%d)", k + 1, presents, (int)qr);
            if (g_dev_state != -2) destroy_swapchain();
            return -1;
        }
        fence_submitted = last;
        if (k == 0 && history_staged) {
            vkp_framegen_timing_submitted();
            timing_submitted = 1;
            zfg_commit_history_update();
            history_staged = 0;
        }
        VkPresentInfoKHR pi = {.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR, .waitSemaphoreCount = 1,
                               .pWaitSemaphores = &g_rnds[img], .swapchainCount = 1,
                               .pSwapchains = &g_swapchain, .pImageIndices = &img};
        const int64_t t_pres = perf_now();
        pr = g_vk.QueuePresentKHR(g_queue, &pi);
        perf_add(&g_perf.present_ns, &g_perf.present_max_ns, &g_perf.presents, perf_now() - t_pres);
        if (k < ngen) presented_gen++;
        if (pr == VK_ERROR_DEVICE_LOST) {
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
            device_lost("present");
            return -1;
        }
        if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_ERROR_SURFACE_LOST_KHR) break;
    }
    if (!fence_submitted) {
        VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO};
        VkResult marker = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
        if (marker != VK_SUCCESS) {
            if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
            if (marker == VK_ERROR_DEVICE_LOST) device_lost("frame completion submit");
            else quarantine_pending_work(marker, "frame completion submit");
            return -1; /* no fence was submitted; never wait on its unsignalled state */
        }
        if (history_staged) {
            zfg_discard_history_update();
            history_staged = 0;
        }
    }
    VkResult fr = timed_wait(g_fence, UINT64_MAX);
    if (timing_submitted && fr == VK_SUCCESS) {
        vkp_framegen_timing_completed();
        timing_submitted = 0;
    }
    if (fr == VK_ERROR_DEVICE_LOST || pr == VK_ERROR_DEVICE_LOST) {
        if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
        device_lost("present");
        return -1;
    }
    if (fr != VK_SUCCESS) {
        if (history_staged || timing_submitted) vkp_framegen_timing_aborted();
                    if (history_staged) zfg_discard_history_update();
        return -1;
    }
    vkp_effects_release_generated_sources();
    if (fg) vkp_framegen_presented(presented_gen);
    if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_ERROR_SURFACE_LOST_KHR) {
        droiddeck_log("gpu", "screen surface %s on present: rebuilding the swapchain", vk_result_name(pr));
        destroy_swapchain();
        return -1;
    } else if (pr == VK_SUBOPTIMAL_KHR || ar == VK_SUBOPTIMAL_KHR) {
        static int said;
        if (!said) { said = 1; droiddeck_log("gpu", "surface reports SUBOPTIMAL (panel rotation); presenting as is"); }
    } else if (pr != VK_SUCCESS) {
        droiddeck_log("error", "present: vkQueuePresentKHR failed (%s %d)", vk_result_name(pr), (int)pr);
        destroy_swapchain();
        return -1;
    }

    g_base_black = (g_plain_frame && n == 0 && !hf) ? 1 : 0;

    if (drawn && !g_first_frame_done) {
        g_first_frame_done = 1;
        droiddeck_on_first_frame();
    }
    if (how) *how = hdr_how;
    return 0;
}

int vkp_render(int scene_w, int scene_h, const struct vkp_draw *draws, int n) {
    if (vkp_quest_layer_presentation() && !vkp_framegen_active() && !vkp_cardboard_active()) {
        vkp_apply_window_request();
        sc_layer_hide_overlay();
        if (n > 0) {
            if (sc_layer_present_pass(draws, n, scene_w, scene_h) != 0) {
                static int said;
                if (!said) { said = 1; droiddeck_log("error", "Quest scene layer unavailable; retaining the previous frame rather than using the corrupt Android swapchain"); }
                return -1;
            }
        } else {
            sc_layer_hide();
        }
        return vkp_base_black(scene_w, scene_h);
    }
    return render_impl(scene_w, scene_h, draws, n, NULL, NULL);
}

int vkp_render_hdr(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                   const struct vkp_hdr_frame *hf, int *how) {
    return render_impl(scene_w, scene_h, draws, n, hf, how);
}


int vkp_surface_rotation_degrees(void) {
    if (!g_surface_transform_known) return -1;
    switch (g_surface_transform) {
        case VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR:  return 90;
        case VK_SURFACE_TRANSFORM_ROTATE_180_BIT_KHR: return 180;
        case VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR: return 270;
        default: return 0;
    }
}

ANativeWindow *vkp_window(void) { return g_window; }

void vkp_reset_first_frame(void) {
    g_first_frame_done = 0;
}

void vkp_signal_first_frame(void) {
    if (g_first_frame_done) return;
    g_first_frame_done = 1;
    clear_fault();
    droiddeck_on_first_frame();
}

int vkp_update_map(int scene_w, int scene_h) {
    if (dev_init() != 0 || !g_window || scene_w <= 0 || scene_h <= 0) return -1;
    if (vkp_quest_layer_presentation()) {
        int w = ANativeWindow_getWidth(g_window), h = ANativeWindow_getHeight(g_window);
        if (w <= 0 || h <= 0) return -1;
        g_extent = (VkExtent2D){(uint32_t)w, (uint32_t)h};
        update_map(scene_w, scene_h);
        return g_map.valid ? 0 : -1;
    }
    check_surface_changed();
    if (g_dev_state != 1) return -1;
    if (!g_swapchain && swap_init() != 0) return -1;
    update_map(scene_w, scene_h);
    return g_map.valid ? 0 : -1;
}

int vkp_map_rect(int img_w, int img_h, const int dst[4], int out[8]) {
    struct vkp_image tmp = {.w = img_w, .h = img_h};
    struct vkp_draw d = {&tmp, 0, 0, (float)img_w, (float)img_h, dst[0], dst[1], dst[2], dst[3]};
    return vkp_map_draw(&d, out);
}

int vkp_map_draw(const struct vkp_draw *d, int out[8]) {
    VkImageBlit blit;
    if (!d || !d->img || !g_map.valid || !draw_to_blit(d, &blit)) return 0;
    out[0] = blit.srcOffsets[0].x; out[1] = blit.srcOffsets[0].y;
    out[2] = blit.srcOffsets[1].x; out[3] = blit.srcOffsets[1].y;
    out[4] = blit.dstOffsets[0].x; out[5] = blit.dstOffsets[0].y;
    out[6] = blit.dstOffsets[1].x; out[7] = blit.dstOffsets[1].y;
    return 1;
}

static void blit_to_layer(VkCommandBuffer cmd, VkImage src, VkImageLayout src_layout, struct vkp_image *dst,
                          const VkImageBlit *blit, VkFilter filter) {
    const VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    const VkImageMemoryBarrier acquire = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = dst->staged ? VK_QUEUE_FAMILY_IGNORED : VK_QUEUE_FAMILY_FOREIGN_EXT,
        .dstQueueFamilyIndex = dst->staged ? VK_QUEUE_FAMILY_IGNORED : g_qfam,
        .image = dst->image, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            0, 0, NULL, 0, NULL, 1, &acquire);
    g_vk.CmdBlitImage(cmd, src, src_layout, dst->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, blit, filter);
    if (dst->staged) {
        const VkImageMemoryBarrier read = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = dst->image, .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 0, NULL, 0, NULL, 1, &read);
        const VkBufferMemoryBarrier write = vkp_linear_dmabuf_ownership(dst->linear_buf, g_qfam, VK_ACCESS_TRANSFER_WRITE_BIT, 1);
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 0, NULL, 1, &write, 0, NULL);
        VkBufferImageCopy copy = dst->linear_copy;
        copy.imageExtent.width = (uint32_t)blit->dstOffsets[1].x;
        copy.imageExtent.height = (uint32_t)blit->dstOffsets[1].y;
        g_vk.CmdCopyImageToBuffer(cmd, dst->image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst->linear_buf, 1, &copy);
        const VkBufferMemoryBarrier release = vkp_linear_dmabuf_ownership(dst->linear_buf, g_qfam, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                                0, 0, NULL, 1, &release, 0, NULL);
        return;
    }
    const VkImageMemoryBarrier release = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = g_qfam,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_FOREIGN_EXT, .image = dst->image, .subresourceRange = range,
        .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, 1, &release);
}

static int merge_wait_fds(int a, int b) {
    if (a < 0) return b;
    if (b < 0) return a;
    struct sync_merge_data m = {.name = "droiddeck-layer-copy", .fd2 = b};
    if (ioctl(a, SYNC_IOC_MERGE, &m) == 0) {
        close(a);
        close(b);
        return m.fence;
    }
    struct pollfd p = {.fd = b, .events = POLLIN};
    int r;
    do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);
    close(b);
    if (r != 0) return a;
    p.fd = a;
    do { r = poll(&p, 1, 100); } while (r < 0 && errno == EINTR);
    close(a);
    return -2;
}

int vkp_blit_images(const struct vkp_blit *blits, int n) {
    int wait_fd = -1;
    for (int i = 0; i < n; i++) {
        if (wait_fd == -2) { if (blits[i].wait_fd >= 0) close(blits[i].wait_fd); continue; }
        wait_fd = merge_wait_fds(wait_fd, blits[i].wait_fd);
    }
    int valid = n > 0 && wait_fd != -2;
    for (int i = 0; valid && i < n; i++) {
        const struct vkp_image *src = blits[i].src, *dst = blits[i].dst;
        if (!src || src->blit_dst || !dst || !dst->blit_dst) valid = 0;
    }
    if (!valid || dev_init() != 0) {
        if (wait_fd >= 0) close(wait_fd);
        return -1;
    }
    const int gpu_wait = take_wait_fd(wait_fd);
    if (gpu_wait < 0) return -1;
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    VkCommandBuffer g_cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(g_cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(g_cmd, &bi);
    for (int i = 0; i < n; i++) {
        struct vkp_image *src = blits[i].src, *dst = blits[i].dst;
        stage_linear_dmabuf(g_cmd, src);
        struct vkp_external_client_barrier_pair src_pair;
        const int src_external = vkp_external_client_barrier_pair(
            src->image, g_qfam, foreign_image(src), src->blit_dst, &src_pair);
        VkImageMemoryBarrier acq = src_external ? src_pair.acquire : (VkImageMemoryBarrier){
             .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
             .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
             .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
             .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
             .image = src->image, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
        if (!src_external) {
            acq.oldLayout = src->in_general ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_PREINITIALIZED;
            acq.newLayout = VK_IMAGE_LAYOUT_GENERAL;
            acq.srcAccessMask = VK_ACCESS_HOST_WRITE_BIT;
            src->in_general = 1;
        }
        g_vk.CmdPipelineBarrier(g_cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                                VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 1, &acq);
        int bw = src->w < dst->w ? src->w : dst->w, bh = src->h < dst->h ? src->h : dst->h;
        VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .srcOffsets = {{0, 0, 0}, {bw, bh, 1}},
                            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .dstOffsets = {{0, 0, 0}, {bw, bh, 1}}};
        blit_to_layer(g_cmd, src->image, src_external ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : VK_IMAGE_LAYOUT_GENERAL,
                      dst, &blit, VK_FILTER_NEAREST);
        release_external_client_image(g_cmd, src);
    }
    g_vk.EndCommandBuffer(g_cmd);

    VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &g_cmd,
                       .waitSemaphoreCount = gpu_wait ? 1u : 0u, .pWaitSemaphores = gpu_wait ? &g_wait_sem : NULL,
                       .pWaitDstStageMask = gpu_wait ? &wait_stage : NULL};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr != VK_SUCCESS) {
        if (qr == VK_ERROR_DEVICE_LOST) device_lost("layer blit");
        else LOGE("layer: blit submit failed (%d)", (int)qr);
        return -1;
    }
    VkResult fr = timed_wait(g_fence, 1000000000ULL);
    if (fr == VK_ERROR_DEVICE_LOST) { device_lost("layer blit"); return -1; }
    if (fr != VK_SUCCESS) { LOGE("layer: blit fence wait -> %s", vk_result_name(fr)); return -1; }
    return 0;
}






int vkp_image_readback(struct vkp_image *src, uint32_t *out, int max_px) {
    if (!src || src->blit_dst || !out || src->w <= 0 || src->h <= 0 || src->w * src->h > max_px ||
        dev_init() != 0)
        return -1;
    if (g_rb && (g_rb->w != src->w || g_rb->h != src->h)) { vkp_image_destroy(g_rb); g_rb = NULL; }
    if (!g_rb) {
        struct vkp_image *img = calloc(1, sizeof(*img));
        if (!img) return -1;
        img->w = src->w; img->h = src->h;
        VkImageCreateInfo ici = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, .imageType = VK_IMAGE_TYPE_2D,
            .format = VK_FORMAT_B8G8R8A8_UNORM, .extent = {src->w, src->h, 1}, .mipLevels = 1,
            .arrayLayers = 1, .samples = VK_SAMPLE_COUNT_1_BIT, .tiling = VK_IMAGE_TILING_LINEAR,
            .usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT, .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
            .initialLayout = VK_IMAGE_LAYOUT_UNDEFINED};
        if (g_vk.CreateImage(g_dev, &ici, NULL, &img->image) != VK_SUCCESS) { free(img); return -1; }
        VkMemoryRequirements req;
        g_vk.GetImageMemoryRequirements(g_dev, img->image, &req);
        int idx = memory_type(req.memoryTypeBits,
                              VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        VkMemoryAllocateInfo mai = {.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
                                    .allocationSize = req.size, .memoryTypeIndex = (uint32_t)idx};
        if (idx < 0 || g_vk.AllocateMemory(g_dev, &mai, NULL, &img->mem) != VK_SUCCESS) {
            g_vk.DestroyImage(g_dev, img->image, NULL); free(img); return -1;
        }
        g_vk.BindImageMemory(g_dev, img->image, img->mem, 0);
        VkImageSubresource subr = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0};
        VkSubresourceLayout lay;
        g_vk.GetImageSubresourceLayout(g_dev, img->image, &subr, &lay);
        img->offset = lay.offset;
        img->row_pitch = lay.rowPitch;
        if (g_vk.MapMemory(g_dev, img->mem, 0, req.size, 0, &img->map) != VK_SUCCESS) {
            vkp_image_destroy(img); return -1;
        }
        g_rb = img;
    }
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    stage_linear_dmabuf(cmd, src);
    struct vkp_external_client_barrier_pair src_pair;
    const int src_external = vkp_external_client_barrier_pair(
        src->image, g_qfam, foreign_image(src), src->blit_dst, &src_pair);
    VkImageMemoryBarrier acq[2] = {
        src_external ? src_pair.acquire : (VkImageMemoryBarrier){
         .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
         .oldLayout = src->in_general ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED,
         .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src->image, .subresourceRange = range,
         .srcAccessMask = vkp_linear_dmabuf_readback_access(src->in_general),
         .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT},
        {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_rb->image, .subresourceRange = range,
         .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT}};
    g_vk.CmdPipelineBarrier(cmd, vkp_linear_dmabuf_readback_stage(src->in_general),
                            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, 2, acq);
    VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                        .srcOffsets = {{0, 0, 0}, {src->w, src->h, 1}},
                        .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                        .dstOffsets = {{0, 0, 0}, {src->w, src->h, 1}}};
    g_vk.CmdBlitImage(cmd, src->image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                      g_rb->image, VK_IMAGE_LAYOUT_GENERAL, 1, &blit, VK_FILTER_NEAREST);
    VkImageMemoryBarrier done[2] = {
        {.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_GENERAL,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL, .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .image = g_rb->image, .subresourceRange = range,
         .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT, .dstAccessMask = VK_ACCESS_HOST_READ_BIT}};
    uint32_t done_count = 1;
    if (!src_external) {
        done[done_count++] = (VkImageMemoryBarrier){
         .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
         .newLayout = VK_IMAGE_LAYOUT_GENERAL,
         .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
         .image = src->image, .subresourceRange = range, .srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT,
                            VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                            0, 0, NULL, 0, NULL, done_count, done);
    release_external_client_image(cmd, src);
    g_vk.EndCommandBuffer(cmd);
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr != VK_SUCCESS) {
        if (qr == VK_ERROR_DEVICE_LOST) device_lost("cursor readback");
        return -1;
    }
    VkResult fr = timed_wait(g_fence, 1000000000ULL);
    if (fr == VK_ERROR_DEVICE_LOST) { device_lost("cursor readback"); return -1; }
    if (fr != VK_SUCCESS) return -1;
    for (int y = 0; y < src->h; y++)
        memcpy(out + (size_t)y * src->w, (const uint8_t *)g_rb->map + g_rb->offset + (size_t)y * g_rb->row_pitch,
               (size_t)src->w * 4);
    return 0;
}


static struct {
    int active;
    VkImage result;
    int rw, rh;
    /* The layer buffers' size: rw x rh, or the spatial filter's output when it runs on each frame after generation. */
    int ow, oh;
    int post_upscale;
    int ngen;
    VkImage gens[VKP_FG_MAX_GENERATIONS];
} g_pass;

static int pass_begin_impl(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                           const struct vkp_hdr_frame *hf, int generate, int *rw, int *rh);

int vkp_pass_begin(int scene_w, int scene_h, const struct vkp_draw *draws, int n, int *rw, int *rh) {
    return pass_begin_impl(scene_w, scene_h, draws, n, NULL, 0, rw, rh);
}

int vkp_pass_begin_generate(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                            const struct vkp_hdr_frame *hf, int *rw, int *rh) {
    if (pass_begin_impl(scene_w, scene_h, draws, n, hf, 1, rw, rh) != 0) return -1;
    return g_pass.ngen;
}

int vkp_pass_begin_hdr(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                       const struct vkp_hdr_frame *hf, int *rw, int *rh) {
    if (!hf) return -1;
    return pass_begin_impl(scene_w, scene_h, draws, n, hf, 0, rw, rh);
}

static int pass_begin_impl(int scene_w, int scene_h, const struct vkp_draw *draws, int n,
                           const struct vkp_hdr_frame *hf, int generate, int *rw, int *rh) {
    if (g_pass.active) vkp_pass_abort();
    g_pass.ngen = 0;
    if (vkp_update_map(scene_w, scene_h) != 0) return -1;
    int input_w = scene_w, input_h = scene_h;
    int pass_n = n, overlay_start = n;
    struct vkp_draw source_draw;
    const struct vkp_draw *pass_draws = draws;
    const int source_end = !hf && vkp_effects_upscaling()
                               ? effects_source_draw(scene_w, scene_h, draws, n, &source_draw) : 0;
    if (source_end) {
        input_w = source_draw.dw;
        input_h = source_draw.dh;
        effects_source_note(scene_w, scene_h, draws, n, input_w, input_h,
                            (int)(scene_w * g_map.kx + 0.5f), (int)(scene_h * g_map.ky + 0.5f));
        pass_draws = &source_draw;
        pass_n = 1;
        overlay_start = source_end;
    } else if (!hf && vkp_effects_upscaling()) {
        effects_source_note(scene_w, scene_h, draws, n, input_w, input_h,
                            (int)(scene_w * g_map.kx + 0.5f), (int)(scene_h * g_map.ky + 0.5f));
    }
    const int deep = hf && generate && !hf->tonemap && vkp_framegen_format_ok(FG_HDR_FMT) &&
                     ensure_img(&g_fgscene, scene_w, scene_h, FG_HDR_FMT,
                                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                                VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                                "HDR frame generation (scene)") == 0;
    const int narrow = hf && generate && !deep;
    if (hf && !deep && !narrow) {
        if (ensure_img(&g_hdrscene, scene_w, scene_h, HDR_FMT,
                       VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT |
                       VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                       "HDR composition (picture)") != 0)
            return -1;
    } else if (!deep && ensure_scene_image(input_w, input_h) != 0) return -1;
    const VkFormat scene_fmt = deep ? FG_HDR_FMT : narrow || !hf ? SCENE_FMT : HDR_FMT;
    if (hf && generate) {
        static int said = -1;
        if (said != deep + 2 * hf->tonemap) {
            said = deep + 2 * hf->tonemap;
            droiddeck_log("color", hf->tonemap
                ? "frame generation runs on the tone-mapped picture in 8 bits, onto the game's display layer"
                : deep ? "frame generation runs on the HDR picture in FP16 (RGBA16F), onto the game's display layer"
                       : "frame generation runs on the HDR picture in 8 bits (the engine cannot take FP16 here), onto "
                         "the game's display layer: banding possible in smooth gradients");
        }
    }

    VkCommandBuffer cmd = g_cmds[0];
    g_vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo bi = {.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
                                   .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT};
    g_vk.BeginCommandBuffer(cmd, &bi);
    blendp_begin_frame();
    stage_linear_dmabufs(cmd, draws, n);
    VkImageSubresourceRange range = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

    VkImageMemoryBarrier *bars = calloc((size_t)n + 1, sizeof(*bars));
    if (!bars) { g_vk.EndCommandBuffer(cmd); return -1; }
    int nb = 0;
    VkImage scene_img = deep ? g_fgscene.img : narrow || !hf ? g_scene.img : g_hdrscene.img;
    bars[nb++] = (VkImageMemoryBarrier){
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_UNDEFINED,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = scene_img, .subresourceRange = range, .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
    for (int i = 0; i < n; i++) {
        struct vkp_image *im = draws[i].img;
        int seen = 0;
        for (int j = 0; j < i; j++) if (draws[j].img == im) { seen = 1; break; }
        if (seen || !im) continue;
        struct vkp_external_client_barrier_pair pair;
        if (vkp_external_client_barrier_pair(
                im->image, g_qfam, foreign_image(im), im->blit_dst, &pair)) {
            bars[nb++] = pair.acquire;
        } else if (!im->blit_dst && !im->in_general) {
            bars[nb++] = (VkImageMemoryBarrier){
                .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_PREINITIALIZED,
                .newLayout = VK_IMAGE_LAYOUT_GENERAL,
                .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
                .image = im->image, .subresourceRange = range,
                .srcAccessMask = VK_ACCESS_HOST_WRITE_BIT, .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT};
            im->in_general = 1;
        }
    }
    g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_HOST_BIT | VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT |
                                 VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                            VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, NULL, 0, NULL, (uint32_t)nb, bars);
    free(bars);

    if (hf) {
        if (compose_hdr(cmd, draws, n, hf, scene_w, scene_h, scene_img, scene_fmt,
                        hf->tonemap ? HDRC_OUT_SDR : HDRC_OUT_PQ) != 0) {
            g_vk.EndCommandBuffer(cmd);
            return -1;
        }
        if (vkp_effects_active()) vkp_effects_set_formats(scene_fmt, scene_fmt, !hf->tonemap);
    } else {
        VkClearColorValue black = {.float32 = {0.0f, 0.0f, 0.0f, 1.0f}};
        g_vk.CmdClearColorImage(cmd, g_scene.img, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &black, 1, &range);
        VkMemoryBarrier mb = {.sType = VK_STRUCTURE_TYPE_MEMORY_BARRIER,
                              .srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT,
                              .dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                0, 1, &mb, 0, NULL, 0, NULL);
        for (int i = 0; i < pass_n; i++) {
            VkImageBlit blit;
            if (!pass_draws[i].img || !draw_to_scene_blit(&pass_draws[i], input_w, input_h, &blit)) continue;
            record_draw(cmd, &pass_draws[i], &blit, g_scene.img, SCENE_FMT, input_w, input_h,
                        VK_FILTER_LINEAR);
        }
        if (vkp_effects_active()) vkp_effects_set_formats(VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_UNORM, 0);
    }

    int mapped_w = (int)(scene_w * g_map.kx + 0.5f), mapped_h = (int)(scene_h * g_map.ky + 0.5f);
    g_pass.post_upscale = generate && !hf && vkp_effects_active() && vkp_effects_upscaling() &&
                          (mapped_w > input_w || mapped_h > input_h) &&
                          vkp_effects_prepare_generated(input_w, input_h, mapped_w, mapped_h);
    if (g_pass.post_upscale) {
        static int last_input_w, last_input_h, last_output_w, last_output_h;
        if (input_w != last_input_w || input_h != last_input_h || mapped_w != last_output_w || mapped_h != last_output_h) {
            droiddeck_log("framegen", "post-upscale on the display layer: interpolate %dx%d, spatial filter each "
                          "frame to %dx%d", input_w, input_h, mapped_w, mapped_h);
            last_input_w = input_w; last_input_h = input_h;
            last_output_w = mapped_w; last_output_h = mapped_h;
        }
    }
    if (generate && !vkp_effects_sharpening()) { mapped_w = scene_w; mapped_h = scene_h; }
    g_pass.rw = input_w; g_pass.rh = input_h;
    if (g_pass.post_upscale) {
        g_pass.ow = (int)(scene_w * g_map.kx + 0.5f);
        g_pass.oh = (int)(scene_h * g_map.ky + 0.5f);
        g_pass.result = vkp_effects_run_before_generated(cmd, scene_img, input_w, input_h, &g_pass.rw, &g_pass.rh);
    } else {
        g_pass.result = vkp_effects_run(cmd, scene_img, input_w, input_h, mapped_w, mapped_h,
                                        &g_pass.rw, &g_pass.rh);
        g_pass.ow = g_pass.rw;
        g_pass.oh = g_pass.rh;
    }
    effects_overlay_draws(cmd, g_pass.result, g_pass.rw, g_pass.rh, scene_w, scene_h,
                          draws ? draws + overlay_start : NULL, n - overlay_start);
    release_external_client_draws(cmd, draws, n);
    if (generate) {
        VkImageMemoryBarrier b = {
            .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER, .oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            .newLayout = VK_IMAGE_LAYOUT_GENERAL,
            .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED, .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
            .image = g_pass.result, .subresourceRange = range,
            .srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT,
            .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT};
        g_vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                                VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                0, 0, NULL, 0, NULL, 1, &b);
        vkp_framegen_set_layer_timing(1);
        int ngen = vkp_framegen_run(cmd, g_pass.result, VK_NULL_HANDLE, g_pass.rw, g_pass.rh, scene_fmt, g_pass.gens);
        if (ngen < 0) ngen = 0;
        g_pass.ngen = ngen > VKP_FG_MAX_GENERATIONS ? VKP_FG_MAX_GENERATIONS : ngen;
    }
    g_pass.active = 1;
    if (rw) *rw = g_pass.ow;
    if (rh) *rh = g_pass.oh;
    return 0;
}

static int pass_finish(const VkImage *srcs, VkImageLayout src_layout, struct vkp_image *const *dsts, int n,
                       int wait_fd) {
    if (!g_pass.active) { vkp_framegen_timing_aborted(); zfg_discard_history_update(); if (wait_fd >= 0) close(wait_fd); return -1; }
    g_pass.active = 0;
    if (g_dev_state != 1) { vkp_framegen_timing_aborted(); zfg_discard_history_update(); if (wait_fd >= 0) close(wait_fd); return -1; }
    VkCommandBuffer cmd = g_cmds[0];
    for (int i = 0; i < n; i++) {
        if (dsts[i] && dsts[i]->blit_dst) continue;
        if (wait_fd >= 0) close(wait_fd);
        g_vk.EndCommandBuffer(cmd);
        vkp_framegen_timing_aborted();
        zfg_discard_history_update();
        return -1;
    }
    const int gpu_wait = take_wait_fd(wait_fd);
    if (gpu_wait < 0) { vkp_framegen_timing_aborted(); zfg_discard_history_update(); g_vk.EndCommandBuffer(cmd); return -1; }
    const int post_upscale = g_pass.post_upscale && src_layout == VK_IMAGE_LAYOUT_GENERAL;
    for (int i = 0; i < n; i++) {
        struct vkp_image *dst = dsts[i];
        VkImage src = srcs[i];
        int sw = g_pass.rw, sh = g_pass.rh;
        if (post_upscale)
            src = vkp_effects_run_generated(cmd, src, g_pass.rw, g_pass.rh, g_pass.ow, g_pass.oh, i, &sw, &sh);
        VkImageBlit blit = {.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .srcOffsets = {{0, 0, 0}, {sw, sh, 1}},
                            .dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1},
                            .dstOffsets = {{0, 0, 0}, {dst->w, dst->h, 1}}};
        blit_to_layer(cmd, src, src_layout, dst, &blit,
                      (sw == dst->w && sh == dst->h) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR);
    }
    g_vk.EndCommandBuffer(cmd);

    VkPipelineStageFlags wait_stage = VK_PIPELINE_STAGE_TRANSFER_BIT;
    VkSubmitInfo si = {.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO, .commandBufferCount = 1, .pCommandBuffers = &cmd,
                       .waitSemaphoreCount = gpu_wait ? 1u : 0u, .pWaitSemaphores = gpu_wait ? &g_wait_sem : NULL,
                       .pWaitDstStageMask = gpu_wait ? &wait_stage : NULL};
    g_vk.ResetFences(g_dev, 1, &g_fence);
    VkResult qr = g_vk.QueueSubmit(g_queue, 1, &si, g_fence);
    if (qr != VK_SUCCESS) {
        vkp_framegen_timing_aborted();
        zfg_discard_history_update();
        if (qr == VK_ERROR_DEVICE_LOST) device_lost("layer pass");
        else LOGE("layer: effects pass submit failed (%d)", (int)qr);
        return -1;
    }
    vkp_framegen_timing_submitted();
    zfg_commit_history_update();
    VkResult fr = timed_wait(g_fence, 1000000000ULL);
    if (fr == VK_ERROR_DEVICE_LOST) { vkp_framegen_timing_aborted(); device_lost("layer pass"); return -1; }
    if (fr != VK_SUCCESS) { vkp_framegen_timing_aborted(); LOGE("layer: effects pass fence wait -> %s", vk_result_name(fr)); return -1; }
    vkp_framegen_timing_completed();
    if (post_upscale) vkp_effects_release_generated_sources();
    vkp_framegen_completed();
    return 0;
}

int vkp_pass_copy_to(struct vkp_image *dst, int wait_fd) {
    return pass_finish(&g_pass.result, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, &dst, 1, wait_fd);
}

int vkp_pass_copy_generated(struct vkp_image *const *dsts, int n, struct vkp_image *real, int wait_fd) {
    VkImage srcs[VKP_FG_MAX_GENERATIONS + 1];
    struct vkp_image *all[VKP_FG_MAX_GENERATIONS + 1];
    if (n > g_pass.ngen) n = g_pass.ngen;
    for (int i = 0; i < n; i++) { srcs[i] = g_pass.gens[i]; all[i] = dsts[i]; }
    if (real) { srcs[n] = g_pass.result; all[n] = real; }
    return pass_finish(srcs, VK_IMAGE_LAYOUT_GENERAL, all, n + (real ? 1 : 0), wait_fd);
}

void vkp_pass_abort(void) {
    vkp_framegen_timing_aborted();
    zfg_discard_history_update();
    if (!g_pass.active) return;
    g_pass.active = 0;
    if (g_dev_state == 1)
        g_vk.EndCommandBuffer(g_cmds[0]);
}
