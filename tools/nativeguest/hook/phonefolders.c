// Part of libddnatv-hook.so, included by ddnatv-hook.c (one translation unit, so the
// parts share their static functions and are built with the same command as before).
//
// Phone folders chosen for Linux (DDNATV_PHONE_BRIDGE=<socket>|<shadow dir>|<guest path>=<tree>...;
// the mounts are DDNATV_BINDS's too, listed again for Go programs, see gosys.c). Android denies their
// paths to an app without All files access, so each is mounted as a shadow tree the app keeps:
// directories (mode 01500) and files (mode 0, sized, no data) of the folder. Reading the tree works
// natively; what the kernel refuses in it is asked of the app, which does it through the folder's
// document grant and hands back real files.

#define PHONE_DIR_MODE 01500

static char g_phone_sock[108];
static size_t g_phone_sock_len;
static char g_phone_base[PATH_MAX];
static size_t g_phone_base_len;
static dev_t g_phone_dev;
// The shadow dir as the kernel names it (/data/data/<app> for /data/user/0/<app>): what paths resolve to
static char g_phone_kbase[PATH_MAX];
static size_t g_phone_kbase_len;
static int g_phone_loaded;
static char *g_phone_env;

static void phone_load(void) {
    if (__atomic_load_n(&g_phone_loaded, __ATOMIC_ACQUIRE)) return;
    const char *v = getenv("DDNATV_PHONE_BRIDGE");
    const char *bar = v ? strchr(v, '|') : NULL;
    const char *end = bar ? strchr(bar + 1, '|') : NULL;
    size_t base_len = bar ? (end ? (size_t)(end - bar - 1) : strlen(bar + 1)) : 0;
    if (bar && bar > v && (size_t)(bar - v) < sizeof(g_phone_sock) - 1 && bar[1] == '/' && base_len < sizeof(g_phone_base)) {
        memcpy(g_phone_base, bar + 1, base_len);
        g_phone_base[base_len] = '\0';
        struct stat st;
        if (raw_fstatat(AT_FDCWD, g_phone_base, &st, 0) == 0) {
            g_phone_sock_len = (size_t)(bar - v);
            memcpy(g_phone_sock, v, g_phone_sock_len);
            g_phone_sock[g_phone_sock_len] = '\0';
            g_phone_base_len = base_len;
            g_phone_env = strdup(v);
            int fd = (int)call_orig_syscall(SYS_openat, (unsigned long)AT_FDCWD, (unsigned long)g_phone_base, O_PATH | O_CLOEXEC, 0, 0, 0);
            if (fd >= 0) {
                char link[64];
                snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
                long n = raw_readlinkat(AT_FDCWD, link, g_phone_kbase, sizeof(g_phone_kbase) - 1);
                if (n > 0 && g_phone_kbase[0] == '/') {
                    g_phone_kbase[n] = '\0';
                    g_phone_kbase_len = (size_t)n;
                }
                call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
            }
            while (g_phone_base_len > 1 && g_phone_base[g_phone_base_len - 1] == '/') g_phone_base[--g_phone_base_len] = '\0';
            g_phone_dev = st.st_dev;
        }
    }
    __atomic_store_n(&g_phone_loaded, 1, __ATOMIC_RELEASE);
}

static int phone_active(void) {
    phone_load();
    return g_phone_base_len > 0;
}

static int phone_under(const char *host, const char *base, size_t len) {
    return len && strncmp(host, base, len) == 0 && host[len] == '/' && host[len + 1];
}

// Whether host path `host` is in a chosen folder's shadow tree (not the tree's parent), by either name.
static int phone_in(const char *host) {
    if (!host || host[0] != '/' || !phone_active()) return 0;
    return phone_under(host, g_phone_base, g_phone_base_len) || phone_under(host, g_phone_kbase, g_phone_kbase_len);
}

// `host` with the shadow dir named as the app names it, which is what it accepts
static const char *phone_app_path(const char *host, char *out, size_t size) {
    if (!host || !phone_under(host, g_phone_kbase, g_phone_kbase_len) || phone_under(host, g_phone_base, g_phone_base_len)) return host;
    size_t used = ddnatv_append(out, size, 0, g_phone_base, g_phone_base_len);
    used = ddnatv_append(out, size, used, host + g_phone_kbase_len, strlen(host + g_phone_kbase_len));
    return used < size - 1 ? out : host;
}

