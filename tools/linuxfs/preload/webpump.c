#define _GNU_SOURCE
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/stat.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

// Steam's browser process runs a frame task on the CEF UI thread that pumps SDL's X11 events, drains the queue Steam's IPC thread fills, and re-posts itself every 1000 / max(refresh, 60) ms whether or not anything happened. After a second with no SDL event and no queue push the task is held: a push runs it at once, traffic on SDL's X11 connection runs it at the stock cadence, and otherwise it runs four times a second.

// Only steamwebhelper's own imports are redirected: every Steam library and every game that loads steamclient.so also calls TSQueueBase_Push, often from a library outside the global symbol scope.


#if defined(__aarch64__)
typedef struct dd_cef_task dd_cef_task;
typedef int (*dd_post_delayed_fn)(int, dd_cef_task *, int64_t);
typedef int (*dd_post_fn)(int, dd_cef_task *);
typedef void (*dd_push_fn)(void *, void *);
typedef bool (*dd_sdl_watch)(void *, void *);

enum { CEF_UI_THREAD = 0, LEARN_POSTS = 32, SDL_EVENT_POLL_SENTINEL = 0x7f00 };

static const int64_t idle_after_ns = 1000000000LL;
static int64_t idle_delay_ns = 250000000LL;
static int state; /* 0 not started, 2 starting, 1 pacing, -1 off */
static uintptr_t pump_site, candidate_site;
static int candidate_posts;
static dd_post_delayed_fn real_post_delayed;
static dd_post_fn real_post;
static dd_push_fn real_push;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_mutex_t learn_lock = PTHREAD_MUTEX_INITIALIZER;
static dd_cef_task *held;
static int holding, kick_fd = -1, x_fd = -1, x_seen;
static int64_t due_ns, interval_ns, last_run_ns, last_activity_ns;
static const char *stats_path;
static long st_ticks, st_held, st_push, st_x, st_time, st_events;
typedef struct { long ticks, held, push, x, time, events; } stats_snapshot;
enum { STATS_QUEUE_CAPACITY = 4 };
static stats_snapshot stats_queue[STATS_QUEUE_CAPACITY];
static unsigned stats_head, stats_count;
static pthread_mutex_t stats_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t stats_cv = PTHREAD_COND_INITIALIZER;

