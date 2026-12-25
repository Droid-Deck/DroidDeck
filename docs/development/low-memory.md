# Automatic memory management

The Steam session monitor in `droiddeck-session` measures how much memory is available and how
fast it is being taken. It asks processes to compress idle memory into zRAM. Android can still
end the session if the game and its graphics allocations exceed what the device can hold.

## What the monitor measures

Each pass reads four things:

- `MemAvailable` from `/proc/meminfo`.
- The fall rate: how much `MemAvailable` dropped since the last pass, plus what the monitor
  itself freed in between, per second. A peak decays by a quarter per pass, so one burst keeps
  the monitor alert for a few seconds without holding it there.
- Memory stall: the change in the `some` total of `/proc/pressure/memory`, as a percentage of
  the time between passes. A missing PSI file reads as no stall.
- zRAM room and saving: free space on the zRAM swap devices in `/proc/swaps` after a reserve
  of two fifths of zRAM (at least 128 MiB), and the measured saving per compressed byte from
  `/sys/block/zram0/mm_stat` (bounded to 1.2:1–6:1, 2.5:1 before 64 MiB has been stored).
  Disk swap is not counted as room: paging to storage is what causes long stalls.

The monitor sleeps five seconds between passes while at least two fifths of RAM is available
and memory is steady, and one second otherwise. After first detecting a running Steam game,
it also samples once per second for 90 seconds, even while free memory is high. That gives
the existing fall-rate policy an earlier sample during startup allocation bursts. The process
scan still runs at most every five seconds; reclaim thresholds and process selection stay the same.

## Levels

| Level | Value | Meaning |
| --- | --- | --- |
| Floor | one eighth of RAM, bounded to 640–2048 MiB | Below this the system is close to killing the session. `lmkd` ended a session on a 7.5 GiB device with 490 MiB available. |
| Target | floor + ten seconds of the fall rate | Where the monitor wants available memory to stay. |
| Burst | two seconds of the fall rate, when that is at least 64 MiB and less than two fifths of RAM is available | Memory that will be taken before the next passes can react. |

The amount to free is the distance to the target or the burst, whichever is larger. Normally
only the shortfall below the floor is urgent. When memory stalls take at least 1% of the sample
interval, the monitor also looks two seconds ahead. Above the floor it counts only the part of
that projected drop that would cross the floor as urgent. At or below the floor it keeps the
larger of the current shortfall and the full projected drop.

For example, with a floor of 896 MiB and a fall of 100 MiB/s during a stall, 1,000 MiB
available leaves 104 MiB of headroom. The client can still be trimmed toward the target,
but the game and its helpers only need to cover what remains of 96 MiB after the client trim.

## What gets compressed, in order

1. The Steam client and hidden launchers, while a game is running and the client is not known
   to be in front (unreadable focus data counts as not in front), or at any time when there is
   a hard need. Without a hard need the client is left alone for 30 seconds after
   it was read back. While the running game has a window in front, every other Windows
   program the session started outside the Windows folder (a publisher launcher, its service,
   its web helper) is compressed with the client, unless it is the program that owns the
   focused window (any window of the game when the focused one is not reported). Focus is read
   again right before each of these programs is asked, and the focused process's program is
   read from its current command line, so a program that came to the front since the last scan
   is left out. If the focused process cannot be read, none of them is asked in that pass. The client group is trimmed largest first.
2. Processes of the session that loaded `libddsession.so` (the game, Wine and its services),
   largest first, for the hard part that the client did not cover. When projected need remains
   unmet, available memory is within 1.5x the floor, and the client is not in front, the same
   pass also trims session processes for the remaining projected need. One pass moves at most
   256 MiB.

Both use the preload's cold-only request (`2 <kB>`): each process pages out only memory it has
not touched recently and stops at the budget, so memory in use stays in RAM and is not read
straight back. The budget is the amount to free divided by the measured saving, limited to the
zRAM room. With less than half the floor available the request ignores heat (`3 <kB>`), moves
up to 1 GiB, and runs at most once every ten seconds.

