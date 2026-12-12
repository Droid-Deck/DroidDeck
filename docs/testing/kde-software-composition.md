# Software composition in the KDE desktop

On a Redmi K Pad with Mali-G925, window repaints and switches showed horizontal bands when KWin and applications both used PanVK. With MaliBridge disabled, software composition in KWin and software Qt Quick rendering for the Plasma shell cleared the bands and restored the wallpaper after closing windows. Chromium WebGL and KDE System Settings continued to render on PanVK.

To try this configuration, select the installed PanVK driver. Run the following in the affected user's KDE terminal, exit the desktop, turn off the Mali bridge in DroidDeck and start KDE again.

```sh
droiddeck-kwin-qpainter enable
```

Use `droiddeck-kwin-qpainter status` to check the saved preference. To restore the configured compositor, run `droiddeck-kwin-qpainter disable` and restart KDE. If you previously used MaliBridge, turn it back on before starting KDE.

The override applies to DroidDeck's OpenGL KDE sessions. It respects a custom Plasma autostart entry in the user's configuration. Spectacle timed out in this configuration on the K Pad. Android screen capture worked. Frame rate, power use and other GPU models still need verification.
