// Processes restored from a session snapshot keep their old pids, which the session preload translates
// (tools/linuxfs/preload/pidmap.c). /proc names processes by their real ones, so a program finding its peers
// there would not know them: Steam asks lsof which process connected to it and compares the answer with the
// helper it started. In a restored session /proc is shown in old ids: a path naming an old id reaches the
// process, and the ids in a process's stat and status files are given as old ones. Its listing is the
// preload's (dd_pid_dirent).

static int (*g_pid_translating)(void);
static int (*g_pid_virtual)(int);
static int (*g_pid_real)(int);
static int g_pid_looked;

static int proc_pids_on(void) {
    if (!__atomic_load_n(&g_pid_looked, __ATOMIC_ACQUIRE)) {
        g_pid_translating = (int (*)(void))dlsym(RTLD_DEFAULT, "dd_pid_translating");
        g_pid_virtual = (int (*)(int))dlsym(RTLD_DEFAULT, "dd_pid_virtual");
        g_pid_real = (int (*)(int))dlsym(RTLD_DEFAULT, "dd_pid_real");
        __atomic_store_n(&g_pid_looked, 1, __ATOMIC_RELEASE);
    }
    return g_pid_translating && g_pid_virtual && g_pid_real && g_pid_translating();
}

// "/proc/<id>[/task/<id>]..." with old ids made real; NULL when there is nothing to change.
static const char *proc_pid_path(const char *path, char *buf, size_t size) {
    if (!path || path[0] != '/' || strncmp(path, "/proc/", 6) != 0 || path[6] < '1' || path[6] > '9' || !proc_pids_on())
        return NULL;
    char *p;
    long pid = strtol(path + 6, &p, 10);
    if (*p != '/' && *p != '\0') return NULL;
    long real = g_pid_real((int)pid), tid = -1, real_tid = -1;
    const char *rest = p;
    if (strncmp(rest, "/task/", 6) == 0 && rest[6] >= '1' && rest[6] <= '9') {
        char *q;
        tid = strtol(rest + 6, &q, 10);
        if (*q == '/' || *q == '\0') {
            real_tid = g_pid_real((int)tid);
            rest = q;
        } else {
            tid = -1;
        }
    }
    if (real == pid && (tid < 0 || real_tid == tid)) return NULL;
    int n = tid < 0 ? snprintf(buf, size, "/proc/%ld%s", real, rest) : snprintf(buf, size, "/proc/%ld/task/%ld%s", real, real_tid, rest);
    return n > 0 && (size_t)n < size ? buf : NULL;
}

// Whether path is a process's (or thread's) stat or status file: 1 stat, 2 status.
static int proc_pid_file(const char *path) {
    if (!path || strncmp(path, "/proc/", 6) != 0) return 0;
    const char *p = path + 6;
    if (strncmp(p, "self/", 5) == 0) p += 5;
    else if (strncmp(p, "thread-self/", 12) == 0) p += 12;
    else {
        if (*p < '1' || *p > '9') return 0;
        while (*p >= '0' && *p <= '9') p++;
        if (*p++ != '/') return 0;
        if (strncmp(p, "task/", 5) == 0) {
            p += 5;
            if (*p < '1' || *p > '9') return 0;
            while (*p >= '0' && *p <= '9') p++;
            if (*p++ != '/') return 0;
        }
    }
    return !strcmp(p, "stat") ? 1 : !strcmp(p, "status") ? 2 : 0;
}

// Appends the decimal ids in [from, to) to out, each in old ids.
static size_t proc_pid_ids(char *out, size_t cap, size_t used, const char *from, const char *to) {
    while (from < to && used + 16 < cap) {
        if (*from < '0' || *from > '9') {
            out[used++] = *from++;
            continue;
        }
        char *end;
        long v = strtol(from, &end, 10);
        if (end > to) end = (char *)to;
        used += (size_t)snprintf(out + used, cap - used, "%ld", v > 0 ? (long)g_pid_virtual((int)v) : v);
        from = end;
    }
    return used;
}

