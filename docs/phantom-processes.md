# Android's child-process limit without developer options

Research log for removing DroidDeck's requirement to turn off "Restrict child processes" (or run
`settings put global settings_enable_monitor_phantom_procs false` over wireless ADB). The goal:
Android must not kill a Steam session for having too many Linux processes, and the user must not
need developer options.

Status: **working on the AYN Thor (Android 13).** With Android's limit on and no developer option,
a Steam session with a game running keeps 12 processes in the app's counted cgroups (63 without
this work), and Android killed nothing in minutes of forced scans. DroidDeck's Setup reports the
limit as handled and no longer blocks Steam. Both counting gaps below are in identical code on
Android 12 through 16; a stock Android 14+ phone is still to be tested. The experiments are in
`tools/phantomlab` (see the end).

## How Android counts and kills

Source: `frameworks/base/services/core/java/com/android/server/am/PhantomProcessList.java`
(android12-release to android16-release and main; the parts below are unchanged across them).

1. **What is counted.** For every app process AMS knows (`mPidsSelfLocked`),
   `lookForPhantomProcessesLocked(app)` reads
   `/sys/fs/cgroup/uid_<app.info.uid>/pid_<pid>/cgroup.procs` (`/acct/...` on cgroup v1). Every
   pid listed there other than the app process itself is a "phantom process". `cgroup.procs`
   lists thread-group ids, so threads never count.
2. **What is skipped.**
   - `if (app.appZygote || app.isKilled() || app.isKilledByAm()) return;`. `appZygote` is true
     for uids in `FIRST_APP_ZYGOTE_ISOLATED_UID..LAST_APP_ZYGOTE_ISOLATED_UID` (90000–98999),
     i.e. every process forked from an app zygote (`ProcessRecord` constructor).
   - A pid that is itself an app process (`mPidsSelfLocked.get(pid) != null`).
   - A pid whose `/proc/<pid>/cmdline` cannot be opened, whose uid cannot be read, or for which
     `pidfd_open` fails. These only happen once the process is gone (an empty cmdline reads as
     `""`, not `null`, so it is still counted).
3. **When.** Only after AMS refreshes CPU stats (`AppProfiler.updateCpuStatsNow` →
   `updateProcessCpuStatesLocked`), at most every 5 s (`MONITOR_CPU_MIN_TIME`), and only when
   something asks for it: activity and process lifecycle events, mostly. Also from
   `setProcessGroupForPhantomProcessOfApp` when an app changes scheduling group. A new phantom
   schedules `trimPhantomProcessesIfNecessary`.
4. **The kill.** When the device-wide total exceeds `max_phantom_processes` (32), phantoms are
   sorted by their app's oom adj (most important first), then youngest first, and the surplus is
   killed from the end of that list (`SIGKILL` and `killProcessGroup`): the least important app's
   oldest processes go first. As the foreground app, other apps' phantoms go first, so the
   practical budget is our own 32, and of ours the **oldest** die first: the session's PipeWire,
   D-Bus and Steam itself, not the game that pushed the count over.
5. **The second killer.** `ActivityManagerService.updatePhantomProcessCpuTimeLPr`: when the app is
   at `PROCESS_STATE_HOME` or below (backgrounded, no foreground service) and a phantom used
   "excessive" CPU, `killPhantomProcessGroupLocked` kills every phantom of that app **and the app**.

`settings_enable_monitor_phantom_procs=false` (the developer option) switches off both on Android
12L and later; Android 12 does not have the setting, and there only the `device_config` limit below
applies. Raising
`max_phantom_processes` through `device_config` (shell only) avoids only the first: the
excessive-CPU check still runs while monitoring is on.

