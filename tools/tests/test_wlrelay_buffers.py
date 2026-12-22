from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

RELAY = Path(__file__).resolve().parents[1] / "snapshot/wlrelay"

PROGRAM = r"""
#define _GNU_SOURCE
#include <sys/socket.h>
#include <unistd.h>
static ssize_t test_readlink(const char *, char *, size_t);
static int test_connect(int, const struct sockaddr *, socklen_t);
#define readlink test_readlink
#define connect test_connect
#define main relay_main
#include "wlrelay.c"
#undef main
#include <assert.h>
#include <sys/mman.h>

const struct wlp_iface *wlp_find(const char *name) { return NULL; }

static int broker = -1, compositor = -1, replacement, plain, fail;
static uint64_t identity(int fd) {
  struct stat st;
  assert(fstat(fd, &st) == 0);
  return dmabuf_identity(st.st_ino);
}

static ssize_t test_readlink(const char *path, char *buf, size_t size) {
  int fd;
  assert(sscanf(path, "/proc/self/fd/%d", &fd) == 1);
  const char *name = identity(fd) == identity(plain) ? "/memfd:plain" : "/dmabuf:test";
  assert(size >= strlen(name));
  memcpy(buf, name, strlen(name));
  return strlen(name);
}

static int test_connect(int fd, const struct sockaddr *addr, socklen_t len) {
  int pair[2];
  assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
  assert(dup2(pair[0], fd) == fd);
  close(pair[0]);
  if (((const struct sockaddr_un *)addr)->sun_path[0]) {
    compositor = pair[1];
    uint32_t done[] = {2, 12u << 16, 0};
    if (fail) assert(shutdown(compositor, SHUT_WR) == 0);
    else assert(write(compositor, done, sizeof(done)) == sizeof(done));
  } else {
    assert(broker == -1);
    broker = pair[1];
    struct side peer = {.fd = broker};
    uint32_t reply[] = {1, 0, 0, 0};
    side_queue(&peer, reply, 4, &replacement, 1);
    assert(side_flush(&peer) == 0);
  }
  return 0;
}

static void attempt(struct conn *k, struct rec *r, int before, int after, int reject) {
  replacement = after;
  fail = reject;
  assert(replay(k) == (reject ? -1 : 0));
  struct { uint32_t op, pad; uint64_t ino; } query;
  assert(read(broker, &query, sizeof(query)) == sizeof(query));
  assert(query.op == 2 && query.ino == identity(before));
  close(broker);
  broker = -1;
  close(compositor);
  assert(identity(r->fds[0]) == identity(after));
  assert(r->inos[0] == identity(reject ? before : after));
  assert(!r->inos[1] && identity(r->fds[1]) == identity(plain));
}

static void reconnect(struct conn *k, struct rec *r, int live) {
  assert(replay(k) == 0);
  assert(broker == -1);
  assert(r->inos[0] == identity(live) && identity(r->fds[0]) == identity(live));
  char control[CMSG_SPACE(2 * sizeof(int))];
  uint32_t words[2];
  struct iovec iov = {words, sizeof(words)};
  struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof(control)};
  assert(recvmsg(compositor, &msg, MSG_DONTWAIT) == sizeof(words));
  struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
  assert(c && c->cmsg_type == SCM_RIGHTS && c->cmsg_len == CMSG_LEN(2 * sizeof(int)));
  int fds[2];
  memcpy(fds, CMSG_DATA(c), sizeof(fds));
  assert(identity(fds[0]) == identity(live) && identity(fds[1]) == identity(plain));
  close(fds[0]);
  close(fds[1]);
  close(compositor);
}

int main(void) {
  int first = memfd_create("first", 0), second = memfd_create("second", 0), third = memfd_create("third", 0);
  plain = memfd_create("plain", 0);
  assert(first >= 0 && second >= 0 && third >= 0 && plain >= 0);
  upstream_path = "/test";
  struct conn *k = xcalloc(1, sizeof(*k));
  k->s.fd = k->c.fd = -1;
  k->s.incap = 65536;
  k->s.in = xcalloc(1, k->s.incap);
  k->head.next = k->head.prev = &k->head;
  struct wlp_msg request = {.sig = "hh"};
  struct wlp_iface iface = {.req = &request, .nreq = 1};
  struct obj *target = obj_new(k, 1, &iface, 1, NULL);
  uint32_t words[] = {1, 8u << 16};
  int fds[] = {first, plain};
  struct rec *r = rec_add(k, target, 0, 'a', words, 2, fds, 2);
  // A checkpoint replaces non-reopenable dma-buf descriptors with placeholders.
  assert(dup2(plain, r->fds[0]) == r->fds[0]);
  attempt(k, r, first, second, 1);
  attempt(k, r, first, second, 0);
  reconnect(k, r, second);
  assert(dup2(plain, r->fds[0]) == r->fds[0]);
  attempt(k, r, second, third, 0);
  reconnect(k, r, third);
  conn_free(k);
  close(first);
  close(second);
  close(third);
  close(plain);
  return 0;
}
"""


class WlrelayBufferTest(unittest.TestCase):
    def test_only_successful_replay_advances_the_dma_buf_identity(self):
        if sys.platform != "linux" or not shutil.which("cc"):
            self.skipTest("Linux host compiler required")
        with tempfile.TemporaryDirectory() as tmp:
            source = Path(tmp) / "buffers.c"
            source.write_text(PROGRAM)
            exe = source.with_suffix("")
            subprocess.run(["cc", "-O2", "-I", RELAY, source, "-o", exe], check=True)
            subprocess.run([exe], check=True, timeout=10)
