# Session snapshots (research)

Goal: freeze a whole Steam session (Steam, gamescope, the game and everything else in the guest) to
storage, close DroidDeck or reboot, and later either start a fresh session (which deletes the
snapshot) or restore the snapshot and continue where it stopped.

This is a research track. Nothing here ships yet except the sleep spill described first.

## What exists: sleep spill

With the `diskSpill` session pref, a sleeping session writes its private memory to storage instead
of zram and reads it back on resume (`tools/linuxfs/preload/zram.c`, request `4`).

- On the request the preload's worker thread starts a helper process that shares the process's
  memory (`CLONE_VM`). The helper seizes and interrupts every other thread with ptrace, which stops
  threads whatever their signal mask (Mesa's queue threads block every signal), and which
  `SIGCONT` does not undo.
- The helper writes readable private anonymous memory to an unlinked file in the rootfs `/tmp`
  (`O_DIRECT`, page cache dropped either way), releases it with `MADV_DONTNEED`, and acknowledges
  the kB written. It skips userfaultfd-registered, locked and I/O regions and its own memory.
- It waits for `/tmp/.dd-zram.resume` to change. The app bumps that counter before every `SIGCONT`.
  The helper then reads everything back (through `/proc/<pid>/mem` for pages that are not writable
  now), detaches and exits; the worker reaps it.
- A process that cannot be traced falls back to the zram page-out.

Measured on the AYN Thor (Snapdragon 8 Gen 2, Android 13, kernel 5.15), Bully at its menu: 30
processes wrote 1,227 MB in 2.1 s, system anonymous memory fell from 2.53 to 1.21 GB, and they read
back in 1.26 s; the game continued and took input. The processes stay alive, so this survives
memory pressure but not the app being killed.

## Constraints of a real restore

- Retail kernels are GKI: `CHECKPOINT_RESTORE`, `PID_NS`, `USER_NS` and `MEM_SOFT_DIRTY` are off.
  CRIU cannot run, pids and tids cannot be chosen, `PR_SET_MM` and ptrace access to pointer
  authentication keys are unavailable.
- Native userland is the default: no tracer sits over the guest. Every glibc guest process loads
  `libddsession.so`, so restore support lives in the preload.
- The guest signs return addresses with pointer authentication (Ubuntu's libc and libstdc++ carry
  about 3,300 `paciasp` each). A restored process gets new keys. The Thor has FEAT_FPAC: an old
  frame's `autiasp` raises `SIGILL`. A handler that strips the signature (`xpaclri`) and steps over
  the instruction recovers: resetting the key 40 frames deep with `PR_PAC_RESET_KEYS` and returning
  through all 41 frames gave the right result. The preload must own the first-level `SIGILL` and
  `SIGSEGV` handlers and pass everything else to the game's own.
- GPU driver state lives inside each process that renders (Turnip on `/dev/kgsl-3d0` in the game,
  gamescope, Xwayland through zink and Steam's web UI through ANGLE). It cannot be saved. Every
  one of those needs Vulkan objects rebuilt after restore.
- A whole session is about 60 processes and 4.4 GB resident on the Thor.

## Milestones

1. Done: `tools/snapshot/ddsnap` checkpoints one multi-threaded glibc process, kills it and restores
   it into a new process that continues. The dump seizes every thread, reads its registers, FP/SIMD
   state and TLS with ptrace, and runs `sigaltstack` and `rt_sigaction` inside the stopped threads
   (one injected `svc` each); memory comes from `/proc/<pid>/mem`, private file pages only where
   they were written. The restore re-executes itself until none of its own mappings sits where the
   snapshot's go, maps everything back, reopens files and pipes, moves its vdso and vvar to the old
   addresses and starts each thread with `clone` straight into an `rt_sigreturn` frame. glibc's
   per-thread tid word is found at the one distance below the thread pointer where every thread's
   own tid sits. `pacfix.c` repairs the old signed return addresses. `tools/snapshot/snaptest`
   (threads in a mutex and condition variable hand-off, a thread 200 calls deep, a 64 MB heap and
   a log file) carried on after being killed and restored on the Thor, and its deep thread returned
   the right value through all 200 old frames. Its pid changed.
2. A whole process set. An idle Steam session on the Thor is 48 processes and 310 threads; most
   are exec-handoff workers (Android app processes whose parent is zygote and which hold a binder
   descriptor), the rest are real children of other session processes. Between them: about 300
   unix sockets, 110 eventfds, 60 epoll sets, 50 pidfds, 20 inotify instances, timerfds, signalfds
   and a hundred shared memory files. Plan:
   - The dump stops every thread of every process first, then records objects by identity
     (`mnt_id` and `ino` from `fdinfo`), with pipe contents copied through `tee` and socket queues
     read through `pidfd_getfd` dups. `sock_diag` is denied to apps, so socket peers are found by
     draining both queues and sending a token; the originals are killed afterwards anyway.
     Epoll registrations, timer settings, eventfd counts and pidfd targets come from `fdinfo`.
     Inotify watches cannot be mapped back to paths without `CAP_DAC_READ_SEARCH` and come back
     empty. Network sockets come back closed, so clients reconnect.
   - A coordinator creates every shared object, then recreates the same topology: workers are
     requested from the app through the handoff protocol, children are forked by their restored
     parent. Each process restorer gets its descriptors over a unix socket, may re-execute itself
     until its own mappings are clear of the process's, rebuilds the process and waits at a
     barrier until every process is ready.
   - Pids and tids cannot be chosen, so each restored process sees its old ones through a table
     in the preload: a seccomp filter traps the pid-carrying system calls (`getpid`, `gettid`,
     `getppid`, `kill`, `tgkill`, `wait4`, `waitid`, `pidfd_open` and the like) and a `SIGSYS`
     handler translates them; the filter lets the handler's own `svc` through by instruction
     pointer. A new process whose real pid collides with an old one gets a fresh virtual pid.
     `/proc/<pid>` paths are translated by the native hook.
3. Driver and links (below), then the GPU.
3. The links that leave the guest, all DroidDeck's own: the Wayland compositor, PulseAudio, the
   DirectAudio relay, input rings, the spawn socket and the handoff workers' binder.
4. GPU state. A Vulkan layer cannot do it: the loader above any layer keeps the old driver's
   handles. It has to be the driver itself, an ICD shim that the loader loads in place of Turnip
   and that loads Turnip. The shim hands out its own handles, records every object's create info,
   descriptor writes and fence and timeline state, and at checkpoint waits for the device to go
   idle and reads each allocation back raw through a buffer bound over it (raw bytes keep tiling
   and UBWC metadata valid for the same driver and GPU). After a restore it creates a new instance
   and device in the same Turnip, recreates everything in dependency order, maps memory at the old
   addresses with `VK_EXT_map_memory_placed` and returns `VK_ERROR_OUT_OF_DATE_KHR` once so
   swapchains are rebuilt. Turnip's own threads in the snapshot are not restarted. The Mali bridge
   was tried as an alternative on the Thor: its server does create an Adreno device, but gamescope
   needs `VK_EXT_external_memory_dma_buf`, which the Adreno driver does not offer through it.
5. The DroidDeck side: suspend to storage from the session menu, and at the next start a choice
   between restoring the snapshot and starting fresh, which deletes it.