// Files the app opened for this process, as the kernel describes them and as their shadow does:
// stat() of the path and fstat() of the file must agree, or cp and others think the file was replaced.
#define PHONE_FDS 1024
#define PHONE_FD_TAKEN (-2)  // the slot of an open on its way
// stale: the descriptor noted is closed; a dup() of it may still show the file, by its identity
static struct { int fd, stale; dev_t real_dev, shadow_dev; ino_t real_ino, shadow_ino; } g_phone_fds[PHONE_FDS];
static int g_phone_fds_used;
static pthread_mutex_t g_phone_fds_lock = PTHREAD_MUTEX_INITIALIZER;

// Whether the file of slot i is still open where it was noted: only then is its identity kept
static int phone_fd_live(int i) {
    struct stat st;
    if (g_phone_fds[i].fd < 0) return g_phone_fds[i].fd == PHONE_FD_TAKEN;
    return call_orig_syscall(SYS_fstat, (unsigned long)g_phone_fds[i].fd, (unsigned long)&st, 0, 0, 0, 0) == 0 &&
           st.st_dev == g_phone_fds[i].real_dev && st.st_ino == g_phone_fds[i].real_ino;
}

// The numbers placeholders are shown with that the app had to replace: "<inode><shown inode>", 0 where there is
// none, hashed by the inode (PhoneFolderIds.kt). The app writes one before it puts the placeholder in place and
// keeps both inodes from being used again, so a file has one number however it is looked at, and when.
#define PHONE_IDS 32768u
static const uint64_t (*g_phone_ids)[2];
static int g_phone_ids_loaded;

static ino_t phone_shown_ino(dev_t dev, ino_t ino) {
    if (!g_phone_base_len || dev != g_phone_dev) return ino;
    if (!__atomic_load_n(&g_phone_ids_loaded, __ATOMIC_ACQUIRE)) {
        char path[PATH_MAX + 8];
        snprintf(path, sizeof(path), "%s.ids", g_phone_base);
        int fd = (int)call_orig_syscall(SYS_openat, (unsigned long)AT_FDCWD, (unsigned long)path, O_RDONLY | O_CLOEXEC, 0, 0, 0);
        if (fd >= 0) {
            struct stat st;
            size_t size = PHONE_IDS * sizeof(g_phone_ids[0]);
            if (call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)&st, 0, 0, 0, 0) == 0 && (uint64_t)st.st_size >= size) {
                long map = call_orig_syscall(SYS_mmap, 0, size, PROT_READ, MAP_SHARED, (unsigned long)fd, 0);
                if (map > 0) __atomic_store_n(&g_phone_ids, (const uint64_t (*)[2])map, __ATOMIC_RELEASE);
            }
            call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
        }
        __atomic_store_n(&g_phone_ids_loaded, 1, __ATOMIC_RELEASE);
    }
    const uint64_t (*ids)[2] = __atomic_load_n(&g_phone_ids, __ATOMIC_ACQUIRE);
    if (!ids) return ino;
    uint64_t slot = ((uint64_t)ino * 0x9E3779B97F4A7C15ull) >> 49;
    for (unsigned n = 0; n < PHONE_IDS; n++, slot = (slot + 1) % PHONE_IDS) {
        uint64_t key = __atomic_load_n(&ids[slot][0], __ATOMIC_ACQUIRE);
        if (!key) break;
        if (key == (uint64_t)ino) return (ino_t)ids[slot][1];
    }
    return ino;
}

// A slot for a file about to be opened, taken before the app changes anything for it; -1 when all are of open files
static int phone_take_slot(void) {
    pthread_mutex_lock(&g_phone_fds_lock);
    int slot = g_phone_fds_used < PHONE_FDS ? g_phone_fds_used++ : -1;
    for (int i = 0; slot < 0 && i < PHONE_FDS; i++)
        if (!phone_fd_live(i)) slot = i;
    if (slot >= 0) {
        memset(&g_phone_fds[slot], 0, sizeof(g_phone_fds[slot]));
        g_phone_fds[slot].fd = PHONE_FD_TAKEN;
        g_phone_fds[slot].stale = 1;
    }
    pthread_mutex_unlock(&g_phone_fds_lock);
    return slot;
}

// Gives back a slot nothing was noted in, under the lock
static void phone_free_slot(int slot) {
    g_phone_fds[slot].fd = -1;
    if (slot == g_phone_fds_used - 1) g_phone_fds_used--;
}

static void phone_drop_slot(int slot) {
    pthread_mutex_lock(&g_phone_fds_lock);
    phone_free_slot(slot);
    pthread_mutex_unlock(&g_phone_fds_lock);
}

