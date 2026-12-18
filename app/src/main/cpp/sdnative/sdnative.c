#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fts.h>
#include <jni.h>
#include <limits.h>
#include <linux/futex.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/syscall.h>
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

// Resolve each directory once. Bound open descriptors even for a deep tree or a bind-mount loop.
static jint scan_relative(struct scan *s, char *path) {
    enum { MAX_DIRS = 32 };
    struct { DIR *dir; size_t len; } stack[MAX_DIRS];
    int fd = open(path, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return SCAN_FALLBACK;
    stack[0].dir = fdopendir(fd);
    if (!stack[0].dir) {
        close(fd);
        return SCAN_FALLBACK;
    }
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
            subdir = S_ISDIR(st.st_mode);
            if (!subdir && (!S_ISREG(st.st_mode) || st.st_size < s->minimum)) continue;
        }
        if (slash) path[len++] = '/';
        memcpy(path + len, name, n + 1);
        if (!subdir) {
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
        stack[depth++].len = len + n;
    }
    while (depth) closedir(stack[--depth].dir);
    path[stack[0].len] = 0;
    return status;
}

JNIEXPORT jint JNICALL
Java_com_droiddeck_launcher_session_PageCacheNative_collect(JNIEnv *env, jclass clazz, jbyteArray root,
                                                           jlong minimum, jobject results, jobject active) {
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
        jint result = scan_relative(&scan, path);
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
Java_com_droiddeck_launcher_session_PageCacheNative_fadviseDontNeed(JNIEnv *env, jclass clazz, jbyteArray bytes) {
    (void)clazz;
    char path[PATH_MAX];
    if (!copy_path(env, bytes, path)) return EINVAL;
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK);
    if (fd < 0) return errno;
    int rc = posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
    close(fd);
    return rc;
}
