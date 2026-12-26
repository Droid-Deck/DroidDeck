# Steam game environment

Open **Games → Game environment**, directly below **FEX preset**, in Steam
settings or the in-session drawer. Choose all Proton games, an installed game, or enter a Steam app ID. For a
non-Steam shortcut, use its numeric `compatdata` directory ID (unsigned 32-bit).
The drawer opens the editor on its selected game profile. That editing scope stays
fixed if Steam's selected game changes in the background; use the editor's own
profile picker to switch deliberately.
Changes apply on the next game launch, including when Steam is already running.
A running game must be restarted. Native Linux games and Steam itself are outside
this editor's scope.

Opening **Components** from a game's launch settings selects that game's profile.
Opening Components from the navigation rail selects **Default profile**. Use the
**Configuration** dropdown to switch profiles explicitly. **Default profile** owns the
default Proton and FEX preset. An installed game can inherit those defaults or
choose its own Proton and FEX preset. Proton choices are applied through Steam's
per-app compatibility mapping, including while Steam is running when its live
compatibility helper is attached. A newly installed Proton that the running
client has not discovered yet applies when Steam next starts.

For **Start without Steam**, `droiddeck-proton-run --app` decodes only the requested
game's `appinfo.vdf` records to choose its executable and arguments. The reader still
supports formats 27-29 and reads the file/string table; this is not a reduction in
disk-read bytes. Repeated queries reuse a process-local cache, with partial coverage
kept distinct from a complete decode. Partial queries share one immutable byte
snapshot; a complete decode drops that byte snapshot, and a file timestamp change
invalidates the cache. Bulk callers still request all entries. Launch selection,
prefix/Proton choices and saved settings are unchanged.

Each game can also override the stored FEX, DXVK and VKD3D-Proton package used
by its selected Proton. The launch wrapper applies that game’s component files
immediately before Proton starts, removes managed files that are absent from the
selection, and restores Default component choices for the next game. **Use
Default** removes the game override. Component packages must first be downloaded
or imported on the Default Components page.

At session start, DroidDeck rebuilds a component cache if its completion record
is invalid, a file in the saved hash list is missing, or a cached library
contains only zeros. Files that the package never supplied are optional.
If the package also contains only zeros, the game inherits the default.
For a damaged default, DroidDeck uses that Proton build's saved original.
The selection stays in place for the next successful download. An import cannot
replace a package that is in use.

Auto and Downloads can fetch different packages at the same time. A second
download for the same file waits until the first transfer, checksum check
and installation finish. A failed transfer can still resume.

Recovery checks the archive digest saved when you selected the package.
For an older default, it can also check the installed file hashes. An
unreadable archive needs the same evidence as a zero-filled one. Auto checks
the required ARM64X format before it publishes a graphics repair. A matching
filename is not sufficient. If the package does not match or the checksums
are missing, clear the override or restore the original component before
you download a replacement.

If a game needs the companion FEX build for a different Proton type,
DroidDeck records that archive's digest when it first uses the companion.
An import cannot replace a companion while it is selected indirectly.
For an older selection, DroidDeck can use the hashes from the last published
companion files when no archive digest is available.
If the companion and its cache are damaged, the game uses the tool's default
until a matching download restores the override. The game choice stays set.

If a guest can still read the published file list, DroidDeck keeps its
sources. A repair can replace only the archive if the active cache is intact.
Stop the session before a repair that must rebuild those files. Save states
for other games can also use those files. Load each save state, save your
progress in-game, then quit without creating a new save state. Retry when no
saved sessions remain. If publication fails, the download stays available for
retry.

Auto excludes launches that Steam logged during a fallback, even if the
repair finishes before Auto reads the result. To distinguish starts in the
same second, it uses Steam's start process ID and counts repeated entries.
The exit process ID can differ.

If a live fallback begins with a launch in progress, the table can include
a receipt request for that game, tool and component. Only a wrapper that
selects the fallback checks the last 64 KiB of Steam's console log. It
records a receipt only if the latest open start matches the expected game,
time and process ID. The receipt excludes that launch from the trial.
Auto removes receipts when it retires the fallback history.

With no matching receipt, Auto uses the log boundary. A missing process ID,
log rotation or a start between table preparation and publication can make
that estimate inaccurate. Avoid changing components during launch.

Xbox compatibility setup checks the game's choice again after the transfer
and before it installs or publishes a shared component. If you changed the
choice during the transfer, setup keeps your choice and skips installation.

