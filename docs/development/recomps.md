# Recomps: Android ports of PC games

The Recomps tab (More → Recomps, key `recomps`) lists native Android apps made from PC and DOS games by
decompilation, static recompilation or a source port. It installs the app and copies the player's own copy of the
PC game to where the app reads it. It never downloads game files.

Only ports whose input is a PC game and whose output is an Android APK are listed. Console recomps need a dump that
no store sells, and desktop builds of PC ports run through DroidDeck's other paths.

## Catalogs

DroidDeck keeps no list of its own. `PortCatalog` reads the catalogs that two community apps publish, caches each
in `files/ports/`, revalidates it with its ETag after 6 hours, and merges them by GitHub repo.

1. **Recompa** (`https://recompa.app/index.json`, `kalasyan/recompa`): entries with `original_platform` `pc` or
   `dos` and at least one fork with a released APK. Each fork gives the APK URL, size, sha256, package and signing
   certificate(s); a fork that ships its APK inside a zip names it with `zip_entry`. `assets[]` says what the port
   needs and where it reads it (`delivery.mode` `shared_folder` with a `path` under the storage root, or
   `in_app_picker`), plus `filename` when it needs one file and `zip_ok` when it imports a zip.
2. **Decomp Buddy** (`catalog.json` plus the 35 MB `plans.json`, read as a stream): `PC (Windows)` and
   `IBM PC (MS-DOS)` games whose `android` plan is a ready-made `release` APK. `game_files[].push_to` becomes the
   folder, `expected_filename` the file. A repo Recompa already lists only adds Decomp Buddy's English titles, which
   matter where Recompa's are not English ("Diablo y Hellfire").

On 2026-12-08 this gives 404 ports: 322 from Recompa, 208 from Decomp Buddy, 122 in both. 43 name a folder on shared
storage, 15 of them another app's `Android/data` folder.

## Does the player have the game?

`PortMatch.copies` collects store installs (`StoresState.installed`), the Steam client's libraries (internal and SD
card) and every owned game in the signed-in stores (`StoresState.library`).

- A Steam app ID the catalog mentions (a store link, or "Steam … app 10150" in the instructions) decides Steam
  matches alone.
- Otherwise titles are matched with Decomp Buddy's rules (`src/stores.js`): a subtitle after a colon or dash is
  fine, a leading possessive ("Sid Meier's") is dropped, and only edition words (GOTY, Gold, Definitive, …) may follow.
- Installed copies rank before owned ones, ID matches before title matches. The page says which ("Steam app ID" or
  "same title"), so the player can tell a guess.

## Copying the game files

For each thing the port needs, the page offers:

- **From:** every installed copy found, or a folder the player picks (data copied from a PC, for example). If the game
  is only owned, "Install from <store>" starts the store's own install; the copy is offered once it is installed.
- **To:**
  - *Where the app looks for it:* `/storage/emulated/0/<path>` from the catalog, created if missing.
  - *A new folder* or *a ZIP file* in `Download/DroidDeck Ports/<game>`, for ports with their own file picker.
  - *Choose a folder…*
- When the catalog names one file (`DIABDAT.MPQ`, `Data.rsdk`), only that file is copied, found without case up to four
  folders deep. Otherwise the whole game folder is copied.

`PortData.copy` skips files already in the target with the same size, so a stopped copy picks up where it was. A ZIP is
written to `.part` and renamed when complete. Copying needs all-files access; the button asks for it.

Android 11 and later let only the owning app write to `Android/data/<package>` and `Android/obb/<package>`. For those
ports the folder choice is disabled unless it is writable, and the page suggests the staging folder instead.

## Installing the app

`PortApk.install` downloads the APK (checking the catalog's sha256), takes it out of a zip if needed, then checks:

- the APK's `lib/<abi>/` folders against `Build.SUPPORTED_ABIS`, so a 32-bit-only port fails with a sentence instead of
  Android's `NO_MATCHING_ABIS`; the package is remembered as not for this device;
- the package name and signer against the catalog when it gives them.

It then installs through `PackageInstaller`; Android shows its own prompt. The installed release tag is kept in
`files/ports-apk/<package>`, so a newer release shows Update. Failures are shown in words on the port's page.

## Library

A game's page in the Library shows **Android port** when the saved catalog has a port of it (same matching as above,
with the Steam app ID for Steam games). It opens that port in the Recomps tab. The button reads only the cached
catalogs, so opening a game never starts a download; it appears once the tab has loaded the catalogs.

## Not done yet

- Writing into another app's `Android/data` folder on Android 11 and later (Shizuku or root would allow it).
- Matching by store ID beyond Steam: neither catalog names GOG or Epic IDs.
- ROM and console dumps: the catalogs list them, but no store sells them.
- A copy runs in the app's process, not the Downloads queue; leaving DroidDeck during a large copy can stop it.
