# Recomps: Android ports of PC games

The Recomps tab (More → Recomps, key `recomps`) lists native Android apps made from PC and DOS games by
decompilation, static recompilation or a source port. It installs the app and copies the player's own copy of the
PC game to where the app reads it: from a copy on the device, or downloaded from Steam or GOG when the player owns it there.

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
- Otherwise titles are matched after Decomp Buddy's rules (`src/stores.js`): a leading possessive ("Sid Meier's") is
  dropped and only edition words (GOTY, Gold, Definitive, …) may follow. Stricter than Decomp Buddy, a subtitle after a
  colon or dash counts only when it names an edition ("Game of the Year Edition", "Director's Cut") or is a tagline
  starting with "A"/"An" ("Fallout: A Post Nuclear Role Playing Game"): "Fallout" no longer matches "Fallout: New Vegas",
  nor "Half-Life" "Half-Life: Alyx". Punctuation is ignored ("The Sims: Legacy Collection" is "The Sims™ Legacy
  Collection"), "Remastered" is another game (Oblivion Remastered is a new engine), and a few Steam remakes sold under the
  original's name (DOOM 2016, Resident Evil 2/3, Need for Speed Most Wanted 2012) never match by title.
- A port's builds can each be installed (forks with their own package sit side by side). The page follows the build
  picked: its version, Open, Uninstall and the game-files folder, whose package name in the instructions is swapped for
  that build's.
- Installed copies rank before owned ones, ID matches before title matches. The page says which ("Steam app ID" or
  "same title"), so the player can tell a guess.

## Where the files go

Recompa's `delivery` says how a port reads its data. `in_app_picker` (210 of 267 entries) means the port has its own
file picker, so any folder works and the page offers `Download/DroidDeckPorts/<game>`. When there is a folder, it
comes from, in order:

1. Recompa's `delivery.path` (27): "Where the app looks for it".
2. Decomp Buddy's `push_to` for the same repo (43), when exactly one Recompa need lacks a folder and Decomp Buddy has
   exactly one: "The folder Decomp Buddy lists", marked as a suggestion.
3. A single path written in the instructions (`/sdcard/…`, `Android/data/<package>/…`) (4): "The folder its
   instructions name", also marked as a suggestion.

Instructions that ask for a ZIP ("compress it into a `.zip`", 9 entries) make *A ZIP file* the default. A missing
`zip_ok` is read as true, as Recompa reads it. The file and folder names in an entry's code spans (`main.pak`,
`Data Files`) are checked against the chosen copy; the ones it has can be copied alone (*Only what the instructions
name*), each placed at the top of the target. A bare `Download` is not counted as a folder.

## Which folders DroidDeck may create

Android's storage rules decide this, not the catalog ([scoped storage](https://source.android.com/docs/core/storage/scoped),
[all-files access](https://developer.android.com/training/data-storage/manage-all-files)). `PortData.kindOf` sorts a
folder into one of three kinds:

| Folder | DroidDeck can write it | When it is created | The port reads it |
|---|---|---|---|
| Shared storage (`RSDK/v3`, `re3GTA`, `Download/…`) | Yes, with all-files access | When the copy runs (`mkdir -p`), before or after the port is installed. It stays if the port is uninstalled | Through Android's file picker, or by path with its own all-files access |
| `Android/media/<package>` | Yes, with all-files access | When the copy runs | Yes: MediaProvider gives files there to `<package>` by their path |
| `Android/data` or `Android/obb/<package>` | Android 11+: never, all-files access included. Android 10 and older: only once the port is installed | Never before the port exists, so Android knows its owner | Yes, but Android deletes it with the app |

So the page:

- creates shared folders only when copying, never ahead of time, so nothing is left behind unless files are in it;
- disables another app's private folder on Android 11+, says why, and preselects the staging folder (the port's own importer, or a computer over USB, as the instructions say);
- on Android 10 and older, asks for the port to be installed first, and says the folder goes with the app;
- after a copy outside `Download`, checks how the installed port reads shared storage. If it asks for all-files access,
  *Let <port> read its files* opens that setting. Android doesn't tell other apps whether it was granted, so it is
  offered, not checked. If it targets Android 10 and lacks the storage permission, the button opens its app settings.

