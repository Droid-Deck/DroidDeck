# Steam APKs: Steam's Android builds as apps

The Steam APKs tab (More → Steam APKs, key `gameport`) lists the Steam games that ship a native Android build, downloads
that build from Steam with the player's own account, patches it so it runs as a Steam game under that account, and
installs it as an app of its own. Its saves follow the account through Steam Cloud.

It follows [GamePort](https://github.com/gameport-project/gameport-app) by moi952, a Quest/Pico app that does the same
for headsets. Both are GPLv3. The engine under the tab is a port of GamePort's `core` modules; the page on top is
DroidDeck's own (`ui/GamePortPage.kt`, the same shape as the Recomps tab), not a copy of GamePort's screens.

## Layout

| Where | What |
|---|---|
| `ui/GamePortPage.kt` | The tab: filters (Library, Installed, Get more), tiles, the game page (readiness card, Play/Update/Uninstall, saves, achievements, extra content). |
| `gameport/GamePortUi.kt` | The page's state: the repositories' flows read into Compose state, and the actions. |
| `gameport/core/**` | What remains of GamePort's `core/model`, `steam`, `sync`, `install`, `device`: the catalog, the account's library, installs, saves, achievements, play time, extra content and expansion files. Package renamed; every file says where it came from. |
| `gameport/patch/**` | Port of `core/patch`: the APK patches, the zip rewriter, signing with a key made on the device. |
| `gameport/hook/*.java` | The plain-Java logic of the in-game hook that the core runs too: the expansion-file naming rule (`ObbRule`) and the save rules. |
| `gameport/GamePortGraph.kt` | The objects Hilt made for GamePort, wired by hand as lazy values. DroidDeck has no dependency-injection framework. |
| `gameport/GamePortStartup.kt` | What GamePort's `Application` started, run only after the tab has been opened once. |
| `gameport/RustFirstGameDownloader.kt` | Game downloads go to DroidDeck's Rust Steam engine. |
| `gameport/core/sync/CloudProvider.kt` | `content://<applicationId>.cloud`, what the patched game's hook calls. |
| `gameport/ClientLoginTokenStore.kt` | Signs JavaSteam in with the login the Steam client in DroidDeck saved. |
| `gameport/sync/GamePortSyncActivity.kt` | The prompt a patched game opens when its saves and Steam Cloud's differ, or another device is playing. |
| `assets/gameport/**` | The binaries the patches add to a game (Steamworks stand-in, hook dex, OpenXR layer and loader). See `docs/third-party/gameport`. |

## How a game gets here

1. **Catalog.** `AndroidCatalogRepository` reads `v1/catalog.json` of `gameport-project/gameport-catalog` (the current prices of the
   device's country from `v1/prices`, which say which games are free to add). 303 apps have an Android build; the *Library* and
   *Get more* filters hide the ones that need a headset, and adult apps are never shown.
2. **Account.** JavaSteam (the library GamePort uses) signs in with the saved login of DroidDeck's Steam client, read by the
   Rust engine (`nativeSavedLogin`) and kept only in memory; GamePort's own sign-in screens are not ported. It lists the library, adds a free app to the account (the same
   call Steam's client makes on *Play*), gives games their session tickets, and reads and writes Steam Cloud, achievements
   and play time. It connects through OkHttp (`OkHttpWebSocketConnection`): JavaSteam's own websocket (Ktor) fails Android's
   TLS check in an app whose network security config has domain entries, which DroidDeck's does.
3. **Download.** `RustFirstGameDownloader` calls the Rust engine's `nativeExport` with `os = android`, which takes only depots
   tagged `oslist=android` (an untagged depot is the Windows build), optionally limited to named depots. Manifest listing and
   single files of a depot (an APK alone, missing expansion files) still go through JavaSteam (`JavaSteamGameDownloader`,
   `DepotFileFetch`); there is no JavaSteam fallback for a whole game.
4. **Patch.** `GamePatcher` applies the flat-device patch set: the Steamworks stand-in and the account's identity, the in-game
   hook and its manifest provider, storage target, minimum SDK, uses-library, app label and version code. The VR patches (Quest and
   Pico manifests, OpenXR layer and loader, OVRPlugin stand-in) are in the same list and apply only on a headset, with GamePort's
   default choices. The result is signed with a key made on first use.
5. **Install.** `PackageInstaller`, with expansion files moved to `Android/obb/<package>`.
6. **Play.** The patched game's hook calls `content://<applicationId>.cloud` (`CloudProvider`): the session ticket, the saves
   to download or upload (with `GamePortSyncActivity` when they conflict or another device plays), the achievements, the time
   played, the extra content and the expansion files. The calls for GamePort features that are not ported (per-game VR settings,
   controller profiles, sharpening, Workshop, problem-report logs) still answer, with values that leave the game alone.
   `app.gameport.MainActivity` and `app.gameport.feature.sync.SyncActivity` are activity aliases in the manifest, the names the
   prebuilt hook opens.

## Tested on the Retroid Pocket Duo

Claimed a free demo (Master Healer Kale) through JavaSteam, downloaded its Android depot with the Rust engine, patched,
installed and launched it: the game ran, and the provider logged *"Steam ticket given to the game (a session ticket,
234 bytes)"*. The Rust engine downloaded 1.7 GB about twice as fast as JavaSteam's downloader, which also met CDN 503s.

## Known limits

- A depot the account has no license for is refused by Steam (`access_denied`), whatever the downloader. SuperTux's free
  license, for one, does not include its Android depot, so it cannot be installed from this account.
- A download that holds two unrelated apps (the Journey of Destiny demo ships two) fails to install; GamePort has the same
  limit, it only picks between builds of one package.
- Some games detect the patch and close (VRChat); GamePort's compatibility data, not shown here, says which.
- Only what the page uses is ported. GamePort's Workshop downloads, controller mapping, per-game performance and display settings,
  launch options, problem reports, compatibility votes, price history, wishlist alerts, self-update and its own sign-in are not;
  a game asking for a Workshop item is told none is available.
- JavaSteam signs in as a second session of the account. The Steam client in DroidDeck must not be running while GamePort
  downloads (the engine refuses, as it does for Recomps).
