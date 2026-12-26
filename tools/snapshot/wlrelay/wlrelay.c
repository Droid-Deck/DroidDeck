// ddwlrelay: a Wayland relay between the session's clients (gamescope) and DroidDeck's compositor that can
// rebuild a client's connection on a new compositor.
//
// It forwards every message unchanged and keeps what it takes to recreate the client's objects: the
// requests that created live objects, the latest of each state-setting request and everything a live
// object was built from (a dma-buf wl_buffer keeps its params). When a session is restored from a
// snapshot, the compositor it talked to is gone: the relay connects to the new one, replays that record,
// and completes what the client was still waiting for (frame callbacks, buffer releases, presentation
// feedback, delete_id) so the client carries on unaware. A compositor only takes new ids next to the
// ones in use, and the client's have gaps where objects died: on a new compositor every client id is
// translated to one the relay hands out densely.
//
// Usage: ddwlrelay LISTEN_NAME [UPSTREAM_NAME]
// Names are sockets in $XDG_RUNTIME_DIR; the upstream defaults to $WAYLAND_DISPLAY.
#define _GNU_SOURCE
#include "wlproto.h"
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static uint64_t dmabuf_identity(uint64_t ino);

#define SERVER_ID_START 0xff000000u
#define RELAY_OWNED 0xffffffffu  // an upstream id the relay took for itself (its roundtrips' callbacks)
#define MAX_FDS_OUT 28
#define MAX_CLIENTS 16
#define MAX_REC_FDS 8

static int verbose;
static const char *upstream_path;

static void say(const char *fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  struct timespec ts;
  clock_gettime(CLOCK_REALTIME, &ts);
  struct tm tm;
  localtime_r(&ts.tv_sec, &tm);
  fprintf(stderr, "%02d:%02d:%02d.%03ld ddwlrelay[%d]: ", tm.tm_hour, tm.tm_min, tm.tm_sec, ts.tv_nsec / 1000000, (int)getpid());
  vfprintf(stderr, fmt, ap);
  fputc('\n', stderr);
  va_end(ap);
}

static void *xcalloc(size_t n, size_t s) {
  void *p = calloc(n ? n : 1, s ? s : 1);
  if (!p) abort();
  return p;
}

/* ------------------------------------------------------------- objects */

struct rec;

struct obj {
  uint32_t id;
  const struct wlp_iface *iface;
  uint32_t version;
  struct obj *parent;  // the object whose request created this one
  struct rec *create;  // that request
  struct rec *recs;    // requests sent to this object that are kept (linked through rec->onext)
  int deps;            // live objects created through this one
  int alive;           // in the client's view
  int zombie;          // destroyed by the client but kept: something it made is still alive
  int pending;         // a callback or feedback the server has not answered yet
  int busy;            // a wl_buffer the compositor holds
  int awaiting_delete; // destroyed by the client; delete_id not seen yet
  int frame;           // a wl_callback from wl_surface.frame: its done carries a time, not a serial
  uint32_t attached;   // a wl_surface: the buffer of its latest attach
  struct glob *globs;  // a wl_registry: the globals the client was told about, in order
  int nglobs;
};

// The client keeps the global names of the compositor it first met; after a reconnect, sname is the
// current compositor's name for the same global (0 if it has none).
struct glob {
  uint32_t cname, sname;
  char *iface;
};

struct rec {
  struct rec *prev, *next;  // every kept request, in the order it was sent
  struct rec *onext;        // the target object's kept requests
  struct obj *target;
  struct obj *made;         // the object it created
  struct obj *held;         // a wl_region a setter copied: kept, even destroyed, while the setter is
  uint16_t opcode;
  char policy;
  uint32_t key;             // setters: the first object argument
  uint32_t *words;
  size_t nwords;
  int fds[MAX_REC_FDS];
  uint64_t inos[MAX_REC_FDS];  // dma-buf identities, found again through the snapshot's broker
  int nfds;
};

struct chunk {
  struct chunk *next;
  uint8_t *data;
  size_t len, off, cap;
  int fds[MAX_FDS_OUT];
  int nfds;
};

struct side {
  int fd;
  uint8_t *in;
  size_t inlen, incap;
  int infds[256];
  int ninfds;
  struct chunk *out, *out_tail;
  int dead;
};

struct conn {
  struct side c, s;  // client, server
  struct obj **objs;  // client-range ids
  uint32_t nobjs;
  struct obj **sobjs;  // server-range ids, by id - SERVER_ID_START (client's numbering)
  uint32_t nsobjs;
  uint32_t *s2c, *c2s;  // server-range translation after a reconnect; 0 = same id
  uint32_t ns2c, nc2s;
  uint32_t *c2u, *u2c;  // client-range translation after a reconnect (client id <-> upstream id); 0 = none
  uint32_t nc2u, nu2c, u_hint;
  struct rec head;  // circular list of kept requests
  int replaying;
  // Keyboard and pointer focus the new compositor gave during the replay, passed on once it is done: the
  // client may have heard a leave when the old one went (gamescope then drops every key).
  uint32_t *focus[32];
  int nfocus;
  int generation;   // connections made upstream
  time_t lost_at;
};

static struct conn *conns[MAX_CLIENTS];

static struct obj **slot_of(struct conn *k, uint32_t id, int create) {
  if (id >= SERVER_ID_START) {
    uint32_t i = id - SERVER_ID_START;
    if (i >= k->nsobjs) {
      if (!create) return NULL;
      uint32_t n = k->nsobjs ? k->nsobjs : 64;
      while (n <= i) n *= 2;
      k->sobjs = realloc(k->sobjs, n * sizeof(*k->sobjs));
      memset(k->sobjs + k->nsobjs, 0, (n - k->nsobjs) * sizeof(*k->sobjs));
      k->nsobjs = n;
    }
    return &k->sobjs[i];
  }
  if (id >= k->nobjs) {
    if (!create) return NULL;
    uint32_t n = k->nobjs ? k->nobjs : 256;
    while (n <= id) n *= 2;
    k->objs = realloc(k->objs, n * sizeof(*k->objs));
    memset(k->objs + k->nobjs, 0, (n - k->nobjs) * sizeof(*k->objs));
    k->nobjs = n;
  }
  return &k->objs[id];
}

static struct obj *obj_get(struct conn *k, uint32_t id) {
  struct obj **s = slot_of(k, id, 0);
  return s ? *s : NULL;
}

static struct obj *obj_new(struct conn *k, uint32_t id, const struct wlp_iface *iface, uint32_t version, struct obj *parent) {
  struct obj **s = slot_of(k, id, 1);
  // An id still held by a kept, destroyed object: that object keeps living in the records only.
  if (*s && (*s)->alive) say("id %u reused while alive (%s)", id, (*s)->iface ? (*s)->iface->name : "?");
  struct obj *o = xcalloc(1, sizeof(*o));
  o->id = id;
  o->iface = iface;
  o->version = version;
  o->parent = parent;
  o->alive = 1;
  if (parent) parent->deps++;
  *s = o;
  return o;
}

