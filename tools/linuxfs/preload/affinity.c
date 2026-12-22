// The kernel leaves cores Android has parked for the moment out of its answer to sched_getaffinity. Wine's
// server gives a game's first thread that answer back as its cores, and every later thread takes them over:
// the game would stay off the cores that happened to be parked when it started, often the fastest ones.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#ifndef CPUS_ONLINE
#define CPUS_ONLINE "/sys/devices/system/cpu/online"
#endif

long dd_pid_arg(long pid) __attribute__((visibility("hidden")));

static void read_cpus(const char *path, const char *field, cpu_set_t *cpus) {
  char text[8192];
  size_t have = 0;
  ssize_t n;
  CPU_ZERO(cpus);
  const int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return;
  while (have < sizeof(text) - 1 && ((n = read(fd, text + have, sizeof(text) - 1 - have)) > 0 || (n < 0 && errno == EINTR)))
    if (n > 0) have += (size_t)n;
  close(fd);
  text[have] = 0;
  const char *at = strstr(text, field);
  if (!at) return;
  at += strlen(field);
  while (*at == ' ' || *at == '\t') at++;
  while (*at >= '0' && *at <= '9') {
    char *end;
    unsigned long first = strtoul(at, &end, 10), last = first;
    if (*end == '-') last = strtoul(end + 1, &end, 10);
    for (; first <= last && first < CPU_SETSIZE; first++) CPU_SET(first, cpus);
    if (*end != ',') return;
    at = end + 1;
  }
}

int sched_getaffinity(pid_t pid, size_t size, cpu_set_t *set) {
  static __typeof__(&sched_getaffinity) next;
  if (!next) next = (__typeof__(&sched_getaffinity))dlsym(RTLD_NEXT, "sched_getaffinity");
  const long real = dd_pid_arg(pid);
  const int r = next((pid_t)real, size, set);
  if (r != 0) return r;
  const int saved = errno;
  char path[48] = "/proc/thread-self/status";
  cpu_set_t allowed, online;
  // The hook translates /proc/<pid> once more, but not behind a dot.
  if (real > 0) snprintf(path, sizeof(path), "/proc/./%ld/status", real);
  read_cpus(path, "\nCpus_allowed_list:", &allowed);
  read_cpus(CPUS_ONLINE, "", &online);
  for (size_t cpu = 0; cpu < CPU_SETSIZE && cpu < size * 8; cpu++)
    if (CPU_ISSET(cpu, &allowed) && CPU_ISSET(cpu, &online)) CPU_SET_S(cpu, size, set);
  errno = saved;
  return r;
}
