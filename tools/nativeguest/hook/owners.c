// Owners set as root that no app can give a file (chown to another user needs CAP_CHOWN): kept beside
// the file and shown by the stat() family, as fakeroot keeps them. A file or folder keeps its owner in
// the attribute below, which goes wherever the file goes; a symlink cannot have one, so its owner is a
// file of the rootfs's own, named for its device and inode and holding its target too, by which one
// left behind by a link removed without the hook is told from the link that took its inode.

#define OWNER_LINKS_DIR "/var/lib/droiddeck-owners"

// 0 unknown, 1 none kept in this rootfs, 2 some; "none" is looked at again after a second, as
// another process may keep one since
static int g_owner_records;
static long g_owner_checked_at;

static int is_owner_xattr(const char *name) { return name != NULL && strcmp(name, k_owner_xattr) == 0; }

static int owner_links_dir(char *out, size_t size) {
    if (!g_ddnatv_root_len) return 0;
    return snprintf(out, size, "%s" OWNER_LINKS_DIR, g_ddnatv_root) < (int)size;
}

static int owner_records_kept(void) {
    int state = __atomic_load_n(&g_owner_records, __ATOMIC_RELAXED);
    if (state == 2) return 1;
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC_COARSE, &now);
    if (state == 1 && now.tv_sec - __atomic_load_n(&g_owner_checked_at, __ATOMIC_RELAXED) < 1) return 0;
    __atomic_store_n(&g_owner_checked_at, (long)now.tv_sec, __ATOMIC_RELAXED);
    char dir[PATH_MAX];
    struct stat st;
    int some = owner_links_dir(dir, sizeof(dir)) &&
               call_orig_syscall(SYS_newfstatat, AT_FDCWD, (unsigned long)dir, (unsigned long)&st, 0, 0, 0) == 0;
    __atomic_store_n(&g_owner_records, some ? 2 : 1, __ATOMIC_RELAXED);
    return some;
}

static int owner_records_start(void) {
    char dir[PATH_MAX];
    if (!owner_links_dir(dir, sizeof(dir))) {
        errno = EPERM;
        return -1;
    }
    char parent[PATH_MAX];
    snprintf(parent, sizeof(parent), "%s/var", g_ddnatv_root);
    call_orig_syscall(SYS_mkdirat, AT_FDCWD, (unsigned long)parent, 0755, 0, 0, 0);
    snprintf(parent, sizeof(parent), "%s/var/lib", g_ddnatv_root);
    call_orig_syscall(SYS_mkdirat, AT_FDCWD, (unsigned long)parent, 0755, 0, 0, 0);
    if (call_orig_syscall(SYS_mkdirat, AT_FDCWD, (unsigned long)dir, 0700, 0, 0, 0) != 0 && errno != EEXIST) return -1;
    __atomic_store_n(&g_owner_records, 2, __ATOMIC_RELAXED);
    return 0;
}

// A name the kernel reaches the file `path` relative to `dirfd` by (the file dirfd for NULL or "")
static const char *owner_path(int dirfd, const char *path, char *buf, size_t size) {
    if (path && path[0] == '/') return path;
    if (path && path[0] && dirfd == AT_FDCWD) return path;
    if (dirfd < 0) return NULL;
    int n = path && path[0] ? snprintf(buf, size, "/proc/self/fd/%d/%s", dirfd, path) : snprintf(buf, size, "/proc/self/fd/%d", dirfd);
    return n > 0 && (size_t)n < size ? buf : NULL;
}

static int owner_parse(const char *text, uid_t *uid, gid_t *gid) {
    char *end;
    unsigned long u = strtoul(text, &end, 10);
    if (*end != ':') return 0;
    unsigned long g = strtoul(end + 1, &end, 10);
    if (*end != '\0' && *end != '\n') return 0;
    *uid = (uid_t)u;
    *gid = (gid_t)g;
    return 1;
}

static int owner_link_record(const struct stat *st, char *out, size_t size) {
    char dir[PATH_MAX];
    if (!owner_links_dir(dir, sizeof(dir))) return 0;
    return snprintf(out, size, "%s/%llx-%llx", dir, (unsigned long long)st->st_dev, (unsigned long long)st->st_ino) < (int)size;
}

static long owner_link_target(int dirfd, const char *path, char *out, size_t size) {
    long n = call_orig_syscall(SYS_readlinkat, (unsigned long)dirfd, (unsigned long)(path ? path : ""), (unsigned long)out, size - 1, 0, 0);
    if (n >= 0) out[n] = '\0';
    return n;
}