## Downloads, progress and the queue

Every Recomps job (an APK download and install, a copy, a store download into a folder) runs in the Downloads queue, so
it gets the queue's progress, speed and time left, its notification (pause, cancel, done), and a row in Downloads. The
rows borrow Steam as their store and carry `origin = "recomps:<port>"`: they show a Recomps chip, their Play opens the
port's page, and the done notification opens the Recomps tab. They are not saved across restarts (a stopped copy or store
download resumes when started again: copies from their record, store downloads from the engine's journal).

The port's page shows the same progress inline, with *Downloads ›*, which opens Downloads as a hop (`Hops.go`) so its
*Back to Recomps* chip and the B button return to the same port. Sizes are shown before anything starts: the APK on
*Install app · 208 MB*, a store download's size and size on disk, and the copy's total once the folder is read.

## Downloading the game straight into the port's folder

Instead of installing a game in a store library and copying it, an owned game can be downloaded straight into the folder
the port reads:

- **Steam**, any OS and branch (`steam/export.rs`, `SteamExportJob`). The planner takes an OS (`windows`, `macos`,
  `linux`) and an unencrypted branch; the manifest request code is asked for that branch. The export writes the depots
  into the folder and registers nothing with Steam (no app manifest, no library entry, no shared depots). Shared storage
  can't hold symlinks, which macOS `.app` bundles use for their frameworks, so they are written as copies of what they
  point to after the download (chains like `F -> Versions/Current/F`, `Current -> A` included; links leaving the folder
  are dropped). A stopped export resumes from a journal keyed by app, OS, branch and folder.
- **Version:** the page lists the branches that have the OS's depots (password branches never), Latest first. When the
  port's text names a version a branch is named or described by ("version 2.5" → `2_5_old`, "Patch 2.5"), that branch is
  preselected.
- **GOG**, Windows builds (`GogExportJob`): GOG's own installer writes the game into the folder; no sidecar, launcher or
  Library entry, and its chunk cache is removed at the end. Epic and the other stores install only into their library
  roots today.

Tested on the Retroid Pocket Duo: CyPort's page planned Cyberpunk 2077's macOS build on `2_5_old` (58.1 GB download,
61.1 GB on disk) and downloaded it into a folder on the SD card (at up to 38 MB/s, sharing the card with a GOG install):
62,620 MB, the whole `Cyberpunk2077.app` bundle, `archive/Mac/content`, `engine` and `r6`, no symlinks left, and
Downloads marked it installed.

## Ports that need another build of the game

