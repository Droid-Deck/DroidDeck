#define _GNU_SOURCE
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

// A game's calls to the Steam client are small messages over loopback TCP, and each one passes the device's
// whole network stack on both sides. Both ends of such a connection are given a unix socket instead.
//
// The game connects a unix socket to the listener beside Steam's own, sends an eventfd that holds one count,
// and only then connects over TCP, so accept() finds the announcement already queued. Whoever reads the count
// decides: Steam takes the unix socket and says so with one byte, or the game, having waited, stays on TCP.
// The unix socket's abstract name carries the game's TCP port. Both ends answer with TCP addresses from that
// name alone, so a copied descriptor, a fork and a restored session answer the same.

#ifndef SI_PORT
#define SI_PORT 57343
#endif
#ifndef SI_WAIT_MS
#define SI_WAIT_MS 250
#endif
#define SI_WAITS 64
#define SI_MAGIC "ddsteam"

#define SI_HIDDEN __attribute__((visibility("hidden")))

struct si_name {
  char magic[8];
  uint32_t port, process;
  uint64_t inode;
};

#define SI_NAME_LEN (offsetof(struct sockaddr_un, sun_path) + 1 + sizeof(struct si_name))

struct si_wait {
  int fd;
  uint32_t port;
};

typedef int (*si_name_fn)(int, struct sockaddr *, socklen_t *);

SI_HIDDEN int dd_is_wineserver(void);

static pthread_mutex_t si_lock = PTHREAD_MUTEX_INITIALIZER;
static struct si_wait si_waits[SI_WAITS];
static int si_waiting;
static int si_listener = -1;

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

static int si_real_name(int fd, int peer, void *address, socklen_t *len) {
  static si_name_fn sock, other;
  if (!sock) sock = (si_name_fn)dlsym(RTLD_NEXT, "getsockname");
  if (!other) other = (si_name_fn)dlsym(RTLD_NEXT, "getpeername");
  si_name_fn name = peer ? other : sock;
  return name ? name(fd, address, len) : -1;
}

// The port of a TCP socket's own or peer address on 127.0.0.1 (or on every address), 0 for any other socket.
static unsigned si_tcp_port(int fd, int peer, int any) {
  struct sockaddr_in name;
  socklen_t len = sizeof(name);
  memset(&name, 0, sizeof(name));
  if (si_real_name(fd, peer, &name, &len) != 0 || name.sin_family != AF_INET) return 0;
  return any || name.sin_addr.s_addr == htonl(INADDR_LOOPBACK) ? ntohs(name.sin_port) : 0;
}

// 1 when the address is an announcing socket's, 0 when it is another unix socket's, -1 for the rest.
static int si_announced(const struct sockaddr_un *address, socklen_t len, uint32_t *port) {
  struct si_name name;
  if (address->sun_family != AF_UNIX) return -1;
  if (len != SI_NAME_LEN || address->sun_path[0]) return 0;
  memcpy(&name, address->sun_path + 1, sizeof(name));
  if (memcmp(name.magic, SI_MAGIC, sizeof(name.magic)) != 0) return 0;
  *port = name.port;
  return 1;
}

// 0: not a carried connection, 1: the game's end, 2: Steam's end.
static int si_end(int fd, uint32_t *port) {
  if (!si_on()) return 0;
  for (int peer = 0; peer < 2; peer++) {
    struct sockaddr_un address;
    socklen_t len = sizeof(address);
    memset(&address, 0, sizeof(address));
    if (si_real_name(fd, peer, &address, &len) != 0) return 0;
    int found = si_announced(&address, len, port);
    if (found < 0) return 0;
    if (found) return peer + 1;
  }
  return 0;
}

static int si_link(int directory, const char *name, char *out, size_t size) {
  ssize_t n = readlinkat(directory, name, out, size - 1);
  if (n <= 0) return 0;
  out[n] = '\0';
  return 1;
}

static int si_watched_by(const char *epoll, int fd) {
  char path[288], line[256];
  int found = 0, watched;
  snprintf(path, sizeof(path), "/proc/self/fdinfo/%s", epoll);
  FILE *in = fopen(path, "re");
  if (!in) return 1;
  while (!found && fgets(line, sizeof(line), in)) found = sscanf(line, "tfd: %d", &watched) == 1 && watched == fd;
  fclose(in);
  return found;
}

