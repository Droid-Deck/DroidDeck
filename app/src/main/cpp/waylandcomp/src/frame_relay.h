#ifndef DD_FRAME_RELAY_H
#define DD_FRAME_RELAY_H
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <string.h>
#include <stdio.h>

static inline int frame_relay_peer(int fd, struct ucred *peer) {
    int type;
    socklen_t n = sizeof(type);
    if (getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &n) || type != SOCK_STREAM) return 0;
    n = sizeof(*peer);
    return !getsockopt(fd, SOL_SOCKET, SO_PEERCRED, peer, &n) && n == sizeof(*peer) &&
           peer->uid == getuid() && peer->pid > 1;
}

// The first fd is the relay's new Wayland connection. The second is borrowed only
// to read credentials from the accepted socket, never from a guest-supplied PID.
static inline int frame_relay_receive(int fd, struct ucred *worker) {
    char tag;
    struct iovec iov = {.iov_base = &tag, .iov_len = 1};
    union {
        struct cmsghdr align;
        char bytes[CMSG_SPACE(2 * sizeof(int)) + CMSG_SPACE(sizeof(struct ucred))];
    } control;
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control.bytes,
                         .msg_controllen = sizeof(control.bytes)};
    ssize_t size = recvmsg(fd, &msg, MSG_DONTWAIT | MSG_CMSG_CLOEXEC);
    if (size < 0) return -1;
    struct ucred sender = {0}, relay;
    int pair[2] = {-1, -1};
    int valid = size == 1 && tag == 'F' && !(msg.msg_flags & (MSG_TRUNC | MSG_CTRUNC));
    for (struct cmsghdr *c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
        if (c->cmsg_level != SOL_SOCKET) continue;
        if (c->cmsg_type == SCM_CREDENTIALS && c->cmsg_len == CMSG_LEN(sizeof(sender)))
            memcpy(&sender, CMSG_DATA(c), sizeof(sender));
        if (c->cmsg_type != SCM_RIGHTS) continue;
        if (pair[0] < 0 && c->cmsg_len == CMSG_LEN(sizeof(pair))) {
            memcpy(pair, CMSG_DATA(c), sizeof(pair));
        } else {
            valid = 0;
            size_t count = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
            for (size_t i = 0; i < count; i++) close(((int *)CMSG_DATA(c))[i]);
        }
    }
    if (pair[0] < 0) return -1;
    valid = valid && frame_relay_peer(pair[0], &relay) && sender.pid == relay.pid &&
            sender.uid == relay.uid && frame_relay_peer(pair[1], worker);
    close(pair[1]);
    if (valid) return pair[0];
    close(pair[0]);
    return -1;
}

static inline int frame_relay_listen(struct sockaddr_un *addr, const char *dir) {
    addr->sun_family = AF_UNIX;
    if (!dir || snprintf(addr->sun_path, sizeof(addr->sun_path), "%s/dd-frame", dir) >=
                (int)sizeof(addr->sun_path)) return -1;
    int fd = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return -1;
    int on = 1;
    unlink(addr->sun_path);
    if (!setsockopt(fd, SOL_SOCKET, SO_PASSCRED, &on, sizeof(on)) &&
        !bind(fd, (struct sockaddr *)addr, sizeof(*addr))) return fd;
    close(fd);
    return -1;
}
#endif