Two things keep memory from going in and out of zRAM. The preload remembers each 1 MiB chunk
it paged out: when a quarter or more of those pages are resident again at the next visit, the
chunk is hot and is passed over for the next 64 visits, then 128, then 255. And the monitor
reads `pswpin` from `/proc/vmstat`: what was read back from swap, fading over half a minute,
is taken off what one pass may move (1 GiB in all, at most 256 MiB of it from the session). A device
whose working set does not fit therefore stops being trimmed and is left to the kernel, until
the forced level is reached.

The preload indexes the 32,768 history slots by the high bits of a multiplicative hash of
the page number. On a 4 KiB kernel, consecutive 1 MiB chunks are 256 pages apart. Using the
low bits of the product gave them just 128 starting positions with 16 probes each. After
2,048 such chunks the table could forget recently used memory even with most slots empty.

A pass that gives back less than a quarter of what the floor is short by is followed by a wait:
five seconds, doubling after each such pass up to a minute. The wait ends early when available
memory drops another eighth of the floor or reaches the forced level, and is forgotten after a
pass that gives back enough or once nothing is needed.

Requests go to one process at a time. The monitor waits for that process's acknowledgement
(the kB it paged out) before the next, reads `MemAvailable` again, and stops once the budget is
met or available memory is back at the level the pass was started for. A process that has not
started within half a second, or has not finished when the pass (client and session together)
has waited five seconds in total or six seconds have gone by since it began, is skipped for a
minute, and a late answer from it is discarded. A process is known by its number and start time, so a new process that got the
number of a skipped one is asked. Processes with less
than 8 MiB of anonymous memory are skipped. While the app pages the session out for suspend, or
reads it back on resume, it holds the monitor off with `/tmp/.dd-zram.hold`. A page-out writes
`1` into that file. A read-back writes `2 0`, which asks for nothing, and puts `0` into
`/tmp/.dd-zram.hold.<pid>` for each process it chose. A signalled process reads its own hold file
first, then the shared one, and the control file only when both are missing or empty. A trim
request the monitor wrote at the same moment cannot replace the app's, and a process that was
not chosen does not read back, even if it only now starts the page-out request it was sent
before the suspend. Both leave `2 0` in the control file before they remove the hold files, so a
request that is only delivered after that asks for nothing. The suspend page-out answers `1`
in `/tmp/.dd-zram.ack.<pid>` and a trim answers its kB in `/tmp/.dd-zram.trim.<pid>`, so the
monitor never removes or reads an answer the app is waiting for, and the app never takes a
trim's answer for its own. A trim budget smaller than a chunk covers the stretch of the chunk
that holds that many resident pages, and the next request continues from where it ended. With less than 64 MiB of zRAM room nothing is requested and the
session log says so once a minute.

With no shortage nothing is compressed. A game that fits in memory is never touched, and Steam
is no longer compressed on a timer.

## Reading the client back

Once the client has been compressed, Steam and its hidden launchers are read back in one request when the game has exited,
or the client has been in front of the game for five seconds, and at least 30 seconds have
passed since the last request, and available memory covers the client's swap plus the target
and the floor. Launchers compressed with the client stay compressed and come back on demand.
Missing or unreadable focus data never counts as the client in front. Demand
paging alone left the Steam library and menus blank for about half a minute in that case.
Suspending the session while it is asleep, hidden or the screen is off still pages everything
out, and resuming reads it back when available memory is at least twice what those processes
have in swap at that moment and, after it, 1 GiB or a tenth of RAM, whichever is larger, stays
available.

## Writing a sleeping session to storage

With the `diskSpill` session pref on, the suspend for sleep writes each preloaded process's
private memory to storage instead of zram (request `4`). Only the AArch64 preload does this; the
x86_64 and i386 preloads take request `4` as a page-out to zram. The preload's worker starts a helper
process that shares the process's memory, stops every other thread with ptrace (which also holds
threads that block every signal, as Mesa's queue threads do, and which `SIGCONT` does not undo),
writes readable private anonymous memory to an unlinked file next to the control file, drops it,
and answers the kB it wrote in `/tmp/.dd-zram.ack.<pid>`. Regions registered with userfaultfd,
locked or I/O memory and the preload's own memory stay. The app adds one to
`/tmp/.dd-zram.resume` before it continues any process; the helper then reads everything back
(through `/proc/<pid>/mem` where the pages are not writable), answers `/tmp/.dd-zram.restored.<pid>`
and lets the threads go. A process that cannot be traced, or whose spill wrote nothing, answers `0`
and pages out to zram instead. A helper that ends before it puts everything back takes the
process with it, and a restore that fails kills the process without answering.

