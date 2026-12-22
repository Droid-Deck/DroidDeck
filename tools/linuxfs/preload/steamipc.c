#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

// A game's calls to the Steam client are small messages over loopback TCP, and each one passes the device's
// whole network stack on both sides. Both ends of such a connection are given a unix socket instead. The
// client announces its TCP port on the client's unix listener before it connects, so accept() finds the
// announcement already queued, and a connection without one stays on TCP.

#ifndef SI_PORT
#define SI_PORT 57343
#endif
#define SI_MAGIC 0x43504944u
#define SI_SLOTS 64

#define SI_HIDDEN __attribute__((visibility("hidden")))

struct si_hello {
  uint32_t magic;
  uint32_t port;
};

struct si_conn {
  int fd;
  ino_t inode;
  struct sockaddr_in local, peer;
};

struct si_wait {
  int fd;
  uint32_t port;
};

static pthread_mutex_t si_lock = PTHREAD_MUTEX_INITIALIZER;
static struct si_conn si_conns[SI_SLOTS];
static int si_used;
static struct si_wait si_waits[SI_SLOTS];
static int si_waiting;
static int si_listener = -1;
static pid_t si_listener_pid;

static int si_on(void) {
  static int on = -1;
  if (on < 0) {
    const char *value = getenv("DD_STEAM_IPC_UNIX");
    on = !(value && value[0] == '0');
  }
  return on;
}

static int si_address(struct sockaddr_un *address, const char *dir) {
  memset(address, 0, sizeof(*address));
  address->sun_family = AF_UNIX;
  return snprintf(address->sun_path, sizeof(address->sun_path), "%s/ipc%d", dir, SI_PORT) < (int)sizeof(address->sun_path);
}

static ino_t si_inode(int fd) {
  struct stat st;
  return fstat(fd, &st) == 0 && S_ISSOCK(st.st_mode) ? st.st_ino : 0;
}

static int si_names(int fd, struct sockaddr_in *local, struct sockaddr_in *peer) {
  static int (*sock)(int, struct sockaddr *, socklen_t *), (*other)(int, struct sockaddr *, socklen_t *);
  socklen_t a = sizeof(*local), b = sizeof(*peer);
  if (!sock) sock = dlsym(RTLD_NEXT, "getsockname");
  if (!other) other = dlsym(RTLD_NEXT, "getpeername");
  if (!sock || !other || sock(fd, (struct sockaddr *)local, &a) != 0 || local->sin_family != AF_INET) return 0;
  return !peer || (other(fd, (struct sockaddr *)peer, &b) == 0 && peer->sin_family == AF_INET);
}

// Puts the unix socket in the place of the TCP one, with the state the program gave that descriptor.
static int si_replace(int fd, int with, const struct sockaddr_in *local, const struct sockaddr_in *peer) {
  int status = fcntl(fd, F_GETFL), flags = fcntl(fd, F_GETFD), slot = -1;
  if (status < 0 || flags < 0) return 0;
  for (int i = 0; i < 2; i++) {
    struct timeval limit;
    socklen_t size = sizeof(limit);
    int option = i ? SO_SNDTIMEO : SO_RCVTIMEO;
    if (getsockopt(fd, SOL_SOCKET, option, &limit, &size) == 0 && (limit.tv_sec || limit.tv_usec))
      setsockopt(with, SOL_SOCKET, option, &limit, size);
  }
  if (fcntl(with, F_SETFL, status) != 0) return 0;
  pthread_mutex_lock(&si_lock);
  for (int i = 0; i < SI_SLOTS && slot < 0; i++)
    if (!si_conns[i].inode || si_conns[i].fd == fd || si_inode(si_conns[i].fd) != si_conns[i].inode) slot = i;
  if (slot < 0 || dup3(with, fd, (flags & FD_CLOEXEC) ? O_CLOEXEC : 0) < 0) {
    pthread_mutex_unlock(&si_lock);
    return 0;
  }
  si_conns[slot] = (struct si_conn){.fd = fd, .inode = si_inode(fd), .local = *local, .peer = *peer};
  __atomic_store_n(&si_used, 1, __ATOMIC_RELEASE);
  pthread_mutex_unlock(&si_lock);
  return 1;
}

static int si_find(int fd, struct si_conn *out) {
  int found = 0;
  if (!__atomic_load_n(&si_used, __ATOMIC_ACQUIRE)) return 0;
  pthread_mutex_lock(&si_lock);
  for (int i = 0; i < SI_SLOTS && !found; i++) {
    if (!si_conns[i].inode || si_conns[i].fd != fd) continue;
    if (si_inode(fd) == si_conns[i].inode) {
      *out = si_conns[i];
      found = 1;
    } else {
      si_conns[i].inode = 0;
    }
  }
  pthread_mutex_unlock(&si_lock);
  return found;
}