// Whether another descriptor of the process or an epoll set refers to this socket: replacing the descriptor
// would leave those on the old one.
static int si_shared(int fd) {
  char own[64], link[64], number[16];
  int shared = 0;
  DIR *all = opendir("/proc/self/fd");
  if (!all) return 1;
  snprintf(number, sizeof(number), "%d", fd);
  if (!si_link(dirfd(all), number, own, sizeof(own))) shared = 1;
  for (struct dirent *entry; !shared && (entry = readdir(all));) {
    if (entry->d_name[0] == '.' || !strcmp(entry->d_name, number) ||
        !si_link(dirfd(all), entry->d_name, link, sizeof(link))) continue;
    shared = !strcmp(link, own) ||
             (!strcmp(link, "anon_inode:[eventpoll]") && si_watched_by(entry->d_name, fd));
  }
  closedir(all);
  return shared;
}

// A non-blocking connect must not wait for Steam, and a unix socket has no reset for SO_LINGER to send.
static int si_patient(int fd) {
  struct linger linger = {0};
  socklen_t size = sizeof(linger);
  int status = fcntl(fd, F_GETFL);
  return status >= 0 && !(status & O_NONBLOCK) && getsockopt(fd, SOL_SOCKET, SO_LINGER, &linger, &size) == 0 && !linger.l_onoff;
}

// Gives the unix socket the state the program gave the TCP one.
static int si_prepare(int fd, int with) {
  int status = fcntl(fd, F_GETFL);
  if (status < 0) return 0;
  int alive = 0;
  socklen_t length = sizeof(alive);
  if (getsockopt(fd, SOL_SOCKET, SO_KEEPALIVE, &alive, &length) == 0 && alive)
    setsockopt(with, SOL_SOCKET, SO_KEEPALIVE, &alive, length);
  for (int i = 0; i < 2; i++) {
    struct timeval limit;
    socklen_t size = sizeof(limit);
    int option = i ? SO_SNDTIMEO : SO_RCVTIMEO;
    if (getsockopt(fd, SOL_SOCKET, option, &limit, &size) == 0 && (limit.tv_sec || limit.tv_usec))
      setsockopt(with, SOL_SOCKET, option, &limit, size);
  }
  return fcntl(with, F_SETFL, status) == 0;
}

static int si_replace(int fd, int with) {
  int flags = fcntl(fd, F_GETFD);
  return flags >= 0 && dup3(with, fd, (flags & FD_CLOEXEC) ? O_CLOEXEC : 0) >= 0;
}

static int si_claim(int token) {
  uint64_t count;
  return read(token, &count, sizeof(count)) == (ssize_t)sizeof(count);
}

static int si_send_token(int s, int token) {
  union {
    struct cmsghdr header;
    char space[CMSG_SPACE(sizeof(int))];
  } control;
  char byte = 1;
  struct iovec data = {&byte, 1};
  struct msghdr message = {.msg_iov = &data, .msg_iovlen = 1, .msg_control = &control, .msg_controllen = sizeof(control)};
  memset(&control, 0, sizeof(control));
  struct cmsghdr *c = CMSG_FIRSTHDR(&message);
  c->cmsg_level = SOL_SOCKET;
  c->cmsg_type = SCM_RIGHTS;
  c->cmsg_len = CMSG_LEN(sizeof(int));
  memcpy(CMSG_DATA(c), &token, sizeof(int));
  return sendmsg(s, &message, MSG_NOSIGNAL) == 1;
}

static int si_receive_token(int s) {
  union {
    struct cmsghdr header;
    char space[CMSG_SPACE(sizeof(int))];
  } control;
  char byte;
  int token = -1;
  struct iovec data = {&byte, 1};
  // Room for one descriptor: the kernel drops any others.
  struct msghdr message = {.msg_iov = &data, .msg_iovlen = 1, .msg_control = &control, .msg_controllen = CMSG_LEN(sizeof(int))};
  memset(&control, 0, sizeof(control));
  if (recvmsg(s, &message, MSG_DONTWAIT | MSG_CMSG_CLOEXEC) != 1) return -1;
  struct cmsghdr *c = CMSG_FIRSTHDR(&message);
  if (c && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS && c->cmsg_len == CMSG_LEN(sizeof(int)))
    memcpy(&token, CMSG_DATA(c), sizeof(int));
  int status = token >= 0 ? fcntl(token, F_GETFL) : -1;
  if (status >= 0 && (status & O_NONBLOCK) && !(message.msg_flags & MSG_CTRUNC)) return token;
  if (token >= 0) close(token);
  return -1;
}

static int si_listening(void) {
  int domain = 0, listening = 0;
  socklen_t a = sizeof(domain), b = sizeof(listening);
  return si_listener >= 0 && getsockopt(si_listener, SOL_SOCKET, SO_DOMAIN, &domain, &a) == 0 && domain == AF_UNIX &&
         getsockopt(si_listener, SOL_SOCKET, SO_ACCEPTCONN, &listening, &b) == 0 && listening;
}

