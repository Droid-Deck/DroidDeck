# Steam SD allocation on Thor

Investigation recorded on 2026-10-04. Device measurements and PR states below are a
snapshot of that day's work. All event times are EDT (UTC−04:00).

A fresh 1000xRESIST install on the Thor SD card completed with the native-path and
allocation-fallback patches: 2,216 files preallocated in **6m44s**, followed by a
successful download and commit, **16m36s total**. The observed allocation wrappers
reported zero failures and roughly 7.1 seconds of aggregate execution time.
That wrapper measurement does **not** account for the entire preallocation phase.

Native directory access was substantially faster than Android's FUSE view in a
small controlled probe. Kernel samples during the remaining delay showed exFAT
file-creation and size-update waits. This supports further investigation of SD
metadata writes. It does not establish that PRoot is free, that `dirsync` alone
causes the delay, or that SD now matches internal-storage install speed.

Selected source-log excerpts are preserved in
[the evidence file](evidence/thor-sd-storage-2026-10-04.txt). The original full logs
contain unrelated sessions and are not needed to interpret those excerpts.

## Device and storage

| Item | Observed configuration |
|---|---|
| Device | AYN Thor, Android 13, kernel 5.15.123, 12 GB RAM and 8 GB swap |
| App | Production-signed `com.droiddeck.launcher`, normal app UID 10195 |
| Configured SD library | `/storage/FF7F-F56A/Android/data/com.droiddeck.launcher/files/steam` |
| Native view of the same library | `/mnt/media_rw/FF7F-F56A/Android/data/com.droiddeck.launcher/files/steam` |
| Guest content aliases | `/mnt/droiddeck-sd` and legacy `/mnt/bannerlator-sd` |
| SD filesystem | Native exFAT; its Android `/storage` view reports FUSE |
| Native filesystem magic | `0x2011BAB0`, matching the NDK Linux header |
| Internal comparison location | App-private cache under `/data` |

The native SD mount was observed with these options:

```text
rw,dirsync,nosuid,nodev,noexec,noatime,uid=1023,gid=1023,fmask=0007,dmask=0007,allow_utime=0020,iocharset=utf8,errors=remount-ro
```

The device already had root and SELinux Permissive. Neither state was introduced
by this investigation. Root was used for inspection and temporary experiments.
The validated Steam session ran with the app's normal UID and existing groups,
without a root launcher or an app-specific Magisk root grant.

This distinction does not prove the native path works on an unrooted device with
enforcing SELinux. The production change tests access in the app and retains the
configured path when verification fails.

## Initial report and allocation failure