Wine can keep a separate copy of each FEX loader DLL in a game's Windows
prefix. Before launch, DroidDeck replaces a copy that contains only zeros with
a compatible DLL from the selected Proton. If the copy fails, it removes the
partial file and leaves the original in place.

FEX, DXVK and VKD3D-Proton each have an **Auto** or **Manual** mode on the Default
Components page. Auto is the default unless a component already uses a package the
user picked, which keeps it on Manual. In Auto, DroidDeck checks the
DroidDeck-Components nightly release when DroidDeck is opened, at most hourly and
never during a running session, and installs the newest build into DroidDeck-Proton.
Valve's Proton, GE-Proton, proton-cachyos and any other tool keep their own components;
builds an earlier Auto had placed in them go back to the original once. Choosing
Auto replaces a build the user picked on a DroidDeck-Proton by hand with Auto's own, and choosing
Manual again brings the picked build back. DXVK and
VKD3D-Proton follow the flavour of each Proton's own files: ARM64EC/ARM64X builds get the
`arm64ec` package, plain x64 builds the plain one. Where the Proton's own build is ARM64X, an
`arm64ec` package is used only when every Direct3D and DXGI DLL in it is ARM64X, because native
ARM64 programs such as `Wow-arm64.exe` cannot load an ARM64EC-only `dxgi.dll`. A rollback whose
previous build fails that check, or was deleted, goes back to the original. Auto keeps the current build and the one
it replaced and deletes every older stored build of the same line, including ones that were
stored before Auto took over, and downloads the current build again if it was deleted.
Other flavours such as gplasync and packages selected on an installed Proton or in a game
profile are never removed. Steam's process log tells it how long each game ran. A game that ran
for at least a minute on the previous build and then exits within 30 seconds twice
on the new one rolls back every component line that changed since that boot, and
each failed build is skipped until a newer one is published or the user leaves Auto and chooses it again.
Games with their own component override are not counted. DXVK stays on Manual while the Vulkan bridge or the PowerVR runtime chooses DXVK.
On an Adreno 6xx, DXVK Auto keeps every DroidDeck-Proton build on DXVK-gplasync 2.7.1 instead of
following the nightlies (see below). Manual keeps the existing download, import and restore lists.

Before publishing game component choices, DroidDeck preserves each Proton build's
original components, including an explicitly empty bundle when a component is not
shipped. Those restore choices remain after the last override is cleared. A missing
or unreadable original is an error, not permission to delete the component's files.
If an original is missing after a build may already have used a game override,
DroidDeck refuses to capture those potentially modified files as originals.

Component selections and the launch table are saved with a recovery record.
Publishing the launch table commits the selection: if the app stops before its
settings file is updated, the next component read recovers the matching settings.
An interruption before publication leaves the previous selections in place.
Unused staged packages are removed only after both files have been saved.

Before Proton starts, DroidDeck checks for DLL backups in the game's Windows
prefix. The restore pass checks file metadata only for DLLs with a matching
`.foreign-arch` or numbered backup. The separate repair pass still checks for
incompatible DLLs, including those without a backup.

For x86-64 Proton under FEX, these checks use the prefix selected after the
game profile is applied. A launch without a Steam app ID uses the supplied
prefix. Repair copies a foreign DLL to a backup before replacing it with
an absolute link, so an interruption does not remove the original name.
When the user switches tools, a link to an earlier Proton build with a
backup is checked even if the old build is still installed.
Battle.net repairs install folder permissions before clearing stale Windows
owners. That walk has no prefix journal and cannot grant temporary access.
The prefix lock also protects pending links and temporary ProgramData
permissions. Repair reserves a record before it grants a temporary permission.
It then records the file's change time to confirm the grant. If confirmation
fails, repair skips the operation and tries to restore the original mode.
On retry, repair discards unconfirmed records without changing permissions.
A hard stop between the grant and confirmation can leave the permission set.

For a confirmed grant, repair removes only the recorded permission from
the matching file and mode, even if the file moved within ProgramData. New
records check the file creation time, or its type, size and modification
time if the volume does not report creation time. If the walk cannot
inspect the original file, it keeps the record for a later retry.
After restoring the mode, repair marks the grant complete before it removes
the record. A completed record cannot revoke a later grant after a rename.
If a record cannot be read or removed, repair continues with the other
records. A hard stop between the mode change and the completion write is
different: repair preserves a later change it can distinguish from a
rename. Old records, identical file metadata, coarse timestamps or a
change before a rename can make grants indistinguishable. Finish recovery
before you rename or change permissions.