static void phone_note_fd(int slot, int fd, const char *host) {
    struct stat real, shadow;
    if (call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)&real, 0, 0, 0, 0) != 0 ||
        raw_fstatat(AT_FDCWD, host, &shadow, 0) != 0) {
        phone_drop_slot(slot);
        return;
    }
    pthread_mutex_lock(&g_phone_fds_lock);
    for (int i = 0; i < g_phone_fds_used; i++)
        if (g_phone_fds[i].real_dev == real.st_dev && g_phone_fds[i].real_ino == real.st_ino) {
            phone_free_slot(slot);
            slot = i;
            break;
        }
    g_phone_fds[slot].fd = fd;
    g_phone_fds[slot].stale = 0;
    g_phone_fds[slot].real_dev = real.st_dev;
    g_phone_fds[slot].real_ino = real.st_ino;
    g_phone_fds[slot].shadow_dev = shadow.st_dev;
    g_phone_fds[slot].shadow_ino = phone_shown_ino(shadow.st_dev, shadow.st_ino);
    pthread_mutex_unlock(&g_phone_fds_lock);
}

// A real file the app opened, described as its shadow (only the identity: size and times are the file's)
static void phone_present_identity(dev_t *dev, ino_t *ino) {
    int saved = errno;
    *ino = phone_shown_ino(*dev, *ino);
    errno = saved;
    if (!__atomic_load_n(&g_phone_fds_used, __ATOMIC_RELAXED)) return;
    pthread_mutex_lock(&g_phone_fds_lock);
    for (int i = 0; i < g_phone_fds_used; i++) {
        if (g_phone_fds[i].real_dev != *dev || g_phone_fds[i].real_ino != *ino) continue;
        *dev = g_phone_fds[i].shadow_dev;
        *ino = g_phone_fds[i].shadow_ino;
        break;
    }
    pthread_mutex_unlock(&g_phone_fds_lock);
}

static void phone_list(const char *dir);

// stat of absolute `p` (0 or -errno), after listing what would bring it into its shadow tree: a tree
// holds what was listed, and a chosen folder's subfolders are listed when first looked at
static long phone_stat_listed(char *p, struct stat *st) {
    long r = raw_fstatat(AT_FDCWD, p, st, 0);
    if (r != -ENOENT || !phone_in(p)) return r;
    size_t base = phone_under(p, g_phone_base, g_phone_base_len) ? g_phone_base_len : g_phone_kbase_len;
    size_t n = strlen(p), prev = base;
    for (size_t i = base + 1; i <= n; i++) {
        if (i < n && p[i] != '/') continue;
        char kept = p[i];
        p[i] = '\0';
        r = raw_fstatat(AT_FDCWD, p, st, 0);
        // the shadow dir's own entries, the chosen folders, are there from the start
        if (r == -ENOENT && prev > base) {
            p[prev] = '\0';
            phone_list(p);
            p[prev] = '/';
            r = raw_fstatat(AT_FDCWD, p, st, 0);
        }
        p[i] = kept;
        if (r != 0) return r;
        if (i < n && !S_ISDIR(st->st_mode)) return -ENOTDIR;
        prev = i;
    }
    return r;
}

// Whether p[0..len) (absolute) is a directory: what the kernel would have to walk through
static int phone_walks(char *p, size_t len) {
    if (len == 0) return 1;
    char kept = p[len];
    p[len] = '\0';
    struct stat st;
    int dir = phone_stat_listed(p, &st) == 0 && S_ISDIR(st.st_mode);
    p[len] = kept;
    return dir;
}

// Absolute path `p` without "." and ".." components or repeated slashes, in place: the app takes
// only plain names in a shadow tree. The trees hold no symbolic links, so ".." is the parent. 0 when
// the kernel would refuse the path itself (a "." or ".." after what is no directory, or a trailing
// slash on what is not one, or on a missing name that is not being made a directory): such a path is
// left to the kernel, which gives its error.
static __thread int t_phone_making_dir;

static int phone_clean(char *p) {
    size_t r = 0, w = 0;
    int dir = 0;
    while (p[r]) {
        while (p[r] == '/') r++;
        size_t start = r;
        while (p[r] && p[r] != '/') r++;
        size_t len = r - start;
        if (len == 0) {
            dir = w > 0;
            continue;
        }
        dir = 0;
        if (len == 1 && p[start] == '.') {
            if (!phone_walks(p, w)) return 0;
            dir = 1;
            continue;
        }
        if (len == 2 && p[start] == '.' && p[start + 1] == '.') {
            if (!phone_walks(p, w)) return 0;
            while (w > 0 && p[w - 1] != '/') w--;
            if (w > 0) w--;
            dir = 1;
            continue;
        }
        p[w++] = '/';
        memmove(p + w, p + start, len);
        w += len;
    }
    if (w == 0) p[w++] = '/';
    p[w] = '\0';
    struct stat st;
    if (dir && (phone_stat_listed(p, &st) == 0 ? !S_ISDIR(st.st_mode) : !t_phone_making_dir)) return 0;
    return 1;
}

