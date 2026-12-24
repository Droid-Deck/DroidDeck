#ifndef DD_FRAME_ACQUIRE_H
#define DD_FRAME_ACQUIRE_H
#include <fcntl.h>
#include <limits.h>
#include <linux/sync_file.h>
#include <sys/ioctl.h>
#include <unistd.h>

/* A zero-initialized slot owns no descriptor. Only a successful sync_file, or a pending
 * one where the peer may send it, can enter this slot; display-side release ownership is separate. */
struct dd_frame_acquire { int fd_plus_one; };
enum dd_frame_acquire_result { DD_ACQUIRE_OK, DD_ACQUIRE_DUPLICATE, DD_ACQUIRE_INVALID };

static inline void dd_frame_acquire_clear(struct dd_frame_acquire *f) {
    if (f->fd_plus_one) close(f->fd_plus_one - 1);
    f->fd_plus_one = 0;
}

static inline enum dd_frame_acquire_result
dd_frame_acquire_set(struct dd_frame_acquire *f, int fd, int pending_ok) {
    enum dd_frame_acquire_result result;
    struct sync_file_info info = {0};
    if (f->fd_plus_one) result = DD_ACQUIRE_DUPLICATE;
    else if (fd < 0 || fd == INT_MAX || ioctl(fd, SYNC_IOC_FILE_INFO, &info) != 0 ||
             !(info.status == 1 || (pending_ok && info.status == 0)) || info.num_fences == 0) result = DD_ACQUIRE_INVALID;
    else {
        f->fd_plus_one = fd + 1;
        return DD_ACQUIRE_OK;
    }
    if (fd >= 0) close(fd);
    return result;
}

static inline int dd_frame_acquire_fd(const struct dd_frame_acquire *f) { return f->fd_plus_one - 1; }

static inline int dd_frame_acquire_pending(const struct dd_frame_acquire *f) {
    struct sync_file_info info = {0};
    return f->fd_plus_one && ioctl(f->fd_plus_one - 1, SYNC_IOC_FILE_INFO, &info) == 0 && info.status == 0;
}

static inline int dd_frame_acquire_dup(const struct dd_frame_acquire *f) {
    if (!f->fd_plus_one) return -1; /* Legacy: no explicit attachment proof. */
    int fd = fcntl(f->fd_plus_one - 1, F_DUPFD_CLOEXEC, 0);
    return fd < 0 ? -2 : fd; /* Do not re-enter the legacy direct path. */
}
#endif