/* ------------------------------------------------------------- records */

static void release_obj(struct conn *k, struct obj *o);

// k is NULL when the whole connection goes: nothing held is released then.
static void rec_unlink(struct conn *k, struct rec *r) {
  struct obj *held = r->held;
  r->prev->next = r->next;
  r->next->prev = r->prev;
  if (r->target) {
    for (struct rec **p = &r->target->recs; *p; p = &(*p)->onext)
      if (*p == r) {
        *p = r->onext;
        break;
      }
  }
  for (int i = 0; i < r->nfds; i++) close(r->fds[i]);
  free(r->words);
  free(r);
  if (held && k) {
    held->deps--;
    if (held->zombie && held->deps <= 0) release_obj(k, held);
  }
}

// Drops everything kept for an object nothing needs any more, and then its parent if that was only
// kept for it.
static void drop_obj(struct conn *k, struct obj *o) {
  while (o->recs) rec_unlink(k, o->recs);
  if (o->create) {
    rec_unlink(k, o->create);
    o->create = NULL;
  }
  struct obj *p = o->parent;
  o->parent = NULL;
  if (p) {
    p->deps--;
    if (p->zombie && p->deps <= 0) release_obj(k, p);
  }
  if (!o->alive) {
    struct obj **s = slot_of(k, o->id, 0);
    if (s && *s == o) *s = NULL;
    free(o);
  }
}

static void release_obj(struct conn *k, struct obj *o) {
  o->zombie = 0;
  drop_obj(k, o);
}

static uint64_t fd_dmabuf_identity(int fd) {
  struct stat st;
  char path[64], link[64];
  snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
  ssize_t n = readlink(path, link, sizeof(link));
  if (n < 8 || memcmp(link, "/dmabuf:", 8) || fstat(fd, &st) != 0) return 0;
  return dmabuf_identity((uint64_t)st.st_ino);
}

static struct rec *rec_add(struct conn *k, struct obj *target, uint16_t opcode, char policy, const uint32_t *words,
                           size_t nwords, const int *fds, int nfds) {
  struct rec *r = xcalloc(1, sizeof(*r));
  r->target = target;
  r->opcode = opcode;
  r->policy = policy;
  r->words = malloc(nwords * 4);
  memcpy(r->words, words, nwords * 4);
  r->nwords = nwords;
  for (int i = 0; i < nfds && i < MAX_REC_FDS; i++) {
    r->fds[i] = fcntl(fds[i], F_DUPFD_CLOEXEC, 64);
    r->inos[i] = fd_dmabuf_identity(fds[i]);
    r->nfds++;
  }
  r->prev = k->head.prev;
  r->next = &k->head;
  k->head.prev->next = r;
  k->head.prev = r;
  if (target) {
    r->onext = target->recs;
    target->recs = r;
  }
  return r;
}

/* ------------------------------------------------------------- wire */

struct parsed {
  uint32_t new_id;           // created object, 0 if none
  const char *new_iface;     // its interface
  uint32_t new_version;
  int nfds;
  uint32_t obj_at[16];       // word offsets of object arguments
  int obj_null[16];          // whether each may be null
  int nobj;
  uint32_t first_obj;        // value of the first object argument
  uint32_t new_at;           // word offset of the new_id
  uint32_t name_at;          // wl_registry.bind: offset of the global name
};

// Walks a message's arguments. Returns 0, or -1 when the message is malformed.
static int parse(const struct wlp_msg *m, const uint32_t *w, size_t nwords, struct parsed *p) {
  memset(p, 0, sizeof(*p));
  size_t at = 2;
  int ti = 0, nullable = 0;
  const char *bind_iface = NULL;
  for (const char *s = m->sig; *s; s++) {
    if (*s == '?') {
      nullable = 1;
      continue;
    }
    if (*s >= '0' && *s <= '9') continue;
    const char *type = m->types ? m->types[ti] : NULL;
    ti++;
    switch (*s) {
      case 'i':
      case 'u':
      case 'f':
        if (at >= nwords) return -1;
        at++;
        break;
      case 's':
      case 'a': {
        if (at >= nwords) return -1;
        uint32_t len = w[at];
        size_t words = (len + 3) / 4;
        if (*s == 's' && s[1] == 'u' && s[2] == 'n' && len) bind_iface = (const char *)&w[at + 1];
        at += 1 + words;
        if (at > nwords) return -1;
        break;
      }
      case 'o':
        if (at >= nwords) return -1;
        if (p->nobj < 16) {
          p->obj_at[p->nobj] = (uint32_t)at;
          p->obj_null[p->nobj++] = nullable;
        }
        if (!p->first_obj) p->first_obj = w[at];
        at++;
        break;
      case 'n':
        if (at >= nwords) return -1;
        p->new_id = w[at];
        p->new_at = (uint32_t)at;
        if (bind_iface) {
          p->new_iface = bind_iface;
          p->new_version = w[at - 1];
          p->name_at = (uint32_t)(at - 2 - (strlen(bind_iface) + 1 + 3) / 4 - 1);
        } else {
          p->new_iface = type;
        }
        at++;
        break;
      case 'h':
        p->nfds++;
        break;
    }
    nullable = 0;
  }
  return at == nwords ? 0 : -1;
}

static void side_queue(struct side *sd, const uint32_t *words, size_t nwords, const int *fds, int nfds) {
  struct chunk *c = sd->out_tail;
  if (!c || c->nfds + nfds > MAX_FDS_OUT || c->len > 65536 || c->off) {
    c = xcalloc(1, sizeof(*c));
    if (sd->out_tail) sd->out_tail->next = c;
    else sd->out = c;
    sd->out_tail = c;
  }
  if (c->len + nwords * 4 > c->cap) {
    c->cap = (c->len + nwords * 4) * 2 + 4096;
    c->data = realloc(c->data, c->cap);
  }
  memcpy(c->data + c->len, words, nwords * 4);
  c->len += nwords * 4;
  for (int i = 0; i < nfds; i++) c->fds[c->nfds++] = fcntl(fds[i], F_DUPFD_CLOEXEC, 64);
}

// Returns 0 when everything went out, 1 when the socket is full, -1 when it failed.
static int side_flush(struct side *sd) {
  while (sd->out) {
    struct chunk *c = sd->out;
    struct iovec iov = {c->data + c->off, c->len - c->off};
    char cbuf[CMSG_SPACE(sizeof(int) * MAX_FDS_OUT)];
    struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1};
    if (c->nfds && c->off == 0) {
      mh.msg_control = cbuf;
      mh.msg_controllen = CMSG_SPACE(sizeof(int) * (size_t)c->nfds);
      struct cmsghdr *cm = CMSG_FIRSTHDR(&mh);
      cm->cmsg_level = SOL_SOCKET;
      cm->cmsg_type = SCM_RIGHTS;
      cm->cmsg_len = CMSG_LEN(sizeof(int) * (size_t)c->nfds);
      memcpy(CMSG_DATA(cm), c->fds, sizeof(int) * (size_t)c->nfds);
    }
    ssize_t n = sendmsg(sd->fd, &mh, MSG_NOSIGNAL | MSG_DONTWAIT);
    if (n < 0) {
      if (errno == EAGAIN || errno == EINTR) return 1;
      return -1;
    }
    if (c->off == 0)
      for (int i = 0; i < c->nfds; i++) close(c->fds[i]);
    c->off += (size_t)n;
    if (c->off < c->len) return 1;
    sd->out = c->next;
    if (!sd->out) sd->out_tail = NULL;
    free(c->data);
    free(c);
  }
  return 0;
}

