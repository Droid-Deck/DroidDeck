// execshim: preloaded into the bionic Wine processes. From targetSdk 29 Android refuses execve() of files in the
// app's data directory, but the system linker still starts them: "/system/bin/linker64 <file> [args]". So an
// execve()/posix_spawn() of a dynamic ELF under /data whose interpreter is /system/bin/linker64 becomes a linker64
// start, and a "#!" script there becomes a start of its interpreter. Static ELFs (wine-preloader) and everything
// else pass through unchanged: where Android refuses them, Wine falls back to its loader, as on any failed exec.
// A program started that way sees /proc/self/exe as linker64; wineserver looks for its NLS files next to its own
// executable (server/unicode.c get_nls_dir), so realpath()/readlink() of /proc/self/exe answer with the program
// linker64 runs (the second /proc/self/cmdline entry).
#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/ioctl.h>
#if __has_include(<spawn.h>)
#include <spawn.h>
#else  // old Android headers (e.g. Termux's): bionic's own definitions, both opaque pointers
typedef struct __posix_spawnattr *posix_spawnattr_t;
typedef struct __posix_spawn_file_actions *posix_spawn_file_actions_t;
#endif
#include <stdarg.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#define LINKER "/system/bin/linker64"

// handoff.c: returns unless the exec was handed to one of the app's worker processes
void ddh_bionic_exec(const char *file, char *const args[], char *const envp[], const char *path, char *const argv[]);

enum kind { PASS, VIA_LINKER, VIA_INTERP };

// What starting `path` needs; for scripts, the interpreter and its optional argument.
static enum kind classify(const char *path, char *resolved, char *interp, char *iarg) {
    if (!path || !realpath(path, resolved) || strncmp(resolved, "/data/", 6) != 0) return PASS;
    // non-blocking, so a FIFO without a writer cannot hang the start; anything but a regular file goes to libc
    int fd = open(resolved, O_RDONLY | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) return PASS;
    struct stat st;
    if (fstat(fd, &st) != 0 || !S_ISREG(st.st_mode)) {
        close(fd);
        return PASS;
    }
    enum kind k = PASS;
    unsigned char head[256];
    ssize_t n = pread(fd, head, sizeof head, 0);
    if (n >= (ssize_t)sizeof(Elf64_Ehdr) && memcmp(head, ELFMAG, SELFMAG) == 0 && head[EI_CLASS] == ELFCLASS64) {
        Elf64_Ehdr eh;
        memcpy(&eh, head, sizeof eh);
        for (int i = 0; i < eh.e_phnum && k == PASS; i++) {
            Elf64_Phdr ph;
            if (pread(fd, &ph, sizeof ph, (off_t)(eh.e_phoff + (Elf64_Off)i * eh.e_phentsize)) != sizeof ph) break;
            if (ph.p_type != PT_INTERP || ph.p_filesz == 0 || ph.p_filesz >= PATH_MAX) continue;
            char name[PATH_MAX] = {0};
            if (pread(fd, name, ph.p_filesz, (off_t)ph.p_offset) == (ssize_t)ph.p_filesz && strcmp(name, LINKER) == 0)
                k = VIA_LINKER;
        }
    } else if (n > 2 && head[0] == '#' && head[1] == '!') {
        char line[256];
        size_t len = 0;
        for (ssize_t i = 2; i < n && head[i] != '\n' && len < sizeof line - 1; i++) line[len++] = (char)head[i];
        line[len] = 0;
        char *p = line;
        while (*p == ' ' || *p == '\t') p++;
        char *end = p;
        while (*end && *end != ' ' && *end != '\t') end++;
        char *rest = *end ? end + 1 : end;
        *end = 0;
        while (*rest == ' ' || *rest == '\t') rest++;
        size_t rl = strlen(rest);
        while (rl && (rest[rl - 1] == ' ' || rest[rl - 1] == '\t' || rest[rl - 1] == '\r')) rest[--rl] = 0;
        if (*p) {
            strcpy(interp, p);
            strcpy(iarg, rest);
            k = VIA_INTERP;
        }
    }
    close(fd);
    return k;
}

static int argc_of(char *const argv[]) {
    int n = 0;
    while (argv && argv[n]) n++;
    return n;
}