SI_HIDDEN void dd_steamipc_listen(int fd, const char *dir) {
  static int (*bind_to)(int, const struct sockaddr *, socklen_t), (*listen_on)(int, int);
  struct sockaddr_in local;
  struct sockaddr_un address;
  int saved = errno, s = -1;
  if (!si_on() || !si_names(fd, &local, NULL) || ntohs(local.sin_port) != SI_PORT || !si_address(&address, dir)) goto done;
  if (!bind_to) bind_to = dlsym(RTLD_NEXT, "bind");
  if (!listen_on) listen_on = dlsym(RTLD_NEXT, "listen");
  if (!bind_to || !listen_on) goto done;
  pthread_mutex_lock(&si_lock);
  if (si_listener < 0 || si_listener_pid != getpid()) {
    s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (s >= 0) {
      unlink(address.sun_path);
      if (bind_to(s, (struct sockaddr *)&address, sizeof(address)) == 0 && listen_on(s, SI_SLOTS) == 0) {
        si_listener = s;
        si_listener_pid = getpid();
        s = -1;
      }
    }
  }
  pthread_mutex_unlock(&si_lock);
  if (s >= 0) close(s);
done:
  errno = saved;
}

// Announces this connection before it is made; -1 leaves it on TCP.
SI_HIDDEN int dd_steamipc_announce(int fd, unsigned port, const char *dir) {
  static int (*connect_to)(int, const struct sockaddr *, socklen_t);
  struct sockaddr_in local;
  struct sockaddr_un address;
  int saved = errno, s = -1, type = 0;
  socklen_t size = sizeof(type);
  if (port != SI_PORT || !si_on() || getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &size) != 0 || type != SOCK_STREAM ||
      !si_names(fd, &local, NULL) || !local.sin_port || !si_address(&address, dir)) goto done;
  if (!connect_to) connect_to = dlsym(RTLD_NEXT, "connect");
  s = connect_to ? socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0) : -1;
  if (s < 0) goto done;
  struct si_hello hello = {SI_MAGIC, ntohs(local.sin_port)};
  if (connect_to(s, (struct sockaddr *)&address, sizeof(address)) != 0 ||
      send(s, &hello, sizeof(hello), MSG_NOSIGNAL) != (ssize_t)sizeof(hello)) {
    close(s);
    s = -1;
  }
done:
  errno = saved;
  return s;
}

// Finishes what dd_steamipc_announce() began, with the outcome of the TCP connect.
SI_HIDDEN int dd_steamipc_connected(int fd, int announced, const struct sockaddr *to, int ret) {
  struct sockaddr_in local;
  int saved = errno;
  if (ret == 0 || saved == EINPROGRESS) {
    // The listener takes the unix socket as this connection whatever happens here.
    if (si_names(fd, &local, NULL) && si_replace(fd, announced, &local, (const struct sockaddr_in *)to)) {
      ret = 0;
    } else {
      shutdown(fd, SHUT_RDWR);
      saved = ECONNREFUSED;
      ret = -1;
    }
  }
  close(announced);
  errno = saved;
  return ret;
}

static int si_take(uint32_t port) {
  int found = -1;
  pthread_mutex_lock(&si_lock);
  if (si_listener >= 0 && si_listener_pid == getpid()) {
    static int (*accept_on)(int, struct sockaddr *, socklen_t *, int);
    struct si_hello hello;
    int s;
    if (!accept_on) accept_on = dlsym(RTLD_NEXT, "accept4");
    while (accept_on && (s = accept_on(si_listener, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK)) >= 0) {
      if (recv(s, &hello, sizeof(hello), 0) != (ssize_t)sizeof(hello) || hello.magic != SI_MAGIC) {
        close(s);
        continue;
      }
      if (si_waiting == SI_SLOTS) {
        close(si_waits[0].fd);
        memmove(si_waits, si_waits + 1, sizeof(si_waits[0]) * (size_t)--si_waiting);
      }
      si_waits[si_waiting++] = (struct si_wait){s, hello.port};
    }
    // The newest one: an older announcement of the same port belongs to a connection that never came.
    for (int i = si_waiting - 1; i >= 0; i--) {
      if (si_waits[i].port != port) continue;
      if (found < 0) found = si_waits[i].fd;
      else close(si_waits[i].fd);
      memmove(si_waits + i, si_waits + i + 1, sizeof(si_waits[0]) * (size_t)(--si_waiting - i));
    }
  }
  pthread_mutex_unlock(&si_lock);
  return found;
}

SI_HIDDEN void dd_steamipc_accepted(int fd) {
  struct sockaddr_in local, peer;
  int saved = errno;
  if (__atomic_load_n(&si_listener, __ATOMIC_RELAXED) >= 0 && si_names(fd, &local, &peer) &&
      ntohs(local.sin_port) == SI_PORT) {
    int s = si_take(ntohs(peer.sin_port));
    if (s >= 0) {
      if (!si_replace(fd, s, &local, &peer)) shutdown(fd, SHUT_RDWR);
      close(s);
    }
  }
  errno = saved;
}

SI_HIDDEN int dd_steamipc_name(int fd, int peer, struct sockaddr *address, socklen_t *len) {
  struct si_conn conn;
  int saved = errno, found = address && len && si_find(fd, &conn);
  if (found) {
    const struct sockaddr_in *name = peer ? &conn.peer : &conn.local;
    memcpy(address, name, *len < sizeof(*name) ? *len : sizeof(*name));
    *len = sizeof(*name);
  }
  errno = saved;
  return found;
}

SI_HIDDEN int dd_steamipc_tcp_option(int fd, int level) {
  struct si_conn conn;
  int saved = errno, found = level == IPPROTO_TCP && si_find(fd, &conn);
  errno = saved;
  return found;
}
