#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fts.h>
#include <jni.h>
#include <limits.h>
#include <pthread.h>
#include <linux/futex.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <stdio.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_input_FakeInputWriter_nativeStoreFence(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    atomic_thread_fence(memory_order_release);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_input_FakeInputWriter_nativeWake(JNIEnv *env, jclass clazz, jobject buffer, jint offset) {
    (void)clazz;
    uint8_t *base = (*env)->GetDirectBufferAddress(env, buffer);
    if (base) syscall(SYS_futex, base + offset, FUTEX_WAKE, INT_MAX, NULL, NULL, 0);
}

// A read lease on fd: refused (EAGAIN) while anyone has the file open for writing; who opens it so then waits
JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_NativeFiles_take(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    // sent when the lease is broken: SIGIO, its default, would end the app
    if (fcntl(fd, F_SETSIG, SIGURG) != 0) return errno;
    return fcntl(fd, F_SETLEASE, F_RDLCK) == 0 ? 0 : errno;
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_session_NativeFiles_kept(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    return fcntl(fd, F_GETLEASE) == F_RDLCK;
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_session_NativeFiles_release(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    fcntl(fd, F_SETLEASE, F_UNLCK);
}

// Older Androids end a process that makes a system call they do not let apps make: a child finds out.
static pthread_once_t renameat2_once = PTHREAD_ONCE_INIT;
static int renameat2_allowed;

static void ask_renameat2(void) {
    pid_t child = fork();
    if (child == 0) {
        signal(SIGSYS, SIG_DFL);
        long r = syscall(__NR_renameat2, -1, "", -1, "", 0);
        _exit(r != 0 && errno == ENOSYS ? 1 : 0);
    }
    int status = 1;
    if (child > 0) while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
    renameat2_allowed = child > 0 && status == 0;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_NativeFiles_rename(JNIEnv *env, jclass clazz, jstring from, jstring to, jint flags) {
    (void)clazz;
    pthread_once(&renameat2_once, ask_renameat2);
    if (!renameat2_allowed) return ENOSYS;
    const char *a = (*env)->GetStringUTFChars(env, from, NULL);
    const char *b = a ? (*env)->GetStringUTFChars(env, to, NULL) : NULL;
    int error = !b ? ENOMEM : syscall(__NR_renameat2, AT_FDCWD, a, AT_FDCWD, b, flags) == 0 ? 0 : errno;
    if (b) (*env)->ReleaseStringUTFChars(env, to, b);
    if (a) (*env)->ReleaseStringUTFChars(env, from, a);
    return error;
}

// The modification and change times of fd's file: seconds and nanoseconds of each. StructStat has them from Android 8.1.
JNIEXPORT jlongArray JNICALL
Java_com_droiddeck_launcher_session_NativeFiles_times(JNIEnv *env, jclass clazz, jint fd) {
    (void)clazz;
    struct stat st;
    if (fstat(fd, &st) != 0) return NULL;
    jlong times[4] = { st.st_mtim.tv_sec, st.st_mtim.tv_nsec, st.st_ctim.tv_sec, st.st_ctim.tv_nsec };
    jlongArray out = (*env)->NewLongArray(env, 4);
    if (out) (*env)->SetLongArrayRegion(env, out, 0, 4, times);
    return out;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_NativeFiles_copyTimes(JNIEnv *env, jclass clazz, jint from, jint to) {
    (void)env;
    (void)clazz;
    struct stat st;
    if (fstat(from, &st) != 0) return errno;
    struct timespec times[2] = { st.st_atim, st.st_mtim };
    return futimens(to, times) == 0 ? 0 : errno;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_ThreadSignals_tgkill(JNIEnv *env, jclass clazz, jint tgid, jint tid, jint signal) {
    (void)env;
    (void)clazz;
    return syscall(SYS_tgkill, tgid, tid, signal) == 0 ? 0 : errno;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_ThreadSignals_ignoreSignal(JNIEnv *env, jclass clazz, jint sig) {
    (void)env;
    (void)clazz;
    if (sig <= 0 || sig > 64 || sig == SIGKILL || sig == SIGSTOP) return EINVAL;
#if defined(__aarch64__) || defined(__x86_64__)
    // Bypass Bionic's sigaction wrapper (which rejects reserved Android RT signals like 36)
    // so the kernel disposition is SIG_IGN across the immediately following execve.
    struct {
        void (*handler)(int);
        unsigned long flags;
        void (*restorer)(void);
        uint64_t mask;
    } ksa = { SIG_IGN, 0, NULL, 0 };
    return syscall(SYS_rt_sigaction, sig, &ksa, NULL, sizeof(ksa.mask)) == 0 ? 0 : errno;
#else
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = SIG_IGN;
    return sigaction(sig, &sa, NULL) == 0 ? 0 : errno;
#endif
}

#define MAX_AFFINITY_BYTES 128

JNIEXPORT jbyteArray JNICALL
Java_com_droiddeck_launcher_session_ThreadSignals_getAffinity(JNIEnv *env, jclass clazz, jint pid) {
    (void)clazz;
    if (pid < 0) return NULL;
    unsigned long mask[MAX_AFFINITY_BYTES / sizeof(unsigned long)];
    memset(mask, 0, sizeof(mask));
    long n = syscall(SYS_sched_getaffinity, (pid_t)pid, sizeof(mask), mask);
    if (n <= 0 || (size_t)n > sizeof(mask) || ((size_t)n % sizeof(unsigned long)) != 0) return NULL;
    const unsigned char *bytes = (const unsigned char *)mask;
    int any = 0;
    for (long i = 0; i < n; i++) {
        if (bytes[i] != 0) {
            any = 1;
            break;
        }
    }
    if (!any) return NULL;
    jbyteArray out = (*env)->NewByteArray(env, (jsize)n);
    if (!out) return NULL;
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)n, (const jbyte *)bytes);
    if ((*env)->ExceptionCheck(env)) return NULL;
    return out;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_ThreadSignals_setAffinity(JNIEnv *env, jclass clazz, jbyteArray affinity) {
    (void)clazz;
    if (!affinity) return EINVAL;
    jsize len = (*env)->GetArrayLength(env, affinity);
    if (len <= 0 || (size_t)len > MAX_AFFINITY_BYTES || ((size_t)len % sizeof(unsigned long)) != 0) return EINVAL;
    unsigned long mask[MAX_AFFINITY_BYTES / sizeof(unsigned long)];
    memset(mask, 0, sizeof(mask));
    (*env)->GetByteArrayRegion(env, affinity, 0, len, (jbyte *)mask);
    if ((*env)->ExceptionCheck(env)) return EINVAL;
    const unsigned char *bytes = (const unsigned char *)mask;
    int any = 0;
    for (jsize i = 0; i < len; i++) {
        if (bytes[i] != 0) {
            any = 1;
            break;
        }
    }
    if (!any) return EINVAL;
    return syscall(SYS_sched_setaffinity, (pid_t)0, (size_t)len, mask) == 0 ? 0 : errno;
}

static int copy_path(JNIEnv *env, jbyteArray bytes, char *path) {
    jsize size = (*env)->GetArrayLength(env, bytes);
    if (size <= 0 || size >= PATH_MAX) return 0;
    (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)path);
    path[size] = 0;
    return !(*env)->ExceptionCheck(env);
}

// Keep these values in sync with PageCacheNative.
enum { SCAN_FALLBACK = 0, SCAN_COMPLETE = 1, SCAN_PARTIAL = 2 };

struct scan {
    JNIEnv *env;
    jobject results, active;
    jmethodID add, check;
    jlong minimum;
    unsigned visited;
};

static int running(struct scan *s) {
    if (s->visited++ % 1024) return 1;
    JNIEnv *env = s->env;
    jboolean live = (*env)->CallBooleanMethod(env, s->active, s->check);
    return !(*env)->ExceptionCheck(env) && live;
}

// Linux filenames need not be UTF-8. Only matching paths cross JNI, as raw bytes.
static int append_path(struct scan *s, const char *path, size_t len) {
    JNIEnv *env = s->env;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)len);
    if (!bytes) return 0;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)len, (const jbyte *)path);
    if (!(*env)->ExceptionCheck(env)) (*env)->CallBooleanMethod(env, s->results, s->add, bytes);
    (*env)->DeleteLocalRef(env, bytes);
    return !(*env)->ExceptionCheck(env);
}

