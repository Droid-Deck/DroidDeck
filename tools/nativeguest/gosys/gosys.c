// The code The native userland adds to a static Go program so that it sees the rootfs (see gosys_abi.h).
//
// Built freestanding (scripts/build-gosys.sh) as a flat, position-independent binary with no
// writable data, no libc and no relocations: the hook copies it into the program's file. It is
// entered from the one place where Go's system calls are made, in place of the "svc #0" of
// internal/runtime/syscall.Syscall6, with the registers of that call: arguments in x0 to x5,
// the number in x8 (passed again as the eighth argument). It returns what the kernel would, and it
// may use every register but x28 (the current goroutine), x29, x30 and sp, which it keeps.
//
// It does for Go what libddnatv-hook.so does for C programs: maps absolute Ubuntu paths into the
// rootfs (the same rules as hook/paths.c), shortens the Unix socket paths that do not fit, shows
// the program the paths it expects from getcwd and /proc/self/exe, and starts Ubuntu programs
// through the rootfs's dynamic linker and env, which then go through the hook.

#include "gosys_abi.h"
#include "../root_alias.h"

typedef int64_t i64;
typedef uint64_t u64;
typedef uint32_t u32;
typedef uint16_t u16;

#define AT_FDCWD (-100)
#define SLOT_PATH_A 0u
#define SLOT_PATH_B 4096u
#define SLOT_ARGV 8192u
#define SLOT_ENV 16384u
#define SLOT_STACK_END 40960u
#define SLOT_PATH_CAP 4096u
#define ARGV_CAP 1000u   // entries of the argv array that starts a program
#define ENV_CAP 2000u

// The numbers of AArch64 Linux (the same for every kernel)
enum {
    NR_SETXATTR = 5, NR_LSETXATTR = 6, NR_GETXATTR = 8, NR_LGETXATTR = 9, NR_LISTXATTR = 11,
    NR_LLISTXATTR = 12, NR_REMOVEXATTR = 14, NR_LREMOVEXATTR = 15, NR_GETCWD = 17, NR_FCHDIR = 50, NR_DUP = 23, NR_DUP3 = 24, NR_GETPID = 172,
    NR_INOTIFY_ADD_WATCH = 27, NR_MKNODAT = 33, NR_MKDIRAT = 34, NR_UNLINKAT = 35, NR_SYMLINKAT = 36,
    NR_LINKAT = 37, NR_RENAMEAT = 38, NR_STATFS = 43, NR_TRUNCATE = 45, NR_FACCESSAT = 48,
    NR_CHDIR = 49, NR_CHROOT = 51, NR_FCHMODAT = 53, NR_FCHOWNAT = 54, NR_OPENAT = 56,
    NR_READLINKAT = 78, NR_NEWFSTATAT = 79, NR_UTIMENSAT = 88, NR_BIND = 200, NR_CONNECT = 203,
    NR_EXECVE = 221, NR_NAME_TO_HANDLE_AT = 264, NR_RENAMEAT2 = 276, NR_STATX = 291,
    NR_OPENAT2 = 437, NR_FACCESSAT2 = 439, NR_FCHMODAT2 = 452, NR_SETREGID = 143, NR_SETGID = 144,
    NR_SETREUID = 145, NR_SETUID = 146, NR_SETRESUID = 147, NR_GETRESUID = 148, NR_SETRESGID = 149,
    NR_GETRESGID = 150, NR_SETGROUPS = 159, NR_GETUID = 174, NR_GETEUID = 175, NR_GETGID = 176,
    NR_GETEGID = 177, NR_FSTAT = 80, NR_GETDENTS64 = 61, NR_SOCKET = 198, NR_SENDTO = 206, NR_SENDMSG = 211, NR_GETSOCKOPT = 209, NR_RECVMSG = 212, NR_CLOSE = 57,
    NR_READ = 63, NR_MMAP = 222, NR_FTRUNCATE = 46, NR_FCNTL = 25, NR_FCHMOD = 52, NR_FLOCK = 32, NR_PREAD64 = 67, NR_PWRITE64 = 68, NR_CLOCK_GETTIME = 113,
};

__attribute__((section(".hdr"), used))
static const volatile struct gosys_hdr g_hdr = { .magic = "CXGOSYS1", .version = GOSYS_VERSION };

// Filled by the patcher; the instructions that connect the call site to cxgo_entry
__attribute__((section(".thunks"), used))
static const volatile u32 g_thunks[GOSYS_THUNK_BYTES / 4];

__attribute__((section(".trailer"), used))
static const volatile struct gosys_trailer g_trailer = { .magic = "CXGOEND1", .version = GOSYS_VERSION };

static inline const struct gosys_hdr *hdr(void) {
    const struct gosys_hdr *h = (const struct gosys_hdr *)&g_hdr;
    __asm__("" : "+r"(h)); // the compiler must not assume it knows the contents
    return h;
}

static inline i64 sc(i64 nr, i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5) {
    register i64 x8 __asm__("x8") = nr;
    register i64 x0 __asm__("x0") = a0;
    register i64 x1 __asm__("x1") = a1;
    register i64 x2 __asm__("x2") = a2;
    register i64 x3 __asm__("x3") = a3;
    register i64 x4 __asm__("x4") = a4;
    register i64 x5 __asm__("x5") = a5;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory", "cc");
    return x0;
}

static u64 slen(const char *s) {
    u64 n = 0;
    while (s[n]) n++;
    return n;
}

static void mcopy(char *d, const char *s, u64 n) {
    for (u64 i = 0; i < n; i++) d[i] = s[i];
}

// Moves n bytes down (d < s)
static void mmove_down(char *d, const char *s, u64 n) {
    for (u64 i = 0; i < n; i++) d[i] = s[i];
}

static int pre(const char *path, const char *lit, u64 n) {
    for (u64 i = 0; i < n; i++)
        if (path[i] != lit[i]) return 0;
    return path[n] == '/' || path[n] == '\0';
}

// Whether path is the rootfs or in it
static int in_root(const struct gosys_hdr *h, const char *p) {
    u64 n = h->root_len;
    if (n == 0) return 0;
    for (u64 i = 0; i < n; i++)
        if (p[i] != h->root[i]) return 0;
    return p[n] == '/' || p[n] == '\0';
}

// Android's own mounts and files, which must never be redirected into the rootfs (hook/paths.c)
static int is_host_path(const char *path) {
    switch (path[1]) {
    case 'a': return pre(path, "/apex", 5);
    case 'c': return pre(path, "/config", 7);
    case 'd': return pre(path, "/dev", 4) || pre(path, "/d", 2) || pre(path, "/data", 5);
    case 'l': return pre(path, "/linkerconfig", 13);
    case 'o': return pre(path, "/odm", 4) || pre(path, "/oem", 4);
    case 'p': return pre(path, "/proc", 5) || pre(path, "/product", 8);
    case 's': return pre(path, "/sbin/su", 8) || pre(path, "/su", 3) || pre(path, "/sys", 4) ||
                      pre(path, "/system", 7) || pre(path, "/system_ext", 11) ||
                      pre(path, "/sdcard", 7) || pre(path, "/storage", 8);
    case 'v': return pre(path, "/vendor", 7);
    default:  return 0;
    }
}

// An absolute Ubuntu path mapped into the rootfs: `path` itself when it needs no change, else buf
// (hook/paths.c rewrite_path_in_root). A result that would not fit is the path unchanged: the
// kernel then answers as it would for a path that long.
static const char *rw_path(const struct gosys_hdr *h, const char *path, char *buf, u64 cap) {
    if (path[0] != '/' || h->root_len == 0) return path;
    while (path[0] == '/' && path[1] == '/') path++;
    while (path[0] == '/' && path[1] == '.' && (path[2] == '/' || path[2] == '\0')) {
        if (path[2] == '/') {
            path += 2;
        } else {
            path = "/";
            break;
        }
    }
    u64 rl = h->root_len;
    if (path[1] == '\0') {
        mcopy(buf, h->root, rl);
        buf[rl] = '\0';
        return buf;
    }
    if (in_root(h, path)) return path;
    const char *alias = ddnatv_root_alias_suffix(path, h->root);
    if (alias) {
        u64 rest = slen(alias);
        if (rl + rest + 1 > cap) return path;
        mcopy(buf, h->root, rl);
        mcopy(buf + rl, alias, rest + 1);
        return buf;
    }
    if (pre(path, "/dev/shm", 8)) {
        u64 rest = slen(path + 8);
        if (rl + 8 + rest + 1 > cap) return path;
        mcopy(buf, h->root, rl);
        mcopy(buf + rl, "/tmp/shm", 8);
        mcopy(buf + rl + 8, path + 8, rest + 1);
        return buf;
    }
    if (is_host_path(path)) return path;
    u64 pl = slen(path);
    if (rl + pl + 1 > cap) return path;
    mcopy(buf, h->root, rl);
    mcopy(buf + rl, path, pl + 1);
    return buf;
}

// Whether the rootfs is where the code was told it is. In root mode the program runs in a chroot of
// that very rootfs, where the real paths are the Ubuntu ones and the rootfs's own path does not
// exist: then nothing is mapped and the program works as any other. Looked at once for each process
// (the scratch memory starts as zero, and a forked child keeps what its parent found).
static int rewriting(const struct gosys_hdr *h) {
    volatile u32 *mode = (volatile u32 *)((char *)h + h->scratch_rel + 4);
    u32 m = *mode;
    if (m == 0) {
        m = sc(NR_FACCESSAT, AT_FDCWD, (i64)h->root, 0, 0, 0, 0) == 0 ? 1u : 2u;
        *mode = m;
    }
    return m == 1;
}

#define NO_SLOT 0xffffffffu
#define NR_SCHED_YIELD 124
#define NR_GETTID 178

// Who is making the call: the goroutine (x28 holds it, and the code is built not to touch x28). A
// goroutine makes one call at a time, and the vfork child that a goroutine makes runs with the same
// x28 as the goroutine does. (TPIDR_EL0 does not tell the threads of a Go program apart: its runtime
// leaves it unset without cgo.)
static inline u64 thread_tag(void) {
    u64 t;
    __asm__ volatile("mov %0, x28" : "=r"(t));
    return t;
}

// How many execve calls have not returned (state area, offset 8). One that works never does: it is
// made by a vfork child, and the slot its path was in stays marked as the goroutine's, which goes on
// when the child is gone (the same x28, a call of its own). Without this, goroutines that each
// started a program held a slot each for good, and after the sixty-fourth all the others waited.
static inline u32 *execs_on_their_way(const struct gosys_hdr *h) {
    return (u32 *)((char *)h + h->scratch_rel + 8);
}