Today an idle Steam session is about 30 processes and a session with a game about 45 (#566, #575).

## Gap 1: an isolated process's children are never counted

Two independent reasons, either of which is enough:

- **Wrong cgroup path.** The path is built from `app.info.uid`, the *package's* uid (10148 here),
  but an isolated process runs as its own uid (99000+ for `android:isolatedProcess`, 90000+ from an
  app zygote) and its cgroup is `uid_<isolated uid>/pid_<pid>`. The lookup finds nothing
  (`FileNotFoundException`, logged only with `DEBUG_PROCESSES`) and the process is skipped.
- **App zygote skip.** Processes forked from an app zygote (`android:useAppZygote="true"`) are
  skipped outright by the `app.appZygote` check, by design ("doesn't have its own acct entry").
  This one survives even if Google fixes the path.

Measured with `max_phantom_processes=4` and monitoring on, children killed by Android:

| Where the children were forked | Children | Thor (Android 13) | Emulator (Android 15) |
|---|---|---|---|
| Main app process (control) | 10 | 6 ("Trimming phantom processes") | 6 |
| plain `isolatedProcess` service (uid 99000+) | 10 | 0 | 0 |
| `isolatedProcess` + `useAppZygote` service (uid 90000) | 40 | 0 | 0 |

`cgroup.procs` of `/sys/fs/cgroup/uid_90000/pid_<service>` held all 41 pids the whole time; the
phantom list (`dumpsys activity processes`, "All Active App Child Processes") only ever showed the
main process's children. With the limit at 4, the Thor also trimmed another app's `logcat` child,
as expected for the device-wide count.

## Gap 2: a process that execs in place is an app process, not a phantom

An `android:process` service process can `execve()` a Linux program in place. If it first clears
`FD_CLOEXEC` on its binder fd, the binder node stays alive, so AMS never sees the process die. The
pid stays in `mPidsSelfLocked` and is never counted. Its own children are counted as usual.

Same results on the Thor and the emulator:

| Worker `:wN` | Result |
|---|---|
| exec `/system/bin/sleep`, binder fd closed by exec (control) | "has died" at once; AMS restarts the service |
| exec `/system/bin/sleep`, binder fd kept | stays `fg`/`(service)` while bound; survives a density change, `am send-trim-memory`, Home/back cycles |
| exec `sh` forking 6 `sleep`s, binder fd kept | `sh` not counted; its 6 children counted (2 trimmed at limit 4) |
| guest exits (killed) | AMS logs "has died" and removes the cgroup, as for any app process |

Calls AMS makes into the process after the exec fail cleanly: the kernel logs
`binder_alloc_buf, no vma` and AMS gets `DeadObjectException` ("Failed for dead process.
ClientTransactionItem=ConfigurationChangeItem", "Remote exception" for trim). Nothing kills the
process for it. It is frozen like any cached process when the app goes to the background without a
foreground service.

## What else was tried

| Idea | Result |
|---|---|
| Move a process to another cgroup (`cgroup.procs` of root, of `uid_N`) | `EACCES`: dirs are `system:system 0775` and SELinux denies `cgroup_v2` writes to apps |
| Make a sub-cgroup under our `pid_N` (children of a sub-cgroup are not in its `cgroup.procs`) | `EACCES` |
| `clone3(CLONE_INTO_CGROUP)` | apps cannot open `/sys/fs/cgroup` (SELinux `read` denied) |
| `unshare(CLONE_NEWUSER)` / `CLONE_NEWCGROUP` | `EINVAL` (no user namespaces in GKI) / `EPERM` |
| Empty `/proc/<pid>/cmdline` | read as `""`, still counted; changing it needs `PR_SET_MM` (`CAP_SYS_RESOURCE`) |
| Run "processes" as threads (`CLONE_THREAD`) | only with a shared address space; Steam, Chromium and Wine rely on real processes |
| More `android:process` services hosting the tree | each process's children are still phantoms; only the process itself is free (Gap 2) |
| Rely on kill order | we are the foreground app, so our own newest processes die first |

## What an isolated process can do

Measured from both isolated variants (domain `isolated_app`) against the normal app
(`untrusted_app`), with fds created by the app and passed over binder:

| | app | isolated |
|---|---|---|
| `fork` | ✅ | ✅ (children uncounted) |
| `execve` of an executable in the APK's lib dir (as `libddexec.so`) | ✅ | ✅ |
| `execve` of `/system/bin/*` | ✅ | ✅ |
| create `AF_INET` socket | ✅ | ❌ `EACCES` |
| `connect`/`send`/`recv` on a TCP or UDP socket the app created | ✅ | ✅ (policy: "network sockets received over IPC") |
| read/write a passed unix stream socket / pipe | ✅ | ✅ |
| `open()` an app data file by path | ✅ | ❌ `ENOENT` (not mounted) |
| read/write/`mmap` a passed app data file | ✅ | ✅ |
| `mmap(PROT_EXEC)` of a passed app data file | ✅ | ❌ `EACCES` |
| receive a passed directory fd | ✅ | ❌ (binder refuses the transaction) |
| `mmap(PROT_EXEC)` of a memfd, anonymous RWX (JIT) | ✅ | ✅ |
| GPU device (`/dev/kgsl-3d0`, `/dev/mali0`) | ✅ | ❌ (`neverallow`, also for passed fds) |
| signal or read `/proc` of the app's processes | ✅ | ❌ (`EPERM`, `EACCES`) |

This table is the emulator (stock, enforcing policy). **The Thor's ROM runs `isolated_app`
permissive** (every isolated denial logs `permissive=1`; `untrusted_app` is enforcing): there an
isolated process could also create inet sockets and open `/dev/kgsl-3d0`. That is an AYN quirk and
must not be relied on; design for the enforcing column.

Isolated processes can talk to each other through abstract unix sockets. Everything else in the
app's world (files, sockets to the app's servers, the GPU) has to be brokered through fds.

## Routes

### A. An isolated tier for everything that does not touch the GPU

Run a session's GPU-free processes inside one app-zygote isolated service; their whole fork tree is
invisible. Needed:

- **Loader:** `libddexec.so` already starts programs without the kernel loading them; it would take
  its ELF from an inherited fd and copy segments into anonymous or memfd memory, since isolated
  processes cannot map app files executable. A broker can hand out one sealed memfd per library so
  pages stay shared.
- **File broker:** the native hook already funnels path calls through `rewrite_path`; in the
  isolated tier those calls become requests to a broker in the app, which opens the file and returns
  the fd. Directories cannot be passed, so `opendir`/`getdents` are served from listings.
  Raw syscalls (Wine's preloader, FEX internals) need a seccomp `SIGSYS` trap, which the hook
  already uses for Android's own filter.
- **Sockets:** `socket(AF_INET*)` → broker-created socket; then the process connects itself.
  Unix sockets between isolated processes become abstract sockets; connections to servers in the
  app (compositor, PipeWire, VkBridge) are connected by the broker.
- **No signals across the boundary:** a process and everything it signals or ptraces must be on the
  same side. Wine's processes all depend on `wineserver` signalling them, so Wine stays with the game.
- **GPU:** only through a remoting layer such as VkBridge (already used on Mali), never directly.

Candidates for the tier: the Steam client and its web helper's renderer/utility processes (with
the web helper's GPU work remoted or in software), the session scripts, D-Bus services, PipeWire
helpers, Python daemons. A cross-tier launch (Steam starting the game's `reaper`) runs through the
broker, with a small stand-in process left in the tier for Steam to wait on. Stand-ins are free
there.

### B. Exec-in-place workers for long-lived processes

Declare a pool of `android:process` services (`:g0`…`:g127`). Each long-lived program runs as the
main process of one worker (Gap 2): full app privileges, direct GPU, normal signals and `/proc`
(same uid and SELinux domain), and the app hears its exit through binder death. Costs and limits:

- A worker is a zygote fork (~100 ms); a pre-started pool removes the wait.
- Only the worker's main process is free; its children count. So each long-lived program must be
  started in its own worker, not forked by its parent.
- Programs the app or the session script start and do not wait on (Xwayland, D-Bus, PipeWire,
  helpers, `wineserver -p`) can move with a `droiddeck-spawn` client and no other change.
- A program another guest forks and waits on (Wine's processes, Steam's children) needs the hook to
  hand the exec to a worker and translate the pid for the parent: `wait4`, `kill`, `/proc/<pid>`,
  `SIGCHLD`. All app processes share zygote's session (sid 0, pgid of zygote), so `setpgid` and
  process-group signals across workers are possible.
- Relies on AMS never pinging a process; today it only sends oneway calls that fail harmlessly.

### Measured on the Thor: a real session

An idle Steam session (Big Picture at the library, Decky on, 0.7.11 / main `b08d8e8e1`) holds
**48 counted processes** in the app's cgroup, well past 32 before any game starts:
9 bash, 6 python3, 5 dbus-daemon (with the portals and at-spi under the session bus), 4 Decky
PluginLoader, 4 steamwebhelper, 2 Xwayland, gamescope and its reaper, PipeWire and WirePlumber,
Steam, the clipboard bridge, and the app's own logcat, PulseAudio and audio relay.

Prototype of B on this branch (`runtime/GuestWorkers.kt`, `droiddeck-spawn`, `dd_spawn` in the
session script; `DD_SPAWN_DAEMONS=0` turns it off): 24 `:gN` worker services, a spawn socket in the
app, and the session script starting the clipboard bridge, the system bus, login1 and the session
bus through it. Result:

- Each of the four runs as its own app process (`/sys/fs/cgroup/uid_<app>/pid_<worker>` with one
  process). login1's sleep handshake, NetworkManager (state 70, full connectivity) and the Steam
  library all work.
- Counted processes: **45** instead of 48. The session bus took its 9 activated children with it, so
  they are still counted, under its worker.

So starting top-level daemons in workers is not enough. What is left is the processes other
programs start. Of the 47 counted processes in that session, **40 are exec'd programs** and only 7
are forks without an exec (the session script's `( … ) &` subshells). A handoff inside the native
hook, at `execve()` in a forked child, could move all 40, leaving about 7 counted at idle. That needs
the pid translation described in B (the parent keeps the forked pid; `wait4`, `kill`, `SIGCHLD` and
`/proc/<pid>` go to the worker's process).

### Handoff in the native hook (prototype, on this branch)

`tools/nativeguest/hook/handoff.c`. At `execve()` in a forked child, a program named in
`DD_HANDOFF` is sent to the app's spawn socket instead of exec'd: the request carries argv, the
environment, the working directory and every inheritable fd with its number, and a worker execs
the program with those fds in place. The child records "my pid is now worker pid P" in a memfd
table its parent created, and exits. In the parent, `wait4`/`waitpid`/`wait`/`wait3`/`waitid` and
`kill` treat the forked pid as P until P exits. P's hook writes its exit status into the table; for
a program that ends without `exit()` (a signal) the app writes a report tagged with the child it is
for (from `ApplicationExitInfo`), which the parent's hook takes once P is gone, and sends the parent
`SIGCHLD`. Only the hook moves an entry to "exited", by compare-and-swap. A launch takes three
answers: the hook's "go" once it has P's pid, the worker's answer to the app's commit, and the
app's "ok" once the worker runs the program; without any of them the program runs locally instead,
never twice. The child's side is
vfork-safe (Python's subprocess execs under `vfork`). Details that mattered:

- **Scripts:** the list also matches the `#!` interpreter (`python3` for `droiddeck-agent`).
- **Exec chains:** a forked child that first execs a wrapper (`env`, `taskset`, a shell script,
  Wine re-executing itself through `wine-preloader`) keeps its parent's table fd across the exec,
  so the wrapper's own exec can still be handed off.
- **Not handed off:** Steam and the web helper's browser process (gamescope finds a window's app by
  walking its process's parents) and its utility processes (the client refuses its transport —
  "no transport is available" — from processes that are not its children). The web helper's
  renderers hand off fine.
- **Game windows outside the reaper:** gamescope finds a window's app by walking its process up to
  Steam's `reaper`, which a handed-off Wine process is not under. Proton sets `STEAM_GAME` itself
  from `SteamGameId`, but a store game's is a 64-bit id and is not set: Splinter Cell (Ubisoft)
  ran without ever taking focus. The agent now tags such a window from its process's `SteamAppId`
  also on the arm64 client.
- One-shot programs cost a worker start (~100 ms) each, so the list names long-lived programs only
  (`xprop+-spy`: `name+prefix` matches only when an argument starts with prefix).
- **Near the limit, a shell's children too.** Once 20 of the app's processes are counted (the hook
  counts them in `/proc`: this uid's processes in an app process's cgroup other than that process),
  a child of `bash`, `sh`, `dash`, `zsh`, `ksh`, `fish`, `make` or `xargs` is handed off even when
  it is not listed. Those parents wait with `wait()`, which the hook answers; Qt's `QProcess` and
  other parents that watch a child by pidfd or `/proc` would see the forked child end at once, so
  their children stay. A job in the foreground of its controlling terminal (`TIOCGPGRP` on
  `/dev/tty`, whatever its standard fds are: `cmd | less`, `less < file`) stays too: a handed-off
  program has no controlling terminal, so `/dev/tty`, ^C and job control would miss it. A job a
  shell with job control runs (any process group other than the shell's, `cmd &` in an interactive
  terminal, each member of its pipeline) stays as well: the shell waits for its stops and continues,
  which happen to a handed-off program's worker and never reach that wait. A job started with `&`
  from a shell without job control (a script, `bash -c`) runs in the shell's group reading
  `/dev/null`, and goes. Steam's client and launch chain (`steam`, its
  web helper, `droiddeck-steam-x64`, `reaper`, `steam-launch-wrapper`, `pw-audio-namespace`,
  gamescope, anything under `Steam/`) never go this way. In the desktop
  session (KDE Plasma, 17–19 counted at rest), a Konsole running 40 `sleep 600 &` jobs peaked at
  61 counted and lost 27 processes to Android's limit (Konsole, D-Bus, the portal) before this, and
  at 20 with no kills after. Still counted, and not handed off: a terminal's foreground jobs (a
  `make -j` and its compilers) and the D-Bus daemon's activation helpers (forks that never exec).
- **The desktop.** Plasma's own programs are listed (`startplasma-wayland`, `plasma_session`,
  KWin, `kded6`, `ksmserver`, `plasmashell`, PowerDevil, KDE Connect, the KIO workers, the D-Bus
  activated portal, dconf and activity manager) along with DroidDeck's desktop helpers. Discover's
  update notifier, GeoClue's demo agent and the global-menu proxy are off in the user's Autostart.
  A program a desktop launcher starts (`DD_HANDOFF_LAUNCHERS`: Plasma's shell, KRunner, Dolphin)
  goes to a worker when it is a plain fork and exec: in the launcher's process group and session,
  with no controlling terminal. Those launchers are Qt programs, which wait with `waitpid()` once
  the hook has taken their pidfds away. A terminal's shell (its own session and terminal) stays.
  Firefox runs with fission off, at most two web content processes and no crash helper. The
  desktop and its apps use about 80 workers with Steam and a game running, hence 128.

  Counted children on the Thor (main: the session as #3338 and #3594 left it):

  | | main | this |
  |---|---|---|
  | desktop at rest | 30 | 0 |
  | Dolphin, Konsole, Firefox, Kate and System Settings open | not measured (49 on a Pocket FIT without Firefox, the terminal running 40 jobs) | 7 |
  | those, the desktop's Steam client and Bully running | not measured | 20 (30 with 64 workers: Wine's services were refused one) |

  With Bully running, six scans forced with the stock limit of 32 killed nothing. What stays
  counted then: Steam's client and launch chain (10), Firefox's helpers (6), Konsole's shell,
  Proton's script and `wineserver`.

**x86-64 programs are not handed off.** A program FEX runs is started as FEX itself
(`/proc/self/exe` with the program in its arguments), which the list does not name, and FEX's forks,
waits and kills go past the hook. So an x86-64 Proton or Steam client keeps all its processes
counted. On an AYANEO Pocket Nova (Android 13, limit 32), Dead Space 2 on DroidDeck-Proton 11-19.1
x86-64 passed the limit while starting: Android trimmed Steam and two web helper processes and the
session ended with 137. The same game on the arm64 DroidDeck-Proton 11-19.9 kept 23 counted. When a
session ends that way with the limit on, the app stops reporting the limit as handled until it is
updated.

Default list: the portals, at-spi, `python3`, PipeWire, WirePlumber, Decky's PluginLoader, the log's
`gnudd`, `xprop -spy`, the web helper's renderers, `wine`, `wine-preloader`, `wineserver`.

Wine's loader is handed off only for Wine's own programs, those whose command line starts with
`C:\windows\` (its services, `explorer.exe`, Proton's `steam.exe`). A game, its launcher and its
tools stay children of the Wine process that started them and are counted. Android samples a
worker's RSS as an app process's own, and ZTE's ROM (`DefendManagerService`, on Nubia and
Red Magic devices) SIGKILLs a non-system app's process whose last two samples, five minutes apart, are
past a size set by the device's RAM (3.2 GB at 16 GB) while the app shows no window, foreground
service or not. A game in a worker died that way six minutes after the screen went off.

Measured on the Thor, same session and game as above:

| | counted children, idle | counted, Bully (Proton) running |
|---|---|---|
| main, no handoff | 48 | 63 |
| handoff | **26** | **29** |

With the handoff on, Bully reached its menu at 30 fps, kept focus, and Steam's library, Decky, the
portals, NetworkManager/login1 and the agent all worked.

Then Android's own limit was switched back on (`settings_enable_monitor_phantom_procs=true`,
default limit 32) with the game running, and a scan was forced every 20 s for 3 minutes
(`dumpsys meminfo` refreshes the CPU stats the scan runs on; process starts and activity changes do
too, irregularly):

| | Android listed | killed | session |
|---|---|---|---|
| no handoff (`DD_SPAWN_DAEMONS=0`, same build) | 63 | **33**, oldest first: the session's bash, Python daemons, D-Bus, Xwayland, Steam, PipeWire, gamescope's reaper | FAILED |
| handoff | 27–29 (device-wide) | **0** in 9 scans | game running throughout |

### Taken further: the session itself in workers

A second round moved most of what was still counted:

- **The app's own processes:** `HostProcess.startUncounted` runs a host command in a worker with the
  same contract as `HostProcess.start` (output lines, exit code, working directory). The session
  root, the app log's logcat, PulseAudio and the DirectAudio relay use it. A worker cannot `chdir`
  before its exec, so Android's `sh` does it from an environment of its own and exports the
  program's (`env -i` cannot be used: the APK's library path contains `==`).
- **PulseAudio** closes every inherited fd at start, the worker's binder fd included, and Android
  then killed the worker as dead (the SIGKILL came from system_server's `ActivityManager` thread,
  seen with the `signal_generate` ftrace event, which shell can enable on the Thor). The daemon
  spares the fd named in `PULSE_PASSED_FD`; the worker replaces `@DDH_WORKER_BINDER_FD@` in a
  program's arguments and environment with its `/dev/binder` fd number, so PulseAudio is given it.
  Started as a normal child the token reads as fd 0, which the daemon ignores.
- **The script's long-lived subshells:** `dd_job FUNCTION` runs a function in a new `bash` that first
  loads the shell's variables, functions and options from a state file, so it is an exec'd program
  the hook can hand off (`bash+dd-job`). `$!`, `kill` and `wait` keep working. The zRAM scanner,
  the property watcher, Decky's supervisor and the request/timer loop use it.
- **The log pipeline** is `droiddeck-log-writer`, a script of its own instead of a `{ gnudd; cat; }`
  subshell.
- **gamescope, its reaper and the inner `droiddeck-session steam`** are handed off. Steam, its web
  helper's browser process and its utility processes still are not (see above).

Things this needed, found the hard way:

- **The binder fd is the worker's life.** It sits above every fd number the program gets; programs
  that close all inherited fds (gamescope) are kept from closing it (the hook's kept fds, also
  against `CLOSE_RANGE_CLOEXEC`); children never send it along with a handoff; and the hook closes
  copies in every other process (`DDH_WORKER_PID`), so a worker's exit is seen when its program
  exits. A worker that lost its binder fd was killed by Android within milliseconds.
- **A session of its own (`setsid`) for every worker.** All app processes are in zygote's process
  group, so a program signalling its group reached the app itself (the hook also refuses
  `kill(0)`/`kill(-pgid)` into zygote's group, and `kill(-1)`). `reap_orphans` in the session
  script stands down when its parent is zygote.
- **Nested handoffs** (a program in a worker handing off its own child): inherited `DDH_*`
  variables are dropped from each request.
- **Requests carry up to 240 fds,** in chunks of 60 (`LocalSocket` reads at most 64 per read), after
  the request itself; the spawn server catches everything per connection (an uncaught exception there
  took the whole app down once).
- **The table is made at a process's first fork,** not only when `DD_SPAWN` is in its environment at
  start: a shell that exports it has no sign of it in its own environment.
- **Exit status:** the program's hook records it with `on_exit` or in `_exit()` into the parent's
  table; the app's `ApplicationExitInfo` is only the fallback (signals). A program inherits its
  forked parent's ignored signals, open-files limit and umask (`DDH_SIGIGN`, `DDH_NOFILE`,
  `DDH_UMASK`).

Measured on the Thor, Bully under Proton, Android's limit on (default 32), a scan forced every 20 s:

| | counted, idle | counted, in game | killed in 3 min |
|---|---|---|---|
| main (no handoff) | 48 | 63 | 33, session failed |
| first round | 26 | 29 | 0 |
| second round | 9 | 14 | 0 |
| **third round** | **7–9** | **12** | **0** in 2 min, game kept focus |

Still counted at idle: `run_gamescope`'s subshell, Steam, its web helper's browser and
two or three utility processes, the session bus's activation babysitter and Decky's
multiprocessing child (forks without an exec). In game, also Steam's launch chain (`sh`,
`pw-audio-namespace`, `reaper`) and the `wineserver` daemon (a fork of its first process, which
lingers in its worker; see below).

### Third round

- **PulseAudio in a worker** (above).
- **`posix_spawn()`:** Python 3.13+ (`subprocess`, even with `close_fds`) and GLib's `g_spawn` start
  programs with `posix_spawn()`, whose child makes the exec system call itself, past the hook. A
  listed program is now spawned with `fork()` and the hook's `execve()`; the hook replays glibc's
  file actions and attributes in the child, and a close-on-exec pipe returns an exec error as
  `posix_spawn()`'s result. Proton's Wine and at-spi's bus came out of the count this way.
- **The table fd survives a child that closes every inherited fd** (Python's `subprocess` before
  exec): it sits at fd 800 or above and is one of the hook's kept fds. Reopening it from
  `/proc/<owner>/fd` does not work on Android (EACCES). A nonce in the table's header tells it from
  a file a program put at that number (inode numbers are rewritten by the hardlink emulation).
- **The exit status comes from the program itself.** The worker first runs a `bash` that `cd`s and
  execs the program; that `bash` closed the `DDH_TABLE` fd as someone else's table, so the
  program after it could never report, and statuses came from `ApplicationExitInfo`, late or
  unknown. The `DDH_TABLE` fd is now kept through that exec, and `_exit()` reports as `exit()` does.
- **Daemons:** Android kills every process in a worker's cgroup when the worker's own process ends
  (`libprocessgroup: Successfully killed process cgroup`). `wineserver` forks the server and leaves
  with `_exit(0)`, so the server died with it and Wine stopped with "the wine server failed to run".
  A handed-off program's process now reports its status and then stays, with no fds but the
  binder's and all signals blocked, until no other process is left in its cgroup (found through
  `/proc/<pid>/cgroup`, as `cgroup.procs` is not readable). It never does so for the processes the
  app starts itself (the session root), whose exit the app waits for. Threads that are still ending
  get up to a second; if the program keeps others running, its process ends at once.
- **Starters that exit before what they started:** a launcher's `cmd.exe` is handed off, the game it
  runs is not and lives in the worker's cgroup. Two things ended the game with the launcher. Wine's
  server probes a program that has exited with `kill(pid, 0)` and sends SIGKILL when the process is
  still there, which it is while it lingers: the process now leaves `E<pid>` with its start time in
  `/run/droiddeck-handoff-groups`, and `kill()` from `wineserver` answers `ESRCH` for it. And a
  program whose last extra thread was still ending did not linger at all.
- **`reap_orphans`** in the session script killed every process whose parent was zygote (all the
  app's workers, the session root among them) when the inner `droiddeck-session` ended in a
  worker: the guest cannot see zygote in `/proc`. It now stands down when `DDH_WORKER_PID` is
  its own pid.
- **`DD_HANDOFF_DEBUG=/path`** appends the hook's trace to a file. On stderr it broke Steam's
  login, and the trace from a game's processes went to a pipe nobody read.
- **Finding the sender of a SIGKILL:** shell can enable the `signal/signal_generate` ftrace event
  on the Thor (`/sys/kernel/tracing`), which names the sending thread; Perfetto recorded nothing
  there.
- **Ending a game from Steam** (`SteamClient.Apps.TerminateApp`, the overlay's Exit game) left Wine
  running since the first round: Steam sends SIGINT to the launch's `reaper` and its parent, and the
  reaper ends what is under it, which handed-off programs are not. Each handed-off program now
  lists itself as `P<pid>` with the process that forked its child and, for when that process is
  gone (Wine starts a process through a fork that exits at once), the worker's program it descended
  from. A signal to `reaper SteamLaunch` from a hooked process also goes, as SIGTERM for SIGINT
  (Wine takes SIGINT for a console's Ctrl+C), to the groups of every listed program under that
  reaper, all found before any is signalled.
- **Process groups:** a handed-off program runs in a session of its own, outside the group its
  forked parent's child was in. It lists itself as `GROUP.PID.START` for that group (`DDH_PGID`,
  also for the processes it forks), and the hook's `kill(-GROUP)`, `kill(0)` and `killpg()` also
  signal the groups those programs lead.
- **Tried and dropped:** handing off Steam's launch chain (`sh`, `steam-launch-wrapper`, `reaper`):
  the client tracks the process it forked, which then exits at once, and called the game closed.
  Showing a handed-off program's forking process as its parent in `/proc/<pid>/stat` and `status`
  left Steam's UI at "Loading library data": the client checks the parents of the processes on its
  IPC connections with `lsof -F R`. Only the program's own `getppid()` answers with that process
  (while it lives, then 1): the GOG launch leases the game folder for as long as the launcher, its
  parent, runs, and took zygote, which the guest cannot see, for a launcher already gone. And
  `posix_spawn()` emulation must make only
  system calls in its child (no hook wrapper takes a lock there): one Steam fork hung on a lock
  another thread held.

Quitting the game (also from Steam), stopping the session (no worker is left) and starting
again all work. Started from the front end with the limit on, Setup shows "Child-process limit
handled by DroidDeck" and Steam starts.

### The Steam session bus

The session bus must start after `DD_HANDOFF` is exported: a `dbus-daemon` started before it, and
every service it activates (the portals, at-spi, `plasma_waitforname`), stays in the count. It did
for a while (a `dbus-run-session` re-exec at the top of the session script), and an idle session on
a Retroid Pocket 6 (Android 13) counted 20. With the bus started through `dd_spawn` again, and
IBus, `pw-metadata` and its follower moved out too, it counts 6: Steam and five web helper
processes. A game on x86-64 Proton with its Wine programs then peaked at 23 to 24, where it had
passed 32 and ended the session. The stubs of handed-off programs (zombies, gamescope has two for
its Xwaylands) are not counted.

### The bionic runtime

DroidDeck-Bionic runs Wine on Android's libc, outside the glibc root, so the native hook never sees
its processes: with the handoff on, a bionic game's Wine programs (the game, `services.exe`,
`winedevice.exe`, `plugplay.exe`, `svchost.exe`, `lsass.exe`, `explorer.exe`, `rpcss.exe`) all stayed
under the worker that runs the tool's `launch.sh` and were counted. The same handoff is built into
the runtime's exec shim (`tools/bionic-runtime/handoff.c`, part of `libexecshim.so`, which every Wine
process preloads): it includes `hook/handoff.c` and `hook/kept.c` (the descriptors `close()` and
`close_range()` leave open, moved out of `privileged.c` for this) and adds what the native hook's
other parts do around them (`fork()`, `close()`, `close_range()`, `dup2()`, `dup3()`, and `exit()` for
the `on_exit()` bionic lacks). What differs on bionic:

- **bionic's `execv()`, `execvp()` and `execl*()`** make the execve system call inside libc, past an
  interposed `execve()`. Wine starts its preloader with `execv()`, so the shim defines them on top
  of its `execve()`.
- **A start through the system linker** (`/system/bin/linker64 PROGRAM ARGS`, which the shim makes
  of a dynamic program in app data, and which Wine sometimes makes itself) is listed by PROGRAM
  (`ddh_try_as()` matches one program and sends another).
- **The app starts a handed-off program from the glibc root's `bash`** (GuestWorkers), which cannot
  load the runtime's `LD_PRELOAD` and `LD_LIBRARY_PATH` (bionic libraries: "libdl.so: cannot open
  shared object file"). The request carries those two as arguments of `/system/bin/env` instead,
  which `bash` execs and which puts them back for the program; the worker's main process is the
  program all the same.
- `launch.sh` keeps `DD_SPAWN`, `DD_SPAWN_SESSION`, `DD_HANDOFF*`, `DDH_*` and `DDNATV_ROOT` (it drops
  the glibc guest's environment otherwise). The "can't open /proc/N/environ: Permission denied"
  lines its prefix checks printed came from idle workers (zygote forks, not dumpable), not from
  handed-off programs, which are readable; the redirect is now quiet.

Measured on an AYANEO Pocket FIT (Snapdragon G3 Gen 3, Adreno 750, Android 14), DroidDeck-Bionic 14.1-r67 with this shim and
launcher, handoff on, max counted in the app's cgroups:

| | Brawlhalla | DiRT Showdown | whole run | other apps' processes trimmed (limit on) |
|---|---|---|---|---|
| bionic, before | 25 | 24–27 | 28 | yes (Discord, a logcat, BatteryLog's `su`) |
| bionic, with the shim | 17 | 16 | 19–20 | none |
| DroidDeck-Proton 11-14.2 | 12–13 | 12–15 | 15–17 | none |

DiRT's benchmark held 75 fps average either way; quit through Steam, stop and restart worked with
Android's limit on, with no DroidDeck process killed. Still counted on bionic: what `launch.sh`
itself starts (the game's first Wine process, `gstag`, the wait loop's `sleep`), since Android's
`sh` has no hook, and `wineserver`'s daemon fork.

### Cost

Measured on the Thor, Bully under Proton, the handoff on (`childProcessHandoff`) against off, two
sessions each:

| | off | on, first | on, now |
|---|---|---|---|
| one program started, `fork`+`exec` of `/usr/bin/true` | 37–39 ms | 197 ms | 80 ms |
| `start steam` to READY | 14.0–14.2 s | 20.0–20.2 s | 18.2–18.5 s |
| `launch` to the game's focus | 10.1 s | 14.7–14.8 s | 11.6–11.7 s |
| in game: frames, CPU of the app's uid, `system_server` | 29.9 fps, 1.02–1.05 s/s, 21 ms/s | 29.8 fps, 1.11 s/s, 21–27 ms/s | 29.8–29.9 fps, 1.10–1.11 s/s, 22 ms/s |
| memory of the app's processes (RSS) | 3.57–3.62 GB | 3.42–3.50 GB | 3.49–3.66 GB |

Running costs nothing measurable; starting things does. A handed-off program costs a worker: a
zygote fork, its runtime (40–50 ms of CPU) and the bind, and the worker waited 100 ms before its
exec so as not to cut off its reply. Now the app closes a pipe once it has the reply and the worker
execs then, and two workers are kept bound ahead of need while a session runs (12 MB of PSS each);
four did no better. Starting a session takes about 10 more CPU-seconds (51 s against 41 s for the
app's uid), and the last 4 s come from the session script's own steps running beside the
handed-off daemons. With only the hook's handoffs off (`DD_SPAWN_DAEMONS=0`), READY came at
14.1 s: the app's own workers (the session root, PulseAudio, logcat) cost nothing there.

**In the app:** `PhantomProcessStatus.UNCOUNTED` is reported when the limit is on but the session
runs in workers (`GuestWorkers.enabled`: the native userland, Android 11+, and the
`childProcessHandoff` session preference, on by default). It does not block Steam. Turning the
preference off (`droiddeckctl prefs set session childProcessHandoff false --type bool`, with
Setup > Developer > droiddeckctl on; see `docs/agent-control.md`) brings back
the old behavior and the old requirement.

### C. Plan

1. ~~Verify both gaps on the Thor~~ done; still to do on a stock Android 14+ phone (enforcing
   SELinux, unlike the Thor) and on a Mali device.
2. ~~B for the processes DroidDeck and the session script start themselves~~ done.
3. ~~B inside the hook, with pid translation~~ done.
4. ~~The session root, its jobs, the log pipeline, the gamescope chain~~ done: 9 idle, 14 in game.
   Third round (PulseAudio, `posix_spawn`, daemons): 7–9 idle, 12 in game.
5. ~~Setup no longer requires the developer option while the session runs in workers~~ done.
6. Open:
   - ~~PulseAudio in a worker~~ done;
   - ~~`posix_spawn()` and daemons in workers~~ done;
   - `/proc/<pid>/stat` showing the virtual parent, so that Steam and its web helper can be handed
     off too;
   - ~~pre-started workers, so that a handoff costs no zygote fork~~ done: two are kept bound;
   - ~~more games and configurations~~ done on the Thor with the stock limit on, no kills in any:
     Bully on GE-Proton, Proton Experimental ARM64 and DroidDeck-Proton 11 (11–14 counted), Bomb
     Rush Cyberfunk (14), MGSV Ground Zeroes (13), Sekiro (13), zero-copy off (11), the x86-64
     Steam client under FEX (14, against 55 without the handoff), Splinter Cell through Ubisoft
     Connect (14, against 65), Star Wars: Galaxy of Heroes (EA, 14), 9 Years of Shadows (GOG, 14),
     run mode with 40 background jobs (1), the desktop at rest (17–20) and
     with a terminal's 40 background jobs (20). PRoot sessions keep the old behavior and still need
     the developer option: with the limit on, Android killed 30 of their processes and the session
     failed;
   - Wine-heavy launchers and anti-cheat;
   - a settings switch for `childProcessHandoff`.
7. A (the isolated tier) only if B stops working on a future Android; it needs a file and socket
   broker and keeps the GPU outside.

## Zombies

Every session process is a child subreaper (`tools/linuxfs/preload/subreaper.c`, so that a
double-forked Xwayland is not left to init, which some vendor kernels kill), and most programs
never wait for a child they did not fork. What they adopted stayed a zombie: the grandchildren of
Qt's `startDetached()` under Plasma's shell, KWin and kaccess, Wine's double-forked processes,
wlroots' Xwayland under gamescope. A parent that never waits at all (Plasma's shell, for what it
launches) also kept the forked child of each program it handed off. On the Thor, main had 4
zombies in Steam mode at rest and 19 in Bully, and the desktop gained one per app closed.

The hook now reaps them from SIGCHLD (`ddh_reap_unclaimed()`):

- **Adopted:** each process records, at its pid, the parent that started it and its own start
  time, in one file for the session (`DD_PARENTS`). A fork's child does it at the fork, any other
  program at its start. A zombie child whose record names another parent was adopted. An own child
  (recorded with this parent, or with no record, such as a static program a `vfork()` started) is
  left for its program's wait.
- **A handed-off program's forked child,** once the handed-off program itself has exited (or its
  worker is gone), as a wait's look reaps it: the program's exit stays in the table for the
  parent's wait. While the handed-off program is still running, its forked child stays in `/proc`
  so parents that discover live children by scanning `/proc/*/stat` before signalling and waiting
  (such as gamescope shutting down `gamescopereaper --respawn -- mangoapp`) still find it.

The program's SIGCHLD action runs first, and `sigaction()` shows it as the program set it.
`SIG_IGN` and `SA_NOCLDWAIT` stay the kernel's. A program that leaves SIGCHLD alone gets the
handler only when `DD_REAP_ADOPTED` names it (Plasma's programs, D-Bus, gamescope, Wine's
launchers, Decky's loader): with a handler, `poll()`, `sleep()` and the like return `EINTR` when a
child exits. With these changes there are no zombies left in either mode, Bully included.

qemu-user has no `PR_SET_CHILD_SUBREAPER`, so the adoption tests skip under it (CI) and were run on
the Thor's kernel.

## Robustness

- Gap 1's path mismatch is a bug that could be fixed; the app-zygote skip is deliberate. Use app
  zygote isolated services so either one is enough.
- Gap 2 depends on AMS not probing liveness. A future check (a ping, or watching a pidfd for the
  binder) would end it; the session would then fall back to counted processes, which is today's
  behavior.
- OEM ROMs with their own process managers (MIUI/HyperOS, ColorOS) are outside this.
- A listed program's stops and continues (`kill -STOP`, `SIGCONT`) reach its worker, not a wait in
  its parent: `waitpid(…, WUNTRACED)` and `WCONTINUED` report none for it. Listed programs are the
  session's own (Steam, Wine, game helpers), whose parents start them without job control; one a
  shell runs as a job-control job (`wine game.exe &` in an interactive terminal) stays counted, as
  any such job does, so its shell gets its stops. Reading
  the worker's state from `/proc` instead was tried and dropped: a stop and a continue can both
  fall between two reads.

## phantomlab

`tools/phantomlab` is a standalone test app (package `com.droiddeck.phantomlab`, no Gradle). It
forks sleepers from the main process, a plain isolated service, an app-zygote isolated service and
eight `:wN` workers, execs in place, and probes what a process may do.

The limit of 4 below is device-wide: a trim while it is set can kill other apps' child processes,
which restoring the setting does not bring back. Use a test device or an emulator with nothing else
running, and note the current values first, to put them back afterwards:

```
adb shell settings get global settings_enable_monitor_phantom_procs
adb shell device_config get activity_manager max_phantom_processes
adb shell device_config get_sync_disabled_for_tests
```

Android 12 and some Android 13 builds have no `get_sync_disabled_for_tests`; there `adb shell
device_config is_sync_disabled_for_tests` answers only true or false, so it cannot tell `persistent`
from `until_reboot`. Note `none` when it says false. When it says true, sync is already off: skip
the `set_sync_disabled_for_tests persistent` step below, which keeps whichever mode it was, and
leave the mode alone when you restore the rest.

```
tools/phantomlab/build.sh                          # build/phantomlab.apk, debug-signed
adb install -r tools/phantomlab/build/phantomlab.apk
adb shell device_config set_sync_disabled_for_tests persistent
adb shell device_config put activity_manager max_phantom_processes 4
adb shell settings put global settings_enable_monitor_phantom_procs true
adb shell am start -n com.droiddeck.phantomlab/.Main --es cmd spawn --es target iso:a --ei n 40
adb shell "am start -n com.droiddeck.phantomlab/.Main --es cmd exec --es target w0 --ei keep 1 --es argv '/system/bin/sleep|100000'"
adb shell am start -n com.droiddeck.phantomlab/.Main --es cmd probe --es target iso:a --es what self,memfd_exec,exec,fds,escape,libexec --es fds tcp,udp,unix,file:probe.txt
adb logcat -s PLAB ActivityManager | grep -i 'PLAB\|Trimming'
```

Targets: `main`, `proc` (`:proc`), `isoplain`, `iso:<name>` (one app-zygote instance per name),
`w0`…`w7`. Android scans only on CPU-stat refreshes, so switch apps a few times (5 s apart) before
reading the phantom list. Restore the noted values afterwards: `adb shell device_config put
activity_manager max_phantom_processes <value>` (or `adb shell device_config delete activity_manager
max_phantom_processes` if it was null), `adb shell device_config set_sync_disabled_for_tests <mode>`
and `adb shell settings put global settings_enable_monitor_phantom_procs <value>`, and end the lab's
sleepers with `adb shell am force-stop com.droiddeck.phantomlab`.