enum { WATCH_FD, WATCH_ROOT, WATCH_APPS, WATCH_LEN };
#define WATCH_EVENTS (IN_ONLYDIR | IN_CREATE | IN_DELETE | IN_MOVED_FROM | IN_MOVED_TO | \
                      IN_MOVE_SELF | IN_DELETE_SELF | IN_MODIFY | IN_ATTRIB | IN_CLOSE_WRITE)

struct watches {
    jint state[WATCH_LEN];
    unsigned remaining;
};

static void discard(struct watches *w) {
    if (w->state[WATCH_FD] >= 0) close(w->state[WATCH_FD]);
    w->state[WATCH_FD] = -1;
}

static void subscribe(struct watches *w, int dir, int slot) {
    if (w->state[WATCH_FD] < 0) return;
    char name[64];
    snprintf(name, sizeof name, "/proc/self/fd/%d", dir);
    int wd = w->remaining ? inotify_add_watch(w->state[WATCH_FD], name, WATCH_EVENTS) : -1;
    if (wd < 0) {
        discard(w);
        return;
    }
    --w->remaining;
    if (slot != 0) w->state[slot] = wd;
}

static unsigned watch_budget(void) {
    // Wine and Steam share the same per-UID quota.
    FILE *file = fopen("/proc/sys/fs/inotify/max_user_watches", "re");
    // Without the UID quota, avoid consuming watches reserved for Steam and Wine.
    if (!file) return 0;
    unsigned limit;
    int ok = fscanf(file, "%u", &limit);
    fclose(file);
    return ok == 1 ? (limit / 8 < 4096 ? limit / 8 : 4096) : 0;
}

