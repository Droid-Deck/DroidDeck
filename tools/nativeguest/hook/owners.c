// Owners set as root that no app can give a file (chown to another user needs CAP_CHOWN): kept beside
// the file and shown by the stat() family to root, as fakeroot keeps them (in app user mode the kernel's
// owners are shown, as they are its to change). A file or folder keeps its owner in the attribute
// below, which goes wherever the file goes. The rest are records, files of the rootfs's own named for a
// device and inode:
//  - a symlink cannot have the attribute: its record holds its target too, by which one left behind by a
//    link removed without the hook is told from the link that took its inode;
//  - the attribute is the file's data to the kernel, which a file without its owner's read right does not
//    show: its record holds its size and modification time, which tell it from another;
//  - the copies of an emulated hard link (hardlinks.c) are one file: the group's record is theirs.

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

// hardlinks.c
static int app_user_mode(void);
static int hl_group_of(const struct stat *st, uint64_t *dev, uint64_t *ino);
static uid_t g_app_uid;
static void load_app_ids(void);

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

// The record named for `kind` ("" a symlink, "f" an unreadable file, "g" a link group) and dev:ino
static int owner_record_path(const char *kind, uint64_t dev, uint64_t ino, char *out, size_t size) {
    char dir[PATH_MAX];
    if (!owner_links_dir(dir, sizeof(dir))) return 0;
    return snprintf(out, size, "%s/%s%llx-%llx", dir, kind, (unsigned long long)dev, (unsigned long long)ino) < (int)size;
}

// The record's owner, when its second line is `check`; one that holds another is left behind and goes
static int owner_record_read(const char *record, const char *check, uid_t *uid, gid_t *gid) {
    char text[64 + PATH_MAX];
    int fd = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)record, O_RDONLY | O_CLOEXEC, 0, 0, 0);
    if (fd < 0) return 0;
    long n = call_orig_syscall(SYS_read, (unsigned long)fd, (unsigned long)text, sizeof(text) - 1, 0, 0, 0);
    call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
    text[n > 0 ? n : 0] = '\0';
    char *line = strchr(text, '\n');
    if (line && strcmp(line + 1, check) == 0) {
        *line = '\0';
        return owner_parse(text, uid, gid);
    }
    if (n > 0) call_orig_syscall(SYS_unlinkat, AT_FDCWD, (unsigned long)record, 0, 0, 0, 0);
    return 0;
}

