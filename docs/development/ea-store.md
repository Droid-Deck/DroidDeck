# EA store

EA games install, update and start without the EA app. The research behind it is in
[ea-ubisoft-stores.md](ea-ubisoft-stores.md).

## Pieces

| Piece | Where | What it does |
|---|---|---|
| Sign-in | `stores/ea/EaAuth.kt`, `EaLogin` in `EaBackend.kt` | `JUNO_PC_CLIENT` OAuth with PKCE in the store login WebView; the code comes back on EA's `qrc:///html/login_successful.html` redirect. Tokens refresh with the refresh token. |
| Library | `EaApi.kt`, `EaLibrary.kt` | Owned games (`getPreloadedOwnedGames`, EA storefront), their offers (`getLegacyCatalogDefs`) and art (`GameImages`, SteamGridDB when EA has no portrait). Editions of one game collapse onto the base offer; trials, DLC and non-downloadable offers are left out. |
| Queries | `app/src/main/resources/ea/graphql/*.gql` | EA's own query texts, byte for byte. The gateway matches persisted queries by SHA-256, so these files must not be reformatted (`-text` in `.gitattributes`). |
| Downloads | Rust `src/ea/` in `libdroiddeckstores.so`, `EaInstaller.kt` | A build is one ZIP on EA's CDN. The engine reads its central directory with ranged reads, keeps files whose size and CRC match, and streams every other entry through inflate into place. `.droiddeck-ea-files` records what it placed, so a resume or update does not re-hash those files; files a new build drops are removed. |
| Updates | `EaUpdates` in `EaBackend.kt` | The game page compares the installed version with the offer's live `gameVersion` (every 30 minutes at most). Update runs the same install, which only fetches changed files. |
| Launch, guest | `droiddeck-store-launch` (`prepare_ea`) | Creates the prefix, reads the machine as Wine reports it (`wmic`, `vol`, `hostname`; cached in `pfx/.droiddeck-ea-hw.json`), writes EA app presence keys and the game's `Install Dir` keys in both registry views, runs the build's Touchup once per installed build, then asks the app for the session and writes any licence files. |
| Launch, Steam copy | `prepare_steam_ea` in `droiddeck-store-launch`, the Proton wrapper | Steam starts its EA titles with `steam2ea://`, which only the EA app handles, and the EA app does not install here. When the prefix has no EA app, the hook reads the game's `__Installer/installerdata.xml` and its offers (`__Installer/LOC/Origin.OFR.*.dat`, or `OFB-EAST<n>.dat` and `DR<n>.dat` for older games, whose offer ids are `OFB-EAST:<n>` and `DR:<n>`), asks the app for the launch path in EA's catalogue (`ea-launcher`) when an older manifest names no launcher (kept in `.droiddeck-ea-launcher.json` next to the prefix for when EA cannot be reached; a kept path starts the game but never decides whether the EA app installer is skipped), runs `prepare_ea` with a `steam` request (the app answers with the launch environment instead of a sidecar file), and writes `droiddeck-ea-steam.bat` in the game's compatdata. The wrapper runs that launcher in place of the link. Writing the EA app presence keys also satisfies the install script, so Steam stops running the EA app installer. Cloud saves work the same way without a sidecar: the hook sends `cloud-down` with the Steam app id and folder before the game and `cloud-up` after it; the app reads the offer's save rules and master title from EA's catalogue and the prefix from Steam's compatdata. The EA app keeps a game without a multiplayer id under `<master>_`, so that key is tried too, and a first upload with no record under any key creates it there. The Steam copy's prefix is the one in its own install library, and its sync state is kept per save folder; on its first sync a local save that differs from the cloud stays as a conflict instead of being replaced. Start without Steam (`droiddeck-proton-run --app`) passes these games the same link on ARM64 tools (not for desktop launches, the `run` verb, or games with anti-cheat files, which the wrapper may hand to x86-64 Proton first), so the same hook starts them; when it cannot get an EA session there, it starts the game bare and the game shows its own EA message, and when even that launcher cannot be written the launch fails with an error. |
| Launch, app | `EaLaunch.kt`, `EaOoa.kt`, `EaLsx.kt` | Answers `ea-prepare`: starts the LSX endpoint on `127.0.0.1:3216`, mints the short-lived opaque token, writes `.droiddeck-ea-env` (read once and deleted by the launcher `.bat`), and for games with a `Core` folder requests an online-activation licence for the machine hash. Another exe inside the game folder, picked in DroidDeck or set as the Steam shortcut's target, still starts through `.droiddeck-launch.bat`, which then runs that exe without the store's arguments. The launcher is rewritten from the pick current at that moment; when it cannot be rewritten, the shortcut runs the picked exe directly. |
| LSX | `EaLsx.kt` | The local endpoint EA's SDK talks to instead of the EA app: challenge, AES session key, config, profile, settings, game info, auth codes for the game's own client ids, licences with Denuvo tokens, entitlements. Friends, presence and the overlay answer empty. A second session of the launch gets auth codes and entitlements once the first has asked for a licence. It keeps them until it disconnects or the launch is replaced or stopped, even if the first disconnects or is replaced, because a game may close its activation connection while its SDK is still in use. |

## Machine hash

The licence names a hash of the machine the game's activation layer computes itself. The hash
version follows the activation library's product version (`Core/activation.dll` or `awc.dll`):
5.x → 4, 4.7.6+ → 3, 4.7.x → 2, 4.x → 1. Versions 2 and 3 also need CPUID leaf 1 ECX, which Wine's
WMI does not expose, so those use `00000000` unless the probe learns it.

## Not done yet

- Cloud saves (`cloudsync.juno.ea.com`).
- Pre-DiP games (no `installerdata.xml`) fall back to the exe picker.
- Javelin anti-cheat games do not run under Proton.