static int unchanged(int fd, int root, int apps, const char *path, jlong minimum) {
    if (inotify_add_watch(fd, path, WATCH_EVENTS) != root) return 0;
    union { struct inotify_event event; char bytes[8192]; } buf;
    ssize_t n = read(fd, buf.bytes, sizeof buf.bytes);
    if (n < 0) return errno == EAGAIN;
    for (ssize_t i = 0; i < n; ) {
        const struct inotify_event *e = (const void *)(buf.bytes + i);
        i += sizeof *e + e->len;
        // Steam rewrites small manifests even during play. Only recheck these entries
        // when no direct child of steamapps qualified in the original walk.
        if (apps <= 0 || e->wd != apps || !e->len || (e->mask & IN_ISDIR)) return 0;
        char file[PATH_MAX];
        int len = snprintf(file, sizeof file, "%s/steamapps/%s", path, e->name);
        if (len < 0 || (size_t)len >= sizeof file) return 0;
        struct stat st;
        if (lstat(file, &st) == 0) {
            // In-place writes through the backing volume can leave FUSE reporting the old size.
            if (e->mask != IN_MOVED_TO) return 0;
            if (!S_ISREG(st.st_mode) || st.st_size >= minimum || st.st_nlink != 1) return 0;
        } else if (errno != ENOENT) return 0;
    }
    // Another batch, overflow, lost watches and read errors all require a walk.
    return read(fd, buf.bytes, sizeof buf.bytes) < 0 && errno == EAGAIN;
}