static int owner_record_write(const char *record, uid_t uid, gid_t gid, const char *check) {
    char text[64 + PATH_MAX], temp[PATH_MAX];
    int len = snprintf(text, sizeof(text), "%u:%u\n%s", (unsigned)uid, (unsigned)gid, check);
    if (len >= (int)sizeof(text) || owner_records_start() != 0) {
        if (len >= (int)sizeof(text)) errno = ENAMETOOLONG;
        return -1;
    }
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

static int owner_record_drop(const char *record) {
    if (call_orig_syscall(SYS_unlinkat, AT_FDCWD, (unsigned long)record, 0, 0, 0, 0) != 0 && errno != ENOENT) return -1;
    return 0;
}

// What tells a file without its owner's read right from another that took its inode
static void owner_file_check(const struct stat *st, char *out, size_t size) {
    snprintf(out, size, "%lld %lld.%09ld", (long long)st->st_size, (long long)st->st_mtim.tv_sec, (long)st->st_mtim.tv_nsec);
}

static long owner_link_target(int dirfd, const char *path, char *out, size_t size) {
    long n = call_orig_syscall(SYS_readlinkat, (unsigned long)dirfd, (unsigned long)(path ? path : ""), (unsigned long)out, size - 1, 0, 0);
    if (n >= 0) out[n] = '\0';
    return n;
}

// The owner kept for the file `st` is (`path` relative to `dirfd`, or the file dirfd for NULL or ""), as
// the kernel describes it (before hardlinks.c makes copies one): 1 with it in uid and gid, 0 when none is
// kept or the process is not root
static int owner_recorded(const struct stat *st, int dirfd, const char *path, uid_t *uid, gid_t *gid) {
    if (!owner_records_kept() || (dirfd == -1 && !path) || app_user_mode()) return 0;
    int saved = errno, found = 0;
    char record[PATH_MAX];
    if (S_ISLNK(st->st_mode)) {
        char target[PATH_MAX];
        found = owner_record_path("", st->st_dev, st->st_ino, record, sizeof(record)) &&
                owner_link_target(dirfd, path, target, sizeof(target)) >= 0 && owner_record_read(record, target, uid, gid);
        errno = saved;
        return found;
    }
    uint64_t gdev, gino;
    if (hl_group_of(st, &gdev, &gino) && owner_record_path("g", gdev, gino, record, sizeof(record)) &&
        owner_record_read(record, "", uid, gid)) {
        errno = saved;
        return 1;
    }
    char buf[PATH_MAX], text[64];
    const char *name = owner_path(dirfd, path, buf, sizeof(buf));
    long n = name ? call_orig_syscall(SYS_getxattr, (unsigned long)name, (unsigned long)k_owner_xattr, (unsigned long)text, 63, 0, 0) : -1;
    if (n > 0) {
        text[n] = '\0';
        found = owner_parse(text, uid, gid);
    } else if (n < 0 && errno == EACCES) {
        char check[64];
        owner_file_check(st, check, sizeof(check));
        found = owner_record_path("f", st->st_dev, st->st_ino, record, sizeof(record)) && owner_record_read(record, check, uid, gid);
    }
    errno = saved;
    return found;
}

// setxattr() or removexattr() of the owner on the file `name`; one the kernel refuses for want of the
// owner's write right (a read-only file or folder) is made with that right lent for the call, through a
// descriptor of the file, so that its mode goes back on it and not on another that took its name
static int owner_xattr_change(const char *name, const char *text, int len) {
    long r = text ? call_orig_syscall(SYS_setxattr, (unsigned long)name, (unsigned long)k_owner_xattr, (unsigned long)text, (unsigned long)len, 0, 0)
                  : call_orig_syscall(SYS_removexattr, (unsigned long)name, (unsigned long)k_owner_xattr, 0, 0, 0, 0);
    if (r == 0 || errno != EACCES) return (int)r;
    int fd = (int)call_orig_syscall(SYS_openat, AT_FDCWD, (unsigned long)name, O_PATH | O_CLOEXEC, 0, 0, 0);
    if (fd < 0) {
        errno = EACCES;
        return -1;
    }
    char link[64];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    struct stat st;
    if (__atomic_load_n(&g_app_uid, __ATOMIC_RELAXED) == (uid_t)-1) load_app_ids();
    r = -1;
    int err = EACCES;
    if (call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)&st, 0, 0, 0, 0) == 0 && st.st_uid == __atomic_load_n(&g_app_uid, __ATOMIC_RELAXED) &&
        (S_ISREG(st.st_mode) || S_ISDIR(st.st_mode))) {
        mode_t mode = st.st_mode & 07777, lent = mode | (S_ISDIR(st.st_mode) ? 0700 : 0600);
        if (call_orig_syscall(SYS_fchmodat, AT_FDCWD, (unsigned long)link, lent, 0, 0, 0) == 0) {
            r = text ? call_orig_syscall(SYS_setxattr, (unsigned long)link, (unsigned long)k_owner_xattr, (unsigned long)text, (unsigned long)len, 0, 0)
                     : call_orig_syscall(SYS_removexattr, (unsigned long)link, (unsigned long)k_owner_xattr, 0, 0, 0, 0);
            err = errno;
            struct stat now;
            if (call_orig_syscall(SYS_fstat, (unsigned long)fd, (unsigned long)&now, 0, 0, 0, 0) == 0 && (now.st_mode & 07777) == lent)
                call_orig_syscall(SYS_fchmodat, AT_FDCWD, (unsigned long)link, mode, 0, 0, 0);
        }
    }
    call_orig_syscall(SYS_close, (unsigned long)fd, 0, 0, 0, 0, 0);
    errno = err;
    return (int)r;
}

// Keeps `uid`:`gid` as the owner of the file `st` is (as the kernel describes it), or forgets the one kept
// when `keep` is 0
static int owner_record(const struct stat *st, int dirfd, const char *path, uid_t uid, gid_t gid, int keep) {
    char record[PATH_MAX];
    if (S_ISLNK(st->st_mode)) {
        char target[PATH_MAX];
        if (!owner_record_path("", st->st_dev, st->st_ino, record, sizeof(record))) {
            errno = ENAMETOOLONG;
            return -1;
        }
        if (!keep) return owner_record_drop(record);
        if (owner_link_target(dirfd, path, target, sizeof(target)) < 0) return -1;
        return owner_record_write(record, uid, gid, target);
    }
    char buf[PATH_MAX], text[64];
    const char *name = owner_path(dirfd, path, buf, sizeof(buf));
    if (!name) {
        errno = EBADF;
        return -1;
    }
    int len = snprintf(text, sizeof(text), "%u:%u", (unsigned)uid, (unsigned)gid);
    if (keep && owner_records_start() != 0) return -1;
    if (owner_xattr_change(name, keep ? text : NULL, len) != 0) {
        if (!keep && errno == ENODATA) {
            errno = 0;
        } else {
            // storage that keeps no attributes keeps no owners either, as root finds on FAT
            if (errno == ENOTSUP) errno = EPERM;
            return -1;
        }
    }
    // the records that stand in for the attribute (see above)
    char check[64];
    owner_file_check(st, check, sizeof(check));
    if (owner_record_path("f", st->st_dev, st->st_ino, record, sizeof(record)) &&
        (keep ? owner_record_write(record, uid, gid, check) : owner_record_drop(record)) != 0)
        return -1;
    uint64_t gdev, gino;
    if (hl_group_of(st, &gdev, &gino) && owner_record_path("g", gdev, gino, record, sizeof(record)) &&
        (keep ? owner_record_write(record, uid, gid, "") : owner_record_drop(record)) != 0)
        return -1;
    return 0;
}
