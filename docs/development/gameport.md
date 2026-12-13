# GamePort: Steam's Android builds as apps

The GamePort tab (More → GamePort, key `gameport`) lists the Steam games that ship a native Android build, downloads
that build from Steam with the player's own account, and installs it as an app of its own.

It follows [GamePort](https://github.com/gameport-project/gameport-app) by moi952, a Quest/Pico app that does the same
for headsets. Both are GPLv3. DroidDeck reuses the idea and the public catalog, not GamePort's code.

## How it works

1. **Catalog.** `GamePortCatalog` reads `v1/catalog.json` from `gameport-project/gameport-catalog` (cached in
   `files/gameport/`, revalidated by ETag after 3 hours). Each entry has the Steam app id, `vrMode` (`none`,
   `supported`, `only`), `installable`, review score, controller support and the size of the download.
2. **Ownership.** The signed-in Steam library (`StoresState.library[STEAM]`, the same list the Recomps tab matches
   against). The Install button is enabled only for owned games; Steam would refuse the depots anyway.
3. **Download.** `SteamExportJob` with `os = "android"`. The Rust planner (`steam/plan.rs`) takes only depots whose
   `config.oslist` names `android`. An untagged depot is the Windows build's, so it is skipped for Android, and the
   `osarch` tag (arm64/armv7) is ignored as it is not one of the 32/64-bit tags the planner knows. Nothing is
   registered with the Steam client.
4. **Install.** The APKs found in the download are installed in one `PackageInstaller` session; `PortApk` answers the
   result, as for Recomps. Expansion files (`*.obb`) are moved to `Android/obb/<package>` afterwards.
5. The job runs in the Downloads queue as a Steam row with origin `gameport:<app id>`.

## What is not done

- **Patching is partial.** `GamePortPatch` adds GamePort's Steamworks stand-in (`lib/arm64-v8a/libsteamclient.so`) and a
  small config (`assets/gameport/steam.cfg`: app id, SteamID64 and name of the signed-in account) to the APK, and signs
  it again with a key made on the device (apksig and BouncyCastle). Everything else in the APK is copied as it is. It
  does not do the rest of GamePort's patching: no package rename, no VR launch metadata, no hook `ContentProvider` (which
  writes the DLC, language and Workshop files the stand-in reads), no manifest edits, so games that need those will
  not behave like they do in GamePort. Patching is a per-game switch on the game's page (on by default), and a failed
  patch falls back to the original APK. An app signed by another key cannot be updated in place, so changing the
  switch after installing means uninstalling first.
- **Saves and play time.** GamePort syncs Steam Cloud and counts play time through its shim. Nothing here does.
- **VR.** Games with `vrMode = only` are listed under *All* but cannot be installed usefully on a handheld.
- **Updates.** Not checked yet: the catalog has an `updated` date, the installed build has no matching record.

## Tested on the Retroid Pocket Duo

- The catalog lists 303 apps (259 installable): 161 play on a flat screen (`none` or `supported`), 112 are VR only.
- Steam's account library marks 4 as owned; VRChat's Android depot downloaded from Steam in about 25 s as one 373 MB
  APK plus `steam_appid.txt`. No OBB, no split APKs.
- The install session reached Android's own prompt. The Duo's internal storage was 100% full (689 MB free), so Android
  refused the install ("not enough space") and the tab showed that. Staging therefore goes to the volume with the most
  room (the SD card), since Android holds a second copy of the APK while it installs.
- Unpatched, VRChat starts and reaches its login screen (its VR init fails, then it falls back to the flat screen).
  Patched, with the stand-in present, it quit about 6 s after launch, twice, right after the same VR init failure;
  the stand-in logs nothing, so the cause is not known. A guess: with Steam present the game takes its Steam VR
  path and exits when XR is missing. Nothing owned on the test account is a flat game that needs Steam, so the patch
  has not been shown to help a game yet.
