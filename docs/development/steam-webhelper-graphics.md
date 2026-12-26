# Steam webhelper graphics memory

GPU memory (KGSL) cannot be compressed or reclaimed, and it does not show in a process's PSS. What
Steam's UI holds of it behind a running game is lost to the game.

## Layouts

| Session | Chromium draws through | GPU thread |
|---|---|---|
| Turnip | ANGLE on Vulkan | a GPU process of its own |
| Mali bridge | ANGLE, by GPU architecture | the browser process |
| anything else | OpenGL on Zink | the browser process |

`dd_webhelper_turnip_layout` in `droiddeck-session` picks the first row. It applies to the arm64
client in Gaming Mode with GPU compositing. `DD_STEAM_UI_VULKAN=0` turns it off, and a
`DD_WEBHELPER_ARGS` set by hand always wins.

- Chromium has no Vulkan in the browser process: `--in-process-gpu` with these switches fails to
  create its surface and falls back to drawing on the CPU.
- The Purge, Prune and Reclaim features drop decoded images, tiles and Skia resources the UI has not
  used lately. They only help with Vulkan. On OpenGL they changed nothing.

## gamescope's Vulkan layer

`VkLayer_FROG_gamescope_wsi` answers `VK_ERROR_OUT_OF_DATE_KHR` when a window starts to bypass
Xwayland. Games recreate their swapchain. Chromium treats it as a lost device, ends its GPU process
and leaves the window black. `preload/webhelper.c` therefore sets `DISABLE_GAMESCOPE_WSI=1` in a web
helper started with `--use-angle=vulkan`. Games keep the layer.

## Snapshots

A save leaves Chromium's GPU process out, and the browser starts a new one after the restore. Steam's
UI memory on the GPU is therefore no longer part of a save.

Steam's web helper counts every GPU process it starts and takes the later ones for crashes: at the fourth
it ends its browser. The count is part of a save, so the third save and load in one run of the client
closed Steam's menus. `webpump.c` hides the first GPU process after a restore from that count:
`dd_pidmap_arm()` marks the restore, and the web helper's next comparison of a child's type with
`gpu-process` finds them different, once. A GPU process that crashes is still counted.