The request carries the resume count it was asked under (`4 <count>`), and the restore marker names
that count, so a late marker from an earlier spill cannot complete a later one. A request that
reaches the handler after a resume has moved the count is dropped, and one cancelled by a resume
answers `-2`. The app keeps asking resume until every spilled process has its marker: a resume whose
count cannot be written, or whose restore does not finish, leaves the session held and is retried with
growing delays (five attempts, starting at five seconds). A process that ended without its memory
back is counted as lost: the resume finishes, but the session stays reported as failed, because no
retry can bring that memory back.

On an AYN Thor with Bully at its menu, 30 processes wrote 1,227 MB in 2.1 seconds and read it
back in 1.3 seconds; system anonymous memory fell from 2.53 to 1.21 GB while asleep.

## Threads

When a worker can be started, page-out runs outside the game's threads. The preload's signal
handler starts a `zr-worker` thread for the request, which does the `madvise` calls and exits once no request
is left, so a process that is not paging out has no thread the preload added. Programs that
check they are single-threaded before they fork or call `unshare(CLONE_NEWUSER)`, such as
Chromium's zygote, keep working. The worker is a bare `clone` with the flags of a normal
thread, on a stack the preload maps itself, and makes only raw system calls, so starting it
from the signal handler is safe and seccomp filters that only allow thread clones accept it.
Because those calls bypass the native userland hook (Run without proot), which maps guest paths
only inside libc, the preload adds `DDNATV_ROOT` to `/tmp/.dd-zram` and its hold, trim and ack files
once at startup. Without it, no process of a native session installed the handler and every
request was ignored. A
process that has a single thread, or whose signalled thread added a seccomp filter after the
process started, as browser sandboxes do, gets no worker. When there is no worker, the process trims inline in steps of at most 32 MiB per request and
looks at no more than 512 MiB of its address space each time. The page-out for a suspend and the read-back
after it are not limited there: they run once, while the process is being stopped or
started, and cover all of it. The monitor is a
shell loop in the session, outside every game process.

The session log gets a line once at least 16 MiB has moved since the last one, at most every
five seconds:
`memory: available N MB, falling N MB/s, compressed N MB of the client and N MB of the session`.

No root settings, swap sizes, compression algorithms, Android process priorities or
game-specific settings are changed.

## Why two fifths of zRAM stays free

Some device makers' memory managers judge pressure by the share of swap that is free, not by
available RAM. One measured on a 16 GB phone (Android 17) treats under 30.5% free swap as
critical (35% on 4 GB models) and then kills the largest app process outright: Android records
`ApplicationExitInfo` reason `OTHER KILLS BY SYSTEM`, subreason `KILL PID`, and the game dies with
`SIGKILL` while RAM is still available. With a reserve of one eighth, compressing the client took
free swap to 21% during a load and the 2 GiB game process was killed. With a reserve of two
fifths the monitor sizes each pass from free swap at the start of the pass, so it only compresses
down to two fifths free as measured then. That leaves a margin for the game and the system and
still leaves three fifths of zRAM for the client. It does not stop
other swap use from crossing those lines: a game and launcher with enough memory of their own can
still take free swap below 30.5% on such a device.

A forced pass keeps the same reserve. An exception that let it compress the client down to one
eighth was tried on a 7.5 GiB device with zRAM filled past three fifths before the game started:
the session ended after about the same amount of extra memory use with and without it.

## Measurements behind the levels


