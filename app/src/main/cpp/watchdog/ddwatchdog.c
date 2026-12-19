#define _GNU_SOURCE
#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#define DD_WATCHDOG_MAGIC 0x44445744u
#define DD_WATCHDOG_VERSION 1u
#define DD_WATCHDOG_MAX_WORKERS 128u
#define DD_WATCHDOG_MAX_EXTRA 64u
#define DD_WATCHDOG_TOTAL_SLOTS (DD_WATCHDOG_MAX_WORKERS + DD_WATCHDOG_MAX_EXTRA)
#define DD_WATCHDOG_MAX_ROUNDS 25
#define DD_WATCHDOG_ROUND_PAUSE_NS (50L * 1000L * 1000L)

struct dd_watchdog_slot {
    uint64_t start_ticks;
    int32_t pid;
    uint32_t seq;
};

struct dd_watchdog_table {
    uint32_t magic;
    uint32_t version;
    int32_t host_pid;
    uint32_t host_uid;
    uint64_t host_start;
    uint32_t slot_count;
    uint32_t reserved;
    struct dd_watchdog_slot slots[DD_WATCHDOG_TOTAL_SLOTS];
};

struct owner_entry {
    int32_t pid;
    uint64_t start_ticks;
    uint64_t reused_start;
    int is_host;
};

struct proc_entry {
    int32_t pid;
    int32_t ppid;
    uint64_t start_ticks;
    int32_t cgroup_owner;
    char state;
    uint8_t kill_mark;
    uint8_t seed_mark;
};

static int read_small(const char *path, char *buf, size_t cap) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    ssize_t n = read(fd, buf, cap - 1);
    close(fd);
    if (n <= 0) return -1;
    buf[n] = '\0';
    return (int)n;
}

static int parse_stat(const char *stat_buf, char *state_out, int32_t *ppid_out, uint64_t *start_out) {
    const char *rparen = strrchr(stat_buf, ')');
    if (!rparen || rparen[1] != ' ' || rparen[2] == '\0') return 0;
    *state_out = rparen[2];
    const char *p = rparen + 3;
    while (*p == ' ') p++;
    char *end = NULL;
    long ppid = strtol(p, &end, 10);
    if (!end || end == p) return 0;
    *ppid_out = (int32_t)ppid;

    // Field 4 (ppid) is token 1 after ") "; field 22 (starttime) is token 19.
    p = end;
    for (int field = 5; field <= 22; field++) {
        while (*p == ' ') p++;
        if (*p == '\0') return 0;
        if (field == 22) {
            errno = 0;
            unsigned long long ticks = strtoull(p, &end, 10);
            if (errno != 0 || end == p) return 0;
            *start_out = (uint64_t)ticks;
            return 1;
        }
        while (*p != '\0' && *p != ' ') p++;
    }
    return 0;
}

static int read_proc_stat(const char *proc_root, int32_t pid, char *state_out, int32_t *ppid_out, uint64_t *start_out) {
    char path[128];
    char buf[1024];
    int len = snprintf(path, sizeof(path), "%s/%d/stat", proc_root, pid);
    if (len <= 0 || (size_t)len >= sizeof(path)) return 0;
    if (read_small(path, buf, sizeof(buf)) <= 0) return 0;
    return parse_stat(buf, state_out, ppid_out, start_out);
}

// Android places each app process and its children under .../uid_<uid>/pid_<owner_pid>.
static int32_t parse_cgroup_owner(const char *cgroup_buf, uint32_t host_uid) {
    char needle[48];
    int nlen = snprintf(needle, sizeof(needle), "/uid_%u/pid_", host_uid);
    if (nlen <= 0 || (size_t)nlen >= sizeof(needle)) return 0;
    const char *p = cgroup_buf;
    while ((p = strstr(p, needle)) != NULL) {
        p += nlen;
        if (*p < '1' || *p > '9') continue;
        char *end = NULL;
        long pid = strtol(p, &end, 10);
        if (end && end > p && (*end == '\n' || *end == '/' || *end == '\0' || *end == '\r')) {
            if (pid > 1 && pid <= INT32_MAX) return (int32_t)pid;
        }
    }
    return 0;
}

static int32_t read_cgroup_owner(const char *proc_root, int32_t pid, uint32_t host_uid) {
    char path[128];
    char buf[1024];
    int len = snprintf(path, sizeof(path), "%s/%d/cgroup", proc_root, pid);
    if (len <= 0 || (size_t)len >= sizeof(path)) return 0;
    if (read_small(path, buf, sizeof(buf)) <= 0) return 0;
    return parse_cgroup_owner(buf, host_uid);
}

static int is_numeric_name(const char *name) {
    if (!name || name[0] < '1' || name[0] > '9') return 0;
    for (const char *p = name + 1; *p; p++) {
        if (*p < '0' || *p > '9') return 0;
    }
    return 1;
}

