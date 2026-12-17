#include <errno.h>
#include <fcntl.h>
#include <fts.h>
#include <jni.h>
#include <limits.h>
#include <linux/futex.h>
#include <stdatomic.h>
#include <stdint.h>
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

static int copy_path(JNIEnv *env, jbyteArray bytes, char *path) {
    jsize size = (*env)->GetArrayLength(env, bytes);
    if (size <= 0 || size >= PATH_MAX) return 0;
    (*env)->GetByteArrayRegion(env, bytes, 0, size, (jbyte *)path);
    path[size] = 0;
    return !(*env)->ExceptionCheck(env);
}

// Keep these values in sync with PageCacheNative.
enum { SCAN_FALLBACK = 0, SCAN_COMPLETE = 1, SCAN_PARTIAL = 2 };

// Linux filenames need not be UTF-8. Only matching paths cross JNI, as raw bytes.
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
    char *paths[] = { path, NULL };
    FTS *tree = fts_open(paths, FTS_PHYSICAL | FTS_COMFOLLOW | FTS_NOCHDIR, NULL);
    if (!tree) return SCAN_FALLBACK;
    jint status = SCAN_COMPLETE;
    unsigned visited = 0;
    for (;;) {
        errno = 0;
        FTSENT *entry = fts_read(tree);
        if (!entry) {
            if (errno) status = SCAN_FALLBACK;
            break;
        }
        if (visited++ % 1024 == 0) {
            jboolean running = (*env)->CallBooleanMethod(env, active, check);
            if ((*env)->ExceptionCheck(env) || !running) {
                status = SCAN_PARTIAL;
                break;
            }
        }
        // fts_read can report an unreadable subtree and still reach normal EOF.
        if (entry->fts_info == FTS_DNR || entry->fts_info == FTS_ERR || entry->fts_info == FTS_NS ||
            entry->fts_info == FTS_DC || entry->fts_info == FTS_SLNONE || entry->fts_pathlen >= PATH_MAX) {
            status = SCAN_PARTIAL;
            continue;
        }
        if (entry->fts_info != FTS_F || entry->fts_statp->st_size < minimum) continue;
        jbyteArray bytes = (*env)->NewByteArray(env, (jsize)entry->fts_pathlen);
        if (!bytes) {
            status = SCAN_PARTIAL;
            break;
        }
        (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)entry->fts_pathlen, (const jbyte *)entry->fts_path);
        if (!(*env)->ExceptionCheck(env)) (*env)->CallBooleanMethod(env, results, add, bytes);
        (*env)->DeleteLocalRef(env, bytes);
        if ((*env)->ExceptionCheck(env)) {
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