Continuing an existing Caravan save reproduced a whole-session low-memory kill with the
pressure helper running. Android recorded `ApplicationExitInfo` reason `LOW_MEMORY`, and
`lmkd` killed the foreground app with `oom_score_adj=0` because the device was not responding.
The last half-second sample before the kill still had 2,172,612 KiB swap free. Over the
captured interval, system unevictable memory grew from 1,955,932 to 3,236,276 KiB and shmem
from 1,690,276 to 2,965,900 KiB, while the game's private swap reached 1,916,136 KiB. The
pressure helper found the launcher already largely reclaimed: its first request at Continue
reduced aggregate launcher RSS only from 263 to 255 MiB and backed off. Thus launcher reclaim
does not resolve this load failure, and this run did not exhaust swap. The unevictable/shmem
growth needs allocation attribution before treating it as a driver or GPU-memory diagnosis.

Measured on a Retroid Pocket Duo (7.5 GiB, kernel 6.6, 6 GiB lzo-rle zram plus a 4 GiB swap file)
entering the world in World of Warcraft: Forever, one run each:

| | No session page-out | Session compressed at character select |
| --- | --- | --- |
| available before Enter World | 1,569–1,800 MiB | 2,329 MiB |
| game resident / in zram before Enter World | 1,919 / 13 MiB | 409 / 1,523 MiB |
| GPU (KGSL) memory during the load | 0.97 → 1.99 GiB | 0.96 → 1.99 GiB |
| lowest available | 491 MiB | 623 MiB |
| result | `LOW_MEMORY` kill of the whole session 58 s after Enter World | in the world at 35 FPS after three minutes |

The killed run had 7.4 GiB of swap free at the time: reclaim did not keep up with the GPU
allocation, not swap capacity. Little Nightmares at the same settings compressed from 1.41 GiB to
0.25 GiB resident in 2.6 seconds (1.1 GiB stored in about 0.5 GiB of zram) and read back 70 MiB in
the following minute at its menu and 440 MiB while loading the next area; frame rate stayed at
44–46 FPS with one or two short frame-time spikes. These are single runs, not averages.

Without root an app cannot write its memory cgroup's `memory.reclaim` (owned by `system`),
`process_madvise` on another process returns `EPERM`, `PAGEMAP_SCAN` is absent before Linux 6.7,
and KGSL's per-process GPU reclaim `state` is root-only. Page-out therefore runs inside each
process through the preload, and GPU memory itself cannot be compressed from userspace.

## Read-back after a suspend

A hidden or screen-off suspend pages the session out before it stops it. After the resume, the
processes that were paged out are read back largest first, as long as their swap fits the
budget: half of `MemAvailable`, while leaving the larger of 1 GiB and a tenth of RAM available.
Only the chosen processes get a read-back request. Processes that do not fit keep their memory
in zram and fault it back on demand, so one large process no longer stops the read-back of every
other one.

## CRAM and the bounded pager experiment

