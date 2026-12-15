# Battle.net store

Blizzard games sign in, install, update and start without the Battle.net app. The Windows app in its own
Proton prefix (`compatdata/2596113170`, `droiddeck-battlenet`) stays as an optional fallback: buying
games, and anything the native path cannot do yet. Without the store engine (`libdroiddeckstores.so`)
the store falls back to it entirely.

## Pieces

| Piece | Where | What it does |
|---|---|---|
| Sign-in | `BattleNetAuth.kt`, `BattleNetLogin.kt` | Two sessions in the store login WebView. First the account pages (`account.battle.net/oauth2/authorization/account-settings`), which the library reads; once they show the account (a Google sign-in lands on the bare `account.battle.net/` and moves on inside the page), the ticket login (`https://<region>.battle.net/login/en/?externalChallenge=login&app=WoW`). That ends on `http://localhost:0/?ST=<REGION>-<32 hex>-<account id>`, the ticket a Blizzard game takes from the Battle.net app. |
| Tickets | `BattleNetTicketLogin.kt`, game page "Sign in to <title>" | A game accepts only a ticket issued for its own code, and Blizzard issues one only when a login for that code is submitted: with a live session the ticket page redirects to the account overview instead, so tickets cannot be fetched silently. When Blizzard answers a game's login with the account overview anyway, the game's own cookies are cleared and the login opened once more; if the overview comes back again the sign-in reports that it could not be verified. A native install offers its sign-in from its page even when no account is signed in. Each game is signed in once from its page; tickets are kept per code, and a game without its own starts with the newest. Some codes get the login with Google (WoW, WTCG on `identity.battle.net`), others the password-only page (S1). |
| Catalog | `runtime/BattleNet.kt` `TITLES` | The installable titles: install uid, launch code, product code, flavor folder. |
| Library | `BattleNetLibrary.kt` | The account's game list from the account pages, with the web cookies, matched to the titles by name. Installed games are always listed. |
| Downloads | Rust `src/battlenet/` in `libdroiddeckstores.so`, `BattleNetDownload.kt` | TACT from Blizzard's CDN into the folder layout the Battle.net Agent writes (below). |
| Updates | `BattleNetInstall.check` | Compares `.build.info`'s build key with the version service. Update reruns the install: storage files already present are skipped, loose files are compared by MD5. |
| Launch, app | `BattleNetLaunch.kt`, `WineDpapi.kt` | Answers `battlenet-launch` with the launch options as `[name, "sz" \| "hex", value]`, the protected ones protected the way Wine's DPAPI protects them for the prefix's Windows user. |
| Launch, guest | `droiddeck-store-launch` (`prepare_battlenet`) | Writes them under `HKCU\Software\Blizzard Entertainment\Battle.net\Launch Options\<code>` in the game's own prefix, before the game starts, after checking every name, type and value, in one replacement of `user.reg` (a failed write leaves it as it was) under a lock per prefix, so a second launch of the same prefix waits. When the app answers that there is no sign-in (`signed-out`, `no-ticket`), the launch-options keys are removed, so the last account's token does not stay in the prefix. |

## Install layout

```
<Games>/Battle.net/<title>/
    .build.info                 Branch|Active|Build Key|CDN Key|…|Tags|…|Version|KeyRing|Product
    .droiddeck-store.json       the sidecar (exe, args, workdir, region, locale, product)
    <data dir>/data/            local CASC storage: data.### archives, 16 XXYYYYYYYY.idx
    <data dir>/config/xx/yy/    the build and CDN configs
    <data dir>/indices/         the CDN archive indexes
    <flavor>/…                  loose files from the install manifest (WoW: _retail_, _classic_era_, …)
    <flavor>/.flavor.info
```

A run: version and CDN tables → product configuration (exe, launch arguments, SSO argument, data
folder, flavor folder, Windows tags) → build and CDN configs → install manifest (loose files for the
tag string) → encoding table (loose files' and root's encoded keys) → download manifest (every
encoded file for the tag string) → CDN archive indexes (kept in `indices/`) → ranged downloads,
neighbours merged up to 16 MiB, every blob checked against its encoded key (BLTE header MD5 and
chunk MD5s) → appended to local storage → loose files decoded and checked against their content
key → index files → `.build.info`.

The tag string is the Agent's: `<platform tags> <64-bit tags> <extra/noigr tags> <REGION>? <locale>
speech?:<same> <locale> text?`. Option tags (type bit 0x4000, e.g. HighRes) opt files in only when
named. Hearthstone and the classic games are `containerless`: loose files only, no storage.

### Local storage

Written as Waypoint (0BSD) describes Agent-written storage, and checked against cascette-py's
parser:

- `data.###`: at most 1 GiB; each starts with 16 segment headers (one per bucket, key derived from
  the storage's base key and the archive number); each blob is a 30-byte header (the reversed key:
  all 16 bytes for build-config files, 9 and zeros otherwise; size with the header; flags; lookup3
  of the first 22 bytes seeded `0x3D6BE971`; a checksum tied to the position) then the blob as the
  CDN serves it. Encrypted content stays encrypted; the game decrypts it.