// Host path of `path` relative to `dirfd` (the file `dirfd` for ""), made plain, into `out`; NULL when it cannot be told.
static const char *phone_host_at(int dirfd, const char *path, char *out, size_t size) {
    if (!path) return NULL;
    if (path[0] == '/') {
        if (ddnatv_copy_cstr(out, size, path) >= size - 1) return NULL;
        return phone_clean(out) ? out : NULL;
    }
    if (!phone_active()) return NULL;
    char link[64];
    if (dirfd == AT_FDCWD) ddnatv_copy_cstr(link, sizeof(link), "/proc/self/cwd");
    else snprintf(link, sizeof(link), "/proc/self/fd/%d", dirfd);
    long n = raw_readlinkat(AT_FDCWD, link, out, size - 1);
    if (n <= 0 || out[0] != '/') return NULL;
    out[n] = '\0';
    if (path[0]) {
        size_t used = (size_t)n;
        if (used > 1) used = ddnatv_append(out, size, used, "/", 1);
        used = ddnatv_append(out, size, used, path, strlen(path));
        if (used >= size - 1) return NULL;
    }
    return phone_clean(out) ? out : NULL;
}

// The shadow tree's nodes as Linux should see them: writable folders and readable files. The node is
// `path` relative to `dirfd`, or the file `dirfd` when path is NULL; nothing is changed for dirfd -1.
static void phone_present_mode(dev_t dev, mode_t *mode, int dirfd, const char *path) {
    if (!g_phone_base_len || dev != g_phone_dev || (dirfd == -1 && !path)) return;
    // a real file the app opened is shown as its shadow (phone_present_identity), not by its mode
    int dir = S_ISDIR(*mode) && (*mode & 07777) == PHONE_DIR_MODE;
    int file = S_ISREG(*mode) && (*mode & 07777) == 0;
    if (!dir && !file) return;
    // the same modes can be an ordinary file's on the app's own storage
    int saved = errno;
    char buf[PATH_MAX];
    int in = phone_in(phone_host_at(dirfd, path ? path : "", buf, sizeof(buf)));
    errno = saved;
    if (!in) return;
    *mode = dir ? (S_IFDIR | 0755) : (S_IFREG | 0644);
}

// Asks the app: one request line (fields joined by tabs), the errno it answers, and a file it sends.
static int phone_ask(const char *op, const char *a, const char *b, const char *c, int *fd_out, int cloexec) {
    if (fd_out) *fd_out = -1;
    char line[3 * PATH_MAX + 64];
    char app_a[PATH_MAX], app_b[PATH_MAX];
    a = phone_app_path(a, app_a, sizeof(app_a));
    b = phone_app_path(b, app_b, sizeof(app_b));
    size_t used = ddnatv_append(line, sizeof(line), 0, op, strlen(op));
    const char *fields[3] = {a, b, c};
    for (int i = 0; i < 3 && fields[i]; i++) {
        if (strchr(fields[i], '\t') || strchr(fields[i], '\n')) return EINVAL;
        used = ddnatv_append(line, sizeof(line), used, "\t", 1);
        used = ddnatv_append(line, sizeof(line), used, fields[i], strlen(fields[i]));
    }
    used = ddnatv_append(line, sizeof(line), used, "\n", 1);
    if (used >= sizeof(line) - 1) return ENAMETOOLONG;

    int sock = (int)call_orig_syscall(SYS_socket, AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, 0, 0, 0);
    if (sock < 0) return EIO;
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path + 1, g_phone_sock, g_phone_sock_len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + g_phone_sock_len);
    long r;
    do r = call_orig_syscall(SYS_connect, (unsigned long)sock, (unsigned long)&addr, addr_len, 0, 0, 0);
    while (r == -1 && errno == EINTR);
    int answer = EIO;
    if (r != 0) goto done;
    for (size_t sent = 0; sent < used;) {
        long n = call_orig_syscall(SYS_sendto, (unsigned long)sock, (unsigned long)(line + sent), used - sent, MSG_NOSIGNAL, 0, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) goto done;
        sent += (size_t)n;
    }
    char reply[32];
    size_t got = 0;
    while (got < sizeof(reply) - 1) {
        union {
            struct cmsghdr header;
            char buf[CMSG_SPACE(sizeof(int))];
        } control;
        struct iovec iov = {reply + got, sizeof(reply) - 1 - got};
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = control.buf;
        msg.msg_controllen = sizeof(control.buf);
        long n = call_orig_syscall(SYS_recvmsg, (unsigned long)sock, (unsigned long)&msg, cloexec ? MSG_CMSG_CLOEXEC : 0, 0, 0, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) break;
        for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
            if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS || cm->cmsg_len < CMSG_LEN(sizeof(int))) continue;
            int fd;
            memcpy(&fd, CMSG_DATA(cm), sizeof(int));
            if (fd_out && *fd_out < 0) *fd_out = fd;
            else call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
        }
        got += (size_t)n;
        if (memchr(reply, '\n', got)) break;
    }
    reply[got] = '\0';
    if (memchr(reply, '\n', got)) answer = atoi(reply);
