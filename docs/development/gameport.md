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
| `gameport/core/**` | Port of GamePort's `core/model`, `steam`, `sync`, `install`, `settings`, `device`. Package renamed; every file says where it came from. |
| `gameport/patch/**` | Port of `core/patch`: the APK patches, the zip rewriter, signing with a key made on the device. |
| `gameport/hook/*.java` | The plain-Java logic of the in-game hook (`ObbRule`, `SaveSync`, …) that the core uses. |
| `gameport/GamePortGraph.kt` | The objects Hilt made for GamePort, wired by hand. DroidDeck has no dependency-injection framework. |
| `gameport/GamePortStartup.kt` | What GamePort's `Application` started, run only after the tab has been opened once. |
| `gameport/RustFirstGameDownloader.kt` | Game downloads go to DroidDeck's Rust Steam engine. |
| `gameport/ClientLoginTokenStore.kt` | Signs JavaSteam in with the login the Steam client in DroidDeck saved. |
| `gameport/sync/GamePortSyncActivity.kt` | The prompt a patched game opens when its saves and Steam Cloud's differ, or another device is playing. |
| `assets/gameport/**` | The binaries the patches add to a game (Steamworks stand-in, hook dex, OpenXR layer and loader). See `docs/third-party/gameport`. |

## How a game gets here

1. **Catalog.** `AndroidCatalogRepository` reads `v1/catalog.json` of `gameport-project/gameport-catalog` (prices from
   `v1/prices`). 303 apps have an Android build; the *Library* and *Get more* filters hide the ones that need a headset.
2. **Account.** JavaSteam (the library GamePort uses) signs in with the saved login of DroidDeck's Steam client, read by the
   Rust engine (`nativeSavedLogin`) and kept only in memory. It lists the library, adds a free app to the account (the same
   call Steam's client makes on *Play*), gives games their session tickets, and reads and writes Steam Cloud, achievements
   and play time. It connects through OkHttp (`OkHttpWebSocketConnection`): JavaSteam's own websocket (Ktor) fails Android's
   TLS check in an app whose network security config has domain entries, which DroidDeck's does.
3. **Download.** `RustFirstGameDownloader` calls the Rust engine's `nativeExport` with `os = android`, which takes only depots
   tagged `oslist=android` (an untagged depot is the Windows build), optionally limited to named depots. Manifest listing,
   single files of a depot and Workshop items still use JavaSteam's downloader, which is also the fallback when the engine's
   planner finds no depot.
4. **Patch.** `GamePatcher` applies the flat-device patch set: the Steamworks stand-in and the account's identity, the in-game
   hook and its manifest provider, storage target, minimum SDK, uses-library, app label and version code. VR-only patches exist
   (`PatchPlan.forDevice`) and run only for a headset. The result is signed with a key made on first use.
5. **Install.** `PackageInstaller`, with expansion files moved to `Android/obb/<package>`.
6. **Play.** The patched game's hook calls `content://<applicationId>.cloud` (`CloudProvider`): the session ticket, the saves
   to download or upload, the achievements, the time played, DLC and Workshop requests. `app.gameport.MainActivity` and
   `app.gameport.feature.sync.SyncActivity` are activity aliases in the manifest, the names the prebuilt hook opens.

## Tested on the Retroid Pocket Duo

Claimed a free demo (Master Healer Kale) through JavaSteam, downloaded its Android depot with the Rust engine, patched,
installed and launched it: the game ran, and the provider logged *"Steam ticket given to the game (a session ticket,
234 bytes)"*. The Rust engine downloaded 1.7 GB about twice as fast as JavaSteam's downloader, which also met CDN 503s.

## Known limits

- A depot the account has no license for is refused by Steam (`access_denied`), whatever the downloader. SuperTux's free
  license, for one, does not include its Android depot, so it cannot be installed from this account.
- A download that holds two unrelated apps (the Journey of Destiny demo ships two) fails to install; GamePort has the same
  limit, it only picks between builds of one package.
- Some games detect the patch and close (VRChat); GamePort's compatibility data says which.
- The page has no screens yet for GamePort's Workshop browser, controller mapping, per-game performance settings, problem
  reports, compatibility table or price history. Their repositories are ported and the hook uses them; the headset-only ones
  (performance, OpenXR controls) would show nothing on a handheld.
- JavaSteam signs in as a second session of the account. The Steam client in DroidDeck must not be running while GamePort
  downloads (the engine refuses, as it does for Recomps).