static int64_t now_ns(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void kick(void) {
  uint64_t one = 1;
  if (write(kick_fd, &one, sizeof one) < 0) {}
}

static void activity(void) { __atomic_store_n(&last_activity_ns, now_ns(), __ATOMIC_SEQ_CST); }

static int browser_process(void) {
  char exe[4096];
  ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
  if (n <= 0) return 0;
  exe[n] = 0;
  const char *base = strrchr(exe, '/');
  if (strcmp(base ? base + 1 : exe, "steamwebhelper")) return 0;
  FILE *f = fopen("/proc/self/cmdline", "r");
  if (!f) return 0;
  char arg[8];
  int c, len = 0, child = 0;
  while ((c = fgetc(f)) != EOF) {
    if (c) {
      if (len < (int)sizeof arg) arg[len++] = (char)c;
      continue;
    }
    if (len == (int)sizeof arg && !memcmp(arg, "--type=", 7)) child = 1;
    len = 0;
  }
  fclose(f);
  return !child;
}

static bool sdl_event(void *userdata, void *event) {
  (void)userdata;
  if (*(uint32_t *)event != SDL_EVENT_POLL_SENTINEL) {
    activity();
    if (__atomic_load_n(&stats_path, __ATOMIC_ACQUIRE)) __atomic_fetch_add(&st_events, 1, __ATOMIC_RELAXED);
  }
  return true;
}

/* SDL keeps its own X11 connection, which CEF's message loop never polls. */
static int sdl_x11_fd(void) {
  void **(*get_windows)(int *) = (void **(*)(int *))dlsym(RTLD_DEFAULT, "SDL_GetWindows");
  uint32_t (*window_props)(void *) = (uint32_t (*)(void *))dlsym(RTLD_DEFAULT, "SDL_GetWindowProperties");
  void *(*pointer_prop)(uint32_t, const char *, void *) =
      (void *(*)(uint32_t, const char *, void *))dlsym(RTLD_DEFAULT, "SDL_GetPointerProperty");
  void (*sdl_free)(void *) = (void (*)(void *))dlsym(RTLD_DEFAULT, "SDL_free");
  bool (*add_watch)(dd_sdl_watch, void *) = (bool (*)(dd_sdl_watch, void *))dlsym(RTLD_DEFAULT, "SDL_AddEventWatch");
  int (*connection)(void *) = (int (*)(void *))dlsym(RTLD_DEFAULT, "XConnectionNumber");
  if (!get_windows || !window_props || !pointer_prop || !sdl_free || !add_watch || !connection) return -1;
  int count = 0, fd = -1;
  void **windows = get_windows(&count);
  for (int i = 0; windows && i < count && fd < 0; i++) {
    void *display = pointer_prop(window_props(windows[i]), "SDL.window.x11.display", NULL);
    if (display) fd = connection(display);
  }
  sdl_free(windows);
  if (fd >= 0 && !add_watch(sdl_event, NULL)) return -1;
  return fd;
}

/* Queue a snapshot without waiting; a full or contended queue drops this update. */
static void queue_stats(void) {
  stats_snapshot snapshot;
  pthread_mutex_lock(&lock);
  snapshot.ticks = st_ticks;
  snapshot.held = st_held;
  snapshot.push = st_push;
  snapshot.x = st_x;
  snapshot.time = st_time;
  snapshot.events = __atomic_load_n(&st_events, __ATOMIC_RELAXED);
  pthread_mutex_unlock(&lock);

  if (pthread_mutex_trylock(&stats_lock)) return;
  if (stats_count < STATS_QUEUE_CAPACITY) {
    unsigned tail = (stats_head + stats_count) % STATS_QUEUE_CAPACITY;
    stats_queue[tail] = snapshot;
    stats_count++;
    pthread_cond_signal(&stats_cv);
  }
  pthread_mutex_unlock(&stats_lock);
}

/* Filesystem access and formatting happen only on this dedicated writer. */
static void *stats_writer(void *arg) {
  (void)arg;
  /* A FIFO reader that goes away turns a write into EPIPE here rather than a SIGPIPE for the browser. */
  sigset_t pipe_signal;
  sigemptyset(&pipe_signal);
  sigaddset(&pipe_signal, SIGPIPE);
  pthread_sigmask(SIG_BLOCK, &pipe_signal, NULL);
  int regular_fd = -1;
  for (;;) {
    pthread_mutex_lock(&stats_lock);
    while (!stats_count) pthread_cond_wait(&stats_cv, &stats_lock);
    stats_snapshot snapshot = stats_queue[stats_head];
    stats_head = (stats_head + 1) % STATS_QUEUE_CAPACITY;
    stats_count--;
    pthread_mutex_unlock(&stats_lock);

    int fd = regular_fd;
    if (fd < 0) {
      const char *path = __atomic_load_n(&stats_path, __ATOMIC_ACQUIRE);
      if (!path) continue;
      fd = open(path, O_WRONLY | O_CREAT | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW, 0644);
      if (fd < 0) continue;
      struct stat st;
      if (fstat(fd, &st) || (!S_ISREG(st.st_mode) && !S_ISFIFO(st.st_mode))) {
        close(fd);
        continue;
      }
      if (S_ISREG(st.st_mode)) {
        /* The file is a current snapshot, not an append-only history. */
        if (ftruncate(fd, 0)) {
          close(fd);
          continue;
        }
        regular_fd = fd;
      }
    }
    bool retained = fd == regular_fd;
    if (retained && (lseek(fd, 0, SEEK_SET) < 0 || ftruncate(fd, 0))) {
      close(regular_fd);
      regular_fd = -1;
      continue;
    }
    if (dprintf(fd, "ticks %ld held %ld by_push %ld by_x %ld by_time %ld sdl_events %ld\n",
                snapshot.ticks, snapshot.held, snapshot.push, snapshot.x, snapshot.time, snapshot.events) < 0) {
      if (retained) {
        close(regular_fd);
        regular_fd = -1;
      } else {
        close(fd);
      }
      continue;
    }
    if (!retained) close(fd);
  }
  return NULL;
}

/* Data on SDL's connection may be a reply for another thread or input; one tick finds out. */
static void x_traffic_locked(int64_t now) {
  if (!held || x_seen) return;
  x_seen = 1;
  int64_t paced = last_run_ns + interval_ns;
  if (paced < due_ns) due_ns = paced > now ? paced : now;
}

static void *pacer(void *arg) {
  (void)arg;
  int64_t next_stats = now_ns();
  for (;;) {
    pthread_mutex_lock(&lock);
    int timeout = -1, watch_x = held && !x_seen;
    if (held) {
      int64_t left = due_ns - now_ns();
      timeout = left <= 0 ? 0 : (int)((left + 999999) / 1000000);
    }
    pthread_mutex_unlock(&lock);
    if (__atomic_load_n(&stats_path, __ATOMIC_ACQUIRE) && (timeout < 0 || timeout > 10000)) timeout = 10000;
    int watched_x_fd = __atomic_load_n(&x_fd, __ATOMIC_ACQUIRE);
    struct pollfd fds[2] = {{kick_fd, POLLIN, 0}, {watched_x_fd, POLLIN, 0}};
    if (poll(fds, watch_x ? 2 : 1, timeout) < 0) continue;
    if (fds[0].revents & POLLIN) {
      uint64_t v;
      if (read(kick_fd, &v, sizeof v) < 0) {}
    }
    int64_t now = now_ns();
    dd_cef_task *ready = NULL;
    pthread_mutex_lock(&lock);
    if (watch_x && fds[1].revents) x_traffic_locked(now);
    if (held && now >= due_ns) {
      if (!due_ns) st_push++;
      else if (x_seen) st_x++;
      else st_time++;
      ready = held;
      held = NULL;
      last_run_ns = now;
      __atomic_store_n(&holding, 0, __ATOMIC_SEQ_CST);
    }
    pthread_mutex_unlock(&lock);
    if (ready) real_post(CEF_UI_THREAD, ready);
    if (__atomic_load_n(&stats_path, __ATOMIC_ACQUIRE) && now >= next_stats) {
      queue_stats();
      next_stats = now + 10000000000LL;
    }
  }
  return NULL;
}

static int start(void) {
  kick_fd = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
  if (kick_fd < 0) return -1;
  pthread_t thread;
  if (pthread_create(&thread, NULL, pacer, NULL)) {
    close(kick_fd);
    kick_fd = -1;
    return -1;
  }
  pthread_detach(thread);
  if (__atomic_load_n(&stats_path, __ATOMIC_ACQUIRE)) {
    pthread_t writer;
    if (pthread_create(&writer, NULL, stats_writer, NULL)) {
      /* Pacing remains useful without optional diagnostics. */
      __atomic_store_n(&stats_path, NULL, __ATOMIC_RELEASE);
    } else {
      pthread_detach(writer);
    }
  }
  return 1;
}

static int post_delayed(int thread, dd_cef_task *task, int64_t delay_ms) {
  int pacing = __atomic_load_n(&state, __ATOMIC_ACQUIRE);
  if (thread != CEF_UI_THREAD || delay_ms < 1 || delay_ms > 17 || pacing < 0)
    return real_post_delayed(thread, task, delay_ms);
  uintptr_t site = (uintptr_t)__builtin_return_address(0);
  uintptr_t learned = __atomic_load_n(&pump_site, __ATOMIC_ACQUIRE);
  if (!learned) {
    pthread_mutex_lock(&learn_lock);
    learned = __atomic_load_n(&pump_site, __ATOMIC_RELAXED);
    if (!learned) {
      if (site != candidate_site) candidate_site = site, candidate_posts = 0;
      if (++candidate_posts >= LEARN_POSTS) {
        __atomic_store_n(&pump_site, site, __ATOMIC_RELEASE);
        learned = site;
      }
    }
    pthread_mutex_unlock(&learn_lock);
  }
  if (site != learned) return real_post_delayed(thread, task, delay_ms);
  if (!pacing) {
    /* One caller claims the start; any other passes its task through until the pacer is up. */
    if (__atomic_compare_exchange_n(&state, &pacing, 2, false, __ATOMIC_ACQ_REL, __ATOMIC_ACQUIRE)) {
      pacing = start();
      __atomic_store_n(&state, pacing, __ATOMIC_RELEASE);
    }
  }
  static unsigned lookups;
  int current_x_fd = __atomic_load_n(&x_fd, __ATOMIC_ACQUIRE);
  if (pacing != 1 || (current_x_fd < 0 && (__atomic_fetch_add(&lookups, 1, __ATOMIC_RELAXED) % 64 || ((current_x_fd = sdl_x11_fd()) < 0 ? true : (__atomic_store_n(&x_fd, current_x_fd, __ATOMIC_RELEASE), false)))))
    return real_post_delayed(thread, task, delay_ms);
  int64_t now = now_ns();
  pthread_mutex_lock(&lock);
  st_ticks++;
  if (!held && now - __atomic_load_n(&last_activity_ns, __ATOMIC_SEQ_CST) >= idle_after_ns) {
    __atomic_store_n(&holding, 1, __ATOMIC_SEQ_CST);
    if (now - __atomic_load_n(&last_activity_ns, __ATOMIC_SEQ_CST) >= idle_after_ns) {
      held = task;
      x_seen = 0;
      interval_ns = delay_ms * 1000000LL;
      due_ns = now + idle_delay_ns;
      st_held++;
      pthread_mutex_unlock(&lock);
      kick();
      return 1;
    }
    __atomic_store_n(&holding, 0, __ATOMIC_SEQ_CST);
  }
  pthread_mutex_unlock(&lock);
  return real_post_delayed(thread, task, delay_ms);
}

static void push(void *queue, void *node) {
  real_push(queue, node);
  activity();
  if (__atomic_load_n(&state, __ATOMIC_ACQUIRE) != 1) return;
  if (!__atomic_load_n(&holding, __ATOMIC_SEQ_CST)) return;
  pthread_mutex_lock(&lock);
  if (held) due_ns = 0;
  pthread_mutex_unlock(&lock);
  kick();
}

__attribute__((visibility("hidden"))) void dd_webpump_read(int fd) {
  if (fd != __atomic_load_n(&x_fd, __ATOMIC_ACQUIRE) || fd < 0 || !__atomic_load_n(&holding, __ATOMIC_SEQ_CST)) return;
  pthread_mutex_lock(&lock);
  x_traffic_locked(now_ns());
  pthread_mutex_unlock(&lock);
  kick();
}

typedef struct {
  char *str;
  size_t length;
  void (*dtor)(char *);
} dd_cef_string;
typedef int (*dd_compare_fn)(const dd_cef_string *, const dd_cef_string *);

extern int dd_restores __attribute__((visibility("hidden")));
static dd_compare_fn real_compare;
static int restores_seen;

static int compare(const dd_cef_string *a, const dd_cef_string *b) {
  static const char gpu[] = "gpu-process";
  int differs = real_compare(a, b), restores = dd_restores;
  if (differs || !b || !b->str || b->length != sizeof gpu - 1 || memcmp(b->str, gpu, sizeof gpu - 1)) return differs;
  return __atomic_exchange_n(&restores_seen, restores, __ATOMIC_SEQ_CST) != restores;
}

enum { SLOT_POST_DELAYED, SLOT_PUSH, SLOT_COMPARE, SLOTS };
static const char *const slot_names[SLOTS] = {"cef_post_delayed_task", "TSQueueBase_Push", "cef_string_utf8_cmp"};

typedef struct {
  void **slot[SLOTS];
  uintptr_t relro, relro_end;
} dd_imports;

/* The executable is always the first object dl_iterate_phdr reports. */
static int find_imports(struct dl_phdr_info *info, size_t size, void *data) {
  (void)size;
  dd_imports *found = data;
  uintptr_t base = info->dlpi_addr;
  const ElfW(Dyn) *dyn = NULL;
  for (int i = 0; i < info->dlpi_phnum; i++) {
    const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
    if (ph->p_type == PT_DYNAMIC) dyn = (const ElfW(Dyn) *)(base + ph->p_vaddr);
    if (ph->p_type == PT_GNU_RELRO) found->relro = base + ph->p_vaddr, found->relro_end = found->relro + ph->p_memsz;
  }
  if (!dyn) return 1;
  uintptr_t symtab = 0, strtab = 0, rels[2] = {0, 0};
  size_t sizes[2] = {0, 0};
  for (; dyn->d_tag != DT_NULL; dyn++) {
    uintptr_t v = dyn->d_un.d_ptr;
    switch (dyn->d_tag) {
      case DT_SYMTAB: symtab = v; break;
      case DT_STRTAB: strtab = v; break;
      case DT_JMPREL: rels[0] = v; break;
      case DT_PLTRELSZ: sizes[0] = dyn->d_un.d_val; break;
      case DT_RELA: rels[1] = v; break;
      case DT_RELASZ: sizes[1] = dyn->d_un.d_val; break;
    }
  }
  /* ld.so rebases these entries in place unless the dynamic section is read-only. */
  if (symtab && symtab < base) symtab += base;
  if (strtab && strtab < base) strtab += base;
  if (!symtab || !strtab) return 1;
  for (int t = 0; t < 2; t++) {
    if (!rels[t]) continue;
    const ElfW(Rela) *r = (const ElfW(Rela) *)(rels[t] < base ? rels[t] + base : rels[t]);
    for (size_t i = 0; i < sizes[t] / sizeof *r; i++) {
      unsigned type = ELF64_R_TYPE(r[i].r_info);
      if (type != R_AARCH64_JUMP_SLOT && type != R_AARCH64_GLOB_DAT) continue;
      const ElfW(Sym) *sym = (const ElfW(Sym) *)symtab + ELF64_R_SYM(r[i].r_info);
      const char *name = (const char *)strtab + sym->st_name;
      for (int s = 0; s < SLOTS; s++)
        if (!found->slot[s] && !strcmp(name, slot_names[s])) found->slot[s] = (void **)(base + r[i].r_offset);
    }
  }
  return 1;
}

/* ld.so seals only the whole pages inside PT_GNU_RELRO. */
static int redirect(const dd_imports *imports, void **slot, void *hook) {
  uintptr_t mask = (uintptr_t)sysconf(_SC_PAGESIZE) - 1, at = (uintptr_t)slot, page = at & ~mask;
  int sealed = at >= (imports->relro & ~mask) && at < (imports->relro_end & ~mask);
  if (sealed && mprotect((void *)page, mask + 1, PROT_READ | PROT_WRITE)) return -1;
  __atomic_store_n(slot, hook, __ATOMIC_SEQ_CST);
  if (sealed) mprotect((void *)page, mask + 1, PROT_READ);
  return 0;
}

__attribute__((constructor)) static void webpump_init(void) {
  const char *off = getenv("DD_WEBPUMP");
  if (!browser_process()) return;
  dd_imports imports = {{NULL}, 0, 0};
  dl_iterate_phdr(find_imports, &imports);
  real_compare = (dd_compare_fn)dlsym(RTLD_DEFAULT, slot_names[SLOT_COMPARE]);
  if (imports.slot[SLOT_COMPARE] && real_compare) redirect(&imports, imports.slot[SLOT_COMPARE], (void *)compare);
  if ((off && !strcmp(off, "0")) || !imports.slot[SLOT_POST_DELAYED] || !imports.slot[SLOT_PUSH]) return;
  /* A slot that lazy binding has not resolved yet holds a PLT stub, so the targets come from dlsym. */
  real_post = (dd_post_fn)dlsym(RTLD_DEFAULT, "cef_post_task");
  real_post_delayed = (dd_post_delayed_fn)dlsym(RTLD_DEFAULT, slot_names[SLOT_POST_DELAYED]);
  real_push = (dd_push_fn)dlsym(RTLD_DEFAULT, slot_names[SLOT_PUSH]);
  if (!real_post || !real_post_delayed || !real_push) return;
  const char *v = getenv("DD_WEBPUMP_IDLE_MS");
  if (v && atoi(v) > 0) idle_delay_ns = atoi(v) * 1000000LL;
  __atomic_store_n(&stats_path, getenv("DD_WEBPUMP_STATS"), __ATOMIC_RELEASE);
  if (redirect(&imports, imports.slot[SLOT_PUSH], (void *)push)) return;
  if (redirect(&imports, imports.slot[SLOT_POST_DELAYED], (void *)post_delayed))
    redirect(&imports, imports.slot[SLOT_PUSH], (void *)real_push);
}
#else
__attribute__((visibility("hidden"))) void dd_webpump_read(int fd) { (void)fd; }
#endif
