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
typedef uint8_t u8;

#define AT_FDCWD (-100)
#define SLOT_PATH_A 0u
#define SLOT_PATH_B 4096u
#define SLOT_ARGV 8192u
#define SLOT_ENV 16384u
#define SLOT_PATH_CAP 4096u
#define SLOT_LOADER (SLOT_PATH_B + 1024u)
#define LOADER_CAP 2048u
#define ENV_CHUNK 8192u
#define SCRIPT_HEAD 255
#define ARGV_CAP 1000u   // entries of the argv array that starts a program
#define ENV_CAP 2000u

// The numbers of AArch64 Linux (the same for every kernel)
enum {
    NR_SETXATTR = 5, NR_LSETXATTR = 6, NR_GETXATTR = 8, NR_LGETXATTR = 9, NR_LISTXATTR = 11,
    NR_LLISTXATTR = 12, NR_REMOVEXATTR = 14, NR_LREMOVEXATTR = 15, NR_GETCWD = 17,
    NR_INOTIFY_ADD_WATCH = 27, NR_MKNODAT = 33, NR_MKDIRAT = 34, NR_UNLINKAT = 35, NR_SYMLINKAT = 36,
    NR_LINKAT = 37, NR_RENAMEAT = 38, NR_STATFS = 43, NR_TRUNCATE = 45, NR_FACCESSAT = 48,
    NR_CHDIR = 49, NR_CHROOT = 51, NR_FCHMODAT = 53, NR_FCHOWNAT = 54, NR_OPENAT = 56, NR_CLOSE = 57, NR_READ = 63,
    NR_READLINKAT = 78, NR_NEWFSTATAT = 79, NR_UTIMENSAT = 88, NR_BIND = 200, NR_CONNECT = 203,
    NR_SENDTO = 206, NR_SENDMSG = 211,
    NR_EXECVE = 221, NR_NAME_TO_HANDLE_AT = 264, NR_RENAMEAT2 = 276, NR_STATX = 291,
    NR_OPENAT2 = 437, NR_FACCESSAT2 = 439, NR_FCHMODAT2 = 452, NR_SETREGID = 143, NR_SETGID = 144,
    NR_SETREUID = 145, NR_SETUID = 146, NR_SETRESUID = 147, NR_GETRESUID = 148, NR_SETRESGID = 149,
    NR_GETRESGID = 150, NR_SETGROUPS = 159, NR_GETUID = 174, NR_GETEUID = 175, NR_GETGID = 176,
    NR_GETEGID = 177,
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
#define NR_MUNMAP 215
#define NR_MMAP 222
#define NR_FSTAT 80
#define PROT_READ_WRITE 3
#define MAP_PRIVATE_ANONYMOUS 0x22
#define SLOT_CLOSING 2u
#define NESTED_TRIES 16u
#define ERR_NOENT (-2)
#define ERR_NOEXEC (-8)
#define ERR_ACCES (-13)
#define ERR_AGAIN (-11)
#define ERR_RANGE (-34)

// Who is making the call: the goroutine (x28 holds it, and the code is built not to touch x28). A
// goroutine makes one call at a time, and the vfork child that a goroutine makes runs with the same
// x28 as the goroutine does. (TPIDR_EL0 does not tell the threads of a Go program apart: its runtime
// leaves it unset without cgo.)
static inline u64 thread_tag(const struct gosys_hdr *h) {
    u64 t;
    if (h->flags & GOSYS_FLAG_LIBC)
        __asm__ volatile("mrs %0, tpidr_el0" : "=r"(t));
    else
        __asm__ volatile("mov %0, x28" : "=r"(t));
    return t;
}

static inline u64 exec_tag(const struct gosys_hdr *h) {
    return thread_tag(h) | (h->flags & GOSYS_FLAG_LIBC ? 3 : 1);
}

// How many execve calls have not returned (state area, offset 8). One that works never does: it is
// made by a vfork child, and the slot its path was in stays marked as the goroutine's, which goes on
// when the child is gone (the same x28, a call of its own). Without this, goroutines that each
// started a program held a slot each for good, and after the sixty-fourth all the others waited.
static inline u32 *execs_on_their_way(const struct gosys_hdr *h) {
    return (u32 *)((char *)h + h->scratch_rel + 8);
}

static inline u32 *exec_threads(const struct gosys_hdr *h) {
    return (u32 *)((char *)h + h->scratch_rel + 64 + 8 * GOSYS_OWNERS);
}

static void count_down(u32 *count) {
    u32 n = __atomic_load_n(count, __ATOMIC_RELAXED);
    while (n != 0 && !__atomic_compare_exchange_n(count, &n, n - 1, 0, __ATOMIC_RELAXED, __ATOMIC_RELAXED)) {
    }
}

static u64 *spare_memory(const struct gosys_hdr *h, u32 slot) {
    return (u64 *)((char *)h + h->scratch_rel + 64 + 12 * GOSYS_OWNERS) + (slot - GOSYS_SLOTS);
}

static int free_slot(const struct gosys_hdr *h, u32 slot, u64 owned_by) {
    u64 *owner = (u64 *)((char *)h + h->scratch_rel + 64) + slot;
    if (slot < GOSYS_SLOTS)
        return __atomic_compare_exchange_n(owner, &owned_by, 0, 0, __ATOMIC_RELEASE, __ATOMIC_RELAXED);
    if (!__atomic_compare_exchange_n(owner, &owned_by, SLOT_CLOSING, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) return 0;
    sc(NR_MUNMAP, (i64)*spare_memory(h, slot), GOSYS_SLOT_SIZE, 0, 0, 0, 0);
    __atomic_store_n(owner, 0, __ATOMIC_RELEASE);
    return 1;
}

static void own_for_exec(const struct gosys_hdr *h, u64 *held) {
    u64 *owner = (u64 *)((char *)h + h->scratch_rel + 64);
    u64 me = exec_tag(h);
    u32 thread = h->flags & GOSYS_FLAG_LIBC ? (u32)sc(NR_GETTID, 0, 0, 0, 0, 0, 0) : 0;
    if (*held < GOSYS_SLOTS) {
        if (thread) exec_threads(h)[*held] = thread;
        __atomic_store_n(&owner[*held], me, __ATOMIC_RELEASE);
        return;
    }
    for (u32 i = GOSYS_SLOTS; i < GOSYS_OWNERS; i++) {
        u64 none = 0;
        if (!__atomic_compare_exchange_n(&owner[i], &none, SLOT_CLOSING, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) continue;
        *spare_memory(h, i) = *held;
        exec_threads(h)[i] = thread;
        *held = i;
        __atomic_store_n(&owner[i], me, __ATOMIC_RELEASE);
        return;
    }
}

// Gives back what this goroutine's vfork child left (see above). Every call looks at one counter
// for it; the list of slots is only looked through while an execve is on its way.
static void reclaim_left_slots(const struct gosys_hdr *h) {
    u32 *count = execs_on_their_way(h);
    if (__atomic_load_n(count, __ATOMIC_RELAXED) == 0) return;
    u64 *owner = (u64 *)((char *)h + h->scratch_rel + 64);
    u64 me = exec_tag(h);
    int libc = (h->flags & GOSYS_FLAG_LIBC) != 0;
    u32 thread = libc ? (u32)sc(NR_GETTID, 0, 0, 0, 0, 0, 0) : 0;
    for (u32 i = 0; i < (libc ? GOSYS_OWNERS : GOSYS_SLOTS); i++) {
        if (__atomic_load_n(&owner[i], __ATOMIC_ACQUIRE) != me) continue;
        if (libc && exec_threads(h)[i] == thread) continue;
        if (free_slot(h, i, me)) count_down(count);
    }
}

// A slot for the call this goroutine is making; *held is its number, to give back when the call is
// done. Each slot has a word of its own that holds who has it (0: nobody), so that taking one is one
// compare-and-swap, and no other goroutine can ever mistake it for its own.
static char *take_slot(const struct gosys_hdr *h, u64 *held) {
    char *base = (char *)h + h->scratch_rel;
    u64 *owner = (u64 *)(base + 64);
    u64 me = thread_tag(h) | 1; // never 0
    u32 mine = NO_SLOT;
    // A slot of this goroutine that is still taken now (cxgo_entry gives back those of its vfork
    // children) is its own again
    int nested = (h->flags & GOSYS_FLAG_LIBC) != 0;
    for (u32 i = 0; i < GOSYS_SLOTS && !nested; i++) {
        if (__atomic_load_n(&owner[i], __ATOMIC_RELAXED) != me) continue;
        if (mine == NO_SLOT)
            mine = i;
        else
            __atomic_store_n(&owner[i], 0, __ATOMIC_RELEASE);
    }
    for (u32 tries = 0; mine == NO_SLOT; tries++) {
        for (u32 i = 0; i < GOSYS_SLOTS && mine == NO_SLOT; i++) {
            u64 none = 0;
            if (__atomic_load_n(&owner[i], __ATOMIC_RELAXED) == 0 &&
                __atomic_compare_exchange_n(&owner[i], &none, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED))
                mine = i;
        }
        if (mine == NO_SLOT && nested && tries >= NESTED_TRIES) {
            i64 memory = sc(NR_MMAP, 0, GOSYS_SLOT_SIZE, PROT_READ_WRITE, MAP_PRIVATE_ANONYMOUS, -1, 0);
            if (memory < 0 && memory > -4096) return 0;
            *held = (u64)memory;
            return (char *)memory;
        }
        if (mine == NO_SLOT) sc(NR_SCHED_YIELD, 0, 0, 0, 0, 0, 0); // all taken: the others finish soon
    }
    *held = mine;
    return base + GOSYS_STATE_SIZE + (u64)mine * GOSYS_SLOT_SIZE;
}

static void put_slot(const struct gosys_hdr *h, u64 held) {
    if (held == NO_SLOT) return;
    if (held >= GOSYS_OWNERS)
        sc(NR_MUNMAP, (i64)held, GOSYS_SLOT_SIZE, 0, 0, 0, 0);
    else if (held >= GOSYS_SLOTS)
        free_slot(h, (u32)held, exec_tag(h));
    else
        __atomic_store_n((u64 *)((char *)h + h->scratch_rel + 64) + held, 0, __ATOMIC_RELEASE);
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

static u64 put_dec(char *out, u64 v) {
    char tmp[20];
    u64 n = 0;
    do {
        tmp[n++] = (char)('0' + (v % 10));
        v /= 10;
    } while (v != 0 && n < sizeof tmp);
    for (u64 i = 0; i < n; i++) out[i] = tmp[n - 1 - i];
    return n;
}

static int ctx_hex(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    return -1;
}

static int ctx_alias(const char *p, u64 *hash) {
    static const char pfx[] = "/proc/self/fd/";
    static const char mid[] = "/.ctx_sock_";
    for (u64 i = 0; pfx[i]; i++)
        if (p[i] != pfx[i]) return 0;
    p += 14;
    if (*p < '0' || *p > '9') return 0;
    while (*p >= '0' && *p <= '9') p++;
    for (u64 i = 0; mid[i]; i++)
        if (p[i] != mid[i]) return 0;
    p += 11;
    u64 value = 0;
    for (int i = 0; i < 16; i++) {
        int digit = ctx_hex(p[i]);
        if (digit < 0) return 0;
        value = (value << 4) | (u64)digit;
    }
    if (p[16] != '\0') return 0;
    *hash = value;
    return 1;
}

static void stable_ctx_sock(const struct gosys_hdr *h, char *out, u64 hash) {
    u64 n = h->root_len;
    if (n > 0) mcopy(out, h->root, n);
    mcopy(out + n, "/tmp/.ctx_sock_", 15);
    put_hex16(out + n + 15, hash);
    out[n + 31] = '\0';
}

static i64 open_ctx_tmp(const struct gosys_hdr *h, char *dir) {
    u64 n = h->root_len;
    if (n > 0) mcopy(dir, h->root, n);
    mcopy(dir + n, "/tmp", 5);
    i64 flags = 010000000 | 040000 | 02000000;
    i64 fd = sc(NR_OPENAT, AT_FDCWD, (i64)dir, flags, 0, 0, 0);
    if (fd < 0) {
        sc(NR_MKDIRAT, AT_FDCWD, (i64)dir, 01777, 0, 0, 0);
        fd = sc(NR_OPENAT, AT_FDCWD, (i64)dir, flags, 0, 0, 0);
    }
    return fd;
}

static i64 prep_proc_sock(const struct gosys_hdr *h, char *slot, char *sun, u64 hash, u64 *len_out) {
    i64 fd = open_ctx_tmp(h, slot + SLOT_PATH_B);
    if (fd < 0) return -1;
    sun[0] = 1;
    sun[1] = 0;
    mcopy(sun + 2, "/proc/self/fd/", 14);
    u64 k = 14 + put_dec(sun + 2 + 14, (u64)fd);
    mcopy(sun + 2 + k, "/.ctx_sock_", 11);
    k += 11;
    put_hex16(sun + 2 + k, hash);
    k += 16;
    sun[2 + k] = '\0';
    *len_out = 2 + k + 1;
    return fd;
}

static i64 bind_hashed(const struct gosys_hdr *h, char *slot, char *out, u64 hash, i64 nr, i64 a0, i64 a1, i64 a2) {
    u64 n = h->root_len;
    if (n + 31 < 108) {
        mcopy(out + 2, h->root, n);
        mcopy(out + 2 + n, "/tmp/.ctx_sock_", 15);
        put_hex16(out + 2 + n + 15, hash);
        out[2 + n + 31] = '\0';
        return sc(nr, a0, (i64)out, (i64)(2 + n + 32), 0, 0, 0);
    }
    u64 len = 0;
    i64 fd = prep_proc_sock(h, slot, out, hash, &len);
    if (fd < 0) return sc(nr, a0, a1, a2, 0, 0, 0);
    i64 ret = sc(nr, a0, (i64)out, (i64)len, 0, 0, 0);
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    return ret;
}

static i64 call_rehomed(const struct gosys_hdr *h, char *slot, u64 hash, i64 nr, i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5, int sendmsg) {
    char *sun = slot + SLOT_ARGV;
    u64 len = 0;
    i64 fd = prep_proc_sock(h, slot, sun, hash, &len);
    if (fd < 0) return sc(nr, a0, a1, a2, a3, a4, a5);
    i64 ret;
    if (sendmsg) {
        unsigned char *msg = (unsigned char *)(slot + SLOT_PATH_A);
        void *name = sun;
        int nlen = (int)len;
        mcopy((char *)msg, (const char *)a1, 56);
        mcopy((char *)msg, (const char *)&name, 8);
        mcopy((char *)msg + 8, (const char *)&nlen, 4);
        ret = sc(nr, a0, (i64)msg, a2, 0, 0, 0);
    } else if (nr == NR_SENDTO) {
        ret = sc(nr, a0, a1, a2, a3, (i64)sun, (i64)len);
    } else {
        ret = sc(nr, a0, (i64)sun, (i64)len, 0, 0, 0);
    }
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    return ret;
}

// bind() and connect() of a Unix socket with a path: mapped like hook/setup.c does, and hashed
// into /tmp when it does not fit the 108 bytes of sun_path (the same name, so a Go server and a
// program using the C library find each other)
static i64 with_sockaddr(const struct gosys_hdr *h, u64 *held, i64 nr, i64 a0, i64 a1, i64 a2) {
    const unsigned char *sa = (const unsigned char *)a1;
    if (!sa || a2 < 4 || a2 > 128 || sa[0] != 1 /* AF_UNIX */ || sa[1] != 0 || sa[2] != '/')
        return sc(nr, a0, a1, a2, 0, 0, 0);
    char *slot = take_slot(h, held);
    if (!slot) return ERR_AGAIN;
    char *orig = slot + SLOT_PATH_A;
    u64 max = (u64)a2 - 2;
    if (max > 108) max = 108;
    mcopy(orig, (const char *)sa + 2, max);
    orig[max] = '\0';
    u64 alias = 0;
    if (ctx_alias(orig, &alias)) return call_rehomed(h, slot, alias, nr, a0, a1, a2, 0, 0, 0, 0);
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
    return bind_hashed(h, slot, out, hash, nr, a0, a1, a2);
}

static i64 unix_path_alias(const unsigned char *sa, i64 addrlen, u64 *hash) {
    if (!sa || addrlen < 4 || addrlen > 128 || sa[0] != 1 || sa[1] != 0 || sa[2] != '/') return 0;
    char orig[128];
    u64 max = (u64)addrlen - 2;
    if (max > 108) max = 108;
    mcopy(orig, (const char *)sa + 2, max);
    orig[max] = '\0';
    return ctx_alias(orig, hash);
}

static i64 with_sendto(const struct gosys_hdr *h, u64 *held, i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5) {
    u64 hash = 0;
    if (!unix_path_alias((const unsigned char *)a4, a5, &hash)) return sc(NR_SENDTO, a0, a1, a2, a3, a4, a5);
    char *slot = take_slot(h, held);
    if (!slot) return ERR_AGAIN;
    return call_rehomed(h, slot, hash, NR_SENDTO, a0, a1, a2, a3, a4, a5, 0);
}

static i64 with_sendmsg(const struct gosys_hdr *h, u64 *held, i64 a0, i64 a1, i64 a2) {
    const unsigned char *msg = (const unsigned char *)a1;
    if (!msg) return sc(NR_SENDMSG, a0, a1, a2, 0, 0, 0);
    void *name = 0;
    int namelen = 0;
    mcopy((char *)&name, (const char *)msg, 8);
    mcopy((char *)&namelen, (const char *)msg + 8, 4);
    u64 hash = 0;
    if (!unix_path_alias((const unsigned char *)name, namelen, &hash)) return sc(NR_SENDMSG, a0, a1, a2, 0, 0, 0);
    char *slot = take_slot(h, held);
    if (!slot) return ERR_AGAIN;
    return call_rehomed(h, slot, hash, NR_SENDMSG, a0, a1, a2, 0, 0, 0, 1);
}

// ---- Starting programs -------------------------------------------------------------------

static int is_exec_loader(const char *path, i64 n) {
    static const char name[] = "/libddexec.so";
    i64 len = sizeof(name) - 1;
    if (n < len) return 0;
    for (i64 i = 0; i < len; i++)
        if (path[n - len + i] != name[i]) return 0;
    return 1;
}

static int find_exec_loader(char *buf, u64 cap) {
    i64 n = sc(NR_READLINKAT, AT_FDCWD, (i64) "/proc/self/exe", (i64)buf, (i64)cap - 1, 0, 0);
    if (n <= 0 || !is_exec_loader(buf, n)) return 0;
    buf[n] = '\0';
    return 1;
}

static i64 check_linker(const char *path, char *head) {
    i64 fd = sc(NR_OPENAT, AT_FDCWD, (i64)path, 02000000, 0, 0, 0);
    if (fd < 0) return fd;
    i64 n;
    do n = sc(NR_READ, fd, (i64)head, 64, 0, 0, 0); while (n == -4);
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    if (n < 0) return n;
    static const char elf64_le[] = "\177ELF\2\1\1";
    if (n < 64) return -8;
    for (u64 i = 0; i < sizeof(elf64_le) - 1; i++)
        if (head[i] != elf64_le[i]) return -8;
    return head[16] == 3 && !head[17] && (u8)head[18] == 183 && !head[19] ? 0 : -8;
}

static u32 rd(const char *p, int n) {
    u32 v = 0;
    while (n-- > 0) v = v << 8 | (u8)p[n];
    return v;
}

static i64 check_elf(const char *head, i64 n) {
    int wide = n > 4 && head[4] == 2;
    if (n < (wide ? 64 : 52) || (!wide && head[4] != 1) || head[5] != 1) return ERR_NOEXEC;
    u32 type = rd(head + 16, 2), entry = rd(head + (wide ? 54 : 42), 2), count = rd(head + (wide ? 56 : 44), 2);
    return (type == 2 || type == 3) && entry == (wide ? 56u : 32u) && count ? 0 : ERR_NOEXEC;
}

static i64 check_interpreter(const struct gosys_hdr *h, char *head, i64 n, char *buf) {
    i64 at = 2;
    while (at < n && (head[at] == ' ' || head[at] == '\t')) at++;
    i64 end = at;
    while (end < n && head[end] && head[end] != ' ' && head[end] != '\t' && head[end] != '\n') end++;
    if (end == at) return ERR_NOEXEC;
    if (end == n && n == SCRIPT_HEAD) return 0;
    head[end] = '\0';
    const char *name = rw_path(h, head + at, buf, SLOT_PATH_CAP);
    i64 r = sc(NR_FACCESSAT, AT_FDCWD, (i64)name, 1, 0, 0, 0);
    char link;
    if (r == ERR_NOENT && sc(NR_READLINKAT, AT_FDCWD, (i64)name, (i64)&link, 1, 0, 0) > 0) return 0;
    return r;
}

static i64 check_program(const struct gosys_hdr *h, const char *path, char *buf) {
    i64 fd = sc(NR_OPENAT, AT_FDCWD, (i64)path, 02004000, 0, 0, 0);
    if (fd < 0) return fd;
    i64 r = sc(NR_FSTAT, fd, (i64)buf, 0, 0, 0, 0);
    if (r == 0 && (*(u32 *)(buf + 16) & 0170000) != 0100000) r = ERR_ACCES;
    if (r == 0) {
        i64 n;
        do n = sc(NR_READ, fd, (i64)buf, SCRIPT_HEAD, 0, 0, 0); while (n == -4);
        int script = n >= 2 && buf[0] == '#' && buf[1] == '!';
        int elf = n >= 4 && (u8)buf[0] == 127 && buf[1] == 'E' && buf[2] == 'L' && buf[3] == 'F';
        if (n < 0) r = n;
        else if (script) r = check_interpreter(h, buf, n, buf + SCRIPT_HEAD + 1);
        else r = elf ? check_elf(buf, n) : ERR_NOEXEC;
    }
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    return r;
}

static i64 env_value_of(const char *environ, const char *key, char *out, u64 cap, char *chunk) {
    i64 fd = sc(NR_OPENAT, AT_FDCWD, (i64)environ, 02000000, 0, 0, 0);
    if (fd < 0) return 0;
    u64 matched = 0, len = 0;
    int skipping = 0, done = 0;
    while (!done) {
        i64 n = sc(NR_READ, fd, (i64)chunk, ENV_CHUNK, 0, 0, 0);
        if (n == -4) continue;
        if (n <= 0) break;
        for (i64 i = 0; i < n && !done; i++) {
            char c = chunk[i];
            if (!skipping && !key[matched]) {
                if (c == '\0' || len + 1 >= cap) done = c == '\0' ? 1 : -1;
                else out[len++] = c;
            } else if (c == '\0') {
                matched = 0;
                skipping = 0;
            } else if (!skipping && c == key[matched]) {
                matched++;
            } else {
                skipping = 1;
            }
        }
    }
    sc(NR_CLOSE, fd, 0, 0, 0, 0, 0);
    return done == 1 ? (i64)len : 0;
}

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

static i64 proc_program(const struct gosys_hdr *h, char *slot, const char *path) {
    char *real = slot + SLOT_PATH_A;
    i64 n = sc(NR_READLINKAT, AT_FDCWD, (i64)path, (i64)real, SLOT_PATH_CAP - 1, 0, 0);
    if (n > 0 && is_exec_loader(real, n)) {
        u64 len = slen(path);
        char *environ = slot + SLOT_PATH_B;
        if (len < 4 || len + 5 > SLOT_PATH_CAP || !pre(path + len - 4, "/exe", 4)) return 0;
        mcopy(environ, path, len - 3);
        mcopy(environ + len - 3, "environ", 8);
        n = env_value_of(environ, "DDNATV_REAL_EXE=", real, SLOT_PATH_CAP, slot + SLOT_ENV);
    }
    if (n <= 0) return 0;
    real[n] = '\0';
    if (!in_root(h, real)) return real[0] == '/' && is_host_path(real) ? -1 : 0;
    return sc(NR_FACCESSAT, AT_FDCWD, (i64)real, 1, 0, 0, 0) == 0;
}

// execve(): a program of the rootfs is started as
//   <ld.so> --preload <hook> --library-path <dirs> <bash> -c 'exec -a "$0" "$@"' <argv0> <path> <args>...
// so that bash, a program of the rootfs with the hook loaded, starts it the way every program of
// The native userland is started (Ubuntu's dynamic programs through ld.so, scripts through their interpreter,
// static programs patched first), with the argv[0] the caller chose. Without bash it is env,
// which cannot set argv[0]. The path is passed as the caller wrote it,
// except that a bare name gets "./" and a link in /proc its target.
static i64 with_execve(const struct gosys_hdr *h, u64 *held, i64 a0, i64 a1, i64 a2) {
    const char *path = (const char *)a0;
    char *const *argv = (char *const *)a1;
    char *const *envp = (char *const *)a2;
    if (!path || path[0] == '\0') return sc(NR_EXECVE, a0, a1, a2, 0, 0, 0);

    char *slot = take_slot(h, held);
    if (!slot) return ERR_AGAIN;
    own_for_exec(h, held);
    const char *p = path;
    if (pre(path, "/proc", 5)) {
        i64 found = proc_program(h, slot, path);
        if (found == 0) return sc(NR_EXECVE, a0, a1, a2, 0, 0, 0);
        if (found > 0) p = path = slot + SLOT_PATH_A;
    } else if (path[0] == '/') {
        p = rw_path(h, path, slot + SLOT_PATH_A, SLOT_PATH_CAP);
    } else {
        u64 len = slen(path), i = 0;
        while (i < len && path[i] != '/') i++;
        if (i == len && len + 3 <= SLOT_PATH_CAP) {
            char *here = slot + SLOT_PATH_A;
            mcopy(here, "./", 2);
            mcopy(here + 2, path, len + 1);
            p = here;
        }
    }
    int wrap = h->ldso_len != 0 && h->runner_len != 0 && (path[0] != '/' || in_root(h, p));
    if (!wrap) {
        if (path[0] == '/' && !in_root(h, p)) return exec_host(h, slot, p, a1, envp);
        return sc(NR_EXECVE, (i64)p, a1, a2, 0, 0, 0);
    }

    // A program that is not there is reported to the caller, as execve() does
    i64 r = sc(NR_FACCESSAT, AT_FDCWD, (i64)p, 0, 0, 0, 0);
    if (r == 0) r = sc(NR_FACCESSAT, AT_FDCWD, (i64)p, 1, 0, 0, 0);
    if (r == 0 && h->flags & GOSYS_FLAG_LIBC) r = check_program(h, p, slot + SLOT_ENV);
    if (r < 0) return r;

    u32 argc = 0;
    while (argv && argv[argc]) argc++;
    char *loader_kv = slot + SLOT_LOADER;
    char *loader = loader_kv + 12;
    int has_loader = argc + 14 <= ARGV_CAP && find_exec_loader(loader, LOADER_CAP);
    if (argc + 12 > ARGV_CAP) return sc(NR_EXECVE, (i64)p, a1, a2, 0, 0, 0);
    if (has_loader) {
        r = check_linker(h->ldso, slot + SLOT_ENV);
        if (r < 0) return r;
    }

    // DDNATV_ROOT must reach env even when the caller built an environment of its own
    char *const *env = envp;
    u32 envc = 0;
    int add_root = 1, add_loader = has_loader;
    while (envp && envp[envc]) {
        const char *e = envp[envc];
        if (starts_with(e, "DDNATV_ROOT=")) add_root = 0;
        else if (starts_with(e, "DDNATV_EXEC=/")) add_loader = 0;
        envc++;
    }
    if (add_loader && envc + (u32)add_root + 2 > ENV_CAP) has_loader = add_loader = 0;
    if (add_root || add_loader) {
        if (envc + (u32)(add_root + add_loader) + 1 > ENV_CAP) return sc(NR_EXECVE, (i64)p, a1, (i64)envp, 0, 0, 0);
        char **ne = (char **)(slot + SLOT_ENV);
        u32 at = 0;
        for (u32 i = 0; i < envc; i++)
            if (!add_loader || !starts_with(envp[i], "DDNATV_EXEC=")) ne[at++] = envp[i];
        if (add_root) {
            char *kv = slot + SLOT_PATH_B;
            mcopy(kv, "DDNATV_ROOT=", 12);
            mcopy(kv + 12, h->root, h->root_len + 1);
            ne[at++] = kv;
        }
        if (add_loader) {
            mcopy(loader_kv, "DDNATV_EXEC=", 12);
            ne[at++] = loader_kv;
        }
        ne[at] = 0;
        env = ne;
    }

    char **v = (char **)(slot + SLOT_ARGV);
    u32 n = 0;
    if (has_loader) {
        v[n++] = loader;
        v[n++] = (char *)h->ldso;
    }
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
        v[n++] = (argc > 0 && argv[0]) ? argv[0] : (char *)a0;
    } else {
        v[n++] = (char *)"--";
    }
    // Pass the same rooted file we checked, not the suffix of an Android alias.
    v[n++] = (char *)(path[0] != '/' || ddnatv_root_alias_suffix(path, h->root) ? p : path);
    for (u32 i = 1; i < argc; i++) v[n++] = argv[i];
    v[n] = 0;
    return sc(NR_EXECVE, (i64)(has_loader ? loader : h->ldso), (i64)v, (i64)env, 0, 0, 0);
}

// ---- The entry ---------------------------------------------------------------------------

// Rewrites the path arguments `i1` and `i2` (an index into a[], -1: none) that are absolute, makes
// the call, and shows the program the paths it expects in what the call returns.
static i64 with_paths(const struct gosys_hdr *h, u64 *held, i64 nr, i64 *a, int i1, int i2) {
    char *slot = 0;
    int proc_link = 0, own_exe = 0;
    int idx[2] = { i1, i2 };
    for (int k = 0; k < 2; k++) {
        int i = idx[k];
        if (i < 0) continue;
        const char *p = (const char *)a[i];
        if (!p || p[0] != '/') continue;
        if (!slot) slot = take_slot(h, held);
        if (!slot) return ERR_AGAIN;
        if (nr == NR_READLINKAT && k == 0 && pre(p, "/proc", 5)) {
            proc_link = 1;
            own_exe = pre(p, "/proc/self/exe", 14) || pre(p, "/proc/thread-self/exe", 21);
        }
        a[i] = (i64)rw_path(h, p, slot + (k ? SLOT_PATH_B : SLOT_PATH_A), SLOT_PATH_CAP);
    }
    i64 r = sc(nr, a[0], a[1], a[2], a[3], a[4], a[5]);
    if (own_exe && r > 0) {
        char *real = slot + SLOT_PATH_B;
        i64 n = sc(NR_READLINKAT, a[0], a[1], (i64)real, SLOT_PATH_CAP, 0, 0);
        if (n > 0 && is_exec_loader(real, n)) {
            n = env_value_of("/proc/self/environ", "DDNATV_REAL_EXE=", real, SLOT_PATH_CAP, slot + SLOT_ENV);
            if (n <= 0) return -2;
            n = unmap_prefix(h, real, n, 0);
            r = n < a[3] ? n : a[3];
            mcopy((char *)a[2], real, (u64)r);
            return r;
        }
    }
    if (proc_link && r > 0) r = unmap_prefix(h, (char *)a[2], r, 0);
    return r;
}

// The call itself; a slot that it takes is given back by cxgo_entry
static i64 handle(const struct gosys_hdr *h, u64 *held, i64 nr, i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5) {
    i64 a[6] = { a0, a1, a2, a3, a4, a5 };
    switch (nr) {
    case NR_OPENAT: case NR_FACCESSAT: case NR_FACCESSAT2: case NR_FCHMODAT: case NR_FCHMODAT2:
    case NR_FCHOWNAT: case NR_NEWFSTATAT: case NR_STATX: case NR_READLINKAT: case NR_MKDIRAT:
    case NR_MKNODAT: case NR_UNLINKAT: case NR_UTIMENSAT: case NR_OPENAT2: case NR_NAME_TO_HANDLE_AT:
    case NR_INOTIFY_ADD_WATCH: case NR_CHDIR: case NR_CHROOT: case NR_STATFS: case NR_TRUNCATE:
    case NR_SETXATTR: case NR_LSETXATTR: case NR_GETXATTR: case NR_LGETXATTR: case NR_LISTXATTR:
    case NR_LLISTXATTR: case NR_REMOVEXATTR: case NR_LREMOVEXATTR: case NR_RENAMEAT: case NR_RENAMEAT2:
    case NR_LINKAT: case NR_SYMLINKAT: case NR_GETCWD: case NR_BIND: case NR_CONNECT: case NR_SENDTO:
    case NR_SENDMSG: case NR_EXECVE:
    case NR_GETUID: case NR_GETEUID: case NR_GETGID: case NR_GETEGID: case NR_GETRESUID: case NR_GETRESGID:
    case NR_SETUID: case NR_SETGID: case NR_SETREUID: case NR_SETREGID: case NR_SETRESUID: case NR_SETRESGID:
    case NR_SETGROUPS:
        // The calls that carry paths: not mapped where the rootfs is not in its own place (above)
        if (!rewriting(h)) return sc(nr, a0, a1, a2, a3, a4, a5);
        break;
    default:
        return sc(nr, a0, a1, a2, a3, a4, a5);
    }
    switch (nr) {
    case NR_OPENAT: case NR_FACCESSAT: case NR_FACCESSAT2: case NR_FCHMODAT: case NR_FCHMODAT2:
    case NR_FCHOWNAT: case NR_NEWFSTATAT: case NR_STATX: case NR_READLINKAT: case NR_MKDIRAT:
    case NR_MKNODAT: case NR_UTIMENSAT: case NR_OPENAT2: case NR_NAME_TO_HANDLE_AT:
    case NR_INOTIFY_ADD_WATCH:
        return with_paths(h, held, nr, a, 1, -1);
    case NR_UNLINKAT: {
        const char *p = (const char *)a1;
        u64 hash = 0;
        if (p && p[0] == '/' && ctx_alias(p, &hash)) {
            char *slot = take_slot(h, held);
            if (!slot) return ERR_AGAIN;
            char *stable = slot + SLOT_PATH_A;
            stable_ctx_sock(h, stable, hash);
            return sc(NR_UNLINKAT, AT_FDCWD, (i64)stable, a2, 0, 0, 0);
        }
        return with_paths(h, held, nr, a, 1, -1);
    }
    case NR_CHDIR: case NR_CHROOT: case NR_STATFS: case NR_TRUNCATE: case NR_SETXATTR:
    case NR_LSETXATTR: case NR_GETXATTR: case NR_LGETXATTR: case NR_LISTXATTR: case NR_LLISTXATTR:
    case NR_REMOVEXATTR: case NR_LREMOVEXATTR:
        return with_paths(h, held, nr, a, 0, -1);
    case NR_RENAMEAT: case NR_RENAMEAT2: case NR_LINKAT:
        return with_paths(h, held, nr, a, 1, 3);
    case NR_SYMLINKAT: // the target is data, only the link is a path
        return with_paths(h, held, nr, a, 2, -1);
    case NR_GETCWD: {
        i64 r = sc(nr, a0, a1, 0, 0, 0, 0);
        if (r != ERR_RANGE || !a0 || a1 <= 0) return r > 0 ? unmap_prefix(h, (char *)a0, r, 1) : r;
        char *slot = take_slot(h, held);
        if (!slot) return ERR_AGAIN;
        r = sc(nr, (i64)slot, SLOT_PATH_CAP, 0, 0, 0, 0);
        if (r <= 0) return r;
        r = unmap_prefix(h, slot, r, 1);
        if (r > a1) return ERR_RANGE;
        mcopy((char *)a0, slot, (u64)r);
        return r;
    }
    case NR_GETUID: case NR_GETEUID: case NR_GETGID: case NR_GETEGID: case NR_SETUID: case NR_SETGID:
    case NR_SETREUID: case NR_SETREGID: case NR_SETRESUID: case NR_SETRESGID: case NR_SETGROUPS:
        return 0;
    case NR_GETRESUID: case NR_GETRESGID: {
        i64 r = sc(nr, a0, a1, a2, 0, 0, 0);
        if (r == 0) *(u32 *)a0 = *(u32 *)a1 = *(u32 *)a2 = 0;
        return r;
    }
    case NR_BIND: case NR_CONNECT:
        return with_sockaddr(h, held, nr, a0, a1, a2);
    case NR_SENDTO:
        return with_sendto(h, held, a0, a1, a2, a3, a4, a5);
    case NR_SENDMSG:
        return with_sendmsg(h, held, a0, a1, a2);
    case NR_EXECVE: {
        // Counted while it is on its way: when it works it does not return (see execs_on_their_way)
        u32 *count = execs_on_their_way(h);
        __atomic_fetch_add(count, 1, __ATOMIC_RELAXED);
        i64 r = with_execve(h, held, a0, a1, a2);
        count_down(count); // it did return: it failed, and cxgo_entry gives its slot back
        return r;
    }
    default:
        return sc(nr, a0, a1, a2, a3, a4, a5);
    }
}

__attribute__((section(".text.cxgo_entry"), used, noinline))
i64 cxgo_entry(i64 a0, i64 a1, i64 a2, i64 a3, i64 a4, i64 a5, i64 unused, i64 nr) {
    (void)unused;
    const struct gosys_hdr *h = hdr();
    u64 held = NO_SLOT;
    reclaim_left_slots(h);
    i64 r = handle(h, &held, nr, a0, a1, a2, a3, a4, a5);
    put_slot(h, held);
    return r;
}

struct libc_regs {
    i64 x[18];
    u64 link, flags;
};

_Static_assert(sizeof(struct libc_regs) == 160, "what cxgo_libc saves");

__asm__(
    ".pushsection .text.cxgo_libc, \"ax\", %progbits\n"
    ".balign 16\n"
    ".globl cxgo_libc\n"
    ".hidden cxgo_libc\n"
    ".type cxgo_libc, %function\n"
    "cxgo_libc:\n"
    "    sub  sp, sp, #160\n"
    "    stp  x0, x1, [sp]\n"
    "    stp  x2, x3, [sp, #16]\n"
    "    stp  x4, x5, [sp, #32]\n"
    "    stp  x6, x7, [sp, #48]\n"
    "    stp  x8, x9, [sp, #64]\n"
    "    stp  x10, x11, [sp, #80]\n"
    "    stp  x12, x13, [sp, #96]\n"
    "    stp  x14, x15, [sp, #112]\n"
    "    stp  x16, x17, [sp, #128]\n"
    "    mrs  x9, nzcv\n"
    "    stp  x30, x9, [sp, #144]\n"
    "    mov  x0, sp\n"
    "    bl   cxgo_libc_call\n"
    "    ldp  x30, x9, [sp, #144]\n"
    "    msr  nzcv, x9\n"
    "    add  x30, x30, x0, lsl #3\n"
    "    ldp  x0, x1, [sp]\n"
    "    ldp  x2, x3, [sp, #16]\n"
    "    ldp  x4, x5, [sp, #32]\n"
    "    ldp  x6, x7, [sp, #48]\n"
    "    ldp  x8, x9, [sp, #64]\n"
    "    ldp  x10, x11, [sp, #80]\n"
    "    ldp  x12, x13, [sp, #96]\n"
    "    ldp  x14, x15, [sp, #112]\n"
    "    ldp  x16, x17, [sp, #128]\n"
    "    add  sp, sp, #160\n"
    "    ret\n"
    ".size cxgo_libc, . - cxgo_libc\n"
    ".popsection\n");

static int blocked_call(i64 nr, i64 *result) {
    switch (nr) {
    case 99: case 100: case NR_SETREGID: case NR_SETGID: case NR_SETREUID: case NR_SETUID: case NR_SETRESUID:
    case NR_SETRESGID: case 151: case 152: case NR_SETGROUPS:
        *result = 0;
        return 1;
    case 97: case 217: case 218: case 219: case 268: case 277: case 280: case 293:
        *result = -38;
        return 1;
    default:
        if (nr < 424 || nr > 511) return 0;
        *result = -38;
        return 1;
    }
}

__attribute__((used, noinline))
u64 cxgo_libc_call(struct libc_regs *r) {
    const struct gosys_hdr *h = hdr();
    i64 nr = (int)r->x[8];
    if (blocked_call(nr, &r->x[0])) return 1;
    switch (nr) {
    case NR_OPENAT: case NR_FACCESSAT: case NR_FCHMODAT: case NR_FCHOWNAT: case NR_NEWFSTATAT: case NR_STATX:
    case NR_READLINKAT: case NR_MKDIRAT: case NR_MKNODAT: case NR_UNLINKAT: case NR_UTIMENSAT:
    case NR_NAME_TO_HANDLE_AT: case NR_INOTIFY_ADD_WATCH: case NR_CHDIR: case NR_CHROOT: case NR_STATFS:
    case NR_TRUNCATE: case NR_SETXATTR: case NR_LSETXATTR: case NR_GETXATTR: case NR_LGETXATTR:
    case NR_LISTXATTR: case NR_LLISTXATTR: case NR_REMOVEXATTR: case NR_LREMOVEXATTR: case NR_RENAMEAT:
    case NR_RENAMEAT2: case NR_LINKAT: case NR_SYMLINKAT: case NR_GETCWD: case NR_BIND: case NR_CONNECT:
    case NR_SENDTO: case NR_SENDMSG: case NR_EXECVE:
        break;
    default:
        return 0;
    }
    if (!rewriting(h)) return 0;
    u64 held = NO_SLOT;
    reclaim_left_slots(h);
    r->x[0] = handle(h, &held, nr, r->x[0], r->x[1], r->x[2], r->x[3], r->x[4], r->x[5]);
    put_slot(h, held);
    return 1;
}
