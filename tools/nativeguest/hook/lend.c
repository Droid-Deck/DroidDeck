// Rights lent to a read-only file or folder for one call, which root would not have needed. Several programs may
// lend to one file at once, and what one lent must not be taken for the file's own mode by another: they take turns,
// by a lock on this file of the rootfs. It holds what is lent now, "<device> <inode> <mode> <lent mode> <path>" a
// line, so that the next one can give back what a program that was killed meanwhile had lent, and stat() can show
// the file's own mode. A lent mode has the set-user-ID bit, which tells it from a mode a program sets meanwhile.
#define LENT_FILE "/var/lib/droiddeck-lent"
#define LENT_MAX 16384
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

// Gives `fd`'s file its mode back, unless another was set meanwhile
static void lent_return(int fd, mode_t mode, mode_t lent) {
    struct stat st;
    if (call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)&st, 0, 0, 0, 0) == 0 && (st.st_mode & 07777) == lent) lent_chmod(fd, mode);
}

struct lent { unsigned long long dev, ino; unsigned mode, lent; char *path; };

// The next line of the notes at *at, or 0
static int lent_next(char **at, struct lent *out) {
    char *end = strchr(*at, '\n');
    if (!end) return 0;
    *end = '\0';
    int n = 0;
    int ok = sscanf(*at, "%llu %llu %o %o %n", &out->dev, &out->ino, &out->mode, &out->lent, &n) == 4 && n > 0;
    out->path = *at + n;
    *at = end + 1;
    return ok;
}

static long lent_read(int fd, char *text) {
    long n = call_orig_syscall(SYS_pread64, (unsigned long)fd, (unsigned long)text, LENT_MAX - 1, 0, 0, 0);
    text[n > 0 ? n : 0] = '\0';
    return n;
}

// 1 with the lock held, 0 when it cannot be; lend_unlock() follows either. No signal's handler runs until then: it
// might want the lock its own thread has.
static int lend_take(int how) {
    if (t_lend.depth++) return t_lend.fd >= 0;
    t_lend.fd = -1;
    uint64_t block = ~0ull;
    static const int own[] = { SIGSYS, SIGSEGV, SIGBUS, SIGILL, SIGFPE, SIGTRAP, SIGABRT };
    for (size_t i = 0; i < sizeof(own) / sizeof(own[0]); i++) block &= ~(1ull << (own[i] - 1));
    call_orig_syscall(SYS_rt_sigprocmask, SIG_BLOCK, (unsigned long)&block, (unsigned long)&t_lend.mask, sizeof(block), 0, 0);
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
    char text[LENT_MAX], *at = text;
    if (lent_read(fd, text) > 0) {
        struct lent l;
        while (lent_next(&at, &l)) {
            int file = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)l.path, O_PATH | O_CLOEXEC | O_NOFOLLOW, 0, 0, 0);
            struct stat st;
            if (file < 0) continue;
            if (call_orig_syscall(SYS_fstat, (unsigned long)file, (unsigned long)&st, 0, 0, 0, 0) == 0 && st.st_dev == l.dev && st.st_ino == l.ino)
                lent_return(file, (mode_t)l.mode, (mode_t)l.lent);
            call_orig_syscall(SYS_close, (unsigned long)file, 0, 0, 0, 0, 0);
        }
        call_orig_syscall(SYS_ftruncate, (unsigned long)fd, 0, 0, 0, 0, 0);
    }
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

// Lends the app's own file or folder `fd` the rights `want` of its owner, under lend_lock(): 1 when they were lent, 2 when
// it has them, 0 when it cannot be. lend_end() takes them back.
static int lend_begin(int fd, mode_t want, mode_t *mode, mode_t *lent) {
    struct stat st;
    if (__atomic_load_n(&g_app_uid, __ATOMIC_RELAXED) == (uid_t)-1) load_app_ids();
    if (t_lend.fd < 0 || call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)&st, 0, 0, 0, 0) != 0 ||
        st.st_uid != __atomic_load_n(&g_app_uid, __ATOMIC_RELAXED) || !(S_ISREG(st.st_mode) || S_ISDIR(st.st_mode)))
        return 0;
    if ((st.st_mode & want) == want) return 2;
    *mode = st.st_mode & 07777;
    *lent = *mode | want | S_ISUID;
    char link[64], path[PATH_MAX], line[PATH_MAX + 128];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    long n = raw_readlinkat(AT_FDCWD, link, path, sizeof(path) - 1);
    if (n <= 0) return 0;
    path[n] = '\0';
    if (strchr(path, '\n')) path[0] = '\0';
    int len = snprintf(line, sizeof(line), "%llu %llu %o %o %s\n", (unsigned long long)st.st_dev, (unsigned long long)st.st_ino,
                       (unsigned)*mode, (unsigned)*lent, path);
    long end = call_orig_syscall(SYS_lseek, (unsigned long)t_lend.fd, 0, SEEK_END, 0, 0, 0);
    if (end < 0 || call_orig_syscall(SYS_write, (unsigned long)t_lend.fd, (unsigned long)line, (unsigned long)len, 0, 0, 0) != len) {
        if (end >= 0) call_orig_syscall(SYS_ftruncate, (unsigned long)t_lend.fd, (unsigned long)end, 0, 0, 0, 0);
        return 0;
    }
    return lent_chmod(fd, *lent) == 0;
}

static void lend_end(int fd, mode_t mode, mode_t lent) { lent_return(fd, mode, lent); }

// Once all that was lent under the lock is given back
static void lend_done(void) {
    if (t_lend.fd >= 0) call_orig_syscall(SYS_ftruncate, (unsigned long)t_lend.fd, 0, 0, 0, 0, 0);
}

// Gives back what a program that was killed had lent: nobody has the lock then, and there are notes. Looked for as each
// program starts, and when a file is seen that has rights lent.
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

// The mode of a file that has rights lent, as it is without them
static void lent_present_mode(dev_t dev, ino_t ino, mode_t *mode, int dirfd, const char *name) {
    if (!(*mode & S_ISUID) || !g_ddnatv_root_len || !(S_ISREG(*mode) || S_ISDIR(*mode))) return;
    int saved = errno;
    char path[PATH_MAX], text[LENT_MAX];
    for (int i = 0; i < 16; i++) {
        int fd = snprintf(path, sizeof(path), "%s" LENT_FILE, g_ddnatv_root) < (int)sizeof(path)
                     ? (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)path, O_RDONLY | O_CLOEXEC, 0, 0, 0) : -1;
        if (fd < 0) break;
        lent_read(fd, text);
        call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
        struct lent l;
        char *at = text;
        int found = 0;
        while (!found && lent_next(&at, &l)) found = l.dev == dev && l.ino == ino && l.lent == (*mode & 07777);
        if (found) {
            *mode = (*mode & S_IFMT) | l.mode;
            lend_repair();
            break;
        }
        // given back since it was looked at, or the file's own bit
        struct stat now;
        if (dirfd == -1 && !name) break;
        if ((raw_fstatat(dirfd, name ? name : "", &now, name && name[0] ? 0 : AT_EMPTY_PATH) != 0 || now.st_dev != dev || now.st_ino != ino) &&
            (raw_fstatat(dirfd, name ? name : "", &now, AT_SYMLINK_NOFOLLOW | (name && name[0] ? 0 : AT_EMPTY_PATH)) != 0 ||
             now.st_dev != dev || now.st_ino != ino))
            break;
        if (now.st_mode == *mode && i) break;
        *mode = now.st_mode;
        if (!(*mode & S_ISUID)) break;
    }
    errno = saved;
}