// New argv for the rewritten start; *file is what to start. NULL when nothing changes.
static char **rewrite(const char *path, char *const argv[], const char **file, char *storage) {
    char *resolved = storage, *interp = storage + PATH_MAX, *iarg = storage + 2 * PATH_MAX;
    enum kind k = classify(path, resolved, interp, iarg);
    if (k == PASS) return NULL;
    int argc = argc_of(argv);
    // up to four leading entries, argc - 1 trailing ones and the terminator (argc may be 0)
    char **out = calloc((size_t)(argc > 0 ? argc - 1 : 0) + 5, sizeof *out);
    if (!out) return NULL;
    int j = 0;
    if (k == VIA_LINKER) {
        *file = LINKER;
        out[j++] = (char *)LINKER;
        out[j++] = resolved;
    } else {
        // the interpreter may itself live in app data
        char *iresolved = storage + 3 * PATH_MAX, *x = storage + 4 * PATH_MAX, *y = storage + 5 * PATH_MAX;
        if (classify(interp, iresolved, x, y) == VIA_LINKER) {
            *file = LINKER;
            out[j++] = (char *)LINKER;
            out[j++] = iresolved;
        } else {
            *file = interp;
            out[j++] = interp;
        }
        if (*iarg) out[j++] = iarg;
        out[j++] = resolved;
    }
    for (int i = 1; i < argc; i++) out[j++] = argv[i];
    out[j] = NULL;
    return out;
}

// libc's functions: bound when the library loads (single-threaded), so execve() in a post-fork child finds them bound.
// A call that comes before that (another library's constructor) binds through an atomic slot: concurrent binders
// store the same pointer, and readers never see a torn one.
typedef ssize_t (*readlink_fn)(const char *, char *, size_t);
typedef char *(*realpath_fn)(const char *, char *);
typedef int (*execve_fn)(const char *, char *const[], char *const[]);
typedef int (*spawn_fn)(pid_t *, const char *, const posix_spawn_file_actions_t *, const posix_spawnattr_t *,
                        char *const[], char *const[]);
typedef int (*open_fn)(const char *, int, ...);
typedef int (*openat_fn)(int, const char *, int, ...);
typedef int (*open2_fn)(const char *, int);
typedef int (*openat2_fn)(int, const char *, int);
static void *slot_readlink, *slot_realpath, *slot_execve, *slot_spawn, *slot_spawnp;
static void *slot_open, *slot_openat, *slot_open_2, *slot_openat_2;

static void *bound(void **slot, const char *name) {
    void *p = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    if (!p) {
        p = dlsym(RTLD_NEXT, name);
        __atomic_store_n(slot, p, __ATOMIC_RELEASE);
    }
    return p;
}
#define real_readlink ((readlink_fn)bound(&slot_readlink, "readlink"))
#define real_realpath ((realpath_fn)bound(&slot_realpath, "realpath"))
#define real_execve ((execve_fn)bound(&slot_execve, "execve"))
#define real_spawn ((spawn_fn)bound(&slot_spawn, "posix_spawn"))
#define real_spawnp ((spawn_fn)bound(&slot_spawnp, "posix_spawnp"))
#define real_open ((open_fn)bound(&slot_open, "open"))
#define real_openat ((openat_fn)bound(&slot_openat, "openat"))
#define real_open_2 ((open2_fn)bound(&slot_open_2, "__open_2"))
#define real_openat_2 ((openat2_fn)bound(&slot_openat_2, "__openat_2"))

__attribute__((constructor)) static void bind_libc(void) {
    (void)real_readlink;
    (void)real_realpath;
    (void)real_execve;
    (void)real_spawn;
    (void)real_spawnp;
    (void)real_open;
    (void)real_openat;
    (void)real_open_2;
    (void)real_openat_2;
}

struct ddb_ntsync_sem_args { uint32_t count; uint32_t max; };
struct ddb_ntsync_mutex_args { uint32_t owner; uint32_t count; };
struct ddb_ntsync_event_args { uint32_t manual; uint32_t signaled; };
struct ddb_ntsync_wait_args {
    uint64_t timeout;
    uint64_t objs;
    uint32_t count;
    uint32_t index;
    uint32_t flags;
    uint32_t owner;
    uint32_t alert;
    uint32_t pad;
};

#define DDB_NS_CREATE_SEM _IOW('N', 0x80, struct ddb_ntsync_sem_args)
#define DDB_NS_WAIT_ANY _IOWR('N', 0x82, struct ddb_ntsync_wait_args)
#define DDB_NS_CREATE_MUTEX _IOW('N', 0x84, struct ddb_ntsync_mutex_args)
#define DDB_NS_CREATE_EVENT _IOW('N', 0x87, struct ddb_ntsync_event_args)
#define DDB_NS_SEM_READ _IOR('N', 0x8b, struct ddb_ntsync_sem_args)
#define DDB_NS_MUTEX_READ _IOR('N', 0x8c, struct ddb_ntsync_mutex_args)
#define DDB_NS_EVENT_READ _IOR('N', 0x8d, struct ddb_ntsync_event_args)

static int ddb_fd_open(int fd) {
    return fd >= 0 && fcntl(fd, F_GETFD) >= 0;
}

