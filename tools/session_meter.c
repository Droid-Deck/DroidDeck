// Host-driven Android lab probe. This file is not linked into the launcher.
#include <dirent.h>
#include <errno.h>
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#ifdef __ANDROID__
#include <android/binder_ibinder.h>
#include <dlfcn.h>
#endif

static int64_t now(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts)) exit(2);
    return (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
}

static void wait_until(int64_t at) {
    struct timespec ts = {at / 1000000000, at % 1000000000};
    int rc;
    do { rc = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL); } while (rc == EINTR);
    if (rc) exit(4);
}

static int line(const char *path, char *out, size_t size) {
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    int ok = fgets(out, size, f) != NULL;
    fclose(f);
    return ok;
}

static long reading(const char *path) {
    char buf[64], *end;
    if (!line(path, buf, sizeof(buf))) return -1;
    errno = 0;
    long v = strtol(buf, &end, 10);
    return errno || end == buf || (*end && *end != '\n') ? -1 : v;
}

static uint64_t birth(int pid, int tid) {
    char path[96], buf[2048];
    snprintf(path, sizeof(path), "/proc/%d/task/%d/stat", pid, tid);
    if (!line(path, buf, sizeof(buf))) return 0;
    char *field = strrchr(buf, ')');
    if (!field) return 0;
    // comm (field 2) can itself contain spaces and parentheses.
    for (int i = 3; i <= 22; i++) {
        field = strchr(field, ' ');
        if (!field) return 0;
        ++field;
    }
    return strtoull(field, NULL, 10);
}

static int service(int pid) {
    char path[64], name[128];
    snprintf(path, sizeof(path), "/proc/%d/cmdline", pid);
    if (!line(path, name, sizeof(name))) return 0;
    const char *base = strrchr(name, '/');
    base = base ? base + 1 : name;
    return !strcmp(base, "surfaceflinger") || !strcmp(base, "system_server") ||
           !strcmp(base, "audioserver") || !strcmp(base, "com.android.providers.media.module");
}

static void snapshot(uid_t uid, int mark) {
    DIR *procs = opendir("/proc");
    if (!procs) exit(3);
    struct dirent *p, *t;
    while ((p = readdir(procs))) {
        int pid = atoi(p->d_name);
        if (pid < 1) continue;
        char path[96], buf[128];
        struct stat st;
        snprintf(path, sizeof(path), "/proc/%d/task", pid);
        if (stat(path, &st) || (st.st_uid != uid && !service(pid))) continue;
        DIR *tasks = opendir(path);
        if (!tasks) continue;
        while ((t = readdir(tasks))) {
            int tid = atoi(t->d_name);
            if (tid < 1) continue;
            uint64_t start = birth(pid, tid), cpu, runs;
            snprintf(path, sizeof(path), "/proc/%d/task/%d/schedstat", pid, tid);
            if (!start || !line(path, buf, sizeof(buf))) continue;
            int64_t stamp = now();
            if (sscanf(buf, "%" SCNu64 " %*s %" SCNu64, &cpu, &runs) != 2) continue;
            snprintf(path, sizeof(path), "/proc/%d/task/%d/comm", pid, tid);
            if (!line(path, buf, sizeof(buf)) || birth(pid, tid) != start) continue;
            buf[strcspn(buf, "\r\n")] = 0;
            printf("T %d %u %d %d %" PRIu64 " %" PRId64 " %" PRIu64 " %" PRIu64 " %s\n",
                   mark, (unsigned)st.st_uid, pid, tid, start, stamp, cpu, runs, *buf ? buf : "?");
        }
        closedir(tasks);
    }
    closedir(procs);
}

#ifdef __ANDROID__
// A single SurfaceFlinger connection avoids launching dumpsys for every layer and sample.
static int layers(int seconds, int count, char **names) {
    if (seconds < 0 || seconds > 121 || count < 1 || count > 5) return 1;
    alarm(seconds + 5);
    void *lib = dlopen("libbinder_ndk.so", RTLD_NOW | RTLD_LOCAL);
    if (!lib) return 2;
    AIBinder *(*check)(const char *) = dlsym(lib, "AServiceManager_checkService");
    __typeof__(&AIBinder_dump) dump = dlsym(lib, "AIBinder_dump");
    __typeof__(&AIBinder_decStrong) release = dlsym(lib, "AIBinder_decStrong");
    if (!check || !dump || !release) return 2;
    AIBinder *sf = check("SurfaceFlinger");
    if (!sf) return 2;
    int64_t start = now();
    for (int i = 0; i <= seconds * 2; ++i) {
        wait_until(start + (int64_t)i * 500000000);
        for (int j = 0; j < count; ++j) {
            const char *args[] = {"--latency", names[j]};
            if (dprintf(STDOUT_FILENO, "L %d\n", j) < 0) return 5;
            off_t before = lseek(STDOUT_FILENO, 0, SEEK_CUR);
            if (before < 0 || dump(sf, STDOUT_FILENO, args, 2) != STATUS_OK ||
                lseek(STDOUT_FILENO, 0, SEEK_CUR) <= before) return 5;
        }
    }
    release(sf);
    return 0;
}
#endif

int main(int argc, char **argv) {
#ifdef __ANDROID__
    if (argc >= 4 && !strcmp(argv[1], "--layers")) return layers(atoi(argv[2]), argc - 3, argv + 3);
#endif
    if (argc != 3) return 1;
    int uid = atoi(argv[1]), seconds = atoi(argv[2]);
    if (uid < 10000 || seconds < 8 || seconds > 120) return 1;
    snapshot(uid, 0);
    int64_t start = now();
    for (int i = 0; i <= seconds * 16; ++i) {
        // The shell unlinks this private output on failure. No signal to a reusable PID is needed.
        if (i % 4 == 0) {
            struct stat out;
            if (fstat(STDOUT_FILENO, &out) || (S_ISREG(out.st_mode) && !out.st_nlink)) return 6;
        }
        wait_until(start + (int64_t)i * 62500000);
        int64_t before = now();
        long uv = reading("/sys/class/power_supply/usb/voltage_now");
        long ua = reading("/sys/class/power_supply/usb/current_now");
        long battery = reading("/sys/class/power_supply/battery/current_now");
        printf("W %" PRId64 " %ld %ld %ld\n", (before + now()) / 2, uv, ua, battery);
    }
    snapshot(uid, 1);
    return fflush(stdout) ? 5 : 0;
}