[Meta's CRAM proposal](https://lpc.events/event/20/contributions/2424/) uses memory compression
hardware to allow byte/cacheline reads without software decompression faults. A userspace
software pager cannot reproduce that hardware property. This is separate from Valve's device
memory cgroup prioritization work.

`tools/experiments/anonymous-memory-pager.c` is an opt-in feasibility probe, not a preload or
runtime component. Build it for the guest architecture with a Linux compiler:

```sh
cc -O2 -Wall -Wextra -Werror -pthread tools/experiments/anonymous-memory-pager.c -ldl -o /tmp/anonymous-memory-pager
/tmp/anonymous-memory-pager 64
```

It requires `liblz4.so.1` and `UFFD_USER_MODE_ONLY`. The requested arena is bounded to
1–256 MiB. Half its pages contain a repeating byte and half contain pseudorandom bytes;
these are synthetic data, not a game-memory compression estimate. The probe registers only
its own arena, packs compressed or incompressible pages into a separate store, discards the
original physical pages, then restores them on demand with `UFFDIO_COPY`. It checks the full
checksum and subsequent writes. A separate child checks kernel access to an evicted buffer.
The compressed store is retained until the probe ends; this is one eviction/restore cycle,
without hot/cold selection, concurrent eviction, lifecycle hooks or game integration.

On the Pocket FIT Elite's Android 6.6.82 kernel, tested from DroidDeck's unprivileged guest:

| Measurement | Result |
| --- | --- |
| unrestricted `userfaultfd` | `EPERM` |
| userspace-only creation and API negotiation | available |
| arena / compressed payload | 64 MiB / 33,767,424 bytes |
| process RSS before / after eviction | 68,864 / 36,340 KiB |
| restored pages / checksum / writes | 16,384 / intact / intact |
| resident scan / compress and evict / faulted scan | 46.851 / 17.289 / 446.524 ms |
| kernel pipe write from evicted buffer | `EFAULT` |

These timings include the full checksum scan and are one synthetic run, not a comparison
against zram or a game-performance result. The normal unrestricted pager interface was denied;
`/dev/userfaultfd` was also inaccessible. The kernel-access result is a hard integration
constraint: a transparent heap-wide pager cannot assume every access comes from userspace.
Wine/FEX signal handling, syscall buffers, shared and GPU memory, mapping changes, concurrent
writes and allocation overhead would all need a correctness design before enabling such a
pager in a real game. The experiment is deliberately excluded from runtime builds.

## Android's low-memory killer and GPU memory

On the AYN Thor (Snapdragon 8 Gen 2, 12 GB, Android 13) the session was killed while a game loaded
and while a frozen session was thawed, with gigabytes of memory available. The cause, from the
vendor `lmkd` source (CodeLinaro `platform/system/memory/lmkd`, the `LA.QSSI.13.0` branches; the
device's binary carries the same log strings) and from `/proc/zoneinfo` and `/proc/vmstat` on the
device:

- Free memory sits in the Movable zone (3.1 GB free of 4 GB). The Normal zone, which every
  allocation that cannot move must come from, holds about 80 MB free of 7 GB, with 53 MB between its
  min and high watermarks. GPU memory (KGSL) cannot move.
- `lmkd` leaves a zone out of its count once reclaim has skipped that zone's pages (`pgskip_*` in
  `/proc/vmstat`). A reclaim for the Normal zone skips Movable pages, so `lmkd` then sees only the
  Normal zone and calls the device low on memory.
- A critical event (a PSI `full` stall of 70 ms in a second, or four medium events in a row that
  each saw direct reclaim) with that watermark breached kills from `oom_score_adj` 1000 down to 50,
  the heaviest process of each level first, one every 100 ms while it lasts. A compaction stall with
  the watermark breached kills down to 100.
- The app and its workers are at 0 while the session's activity is the top one. With the second
  screen's own launcher focused they are at 50 (a visible activity with a foreground service that
  was on top), inside the range the critical event kills. An app cannot keep 0 without the focus.
- The event's first victims include that launcher (100). Android restarts it on its screen and it
  takes the focus about 0.5 s later, which drops the session to 50 and gets it killed about 0.3 s
  after that. While the session runs and memory stalls (PSI `full` avg10 of 0.5 or more), the
  session's activity therefore moves its task back to the front whenever it loses the focus, at
  most once every 250 ms. It does not while the session is in picture-in-picture or the session's
  typing window holds the focus, and leaves the focus alone when memory does not stall.
- That stall test misses it on the Thor: the focus goes about 35 ms after the launcher is killed,
  before it restarts, and the session dies 100 to 200 ms later, while `full` avg10 reads under 0.5.
  When one of DroidDeck's pages covers the second screen (a companion, the stats), nothing there can
  take the focus on purpose except a touch on that page, since the page lies over every activity
  on that screen. So while it covers the screen and has not been touched for 1.5 s, the session
  takes the focus back at once whatever the pressure.
- A touch on that page moves the focus too, to the launcher underneath, and the session used to get
  it back only when the page closed, which with a companion is the end of the game. It now takes it
  back 0.4 s after the touch, unless the touch put the cursor in a text field there or the page is
  the terminal.
- Taking the focus back still leaves a gap: the workers stay at 50 for about 80 ms after it, and
  lmkd killed them there. So while a page covers the second screen, a transparent DroidDeck activity
  (`KeepTopActivity`) sits on that screen under it. A killed launcher then restarts below it, the
  focus stays with DroidDeck, and a touch on the page that moves the focus moves it to DroidDeck,
  so the app stays at 0 throughout. The activity takes no touches or focus of its own, and it goes
  when the page closes, the session leaves the front or goes into picture-in-picture, so the
  launcher there and apps opened over it are never covered. This guard was tried once before and
  dropped for three side effects: it swallowed touches meant for the launcher, apps that track the
  top activity of that screen saw it, and the Thor played the game at the bottom screen's volume.
  The first two came from leaving it up without a page over it.