- `XXYYYYYYYY.idx` (v7): bucket = XOR of the key's 9 bytes, nibbles folded; sorted 18-byte entries
  (9-byte key, 5-byte big-endian archive<<30|offset, 4-byte size), hashlittle2 over the entries,
  then room for the game's update section (from the next 4 KiB boundary, 0x7800 bytes, rounded to
  64 KiB). An update writes every bucket as its next version and then removes the old ones.
- `.droiddeck-journal`: the base key and one record per blob written, so an interrupted install
  resumes where it stopped (the archive is trimmed to the last record). Removed when the index
  files are written.
- `shmem` is not written; the game rebuilds it.

A folder the Agent already installed into (same name under the Battle.net store folder) is adopted:
the engine appends to its storage, and from then on the sidecar's launch is used.
Adoption is per game: the sidecar's id must name the game the Agent lists, so a retail record does not hide
Classic. An adopted folder may lie outside the store folders (the Agent's own location), so the
sidecars of the games the Agent lists are read directly. A root that holds more than one product (WoW's
`.build.info` lists several) is never installed into or updated by the engine; removing it forgets the game's
record and leaves the files to the Agent's product-aware uninstall.

## Launch

`-uid` is the install uid (`prometheus`, `fenris`, `osi`, `hs_beta`, `heroes`, `diablo3`, `wowf`).
Arguments follow the product configuration: its SSO argument first (`-sso=1`,
`OnlineService.SSO=true`), WoW's `-launcherlogin`, the binary's arguments, then `-uid <uid>`. The
working directory is the flavor folder, else the game folder. StarCraft starts its 32-bit
`x86/StarCraft.exe`: the 64-bit one's `ClientSdk.dll` fails to initialize under Proton.

### Launch options

The full set the Battle.net app writes, because a game's sign-in code reads every one and a missing
one can crash it (Hearthstone's SDK takes `Registry.GetValue`'s `null` for a missing key as a value):

| Value | Type | Content |
|---|---|---|
| `ACCOUNT` | protected | the account's email |
| `ACCOUNT_STATE` | protected | JSON: `account_country` (ISO 3166 alpha-3), `account_id`, an empty `game_account`, `timestamp` |
| `ACCOUNT_TS` | string | the same timestamp, Unix seconds |
| `CONNECTION_STRING`, `GAME_ACCOUNT` | string | empty |
| `LAUNCH_64BIT` | string | `false` |
| `LOCALE`, `LOCALE_AUDIO` | string | `enUS`, … |
| `REGION` | string | `US`, `EU`, `KR`, `CN` |
| `WEB_TOKEN` | protected, binary | the ticket |

The Battle.net app's own key (`BNA`) gets `REGION`: with an empty `CONNECTION_STRING`, Hearthstone
looks for `CONNECTION_STRING_<region>` there. The email and country come from the account pages.

### Wine DPAPI

The game reads the protected values with `CryptUnprotectData` and Blizzard's 16-byte entropy
(`c8 76 f4 ae 4c 95 2e fe f2 fa 0f 54 19 c0 9c 43`). Wine's implementation (`crypt32/protectdata.c`)
derives a 3DES key from SHA-1(user name with its NUL, `I'm hunting wabbits`, the blob's 16-byte
salt, the entropy), expanded with CryptDeriveKey's ipad/opad rule; CBC, zero IV, PKCS#5; the
fingerprint is SHA-1 of the plaintext. `WineDpapi` writes that blob in Kotlin, so no Windows helper
ships. The user is the prefix's (`steamuser` under Proton), which the guest reports.

## Safety rules

- An update uses the installed branch's own version row and `.build.info` product rows: a root whose
  table names no product, or any row without one, is shared and stays with the Agent.
- A `.index` is accepted only when it is a whole number of blocks and the entries in its blocks equal
  the footer's count; metadata goes to HTTPS mirrors when the CDN lists any, hashes always checked.
- Index entries past where an archive now ends are dropped when storage reopens and when indexes are
  written. Archives with no index and no journal are never removed.
- Publishing a build (indexes, `.build.info`) first checks for a cancel and marks an update as one.
- A launch whose old launch-options cannot be replaced or cleared does not start.
- The engine owns a folder only through a finished or updating record; an unfinished one it began is
  cleaned up on cancel, a build with no record of the engine's is the Agent's.

## Sources

- Waypoint (0BSD): https://github.com/wowlocal/waypoint-launcher (`TACT/CASCStorage.swift`,
  `TACT/CASCInstaller.swift`, `TACT/Formats.swift`, `tools/windows-launch-options`).
- cascette-py (MIT/Apache-2.0): https://github.com/wowemulation-dev/cascette-py
  (`core/local_storage.py`), used to check written storage.
- BnetTokenator, wowlaunch: the launch-options registry values and the DPAPI entropy.
- Wine: `dlls/crypt32/protectdata.c`, `dlls/rsaenh/rsaenh.c` (`RSAENH_CPDeriveKey`).