done:
    call_orig_syscall(SYS_close, (unsigned long)sock, 0, 0, 0, 0, 0);
    if (answer != 0 && fd_out && *fd_out >= 0) {
        call_orig_syscall(SYS_close, (unsigned long)*fd_out, 0, 0, 0, 0, 0);
        *fd_out = -1;
    }
    if (answer == 0 && fd_out && *fd_out < 0 && strcmp(op, "OPEN") == 0) answer = EIO;
    return answer;
}

// A program the hook will not be in is starting: the app tells the user it cannot use the phone
// folders. `name` is the program as it was asked for.
static void phone_unhooked(const char *name) {
    if (!name || !name[0] || !phone_active()) return;
    int saved = errno;
    phone_ask("UNHOOKED", name, NULL, NULL, NULL, 1);
    errno = saved;
}

static int phone_fail(int e) {
    errno = e;
    return -1;
}

// Directories whose listing this process had brought up to date lately
#define PHONE_LISTED 64
static struct { uint64_t hash; uint64_t at; } g_phone_listed[PHONE_LISTED];
static pthread_mutex_t g_phone_listed_lock = PTHREAD_MUTEX_INITIALIZER;

static uint64_t phone_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000u + (uint64_t)ts.tv_nsec / 1000000u;
}

static void phone_list(const char *dir) {
    uint64_t h = 1469598103934665603ull;
    for (const char *p = dir; *p; p++) h = (h ^ (unsigned char)*p) * 1099511628211ull;
    uint64_t now = phone_now_ms();
    pthread_mutex_lock(&g_phone_listed_lock);
    int slot = (int)(h % PHONE_LISTED);
    int fresh = g_phone_listed[slot].hash == h && now - g_phone_listed[slot].at < 1000;
    pthread_mutex_unlock(&g_phone_listed_lock);
    if (fresh) return;
    int saved = errno;
    if (phone_ask("LIST", dir, NULL, NULL, NULL, 1) == 0) {
        pthread_mutex_lock(&g_phone_listed_lock);
        g_phone_listed[slot].hash = h;
        g_phone_listed[slot].at = now;
        pthread_mutex_unlock(&g_phone_listed_lock);
    }
    errno = saved;
}

// Brings the shadow of host path `host` up to date before a call looks at it: its directory's
// listing, and its own when it is a directory.
static void phone_prepare(const char *host) {
    if (!phone_in(host)) return;
    char dir[PATH_MAX];
    if (ddnatv_copy_cstr(dir, sizeof(dir), host) >= sizeof(dir) - 1 || !phone_clean(dir) || !phone_in(dir)) return;
    char *slash = strrchr(dir, '/');
    size_t base_len = phone_under(dir, g_phone_base, g_phone_base_len) ? g_phone_base_len : g_phone_kbase_len;
    if (slash && (size_t)(slash - dir) > base_len) {
        *slash = '\0';
        phone_list(dir);
        *slash = '/';
    }
    struct stat st;
    int saved = errno;
    if (raw_fstatat(AT_FDCWD, dir, &st, 0) == 0 && S_ISDIR(st.st_mode)) phone_list(dir);
    errno = saved;
}

static void phone_prepare_at(int dirfd, const char *path) {
    if (!phone_active() || !path) return;
    char buf[PATH_MAX];
    const char *host = phone_host_at(dirfd, path, buf, sizeof(buf));
    if (host) phone_prepare(host);
}

// Whether `path` relative to dirfd is in a shadow tree. What would change a tree goes to the app before
// the kernel sees it: while the app updates a folder of the tree it is writable for a moment, and the
// kernel would then make the change in the tree only, where the app's next listing undoes it.
static int phone_target_at(int dirfd, const char *path) {
    // an empty name is the file dirfd itself only with AT_EMPTY_PATH (phone_target_node)
    if (!g_phone_base_len || !path || !path[0]) return 0;
    int saved = errno;
    char buf[PATH_MAX];
    int in = phone_in(phone_host_at(dirfd, path, buf, sizeof(buf)));
    errno = saved;
    return in;
}

// Whether the file `dirfd` is a node of a shadow tree: an AT_EMPTY_PATH call's target
static int phone_target_node(int dirfd) {
    if (!g_phone_base_len) return 0;
    int saved = errno;
    char buf[PATH_MAX];
    int in = phone_in(phone_host_at(dirfd, "", buf, sizeof(buf)));
    errno = saved;
    return in;
}

