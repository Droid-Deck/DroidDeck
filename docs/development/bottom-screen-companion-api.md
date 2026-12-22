# Bottom screen: companion API for PC games

Part of the [bottom screen research](bottom-screen.md). Researched 2026-11-26 against `main` at `d788afc12`. Stardew Valley, Skyrim and Fallout 4 are served by [companion packages](#companion-packages) in the catalog; see the status in the overview.

Let games and mods running in the Linux and Proton session drive pages on DroidDeck's bottom screen: live state (health, money, map position, inventory, quests) and touch commands back into the game.

## Use cases

- **RPGs**: a Pip-Boy for Fallout 4, inventory and quests for Skyrim and Fallout: New Vegas, equipment swaps by touch.
- **Sims and management**: Stardew Valley's day, bag, bundles and calendar; RimWorld colonists and alerts; Project Zomboid's status.
- **Open world**: GTA's radio, weapons, wanted level and GPS-to-blip.
- **Racing and flight**: the telemetry dashboards DroidDeck already has.
- **Speedrunning**: LiveSplit splits for any game with an auto-splitter.

## Companions people already use

Several Thor companions already run against PC games in Wine, and two document DroidDeck as a supported launcher. Each is a separate Android app paired with a game-side mod that serves state on loopback.

| Companion | Game-side piece | Transport |
| --- | --- | --- |
| [Thor Pip-Boy](https://github.com/harmssi/thor-pipboy) (Fallout 4, **targets DroidDeck**) | F4SE plugin | WebSocket on `127.0.0.1:8767`, protocol copied from SkyrimWebSocket; commands `toggle`, `equip`, `use`, `radio`; raw access to the game's Pip-Boy data |
| [Grand Theft Companion](https://github.com/BrianJr03/GrandTheftCompanion) (GTA IV and V, **documents DroidDeck setup**) | `.asi` via Ultimate ASI Loader (IV) or ScriptHookV (V); needs `WINEDLLOVERRIDES=dinput8=n,b` in Steam launch options | JSON on `127.0.0.1:47801` at 20 Hz with a hello frame; radio, weapon, GPS and cheat commands. Its map page is a crop of the minimap |
| [AYN Thor dual-screen mods](https://github.com/JoeCorrell/AYN-Thor-Dualscreen-Mods) (Stardew Valley, for WEMU) | SMAPI mod | Hand-written RFC 6455 WebSocket on `127.0.0.1:7786` (".NET's WebSocket server wraps Windows components Wine does not implement"). No auth. Replays the latest message of each kind on connect, computes nothing without a client, hides the game HUD while one is attached. Sprites sent once as base64 PNG with nine-patch insets. Commands: `select_slot`, `move_item`, `eat_slot`, `sort_bag`, `shift_toolbar`, `craft_recipe` and others. Optional UDP beacon on 7787. The [Barry client](https://github.com/project-barry/stardew-dual-screen/blob/main/docs/protocol.md) documents the schema and ships a mock server |
| [SkyrimWebSocket](https://github.com/andreyvelsk/SkyrimWebSocket) + SkyrimWebMonitor | SKSE plugin | WebSocket on `127.0.0.1:8765`. Client-driven `subscribe` with frequency, send-on-change and aliased fields; `query`, `heartbeat`, `command` → `commandResult` ([protocol](https://github.com/andreyvelsk/SkyrimWebSocket/blob/main/PROTOCOL.md)). Client is a web app |
| [SkyrimSE-DualScreen](https://github.com/Plus-Cloud/SkyrimSE-DualScreen) | `SkyrimAYN.dll` | A 384 KiB memory-mapped file with a seqlock header ([layout](https://github.com/Plus-Cloud/SkyrimSE-DualScreen/blob/main/native/shared-memory.md)). Only works with its own bundled Wine |
| FNVDS (Fallout: New Vegas) | xNVSE plugin | TCP on `127.0.0.1:47888` |
| FFXII Companion | LUA Script Loader script reading memory, gated on the game build | JSON files in shared storage; commands as request files |
| [ZomboidDS](https://github.com/Space001000/ZomboidDS) (Project Zomboid on a Java port) | Lua and Java mod | WebSocket `ws://127.0.0.1:7786/ws` (**the same port as the Stardew mod**), envelope `{v,type,seq,data}`, hello first, full-state topics replayed on connect, `command_result`, `capabilities[]`, icons over HTTP ([protocol](https://github.com/Space001000/ZomboidDS/blob/main/protocol/PROTOCOL.md)) |

Lessons:

- Every project invents its own port and schema; two already collide on 7786.
- Each needs its own Android app on the bottom screen. Thor Pip-Boy warns that bringing it to the front "lowers DroidDeck's priority and could get the game killed" while Fallout 4 is loading. Pages drawn inside DroidDeck's own bottom-screen Presentation avoid that.
- The good protocols share a shape: hello with capabilities, complete state per topic replayed on connect, commands with ids and results, assets sent once and cached.
- Mods should do no work while nobody is watching (the Stardew mod and SkyrimWebSocket both do this).

## Game-side APIs a companion could consume

| Source | Protocol | Works in Proton on ARM? |
| --- | --- | --- |
| SKSE, F4SE, xNVSE plugins | Any socket from a Windows DLL | Yes, proven by the companions above |
| ScriptHookV / ASI plugins | Any socket | Yes, proven |
| [RIMAPI](https://github.com/IlyaChichkov/RIMAPI) (RimWorld) | REST and SSE on `localhost:8765`, 120+ endpoints, extensible by other mods | Likely (Unity, Mono) |
| [Hollow Knight tracker](https://github.com/kingkiller39/HollowKnightRandomizerTracker2.8) | WebSocket on `localhost:11420` | Likely |
| [Ficsit Remote Monitoring](https://docs.ficsit.app/ficsitremotemonitoring/latest/webserver.html) (Satisfactory) | HTTP and WebSocket on 8080 | The game is heavy for ARM |
| [Valheim WebMap](https://github.com/kylepaulsen/ValheimWebMap) | BepInEx, HTTP and WebSocket on 3000 | Server-side mod |
| Cyberpunk 2077 | CET plus RedSocket, used by [Crowd Control](https://crowdcontrol.live/guides/cyberpunk2077/) | Unknown; heavy |
| Fallout 4 Pip-Boy app protocol | UDP 28000 discovery, binary stream on TCP 27000 ([reverse-engineered](https://github.com/luckydonald/JavaPipBoyServer/blob/master/PROTOCOL.md)) | Broken in the current game build per Thor Pip-Boy |
| CS2 / Dota 2 Game State Integration | The game POSTs JSON to a URI declared in a cfg file | Protocol is a good model; the games are unrealistic on ARM |
| ETS2 / ATS telemetry SDK | Shared memory; needs an in-Wine relay such as [Funbit's server](https://github.com/Funbit/ets2-telemetry-server) | With a relay |
| [LiveSplit server](https://github.com/LiveSplit/LiveSplit.Server) | Text commands on TCP 16834 | Yes |
| Discord Rich Presence | Named pipe `\\.\pipe\discord-ipc-0` with JSON frames | A Wine-side pipe sink would give presence data for any game that integrates Discord |
| Racing UDP, War Thunder, Elite Dangerous | Already consumed by DroidDeck (below) | Yes |

Generic memory readers that publish JSON are another model: [tosu](https://github.com/KotRikD/tosu) serves osu! state on a WebSocket, and LiveSplit's ASL and [WASM auto-splitters](https://github.com/alexknauth/hollowknight-autosplit-wasm) are per-game pointer descriptions that a Rust runtime (livesplit-core) evaluates.

## What DroidDeck already has

Paths are under [`app/src/main/java/com/droiddeck/launcher/`](../../app/src/main/java/com/droiddeck/launcher/).

- **Shared loopback.** proot creates no network namespace and the bwrap shim ignores `--unshare-net`, so the guest's `127.0.0.1` is the app's `127.0.0.1` ([`core/NetworkReport.kt`](../../app/src/main/java/com/droiddeck/launcher/core/NetworkReport.kt), `tools/linuxfs/overlay/usr/local/bin/droiddeck-bwrap`). A Windows game in Proton can connect to a socket the app opens, and the app can connect to a socket a mod opens.
- **Telemetry template.** [`session/GameTelemetry.kt`](../../app/src/main/java/com/droiddeck/launcher/session/GameTelemetry.kt) parses Codemasters (UDP 20777), Forza (5300) and OutGauge (4444) packets, War Thunder's `http://127.0.0.1:8111/state` and Elite Dangerous's `Status.json` read straight from the Proton prefix. [`ui/BottomTelemetryPage.kt`](../../app/src/main/java/com/droiddeck/launcher/ui/BottomTelemetryPage.kt) runs one listener per source, marks data stale after 3 s, reports busy ports and unknown formats, and draws dashboards. [`session/TelemetryOutput.kt`](../../app/src/main/java/com/droiddeck/launcher/session/TelemetryOutput.kt) edits a game's config in its prefix (with a backup) to turn telemetry on. This is the first version of the companion API: built-in adapters for known games.
- **Agent channel.** `droiddeck-agent` in the guest and [`agent/AgentGuest.kt`](../../app/src/main/java/com/droiddeck/launcher/agent/AgentGuest.kt) talk through request and response files in a shared directory, plus watched state files (`focus.json` and others). `steamEval` reaches Steam's UI over the DevTools port.
- **Installing mods.** [`session/WinComponents.kt`](../../app/src/main/java/com/droiddeck/launcher/session/WinComponents.kt) installs per-game components from the [DroidDeck-Components](https://github.com/Droid-Deck/DroidDeck-Components) catalog: download, extract, copy DLLs and files, DLL overrides, registration. That covers the DLL side of SKSE, F4SE, ScriptHookV, ASI Loader and BepInEx. It stages files only under `system32` or `syswow64`, so mods that live in the game's own folder (Thor Pip-Boy's F4SE plugin and F4SE itself) need a game-directory install step, and F4SE also needs the launch option that starts `f4se_loader.exe`. Per-game environment overrides ([`session/GameEnvironmentStore.kt`](../../app/src/main/java/com/droiddeck/launcher/session/GameEnvironmentStore.kt)) reach the game through the `steam-compatibility` wrapper, including `WINEDLLOVERRIDES`. There is no SMAPI or BepInEx installer yet.
- **A second guest on the bottom screen.** The bottom KDE desktop is a second compositor in its own process with its own `/run/droiddeck`, so the main guest cannot see its Wayland socket. A debug-gated run queue in [`droiddeck-desktop`](../../tools/linuxfs/desktop/droiddeck-desktop) runs scripts there with `WAYLAND_DISPLAY=wayland-1 DISPLAY=:1`, which is a seed for a "run on bottom" command.

## Proposed design

### Phase 1: adapters for existing companions

DroidDeck connects as a client to the servers mods already open and draws their pages natively in the bottom-screen Presentation:

- Stardew (port 7786, WEMU protocol), Skyrim and Fallout 4 (SkyrimWebSocket protocol on 8765 and Thor Pip-Boy on 8767), GTA (47801), RIMAPI, the Hollow Knight tracker, LiveSplit.
- Probe only the ports known for the focused app id, so a busy port never confuses two games.
- Offer the mod itself through the components catalog, so setup is one toggle in the game's settings. This needs two installer additions first: copying into the game's directory, and setting the game's launch option to the script extender's loader.

This gives working showcases without writing any mods, and a reason to define the shared state model first.

Status: the first adapters were written in Kotlin and have been replaced by [companion packages](#companion-packages): Stardew Dual Screen (port 7786), Skyrim Dual Screen (8765) and Thor Pip-Boy (8767) are web pages in the catalog, which install the mod from its own release and swap the launch to the mod's loader.

### Phase 2: DroidDeck's own protocol

For new mods, DroidDeck is the server and mods are clients:

- **Transport.** WebSocket at `ws://127.0.0.1:<port>/companion/v1`, and newline-delimited JSON over raw TCP on the same port (detected from the first bytes). Clients are trivial under Wine; servers inside Wine are not (the Stardew mod had to hand-write one). Several mods or games can attach at once.
- **Discovery.** DroidDeck sets `DROIDDECK_COMPANION_URL`, `DROIDDECK_COMPANION_TOKEN` (random per launch) and `DROIDDECK_APPID` in the game's environment through the existing game-environment path, and writes the same values to a known file in the prefix for processes that lose the environment.
- **Security.** Any Android app can reach loopback, so the token is required in `hello` within about 2 s or the connection closes. No remote bind. Commands that change the game need a per-mod user toggle. Limits on frame and asset sizes.
- **Envelope.** `{"v":1,"type":…,"seq":n,…}`.

| Direction | Message | Purpose |
| --- | --- | --- |
| game → DroidDeck | `hello{token, game{appid, build}, mod{id, version}, capabilities[]}` | Identify and authenticate |
| | `declare{states{key: {type, unit, min, max}}}` | Describe the state keys the mod publishes |
| | `state{topic, data}` | Complete value of a topic, never a diff; DroidDeck keeps the latest and replays it when a page opens |
| | `asset{id: sha256, mime, nine_patch, filter}` + binary frame | Art sent once and cached across sessions by content hash |
| | `event{toast \| haptic \| sound}` | Notifications |
| | `result{id, ok, error}` | Command outcome |
| DroidDeck → game | `welcome{session, screen{w, h}}` | Accept the connection |
| | `visibility{visible, topics[], hz}` | Tell the mod what is on screen so it computes nothing else |
| | `command{id, name, args}` | Touch actions |
| | `input{button}` | Pass L/R or similar when a page claims them |
| | `ping` | Liveness |

A small C header and a C# client file would let SKSE, F4SE, ASI and BepInEx/SMAPI authors adopt it in an afternoon.

### Phase 3: pages

Prototyped 2026-12-11 as companion packages, described [below](#companion-packages). The rest of this section is the earlier plan.

- **Declarative pages** in a `.ddpage` zip (`manifest.json` plus assets), modelled on Eden Duo's [package format](https://github.com/igawa6/eden-duo-companions/blob/main/docs/PACKAGE_FORMAT.md) but drawn with DroidDeck's own components:
  - `pages[]` of widgets (`label`, `value`, `bar`, `grid`, `list`, `image`, `map`, `button`) bound to state keys, with `repeat` over arrays;
  - actions `command`, `page` and `input` on tap, hold and swipe;
  - a settings page backed by the mod's options;
  - host values (`@device.*`, `@perf.*`) so pages can mix game and device data.
- **Normalized core keys**, the lesson from SimHub, whose dashboards work across many games because readers map them onto one property tree: `player.health`, `player.money`, `location.name`, `map.{x,y,heading}`, `inventory[]`, `quests[]`, `game.time`. A generic RPG page then works for any mod that provides them.
- **WebView escape hatch** for richer pages, in the style of EmuLnk's [theme API](https://github.com/EmuLnk/emulnk-repo/wiki/Theme-API): `window.droiddeck.onState` and `.send`. This also hosts existing web clients like SkyrimWebMonitor unchanged.
- Pages ship inside the mod, or from a catalog repository like the components catalog.

### Phase 4: run on bottom

A `droiddeck-run-bottom -- <cmd>` command, like Armada's `armada-run-bottom`, that opens a guest program on the bottom screen with touch. Kanto Gear's separate-window mode and second-monitor mods would then work as they are. Unity games could render to `Display.displays[1]` (the Silksong Android approach) if the bottom panel is exposed as a second output to the guest. Builds on the bottom desktop's run queue, or on binding its runtime directory into the main guest.

### Phase 5: memory profiles (only if demand)

Per-game JSON pointer profiles, gated on the Steam build id, evaluated on the Android side against the game process, in the style of Eden Duo or LiveSplit's auto-splitters. Strict version gating with a "needs build X" page, as Eden Duo does. Highest maintenance cost; only for popular games without mod support.

## Companion packages

A companion package is a zip (`.ddcompanion`) that runs inside DroidDeck: a web page drawn in the bottom-screen Companion panel, plus the game-side files and launch changes its mod needs. Players never edit Steam launch options or install a separate app. The model follows what made GBA Duo's packs the ones other people actually write: web skills, a browser preview with sample data, and a catalog entry that points at the author's own release.

How other dual-screen projects package companions, researched 2026-12-11:

| | Eden Duo (Switch) | GBA Duo | EmuLnk | DroidDeck |
| --- | --- | --- | --- | --- |
| Runs in the host app | Yes | Yes | No (own app) | Yes |
| Page | JSON widgets at fixed positions | Layout tree + CSS | HTML/JS WebView | HTML/JS WebView |
| Logic | JSON expressions, native `.so` | Sandboxed Lua | JavaScript | JavaScript |
| Game data | Memory, per build | Memory from Lua | Memory via patched emulators | A mod in the game, over loopback |
| Sharing | One repo's releases, file import | `companions.json` index, file import | Repo zip, gallery | `companions.json` index in the panel, file import |

### Layout

```
isaac-duo.ddcompanion
  companion.json
  page/       index.html, scripts, styles, assets
  game/       files copied into the game's folder
```

A zip whose only top folder holds `companion.json` (a GitHub source archive) is accepted as well.

### `companion.json`

```json
{
  "format": 1, "id": "isaac-duo", "name": "Isaac Duo", "version": "0.1.0", "author": "…",
  "games": [{ "steam": 250900 }],
  "page": "page/index.html",
  "link": { "listen": "tcp://127.0.0.1:19832", "framing": "lines" },
  "install": {
    "files": [{ "from": "game/mods/isaacduo", "to": "mods/isaacduo" }],
    "downloads": [{ "url": "https://…/REPENTOGONLauncher.zip", "sha256": "…", "to": "REPENTOGONLauncher", "unzip": true,
                    "ifMissing": "REPENTOGONLauncher/REPENTOGONLauncher.exe" }],
    "exe": { "replace": "isaac-ng.exe", "with": "REPENTOGONLauncher/REPENTOGONLauncher.exe" },
    "args": ["--luadebug", "--stealth-mode"],
    "env": {}
  },
  "permissions": ["commands", "game-files:read"]
}
```

- `link` names how DroidDeck reaches the mod, so mods that already exist work unchanged: `listen` (DroidDeck is the server, as isaacDuo's Lua mod expects) or `connect` (the mod is the server, as the Stardew and Skyrim mods are), over `tcp://` with one message per line or `ws://` (connect only for now). Only `127.0.0.1` and ports from 1024 are accepted.
- `install.files` copy from the package's `game/` folder into the game's install folder. `downloads` are fetched over https and pinned by `sha256`, so packages need not redistribute third-party tools. Every written file is recorded before it is written and a game file it replaces is kept aside, so turning the package off deletes what it wrote and restores those files, even after DroidDeck was killed halfway through. If the game's storage is missing (an SD card taken out), turning it off fails and keeps the record until the storage is back.
- A download with `"unzip": true` and no `to` is extracted into the game folder itself. `from` picks one folder inside the zip (its contents land in `to`), or one zip inside the zip, which is extracted whole: SMAPI's release keeps its files in `SMAPI 4.5.2 installer/internal/windows/install.dat`. `ifMissing` skips the download when that file is already there.
- `install.copies` copy a file that is already in the game folder, after the files and downloads: `{ "from": "Stardew Valley.deps.json", "to": "StardewModdingAPI.deps.json", "ifMissing": "StardewModdingAPI.deps.json" }`, as SMAPI's installer does. The copy is recorded and removed like any other written file.
- `exe`, `args` and `env` are written to `/root/.config/droiddeck/companions.json` in the guest, which `droiddeck-game-env` applies at launch: the exe is swapped only when the replacement exists inside the game folder, the arguments go after the game's own, and environment values are defaults that the game's explicit settings override. The player's Steam launch options are not touched.
- `permissions`: `commands` lets the page send messages to the mod; `game-files:read` lets it read the game's folder (art, fonts, data) without Android's all-files access.
- `link.token`: DroidDeck keeps a random secret per package and gives the game `DROIDDECK_COMPANION_TOKEN` and `DROIDDECK_COMPANION_PORT` in its environment, and replaces `{token}` in `install.args` with it. On a listening link the mod's first line must be the secret within 3 seconds, or DroidDeck closes the connection, so other apps on the device cannot feed the page or receive its commands. New mods should set it; mods that already exist (isaacDuo) cannot send it and leave it off.
- `requires` lists mods the package needs but may not ship, such as a script extender or the Address Library, found on Nexus Mods: `{ "name": "SKSE64", "nexus": "skyrimspecialedition/30379", "file": "Steam", "present": ["skse64_loader.exe"] }`. `nexus` is the game's Nexus domain and the mod's id, `file` picks the newest main, optional or miscellaneous file whose name contains it (any such file without it; update files are never picked), and any path in `present` existing in the game folder means it is installed. The package's page on the Companions tab lists each one as Installed or Missing, with Get, which installs it through the [Nexus Mods tab](../nexus-mods.md)'s installer, so it is recorded and can be removed there. Older DroidDeck versions ignore the field.
- `link.hello` (connect links only): a line DroidDeck sends right after it connects, before anything from the page, at most 256 characters. `{token}` in it is replaced with the secret, which needs `"token": true`. This lets a game's own server authenticate DroidDeck, as in the Source Console example: the game starts with `-netconpassword {token}` and the link sends `PASS {token}`.

Code: [`companion/CompanionManifest.kt`](../../app/src/main/java/com/droiddeck/launcher/companion/CompanionManifest.kt), [`CompanionStore.kt`](../../app/src/main/java/com/droiddeck/launcher/companion/CompanionStore.kt), [`CompanionGameFiles.kt`](../../app/src/main/java/com/droiddeck/launcher/companion/CompanionGameFiles.kt), [`CompanionBridge.kt`](../../app/src/main/java/com/droiddeck/launcher/companion/CompanionBridge.kt), [`ui/CompanionWebPage.kt`](../../app/src/main/java/com/droiddeck/launcher/ui/CompanionWebPage.kt), [`ui/CompanionLibraryPanel.kt`](../../app/src/main/java/com/droiddeck/launcher/ui/CompanionLibraryPanel.kt).

### The page

The page loads `<script src="/droiddeck/bridge.js"></script>` and talks to `window.droiddeck`:

| Member | |
| --- | --- |
| `info` | `{appId, id, version, gameFiles, commands}` |
| `onMessage(fn)` | Each message from the mod, as a string |
| `onStatus(fn)` | `waiting`, `connected` or `port_busy` |
| `send(text)` | Sends one message to the mod; false without the `commands` permission or a connection |
| `readGameFile(path)` / `gameFileUrl(path)` | The game's files, read-only, as an `ArrayBuffer` or a URL for `<img>` and `fetch` |
| `haptic(ms)` | A short vibration |

The page is served from `https://<id>.companion.droiddeck/`: `/page/…` is the package, `/game/…` the game folder (with `game-files:read`), and every other request is refused. Every response carries `Content-Security-Policy: connect-src 'self'`, so `fetch`, WebSockets and workers cannot reach the network or other local ports either. WebRTC is still available to pages; this is not a sandbox against a hostile package, whose game-side files run with the game's own access. It never takes the controller; the game keeps it. Messages arrive in batches of at most one per frame. With the device's debugging tools on, the page can be inspected in `chrome://inspect`.

### Players

The bar of the Companion panel gets a Packages button. The panel has two tabs, each row with the package's screenshot (or the game's header art):

- the running game's tab: Off and every package for that game, installed or in the catalog. Tapping one turns it on (its row says what that changes), or installs it from the catalog, checks it and turns it on. Update replaces an older version.
- All companions: every installed and catalog package, marked Verified (installed from the catalog, unchanged) or Imported (from a file), with Install, Update and Remove, and the files in `Download/DroidDeck/Companions` to import.

Outside a session, each game's settings menu has a Bottom-screen companion choice between Off and the packages installed for it, and resetting the game's settings turns its package off. A game with a package turned on opens the Companion panel when it takes focus, unless the player picked another panel for that game.

### The catalog

[Droid-Deck/DroidDeck-Companions](https://github.com/Droid-Deck/DroidDeck-Companions) holds `companions.json`, which DroidDeck reads from the repository's `main` branch (and keeps a copy of for offline use). Each entry names a zip in a GitHub release, its `sha256` and size, the games, the permissions and a screenshot in the repository. The repository's CI downloads every listed zip and checks its hash, its size and its `companion.json` against the same rules as the app, and that the entry's id, version, games and permissions match the package. Authors keep their package in their own repository and send a pull request that adds one entry; reviewing that pull request is the curation. DroidDeck installs a catalog package only if the download matches the listed hash and size.

[`companion/CompanionCatalog.kt`](../../app/src/main/java/com/droiddeck/launcher/companion/CompanionCatalog.kt).

### Authors

- `tools/droiddeckctl companion push <folder or zip> [--app <appid>]` installs a package (replacing the same id) and turns it on; `list`, `enable`, `disable` and `remove` do the rest.
- [Droid-Deck/DroidDeck-Companion-Template](https://github.com/Droid-Deck/DroidDeck-Companion-Template) is the starting point: a package skeleton, a desktop-browser preview with a stand-in bridge that replays sample lines, a packer, and an `AGENTS.md` that walks a coding agent through making a package for a given game.

### Measured on the Thor (2026-12-11)

The Isaac page with isaacDuo's unchanged Lua mod protocol (played by a mock client inside the guest) drew live state and sent `use_active` and `use_pocket` back.

![The Isaac Duo page in the Companion panel](evidence/companion-package-isaac-page-thor-2026-12-11.png)
![The package list over a running game](evidence/companion-package-list-thor-2026-12-11.png)

 The WebView's renderer process held 16 MiB of its own memory (111 MiB resident, the rest shared WebView library pages). The installed WebView is Chromium 109, so pages must not rely on newer web features.

### Not done yet

- DroidDeck's own structured protocol (phase 2). Packages carry their mod's own line protocol to the page today.
- A listening WebSocket link.
- Screenshots in the app's catalog rows; the catalog's README shows them for now.

## Open questions

- Whether a single port and token for every game is enough, or each session gets its own port.
- How pages and mods are versioned together, and what happens when a mod is newer than the page.
- Which component installs belong in the catalog (SKSE, F4SE, ScriptHookV, ASI Loader, SMAPI, BepInEx) and how they interact with Steam updates of the game.
- Asking the authors of Thor Pip-Boy, Grand Theft Companion and the Stardew mod whether they would also speak DroidDeck's protocol.
- Touch commands that change game state while the game is paused or loading.

## Milestones

1. Stardew package (port 7786), installing SMAPI and the mod from their releases. Done.
2. Skyrim and Fallout 4 packages (SkyrimWebSocket protocol), done; GTA.
3. DroidDeck protocol server, C and C# clients, `.ddpage` renderer, normalized keys.
4. Run on bottom.
5. Memory profiles.