static int snapshot_procs(const char *proc_root, uint32_t host_uid, struct proc_entry **out, size_t *count_out) {
    DIR *dir = opendir(proc_root);
    if (!dir) return 0;
    size_t cap = 256;
    size_t count = 0;
    struct proc_entry *list = calloc(cap, sizeof(*list));
    if (!list) {
        closedir(dir);
        return 0;
    }
    struct dirent *de;
    while ((de = readdir(dir)) != NULL) {
        if (!is_numeric_name(de->d_name)) continue;
        long pid_l = strtol(de->d_name, NULL, 10);
        if (pid_l <= 1 || pid_l > INT32_MAX) continue;
        int32_t pid = (int32_t)pid_l;
        char state = 0;
        int32_t ppid = 0;
        uint64_t start_ticks = 0;
        if (!read_proc_stat(proc_root, pid, &state, &ppid, &start_ticks)) continue;
        if (count == cap) {
            size_t next_cap = cap * 2;
            struct proc_entry *grown = realloc(list, next_cap * sizeof(*list));
            if (!grown) break;
            list = grown;
            cap = next_cap;
        }
        struct proc_entry *e = &list[count++];
        e->pid = pid;
        e->ppid = ppid;
        e->start_ticks = start_ticks;
        e->cgroup_owner = read_cgroup_owner(proc_root, pid, host_uid);
        e->state = state;
        e->kill_mark = 0;
        e->seed_mark = 0;
    }
    closedir(dir);
    *out = list;
    *count_out = count;
    return 1;
}

static struct proc_entry *find_proc(struct proc_entry *procs, size_t nprocs, int32_t pid) {
    for (size_t i = 0; i < nprocs; i++) {
        if (procs[i].pid == pid) return &procs[i];
    }
    return NULL;
}

static size_t collect_owners(const struct dd_watchdog_table *table, int32_t self_pid, struct owner_entry *owners, size_t cap) {
    size_t n = 0;
    if (table->host_pid > 1 && table->host_pid != self_pid && n < cap) {
        owners[n].pid = table->host_pid;
        owners[n].start_ticks = table->host_start;
        owners[n].reused_start = 0;
        owners[n].is_host = 1;
        n++;
    }
    uint32_t slots = table->slot_count;
    if (slots > DD_WATCHDOG_TOTAL_SLOTS) slots = DD_WATCHDOG_TOTAL_SLOTS;
    for (uint32_t i = 0; i < slots && n < cap; i++) {
        int32_t pid = __atomic_load_n(&table->slots[i].pid, __ATOMIC_ACQUIRE);
        if (pid <= 1 || pid == self_pid) continue;
        uint64_t start_ticks = __atomic_load_n(&table->slots[i].start_ticks, __ATOMIC_RELAXED);
        int dup = 0;
        for (size_t j = 0; j < n; j++) {
            if (owners[j].pid == pid) {
                dup = 1;
                break;
            }
        }
        if (dup) continue;
        owners[n].pid = pid;
        owners[n].start_ticks = start_ticks;
        owners[n].reused_start = 0;
        owners[n].is_host = 0;
        n++;
    }
    return n;
}