// Whether an open in a shadow tree goes to the app before the kernel: one that creates, writes or
// truncates. The kernel must not hand out a descriptor that writes a shadow: the app keeps
// placeholders unwritable.

// stat() of a file this process wrote through the app: the shadow follows the file a moment later
// (PhoneFolderBridge.followWritten), so its size and times are the file's, read from it while it is
// open, and brought into the shadow by the app once it is closed.
static void phone_present_written(struct stat *st, int dirfd, const char *path) {
    if (!__atomic_load_n(&g_phone_fds_used, __ATOMIC_RELAXED) || st->st_dev != g_phone_dev || !S_ISREG(st->st_mode)) return;
    if (dirfd == -1 && !path) return;
    int saved = errno;
    struct stat real;
    int live = 0, found = 0;
    ino_t shown = phone_shown_ino(st->st_dev, st->st_ino);
    pthread_mutex_lock(&g_phone_fds_lock);
    for (int i = 0; i < g_phone_fds_used && !found; i++) {
        if (g_phone_fds[i].stale || g_phone_fds[i].shadow_dev != st->st_dev || g_phone_fds[i].shadow_ino != shown) continue;
        found = 1;
        // one fstat(): the descriptor can be closed and taken by another file between two
        live = call_orig_syscall(SYS_fstat, (unsigned long)g_phone_fds[i].fd, (unsigned long)&real, 0, 0, 0, 0) == 0 &&
               real.st_dev == g_phone_fds[i].real_dev && real.st_ino == g_phone_fds[i].real_ino;
        if (!live) g_phone_fds[i].stale = 1;
    }
    pthread_mutex_unlock(&g_phone_fds_lock);
    if (found && !live) {
        char buf[PATH_MAX];
        const char *host = phone_host_at(dirfd, path ? path : "", buf, sizeof(buf));
        live = phone_in(host) && phone_ask("REFRESH", host, NULL, NULL, NULL, 1) == 0 && raw_fstatat(AT_FDCWD, host, &real, 0) == 0;
    }
    if (live) {
        st->st_size = real.st_size;
        st->st_blocks = real.st_blocks;
        st->st_atim = real.st_atim;
        st->st_mtim = real.st_mtim;
        st->st_ctim = real.st_ctim;
    }
    errno = saved;
}

// Names Android's storage cannot hold (links, pipes, sockets): refused before the kernel is asked, which
// would make them in the shadow tree whenever the app has a folder of it open for a change.
static int phone_refuse_special(int dirfd, const char *path) {
    if (!path || !phone_target_at(dirfd, path)) return 0;
    errno = EPERM;
    return 1;
}

static int phone_open_first(int dirfd, const char *path, int flags) {
    if (flags & O_PATH) return 0;
    if (!(flags & O_CREAT) && (flags & O_ACCMODE) == O_RDONLY && !(flags & O_TRUNC)) return 0;
    if (!phone_target_at(dirfd, path)) return 0;
    phone_prepare_at(dirfd, path);
    return 1;
}

// A change of mode in a shadow tree. Android's shared storage keeps no modes (its FUSE daemon ignores
// them): only the mode a node is shown with (phone_present_mode) is no change, any other is refused,
// as Linux refuses it on storage that keeps none.
static int phone_mode_at(int dirfd, const char *path, mode_t mode, int follow) {
    char buf[PATH_MAX];
    const char *host = phone_host_at(dirfd, path, buf, sizeof(buf));
    if (!host) return phone_fail(ENOENT);
    phone_prepare(host);
    struct stat st;
    long r = raw_fstatat(AT_FDCWD, host, &st, follow ? 0 : AT_SYMLINK_NOFOLLOW);
    if (r != 0) return phone_fail((int)-r);
    return (mode & 07777) == (S_ISDIR(st.st_mode) ? 0755u : 0644u) ? 0 : phone_fail(EPERM);
}

