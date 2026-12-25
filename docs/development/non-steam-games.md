# Non-Steam games in the Library

Shortcuts the user keeps in Steam's `shortcuts.vdf` (a mod manager, an emulator front end, a Windows tool) appear in the
Library by themselves, in a collapsible **Non-Steam games** section between the installed games and **Not installed**.
Steam owns these shortcuts. DroidDeck reads `shortcuts.vdf` and never writes, retags or deletes a foreign entry.

## Discovery

`SteamShortcuts.scan` runs with every full library scan. It reads the active account's
`userdata/<id>/config/shortcuts.vdf`; with no account resolved, or a missing or malformed file, it lists nothing and the scan
carries on. Entries are dropped when:

- they have no `appid`, or neither a name nor an exe to name them by;
- `IsHidden` is set, or they carry the `droiddeck-app` tag;
- their ID belongs to an appmanifest game, an added game, a key of the account's `.droiddeck-routes.json`, the Epic
  launcher or the Battle.net launcher;
- the exe is the Android app launcher;
- the untagged exe and name match an added game, or the start folder lies inside an added game's folder. A `Z:\` path is
  compared as its Linux path. DroidDeck's own entries are recognised this way too, because the tag added through Steam's live API can fail silently.

Entries are deduplicated by ID.

## IDs

| Form | Value | Used for |
| --- | --- | --- |
| Unsigned 32-bit | `appid` from `shortcuts.vdf`, masked with `0xFFFFFFFF` | grid file names, `compatdata`, `profileKey`, Steam's live API, `droiddeck-proton-run --app` |
| Signed `Int` | `SteamGame.appId` | the in-memory model only |
| 64-bit game ID | `(unsigned shl 32) or 0x02000000` | `steam://rungameid/`, `droiddeck://game/`, `.steam` exports, `GameRequest.find` |

Every ID is masked before it reaches a file or path, so a hand-made `shortcuts.vdf` with a positive ID behaves the same.

## Model

Entries use `library = Library.STEAM_SHORTCUT` and `source = Library.SOURCE_STEAM`, so Steam theming, filters and exports
apply. `Library.fromSteamClient` is false for them, and play time is kept locally like an added game's.
`SteamGame.shortcutDirect` is true for a Windows-shaped shortcut (exe ending `.exe` or `.bat`, or a `C:\` or `Z:\` path)
whose exe and start folder exist where DroidDeck can see them and whose ID has the shortcut bit (`0x80000000`) that Steam
always sets; `droiddeck-proton-run` treats a lower ID as a Steam app. An empty start folder means the exe's folder; a
start folder that does not resolve is not replaced by it. Linux shortcuts, such as Flatpak, AppImage and script entries,
are never direct.

Artwork comes from `grid/<unsigned id>` (`p`, plain, `_hero`, `_logo`, `_icon`), then from the shortcut's `icon` path.
Nothing is downloaded during the scan. The cached library keeps these tiles, but a cold start hides them until the first
scan has resolved the account, and a change of Steam client architecture drops them.

## Launch

Play always goes through `steam://rungameid/<64-bit game ID>`, warm or cold. A direct Windows shortcut can also use the
opt-in **Start without Steam** and Windows components. That runs
`droiddeck-proton-run --app <unsigned id> --dir <guest dir> -- <guest exe>` with the paths re-read from `shortcuts.vdf` at
launch. A shortcut whose ID appears more than once in `shortcuts.vdf` is never direct, and one hidden, tagged or given a
shared ID since the last scan is not started this way. A `C:\`
path resolves in the prefix under the client root's `compatdata`, the only place the script and Steam keep it. It passes no `--options`: the script reads the shortcut's current launch options from `shortcuts.vdf` itself.

Before Play, Windows components are prepared only for a direct shortcut. A Linux shortcut or a Windows shortcut that is not
direct has no components, so Play starts it without waiting on them.

## Game page

- The status reads **Non-Steam game**. There is no Remove or Uninstall; **Hide** only hides the tile in DroidDeck.
- Launch options live in `shortcuts.vdf` and are shown read-only, read through Steam's live API while Steam runs and from
  the file otherwise. They are edited in Steam: the session is usually suspended while the launcher is in front, so Steam's
  live API cannot take a change from it.
- The artwork editor writes through Steam's live API and the `grid` folder under the unsigned ID. It searches SteamGridDB
  by name and offers no Steam store art, and the tile updates as soon as a choice is saved. Shortcuts take part in the
  library scan's grid sync, so art changed later in Steam replaces the DroidDeck choice, as for other games.
- The Steam Input override is offered. Steam keeps it as `UseSteamControllerConfig` under the root `apps` section of
  `localconfig.vdf`, keyed by the unsigned shortcut ID, the same place as for other games.
- Windows components are listed for direct shortcuts only, keyed by the unsigned ID. Steam's app info is never queried with
  a shortcut ID.

## Library page

The section expands by default and keeps its state in `SessionPrefs.libraryShowNonSteamGames`. It follows the current
sort and source filter, search and Favorites or Hidden views, and its count is part of the header total. Section headers are
`LibraryBoundary` rows; `LibrarySections` moves controller focus between tiles and headers, skipping empty sections.

## Refresh

Every full scan re-reads `shortcuts.vdf`. Steam does not save a shortcut added during a session right away: the entry can
still be missing from the file 20 seconds after the add, even once the session has stopped. A new shortcut appears in the
Library after Steam has saved the file and the library has been scanned again.