SI_HIDDEN void dd_steamipc_listen(int fd, const char *dir) {
  static int (*bind_to)(int, const struct sockaddr *, socklen_t), (*listen_on)(int, int);
  struct sockaddr_un address;
  int saved = errno;
  if (!si_on() || si_tcp_port(fd, 0, 1) != SI_PORT || !si_address(&address, dir)) goto done;
  if (!bind_to) bind_to = dlsym(RTLD_NEXT, "bind");
  if (!listen_on) listen_on = dlsym(RTLD_NEXT, "listen");
  if (!bind_to || !listen_on) goto done;
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  if (s < 0) goto done;
  unlink(address.sun_path);
  if (bind_to(s, (struct sockaddr *)&address, sizeof(address)) != 0 || listen_on(s, SI_WAITS) != 0) {
    close(s);
    goto done;
  }
  pthread_mutex_lock(&si_lock);
  if (si_listening()) close(si_listener);
  while (si_waiting) close(si_waits[--si_waiting].fd);
  __atomic_store_n(&si_listener, s, __ATOMIC_RELEASE);
  pthread_mutex_unlock(&si_lock);
done:
  errno = saved;
}

// Announces the connection before it is made; 0 leaves it on TCP.
SI_HIDDEN int dd_steamipc_announce(int fd, unsigned port, const char *dir, int announced[2]) {
  static int (*bind_to)(int, const struct sockaddr *, socklen_t), (*connect_to)(int, const struct sockaddr *, socklen_t);
  struct sockaddr_un address, own;
  struct stat st;
  int saved = errno, type = 0, s = -1, token = -1, ok = 0;
  unsigned local;
  socklen_t size = sizeof(type);
  if (port != SI_PORT || !si_on() || !si_address(&address, dir) ||
      getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &size) != 0 || type != SOCK_STREAM || !(local = si_tcp_port(fd, 0, 0)) ||
      si_tcp_port(fd, 1, 1)) goto done;
  // The wineserver connects sockets whose descriptors the game's process already holds.
  if (dd_is_wineserver() || !si_patient(fd) || si_shared(fd)) goto done;
  if (!bind_to) bind_to = dlsym(RTLD_NEXT, "bind");
  if (!connect_to) connect_to = dlsym(RTLD_NEXT, "connect");
  s = bind_to && connect_to ? socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0) : -1;
  if (s < 0 || fstat(s, &st) != 0) goto done;
  struct si_name name = {.magic = SI_MAGIC, .port = local, .process = (uint32_t)getpid(), .inode = st.st_ino};
  memset(&own, 0, sizeof(own));
  own.sun_family = AF_UNIX;
  memcpy(own.sun_path + 1, &name, sizeof(name));
  token = eventfd(1, EFD_CLOEXEC | EFD_NONBLOCK);
  ok = token >= 0 && bind_to(s, (struct sockaddr *)&own, SI_NAME_LEN) == 0 &&
       connect_to(s, (struct sockaddr *)&address, sizeof(address)) == 0 && si_send_token(s, token);
done:
  if (ok) {
    announced[0] = s;
    announced[1] = token;
  } else {
    if (s >= 0) close(s);
    if (token >= 0) close(token);
  }
  errno = saved;
  return ok;
}

