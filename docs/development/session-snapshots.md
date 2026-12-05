# Session snapshots

A Steam session (Steam, gamescope, Xwayland, Wine and the game, about 55 processes) can be saved to
storage from the session menu and resumed later from the rail. Starting a fresh session deletes the
snapshot. With Geometry Wars running on the KPF (Snapdragon, Android 13), a save takes 9 to 12 s and
4 GB, a restore 8 to 9 s; the game keeps animating and takes gamepad, built-in controls and keyboard.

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
- The session preload (`tools/linuxfs/preload`): `pidmap.c` keeps old pids valid, `pacfix.c` repairs
  old signed return addresses.
- The native hook (`tools/nativeguest/hook`): `/proc/<pid>` paths, inotify watches, lingering
  processes.
- App: `SessionSnapshots` runs the dump and records the result (`droiddeckctl state` shows
  `session.snapshot`); `SessionService` restores with `ddsnap restore` in place of the session script.

## Save

1. Each rendering process's shim checkpoints its GPU state while the process still runs, in waves:
   clients first, then Xwayland, then the compositors (a swapchain teardown does a Wayland round
   trip to a compositor that must still answer).
2. Every thread of every process is seized and interrupted with ptrace; the set is collected again
   until it holds still. A thread in a system call is rewound to re-issue it.
3. Per process: registers, FP state, TLS, signal state and limits, the command line, auxv and the
   kernel's layout fields; every descriptor, classified into shared objects by identity (pipes,
   socket pairs, TCP pairs, eventfds, timerfds with their pending expiries, epoll sets, pidfds,
   netlink sockets with protocol and groups, memfds and other shared memory); memory, with private
   file pages only where written. Shared memory is saved sparsely. A private view of a memfd
   (Wine's session memory) is kept as a view of the object with its written pages on top.
4. Processes are left out when a restore would get them wrong: the log writer, Chromium's GPU process
   (its browser starts a new one) and a process the hook keeps lingering after its program exited.
5. The originals are killed.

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

## Known problems

- Steam itself crashes in about one restore out of four, in different places of `steamui.so` (once a
  heap corruption). Steam survives restarts of the audio server in a normal session, so the audio
  reconnect alone is not the cause.
- Sockets that left the session (the app's PulseAudio server, network connections) come back closed;
  clients reconnect.
- A restore waits up to 20 s per dma-buf no process offers, which makes a restore that went wrong
  slow.
