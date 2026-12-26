# Session snapshots

A Steam session (Steam, gamescope, Xwayland, Wine and the game, about 55 processes) can be saved to
storage ("frozen") from the session menu and brought back ("thawed") from the library. Several can be
frozen at once (see Slots). With Sonic Mania running on the Thor (Snapdragon 8
Gen 2, 12 GB), a save takes 6 to 12 s and 2 GB, a restore 3 s; with Geometry Wars on the KPF both
take about 10 s. The game keeps animating and takes gamepad, built-in controls and keyboard.

Retail kernels are GKI: `CHECKPOINT_RESTORE` is off, so pids, tids, `PR_SET_MM_MAP` and
`/proc/<pid>/map_files` are unavailable. Everything below works around that from user space.

## Pieces

- `tools/snapshot/ddsnap.c`: `ddsnap dump <dir> --kill --session` saves every guest process that
  loads the session preload; `ddsnap restore <dir>` brings them back; `ddsnap info <dir>` lists them
  (`DDSNAP_INFO_PEERS=<pid>` prints a process's Unix sockets with their peers).
- `tools/snapshot/vkshim`: a Vulkan ICD that wraps Turnip, records every object and rebuilds the GPU
  state of each rendering process after a restore.
- `tools/snapshot/wlrelay`: `ddwlrelay` sits between gamescope and the app's compositor, records
  gamescope's requests and replays them on the compositor of the restored session, translating ids.
- `tools/snapshot/build.sh <assets linuxfs>` builds the three into the runtime's assets (CI's
  components job and `tools/build_local.sh` run it). It fetches the pinned Vulkan-Headers the shim is
  generated from; `VULKAN_HEADERS_DIR` names a checkout to use instead.
- The session preload (`tools/linuxfs/preload`): `pidmap.c` keeps old pids valid, `pacfix.c` repairs
  old signed return addresses.
- The native hook (`tools/nativeguest/hook`): `/proc/<pid>` paths, inotify watches, lingering
  processes.
- App: `SessionSnapshots` runs the dump and records the result (`droiddeckctl state` shows
  `session.snapshot`); `SessionService` restores with `ddsnap restore` in place of the session script.
  `ui/SessionFrost.kt` draws the save and the restore: the session's last picture lifts into a card
  that ices over as the dump reports its progress, is kept beside the snapshot (`frame.jpg`), stands
  in for the Steam page and the rail's resume item while the session is frozen, and breaks out of its
  ice when the restored session is ready.

## Slots

Each frozen session is a directory under `/var/lib/droiddeck-snapshots` with its own id. The user
manages manual saves: manual slots are not limited or evicted, and freezing a game twice makes two
slots. `meta.json` holds the game, when it was frozen and its size. An automatic save has
`auto: true` and uses rolling retention: a successful automatic save may prune older eligible
automatic slots, while manual saves stay untouched until the user deletes them. Older slots and
manual saves default to `auto: false`. The last picture is `frame.jpg`, taken from the paused frame
when the save has no picture of its own. `droiddeckctl state`
lists them under `session.snapshot.slots`, and `start steam --restore --slot <id>` thaws one.

The UI calls them save states (the code still says frozen/thaw). The Save states tab lists them, each
with its picture, age and size, a Load state button and a two-step Discard (the first tap shows what it
frees). A game's page uses its saved picture as the hero and puts a "Load <game> state" button above
Play. Loading flies the picture from its tile into the session, saving lands it in the tile
(`FrozenHandoff`), and discarding shatters it. The tab sits under More; its gear holds the switch for
Save state and quit (off by default), and the tab stays when it is off. The switch stays off by
default because a session started with it records every Vulkan command, which costs CPU-bound games
up to half their frame rate.

The virtual pad's files (`SessionSnapshots.keepInput`) are kept with the slot and put back before a
restore, so the controller works in a thawed session.