static void side_drop_output(struct side *sd) {
  while (sd->out) {
    struct chunk *c = sd->out;
    if (c->off == 0)
      for (int i = 0; i < c->nfds; i++) close(c->fds[i]);
    sd->out = c->next;
    free(c->data);
    free(c);
  }
  sd->out_tail = NULL;
}

// Reads what is there. Returns -1 at end of file or on an error.
static int side_read(struct side *sd) {
  if (sd->incap - sd->inlen < 65536) {
    sd->incap = sd->incap * 2 + 131072;
    sd->in = realloc(sd->in, sd->incap);
  }
  struct iovec iov = {sd->in + sd->inlen, sd->incap - sd->inlen};
  char cbuf[CMSG_SPACE(sizeof(int) * 64)];
  struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
  ssize_t n = recvmsg(sd->fd, &mh, MSG_CMSG_CLOEXEC | MSG_DONTWAIT);
  if (n == 0) return -1;
  if (n < 0) return errno == EAGAIN || errno == EINTR ? 0 : -1;
  for (struct cmsghdr *cm = CMSG_FIRSTHDR(&mh); cm; cm = CMSG_NXTHDR(&mh, cm)) {
    if (cm->cmsg_level != SOL_SOCKET || cm->cmsg_type != SCM_RIGHTS) continue;
    int count = (int)((cm->cmsg_len - CMSG_LEN(0)) / sizeof(int));
    int *f = (int *)CMSG_DATA(cm);
    for (int i = 0; i < count; i++) {
      if (sd->ninfds < 256) sd->infds[sd->ninfds++] = f[i];
      else close(f[i]);
    }
  }
  sd->inlen += (size_t)n;
  return 0;
}

static void side_take_fds(struct side *sd, int n, int *out) {
  for (int i = 0; i < n; i++) out[i] = i < sd->ninfds ? sd->infds[i] : -1;
  int took = n < sd->ninfds ? n : sd->ninfds;
  memmove(sd->infds, sd->infds + took, sizeof(int) * (size_t)(sd->ninfds - took));
  sd->ninfds -= took;
}

/* ------------------------------------------------- server-range id translation */

static uint32_t to_client(struct conn *k, uint32_t sid) {
  if (sid < SERVER_ID_START || !k->s2c) return sid;
  uint32_t i = sid - SERVER_ID_START;
  return i < k->ns2c && k->s2c[i] ? k->s2c[i] : sid;
}

static uint32_t to_server(struct conn *k, uint32_t cid) {
  if (cid < SERVER_ID_START || !k->c2s) return cid;
  uint32_t i = cid - SERVER_ID_START;
  return i < k->nc2s && k->c2s[i] ? k->c2s[i] : cid;
}

static void grow_map(uint32_t **m, uint32_t *n, uint32_t i) {
  if (i < *n) return;
  uint32_t nn = *n ? *n : 64;
  while (nn <= i) nn *= 2;
  *m = realloc(*m, nn * sizeof(**m));
  memset(*m + *n, 0, (nn - *n) * sizeof(**m));
  *n = nn;
}

// A server-created object after a reconnect: the client may still hold the id the new server picked.
static uint32_t map_server_new(struct conn *k, uint32_t sid) {
  if (k->generation <= 1) return sid;
  uint32_t cid = sid;
  struct obj *have = obj_get(k, sid);
  if (have && have->alive) {
    for (uint32_t i = 0;; i++) {
      struct obj *o = obj_get(k, SERVER_ID_START + i);
      if (!o || !o->alive) {
        int taken = 0;
        for (uint32_t j = 0; j < k->ns2c && !taken; j++) taken = k->s2c[j] == SERVER_ID_START + i;
        if (!taken) {
          cid = SERVER_ID_START + i;
          break;
        }
      }
    }
  }
  grow_map(&k->s2c, &k->ns2c, sid - SERVER_ID_START);
  grow_map(&k->c2s, &k->nc2s, cid - SERVER_ID_START);
  k->s2c[sid - SERVER_ID_START] = cid;
  k->c2s[cid - SERVER_ID_START] = sid;
  return cid;
}

/* ------------------------------------------------- client-range id translation */

// The lowest upstream id not in use, for the client's object cid (or RELAY_OWNED).
static uint32_t up_alloc(struct conn *k, uint32_t cid) {
  uint32_t u = k->u_hint > 2 ? k->u_hint : 2;
  while (u < k->nu2c && k->u2c[u]) u++;
  grow_map(&k->u2c, &k->nu2c, u);
  k->u2c[u] = cid;
  k->u_hint = u + 1;
  if (cid != RELAY_OWNED) {
    grow_map(&k->c2u, &k->nc2u, cid);
    k->c2u[cid] = u;
  }
  return u;
}

// The compositor deleted upstream id u: it may be handed out again. Returns the client id it stood for.
static uint32_t up_free(struct conn *k, uint32_t u) {
  if (u >= k->nu2c || !k->u2c[u]) return 0;
  uint32_t cid = k->u2c[u];
  k->u2c[u] = 0;
  if (cid != RELAY_OWNED && cid < k->nc2u && k->c2u[cid] == u) k->c2u[cid] = 0;
  if (u < k->u_hint) k->u_hint = u;
  return cid;
}

static int translating(const struct conn *k) { return k->generation > 1; }

// A client id as the compositor knows it, 0 if it does not.
static uint32_t up_of(struct conn *k, uint32_t cid) {
  if (!translating(k) || cid == 0) return cid;
  if (cid >= SERVER_ID_START) return to_server(k, cid);
  return cid < k->nc2u ? k->c2u[cid] : 0;
}

// An upstream id as the client knows it, 0 if it stands for none of the client's objects.
static uint32_t cl_of(struct conn *k, uint32_t u) {
  if (!translating(k) || u == 0) return u;
  if (u >= SERVER_ID_START) return to_client(k, u);
  uint32_t cid = u < k->nu2c ? k->u2c[u] : 0;
  return cid == RELAY_OWNED ? 0 : cid;
}

/* ------------------------------------------------------------- requests */