// stat: the pid (field 1), parent, group, session and terminal group (4, 5, 6, 8); status: the id lines.
static size_t proc_pid_text(int kind, const char *in, size_t len, char *out, size_t cap) {
    size_t used = 0;
    if (kind == 1) {
        const char *open_paren = memchr(in, '(', len), *close_paren = NULL;
        for (const char *s = in + len; s > in; s--)
            if (s[-1] == ')') {
                close_paren = s - 1;
                break;
            }
        if (!open_paren || !close_paren || close_paren < open_paren) {
            memcpy(out, in, len < cap ? len : cap);
            return len < cap ? len : cap;
        }
        used = proc_pid_ids(out, cap, used, in, open_paren);
        size_t name = (size_t)(close_paren + 1 - open_paren);
        if (used + name >= cap) return 0;
        memcpy(out + used, open_paren, name);
        used += name;
        // " S ppid pgrp session tty tpgid ..." : fields 4, 5, 6 and 8 are ids
        const char *p = close_paren + 1, *end = in + len;
        for (int field = 2; p < end && used + 32 < cap;) {
            const char *next = p;
            while (next < end && *next == ' ') next++;
            const char *word_end = next;
            while (word_end < end && *word_end != ' ') word_end++;
            field++;
            memcpy(out + used, p, (size_t)(next - p));
            used += (size_t)(next - p);
            if (field == 4 || field == 5 || field == 6 || field == 8) used = proc_pid_ids(out, cap, used, next, word_end);
            else {
                if (used + (size_t)(word_end - next) >= cap) return 0;
                memcpy(out + used, next, (size_t)(word_end - next));
                used += (size_t)(word_end - next);
            }
            p = word_end;
            if (field == 8) {
                if (used + (size_t)(end - p) >= cap) return 0;
                memcpy(out + used, p, (size_t)(end - p));
                used += (size_t)(end - p);
                break;
            }
        }
        return used;
    }
    static const char *const k_ids[] = {"Tgid:", "Pid:", "PPid:", "TracerPid:", "NStgid:", "NSpid:", "NSpgid:", "NSsid:"};
    for (const char *line = in, *end = in + len; line < end && used + 64 < cap;) {
        const char *nl = memchr(line, '\n', (size_t)(end - line));
        const char *line_end = nl ? nl + 1 : end;
        int ids = 0;
        size_t key = 0;
        for (size_t i = 0; i < sizeof(k_ids) / sizeof(k_ids[0]) && !ids; i++) {
            key = strlen(k_ids[i]);
            ids = (size_t)(line_end - line) > key && memcmp(line, k_ids[i], key) == 0;
        }
        if (ids) {
            memcpy(out + used, line, key);
            used = proc_pid_ids(out, cap, used + key, line + key, line_end);
        } else {
            if (used + (size_t)(line_end - line) >= cap) return 0;
            memcpy(out + used, line, (size_t)(line_end - line));
            used += (size_t)(line_end - line);
        }
        line = line_end;
    }
    return used;
}

// A process's stat or status file in old ids, in a memory file; -2 when path is no such file, nothing
// is translated here, or it is opened for writing.
static int open_proc_pid_file(const char *path, int flags) {
    int kind = proc_pid_file(path);
    if (!kind || (flags & O_ACCMODE) != O_RDONLY || !proc_pids_on()) return -2;
    char real_path[64];
    const char *real = proc_pid_path(path, real_path, sizeof(real_path));
    int fd = (int)syscall(SYS_openat, AT_FDCWD, real ? real : path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    char in[8192], out[8448];
    size_t len = 0;
    for (;;) {
        ssize_t n = (ssize_t)syscall(SYS_read, fd, in + len, sizeof(in) - 1 - len);
        if (n <= 0) break;
        len += (size_t)n;
        if (len >= sizeof(in) - 1) break;
    }
    syscall(SYS_close, fd);
    size_t used = proc_pid_text(kind, in, len, out, sizeof(out));
    if (!used) return -2;
    int mfd = (int)syscall(SYS_memfd_create, kind == 1 ? "stat" : "status", (flags & O_CLOEXEC) ? MFD_CLOEXEC : 0);
    if (mfd < 0) return -2;
    for (size_t written = 0; written < used;) {
        ssize_t n = (ssize_t)syscall(SYS_write, mfd, out + written, used - written);
        if (n <= 0) break;
        written += (size_t)n;
    }
    syscall(SYS_lseek, mfd, 0, SEEK_SET);
    return mfd;
}