// A change of times in a shadow tree, made on the file the app opens: Android's FUSE daemon sets the
// times of a file through a descriptor it opened (pf_setattr). A folder's cannot be set that way.
static int phone_times_at(int dirfd, const char *path, const struct timespec times[2], int follow) {
    char buf[PATH_MAX];
    const char *host = phone_host_at(dirfd, path, buf, sizeof(buf));
    if (!host) return phone_fail(ENOENT);
    phone_prepare(host);
    struct stat st;
    long r = raw_fstatat(AT_FDCWD, host, &st, follow ? 0 : AT_SYMLINK_NOFOLLOW);
    if (r != 0) return phone_fail((int)-r);
    if (times && times[0].tv_nsec == UTIME_OMIT && times[1].tv_nsec == UTIME_OMIT) return 0;
    if (S_ISDIR(st.st_mode)) return phone_fail(EPERM);
    int fd = -1;
    int e = phone_ask("OPEN", host, "0", NULL, &fd, 1);
    if (e != 0) return phone_fail(e);
    long set = call_orig_syscall(SYS_utimensat, (unsigned long)fd, 0, (unsigned long)times, 0, 0, 0);
    int err = errno;
    call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
    if (set != 0) return phone_fail(err);
    phone_ask("REFRESH", host, NULL, NULL, NULL, 1);
    return 0;
}

static int phone_times_valid(const struct timespec times[2]) {
    for (int i = 0; times && i < 2; i++)
        if (times[i].tv_nsec != UTIME_NOW && times[i].tv_nsec != UTIME_OMIT && (times[i].tv_nsec < 0 || times[i].tv_nsec >= 1000000000L)) return 0;
    return 1;
}

// open() of `host` the kernel refused (errno `refused`), done by the app instead; -2 when it is no
// shadow file, so the refusal stands.
static int phone_open(int dirfd, const char *path, int flags, int refused) {
    if (refused != EACCES && refused != EPERM) return -2;
    char buf[PATH_MAX];
    const char *host = phone_active() ? phone_host_at(dirfd, path, buf, sizeof(buf)) : NULL;
    if (!phone_in(host)) return -2;
    struct stat st;
    int exists = raw_fstatat(AT_FDCWD, host, &st, 0) == 0;
    if ((flags & (O_CREAT | O_DIRECTORY)) == (O_CREAT | O_DIRECTORY)) return phone_fail(EINVAL);
    if (exists && S_ISDIR(st.st_mode)) return phone_fail(EISDIR);
    if (!exists && !(flags & O_CREAT)) return -2;
    if (exists && (flags & O_DIRECTORY)) return phone_fail(ENOTDIR);
    char text[16];
    snprintf(text, sizeof(text), "%d", flags & (O_ACCMODE | O_CREAT | O_EXCL | O_TRUNC));
    int slot = phone_take_slot();
    if (slot < 0) return phone_fail(EMFILE);
    int fd = -1;
    int e = phone_ask("OPEN", host, text, NULL, &fd, (flags & O_CLOEXEC) != 0);
    if (e != 0) {
        phone_drop_slot(slot);
        return phone_fail(e);
    }
    // the flags asked for, and no others: a write-only file comes from the app appending (PhoneFolderBridge.open)
    long had = call_orig_syscall(SYS_fcntl, (unsigned long)fd, F_GETFL, 0, 0, 0, 0);
    long status = had < 0 ? 0 : (had & ~(long)(O_APPEND | O_NONBLOCK)) | (flags & (O_APPEND | O_NONBLOCK));
    if (had >= 0 && status != had) call_orig_syscall(SYS_fcntl, (unsigned long)fd, F_SETFL, (unsigned long)status, 0, 0, 0);
    int saved = errno;
    phone_note_fd(slot, fd, host);
    errno = saved;
    return fd;
}

// A change of names the kernel refused in a shadow tree (mkdir, unlink, rmdir), done by the app.
static int phone_change(const char *op, int dirfd, const char *path, int refused) {
    if (refused != EACCES && refused != EPERM && refused != EROFS) return -2;
    char buf[PATH_MAX];
    const char *host = phone_active() ? phone_host_at(dirfd, path, buf, sizeof(buf)) : NULL;
    if (!phone_in(host)) return -2;
    int e = phone_ask(op, host, NULL, NULL, NULL, 1);
    return e ? phone_fail(e) : 0;
}