// A dma-buf is known by its inode number, which the kernel counts from one again after a restart: the buffers
// of a session saved before it and the ones made after it then share numbers, and a restore pairs the wrong
// ones. The number is kept together with the boot it belongs to.
static uint64_t dmabuf_identity(uint64_t ino) {
  char id[64];
  uint32_t boot = 2166136261u;
  int fd = open("/proc/sys/kernel/random/boot_id", O_RDONLY | O_CLOEXEC);
  ssize_t n = fd < 0 ? 0 : read(fd, id, sizeof(id));
  if (fd >= 0) close(fd);
  for (ssize_t i = 0; i < n; i++) boot = (boot ^ (uint8_t)id[i]) * 16777619u;
  return (ino & 0xffffffffULL) | ((uint64_t)boot << 32);
}

// A session restored from a snapshot keeps its own monotonic clock, apart from the kernel's by what a
// restore wrote to this file (tools/nativeguest/hook/clockshift.c). The compositor is outside the session
// and stamps frames with the kernel's clock: its times are moved onto the session's on their way in, or
// the client schedules its next frame as far ahead as the two clocks are apart.
static int64_t clock_shift_ns(void) {
  static int64_t shift;
  static struct timespec read_at;
  struct timespec now;
  clock_gettime(CLOCK_REALTIME, &now);
  if (now.tv_sec == read_at.tv_sec && (now.tv_nsec - read_at.tv_nsec) < 100000000L) return shift;
  read_at = now;
  int64_t both[2] = {0, 0};
  int fd = open("/tmp/.dd-clock-shift", O_RDONLY | O_CLOEXEC);
  if (fd >= 0) {
    if (read(fd, both, sizeof(both)) != (ssize_t)sizeof(both)) both[0] = 0;
    close(fd);
  }
  shift = both[0];
  return shift;
}

static const struct wlp_iface *iface_wl_display, *iface_wl_registry, *iface_wl_callback, *iface_wl_surface, *iface_wl_buffer,
    *iface_feedback, *iface_wl_keyboard, *iface_wl_pointer, *iface_wl_region;

static void client_destroyed(struct conn *k, struct obj *o) {
  o->alive = 0;
  if (o->id < SERVER_ID_START) o->awaiting_delete = 1;
  if (o->deps > 0) {
    o->zombie = 1;
  } else {
    drop_obj(k, o);
  }
}

static void queue_client(struct conn *k, uint32_t *w, size_t nwords, int *fds, int nfds);

// One request from the client: keeps what a replay needs and passes it on.
static void on_request(struct conn *k, uint32_t *w, size_t nwords, int *fds, int nfds) {
  uint32_t id = w[0], opcode = w[1] & 0xffff;
  struct obj *o = obj_get(k, id);
  if (!o || !o->iface || opcode >= (uint32_t)o->iface->nreq) {
    if (verbose) say("request %u on unknown object %u", opcode, id);
    side_queue(&k->s, w, nwords, fds, nfds);
    return;
  }
  const struct wlp_msg *m = &o->iface->req[opcode];
  struct parsed p;
  if (parse(m, w, nwords, &p) != 0) {
    say("malformed %s.%s", o->iface->name, m->name);
    side_queue(&k->s, w, nwords, fds, nfds);
    return;
  }
  // kept before a destructor below may free o
  const struct wlp_iface *oiface = o->iface;
  const char *iface_name = oiface->name;
  uint32_t attached = o->iface == iface_wl_surface && !strcmp(m->name, "attach") ? w[2] : 0;
  struct obj *made = NULL;
  if (p.new_id) {
    const struct wlp_iface *ni = p.new_iface ? wlp_find(p.new_iface) : NULL;
    made = obj_new(k, p.new_id, ni, p.new_version ? p.new_version : o->version, o);
    if (m->policy == 'T') made->pending = 1;
  }
  if (o->iface == iface_wl_surface && !strcmp(m->name, "attach")) o->attached = w[2];
  if (o->iface == iface_wl_surface && !strcmp(m->name, "commit") && o->attached) {
    struct obj *b = obj_get(k, o->attached);
    if (b && b->alive) b->busy = 1;
  }
  switch (m->policy) {
    case 'c':
      made->create = rec_add(k, o, (uint16_t)opcode, 'c', w, nwords, fds, nfds);
      made->create->made = made;
      break;
    case 'T':
      if (made) {
        // Not replayed, but it still counts against its parent until the server answers.
        made->parent = NULL;
        o->deps--;
        made->frame = o->iface == iface_wl_surface;
      }
      break;
    case 's': {
      uint32_t key = p.first_obj;
      for (struct rec *r = o->recs; r; r = r->onext)
        if (r->opcode == opcode && r->key == key && r->policy == 's') {
          rec_unlink(k, r);
          break;
        }
      struct rec *r = rec_add(k, o, (uint16_t)opcode, 's', w, nwords, fds, nfds);
      r->key = key;
      // The compositor copies a region when it is set (wl_surface.set_input_region): one destroyed
      // before the commit still has to be there when this is replayed.
      struct obj *region = key ? obj_get(k, key) : NULL;
      if (region && region->alive && region->iface == iface_wl_region) {
        r->held = region;
        region->deps++;
      }
      break;
    }
    case 'a':
      rec_add(k, o, (uint16_t)opcode, 'a', w, nwords, fds, nfds);
      break;
    case 'd':
      if (o->deps > 0) rec_add(k, o, (uint16_t)opcode, 'd', w, nwords, fds, nfds);
      break;
    default:
      break;
  }
  // A request that both destroys and creates (a creator's create) destroys its object after the new one
  // exists, so the new one already counts against it.
  if (m->destructor) client_destroyed(k, o);
  if (translating(k)) {
    // An object the new compositor never got (its creation was not replayed, as a buffer whose dma-buf
    // nobody made again) takes nothing there: the client is answered as if the compositor had let it go.
    uint32_t target = w[0];
    int known = (w[0] = up_of(k, w[0])) != 0;
    for (int i = 0; i < p.nobj; i++) {
      uint32_t a = w[p.obj_at[i]];
      if (a && !(w[p.obj_at[i]] = up_of(k, a)) && !p.obj_null[i]) known = 0;
    }
    if (!known) {
      static int dropped;
      if (verbose || dropped++ < 20) say("%s.%s dropped: the compositor does not have its objects", iface_name, m->name);
      if (attached && obj_get(k, attached) && !up_of(k, attached)) {
        uint32_t rel[2] = {attached, (8u << 16) | 0};  // wl_buffer.release
        queue_client(k, rel, 2, NULL, 0);
        struct obj *b = obj_get(k, attached);
        if (b) b->busy = 0;
      }
      if (m->destructor && target < SERVER_ID_START && !up_of(k, target)) {
        uint32_t del[3] = {1, (12u << 16) | 1, target};  // wl_display.delete_id
        queue_client(k, del, 3, NULL, 0);
        struct obj *d = obj_get(k, target);
        if (d && !d->alive) d->awaiting_delete = 0;
      }
      return;
    }
    if (p.new_id && p.new_id < SERVER_ID_START) w[p.new_at] = up_alloc(k, p.new_id);
    if (oiface == iface_wl_registry && p.new_id) {
      for (int i = 0; i < o->nglobs; i++)
        if (o->globs[i].cname == w[p.name_at]) {
          w[p.name_at] = o->globs[i].sname;
          break;
        }
    }
  }
  if (!k->s.dead && !k->replaying) side_queue(&k->s, w, nwords, fds, nfds);
}