/* Verify a host /dev/ntsync speaks the mainline Linux 6.14 ioctl ABI; if not, hiding it with
 * ENOENT lets bionic Wine fall back to its file-backed userspace NTSYNC_SHM. */
static int ntsync_probe_kernel(int dev) {
    int zero_open = ddb_fd_open(0);
    struct ddb_ntsync_sem_args sem = { 1, 1 };
    int sfd = (int)syscall(SYS_ioctl, dev, (unsigned long)DDB_NS_CREATE_SEM, &sem);
    if (sfd < 0 || (sfd == 0 && zero_open)) return 0;
    struct ddb_ntsync_sem_args sread = { 0, 0 };
    int ok = (int)syscall(SYS_ioctl, sfd, (unsigned long)DDB_NS_SEM_READ, &sread) == 0
             && sread.count == 1 && sread.max == 1;
    (void)syscall(SYS_close, sfd);
    if (!ok) return 0;

    zero_open = ddb_fd_open(0);
    struct ddb_ntsync_mutex_args mtx = { 1, 1 };
    int mfd = (int)syscall(SYS_ioctl, dev, (unsigned long)DDB_NS_CREATE_MUTEX, &mtx);
    if (mfd < 0 || (mfd == 0 && zero_open)) return 0;
    struct ddb_ntsync_mutex_args mread = { 0, 0 };
    ok = (int)syscall(SYS_ioctl, mfd, (unsigned long)DDB_NS_MUTEX_READ, &mread) == 0
         && mread.owner == 1 && mread.count == 1;
    (void)syscall(SYS_close, mfd);
    if (!ok) return 0;

    zero_open = ddb_fd_open(0);
    struct ddb_ntsync_event_args ev = { 1, 1 };
    int efd = (int)syscall(SYS_ioctl, dev, (unsigned long)DDB_NS_CREATE_EVENT, &ev);
    if (efd < 0 || (efd == 0 && zero_open)) return 0;
    struct ddb_ntsync_event_args eread = { 0, 0 };
    uint32_t obj = (uint32_t)efd;
    struct ddb_ntsync_wait_args w = { 0, (uint64_t)(uintptr_t)&obj, 1, 0xdead, 0, 1, 0, 0 };
    ok = (int)syscall(SYS_ioctl, efd, (unsigned long)DDB_NS_EVENT_READ, &eread) == 0
         && eread.manual == 1 && eread.signaled == 1
         && (int)syscall(SYS_ioctl, dev, (unsigned long)DDB_NS_WAIT_ANY, &w) == 0
         && w.index == 0;
    (void)syscall(SYS_close, efd);
    return ok;
}

static int ntsync_open_check(int dirfd, const char *path, int flags, mode_t mode) {
    if (!path || strcmp(path, "/dev/ntsync") != 0) return -2;
    const char *no_nt = getenv("PROTON_NO_NTSYNC");
    const char *win_nt = getenv("WINENTSYNC");
    if ((no_nt && no_nt[0] != '\0' && strcmp(no_nt, "0") != 0)
        || (win_nt && strcmp(win_nt, "0") == 0)) {
        errno = ENOENT;
        return -1;
    }
    int fd = (int)syscall(SYS_openat, dirfd, path, flags, mode);
    if (fd < 0) return -1;
    int saved = errno;
    if (ntsync_probe_kernel(fd)) {
        errno = saved;
        return fd;
    }
    (void)syscall(SYS_close, fd);
    errno = ENOENT;
    return -1;
}

static int open_needs_mode(int flags) {
    return (flags & O_CREAT) != 0
#ifdef O_TMPFILE
           || (flags & O_TMPFILE) == O_TMPFILE
#endif
        ;
}

int open(const char *path, int flags, ...) {
    mode_t mode = 0;
    int has_mode = open_needs_mode(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
    }
    int fd = ntsync_open_check(AT_FDCWD, path, flags, mode);
    if (fd != -2) return fd;
    open_fn real = real_open;
    if (!real) {
        errno = ENOSYS;
        return -1;
    }
    return has_mode ? real(path, flags, mode) : real(path, flags);
}

int openat(int dirfd, const char *path, int flags, ...) {
    mode_t mode = 0;
    int has_mode = open_needs_mode(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
    }
    int fd = ntsync_open_check(dirfd, path, flags, mode);
    if (fd != -2) return fd;
    openat_fn real = real_openat;
    if (!real) {
        errno = ENOSYS;
        return -1;
    }
    return has_mode ? real(dirfd, path, flags, mode) : real(dirfd, path, flags);
}