static void count_down(u32 *count) {
    u32 n = __atomic_load_n(count, __ATOMIC_RELAXED);
    while (n != 0 && !__atomic_compare_exchange_n(count, &n, n - 1, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) {
    }
}

// Gives back what this goroutine's vfork child left (see above). Every call looks at one counter
// for it; the list of slots is only looked through while an execve is on its way.
static void reclaim_left_slots(const struct gosys_hdr *h) {
    u32 *count = execs_on_their_way(h);
    if (__atomic_load_n(count, __ATOMIC_RELAXED) == 0) return;
    u64 *owner = (u64 *)((char *)h + h->scratch_rel + 64);
    u64 me = thread_tag() | 1;
    for (u32 i = 0; i < GOSYS_SLOTS; i++) {
        if (__atomic_load_n(&owner[i], __ATOMIC_RELAXED) != me) continue;
        __atomic_store_n(&owner[i], 0, __ATOMIC_RELEASE);
        count_down(count);
    }
}

// A slot for the call this goroutine is making; *held is its number, to give back when the call is
// done. Each slot has a word of its own that holds who has it (0: nobody), so that taking one is one
// compare-and-swap, and no other goroutine can ever mistake it for its own.
static char *take_slot(const struct gosys_hdr *h, u32 *held) {
    char *base = (char *)h + h->scratch_rel;
    u64 *owner = (u64 *)(base + 64);
    u64 me = thread_tag() | 1; // never 0
    u32 mine = NO_SLOT;
    // A slot of this goroutine that is still taken now (reclaim_left_slots gives back those of its vfork
    // children) is its own again
    for (u32 i = 0; i < GOSYS_SLOTS; i++) {
        if (__atomic_load_n(&owner[i], __ATOMIC_RELAXED) != me) continue;
        if (mine == NO_SLOT)
            mine = i;
        else
            __atomic_store_n(&owner[i], 0, __ATOMIC_RELEASE);
    }
    while (mine == NO_SLOT) {
        for (u32 i = 0; i < GOSYS_SLOTS && mine == NO_SLOT; i++) {
            u64 none = 0;
            if (__atomic_load_n(&owner[i], __ATOMIC_RELAXED) == 0 &&
                __atomic_compare_exchange_n(&owner[i], &none, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED))
                mine = i;
        }
        if (mine == NO_SLOT) sc(NR_SCHED_YIELD, 0, 0, 0, 0, 0, 0); // all taken: the others finish soon
    }
    *held = mine;
    return base + GOSYS_STATE_SIZE + (u64)mine * GOSYS_SLOT_SIZE;
}

static void put_slot(const struct gosys_hdr *h, u32 held) {
    if (held == NO_SLOT) return;
    char *base = (char *)h + h->scratch_rel;
    __atomic_store_n((u64 *)(base + 64) + held, 0, __ATOMIC_RELEASE);
}

// A path as the program expects to see it, from one of the kernel's: the rootfs prefix removed.
// Returns the new length of the n bytes at buf (a path, not NUL-terminated unless `nul`).
static i64 unmap_prefix(const struct gosys_hdr *h, char *buf, i64 n, int nul) {
    u64 rl = h->root_len;
    if (rl == 0 || n <= 0 || (u64)n < rl + (nul ? 1 : 0)) return n;
    for (u64 i = 0; i < rl; i++)
        if (buf[i] != h->root[i]) return n;
    u64 end = (u64)n - (nul ? 1 : 0); // the path's own length
    if (end == rl) { // exactly the rootfs
        buf[0] = '/';
        if (nul) {
            buf[1] = '\0';
            return 2;
        }
        return 1;
    }
    if (buf[rl] != '/') return n;
    mmove_down(buf, buf + rl, (u64)n - rl);
    return n - (i64)rl;
}

// ---- Unix sockets ------------------------------------------------------------------------

static void put_hex16(char *out, u64 v) {
    static const char digits[] = "0123456789abcdef";
    for (int i = 15; i >= 0; i--) {
        out[i] = digits[v & 15];
        v >>= 4;
    }
}

// bind() and connect() of a Unix socket with a path: mapped like hook/setup.c does, and hashed
// into /tmp when it does not fit the 108 bytes of sun_path (the same name, so a Go server and a
// program using the C library find each other)
// ---- Starting programs -------------------------------------------------------------------

static int starts_with(const char *s, const char *lit) {
    for (u64 i = 0; lit[i]; i++)
        if (s[i] != lit[i]) return 0;
    return 1;
}

// A program of Android's gets the environment it expects, as from hook/env.c clean_env_for_system():
// without the hook and the rootfs's libraries, and with Android's directories in its PATH
static i64 exec_host(const struct gosys_hdr *h, char *slot, const char *p, i64 a1, char *const *envp) {
    (void)h;
    static const char android_path[] = "PATH=/system/bin:/system/xbin:/sbin:/vendor/bin";
    u32 envc = 0;
    while (envp && envp[envc]) envc++;
    if (envc + 2 > ENV_CAP) return sc(NR_EXECVE, (i64)p, a1, (i64)envp, 0, 0, 0);
    char **ne = (char **)(slot + SLOT_ENV);
    char *path_str = slot + SLOT_PATH_B;
    u32 n = 0;
    int has_path = 0;
    for (u32 i = 0; i < envc; i++) {
        char *e = envp[i];
        if (starts_with(e, "LD_PRELOAD=") || starts_with(e, "LD_LIBRARY_PATH=") || starts_with(e, "GLIBC_TUNABLES="))
            continue;
        if (starts_with(e, "PATH=")) {
            u64 len = slen(e);
            has_path = 1;
            if (len + sizeof(android_path) + 1 < SLOT_PATH_CAP) {
                mcopy(path_str, android_path, sizeof(android_path) - 1);
                path_str[sizeof(android_path) - 1] = ':';
                mcopy(path_str + sizeof(android_path), e + 5, len - 5 + 1);
                ne[n++] = path_str;
                continue;
            }
        }
        ne[n++] = e;
    }
    if (!has_path) ne[n++] = (char *)android_path;
    ne[n] = 0;
    return sc(NR_EXECVE, (i64)p, a1, (i64)ne, 0, 0, 0);
}

// execve(): a program of the rootfs is started as
//   <ld.so> --preload <hook> --library-path <dirs> <bash> -c 'exec -a "$0" "$@"' <argv0> <path> <args>...
// so that bash, a program of the rootfs with the hook loaded, starts it the way every program of
// The native userland is started (Ubuntu's dynamic programs through ld.so, scripts through their interpreter,
// static programs patched first), with the argv[0] the caller chose. Without bash it is env,
// which cannot set argv[0]. The path is passed as the caller wrote it.
static i64 with_execve(const struct gosys_hdr *h, u32 *held, i64 a0, i64 a1, i64 a2) {
    const char *path = (const char *)a0;
    char *const *argv = (char *const *)a1;
    char *const *envp = (char *const *)a2;
    if (!path || path[0] == '\0') return sc(NR_EXECVE, a0, a1, a2, 0, 0, 0);

    char *slot = take_slot(h, held);
    const char *p = path[0] == '/' ? rw_path(h, path, slot + SLOT_PATH_A, SLOT_PATH_CAP) : path;
    int wrap = h->ldso_len != 0 && h->runner_len != 0 && (path[0] != '/' || in_root(h, p));
    if (!wrap) {
        if (path[0] == '/' && !in_root(h, p)) return exec_host(h, slot, p, a1, envp);
        return sc(NR_EXECVE, (i64)p, a1, a2, 0, 0, 0);
    }

    // A program that is not there is reported to the caller, as execve() does
    i64 r = sc(NR_FACCESSAT, AT_FDCWD, (i64)p, 0, 0, 0, 0);
    if (r < 0) return r;

    u32 argc = 0;
    while (argv && argv[argc]) argc++;
    if (argc + 12 > ARGV_CAP) return sc(NR_EXECVE, (i64)p, a1, a2, 0, 0, 0);

    // DDNATV_ROOT must reach env even when the caller built an environment of its own
    char *const *env = envp;
    u32 envc = 0;
    int has_root = 0;
    while (envp && envp[envc]) {
        const char *e = envp[envc];
        if (e[0] == 'D' && e[1] == 'D' && e[2] == 'N' && e[3] == 'A' && e[4] == 'T' && e[5] == 'V' &&
            e[6] == '_' && e[7] == 'R' && e[8] == 'O' && e[9] == 'O' && e[10] == 'T' && e[11] == '=')
            has_root = 1;
        envc++;
    }
    if (!has_root) {
        if (envc + 2 > ENV_CAP) return sc(NR_EXECVE, (i64)p, a1, a2, 0, 0, 0);
        char **ne = (char **)(slot + SLOT_ENV);
        char *kv = slot + SLOT_PATH_B;
        mcopy(kv, "DDNATV_ROOT=", 12);
        mcopy(kv + 12, h->root, h->root_len + 1);
        for (u32 i = 0; i < envc; i++) ne[i] = envp[i];
        ne[envc] = kv;
        ne[envc + 1] = 0;
        env = ne;
    }

    char **v = (char **)(slot + SLOT_ARGV);
    u32 n = 0;
    v[n++] = (char *)h->ldso;
    if (h->hook_len) {
        v[n++] = (char *)"--preload";
        v[n++] = (char *)h->hook;
    }
    v[n++] = (char *)"--library-path";
    v[n++] = (char *)h->libs;
    v[n++] = (char *)h->runner;
    if (h->flags & GOSYS_FLAG_RUNNER_IS_BASH) {
        v[n++] = (char *)"-c";
        v[n++] = (char *)"exec -a \"$0\" \"$@\"";
        v[n++] = (argc > 0 && argv[0]) ? argv[0] : (char *)path;
    } else {
        v[n++] = (char *)"--";
    }
    // Pass the same rooted file we checked, not the suffix of an Android alias.
    v[n++] = (char *)(ddnatv_root_alias_suffix(path, h->root) ? p : path);
    for (u32 i = 1; i < argc; i++) v[n++] = argv[i];
    v[n] = 0;
    return sc(NR_EXECVE, (i64)h->ldso, (i64)v, (i64)env, 0, 0, 0);
}

// ---- Chosen phone folders ---------------------------------------------------------------
// hook/phonefolders.c for Go: the folders are mounted as shadow trees that only the app can change,
// and what the kernel refuses in them is asked of the app over its socket. The mounts and the socket
// come from DDNATV_PHONE_BRIDGE (<socket>|<shadow dir>|<guest path>=<tree>...), read from
// /proc/self/environ the first time a call needs them.

#define PH_MAX_MOUNTS 40u  // 20 folders, each at its Android path and in /root/Storage (PhoneFolders.MAX_FOLDERS)
#define PH_GUEST_MAX 256u  // PhoneFolders.MAX_PATH_BYTES keeps both of a folder's paths shorter
#define PH_VIA_FDS 256u
#define PH_IDS 32768u
#define PH_FILES 524288u  // hook/phonefolders.c PHONE_FILES
#define PH_KEY_MAX 20u
#define PH_LISTED 64u
#define PH_TMP SLOT_ENV           // 4K
#define PH_LINE (SLOT_ENV + 4096) // 12K, to the slot's end
#define E_PERM 1
#define E_NOENT 2
#define E_IO 5
#define E_ACCES 13
#define E_EXIST 17
#define E_XDEV 18
#define E_NOTDIR 20
#define E_ISDIR 21
#define E_INVAL 22
#define E_ROFS 30
#define E_NAMETOOLONG 36
#define E_NOSYS 38
#define AT_EMPTY_PATH_ 0x1000
#define UTIME_NOW_ ((1l << 30) - 1)
#define UTIME_OMIT_ ((1l << 30) - 2)
#define O_ACCMODE_ 3
#define O_CREAT_ 0100
#define O_EXCL_ 0200
#define O_TRUNC_ 01000
#define O_APPEND_ 02000
#define O_NONBLOCK_ 04000
#define O_DIRECTORY_ 040000
#define O_CLOEXEC_ 02000000
#define O_PATH_ 010000000
#define O_TMPFILE_ (020000000 | O_DIRECTORY_)
#define O_NOFOLLOW_ 0100000
// the kernel's VALID_OPEN_FLAGS on AArch64
#define O_VALID_ 037777703u
#define AT_REMOVEDIR_ 0x200
#define AT_SYMLINK_NOFOLLOW_ 0x100
#define RENAME_NOREPLACE_ 1u
#define S_IFMT_ 0170000u
#define S_IFDIR_ 0040000u
#define S_IFREG_ 0100000u

struct ph_mount {
    u32 guest_len, key_len;
    char guest[PH_GUEST_MAX];
    char key[PH_KEY_MAX];
};


struct ph_state {
    u32 known;  // 0: not read yet, 3: being read, 1: no folders, 2: read
    u32 sock_len, base_len, n;
    char sock[64];
    char base[512];
    u32 kbase_len, pad;
    char kbase[512];  // the shadow dir as the kernel names it, what paths resolve to
    struct ph_mount mounts[PH_MAX_MOUNTS];
    u64 listed_hash[PH_LISTED];
    u64 listed_at[PH_LISTED];
    // By which of its guest paths (mounts[], from 1; 0: not known) the current folder and open folders were
    // reached: a folder is mounted at two, and a ".." out of it goes to another place from each
    u32 pid, cwd_via, pwd_len;
    u32 moving;            // the thread that is changing them, or 0
    char pwd[512];         // what the program was started with, until it changes folder
    unsigned char fd_via[PH_VIA_FDS];
    u64 dev;               // of the shadow dir
    const u64 (*ids)[2];   // hook/phonefolders.c g_phone_ids, or 0
    const u64 (*files)[4]; // g_phone_files
};

_Static_assert(GOSYS_PHONE_OFF + sizeof(struct ph_state) <= GOSYS_STATE_SIZE, "the phone folders fit the state area");

static struct ph_state *ph(const struct gosys_hdr *h) {
    return (struct ph_state *)((char *)h + h->scratch_rel + GOSYS_PHONE_OFF);
}

static u64 ph_put_int(char *out, u64 v) {
    char d[24];
    u64 k = 0;
    do { d[k++] = (char)('0' + v % 10); v /= 10; } while (v);
    for (u64 j = 0; j < k; j++) out[j] = d[k - 1 - j];
    return k;
}

static void ph_parse(struct ph_state *st, const char *v, u64 len) {
    u64 i = 0;
    while (i < len && v[i] != '|') i++;
    if (i == 0 || i >= sizeof(st->sock) || i >= len) return;
    u64 sock_len = i;
    u64 b = ++i;
    while (i < len && v[i] != '|') i++;
    if (i - b == 0 || i - b >= sizeof(st->base) || v[b] != '/') return;
    mcopy(st->sock, v, sock_len);
    st->sock_len = (u32)sock_len;
    mcopy(st->base, v + b, i - b);
    st->base[i - b] = '\0';
    st->base_len = (u32)(i - b);
    while (i < len && st->n < PH_MAX_MOUNTS) {
        u64 g = ++i;
        // <guest path>=<tree>: the tree's name is hex, the path may hold '=' itself
        u64 eq = len;
        while (i < len && v[i] != '|') {
            if (v[i] == '=') eq = i;
            i++;
        }
        if (eq == len || eq < g) continue;
        u64 gl = eq - g;
        u64 k = eq + 1;
        u64 kl = i - k;
        if (gl == 0 || gl >= PH_GUEST_MAX || kl == 0 || kl >= PH_KEY_MAX) continue;
        struct ph_mount *m = &st->mounts[st->n++];
        mcopy(m->guest, v + g, gl);
        m->guest[gl] = '\0';
        m->guest_len = (u32)gl;
        mcopy(m->key, v + k, kl);
        m->key[kl] = '\0';
        m->key_len = (u32)kl;
    }
}

// The bridge, or 0 when the session has no chosen folders. `buf` (16K) is used to read the environment.
static struct ph_state *ph_get(const struct gosys_hdr *h, char *buf) {
    struct ph_state *st = ph(h);
    u32 known = __atomic_load_n(&st->known, __ATOMIC_ACQUIRE);
    for (;;) {
        if (known == 1) return 0;
        if (known == 2) return st;
        // one thread reads the environment; the others wait for what it publishes
        if (known == 0 && __atomic_compare_exchange_n(&st->known, &known, 3u, 0, __ATOMIC_ACQUIRE, __ATOMIC_ACQUIRE)) break;
        if (known == 3) {
            sc(NR_SCHED_YIELD, 0, 0, 0, 0, 0, 0);
            known = __atomic_load_n(&st->known, __ATOMIC_ACQUIRE);
        }
    }
    // Read in pieces: an environment can be larger than buf, and the variable is often at its end
    static const char key[] = "DDNATV_PHONE_BRIDGE=";
    int got = 0;
    const u64 cap = 16383;
    i64 fd = sc(NR_OPENAT, AT_FDCWD, (i64)"/proc/self/environ", O_CLOEXEC_, 0, 0, 0);
    u64 have_bytes = 0;
    int done = fd < 0;
    while (!done) {
        i64 n = sc(NR_READ, fd, (i64)(buf + have_bytes), (i64)(cap - have_bytes), 0, 0, 0);
        int eof = n <= 0;
        if (!eof) have_bytes += (u64)n;
        u64 i = 0;
        while (i < have_bytes) {
            u64 e = i;
            while (e < have_bytes && buf[e]) e++;
            if (e == have_bytes && !eof) break;  // an entry that goes on in the next piece
            if (e - i > sizeof(key) - 1 && starts_with(buf + i, key)) {
                ph_parse(st, buf + i + sizeof(key) - 1, e - i - (sizeof(key) - 1));
                got |= 1;
            } else if (e - i > 5 && e - i - 4 < sizeof(st->pwd) && starts_with(buf + i, "PWD=/")) {
                mcopy(st->pwd, buf + i + 4, e - i - 4);
                st->pwd[e - i - 4] = '\0';
                st->pwd_len = (u32)(e - i - 4);
                got |= 2;
            }
            if (got == 3) {
                done = 1;
                break;
            }
            i = e + 1;
        }
        if (done || eof) break;
        if (i == 0 && have_bytes == cap) {
            // one entry larger than buf: skipped up to its end
            u64 e;
            do {
                n = sc(NR_READ, fd, (i64)buf, (i64)cap, 0, 0, 0);
                if (n <= 0) { done = 1; break; }
                for (e = 0; e < (u64)n && buf[e]; e++) {}
            } while (e == (u64)n);
            if (done) break;
            mmove_down(buf, buf + e + 1, (u64)n - e - 1);
            have_bytes = (u64)n - e - 1;
            continue;
        }
        mmove_down(buf, buf + i, have_bytes - i);
        have_bytes -= i;
    }
    if (fd >= 0) sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    st->pid = (u32)sc(NR_GETPID, 0, 0, 0, 0, 0, 0);
    int have = st->base_len && st->n;
    if (have && st->kbase_len == 0) {
        i64 dfd = sc(NR_OPENAT, AT_FDCWD, (i64)st->base, 010000000 /* O_PATH */ | O_CLOEXEC_, 0, 0, 0);
        if (dfd >= 0) {
            char link[40];
            mcopy(link, "/proc/self/fd/", 14);
            link[14 + ph_put_int(link + 14, (u64)dfd)] = '\0';
            i64 n = sc(NR_READLINKAT, AT_FDCWD, (i64)link, (i64)st->kbase, sizeof(st->kbase) - 1, 0, 0);
            if (n > 0 && st->kbase[0] == '/') {
                st->kbase[n] = '\0';
                st->kbase_len = (u32)n;
            }
            sc(NR_CLOSE, dfd, 0, 0, 0, 0, 0);
        }
    }
    u64 sb[16];
    if (have && sc(NR_NEWFSTATAT, AT_FDCWD, (i64)st->base, (i64)sb, 0, 0, 0) == 0) {
        st->dev = sb[0];
        mcopy(buf, st->base, st->base_len);
        mcopy(buf + st->base_len, ".ids", 5);
        i64 ids = sc(NR_OPENAT, AT_FDCWD, (i64)buf, O_CLOEXEC_, 0, 0, 0);
        if (ids >= 0) {
            if (sc(NR_FSTAT, ids, (i64)sb, 0, 0, 0, 0) == 0 && sb[6] >= PH_IDS * 16ul + PH_FILES * 32ul) {
                i64 map = sc(NR_MMAP, 0, PH_IDS * 16 + PH_FILES * 32, 1 /* PROT_READ */, 1 /* MAP_SHARED */, ids, 0);
                if (map > 0) {
                    st->files = (const u64 (*)[4])(map + PH_IDS * 16);
                    st->ids = (const u64 (*)[2])map;
                }
            }
            sc(NR_CLOSE, ids, 0, 0, 0, 0, 0);
        }
    }
    __atomic_store_n(&st->known, have ? 2u : 1u, __ATOMIC_RELEASE);
    return have ? st : 0;
}

static u32 ph_mode_of(const u64 *sb);

// What a path lookup may ask the app for: listings that bring a node into its shadow tree
// via: where ph_map() puts the mount it used, as in ph_state
struct ph_look { struct ph_state *st; char *line; u32 *via; };
static i64 ph_stat_listed(const struct ph_look *lk, char *p, u64 *sb);
static int ph_clean(const struct ph_look *lk, char *p, int making_dir);

static const struct ph_mount *ph_deepest(const struct ph_state *st, const char *path) {
    // the deepest folder, as the hook's binds: a folder chosen inside another has its own tree
    const struct ph_mount *m = 0;
    for (u32 i = 0; i < st->n; i++)
        if (pre(path, st->mounts[i].guest, st->mounts[i].guest_len) && (!m || st->mounts[i].guest_len > m->guest_len))
            m = &st->mounts[i];
    return m;
}

static const char *ph_shadow_of(const struct ph_state *st, const struct ph_mount *m, const char *path, u64 rest, char *out, u64 cap) {
    if (st->base_len + 1 + m->key_len + rest + 1 > cap) return 0;
    mcopy(out, st->base, st->base_len);
    out[st->base_len] = '/';
    mcopy(out + st->base_len + 1, m->key, m->key_len);
    mcopy(out + st->base_len + 1 + m->key_len, path + m->guest_len, rest);
    out[st->base_len + 1 + m->key_len + rest] = '\0';
    return out;
}

// `path` in a chosen folder's mount as its shadow path in out, or 0. Each tree is its own folder under
// the base, so a ".." at the top of a folder chosen inside another leaves for the one it is in, by the
// guest path: the kernel would walk to the base. What it walks first must be a folder of the tree, which
// is looked at in the tree itself. `tmp` holds the guest path meanwhile (4K).
// Each round makes the path shorter, so it ends however many chosen folders are inside each other.
static const char *ph_map(const struct ph_look *lk, const char *path, char *out, u64 cap, char *tmp) {
    const struct ph_state *st = lk->st;
    u64 len = slen(path);
    if (len >= 4096) return 0;
    mcopy(tmp, path, len + 1);
    const struct ph_mount *m = ph_deepest(st, tmp);
    while (m) {
        u64 i = m->guest_len, climb = 0;
        int depth = 0;
        while (tmp[i] && !climb) {
            while (tmp[i] == '/') i++;
            u64 start = i;
            while (tmp[i] && tmp[i] != '/') i++;
            u64 n = i - start;
            if (n == 2 && tmp[start] == '.' && tmp[start + 1] == '.') {
                if (depth == 0) climb = start;
                else depth--;
            } else if (n && !(n == 1 && tmp[start] == '.')) {
                depth++;
            }
        }
        if (!climb) break;
        u64 sb[16];
        if (!ph_shadow_of(st, m, tmp, climb - m->guest_len, out, cap) || !ph_clean(lk, out, 0) || ph_stat_listed(lk, out, sb) != 0 ||
            (ph_mode_of(sb) & S_IFMT_) != S_IFDIR_)
            break;
        // the folder's guest path without its last name, then what follows the ".."
        u64 parent = m->guest_len;
        while (parent > 0 && m->guest[parent - 1] != '/') parent--;
        if (parent > 0) parent--;
        u64 tail = climb + 2;
        for (u64 k = 0; tail + k <= len; k++) tmp[parent + k] = tmp[tail + k];
        len = parent + (len - tail);
        if (len == 0 || tmp[0] != '/') {
            tmp[0] = '/';
            tmp[1] = '\0';
            len = 1;
        }
        m = ph_deepest(st, tmp);
    }
    if (!m) return 0;
    if (lk->via) *lk->via = (u32)(m - st->mounts) + 1;
    return ph_shadow_of(st, m, tmp, len - m->guest_len, out, cap);
}

static int same_str(const char *a, const char *b) {
    while (*a && *a == *b) a++, b++;
    return *a == *b;
}

static int ph_in_len(const struct ph_state *st, const char *host, u32 *base_len);

// The folder dirfd is, in tmp (4K), from the name of its tree on; 0 when it is in none
static const char *ph_folder(const struct ph_state *st, i64 dirfd, char *tmp) {
    if (dirfd < 0 && dirfd != AT_FDCWD) return 0;
    char link[40];
    if (dirfd == AT_FDCWD) {
        mcopy(link, "/proc/self/cwd", 15);
    } else {
        mcopy(link, "/proc/self/fd/", 14);
        link[14 + ph_put_int(link + 14, (u64)dirfd)] = '\0';
    }
    i64 r = sc(NR_READLINKAT, AT_FDCWD, (i64)link, (i64)tmp, 4000, 0, 0);
    u32 base = 0;
    if (r <= 0) return 0;
    tmp[r] = '\0';
    return ph_in_len(st, tmp, &base) ? tmp + base + 1 : 0;
}

// The mount by which `folder` (ph_folder of dirfd) was reached, from 1; 0 when that is not known
static u32 ph_via(struct ph_state *st, i64 dirfd, const char *folder) {
    u32 via = 0, only = 0, n = 0;
    if (dirfd != AT_FDCWD) {
        via = dirfd < (i64)PH_VIA_FDS ? __atomic_load_n(&st->fd_via[dirfd], __ATOMIC_RELAXED) : 0;
    } else {
        via = __atomic_load_n(&st->cwd_via, __ATOMIC_RELAXED);
        if (!via && __atomic_load_n(&st->pwd_len, __ATOMIC_RELAXED)) {
            // $PWD, when it is this folder
            const struct ph_mount *m = ph_deepest(st, st->pwd);
            if (m && pre(folder, m->key, m->key_len) && same_str(folder + m->key_len, st->pwd + m->guest_len)) via = (u32)(m - st->mounts) + 1;
        }
    }
    for (u32 i = 0; i < st->n; i++) {
        if (!pre(folder, st->mounts[i].key, st->mounts[i].key_len)) continue;
        if (i + 1 == via) return via;
        only = i + 1;
        n++;
    }
    return n == 1 ? only : 0;
}

// Which path a folder was reached by is noted after the kernel's own change: one thread at a time does both, or the
// note could be of another thread's folder from then on. 0 when there is nothing to end: no folders, a child on its
// way to execve() (it shares this memory, not the folders), or a signal's handler in a thread that is at it.
static int ph_moving(struct ph_state *st) {
    if (!st || __atomic_load_n(&st->known, __ATOMIC_ACQUIRE) != 2 || st->pid != (u32)sc(NR_GETPID, 0, 0, 0, 0, 0, 0)) return 0;
    u32 me = (u32)sc(NR_GETTID, 0, 0, 0, 0, 0, 0), none = 0;
    while (!__atomic_compare_exchange_n(&st->moving, &none, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
        if (none == me) return 0;
        none = 0;
        sc(NR_SCHED_YIELD, 0, 0, 0, 0, 0, 0);
    }
    return 1;
}

static void ph_moving_end(struct ph_state *st, int mine) {
    if (mine) __atomic_store_n(&st->moving, 0u, __ATOMIC_RELEASE);
}

// The current folder was changed. A child on its way to execve() shares this memory, and has a folder of its own.
static void ph_moved(struct ph_state *st, u32 via) {
    if (st->pid != (u32)sc(NR_GETPID, 0, 0, 0, 0, 0, 0)) return;
    __atomic_store_n(&st->pwd_len, 0u, __ATOMIC_RELAXED);
    __atomic_store_n(&st->cwd_via, via, __ATOMIC_RELAXED);
}

// `path`, relative to dirfd, as an absolute guest path in out (4K) when it climbs out of the shadow tree dirfd is
// in, for ph_map: the kernel would walk from the top of the tree to the base. 0 when it is no such path, or
// it is not known which of the folder's paths it starts from.
static const char *ph_climbing(struct ph_state *st, i64 dirfd, const char *path, char *out, char *tmp) {
    int climbs = 0;
    for (const char *p = path; *p && !climbs;) {
        climbs = p[0] == '.' && p[1] == '.' && (p[2] == '/' || !p[2]);
        while (*p && *p != '/') p++;
        while (*p == '/') p++;
    }
    const char *folder = climbs ? ph_folder(st, dirfd, tmp) : 0;
    u32 via = folder ? ph_via(st, dirfd, folder) : 0;
    if (!via) return 0;
    const struct ph_mount *m = &st->mounts[via - 1];
    const char *inside = folder + m->key_len;
    // one that stays in the tree is the kernel's: the folder may be given another name before a path made of it is used
    i64 depth = 0;
    for (const char *p = inside; *p; p++) depth += p[0] == '/' && p[1] && p[1] != '/';
    for (const char *p = path; *p && depth >= 0;) {
        u64 len = 0;
        while (p[len] && p[len] != '/') len++;
        if (len == 2 && p[0] == '.' && p[1] == '.') depth--;
        else if (len && !(len == 1 && p[0] == '.')) depth++;
        p += len;
        while (*p == '/') p++;
    }
    if (depth >= 0) return 0;
    u64 rest = slen(inside), pl = slen(path);
    if (m->guest_len + rest + 1 + pl + 1 > 4096) return 0;
    mcopy(out, m->guest, m->guest_len);
    mcopy(out + m->guest_len, inside, rest);
    out[m->guest_len + rest] = '/';
    mcopy(out + m->guest_len + rest + 1, path, pl + 1);
    return out;
}

static int ph_under(const char *host, const char *base, u32 len) {
    if (!len) return 0;
    for (u32 i = 0; i < len; i++)
        if (host[i] != base[i]) return 0;
    return host[len] == '/' && host[len + 1];
}

// Whether `host` is in a shadow tree, by either name of the shadow dir; its length in *base_len
static int ph_in_len(const struct ph_state *st, const char *host, u32 *base_len) {
    if (!st || !host || host[0] != '/') return 0;
    if (ph_under(host, st->base, st->base_len)) { if (base_len) *base_len = st->base_len; return 1; }
    if (ph_under(host, st->kbase, st->kbase_len)) { if (base_len) *base_len = st->kbase_len; return 1; }
    return 0;
}

static int ph_in(const struct ph_state *st, const char *host) { return ph_in_len(st, host, 0); }

// Appends `path` to line[n..] with the shadow dir named as the app names it; the new length, or 0
static u64 ph_put_path(const struct ph_state *st, char *line, u64 n, const char *path, u64 cap) {
    u32 bl = 0;
    const char *rest = path;
    if (ph_in_len(st, path, &bl) && !ph_under(path, st->base, st->base_len)) {
        if (n + st->base_len >= cap) return 0;
        mcopy(line + n, st->base, st->base_len);
        n += st->base_len;
        rest = path + bl;
    }
    u64 l = slen(rest);
    if (n + l + 2 > cap) return 0;
    for (u64 j = 0; j < l; j++)
        if (rest[j] == '\t' || rest[j] == '\n') return 0;
    mcopy(line + n, rest, l);
    return n + l;
}

static u32 ph_mode_of(const u64 *sb);
static void ph_list(struct ph_state *st, char *line, const char *dir);

// The flag and mode rules of the kernel's build_open_flags for openat2 (hook/files.c openat2_how_valid)
static int ph_how_valid(u64 flags, u64 mode) {
    if (flags & ~(u64)O_VALID_) return 0;
    if (mode & ~07777ull) return 0;
    if (mode && !(flags & O_CREAT_) && (flags & O_TMPFILE_) != O_TMPFILE_) return 0;
    if ((flags & (O_CREAT_ | O_DIRECTORY_)) == (O_CREAT_ | O_DIRECTORY_)) return 0;
    if ((flags & O_TMPFILE_) == O_TMPFILE_) return (flags & O_ACCMODE_) == 1 || (flags & O_ACCMODE_) == 2;
    if (flags & (O_TMPFILE_ & ~O_DIRECTORY_)) return 0;
    if ((flags & O_PATH_) && (flags & ~(u64)(O_DIRECTORY_ | O_NOFOLLOW_ | O_PATH_ | O_CLOEXEC_))) return 0;
    return 1;
}

// stat of absolute `p` (0 or -errno), after the listings that bring it into its shadow tree
// (hook/phonefolders.c phone_stat_listed); no listing without `lk`
static i64 ph_stat_listed(const struct ph_look *lk, char *p, u64 *sb) {
    i64 r = sc(NR_NEWFSTATAT, AT_FDCWD, (i64)p, (i64)sb, 0, 0, 0);
    u32 base = 0;
    if (r != -E_NOENT || !lk || !ph_in_len(lk->st, p, &base)) return r;
    u64 n = slen(p), prev = base;
    for (u64 i = base + 1; i <= n; i++) {
        if (i < n && p[i] != '/') continue;
        char kept = p[i];
        p[i] = '\0';
        r = sc(NR_NEWFSTATAT, AT_FDCWD, (i64)p, (i64)sb, 0, 0, 0);
        if (r == -E_NOENT && prev > base) {
            p[prev] = '\0';
            ph_list(lk->st, lk->line, p);
            p[prev] = '/';
            r = sc(NR_NEWFSTATAT, AT_FDCWD, (i64)p, (i64)sb, 0, 0, 0);
        }
        p[i] = kept;
        if (r != 0) return r;
        if (i < n && (ph_mode_of(sb) & S_IFMT_) != S_IFDIR_) return -E_NOTDIR;
        prev = i;
    }
    return r;
}

// Whether p[0..len) (absolute) is a directory (hook/phonefolders.c phone_walks)
static int ph_walks(const struct ph_look *lk, char *p, u64 len) {
    if (len == 0) return 1;
    char kept = p[len];
    p[len] = '\0';
    u64 sb[16];
    int dir = ph_stat_listed(lk, p, sb) == 0 && (ph_mode_of(sb) & S_IFMT_) == S_IFDIR_;
    p[len] = kept;
    return dir;
}

// Absolute path `p` without "." and ".." components or repeated slashes, in place; 0 when the kernel
// would refuse the path itself (hook/phonefolders.c phone_clean)
static int ph_clean(const struct ph_look *lk, char *p, int making_dir) {
    u64 r = 0, w = 0;
    int dir = 0;
    while (p[r]) {
        while (p[r] == '/') r++;
        u64 start = r;
        while (p[r] && p[r] != '/') r++;
        u64 len = r - start;
        if (len == 0) {
            dir = w > 0;
            continue;
        }
        dir = 0;
        if (len == 1 && p[start] == '.') {
            if (!ph_walks(lk, p, w)) return 0;
            dir = 1;
            continue;
        }
        if (len == 2 && p[start] == '.' && p[start + 1] == '.') {
            if (!ph_walks(lk, p, w)) return 0;
            while (w > 0 && p[w - 1] != '/') w--;
            if (w > 0) w--;
            dir = 1;
            continue;
        }
        p[w++] = '/';
        mmove_down(p + w, p + start, len);
        w += len;
    }
    if (w == 0) p[w++] = '/';
    p[w] = '\0';
    u64 sb[16];
    if (dir && (ph_stat_listed(lk, p, sb) == 0 ? (ph_mode_of(sb) & S_IFMT_) != S_IFDIR_ : !making_dir))
        return 0;
    return 1;
}

// The absolute path of `path` relative to dirfd (the file dirfd for ""), made plain, into out (4K), or 0;
// `making_dir` lets a missing name end in a slash
static const char *ph_at_dir(struct ph_state *st, char *line, i64 dirfd, const char *path, char *out, int making_dir) {
    struct ph_look look = { st, line, 0 }, *lk = st && line ? &look : 0;
    if (!path) return 0;
    if (path[0] == '/') {
        u64 pl = slen(path);
        if (pl >= 4096) return 0;
        mcopy(out, path, pl + 1);
        return ph_clean(lk, out, making_dir) ? out : 0;
    }
    char link[40];
    if (dirfd == AT_FDCWD) {
        mcopy(link, "/proc/self/cwd", 15);
    } else {
        if (dirfd < 0) return 0;
        mcopy(link, "/proc/self/fd/", 14);
        link[14 + ph_put_int(link + 14, (u64)dirfd)] = '\0';
    }
    u64 pl = slen(path), last = 0;
    for (;;) {
        i64 r = sc(NR_READLINKAT, AT_FDCWD, (i64)link, (i64)out, 4000, 0, 0);
        if (r <= 0 || out[0] != '/') return 0;
        u64 n = (u64)r, hsh = 1469598103934665603ULL;
        for (u64 i = 0; i < n; i++) hsh = (hsh ^ (unsigned char)out[i]) * 1099511628211ULL;
        // not there under this name: unless the folder was given another one meanwhile
        if (hsh == last || n + 1 + pl + 1 > 4096) return 0;
        last = hsh;
        if (pl && n > 1) out[n++] = '/';
        mcopy(out + n, path, pl + 1);
        if (ph_clean(lk, out, making_dir)) return out;
    }
}

static const char *ph_at(struct ph_state *st, char *line, i64 dirfd, const char *path, char *out) {
    return ph_at_dir(st, line, dirfd, path, out, 0);
}

// Whether host path `host` is a directory: a rename's new name may then end in a slash
static int ph_is_dir(const char *host) {
    u64 sb[16];
    return host && sc(NR_NEWFSTATAT, AT_FDCWD, (i64)host, (i64)sb, AT_SYMLINK_NOFOLLOW_, 0, 0) == 0 && (ph_mode_of(sb) & S_IFMT_) == S_IFDIR_;
}

struct ph_iovec { void *base; u64 len; };
struct ph_msghdr { void *name; u32 namelen; u32 pad; struct ph_iovec *iov; u64 iovlen; void *control; u64 controllen; int flags; int pad2; };

// One request to the app (fields joined by tabs, written into `line`, 12K): its errno, and the file it sent
// hook/phonefolders.c phone_put_relative; *n is the line's length
static i64 ph_put_relative(const struct ph_state *st, char *line, u64 *n, i64 dirfd, const char *path, int *own) {
    *own = 0;
    if (!path || !path[0] || path[0] == '/') return -1;
    u64 start = *n, w = start, ups = 0;
    line[w++] = '\t';
    line[w++] = '@';
    u64 first = w;
    for (const char *p = path; *p;) {
        while (*p == '/') p++;
        u64 len = 0;
        while (p[len] && p[len] != '/') {
            if (p[len] == '\t' || p[len] == '\n') return -1;
            len++;
        }
        if (len == 0 || (len == 1 && p[0] == '.')) {
        } else if (len == 2 && p[0] == '.' && p[1] == '.') {
            if (w > first) {
                while (w > first && line[w - 1] != '/') w--;
                if (w > first) w--;
            } else ups++;
        } else {
            if (w + len + 2 > 12288) return -1;
            if (w > first) line[w++] = '/';
            mcopy(line + w, p, len);
            w += len;
        }
        p += len;
    }
    char up[3 * 64 + 2];
    if (w == first || ups > 64) return -1;
    i64 fd = dirfd;
    if (ups || dirfd == AT_FDCWD) {
        up[0] = '.';
        u64 u = 1;
        for (u64 i = 0; i < ups; i++, u += 3) mcopy(up + u, "/..", 3);
        up[u] = '\0';
        fd = sc(NR_OPENAT, dirfd, (i64)up, O_PATH_ | O_DIRECTORY_ | O_CLOEXEC_, 0, 0, 0);
        if (fd < 0) return -1;
        *own = 1;
    }
    // in a shadow tree: of its device, and not above the trees, which are in the shadow dir
    u64 sb[16], top[16], over[16];
    int in = sc(NR_FSTAT, fd, (i64)sb, 0, 0, 0, 0) == 0 && sb[0] == st->dev && sc(NR_NEWFSTATAT, AT_FDCWD, (i64)st->base, (i64)top, 0, 0, 0) == 0;
    i64 at = fd;
    int found = 0;
    for (int i = 0; in && !found && i < 256; i++) {
        i64 next = sc(NR_OPENAT, at, (i64)"..", O_PATH_ | O_DIRECTORY_ | O_CLOEXEC_, 0, 0, 0);
        if (at != fd) sc(NR_CLOSE, at, 0, 0, 0, 0, 0);
        at = fd;
        if (next < 0) break;
        at = next;
        if (sc(NR_FSTAT, next, (i64)over, 0, 0, 0, 0) != 0) break;
        found = over[0] == top[0] && over[1] == top[1];
        if (over[0] == sb[0] && over[1] == sb[1]) break;
        sb[0] = over[0];
        sb[1] = over[1];
    }
    if (at != fd) sc(NR_CLOSE, at, 0, 0, 0, 0, 0);
    if (!found) {
        if (*own) sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
        *own = 0;
        return -1;
    }
    *n = w;
    return fd;
}

// hook/phonefolders.c phone_is_app
static int ph_is_app(i64 s) {
    u32 peer[3], len = sizeof(peer);
    return sc(NR_GETSOCKOPT, s, 1 /* SOL_SOCKET */, 17 /* SO_PEERCRED */, (i64)peer, (i64)&len, 0) == 0 &&
           (peer[1] == 0 || peer[1] == (u32)sc(NR_GETUID, 0, 0, 0, 0, 0, 0));
}

struct ph_name { i64 dirfd; const char *path; };

static i64 ph_ask_named(const struct ph_state *st, char *line, const char *op, const char *a, const char *b, const struct ph_name *names,
                        i64 *fd_out, int cloexec) {
    if (fd_out) *fd_out = -1;
    u64 n = slen(op);
    mcopy(line, op, n);
    const char *f[2] = { a, b };
    i64 answer = E_IO, s = -1, dirs[2];
    int own[2] = { 0, 0 }, ndirs = 0;
    for (int i = 0; i < 2 && f[i]; i++) {
        if (names && names[i].path) {
            dirs[ndirs] = ph_put_relative(st, line, &n, names[i].dirfd, names[i].path, &own[ndirs]);
            if (dirs[ndirs] >= 0) {
                ndirs++;
                continue;
            }
        }
        line[n++] = '\t';
        n = ph_put_path(st, line, n, f[i], 12288);
        if (n == 0) {
            answer = E_NAMETOOLONG;
            goto done;
        }
    }
    line[n++] = '\n';
    s = sc(NR_SOCKET, 1 /* AF_UNIX */, 1 /* SOCK_STREAM */ | O_CLOEXEC_, 0, 0, 0, 0);
    if (s < 0) goto done;
    char addr[2 + 108];
    addr[0] = 1;
    addr[1] = 0;
    addr[2] = 0;
    mcopy(addr + 3, st->sock, st->sock_len);
    i64 r;
    do r = sc(NR_CONNECT, s, (i64)addr, (i64)(3 + st->sock_len), 0, 0, 0); while (r == -4);
    if (r == 0 && ph_is_app(s)) {
        u64 sent = 0;
        while (sent < n) {
            u64 with[3];  // a cmsghdr (16 bytes) and two ints
            struct ph_iovec part = { line + sent, n - sent };
            struct ph_msghdr out = { 0, 0, 0, &part, 1, 0, 0, 0, 0 };
            if (!sent && ndirs) {
                with[0] = 16 + 4 * (u64)ndirs;
                ((u32 *)with)[2] = 1;  // SOL_SOCKET
                ((u32 *)with)[3] = 1;  // SCM_RIGHTS
                ((int *)with)[4] = (int)dirs[0];
                ((int *)with)[5] = ndirs > 1 ? (int)dirs[1] : 0;
                out.control = with;
                out.controllen = sizeof(with);
            }
            i64 w = sc(NR_SENDMSG, s, (i64)&out, 0x4000 /* MSG_NOSIGNAL */, 0, 0, 0);
            if (w == -4) continue;
            if (w <= 0) break;
            sent += (u64)w;
        }
        char reply[32];
        u64 got = 0;
        int nl = 0;
        while (sent == n && got < sizeof(reply) - 1 && !nl) {
            u64 control[4];  // a cmsghdr (16 bytes) and room for one int
            struct ph_iovec iov = { reply + got, sizeof(reply) - 1 - got };
            struct ph_msghdr msg = { 0, 0, 0, &iov, 1, control, sizeof(control), 0, 0 };
            i64 m = sc(NR_RECVMSG, s, (i64)&msg, cloexec ? 0x40000000 /* MSG_CMSG_CLOEXEC */ : 0, 0, 0, 0);
            if (m == -4) continue;
            if (m <= 0) break;
            if (msg.controllen >= 20 && control[0] >= 20 && ((u32 *)control)[2] == 1 /* SOL_SOCKET */ &&
                ((u32 *)control)[3] == 1 /* SCM_RIGHTS */) {
                i64 fd = ((int *)control)[4];
                if (fd_out && *fd_out < 0) *fd_out = fd;
                else sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
            }
            for (u64 j = 0; j < (u64)m; j++)
                if (reply[got + j] == '\n') nl = 1;
            got += (u64)m;
        }
        if (nl) {
            answer = 0;
            for (u64 j = 0; j < got && reply[j] >= '0' && reply[j] <= '9'; j++) answer = answer * 10 + (reply[j] - '0');
        }
    }
done:
    if (s >= 0) sc(NR_CLOSE, s, 0, 0, 0, 0, 0);
    for (int i = 0; i < ndirs; i++)
        if (own[i]) sc(NR_CLOSE, dirs[i], 0, 0, 0, 0, 0);
    if (answer != 0 && fd_out && *fd_out >= 0) {
        sc(NR_CLOSE, *fd_out, 0, 0, 0, 0, 0);
        *fd_out = -1;
    }
    if (answer == 0 && fd_out && *fd_out < 0) answer = E_IO;
    return answer;
}

static i64 ph_ask(const struct ph_state *st, char *line, const char *op, const char *a, const char *b, i64 *fd_out, int cloexec) {
    return ph_ask_named(st, line, op, a, b, 0, fd_out, cloexec);
}

static u64 ph_now_ms(void) {
    i64 ts[2] = { 0, 0 };
    sc(NR_CLOCK_GETTIME, 1 /* CLOCK_MONOTONIC */, (i64)ts, 0, 0, 0, 0);
    return (u64)ts[0] * 1000u + (u64)ts[1] / 1000000u;
}

static void ph_list(struct ph_state *st, char *line, const char *dir) {
    u64 hsh = 1469598103934665603ULL;
    for (const char *p = dir; *p; p++) hsh = (hsh ^ (unsigned char)*p) * 1099511628211ULL;
    u32 slot = (u32)(hsh % PH_LISTED);
    u64 now = ph_now_ms();
    if (__atomic_load_n(&st->listed_hash[slot], __ATOMIC_RELAXED) == hsh &&
        now - __atomic_load_n(&st->listed_at[slot], __ATOMIC_RELAXED) < 1000) return;
    if (ph_ask(st, line, "LIST", dir, 0, 0, 1) == 0) {
        __atomic_store_n(&st->listed_at[slot], now, __ATOMIC_RELAXED);
        __atomic_store_n(&st->listed_hash[slot], hsh, __ATOMIC_RELAXED);
    }
}

static u32 ph_mode_of(const u64 *sb) { return ((const u32 *)sb)[4]; }

// The shadow of `host` brought up to date: its directory's listing, and its own if it is a directory
static void ph_prepare(struct ph_state *st, char *line, char *tmp, const char *host) {
    u32 bl = 0;
    if (!ph_in_len(st, host, &bl)) return;
    u64 n = slen(host);
    if (n >= 4096) return;
    mcopy(tmp, host, n + 1);
    while (n > 1 && tmp[n - 1] == '/') tmp[--n] = '\0';
    u64 cut = n;
    while (cut > 0 && tmp[cut] != '/') cut--;
    if (cut > bl) {
        tmp[cut] = '\0';
        ph_list(st, line, tmp);
        tmp[cut] = '/';
    }
    u64 sb[16];
    if (sc(NR_NEWFSTATAT, AT_FDCWD, (i64)tmp, (i64)sb, 0, 0, 0) == 0 && (ph_mode_of(sb) & S_IFMT_) == S_IFDIR_)
        ph_list(st, line, tmp);
}

// The shadow tree's nodes as Linux should see them (hook/phonefolders.c phone_present_mode)
static void ph_fix_mode(u32 *mode) {
    if ((*mode & S_IFMT_) == S_IFDIR_ && (*mode & 07777) == 01500) *mode = S_IFDIR_ | 0755;
    else if ((*mode & S_IFMT_) == S_IFREG_ && (*mode & 07777) == 0) *mode = S_IFREG_ | 0644;
}

// As hook/phonefolders.c phone_shown_ino
static u64 ph_shown_ino(const struct ph_state *st, u64 dev, u64 ino) {
    if (!st->ids || dev != st->dev) return ino;
    u64 slot = (ino * 0x9E3779B97F4A7C15ull) >> 49;
    for (u32 n = 0; n < PH_IDS; n++, slot = (slot + 1) % PH_IDS) {
        u64 key = __atomic_load_n(&st->ids[slot][0], __ATOMIC_ACQUIRE);
        if (!key) break;
        if (key == ino) return __atomic_load_n(&st->ids[slot][1], __ATOMIC_ACQUIRE);
    }
    return ino;
}

// As hook/phonefolders.c phone_file
static const u64 *ph_file(const struct ph_state *st, u64 dev, u64 ino) {
    if (!st->files) return 0;
    u64 slot = (ino * 0x9E3779B97F4A7C15ull) >> 45;
    for (u32 n = 0; n < PH_FILES; n++, slot = (slot + 1) % PH_FILES) {
        u64 key = __atomic_load_n(&st->files[slot][0], __ATOMIC_ACQUIRE);
        if (!key) break;
        if (key == ino && st->files[slot][1] == dev) return st->files[slot];
    }
    return 0;
}

// As hook/files.c phone_entries
static void ph_entries(const struct ph_state *st, i64 fd, char *entries, i64 n) {
    int looked = 0;
    for (i64 at = 0; at + 18 < n;) {
        u64 *ino = (u64 *)(entries + at), shown = ph_shown_ino(st, st->dev, *ino);
        u16 length = *(u16 *)(entries + at + 16);
        if (shown != *ino) {
            u64 sb[16];
            if (!looked && (sc(NR_FSTAT, fd, (i64)sb, 0, 0, 0, 0) != 0 || sb[0] != st->dev)) return;
            looked = 1;
            *ino = shown;
        }
        if (!length) return;
        at += length;
    }
}

// stat() of a file that is written through the app, as hook/phonefolders.c phone_present_written
static i64 ph_present_written(struct ph_state *st, char *line, const char *host, const struct ph_name *name, u64 *sb) {
    if ((ph_mode_of(sb) & S_IFMT_) != S_IFREG_ || sb[0] != st->dev) return 0;
    const u64 *file = ph_file(st, sb[0], sb[1]);
    u64 state = file ? __atomic_load_n(&file[3], __ATOMIC_ACQUIRE) : 0;
    if (!state) return 0;
    for (int i = 0; i < 16; i++) {
        u64 now[16], asked = sb[1];
        if (state == 1) {
            i64 e = ph_ask_named(st, line, "REFRESH", host, 0, name, 0, 1);
            if (e && e != E_NOENT) return -e;
        }
        int named = name[0].path && name[0].path[0];
        if (sc(NR_NEWFSTATAT, named ? name[0].dirfd : AT_FDCWD, named ? (i64)name[0].path : (i64)host, (i64)now, AT_SYMLINK_NOFOLLOW_, 0, 0) != 0 || (ph_mode_of(now) & S_IFMT_) != S_IFREG_ ||
            now[0] != sb[0]) return 0;
        sb[1] = now[1];
        sb[6] = now[6];  // size
        for (int k = 8; k <= 14; k++) sb[k] = now[k];  // blocks and the three times
        if (now[1] == asked) return 0;
        file = ph_file(st, now[0], now[1]);
        state = file ? __atomic_load_n(&file[3], __ATOMIC_ACQUIRE) : 0;
        if (!state) return 0;
    }
    return 0;
}

// A stat buffer of a file the app opened, given its shadow's identity
static void ph_present_identity(struct ph_state *st, u64 *sb) {
    const u64 *file = ph_file(st, sb[0], sb[1]);
    u64 shown = file ? __atomic_load_n(&file[2], __ATOMIC_ACQUIRE) : 0;
    if (shown) {
        sb[0] = st->dev;
        sb[1] = shown;
    } else sb[1] = ph_shown_ino(st, sb[0], sb[1]);
}

// A change of mode or times in a shadow tree, as hook/phonefolders.c phone_mode_at and phone_times_at;
// 1 for flags that are not for the app.
static i64 ph_meta(struct ph_state *st, char *line, i64 nr, const i64 *a, const char *host) {
    i64 flags = nr == NR_FCHMODAT ? 0 : a[3];
    if (flags & ~(i64)(AT_SYMLINK_NOFOLLOW_ | (nr == NR_UTIMENSAT ? AT_EMPTY_PATH_ : 0))) return 1;
    if (nr == NR_UTIMENSAT && a[2]) {
        const i64 *ts = (const i64 *)a[2];
        for (int i = 0; i < 2; i++) {
            i64 ns = ts[2 * i + 1];
            if (ns != UTIME_NOW_ && ns != UTIME_OMIT_ && (ns < 0 || ns >= 1000000000l)) return -E_INVAL;
        }
    }
    u64 sb[16];
    i64 r = sc(NR_NEWFSTATAT, a[0], a[1], (i64)sb, flags, 0, 0);
    if (r != 0) return r;
    int dir = (ph_mode_of(sb) & S_IFMT_) == S_IFDIR_;
    if (nr != NR_UTIMENSAT) return ((u32)a[2] & 07777u) == (dir ? 0755u : 0644u) ? 0 : -E_PERM;
    const i64 *ts = (const i64 *)a[2];
    if (ts && ts[1] == UTIME_OMIT_ && ts[3] == UTIME_OMIT_) return 0;
    if (dir) return -E_PERM;
    i64 fd;
    const struct ph_name name[2] = { { a[0], (const char *)a[1] }, { 0, 0 } };
    i64 e = ph_ask_named(st, line, "OPEN", host, "0", name, &fd, 1);
    if (e) return -e;
    r = sc(NR_UTIMENSAT, fd, 0, a[2], 0, 0, 0);
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    if (r == 0) ph_ask(st, line, "REFRESH", host, 0, 0, 1);
    return r;
}

// What a call the kernel refused in a shadow tree becomes: the app does it. `r` is the call's
// result, a[] its arguments after mapping. Returns r when it is not one for the app.
static i64 ph_after(struct ph_state *st, char *slot, i64 nr, i64 *a, i64 r) {
    if (r != -E_ACCES && r != -E_PERM && r != -E_ROFS && r != -E_XDEV) return r;
    // the argv and environment areas, which the call no longer needs (PH_LINE: see with_paths)
    char *line = slot + PH_LINE;
    char *pa = slot + SLOT_ARGV, *pb = slot + SLOT_ARGV + 4096;
    switch (nr) {
    case NR_OPENAT: {
        if (r == -E_XDEV) return r;
        const char *host = ph_at(st, line, a[0], (const char *)a[1], pa);
        if (!ph_in(st, host)) return r;
        i64 flags = a[2];
        u64 sb[16];
        int exists = sc(NR_NEWFSTATAT, a[0], a[1], (i64)sb, 0, 0, 0) == 0;
        if ((flags & (O_CREAT_ | O_DIRECTORY_)) == (O_CREAT_ | O_DIRECTORY_)) return -E_INVAL;
        if (exists && (ph_mode_of(sb) & S_IFMT_) == S_IFDIR_) return -E_ISDIR;
        if (!exists && !(flags & O_CREAT_)) return r;
        if (exists && (flags & O_DIRECTORY_)) return -E_NOTDIR;
        char text[16];
        text[ph_put_int(text, (u64)(flags & (O_ACCMODE_ | O_CREAT_ | O_EXCL_ | O_TRUNC_)))] = '\0';
        i64 fd;
        const struct ph_name name[2] = { { a[0], (const char *)a[1] }, { 0, 0 } };
        i64 e = ph_ask_named(st, line, "OPEN", host, text, name, &fd, (flags & O_CLOEXEC_) != 0);
        if (e) return -e;
        // as hook/phonefolders.c phone_open: the flags asked for, and no others
        i64 had = sc(NR_FCNTL, fd, 3 /* F_GETFL */, 0, 0, 0, 0);
        i64 status = had < 0 ? 0 : (had & ~(i64)(O_APPEND_ | O_NONBLOCK_)) | (flags & (O_APPEND_ | O_NONBLOCK_));
        if (had >= 0 && status != had) sc(NR_FCNTL, fd, 4 /* F_SETFL */, status, 0, 0, 0);
        return fd;
    }
    case NR_MKDIRAT: case NR_UNLINKAT: {
        if (r == -E_XDEV) return r;
        const char *host = ph_at_dir(st, line, a[0], (const char *)a[1], pa, nr == NR_MKDIRAT);
        if (!ph_in(st, host)) return r;
        const char *op = nr == NR_MKDIRAT ? "MKDIR" : (a[2] & AT_REMOVEDIR_) ? "RMDIR" : "UNLINK";
        const struct ph_name name[2] = { { a[0], (const char *)a[1] }, { 0, 0 } };
        return -ph_ask_named(st, line, op, host, 0, name, 0, 1);
    }
    case NR_RENAMEAT: case NR_RENAMEAT2: {
        const char *from = ph_at(st, line, a[0], (const char *)a[1], pa);
        const char *to = ph_at_dir(st, line, a[2], (const char *)a[3], pb, ph_is_dir(from));
        int fi = ph_in(st, from), ti = ph_in(st, to);
        if (!fi && !ti) return r;
        if (fi != ti) return -E_XDEV;
        u32 flags = nr == NR_RENAMEAT2 ? (u32)a[4] : 0;
        if (flags & ~RENAME_NOREPLACE_) return -E_INVAL;
        u64 sb[16];
        if ((flags & RENAME_NOREPLACE_) && sc(NR_NEWFSTATAT, a[2], a[3], (i64)sb, AT_SYMLINK_NOFOLLOW_, 0, 0) == 0)
            return -E_EXIST;
        const struct ph_name names[2] = { { a[0], (const char *)a[1] }, { a[2], (const char *)a[3] } };
        return -ph_ask_named(st, line, (flags & RENAME_NOREPLACE_) ? "RENAME_NOREPLACE" : "RENAME", from, to, names, 0, 1);
    }
    case NR_TRUNCATE: {
        const char *host = ph_at(st, line, AT_FDCWD, (const char *)a[0], pa);
        if (r == -E_XDEV || !ph_in(st, host)) return r;
        i64 fd;
        const struct ph_name name[2] = { { AT_FDCWD, (const char *)a[0] }, { 0, 0 } };
        i64 e = ph_ask_named(st, line, "OPEN", host, "1", name, &fd, 1);
        if (e) return -e;
        i64 t = sc(NR_FTRUNCATE, fd, a[1], 0, 0, 0, 0);
        sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
        return t;
    }
    case NR_FCHMODAT: case NR_FCHMODAT2: case NR_UTIMENSAT: {
        const char *host = ph_at(st, line, a[0], (const char *)a[1], pa);
        if (!ph_in(st, host)) return r;
        i64 m = ph_meta(st, line, nr, a, host);
        return m == 1 ? r : m;
    }
    case NR_FACCESSAT: case NR_FACCESSAT2: {
        // the shadow's modes keep Linux out; through the app its files can be read and written (the hook's faccessat)
        if (r == -E_XDEV) return r;
        const char *host = ph_at(st, line, a[0], (const char *)a[1], pa);
        if (!ph_in(st, host)) return r;
        u64 sb[16];
        if (sc(NR_NEWFSTATAT, AT_FDCWD, (i64)host, (i64)sb, 0, 0, 0) != 0) return r;
        if ((a[2] & 1 /* X_OK */) && (ph_mode_of(sb) & S_IFMT_) != S_IFDIR_) return r;
        return 0;
    }
    default:
        return r;
    }
}

// ---- The entry ---------------------------------------------------------------------------

// Rewrites the path arguments `i1` and `i2` (an index into a[], -1: none) that are absolute, makes
// the call, and shows the program the paths it expects in what the call returns.
// Whether a call names the file a[0] by an empty name: AT_EMPTY_PATH
static int ph_empty_path(i64 nr, const i64 *a) {
    switch (nr) {
    case NR_NEWFSTATAT: case NR_UTIMENSAT: case NR_FCHMODAT2: return (a[3] & AT_EMPTY_PATH_) != 0;
    case NR_STATX: return (a[2] & AT_EMPTY_PATH_) != 0;
    default: return 0;
    }
}

// Whether an open of `host` in a shadow tree goes to the app before the kernel: one that creates, or
// writes or truncates a file that is there (a missing one is the kernel's ENOENT)
static int ph_open_first(i64 flags, const char *host) {
    if (flags & O_PATH_) return 0;
    if (flags & O_CREAT_) return 1;
    if ((flags & O_ACCMODE_) == 0 && !(flags & O_TRUNC_)) return 0;
    u64 sb[16];
    return sc(NR_NEWFSTATAT, AT_FDCWD, (i64)host, (i64)sb, 0, 0, 0) == 0;
}

// Whether a socket's name is in a chosen folder, which Android's storage cannot hold (hook/phonefolders.c)
static int ph_socket_in_tree(const struct gosys_hdr *h, u32 *held, const unsigned char *sa, i64 len) {
    if (!sa || len <= 2 || len > 128 || sa[0] != 1 /* AF_UNIX */ || sa[1] != 0 || sa[2] == 0) return 0;
    char *slot = take_slot(h, held);
    struct ph_state *st = ph_get(h, slot + SLOT_ENV);
    if (!st) return 0;
    char *name = slot + SLOT_PATH_A;
    u64 max = (u64)len - 2;
    if (max > 108) max = 108;
    mcopy(name, (const char *)sa + 2, max);
    name[max] = '\0';
    struct ph_look look = { st, slot + PH_LINE, 0 };
    const char *shadow = name[0] == '/' ? ph_map(&look, name, slot + SLOT_PATH_B, SLOT_PATH_CAP, slot + PH_TMP) : 0;
    return ph_in(st, ph_at(st, slot + PH_LINE, AT_FDCWD, shadow ? shadow : name, slot + SLOT_ARGV));
}

static i64 with_sockaddr(const struct gosys_hdr *h, u32 *held, i64 nr, i64 a0, i64 a1, i64 a2) {
    const unsigned char *sa = (const unsigned char *)a1;
    if (nr == NR_BIND && ph_socket_in_tree(h, held, sa, a2)) return -E_PERM;
    if (!sa || a2 < 4 || a2 > 128 || sa[0] != 1 /* AF_UNIX */ || sa[1] != 0 || sa[2] != '/')
        return sc(nr, a0, a1, a2, 0, 0, 0);
    char *slot = take_slot(h, held);
    char *orig = slot + SLOT_PATH_A;
    u64 max = (u64)a2 - 2;
    if (max > 108) max = 108;
    mcopy(orig, (const char *)sa + 2, max);
    orig[max] = '\0';
    const char *rw = rw_path(h, orig, slot + SLOT_PATH_B, SLOT_PATH_CAP);
    u64 rl = slen(rw);
    char *out = slot + SLOT_ARGV;
    out[0] = 1;
    out[1] = 0;
    if (rl < 108) {
        mcopy(out + 2, rw, rl + 1);
        return sc(nr, a0, (i64)out, (i64)(2 + rl + 1), 0, 0, 0);
    }
    u64 hash = 14695981039346656037ULL;
    for (const char *p = rw; *p; p++) {
        hash ^= (unsigned char)*p;
        hash *= 1099511628211ULL;
    }
    u64 n = h->root_len;
    if (n + 5 + 11 + 16 + 1 > 108) return sc(nr, a0, a1, a2, 0, 0, 0);
    mcopy(out + 2, h->root, n);
    mcopy(out + 2 + n, "/tmp/.ctx_sock_", 15);
    put_hex16(out + 2 + n + 15, hash);
    out[2 + n + 15 + 16] = '\0';
    return sc(nr, a0, (i64)out, (i64)(2 + n + 15 + 16 + 1), 0, 0, 0);
}

// Whether `p` names this process's own executable in /proc
static int self_exe_link(const char *p) {
    if (!p || !pre(p, "/proc", 5) || p[5] != '/') return 0;
    p += 6;
    if (same_str(p, "self/exe") || same_str(p, "thread-self/exe")) return 1;
    u64 pid = 0;
    const char *d = p;
    while (*d >= '0' && *d <= '9') pid = pid * 10 + (u64)(*d++ - '0');
    return d > p && same_str(d, "/exe") && (i64)pid == sc(172 /* getpid */, 0, 0, 0, 0, 0, 0);
}

// ---- Given rights ------------------------------------------------------------------------
// The mode a file or folder is shown with that was given its owner's rights: hook/lend.c, whose files, order and
// lock these keep to.

#define LENT_TEXT 4096u  // LENT_MAX of hook/lend.c, in the slot's environment area
// What is too large for a goroutine's stack is where these calls, which have one path, need no second one
#define LENT_SB(text, i) ((u64 *)((text) - SLOT_ENV + SLOT_PATH_B) + 16 * (i))
#define S_ISUID_ 04000u
#define S_ISVTX_ 01000u
#define E_INTR 4
#define E_NOSPC 28
#define E_NODATA 61
#define E_OPNOTSUPP 95

static const char k_lent_xattr[] = "user.droiddeck.mode";

static u32 lent_mark(u32 mode) {
    return (mode & S_IFMT_) == S_IFDIR_ ? S_ISUID_ : (mode & S_IFMT_) == S_IFREG_ ? S_ISVTX_ : 0;
}

static u32 lent_mode_of(const u64 *sb) { return ((const u32 *)sb)[4]; }

static u64 lent_put(char *out, u64 v, u32 base) {
    char d[24];
    u64 k = 0;
    do { d[k++] = (char)('0' + v % base); v /= base; } while (v);
    for (u64 j = 0; j < k; j++) out[j] = d[k - 1 - j];
    return k;
}

// A number and the space or end after it; 0 when there is none
static int lent_num(const char **p, const char *end, u32 base, u64 *v) {
    const char *s = *p;
    *v = 0;
    while (s < end && *s >= '0' && (u32)(*s - '0') < base) *v = *v * base + (u64)(*s++ - '0');
    if (s == *p) return 0;
    if (s < end && *s == ' ') s++;
    *p = s;
    return 1;
}

static void lent_notes_path(const struct gosys_hdr *h, char *text) {
    static const char name[] = "/var/lib/droiddeck-lent";
    mcopy(text, h->root, h->root_len);
    mcopy(text + h->root_len, name, sizeof(name));
}

// The notes' file; its path is in `text`
static i64 lent_open_notes(const struct gosys_hdr *h, char *text) {
    static const char dirs[] = "/var/lib";
    const i64 flags = 2 /* O_RDWR */ | O_CREAT_;
    if (h->root_len == 0) return -E_NOENT;
    lent_notes_path(h, text);
    i64 fd = sc(NR_OPENAT, AT_FDCWD, (i64)text, flags | O_CLOEXEC_ | O_NOFOLLOW_, 0600, 0, 0);
    if (fd != -E_NOENT) return fd;
    for (u64 n = 4; n <= sizeof(dirs) - 1; n += 4) {
        text[h->root_len + n] = '\0';
        sc(NR_MKDIRAT, AT_FDCWD, (i64)text, 0755, 0, 0, 0);
        text[h->root_len + n] = '/';
    }
    return sc(NR_OPENAT, AT_FDCWD, (i64)text, flags | O_CLOEXEC_ | O_NOFOLLOW_, 0600, 0, 0);
}

static i64 lent_lock(const struct gosys_hdr *h, char *text, int how) {
    i64 fd = lent_open_notes(h, text);
    if (fd < 0) return fd;
    i64 r;
    while ((r = sc(NR_FLOCK, fd, how, 0, 0, 0, 0)) == -E_INTR) {}
    if (r == 0) return fd;
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    return r;
}

static void lent_unlock(i64 fd) {
    if (fd < 0) return;
    sc(NR_FLOCK, fd, 8 /* LOCK_UN */, 0, 0, 0, 0);
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
}

static void lent_link(char *out, i64 fd) {
    static const char dir[] = "/proc/self/fd/";
    mcopy(out, dir, sizeof(dir) - 1);
    out[sizeof(dir) - 1 + lent_put(out + sizeof(dir) - 1, (u64)fd, 10)] = '\0';
}

// 1, 0 when nothing is kept, -1 when it cannot be read
static int lent_kept(i64 fd, u32 *mode, u32 *given) {
    char link[40], text[32];
    lent_link(link, fd);
    i64 n = sc(NR_GETXATTR, (i64)link, (i64)k_lent_xattr, (i64)text, sizeof(text), 0, 0);
    if (n < 0) return n == -E_NODATA || n == -E_OPNOTSUPP ? 0 : -1;
    const char *p = text;
    u64 m, g;
    if (!lent_num(&p, text + n, 8, &m) || !lent_num(&p, text + n, 8, &g)) return 0;
    *mode = (u32)m;
    *given = (u32)g;
    return 1;
}

// The last note of the file `sb` is, that has the mode it was given. With `older`, its notes before there go.
static int lent_noted(i64 notes, char *text, const u64 *sb, u32 *mode, i64 older) {
    i64 n = sc(NR_PREAD64, notes, (i64)text, LENT_TEXT, 0, 0, 0);
    int found = 0;
    const char *end = text + (n > 0 ? n : 0);
    for (const char *p = text; p < end;) {
        const char *e = p;
        while (e < end && *e != '\n') e++;
        u64 dev, ino, m, given;
        i64 line = p - text;
        if (e < end && lent_num(&p, e, 10, &dev) && lent_num(&p, e, 10, &ino) && lent_num(&p, e, 8, &m) && lent_num(&p, e, 8, &given) &&
            dev == sb[0] && ino == sb[1]) {
            if (line < older) sc(NR_PWRITE64, notes, (i64)"x", 1, line, 0, 0);
            if (given == (lent_mode_of(sb) & 07777u)) {
                *mode = (u32)m;
                found = 1;
            }
        }
        p = e + 1;
    }
    return found;
}

static i64 lent_open(i64 dirfd, const char *path, i64 flags) {
    if (path && !path[0] && dirfd == AT_FDCWD) path = ".";
    if (!path || !path[0]) return dirfd;
    return sc(NR_OPENAT, dirfd, (i64)path, O_PATH_ | O_CLOEXEC_ | ((flags & AT_SYMLINK_NOFOLLOW_) ? O_NOFOLLOW_ : 0), 0, 0, 0);
}

static int lent_exhausted(i64 err) { return err == -12 /* ENOMEM */ || err == -23 /* ENFILE */ || err == -24 /* EMFILE */; }

static void lent_close(i64 fd, i64 dirfd) {
    if (fd >= 0 && fd != dirfd) sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
}

// hook/lend.c lent_present(), with -errno
static i64 lent_present(const struct gosys_hdr *h, char *text, u64 dev, u64 ino, u32 *mode, i64 dirfd, const char *path, i64 flags) {
    i64 fd = lent_open(dirfd, path, flags);
    u64 *sb = LENT_SB(text, 0), *size = LENT_SB(text, 1);
    i64 same = 0;
    if (fd < 0 && lent_exhausted(fd)) return fd;
    if (fd >= 0 && sc(NR_FSTAT, fd, (i64)sb, 0, 0, 0, 0) == 0 && sb[0] == dev && sb[1] == ino && lent_mode_of(sb) == *mode) {
        same = 1;
        u32 shown = 0, given = 0;
        lent_notes_path(h, text);
        int quiet = sc(NR_NEWFSTATAT, AT_FDCWD, (i64)text, (i64)size, AT_SYMLINK_NOFOLLOW_, 0, 0) == 0 && size[6] == 0;
        if (!quiet || lent_kept(fd, &shown, &given) != 1 || given != (*mode & 07777u)) {
            shown = *mode & 07777u;
            i64 notes = lent_lock(h, text, 2 /* LOCK_EX */);
            if (notes >= 0) {
                same = sc(NR_FSTAT, fd, (i64)sb, 0, 0, 0, 0) == 0 && lent_mode_of(sb) == *mode;
                u32 kept;
                if (same && (lent_noted(notes, text, sb, &kept, 0) || (lent_kept(fd, &kept, &given) == 1 && given == shown))) shown = kept;
            } else if (lent_exhausted(notes)) {
                same = notes;
            }
            lent_unlock(notes);
        }
        if (same > 0) *mode = (*mode & S_IFMT_) | shown;
    }
    lent_close(fd, dirfd);
    return same;
}

// What newfstatat(), fstat() or statx() gave, with the mode to show; the call is made again when the file changed
static i64 lent_shown(const struct gosys_hdr *h, char *text, i64 nr, const i64 *a, i64 r) {
    while (r == 0) {
        u32 mode;
        u64 dev, ino;
        if (nr == NR_STATX) {
            const u32 *sx = (const u32 *)a[4];
            if ((sx[0] & 0x103u) != 0x103u /* STATX_TYPE, STATX_MODE, STATX_INO */) return r;
            mode = ((const u16 *)sx)[14];
            dev = (sx[35] & 0xffu) | ((u64)sx[34] << 8) | ((u64)(sx[35] & ~0xffu) << 12);
            ino = ((const u64 *)sx)[4];
        } else {
            const u64 *sb = (const u64 *)(nr == NR_FSTAT ? a[1] : a[2]);
            mode = lent_mode_of(sb);
            dev = sb[0];
            ino = sb[1];
        }
        if (!(mode & lent_mark(mode))) return r;
        i64 told = lent_present(h, text, dev, ino, &mode, a[0], nr == NR_FSTAT ? 0 : (const char *)a[1], nr == NR_STATX ? a[2] : nr == NR_NEWFSTATAT ? a[3] : 0);
        if (told < 0) return told;
        if (told) {
            if (nr == NR_STATX) ((u16 *)a[4])[14] = (u16)mode;
            else ((u32 *)(nr == NR_FSTAT ? a[1] : a[2]))[4] = mode;
            return r;
        }
        r = sc(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    }
    return r;
}

// Whether a stat has a mode that lent_shown() has to look at
static int lent_asks(i64 nr, const i64 *a) {
    u32 mode = nr == NR_STATX ? ((const u16 *)a[4])[14] : lent_mode_of((const u64 *)(nr == NR_FSTAT ? a[1] : a[2]));
    return (mode & lent_mark(mode)) != 0;
}

// hook/lend.c lent_chmod_marked(): 1 when nothing is kept, and the call is made as any other
static i64 lent_chmod_marked(i64 notes, char *text, i64 dirfd, const char *path, u32 mode, i64 flags) {
    i64 fd = lent_open(dirfd, path, flags), r = 1;
    u64 *sb = LENT_SB(text, 0), *then = LENT_SB(text, 1), *at = LENT_SB(text, 2);
    char link[40];
    if (fd < 0 && lent_exhausted(fd)) return fd;
    if (fd < 0 || sc(NR_FSTAT, fd, (i64)sb, 0, 0, 0, 0) != 0 || !(mode & lent_mark(lent_mode_of(sb)))) {
        lent_close(fd, dirfd);
        return r;
    }
    for (int i = 0; i < 16; i++) then[i] = sb[i];
    ((u32 *)then)[4] = (lent_mode_of(sb) & S_IFMT_) | mode;
    u32 was = 0, given = 0;
    int kept = lent_kept(fd, &was, &given), noted = lent_noted(notes, text, then, &was, 0);
    if (noted || kept < 0 || (kept == 1 && given == mode)) {
        lent_link(link, fd);
        u64 n = lent_put(text, sb[0], 10);
        text[n++] = ' ';
        n += lent_put(text + n, sb[1], 10);
        for (int i = 0; i < 2; i++) {
            text[n++] = ' ';
            n += lent_put(text + n, mode, 8);
        }
        text[n++] = ' ';
        i64 l = sc(NR_READLINKAT, AT_FDCWD, (i64)link, (i64)(text + n), 4095, 0, 0);
        for (i64 i = 0; i < l; i++)
            if (text[n + (u64)i] == '\n') l = 0;
        r = -E_NOSPC;
        if (sc(NR_FSTAT, notes, (i64)at, 0, 0, 0, 0) == 0) {
            if (l > 0 && at[6] + n + (u64)l + 1 < LENT_TEXT) n += (u64)l;
            text[n++] = '\n';
            if (at[6] + n < LENT_TEXT && sc(NR_PWRITE64, notes, (i64)text, (i64)n, (i64)at[6], 0, 0) == (i64)n) {
                lent_noted(notes, text, then, &was, (i64)at[6]);
                r = sc(NR_FCHMODAT, AT_FDCWD, (i64)link, mode, 0, 0, 0);
            }
            i64 gone = r == 0 ? sc(NR_REMOVEXATTR, (i64)link, (i64)k_lent_xattr, 0, 0, 0, 0) : 0;
            if (gone == 0 || gone == -E_NODATA) sc(NR_FTRUNCATE, notes, (i64)at[6], 0, 0, 0, 0);
        }
    }
    lent_close(fd, dirfd);
    return r;
}

static i64 lent_chmod(const struct gosys_hdr *h, char *text, i64 nr, const i64 *a) {
    u32 mode = (u32)(nr == NR_FCHMOD ? a[1] : a[2]) & 07777u;
    i64 flags = nr == NR_FCHMODAT2 ? a[3] : 0, r = 1;
    const char *path = nr == NR_FCHMOD ? 0 : (const char *)a[1];
    int marked = (mode & (S_ISUID_ | S_ISVTX_)) != 0;
    i64 notes = lent_lock(h, text, marked ? 2 /* LOCK_EX */ : 1 /* LOCK_SH */);
    if (lent_exhausted(notes)) return notes;
    int whole = nr == NR_FCHMOD || (path && (path[0] || (flags & AT_EMPTY_PATH_)));
    if (marked && notes >= 0 && whole && !(flags & ~(i64)(AT_SYMLINK_NOFOLLOW_ | AT_EMPTY_PATH_)))
        r = lent_chmod_marked(notes, text, a[0], path, mode, flags);
    if (r == 1) r = sc(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    lent_unlock(notes);
    return r;
}

static i64 with_paths(const struct gosys_hdr *h, u32 *held, i64 nr, i64 *a, int i1, int i2) {
    char *slot = take_slot(h, held);
    // the program runs from a patched copy: its own path is the one it was started by
    if (nr == NR_READLINKAT && h->exe_len && h->exe_len < GOSYS_PATH_MAX && self_exe_link((const char *)a[1])) {
        if (a[3] <= 0) return -E_INVAL;
        char *out = slot + SLOT_PATH_A;
        mcopy(out, h->exe, h->exe_len);
        i64 n = unmap_prefix(h, out, (i64)h->exe_len, 0);
        if ((u64)n > (u64)a[3]) n = a[3];
        mcopy((char *)a[2], out, (u64)n);
        return n;
    }
    int proc_link = 0;
    int idx[2] = { i1, i2 };
    struct ph_state *st = ph_get(h, slot + SLOT_ENV);
    u32 via = 0;  // of the first path
    struct ph_look look = { st, slot + PH_LINE, 0 };
    for (int k = 0; k < 2; k++) {
        int i = idx[k];
        if (i < 0) continue;
        const char *p = (const char *)a[i];
        if (p && p[0] != '/' && st && i != 2)
            p = ph_climbing(st, i == 1 ? a[0] : i == 3 ? a[2] : AT_FDCWD, p, slot + SLOT_ARGV, slot + PH_TMP);
        if (!p || p[0] != '/') continue;
        if (nr == NR_READLINKAT && k == 0 && pre(p, "/proc", 5)) proc_link = 1;
        char *out = slot + (k ? SLOT_PATH_B : SLOT_PATH_A);
        look.via = k ? 0 : &via;
        const char *shadow = st ? ph_map(&look, p, out, SLOT_PATH_CAP, slot + PH_TMP) : 0;
        const char *mapped = shadow ? shadow : rw_path(h, p, out, SLOT_PATH_CAP);
        if (mapped >= slot + SLOT_ARGV && mapped < slot + SLOT_ENV) {
            // ph_climbing()'s, whose place the next path and what follows take
            u64 l = slen(mapped);
            if (l >= SLOT_PATH_CAP) return -E_NAMETOOLONG;
            mcopy(out, mapped, l + 1);
            mapped = out;
        }
        a[i] = (i64)mapped;
    }
    int in_tree = 0;
    // an empty name is the file a[0] itself only with AT_EMPTY_PATH; otherwise the kernel refuses it
    if (st && i1 >= 0 && a[i1] && (((const char *)a[i1])[0] || ph_empty_path(nr, a))) {
        const char *host = ph_at_dir(st, slot + PH_LINE, i1 == 1 ? a[0] : AT_FDCWD, (const char *)a[i1], slot + SLOT_ARGV, nr == NR_MKDIRAT);
        in_tree = ph_in(st, host);
        int other = (nr == NR_RENAMEAT || nr == NR_RENAMEAT2) && ph_in(st, ph_at_dir(st, slot + PH_LINE, a[2], (const char *)a[3], slot + SLOT_ARGV + 4096, ph_is_dir(host)));
        if (in_tree && !via && (nr == NR_CHDIR || nr == NR_OPENAT || nr == NR_OPENAT2)) {
            i64 dirfd = nr == NR_CHDIR ? AT_FDCWD : a[0];
            const char *folder = ph_folder(st, dirfd, slot + PH_TMP);
            if (folder) via = ph_via(st, dirfd, folder);
        }
        if (in_tree) ph_prepare(st, slot + PH_LINE, slot + PH_TMP, host);
        if (in_tree && (nr == NR_FCHMODAT || nr == NR_FCHMODAT2 || nr == NR_UTIMENSAT)) {
            // the shadow's modes and times are the app's
            i64 m = ph_meta(st, slot + PH_LINE, nr, a, host);
            if (m != 1) return m;
        }
        // What would change a tree goes to the app before the kernel sees it: the app makes the folder it
        // updates writable for a moment, and the kernel would then change the tree alone (hook/phonefolders.c)
        int renames = nr == NR_RENAMEAT || nr == NR_RENAMEAT2;
        // links and special files, which Android's storage cannot hold, never reach the kernel (hook/phonefolders.c)
        if ((in_tree && (nr == NR_SYMLINKAT || nr == NR_MKNODAT || nr == NR_LINKAT)) ||
            (nr == NR_LINKAT && ph_in(st, ph_at(st, slot + PH_LINE, a[2], (const char *)a[3], slot + SLOT_ARGV + 4096))))
            return -E_PERM;
        // flags the kernel refuses are refused before anything is asked of the app
        if (in_tree && nr == NR_UNLINKAT && (a[2] & ~(i64)AT_REMOVEDIR_)) return -E_INVAL;
        // and the kernel never hands out a descriptor that writes a shadow (hook/phonefolders.c phone_open_first)
        int writes = in_tree && ((nr == NR_OPENAT && ph_open_first(a[2], host)) || nr == NR_TRUNCATE);
        if ((in_tree && (renames || nr == NR_MKDIRAT || nr == NR_UNLINKAT)) || writes || other)
            return ph_after(st, slot, nr, a, -E_ACCES);
        if (in_tree && nr == NR_OPENAT2) {
            // the app opens these files by name, where no resolve restriction can be kept: the caller walks the path
            const u64 *how = (const u64 *)a[2];
            if (!how || a[3] < 24 || !ph_how_valid(how[0], how[1])) return -E_INVAL;
            if (how[2]) return -E_NOSYS;
            i64 b[6] = { a[0], a[1], (i64)how[0], (i64)how[1], 0, 0 };
            if (ph_open_first(b[2], host)) return ph_after(st, slot, NR_OPENAT, b, -E_ACCES);
            i64 r = sc(NR_OPENAT, b[0], b[1], b[2], b[3], 0, 0);
            if (r >= 0 && r < (i64)PH_VIA_FDS) __atomic_store_n(&st->fd_via[r], (unsigned char)via, __ATOMIC_RELAXED);
            return r < 0 ? ph_after(st, slot, NR_OPENAT, b, r) : r;
        }
    }
    i64 r = nr == NR_FCHMODAT || nr == NR_FCHMODAT2 ? lent_chmod(h, slot + SLOT_ENV, nr, a) : sc(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    if (r == 0 && (nr == NR_NEWFSTATAT || nr == NR_STATX) && lent_asks(nr, a)) r = lent_shown(h, slot + SLOT_ENV, nr, a, r);
    if (proc_link && r > 0) r = unmap_prefix(h, (char *)a[2], r, 0);
    if (st && r == 0 && nr == NR_CHDIR) ph_moved(st, in_tree ? via : 0);
    if (in_tree && nr == NR_OPENAT && r >= 0 && r < (i64)PH_VIA_FDS) __atomic_store_n(&st->fd_via[r], (unsigned char)via, __ATOMIC_RELAXED);
    if (st && r < 0) r = ph_after(st, slot, nr, a, r);
    if (in_tree && r == 0 && nr == NR_NEWFSTATAT) {
        const struct ph_name name[2] = { { a[0], (const char *)a[1] }, { 0, 0 } };
        r = ph_present_written(st, slot + PH_LINE, slot + SLOT_ARGV, name, (u64 *)a[2]);  // the name ph_at_dir resolved
        ph_fix_mode((u32 *)((char *)a[2] + 16));
    }
    if (st && r == 0 && nr == NR_NEWFSTATAT) ph_present_identity(st, (u64 *)a[2]);
    if (in_tree && r == 0 && nr == NR_STATX && (((u32 *)a[4])[0] & 0x101u) == 0x101u /* STATX_TYPE, STATX_INO */) {
        u32 *sx = (u32 *)a[4];
        u64 *sq = (u64 *)a[4], sb[16];
        static const struct { u32 mask, stat, statx; } times[3] = { { 0x20u, 9, 8 }, { 0x40u, 11, 14 }, { 0x80u, 13, 12 } };
        sb[0] = (sx[35] & 0xffu) | ((u64)sx[34] << 8) | ((u64)(sx[35] & ~0xffu) << 12);
        sb[1] = sq[4];
        ((u32 *)sb)[4] = ((u16 *)sx)[14];
        sb[6] = sq[5];
        sb[8] = sq[6];
        for (int k = 0; k < 3; k++) {
            sb[times[k].stat] = sq[times[k].statx];
            sb[times[k].stat + 1] = (u32)sq[times[k].statx + 1];
        }
        const struct ph_name name[2] = { { a[0], (const char *)a[1] }, { 0, 0 } };
        r = ph_present_written(st, slot + PH_LINE, slot + SLOT_ARGV, name, sb);
        sq[4] = sb[1];
        if (sx[0] & 0x200u /* STATX_SIZE */) sq[5] = sb[6];
        if (sx[0] & 0x400u /* STATX_BLOCKS */) sq[6] = sb[8];
        for (int k = 0; k < 3; k++) {
            if (!(sx[0] & times[k].mask)) continue;
            sq[times[k].statx] = sb[times[k].stat];
            ((u32 *)sx)[2 * (times[k].statx + 1)] = (u32)sb[times[k].stat + 1];
        }
    }
    if (st && r == 0 && nr == NR_STATX && (((u32 *)a[4])[0] & 0x100u /* STATX_INO */)) {
        u32 *sx = (u32 *)a[4];
        u64 id[2] = { (sx[35] & 0xffu) | ((u64)sx[34] << 8) | ((u64)(sx[35] & ~0xffu) << 12), *(u64 *)(sx + 8) };
        u64 dev = id[0];
        ph_present_identity(st, id);
        *(u64 *)(sx + 8) = id[1];
        if (id[0] != dev) {
            sx[34] = (u32)(id[0] >> 8) & 0xfffu;
            sx[35] = (u32)(id[0] & 0xffu) | ((u32)(id[0] >> 12) & ~0xffu);
        }
    }
    if (in_tree && r == 0 && nr == NR_STATX && (((u32 *)a[4])[0] & 2u /* STATX_MODE */)) {
        u32 m = ((u16 *)a[4])[14];
        ph_fix_mode(&m);
        ((u16 *)a[4])[14] = (u16)m;
    }
    return r;
}

// The calls that need more than the program's stack is sure to have, on the slot's (see cxgo_entry)
static i64 handle(const struct gosys_hdr *h, u32 *held, i64 nr, i64 *a) {
    const i64 a0 = a[0], a1 = a[1], a2 = a[2], a3 = a[3], a4 = a[4], a5 = a[5];
    switch (nr) {
    case NR_OPENAT: case NR_FACCESSAT: case NR_FACCESSAT2: case NR_FCHMODAT: case NR_FCHMODAT2:
    case NR_FCHOWNAT: case NR_NEWFSTATAT: case NR_STATX: case NR_READLINKAT: case NR_MKDIRAT:
    case NR_MKNODAT: case NR_UNLINKAT: case NR_UTIMENSAT: case NR_OPENAT2: case NR_NAME_TO_HANDLE_AT:
    case NR_INOTIFY_ADD_WATCH:
        return with_paths(h, held, nr, a, 1, -1);
    case NR_FCHDIR: {
        struct ph_state *st = ph(h);
        int moving = ph_moving(st);
        i64 r = sc(nr, a0, a1, a2, a3, a4, a5);
        if (r == 0 && st && __atomic_load_n(&st->known, __ATOMIC_ACQUIRE) == 2) ph_moved(st, (u64)a0 < PH_VIA_FDS ? st->fd_via[a0] : 0);
        ph_moving_end(st, moving);
        return r;
    }
    case NR_CHDIR: {
        struct ph_state *st = ph(h);
        int moving = ph_moving(st);
        i64 r = with_paths(h, held, nr, a, 0, -1);
        ph_moving_end(st, moving);
        return r;
    }
    case NR_CHROOT: case NR_STATFS: case NR_TRUNCATE: case NR_SETXATTR:
    case NR_LSETXATTR: case NR_GETXATTR: case NR_LGETXATTR: case NR_LISTXATTR: case NR_LLISTXATTR:
    case NR_REMOVEXATTR: case NR_LREMOVEXATTR:
        return with_paths(h, held, nr, a, 0, -1);
    case NR_RENAMEAT: case NR_RENAMEAT2: case NR_LINKAT:
        return with_paths(h, held, nr, a, 1, 3);
    case NR_SYMLINKAT: // the target is data, only the link is a path
        return with_paths(h, held, nr, a, 2, -1);
    case NR_GETDENTS64: {
        i64 r = sc(nr, a0, a1, a2, 0, 0, 0);
        struct ph_state *st = ph(h);
        if (r > 0 && __atomic_load_n(&st->known, __ATOMIC_ACQUIRE) == 2) ph_entries(st, a0, (char *)a1, r);
        return r;
    }
    case NR_FSTAT: {
        i64 r = sc(nr, a0, a1, 0, 0, 0, 0);
        if (r == 0 && lent_asks(nr, a)) r = lent_shown(h, take_slot(h, held) + SLOT_ENV, nr, a, r);
        struct ph_state *st = ph(h);
        if (r != 0 || __atomic_load_n(&st->known, __ATOMIC_ACQUIRE) != 2) return r;
        ph_present_identity(st, (u64 *)a1);
        u32 *mode = (u32 *)((char *)a1 + 16);
        u32 shown = *mode;
        ph_fix_mode(&shown);
        if (shown != *mode) {
            // the same modes can be an ordinary file's: only a shadow tree's own are shown otherwise
            char *slot = take_slot(h, held);
            if (ph_in(st, ph_at(st, slot + PH_LINE, a0, "", slot + SLOT_ARGV))) *mode = shown;
        }
        return r;
    }
    case NR_FCHMOD:
        return lent_chmod(h, take_slot(h, held) + SLOT_ENV, nr, a);
    case NR_GETCWD: {
        i64 r = sc(nr, a0, a1, 0, 0, 0, 0);
        return r > 0 ? unmap_prefix(h, (char *)a0, r, 1) : r;
    }
    case NR_BIND: case NR_CONNECT:
        return with_sockaddr(h, held, nr, a0, a1, a2);
    case NR_EXECVE: {
        // Counted while it is on its way: when it works it does not return (see execs_on_their_way)
        u32 *count = execs_on_their_way(h);
        __atomic_fetch_add(count, 1, __ATOMIC_RELAXED);
        i64 r = with_execve(h, held, a0, a1, a2);
        count_down(count); // it did return: it failed, and with_slot gives its slot back
        return r;
    }
    default:
        return sc(nr, a0, a1, a2, a3, a4, a5);
    }
}

struct on_slot {
    const struct gosys_hdr *h;
    i64 nr, a[6];
    u32 held;
};

__attribute__((noinline)) static i64 handle_on_slot(struct on_slot *c) { return handle(c->h, &c->held, c->nr, c->a); }

// Go calls Syscall6 with no more than some hundred bytes of stack to be sure of (its nosplit limit is 800, callers
// included), and what is below may be another's: only a small part runs there. The signals have their own stack.
__attribute__((noinline)) static i64 with_slot(const struct gosys_hdr *h, i64 nr, i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5) {
    u32 held;
    char *end = take_slot(h, &held) + SLOT_STACK_END;
    struct on_slot *c = (struct on_slot *)(end - 128);
    _Static_assert(sizeof(*c) <= 128, "the arguments fit");
    c->h = h;
    c->nr = nr;
    c->a[0] = a0; c->a[1] = a1; c->a[2] = a2; c->a[3] = a3; c->a[4] = a4; c->a[5] = a5;
    c->held = held;
    register i64 x0 __asm__("x0") = (i64)c;
    register i64 x1 __asm__("x1") = (i64)handle_on_slot;
    __asm__ volatile("mov x19, sp\n\tmov sp, x0\n\tblr x1\n\tmov sp, x19"
                     : "+r"(x0), "+r"(x1)
                     :
                     : "x2", "x3", "x4", "x5", "x6", "x7", "x8", "x9", "x10", "x11", "x12", "x13", "x14", "x15", "x16", "x17",
                       "x19", "x30", "memory", "cc");
    put_slot(h, held);
    return x0;
}

static i64 dispatch(const struct gosys_hdr *h, i64 nr, i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5) {
    switch (nr) {
    case NR_OPENAT: case NR_FACCESSAT: case NR_FACCESSAT2: case NR_FCHMODAT: case NR_FCHMODAT2:
    case NR_FCHOWNAT: case NR_NEWFSTATAT: case NR_STATX: case NR_READLINKAT: case NR_MKDIRAT:
    case NR_MKNODAT: case NR_UNLINKAT: case NR_UTIMENSAT: case NR_OPENAT2: case NR_NAME_TO_HANDLE_AT:
    case NR_INOTIFY_ADD_WATCH: case NR_CHDIR: case NR_CHROOT: case NR_STATFS: case NR_TRUNCATE:
    case NR_SETXATTR: case NR_LSETXATTR: case NR_GETXATTR: case NR_LGETXATTR: case NR_LISTXATTR:
    case NR_LLISTXATTR: case NR_REMOVEXATTR: case NR_LREMOVEXATTR: case NR_RENAMEAT: case NR_RENAMEAT2:
    case NR_LINKAT: case NR_SYMLINKAT: case NR_GETCWD: case NR_BIND: case NR_CONNECT: case NR_EXECVE: case NR_FSTAT: case NR_GETDENTS64:
    case NR_FCHDIR: case NR_FCHMOD:
        // The calls that carry paths: not mapped where the rootfs is not in its own place (above)
        if (!rewriting(h)) break;
        return with_slot(h, nr, a0, a1, a2, a3, a4, a5);
    case NR_CLOSE: case NR_DUP: case NR_DUP3: case NR_FCNTL: {
        if (!rewriting(h)) break;
        struct ph_state *st = ph(h);
        if (nr == NR_FCNTL && a1 != 0 /* F_DUPFD */ && a1 != 1030 /* F_DUPFD_CLOEXEC */) return sc(nr, a0, a1, a2, a3, a4, a5);
        // not a child's on its way to execve(), as in ph_moved(): its descriptors are its own
        if (!st || __atomic_load_n(&st->known, __ATOMIC_ACQUIRE) != 2 || st->pid != (u32)sc(NR_GETPID, 0, 0, 0, 0, 0, 0))
            return sc(nr, a0, a1, a2, a3, a4, a5);
        int moving = nr == NR_DUP3 && ph_moving(st);
        unsigned char via = (u64)a0 < PH_VIA_FDS ? __atomic_load_n(&st->fd_via[a0], __ATOMIC_RELAXED) : 0;
        // before the close: the number may be another file's right after it
        if (nr == NR_CLOSE && via) __atomic_store_n(&st->fd_via[a0], (unsigned char)0, __ATOMIC_RELAXED);
        i64 r = sc(nr, a0, a1, a2, a3, a4, a5);
        if (nr != NR_CLOSE && r >= 0 && r < (i64)PH_VIA_FDS) __atomic_store_n(&st->fd_via[r], via, __ATOMIC_RELAXED);
        ph_moving_end(st, moving);
        return r;
    }
    case NR_GETUID: case NR_GETEUID: case NR_GETGID: case NR_GETEGID: case NR_SETUID: case NR_SETGID:
    case NR_SETREUID: case NR_SETREGID: case NR_SETRESUID: case NR_SETRESGID: case NR_SETGROUPS:
        if (!rewriting(h)) break;
        return 0;
    case NR_GETRESUID: case NR_GETRESGID: {
        if (!rewriting(h)) break;
        i64 r = sc(nr, a0, a1, a2, 0, 0, 0);
        if (r == 0) *(u32 *)a0 = *(u32 *)a1 = *(u32 *)a2 = 0;
        return r;
    }
    default:
        break;
    }
    return sc(nr, a0, a1, a2, a3, a4, a5);
}

__attribute__((section(".text.cxgo_entry"), used, noinline))
i64 cxgo_entry(i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5, i64 unused, i64 nr) {
    (void)unused;
    const struct gosys_hdr *h = hdr();
    reclaim_left_slots(h);
    return dispatch(h, nr, a0, a1, a2, a3, a4, a5);
}