static struct glob *glob_by(struct obj *reg, int server, uint32_t name) {
  for (int i = 0; i < reg->nglobs; i++)
    if ((server ? reg->globs[i].sname : reg->globs[i].cname) == name) return &reg->globs[i];
  return NULL;
}

static struct glob *glob_add(struct obj *reg, uint32_t cname, uint32_t sname, const char *iface) {
  reg->globs = realloc(reg->globs, sizeof(*reg->globs) * (size_t)(reg->nglobs + 1));
  struct glob *g = &reg->globs[reg->nglobs++];
  g->cname = cname;
  g->sname = sname;
  g->iface = strdup(iface);
  return g;
}

static uint32_t glob_fresh_cname(struct obj *reg) {
  uint32_t n = 1;
  for (int i = 0; i < reg->nglobs; i++)
    if (reg->globs[i].cname >= n) n = reg->globs[i].cname + 1;
  return n;
}

/* ------------------------------------------------------------- events */

static void queue_client(struct conn *k, uint32_t *w, size_t nwords, int *fds, int nfds) {
  side_queue(&k->c, w, nwords, fds, nfds);
}

static void on_event(struct conn *k, uint32_t *w, size_t nwords, int *fds, int nfds) {
  uint32_t id = cl_of(k, w[0]), opcode = w[1] & 0xffff;
  if (!id) return;  // for one of the relay's own objects
  w[0] = id;
  struct obj *o = obj_get(k, id);
  if (id == 1 && opcode == 0 && nwords >= 5) {
    struct obj *bad = obj_get(k, cl_of(k, w[2]));
    say("compositor error on %s#%u (upstream %u): code %u %.*s", bad && bad->iface ? bad->iface->name : "?", cl_of(k, w[2]),
        w[2], w[3], (int)((nwords - 5) * 4), (const char *)&w[5]);
  }
  if (id == 1 && opcode == 1 && nwords == 3) {  // wl_display.delete_id
    if (translating(k) && w[2] < SERVER_ID_START) {
      uint32_t c = up_free(k, w[2]);
      if (!c || c == RELAY_OWNED) return;
      w[2] = c;
    }
    struct obj *d = obj_get(k, w[2]);
    if (d && !d->alive) {
      d->awaiting_delete = 0;
      if (!d->zombie && !d->recs && !d->create) {
        struct obj **s = slot_of(k, d->id, 0);
        if (s && *s == d) *s = NULL;
        free(d);
      }
    } else if (d) {
      // Still alive for the client: the compositor destroyed it with an event (a callback's done, a
      // presentation feedback's presented or discarded).
      d->alive = 0;
      d->pending = 0;
      if (d->deps > 0) d->zombie = 1;
      else drop_obj(k, d);
    }
    queue_client(k, w, nwords, fds, nfds);
    return;
  }
  if (!o || !o->iface || opcode >= (uint32_t)o->iface->nev) {
    queue_client(k, w, nwords, fds, nfds);
    return;
  }
  const struct wlp_msg *m = &o->iface->ev[opcode];
  struct parsed p;
  if (parse(m, w, nwords, &p) == 0) {
    if (p.new_id) {
      uint32_t cid = map_server_new(k, p.new_id);
      w[p.new_at] = cid;
      obj_new(k, cid, p.new_iface ? wlp_find(p.new_iface) : NULL, o->version, NULL);
    }
    for (int i = 0; i < p.nobj; i++) w[p.obj_at[i]] = cl_of(k, w[p.obj_at[i]]);
    if (o->iface == iface_wl_callback || o->iface == iface_feedback) o->pending = 0;
    if (o->iface == iface_feedback && !strcmp(m->name, "presented") && nwords >= 5) {
      // The compositor's time, onto the clock a restored session keeps (see clock_shift_ns).
      int64_t at = (((int64_t)w[2] << 32) | w[3]) * 1000000000LL + w[4] + clock_shift_ns();
      if (at < 0) at = 0;
      w[2] = (uint32_t)((uint64_t)(at / 1000000000LL) >> 32);
      w[3] = (uint32_t)(at / 1000000000LL);
      w[4] = (uint32_t)(at % 1000000000LL);
    }
    if (o->iface == iface_wl_callback && o->frame && nwords >= 3) w[2] += (uint32_t)(clock_shift_ns() / 1000000LL);
    if (o->iface == iface_wl_buffer && !strcmp(m->name, "release")) o->busy = 0;
    if (o->iface == iface_wl_registry && !strcmp(m->name, "global")) {
      // a global without a message table would carry descriptors the relay cannot count: never offered
      if (!wlp_find((const char *)&w[4])) {
        say("not offering %s: no table for it", (const char *)&w[4]);
        return;
      }
      struct glob *g = glob_by(o, 1, w[2]);
      if (!g) g = glob_add(o, k->generation > 1 ? glob_fresh_cname(o) : w[2], w[2], (const char *)&w[4]);
      w[2] = g->cname;
    }
    if (o->iface == iface_wl_registry && !strcmp(m->name, "global_remove")) {
      struct glob *g = glob_by(o, 1, w[2]);
      if (g) {
        w[2] = g->cname;
        g->sname = 0;
      }
    }
  }
  queue_client(k, w, nwords, fds, nfds);
}

/* ------------------------------------------------------------- reconnecting */

static int connect_upstream(void) {
  const char *dir = getenv("XDG_RUNTIME_DIR");
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  if (upstream_path[0] == '/') snprintf(a.sun_path, sizeof(a.sun_path), "%s", upstream_path);
  else snprintf(a.sun_path, sizeof(a.sun_path), "%s/%s", dir ? dir : "/tmp", upstream_path);
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (s < 0 || connect(s, (struct sockaddr *)&a, sizeof(a)) != 0) {
    if (s >= 0) close(s);
    return -1;
  }
  return s;
}

static int broker_ask(uint64_t ino) {
  struct {
    uint32_t op, pad;
    uint64_t ino;
  } m = {2, 0, ino};
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  int n = snprintf(a.sun_path + 1, sizeof(a.sun_path) - 1, "ddsnap-vkbroker-%d", (int)getuid());
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (s < 0 || connect(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + (size_t)n)) != 0) {
    if (s >= 0) close(s);
    return -1;
  }
  struct timeval tv = {20, 0};
  setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
  int fd = -1;
  if (send(s, &m, sizeof(m), MSG_NOSIGNAL) == sizeof(m)) {
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct iovec iov = {&m, sizeof(m)};
    struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
    if (recvmsg(s, &mh, MSG_CMSG_CLOEXEC) == sizeof(m) && m.op == 1) {
      struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
      if (c && c->cmsg_type == SCM_RIGHTS) memcpy(&fd, CMSG_DATA(c), sizeof(int));
    }
  }
  close(s);
  return fd;
}

