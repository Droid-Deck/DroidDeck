# Software composition in the KDE desktop

On a Redmi K Pad with Mali-G925, window repaints and switches showed horizontal bands when KWin and applications both used PanVK. With MaliBridge disabled, software composition in KWin and software Qt Quick rendering for the Plasma shell cleared the bands and restored the wallpaper after closing windows. Chromium WebGL and KDE System Settings continued to render on PanVK.

The nested Wayland backend in DroidDeck's Ubuntu build of KWin 6.6.7 supports QPainter. The 6.8.3 backend lacks this path. The helper checks for installed `kwin-wayland` and `libkwin6` packages at `4:6.6.7-0ubuntu0.1+droiddeck1` before enabling the preference and again at startup. An unknown or partially upgraded runtime keeps the configured compositor.

To try this configuration, select the installed PanVK driver. Run the following in the affected user's KDE terminal, exit the desktop, turn off the Mali bridge in DroidDeck and start KDE again.

```sh
droiddeck-kwin-qpainter enable
```

Use `droiddeck-kwin-qpainter status` to check the saved preference. It can remain enabled while a bridge or split KWin route is active, or after a runtime upgrade. In those cases the hook leaves the compositor and Plasma autostart settings alone. To restore the configured compositor, run `droiddeck-kwin-qpainter disable` and restart KDE. If you previously used MaliBridge, turn it back on before starting KDE.

The Android app sets `DD_KWIN_QPAINTER_APK=1` for the main and bottom desktops. After rolling back to an app without this signal, the saved hook leaves KWin and Plasma unchanged even if the guest retains a newer launcher. Returning to a supported app reuses the preference.

The override applies to DroidDeck's OpenGL KDE sessions. It respects a custom Plasma autostart entry in the user's configuration. Spectacle timed out in this configuration on the K Pad. Android screen capture worked. Frame rate, power use and other GPU models still need verification.
