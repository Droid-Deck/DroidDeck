# Easy Anti-Cheat and BattlEye

On a Steam Deck, Proton loads Valve's anti-cheat runtimes (Proton EasyAntiCheat Runtime, app 1826330, and
Proton BattlEye Runtime, app 1161040). Their bridge libraries are x86 only, so the ARM64 DroidDeck-Proton
cannot load them. Games that need them run an x86-64 DroidDeck-Proton under FEX instead.

## Routing

The Proton launchers (`steam-compatibility`: the built-in DroidDeck-Proton launcher and the wrapper put around
every tool in `compatibilitytools.d`) check each `run` and `waitforexitandrun` before any ARM64 setup:

- **Condition.** The game folder (`STEAM_COMPAT_INSTALL_PATH`, five levels deep) holds one of
  `EasyAntiCheat/Settings.json`, `easyanticheat_x64.so`, `BEClient_x64.so` or `BEService_x64.exe`. No
  title, app ID or device list is involved.
- **Scan.** `droiddeck-anticheat-scan` reads the installed build's file list from Steam's depot manifests
  (`depotcache` on internal storage) and lists only the two top folder levels. A folder found there that holds no
  file from a manifest, such as a game its launcher downloaded, is searched to the full five levels. Files added by
  hand three or more levels deep inside a shipped folder are not found. Listing a whole game through Android's FUSE
  on a card can take minutes. Without complete manifests, during an unfinished
  update (one that is only waiting, with nothing downloaded or staged, does not count), or when a listed file is missing, it lists all five levels in parallel. Listings are kept in
  `~/.cache/droiddeck/anticheat-scan` with each folder's modification and change times. Every launch checks those
  times and lists changed folders again. New manifests or an unreadable cache list everything, and a failed scan
  falls back to `find`.
- **Shortcut without an install path.** The wrapper looks in `EasyAntiCheat` and `BattlEye` folders beside the program
  and up to three folders above it. In a store game's folder (`.droiddeck-store.json`) the five-level scan runs too, but
  stops going deeper after 45 seconds. The top two levels are always finished. An unfinished scan logs
  `search unfinished`, keeps what it has, and the next launch starts with the folders not listed yet. Until the scan
  reaches files that are deeper and away from the program, the game stays on ARM64. A game with an install path is
  always searched completely.
- **Chosen tool.** Only launches through DroidDeck's own Proton (the built-in launcher or a `DroidDeck-Proton*`
  folder) are moved. A game set to any other tool, such as GE-Proton, Bionic or Valve's Proton, in DroidDeck or
  in Steam's Properties, runs on that tool and the launcher logs that it was chosen.
- **Tool.** The newest `compatibilitytools.d/DroidDeck-Proton*` whose layout is x86-64
  (`files/lib/wine/x86_64-unix`, no `files/bin-arm64`).
- **Runtime.** `PROTON_EAC_RUNTIME` or `PROTON_BATTLEYE_RUNTIME` when it already points at a folder with the
  bridge libraries, otherwise the runtime's folder in any Steam library. The ARM64 client starts with a bare
  EasyAntiCheat runtime manifest (`--seed-arm64-tools`), which Steam leaves at "Update delayed". While an
  x86-64 DroidDeck-Proton is installed and no game runs, the session's live client watcher queues an update of
  any runtime whose manifest exists without its bridge library, the same way it fetches the other tools.
- **Launch.** `droiddeck-fex proton <tool>/proton <verb> <args>`: FEX with the Steam Linux Runtime rootfs,
  keeping the game's own `STEAM_COMPAT_DATA_PATH` prefix.

Without the x86-64 tool or the runtime files the launch stays on ARM64 and the launcher logs why.
`DROIDDECK_ANTICHEAT=off` in the game's launch options keeps it on ARM64. Picking the x86-64 tool for a
game in Steam always runs it under FEX.

## Getting the x86-64 tool

The app downloads the x86-64 DroidDeck-Proton while no session runs, once an anti-cheat runtime manifest is in a Steam
library or the tool is requested in `/root/.dd-proton-extra`. A launch that stays on ARM64 only because the tool is
missing adds `anticheat` to that file. The app then installs it the next time it is idle, or the next session installs
it before Steam starts (`droiddeck-proton-extra <steam root> anticheat`). The Proton page shows the request and can
cancel it. A request made while no release carries an x86-64 build is dropped at the next session start,
and the next such launch queues it again. When the user removed the last x86-64 build, the app drops the request at session start.

## Why the x86-64 build needs its own Wine patches

Android kernels use 39-bit user address spaces. Easy Anti-Cheat's launcher maps fixed memory at
`0x7001_0000_0000`, which FEX serves from emulated guest pages (`tools/fex/patches/0027`). Exclusive load and store pairs on that
memory are emulated as a compare-and-swap, so hosts without LSE atomics work too. `tools/fex/probes/guest-high-memory.c`
checks loads, stores, atomics, iovec system calls, `madvise` and code written through a high alias. The x86-64 Wine
in DroidDeck-Proton carries `ntdll-fixed-allocations-above-host-address-limit.patch` (fixed mappings above
the host limit go to the emulator) and `ntdll-keep-libc-in-native-syscall-dispatch-range.patch` (the
re-armed syscall user dispatch range keeps libc native). Stock x86-64 Proton stops after "Hack native
syscalls" on the same game.

Easy Anti-Cheat's launcher attaches to the game with ptrace, stops it on a `rt_sigprocmask` call, runs its
own loader and restores the registers it saved at the stop. The call then returns `ENOSYS` without writing
the old mask, as it does on a desktop kernel. `ntdll-retry-blocking-signals-dropped-by-a-tracer.patch`
retries the block once when it fails, so Wine never restores an uninitialised mask that blocks `SIGSYS`.

## The container's procfs

Android mounts `/proc` with `hidepid=invisible,gid=3009`, and Easy Anti-Cheat refuses that mount with
launch error 261. Without root, user namespaces or PID namespaces, no procfs instance without those options
can be mounted. Every program in the container runs as the app's user and already sees all of the
container's processes, as it would in a PID-namespaced sandbox on a desktop, so FEX's emulated
`/proc/<pid>/mounts` and `/proc/<pid>/mountinfo` show the proc mount without `hidepid=`, `gid=` and
`subset=` (`tools/fex/patches/0029`). Only x86 programs under FEX see this view; every other line of the
table is the host's. Processes of other Android users stay hidden, as host processes do from a desktop
sandbox.