Seven PC ports say they need the **macOS** (CyPort, for Cyberpunk 2077) or **Linux** build (RimWorld, Valheim, Silksong,
Project Zomboid, Prison Architect, Factorio). `PortCatalog.osIn` reads that from the instructions ("for macOS", "the
Linux version"). DroidDeck's store installs are Windows builds, so for these the page offers no store copy and says
which build to bring. Decomp Buddy's "Mac" plans are read too, which gives CyPort its folder (`cyport-android/game`).

Downloading another build from Steam: see *Downloading the game straight into the port's folder* above. The notes below
were the feasibility study. DroidDeck's own depot downloader keeps only
depots whose `oslist` is empty or has `windows` (`plan.rs` `os_ok`); the depot key, manifest request code and CDN steps
don't depend on the OS. Cyberpunk 2077 (app 1091500) lists `windows,macos`; its macOS depots are 1460472 (about 62 GB)
and 2060314, plus language depots, and Phantom Liberty's 2224089 (14 GB). CyPort checks for version 2.5, which is the
`2_5_old` branch. The work: an OS and branch parameter through `plan_app`, `manifest_code` and `nativePlan`/`nativeStart`;
an export mode that writes to a folder without registering a Steam install; and writing `.app` bundles' symlinks as
copies, since shared storage can't hold symlinks.

## Copying the game files

For each thing the port needs, the page offers (see above for where folders come from):

- **From:** every installed copy found, or a folder the player picks (data copied from a PC, for example). If the game
  is only owned, "Install from <store>" starts the store's own install; the copy is offered once it is installed.
- **To:**
  - *Where the app looks for it:* `/storage/emulated/0/<path>` from the catalog, created if missing.
  - *A new folder* or *a ZIP file* in `Download/DroidDeckPorts/<game>`, for ports with their own file picker.
  - *Choose a folder…*
- When the catalog names one file (`DIABDAT.MPQ`, `Data.rsdk`), only that file is copied, found without case up to four
  folders deep. Otherwise the whole game folder is copied.

**Copy or move:** a copy leaves the installed game as it is. A move takes each file out of the source once its copy is
in place (a rename when both folders are on one volume, so it is instant and the game never takes its size twice),
removes the folders it emptied, and then uninstalls what is left of the store install the way the Library would
(`StoresState.uninstall` for DroidDeck's store installs, whose `.droiddeck-store.json` stays for it; `SteamStore.uninstall`
for the Steam library, which removes the app manifest). A move from a folder the player picked only empties that folder.
A Steam move waits for Steam to be closed, and no move starts while the store is downloading or updating that game. A
stopped move resumes from where it stopped; the files already moved are in the target.

`PortData.copy` skips files already in the target with the same size, so a stopped copy picks up where it was. A ZIP is
written to `.part` and renamed when complete. Copying needs all-files access; the button asks for it.

Android 11 and later let only the owning app write to `Android/data/<package>` and `Android/obb/<package>`. For those
ports the folder choice is disabled unless it is writable, and the page suggests the staging folder instead.

## Installing the app

`PortApk.install` downloads the APK for this device's CPU (Recompa's `variants` and `abis`), checking the catalog's
sha256. A zipped APK is taken out of the zip at Recompa's `entry.path` and checked against `entry.sha256`. Then it
checks:

- the APK's `lib/<abi>/` folders against `Build.SUPPORTED_ABIS`, so a 32-bit-only port fails with a sentence instead of
  Android's `NO_MATCHING_ABIS`; the package is remembered as not for this device;
- the package name and signer against the catalog when it gives them.

It then installs through `PackageInstaller`; Android shows its own prompt. The result comes back to `PortInstallReceiver`,
declared in the manifest and not exported, and the APK's Downloads row stays open ("Waiting for Android to install it…")
until Android answers, so a cancelled prompt is reported as cancelled, never as installed. Failures are shown in words on
the port's page.

## Updates

Nothing here is maintained by DroidDeck: updates come from the catalogs, the way Recompa finds them
(`core/install/PortStatus.kt`, `InstalledRelease.kt`).

- **Which release is installed:** the tag DroidDeck recorded when it installed the APK (`files/ports-apk/<package>`,
  with the APK's `versionCode`, so a record stops counting once the app is replaced from elsewhere). Otherwise the
  release whose sha256 matches the installed APK, from every release of the fork (current, `history`, `variants`, zip
  `entry`, and `former_lines`). Otherwise the release whose tag reads as the app's version name. Hashes are cached by
  path, size and modified time.
- **Whether it may be updated:** the installed signer must be one the fork lists. One of the fork's `former_lines`
  means the author changed keys; the page says to uninstall first. Any other signer is never updated.
- **When:** the tab loads the catalogs when opened, and DroidDeck revalidates them (ETags) on return to the app at most
  every 6 hours, once the tab has been used. Ports with a newer release show a dot on their tile, an *Updates* filter,
  *Update all*, and a dot on the Recomps (or More) rail item. *Update all* installs one at a time; Android may ask to
  confirm each.

## Library

A game's page in the Library shows **Android port** when the saved catalog has a port of it (same matching as above,
with the Steam app ID for Steam games). It opens that port in the Recomps tab. The button reads only the cached
catalogs, so opening a game never starts a download; it appears once the tab has loaded the catalogs.

## Not done yet

- Writing into another app's `Android/data` folder on Android 11 and later (Shizuku or root would allow it).
- Matching by store ID beyond Steam: neither catalog names GOG or Epic IDs.
- Recompa's `intent` delivery and `accepted` sha1 checks (used by ROM ports, none of the PC ones today).
- A notification for updates while DroidDeck is closed (Recompa uses WorkManager twice a day).
- ROM and console dumps: the catalogs list them, but no store sells them.
