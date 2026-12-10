# PanVK Xwayland redraw on Mali

On a Redmi K Pad, X11 Chromium could continue to show horizontal rows from the previous frame after a repaint. With the same version of PanVK on the same device, the fix kept DRI3 enabled through Chromium redraws, Chromium/Calc window switches and minimize/restore.

The OpenGL KDE desktop reads **Settings → Overview → Details → Xwayland redraw fix** at the next session start. **Automatic** selects the tested Redmi K Pad (`turner`, Immortalis-G925 MC12, PanVK-kbase `git-5a07217f03`). **On** permits other Mali devices and PanVK builds. **Off** starts the normal desktop. Both active modes require the Mali render-node stand-in, the matching Ubuntu packages (`xwayland 2:24.1.10-1` and `libgl1-mesa-dri:arm64 26.0.8-*`), and a working per-executable MaliBridge profile.

The session probes both drivers before it changes the launch environment. KWin uses MaliBridge and the rootless Xwayland server and desktop applications use PanVK. Only KWin and its Xwayland load the private Mesa libraries. When a native worker starts Xwayland, the launcher checks that KWin created its window-manager socket. The desktop log records the private Xwayland launch. The standard server handles explicit `-shm` or `-glamor` requests.

The Mesa patch preserves dma-buf modifiers on import and allocation and includes the sampler-view fix in DroidDeck's Ubuntu Mesa. The Xwayland patch performs a read-access transition after glamor flushes and before the Wayland commit. The quirk applies to server-owned, single-plane, linear 32-bit RGB buffers on the implicit-sync path. Client pixmaps and explicit-sync presentation keep their existing behavior.

## Building and verifying the native components

DroidDeck-Components builds the eight ARM64 executables and libraries and the two matching license archives. Its [Mali Xwayland workflow](https://github.com/Droid-Deck/DroidDeck-Components/blob/main/.github/workflows/build-mali-xwayland.yml) pins the DroidDeck source revision, Mesa and Xwayland archives. This directory supplies the two downstream patches and the cross file. The preload helper is in `tools/linuxfs/desktop/mesa-server-env.c`.

APK staging downloads the component release in `release.json`, checks the archive size and SHA-256, and verifies the source inputs and the expected APK members. The first successful build populates `build/mali-xwayland/` for offline use. To test an independently obtained copy, set `DROIDDECK_MALI_XWAYLAND_ARCHIVE` to the ZIP path. It must match the same pin. Check the final APK with `python3 tools/release/check_session_assets.py path/to/app.apk`.

After changing a native input, build and test the corresponding revision in DroidDeck-Components, publish a new tag, then update the app pin with the checksums and size of that release.
