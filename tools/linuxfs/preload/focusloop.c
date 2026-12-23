#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/uio.h>
#include <time.h>

// The Steam client asks for the input focus again some 100 ms after one of its views got it, even when the
// focus has moved to another view since. Two views focused within that time then take it from each other
// hundreds of times a second for as long as the client runs, and its interface, which handles every one of
// those changes, stops answering: a black screen after a game. Once two views have traded the focus this
// often this fast, the requests are sent as X11's NoOperation until they stop coming. They are not left out,
// because Chromium counts the requests it sent.

#define FOCUS_SOON_MS 200
#define FOCUS_TRADES 6

#define X_SET_INPUT_FOCUS 42
#define X_NO_OPERATION 127
#define XCB_RAW 2

typedef struct {
  size_t count;
  void *ext;
  uint8_t opcode;
  uint8_t isvoid;
} xcb_request;

typedef unsigned int (*send_request_fn)(void *, int, struct iovec *, const xcb_request *);

struct dd_focus {
  uint32_t now, before;
  int64_t at;
  int trades;
};

void *dd_real_sym(const char *name, const char *const *libs);

static const char *const xcb_libs[] = {"libxcb.so.1", NULL};

__attribute__((visibility("hidden")))
int dd_focus_loops(struct dd_focus *f, uint32_t window, int64_t ms) {
  if (window == f->now) return 0;
  if (window != f->before || ms - f->at >= FOCUS_SOON_MS) f->trades = 0;
  else if (f->trades <= FOCUS_TRADES) f->trades++;
  f->at = ms;
  if (f->trades > FOCUS_TRADES) return 1;
  f->before = f->now;
  f->now = window;
  return 0;
}

static int steam_client(void) {
  static int cached = -1;
  if (cached < 0) cached = !strcmp(program_invocation_short_name, "steamwebhelper");
  return cached;
}

unsigned int xcb_send_request(void *connection, int flags, struct iovec *vector, const xcb_request *request) {
  static send_request_fn real;
  if (!real) real = (send_request_fn)dd_real_sym("xcb_send_request", xcb_libs);
  if (!real) return 0;
  const uint8_t *bytes = vector && request && request->count == 1 ? vector[0].iov_base : NULL;
  if (!(flags & XCB_RAW) || !bytes || vector[0].iov_len != 12 || bytes[0] != X_SET_INPUT_FOCUS || !steam_client())
    return real(connection, flags, vector, request);

  static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
  static struct dd_focus focus;
  uint32_t window;
  struct timespec now;
  memcpy(&window, bytes + 4, sizeof window);
  clock_gettime(CLOCK_MONOTONIC, &now);
  pthread_mutex_lock(&lock);
  int was = focus.trades;
  int loops = dd_focus_loops(&focus, window, (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000);
  pthread_mutex_unlock(&lock);
  if (!loops) return real(connection, flags, vector, request);

  static int said;
  if (was <= FOCUS_TRADES && said++ < 20)
    fprintf(stderr, "== steam: two of its views kept taking the focus from each other, left it with 0x%x\n", focus.now);
  uint8_t nothing[12] = {X_NO_OPERATION, 0, 3, 0};
  // xcb writes to the two entries before the ones it is given
  struct iovec parts[3] = {{0}};
  parts[2].iov_base = nothing;
  parts[2].iov_len = sizeof nothing;
  return real(connection, flags, parts + 2, request);
}
