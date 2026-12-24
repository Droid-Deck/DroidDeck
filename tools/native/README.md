# DroidDeck Native pilot

Steam registers **DroidDeck Native** as a Windows-to-Linux compatibility tool.
Select it per game in Properties → Compatibility. Steam starts and tracks the
game under its original AppID. The tool does not replace the Windows executable.

When the AppID, launch target, game build, required files, driver or engine do
not match, the launcher delegates the original command line to the newest
installed ARM64 DroidDeck-Proton wrapper, then Valve's ARM64 wrapper if no
DroidDeck build is present. It writes the reason to stderr and tries a desktop
notification. The Steam selection stays unchanged. A missing Valve depot may
require installing Proton. An engine crash never triggers a second launch.

## Recipe catalogue

The [runtime compiler](https://github.com/Droid-Deck/DroidDeck-Native-Runtimes/blob/main/hosts/README.md)
produces catalog/runtime.json. The bundled copy lives next to droiddeck-native
as droiddeck-native.json. Registration copies both into the managed Steam
tool. Only enabled profiles reach dispatch. Steam build, target and data
hash checks run before first-launch downloads. Original game files are
linked into a private working directory and remain writable through links.

The guest CLI supports the entire inventory. Use --list to see listing ID,
game, Steam IDs, repository, route, package key and status, one row per port.
Use --repo owner/project to select a fork for --inspect. Inspection downloads
and verifies the pinned archive and lists its ARM64 members without running
it. Unavailable releases cannot be downloaded. The local cache is under
~/.cache/droiddeck-native/ keyed by SHA-256.

```sh
droiddeck-native --list
droiddeck-native --inspect raptor
droiddeck-native --prepare 358360 --out /tmp/raptor-test
```

--prepare requires a package key and a new output directory. It checks
the host tarball, APK or nested APK and individual library digests. It never
registers a Steam runtime or runs the downloaded game. Build the host
separately and place its pinned archive under ~/.local/share/droiddeck-native/hosts/.
The release-tag download path is reserved for distribution-approved hosts.
There are currently no published host pins. Experimental ports always
fall back to Proton in Steam.

For updates, verify a reviewed runtime.json against its trusted SHA-256
before importing it. Treat this digest as authorization to run upstream
code. A snapshot can change automatic downloads. Do not trust a digest
supplied by an unknown mirror. Use --bundled to remove the override.

```sh
droiddeck-native --import-catalog /tmp/runtime.json --sha256 TRUSTED_SHA256
droiddeck-native --bundled
```

## Prototype (10150)

1. Install Prototype build 19788432 from Steam. Build its Linux ARM64 package
   locally using the [runtime recipes](https://github.com/Droid-Deck/DroidDeck-Native-Runtimes).
2. Copy the archive to the Linux guest and run
   `droiddeck-native 10150 /path/to/runtime.tar.gz --sha256 HASH` with the
   digest from your build. A trusted unpacked build directory also works with
   `droiddeck-native 10150 /path/to/package`. The profile in
   `tools/linuxfs/overlay/usr/local/bin/droiddeck-native.json` specifies the DLL
   digest, assets and local libraries. The Android APK cannot serve as this package.
3. Restart the DroidDeck Steam session. Under Properties → Compatibility,
   force **DroidDeck Native** for Prototype, then press Play.
4. To return to the Windows version, select your previous Proton version.
   The installer and launcher leave the Windows executable in place.

Reinstalling a package checks the cached files and reuses a matching version.
Installing a different package changes the current version via an atomic link
replacement. Reinstall the previous package to roll back. Old versions remain
in Steam's compatibilitytools.d/DroidDeck Native/apps/10150 directory.

Logs and game state live under
`~/.local/share/droiddeck-native/10150/<account hash>/`. The launcher uses
SteamAppUser, then SteamUser, falling back to a shared local slot if absent.
The game directory links to Steam assets, so writes through those links would
affect the originals. Saves under native_c are separate from Proton.
Steam Cloud and save migration are outside this pilot. The first launch seeds
protodroid.ini at 540p and 30 FPS and preserves later user edits.

## Sonic Mania (584400)

Build the [combined game and RSDK engine](https://github.com/Droid-Deck/DroidDeck-Native-Runtimes/tree/main/recipes/584400)
with `python3 tools/build.py 584400` in the runtime repository. Transfer the
result and run `droiddeck-native 584400 /path/to/runtime.tar.gz --sha256 CHECKSUM`
in the guest. Select DroidDeck Native for Sonic Mania and launch the default
Windows target. The profile checks Steam build 3617885 and Data.rsdk. The
engine reads a link to Data.rsdk in its private per-account game folder.
Settings and saves stay there. The original Windows installation remains intact.

The Thor reached Green Hill Zone 1 on a retry. D-pad movement worked.
Use keyboard A to confirm and Enter to pause if controller buttons do not
respond. Steam Stop ended the game. Controller-only navigation, first-launch
reliability, save migration, overlay and Cloud still need validation.

### Android ARM64 alternative

Build the [Bionic host](https://github.com/Droid-Deck/DroidDeck-Native-Runtimes/tree/main/recipes/584400/bionic)
with `--host-only`. Copy `584400-host.tar.gz` to
`~/.local/share/droiddeck-native/hosts/` in the guest. Select DroidDeck Native
in Steam. On a new installation the first launch checks the game data
and host, downloads the pinned upstream APK, verifies its digest and extracts
only the matching arm64-v8a game library. Later launches use the installed
runtime. Existing native installations stay selected. To update or install
offline, build the full archive and run

```sh
droiddeck-native --apk-core 584400 /path/to/584400-android-arm64.tar.gz --sha256 CHECKSUM
```

Choose DroidDeck Native in Steam. The no-proot session launches an Android
NDK host through /system/bin/linker64. It loads the unmodified arm64-v8a
libGame.so from sonicmania-mobile v0.8.6. The host supplies X11 video and
AAudio. Steam tracks the process under 584400. The Android profile keeps
Settings.ini and SaveData.bin in the account's android/ directory, separate
from the combined Linux profile and Proton. Switching back only requires
selecting Proton. Reinstall either package to change the native profile.

The pinned host receives nine digital actions from the first Steam Input
controller through a pipe from a guest helper. The helper exits on pipe
closure. The official layout sent named actions while its emulated Xbox
pad stayed silent. The Thor verified menu navigation, movement, pause,
Guide and Steam Stop. For older hosts or troubleshooting, --direct-pad
reads DroidDeck's first pad directly and bypasses Steam Input remaps.
Pause before opening Guide since gameplay may continue in the menu.

With an empty Android save slot the launcher looks up SteamAppUser in
loginusers.vdf and copies a 64 KiB SaveData.bin only when its digest and
sync state match Steam's local Remote Storage metadata. It never overwrites
a private save or writes to Steam's cache. Further progress stays local.
Two-way Cloud, achievements and overlay injection are unverified.

## Session snapshots

Do not freeze or restore a session while this pilot is running. On the Thor,
Vulkan snapshot recording coincided with rapid memory growth at the first
mission and Android killed the compositor. When the snapshot ICD is selected,
the Prototype profile uses the active driver's adjacent icd.json directly
for the game process. It checks the library path and refuses an unknown
manifest. The Steam client and global driver configuration stay unchanged.

Run the Linux tests from the repository root with
`python3 -m unittest discover -s tools/tests -p test_native_compat.py -v`.