- The Thor's Game Assistant plays every app with a task on the second screen at that screen's
  volume, unless the app holds the audio focus it asked for while focused on the first screen. On
  devices with the Game Assistant the session therefore asks for transient audio focus (game usage,
  so music from other apps is ducked rather than stopped) when it comes to the front with a page
  up, keeps it until it leaves the front, and only then raises the guard.
- With no page up, an app on the second screen (Cocoon, a browser) takes the focus when it is
  touched, and the session drops to 50 for as long as it keeps it. On the Thor lmkd killed a session
  there 2.5 minutes after a touch on Cocoon. The session now takes the focus back 5 s after such a
  touch. A touch on that app within 10 s of that means it is being used (a keyboard open there
  closes when the focus leaves), so it then keeps the focus until the session is next in front.

What a game does to the zone, measured with a probe that takes GPU memory through the same ioctl:

| GPU memory taken | Reclaim stalls (`allocstall_normal`) | Normal zone free afterwards |
| --- | --- | --- |
| 256 MB in 4 MB objects, as fast as it goes (79 ms) | 196 | 11 MB |
| 512 MB in 4 MB objects, 2 ms apart (1.15 GB/s) | 1, and 19 compaction stalls | 23 MB |
| 512 MB in 4 MB objects, 5 ms apart (580 MB/s) | 0 | 95 MB |
| 512 MB in 1 MB objects, 1 ms apart (670 MB/s) | 0 | 132 MB |
| one 256 MB object, after 256 MB was taken in steps and freed 200 ms earlier | 0 | 89 MB |

A thaw of Trails in the Sky takes 1.4 GB of GPU memory in 1.3 s.

`preload/kgslpace.c` therefore holds a process's GPU memory growth to 480 MB/s after a 48 MB burst.
Before an object larger than 12 MB it takes 192 MB (or the object's size) in 2 MB pieces at
320 MB/s, gives them back and waits 150 ms (the driver frees on a worker), so the object and those
after it find the zone free. It does not do that with less than 1.5 GB available. It is on only in a
session with snapshots on (`DD_SNAPSHOTS=1`); any other session allocates as it always did.
`DD_KGSL_PACE=0` turns it off there too. The Steam client, its webhelper, Gamescope and Xwayland are
not paced while they draw: they allocate on the thread that draws, so emptying ahead of one Big Picture
hero image held the next frame for about 850 ms (AYN Thor, 1080p: 1-2 presses in 20, none with pacing
off). A thaw's rebuild of their GPU memory runs on vkshim's control thread and is still paced.

File reads fill the same zone: page cache comes only from the Normal zone, and kswapd keeps that
zone's free pages near its high watermark. Skyrim's launch and save load on the Thor read about
1 GB/s, which brought the critical event and killed the session at every launch until the cache was
dropped by hand first. `PageCacheTrim` drops the page cache of the session's big files
(`fadvise(DONTNEED)` on every file of 8 MB or more under the guest tree and the game storage) once
the cache has grown 256 MB since the last trim, polling every 0.5 s. Each trim gives the zone back
as many free pages as it drops. MemFree is no guide: it counts the Movable zone, and a session was
killed in a load with 3.7 GB of it free. The files are listed when the session starts: the guest
tree holds over half a million entries and takes 15 to 20 s to walk, so a list made on demand left
the first trim 40 s late. The walks run on their own thread, so a trim never waits for one, and
files a later walk finds are advised as soon as it ends. Android's storage service does most of a
card walk's work, at normal priority and on the cores of the thread that walks: about 0.85 of a core
for 48 s on the Thor. When the card is listed again, that thread is therefore bound to cores that
neither "Game cores" nor a game's own `DROIDDECK_GAME_CORES` gives to a game, or to such little
cores if games may use every core. Only the saved settings count: `DROIDDECK_GAME_CORES` in a game's
Steam launch options reaches the game, but not the app. With the list ready a trim takes 0.1 to
0.4 s. Trimming makes the critical event rarer; it cannot stop every one in a 1 GB/s read.