The launch table selects DXVK and VKD3D-Proton DLLs from `x86_64-windows`
for x86-64 Proton and `aarch64-windows` for ARM64 Proton. Both use
`i386-windows` for 32-bit DLLs. A game package that omits an architecture
uses the Default DLLs for that architecture. If Default also omits it,
the wrapper restores the saved Proton build's files, not the previous game's.
Each graphics package can supply files only in its own architecture
directories. The direct FEX wrapper also checks the destination of each
row, including rows from an older version of DroidDeck.

Both `run` and `waitforexitandrun` select components for x86-64 Proton.
For an unnumbered or shared prefix, the wrapper uses the Steam app or
shortcut ID from the launcher, even if an overlay uses a different game ID.
This includes a standalone launch with an explicit prefix ID and a
directory such as `compatdata/0` or `compatdata/0-private`. Steam probes
without that ID still skip selection. A dedicated numbered game prefix
still takes precedence.
Android queues swaps and restores for these tools from guest startup through
teardown. Android retains the previous table's files and blocks replacement
of a cached package under its old name while a guest can still use it.
Restoring a tool-wide Default publishes rows for that tool and build even
if no game profile selected it. The table tracks auxiliary DLLs separately
for each build, even if two builds have the same tool name. If the next
package omits an auxiliary DLL, the wrapper restores the saved copy or
removes the package-only file. This also completes interrupted swaps.
If a request is still queued, the next fresh session retries it before
starting the guest. Android stages each file next to its destination,
including directories on a memory card. It checks all destinations and
hashes the staged files before it replaces any files. A failed attempt
stays queued. Replacement is atomic per file, not per bundle. Before the
first rename of a queued x86 swap, Android publishes the previous selection
and its cleanup targets. It records the affected paths in the tool
directory. An attachment or probe cannot use a partial installation,
even after you cancel the request. A complete retry or a game launch
that covers all recorded paths clears the record. A narrower retry
leaves the record for the next complete selection.
Apply or cancel the request before replacing an experimental tool with a build of the same
name. This also applies when resuming an interrupted replacement.
Launches can read the same x86-64 Proton tool concurrently. A launch that
applies component selections needs exclusive access. An attached command
can join after the swap finishes. It blocks new swaps for its lifetime,
even if it outlives the game. If the tool is busy,
retry after the other launch exits. If installation stops partway through,
retry with the full selection. The direct FEX route applies DXVK even if
PowerVR is selected because it does not use the system graphics launcher.
The wrapper checks the staged file hashes
and does not start FEX with an incomplete batch.

**Reset game profile** removes all overrides owned by the selected game: Proton,
FEX preset, component packages, environment variables, texture filtering and
Windows components. The game then inherits the Default profile again.

The order is inherited process environment, selected FEX preset and built-in
settings, shared edits, then game-specific edits. Editor entries therefore win
over matching Steam launch-option variables. **Remove** explicitly unsets a
variable. **Restore inherited settings** removes the override. The environment
editor's **Clear environment overrides** action clears only the selected
environment entries and is intentionally narrower than **Reset game profile**.
Values are literal strings, with no shell expansion; quotes are only needed when
the consuming program expects them.

## Saved compatibility mappings

The file-backed `steam-compatibility` writer applies planned changes in a batch,
rather than searching and copying the mapping for each game. This covers retired
DroidDeck-Proton replacements, default/tool changes and the x86-64 client's Proton
repointing. It does not change the planner, manual choices, native/FEX routing,
locking or atomic file publication. Unchanged files are still not rewritten.

Existing entry fields and duplicate entries are preserved, with the same first-match
updates and reverse insertion order as the single-game writer. Single changes keep
that writer's original path. This reduces bulk configuration work, not steady-state
game rendering cost; large-library timings depend on the device and the number of
entries actually changed.

Run the batch/reference and work-budget regressions with
`python3 -m unittest discover -s tools/tests -p test_steam_compat_mapping.py`.

## Game debug logs

Under **Setup > Developer**, enable **Session logs** and **Game debug logs**
before reproducing a Windows game problem. Game debug logs is off by default and
is available when Session logs is enabled. It applies to the next game launch through DroidDeck's
Valve or third-party Proton wrapper, including added games and store shortcuts.
A running game must be restarted. If the current session began with Session logs
disabled, restart that session first: its existing log folder is disposable, and
the UI shows a restart reminder instead of enabling logs that would be discarded.

