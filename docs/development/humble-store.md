# Humble Bundle store

The Humble tab signs in to a Humble Bundle account, lists its DRM-free games in the Library, installs the Windows
build (Proton) or the Linux build (FEX), checks installed games for new files, and shows the Humble Store's
DRM-free games on shelves and in search. The approach follows [Heroic Games Launcher](https://github.com/Heroic-Games-Launcher/HeroicGamesLauncher)'s
Humble Bundle integration (3.0.0-beta.3, GPL-3.0, `src/backend/storeManagers/humble_bundle/`).

## Sign-in

`HumbleLogin` opens `https://auth.humblebundle.com/self-service/login/browser` with a return to
`https://www.humblebundle.com/home/library`. Any `www.humblebundle.com/home…` page counts as signed in (also through
`doUpdateVisitedHistory`, since the library is a single-page app). `finish` reads the WebView cookies for the auth and
www hosts, asks `auth.humblebundle.com/sessions/whoami` (Ory Kratos) for the account's email, and keeps the cookies,
the email and the WebView's User-Agent in the encrypted account file (`HumbleAuth`, `StoreAccounts`). Humble's
`ory_session_*` cookie is a session cookie, so the app sends the stored copy itself rather than relying on the WebView.
Cookies a response sets are folded back into the stored set, but only into the session that sent the request
(`HumbleAuth.generation` changes on every sign-in and sign-out). The account file is written only when the Android
Keystore can seal it; Humble has no plaintext fallback. A `401`/`403`, `not_authenticated` from the link action, or a
`whoami` that answers without a session marks the sign-in expired; no answer at all (offline, a server error) is a failed
sync, not an expired one. A sync or update check started before a sign-out or a new sign-in publishes nothing afterwards, and signing in as
another account drops the old account's download lists and cached library (`HumbleLibrary.forgetAccount`). A sync
asked for while one is running runs again afterwards, so the new account's library is read. A sign-in screen that was
closed or reloaded while `whoami` was pending stores nothing (`StoreLoginActivity.commitIfCurrent`).

## Server actions

The library and the store are a Next.js app. Their data comes from server actions, which are called by POSTing to the
page with a `Next-Action: <id>` header. The ids change with every Humble deploy, so `HumbleApi` finds them by name in
the page's `/_next/static/chunks/*.js` (`createServerReference)("<id>", …, "<name>")`), caches each for 12 hours, and
looks again once when a cached id is refused.

| Action | Page | Arguments | Use |
| --- | --- | --- | --- |
| `filterUserLibrary` | `/home/library` | FormData (`_1_query`, `_1_page`, `_1_limit=500`, …) | the library list |
| `getSignedUrlsForEntitlements` | `/home/library/content/<item>` | `[["<item>"]]` | signed download links |
| `searchProducts` | `/store` | FormData (`_1_query`, `_1_page`, `_1_hitsPerPage`, `_1_filters`, `_1_sort`) | store shelves and search |

Replies are React flight data; the action's return value is row `1:` (`HumbleFlight.payload`). `searchProducts`
needs no sign-in. Its filter `{"refinementList":{"deliveryMethods":["download"],"platforms":["windows","linux"]}}` keeps DRM-free
products for Windows or Linux, and `HumbleStore` drops anything whose `productType` is not `storefront-game-product`; sorts are
`bestselling` (the default, sent as no sort), `newest`, `top-discounts` and `price`.

## Library

`filterUserLibrary` lists entries delivered as a download (`type` `download_drm_free` or `download` in
`deliveryMethods`), which includes ebooks, comics and soundtracks. The list does not say which are games, so each
entry's page is read once: its server-rendered flight data (`self.__next_f.push`) holds `"userLibraryItem":{…}`, whose
`entitlements.downloads[].downloads[]` are the platform variants (`platform`, `key`, `downloadStruct[]` with `name`,
`fileSize`, `md5`, `url.web`). An entry with a Windows, Linux, macOS or Android variant is a game. The pages are read
four at a time, and the result is kept in `files/store-library/humble-details.json`, so a later sync reads only new
entries (a pull-to-refresh also rereads entries older than a week). The status line shows the pages read as a progress bar.

A library card's id is the entry's `contentId`; `extra` carries the page id (`itemId`) and the variants. Covers are
the entry's own image when it has one, and a SteamGridDB poster otherwise.

## Installing

`requestInstall` opens the version picker (`HumbleBuildPicker`) unless the game has exactly one file. It lists every
file of every game variant, Windows first, archives before installers (`HumbleBuilds`). Windows and Linux files
install; macOS and Android files open the entry's page. A game with a single installable file installs at once.

`HumbleInstaller`:

1. Rereads the entry's page, so the file list and MD5s are current.
2. Asks `getSignedUrlsForEntitlements` for a link (`signedUrls[product][variant key][url.web]`). A link is asked for on
   every attempt, since they expire; a `403` asks again.
3. Downloads into the store scratch folder with HTTP range resume, then checks the MD5 Humble lists. A mismatch deletes
   the file and fails the install.
4. Unpacks by content, not by name: zip, 7z, rar and tar archives through `StoreArchiveUnpacker`; an Inno Setup
   installer with the runtime's innoextract (its `app/` folder becomes the game folder); an NSIS installer with the
   runtime's 7-Zip; a Windows Installer package with the runtime's MSI reader (`droiddeck-msi-install`), keeping the
   folder under Program Files that holds the game; a Linux MojoSetup bundle (a script or ELF with a zip appended) by reading the zip's `data/` folder
   in the app (`HumbleSetup.mojo`, after Heroic's `extractMojoSetupBundle`; a symbolic link is kept only when its target is
   relative and stays inside the game folder). Any other `.exe` is kept as the program.
5. Picks the program: `StoreExe.pick` for Windows, `StoreExe.pickLinux` for Linux (an x86 or x86-64 ELF executable,
   not a shared library or helper, and not a link out of the game folder; a name like the title first, then the shallowest, then the largest).

The install record keeps `itemId`, the chosen file (`build`, `variant`, `file`) and its `md5`, and `platform: linux`
for a Linux build. Updates and reinstalls go through the same staging folder as itch.io and Game Jolt, so a failed
update leaves the installed copy alone.

## Linux builds

A Linux install is an ordinary added game with `platform: linux` in its record. `AddedGames` marks it (`Game.linux`,
`"linux": true` in the listing), and only those games get the Linux compatibility tool: `SteamLiveShortcuts` passes
`droiddeck-fex` (`droiddeck-direct` in the x86-64 client) to `AddShortcut`'s tool, and at session start
`droiddeck-steam-shortcuts` passes their appids to `register_default(linux=…)`. Every other shortcut keeps Proton. A
Linux game is not started through Proton when Steam is off (`NoSteamLaunch`), and the Windows component setup after an
install is skipped. The live compat reconciler (`droiddeck-steam-compat`) reads the same listing (`DD_ADDED_GAMES`,
`steam-compatibility.linux_shortcuts`), so it does not move those shortcuts back to Proton while Steam runs. Both keep the
apps they put on the Linux tool in the compat state (`"linux"`): when an install switches to its Windows build, the
shortcut returns to the default Proton, while a Linux tool the user picked for another app is left alone. A shortcut the
running client refuses keeps its record until the client answers for it again. This is the design of [@FX192](https://github.com/FX192)'s itch.io Linux PR
([#1589](https://github.com/Droid-Deck/DroidDeck/pull/1589)), applied to any store.

## Updates

`HumbleUpdates` rereads the page of each installed game (at most every six hours, from the Library's Humble tab, and on
the game page's check button) and offers an update when the matching file (same variant and file name, else the
platform's preferred file) has a different MD5 from the installed one. **Choose a version** on the game page reopens the
picker to switch files or platforms.

## Store

`HumbleStore` fills the shelves from `searchProducts`: What's new (`newest`), Deals (`top-discounts`, on sale only),
Free (`price`, price zero) and Trending (`bestselling`), cached for three hours by `StoreFront`. Search combines owned
games whose titles match and store results. A store card the account owns becomes its library entry (title match);
others open their store page to buy.
