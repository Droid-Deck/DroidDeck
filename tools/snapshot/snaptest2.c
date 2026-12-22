// Two processes for checking ddsnap on a set: a pipe, a socket pair, an eventfd watched through epoll,
// a timerfd, shared anonymous memory, signals by pid and waitpid, all of which must survive a restore.
#define _GNU_SOURCE
#include <errno.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/timerfd.h>
#include <sys/wait.h>
#include <unistd.h>

static volatile sig_atomic_t usr1;
static void on_usr1(int sig) {
  (void)sig;
  usr1++;
}

int main(int argc, char **argv) {
  FILE *out = fopen(argc > 1 ? argv[1] : "/tmp/snaptest2.log", "a");
  if (!out) return 2;
  setvbuf(out, NULL, _IOLBF, 0);
  volatile long *shared = mmap(NULL, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  int pipefd[2], sv[2];
  pipe(pipefd);
  socketpair(AF_UNIX, SOCK_STREAM, 0, sv);
  int ev = eventfd(0, 0);
  signal(SIGUSR1, on_usr1);
  pid_t parent = getpid();
  pid_t child = fork();
  if (child == 0) {
    close(pipefd[1]);
    close(sv[0]);
    int ep = epoll_create1(0);
    struct epoll_event e = {.events = EPOLLIN, .data.u64 = 1};
    epoll_ctl(ep, EPOLL_CTL_ADD, ev, &e);
    e.data.u64 = 2;
    epoll_ctl(ep, EPOLL_CTL_ADD, pipefd[0], &e);
    e.data.u64 = 3;
    epoll_ctl(ep, EPOLL_CTL_ADD, sv[1], &e);
    long events = 0, msgs = 0, pings = 0;
    for (;;) {
      struct epoll_event got[4];
      int n = epoll_wait(ep, got, 4, 1000);
      for (int i = 0; i < n; i++) {
        char buf[256];
        if (got[i].data.u64 == 1) {
          uint64_t v;
          read(ev, &v, sizeof(v));
          events += (long)v;
        } else if (got[i].data.u64 == 2) {
          ssize_t r = read(pipefd[0], buf, sizeof(buf));
          if (r > 0) msgs++;
        } else {
          ssize_t r = read(sv[1], buf, sizeof(buf) - 1);
          if (r > 0) {
            pings++;
            write(sv[1], "pong", 4);
          }
        }
      }
      __atomic_add_fetch(shared, 1, __ATOMIC_RELAXED);
      if (getppid() != parent) {
        fprintf(out, "child: parent is %d, expected %d\n", getppid(), parent);
      }
      if (pings % 10 == 5) kill(getppid(), SIGUSR1);
      if (pings % 20 == 0 && pings) fprintf(out, "child %d events %ld msgs %ld pings %ld\n", getpid(), events, msgs, pings);
    }
  }
  close(pipefd[0]);
  close(sv[1]);
  int tfd = timerfd_create(CLOCK_MONOTONIC, 0);
  struct itimerspec its = {{0, 100000000}, {0, 100000000}};
  timerfd_settime(tfd, 0, &its, NULL);
  long ticks = 0, pongs = 0;
  for (;;) {
    uint64_t expirations;
    if (read(tfd, &expirations, sizeof(expirations)) != sizeof(expirations)) continue;
    ticks++;
    uint64_t one = 1;
    write(ev, &one, sizeof(one));
    dprintf(pipefd[1], "msg %ld\n", ticks);
    write(sv[0], "ping", 4);
    char buf[16];
    if (read(sv[0], buf, sizeof(buf)) > 0) pongs++;
    int status;
    pid_t w = waitpid(child, &status, WNOHANG);
    if (ticks % 10 == 0)
      fprintf(out, "parent %d child %d tick %ld pongs %ld usr1 %d shared %ld wait %d\n", getpid(), child, ticks, pongs,
              (int)usr1, *shared, (int)w);
  }
}