JNIEXPORT jboolean JNICALL
Java_com_droiddeck_launcher_session_PageCacheNative_unchanged(JNIEnv *env, jclass clazz, jintArray watch,
                                                             jbyteArray root, jlong minimum) {
    (void)clazz;
    char path[PATH_MAX];
    jint state[WATCH_LEN];
    if ((*env)->GetArrayLength(env, watch) != WATCH_LEN || !copy_path(env, root, path)) return JNI_FALSE;
    (*env)->GetIntArrayRegion(env, watch, 0, WATCH_LEN, state);
    return !(*env)->ExceptionCheck(env) && state[WATCH_FD] >= 0 &&
           unchanged(state[WATCH_FD], state[WATCH_ROOT], state[WATCH_APPS], path, minimum);
}

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_session_PageCacheNative_closeWatch(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) close(fd);
}

// Resolve each directory once. Bound open descriptors even for a deep tree or a bind-mount loop.
static jint scan_relative(struct scan *s, char *path, struct watches *w) {
    enum { MAX_DIRS = 32 };
    struct { DIR *dir; size_t len; int apps; } stack[MAX_DIRS];
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return SCAN_FALLBACK;
    stack[0].dir = fdopendir(fd);
    if (!stack[0].dir) {
        close(fd);
        return SCAN_FALLBACK;
    }
    subscribe(w, fd, WATCH_ROOT);
    stack[0].apps = 0;
    stack[0].len = strlen(path);
    unsigned depth = 1;
    jint status = SCAN_COMPLETE;
    while (depth) {
        DIR *dir = stack[depth - 1].dir;
        size_t len = stack[depth - 1].len;
        if (!running(s)) {
            status = SCAN_PARTIAL;
            break;
        }
        errno = 0;
        struct dirent *entry = readdir(dir);
        if (!entry) {
            if (errno) status = SCAN_PARTIAL;
            closedir(dir);
            --depth;
            continue;
        }
        const char *name = entry->d_name;
        if (name[0] == '.' && (!name[1] || (name[1] == '.' && !name[2]))) continue;
        size_t n = strlen(name);
        int slash = len && path[len - 1] != '/';
        if (len + slash + n >= PATH_MAX) {
            status = SCAN_PARTIAL;
            continue;
        }
        int subdir = entry->d_type == DT_DIR;
        if (!subdir) {
            if (entry->d_type != DT_REG && entry->d_type != DT_UNKNOWN) continue;
            struct stat st;
            if (fstatat(dirfd(dir), name, &st, AT_SYMLINK_NOFOLLOW) < 0) {
                status = SCAN_PARTIAL;
                continue;
            }
            if (S_ISREG(st.st_mode) && st.st_nlink > 1) discard(w);
            subdir = S_ISDIR(st.st_mode);
            if (!subdir && (!S_ISREG(st.st_mode) || st.st_size < s->minimum)) continue;
        }
        if (slash) path[len++] = '/';
        memcpy(path + len, name, n + 1);
        if (!subdir) {
            if (stack[depth - 1].apps) w->state[WATCH_APPS] = 0;
            if (!append_path(s, path, len + n)) {
                status = SCAN_PARTIAL;
                break;
            }
            continue;
        }
        if (depth == MAX_DIRS) {
            status = SCAN_FALLBACK;
            break;
        }
        fd = openat(dirfd(dir), name, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) {
            if (errno == EMFILE || errno == ENFILE) {
                status = SCAN_FALLBACK;
                break;
            }
            status = SCAN_PARTIAL;
            continue;
        }
        stack[depth].dir = fdopendir(fd);
        if (!stack[depth].dir) {
            close(fd);
            status = SCAN_FALLBACK;
            break;
        }
        stack[depth].apps = depth == 1 && !strcmp(name, "steamapps");
        subscribe(w, fd, stack[depth].apps ? WATCH_APPS : 0);
        stack[depth++].len = len + n;
    }
    while (depth) closedir(stack[--depth].dir);
    path[stack[0].len] = 0;
    return status;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_PageCacheNative_collect(JNIEnv *env, jclass clazz, jbyteArray root,
                                                           jlong minimum, jobject results, jobject active, jintArray watch) {
    (void)clazz;
    char path[PATH_MAX];
    if (!copy_path(env, root, path)) return SCAN_FALLBACK;
    jclass list = (*env)->GetObjectClass(env, results);
    if (!list) return SCAN_FALLBACK;
    jmethodID add = (*env)->GetMethodID(env, list, "add", "(Ljava/lang/Object;)Z");
    if (!add) return SCAN_FALLBACK;
    jclass supplier = (*env)->GetObjectClass(env, active);
    if (!supplier) return SCAN_FALLBACK;
    jmethodID check = (*env)->GetMethodID(env, supplier, "getAsBoolean", "()Z");
    if (!check) return SCAN_FALLBACK;
    struct scan scan = {env, results, active, add, check, minimum, 0};
    jmethodID empty = (*env)->GetMethodID(env, list, "isEmpty", "()Z");
    if (!empty) return SCAN_FALLBACK;
    jboolean fresh = (*env)->CallBooleanMethod(env, results, empty);
    if ((*env)->ExceptionCheck(env)) return SCAN_PARTIAL;
    if (fresh) {
        struct watches w = {{-1, 0, 0}, 0};
        if (watch && (*env)->GetArrayLength(env, watch) == WATCH_LEN) {
            w.remaining = watch_budget();
            if (w.remaining) w.state[WATCH_FD] = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
        }
        jint result = scan_relative(&scan, path, &w);
        if (result == SCAN_COMPLETE && w.state[WATCH_FD] >= 0) {
            (*env)->SetIntArrayRegion(env, watch, 0, WATCH_LEN, w.state);
            if ((*env)->ExceptionCheck(env)) discard(&w);
        } else discard(&w);
        if (result != SCAN_FALLBACK) return result;
        // FTS_NOCHDIR can walk deep trees without keeping all ancestors open.
        jmethodID clear = (*env)->GetMethodID(env, list, "clear", "()V");
        if (!clear) return SCAN_FALLBACK;
        (*env)->CallVoidMethod(env, results, clear);
        if ((*env)->ExceptionCheck(env)) return SCAN_PARTIAL;
        scan.visited = 0;
    }
    char *paths[] = { path, NULL };
    FTS *tree = fts_open(paths, FTS_PHYSICAL | FTS_COMFOLLOW | FTS_NOCHDIR, NULL);
    if (!tree) return SCAN_FALLBACK;
    jint status = SCAN_COMPLETE;
    for (;;) {
        errno = 0;
        FTSENT *entry = fts_read(tree);
        if (!entry) {
            if (errno) status = SCAN_FALLBACK;
            break;
        }
        if (!running(&scan)) {
            status = SCAN_PARTIAL;
            break;
        }
        // fts_read can report an unreadable subtree and still reach normal EOF.
        if (entry->fts_info == FTS_DNR || entry->fts_info == FTS_ERR || entry->fts_info == FTS_NS ||
            entry->fts_info == FTS_DC || entry->fts_info == FTS_SLNONE || entry->fts_pathlen >= PATH_MAX) {
            status = SCAN_PARTIAL;
            continue;
        }
        if (entry->fts_info != FTS_F || entry->fts_statp->st_size < minimum) continue;
        if (!append_path(&scan, entry->fts_path, entry->fts_pathlen)) {
            status = SCAN_PARTIAL;
            break;
        }
    }
    fts_close(tree);
    return status;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_PageCacheNative_fadviseDontNeed(JNIEnv *env, jclass clazz, jbyteArray bytes, jlong minimum) {
    (void)clazz;
    char path[PATH_MAX];
    if (!copy_path(env, bytes, path)) return EINVAL;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return errno;
    struct stat st;
    int rc;
    if (fstat(fd, &st) != 0) rc = errno;
    else if (!S_ISREG(st.st_mode) || st.st_size < minimum) rc = ESTALE;
    else rc = posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    close(fd);
    return rc;
}
