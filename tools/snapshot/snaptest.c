// A process for checking ddsnap: threads that block in futexes and sleep, a deep call stack with signed
// return addresses, TLS, heap and a log file that must all continue after a restore.
#define _GNU_SOURCE
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t turn = PTHREAD_COND_INITIALIZER;
static long ball;
static unsigned char *heap;
static size_t heap_size = 64 << 20;
static __thread long local_count;
static FILE *out;

static uint32_t sum(void) {
  uint64_t s = 0;
  const uint64_t *words = (const uint64_t *)heap;
  for (size_t i = 0; i < heap_size / sizeof(*words); i++) s = s * 31 + words[i];
  return (uint32_t)(s ^ s >> 32);
}

static void nap(long ms) {
  struct timespec t = {ms / 1000, ms % 1000 * 1000000};
  nanosleep(&t, NULL);
}

__attribute__((noinline)) static long deep(int n, long acc) {
  if (n == 0) {
    for (;;) {
      nap(50);
      if (__atomic_load_n(&ball, __ATOMIC_RELAXED) % 1000 == 999) break;
    }
    return acc;
  }
  volatile long keep = deep(n - 1, acc + n);
  return keep;
}

static void *deep_thread(void *arg) {
  (void)arg;
  for (;;) {
    long r = deep(200, 0);
    pthread_mutex_lock(&lock);
    fprintf(out, "deep returned %ld\n", r);
    fflush(out);
    pthread_mutex_unlock(&lock);
    while (__atomic_load_n(&ball, __ATOMIC_RELAXED) % 1000 == 999) nap(10);
  }
  return NULL;
}

static void *player(void *arg) {
  long me = (long)arg;
  for (;;) {
    pthread_mutex_lock(&lock);
    while (ball % 2 != me) pthread_cond_wait(&turn, &lock);
    __atomic_fetch_add(&ball, 1, __ATOMIC_RELAXED);  // deep() polls it without the lock
    local_count++;
    pthread_cond_broadcast(&turn);
    pthread_mutex_unlock(&lock);
    if (local_count % 50 == 0) nap(1);
  }
  return NULL;
}

int main(int argc, char **argv) {
  out = fopen(argc > 1 ? argv[1] : "/tmp/snaptest.log", "a");
  if (!out) return 2;
  heap = malloc(heap_size);
  for (size_t i = 0; i < heap_size; i++) heap[i] = (unsigned char)(i * 2654435761u >> 11);
  uint32_t expect = sum();
  pthread_t t[3];
  pthread_create(&t[0], NULL, player, (void *)0L);
  pthread_create(&t[1], NULL, player, (void *)1L);
  pthread_create(&t[2], NULL, deep_thread, NULL);
  for (long tick = 0;; tick++) {
    nap(200);
    uint32_t now = sum();
    pthread_mutex_lock(&lock);
    fprintf(out, "tick %ld pid %d ball %ld heap %s\n", tick, getpid(), ball, now == expect ? "ok" : "CORRUPT");
    fflush(out);
    pthread_mutex_unlock(&lock);
  }
}