| Generated setting | Effective value while enabled |
| --- | --- |
| `PROTON_LOG` | `1` |
| `PROTON_LOG_DIR`, `PROTON_CRASH_REPORT_DIR`, `DXVK_LOG_PATH` | The actual session log directory |
| `DXVK_LOG_LEVEL` | `debug` |
| `VKD3D_DEBUG`, `VKD3D_SHADER_DEBUG` | `warn` |
| `WINEDEBUG` | Valid custom channels plus Proton's standard diagnostic channels |

Diagnostics take precedence over conflicting inherited, shared, or per-game log
settings while the switch is on. Wine channel selectors are normalized and
deduplicated with the last selector winning; required exception, module, and
timestamp channels are applied last, including when a profile contains `-all`.
Custom channels from `PROTON_LOG` are retained when valid. Malformed channel tokens
are omitted; an oversized list falls back to the standard diagnostic channels.

Saved profiles and Steam launch options are unchanged. The launcher merges a
process-environment map, so every variable has one value and paths containing
spaces, quotes, or shell characters stay literal. Existing arguments and
`%command%` are not reconstructed. Disabling the switch restores the user's normal
settings on the next launch. It does not change Steam probes or native Linux
programs, whose ordinary output remains in the session log.

Proton's log is held under 64 MiB, whichever setting turned it on: a watcher
checks `steam-<appid>.log` and `steam-proton.log` every second while the game runs. Past the
limit it keeps the first 16 MiB and the newest 16 MiB of whole lines, with a marker line between
them, and later output continues after the cut. Where the filesystem can collapse a file range,
the middle is removed in place, so output Proton writes during a cut is kept. The start shows
launch problems and the end shows how the game exited. A game stuck in an exception loop otherwise writes gigabytes per run.

After reproducing once, stop the session and use **Latest session logs > Share
logs**. The archive includes the generated Wine/Proton and graphics logs. Debug
logging can reduce performance and consume storage; disable it after collecting
the report. If the session log directory is unavailable, the launcher reports
that diagnostics were skipped instead of writing uncollected files elsewhere.

## Enhanced diagnostics

Use **Setup > Developer > Enhanced diagnostics for next session** when normal
session logs are not enough. The setting is one-shot: DroidDeck creates and
retains the next session's log directory, records the diagnostic profile, then
turns the setting off. It also enables the existing game diagnostic environment
for that session without changing the user's saved **Session logs** or **Game
debug logs** preferences.

After reproducing the problem, use **Latest session logs > Share logs** or the
in-session share action. Enhanced sessions offer separate, correlated archives:

| Archive | Main contents |
| --- | --- |
| Session and device | Startup timeline, device/component selection, app, audio, network, and exit summaries |
| Graphics | Graphics-related logs plus bounded Gamescope frame and process summaries when their providers are available |
| Games and compatibility | Proton, Wine, DXVK/VKD3D, FEX, store, and game lifecycle logs |

Choose one archive when an issue calls for a narrow report, or **All bundles**
to share the three archives together. Every archive contains a
`diagnostics-manifest.json` with the common session ID and the state of each
artifact: captured, truncated, unavailable, omitted, or error. Some captured
logs may themselves explain that a permission-limited source was unavailable.

Exported archives sample a bounded amount of input. Large text logs retain
complete lines from their beginning and end, and the manifest records partial
scans and input limits. Raw game and component log writers are not yet safely byte-bounded while
the session is running; they can use substantial storage, particularly during a
long Proton game session. Enhanced diagnostics may also change timing because it
keeps the game wrapper alive long enough to record an exit status. Turn it on
only for a reproduction and review the archives before sharing them.

The bundle does not promise unrestricted Android, kernel, or vendor-driver
logs. If accessible, Android's crash buffer can include reports from other apps;
redaction is best effort. Screen captures, pixels, input contents, memory dumps,
and full system traces are not included automatically.

The Gamescope frame summary is produced only by a Gamescope build that includes
the enhanced frame-trace provider. An older bundled Gamescope safely ignores the
diagnostic environment setting; the Graphics archive then records no frame-trace
summary rather than inventing one.

