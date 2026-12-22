#define _GNU_SOURCE
#include <setjmp.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

struct split {
  const char *name;
  unsigned char bytes[3];
  size_t size;
};

static const struct split splits[] = {
  {"vex2", {0xc5, 0xe4}, 2},
  {"vex3", {0xc4, 0xc1, 0x7c}, 3},
  {"rex", {0x48, 0x8b}, 2},
  {"nop", {0x90}, 1},
};

static sigjmp_buf back;
static volatile uintptr_t fault;

static void on_segv(int sig, siginfo_t *si, void *ctx) {
  (void)sig;
  (void)ctx;
  fault = (uintptr_t)si->si_addr;
  siglongjmp(back, 1);
}

int main(void) {
  long page = sysconf(_SC_PAGESIZE);
  unsigned char *code = mmap(NULL, 2 * page, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (code == MAP_FAILED) {
    perror("mmap");
    return 2;
  }
  struct sigaction sa;
  memset(&sa, 0, sizeof(sa));
  sa.sa_sigaction = on_segv;
  sa.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &sa, NULL);
  int ok = 1;
  for (size_t i = 0; i < sizeof(splits) / sizeof(splits[0]); i++) {
    const struct split *split = &splits[i];
    unsigned char *start = code + page - split->size;
    mprotect(code, 2 * page, PROT_READ | PROT_WRITE);
    memcpy(start, split->bytes, split->size);
    mprotect(code, page, PROT_READ | PROT_EXEC);
    mprotect(code + page, page, PROT_NONE);
    fault = 0;
    if (!sigsetjmp(back, 1)) {
      ((void (*)(void))start)();
    }
    long offset = (long)(fault - (uintptr_t)start);
    printf("%s %ld\n", split->name, offset);
    ok &= offset == (long)split->size;
  }
  return ok ? 0 : 1;
}