static int64_t si_now(void) {
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

static int si_wait_for_steam(int s, int limit) {
  struct pollfd wait = {s, POLLIN, 0};
  int64_t end = si_now() + limit;
  for (;;) {
    int64_t left = end - si_now();
    int n = poll(&wait, 1, left > 0 ? (int)left : 0);
    if (n < 0 && errno == EINTR && left > 0) continue;
    char byte;
    return n > 0 && recv(s, &byte, 1, MSG_DONTWAIT) == 1;
  }
}

// Finishes what dd_steamipc_announce() began, with the outcome of the TCP connect.
SI_HIDDEN int dd_steamipc_connected(int fd, const int announced[2], int ret) {
  int saved = errno, answered = ret == 0 && si_wait_for_steam(announced[0], SI_WAIT_MS);
  if (answered || !si_claim(announced[1])) {
    if (!answered) answered = si_wait_for_steam(announced[0], 5000);
    if (answered && si_prepare(fd, announced[0]) && si_replace(fd, announced[0])) {
      ret = 0;
    } else {
      shutdown(fd, SHUT_RDWR);
      saved = ECONNABORTED;
      ret = -1;
    }
  }
  close(announced[0]);
  close(announced[1]);
  errno = saved;
  return ret;
}

static int si_take(uint32_t port) {
  static int (*accept_on)(int, struct sockaddr *, socklen_t *, int);
  int found = -1, kept = 0;
  if (!accept_on) accept_on = dlsym(RTLD_NEXT, "accept4");
  pthread_mutex_lock(&si_lock);
  if (!accept_on || !si_listening()) goto done;
  for (int i = 0; i < si_waiting; i++) {
    struct pollfd gone = {si_waits[i].fd, 0, 0};
    if (poll(&gone, 1, 0) > 0) close(si_waits[i].fd);
    else si_waits[kept++] = si_waits[i];
  }
  si_waiting = kept;
  while (found < 0) {
    for (int i = 0; i < si_waiting && found < 0; i++) {
      if (si_waits[i].port != port) continue;
      found = si_waits[i].fd;
      si_waits[i] = si_waits[--si_waiting];
    }
    struct sockaddr_un from;
    socklen_t len = sizeof(from);
    uint32_t announced;
    if (found >= 0 || si_waiting == SI_WAITS) break;
    memset(&from, 0, sizeof(from));
    int s = accept_on(si_listener, (struct sockaddr *)&from, &len, SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (s < 0) break;
    if (si_announced(&from, len, &announced) == 1) si_waits[si_waiting++] = (struct si_wait){s, announced};
    else close(s);
  }
done:
  pthread_mutex_unlock(&si_lock);
  return found;
}

SI_HIDDEN void dd_steamipc_accepted(int fd) {
  int saved = errno, s, token;
  unsigned port;
  if (__atomic_load_n(&si_listener, __ATOMIC_ACQUIRE) < 0 || si_tcp_port(fd, 0, 0) != SI_PORT ||
      !(port = si_tcp_port(fd, 1, 0)) || (s = si_take(port)) < 0) goto done;
  token = si_receive_token(s);
  if (token >= 0 && si_prepare(fd, s) && si_claim(token)) {
    char byte = 1;
    if (send(s, &byte, 1, MSG_NOSIGNAL | MSG_DONTWAIT) != 1 || !si_replace(fd, s)) {
      shutdown(s, SHUT_RDWR);
      shutdown(fd, SHUT_RDWR);
    }
  }
  if (token >= 0) close(token);
  close(s);
done:
  errno = saved;
}

// The functions below run after the real call: what it answered tells most sockets apart without another call.

SI_HIDDEN int dd_steamipc_carried(int fd) {
  uint32_t port;
  int saved = errno, end = si_end(fd, &port);
  errno = saved;
  return end != 0;
}

SI_HIDDEN void dd_steamipc_name(int fd, int peer, struct sockaddr *address, socklen_t *len, socklen_t room) {
  uint32_t port;
  int saved = errno;
  int end = room < sizeof(address->sa_family) || address->sa_family == AF_UNIX ? si_end(fd, &port) : 0;
  errno = saved;
  if (!end) return;
  struct sockaddr_in name = {.sin_family = AF_INET, .sin_port = htons((end == 1) == !peer ? (uint16_t)port : SI_PORT)};
  name.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  if (room) memcpy(address, &name, room < sizeof(name) ? room : sizeof(name));
  *len = sizeof(name);
}

static int si_known_option(int option) {
  return option == TCP_NODELAY || option == TCP_CORK || option == TCP_QUICKACK || option == TCP_KEEPIDLE ||
         option == TCP_KEEPINTVL || option == TCP_KEEPCNT || option == TCP_USER_TIMEOUT;
}

SI_HIDDEN int dd_steamipc_setsockopt(int fd, int level, int option, const void *value, socklen_t len, int ret) {
  if (ret == 0 || level != IPPROTO_TCP || !dd_steamipc_carried(fd)) return ret;
  int error = !si_known_option(option) ? ENOPROTOOPT : !value ? EFAULT : len < sizeof(int) ? EINVAL : 0;
  if (error) errno = error;
  return error ? -1 : 0;
}

SI_HIDDEN int dd_steamipc_getsockopt(int fd, int level, int option, void *value, socklen_t *len, int ret) {
  if (ret == 0 || level != IPPROTO_TCP || !dd_steamipc_carried(fd)) return ret;
  // A unix socket never delays a message.
  int answer = option == TCP_NODELAY || option == TCP_QUICKACK;
  int error = !si_known_option(option) ? ENOPROTOOPT : !value || !len ? EFAULT : 0;
  if (error) {
    errno = error;
    return -1;
  }
  if (*len > sizeof(answer)) *len = sizeof(answer);
  memcpy(value, &answer, *len);
  return 0;
}
