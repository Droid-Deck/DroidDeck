// Rights of a read-only file or folder that root does not need and the app does. They are given for good, by one
// chmod(), and the mode the programs are to see is kept with the file, in the attribute below: "<mode> <given mode>",
// which counts while the file has that given mode. So no mode is ever there for a moment only.
//
// A given mode has a bit the kernel ignores (lent_mark), so that only files that have it are asked about. Between the
// chmod() and the attribute, which needs the rights, the file is noted in this file of the rootfs, "<device> <inode>
// <mode> <given mode> <path>" a line. Giving, and a chmod() that sets such a bit, happen under an exclusive lock on it,
// any other chmod() under a shared one; a program that was killed meanwhile leaves its note, from which the next to have
// the lock writes the attribute. A note stays where the attribute cannot be kept or the file is not found, until there
// is a newer one of the file; the last one counts. gosys/gosys.c does the same.
#define LENT_FILE "/var/lib/droiddeck-lent"
#define LENT_MAX 4096  // one page: a write that a kill interrupts stops between pages
#define LENT_WAITING 64

// hardlinks.c
static uid_t g_app_uid;
static void load_app_ids(void);

static __thread struct { int depth, fd; uint64_t mask; } t_lend;
static int g_lend_fds[LENT_WAITING];  // each plus 1; 0: free

// A child made by fork() shares the lock its parent's thread held; if the parent is killed it would keep it
static void lend_forked(void) {
    for (int i = 0; i < LENT_WAITING; i++) {
        int fd = g_lend_fds[i] - 1;
        if (fd >= 0 && !(t_lend.depth && t_lend.fd == fd)) call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
        if (fd >= 0 && !(t_lend.depth && t_lend.fd == fd)) g_lend_fds[i] = 0;
    }
}

static void lend_register_fork(void) { pthread_atfork(NULL, NULL, lend_forked); }

static int lent_chmod(int fd, mode_t mode) {
    char link[64];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    return (int)call_orig_syscall(SYS_fchmodat, AT_FDCWD, (unsigned long)link, mode, 0, 0, 0);
}

static mode_t lent_mark(mode_t mode) { return S_ISDIR(mode) ? S_ISUID : S_ISREG(mode) ? S_ISVTX : 0; }

static int lent_stat(int fd, struct stat *st) {
    return call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)st, 0, 0, 0, 0) == 0;
}

// What is kept with `fd`'s file (which may be open with O_PATH): 1, 0 when nothing is, -1 when it cannot be read
static int lent_kept(int fd, unsigned *mode, unsigned *given) {
    char link[64], text[32];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    long n = call_orig_syscall(SYS_getxattr, (unsigned long)link, (unsigned long)k_lent_xattr, (unsigned long)text, sizeof(text) - 1, 0, 0);
    if (n < 0) return errno == ENODATA || errno == ENOTSUP ? 0 : -1;
    text[n] = '\0';
    return sscanf(text, "%o %o", mode, given) == 2;
}

static int lent_keep(int fd, unsigned mode, unsigned given) {
    char link[64], text[32];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    int len = snprintf(text, sizeof(text), "%o %o", mode, given);
    return call_orig_syscall(SYS_setxattr, (unsigned long)link, (unsigned long)k_lent_xattr, (unsigned long)text, (unsigned long)len, 0, 0) == 0;
}

static int lent_forget(int fd) {
    char link[64];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    return call_orig_syscall(SYS_removexattr, (unsigned long)link, (unsigned long)k_lent_xattr, 0, 0, 0, 0) == 0;
}

struct lent { unsigned long long dev, ino; unsigned mode, lent; char *line, *path; };

// The next line of the notes at *at, or 0
static int lent_next(char **at, struct lent *out) {
    for (char *end; (end = strchr(*at, '\n')) != NULL;) {
        char *line = *at;
        int n = 0;
        *end = '\0';
        *at = end + 1;
        if (sscanf(line, "%llu %llu %o %o %n", &out->dev, &out->ino, &out->mode, &out->lent, &n) != 4 || n == 0) continue;
        out->line = line;
        out->path = line + n;
        return 1;
    }
    return 0;
}