// The owner kept for the file `st` is (`path` relative to `dirfd`, or the file dirfd for NULL or ""): 1
// with it in uid and gid, 0 when none is kept
static int owner_recorded(const struct stat *st, int dirfd, const char *path, uid_t *uid, gid_t *gid) {
    if (!owner_records_kept() || (dirfd == -1 && !path)) return 0;
    int saved = errno, found = 0;
    char text[64 + PATH_MAX];
    if (S_ISLNK(st->st_mode)) {
        char record[PATH_MAX], target[PATH_MAX];
        int fd = -1;
        if (owner_link_record(st, record, sizeof(record)) && owner_link_target(dirfd, path, target, sizeof(target)) >= 0 &&
            (fd = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)record, O_RDONLY | O_CLOEXEC, 0, 0, 0)) >= 0) {
            long n = call_orig_syscall(SYS_read, (unsigned long)fd, (unsigned long)text, sizeof(text) - 1, 0, 0, 0);
            call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
            text[n > 0 ? n : 0] = '\0';
            char *line = strchr(text, '\n');
            if (line && strcmp(line + 1, target) == 0) {
                *line = '\0';
                found = owner_parse(text, uid, gid);
            } else if (n > 0) {
                call_orig_syscall(SYS_unlinkat, AT_FDCWD, (unsigned long)record, 0, 0, 0, 0);
            }
        }
    } else {
        char buf[PATH_MAX];
        const char *name = owner_path(dirfd, path, buf, sizeof(buf));
        long n = name ? call_orig_syscall(SYS_getxattr, (unsigned long)name, (unsigned long)k_owner_xattr, (unsigned long)text, 63, 0, 0) : -1;
        if (n > 0) {
            text[n] = '\0';
            found = owner_parse(text, uid, gid);
        }
    }
    errno = saved;
    return found;
}

// Keeps `uid`:`gid` as the owner of the file `st` is, or forgets the one kept when `keep` is 0
static int owner_record(const struct stat *st, int dirfd, const char *path, uid_t uid, gid_t gid, int keep) {
    char text[64 + PATH_MAX];
    int len = snprintf(text, 64, "%u:%u", (unsigned)uid, (unsigned)gid);
    if (S_ISLNK(st->st_mode)) {
        char record[PATH_MAX], temp[PATH_MAX], target[PATH_MAX];
        if (!owner_link_record(st, record, sizeof(record))) {
            errno = ENAMETOOLONG;
            return -1;
        }
        if (!keep) {
            if (call_orig_syscall(SYS_unlinkat, AT_FDCWD, (unsigned long)record, 0, 0, 0, 0) != 0 && errno != ENOENT) return -1;
            return 0;
        }
        if (owner_link_target(dirfd, path, target, sizeof(target)) < 0 || owner_records_start() != 0) return -1;
        len += snprintf(text + len, sizeof(text) - (size_t)len, "\n%s", target);
        snprintf(temp, sizeof(temp), "%s.tmp-%d", record, (int)syscall(SYS_gettid));
        int fd = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)temp, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600, 0, 0);
        if (fd < 0) return -1;
        int ok = call_orig_syscall(SYS_write, (unsigned long)fd, (unsigned long)text, (unsigned long)len, 0, 0, 0) == len;
        int err = errno;
        call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
        if (ok && call_orig_syscall(SYS_renameat, AT_FDCWD, (unsigned long)temp, AT_FDCWD, (unsigned long)record, 0, 0) == 0) return 0;
        err = ok ? errno : err;
        call_orig_syscall(SYS_unlinkat, AT_FDCWD, (unsigned long)temp, 0, 0, 0, 0);
        errno = err;
        return -1;
    }
    char buf[PATH_MAX];
    const char *name = owner_path(dirfd, path, buf, sizeof(buf));
    if (!name) {
        errno = EBADF;
        return -1;
    }
    if (!keep) {
        if (call_orig_syscall(SYS_removexattr, (unsigned long)name, (unsigned long)k_owner_xattr, 0, 0, 0, 0) != 0 && errno != ENODATA) return -1;
        return 0;
    }
    if (owner_records_start() != 0) return -1;
    if (call_orig_syscall(SYS_setxattr, (unsigned long)name, (unsigned long)k_owner_xattr, (unsigned long)text, (unsigned long)len, 0, 0) == 0)
        return 0;
    // storage that keeps no attributes keeps no owners either, as root finds on FAT
    if (errno == ENOTSUP) errno = EPERM;
    return -1;
}
