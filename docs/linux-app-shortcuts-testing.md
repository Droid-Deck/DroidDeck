# Linux app home-screen shortcut testing

On a launcher that supports Android pinned shortcuts, open an installed app’s details in the Desktop tab or in Flathub. Select **Add to home screen**, then accept the launcher prompt. Check the app name and icon. A DroidDeck icon is used when the app has no usable icon. Repeating the pin request should leave one shortcut for that app on the same launcher.

## Install alongside an existing release

Use the separate-package test build (`com.droiddeck.launcher.shortcutsdev`, shown as **DroidDeck XR Dev**). DroidDeck’s release and repository test certificates differ. Android rejects an in-place replacement signed with the test key. Install the test package separately and set up its Linux runtime before testing. Keep the official package and its data intact. With ADB, use this command.

```sh
adb install -r DroidDeck-0.7.11-linux-app-shortcuts-test-r2.apk
```

If you installed the first test build, install `r2` over it using the same command to keep the test app’s data. The first build omitted add-on pack metadata. The `r2` build includes the 0.7.11 packs, including DirectAudio, which the Linux setup needs.

Use the companion and Android Home role of your usual installation while testing. Install test apps into the test package’s runtime.

## Device checks

| Check | Expected result |
| --- | --- |
| Pin an installed Flathub app from its store page. Repeat with an app installed from a local `.flatpak` bundle through **Add App**. | Both open from Home with the registered name and available icon. |
| Import one ARM64 `.AppImage`, one x86-64 `.AppImage`, and one `.sh` script with a visible window. Pin each from its details. | Each opens directly in the DroidDeck session. Set up FEX on the test installation first for the x86-64 case. |
| Import a GitHub AppImage release through **Add App**, pin it, then apply an in-place app update or rename it. | The original shortcut still opens the registered app. The launcher may retain the label and icon from when it was pinned. |
| End the current session, dismiss DroidDeck from Recents, then tap a shortcut. Repeat after restarting Android and unlocking it. | The usual session loading UI leads to the requested app without manual navigation. |
| With the shortcut’s app already running, return to Home and tap its shortcut again. | The existing session resumes. Check Android Back, Recents, keyboard, mouse and window resizing where the launcher supports them. |
| Tap a different app’s shortcut while a game or Linux session is running. Cancel the switch, then repeat and confirm it. | Cancelling preserves the current session. Confirming stops it through the normal session-switch flow and opens the requested app. |
| While a compatibility tool installs, tap shortcut A, then shortcut B. Repeat, but cancel the wait with Back. | Only B opens on the first try. Cancelling the wait returns to DroidDeck without a stuck spinner and does not cancel the tool installation. |
| Tap an app shortcut while a desktop package is installing and launches are blocked. | DroidDeck shows the install message and returns to its normal screen without a stuck spinner. |
| Remove a pinned Linux app through DroidDeck, then tap its shortcut. For a linked script, move the source file and try again. | DroidDeck shows an error and starts no session for the missing app or file. |
| Pin and launch an installed Steam game and an added game using their existing home-screen actions. | Both game shortcuts keep their existing behaviour. |
| Repeat pinning and tapping on MagicOS Home and a third-party launcher. | Launchers that support pinned shortcuts show their confirmation flow. DroidDeck shows an error when the current launcher reports pinning unavailable. |

To exercise process death, finish the test session, return to Home, run `adb shell am kill com.droiddeck.launcher.shortcutsdev`, then tap a pinned app. Check that DroidDeck opens the app again with the saved registration.

## Automated checks

```sh
./gradlew -PskipRust=true :app:testDebugUnitTest \
  --tests '*LinuxAppShortcutsTest' --tests '*GameLaunchLinkTest' \
  --tests '*GameShortcutIntentTest' --tests '*GameLaunchIntentTest' \
  --tests '*UserApps*Test' --tests '*AppImageManagerTest' --tests '*FlatpakManager*Test'
./gradlew -PskipRust=true :app:lintVitalRelease
```

## Implementation files

| File | Purpose |
| --- | --- |
| `AndroidManifest.xml` | Routes `droiddeck://app/…` to the launcher activity. |
| `FrontEndActivity.kt` | Resolves the shortcut during activity launch and uses the existing Linux session and switch flow. |
| `UserApps.kt` | Stores the shortcut ID with the app registration and checks the installed launch entry. |
| `LinuxAppShortcuts.kt` | Validates links, looks up registered apps and requests Android pinning with the app icon. |
| `PinnedShortcuts.kt`, `GameShortcuts.kt` | Share shortcut metadata and explicit intent construction with the existing game shortcut flow. |
| `LinuxAppShortcutButton.kt`, `FrontEndContent.kt`, `StorePage.kt` | Add the pin action to installed-app details. |
| `values/strings.xml` | Adds launch and pin error messages. |
| `LinuxAppShortcutsTest.kt` | Covers pin metadata, URI validation, registry lookup, updates and missing entries. |
| `docs/linux-app-shortcuts-testing.md` | Covers side-by-side installation and device verification. |