static long lent_read(int fd, char *text) {
    long n = call_orig_syscall(SYS_pread64, (unsigned long)fd, (unsigned long)text, LENT_MAX - 1, 0, 0, 0);
    text[n > 0 ? n : 0] = '\0';
    return n;
}

// Under the exclusive lock: what killed programs left is done, and notes that are not needed go
static void lent_finish(int notes) {
    char text[LENT_MAX], *at = text;
    size_t kept = 0;
    long had = lent_read(notes, text);
    if (had <= 0) return;
    struct lent l;
    while (lent_next(&at, &l)) {
        int file = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)l.path, O_PATH | O_CLOEXEC | O_NOFOLLOW, 0, 0, 0);
        struct stat st;
        int done = 0;
        if (file >= 0) {
            if (lent_stat(file, &st) && st.st_dev == l.dev && st.st_ino == l.ino)
                done = (st.st_mode & 07777) != l.lent || lent_keep(file, l.mode, l.lent);
            call_orig_syscall(SYS_close, (unsigned long)file, 0, 0, 0, 0, 0);
        }
        if (done) continue;
        at[-1] = '\n';
        memmove(text + kept, l.line, (size_t)(at - l.line));
        kept += (size_t)(at - l.line);
    }
    if ((long)kept == had) return;
    // what is after them until it is cut off is no line
    text[kept] = 'x';
    if (kept) call_orig_syscall(SYS_pwrite64, (unsigned long)notes, (unsigned long)text, kept + 1, 0, 0, 0);
    call_orig_syscall(SYS_ftruncate, (unsigned long)notes, kept, 0, 0, 0, 0);
}

// 1 with the lock held, 0 and errno when it cannot be; lend_unlock() follows either. No signal's handler runs until then: it
// might want the lock its own thread has.
static int lend_take(int how) {
    if (t_lend.depth++) return t_lend.fd >= 0;
    t_lend.fd = -1;
    uint64_t block = ~0ull;
    static const int own[] = { SIGSYS, SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGTRAP, SIGABRT };
    for (size_t i = 0; i < sizeof(own) / sizeof(own[0]); i++) block &= ~(1ull << (own[i] - 1));
    call_orig_syscall(SYS_rt_sigprocmask, SIG_BLOCK, (unsigned long)&block, (unsigned long)&t_lend.mask, sizeof(block), 0, 0);
    errno = EACCES;
    if (!g_ddnatv_root_len) return 0;
    static pthread_once_t once = PTHREAD_ONCE_INIT;
    pthread_once(&once, lend_register_fork);
    char path[PATH_MAX];
    if (snprintf(path, sizeof(path), "%s" LENT_FILE, g_ddnatv_root) >= (int)sizeof(path)) return 0;
    int fd = -1;
    for (int made = 0; fd < 0 && made < 2; made++) {
        fd = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)path, O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600, 0, 0);
        if (fd >= 0 || made) break;
        for (char *slash = path + g_ddnatv_root_len + 1; (slash = strchr(slash, '/')) != NULL; slash++) {
            *slash = '\0';
            call_orig_syscall(SYS_mkdirat, AT_FDCWD, (unsigned long)path, 0755, 0, 0, 0);
            *slash = '/';
        }
    }
    if (fd < 0) return 0;
    for (int i = 0; i < LENT_WAITING; i++) {
        int none = 0;
        if (__atomic_compare_exchange_n(&g_lend_fds[i], &none, fd + 1, 0, __ATOMIC_ACQ_REL, __ATOMIC_RELAXED)) break;
    }
    t_lend.fd = fd;
    long locked;
    while ((locked = call_orig_syscall(SYS_flock, (unsigned long)fd, (unsigned long)how, 0, 0, 0, 0)) != 0 && errno == EINTR) {}
    if (locked != 0) {
        for (int i = 0; i < LENT_WAITING; i++)
            if (__atomic_load_n(&g_lend_fds[i], __ATOMIC_ACQUIRE) == fd + 1) __atomic_store_n(&g_lend_fds[i], 0, __ATOMIC_RELEASE);
        call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
        t_lend.fd = -1;
        return 0;
    }
    if (!(how & LOCK_SH)) lent_finish(fd);
    return 1;
}