The [linked Discord report](https://discord.com/channels/1552707793247539220/1555632840388116491/1556271955076710560)
included a newer diagnostic ZIP with `storage.log`. Unlike the earlier capture
that lacked allocation instrumentation, this capture established:

- The selected secondary library was removable and its exposed filesystem was
  FUSE.
- Steam called mode-zero `fallocate` and received `EOPNOTSUPP` (errno 95).
- That observed failure returned in 212 microseconds. It was not itself a
  multi-minute blocked call.

A Thor baseline capture likewise showed `fallocate` failing with errno 95 in
310 microseconds. These establish an unsupported allocation API on the tested
paths. They do not attribute the later Steam delay to any particular fallback.

The suggestion that glibc's `posix_fallocate` emulation accounts for the whole
hang was not established by those logs. The tested Steam calls included
`fallocate`; directory operations and other calls occur outside that wrapper.

## Published patches and the tested build

The main base was `26cb9e2f038cdbab4cdc8670d2f64c18d1d90875`. These heads were
checked again while preparing this report; all three storage PRs were open with
successful Build APK checks and clean merge states. This is a dated snapshot,
not a statement about their future merge status.

| PR | Tested head | Behavior |
|---|---|---|
| [#221](https://github.com/Droid-Deck/DroidDeck/pull/221) | `7962c19283bfb0f18a5c7672e08a879814a3d5a1` | Verify a native SD content alias and handle safe case aliases in the path fast path |
| [#229](https://github.com/Droid-Deck/DroidDeck/pull/229) | `4628ae4c92cc5813013537165a0e95886e6de904` | Use a verified truncate fallback for unsupported selected-library allocation |
| [#233](https://github.com/Droid-Deck/DroidDeck/pull/233) | `5c6765233ae5405d7bd4c1b29f20c9e8343a1fed` | Preserve the complete fast-path binding table, including later private overrides |
| [#225](https://github.com/Droid-Deck/DroidDeck/pull/225) | `0b5908d6d63080f625b51bab3439e2e68466631e` | Repair repeated failed Steam client starts; reviewed separately, excluded from this storage build |

### Native content path and case handling: #221

For a configured `/storage/...` library, the launcher checks the corresponding
`/mnt/media_rw/...` candidate. It requires usable directory permissions and
performs a write/read/delete identity probe through both views. Failure keeps
the original configured path.

Only the shared SD content bindings change. The configured path remains the
library's identity for private prefixes, migrations and other private storage.
This avoids moving existing saves or runtime state when selecting a faster view.
Removable-volume detection also uses the original configured path because
Android's volume API need not recognize the native alias.

The C fast path permits case-only canonical-parent differences on known
FUSE/FAT/exFAT filesystems only after checking directory components without
following symlinks. It also handles the supported `F_OK` plus
`AT_SYMLINK_NOFOLLOW` case. Ambiguous paths still fall back to PRoot.

The final #221 diff was four files, 98 insertions and 20 deletions, including
28 new test lines. The experimental directory cache was removed from that diff.

### Allocation fallback: #229

The launcher first creates a temporary 1 MiB file on the selected content path,
extends it, and checks that `st_blocks` reports at least 2,048 512-byte blocks.
The file must also be cleaned up successfully. The fallback is enabled only for
a removable library that passes this reservation probe.

For file descriptors on the selected library device, the wrapper tries the real
allocation API. On mode-zero `fallocate` returning `EOPNOTSUPP`, it extends the
file with `ftruncate`. It validates the range, detects overflow and avoids
shrinking an existing file. Other modes and other errors retain their normal
behavior. The POSIX wrapper tries kernel allocation first to avoid unnecessary
libc emulation and preserves POSIX error-return and `errno` semantics.

This is a capability-tested fallback, not unconditional successful allocation
reporting. A failed extension still returns an error. The optimization operates
independently of the optional diagnostic toggle.

The reservation probe and one successful full install do not replace separate
future tests for ENOSPC, interrupted installs or other devices/filesystems.

### Complete binding table: #233

The real Steam session had **96 bindings**. The old C limit of 64 silently
dropped later mappings. Several of those were private overrides inside the
shared SD root, so truncation could send an operation to the wrong location or
return `ENOENT`.

#233 raises capacity to 256 and makes both the launcher and C implementation
disable the fast path if a complete table cannot be represented. Overlong paths
also cause fallback rather than partial mapping. This is a correctness fix as
well as a requirement for trusting the storage fast path.

Marker files existed only in private directories. A normal app-process probe
read them through these guest paths:

| Guest path under the library | Before #233 | After #233 |
|---|---|---|
| `SteamLinuxRuntime_4-arm64` | Correct private marker | Correct private marker |
| `steamlinuxruntime_4-arm64` | Correct private marker | Correct private marker |
| `proton experimental (arm64)` | `ENOENT` | Correct private marker |
| Legacy `steamapps/shadercache` | `ENOENT` | Correct private marker |

Each successful read returned the 17-byte `private-override\n` marker. The
temporary markers and helper executable were removed afterward.

### Deployment and checks

The full fresh install used #221 plus #229. #233 was then integrated locally,
tested, built and installed for the binding regression and game-launch check.
It was not merged on GitHub during this investigation.

The combined integration commit was
`f5d3e93b8eb8912ca3834f7447a6498c95250177`. The production-signed APK was installed
in place with `adb install -r`; its SHA-256 was:

```text
099a0d7e76b9462b3b238c6f1abeb03570ec9708ace3092adf178ec2bee63e2a
```

`tools/build_local.sh` completed for the combined build. The release unit tests
for `SecondaryLibraryTest` and `ProotFastPathTest` passed. The latter covers
96/256 bindings, exceeding capacity, and overlong paths. #225 was reviewed for
scope; its tests were not run as part of this storage validation.

## Fresh real Steam install

Game: **1000xRESIST**, app 1675830, depot 1675831, BuildID 21498291. Steam reported
6,582,351,824 download bytes and 7,997,085,707 staging bytes, approximately 8 GB.

| Event | Time | Evidence |
|---|---|---|
| Fresh preallocation began | 17:31:20 | Steam entered `Preallocating` |
| Preallocation completed | 17:38:04 | 2,216 files, 7,626 MB in Steam's log |
| Download/staging began | 17:38:06 | `Downloading,Staging` |
| Commit began | 17:45:25 | 2,230 updated files |
| Fully installed | 17:47:55 | `Fully Installed`, BuildID 21498291 |
| Scheduler completed | 17:47:56 | `No Error` |

Preallocation took **404 seconds**. Start to scheduler completion took
**996 seconds**. Live counters showed 2,216 allocation calls, zero allocation
failures and about **7.1 seconds aggregate allocation-wrapper time**. The saved
diagnostic detail log is capped at the first 64 allocation details per process;
that file alone cannot reproduce the live aggregate counter observation.

The final manifest had `StateFlags=4`, `UpdateResult=0`, all expected download
and staging bytes completed, and `SizeOnDisk=7997085707`. The completed executable
was under `steamapps/common/1000xRESIST`; the active staging directory was gone.

Transfer rates were mostly 117–132 Mbps, about 15–16.5 MB/s. Two root metadata
experiments ran during downloading, so this is not a clean network/card
throughput benchmark. No matched full internal-storage install was performed.

The run's `storage.log` reported native exFAT and a passed truncate reservation
probe. Recorded allocation details used `api=fallocate_ftruncate`, with
`result=0` and `api_error=0`.

## What the metadata measurements show

Metadata is filesystem bookkeeping: names, directory entries, sizes and space
allocation. Steam's `Preallocating` phase includes work outside the observed
allocation wrappers, including creating and locating files.

### Directory reads through native and FUSE paths

A helper ran in a normal app process and listed the same stable asset directory
from a saved staging tree through both host paths. It used the existing fast-path
syscall trampoline to bypass PRoot path translation while retaining the app's
Android permissions. The read buffer was 128 KiB.

| View | Elapsed | Successful `getdents64` calls | Directory bytes |
|---|---|---|---|
| Native exFAT | About 2.3 ms | 2 | 154,920 |
| Android FUSE | About 501 ms | 112 | 154,872 |

The views returned slightly different byte counts. This was a single
native-first pass, not a repeated benchmark with fully controlled cache state.
It demonstrates a large cost difference for that directory read, not a
corresponding multiplier for a full Steam install.

An earlier root listing during concurrent file creation measured roughly
5.56 seconds through FUSE and 9.25 milliseconds native. Its directory was
changing, so it is weaker evidence and is not used as a controlled comparison.

### File creation and size updates

During the fresh native-path Steam run, sampled kernel stacks included:

```text
__sync_dirty_buffer -> exfat_update_bh -> exfat_init_ext_entry
    -> exfat_add_entry -> exfat_create -> path_openat

__wait_on_buffer -> exfat_update_bhs -> exfat_free_dentry_set
    -> __exfat_write_inode -> exfat_truncate -> do_sys_ftruncate
```

These were live samples, not a continuous attribution profile. They show time
waiting in the native filesystem's creation/update paths during the delay.

A root-only helper created a temporary directory, then 64 long-named files using
`open(O_CREAT|O_EXCL|O_WRONLY, 0600)`, `ftruncate(fd, 262144)` and `close`. It timed
the creation and truncate calls separately and removed its files afterward.

| Location/run | Sum of open times | Sum of truncate times | Whole loop |
|---|---|---|---|
| Native SD, original mount | 6.707435 s | 0.084806 s | 6.794807 s |
| Native SD, later repeat | 25.181255 s | 0.309577 s | 25.493210 s |
| Internal app cache, live observation | About 7.88 ms | About 0.498 ms | About 9.1 ms |

The SD results varied substantially, and these root probes do not reproduce the
normal app's complete Steam workload. The measured internal probe is not a full
internal-install benchmark. Within these probes, file creation cost far more
than the observed truncate calls.

### `dirsync` and the failed remount comparison

The [Linux mount documentation](https://man7.org/linux/man-pages/man2/mount.2.html)
defines `MS_DIRSYNC` as synchronous directory changes. Combined with the observed
exFAT buffer waits, this makes synchronous SD metadata updates a strong lead.
It remains an inference about the remaining overall delay.

A toybox remount attempt returned `Invalid argument`. A direct mount-syscall
experiment changed the root view, but Steam's observed mount table still showed
`dirsync`. A subsequent 64-file probe took 2.112288 seconds; because the effective
flag change was not established and timings were variable, this is **not proof
that removing `dirsync` improves Steam allocation**. The Linux documentation also
notes that attempts to change `MS_DIRSYNC` during a remount are silently ignored.

Original effective options were restored and checked in root and app/process
views. No remount or root-launch behavior is included in the production patches.

### What remains attributable to PRoot

One sampled Steam worker was executing an `openat` through the fast-path
trampoline at `0xffff00020`, with an absolute native host path. That establishes
that some operations bypassed PRoot's path translation in the actual session.
Other syscalls still use PRoot.

There was no matched PRoot-versus-direct full preallocation comparison. The
fraction of the 404 seconds attributable to PRoot is therefore unknown. The
earlier [PRoot performance notes](proot-performance.md) concern different hardware
and workloads and cannot supply that missing percentage.

Seven seconds in public allocation wrappers does not mean the remaining
397 seconds are unrelated to allocation: libc-internal/direct-syscall bypasses,
explicit size changes and file-creation work may occur outside those counters.

## Experiments that did not become the fix

- **Directory caching:** eager scans held up directory open; creation-driven
  invalidation repeatedly reread growing directories. The capped design could
  also read and discard a large directory before rereading it. A lazy variant
  still left 182 files taking 4m49s while the allocation wrappers accounted for
  only 0.879 seconds. These were interrupted/resumed runs, not a matched A/B
  benchmark. The final #221 snapshot removes the cache entirely.
- **Allocation fallback alone:** a FUSE-path attempt was still slow after
  unsupported allocation calls were handled. A later eager-cache resumed run
  accumulated roughly 8.36 seconds in 1,435 successful allocation calls over
  about 36 minutes of wall time. Successful wrappers alone were insufficient.
- **Launching Steam through root:** experimental wrappers failed compositor
  startup. They did not produce allocation measurements and were reverted.
- **Changing mount flags:** effective removal of `dirsync` from Steam's view was
  not demonstrated. The apparent probe speedup is not a validated fix.
- **Replacing PRoot or reformatting storage:** no such replacement, adoptable
  storage conversion or ext4 loop-image deployment was validated here.

The early FUSE runs used partial staging state. Their file counts and durations
must not be compared to the fresh 2,216-file run as a precise speedup ratio.

## Post-install launch and separate memory failure

After deploying #221 + #229 + #233, the installed SD game was launched through
Steam. First-run Proton prefix initialization preceded the game window.

At **18:10:45**, the compositor changed from Steam Big Picture to **1000xRESIST**
and received the game's 1280×720 GPU frames. A screenshot showed the game loading
screen and spinner. A main menu or sustained gameplay was not validated.

At **18:13:48.454**, Android recorded the foreground app's exit as reason 3,
`LOW_MEMORY`, with main-app PSS 227 MB and RSS 344 MB. Those figures describe that
process, not the complete native process tree or its peak memory use. Subsequent
gamescope/reaper shutdown messages followed the parent being killed.

This was after the install had completed. It is a separate unresolved launch/
memory issue and does not undo the successful allocation/download result.
Post-kill free-memory readings cannot establish peak memory pressure.

## Remaining questions and next useful tests

1. Run the same fresh game install on internal and secondary storage with the
   same manifest, awake device and no competing benchmarks. Compare preallocation,
   download/staging and commit separately.
2. Match the file-creation/extension workload through PRoot and through the normal
   app's direct syscall path. Keep UID, filesystem, names and sizes identical,
   repeat runs and record background I/O. This can quantify the remaining tracer
   contribution without changing storage semantics.
3. Establish an actual controlled difference in synchronous directory behavior
   before attributing a speedup to mount flags. A remount return code alone is
   insufficient; this is separate from a portable app patch.
4. Validate native-path fallback under enforcing SELinux and on unrooted devices,
   plus allocation behavior near ENOSPC and after interruption. Preserve the
   configured-path fallback if either access or reservation verification fails.
5. Investigate the low-memory exit with process-tree/cgroup memory and Android
   kill evidence during loading. Treat it separately from install performance.

At this point, one fresh SD install and the binding regression are validated.
Internal-speed parity, the exact PRoot share, a `dirsync` remedy, broad device
coverage and stable gameplay remain unproven.

## Evidence inventory and handoff state

The device captures used for the final measurements were:

- `2026-10-04-62-app-raw-probe`: normal-app native/FUSE directory probe.
- `2026-10-04-64-steam`: fresh complete allocation/download/commit.
- Probe sessions before and after #233: private binding markers.
- `2026-10-04-67-steam`: combined-build launch, followed by Android's low-memory
  kill; the exit reason was obtained separately with `dumpsys activity exit-info`.

Local originals during the investigation were under
`/tmp/droiddeck-storage-live/`: `direct-content-completed.log`,
`direct-storage-completed.log`, `app-raw-probe-session.log`,
`bind-probe-before.log`, `bind-probe-after.log`,
`metadata-mount-comparison.log`, `metadata-syscall-comparison.log`,
`game-launch-exit-info.txt`, `combined-233-build.log` and
`combined-233-tests.log`. The repository evidence file preserves the selected
excerpts even if those temporary local files disappear. Live-only counters,
kernel samples and the internal metadata timing are identified above rather
than represented as saved continuous traces.

The combined signed build and completed SD install remained on Thor. Storage
diagnostics remained enabled. Temporary probe files, executables and obsolete
partial staging were removed after validation. Original effective mount options
were restored; no app-specific Magisk root policy remained. The primary checkout's
unrelated `SessionService.kt` modification was preserved.

## Install phases on current main (2026-11-07)

A fresh install of 1000xRESIST (app 1675830, 2,216 files, 7.45 GB) to the same Thor SD
card, on the build from main at the time (`0652b0d`), with the fast path and storage
shim from the earlier work. Phase times come from Steam's `content_log.txt`.

| Run | Reserving space | Download and stage | Commit | Total |
|---|---|---|---|---|
| Clean | 78 s | 25 min 01 s | 205 s | 29 min 46 s |
| Profiled | 79 s | 18 min 43 s | 146 s | 22 min 28 s |

Reserving space was 404 s on 2026-10-04 and is now about 36 ms per file, which is the
file-creation floor measured above (25-36 ms). The two runs differ by 7 minutes because
the download phase follows the network: Steam logged 12 to 83 Mbps for the whole phase.
Raw sequential write to the card with `dd conv=fsync` was 15 MB/s (120 Mbps), so the
card is not the limit during most of the download. The run-to-run spread is larger than
any change a path-translation fix could make, so install totals are not used to judge
the fast path changes below.

Kernel stacks of Steam's blocked threads, sampled every 0.2 s from `/proc/<pid>/task/*`:

- **Commit:** every sampled thread was inside `renameat`, waiting on synchronous
  directory entry writes (`exfat_rename`, `exfat_init_ext_entry`, `exfat_remove_entries`,
  `exfat_free_dentry_set`, all through `__sync_dirty_buffer`). That is the `dirsync`
  mount option, at about 65 to 92 ms per file. PRoot is not involved in that time.
- **Download:** blocked threads were in `pwrite64`, in `exfat_get_block`,
  `exfat_alloc_cluster` and `cont_write_begin`, which allocate clusters as the unreserved
  files grow.

PRoot's own handler time during the reserving phase (profiler, 1 ms slow threshold) was
7.3 s of the 79 s, of which 6.3 s was `openat` handler visits. Almost all of those came
from the HUD reading the three bound thermal files (22,326 fast path misses logged
against `/sys/class/thermal/thermal_zone{22,26,28}/temp`), not from Steam. `fchownat`
accounted for 2,795 visits at about 70 us. Steam's own calls were answered by the fast
path.

### Fast path changes

- `fchownat`, `chown` and `lchown` are answered in the fast path, through the libc
  wrappers and the patched `svc` sites. The site cache name moves to `svc-v3` so cached
  site lists from older builds are rebuilt.
- A path that names a bound file exactly, spelled through a symlinked directory
  (`/sys/class/thermal/thermal_zone28/temp`, where `thermal_zone28` is a symlink), now
  resolves to the bind's host path. Before, any path through a symlink with a binding
  beneath it fell back to PRoot. Paths with `..`, a trailing slash or any other ending
  still fall back.

Same workloads on the Thor, stock library against the new one (session started with
`droiddeckctl override libddfastpath.so`, PRoot profiler on):

| Workload | Stock | New |
|---|---|---|
| `chown` of 2,000 files, internal storage | 40-50 us each | 6 us each |
| `chown` of 2,000 files, SD card | 61-62 us each | 9 us each |
| Open of the three bound thermal files, 6,000 opens | 128-133 us each | 24-25 us each |
| PRoot `openat` handler visits for both workloads | 15,496 (1,205 ms) | 7,458 (366 ms) |
| PRoot `fchownat` handler visits | 6,873 (288 ms) | 0 |

`bench/chown.py` compares 87 `chown` results (paths, links, dangling and looping links,
descriptors, directory descriptors, foreign owners, trailing slashes) with the fast path
on and with `PROOT_FP_OFF=1`; they were identical. The thermal paths were compared the
same way for every spelling the HUD can use (absolute, doubled slashes, `.` and `..`
components, relative to a working directory or descriptor on the parent directory) and
matched. They differ only when the working directory or descriptor is inside the
symlinked directory, or the path uses its canonical `/sys/devices/virtual/...` name: PRoot
returns the bound file there and the fast path returns the real node. That difference
existed before these changes, and the HUD does not read those spellings.

What this does not change: the commit and the file creation costs above are the card's
synchronous directory updates, so SD installs stay bound by them (about 4 to 5 minutes per
2,000 files of reserving plus commit on this card). Removing those costs needs fewer
directory operations per file, not faster path translation.


## Repeated round trips in the Steam client (2026-11-19)

Measured on an AYANEO Pocket FIT Elite with a SanDisk 128 GB U1 card (exFAT, `dirsync`,
MediaProvider FUSE) as the second Steam library, by timing every file call the Steam
client makes under `/steamapps` during a real uninstall and install.

Where the time went before, for one install of 3,800 files and directories:

| Call | Total before | Total after |
| --- | --- | --- |
| `faccessat` | 31.1 s | 0 s |
| `stat` | 29.4 s | 0 s |
| `access` | 40.3 s | 13.2 s |
| `opendir` | 8.6 s | 3.3 s |
| `__xstat64` | 5.4 s | about 0 s |
| `rename` | 124.8 s | 91 to 106 s |
| file creation | about 22 s | about 22 s |

Most of the removed calls asked the card a question the directory cache could already
answer:

- A directory the cache holds a fresh listing for is now opened from that listing without
  a `stat` of the directory first, and its own create, rename and remove calls update the
  listing from what the call returned instead of re-reading the directory and the new
  entry.
- `access`, `faccessat` and `__xstat64` on a name that a fresh listing shows is missing
  return `ENOENT` without a round trip, including the differently cased spellings the
  client probes. An absolute path passed with a directory descriptor takes the same path.
- The path cache spreads its slots with the high hash bits, which stops install paths that
  differ only near the end from evicting each other.

Results on the card (the first four rows are the 3,800 entry install; the moves are
single runs timed to about 3 s):

| Step | Before | After |
| --- | --- | --- |
| Reserving space | 68.9 s | 27 to 28 s |
| Commit | 150.9 s | 97 to 111 s |
| Whole install | 261.0 s | 172 to 195 s |
| Uninstall | about 31 s | 28.5 to 29.4 s |
| Reserving space, second program (4.4 GB, few files) | 33.9 s | 12.5 s |
| Uninstall, second program | 12.3 s | 9.2 s |
| Steam move, internal storage to card | 156.8 s | 121.7 s |
| Steam move, card to internal storage | 56.5 s | 62.0 s |

What is left is the card: each rename and each file creation is one synchronous directory
update, and the second program's 4.4 GB download and final commit took the same time
before and after.

### Launching from the card

A program started from the card was traced the same way. Three things were measured:

- Sequential reads through the mount run at the card's own speed (88 MB/s cold), with or
  without read-ahead hints. A launch that reads 1 GB spends about 12 s there on this card.
- A warm directory listing takes about 0.8 ms. A cold one takes about 77 ms for every
  128 KB directory cluster, even for a directory with one entry, so listing a 167
  directory install tree takes 12.9 s cold and 0.37 s warm.
- The listings stay warm while the device is idle, but a launch that fills memory pushes
  them out again in bursts, so a program that lists its tree more than once pays the cold
  price more than once. Keeping the tree warm from outside for the whole launch moved the
  traced program's start-up forward by 5.5 to 7 s out of about 89 s.

The rest of that launch was the program's own launcher and CPU-bound start-up, which did
not wait on the card in these traces.

### Repeated page-cache scans on a removable library

On an Odin 3, the page-cache trimmer scanned the same library of 3,997 large
files twice across a quick Steam restart. The second scan started 73 seconds
after the first finished. The walks took 41.5 and 39.7 seconds in the background.

Keep the last completed secondary-library scan in the app process for the
existing two-minute interval. A hit does not extend that interval. A different
library path, an expired entry or a new process needs a new scan. The trim
worker can use the list while the scan worker walks private storage. Each
session tracks missed trims and newly listed files separately.

Only a complete native walk can supply the next session. If the walker
skips an unreadable subtree, the current session can still trim the files
it found. The same limit applies to the Java fallback. A delayed cleanup
releases the shared list. Session start and lookup also discard expired
entries if device sleep delayed the callback.

The path can refer to a different file by the time the trim worker opens
it. Check the open descriptor before giving cache advice. The file must
still be a regular file of at least 8 MiB.

If a trim fails, the next scan of that root retries only failed names that
are still eligible, in addition to newly listed files. A failed trim does
not force a new walk. The session tracks failures without modifying the
shared list, and compares names as raw bytes. If a refresh and a failed
trim overlap, the worker queues each name once for the new scan. A
successful retry clears the failure for that name only.

A read-only Android test on the same library took 51.2 and 39.1 seconds for
two native walks. Looking up the first result took 25 microseconds. Both walks
returned identical path bytes. This measures the avoided background work, not
a reduction of 39 seconds in the game's launch time.

## Download freezes and cancellation on the card (2026-11-27)

An SD-card download that wrote out of order could block inside the kernel for
minutes, and the block could not be cancelled. A Steam install whose reservation
was stuck could not be cancelled or uninstalled, and the reservation restarted
after a force-close. The reporter's messages describe the Steam client's own
"reserving space" download, whose writes DroidDeck does not control, so the fix
below covers only DroidDeck's own Steam, Epic and EA downloads. A related report on the Thor saw a stalled SD download,
then Android's own uninstall of DroidDeck freeze the device while the storage
service waited on the same file (issue #3278).

The card filesystem is exFAT, which cannot store sparse files. When a write
places data beyond the current end of a file, the kernel fills the gap with
zeros inside that write, and no signal or cancel flag can interrupt it. Steam,
Epic and EA installs all write chunks out of file order. On a test card, a
1-byte write 1 GB past the end blocked for 41.6 s, and one 2 GB past the end
blocked for 101.9 s. Cancel cannot return while that write runs; uninstall
waits for the active download; the Android storage service waits on the same
file while deleting app data, which is why uninstalling the app froze the
device.

The fix is in [#3313](https://github.com/Droid-Deck/DroidDeck/pull/3313),
which closed #3278:

- A per-install probe writes and removes a small file to check whether the
  storage keeps holes. Storage that keeps holes still writes directly. If the
  probe file cannot be created, written or measured, the probe assumes holes
  are supported and writes directly. On hole-less storage, files grow in 4 MiB zero-filled steps, and each step
  checks the cancel flag before the next write. Writes within 4 MiB of the
  current end go straight through, and concurrent writers to one file stay
  consistent.
- Ubisoft downloads use the same bounded growth. Rockstar downloads create
  their files empty, fetch each file's chunks from its start and grow a file
  over a gap in 4 MiB steps that stop on cancel. Both used to
  set every file to its full size before the first byte arrived, which made the
  card write the whole game as zeros while the app still showed the manifest
  stage.
- The Steam depot writer sorts and deduplicates each file's chunks without
  guaranteeing write order, since shared chunks and concurrent fetches can
  complete out of order. Pre-sizing and finalizing use the same bounded growth. Epic and EA use the
  same bounded growth. GOG schedules chunks through the ungated `run_fetch`
  and writes each at its planned offset, so a later chunk arriving first can
  leave a gap as large as the earlier chunks; GOG is not excluded from the
  stall mechanism.
- A cancel that stops a fill ends the install as cancelled rather than failed.
  Pause keeps finished files for resume (`deleteFiles = false`); EA deletes a
  finished part of an incomplete split file with its split temporary file. A
  user cancellation passes `deleteFiles = true`. It removes the unfinished
  download data. It removes the game folder only when the download created it
  and no other installed game uses it; a pre-existing or shared game folder
  keeps its partial files.
- Uninstall cancels a running download, waits up to 30 s for it to stop, then
  removes the game instead of refusing while it is active. If the download is
  still busy after 30 s, `stopForRemoval` returns false and the game is kept.
  Cleanup and another pending removal can make the total wait longer than 30 s.

Measurements from #3313 on an SD card:

- The probe with a 2 GB gap used to block for 101.9 s in one write; the bounded
  fill stopped 0.36 s after cancel.
- Cancelling a 5.7 GB Steam download at 64% returned to the Install state in
  8 to 15 s with the partial files removed.
- Uninstalling an installed SD-card game removed it in about 1 s.
- The Rust store tests (322) and the download queue tests (21) passed.