int open64(const char *path, int flags, ...) {
    mode_t mode = 0;
    int has_mode = open_needs_mode(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
    }
#ifdef O_LARGEFILE
    flags |= O_LARGEFILE;
#endif
    return has_mode ? open(path, flags, mode) : open(path, flags);
}

int openat64(int dirfd, const char *path, int flags, ...) {
    mode_t mode = 0;
    int has_mode = open_needs_mode(flags);
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, unsigned int);
        va_end(ap);
    }
#ifdef O_LARGEFILE
    flags |= O_LARGEFILE;
#endif
    return has_mode ? openat(dirfd, path, flags, mode) : openat(dirfd, path, flags);
}

int __open_2(const char *path, int flags) {
    int fd = ntsync_open_check(AT_FDCWD, path, flags, 0);
    if (fd != -2) return fd;
    open2_fn real = real_open_2;
    if (real) return real(path, flags);
    return open(path, flags);
}

int __openat_2(int dirfd, const char *path, int flags) {
    int fd = ntsync_open_check(dirfd, path, flags, 0);
    if (fd != -2) return fd;
    openat2_fn real = real_openat_2;
    if (real) return real(dirfd, path, flags);
    return openat(dirfd, path, flags);
}

// The program linker64 runs, when this process is such a start; 0 otherwise.
static int linker_program(char *out, size_t n) {
    if (!real_readlink) return 0;
    char link[PATH_MAX];
    ssize_t l = real_readlink("/proc/self/exe", link, sizeof link - 1);
    if (l <= 0) return 0;
    link[l] = 0;
    const char *base = strrchr(link, '/');  // /system/bin/linker64 is a link into /apex/com.android.runtime/bin
    if (strcmp(base ? base + 1 : link, "linker64") != 0) return 0;
    int fd = open("/proc/self/cmdline", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[2 * PATH_MAX];
    ssize_t got = read(fd, buf, sizeof buf - 1);
    close(fd);
    if (got <= 0) return 0;
    buf[got] = 0;
    size_t first = strlen(buf);
    if ((ssize_t)first + 1 >= got || !buf[first + 1] || strlen(buf + first + 1) >= n) return 0;
    strcpy(out, buf + first + 1);
    return 1;
}

char *realpath(const char *path, char *resolved) {
    if (!real_realpath) {
        errno = ENOSYS;
        return NULL;
    }
    char prog[PATH_MAX];
    if (path && strcmp(path, "/proc/self/exe") == 0 && linker_program(prog, sizeof prog)) return real_realpath(prog, resolved);
    return real_realpath(path, resolved);
}

ssize_t readlink(const char *path, char *buf, size_t size) {
    char prog[PATH_MAX], full[PATH_MAX];
    if (path && strcmp(path, "/proc/self/exe") == 0 && linker_program(prog, sizeof prog)) {
        if (real_realpath && real_realpath(prog, full)) {
            size_t l = strlen(full);
            if (l > size) l = size;
            memcpy(buf, full, l);
            return (ssize_t)l;
        }
    }
    if (!real_readlink) {
        errno = ENOSYS;
        return -1;
    }
    return real_readlink(path, buf, size);
}

int execve(const char *path, char *const argv[], char *const envp[]) {
    execve_fn real = real_execve;
    if (!real) {
        errno = ENOSYS;
        return -1;
    }
    char storage[6 * PATH_MAX];  // stack only: this may run in posix_spawn's vfork-like child (where it passes)
    const char *file = path;
    char **args = rewrite(path, argv, &file, storage);
    // the app may run it in a worker instead (handoff.c): matched by the program, sent as the start below
    ddh_bionic_exec(file, args ? args : argv, envp, path, argv);
    int ret = real(file, args ? args : argv, envp);
    int saved = errno;
    free(args);
    errno = saved;
    return ret;
}

int posix_spawn(pid_t *pid, const char *path, const posix_spawn_file_actions_t *actions,
                const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    spawn_fn real = real_spawn;
    if (!real) return ENOSYS;
    char storage[6 * PATH_MAX];
    const char *file = path;
    // file actions can change the child's directory before it starts: a relative path is resolved there by libc, so
    // it is left to libc instead of being resolved here against the parent's directory
    char **args = (actions && path && path[0] != '/') ? NULL : rewrite(path, argv, &file, storage);
    int ret = real(pid, file, actions, attr, args ? args : argv, envp);
    free(args);
    return ret;
}

int posix_spawnp(pid_t *pid, const char *file, const posix_spawn_file_actions_t *actions,
                 const posix_spawnattr_t *attr, char *const argv[], char *const envp[]) {
    if (file && strchr(file, '/')) return posix_spawn(pid, file, actions, attr, argv, envp);
    spawn_fn real = real_spawnp;
    if (!real) return ENOSYS;
    return real(pid, file, actions, attr, argv, envp);
}