static int lend_lock(void) { return lend_take(LOCK_EX); }

static void lend_unlock(void) {
    if (--t_lend.depth) return;
    int saved = errno;
    if (t_lend.fd >= 0) {
        for (int i = 0; i < LENT_WAITING; i++)
            if (__atomic_load_n(&g_lend_fds[i], __ATOMIC_ACQUIRE) == t_lend.fd + 1) __atomic_store_n(&g_lend_fds[i], 0, __ATOMIC_RELEASE);
        // not by closing it alone: a child may share it
        call_orig_syscall(SYS_flock, (unsigned long)t_lend.fd, LOCK_UN, 0, 0, 0, 0);
        call_orig_syscall(SYS_close, (unsigned long)t_lend.fd, 0, 0, 0, 0, 0);
        t_lend.fd = -1;
    }
    call_orig_syscall(SYS_rt_sigprocmask, SIG_SETMASK, (unsigned long)&t_lend.mask, 0, sizeof(t_lend.mask), 0, 0);
    errno = saved;
}

// The older notes of the file, before `end`: a line that starts so is none
static void lent_void(const struct stat *st, long end) {
    char text[LENT_MAX], *at = text;
    struct lent l;
    if (end <= 0 || lent_read(t_lend.fd, text) <= 0) return;
    while (lent_next(&at, &l) && l.line - text < end)
        if (l.dev == st->st_dev && l.ino == st->st_ino)
            call_orig_syscall(SYS_pwrite64, (unsigned long)t_lend.fd, (unsigned long)"x", 1, (unsigned long)(l.line - text), 0, 0);
}

// Notes `fd`'s file under the exclusive lock; where the note starts, or -1
static long lent_note(int fd, const struct stat *st, unsigned mode, unsigned given) {
    char link[64], path[PATH_MAX], line[PATH_MAX + 128];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    long n = raw_readlinkat(AT_FDCWD, link, path, sizeof(path) - 1);
    path[n > 0 ? n : 0] = '\0';
    if (strchr(path, '\n')) path[0] = '\0';
    int len = snprintf(line, sizeof(line), "%llu %llu %o %o %s\n", (unsigned long long)st->st_dev, (unsigned long long)st->st_ino, mode, given, path);
    long end = call_orig_syscall(SYS_lseek, (unsigned long)t_lend.fd, 0, SEEK_END, 0, 0, 0);
    if (end < 0) return -1;
    if (end + len >= LENT_MAX) len = snprintf(line, sizeof(line), "%llu %llu %o %o \n", (unsigned long long)st->st_dev, (unsigned long long)st->st_ino, mode, given);
    if (end + len < LENT_MAX && call_orig_syscall(SYS_pwrite64, (unsigned long)t_lend.fd, (unsigned long)line, (unsigned long)len, (unsigned long)end, 0, 0) == len) {
        lent_void(st, end);
        return end;
    }
    call_orig_syscall(SYS_ftruncate, (unsigned long)t_lend.fd, (unsigned long)end, 0, 0, 0, 0);
    return -1;
}

static void lent_unnote(long at) { call_orig_syscall(SYS_ftruncate, (unsigned long)t_lend.fd, (unsigned long)at, 0, 0, 0, 0); }