// Blocking write of one message to the new server during a replay; a server that takes nothing for five
// seconds fails the replay, so the other clients are served again.
static int replay_send(struct conn *k, const uint32_t *w, size_t nwords, const int *fds, int nfds) {
  side_queue(&k->s, w, nwords, fds, nfds);
  for (int stalled = 0;;) {
    int r = side_flush(&k->s);
    if (r <= 0) return r;
    struct pollfd p = {k->s.fd, POLLOUT, 0};
    if (poll(&p, 1, 1000) <= 0 && ++stalled >= 5) return -1;
  }
}

struct fresh {
  uint32_t name;
  char iface[64];
  int used;
};

// Reads the new server's events until the relay's own sync answers, noting globals and errors.
static int replay_roundtrip(struct conn *k, struct obj *registry, struct fresh *fresh, int *nfresh) {
  uint32_t sync_id = up_alloc(k, RELAY_OWNED);
  uint32_t registry_up = registry ? up_of(k, registry->id) : 0;
  uint32_t w[3] = {1, (12u << 16) | 0, sync_id};  // wl_display.sync
  if (replay_send(k, w, 3, NULL, 0) != 0) return -1;
  for (int rounds = 0; rounds < 500; rounds++) {
    size_t at = 0;
    while (k->s.inlen - at >= 8) {
      uint32_t *m = (uint32_t *)(k->s.in + at);
      uint32_t size = m[1] >> 16;
      if (size < 8 || k->s.inlen - at < size) break;
      uint32_t op = m[1] & 0xffff;
      if (m[0] == 1 && op == 0) say("compositor error on object %u: code %u %s", m[2], m[3], (const char *)&m[5]);
      // The client destroyed these long ago (a replayed destructor) or they were the relay's own.
      if (m[0] == 1 && op == 1 && size == 12) up_free(k, m[2]);
      if (m[0] == sync_id && op == 0) {
        k->s.inlen -= at + size;
        memmove(k->s.in, k->s.in + at + size, k->s.inlen);
        return 0;
      }
      if (registry && m[0] == registry_up && op == 0 && *nfresh < 128) {
        fresh[*nfresh].name = m[2];
        snprintf(fresh[*nfresh].iface, sizeof(fresh[0].iface), "%s", (const char *)&m[4]);
        fresh[(*nfresh)++].used = 0;
      }
      // Events for the relay's replay (configures, output and seat state, delete_id) are dropped:
      // the client already knows the state they describe. Focus is kept for afterwards.
      at += size;
      int drop[16];
      int nf = 0;
      const struct obj *o = obj_get(k, cl_of(k, m[0]));
      int focus = o && ((o->iface == iface_wl_keyboard && (op == 1 || op == 2 || op == 4)) ||
                        (o->iface == iface_wl_pointer && (op == 0 || op == 1)));
      if (focus && k->nfocus < (int)(sizeof(k->focus) / sizeof(k->focus[0]))) {
        uint32_t *copy = malloc(size);
        memcpy(copy, m, size);
        k->focus[k->nfocus++] = copy;
      }
      if (o && o->iface && op < (uint32_t)o->iface->nev) {
        struct parsed p;
        if (parse(&o->iface->ev[op], m, size / 4, &p) == 0) nf = p.nfds;
      }
      side_take_fds(&k->s, nf, drop);
      for (int i = 0; i < nf; i++)
        if (drop[i] >= 0) close(drop[i]);
    }
    memmove(k->s.in, k->s.in + at, k->s.inlen - at);
    k->s.inlen -= at;
    struct pollfd p = {k->s.fd, POLLIN, 0};
    if (poll(&p, 1, 100) > 0 && side_read(&k->s) != 0) return -1;
  }
  return -1;
}

// The new compositor numbers its globals itself: each global the client knows maps to the new one with
// the same interface, in the same order. Ones the client never heard of get names of their own, so a
// later global_remove for them still translates.
static void match_globals(struct conn *k, struct obj *reg) {
  static struct fresh fresh[128];
  int nfresh = 0;
  replay_roundtrip(k, reg, fresh, &nfresh);
  for (int i = 0; i < reg->nglobs; i++) {
    reg->globs[i].sname = 0;
    for (int j = 0; j < nfresh; j++)
      if (!fresh[j].used && !strcmp(fresh[j].iface, reg->globs[i].iface)) {
        reg->globs[i].sname = fresh[j].name;
        fresh[j].used = 1;
        break;
      }
  }
  for (int j = 0; j < nfresh; j++) {
    if (fresh[j].used) continue;
    struct glob *g = glob_add(reg, glob_fresh_cname(reg), fresh[j].name, fresh[j].iface);
    say("the new compositor also offers %s", g->iface);
  }
}

static void synth(struct conn *k, uint32_t id, uint32_t opcode, const uint32_t *args, int nargs) {
  uint32_t w[8];
  w[0] = id;
  w[1] = ((uint32_t)(8 + nargs * 4) << 16) | opcode;
  for (int i = 0; i < nargs; i++) w[2 + i] = args[i];
  queue_client(k, w, (size_t)(2 + nargs), NULL, 0);
}

// A replay that failed: what that compositor said is not passed on, and what the client still waits for
// stays for the next attempt.
static int replay_failed(struct conn *k) {
  k->replaying = 0;
  for (int i = 0; i < k->nfocus; i++) free(k->focus[i]);
  k->nfocus = 0;
  return -1;
}