Frozen sessions do not depend on each other or on a session of another game that runs in between: with
Sonic Mania and GRIS frozen side by side on the Thor, each was thawed and frozen again twice in turn,
and a session started and quit in between left a frozen one thawable (the restore made two runtime
files again). The same game started afresh is different: it rewrites caches in the game's Wine
prefix (`.image-cache`, FEX's `DiskCache`) that the frozen processes have mapped, and the thaw then
fails on the missing file (`open …: -2`). Those files cannot be kept per slot (FEX rewrites its cache in
place; a copy of the prefix is gigabytes), so the frozen sessions of a game are deleted when the Steam
client reports that game in front (`SessionSnapshots.discardForGame`), except the one the running
session was thawed from. What they do depend on:

- The app build (`meta.json` names it): slots of another build are not offered.
- The files their programs have mapped. Proton tools count as in use while any session is frozen, so
  queued component changes wait.
- The staged GPU memory. The shims of a session write it to the one path they were started with
  (`DD_VKSHIM_STAGE`, `…/vk`). A save hard-links the files into the slot so the live session can
  still use them if publication fails. A thaw links the staging path to the slot’s directory.

A slot goes when it is discarded and when its session is thawed and ends without being frozen again.
A thawed session normally reuses its slot. When switching between manual and automatic saves,
the app retires the original slot after the new one commits. While a thawed session runs, it holds
its slot (`SessionSnapshots.held`) because the staged GPU memory path points into it.

## Save

0. Before anything else, every file a process has mapped must be reachable from where ddsnap runs.
   A native game in Steam's container (Plants vs. Zombies on the Duo) sees its paths from inside it, and
   maps dma-bufs ddsnap cannot reopen: such a session's snapshot could never be thawed, so the save is
   given up (`ddsnap: process N (name) has <file> mapped, which a restore could not open`) and the
   session runs on. A dma-buf shared with a process whose Vulkan shim rebuilds its buffers keeps
   only its place, like the GPU's own memory: Xwayland, gamescope and Steam's web helper (its GPU runs
   in the browser process, through zink and the shim) map them while a game runs. A process started in another mount namespace of the app reads its files without
   the data directory (`/files/linuxfs/tmp/x` for `<app>/files/linuxfs/tmp/x`): where the full name
   exists, that is the one saved (`heal_app_path`). A save is also refused (exit 76, which the app does
   not retry) when most of the selected processes end while the set is being stopped, or when the session's
   root is not among those saved: with a nearly full disk the Duo's session dies while it is saved, and what
   is left of it cannot be thawed. The app refuses a freeze outright below 3 GB of free storage.
1. Each rendering process's shim checkpoints its GPU state while the process still runs, in waves:
   clients first, then Xwayland, then the compositors (a swapchain teardown does a Wayland round
   trip to a compositor that must still answer). Which process is a display server is read off its
   own listening sockets; `/proc/net/unix` is closed to apps on newer Android. A checkpoint takes
   20 to 250 ms per process. A save that fails after this has the shims build their state again.
2. Every thread of every process is seized and interrupted with ptrace; the set is collected again
   until it holds still. A thread in a system call is rewound to re-issue it. A save given up lets
   every thread go before ddsnap exits: a thread a step or an injected call left in its SIGTRAP stop
   would otherwise get that SIGTRAP once its tracer is gone, which ends the process.
3. Per process: registers, FP state, TLS, signal state and limits, the command line, auxv and the
   kernel's layout fields; every descriptor, classified into shared objects by identity (pipes,
   socket pairs, TCP pairs, eventfds, timerfds with their pending expiries, epoll sets, pidfds,
   netlink sockets with protocol and groups, memfds and other shared memory); memory, with private
   file pages only where written. Shared memory is saved sparsely. A private view of a memfd or of
   a deleted file (Wine's session memory, a deleted `tmpmap-*` in wineserver's directory) is kept as
   a view of the object with its written pages on top. Kept as a copy, a game would never see the
   flag wineserver sets there when its X connection has input, and wineserver stops watching that
   connection until the game drains it: no keyboard or mouse after a thaw.
   A pipe's pending data is copied with `tee()` through a pipe of ddsnap's own: read from the
   program's pipe, it would leave a failed save's session with the data gone and the pipe nonblocking
   (Wine's `wine client error … read: Resource temporarily unavailable`).
   Shared memory reached only through a mapping is read without making it grow: swapped pages are
   called back (`MADV_WILLNEED`), `mincore()` then tells written pages from holes, and holes are not
   read. The native hook maps a 32 MB table in every process and writes a few pages of it; read
   whole, sixty of them are 2 GB of new memory in two seconds, for which a device's low-memory killer
   ends the session. Mapped GPU buffers are read where the process has them in its page table only,
   for the same reason, and kept as memory of their own (one kernel maps every buffer through the
   device's inode, another gives each its own file).
   A process may hold up to 6144 descriptors, numbered below 10000 and not 9980, 9997 or 9998 (the
   restorer keeps its own there and above, all under Android's limit of 32768 per app); a wineserver
   under a game held 4304, 3582 of them timerfds. A process past either limit is refused (exit 76), as is a session
   with more than 8192 open files, pipes, sockets and the like between its processes.
4. Processes are left out when a restore would get them wrong: the log writer, Chromium's GPU process
   (its browser starts a new one) and a process the hook keeps lingering after its program exited. The
   Agent tab's programs load the session preload too, but are not the session's: they carry
   `DD_AGENT=1` and are left out, or a freeze would end the agent.
5. The app runs `ddsnap dump <dir> --commit-stdin --session`. After writing `set`, ddsnap prints
   `ddsnap: ready` and keeps the guests stopped. The app copies the controller files, links the
   GPU files, writes the metadata and renames `<id>.new` to `<id>`. Only then does it send `K` on
   stdin to commit. The dumper resets TCP connections, kills the originals and drops the file
   cache. The standalone `--kill` command commits without waiting for input.
6. Before commit, `SIGTERM`, `A` or EOF cancels the dump. A queued `K` takes precedence over
   `SIGTERM`. On cancellation the dumper removes `set` through an open directory descriptor, even
   if the app renamed the directory before it died. It asks the Vulkan shims to rebuild and
   detaches the stopped threads. The app rolls back a failed publication and keeps the previous
   slot. Exit 75 means the session can continue. If the dumper could not restore a live socket
   queue or remove a probe, it reports exit 77 on cancellation. A commit can still succeed.

### Background saves

`SessionService.saveSnapshot(automatic = true, slotOverride = id)` accepts a hidden, suspended
session. It keeps the panel paused and rumble, audio and the microphone quiet while the guests
wake. Disk spills must finish restoring before the dump. The controller skips the optional zRAM
read-back. A refusal returns the hidden session to RAM suspend, and a final refusal blocks further
automatic attempts for this session. The save wake lock covers re-suspension. A failed wake
with an outstanding restore or a lost guest leaves recovery to the normal resume path.
Returning during the dump requests cancellation. If commit won the race and the session is
still visible, `SessionState.autoThawSlot` identifies the slot to restore.

## Restore

1. The coordinator recreates every shared object and starts one restorer per process: in an app
   worker for a root, forked by its restored parent otherwise. It answers object requests and runs
   the dma-buf broker through which the shims swap buffers.
2. A restorer re-executes itself with `ADDR_COMPAT_LAYOUT` and the saved command line (so
   `/proc/<pid>/cmdline` is right), moves off its kernel stack when that sits where the process's
   memory goes (FEX reserves most of the top of the address space), maps everything back, raises the
   kernel's break above the saved heap and tells glibc, reopens descriptors and registers its pid.
3. Threads start with `clone` into an `rt_sigreturn` frame. glibc's tid word is set to the new tid
   and the kernel clears glibc's own exit word (a separate field in glibc 2.43, found by tracing a
   probe thread's `clone`) so `pthread_join` works.
4. All processes start together at a barrier; the shims rebuild their GPU state and the relay
   replays gamescope's Wayland state, passing on the keyboard and pointer focus the new compositor
   gives.

Pids cannot be chosen: each process sees its old ids through the pid map, which also translates the
pid arguments of raw `syscall()` calls and `process_vm_readv`/`process_vm_writev`.

What a restored process remembers about the machine is from the boot it was saved in. Anything a
preload keeps from the kernel must be looked up again when it stops matching: KGSL's device number
is given out at boot, and a process that kept the old one (`preload/drm.c`) no longer knew its GPU
descriptor after a restart, so gamescope's DRM calls reached the kernel and failed with `ENOTTY`
and no frame was shown.

A thaw that does not come up can be cancelled (the caption's Cancel after 12 s, or Back). The
session's programs are then killed, not asked to end, and the slot stays: asked to end, a Python
bundle (Decky's loader) deletes its temporary folder, which the frozen session maps.

## Freezing a thawed session again

A restored session differs from a new one in three ways the next save accounts for:

- Its root, as the app knows it, is the restore's coordinator. The coordinator names itself
  `ddroot:<pid of the restored root>`; a save reads the real root from that name and leaves the
  coordinator out.
- Its processes have new ids and see their old ones through the pid map. A save records the ids the
  programs see (it reads `tmp/.dd-pidmap`), not the kernel's.
- Each process still has its restorer's memory mapped: the tool, its libraries (a second copy of the
  preloads among them) and its heap. The restorer lists those mappings in one named
  `[anon:ddsnap-own]`, and a save leaves them out. Saved, they grew the snapshot with every round, and
  the restorer's copy of the hook was taken for the program's.
- Its programs name the session they were first started in when they ask the app for workers. The
  save keeps that number (`spawnSession` in `meta.json`), and the game id when the agent cannot
  report the focused app.

## The session's clocks

The monotonic and boot clocks are somewhere else when a session comes back: later when it was kept
for hours (periodic timers then fire for every period missed, and Wine's threads spin through them),
or days earlier when the device restarted (every deadline the programs hold is far ahead, and nothing
wakes). A restored session's clocks go on from where they stopped instead. The restore writes the
difference between what the session read when saved (`set.mono_ns`, `set.boot_ns`) and what the
kernel reads now to `tmp/.dd-clock-shift`, and the native hook shifts the clocks in every restored
process (`tools/nativeguest/hook/clockshift.c`): the vDSO's `clock_gettime` is routed through the
hook, and a seccomp filter traps the calls that take an absolute deadline on those clocks (`futex`,
`clock_nanosleep`, `timerfd_settime`, `futex_waitv`) so the hook's SIGSYS handler makes them with the
deadline moved onto the kernel's timeline. Programs started later read the file at start-up. A new
session deletes the file and has none of this.

A session saved after it was restored has threads stopped in those moved calls, which the hook marks
so its filter lets them through, and a restore makes them again as they were. The snapshot keeps the
shift the session ran on (`set.shift_ns`), and the restore moves each such deadline from that kernel
timeline to the new one (a futex wait, `clock_nanosleep` or `futex_waitv`: the kernel has rewound
each to be repeated with its arguments by the time ptrace stops the thread). Without it, after a
restart, those waits lasted as long as the device had been up before it: the agent's 100 ms sleep
(every request to the agent waited for it), Steam's job threads, and GRIS's own threads, so the game
took no pad input although the pad's reports reached it.

A restart also starts the kernel's count of dma-buf inodes again. The shim and the relay know a buffer
by that number, so they keep it together with a hash of the boot id: the buffers a session had before
a restart are then never taken for ones made after it.

`ddsnap age <snapshot> <seconds>` makes a snapshot one whose session read its clocks that much later,
which is what a restart leaves, without restarting.

## Memory while saving and restoring

A device's low-memory killer (the Thor's kills on any critical pressure event) ends a session whose
save or restore makes memory move in a burst. What keeps that from happening:

- The shim writes each allocation's contents to a file per process under
  `/var/lib/droiddeck-snapshots/vk` (`DD_VKSHIM_STAGE`), past the page cache, and reads it back on a
  rebuild. Held in the process, a game's GPU memory existed twice during a save.
- Page files are written and read with `O_DIRECT`.
- GPU mappings keep only their place, zero pages of plain memory are left out, and pages that were in
  swap when saved are sent back there (`MADV_PAGEOUT`) as they are restored.
- When the session's processes are gone, the page cache of the files they had open or mapped is let
  go, so the memory is free before a restore asks for it.

## Known problems

- A game that needs most of the device's memory to run (Sekiro on 12 GB) does not come back reliably.
- The clock shift does not cover POSIX timers set to an absolute time, `FUTEX_WAIT_REQUEUE_PI`,
  io_uring timeouts, or what `/proc/uptime` and `sysinfo()` report.
- A snapshot whose thaw failed after its processes ran cannot be thawed again (they removed their
  temporary files).

- On the KPF the game's processes end a few seconds after about one restore in six (Steam stops
  tracking them); the cause is not known.
- In a thawed session, a program started afterwards can be reported to its parent as killed although
  it exited cleanly (the focus watcher's `mv`, on the Thor after a restart). Once, a game started
  from a thawed Steam ended a few seconds in. Not yet traced.
- Network state does not survive: a game that is online is disconnected.
- Sockets that left the session (the app's PulseAudio server, network connections) come back closed;
  clients reconnect. A game's DirectAudio connection is made to the new session's relay again and
  the relay is handed back the game's ring with the game's hello, which the relay keeps past the
  ring's end (`tools/directaudio/relay-resume.patch`). Without it the ring filled, the game's mixer
  stopped, and a video timed by the sound (Sonic Mania's intro) stood still. A game's microphone is
  not taken back.
- A restore waits up to 20 s per dma-buf no process offers, which makes a restore that went wrong
  slow.