// The last note of a file that has the mode it was given, under the lock or not
static int lent_noted(int notes, const struct stat *st, unsigned *mode) {
    char text[LENT_MAX], *at = text;
    int found = 0;
    struct lent l;
    if (lent_read(notes, text) <= 0) return 0;
    while (lent_next(&at, &l)) {
        if (l.dev != st->st_dev || l.ino != st->st_ino || l.lent != (st->st_mode & 07777)) continue;
        *mode = l.mode;
        found = 1;
    }
    return found;
}

// Under the exclusive lock: the mode `fd`'s file, which is `st`, is shown with
static unsigned lent_shown_locked(int fd, const struct stat *st) {
    unsigned mode, given;
    if (lent_noted(t_lend.fd, st, &mode)) return mode;
    if (lent_kept(fd, &mode, &given) == 1 && given == (st->st_mode & 07777)) return mode;
    return st->st_mode & 07777;
}

// Gives the app's own file or folder `fd` the rights `want` of its owner, under lend_lock(). 1 when it has them.
static int lend_rights(int fd, mode_t want) {
    struct stat st;
    if (__atomic_load_n(&g_app_uid, __ATOMIC_RELAXED) == (uid_t)-1) load_app_ids();
    if (t_lend.fd < 0 || !lent_stat(fd, &st) || st.st_uid != __atomic_load_n(&g_app_uid, __ATOMIC_RELAXED) || !lent_mark(st.st_mode)) return 0;
    if ((st.st_mode & want) == want) return 1;
    unsigned mode = lent_shown_locked(fd, &st), given = (st.st_mode & 07777) | want | lent_mark(st.st_mode);
    long note = lent_note(fd, &st, mode, given);
    if (note < 0) return 0;
    if (lent_chmod(fd, given) != 0) {
        lent_unnote(note);
        return 0;
    }
    if (lent_keep(fd, mode, given)) lent_unnote(note);
    return 1;
}

// Looked at as each program starts: nobody has the lock when notes are a killed program's
static void lend_repair(void) {
    char path[PATH_MAX];
    struct stat st;
    if (t_lend.depth || !g_ddnatv_root_len || snprintf(path, sizeof(path), "%s" LENT_FILE, g_ddnatv_root) >= (int)sizeof(path)) return;
    int saved = errno;
    if (raw_fstatat(AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW) == 0 && st.st_size > 0) {
        lend_take(LOCK_EX | LOCK_NB);
        lend_unlock();
    }
    errno = saved;
}

// Whether there are no notes: nothing is being given then, and what is kept with a file is all there is to know
static int lent_quiet(void) {
    char path[PATH_MAX];
    struct stat st;
    if (snprintf(path, sizeof(path), "%s" LENT_FILE, g_ddnatv_root) >= (int)sizeof(path)) return 0;
    return raw_fstatat(AT_FDCWD, path, &st, AT_SYMLINK_NOFOLLOW) == 0 && st.st_size == 0;
}

static int lent_open(int dirfd, const char *path, int flags) {
    if (path && !path[0] && dirfd == AT_FDCWD) path = ".";
    if (!path || !path[0]) return dirfd;
    return (int)call_orig_syscall(SYS_openat, (unsigned long)dirfd, (unsigned long)path,
                                  O_PATH | O_CLOEXEC | ((flags & AT_SYMLINK_NOFOLLOW) ? O_NOFOLLOW : 0), 0, 0, 0);
}

static void lent_close(int fd, int dirfd) {
    if (fd >= 0 && fd != dirfd) call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
}

static int lent_exhausted(int err) { return err == EMFILE || err == ENFILE || err == ENOMEM; }

