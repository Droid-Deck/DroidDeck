# gamescope patches carried by the app

Built by `.github/workflows/build-gamescope.yml` on top of the exact gamescope the Linux runtime
ships (3.16.29, Arch Linux ARM's package, same build options), and staged from the apk over
`/usr/local/bin/gamescope` at each session start - the hosted runtime image is never touched.
The binary's shared-library needs are checked against `runtime-sonames.txt`, the runtime's own
library list, before anything is published.

- `0002-steamcompmgr-fallback-appid-focus.patch` - Armada (armada-os/armada), verbatim.
- `0009-fix-arm64-steam-night-mode.patch` - Armada, verbatim: the ARM64 client packs the
  night-mode property differently; the slider did nothing.
- `0019-steamcompmgr-arm64-virtual-white.patch` - Armada, verbatim: the colour-temperature
  slider's (x, y) arrives as one 64-bit element from the ARM64 client; y is recovered from x.
- `0020-color-p3-red-is-wide-gamut.patch` - Armada, verbatim.
- `0100-realtime-queue-and-gamepad-cursor.patch` - this app, two of Armada's ported by hand onto
  3.16.29: realtime-priority Vulkan queues on request (`GAMESCOPE_FORCE_VULKAN_REALTIME=1`)
  without CAP_SYS_NICE, which proot can never have (a no-op on KGSL Turnip, which has a single
  submit-queue priority); and the gamepad-driven cursor sprite following the X pointer that XTest
  moves (it sat frozen). The X pointer is asked for only while a cursor image is drawn - every
  vblank while shown, every 50 ms while hidden for inactivity - since each ask is a blocking round
  trip to Xwayland on the paint thread; with no image, wlserver's position is used as upstream does.
- `0101-nested-wayland-cursor-routing.patch` - this app: `gamescope_cursor_composite=2` lets the
  nested Wayland session paint its cursor in the output using the real X pointer position; client
  cursor surfaces are cleared to prevent a duplicate at the host pointer, and so is Gamescope's
  default host-cursor fallback, which would otherwise show a second arrow until Gamescope gets
  keyboard focus. Empty client cursor images and Gamescope's hidden flag still suppress the
  painted cursor.
- `0110-wayland-backend-touch.patch` - this app: the nested Wayland backend bound only the host's
  pointer and keyboard, so a finger on the phone's screen never reached Steam. It now binds
  `wl_touch` too and hands each finger to wlserver's touch path (`wlserver_touchdown` / `motion` /
  `up`) - the one a Steam Deck's touchscreen drives - so what a touch does follows the client's
  touch mode (Steam's Big Picture sets Passthrough: a real touch, rows scroll under a finger).
  Finger ids are offset by one, since the nested pointer already moves wlserver's touch 0.
- `0111-wayland-pointer-warps-in-passthrough.patch` - this app: the nested pointer's motion goes to
  wlserver as touch 0, and in Passthrough (Big Picture's touch mode) a motion for a touch that is not
  down moves nothing - so in the app's touchpad mode the Steam client saw no hover and a click landed
  wherever the pointer had last been. The motion now always warps the real pointer as well
  (`bAlwaysWarpCursor`), which the other touch modes did already.
- `0112-restore-iconified-game-on-resume.patch` - this app: the Steam menu is an overlay that
  takes input without changing the focus window, and a fullscreen wine game minimizes itself when
  it loses input. gamescope only takes a window out of iconic when the focus window changes, and
  wine will not activate a window it believes iconic, so after Resume the game stayed minimized: a
  black screen with its small caption in the top-left corner (Titanfall 2, GE-Proton 11). The
  iconify request is remembered and the window goes back to NormalState before input returns to it,
  then focus is handed over again. `GAMESCOPE_RESTORE_FOCUS_WINDOW` on the root window asks for the
  same restore from outside (the session script's resume watcher).
- `0113-wlroots-unknown-libinput-switch.patch` - this app: gamescope's bundled wlroots builds with
  `-Werror=switch`, and libinput 1.33 adds `LIBINPUT_SWITCH_CAMERA_LENS_COVER`, which its switch-type mapping
  does not list, so the build stopped once Arch Linux ARM shipped libinput 1.33. A `default` case is added; a
  switch type wlroots does not know was already dropped.
- `0114-take-override-redirect-from-mapnotify.patch` - upstream (ValveSoftware/gamescope 3829340),
  verbatim; drop it once the runtime's gamescope includes it. Wine creates a game's window
  override-redirect and makes it managed before mapping it, which sends no X event. When gamescope
  read the window's attributes first, it kept the window as override-redirect and left it out of
  `GAMESCOPE_FOCUSABLE_WINDOWS`, so the client kept its loading screen over the running game
  (Skyrim SE, A Plague Tale: Innocence, on the games' own Xwayland). MapNotify now refreshes the flag.
- `0115-limiter-paces-per-window.patch` - this app: on a fixed-refresh output the frame limiter
  (Steam's Frame Limit) let a capped window's frames out only on every Nth refresh of a global grid,
  so a frame finished just after its slot waited a whole extra slot. At 30 on 60 Hz one picture was
  held for three or four refreshes - "small stops and ladders" with frame generation - where a game's
  own limiter slips such a frame by one refresh. The fixed-refresh branch now paces each window by
  time, as the VRR branch already did: its next frame goes out on the first refresh a capped interval
  after its last one, with half a refresh of tolerance so an on-time window keeps every Nth refresh.
- `0116-hold-overlay-repaint-for-next-frame.patch` - this app: on a fixed-refresh output every
  mangoapp commit asked for a repaint of its own, and mangoapp draws once per game frame just after
  that frame was shown, so a 60 fps game on a 120 Hz panel was composited twice per frame - 75 frames
  a second reached the screen, one in two 8 ms after the last with no new picture (Valheim, Stardew
  Valley, Among Us). The VRR path already leaves such repaints to the next game frame; on a fixed
  refresh output they now wait for it too, for at most `external_overlay_hold_cycles` refreshes (4,
  so 30 fps at 120 Hz still merges), and are painted on their own after that.

The non-Adreno test branch's own patches are numbered 0920-0935 (0120-0135 until main took
0121-0125), so they apply after DroidDeck's. Applied in either order the tree is the same.

The system PowerVR driver uses the existing SDL/Wayland swapchain backend. Its additional patches are:

- `0920-nested-swapchain-capability-fallback.patch`: negotiate the surface's usages, mutable-format
  support, image count, alpha and extent; use offscreen composition and GPU copies when required.
- `0921-powervr-single-pixel-rcas.patch`: use the existing single-pixel RCAS shader on PowerVR,
  where the quad variant fails compilation.
- `0922-powervr-linear-dmabuf-import.patch`: retain the explicit linear layout when PowerVR
  rejects the mutable-format query, and intersect imported-image and FD memory-type masks.
- `0923-powervr-rgba-copy-surface.patch`: require an advertised RGBA SDR copy surface matching
  the shader's `rgba8` storage view. The tested workaround leaves other vendors, HDR and direct
  composition unchanged; it does not restrict game-facing BGRA formats.
- `0924-sdl-preserve-explicit-refresh.patch` and `0925-sdl-wait-before-present.patch`: preserve
  configured refresh across SDL events and finish composition before presenting without a
  render-finished semaphore. The build runs the focused capability, format and refresh tests.

Sixteen more of Armada's patches are DRM/lease/HDR-on-KMS work for a native display, which this
app's Wayland-hosted gamescope never reaches, or need a newer gamescope than the runtime has.
- `0926-explicit-sync-switch.patch`: `GAMESCOPE_DISABLE_EXPLICIT_SYNC=1` makes the nested
  (Wayland and SDL) backends report no explicit sync, so gamescope does not offer
  wp_linux_drm_syncobj_manager_v1 and clients use implicit sync. The app sets it on a GPU that is
  not an Adreno when the kernel is older than 6.6 (no DRM_IOCTL_SYNCOBJ_EVENTFD: an Exynos 2400e
  on 6.1 logged hundreds of "timeline: DRM_IOCTL_SYNCOBJ_EVENTFD failed" and a game hung at a
  black screen) or when the render node is Mali's stand-in (/dev/mali0 has no DRM syncobjs).
- `0927-shm-buffers-upload-every-commit.patch` (David Cimo, for Mali through Venus; his `0114`): with
  no DRM node, Xwayland has no glamor and commits a few wl_shm buffers over and over with new pixels.
  gamescope memoizes one texture per `wlr_buffer`, and a shm buffer's texture is a copy taken at
  import, so the screen cycled through the first few frames forever while Steam ran on behind them.
  Only dma-buf textures are memoized now; a shm buffer is uploaded on every commit. Adreno never
  takes this path, since its Xwayland hands over dma-bufs. Also what XWAYLAND_NO_GLAMOR sessions need.
- `0929-log-failing-compute-pipeline.patch`: when `vkCreateComputePipelines` fails, one extra line
  per shader type names the pipeline (shader type, layer count, ycbcr/colorspace masks, fp16) and the
  SPIR-V capabilities its shader declares. A Mali-G615 through Venus refused all 119 composite
  pipelines with VK_ERROR_INITIALIZATION_FAILED and nothing said which feature it objected to.
- `0930-composite-without-immutable-ycbcr-samplers.patch`: one composite pipeline is compiled at
  start-up; when the driver refuses it, the descriptor layout is rebuilt without binding 4's immutable
  YCbCr samplers (that binding then takes the slot's ordinary sampler) and the probe tried again, with
  both outcomes in the log. `GAMESCOPE_NO_YCBCR_SAMPLERS=1` forces it. A Mali-G615 through Venus
  refused every composite shader (blit, blur, RCAS: SPIR-V capabilities Shader, Sampled1D,
  ImageQuery, no Float16) while EASU, NIS and the NV12 converter, which share the layout but never
  touch binding 4, compiled.
- `0931-memory-type-fallback-keep-probe.patch`: `findMemoryType` asked for DEVICE_LOCAL|HOST_VISIBLE
  memory falls back to host-visible memory without DEVICE_LOCAL, and a failure logs the requested
  properties, the type bits and every memory type. The Mali bridge models a unified-memory GPU like a
  discrete one (host-visible types without DEVICE_LOCAL), so the upload buffer found nothing and the
  backend failed. Also: 0930's probe pipeline is kept instead of destroyed, and skipped when
  `GAMESCOPE_NO_YCBCR_SAMPLERS=1` (destroying a pipeline the Venus host had refused killed the
  render server).
- `0932-name-hung-up-waitable.patch`: "IWaitable hung up. Aborting." now names the waitable's class,
  its fd and what the fd is (`/proc/self/fd`), and the Wayland backend's input thread says why the
  compositor connection ended (protocol error or errno) first. An S24 FE aborted there after 60/120 Hz
  flips and after a resume with nothing else in the log.
- `0933-flippable-image-unexportable-modifiers.patch`: a flippable (dma-buf exported) image whose
  modifiers the driver supports but does not report EXPORTABLE uses them anyway, and an image with no
  usable modifier fails with a log line instead of asserting in `CVulkanTexture::BInit`. The Mali
  bridge forwards the phone driver's answer, which leaves EXPORTABLE out, though it exports dma-bufs.
- `0934-flippable-image-no-backend-modifiers.patch`: when the nested backend offers no modifier at all
  for a flippable image's format, `CVulkanTexture::BInit` tries linear and logs it instead of asserting
  `!modifiers.empty()`. NieR Replicant ended the session there on a Pixel 9a under Venus.
- `0935-flippable-image-linear-when-driver-rejects-all.patch`: when the driver answers every offered
  modifier with `VK_ERROR_FORMAT_NOT_SUPPORTED` and linear was among them, the flippable image tries
  linear anyway; if it cannot be made, `BInit` fails as before. An r32p1 Mali-G610 (Vulkan 1.1) behind
  the Mali bridge rejected both of the backend's modifiers for AR24, so the session ended at start
  (0933's "no usable modifier"); the bridge makes such images without the handle type and exports
  them through a dma-heap.
- `0936-nested-swapchain-remake-retries.patch`: recreating the nested swapchain asserted
  `bRet` (`vulkan_remake_swapchain`) on the first failure and logged no VkResult. A Pixel 10 Pro
  (PowerVR D-Series through libhybris) built two swapchains and aborted on the third, as Steam's
  Big Picture took focus. Failed `vkCreateSwapchainKHR`, `vkGetPhysicalDeviceSurfaceCapabilitiesKHR`,
  `vkQueuePresentKHR` and `vkAcquireNextImageKHR` calls now log their VkResult. A failed attempt
  releases whatever it created, so a retry never finds the surface still owned by a half-built
  swapchain, and is retried up to 10 times, 100 ms apart. A swapchain that still cannot be made
  ends gamescope with a logged reason instead of the assertion. A texture whose
  `vkAllocateMemory` (or bind onto shared memory) failed kept its `VkImage`, which the destructor only
  destroys together with owned memory; it is destroyed on that failure, so a retry that succeeds
  leaves nothing behind.

The shared DroidDeck patch also includes `0116-release-cursor-shm-buffers.patch`: pointer cursor
surfaces have no X11/xdg window association, so routing their commits through `g_PendingCommits`
retained every old SHM buffer until the surface was destroyed. It ignores cursor-role commits before
taking the buffer lock; X11 cursor images still follow the existing MouseCursor path. Window commits
awaiting association are unchanged.

The live regression probe is `tools/tests/test_gamescope_cursor_shm.py`. Run it
inside an active Gamescope session with access to that process's `/proc` fd
directory. It submits 20 distinct SHM cursor buffers and requires at most the
current buffer to remain open, then none after surface destruction. The
`--unassigned-control` variant omits the cursor role and verifies that all 20
commits awaiting a window association remain queued until surface destruction.

Device validation (2026-10-20): the stock component retained 20/20 cursor buffers;
the patched component retained 1/20, then 0 after destruction. The unassigned
control retained 20/20 and then 0. In Backpack Battles, two batches of ten touch
drags leaked 188 and 197 SHM descriptors before the fix; the same batches added
zero after the fix (112 total descriptors before and after each batch).

## 0117 WSI: cache the present-time Xwayland bypass check

`QueuePresentKHR` in the WSI layer calls `canBypassXWayland` for every swapchain on
every present. Each call makes several synchronous X requests (window geometry,
`_WINE_ALLOW_FLIP`, parent window, a child-window scan, the toplevel window). At
high frame rates that is thousands of round trips a second: on an AYANEO Pocket FIT
running AIO Graphics Test uncapped, Xwayland used 24-32% of a core and the game's
present thread sat about half idle.

The patch can keep the result for `DROIDDECK_WSI_BYPASS_CHECK_MS` milliseconds. Unset
or 0 keeps the per-present check; the app sets 100. With 100, a window resize or a flip/obscure change is seen up to 100 ms
later than before; surface creation and capability queries still check every time.

## 0118 Wayland: preserve signed plane positions

Fill scaling and Steam magnification can place the image at negative x/y coordinates.
The Wayland backend converted these signed positions through an unsigned size helper:
at host scale 120, -120 became 35791275 and the image moved off-screen while overlays
could remain visible. A separate signed conversion uses a 64-bit intermediate and
retains the existing ceiling convention; viewport sizes keep their original helper.

The component build runs `wayland_scaling` for negative crop offsets, positive/zero
positions, fractional host scales and wide intermediates. This patch may be worth
upstreaming: the same unsigned position calls were present in ValveSoftware/gamescope
3.16.29 and master `d175688ad4ec490dc7b0695c5c62f8807684a1f1` when checked on
2026-10-26. Carry it here until an upstream release containing the fix is adopted.

Device validation on AYN Thor (1280x720 session, 1920x1080 Android output):
800x600 and 1600x600 source windows retained their image through Auto, Fit,
Stretch, Fill, Integer and 2x Steam magnification, including returning to Fit.
The old component lost the image in Fill and magnification. The tested executable
matches the pinned p14 archive and the locally assembled APK. Hardware checks used
native Gamescope properties; the physical Back+LB shortcut was not independently
confirmed. The original APK and runtime were restored after validation.

## 0119 WSI: default image count while the frame limiter runs

The app sets `GAMESCOPE_WSI_MIN_IMAGE_COUNT=8` so an uncapped game keeps drawing while
gamescope turns its buffers around. With Steam's Frame Limit on, gamescope forces FIFO,
and the layer always hands the driver MAILBOX, so a game with eight images could queue
up to seven frames inside gamescope before it blocked: each one adds a frame of input
latency at the limited rate.

While the limiter forces FIFO, the layer now reports and enforces its default minimum
of 3 images instead of the raised count; with the limiter off it uses the raised count
as before. DXVK and VKD3D-Proton already recreate their swapchain when the limiter
changes (the layer returns `VK_ERROR_OUT_OF_DATE_KHR`), so their image count follows
the Quick Access menu. Other apps keep their swapchain on a limiter change; they now
get `VK_SUBOPTIMAL_KHR` while their image count no longer matches, unless the layer
marks them as not taking it (`NoSuboptimal`).

## 0120 Wayland: nested refresh follows the host

`-r` fixes the refresh gamescope paces at, and the frame limiter and Steam's Frame Limit
slider use the same value. The app passes the panel refresh at session start, so a
panel switched to another mode during the session (for example in the device's own
quick settings) left gamescope pacing at the old rate until the next session; only the
reported output refresh changed.

With `GAMESCOPE_NESTED_REFRESH_FOLLOWS_HOST=1`, a refresh the host compositor reports
through presentation feedback replaces the `-r` value, so pacing and the limiter switch
with the panel. `-r` still sets the starting rate, which avoids gamescope assuming
60 Hz until the first frame is shown. When the refresh changes, gamescope also sends
its `gamescope_control` display information to Steam again; Steam otherwise reads it
only when it binds.

A host mode switch can report a passing rate for a few frames (72 Hz between 144 and
120 Hz on the AYANEO Pocket FIT), so with following on a new rate is taken once it has
been reported for 300 ms. Without the variable the reported rate is taken at once, as
upstream does.

The rate comes from the feedback of a frame gamescope presents, so with nothing moving
on screen no feedback arrived and the old rate stayed. With following on, gamescope
presents once when the host's `wl_output` mode changes (DroidDeck's compositor sends
the new mode) and keeps presenting while a new rate is pending (since p16).

## 0121 Xwayland: skip the X tree walk for a repeated window override

The WSI layer sends `override_window_content` on every present of an X11 swapchain.
gamescope first walked from that window to its top-level window with `XQueryTree`, one
blocking X round trip per level under the wlserver lock, and only then noticed that the
same swapchain already overrides that window. At thousands of frames per second that is
thousands of round trips to Xwayland every second.

The override now remembers the window it was asked for. When the same swapchain and
surface ask for the same window again within 100 ms, the request returns at once; after
100 ms the walk runs again, so a window that moved to another top level is still found.

## 0122 Wayland: wake steamcompmgr after reading host events

Backport of upstream commit 2962992 by Matthew Schwartz (ValveSoftware/gamescope).
The nested Wayland backend's input thread reads the host display, but steamcompmgr
does not watch that file descriptor, so buffer releases and presentation feedback
queued by that read could wait up to one refresh for steamcompmgr's next poll. The
input thread now wakes steamcompmgr after each read.

## 0123 commit: fence lifetime fixes from upstream

Backport of upstream commits 0efe47c and 666c52b by Matthew Schwartz (ValveSoftware/gamescope).
Pending commits share ownership of their completion list with the Xwayland context, so a late
fence signal can no longer append to a list freed with the context; and a commit being destroyed
no longer hands the image waiter a new reference to itself. Both touch the code 0124 changes.

## 0124 commit: mark a finished frame done at import

Every game frame took two passes of steamcompmgr's loop: the import duplicated the buffer's
fence and handed the commit to the image waiter (epoll add), then the waiter thread saw the fence
signalled, removed and closed it and woke steamcompmgr again to handle the finished commit.
`update_wayland_res` now polls the fence without waiting first. A frame that is already finished
is marked done at once - no duplicate fence, no epoll add or delete, no waiter wake - and the main
loop handles it in the same pass, after the import (FIFO commits still wait for a vblank). The
`commit_ready_check` convar (default on, `gamescopectl commit_ready_check 0`) turns it off; the
`xwm` log counts fences ready at import and waited for, every 10 s.

## 0125 steamcompmgr: share mangoapp's frame times with DroidDeck's HUD

DroidDeck's in-app HUD shows the same frame rate and frame times as Steam's performance overlay.
DroidDeck's mangoapp (Valve's 20260902.1 build) reads the field at byte 16 of gamescope's messages as
its frame time; gamescope 3.16.29 puts `app_frametime_ns` there, the time between signalled commits of
the connector's windows (`mangoapp_nudge_app_frame`). With `DROIDDECK_HUD_FRAMES` set (droiddeck-session
sets `/run/droiddeck-hud/frames`), gamescope maps that file and writes the same commits of connector 0,
whether or not a mangoapp runs, plus the focused pid, output size, refresh, Steam focus and engine name.
The layout is in the comment above `droiddeck_hud_frames_map`; the app reads it in `hudframes.c`.

## 0126 steamcompmgr: a topmost focus window keeps other processes' windows beneath it

EA games on Steam start through the EA app. Its Steam launcher (`EASteamLauncher.exe`) shows the
game's splash as a layered tool window, and the EA app (`EADesktop.exe`, another process) opens its
sign-in window `WS_EX_TOPMOST`. gamescope took the splash as the sign-in's override window, so it was
painted over most of the sign-in and became gamescope's keyboard focus window (Burnout Paradise
Remastered, `gamescopectl focus_info`). On Windows a topmost window stays above every window that is neither topmost nor
owned by it, so a window from another process that is neither is no longer an override candidate for
a topmost focus window. Both windows' pids must be known; gamescope keeps -1 when XRes cannot name the
client, which says nothing about the process. Same-process popups, topmost popups (WebView2 and CEF menus) and windows
transient for the focus window are unchanged. gamescope read `_WINE_HWND_EXSTYLE` only from a
PropertyNotify, and it listens for those from map on, so the style Wine sets before mapping a window
was never known; `map_win` now reads it with the other properties, which the layered-launcher and
Xalia rules rely on too. `tools/tests/test_gamescope_override_stacking.py` compiles the rule from
this patch.

## 0127 steamcompmgr: a three way relative mouse switch

`relative_mouse` is read where the decision is made: 0 leaves it to the rule below, 1 forces relative
motion for the focused game except Steam's own windows and composites the cursor, 2 never goes relative.
For games that confine a visible cursor and warp it, which the automatic rule cannot see.

## 0128 steamcompmgr: a hidden cursor under any pointer constraint is relative

The rule only counted a lock with a cursor position hint. A game that hides the cursor and confines the
pointer through a grab (Wine's ClipCursor) has a constraint with no hint, so the nested pointer stayed
absolute, the constraint held the X pointer still and no raw motion was produced: the camera froze.
0133 narrows this, and the upstream hint rule, to games that hold the X pointer.

## 0129 steamcompmgr, wayland: release a pointer lock at the game's pointer

A game can move the X pointer while it holds the lock (Wine's ClipCursor recentres it), and the nested host
never hears about it. On unlock the host's next absolute motion dropped the pointer back at its old position,
often near a corner. The unlock now sends the X pointer as a cursor position hint and commits it first. A cursor
forced On by `relative_mouse` also stays visible while idle, since the host cursor is hidden during the lock.

## 0130 steamcompmgr: fit the X screen to a larger fullscreen window

A game can open a fullscreen window larger than its X screen (Valheim at 1366x768 on 1280x720). The X server
keeps the pointer inside the screen, so the outer part of the window could not be reached and motion past the
edge had to be undone. The server's mode now follows such a window, and returns once the focused window fits,
focus moves to Steam or no window has focus.

## 0131 steamcompmgr, wlserver: follow a game's pointer warps

Under a nested host the seat's absolute position came from the host, so a game that warped a visible X pointer
to the screen centre read the distance back to the host's position on the next motion, and the view spun. When
the X pointer stays far from the seat position while input moves, gamescope takes the host's lock and applies
each frame's motion to the X pointer itself until the game stops warping. Absolute motion also sends relative
motion, as a real compositor does, so XInput2 raw motion reaches games that read only that. A touch moves the
pointer without relative motion, so tapping the screen does not turn the camera.

The X pointer is read in root coordinates and the seat position is local to the focused window, so the X pointer
is moved into the focused window's coordinates before the two are compared. Without that, any window not at the
root origin (a dialog, or a windowed program) looked like a game warping the pointer, following started, and the
pointer was pinned to the window's corner. A touch always lands where the finger is and ends following, so taps
work in every window.

## 0132 sdl, steamcompmgr: follow a game's window mode
With `--follow-game-window-mode`, the outer window of a nested SDL gamescope follows the focused game window. A window
asking for `_NET_WM_STATE_FULLSCREEN`, or a Steam game covering the X screen without a frame, makes the outer window fullscreen
on the desktop. A frame is read from the decorations in `_MOTIF_WM_HINTS`; minimise or maximise functions count only when the
hints carry no decorations field (a functions field with `MWM_FUNC_ALL` offers every function it does not list), since Wine keeps those functions on undecorated borderless and fullscreen windows. Anything else makes it a normal window of the
game window's size, or a maximised one when that size does not fit the desktop with its title bar and panel. A change is applied only when the wanted mode changes, so a manual resize or Super+F stays.

## 0133 steamcompmgr, wlserver: a pointer constraint is relative only while the game holds the X pointer

A game that hides the system cursor, draws its own and grabs the pointer to its window (Stardew Valley, Balatro) gets a lock
from Xwayland, which emulates the game's warps with a cursor position hint. Upstream kept any hinted lock relative and 0128
added every other constraint, so gamescope held the host's pointer lock and DroidDeck turned every direct touch swipe into
camera motion: dragging in those games only moved their cursor. Without relative mode such a lock still follows gamescope's
relative motion and touches still place the pointer. gamescope now compares the motion it sends (seat movement, or relative
motion while the seat is locked) with how the X pointer moves. A hinted constraint starts relative, as upstream, also when its hint arrives with the game's first warp, and is released
after 30 moving frames on which the X pointer follows. Any constraint goes relative once the X pointer moves less than a quarter
of that motion on three frames within half a second, as it does when the game recentres it or clips it to a small rectangle
(PEAK). `relative_mouse` 3, sent by DroidDeck for Auto with a physical mouse, treats a constraint for a hidden cursor as held while the latest pointer input came from a mouse. Touch warps clear that state, so mode 3 does not force Direct touch into relative motion. This fixes games that clip a hidden cursor to the screen without recentring it, which stopped camera movement at a screen edge. `tools/tests/test_gamescope_pointer_hold.py` compiles the rule from this patch.

## 0134 wlserver: a touch presses the emulated click button only once

In the Left, Right and Middle touch click modes every finger pressed the button, but a finger lifting releases it once
and clears the held flag. wlroots counts repeated presses of one button and sends the release only when the count
reaches zero, so a second finger touching before the first lifted left the button pressed in the seat for good: the
game saw a held click, and later taps only raised and lowered the count. A finger now presses the button only when no
earlier finger holds it. `tools/tests/test_gamescope_touch_click.py` compiles the rule from this patch.

## 0135 Wayland backend: a limit on the planes handed to the host

`wayland_overlay_planes` says how many planes above the base one the host compositor shows without composing them
itself. With more layers than that, gamescope composites them into one picture, as it already does for a scaler or
`composite_force`. -1, the default, keeps every layer on its own plane. The app sets it while a host that shows the
game picture directly cannot give an overlay a display layer of its own, so the overlay is drawn into the game
picture here and the frame still reaches the display without a copy.

## 0136 rendervulkan, Wayland backend: composite only into output images the host has released

The composite output images were used in a fixed rotation of three, with no check that the host compositor had
released the one about to be written. A host that puts the buffer on the display itself, without copying it, was
still reading that image when the next composite wrote into it. A backend framebuffer now says whether the host
holds it, the Wayland backend answers from the buffer's release event, and the composite takes the next image the
host does not hold. Backends that are not a session get five images instead of three, so one is free while the
host holds two and the last and deferred pictures stay intact. Session backends keep three images and their order.

## 0137 Wayland backend: the host's refresh rates and the app's target

A nested session had one refresh rate, the host's, so Steam offered no refresh control and a frame limit never moved
the display. The backend binds the host's `droiddeck_refresh_v1`, takes the list of rates the host display can switch
between and returns it as the connector's dynamic refresh rates, so the rates reach Steam with the rest of the
display state and are sent again when the list changes. On every present it tells the host the refresh rate the
frame limit resolves to and the limit itself; the host switches its display and the new rate comes back through
`wl_output`, which the nested refresh already follows. A host without the global leaves all of this as it was.

## 0138 Frame limiter: a limit the refresh rate does not divide is spread evenly

The limiter held a window for a whole number of refreshes, the refresh rate divided by the limit and rounded down. A
limit of 45 or 40 on a 60 Hz display rounded to one refresh per frame, so the limit did nothing, and each frame was
timed from the moment the previous one was shown, so a late frame pushed every frame after it. The limited cycle is
now the exact time between frames at the limit, and each window keeps the time its next frame is due on that line.
A frame is released on the refresh nearest its due time: 45 on 60 Hz shows frames for one, one and two refreshes in
turn, 40 for one and two, and a limit that divides the refresh rate is paced as before. A frame that arrives most of a
refresh late, or more than a refresh early, starts the line again from that frame, so a stall is not followed by a
burst. `tools/tests/test_gamescope_limiter_cadence.py` compiles the two rules from this patch and runs them across
refresh rates and limits.

A limit the refresh rate divides is paced from each frame's own latch instead of the line. The line advances by the
limited cycle worked out from the nominal refresh, but a nested gamescope gets its vblanks at the host's real rate
(120.16 Hz on a panel set to 120 Hz), so the line drifted about a millisecond a second against them, crossed the
half-refresh tolerance every few seconds, and held a frame for an extra refresh: a 25 ms frame every ~6 s at 60 fps
on 120 Hz. For these limits the gate also measures from the last latch, so a refresh rate or limit change cannot
hold a frame on a stale line. Limits the refresh rate does not divide still use the line.

## 0139 HDR output can be switched while a session runs

The Wayland backend read `hdr_enabled` once, when the host compositor described its output, and kept the answer: a
session started with HDR off told its clients the display had no HDR for as long as it ran, and its environment
carried `DXVK_HDR=0`. Whether the display can show HDR now comes from the host's output description alone, and
`hdr_enabled` decides only whether HDR is used, so setting it during a session takes effect on the next frame in
either direction. The 10-bit output format is chosen only while HDR is enabled, so an SDR session keeps the 8-bit
output it had, and the output images are made again in the other format when the setting changes. On a display that can show HDR, a session that starts with HDR off leaves `DXVK_HDR` unset instead of
forcing it to 0, so a game started after HDR is switched on finds it.

## 0140 Focus is chosen again when a window turns visible or fully transparent

A window is a focus candidate only while its `_NET_WM_WINDOW_OPACITY` is above zero, but a change of that property
did not ask for focus to be chosen again. Wine sets the property for layered windows, and a window that fades in maps
fully transparent, so it was skipped when it mapped and stayed skipped once it was opaque until something else
changed focus. In a nested session with no other window the SDL window stayed hidden, and the game ran with nothing
on screen. Focus is now chosen again whenever a window's opacity crosses zero in either direction; a change between
two visible opacities leaves focus alone. `tools/tests/test_gamescope_focus_opacity.py` compiles the rule from this
patch and checks the property handler applies it.

## 0141 wlserver: the nested mouse moves the pointer while touch is Disabled

The nested Wayland pointer reaches wlserver as touch 0 (`bAlwaysWarpCursor`, see 0111), and in the Disabled touch click
mode `wlserver_touchmotion` returned before anything moved. Buttons take `wlserver_mousebutton`, so they still arrived,
at a pointer that never left the top-left corner. Steam picks Disabled for some games (Don't Starve Together): the drawn
cursor followed the mouse while every click landed at (0,0). In Disabled the nested pointer now warps the X pointer as
in the other modes; real fingers are still ignored. `tools/tests/test_gamescope_disabled_touch_mouse.py` compiles the
branch from this patch.

## 0142 Steam is entered at the corner it is reset to

When Steam's window takes focus with `bResetToCorner`, gamescope parks the pointer in its bottom-right corner so
nothing in Big Picture is hovered and the controller owns the UI. Upstream fe7f21c (3.16.24) moved
`wlserver_mousefocus` ahead of that reset, so the window is first entered under the current pointer, then warped to
its centre (`wlserver_mousewarp`, synthetic), then moved to the corner. SteamOS's 3.16.23 still resets before focus,
so its motions reach no window and the X pointer stays at (0,0). On upstream 3.16.29 they reach Steam: on a Steam Deck
the pointer is at (1279,799) right after focus. The Deck shows no hover because Big Picture's page exists about 1 s
before the reset. On a Retroid Pocket Duo the page is created at the same moment, Chromium keeps the centre position
as its hover, and the second library tile stayed highlighted on every start (4 of 4).

Steam is now entered at the corner. The centre is still stored in `mouse_surface_cursorx/y`, so the gamepad cursor
starts there as before, but no motion is sent for it. The fake pointer position stays in the corner. Only the
`bResetToCorner` path changes. Other windows are entered under the pointer as upstream does.

With the patch, the Duo starts with only the bottom bar under the parked pointer hovered and controller focus on the
first tile (4 of 4 starts), and returns from a game the same way (3 of 3). Making 0100 ignore the X server's initial
pointer instead was tried and rejected: the centre motion still arrived, and the header or search bar ended up hovered.

## 0143 wlserver: only the first finger drives the emulated mouse

In the Hover, Left, Right, Middle and Trackpad touch click modes every finger warped the X pointer and any finger lifting
released the click. With a second finger down the pointer jumped between both fingers on every frame while the button
stayed held, so a dragged item followed whichever finger moved last, and lifting the second finger dropped it under the
first. The first finger of a gesture now owns the emulated mouse: only it moves the pointer and only its lift releases the
click. Fingers that land while it is down are ignored, and so are the others once it lifts, until every finger is up.
Touches the click modes never claimed (Passthrough, Disabled, no focused surface) still release a held click when they
lift, and the nested pointer (`bAlwaysWarpCursor`) moves the pointer as before. `tools/tests/test_gamescope_touch_click_owner.py`
compiles the rule from this patch.

## 0144 steamcompmgr: motion into the screen edge does not decide the pointer hold

0133 compares the motion gamescope sends with how the X pointer moves. At the edge of the X screen the pointer cannot move
further, so a drawn-cursor game whose pointer sat at an edge while touch or mouse motion pushed outward counted as
holding the pointer: the hold stayed on, every such frame restarted the 30 frames needed to release it, and touch drags
kept turning into relative motion with no button held. The sent motion is now clamped to what the pointer can reach
inside the X screen before it is compared, so motion into an edge counts as no motion. A recentring game is detected as
before, since its pointer stays away from the edges. `tools/tests/test_gamescope_pointer_hold_edge.py` compiles the rule
from this patch with the 0133 rule.

## 0145 steamcompmgr: touch-down warps do not decide the pointer hold

In click mode every touch-down warps the X pointer to the finger. 0133 read that jump as the pointer not following the
sent motion, so each new stroke on a drawn-cursor game restarted the 30 following frames needed to release the hold.
Short strokes never released it, and taps kept landing at the relative pointer instead of under the finger. wlserver now
counts its touch-down warps, and a frame that contains one is left out of the hold decision. Touch drags, mouse motion
and mouse warps still count, so a drag on a game that follows the pointer releases the hold and a recentring game is
still held. `tools/tests/test_gamescope_pointer_hold_touch_down.py` compiles the rule with the 0133 rule.

## 0146 rendervulkan: composite only into output images the display has finished scanning out

The host compositor now releases a zero-copy display buffer as soon as the display latches the next one, and attaches
the display's release fence to the buffer's dma-buf instead of waiting for it on the CPU. That wait had held every
release back by about one refresh, so a chain of three buffers ran at two thirds of the refresh rate. KGSL Turnip does
not wait on fences attached to a dma-buf, so the composite now checks each output image's dma-buf with `poll(POLLOUT)`.
It picks the next image that is neither held by the host nor still being scanned out. Only when every free image is
still on the display does it wait for one, up to 100 ms. On kernels that cannot attach the fence, the host keeps
waiting itself and nothing changes. `tools/gamescope/tests/nested-swapchain.cpp` covers the choice and the busy check.

## 0147 Wayland backend: a forwarded client buffer goes back to its client only after scanout

When no composite is needed, gamescope hands a client's own buffer to the host compositor as a plane. The host now
releases a buffer as soon as the display latches the next one and leaves its release fence on the buffer's dma-buf.
gamescope returned the buffer to the client on that release, and a client whose Vulkan driver does not wait on
fences attached to a dma-buf then drew into it while the display was still scanning it out, which showed as black
tiles in compressed buffers. A forwarded client buffer now stays held until `poll(POLLOUT)` on its dma-buf reports
that the display has finished with it, on a waiter thread so nothing else blocks. A release that arrives after the
buffer was shown again is dropped, so the later release decides. A pending wait holds its own reference on the
buffer, since that later release can drop the host's reference before the wait ends. Composite output images keep the 0146 path, and a
host that waits for the fence itself releases buffers that are already idle, so nothing changes there.

## 0148 Wayland backend: composite every frame when the host releases buffers before scanout

With 0147 a forwarded client buffer stays held until the display has finished scanning it out, about one refresh after
the host releases it. Steam's web helper cycles three buffers of its own, so forwarding them held the Steam UI at 80 fps
on a 120 Hz screen (frames alternately one and two refreshes apart). The first time a forwarded buffer comes back while
it is still being scanned out, the backend now composites every frame into its own output images. Those are reused at
latch under 0146, and the client's buffers return as soon as the composite has read them: the Steam UI then runs at
the full 120 fps. Hosts that release a buffer only after scanout never take this path and keep forwarding.

## 0149 rendervulkan: release Vulkan objects before exit

Ported from JROtto5's ValveSoftware/gamescope#2542. Gamescope's device and output are globals, so their Vulkan-backed
objects otherwise destruct after the driver's exit handlers. Shutdown now joins the pipeline thread, waits up to one
second for submitted work, and releases command buffers, the cached ReShade pipeline and output textures while the
driver is available. If work does not drain, pending command buffers and the cached pipeline are leaked to avoid
calling their destructors after driver teardown.

## 0150 steamcompmgr: the corner park resends its motion once Steam's page is under the pointer

Steam's Big Picture window is created at 1280x800 and gamescope then resizes it to the screen. Chromium resizes its
own child windows inside it only after that. On a screen taller than 800 pixels (the Retroid Pocket Nova is 1280x960),
the pointer parked by 0142 at the screen's bottom-right corner is outside those children for a moment, and the page
gets a mouseleave. When the children grow back under the pointer, Xwayland sends an EnterNotify with the right
position (1279,959), but on starts from the launcher's Play button Chromium dispatched the page's enter at (0,0) two
milliseconds after the leave. Every later hover update reused that position, so Big Picture's search bar in the
top-left header stayed hovered on every start. A Steam Deck's 1280x800 screen never resizes the window, so it never
sees this.

For five seconds after each corner park, `MouseCursor::checkCornerPark` asks the X server every 20 ms which window
inside Steam's is under the pointer, following it down to the innermost one: Chromium draws into a window nested in
another child, which grows back about 100 ms after its parent. Each time the pointer is at the corner and that window
changes, one real motion is sent there (one pixel in, then back). Chromium then reads the true position and only the
bottom bar under the parked pointer is hovered, as on a clean start. The check stops early when the focus leaves Steam.
Watching only Steam's direct child was tried first: its motion reached the outer child before Chromium's own window
covered the corner, and the search bar stayed hovered.

On the Nova, before the patch, every launcher start hovered the search bar (7 of 7). A single 1 px X motion at the corner
in such a session moved the hover to the bottom bar. With the patch, 46 of 47 launcher starts hovered only the bottom
bar. The one exception was in an early batch whose log was not kept, so it may not have run the patched binary. The
last 40 starts in a row were clean.

## 0151 steamcompmgr: a window under 32 pixels on a side does not take focus from a larger one

Easy Anti-Cheat's launcher (STAR WARS: Squadrons, 1222730) draws its splash as a 640x360 window. It maps its close button
as a separate 15x15 window, owned by a hidden error window, and a 640x21 progress bar transient for the splash. All of
them carry the game's app id, and gamescope ranks game windows by map order, so the close button, mapped last, became the
focus window and was scaled to fill the screen: a large blurred X instead of the splash for the launcher's 25 seconds.
A window narrower or shorter than 32 pixels now ranks below any window that is not, right after the existing rule for
1x1 windows. The transient walk from the focus window passes through such a window to reach a larger one it owns, but
never stops on it; from the splash it would have stopped on the progress bar. A focus window that is itself that small
still follows its transients, and an app whose windows are all that small is focused as before. Every resize chooses
focus again, so a window that grows past 32 pixels is ranked at its new size. `tools/tests/test_gamescope_tiny_focus.py`
compiles the size rule and the transient walk from this patch and runs the launcher's windows through them.

On the Odin3 with DroidDeck-Bionic 19.1, stock gamescope's `focus_info` named the close icon (`0x120000e`) as the focus
window and the screen showed the blurred X. With the patch it named the splash (`0x1200006`), and the splash filled the
screen in 4 of 4 launches.

## 0152 SDL backend: nested pointer motion always warps the cursor

Like the nested Wayland backend (0111), the SDL backend used by windowed games in Desktop mode (`droiddeck-gpu`) hands
ungrabbed `SDL_MOUSEMOTION` events to `wlserver_touchmotion` as touch 0, but it left `bAlwaysWarpCursor` at its default
`false`. Once 0143 gated click-mode warps on `bAlwaysWarpCursor || touch_click_drives(s_TouchClick, touch_id)` (and 0141
gated Disabled on `bAlwaysWarpCursor`), every mouse or touchpad motion with no finger down was dropped, so touchpad
input never moved the game pointer while direct touch (`SDL_FINGERDOWN`) still worked. `SDL_MOUSEMOTION` now passes
`bAlwaysWarpCursor = true`, matching 0111; real finger events stay `false` so 0143 still applies.
`tools/tests/test_gamescope_sdl_pointer_warp.py` covers the patch and its interaction with 0141 and 0143.

## 0153 steamcompmgr: reach windows larger than the screen on one axis

0130 grows the X screen only for a window that covers all of it. A desktop app's 900x800 window on a 1280x720 screen is
larger on one axis only, so it was scaled to fit and fully drawn, while X kept the pointer out of its last 80 rows. The
screen now also grows on the axis such a window overflows. Steam games keep the screen size they had. Outside a Steam
session every window has its own ID as app ID, so the rule applies to all of them there. The window is placed after the
screen has its new size, which brings a window centred past the top edge back to the origin. A desktop window that fills
the screen is not resized either until then, or it would be cut back to the old size. The screen goes back to its own
size for a window that fits, and for another window that may not grow it. It stays for the window it grew for, so moving
that window off the origin does not make the screen flap. A request in flight counts as the current size, so focus that
moves on before the screen has followed asks for the right size again. The wait ends when the screen reports the size
asked for, or after a second with the size it really has; a size the screen refused is not asked for again until the
screen changes or another size is needed. The size to go back to is kept until the screen reports it, or until the
screen changes to a size nobody asked for here. When gamescope itself sets the size for another reason (Steam's mode
control or a new output size), it forgets both the size to go back to and the request in flight.
`tests/screen-fit.cpp` covers the sizes and these steps.

## 0154 The drawn cursor follows windows away from the screen origin

Since upstream a563226 a game window keeps its X11 position while it is composited at the origin. The drawn cursor
comes from `XQueryPointer` in screen coordinates, so it appeared shifted by the window's position and could not reach
the window's top and left. `MouseCursor::paint` now works with the pointer's place inside the window. This undoes the
cursor half of a563226, which took the origin as 0 for both; its other half, leaving the window where the game put it,
stays. While zoomed, the picture was centred with the same screen coordinates, so the centre was off by the window's
position; it now uses the place inside the window too, and the arrow and the picture agree. A constraint's cursor hint
and the position kept while the cursor has no image are already relative to the window and are used as they are.
`tools/gamescope/tests/cursor-in-window.cpp` covers the rule, zoomed and not.

## 0155 HDR formats the host cannot scan out are composited instead of refused

The WSI layer offers HDR games `R16G16B16A16_SFLOAT` and `A2R10G10B10` next to `A2B10G10R10`, but gamescope only
offered its clients the formats its own host accepts. The app's compositor takes 10-bit buffers in one channel order
and no float ones, so the layer refused the swapchain the game had just been offered, on every try. When the host takes
10-bit output, gamescope now offers those formats too, never hands such a buffer to the host, and composites the frame
into its 10-bit output. Without 10-bit output nothing changes. `tools/gamescope/tests/composite-only-format.cpp` covers
the rule. Ship it with 0156, which keeps the formats out of the ordinary colour spaces.

## 0156 WSI layer: HDR formats are listed only with their HDR colour space

The driver lists every format gamescope accepts for a surface that skips Xwayland, so with 0155 float16 and
`A2R10G10B10` would also appear with the ordinary colour spaces, with HDR switched off too. The layer leaves them out
of the driver's list and adds them only as the HDR entries it already offered. It also returns the number of entries it
wrote: before, a program that passed a larger array than needed got its own array size back and read entries nobody had
filled. `tools/gamescope/tests/surface-format-list.cpp` covers both. The Bionic layer build applies this patch as well.

## 0157 Wayland backend: forward a game whose images outlast scanout

0148 composites every frame, for every client, once the host releases buffers before scanout. On a GPU-bound game that
costs far more than its own 2 ms: Adreno finishes a running job before it starts the next, so the composite waited
behind the game's following frame. On an Adreno 722 every frame of a 21 fps game reached the host 30 to 49 ms late, and
about one in eight arrived together with the one after it. A forwarded image stays away from its client for about 50 ms,
so the client's images have to last longer than that. With three images a GPU-bound game also lost 10% of its frames,
because it could not start its next frame while one image was on the display. The game's own buffer is now forwarded
again when it is the only layer, has four or more images, and that count times its average frame time reaches
80 ms, and composited again below 70 ms. Four images reach that at 50 fps. Faster games, the Steam UI, clients that
report no swapchain and frames with an overlay are composited as before.

## 0158 steamcompmgr: full screen gets the screen's own size back

Cemu started with `-f` first shows a normal window with its menu bar, 29 rows taller than the screen. 0153 grows the
screen for it. When the program then turns full screen, the window has the grown size, covers the screen and counts as
larger than it for good, so the taller picture was scaled down to fit and left bars at the sides. A screen grown on one
axis for a desktop window that was not a full screen yet now goes back to its own size when that window turns full
screen, and the size the window still has from the grown screen does not grow it again. A window that asks for a full
screen larger than the screen keeps the larger screen (0130), and Steam games are as before.
`tests/screen-fit.cpp` covers these steps.


## 0998 Wayland backend: verified producer acquire fences for forwarded frames

When the app opts in and the parent Wayland registry actually advertises
`droiddeck_frame_acquire_v1`, Gamescope offers a separate v1 acquire global
to nested clients. A validated native sync_file stays with one matching
surface attachment and commit generation. Pending fences go through the
existing readiness waiter; a failed fence never marks a frame ready.
Only a forwarded, unchanged source buffer can carry its completed fence to
the parent. Composited output, unsupported clients, older hosts, and X11
continue through their existing paths. The host and producer do not need
to upgrade simultaneously to retain the existing copy fallback.

## 0999 Wayland backend: frames go on while their producer is still writing

With 0998 a frame waited in gamescope until the game's GPU work was done, and was only picked up at the next vblank
after that. A game just short of the refresh rate missed that vblank nearly every time and settled at two thirds of it:
40 fps instead of 53 to 57 at 60 Hz. A host that offers version 2 of `droiddeck_frame_acquire_v1` accepts a pending fence.
There a commit is ready at once, as it is without 0998 on these kernels, and the pending fence goes to the host with
the frame. The host hands it to the display or lets its own copy wait for it on the GPU. A fence that already failed is
still never shown, and a version 1 host still gets signaled fences only.

## 0159 steamcompmgr: the drawn cursor keeps its hotspot when nested

`MouseCursor::paint` moved the picture back by the cursor's hotspot only when Gamescope was not nested, on the
assumption that a nested session leaves the cursor to the host. With `gamescope_cursor_composite=2` (0101) this app has
Gamescope draw it, so a cursor whose hotspot is not its top left corner, such as a crosshair, a hand or a text beam,
appeared down and to the right of where the click landed. The hotspot is now applied whenever the cursor is drawn.
`tools/gamescope/tests/cursor-in-window.cpp` checks that the hotspot lands on the pointer.

## 0160 Cursor scale follows the current output height

This patch changes only the fractional calculation in upstream
`src/steamcompmgr.cpp:2340-2347` (`MouseCursor::GetDesiredSize`): upstream floors
`g_nOutputHeight / g_nCursorScaleHeight` before multiplying by the base cursor size. Keep the
threshold passed by `--cursor-scale-height` fixed at launch; recalculating it on each output resize
would keep the cursor's pixel size constant instead of preserving its size relative to the output.

At a 1080-pixel output height, the 150% option passes a threshold of 720. Upstream's
`36 * floor(1080 / 720)` yields 36 px, the same as 100%; this patch floors after multiplication,
so `floor(36 * 1080 / 720)` yields 54 px. The cursor therefore scales with the current output
height while retaining the selected ratio across resizes.

The companion removal of `std::max(cursor_scale, 1.0f)` in
`MouseCursor::paint` affects every `--cursor-scale-height` user, not just DroidDeck: it allows
a cursor texture larger than the requested size (for example, `XCURSOR_SIZE=256`) to be scaled
down to Gamescope's computed desired size. Without that removal, the lower bound of 1.0 prevents
the source texture from shrinking.

