# Steam client on ARMv8.0 CPUs

## The crash

Valve's native arm64 Steam client stopped starting on ARMv8.0 CPUs after the April 15 2026
build (client version 1776387948). The process dies with SIGILL right away, the session log
shows `"$steam_root/steamrtarm64/steam" ... Illegal instruction` and `steam exited rc=132`,
and the screen stays black.

The faulting instruction is an ARMv8.1 LSE atomic. The GDB trace in
[ValveSoftware/steam-for-linux#13288](https://github.com/ValveSoftware/steam-for-linux/issues/13288)
stops on `ldaddal x1, x0, [x0]`, with `swpa` and `casal` next to it. Earlier builds were most
likely compiled with `-moutline-atomics`, which picks LL/SC or LSE at run time. Newer builds
inline LSE. Valve has not replied on that issue, so the cause comes from the reporter's
disassembly, not from Valve.

Affected cores are the ARMv8.0 ones without LSE: Cortex-A35, A53, A57, A72 and A73. A55, A75
and later have it. On Android that covers the Snapdragon 4xx/6xx parts built on A53/A73 (for example the
Snapdragon 685 with Adreno 610 in
[Droid-Deck/DroidDeck#380](https://github.com/Droid-Deck/DroidDeck/issues/380)), plus the
Nintendo Switch, Raspberry Pi 4 and older, and the Jetson Nano outside Android.
`/proc/cpuinfo` shows it: the `Features` line has no `atomics`.

LSE is an ARMv8.1 feature. LSE-Emu users report the current client running on a Cortex-A57,
so nothing later than LSE seems to be required yet.

## What other projects do

- [SildurFX/Switchdeck](https://github.com/SildurFX/Switchdeck) (Switch, L4T Linux) lets the
  client update once, then overlays `linuxarm64`, `steamrtarm64`, `steamui` and a `steam.cfg`
  from the April build. It works there because the install script controls the whole system.
  For us a pinned client is replaced by the self updater on its next start, which is why #380
  was closed.
- [SildurFX/LSE-Emu](https://github.com/SildurFX/LSE-Emu) is a preload library by the same
  author, written to run the current arm64 client on the Switch. A SIGILL handler performs
  each LSE instruction with an LL/SC loop. With `LSE_EMU_PATCH=1` the first trap at a site
  writes an LL/SC stub within branch range and replaces the instruction with a `b` to it, so
  the site runs natively after that. It covers the full LSE set plus `LDAPR`. The author
  reports Steam, FEX, Proton games and ARMSX2 running on a Cortex-A57, with ARMSX2 close to
  native ARMv8.0 speed once patched. GPL-3.0, same as this repo.
- [Azkali/proton-arm64-a57](https://github.com/Azkali/proton-arm64-a57) rebuilds Proton 11
  arm64 (Wine, DXVK, vkd3d-proton, FEX's WoW64 and ARM64EC DLLs) with
  `-march=armv8-a -mtune=cortex-a57`. Stock Proton 11 arm64 also SIGILLs on ARMv8.0
  (`wineboot` rc=132), so the client is not the only problem for games.
- Some installers fall back to Valve's x86-64 client under FEX on CPUs without LSE. We already
  have that path (`DD_STEAM_CLIENT_ARCH=x86_64`, `droiddeck-steam-x64`), but it is slower and
  FEX itself has to be built without LSE.
- [FrankNat996/armor](https://github.com/FrankNat996/armor) notes a separate problem: the arm64
  client's ELF segments are 4K aligned, so it SIGSEGVs at once on 16K page kernels.

## This change

The session vendors LSE-Emu (`tools/linuxfs/lse-emu`, upstream commit `8bc9548`). CI and
`tools/build_local.sh` build it as `usr/local/lib/droiddeck-lse/liblse_emu.so` with
`-march=armv8-a -mno-outline-atomics`. The build fails if the library contains LSE
instructions itself.

When `/proc/cpuinfo` reports any core without `atomics`, `SessionFiles` puts the library first
in the rootfs `/etc/ld.so.preload`. `BwrapSpawner` already turns that file into `LD_PRELOAD`
for sandboxed processes. On CPUs with LSE nothing changes: the file is staged but not
preloaded, and the library would also stay idle on its own because it checks `HWCAP_ATOMICS`.

`droiddeck-session` sees the library in `ld.so.preload` and exports `LSE_EMU=1`. Runtime
instruction rewriting is disabled by default (`LSE_EMU_PATCH=0`): the emulator uses the slower
SIGILL path rather than rewriting executable code while other threads may be running it. To
opt in to patching for testing, set `LSE_EMU_PATCH=1` explicitly. With a session debug folder,
the script also sets `LSE_EMU_LOG=$DD_DEBUG_DIR/lse_emu.log`, and `session.log` gets a line
starting with `== cpu: no LSE atomics`.

The test APK targets SDK 34. To verify the expected `mprotect` restriction, run a controlled
test executable containing a known-patchable, file-backed LSE instruction with
`LSE_EMU_PATCH=1` under this APK configuration, and confirm `mprotect-failed` for that site.
A normal Steam run alone cannot establish the restriction.

## Bionic Wine

Bionic Proton starts Wine through Android's linker, outside the glibc guest. The rootfs
/etc/ld.so.preload therefore cannot provide the emulator to this process. The Bionic runtime
now builds the same source with the Android NDK as liblse_emu.so, using
-march=armv8-a -mno-outline-atomics, and disassembles it before packaging to reject inline
LSE and LDAPR/RCpc instructions. Bionic Wine and wineserver preload this Android-linked library
first, with LSE_EMU=1, LSE_EMU_PATCH=0, and a per-session log. The native HWCAP_ATOMICS
check keeps the emulator inactive on CPUs that already have LSE.

This fixes the missing Bionic preload path; it does not by itself prove that every FEX child
process inherits the preload or that all Proton games work on ARMv8.0. Hardware validation is
still required.

## Proton-CachyOS ARMv8.0

On ARM64 devices without FEAT_LSE, DroidDeck automatically offers and installs the Proton-CachyOS ARMv8.0 tool when a verified release is available and the device has sufficient free space. On other devices it stays out of the offered tools list. The tool is built from the pinned
[SildurFX/proton-cachyos-armv8](https://github.com/SildurFX/proton-cachyos-armv8) recipe. It
rebuilds Proton's ARM64 targets for -march=armv8-a, uses generic Rust/FEX targets, and
fails its release scan if any shipped ARM64 binary contains inline LSE/RCpc instructions.
The pinned recipe also carries Adreno 6xx-focused DXVK and VKD3D-Proton fixes, including
typeless UNORM texture narrowing and descriptor/swapchain compatibility work.

The build workflow publishes the ARMv8.0 compatibility tool with SHA-256 and SHA-512
sidecars. This is separate from the Steam-client emulator: it gives Proton/Wine and its
bundled components an ARMv8.0 build rather than assuming a process preload alone can make
newer-architecture binaries safe. Neither change guarantees that every Adreno 610 Vulkan
feature or every game is supported.

## Tests

`tools/tests/test_lse_emu.py` builds the library and a program that uses every LSE family
(`ldadd` in all four sizes, `ldclr`, `ldeor`, `ldset`, `swp`, `ldsmax`, `ldumin`, `casal`,
`caspal`) from four threads, and runs it under `qemu-aarch64 -cpu cortex-a57`:

- without the library the program dies with SIGILL
- trapping alone runs every form and keeps the threaded counters exact
- patching runs every form twice, so the second run goes through the generated stubs, both
  single threaded and with four threads
- condition flags survive a patched `ldumax`/`ldsmaxb`, and `caspal` returns the current pair
  on a mismatch
- without `LSE_EMU=1`, and on `-cpu neoverse-n1`, the library stays out of the way
- a SIGILL handler the program installs itself still runs for an unrelated `udf`

The patch tests cannot run on an Apple Silicon Mac in an amd64 Docker container: qemu-aarch64
there segfaults whenever code is written to an executable page after code on it has run, even
in a ten line program without the library. CI runs them on x86 hardware.

## Fixes over upstream

The vendored copy carries two fixes found in review, both in the patched stubs and the
emulation path:

- `LDSMAX`/`LDSMIN`/`LDUMAX`/`LDUMIN` stubs used `cmp`/`csel` and overwrote NZCV. They now
  save and restore it.
- `CASP` with a 64-bit pair returned the `ldxp` result on a mismatch without a store. A 128-bit
  `ldxp` is only single-copy atomic once a `stxp` succeeds, so a concurrent update could give
  one old and one new half. Both the trap path and the stub now store the loaded pair back on a
  mismatch and retry if that store fails, as libatomic does.

Patching replaces an LSE instruction with a `b` while other threads may be running it.
The architecture does not guarantee safe concurrent replacement for every instruction (including
`LDADD`), so patching is opt-in and defaults to `LSE_EMU_PATCH=0`. This avoids that specific
self-modifying-code race by keeping sites on the SIGILL emulation path, at the cost of speed.
It does not eliminate all signal-handler compatibility risks: direct raw `rt_sigaction` syscalls,
complex signal masks/flags, and applications that depend on exact kernel signal semantics still
need dedicated tests. The handler forwarding is not a complete substitute for kernel delivery.

## Testing on a device

On an ARMv8.0 phone or handheld (no `atomics` in `/proc/cpuinfo`):

1. Install the test APK and start a Steam session.
2. `session.log` should have `== cpu: no LSE atomics` and no `steam exited rc=132`.
3. In the default-mode run, check that `lse_emu.log` contains a `start` record for the
   affected PID and that the process remains on the trap path. While Steam is running, its
   `exit` record may not exist yet: either confirm a `no-patch` record for that PID, or exit
   Steam normally before checking that its `exit` record has a nonzero `traps=` value. Confirm
   there are no `patched` records. Summarise events with
   `cut -d' ' -f2 lse_emu.log | sort | uniq -c`.
   Then repeat with `LSE_EMU_PATCH=1` explicitly set in the session environment. Do not require
   `mprotect-failed` for a valid trap-path run: `no-arena` means arena allocation failed before
   `mprotect` was attempted, so it is inconclusive about the SDK restriction. Check that
   restriction separately using the controlled patchable site described above. `unhandled`
   means an instruction the library does not cover.
4. Compare UI responsiveness against an ARMv8.2 device, and note any `lse_emu: unhandled`
   lines in `session.log`.

## Still open

- Games on Proton/FEX still need hardware validation. The optional Proton-CachyOS ARMv8.0 build described below rebuilds Wine, DXVK, VKD3D-Proton and FEX for a baseline CPU, but its FEX signal-handler interaction and real-game behavior must still be tested on ARMv8.0 hardware.
- The Bionic Wine preload added by this change closes the missing Android-linker path for the emulator; it does not prove every child process or FEX JIT path is covered. Check its per-process start/trap records on-device.
- In #380 the session first died with SIGILL in the app's own wl-compositor thread, inside turnip-sdk36/vulkan.ad08XX.so, the A8xx driver build loaded on an Adreno 610. Picking the 6xx/7xx Turnip fixed it, and Auto picks that build once the driver release list is loaded. The preload cannot help a Bionic thread in the app process; driver binaries must be audited separately.
- JIT code (anonymous memory) is never patched and always traps.
- If a process starts requiring an instruction beyond the emulator's coverage, it prints lse_emu: unhandled pc=... insn=... and still faults.


## Steam client defaults on resource-limited devices

The existing Steam UI-scale helper detects low-memory devices (6 GiB RAM or less) and seeds Valve's documented VDF preference keys for
new or not-yet-configured accounts: `LibraryLowBandwidthMode`,
`LibraryLowPerfMode`, `LibraryDisableCommunityContent`, and
`LibraryDisplayIconInGameList`. It defaults the startup page to the Library
(`SteamDefaultDialog=#app_games`) when no user choice exists.

These are defaults, not forced policy: an existing value is never overwritten, so users can
turn any setting back on in Steam and keep that choice. The helper does not kill
`steamwebhelper`, disable Chromium's sandbox, pass removed browser flags, or force Small
Mode; those approaches can break the modern Steam client or DroidDeck's Big Picture flow.

## Android all-files access

On Android 11 and newer, the Setup overview exposes the all-files access state and a direct
action. DroidDeck tries the app-specific special-access page, then Android's global
all-files-access page, then the app details page for OEM ROMs that omit one of the standard
actions. The app cannot grant this special permission itself: the user must approve it in
Android Settings. Returning to DroidDeck refreshes the permission state automatically.
