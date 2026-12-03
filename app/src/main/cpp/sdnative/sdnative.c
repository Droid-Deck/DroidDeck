#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <linux/futex.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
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
Java_com_droiddeck_launcher_session_PageCacheNative_fadviseDontNeed(JNIEnv *env, jclass clazz, jstring path) {
    (void)clazz;
    const char *chars = (*env)->GetStringUTFChars(env, path, NULL);
    if (!chars) return ENOMEM;
    char *copy = strdup(chars);
    (*env)->ReleaseStringUTFChars(env, path, chars);
    if (!copy) return ENOMEM;
    int rc = EINVAL;
    int fd = -1;
    if (copy[0] != '/') goto done;
    fd = open("/", O_RDONLY | O_CLOEXEC | O_DIRECTORY);
    if (fd < 0) { rc = errno; goto done; }
    char *part = copy + 1;
    while (*part) {
        char *slash = strchr(part, '/');
        if (slash) *slash = '\0';
        if (!*part || !strcmp(part, ".") || !strcmp(part, "..")) goto done;
        int next = openat(fd, part, O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK |
                          (slash ? O_DIRECTORY : 0));
        if (next < 0) { rc = errno; goto done; }
        close(fd);
        fd = next;
        if (!slash) {
            struct stat st;
            if (fstat(fd, &st) < 0) { rc = errno; goto done; }
            if (!S_ISREG(st.st_mode) || st.st_size < (8LL << 20)) goto done;
            rc = posix_fadvise(fd, 0, 0, POSIX_FADV_DONTNEED);
            break;
        }
        part = slash + 1;
    }
done:
    free(copy);
    if (fd >= 0) close(fd);
    return rc;
}
