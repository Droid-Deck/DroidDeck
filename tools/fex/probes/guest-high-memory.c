#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/uio.h>
#include <unistd.h>

#define HIGH ((uintptr_t)0x7e0000000000ULL)
#define ALIAS ((uintptr_t)0x7e0000100000ULL)
#define THREADS 4
#define ITERS 200000

static volatile uint64_t *counter;
static volatile uint64_t *cas;
static int fails;

static void check(const char *name, int ok) {
  printf("%s %s\n", ok ? "PASS" : "FAIL", name);
  if (!ok) fails++;
}

static void *worker(void *arg) {
  (void)arg;
  for (int i = 0; i < ITERS; i++) {
    __atomic_fetch_add(counter, 1, __ATOMIC_SEQ_CST);
    uint64_t old = __atomic_load_n(cas, __ATOMIC_RELAXED);
    while (!__atomic_compare_exchange_n(cas, &old, old + 1, 0, __ATOMIC_SEQ_CST, __ATOMIC_RELAXED)) {
    }
  }
  return NULL;
}

int main(void) {
  alarm(60);
  uint8_t *high = mmap((void *)HIGH, 65536, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  if (high == MAP_FAILED) {
    printf("NOTCLAIMED errno=%d\n", errno);
    return 0;
  }
  check("fixed-high-map", high == (uint8_t *)HIGH);
  memset(high, 0x5a, 65536);
  check("load-store", high[100] == 0x5a && high[65535] == 0x5a);

  counter = (uint64_t *)(high + 64);
  cas = (uint64_t *)(high + 128);
  *counter = 0;
  *cas = 0;
  pthread_t t[THREADS];
  for (int i = 0; i < THREADS; i++) pthread_create(&t[i], NULL, worker, NULL);
  for (int i = 0; i < THREADS; i++) pthread_join(t[i], NULL);
  check("atomic-add", *counter == (uint64_t)THREADS * ITERS);
  check("atomic-cmpxchg", *cas == (uint64_t)THREADS * ITERS);

  int p[2];
  check("pipe", pipe(p) == 0);
  memcpy(high + 4096, "hello ", 6);
  memcpy(high + 8192, "world", 5);
  struct iovec out[2] = {{high + 4096, 6}, {high + 8192, 5}};
  ssize_t w = writev(p[1], out, 2);
  memset(high + 12288, 0, 64);
  struct iovec in[2] = {{high + 12288, 3}, {high + 12291, 8}};
  ssize_t r = w == 11 ? readv(p[0], in, 2) : -1;
  check("writev-readv", w == 11 && r == 11 && memcmp(high + 12288, "hello world", 11) == 0);

  int wrote = write(p[1], "abcdef", 6) == 6;
  check("write", wrote);
  check("read", wrote && read(p[0], high + 20000, 6) == 6 && memcmp(high + 20000, "abcdef", 6) == 0);

  high[30000] = 7;
  check("madvise-dontneed", madvise(high + 28672, 4096, MADV_DONTNEED) == 0 && high[30000] == 0);

  int fd = memfd_create("code", 0);
  check("memfd", fd >= 0 && ftruncate(fd, 4096) == 0);
  static const uint8_t code[] = {0xb8, 0x01, 0x00, 0x00, 0x00, 0xc3};
  check("pwrite", pwrite(fd, code, sizeof code, 0) == (ssize_t)sizeof code);
  uint8_t *low = mmap(NULL, 4096, PROT_READ | PROT_EXEC, MAP_SHARED, fd, 0);
  uint8_t *alias = mmap((void *)ALIAS, 4096, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_FIXED, fd, 0);
  check("alias-map", low != MAP_FAILED && alias == (uint8_t *)ALIAS);
  int (*fn)(void) = (int (*)(void))low;
  int before = fn();
  alias[1] = 2;
  __atomic_thread_fence(__ATOMIC_SEQ_CST);
  int after = fn();
  printf("alias before=%d after=%d\n", before, after);
  check("smc-through-high-alias", before == 1 && after == 2);

  printf("%s\n", fails ? "RESULT FAIL" : "RESULT PASS");
  return fails != 0;
}