// A frame callback's time, on the session's clock (see on_event). The relay runs under the native hook, so
// its own monotonic clock reads already carry the shift.
static uint32_t frame_time_ms(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (uint32_t)(((int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec) / 1000000LL);
}

static int replay(struct conn *k) {
  int s = connect_upstream();
  if (s < 0) return -1;
  fcntl(s, F_SETFL, O_NONBLOCK);
  side_drop_output(&k->s);
  for (int i = 0; i < k->s.ninfds; i++) close(k->s.infds[i]);
  k->s.ninfds = 0;
  k->s.inlen = 0;
  close(k->s.fd);
  k->s.fd = s;
  k->s.dead = 0;
  k->generation++;
  free(k->s2c);
  free(k->c2s);
  k->s2c = k->c2s = NULL;
  k->ns2c = k->nc2s = 0;
  free(k->c2u);
  free(k->u2c);
  k->c2u = k->u2c = NULL;
  k->nc2u = k->nu2c = 0;
  k->u_hint = 2;
  grow_map(&k->c2u, &k->nc2u, 1);
  grow_map(&k->u2c, &k->nu2c, 1);
  k->c2u[1] = k->u2c[1] = 1;  // wl_display
  k->replaying = 1;
  // Which objects exist on the new server so far, by client id.
  uint8_t *made = xcalloc(k->nobjs + 1, 1);
  made[1] = 1;
  int sent = 0, skipped = 0;
  for (struct rec *r = k->head.next; r != &k->head; r = r->next) {
    uint32_t *w = malloc(r->nwords * 4);
    memcpy(w, r->words, r->nwords * 4);
    const struct wlp_msg *m = &r->target->iface->req[r->opcode];
    struct parsed p;
    parse(m, w, r->nwords, &p);
    int ok = w[0] < k->nobjs && made[w[0]];
    for (int i = 0; i < p.nobj && ok; i++) {
      uint32_t a = w[p.obj_at[i]];
      if (!a || a >= SERVER_ID_START || (a < k->nobjs && made[a])) continue;
      if (p.obj_null[i]) w[p.obj_at[i]] = 0;
      else ok = 0;
    }
    if (ok && r->target->iface == iface_wl_registry && p.new_id) {
      struct glob *g = glob_by(r->target, 0, w[p.name_at]);
      if (!g || !g->sname) {
        say("the new compositor has no %s", (const char *)&w[p.name_at + 2]);
        ok = 0;
      } else {
        w[p.name_at] = g->sname;
      }
    }
    if (ok && r->nfds) {
      for (int i = 0; i < r->nfds; i++) {
        // Only a restore replaces the live descriptor with a placeholder. A compositor
        // reconnect can reuse it even though the broker still indexes it by the old inode.
        if (!r->inos[i] || fd_dmabuf_identity(r->fds[i]) == r->inos[i]) continue;
        int nfd = broker_ask(r->inos[i]);
        if (nfd < 0) {
          say("no new dma-buf for %llu", (unsigned long long)r->inos[i]);
          ok = 0;
          break;
        }
        close(r->fds[i]);
        r->fds[i] = nfd;
      }
    }
    if (ok) {
      uint32_t target = w[0];
      w[0] = up_of(k, w[0]);
      for (int i = 0; i < p.nobj; i++)
        if (w[p.obj_at[i]]) w[p.obj_at[i]] = up_of(k, w[p.obj_at[i]]);
      if (p.new_id && p.new_id < SERVER_ID_START) w[p.new_at] = up_alloc(k, p.new_id);
      if (replay_send(k, w, r->nwords, r->fds, r->nfds) != 0) {
        free(w);
        free(made);
        return replay_failed(k);
      }
      sent++;
      if (p.new_id && p.new_id < k->nobjs) made[p.new_id] = 1;
      if (m->destructor && target < k->nobjs) made[target] = 0;
      if (r->target->iface == iface_wl_display && r->made && r->made->iface == iface_wl_registry && r->made->alive)
        match_globals(k, r->made);
    } else {
      skipped++;
    }
    free(w);
  }
  free(made);
  if (replay_roundtrip(k, NULL, NULL, NULL) != 0) {
    say("reconnect: no answer from the compositor after %d requests", sent);
    return replay_failed(k);
  }
  // A retry still asks this broker for the saved identities. Only after the round trip
  // can the next checkpoint use the same buffer identities as the running clients.
  for (struct rec *r = k->head.next; r != &k->head; r = r->next)
    for (int i = 0; i < r->nfds; i++)
      if (r->inos[i]) {
        uint64_t ino = fd_dmabuf_identity(r->fds[i]);
        if (ino) r->inos[i] = ino;
      }
  k->replaying = 0;
  for (int i = 0; i < k->nfocus; i++) {
    on_event(k, k->focus[i], (k->focus[i][1] >> 16) / 4, NULL, 0);
    free(k->focus[i]);
  }
  if (k->nfocus) say("passed on %d keyboard and pointer focus events", k->nfocus);
  k->nfocus = 0;
  // Complete what the client was waiting for from the old compositor.
  uint32_t now = frame_time_ms(), serial = 0;
  int answered = 0, released = 0;
  for (uint32_t id = 1; id < k->nobjs; id++) {
    struct obj *o = k->objs[id];
    if (!o) continue;
    if (o->alive && o->pending) {
      if (o->iface == iface_wl_callback) synth(k, id, 0, o->frame ? &now : &serial, 1);
      else if (o->iface == iface_feedback) synth(k, id, 1, NULL, 0);  // discarded
      uint32_t del = id;
      synth(k, 1, 1, &del, 1);
      o->pending = 0;
      o->alive = 0;
      answered++;
    } else if (o->alive && o->iface == iface_wl_buffer && o->busy) {
      int shown = 0;
      for (uint32_t j = 1; j < k->nobjs && !shown; j++)
        shown = k->objs[j] && k->objs[j]->alive && k->objs[j]->iface == iface_wl_surface && k->objs[j]->attached == id;
      if (!shown) {
        synth(k, id, 0, NULL, 0);
        o->busy = 0;
        released++;
      }
    } else if (!o->alive && o->awaiting_delete) {
      uint32_t del = id;
      synth(k, 1, 1, &del, 1);
      o->awaiting_delete = 0;
    }
  }
  say("reconnected: %d requests replayed, %d skipped, %d callbacks answered, %d buffers released", sent, skipped, answered,
      released);
  return 0;
}

/* ------------------------------------------------------------- main loop */

static void conn_free(struct conn *k) {
  close(k->c.fd);
  if (k->s.fd >= 0) close(k->s.fd);
  side_drop_output(&k->c);
  side_drop_output(&k->s);
  for (int i = 0; i < k->c.ninfds; i++) close(k->c.infds[i]);
  for (int i = 0; i < k->s.ninfds; i++) close(k->s.infds[i]);
  for (int i = 0; i < k->nfocus; i++) free(k->focus[i]);
  while (k->head.next != &k->head) rec_unlink(NULL, k->head.next);
  for (uint32_t i = 0; i < k->nobjs; i++) free(k->objs[i]);
  for (uint32_t i = 0; i < k->nsobjs; i++) free(k->sobjs[i]);
  free(k->objs);
  free(k->sobjs);
  free(k->s2c);
  free(k->c2s);
  free(k->c2u);
  free(k->u2c);
  free(k->c.in);
  free(k->s.in);
  free(k);
}

static void dispatch(struct conn *k, struct side *from, int requests) {
  size_t at = 0;
  while (from->inlen - at >= 8) {
    uint32_t hdr[2];
    memcpy(hdr, from->in + at, 8);
    uint32_t size = hdr[1] >> 16;
    if (size < 8 || (size & 3)) {
      say("bad message size %u", size);
      from->dead = 1;
      return;
    }
    if (from->inlen - at < size) break;
    uint32_t *w = malloc(size);
    memcpy(w, from->in + at, size);
    // how many descriptors this message carries
    int nf = 0;
    struct obj *o = obj_get(k, requests ? w[0] : cl_of(k, w[0]));
    uint32_t op = w[1] & 0xffff;
    if (o && o->iface) {
      const struct wlp_msg *m = requests ? (op < (uint32_t)o->iface->nreq ? &o->iface->req[op] : NULL)
                                         : (op < (uint32_t)o->iface->nev ? &o->iface->ev[op] : NULL);
      struct parsed p;
      if (m && parse(m, w, size / 4, &p) == 0) nf = p.nfds;
    }
    // its bytes can arrive before its descriptors, which a later sendmsg carries: it waits for them
    if (nf > from->ninfds) {
      free(w);
      break;
    }
    at += size;
    int fds[16];
    side_take_fds(from, nf, fds);
    if (requests) on_request(k, w, size / 4, fds, nf);
    else on_event(k, w, size / 4, fds, nf);
    for (int i = 0; i < nf; i++)
      if (fds[i] >= 0) close(fds[i]);
    free(w);
  }
  memmove(from->in, from->in + at, from->inlen - at);
  from->inlen -= at;
}

// Let the host inspect the kernel credentials of this particular downstream connection.
// Replay always reconnects normally, without transferring a previous worker's authority.
static int connect_for_client(int client) {
  const char *enabled = getenv("GAMESCOPE_DROIDDECK_PRODUCER_ACQUIRE");
  const char *dir = getenv("XDG_RUNTIME_DIR");
  struct sockaddr_un addr = {.sun_family = AF_UNIX};
  if (!enabled || strcmp(enabled, "1") || !dir || strcmp(upstream_path, "wayland-0") ||
      snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/dd-frame", dir) >= (int)sizeof(addr.sun_path))
    return connect_upstream();
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair)) return connect_upstream();
  int broker = socket(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  int fds[] = {pair[1], client};
  struct iovec iov = {.iov_base = (void *)"F", .iov_len = 1};
  union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(fds))]; } ctrl = {0};
  struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1,
                       .msg_control = ctrl.bytes, .msg_controllen = sizeof(ctrl.bytes)};
  struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
  c->cmsg_level = SOL_SOCKET;
  c->cmsg_type = SCM_RIGHTS;
  c->cmsg_len = CMSG_LEN(sizeof(fds));
  memcpy(CMSG_DATA(c), fds, sizeof(fds));
  int sent = broker >= 0 && !connect(broker, (struct sockaddr *)&addr, sizeof(addr)) &&
             sendmsg(broker, &msg, MSG_NOSIGNAL) == 1;
  if (broker >= 0) close(broker);
  close(pair[1]);
  if (sent) return pair[0];
  close(pair[0]);
  return connect_upstream();
}

