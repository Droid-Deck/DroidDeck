# Test Android home-screen shortcuts for Linux apps

Pin an installed script, AppImage and Flatpak from app details. Verify that each
opens from Android Home, including after force-stopping DroidDeck. Test both a
supported launcher and one that cannot pin shortcuts.

- Tap the shortcut of the active app: its session resumes.
- Tap another app's shortcut: cancelling keeps the current session; confirming
  starts the selected app after the current session stops. Try both touch and controller.
- While an existing launch is waiting for a compatibility tool, tap a different
  shortcut. The new request is declined and the existing launch continues.
- Remove and reinstall an app with the same ID: its old shortcut must not launch
  the replacement. A rename or in-place update should not invalidate a pin.
- Confirm that existing game shortcuts and normal in-app launches still work.