A Unity game under FEX (`UnityPlayer.dll` for Windows builds under Proton,
`UnityPlayer.so` or `GameAssembly.so` for native Linux builds started by
**Linux x86 (FEX)**) keeps FEX's TSO on when the Default profile's FEX preset
turns it off: without TSO such games can deadlock or crash (seen with Megabonk
and Crab Game). A FEX preset chosen for the game itself still applies.

A Unity game that runs on Mono (`MonoBleedingEdge/EmbedRuntime/mono-2.0-bdwgc.dll`,
or `<Game>_Data/Mono/mono.dll` in older builds) keeps FEX's code tracking: a
`FEX_SMCCHECKS=none` from the Extreme presets, also one chosen for the game itself,
becomes `mtrack`. Mono rewrites call sites in the code it generates. Without the
tracking FEX does not see those writes, and FEX's Mono support needs it too, so
calls kept going through Mono's trampolines. In ULTRAKILL that was about half of
the main thread's emulated time, and the main thread's time per frame fell by
about 30% with tracking on.

A game that ships the PlayStation PC SDK runtime installer
(`install_pspc_sdk_runtime.bat`, `PsPcSdkRuntimeInstaller.msi` or
`PsPcSdkRuntimeManager.msi`, next to the executable, one folder below, or in an
Unreal launcher's `<Project>/Binaries/Win64`) gets FEX's full x87 precision.
The SDK's obfuscated x87 code depends on full precision; with reduced precision
the game crashes or hangs at startup (FEX-Emu/FEX#4556, FEX-Emu/FEX#5988). A
FEX preset or value chosen for the game itself still applies.

An Inno Setup installer added as a game runs with the Stability preset's FEX
settings (full TSO, full x87 precision, no multiblock). Under the default
Performance + TSO preset the 32-bit setup stub corrupts its own paths and stops
with Wine's "Path not found." dialog (#1277, #3067). The stub is found by the
setup loader's offset-table ID in its resources, or by the `Inno` marker that
loaders older than 5.1.5 keep at offset 0x30. GOG installs avoid the stub by
extracting natively. A FEX preset chosen for the installer's own entry still
applies.

Games launched through Proton get `vblank_mode=0`, so OpenGL does not wait for
each screen refresh. Wine asks for a swap interval of 1 on every OpenGL window, and WineD3D's front-buffer
drawing (DirectDraw, Direct3D 1–7) never lowers it, so those games ran at the
refresh rate even with no frame limit (AIO Direct3D 7: 144 fps at 144 Hz, about
2,260 with the wait off). Steam's Frame Limit still holds a game: while it is on,
gamescope's WSI layer presents every swapchain in FIFO at the limit. A
`vblank_mode` from the launch options or the environment editor is kept, and
**Remove** in the editor leaves Mesa's own default.

A game launch (`waitforexitandrun`) also gets
`GAMESCOPE_WSI_MIN_IMAGE_COUNT=8`, so a game that sizes its swapchain from the
surface's minimum image count keeps drawing while gamescope turns buffers around.
`GAMESCOPE_WSI_ENSURE_MIN_IMAGE_COUNT=0` keeps the count a game asks for when it
asks for fewer: some games size their own per-image arrays from the count they
request and write past them when the swapchain has more images. The
session itself no longer sets them: the Steam client's UI renders through the
same WSI layer, and with eight images and no frame limit it drew flat out
(about 240 frames a second at 120 Hz) and heated the device. Values set in the
launch options or the environment editor are kept.

DOOM (2016) is the exception (`DOOMx64vk.exe` beside the launched program, which
is `DOOMx64.exe` for a GOG install). It asks for exactly two images and stops with
`FATAL ERROR: getSwapchainImagesKHR failed with error (VK_SUCCESS)` when it gets
more, so its fix removes both variables, also from its launch options, and sets
`vk_x11_strict_image_count=true`, the option Mesa's driconf gives the game. A
per-game value in the environment editor still wins.

Dragon Quest Monsters 4 does not draw slime bodies at its default monster mesh
detail, leaving only their tips. Before each launch, DroidDeck sets
`r.SkeletalMeshLODBias=-4` and `r.SkeletalMeshLODRadiusScale=0.25` under
`[SystemSettings]` in the game's `Engine.ini`. It does this every time because the
game ignores `-ini:` overrides and deletes a writable `Engine.ini` after reading it.

## Defaults and available suggestions

The initial configuration enables Mesa shader caching with
`MESA_SHADER_CACHE_DISABLE=false` and preserves the selected FEX preset.
`VKD3D_FEATURE_LEVEL` and `VKD3D_SHADER_MODEL` are unset by default, so VKD3D
detects capabilities from the active Vulkan driver. Existing shared and per-game
overrides, including explicit removals, are preserved. FEX's own default
remains the default preset. Shader caching in VKD3D/DXVK, synchronization, ray
tracing and diagnostic logging otherwise retain the runtime's defaults.

On an Adreno 6xx, Turnip does not expose `storageBuffer8BitAccess`, which DXVK 3
requires. A Steam or desktop session installs DXVK 2.7.1 into any Proton whose
DXVK is still the copy that Proton shipped, including after a Proton update put
that copy back. A DXVK package chosen in Components stays for that Proton build.
With DXVK on Auto, DroidDeck-Proton builds get DXVK-gplasync 2.7.1 instead, replacing the
shipped copy, the forced DXVK 2.7.1 or an older Auto choice; other Proton builds keep DXVK 2.7.1.
Adreno 7xx and 8xx follow the DXVK nightlies as before.

The variable-name picker offers 24 predefined variables and a Custom entry. Like
WinNative, known variables use toggles, value dropdowns, multi-select lists, or
numeric/text fields. Feature-level and shader-model dropdowns also accept custom
values. Custom variables have editable names and literal values.

| Variable | Use |
| --- | --- |
| `VKD3D_FEATURE_LEVEL` | Optional D3D12 capability override; automatic detection by default. |
| `VKD3D_SHADER_MODEL` | Optional shader-model override; automatic detection by default. |
| `VKD3D_CONFIG` | Per-game workarounds such as `nodxr`; not a universal performance preset. |
| `MESA_SHADER_CACHE_MAX_SIZE` | Storage budget for Mesa's shader cache, for example `1G`. |
| `mesa_glthread` | OpenGL threading; test with the affected game. |
| `DXVK_CONFIG` | DXVK configuration options; recent builds accept `dxvk.maxFrameRate = 60`. |
| `VKD3D_FRAME_RATE` | D3D12 frame-rate limit. |
| `DXVK_HUD`, `PROTON_LOG` | Optional diagnostics; leave unset for ordinary play. |
| `PROTON_USE_WINED3D` | D3D9–11 OpenGL fallback for compatibility testing. |
| `PROTON_USE_XALIA` | Proton's gamepad-navigation helper toggle. |

Forcing `12_2` or `6_9` changes reported capabilities; it cannot implement a missing
Vulkan feature. Remove or unset either entry to use automatic detection for that capability.
The former feature-level rules for Caravan SandWitch, RoboCop: Rogue City,
ReSkate and Cyberpunk 2077 compensated for the global `12_2` override and are
removed. Stellar Blade also uses automatic detection. The separate Deep Rock
Galactic GDK ray-tracing opt-out and Mali bridge capability cap remain.

"Skip GL error checks" (under "Client interface") sets `MESA_NO_ERROR=1` for the client
interface and Chromium apps only. Games keep Mesa's GL error checks: with
`MESA_NO_ERROR`, an invalid call such as `glBufferData` with no buffer bound reads
a NULL buffer object instead of returning `GL_INVALID_OPERATION`, and the game's
render thread stops. A game profile entry, or `MESA_NO_ERROR` in the session's own
environment, still applies to games.

Other picker suggestions are editable starting values and are enabled only when
added and saved. Older or
custom components can support a different set of options. Android Wine wrapper,
ALSA-server, Box64 and patched async-DXVK options are identified in the editor as
requiring a different/custom component; custom entries remain allowed. The old
`DXVK_FRAME_RATE` environment variable was removed from current DXVK, so it is
not offered as a suggestion. Prefer Steam's Quick Access menu frame limiter for ordinary play.

## Launch path and references

WinNative's Linux session filters Android-only options, merges user variables
over the FEX preset, and passes the result to `env -i` before starting Steam. Its
Windows/Wine graphics helper also maps the selected feature level to
`VKD3D_FEATURE_LEVEL`. Reviewed source: [WinNative Linux session](https://github.com/maxjivi05/WinNative/blob/c9fbbb342f2689c852046804f4f5c9afa45b5dcb/app/src/main/runtime/display/XServerDisplayActivity.java),
[variable editor](https://github.com/maxjivi05/WinNative/blob/c9fbbb342f2689c852046804f4f5c9afa45b5dcb/app/src/main/shared/ui/widget/EnvVarsView.java),
[graphics configuration](https://github.com/maxjivi05/WinNative/blob/c9fbbb342f2689c852046804f4f5c9afa45b5dcb/app/src/main/feature/settings/drivers/DXVKConfigUtils.java).

DroidDeck instead publishes an atomic JSON snapshot at
`/root/.config/droiddeck/game-environment.json`. Both its Valve ARM64 Proton
wrapper and adopted third-party Proton wrappers execute `droiddeck-game-env`,
which reads that snapshot for each real game launch and uses `execvpe` to start
Proton. Probe prefix `compatdata/0` and non-launch verbs are unchanged. A game launch
adds `tabtip.exe=d` to `WINEDLLOVERRIDES` unless the launch has `SteamDeck=1`
or the overrides already set `tabtip.exe` (also as `*tabtip.exe` or
`tabtip.exe.dll`): Proton's tabtip only opens Steam's
keyboard with `SteamDeck=1`, but it always runs UI Automation queries inside the
focused game, which crash games that answer them (Godot 4.5 AccessKit).
Slay the Spire 2's Steam Windows executable (app 2868840) also gets
`--accessibility disabled` automatically to work around startup crashes. This
disables the game's screen-reader support in Proton without changing saved Steam
launch options or affecting the native build. A game
launch also sets `PROTON_DISABLE_NVAPI=1` unless the launch already sets
`PROTON_DISABLE_NVAPI`, `PROTON_FORCE_NVAPI` or `DXVK_ENABLE_NVAPI`. Proton turns
NVAPI off itself when `/proc/modules` lists no NVIDIA driver, but Android does
not let it read that file, so NVAPI stayed on and its `nvcuda=b` override loaded
Wine's nvcuda stub, which exports no functions. A game that delay-loads CUDA
then stops with `0xc06d007f` (procedure not found) instead of seeing that there
is no nvcuda.dll, as it would on Windows without an NVIDIA driver. Malformed
configuration falls back to the inherited environment without evaluating its
contents. Both component and environment selection normalize signed non-Steam
prefix IDs to unsigned IDs.

A Dragon's Dogma 2 launch (Steam app 2054970) appends the game's own
`/WineDetectionEnabled:False` switch: the game checks for Wine and its Wine path
does not start. The switch is added only at launch, never to Steam's stored
Launch Options, and a user's own `/WineDetectionEnabled:` value in Launch
Options keeps priority and is not repeated.

The published file also carries generated `dxvkConfig` and `dxvkConfigGames`
values the app's own file never has. The session menu's texture filtering
(`core/TextureFiltering`) becomes `d3d9/d3d11.samplerAnisotropy` and
`samplerLodBias` options. Default choices apply to games without overrides; each
game can save either choice independently or return it to **Use Default**. The
launcher appends the selected options to `DXVK_CONFIG` after the environment
profile, so a user's own `DXVK_CONFIG` entry keeps its options. "Auto" texture
sharpness is `-log2(panel / session)`, derived when the session is sized, and
applies from the next launch.

Upstream references: [VKD3D capability parsing](https://github.com/HansKristian-Work/vkd3d-proton/blob/master/libs/vkd3d/device.c),
[VKD3D options](https://github.com/HansKristian-Work/vkd3d-proton#environment-variables),
[Proton runtime options](https://github.com/ValveSoftware/Proton/tree/proton_11.0#runtime-config-options),
[Mesa variables](https://docs.mesa3d.org/envvars.html),
[DXVK variables](https://github.com/doitsujin/dxvk#environment-variables),
[DXVK frame-limiter changes](https://github.com/doitsujin/dxvk/releases).

Validation: `./gradlew testDebugUnitTest` and
`python3 -m unittest discover -s tools/tests -p test_game_environment.py`.
Actual game compatibility depends on the installed Proton, VKD3D and Vulkan driver;
these checks do not establish that every device supports feature level 12_2 or SM 6_9.

## Non-Steam shortcuts

A shortcut from Steam's `shortcuts.vdf` has a settings scope only when it is a Windows shortcut whose exe and start folder
resolve (`SteamGame.shortcutDirect`). Its scope is the unsigned 32-bit shortcut ID, the same key `droiddeck-proton-run --app`
uses. **Start without Steam** is offered for these shortcuts only; native Linux shortcuts always launch through Steam. See
[Non-Steam games](non-steam-games.md).