static void accept_client(int ls) {
  int c = accept4(ls, NULL, NULL, SOCK_CLOEXEC | SOCK_NONBLOCK);
  if (c < 0) return;
  int slot = -1;
  for (int i = 0; i < MAX_CLIENTS; i++)
    if (!conns[i]) slot = i;
  int s = slot >= 0 ? connect_for_client(c) : -1;
  if (s < 0) {
    say("no compositor to connect a client to");
    close(c);
    return;
  }
  fcntl(s, F_SETFL, O_NONBLOCK);
  struct conn *k = xcalloc(1, sizeof(*k));
  k->c.fd = c;
  k->s.fd = s;
  k->head.next = k->head.prev = &k->head;
  k->generation = 1;
  obj_new(k, 1, iface_wl_display, 1, NULL);
  conns[slot] = k;
  if (verbose) say("client %d connected", slot);
}

int main(int argc, char **argv) {
  if (argc < 2) {
    fprintf(stderr, "usage: ddwlrelay LISTEN_NAME [UPSTREAM_NAME]\n");
    return 2;
  }
  signal(SIGPIPE, SIG_IGN);
  verbose = getenv("DDWLRELAY_VERBOSE") != NULL;
  upstream_path = argc > 2 ? argv[2] : getenv("WAYLAND_DISPLAY");
  if (!upstream_path || !upstream_path[0]) upstream_path = "wayland-0";
  iface_wl_display = wlp_find("wl_display");
  iface_wl_registry = wlp_find("wl_registry");
  iface_wl_callback = wlp_find("wl_callback");
  iface_wl_surface = wlp_find("wl_surface");
  iface_wl_buffer = wlp_find("wl_buffer");
  iface_feedback = wlp_find("wp_presentation_feedback");
  iface_wl_keyboard = wlp_find("wl_keyboard");
  iface_wl_pointer = wlp_find("wl_pointer");
  iface_wl_region = wlp_find("wl_region");
  const char *dir = getenv("XDG_RUNTIME_DIR");
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  if (argv[1][0] == '/') snprintf(a.sun_path, sizeof(a.sun_path), "%s", argv[1]);
  else snprintf(a.sun_path, sizeof(a.sun_path), "%s/%s", dir ? dir : "/tmp", argv[1]);
  unlink(a.sun_path);
  int ls = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  if (ls < 0 || bind(ls, (struct sockaddr *)&a, sizeof(a)) != 0 || listen(ls, 16) != 0) {
    say("listen on %s: %s", a.sun_path, strerror(errno));
    return 1;
  }
  say("relaying %s to %s", a.sun_path, upstream_path);
  for (;;) {
    struct pollfd p[1 + 2 * MAX_CLIENTS];
    int n = 0, map[1 + 2 * MAX_CLIENTS];
    p[n] = (struct pollfd){ls, POLLIN, 0};
    map[n++] = -1;
    int lost = 0;
    for (int i = 0; i < MAX_CLIENTS; i++) {
      struct conn *k = conns[i];
      if (!k) continue;
      p[n] = (struct pollfd){k->c.fd, (short)(POLLIN | (k->c.out ? POLLOUT : 0)), 0};
      map[n++] = i * 2;
      if (k->s.dead) {
        lost = 1;
        continue;
      }
      p[n] = (struct pollfd){k->s.fd, (short)(POLLIN | (k->s.out ? POLLOUT : 0)), 0};
      map[n++] = i * 2 + 1;
    }
    poll(p, (nfds_t)n, lost ? 250 : -1);
    if (p[0].revents & POLLIN) accept_client(ls);
    for (int j = 1; j < n; j++) {
      struct conn *k = conns[map[j] / 2];
      if (!k) continue;
      struct side *sd = map[j] & 1 ? &k->s : &k->c;
      if (p[j].revents & (POLLIN | POLLHUP | POLLERR)) {
        if (side_read(sd) != 0) sd->dead = 1;
        else dispatch(k, sd, sd == &k->c);
      }
      if (p[j].revents & POLLOUT && side_flush(sd) < 0) sd->dead = 1;
    }
    for (int i = 0; i < MAX_CLIENTS; i++) {
      struct conn *k = conns[i];
      if (!k) continue;
      if (k->c.dead) {
        if (verbose) say("client %d left", i);
        conn_free(k);
        conns[i] = NULL;
        continue;
      }
      if (k->c.out) side_flush(&k->c);
      if (!k->s.dead && k->s.out && side_flush(&k->s) < 0) k->s.dead = 1;
      if (k->s.dead) {
        // The compositor went away: a restored session, or the app restarting it. Keep the client and
        // rebuild its connection once a compositor listens again.
        time_t now = time(NULL);
        if (!k->lost_at) {
          k->lost_at = now;
          say("lost the compositor; waiting for a new one");
        }
        if (replay(k) == 0) {
          k->lost_at = 0;
          side_flush(&k->c);
        } else {
          k->s.dead = 1;
          if (now - k->lost_at > 600) {
            say("no compositor for ten minutes; dropping the client");
            conn_free(k);
            conns[i] = NULL;
          }
        }
      }
    }
  }
}