// The mode to show for the file that stat() gave as `dev`, `ino` and *mode for `path` relative to `dirfd` (the file
// dirfd for NULL or ""). 0 when that name is another file or has another mode by now: to be asked for again. -1 and
// errno when it cannot be told for want of descriptors or memory.
static int lent_present(dev_t dev, ino_t ino, mode_t *mode, int dirfd, const char *path, int flags) {
    if (!(*mode & lent_mark(*mode)) || !g_ddnatv_root_len || (dirfd == -1 && !path)) return 1;
    int saved = errno, same = 0;
    int fd = lent_open(dirfd, path, flags);
    if (fd < 0 && lent_exhausted(errno)) return -1;
    struct stat st;
    unsigned shown = *mode & 07777, given;
    if (fd >= 0 && lent_stat(fd, &st) && st.st_dev == dev && st.st_ino == ino && st.st_mode == *mode) {
        same = 1;
        if (!lent_quiet() || lent_kept(fd, &shown, &given) != 1 || given != (st.st_mode & 07777)) {
            shown = st.st_mode & 07777;
            if (lend_lock()) {
                same = lent_stat(fd, &st) && st.st_mode == *mode;
                if (same) shown = lent_shown_locked(fd, &st);
            } else if (lent_exhausted(errno)) {
                same = -1;
                saved = errno;
            }
            lend_unlock();
        }
    }
    lent_close(fd, dirfd);
    if (same > 0) *mode = (*mode & S_IFMT) | shown;
    errno = saved;
    return same;
}

// The same for a whole stat(); -1 and errno when the name is gone by now
static int lent_present_stat(struct stat *st, int dirfd, const char *path, int flags) {
    for (int told; (told = lent_present(st->st_dev, st->st_ino, &st->st_mode, dirfd, path, flags)) != 1;) {
        if (told < 0) return -1;
        if (call_orig_syscall(SYS_newfstatat, (unsigned long)dirfd, (unsigned long)(path ? path : ""), (unsigned long)st,
                              (unsigned long)((flags & AT_SYMLINK_NOFOLLOW) | (path && path[0] ? 0 : AT_EMPTY_PATH)), 0, 0) != 0)
            return -1;
    }
    return 0;
}

// chmod() to a mode that has the bit of a given one, under the exclusive lock: what is kept with the file must not
// count for it. 0, -1 with errno, or -2 when nothing is kept: made as any other.
static int lent_chmod_marked(int dirfd, const char *path, mode_t mode, int flags) {
    struct stat st;
    unsigned was, given;
    mode &= 07777;
    int saved = errno, ret = -2, err = 0;
    int fd = lent_open(dirfd, path, flags);
    if (fd < 0 && lent_exhausted(errno)) return -1;
    if (fd >= 0 && lent_stat(fd, &st) && (mode & lent_mark(st.st_mode))) {
        struct stat then = st;
        then.st_mode = (st.st_mode & S_IFMT) | mode;
        int kept = lent_kept(fd, &was, &given), noted = lent_noted(t_lend.fd, &then, &was);
        if (noted || kept < 0 || (kept == 1 && given == mode)) {
            long note = lent_note(fd, &st, mode, mode);
            if (note < 0) {
                ret = -1;
                err = ENOSPC;
            } else {
                ret = lent_chmod(fd, mode) == 0 ? 0 : -1;
                err = errno;
                // the note stays for an attribute that cannot be taken off
                if (ret != 0 || lent_forget(fd) || errno == ENODATA) lent_unnote(note);
            }
        }
    }
    lent_close(fd, dirfd);
    errno = ret == -1 ? err : saved;
    return ret;
}

// Takes the lock a chmod() is made under, which lend_unlock() is to follow. -2 when the call is to be made as any other,
// or what it gave: it is not made without the lock for want of descriptors, as a mode given meanwhile would undo it.
// `known`: whether `path` and `flags` are such that lent_open() finds the call's file.
static int lend_chmod(int dirfd, const char *path, mode_t mode, int flags, int known) {
    int saved = errno, marked = (mode & (S_ISUID | S_ISVTX)) != 0;
    if (!lend_take(marked ? LOCK_EX : LOCK_SH)) {
        if (lent_exhausted(errno)) return -1;
        marked = 0;
    }
    errno = saved;
    return marked && known ? lent_chmod_marked(dirfd, path, mode, flags) : -2;
}