// mkstemp() and mkdtemp() of a template in a shadow tree, made by the app; -2 when it is in none.
// glibc's own would make the file in the shadow itself, which the next listing takes away.
static int phone_mktemp(char *template, const char *target, int suffixlen, int flags, int dir) {
    if (!phone_target_at(AT_FDCWD, target)) return -2;
    size_t tl = strlen(template), hl = strlen(target);
    if (suffixlen < 0 || tl < 6 + (size_t)suffixlen || hl < 6 + (size_t)suffixlen ||
        memcmp(template + tl - suffixlen - 6, "XXXXXX", 6) != 0 || hl >= PATH_MAX) {
        errno = EINVAL;
        return -1;
    }
    char host[PATH_MAX];
    memcpy(host, target, hl + 1);
    char *x = host + hl - suffixlen - 6;
    static const char letters[] = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    phone_prepare_at(AT_FDCWD, host);
    for (int tries = 0; tries < 100; tries++) {
        uint64_t v = 0;
        if (call_orig_syscall(SYS_getrandom, (unsigned long)&v, sizeof(v), 0, 0, 0, 0) != (long)sizeof(v)) {
            struct timespec ts;
            clock_gettime(CLOCK_MONOTONIC, &ts);
            v = ((uint64_t)ts.tv_nsec << 20) ^ (uint64_t)ts.tv_sec ^ ((uint64_t)tries << 40) ^ (uint64_t)getpid();
        }
        for (int i = 0; i < 6; i++, v /= 62) x[i] = letters[v % 62];
        int r = dir ? phone_change("MKDIR", AT_FDCWD, host, EACCES)
                    : phone_open(AT_FDCWD, host, O_RDWR | O_CREAT | O_EXCL | (flags & ~O_ACCMODE), EACCES);
        if (r >= 0) memcpy(template + tl - suffixlen - 6, x, 6);
        if (r >= 0 || r == -2 || errno != EEXIST) return r;
    }
    errno = EEXIST;
    return -1;
}

// Host path of a rename's destination: a new name may end in a slash when a directory is renamed
static const char *phone_rename_to(const char *from, int dirfd, const char *path, char *out, size_t size) {
    struct stat st;
    t_phone_making_dir = from && raw_fstatat(AT_FDCWD, from, &st, AT_SYMLINK_NOFOLLOW) == 0 && S_ISDIR(st.st_mode);
    const char *to = phone_host_at(dirfd, path, out, size);
    t_phone_making_dir = 0;
    return to;
}

// phone_target_at for a rename, either of whose names may be in a shadow tree
static int phone_rename_target(int olddirfd, const char *oldpath, int newdirfd, const char *newpath) {
    if (!g_phone_base_len) return 0;
    int saved = errno;
    char ob[PATH_MAX], nb[PATH_MAX];
    const char *from = phone_host_at(olddirfd, oldpath, ob, sizeof(ob));
    int in = phone_in(from) || phone_in(phone_rename_to(from, newdirfd, newpath, nb, sizeof(nb)));
    errno = saved;
    return in;
}

static int phone_rename(int olddirfd, const char *oldpath, int newdirfd, const char *newpath, unsigned int flags, int refused) {
    if (refused != EACCES && refused != EPERM && refused != EXDEV) return -2;
    char ob[PATH_MAX], nb[PATH_MAX];
    const char *from = phone_active() ? phone_host_at(olddirfd, oldpath, ob, sizeof(ob)) : NULL;
    const char *to = phone_active() ? phone_rename_to(from, newdirfd, newpath, nb, sizeof(nb)) : NULL;
    int in_from = phone_in(from), in_to = phone_in(to);
    if (!in_from && !in_to) return -2;
    if (in_from != in_to) return phone_fail(EXDEV);
    if (flags & ~(unsigned int)RENAME_NOREPLACE) return phone_fail(EINVAL);
    struct stat st;
    if ((flags & RENAME_NOREPLACE) && raw_fstatat(AT_FDCWD, to, &st, AT_SYMLINK_NOFOLLOW) == 0) return phone_fail(EEXIST);
    int e = phone_ask(flags & RENAME_NOREPLACE ? "RENAME_NOREPLACE" : "RENAME", from, to, NULL, NULL, 1);
    return e ? phone_fail(e) : 0;
}

static int phone_truncate(const char *path, off_t length, int refused) {
    if (refused != EACCES && refused != EPERM) return -2;
    char buf[PATH_MAX];
    const char *host = phone_host_at(AT_FDCWD, path, buf, sizeof(buf));
    if (!host || !phone_in(host)) return -2;
    int fd = phone_open(AT_FDCWD, host, O_WRONLY | O_CLOEXEC, refused);
    if (fd < 0) return -1;
    long r = call_orig_syscall(SYS_ftruncate, (unsigned long)fd, (unsigned long)length, 0, 0, 0, 0);
    int e = errno;
    call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
    return r == 0 ? 0 : phone_fail(e);
}

// fopen()'s mode as open() flags
static int phone_fopen_flags(const char *mode) {
    int flags;
    switch (mode[0]) {
    case 'r': flags = O_RDONLY; break;
    case 'w': flags = O_WRONLY | O_CREAT | O_TRUNC; break;
    case 'a': flags = O_WRONLY | O_CREAT | O_APPEND; break;
    default: return -1;
    }
    for (const char *p = mode + 1; *p && *p != ','; p++) {
        if (*p == '+') flags = (flags & ~O_ACCMODE) | O_RDWR;
        else if (*p == 'x') flags |= O_EXCL;
        else if (*p == 'e') flags |= O_CLOEXEC;
    }
    return flags;
}