static void sweep_all(const struct dd_watchdog_table *table, const char *proc_root, int dry_run_fd) {
    int32_t self_pid = (int32_t)getpid();
    struct owner_entry owners[DD_WATCHDOG_TOTAL_SLOTS + 1];
    size_t nowners = collect_owners(table, self_pid, owners, DD_WATCHDOG_TOTAL_SLOTS + 1);
    if (nowners == 0) return;

    uint32_t host_uid = table->host_uid;
    uint64_t host_start = table->host_start;
    int max_rounds = dry_run_fd >= 0 ? 1 : DD_WATCHDOG_MAX_ROUNDS;

    for (int round = 0; round < max_rounds; round++) {
        struct proc_entry *procs = NULL;
        size_t nprocs = 0;
        if (!snapshot_procs(proc_root, host_uid, &procs, &nprocs)) break;

        for (size_t k = 0; k < nowners; k++) {
            struct proc_entry *p = find_proc(procs, nprocs, owners[k].pid);
            if (!p) continue;
            if (owners[k].start_ticks > 0 && p->start_ticks == owners[k].start_ticks) {
                owners[k].reused_start = 0;
                p->seed_mark = 1;
                if (!owners[k].is_host && p->state != 'Z' && p->state != 'X') {
                    p->kill_mark = 1;
                }
            } else if (owners[k].reused_start == 0 || p->start_ticks < owners[k].reused_start) {
                // Keep the earliest replacement boundary across rounds even if the replacement exits.
                owners[k].reused_start = p->start_ticks;
            }
        }

        for (size_t i = 0; i < nprocs; i++) {
            struct proc_entry *p = &procs[i];
            if (p->pid == self_pid || p->cgroup_owner <= 1 || p->cgroup_owner == self_pid) continue;
            if (p->state == 'Z' || p->state == 'X') continue;
            for (size_t k = 0; k < nowners; k++) {
                if (p->cgroup_owner != owners[k].pid) continue;
                uint64_t min_start = owners[k].start_ticks > 0 ? owners[k].start_ticks : host_start;
                if (owners[k].reused_start == 0) {
                    if (min_start == 0 || p->start_ticks >= min_start) {
                        p->kill_mark = 1;
                        p->seed_mark = 1;
                    }
                } else {
                    // Only kill pre-reuse orphans in the cgroup; never touch the newer process or its children.
                    if (p->start_ticks >= min_start && p->start_ticks < owners[k].reused_start) {
                        p->kill_mark = 1;
                        p->seed_mark = 1;
                    }
                }
                break;
            }
        }

        int grew = 1;
        while (grew) {
            grew = 0;
            for (size_t i = 0; i < nprocs; i++) {
                struct proc_entry *p = &procs[i];
                if (p->pid == self_pid || p->seed_mark || p->ppid <= 1) continue;
                struct proc_entry *parent = find_proc(procs, nprocs, p->ppid);
                if (parent && parent->seed_mark && p->start_ticks >= parent->start_ticks) {
                    p->seed_mark = 1;
                    if (p->state != 'Z' && p->state != 'X') p->kill_mark = 1;
                    grew = 1;
                }
            }
        }

        int killed = 0;
        for (size_t i = 0; i < nprocs; i++) {
            struct proc_entry *p = &procs[i];
            if (!p->kill_mark || p->pid == self_pid) continue;
            if (dry_run_fd >= 0) {
                char line[32];
                int n = snprintf(line, sizeof(line), "%d\n", p->pid);
                if (n > 0) {
                    ssize_t written = write(dry_run_fd, line, (size_t)n);
                    (void)written;
                }
                killed++;
                continue;
            }
            char state_now = 0;
            int32_t ppid_now = 0;
            uint64_t start_now = 0;
            if (!read_proc_stat(proc_root, p->pid, &state_now, &ppid_now, &start_now)) continue;
            if (start_now != p->start_ticks || state_now == 'Z' || state_now == 'X') continue;
            if (kill(p->pid, SIGKILL) == 0) killed++;
        }

        free(procs);
        if (killed == 0) break;
        if (dry_run_fd < 0) {
            struct timespec ts = { 0, DD_WATCHDOG_ROUND_PAUSE_NS };
            nanosleep(&ts, NULL);
        }
    }
}

int main(int argc, char **argv) {
    const char *table_path = NULL;
    const char *proc_root = "/proc";
    int dry_run = 0;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--table") == 0 && i + 1 < argc) {
            table_path = argv[++i];
        } else if (strcmp(argv[i], "--proc") == 0 && i + 1 < argc) {
            proc_root = argv[++i];
        } else if (strcmp(argv[i], "--dry-run") == 0) {
            dry_run = 1;
        }
    }
    if (!table_path || table_path[0] == '\0') return 2;

    // Leave zygote's process group so a system_server/zygote restart does not kill the watchdog
    // before it can sweep surviving guest workers and their children.
    (void)setsid();

    sigset_t empty;
    sigemptyset(&empty);
    (void)sigprocmask(SIG_SETMASK, &empty, NULL);
    (void)signal(SIGPIPE, SIG_IGN);
    (void)signal(SIGHUP, SIG_IGN);

    int tfd = open(table_path, O_RDONLY | O_CLOEXEC);
    if (tfd < 0) return 3;
    struct stat st;
    if (fstat(tfd, &st) != 0 || (size_t)st.st_size < sizeof(struct dd_watchdog_table)) {
        close(tfd);
        return 4;
    }
    void *mapped = mmap(NULL, sizeof(struct dd_watchdog_table), PROT_READ, MAP_SHARED, tfd, 0);
    close(tfd);
    if (mapped == MAP_FAILED) return 5;

    const struct dd_watchdog_table *table = (const struct dd_watchdog_table *)mapped;
    if (table->magic != DD_WATCHDOG_MAGIC || table->version != DD_WATCHDOG_VERSION) {
        munmap(mapped, sizeof(struct dd_watchdog_table));
        return 6;
    }

    for (;;) {
        struct pollfd pfd = { .fd = STDIN_FILENO, .events = POLLIN };
        int r = poll(&pfd, 1, -1);
        if (r < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pfd.revents & POLLIN) {
            char cmd = 0;
            ssize_t n = read(STDIN_FILENO, &cmd, 1);
            if (n > 0) {
                if (cmd == 'Q') {
                    munmap(mapped, sizeof(struct dd_watchdog_table));
                    return 0;
                }
                continue;
            }
            if (n < 0 && errno == EINTR) continue;
            break;
        }
        if (pfd.revents & (POLLHUP | POLLERR | POLLNVAL)) {
            char cmd = 0;
            ssize_t n = read(STDIN_FILENO, &cmd, 1);
            if (n > 0 && cmd == 'Q') {
                munmap(mapped, sizeof(struct dd_watchdog_table));
                return 0;
            }
            break;
        }
    }

    sweep_all(table, proc_root, dry_run ? STDOUT_FILENO : -1);
    munmap(mapped, sizeof(struct dd_watchdog_table));
    return 0;
}
