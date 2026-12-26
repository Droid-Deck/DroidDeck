// Runtime of the Vulkan snapshot shim. See vkshim.h.
#define _GNU_SOURCE
#include "vkshim_gen.h"  // first: it selects the window system platforms before vulkan.h is read
#include <dlfcn.h>
#include <fcntl.h>
#include <errno.h>
#include <linux/futex.h>
#include <malloc.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#ifdef SYS_membarrier
#include <linux/membarrier.h>
#endif
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>
#include <vulkan/vk_icd.h>

/* ------------------------------------------------------------------ log */

static int log_on = -1;

void shim_log(const char *fmt, ...) {
  if (log_on < 0) log_on = getenv("DD_VKSHIM_LOG") != NULL;
  if (!log_on) return;
  char line[512];
  va_list ap;
  va_start(ap, fmt);
  int n = vsnprintf(line, sizeof(line) - 1, fmt, ap);
  va_end(ap);
  if (n < 0) return;
  if (n > (int)sizeof(line) - 2) n = (int)sizeof(line) - 2;
  line[n++] = '\n';
  const char *path = getenv("DD_VKSHIM_LOG");
  FILE *f = path && path[0] == '/' ? fopen(path, "a") : NULL;
  fprintf(f ? f : stderr, "vkshim[%d]: %.*s", getpid(), n, line);
  if (f) fclose(f);
}

/* ------------------------------------------------------ deep copy arena */

struct dc_chunk {
  struct dc_chunk *next;
  char data[];
};

void *dc_alloc(struct dc *a, size_t n) {
  n = (n + 15) & ~(size_t)15;
  if (n > a->left) {
    // Keep ordinary chunks in glibc's 1 KiB bin, including the header and alignment slack.
    const size_t payload = 1024 - 32;
    size_t size = n > payload ? n : payload;
    struct dc_chunk *c = malloc(sizeof(*c) + size + 16);
    if (!c) {
      a->failed = 1;
      return NULL;
    }
    c->next = a->head;
    a->head = c;
    a->at = (char *)(((uintptr_t)c->data + 15) & ~(uintptr_t)15);
    a->left = size;
  }
  void *p = a->at;
  a->at += n;
  a->left -= n;
  return p;
}

void *dc_bytes(struct dc *a, const void *p, size_t n) {
  if (!p || !n) return NULL;
  void *d = dc_alloc(a, n);
  if (d) memcpy(d, p, n);
  return d;
}

const char *dc_str(struct dc *a, const char *s) { return s ? dc_bytes(a, s, strlen(s) + 1) : NULL; }

const char *const *dc_strs(struct dc *a, const char *const *s, size_t n) {
  if (!s || !n) return NULL;
  const char **d = dc_alloc(a, n * sizeof(*d));
  for (size_t i = 0; d && i < n; i++) d[i] = dc_str(a, s[i]);
  return d;
}

static __thread unsigned chain_unknown;

void dc_unknown(VkStructureType type) {
  if (type != VK_STRUCTURE_TYPE_LOADER_INSTANCE_CREATE_INFO && type != VK_STRUCTURE_TYPE_LOADER_DEVICE_CREATE_INFO)
    chain_unknown++;
  static int seen[64], nseen;
  for (int i = 0; i < nseen; i++)
    if (seen[i] == (int)type) return;
  if (nseen < 64) seen[nseen++] = (int)type;
  shim_log("chain structure %d is not copied", (int)type);
}

void dc_free(struct dc *a) {
  for (struct dc_chunk *c = a->head, *n; c; c = n) {
    n = c->next;
    free(c);
  }
  a->head = NULL;
  a->left = 0;
}

/* ------------------------------------------------------------ call gate */

// Each thread counts its calls in progress; a checkpoint stops new calls and waits for those counts.
struct gate {
  int active;
  int cmd;  // the outermost call in progress, for a checkpoint that cannot drain to report
  pid_t tid;
  struct gate *next;
};
static int gate_stop;
static int gate_expedited;

static int gate_barrier(void) {
#ifdef SYS_membarrier
  return syscall(SYS_membarrier, MEMBARRIER_CMD_PRIVATE_EXPEDITED, 0, 0);
#else
  return -1;
#endif
}

static void gate_register(void) {
#ifdef SYS_membarrier
  int enabled = syscall(SYS_membarrier, MEMBARRIER_CMD_REGISTER_PRIVATE_EXPEDITED, 0, 0) == 0 && gate_barrier() == 0;
  __atomic_store_n(&gate_expedited, enabled, __ATOMIC_RELEASE);
#endif
}

static struct gate *gates;
static pthread_mutex_t gates_lock = PTHREAD_MUTEX_INITIALIZER;
static __thread struct gate *my_gate;

static void futex_wait(int *w, int v, long ms) {
  struct timespec t = {ms / 1000, ms % 1000 * 1000000};
  syscall(SYS_futex, w, FUTEX_WAIT_PRIVATE, v, ms >= 0 ? &t : NULL, NULL, 0);
}

static void futex_wake(int *w) { syscall(SYS_futex, w, FUTEX_WAKE_PRIVATE, 0x7fffffff, NULL, NULL, 0); }

void shim_enter(void) {
  struct gate *g = my_gate;
  if (!g) {
    g = calloc(1, sizeof(*g));
    g->cmd = -1;
    g->tid = (pid_t)syscall(SYS_gettid);
    pthread_mutex_lock(&gates_lock);
    g->next = gates;
    gates = g;
    pthread_mutex_unlock(&gates_lock);
    my_gate = g;
  }
  // Only this thread writes active. Relaxed loads and stores keep the checkpoint's reads race-free.
  int depth = __atomic_load_n(&g->active, __ATOMIC_RELAXED);
  if (depth) {
    __atomic_store_n(&g->active, depth + 1, __ATOMIC_RELAXED);
    return;
  }
  for (;;) {
    __atomic_store_n(&g->active, 1, __ATOMIC_RELAXED);
    // An expedited barrier at gate close orders this store against the stop check on every CPU.
    __asm__ volatile("" ::: "memory");
    if (__atomic_load_n(&gate_expedited, __ATOMIC_ACQUIRE)) {
      if (__builtin_expect(!__atomic_load_n(&gate_stop, __ATOMIC_ACQUIRE), 1)) return;
    } else {
      __atomic_thread_fence(__ATOMIC_SEQ_CST);
      if (!__atomic_load_n(&gate_stop, __ATOMIC_SEQ_CST)) return;
    }
    __atomic_store_n(&g->active, 0, __ATOMIC_RELEASE);
    futex_wait(&gate_stop, 1, -1);
  }
}

void shim_leave(void) {
  struct gate *g = my_gate;
  int depth = __atomic_load_n(&g->active, __ATOMIC_RELAXED);
  __atomic_store_n(&g->active, depth - 1, __ATOMIC_RELEASE);
}

static int trace_on = -1;

void shim_enter_cmd(int cmd) {
  int trace = __atomic_load_n(&trace_on, __ATOMIC_RELAXED);
  if (trace < 0) {
    trace = getenv("DD_VKSHIM_TRACE") != NULL;
    __atomic_store_n(&trace_on, trace, __ATOMIC_RELAXED);
  }
  if (trace) shim_log("call %s", shim_cmd_names[cmd]);
  shim_enter();
  if (__atomic_load_n(&my_gate->active, __ATOMIC_RELAXED) == 1)
    __atomic_store_n(&my_gate->cmd, cmd, __ATOMIC_RELAXED);
}

static int gate_close(long timeout_ms) {
  __atomic_store_n(&gate_stop, 1, __ATOMIC_SEQ_CST);
  if (__atomic_load_n(&gate_expedited, __ATOMIC_ACQUIRE) && gate_barrier() != 0) {
    shim_log("checkpoint: membarrier failed: %s", strerror(errno));
    return -1;
  }
  for (long waited = 0; waited < timeout_ms; waited += 2) {
    int busy = 0;
    pthread_mutex_lock(&gates_lock);
    for (struct gate *g = gates; g; g = g->next)
      if (__atomic_load_n(&g->active, __ATOMIC_SEQ_CST) > 0) busy = 1;
    pthread_mutex_unlock(&gates_lock);
    if (!busy) return 0;
    struct timespec t = {0, 2000000};
    nanosleep(&t, NULL);
  }
  return -1;
}

static void gate_open(void) {
  __atomic_store_n(&gate_stop, 0, __ATOMIC_SEQ_CST);
  futex_wake(&gate_stop);
}

/* ------------------------------------------------------------- allocator */

// Every allocation the driver makes through its callbacks comes from one arena. The arena is part of the
// process image, so after a restore an object can be put back at the address it had.
#define ARENA_SIZE (16ULL << 30)
#define BLOCK_ALIGN 64
#define CLASSES 4096

struct hdr {
  uint64_t size, magic;
};
#define HDR_MAGIC 0x6b6f6c62646464ULL

static char *arena;
static uint64_t arena_top;
static void *free_list[CLASSES];
static void *free_big;  // first fit, linked through the first word
static int arena_restoring;
static pthread_mutex_t arena_lock = PTHREAD_MUTEX_INITIALIZER;

struct alloc_log {
  uint64_t addr, size;
};
static __thread int logging;
static __thread uint32_t log_count;
static __thread struct alloc_log *log_entries;
static __thread uint32_t log_cap;
static __thread int log_lost;  // an allocation of the current call could not be logged
static __thread struct shim_steer *steer_plan;
static __thread size_t steer_count;

static void arena_init(void) {
  if (arena) return;
  void *p = mmap(NULL, ARENA_SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  if (p == MAP_FAILED) {
    shim_log("no arena");
    abort();
  }
  arena = p;
  arena_top = BLOCK_ALIGN;
}

static int in_arena(const void *p) { return arena && (const char *)p >= arena && (const char *)p < arena + ARENA_SIZE; }

static size_t class_of(uint64_t size) { return (size_t)((size + BLOCK_ALIGN - 1) / BLOCK_ALIGN); }

static void *arena_take(uint64_t size, size_t align) {
  uint64_t rounded = class_of(size) * BLOCK_ALIGN;
  size_t cls = class_of(size);
  void *p = NULL;
  if (align <= BLOCK_ALIGN) {
    if (cls < CLASSES && free_list[cls]) {
      p = free_list[cls];
      free_list[cls] = *(void **)p;
    } else if (cls >= CLASSES) {
      for (void **at = &free_big; *at; at = (void **)*at) {
        struct hdr *h = (struct hdr *)((char *)*at - sizeof(struct hdr));
        if (h->size >= rounded && h->size < rounded * 2) {
          p = *at;
          *at = *(void **)p;
          break;
        }
      }
    }
  }
  if (!p) {
    uint64_t at = arena_top + sizeof(struct hdr);
    uint64_t a = align > BLOCK_ALIGN ? align : BLOCK_ALIGN;
    at = (at + a - 1) & ~(a - 1);
    if (at + rounded > ARENA_SIZE) return NULL;
    p = arena + at;
    arena_top = at + rounded;
    ((struct hdr *)((char *)p - sizeof(struct hdr)))->size = rounded;
  }
  ((struct hdr *)((char *)p - sizeof(struct hdr)))->magic = HDR_MAGIC;
  return p;
}

static void *VKAPI_PTR shim_alloc_fn(void *user, size_t size, size_t align, VkSystemAllocationScope scope) {
  (void)user;
  (void)scope;
  pthread_mutex_lock(&arena_lock);
  void *p = NULL;
  uint32_t ordinal = log_count++;
  for (size_t i = 0; i < steer_count && !p; i++) {
    if (steer_plan[i].ordinal != ordinal || !steer_plan[i].addr) continue;
    if (class_of(size) * BLOCK_ALIGN > steer_plan[i].size) continue;
    p = (void *)(uintptr_t)steer_plan[i].addr;
    struct hdr *h = (struct hdr *)((char *)p - sizeof(struct hdr));
    h->size = steer_plan[i].size;
    h->magic = HDR_MAGIC;
  }
  if (!p) p = arena_take(size, align);
  pthread_mutex_unlock(&arena_lock);
  if (logging) {
    if (log_count > log_cap) {
      uint32_t cap = log_cap ? log_cap * 2 : 256;
      struct alloc_log *grown = realloc(log_entries, cap * sizeof(*log_entries));
      if (grown) {
        log_entries = grown;
        log_cap = cap;
      }
    }
    if (ordinal < log_cap)
      log_entries[ordinal] = (struct alloc_log){(uint64_t)(uintptr_t)p, p ? ((struct hdr *)((char *)p - sizeof(struct hdr)))->size : 0};
    else
      log_lost = 1;
  }
  return p;
}

static void VKAPI_PTR shim_free_fn(void *user, void *p) {
  (void)user;
  if (!p) return;
  if (!in_arena(p)) {
    free(p);
    return;
  }
  struct hdr *h = (struct hdr *)((char *)p - sizeof(struct hdr));
  if (h->magic != HDR_MAGIC) return;
  h->magic = 0;
  // While a restore steers objects back to their old addresses, a block freed now may be where one of
  // them goes: it is not handed out again.
  if (__atomic_load_n(&arena_restoring, __ATOMIC_ACQUIRE)) return;
  pthread_mutex_lock(&arena_lock);
  size_t cls = class_of(h->size);
  if (cls < CLASSES) {
    *(void **)p = free_list[cls];
    free_list[cls] = p;
  } else {
    *(void **)p = free_big;
    free_big = p;
  }
  pthread_mutex_unlock(&arena_lock);
}

static void *VKAPI_PTR shim_realloc_fn(void *user, void *old, size_t size, size_t align, VkSystemAllocationScope scope) {
  if (!old) return shim_alloc_fn(user, size, align, scope);
  if (!size) {
    shim_free_fn(user, old);
    return NULL;
  }
  uint64_t have = in_arena(old) ? ((struct hdr *)((char *)old - sizeof(struct hdr)))->size : 0;
  if (have >= size) return old;
  void *p = shim_alloc_fn(user, size, align, scope);
  if (p && old) memcpy(p, old, have);
  shim_free_fn(user, old);
  return p;
}

static const VkAllocationCallbacks callbacks = {NULL, shim_alloc_fn, shim_realloc_fn, shim_free_fn, NULL, NULL};

const VkAllocationCallbacks *shim_allocator(void) { return &callbacks; }

/* ------------------------------------------------------ records and objects */

static pthread_mutex_t recs_lock = PTHREAD_MUTEX_INITIALIZER;
static struct shim_rec *recs_head, *recs_tail;
static uint64_t recs_seq;
// A call that succeeded without a complete record (out of memory): a restore could not rebuild its object.
static _Atomic int recs_incomplete;

// handle -> the record that made it (open addressing)
struct hent {
  uint64_t handle;
  struct shim_rec *rec;
  uint32_t index;
};
static struct hent *htab;
static size_t hcap, hcount;

static size_t hslot(uint64_t h) { return (size_t)((h * 0x9e3779b97f4a7c15ULL) >> 20) & (hcap - 1); }

static void hput(uint64_t h, struct shim_rec *r, uint32_t index);
static void hgrow(void) {
  struct hent *old = htab, *grown = calloc(hcap ? hcap * 2 : 4096, sizeof(*htab));
  if (!grown) {
    recs_incomplete = 1;
    return;
  }
  size_t n = hcap;
  hcap = hcap ? hcap * 2 : 4096;
  htab = grown;
  hcount = 0;
  for (size_t i = 0; i < n; i++)
    if (old[i].handle && old[i].rec) hput(old[i].handle, old[i].rec, old[i].index);
  free(old);
}

static void hput(uint64_t h, struct shim_rec *r, uint32_t index) {
  if (!h) return;
  if ((hcount + 1) * 2 > hcap) hgrow();
  if (hcount + 1 >= hcap) {
    recs_incomplete = 1;
    return;
  }
  size_t i = hslot(h);
  while (htab[i].handle && htab[i].handle != h) i = (i + 1) & (hcap - 1);
  if (!htab[i].handle) hcount++;
  htab[i] = (struct hent){h, r, index};
}

static struct hent *hget(uint64_t h) {
  if (!hcap || !h) return NULL;
  size_t i = hslot(h);
  while (htab[i].handle) {
    if (htab[i].handle == h) return htab[i].rec ? &htab[i] : NULL;
    i = (i + 1) & (hcap - 1);
  }
  return NULL;
}

static void hdel(uint64_t h) {
  struct hent *e = hget(h);
  if (e) e->rec = NULL;  // a tombstone: the slot keeps its handle so probing still works
}

// What a record keeps beyond its arguments: per object kind.
struct obj_state {
  void *mapped;            // device memory: where the application has it mapped
  uint64_t map_offset, map_size, alloc_size;
  uint64_t address;
  void *moved;
  int in_place;
  int taken;
  int replays_addresses;
  uint32_t address_types;
  uint32_t type_index;
  void *saved;             // device memory: its contents at the checkpoint, when they could not be staged
  uint64_t saved_at;       // device memory: where the staging file has them, plus one
  int64_t status;          // fences and events: signaled; timeline semaphores: value
  int sem_signaled;
  struct shim_commands *commands;
  struct shim_rec *begin;
  int ended;
  int transient_open;
  struct gate *transient_owner;
  int unrecorded;          // command buffers: the last restore left it so, it names destroyed objects
  uint64_t pool;           // command buffers and descriptor sets: their pool
  uint64_t pool_prev, pool_next;
  uint64_t members;
  uint64_t layout;         // descriptor sets: the layout they were allocated with
  uint64_t written_round;  // descriptor sets: invalidates older entries in the prune table
  uint64_t origin_round;   // descriptor sets: invalidates older entries in the copy-origin table
  uint8_t copied_from;     // descriptor sets: referenced as srcSet by a retained copy
  uint8_t copy_unpreserved;
  uint8_t origin_unknown;
  uint8_t dying;
  uint32_t needed;         // set layouts: the live sets and pipeline layouts made with it
  int doomed;              // set layouts: destroyed by the application while still needed
  uint64_t import_ino;     // device memory: the dma-buf it was imported from
  int host_import;         // device memory: the process's own memory, imported (its contents come back with it)
  uint64_t export_ino;     // device memory: the dma-buf it was exported as
  int lost;                // swapchains: rebuilt by a restore, the application must recreate it
  // Work submitted before a checkpoint is not in the snapshot; a restore treats it as done, or the
  // program would wait for it forever.
  int in_flight;           // fences: submitted since their last reset
  uint64_t pending_max;    // timeline semaphores: the highest value a submit will signal
};

struct shim_obj_rec {
  struct shim_rec base;
};

static struct obj_state *state_of(struct shim_rec *r, uint32_t index);

// Per handle state, kept apart from the generated records.
struct sent {
  uint64_t handle;
  struct obj_state st;
};
static struct sent *stab;
static size_t scap, scount;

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

/* ------------------------------------------------- checkpoint staging */

// Device memory copied at a checkpoint goes to a file, past the page cache. Held in the process instead, a
// game's gigabyte of buffers exists twice while it is saved, and a device's low-memory killer ends the session.
#define STAGE_BLOCK (4u << 20)
static int stage_fd = -1;
static uint64_t stage_end;
static void *stage_buf;

static void stage_open(void) {
  if (stage_fd >= 0) close(stage_fd);
  stage_fd = -1;
  stage_end = 0;
  int fd = -1;
  const char *dir = getenv("DD_VKSHIM_STAGE");
  if (dir && *dir) {
    char path[512];
    mkdir(dir, 0700);
    snprintf(path, sizeof(path), "%s/%d.bin", dir, (int)getpid());
    fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC | O_DIRECT, 0600);
    if (fd < 0) fd = open(path, O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  }
  if (fd < 0) fd = memfd_create("vkshim-stage", MFD_CLOEXEC);
  if (fd < 0) return;
  stage_fd = fcntl(fd, F_DUPFD_CLOEXEC, 600);  // out of the way of programs that hand out low descriptors
  if (stage_fd >= 0) close(fd);
  else stage_fd = fd;
  if (!stage_buf && posix_memalign(&stage_buf, 4096, STAGE_BLOCK) != 0) stage_buf = NULL;
}

static void stage_release(void) {
  if (stage_fd < 0) return;
  if (ftruncate(stage_fd, 0) != 0) shim_log("the staged memory was not released: %s", strerror(errno));
  close(stage_fd);
  stage_fd = -1;
  stage_end = 0;
}

// Returns where the bytes went plus one, 0 when they were not written.
static uint64_t stage_write(const void *src, uint64_t len) {
  if (stage_fd < 0 || !stage_buf) return 0;
  uint64_t at = stage_end;
  for (uint64_t done = 0; done < len;) {
    uint64_t n = len - done < STAGE_BLOCK ? len - done : STAGE_BLOCK;
    uint64_t padded = (n + 4095) & ~4095ULL;
    memcpy(stage_buf, (const char *)src + done, n);
    if (padded > n) memset((char *)stage_buf + n, 0, padded - n);
    if (pwrite(stage_fd, stage_buf, padded, (off_t)(at + done)) != (ssize_t)padded) return 0;
    done += n;
  }
  stage_end = at + ((len + 4095) & ~4095ULL);
  return at + 1;
}

// Buffers filled again faster than the kernel frees memory for them read as critical pressure to a device's
// low-memory killer: reading waits, briefly, while almost nothing is free.
static void stage_pace(uint64_t bytes) {
  static uint64_t since;
  since += bytes;
  if (since < (16u << 20)) return;
  since = 0;
  for (int i = 0; i < 50; i++) {
    char text[192];
    int fd = open("/proc/meminfo", O_RDONLY | O_CLOEXEC);
    ssize_t n = fd < 0 ? -1 : read(fd, text, sizeof(text) - 1);
    if (fd >= 0) close(fd);
    if (n <= 0) return;
    text[n] = 0;
    const char *free_at = strstr(text, "MemFree:");
    if (!free_at || atol(free_at + 8) >= 128 * 1024) return;
    usleep(5000);
  }
}

static int stage_read(uint64_t at, void *dst, uint64_t len) {
  if (stage_fd < 0 || !stage_buf) return -1;
  for (uint64_t done = 0; done < len;) {
    stage_pace(STAGE_BLOCK);
    uint64_t base = (at + done) & ~4095ULL, head = at + done - base;
    uint64_t n = len - done < STAGE_BLOCK - head ? len - done : STAGE_BLOCK - head;
    uint64_t span = (head + n + 4095) & ~4095ULL;
    if (pread(stage_fd, stage_buf, span, (off_t)base) < (ssize_t)(head + n)) return -1;
    memcpy((char *)dst + done, (char *)stage_buf + head, n);
    done += n;
  }
  return 0;
}

// The checkpoint's copy of one allocation: staged, or kept in the process when staging failed.
static int saved_keep(struct obj_state *st, const void *src) {
  st->saved_at = stage_write(src, st->alloc_size);
  if (st->saved_at) return 0;
  st->saved = malloc(st->alloc_size ? st->alloc_size : 1);
  if (!st->saved) return -1;
  memcpy(st->saved, src, st->alloc_size);
  return 0;
}

static int saved_has(const struct obj_state *st) { return st->saved_at || st->saved; }

static int saved_read(const struct obj_state *st, uint64_t offset, void *dst, uint64_t len) {
  if (st->saved_at) return stage_read(st->saved_at - 1 + offset, dst, len);
  if (!st->saved) return -1;
  memcpy(dst, (char *)st->saved + offset, len);
  return 0;
}

static void saved_drop(struct obj_state *st) {
  free(st->saved);
  st->saved = NULL;
  st->saved_at = 0;
}

static void cb_clear(uint64_t h, struct obj_state *st);
struct ddsnap_vk_control {
  volatile int32_t request, state, generation, failures;
  volatile uint64_t memory;
};
__attribute__((visibility("default"))) struct ddsnap_vk_control ddsnap_vk_control;

static void state_drop(uint64_t h, struct obj_state *st);
static void pool_join(uint64_t pool, uint64_t h);

// Where a call keeps state when the table could not take its handle: the records are incomplete then, and no
// checkpoint is made from them, but the program's own calls go on.
static struct obj_state state_sink;

static struct obj_state *sink_state(void) {
  recs_incomplete = 1;
  cb_clear(0, &state_sink);
  free(state_sink.saved);
  memset(&state_sink, 0, sizeof(state_sink));
  return &state_sink;
}

static size_t state_slot(uint64_t h) {
  size_t i = (size_t)((h * 0x9e3779b97f4a7c15ULL) >> 20) & (scap - 1);
  while (stab[i].handle && stab[i].handle != h) i = (i + 1) & (scap - 1);
  return i;
}

static struct obj_state *state_get(uint64_t h, int create) {
  if (!h) return create ? sink_state() : NULL;
  size_t i = scap ? state_slot(h) : 0;
  if (scap && stab[i].handle) return &stab[i].st;
  if (!create) return NULL;
  if ((scount + 1) * 2 > scap) {
    size_t cap = scap ? scap * 2 : 4096;
    struct sent *grown = calloc(cap, sizeof(*stab));
    if (grown) {
      struct sent *old = stab;
      size_t n = scap;
      scap = cap;
      stab = grown;
      for (size_t j = 0; j < n; j++)
        if (old[j].handle) stab[state_slot(old[j].handle)] = old[j];
      free(old);
      i = state_slot(h);
    } else {
      recs_incomplete = 1;
      if (scount + 1 >= scap) return sink_state();
    }
  }
  stab[i].handle = h;
  memset(&stab[i].st, 0, sizeof(stab[i].st));
  scount++;
  return &stab[i].st;
}

static struct obj_state *state_of(struct shim_rec *r, uint32_t index) { return state_get(r->made[index].handle, 1); }

void *shim_rec_new(int cmd, size_t size, uint64_t owner) {
  struct shim_rec *r = calloc(1, size);
  if (!r) {
    // whatever the driver makes now has no record to be rebuilt from, even on an error result
    recs_incomplete = 1;
    return NULL;
  }
  r->cmd = cmd;
  r->owner = owner;
  return r;
}

static void layout_unneeded(uint64_t layout);

static void rec_free(struct shim_rec *r) {
  if (!r) return;
  if (r->needed) {
    r->gone = 1;
    return;
  }
  for (size_t i = 0; i < r->nmodules; i++)
    if (r->modules[i] && !--r->modules[i]->needed && r->modules[i]->gone) rec_free(r->modules[i]);
  for (size_t i = 0; i < r->nlibraries; i++)
    if (r->libraries[i].rec && !--r->libraries[i].rec->needed && r->libraries[i].rec->gone) rec_free(r->libraries[i].rec);
  for (size_t i = 0; i < r->ninputs; i++)
    if (r->inputs[i].rec && !--r->inputs[i].rec->needed && r->inputs[i].rec->gone) rec_free(r->inputs[i].rec);
  if (r->holds_sets) {
    const VkPipelineLayoutCreateInfo *ci = ((struct rec_vkCreatePipelineLayout *)r)->pCreateInfo;
    for (uint32_t i = 0; i < ci->setLayoutCount; i++) layout_unneeded((uint64_t)(uintptr_t)ci->pSetLayouts[i]);
  }
  dc_free(&r->dc);
  free(r->made);
  free(r->steer);
  free(r);
}

static void rec_link(struct shim_rec *r) {
  r->seq = ++recs_seq;
  r->prev = recs_tail;
  r->next = NULL;
  if (recs_tail) recs_tail->next = r;
  else recs_head = r;
  recs_tail = r;
}

static void rec_unlink(struct shim_rec *r) {
  if (r->prev) r->prev->next = r->next;
  else if (recs_head == r) recs_head = r->next;
  if (r->next) r->next->prev = r->prev;
  else if (recs_tail == r) recs_tail = r->prev;
  r->prev = r->next = NULL;
}

static void *chain_find(const void *chain, VkStructureType type) {
  for (const VkBaseInStructure *s = chain; s; s = s->pNext)
    if (s->sType == type) return (void *)s;
  return NULL;
}

static const void *chain_copy(struct dc *a, const void *chain) {
  unsigned before = chain_unknown;
  const void *copy = dc_chain(a, chain);
  return a->failed || chain_unknown != before ? NULL : copy;
}

// The dma-buf an allocation imports, found before the driver takes the descriptor.
static uint64_t import_ino_of(const void *chain, int *fd_out) {
  for (const VkBaseInStructure *s = chain; s; s = s->pNext)
    if (s->sType == VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR) {
      const VkImportMemoryFdInfoKHR *im = (const VkImportMemoryFdInfoKHR *)s;
      struct stat st;
      if (fd_out) *fd_out = im->fd;
      if (im->fd >= 0 && fstat(im->fd, &st) == 0) return dmabuf_identity((uint64_t)st.st_ino);
    }
  return 0;
}

void shim_create_begin(struct shim_rec *r) {
  logging = 1;
  log_count = 0;
  if (r && !r->dc.failed && r->cmd == SHIM_vkAllocateMemory && ((struct rec_vkAllocateMemory *)r)->pAllocateInfo)
    r->import_ino = import_ino_of(((struct rec_vkAllocateMemory *)r)->pAllocateInfo->pNext, NULL);
}

// The allocation of the current call that holds h.
static int find_alloc(uint64_t h, struct shim_steer *s) {
  for (uint32_t i = 0; i < log_count && i < log_cap; i++)
    if (h >= log_entries[i].addr && h < log_entries[i].addr + log_entries[i].size) {
      s->ordinal = i;
      s->addr = log_entries[i].addr;
      s->size = log_entries[i].size;
      return 1;
    }
  return 0;
}

// For queues and swapchain images: the handles live in allocations of the call that made their parent.
static void add_child_handle(uint64_t parent, uint64_t child) {
  struct hent *e = hget(parent);
  if (!e || hget(child)) return;
  struct shim_rec *p = e->rec;
  // the parent's record kept its call's allocations in made[] steering entries; find the one holding child
  for (size_t i = 0; i < p->nmade; i++) {
    if (child >= p->made[i].addr && child < p->made[i].addr + p->made[i].size) {
      hput(child, p, (uint32_t)i);
      p->children++;
      return;
    }
  }
}

static VkPipelineShaderStageCreateInfo *pipeline_stage(struct shim_rec *r, size_t index) {
  if (r->cmd == SHIM_vkCreateComputePipelines) {
    struct rec_vkCreateComputePipelines *c = (struct rec_vkCreateComputePipelines *)r;
    if (!c->pCreateInfos || index >= c->createInfoCount) return NULL;
    return (VkPipelineShaderStageCreateInfo *)&c->pCreateInfos[index].stage;
  }
  if (r->cmd == SHIM_vkCreateGraphicsPipelines) {
    struct rec_vkCreateGraphicsPipelines *g = (struct rec_vkCreateGraphicsPipelines *)r;
    for (uint32_t i = 0; g->pCreateInfos && i < g->createInfoCount; i++) {
      size_t count = g->pCreateInfos[i].pStages ? g->pCreateInfos[i].stageCount : 0;
      if (index < count) return (VkPipelineShaderStageCreateInfo *)&g->pCreateInfos[i].pStages[index];
      index -= count;
    }
  }
  if (r->cmd == SHIM_vkCreateRayTracingPipelinesKHR) {
    struct rec_vkCreateRayTracingPipelinesKHR *t = (struct rec_vkCreateRayTracingPipelinesKHR *)r;
    for (uint32_t i = 0; t->pCreateInfos && i < t->createInfoCount; i++) {
      size_t count = t->pCreateInfos[i].pStages ? t->pCreateInfos[i].stageCount : 0;
      if (index < count) return (VkPipelineShaderStageCreateInfo *)&t->pCreateInfos[i].pStages[index];
      index -= count;
    }
  }
  return NULL;
}

static void modules_hold(struct shim_rec *r) {
  size_t n = 0;
  while (pipeline_stage(r, n)) n++;
  if (!n) return;
  r->modules = dc_alloc(&r->dc, n * sizeof(*r->modules));
  if (!r->modules) {
    recs_incomplete = 1;
    return;
  }
  r->nmodules = n;
  for (size_t i = 0; i < n; i++) {
    struct hent *e = hget((uint64_t)(uintptr_t)pipeline_stage(r, i)->module);
    r->modules[i] = e && e->rec->cmd == SHIM_vkCreateShaderModule ? e->rec : NULL;
    if (r->modules[i]) r->modules[i]->needed++;
  }
}

// What one create info of a pipeline batch names, besides its shader stages and libraries.
struct pipeline_fields {
  VkPipelineLayout *layout;
  VkRenderPass *pass;
  VkPipelineCreateFlags *flags;
  const void *chain;
  VkPipeline *base;
  int32_t *base_index;
};

#define PIPELINE_FIELDS(command)                                                \
  do {                                                                          \
    struct rec_##command *p = (struct rec_##command *)r;                        \
    if (!p->pCreateInfos || index >= p->createInfoCount) return 0;              \
    f->layout = (VkPipelineLayout *)&p->pCreateInfos[index].layout;             \
    f->flags = (VkPipelineCreateFlags *)&p->pCreateInfos[index].flags;          \
    f->chain = p->pCreateInfos[index].pNext;                                    \
    f->base = (VkPipeline *)&p->pCreateInfos[index].basePipelineHandle;         \
    f->base_index = (int32_t *)&p->pCreateInfos[index].basePipelineIndex;       \
  } while (0)

static int pipeline_fields(struct shim_rec *r, size_t index, struct pipeline_fields *f) {
  f->pass = NULL;
  if (r->cmd == SHIM_vkCreateComputePipelines) {
    PIPELINE_FIELDS(vkCreateComputePipelines);
  } else if (r->cmd == SHIM_vkCreateRayTracingPipelinesKHR) {
    PIPELINE_FIELDS(vkCreateRayTracingPipelinesKHR);
  } else if (r->cmd == SHIM_vkCreateGraphicsPipelines) {
    PIPELINE_FIELDS(vkCreateGraphicsPipelines);
    f->pass = (VkRenderPass *)&((struct rec_vkCreateGraphicsPipelines *)r)->pCreateInfos[index].renderPass;
  } else {
    return 0;
  }
  return 1;
}

// A program may destroy a pipeline layout or render pass as soon as the pipelines that name it are made.
static void inputs_hold(struct shim_rec *r) {
  struct pipeline_fields f;
  size_t n = 0;
  while (pipeline_fields(r, n, &f)) n++;
  if (!n) return;
  r->inputs = dc_alloc(&r->dc, 2 * n * sizeof(*r->inputs));
  if (!r->inputs) {
    recs_incomplete = 1;
    return;
  }
  r->ninputs = 2 * n;
  for (size_t i = 0; i < r->ninputs; i++) {
    struct shim_input *in = &r->inputs[i];
    pipeline_fields(r, i / 2, &f);
    in->at = i % 2 ? (void *)f.pass : (void *)f.layout;
    in->rec = NULL;
    uint64_t h = 0;
    if (in->at) memcpy(&h, in->at, sizeof(h));
    struct hent *e = h ? hget(h) : NULL;
    VkObjectType want = i % 2 ? VK_OBJECT_TYPE_RENDER_PASS : VK_OBJECT_TYPE_PIPELINE_LAYOUT;
    if (!e || shim_cmd_objtype[e->rec->cmd] != want) continue;
    in->rec = e->rec;
    in->rec->needed++;
  }
}

static VkPipeline *pipeline_library(struct shim_rec *r, size_t index) {
  if (r->cmd != SHIM_vkCreateGraphicsPipelines) return NULL;
  struct rec_vkCreateGraphicsPipelines *g = (struct rec_vkCreateGraphicsPipelines *)r;
  for (uint32_t i = 0; g->pCreateInfos && i < g->createInfoCount; i++) {
    VkPipelineLibraryCreateInfoKHR *l = chain_find(g->pCreateInfos[i].pNext, VK_STRUCTURE_TYPE_PIPELINE_LIBRARY_CREATE_INFO_KHR);
    size_t count = l && l->pLibraries ? l->libraryCount : 0;
    if (index < count) return (VkPipeline *)&l->pLibraries[index];
    index -= count;
  }
  return NULL;
}

// A program may destroy a pipeline library as soon as the pipelines linked from it are made.
static void libraries_hold(struct shim_rec *r) {
  size_t n = 0;
  while (pipeline_library(r, n)) n++;
  if (!n) return;
  r->libraries = dc_alloc(&r->dc, n * sizeof(*r->libraries));
  if (!r->libraries) {
    recs_incomplete = 1;
    return;
  }
  r->nlibraries = n;
  for (size_t i = 0; i < n; i++) {
    struct shim_library *l = &r->libraries[i];
    l->at = pipeline_library(r, i);
    struct hent *e = hget((uint64_t)(uintptr_t)*l->at);
    l->rec = e && e->rec->cmd == SHIM_vkCreateGraphicsPipelines ? e->rec : NULL;
    if (!l->rec) continue;
    l->index = e->index;
    l->rec->needed++;
  }
}

static uint64_t create_info_pool(struct shim_rec *r);

static void handle_died(uint64_t h);

void shim_created(struct shim_rec *r, VkResult res, const uint64_t *handles, size_t hsize, size_t n) {
  uint32_t calls = log_count;
  int unlogged = log_lost;
  logging = 0;
  log_lost = 0;
  (void)hsize;
  // A deferred creation writes its handles when the operation completes: they must not be read now.
  const char *why = !r || r->dc.failed || unlogged          ? "no memory to record it"
                    : res == VK_OPERATION_DEFERRED_KHR       ? "its objects are made by a deferred operation"
                                                             : NULL;
  if (res < 0 || why) {
    if (res >= 0) {
      shim_log("%s: %s; snapshots are off", r ? shim_cmd_names[r->cmd] : "a call", why);
      recs_incomplete = 1;
    } else if (r && handles && shim_cmd_objtype[r->cmd] == VK_OBJECT_TYPE_PIPELINE) {
      // A pipeline batch that failed still returns the pipelines it made, and nulls for the others.
      for (size_t i = 0; i < n; i++)
        if (handles[i]) {
          shim_log("%s failed (%d) but made pipelines; snapshots are off", shim_cmd_names[r->cmd], (int)res);
          recs_incomplete = 1;
          break;
        }
    }
    rec_free(r);
    return;
  }
  pthread_mutex_lock(&recs_lock);
  int hands_out = r->cmd == SHIM_vkEnumeratePhysicalDevices || r->cmd == SHIM_vkGetDeviceQueue ||
                  r->cmd == SHIM_vkGetDeviceQueue2 || r->cmd == SHIM_vkGetSwapchainImagesKHR;
  if (hands_out) {
    // Queues and swapchain images live in allocations of the call that made their parent; physical devices
    // in the instance's. Remember which, and keep the call to replay after the parent.
    for (size_t i = 0; handles && i < n; i++) {
      uint64_t h = handles[i];
      if (r->cmd == SHIM_vkEnumeratePhysicalDevices) {
        struct shim_steer s = {0};
        if (find_alloc(h, &s) && !hget(h)) {
          struct shim_steer *made = realloc(r->made, (r->nmade + 1) * sizeof(*r->made));
          if (!made) {
            recs_incomplete = 1;
            break;
          }
          r->made = made;
          s.handle = h;
          s.live = 1;
          r->made[r->nmade++] = s;
          hput(h, r, (uint32_t)(r->nmade - 1));
        } else if (!hget(h)) {
          add_child_handle(r->owner, h);
        }
      } else {
        add_child_handle(r->owner, h);
      }
    }
    if (r->cmd == SHIM_vkEnumeratePhysicalDevices && r->nmade) {
      r->out = dc_alloc(&r->dc, 64 * sizeof(uint64_t));
      rec_link(r);
    } else if (r->cmd == SHIM_vkEnumeratePhysicalDevices && calls && !r->nmade) {
      // A count query that made the physical devices: replay it too, with its allocations where they
      // were, which is where the application and the loader hold the physical devices.
      r->steer = calloc(calls, sizeof(*r->steer));
      for (uint32_t i = 0; r->steer && i < calls && i < log_cap; i++) {
        r->steer[i].ordinal = i;
        r->steer[i].addr = log_entries[i].addr;
        r->steer[i].size = log_entries[i].size;
        r->nsteer++;
      }
      rec_link(r);
      r->out = NULL;
    } else {
      // the queue or image call is replayed after its parent so its handles are fetched again
      r->out = dc_alloc(&r->dc, (n ? n : 1) * sizeof(uint64_t) + 64 * sizeof(uint64_t));
      // a queue lookup keeps the queue it gave, for the checkpoint to wait on
      if (r->out && (r->cmd == SHIM_vkGetDeviceQueue || r->cmd == SHIM_vkGetDeviceQueue2)) {
        memset(r->out, 0, sizeof(uint64_t));
        if (handles) memcpy(r->out, handles, n * sizeof(uint64_t));
      }
      rec_link(r);
    }
    if (r->dc.failed) recs_incomplete = 1;
    pthread_mutex_unlock(&recs_lock);
    return;
  }
  // A pipeline the driver would only have compiled (VK_PIPELINE_COMPILE_REQUIRED) comes back null.
  size_t made_count = 0;
  for (size_t i = 0; handles && i < n; i++) made_count += handles[i] != 0;
  if (!handles || made_count < n) {
    if (made_count) {
      shim_log("%s made %zu of %zu objects; snapshots are off", shim_cmd_names[r->cmd], made_count, n);
      recs_incomplete = 1;
    }
    pthread_mutex_unlock(&recs_lock);
    rec_free(r);
    return;
  }
  r->made = calloc(n + calls, sizeof(*r->made));
  if (!r->made) {
    shim_log("%s: no memory to record it; snapshots are off", shim_cmd_names[r->cmd]);
    recs_incomplete = 1;
    pthread_mutex_unlock(&recs_lock);
    rec_free(r);
    return;
  }
  r->nmade = n;
  for (size_t i = 0; i < n; i++) {
    r->made[i].handle = handles[i];
    r->made[i].live = handles[i] != 0;
    find_alloc(handles[i], &r->made[i]);
  }
  // every other allocation of the call, for handles fetched later from inside it (queues, images)
  for (uint32_t i = 0; i < calls && i < log_cap; i++) {
    r->made[r->nmade++] = (struct shim_steer){0, i, 0, log_entries[i].addr, log_entries[i].size};
  }
  r->out = dc_alloc(&r->dc, (n ? n : 1) * sizeof(uint64_t));
  if (!r->out) recs_incomplete = 1;
  rec_link(r);
  for (size_t i = 0; i < n; i++) {
    // The driver gives out an address again only when what was there is gone: an object the records still
    // hold at it died in a way they did not see, and a restore would make both in one place.
    struct hent *held = hget(handles[i]);
    if (held && held->rec != r) {
      shim_log("%s made %llx, which a %s record (%llu) still held", shim_cmd_names[r->cmd], (unsigned long long)handles[i],
               shim_cmd_names[held->rec->cmd], (unsigned long long)held->rec->seq);
      handle_died(handles[i]);
    }
    hput(handles[i], r, (uint32_t)i);
    state_drop(handles[i], state_get(handles[i], 1));
  }
  VkObjectType type = shim_cmd_objtype[r->cmd];
  if (type == VK_OBJECT_TYPE_DEVICE_MEMORY) {
    struct rec_vkAllocateMemory *m = (struct rec_vkAllocateMemory *)r;
    struct obj_state *st = state_get(handles[0], 1);
    st->alloc_size = m->pAllocateInfo->allocationSize;
    st->type_index = m->pAllocateInfo->memoryTypeIndex;
    st->import_ino = r->import_ino;
    VkMemoryOpaqueCaptureAddressAllocateInfo *at =
        chain_find(m->pAllocateInfo->pNext, VK_STRUCTURE_TYPE_MEMORY_OPAQUE_CAPTURE_ADDRESS_ALLOCATE_INFO);
    struct obj_state *dev = at ? state_get(r->owner, 0) : NULL;
    if (dev && dev->replays_addresses) {
      VkDeviceMemoryOpaqueCaptureAddressInfo which = {VK_STRUCTURE_TYPE_DEVICE_MEMORY_OPAQUE_CAPTURE_ADDRESS_INFO, NULL,
                                                      (VkDeviceMemory)(uintptr_t)handles[0]};
      st = state_get(handles[0], 1);
      st->address = down.vkGetDeviceMemoryOpaqueCaptureAddress((VkDevice)(uintptr_t)r->owner, &which);
      at->opaqueCaptureAddress = st->address;
    }
    for (const VkBaseInStructure *s = m->pAllocateInfo->pNext; s; s = s->pNext)
      if (s->sType == VK_STRUCTURE_TYPE_IMPORT_MEMORY_HOST_POINTER_INFO_EXT) st->host_import = 1;
    if (!st->host_import) ddsnap_vk_control.memory += st->alloc_size;
  } else if (type == VK_OBJECT_TYPE_COMMAND_BUFFER || type == VK_OBJECT_TYPE_DESCRIPTOR_SET) {
    uint64_t pool = create_info_pool(r);
    for (size_t i = 0; i < n; i++) pool_join(pool, handles[i]);
    if (type == VK_OBJECT_TYPE_DESCRIPTOR_SET) {
      const VkDescriptorSetAllocateInfo *ai = ((struct rec_vkAllocateDescriptorSets *)r)->pAllocateInfo;
      for (size_t i = 0; i < n && i < ai->descriptorSetCount; i++) {
        uint64_t layout = (uint64_t)(uintptr_t)ai->pSetLayouts[i];
        struct obj_state *ls = layout ? state_get(layout, 0) : NULL;
        if (!ls) continue;
        ls->needed++;
        state_get(handles[i], 1)->layout = layout;
      }
    }
  } else if (type == VK_OBJECT_TYPE_PIPELINE_LAYOUT) {
    const VkPipelineLayoutCreateInfo *ci = ((struct rec_vkCreatePipelineLayout *)r)->pCreateInfo;
    for (uint32_t i = 0; i < ci->setLayoutCount; i++) {
      struct obj_state *ls = ci->pSetLayouts[i] ? state_get((uint64_t)(uintptr_t)ci->pSetLayouts[i], 0) : NULL;
      if (ls) ls->needed++;
    }
    r->holds_sets = 1;
  } else if (type == VK_OBJECT_TYPE_PIPELINE) {
    inputs_hold(r);
    modules_hold(r);
    libraries_hold(r);
  }
  pthread_mutex_unlock(&recs_lock);
}

static uint64_t create_info_pool(struct shim_rec *r);

static void pool_died(uint64_t pool);

VKAPI_ATTR VkResult VKAPI_CALL shim_vkResetDescriptorPool(VkDevice device, VkDescriptorPool pool, VkDescriptorPoolResetFlags flags) {
  // A concurrent allocation can reuse a set's address as soon as the driver resets the pool.
  shim_enter_cmd(SHIM_vkResetDescriptorPool);
  pthread_mutex_lock(&recs_lock);
  VkResult res = down.vkResetDescriptorPool(device, pool, flags);
  if (res == VK_SUCCESS) pool_died((uintptr_t)pool);
  pthread_mutex_unlock(&recs_lock);
  shim_leave();
  return res;
}

static uint64_t create_info_pool(struct shim_rec *r) {
  if (r->cmd == SHIM_vkAllocateCommandBuffers)
    return (uint64_t)(uintptr_t)((struct rec_vkAllocateCommandBuffers *)r)->pAllocateInfo->commandPool;
  if (r->cmd == SHIM_vkAllocateDescriptorSets)
    return (uint64_t)(uintptr_t)((struct rec_vkAllocateDescriptorSets *)r)->pAllocateInfo->descriptorPool;
  return 0;
}

// Every draw reads the epoch. Keep it off the counter's cache line.
_Alignas(64) static _Atomic unsigned open_transient_cbs;
static _Atomic int draining_cbs;
__thread uint64_t tls_unrecorded_cb, tls_cb_epoch;
_Alignas(64) uint64_t cb_epoch;

static struct gate shared_owner;

static void cache_transient(struct obj_state *st, uint64_t h) {
  if (!st->transient_owner) st->transient_owner = my_gate;
  else if (st->transient_owner != my_gate) st->transient_owner = &shared_owner;
  tls_unrecorded_cb = h;
  tls_cb_epoch = __atomic_load_n(&cb_epoch, __ATOMIC_RELAXED);
}

static void invalidate_transient(struct obj_state *st, uint64_t h) {
  if (tls_unrecorded_cb == h) tls_unrecorded_cb = 0;
  if (st->transient_owner && st->transient_owner != my_gate)
    __atomic_add_fetch(&cb_epoch, 1, __ATOMIC_RELAXED);
  st->transient_owner = NULL;
}

static void transient_done(uint64_t h, struct obj_state *st) {
  if (!st || !st->transient_open) return;
  invalidate_transient(st, h);
  st->transient_open = 0;
  open_transient_cbs--;
}

static int shim_transient_begin(uint64_t owner, const VkCommandBufferBeginInfo *info) {
  if (tls_unrecorded_cb == owner) tls_unrecorded_cb = 0;
  if (!info || !(info->flags & VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT) || draining_cbs) return 0;
  pthread_mutex_lock(&recs_lock);
  struct hent *e = hget(owner);
  struct obj_state *st = state_get(owner, 0);
  int transient = st && e && e->rec->cmd == SHIM_vkAllocateCommandBuffers &&
                  ((struct rec_vkAllocateCommandBuffers *)e->rec)->pAllocateInfo->level == VK_COMMAND_BUFFER_LEVEL_PRIMARY;
  if (transient) {
    // Reserve before checking the drain so a checkpoint cannot miss a racing begin.
    open_transient_cbs++;
    if (draining_cbs) {
      open_transient_cbs--;
      transient = 0;
    } else {
      cb_clear(owner, st);
      st->transient_open = 1;
      cache_transient(st, owner);
    }
  }
  pthread_mutex_unlock(&recs_lock);
  return transient;
}

int shim_begin_needs_record(uint64_t owner, const VkCommandBufferBeginInfo *info, VkResult res) {
  if (res == VK_SUCCESS && info) return !shim_transient_begin(owner, info);
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get(owner, 0);
  if (st && st->transient_open) cb_clear(owner, st);
  pthread_mutex_unlock(&recs_lock);
  return 0;
}

void shim_cb_end(VkCommandBuffer cb) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uintptr_t)cb, 0);
  if (st) {
    if (st->transient_open) invalidate_transient(st, (uintptr_t)cb);
    st->ended = 1;
  }
  pthread_mutex_unlock(&recs_lock);
}

void shim_cb_reset(VkCommandBuffer cb) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uintptr_t)cb, 0);
  if (st) cb_clear((uintptr_t)cb, st);
  pthread_mutex_unlock(&recs_lock);
}

void shim_pool_reset(VkCommandPool pool) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *ps = state_get((uintptr_t)pool, 0);
  for (uint64_t m = ps ? ps->members : 0; m;) {
    struct obj_state *ms = state_get(m, 0);
    if (!ms) break;
    cb_clear(m, ms);
    m = ms->pool_next;
  }
  pthread_mutex_unlock(&recs_lock);
}

int shim_cmd_new(int cmd, size_t size, uint64_t owner, struct shim_commands **commands, struct shim_command **record) {
  // Vulkan requires external synchronisation of a command buffer. Only the handle table can move
  // under us. The begin record and its arena stay put until the buffer is reset or freed.
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get(owner, 0);
  if (st && st->transient_open && !st->ended) {
    cache_transient(st, owner);
    pthread_mutex_unlock(&recs_lock);
    return 0;
  }
  *commands = st ? st->commands : NULL;
  uint64_t seq = recs_seq;
  pthread_mutex_unlock(&recs_lock);
  *record = NULL;
  if (!*commands) return 1;
  // An earlier failed copy already set recs_incomplete if its command succeeded; a rejected one must not taint this call.
  (*commands)->arena->failed = 0;
  *record = dc_alloc((*commands)->arena, size);
  if (*record) **record = (struct shim_command){.cmd = cmd, .seq = seq};
  return 1;
}

void shim_cmd_recorded(struct shim_commands *commands, struct shim_command *r, VkResult res) {
  if (res < 0) return;
  if (!r || commands->arena->failed) {
    recs_incomplete = 1;
    return;
  }
  if (commands->last) commands->last->next = r;
  else commands->first = r;
  commands->last = r;
}

static void cb_clear(uint64_t h, struct obj_state *st) {
  transient_done(h, st);
  st->commands = NULL;
  rec_free(st->begin);
  st->begin = NULL;
  st->ended = 0;
}

static void pool_leave(uint64_t h) {
  struct obj_state *st = state_get(h, 0);
  if (!st || !st->pool) return;
  struct obj_state *prev = st->pool_prev ? state_get(st->pool_prev, 0) : NULL;
  struct obj_state *next = st->pool_next ? state_get(st->pool_next, 0) : NULL;
  struct obj_state *ps = state_get(st->pool, 0);
  if (prev) prev->pool_next = st->pool_next;
  else if (ps && ps->members == h) ps->members = st->pool_next;
  if (next) next->pool_prev = st->pool_prev;
  st->pool = st->pool_prev = st->pool_next = 0;
}

static void pool_join(uint64_t pool, uint64_t h) {
  if (!pool || !h) return;
  state_get(pool, 1);
  state_get(h, 1);
  struct obj_state *ps = state_get(pool, 0), *st = state_get(h, 0);
  if (!ps || !st) return;
  pool_leave(h);
  struct obj_state *head = ps->members ? state_get(ps->members, 0) : NULL;
  if (head) head->pool_prev = h;
  st->pool = pool;
  st->pool_prev = 0;
  st->pool_next = head ? ps->members : 0;
  ps->members = h;
}

static void pool_release(struct obj_state *ps) {
  for (uint64_t m = ps->members; m;) {
    struct obj_state *ms = state_get(m, 0);
    m = ms ? ms->pool_next : 0;
    if (ms) ms->pool = ms->pool_prev = ms->pool_next = 0;
  }
  ps->members = 0;
}

static void state_drop(uint64_t h, struct obj_state *st) {
  cb_clear(h, st);
  pool_leave(h);
  pool_release(st);
  free(st->saved);
  if (!st->host_import) ddsnap_vk_control.memory -= st->alloc_size;
  memset(st, 0, sizeof(*st));
}

// Descriptor updates in the order they were made (through cb_next). One update may write several sets,
// which die at different times: an update is kept while any set it wrote lives and still holds something
// from it, and replayed for those.
static struct shim_rec *updates_head, *updates_tail;
static size_t updates_count, updates_prune_at = 1024;

static int set_written_before(uint64_t set, const struct shim_rec *r) {
  struct hent *e = set ? hget(set) : NULL;
  return e && e->rec->seq < r->seq;
}

static int copy_lives(const VkCopyDescriptorSet *c, const struct shim_rec *r) {
  return c->descriptorCount > 0 &&
         set_written_before((uint64_t)(uintptr_t)c->dstSet, r) &&
         set_written_before((uint64_t)(uintptr_t)c->srcSet, r);
}

// The elements of live sets that newer updates write, while updates_prune goes from the newest to the oldest.
// Entries with round < written_base are empty; per-set invalidation raises a set's active round above written_base.
struct written { uint64_t set, round; uint32_t binding, element; };
static struct written *written;
static size_t written_cap, written_count;
static uint64_t written_base = 1, written_next = 1;

static uint64_t written_active_round(uint64_t set) {
  struct obj_state *st = state_get(set, 0);
  return st && st->written_round > written_base ? st->written_round : written_base;
}

static size_t written_home(uint64_t set, uint32_t binding, uint32_t element) {
  uint64_t h = (set ^ ((uint64_t)binding << 32 | element)) * 0x9E3779B97F4A7C15ull;
  return (h ^ h >> 32) & (written_cap - 1);
}

static struct written *written_slot(uint64_t set, uint32_t binding, uint32_t element) {
  size_t i = written_home(set, binding, element);
  while (written[i].round >= written_base &&
         (written[i].set != set || written[i].binding != binding || written[i].element != element))
    i = (i + 1) & (written_cap - 1);
  return &written[i];
}

static void written_erase_at(size_t hole) {
  size_t mask = written_cap - 1;
  for (size_t cur = (hole + 1) & mask; written[cur].round >= written_base; cur = (cur + 1) & mask) {
    size_t home = written_home(written[cur].set, written[cur].binding, written[cur].element);
    if (((hole - home) & mask) < ((cur - home) & mask)) {
      written[hole] = written[cur];
      hole = cur;
    }
  }
  written[hole].round = 0;
  written_count--;
}

static void written_unmark(uint64_t set, uint32_t binding, uint32_t element) {
  if (!written_cap || !written_count) return;
  struct written *e = written_slot(set, binding, element);
  if (e->round >= written_base) written_erase_at((size_t)(e - written));
}

static void written_mark(uint64_t set, uint32_t binding, uint32_t element, uint64_t sr) {
  struct written *e = written_slot(set, binding, element);
  if (e->round < written_base) written_count++;
  *e = (struct written){set, sr, binding, element};
}

static int written_room(size_t more) {
  if ((written_count + more) * 2 <= written_cap) return 1;
  size_t live = 0;
  for (size_t i = 0; i < written_cap; i++)
    if (written[i].round >= written_base && written[i].round == written_active_round(written[i].set)) live++;
  size_t cap = written_cap ? written_cap : 1024;
  while ((live + more) * 2 > cap) cap *= 2;
  struct written *old = written, *grown = calloc(cap, sizeof(*grown));
  if (!grown) return 0;
  size_t old_cap = written_cap;
  written = grown;
  written_cap = cap;
  written_count = 0;
  for (size_t i = 0; i < old_cap; i++) {
    if (old[i].round >= written_base && old[i].round == written_active_round(old[i].set)) {
      *written_slot(old[i].set, old[i].binding, old[i].element) = old[i];
      written_count++;
    }
  }
  free(old);
  return 1;
}

static void written_forget(void) {
  written_base = ++written_next;
  written_count = 0;
}

static void written_forget_set(uint64_t set) {
  struct obj_state *st = state_get(set, 1);
  if (st && st != &state_sink) st->written_round = ++written_next;
  else written_forget();
}

struct slot_coord { uint32_t binding, element; };

static const VkDescriptorSetLayoutBinding *layout_binding(uint64_t set, uint32_t binding) {
  struct obj_state *st = state_get(set, 0);
  struct hent *e = st && st->layout ? hget(st->layout) : NULL;
  if (!e || e->rec->cmd != SHIM_vkCreateDescriptorSetLayout) return NULL;
  const VkDescriptorSetLayoutCreateInfo *ci = ((struct rec_vkCreateDescriptorSetLayout *)e->rec)->pCreateInfo;
  if (!ci || !ci->pBindings) return NULL;
  for (uint32_t i = 0; i < ci->bindingCount; i++)
    if (ci->pBindings[i].binding == binding) return &ci->pBindings[i];
  return NULL;
}

static int binding_names_sampler(uint64_t set, uint32_t binding) {
  const VkDescriptorSetLayoutBinding *b = layout_binding(set, binding);
  return b && !b->pImmutableSamplers &&
         (b->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER ||
          b->descriptorType == VK_DESCRIPTOR_TYPE_MUTABLE_EXT);
}

static int binding_has_immutable_samplers(uint64_t set, uint32_t binding) {
  const VkDescriptorSetLayoutBinding *b = layout_binding(set, binding);
  return b && b->pImmutableSamplers &&
         (b->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER ||
          b->descriptorType == VK_DESCRIPTOR_TYPE_SAMPLER);
}

struct range_iter {
  const VkDescriptorSetLayoutCreateInfo *ci;
  const VkDescriptorSetLayoutBinding *cur;
  uint32_t idx, binding, elem, left;
  uint8_t sorted;
};

static const VkDescriptorSetLayoutBinding *layout_next_binding(const VkDescriptorSetLayoutCreateInfo *ci,
                                                               uint32_t *idx, uint8_t sorted, uint32_t after) {
  if (sorted) {
    for (uint32_t i = *idx + 1; i < ci->bindingCount; i++) {
      if (ci->pBindings[i].descriptorCount > 0) {
        *idx = i;
        return &ci->pBindings[i];
      }
    }
    return NULL;
  }
  const VkDescriptorSetLayoutBinding *next = NULL;
  uint32_t next_idx = 0;
  for (uint32_t i = 0; i < ci->bindingCount; i++) {
    const VkDescriptorSetLayoutBinding *cand = &ci->pBindings[i];
    if (cand->binding > after && cand->descriptorCount > 0 && (!next || cand->binding < next->binding)) {
      next = cand;
      next_idx = i;
    }
  }
  if (next) *idx = next_idx;
  return next;
}

// Validates [start, start+count) across consecutive non-empty layout bindings per Vulkan rules.
// 1: resolved from the recorded layout; 0: layout unknown (capped single-binding fallback);
// -1: empty, overflow, inline uniform block, or out of bounds.
static int range_begin(uint64_t set, uint32_t binding, uint32_t start, uint32_t count, struct range_iter *it) {
  if (!count) return -1;
  struct obj_state *st = state_get(set, 0);
  struct hent *e = st && st->layout ? hget(st->layout) : NULL;
  if (!e || e->rec->cmd != SHIM_vkCreateDescriptorSetLayout) {
    if (count > 256 || start > UINT32_MAX - count) return -1;
    *it = (struct range_iter){NULL, NULL, 0, binding, start, count, 0};
    return 0;
  }
  const VkDescriptorSetLayoutCreateInfo *ci = ((struct rec_vkCreateDescriptorSetLayout *)e->rec)->pCreateInfo;
  if (!ci || !ci->pBindings) {
    if (count > 256 || start > UINT32_MAX - count) return -1;
    *it = (struct range_iter){NULL, NULL, 0, binding, start, count, 0};
    return 0;
  }
  const VkDescriptorSetLayoutBinding *first = NULL;
  uint32_t first_idx = 0;
  uint8_t sorted = 1;
  for (uint32_t i = 0; i < ci->bindingCount; i++) {
    if (i && ci->pBindings[i].binding <= ci->pBindings[i - 1].binding) sorted = 0;
    if (ci->pBindings[i].binding == binding) {
      first = &ci->pBindings[i];
      first_idx = i;
    }
  }
  if (!first) return -1;
  const VkDescriptorSetLayoutBinding *cur = first;
  uint32_t cur_idx = first_idx, elem = start, rem = count;
  for (;;) {
    if (cur->descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) return -1;
    if (cur->descriptorCount == 0) {
      if (elem != 0) return -1;
    } else if (elem >= cur->descriptorCount) {
      return -1;
    } else {
      uint32_t avail = cur->descriptorCount - elem;
      if (rem <= avail) break;
      rem -= avail;
    }
    cur = layout_next_binding(ci, &cur_idx, sorted, cur->binding);
    if (!cur) return -1;
    elem = 0;
  }
  if (first->descriptorCount == 0) {
    first = layout_next_binding(ci, &first_idx, sorted, first->binding);
    start = 0;
  }
  *it = (struct range_iter){ci, first, first_idx, first->binding, start, count, sorted};
  return 1;
}

static int range_next(struct range_iter *it, struct slot_coord *out) {
  if (!it->left) return 0;
  *out = (struct slot_coord){it->binding, it->elem};
  it->left--;
  it->elem++;
  if (it->left && it->ci && it->elem >= it->cur->descriptorCount) {
    it->cur = layout_next_binding(it->ci, &it->idx, it->sorted, it->cur->binding);
    it->binding = it->cur->binding;
    it->elem = 0;
  }
  return 1;
}

static int set_has_known_layout(uint64_t set) {
  struct obj_state *st = state_get(set, 0);
  struct hent *e = st && st->layout ? hget(st->layout) : NULL;
  if (!e || e->rec->cmd != SHIM_vkCreateDescriptorSetLayout) return 0;
  const VkDescriptorSetLayoutCreateInfo *ci = ((struct rec_vkCreateDescriptorSetLayout *)e->rec)->pCreateInfo;
  return ci && ci->pBindings != NULL;
}

static int binding_is_inline_uniform(uint64_t set, uint32_t binding) {
  const VkDescriptorSetLayoutBinding *b = layout_binding(set, binding);
  return b && b->descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK;
}

static int range_leaves_binding(const VkDescriptorSetLayoutBinding *b, uint32_t start, uint32_t count) {
  return !b || start > b->descriptorCount || count > b->descriptorCount - start;
}

static int copy_may_read_inline(const VkCopyDescriptorSet *c, uint64_t set, uint32_t binding, int leaves_binding) {
  if ((uint64_t)(uintptr_t)c->srcSet != set) return 0;
  if (c->srcBinding == binding) return 1;
  const VkDescriptorSetLayoutBinding *b = layout_binding(set, c->srcBinding);
  if (b && b->descriptorCount && b->descriptorType != VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) return 0;
  return leaves_binding || range_leaves_binding(b, c->srcArrayElement, c->descriptorCount);
}

static int write_type_comparable(VkDescriptorType type) {
  return type <= VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT || type == VK_DESCRIPTOR_TYPE_MUTABLE_EXT;
}

static int write_materializable(const VkWriteDescriptorSet *w) {
  if (w->pNext) return 0;
  switch (w->descriptorType) {
    case VK_DESCRIPTOR_TYPE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
      return w->pImageInfo != NULL;
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
      return w->pTexelBufferView != NULL;
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC:
      return w->pBufferInfo != NULL;
    case VK_DESCRIPTOR_TYPE_MUTABLE_EXT:
      return !w->pImageInfo && !w->pBufferInfo && !w->pTexelBufferView;
    default:
      return 0;
  }
}

static int handle_reused(uint64_t h, const struct shim_rec *r) {
  struct hent *e = h ? hget(h) : NULL;
  return e && e->rec->seq >= r->seq;
}

static int write_handle_reused(const VkWriteDescriptorSet *w, uint32_t j, int names_sampler, const struct shim_rec *r) {
  switch (w->descriptorType) {
    case VK_DESCRIPTOR_TYPE_SAMPLER:
      return w->pImageInfo && handle_reused((uint64_t)(uintptr_t)w->pImageInfo[j].sampler, r);
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
      if (names_sampler && w->pImageInfo && handle_reused((uint64_t)(uintptr_t)w->pImageInfo[j].sampler, r)) return 1;
      return w->pImageInfo && handle_reused((uint64_t)(uintptr_t)w->pImageInfo[j].imageView, r);
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
      return w->pImageInfo && handle_reused((uint64_t)(uintptr_t)w->pImageInfo[j].imageView, r);
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
      return w->pTexelBufferView && handle_reused((uint64_t)(uintptr_t)w->pTexelBufferView[j], r);
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC:
      return w->pBufferInfo && handle_reused((uint64_t)(uintptr_t)w->pBufferInfo[j].buffer, r);
    default:
      return 0;
  }
}

// Forward pass tracks each live slot's canonical origin and value identity so cyclic copies
// (including non-materializable ones) and copies whose source set is about to die collapse cleanly.
struct origin_ent {
  uint64_t set, round;
  uint32_t binding, element;
  uint64_t val_id;
  const struct shim_rec *rec;
  const VkWriteDescriptorSet *write;
  const struct shim_rec *by;
  uint32_t elem;
  uint8_t from_copy;
  uint8_t opaque;
};
static struct origin_ent *origin;
static size_t origin_cap, origin_count;
static uint64_t origin_base = 1, origin_next = 1, origin_val_seq = 1;

static uint64_t origin_active_round(uint64_t set) {
  struct obj_state *st = state_get(set, 0);
  return st && st->origin_round > origin_base ? st->origin_round : origin_base;
}

static size_t origin_home(uint64_t set, uint32_t binding, uint32_t element) {
  uint64_t h = (set ^ ((uint64_t)binding << 32 | element)) * 0x9E3779B97F4A7C15ull;
  return (h ^ h >> 32) & (origin_cap - 1);
}

static struct origin_ent *origin_slot(uint64_t set, uint32_t binding, uint32_t element) {
  size_t i = origin_home(set, binding, element);
  while (origin[i].round >= origin_base &&
         (origin[i].set != set || origin[i].binding != binding || origin[i].element != element))
    i = (i + 1) & (origin_cap - 1);
  return &origin[i];
}

static void origin_erase_at(size_t hole) {
  size_t mask = origin_cap - 1;
  for (size_t cur = (hole + 1) & mask; origin[cur].round >= origin_base; cur = (cur + 1) & mask) {
    size_t home = origin_home(origin[cur].set, origin[cur].binding, origin[cur].element);
    if (((hole - home) & mask) < ((cur - home) & mask)) {
      origin[hole] = origin[cur];
      hole = cur;
    }
  }
  origin[hole].round = 0;
  origin_count--;
}

static void origin_erase(uint64_t set, uint32_t binding, uint32_t element) {
  if (!origin_cap || !origin_count) return;
  struct origin_ent *e = origin_slot(set, binding, element);
  if (e->round >= origin_base) origin_erase_at((size_t)(e - origin));
}

static const struct origin_ent *origin_get(uint64_t set, uint32_t binding, uint32_t element) {
  if (!origin_cap || !origin_count) return NULL;
  struct origin_ent *e = origin_slot(set, binding, element);
  return e->round == origin_active_round(set) ? e : NULL;
}

static void origin_put(uint64_t set, uint32_t binding, uint32_t element, uint64_t sr, uint64_t val_id,
                       const struct shim_rec *rec, const VkWriteDescriptorSet *w, uint32_t elem,
                       uint8_t from_copy, uint8_t opaque, const struct shim_rec *by) {
  struct origin_ent *e = origin_slot(set, binding, element);
  if (e->round < origin_base) origin_count++;
  *e = (struct origin_ent){set, sr, binding, element, val_id, rec, w, by, elem, from_copy, opaque};
}

static int origin_room(size_t more) {
  if ((origin_count + more) * 2 <= origin_cap) return 1;
  size_t live = 0;
  for (size_t i = 0; i < origin_cap; i++)
    if (origin[i].round >= origin_base && origin[i].round == origin_active_round(origin[i].set)) live++;
  size_t cap = origin_cap ? origin_cap : 1024;
  while ((live + more) * 2 > cap) cap *= 2;
  struct origin_ent *old = origin, *grown = calloc(cap, sizeof(*grown));
  if (!grown) return 0;
  size_t old_cap = origin_cap;
  origin = grown;
  origin_cap = cap;
  origin_count = 0;
  for (size_t i = 0; i < old_cap; i++) {
    if (old[i].round >= origin_base && old[i].round == origin_active_round(old[i].set)) {
      *origin_slot(old[i].set, old[i].binding, old[i].element) = old[i];
      origin_count++;
    }
  }
  free(old);
  return 1;
}

static void origin_forget(void) {
  origin_base = ++origin_next;
  origin_count = 0;
}

static int origin_forget_set(uint64_t set) {
  struct obj_state *st = state_get(set, 1);
  if (st && st != &state_sink) {
    st->origin_round = ++origin_next;
    st->origin_unknown = 1;
    return 1;
  }
  origin_forget();
  return 0;
}

// Single-allocation synthesized write compatible with rec_free (no dc_alloc 1 KiB chunk per slot).
struct rec_synth_write {
  struct rec_vkUpdateDescriptorSets u;
  VkWriteDescriptorSet write;
  union {
    VkDescriptorImageInfo image;
    VkDescriptorBufferInfo buffer;
    VkBufferView texel;
  } info;
};

static struct shim_rec *materialize_copy_write(const struct origin_ent *oe, int *oom) {
  const VkWriteDescriptorSet *w = oe->write;
  int names_sampler = w->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER &&
                      binding_names_sampler(oe->set, oe->binding);
  if (write_handle_reused(w, oe->elem, names_sampler, oe->rec)) return NULL;
  struct rec_synth_write *sw = calloc(1, sizeof(*sw));
  if (!sw) {
    *oom = 1;
    return NULL;
  }
  sw->u.base.cmd = SHIM_vkUpdateDescriptorSets;
  sw->u.base.owner = oe->rec->owner;
  sw->u.base.seq = ++recs_seq;
  sw->u.device = (VkDevice)(uintptr_t)oe->rec->owner;
  sw->u.descriptorWriteCount = 1;
  sw->u.pDescriptorWrites = &sw->write;
  sw->write.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
  sw->write.dstSet = (VkDescriptorSet)(uintptr_t)oe->set;
  sw->write.dstBinding = oe->binding;
  sw->write.dstArrayElement = oe->element;
  sw->write.descriptorCount = 1;
  sw->write.descriptorType = w->descriptorType;
  switch (w->descriptorType) {
    case VK_DESCRIPTOR_TYPE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
      sw->info.image = w->pImageInfo[oe->elem];
      sw->write.pImageInfo = &sw->info.image;
      break;
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
      sw->info.texel = w->pTexelBufferView[oe->elem];
      sw->write.pTexelBufferView = &sw->info.texel;
      break;
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC:
      sw->info.buffer = w->pBufferInfo[oe->elem];
      sw->write.pBufferInfo = &sw->info.buffer;
      break;
    case VK_DESCRIPTOR_TYPE_MUTABLE_EXT:
      break;
    default:
      free(sw);
      return NULL;
  }
  return &sw->u.base;
}

static struct shim_rec *materialize_before(struct origin_ent *oe, struct shim_rec **link, struct shim_rec *before, int *oom) {
  struct shim_rec *m = materialize_copy_write(oe, oom);
  if (!m) return NULL;
  m->cb_next = before;
  *link = m;
  updates_count++;
  oe->rec = m;
  oe->write = ((const struct rec_vkUpdateDescriptorSets *)m)->pDescriptorWrites;
  oe->elem = 0;
  oe->from_copy = 0;
  return m;
}

// Returns non-zero if allocation failed during materialization; marks copy_unpreserved per source set.
static int updates_materialize_copies(void) {
  struct origin_val {
    uint64_t val_id;
    const struct shim_rec *rec;
    const VkWriteDescriptorSet *write;
    uint32_t elem;
    uint8_t opaque;
  } vals_small[256];
  int oom = 0;
  struct shim_rec *prev = NULL, **link = &updates_head;
  for (struct shim_rec *r = updates_head; r && !oom;) {
    struct shim_rec *next = r->cb_next;
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    for (uint32_t i = 0; i < u->descriptorWriteCount; i++) {
      const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
      uint64_t dst = (uint64_t)(uintptr_t)w->dstSet;
      if (!w->descriptorCount || !set_written_before(dst, r)) continue;
      if (w->descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK) continue;
      struct range_iter it;
      if (range_begin(dst, w->dstBinding, w->dstArrayElement, w->descriptorCount, &it) != 1) {
        if (!origin_forget_set(dst)) {
          oom = 1;
          break;
        }
        continue;
      }
      if (!origin_room(w->descriptorCount)) {
        oom = 1;
        break;
      }
      int mat = write_materializable(w);
      uint64_t sr = origin_active_round(dst);
      struct slot_coord coord;
      for (uint32_t j = 0; range_next(&it, &coord); j++) {
        uint64_t vid = ++origin_val_seq;
        if (mat) origin_put(dst, coord.binding, coord.element, sr, vid, r, w, j, 0, 0, r);
        else origin_put(dst, coord.binding, coord.element, sr, vid, NULL, NULL, 0, 0, 1, r);
      }
    }
    int all_copies_noop = u->descriptorWriteCount == 0;
    for (uint32_t i = 0; i < u->descriptorCopyCount && !oom; i++) {
      const VkCopyDescriptorSet *c = &u->pDescriptorCopies[i];
      if (!copy_lives(c, r)) continue;
      uint64_t src = (uint64_t)(uintptr_t)c->srcSet;
      uint64_t dst = (uint64_t)(uintptr_t)c->dstSet;
      struct range_iter src_it, dst_it;
      int dst_ok = range_begin(dst, c->dstBinding, c->dstArrayElement, c->descriptorCount, &dst_it) == 1;
      int src_ok = range_begin(src, c->srcBinding, c->srcArrayElement, c->descriptorCount, &src_it) == 1;
      if (!dst_ok || !src_ok) {
        all_copies_noop = 0;
        if (set_has_known_layout(src)) state_get(src, 1)->copy_unpreserved = 1;
        int inline_src = !src_ok && binding_is_inline_uniform(src, c->srcBinding);
        int inline_dst = !dst_ok && binding_is_inline_uniform(dst, c->dstBinding);
        // Inline uniform copies cannot touch other bindings; flush/forget only for non-inline unresolvable ranges.
        if (!inline_src) {
          if (src_ok) {
            uint64_t sr = origin_active_round(src);
            struct slot_coord coord;
            while (range_next(&src_it, &coord)) {
              struct origin_ent *se = origin_cap && origin_count ? origin_slot(src, coord.binding, coord.element) : NULL;
              if (se && se->round == sr && se->from_copy) {
                struct shim_rec *m = materialize_before(se, link, r, &oom);
                if (m) {
                  prev = m;
                  link = &m->cb_next;
                }
              }
            }
          } else if (origin_count) {
            uint64_t sr = origin_active_round(src);
            for (size_t k = 0; k < origin_cap; k++) {
              struct origin_ent *se = &origin[k];
              if (se->round == sr && se->set == src && se->from_copy) {
                struct shim_rec *m = materialize_before(se, link, r, &oom);
                if (m) {
                  prev = m;
                  link = &m->cb_next;
                }
              }
            }
          }
        }
        if (dst_ok) {
          struct slot_coord coord;
          while (range_next(&dst_it, &coord)) origin_erase(dst, coord.binding, coord.element);
        } else if (!inline_dst && !origin_forget_set(dst)) {
          oom = 1;
          break;
        }
        continue;
      }
      struct origin_val *vals = vals_small;
      if (c->descriptorCount > 256) {
        vals = malloc((size_t)c->descriptorCount * sizeof(*vals));
        if (!vals) {
          oom = 1;
          break;
        }
      }
      if (!origin_room((size_t)c->descriptorCount)) {
        if (vals != vals_small) free(vals);
        oom = 1;
        break;
      }
      struct obj_state *src_st = state_get(src, 0);
      int src_unknown = src_st && src_st->origin_unknown;
      struct slot_coord coord;
      uint32_t sampler_binding = 0;
      int immutable = 0;
      for (uint32_t j = 0; range_next(&src_it, &coord); j++) {
        if (!j || coord.binding != sampler_binding) {
          sampler_binding = coord.binding;
          immutable = binding_has_immutable_samplers(src, coord.binding);
        }
        const struct origin_ent *se = origin_get(src, coord.binding, coord.element);
        if (immutable) {
          if (se && se->from_copy && se->by == r) {
            for (uint32_t k = 0; k < i; k++)
              if (u->pDescriptorCopies[k].dstSet == c->srcSet && copy_lives(&u->pDescriptorCopies[k], r))
                state_get((uint64_t)(uintptr_t)u->pDescriptorCopies[k].srcSet, 1)->copy_unpreserved = 1;
          } else if (se && se->from_copy) {
            struct shim_rec *m = materialize_before(origin_slot(src, coord.binding, coord.element), link, r, &oom);
            if (m) {
              prev = m;
              link = &m->cb_next;
            }
          }
          vals[j] = (struct origin_val){++origin_val_seq, NULL, NULL, 0, 1};
        } else if (se) {
          vals[j] = (struct origin_val){se->val_id, se->rec, se->write, se->elem, se->opaque};
        } else if (src_unknown) {
          // Forgotten set may hold unknown live values; never mistake them for unwritten val_id 0.
          vals[j] = (struct origin_val){++origin_val_seq, NULL, NULL, 0, 1};
        } else {
          vals[j] = (struct origin_val){0, NULL, NULL, 0, 0};
        }
      }
      struct obj_state *dst_st = state_get(dst, 0);
      int dst_unknown = dst_st && dst_st->origin_unknown;
      uint64_t dst_sr = origin_active_round(dst);
      for (uint32_t j = 0; range_next(&dst_it, &coord); j++) {
        const struct origin_ent *de = origin_get(dst, coord.binding, coord.element);
        int same = de ? (de->val_id == vals[j].val_id) : (!dst_unknown && vals[j].val_id == 0);
        if (same) continue;
        all_copies_noop = 0;
        if (vals[j].opaque) state_get(src, 1)->copy_unpreserved = 1;
        if (vals[j].val_id)
          origin_put(dst, coord.binding, coord.element, dst_sr, vals[j].val_id, vals[j].rec, vals[j].write, vals[j].elem,
                     vals[j].rec ? 1 : 0, vals[j].opaque, r);
        else
          origin_erase(dst, coord.binding, coord.element);
      }
      if (vals != vals_small) free(vals);
    }
    if (!oom && all_copies_noop && u->descriptorCopyCount > 0) {
      *link = next;
      if (updates_tail == r) updates_tail = prev;
      updates_count--;
      rec_free(r);
      r = next;
      continue;
    }
    prev = r;
    link = &r->cb_next;
    r = next;
  }
  if (!oom) {
    for (size_t i = 0; i < origin_cap; i++) {
      const struct origin_ent *oe = &origin[i];
      if (oe->round < origin_base || !oe->from_copy || oe->round != origin_active_round(oe->set)) continue;
      struct shim_rec *m = materialize_copy_write(oe, &oom);
      if (!m) continue;
      m->cb_next = NULL;
      if (updates_tail) updates_tail->cb_next = m;
      else updates_head = m;
      updates_tail = m;
      updates_count++;
    }
  }
  origin_forget();
  return oom;
}

// Checks whether [start, start+count) on an inline uniform block binding is overwritten by later ops in cur
// (after write_from / copy_from) and newer kept updates in updates_head before any copy reads that binding.
static int inline_range_covered(const struct shim_rec *cur, uint32_t write_from, uint32_t copy_from,
                                uint64_t dst, uint32_t binding, uint32_t start, uint32_t count) {
  if (!count || start > UINT32_MAX - count) return 0;
  uint32_t lo = start, hi = start + count;
  int leaves_binding = range_leaves_binding(layout_binding(dst, binding), start, count);
  for (int progress = 1; progress && lo < hi;) {
    progress = 0;
    for (const struct shim_rec *r = cur; r && lo < hi; r = (r == cur) ? updates_head : r->cb_next) {
      const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
      uint32_t w0 = (r == cur) ? write_from : 0;
      uint32_t c0 = (r == cur) ? copy_from : 0;
      for (uint32_t i = w0; i < u->descriptorWriteCount && lo < hi; i++) {
        const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
        if (w->descriptorType != VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK ||
            (uint64_t)(uintptr_t)w->dstSet != dst || w->dstBinding != binding ||
            !w->descriptorCount || w->dstArrayElement > UINT32_MAX - w->descriptorCount ||
            !set_written_before(dst, r))
          continue;
        uint32_t a = w->dstArrayElement, b = a + w->descriptorCount;
        if (a <= lo && b > lo) {
          lo = b;
          progress = 1;
        }
        if (b >= hi && a < hi) {
          hi = a;
          progress = 1;
        }
      }
      int stopped = 0;
      for (uint32_t i = c0; i < u->descriptorCopyCount && lo < hi; i++) {
        const VkCopyDescriptorSet *c = &u->pDescriptorCopies[i];
        if (!copy_lives(c, r)) continue;
        if (copy_may_read_inline(c, dst, binding, leaves_binding)) {
          stopped = 1;
          break;
        }
        if ((uint64_t)(uintptr_t)c->dstSet != dst || c->dstBinding != binding ||
            c->dstArrayElement > UINT32_MAX - c->descriptorCount)
          continue;
        uint32_t a = c->dstArrayElement, b = a + c->descriptorCount;
        if (a <= lo && b > lo) {
          lo = b;
          progress = 1;
        }
        if (b >= hi && a < hi) {
          hi = a;
          progress = 1;
        }
      }
      if (stopped) break;
    }
  }
  return lo >= hi;
}

static int range_replaced(uint64_t set, struct range_iter *it) {
  if (!written_cap || !written_count) return 0;
  uint64_t sr = written_active_round(set);
  struct slot_coord coord;
  while (range_next(it, &coord))
    if (written_slot(set, coord.binding, coord.element)->round != sr) return 0;
  return 1;
}

static int write_replaced(const struct shim_rec *r, uint32_t wi, const VkWriteDescriptorSet *w) {
  uint64_t dst = (uint64_t)(uintptr_t)w->dstSet;
  if (w->descriptorType == VK_DESCRIPTOR_TYPE_INLINE_UNIFORM_BLOCK)
    return inline_range_covered(r, wi + 1, 0, dst, w->dstBinding, w->dstArrayElement, w->descriptorCount);
  if (!write_type_comparable(w->descriptorType)) return 0;
  struct range_iter it;
  if (range_begin(dst, w->dstBinding, w->dstArrayElement, w->descriptorCount, &it) < 0) return 0;
  return range_replaced(dst, &it);
}

static int copy_replaced(const struct shim_rec *r, uint32_t ci, const VkCopyDescriptorSet *c) {
  const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
  uint64_t dst = (uint64_t)(uintptr_t)c->dstSet;
  if (binding_is_inline_uniform(dst, c->dstBinding))
    return inline_range_covered(r, u->descriptorWriteCount, ci + 1, dst, c->dstBinding, c->dstArrayElement,
                                c->descriptorCount);
  struct range_iter it;
  if (range_begin(dst, c->dstBinding, c->dstArrayElement, c->descriptorCount, &it) < 0) return 0;
  return range_replaced(dst, &it);
}

static int update_needed(const struct shim_rec *r) {
  const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
  for (uint32_t i = 0; i < u->descriptorWriteCount; i++) {
    const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
    if (set_written_before((uint64_t)(uintptr_t)w->dstSet, r) && !write_replaced(r, i, w)) return 1;
  }
  for (uint32_t i = 0; i < u->descriptorCopyCount; i++) {
    const VkCopyDescriptorSet *c = &u->pDescriptorCopies[i];
    if (copy_lives(c, r) && !copy_replaced(r, i, c)) return 1;
  }
  return 0;
}

static void update_note_writes(const struct shim_rec *r, int oom, int *lost) {
  const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
  // Replay executes writes then copies; walk backwards so copy reads unmark only what precedes them.
  for (uint32_t i = u->descriptorCopyCount; i-- > 0;) {
    const VkCopyDescriptorSet *c = &u->pDescriptorCopies[i];
    if (!copy_lives(c, r) || copy_replaced(r, i, c)) continue;
    uint64_t dst = (uint64_t)(uintptr_t)c->dstSet;
    uint64_t src = (uint64_t)(uintptr_t)c->srcSet;
    struct obj_state *ss = state_get(src, 1);
    ss->copied_from = 1;
    struct obj_state *ds = state_get(dst, 0);
    if (ss->dying && (oom || ss->copy_unpreserved) && (!ds || !ds->dying)) *lost = 1;
    struct range_iter it;
    if (range_begin(dst, c->dstBinding, c->dstArrayElement, c->descriptorCount, &it) >= 0 &&
        written_room(c->descriptorCount)) {
      uint64_t sr = written_active_round(dst);
      struct slot_coord coord;
      while (range_next(&it, &coord)) written_mark(dst, coord.binding, coord.element, sr);
    }
    if (range_begin(src, c->srcBinding, c->srcArrayElement, c->descriptorCount, &it) == 1) {
      struct slot_coord coord;
      while (range_next(&it, &coord)) written_unmark(src, coord.binding, coord.element);
    } else {
      written_forget_set(src);
    }
  }
  for (uint32_t i = u->descriptorWriteCount; i-- > 0;) {
    const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
    if (!write_type_comparable(w->descriptorType)) continue;
    uint64_t set = (uint64_t)(uintptr_t)w->dstSet;
    struct range_iter it;
    if (!set_written_before(set, r) ||
        range_begin(set, w->dstBinding, w->dstArrayElement, w->descriptorCount, &it) < 0 ||
        !written_room(w->descriptorCount))
      continue;
    uint64_t sr = written_active_round(set);
    struct slot_coord coord;
    while (range_next(&it, &coord)) written_mark(set, coord.binding, coord.element, sr);
  }
}

static int updates_prune_inner(void) {
  int has_copies = 0;
  for (struct shim_rec *r = updates_head; r; r = r->cb_next) {
    const struct rec_vkUpdateDescriptorSets *u = (const struct rec_vkUpdateDescriptorSets *)r;
    for (uint32_t i = 0; i < u->descriptorWriteCount; i++) {
      uint64_t dst = (uint64_t)(uintptr_t)u->pDescriptorWrites[i].dstSet;
      struct obj_state *ds = dst ? state_get(dst, 0) : NULL;
      if (ds) ds->origin_unknown = 0;
    }
    if (!u->descriptorCopyCount) continue;
    has_copies = 1;
    for (uint32_t i = 0; i < u->descriptorCopyCount; i++) {
      uint64_t src = (uint64_t)(uintptr_t)u->pDescriptorCopies[i].srcSet;
      uint64_t dst = (uint64_t)(uintptr_t)u->pDescriptorCopies[i].dstSet;
      struct obj_state *ss = src ? state_get(src, 0) : NULL;
      struct obj_state *ds = dst ? state_get(dst, 0) : NULL;
      if (ss) ss->copied_from = ss->copy_unpreserved = ss->origin_unknown = 0;
      if (ds) ds->origin_unknown = 0;
    }
  }
  int oom = has_copies ? updates_materialize_copies() : 0;
  struct shim_rec *newest = NULL;
  for (struct shim_rec *r = updates_head, *n; r; r = n) {
    n = r->cb_next;
    r->cb_next = newest;
    newest = r;
  }
  updates_head = updates_tail = NULL;
  updates_count = 0;
  int lost = 0;
  for (struct shim_rec *r = newest, *n; r; r = n) {
    n = r->cb_next;
    if (!update_needed(r)) {
      rec_free(r);
      continue;
    }
    update_note_writes(r, oom, &lost);
    r->cb_next = updates_head;
    updates_head = r;
    if (!updates_tail) updates_tail = r;
    updates_count++;
  }
  written_forget();
  updates_prune_at = updates_count * 2 + 1024;
  return lost;
}

static void updates_prune(void) { (void)updates_prune_inner(); }

static void handle_died(uint64_t h);

// An application may destroy a set layout while sets and pipeline layouts made with it are in use: the
// driver keeps its own reference. A restore makes those objects from the layout again, so the layout
// stays, in the driver and in the records, until the last of them is gone.
static void layout_unneeded(uint64_t layout) {
  struct obj_state *ls = layout ? state_get(layout, 0) : NULL;
  if (!ls || !ls->needed || --ls->needed || !ls->doomed) return;
  struct hent *e = hget(layout);
  if (!e) return;
  uint64_t device = e->rec->owner;
  handle_died(layout);
  down.vkDestroyDescriptorSetLayout((VkDevice)(uintptr_t)device, (VkDescriptorSetLayout)(uintptr_t)layout, shim_allocator());
}

VKAPI_ATTR void VKAPI_CALL shim_vkDestroyDescriptorSetLayout(VkDevice device, VkDescriptorSetLayout layout,
                                                             const VkAllocationCallbacks *a) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *ls = layout ? state_get((uint64_t)(uintptr_t)layout, 0) : NULL;
  int keep = ls && ls->needed > 0;
  if (keep) ls->doomed = 1;
  pthread_mutex_unlock(&recs_lock);
  if (!keep) gen_vkDestroyDescriptorSetLayout(device, layout, a);
}

static void children_died(struct shim_rec *r) {
  for (size_t i = 0; r->children && i < hcap; i++) {
    if (htab[i].rec != r || !htab[i].handle) continue;
    struct obj_state *st = state_get(htab[i].handle, 0);
    if (st) state_drop(htab[i].handle, st);
    htab[i].rec = NULL;
    r->children--;
  }
}

// One handle of a record died. The record goes when none of its handles lives.
static void handle_died_inner(uint64_t h, int may_prune) {
  struct hent *e = hget(h);
  if (!e) return;
  struct obj_state *st = state_get(h, 0);
  if (may_prune && st && st->copied_from) {
    // Materialize surviving destinations before the source set and its layout disappear.
    st->dying = 1;
    if (updates_prune_inner()) recs_incomplete = 1;
    e = hget(h);
    if (!e) return;
    st = state_get(h, 0);
  }
  struct shim_rec *r = e->rec;
  if (e->index < r->nmade) r->made[e->index].live = 0;
  hdel(h);
  uint64_t set_layout = st ? st->layout : 0;
  if (st) state_drop(h, st);
  VkObjectType type = shim_cmd_objtype[r->cmd];
  if (type == VK_OBJECT_TYPE_DESCRIPTOR_SET) {
    layout_unneeded(set_layout);
  }
  for (size_t i = 0; i < r->nmade; i++)
    if (r->made[i].live && r->made[i].handle) return;
  if (r->cmd == SHIM_vkEnumeratePhysicalDevices) return;
  children_died(r);
  rec_unlink(r);
  rec_free(r);
}

static void handle_died(uint64_t h) { handle_died_inner(h, 1); }

static int pool_has_copied_from(uint64_t pool) {
  struct obj_state *ps = state_get(pool, 0);
  for (uint64_t m = ps ? ps->members : 0; m;) {
    struct obj_state *ms = state_get(m, 0);
    if (!ms) break;
    if (ms->copied_from) return 1;
    m = ms->pool_next;
  }
  return 0;
}

static void pool_mark_dying(uint64_t pool) {
  struct obj_state *ps = state_get(pool, 0);
  for (uint64_t m = ps ? ps->members : 0; m;) {
    struct obj_state *ms = state_get(m, 0);
    if (!ms) break;
    ms->dying = 1;
    m = ms->pool_next;
  }
}

static void pool_died_inner(uint64_t pool, int may_prune) {
  // command buffers and descriptor sets of a pool die with it or with its reset
  if (may_prune && pool_has_copied_from(pool)) {
    pool_mark_dying(pool);
    if (updates_prune_inner()) recs_incomplete = 1;
  }
  for (;;) {
    struct obj_state *ps = state_get(pool, 0);
    uint64_t h = ps ? ps->members : 0;
    if (!h) break;
    handle_died_inner(h, 0);
    pool_leave(h);
    ps = state_get(pool, 0);
    if (ps && ps->members == h) ps->members = 0;
  }
}

static void pool_died(uint64_t pool) { pool_died_inner(pool, 1); }

void shim_destroyed(uint64_t owner, const uint64_t *handles, size_t hsize, size_t n) {
  (void)owner;
  (void)hsize;
  pthread_mutex_lock(&recs_lock);
  int need_prune = 0;
  for (size_t i = 0; handles && i < n; i++) {
    uint64_t h = handles[i];
    if (!h) continue;
    struct hent *e = hget(h);
    if (!e) continue;
    VkObjectType t = shim_cmd_objtype[e->rec->cmd];
    struct obj_state *st = state_get(h, 0);
    if ((st && st->copied_from) || (t == VK_OBJECT_TYPE_DESCRIPTOR_POOL && pool_has_copied_from(h))) {
      need_prune = 1;
      break;
    }
  }
  if (need_prune) {
    for (size_t i = 0; handles && i < n; i++) {
      uint64_t h = handles[i];
      if (!h) continue;
      struct hent *e = hget(h);
      if (!e) continue;
      VkObjectType t = shim_cmd_objtype[e->rec->cmd];
      if (t == VK_OBJECT_TYPE_DESCRIPTOR_POOL) pool_mark_dying(h);
      struct obj_state *st = state_get(h, 0);
      if (st) st->dying = 1;
    }
    if (updates_prune_inner()) recs_incomplete = 1;
  }
  for (size_t i = 0; handles && i < n; i++) {
    uint64_t h = handles[i];
    if (!h) continue;
    struct hent *e = hget(h);
    VkObjectType t = e ? shim_cmd_objtype[e->rec->cmd] : VK_OBJECT_TYPE_UNKNOWN;
    if (t == VK_OBJECT_TYPE_COMMAND_POOL || t == VK_OBJECT_TYPE_DESCRIPTOR_POOL) pool_died_inner(h, 0);
    handle_died_inner(h, 0);
  }
  pthread_mutex_unlock(&recs_lock);
}

// A handle may have been destroyed and handed out again to an object created later: a call recorded
// before that object existed was about the old one.
static int made_before(uint64_t h, const struct shim_rec *r) {
  if (!h) return 1;
  struct hent *e = hget(h);
  return e && e->rec->seq < r->seq;
}

// Binds stay in the records after their objects die; they are let go in batches, like descriptor updates.
static size_t binds_count, binds_prune_at = 4096;

static int bind_lives(struct shim_rec *r) {
  switch (r->cmd) {
    case SHIM_vkBindBufferMemory: {
      struct rec_vkBindBufferMemory *b = (struct rec_vkBindBufferMemory *)r;
      return made_before((uint64_t)(uintptr_t)b->buffer, r) && made_before((uint64_t)(uintptr_t)b->memory, r);
    }
    case SHIM_vkBindImageMemory: {
      struct rec_vkBindImageMemory *b = (struct rec_vkBindImageMemory *)r;
      return made_before((uint64_t)(uintptr_t)b->image, r) && made_before((uint64_t)(uintptr_t)b->memory, r);
    }
    case SHIM_vkBindBufferMemory2: {
      struct rec_vkBindBufferMemory2 *b = (struct rec_vkBindBufferMemory2 *)r;
      for (uint32_t i = 0; i < b->bindInfoCount; i++)
        if (made_before((uint64_t)(uintptr_t)b->pBindInfos[i].buffer, r) && made_before((uint64_t)(uintptr_t)b->pBindInfos[i].memory, r))
          return 1;
      return 0;
    }
    case SHIM_vkBindImageMemory2: {
      struct rec_vkBindImageMemory2 *b = (struct rec_vkBindImageMemory2 *)r;
      for (uint32_t i = 0; i < b->bindInfoCount; i++)
        if (made_before((uint64_t)(uintptr_t)b->pBindInfos[i].image, r) && made_before((uint64_t)(uintptr_t)b->pBindInfos[i].memory, r))
          return 1;
      return 0;
    }
    default:
      return -1;
  }
}

static void binds_prune(void) {
  binds_count = 0;
  for (struct shim_rec *r = recs_head, *n; r; r = n) {
    n = r->next;
    int lives = bind_lives(r);
    if (lives < 0) continue;
    if (lives) {
      binds_count++;
    } else {
      rec_unlink(r);
      rec_free(r);
    }
  }
  binds_prune_at = binds_count * 2 + 4096;
}

static void pending_signal(VkSemaphore semaphore, uint64_t value) {
  if (!semaphore || !value) return;
  struct obj_state *st = state_get((uintptr_t)semaphore, 1);
  if (value > st->pending_max) st->pending_max = value;
}

void shim_submitted(uint32_t count, const VkSubmitInfo *submits, VkFence fence) {
  pthread_mutex_lock(&recs_lock);
  if (fence) state_get((uintptr_t)fence, 1)->in_flight = 1;
  for (uint32_t i = 0; submits && i < count; i++) {
    const VkSubmitInfo *s = &submits[i];
    for (uint32_t j = 0; s->pCommandBuffers && j < s->commandBufferCount; j++) {
      uint64_t h = (uintptr_t)s->pCommandBuffers[j];
      transient_done(h, state_get(h, 0));
    }
    const VkTimelineSemaphoreSubmitInfo *t = chain_find(s->pNext, VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO);
    if (!t || !t->pSignalSemaphoreValues || !s->pSignalSemaphores) continue;
    for (uint32_t j = 0; j < t->signalSemaphoreValueCount && j < s->signalSemaphoreCount; j++)
      pending_signal(s->pSignalSemaphores[j], t->pSignalSemaphoreValues[j]);
  }
  pthread_mutex_unlock(&recs_lock);
}

void shim_submitted2(uint32_t count, const VkSubmitInfo2 *submits, VkFence fence) {
  pthread_mutex_lock(&recs_lock);
  if (fence) state_get((uintptr_t)fence, 1)->in_flight = 1;
  for (uint32_t i = 0; submits && i < count; i++) {
    const VkSubmitInfo2 *s = &submits[i];
    for (uint32_t j = 0; s->pCommandBufferInfos && j < s->commandBufferInfoCount; j++) {
      uint64_t h = (uintptr_t)s->pCommandBufferInfos[j].commandBuffer;
      transient_done(h, state_get(h, 0));
    }
    for (uint32_t j = 0; s->pSignalSemaphoreInfos && j < s->signalSemaphoreInfoCount; j++) {
      const VkSemaphoreSubmitInfo *si = &s->pSignalSemaphoreInfos[j];
      pending_signal(si->semaphore, si->value);
    }
  }
  pthread_mutex_unlock(&recs_lock);
}

void shim_fences_reset(uint32_t count, const VkFence *fences) {
  pthread_mutex_lock(&recs_lock);
  for (uint32_t i = 0; fences && i < count; i++) {
    struct obj_state *st = state_get((uintptr_t)fences[i], 0);
    if (st) st->in_flight = 0;
  }
  pthread_mutex_unlock(&recs_lock);
}

void shim_mapped(VkDeviceMemory memory, void *data, VkDeviceSize offset, VkDeviceSize size) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uintptr_t)memory, 1);
  st->mapped = data;
  st->map_offset = offset;
  st->map_size = size;
  pthread_mutex_unlock(&recs_lock);
}

void shim_unmapped(VkDeviceMemory memory) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uintptr_t)memory, 0);
  if (st) st->mapped = NULL;
  pthread_mutex_unlock(&recs_lock);
}

void shim_exported(VkDeviceMemory memory, const int *fd) {
  struct stat sb;
  if (!fd || *fd < 0 || fstat(*fd, &sb) != 0) return;
  uint64_t identity = dmabuf_identity((uint64_t)sb.st_ino);
  pthread_mutex_lock(&recs_lock);
  state_get((uintptr_t)memory, 1)->export_ino = identity;
  pthread_mutex_unlock(&recs_lock);
}

// Records of calls that change an object without making one.
void shim_recorded(struct shim_rec *r, VkResult res) {
  if (res < 0 || !r || r->dc.failed) {
    if (res >= 0) {
      shim_log("%s: no memory to record it; snapshots are off", r ? shim_cmd_names[r->cmd] : "a call");
      recs_incomplete = 1;
    }
    rec_free(r);
    return;
  }
  pthread_mutex_lock(&recs_lock);
  int keep = 0;
  switch (r->cmd) {
    case SHIM_vkBeginCommandBuffer: {
      struct obj_state *st = state_get(r->owner, 1);
      cb_clear(r->owner, st);
      st->begin = r;
      st->commands = dc_alloc(&r->dc, sizeof(*st->commands));
      if (st->commands) *st->commands = (struct shim_commands){.arena = &r->dc};
      else recs_incomplete = 1;
      keep = 1;
      break;
    }
    case SHIM_vkBindBufferMemory:
    case SHIM_vkBindImageMemory:
    case SHIM_vkBindBufferMemory2:
    case SHIM_vkBindImageMemory2:
      rec_link(r);  // replayed in order, after the object and the memory exist
      keep = 1;
      if (++binds_count >= binds_prune_at) binds_prune();
      break;
    case SHIM_vkUpdateDescriptorSets: {
      struct rec_vkUpdateDescriptorSets *u = (struct rec_vkUpdateDescriptorSets *)r;
      for (uint32_t i = 0; i < u->descriptorCopyCount; i++) {
        uint64_t src = (uint64_t)(uintptr_t)u->pDescriptorCopies[i].srcSet;
        if (src && u->pDescriptorCopies[i].descriptorCount > 0)
          state_get(src, 1)->copied_from = 1;
      }
      r->seq = ++recs_seq;
      r->cb_next = NULL;
      if (updates_tail) updates_tail->cb_next = r;
      else updates_head = r;
      updates_tail = r;
      keep = 1;
      if (++updates_count >= updates_prune_at) updates_prune();
      break;
    }
  }
  pthread_mutex_unlock(&recs_lock);
  if (!keep) rec_free(r);
}

/* ------------------------------------------------------ real driver */

static void *real_lib;
static PFN_vkGetInstanceProcAddr real_gipa;
static PFN_vkVoidFunction (*real_gpdpa)(VkInstance, const char *);
static VkInstance down_instance;

static PFN_vkVoidFunction get_down(const char *name) { return real_gipa(down_instance, name); }

static int load_driver(void) {
  static pthread_once_t gate_once = PTHREAD_ONCE_INIT;
  pthread_once(&gate_once, gate_register);
  if (real_lib) return 0;
  const char *path = getenv("DD_VKSHIM_DRIVER");
  if (!path) {
    shim_log("DD_VKSHIM_DRIVER is not set");
    return -1;
  }
  real_lib = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (!real_lib) {
    shim_log("load %s: %s", path, dlerror());
    return -1;
  }
  PFN_vkNegotiateLoaderICDInterfaceVersion neg = (PFN_vkNegotiateLoaderICDInterfaceVersion)dlsym(real_lib, "vk_icdNegotiateLoaderICDInterfaceVersion");
  uint32_t v = 5;
  if (neg) neg(&v);
  real_gipa = (PFN_vkGetInstanceProcAddr)dlsym(real_lib, "vk_icdGetInstanceProcAddr");
  real_gpdpa = (PFN_vkVoidFunction(*)(VkInstance, const char *))dlsym(real_lib, "vk_icdGetPhysicalDeviceProcAddr");
  if (!real_gipa) return -1;
  arena_init();
  shim_fill_down(get_down);
  return 0;
}

/* ------------------------------------------------------ control */

// ddsnap writes request 1 (checkpoint) before it stops the process, and request 2 (restore) into the
// restored process before it lets it run; request 3 rebuilds in a process that was never stopped (a failed
// save), with no broker. state answers: 2 checkpointed, 3 restored, negative on failure.

static int checkpoint(void);
static int restore(int alone);

// Whether the last checkpoint let the driver go: a rebuild has nothing to do otherwise.
static int released;
// A rebuild failed: the driver holds part of the state and the program's calls stay held for good.
static int rebuild_failed;

static void *control_thread(void *arg) {
  (void)arg;
  pthread_setname_np(pthread_self(), "vkshim-control");
  for (;;) {
    struct timespec t = {0, 20000000};
    nanosleep(&t, NULL);
    int req = __atomic_load_n(&ddsnap_vk_control.request, __ATOMIC_ACQUIRE);
    if (req == 1) {
      ddsnap_vk_control.request = 0;
      if (rebuild_failed) {
        shim_log("control: checkpoint requested after a failed rebuild");
        __atomic_store_n(&ddsnap_vk_control.state, -1, __ATOMIC_RELEASE);
        continue;
      }
      int r = checkpoint();
      // -3: refused before the driver was let go, nothing changed; -1: failed after
      __atomic_store_n(&ddsnap_vk_control.state, r == 0 ? 2 : released ? -1 : -3, __ATOMIC_RELEASE);
    } else if (req == 2 || req == 3) {
      ddsnap_vk_control.request = 0;
      if (rebuild_failed) {
        shim_log("control: restore requested after a failed rebuild");
        __atomic_store_n(&ddsnap_vk_control.state, -2, __ATOMIC_RELEASE);
        continue;
      }
      if (!released) {
        shim_log("control: restore requested, but the driver was never let go");
        __atomic_store_n(&ddsnap_vk_control.state, 3, __ATOMIC_RELEASE);
        continue;
      }
      shim_log("control: restore requested%s", req == 3 ? " (on its own, without a broker)" : "");
      int r = restore(req == 3);
      released = 0;
      rebuild_failed = r != 0;
      if (r == 0 && req == 3) stage_release();
      ddsnap_vk_control.generation++;
      __atomic_store_n(&ddsnap_vk_control.state, r == 0 ? 3 : -2, __ATOMIC_RELEASE);
      // After a failed rebuild the program's calls stay held: they would reach objects the driver does not have.
      if (r == 0) gate_open();
      else shim_log("control: the rebuild failed; Vulkan calls stay held");
    }
  }
  return NULL;
}

static pthread_once_t control_once = PTHREAD_ONCE_INIT;
static void control_start(void) {
  // The loader unloads the driver with its last instance; the control thread and the recorded state outlive it.
  Dl_info self;
  if (dladdr((void *)control_start, &self) && self.dli_fname) dlopen(self.dli_fname, RTLD_NOW | RTLD_NODELETE | RTLD_NOLOAD);
  pthread_t t;
  pthread_attr_t a;
  pthread_attr_init(&a);
  pthread_attr_setdetachstate(&a, PTHREAD_CREATE_DETACHED);
  pthread_create(&t, &a, control_thread, NULL);
}

/* ------------------------------------------------- manual entry points */

VKAPI_ATTR VkResult VKAPI_CALL shim_vkCreateInstance(const VkInstanceCreateInfo *ci, const VkAllocationCallbacks *a,
                                                     VkInstance *out) {
  if (load_driver() != 0) return VK_ERROR_INITIALIZATION_FAILED;
  VkResult r = gen_vkCreateInstance(ci, a, out);
  if (r == VK_SUCCESS) {
    // each instance adds the entry points of the extensions it enables (Wine's debug utils)
    VkInstance first = down_instance;
    down_instance = *out;
    shim_fill_down(get_down);
    if (first) down_instance = first;
    pthread_once(&control_once, control_start);
  }
  return r;
}

VKAPI_ATTR void VKAPI_CALL shim_vkDestroyInstance(VkInstance instance, const VkAllocationCallbacks *a) {
  // its physical devices' enumerations go with it (handle_died keeps them while the instance lives)
  pthread_mutex_lock(&recs_lock);
  for (struct shim_rec *r = recs_head, *next; r; r = next) {
    next = r->next;
    if (r->cmd != SHIM_vkEnumeratePhysicalDevices || r->owner != (uint64_t)(uintptr_t)instance) continue;
    for (size_t i = 0; i < r->nmade; i++)
      if (r->made[i].handle && hget(r->made[i].handle)) hdel(r->made[i].handle);
    rec_unlink(r);
    rec_free(r);
  }
  pthread_mutex_unlock(&recs_lock);
  gen_vkDestroyInstance(instance, a);
  if (instance == down_instance) down_instance = NULL;
}

static const void *address_chain(struct dc *a, VkPhysicalDevice pd, const void *chain) {
  const VkPhysicalDeviceVulkan12Features *all = chain_find(chain, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES);
  const VkPhysicalDeviceBufferDeviceAddressFeatures *one =
      chain_find(chain, VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES);
  if (!(all && all->bufferDeviceAddress) && !(one && one->bufferDeviceAddress)) return NULL;
  if (!down.vkGetPhysicalDeviceFeatures2) return NULL;
  VkPhysicalDeviceBufferDeviceAddressFeatures has = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES};
  VkPhysicalDeviceFeatures2 query = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2, &has};
  down.vkGetPhysicalDeviceFeatures2(pd, &query);
  if (!has.bufferDeviceAddressCaptureReplay) return NULL;
  const void *copy = chain_copy(a, chain);
  if (!copy) return NULL;
  if (all) ((VkPhysicalDeviceVulkan12Features *)chain_find(copy, all->sType))->bufferDeviceAddressCaptureReplay = VK_TRUE;
  else ((VkPhysicalDeviceBufferDeviceAddressFeatures *)chain_find(copy, one->sType))->bufferDeviceAddressCaptureReplay = VK_TRUE;
  return copy;
}

static void address_device(VkPhysicalDevice pd, VkDevice device, int places_mappings) {
  if (!down.vkGetDeviceMemoryOpaqueCaptureAddress) return;
  VkPhysicalDeviceMemoryProperties props;
  down.vkGetPhysicalDeviceMemoryProperties(pd, &props);
  uint32_t types = 0;
  for (uint32_t i = 0; i < props.memoryTypeCount; i++) {
    VkMemoryPropertyFlags has = props.memoryTypes[i].propertyFlags;
    if (has & (VK_MEMORY_PROPERTY_LAZILY_ALLOCATED_BIT | VK_MEMORY_PROPERTY_PROTECTED_BIT)) continue;
    if (places_mappings && (has & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT)) continue;
    types |= 1u << i;
  }
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uint64_t)(uintptr_t)device, 1);
  st->replays_addresses = 1;
  st->address_types = types;
  pthread_mutex_unlock(&recs_lock);
  shim_log("device %p keeps its memory's addresses (memory types %x)", (void *)device, types);
}

static int address_wanted(VkDevice device, const VkMemoryAllocateInfo *info) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uint64_t)(uintptr_t)device, 0);
  int wanted = st && st->replays_addresses && info->memoryTypeIndex < 32 && (st->address_types >> info->memoryTypeIndex & 1);
  pthread_mutex_unlock(&recs_lock);
  if (!wanted || !info->allocationSize) return 0;
  for (const VkBaseInStructure *s = info->pNext; s; s = s->pNext)
    if (s->sType != VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO && s->sType != VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO &&
        s->sType != VK_STRUCTURE_TYPE_MEMORY_PRIORITY_ALLOCATE_INFO_EXT)
      return 0;
  return 1;
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkAllocateMemory(VkDevice device, const VkMemoryAllocateInfo *info,
                                                     const VkAllocationCallbacks *a, VkDeviceMemory *out) {
  if (!address_wanted(device, info)) return gen_vkAllocateMemory(device, info, a, out);
  struct dc chain = {0};
  VkMemoryAllocateInfo copy = *info;
  VkMemoryAllocateFlagsInfo flags = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_FLAGS_INFO};
  VkMemoryAllocateFlagsInfo *into = &flags;
  if (chain_find(info->pNext, flags.sType)) {
    copy.pNext = chain_copy(&chain, info->pNext);
    into = chain_find(copy.pNext, flags.sType);
  } else {
    flags.pNext = info->pNext;
    copy.pNext = &flags;
  }
  VkResult r = VK_ERROR_UNKNOWN;
  if (into) {
    into->flags |= VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT | VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_CAPTURE_REPLAY_BIT;
    VkMemoryOpaqueCaptureAddressAllocateInfo at = {VK_STRUCTURE_TYPE_MEMORY_OPAQUE_CAPTURE_ADDRESS_ALLOCATE_INFO, copy.pNext, 0};
    copy.pNext = &at;
    r = gen_vkAllocateMemory(device, &copy, a, out);
  }
  dc_free(&chain);
  return r == VK_SUCCESS ? r : gen_vkAllocateMemory(device, info, a, out);
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkCreateDevice(VkPhysicalDevice pd, const VkDeviceCreateInfo *ci,
                                                   const VkAllocationCallbacks *a, VkDevice *out) {
  // Placed mapping puts mapped memory back at its old address after a restore.
  VkDeviceCreateInfo copy = *ci;
  const char *exts[256];
  uint32_t n = 0;
  int have_placed = 0, have_map2 = 0;
  for (uint32_t i = 0; i < ci->enabledExtensionCount && n < 250; i++) {
    exts[n++] = ci->ppEnabledExtensionNames[i];
    if (!strcmp(exts[n - 1], "VK_EXT_map_memory_placed")) have_placed = 1;
    if (!strcmp(exts[n - 1], "VK_KHR_map_memory2")) have_map2 = 1;
  }
  if (!have_map2) exts[n++] = "VK_KHR_map_memory2";
  if (!have_placed) exts[n++] = "VK_EXT_map_memory_placed";
  copy.enabledExtensionCount = n;
  copy.ppEnabledExtensionNames = exts;
  VkPhysicalDeviceMapMemoryPlacedFeaturesEXT placed = {VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAP_MEMORY_PLACED_FEATURES_EXT,
                                                        (void *)ci->pNext, VK_TRUE, VK_FALSE, VK_FALSE};
  struct dc chain = {0};
  const void *addressed = address_chain(&chain, pd, ci->pNext);
  if (addressed) copy.pNext = placed.pNext = (void *)addressed;
  if (!have_placed) copy.pNext = &placed;
  VkResult r = gen_vkCreateDevice(pd, &copy, a, out);
  if (r != VK_SUCCESS && addressed) {
    shim_log("device without address replay (%d)", r);
    addressed = NULL;
    copy.pNext = placed.pNext = (void *)ci->pNext;
    if (!have_placed) copy.pNext = &placed;
    r = gen_vkCreateDevice(pd, &copy, a, out);
  }
  dc_free(&chain);
  if (r == VK_SUCCESS && addressed) address_device(pd, *out, have_placed);
  if (r != VK_SUCCESS && !have_placed) {
    shim_log("device without placed mapping (%d); restores will not keep mapped addresses", r);
    r = gen_vkCreateDevice(pd, ci, a, out);
  }
  return r;
}

VKAPI_ATTR void VKAPI_CALL shim_vkDestroyDevice(VkDevice device, const VkAllocationCallbacks *a) {
  // What the device still owns goes with it: its queues, and whatever the application did not destroy.
  // A later device can get the same address, and must not inherit them.
  pthread_mutex_lock(&recs_lock);
  size_t n = 0, cap = 64;
  uint64_t *owned = malloc(cap * sizeof(*owned));
  int listed = owned != NULL;
  for (size_t i = 0; listed && i < hcap; i++) {
    if (!htab[i].handle || !htab[i].rec || htab[i].rec->owner != (uint64_t)(uintptr_t)device) continue;
    if (n == cap) {
      uint64_t *grown = realloc(owned, cap * 2 * sizeof(*owned));
      if (!grown) {
        listed = 0;
        break;
      }
      owned = grown;
      cap *= 2;
    }
    owned[n++] = htab[i].handle;
  }
  // Records of the device that stay (no memory to list them all) would be taken for a later device's.
  if (!listed) recs_incomplete = 1;
  for (size_t i = 0; i < n; i++) handle_died(owned[i]);
  // and the calls made on it that made nothing still kept (queue lookups): not replayed for a device that
  // is gone, whose address a later device may have
  for (struct shim_rec *r = recs_head, *next; r; r = next) {
    next = r->next;
    if (r->owner == (uint64_t)(uintptr_t)device && (r->cmd == SHIM_vkGetDeviceQueue || r->cmd == SHIM_vkGetDeviceQueue2)) {
      rec_unlink(r);
      rec_free(r);
    }
  }
  pthread_mutex_unlock(&recs_lock);
  free(owned);
  gen_vkDestroyDevice(device, a);
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkCreateDescriptorPool(VkDevice device, const VkDescriptorPoolCreateInfo *ci,
                                                           const VkAllocationCallbacks *a, VkDescriptorPool *out) {
  // Sets of a pool with this bit are each their own allocation, which a restore can put back in place.
  VkDescriptorPoolCreateInfo copy = *ci;
  copy.flags |= VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT;
  return gen_vkCreateDescriptorPool(device, &copy, a, out);
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkEnumerateInstanceExtensionProperties(const char *layer, uint32_t *count,
                                                                           VkExtensionProperties *props) {
  if (load_driver() != 0) return VK_ERROR_INITIALIZATION_FAILED;
  return ((PFN_vkEnumerateInstanceExtensionProperties)real_gipa(NULL, "vkEnumerateInstanceExtensionProperties"))(layer, count, props);
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkEnumerateInstanceLayerProperties(uint32_t *count, VkLayerProperties *props) {
  (void)props;
  *count = 0;
  return VK_SUCCESS;
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkEnumerateInstanceVersion(uint32_t *v) {
  if (load_driver() != 0) return VK_ERROR_INITIALIZATION_FAILED;
  PFN_vkEnumerateInstanceVersion f = (PFN_vkEnumerateInstanceVersion)real_gipa(NULL, "vkEnumerateInstanceVersion");
  if (!f) {
    *v = VK_API_VERSION_1_0;
    return VK_SUCCESS;
  }
  return f(v);
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL shim_vkGetDeviceProcAddr(VkDevice device, const char *name) {
  PFN_vkGetDeviceProcAddr real = (PFN_vkGetDeviceProcAddr)real_gipa(down_instance, "vkGetDeviceProcAddr");
  if (!real || !real(device, name)) return NULL;
  PFN_vkVoidFunction f = shim_lookup(name);
  return f ? f : real(device, name);
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL shim_vkGetInstanceProcAddr(VkInstance instance, const char *name) {
  if (load_driver() != 0) return NULL;
  if (!real_gipa(instance, name)) return NULL;
  PFN_vkVoidFunction f = shim_lookup(name);
  return f ? f : real_gipa(instance, name);
}

__attribute__((visibility("default"))) VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t *v) {
  if (*v > 5) *v = 5;
  return VK_SUCCESS;
}

__attribute__((visibility("default"))) VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(VkInstance instance,
                                                                                                         const char *name) {
  return shim_vkGetInstanceProcAddr(instance, name);
}

__attribute__((visibility("default"))) VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetPhysicalDeviceProcAddr(VkInstance instance,
                                                                                                               const char *name) {
  if (load_driver() != 0 || !real_gpdpa || !real_gpdpa(instance, name)) return NULL;
  PFN_vkVoidFunction f = shim_lookup(name);
  return f ? f : real_gpdpa(instance, name);
}

/* ------------------------------------------------------ checkpoint */

struct helper {
  VkDevice device;
  VkQueue queue;
  VkCommandPool pool;
  VkPhysicalDevice pd;
  VkPhysicalDeviceMemoryProperties props;
  int busy;  // a copy that did not finish may still use the pool
};

static VkPhysicalDevice device_physical(uint64_t device) {
  struct hent *e = hget(device);
  return e ? (VkPhysicalDevice)(uintptr_t)e->rec->owner : VK_NULL_HANDLE;
}

// A queue family the device was made with (only those have queues), one that can copy where there is one.
static uint32_t device_queue_family(uint64_t device) {
  struct hent *e = hget(device);
  if (!e || e->rec->cmd != SHIM_vkCreateDevice) return 0;
  const VkDeviceCreateInfo *ci = ((struct rec_vkCreateDevice *)e->rec)->pCreateInfo;
  if (!ci || !ci->queueCreateInfoCount || !ci->pQueueCreateInfos) return 0;
  VkQueueFamilyProperties props[32];
  uint32_t n = 0;
  if (down.vkGetPhysicalDeviceQueueFamilyProperties) {
    n = 32;
    down.vkGetPhysicalDeviceQueueFamilyProperties((VkPhysicalDevice)(uintptr_t)e->rec->owner, &n, props);
  }
  for (uint32_t i = 0; i < ci->queueCreateInfoCount; i++) {
    uint32_t f = ci->pQueueCreateInfos[i].queueFamilyIndex;
    if (f < n && (props[f].queueFlags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT))) return f;
  }
  return ci->pQueueCreateInfos[0].queueFamilyIndex;
}

static int helper_open(struct helper *h, uint64_t device) {
  memset(h, 0, sizeof(*h));
  h->device = (VkDevice)(uintptr_t)device;
  h->pd = device_physical(device);
  down.vkGetPhysicalDeviceMemoryProperties(h->pd, &h->props);
  uint32_t family = device_queue_family(device);
  down.vkGetDeviceQueue(h->device, family, 0, &h->queue);
  if (!h->queue) return -1;
  VkCommandPoolCreateInfo ci = {VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, NULL, VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, family};
  return down.vkCreateCommandPool(h->device, &ci, NULL, &h->pool) == VK_SUCCESS ? 0 : -1;
}

static void helper_close(struct helper *h) {
  if (h->pool && !h->busy) down.vkDestroyCommandPool(h->device, h->pool, NULL);
}

static uint32_t host_type(struct helper *h) {
  for (uint32_t i = 0; i < h->props.memoryTypeCount; i++)
    if ((h->props.memoryTypes[i].propertyFlags & (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) ==
        (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT))
      return i;
  return 0;
}

static int device_queues(uint64_t device, VkQueue *out, int max);

// Waits at most [ns] for a queue's work to finish, through the driver directly (the checkpoint's own).
static VkResult queue_idle_for(VkDevice device, VkQueue queue, uint64_t ns) {
  VkFenceCreateInfo fi = {VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, NULL, 0};
  VkFence f = VK_NULL_HANDLE;
  if (down.vkCreateFence(device, &fi, NULL, &f) != VK_SUCCESS) return VK_ERROR_INITIALIZATION_FAILED;
  VkResult r = down.vkQueueSubmit(queue, 0, NULL, f);
  if (r == VK_SUCCESS) r = down.vkWaitForFences(device, 1, &f, VK_TRUE, ns);
  // a fence still pending stays: the driver's queue still holds it
  if (r != VK_TIMEOUT) down.vkDestroyFence(device, f, NULL);
  return r;
}

// Copies between a device memory object and host memory through a buffer bound over the whole object.
static int memory_copy(struct helper *h, VkDeviceMemory mem, uint64_t size, void *host, int to_device) {
  VkBufferCreateInfo bi = {VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO, NULL, 0, size,
                           VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, VK_SHARING_MODE_EXCLUSIVE, 0, NULL};
  VkBuffer over = VK_NULL_HANDLE, stage = VK_NULL_HANDLE;
  VkDeviceMemory stage_mem = VK_NULL_HANDLE;
  VkCommandBuffer cb = VK_NULL_HANDLE;
  VkMemoryRequirements req;
  void *map = NULL;
  int ok = -1;
  if (down.vkCreateBuffer(h->device, &bi, NULL, &over) != VK_SUCCESS) return -1;
  if (down.vkBindBufferMemory(h->device, over, mem, 0) != VK_SUCCESS) goto out;
  if (down.vkCreateBuffer(h->device, &bi, NULL, &stage) != VK_SUCCESS) goto out;
  down.vkGetBufferMemoryRequirements(h->device, stage, &req);
  VkMemoryAllocateInfo ai = {VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, NULL, req.size, host_type(h)};
  if (down.vkAllocateMemory(h->device, &ai, NULL, &stage_mem) != VK_SUCCESS) goto out;
  if (down.vkBindBufferMemory(h->device, stage, stage_mem, 0) != VK_SUCCESS) goto out;
  if (down.vkMapMemory(h->device, stage_mem, 0, VK_WHOLE_SIZE, 0, &map) != VK_SUCCESS || !map) goto out;
  if (to_device) memcpy(map, host, size);
  VkCommandBufferAllocateInfo cai = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, NULL, h->pool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
  if (down.vkAllocateCommandBuffers(h->device, &cai, &cb) != VK_SUCCESS || !cb) {
    cb = VK_NULL_HANDLE;
    goto out;
  }
  *(void **)cb = *(void **)h->device;  // the loader's dispatch pointer, as the loader would set it
  VkCommandBufferBeginInfo begin = {VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, NULL, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, NULL};
  if (down.vkBeginCommandBuffer(cb, &begin) != VK_SUCCESS) goto out;
  VkBufferCopy region = {0, 0, size};
  down.vkCmdCopyBuffer(cb, to_device ? stage : over, to_device ? over : stage, 1, &region);
  if (down.vkEndCommandBuffer(cb) != VK_SUCCESS) goto out;
  VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO, NULL, 0, NULL, NULL, 1, &cb, 0, NULL};
  if (down.vkQueueSubmit(h->queue, 1, &si, VK_NULL_HANDLE) != VK_SUCCESS) goto out;
  // behind other work, which may wait on another process
  if (queue_idle_for(h->device, h->queue, 10000000000ULL) != VK_SUCCESS) {
    // The copy may still run: what it uses stays until its device goes.
    h->busy = 1;
    return -1;
  }
  if (!to_device) memcpy(host, map, size);
  ok = 0;
out:
  if (cb) down.vkFreeCommandBuffers(h->device, h->pool, 1, &cb);
  if (map) down.vkUnmapMemory(h->device, stage_mem);
  if (stage) down.vkDestroyBuffer(h->device, stage, NULL);
  if (stage_mem) down.vkFreeMemory(h->device, stage_mem, NULL);
  if (over) down.vkDestroyBuffer(h->device, over, NULL);
  return ok;
}

static int is_type(struct shim_rec *r, VkObjectType t) { return shim_cmd_objtype[r->cmd] == t; }

// Only timeline semaphores have a value; asking a binary one for it calls into nothing in the driver.
static int timeline_semaphore(struct shim_rec *r) {
  if (r->cmd != SHIM_vkCreateSemaphore) return 0;
  const VkSemaphoreCreateInfo *ci = ((struct rec_vkCreateSemaphore *)r)->pCreateInfo;
  for (const VkBaseInStructure *p = ci ? ci->pNext : NULL; p; p = p->pNext)
    if (p->sType == VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO)
      return ((const VkSemaphoreTypeCreateInfo *)p)->semaphoreType == VK_SEMAPHORE_TYPE_TIMELINE;
  return 0;
}

static uint64_t now_ns(void);

static int dispatchable(VkObjectType t);

static uint64_t place_size(const struct obj_state *st) {
  uint64_t page = (uint64_t)sysconf(_SC_PAGESIZE);
  return (st->alloc_size + page - 1) & ~(page - 1);
}

static void address_release(uint64_t address) {
  struct {
    unsigned long gpuaddr;
  } which = {address};
  int fd = open("/dev/kgsl-3d0", O_RDWR | O_CLOEXEC);
  if (fd < 0) return;
  if (ioctl(fd, _IOW(0x09, 0x21, which), &which) != 0)
    shim_log("memory at %llx was not released: %s", (unsigned long long)address, strerror(errno));
  close(fd);
}

static int place_clear(struct obj_state *st, int alone) {
  if (st->taken) return -1;
  void *place = (void *)(uintptr_t)st->address;
  uint64_t len = place_size(st);
  int live = alone && st->mapped;
  if (live) {
    st->moved = mmap(NULL, len, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (st->moved == MAP_FAILED) {
      st->moved = NULL;
      return -1;
    }
    memcpy(st->moved, place, st->alloc_size);
  }
  int r = munmap(place, len);
  if (live) address_release(st->address);
  return r;
}

static int checkpoint(void) {
  if (recs_incomplete) {
    shim_log("checkpoint: incomplete records; not saving");
    return -1;
  }
  uint64_t began = now_ns();
  draining_cbs = 1;
  while (!recs_incomplete && open_transient_cbs) {
    if (now_ns() - began >= 2000000000ULL) {
      shim_log("checkpoint: one-time command buffers still await submission");
      draining_cbs = 0;
      return -1;
    }
    struct timespec t = {0, 1000000};
    nanosleep(&t, NULL);
  }
  int closed = gate_close(10000);
  draining_cbs = 0;
  if (closed != 0) {
    pthread_mutex_lock(&gates_lock);
    for (struct gate *g = gates; g; g = g->next)
      if (__atomic_load_n(&g->active, __ATOMIC_SEQ_CST) > 0) {
        int cmd = __atomic_load_n(&g->cmd, __ATOMIC_RELAXED);
        shim_log("checkpoint: thread %d is still in %s", g->tid, cmd >= 0 ? shim_cmd_names[cmd] : "a call");
      }
    pthread_mutex_unlock(&gates_lock);
    gate_open();
    return -1;
  }
  if (recs_incomplete) {
    shim_log("checkpoint: some objects were made without a complete record; not saving");
    gate_open();
    return -1;
  }
  // Let the GPU finish, for a while: work waiting on another process's semaphore never would, and is
  // not in the snapshot anyway.
  uint64_t devices[16];
  int ndevices = 0;
  pthread_mutex_lock(&recs_lock);
  for (struct shim_rec *r = recs_head; r && ndevices < 16; r = r->next)
    if (is_type(r, VK_OBJECT_TYPE_DEVICE) && r->made[0].live) devices[ndevices++] = r->made[0].handle;
  pthread_mutex_unlock(&recs_lock);
  for (int d = 0; d < ndevices; d++) {
    VkQueue queues[64];
    int n = device_queues(devices[d], queues, 64);
    for (int i = 0; i < n; i++)
      if (queue_idle_for((VkDevice)(uintptr_t)devices[d], queues[i], 3000000000ULL) != VK_SUCCESS)
        shim_log("checkpoint: queue %p still busy; its pending work is left out", (void *)queues[i]);
  }
  pthread_mutex_lock(&recs_lock);
  uint64_t saved_bytes = 0, read_bytes = 0, staged_bytes = 0;
  int lost = 0;  // allocations whose contents were not saved
  stage_open();
  for (struct shim_rec *r = recs_head; r; r = r->next) {
    if (is_type(r, VK_OBJECT_TYPE_DEVICE_MEMORY) && r->made[0].live && !state_get(r->made[0].handle, 1)->host_import) {
      struct obj_state *st = state_get(r->made[0].handle, 1);
      saved_drop(st);
      st->taken = 0;
      st->in_place = st->address && st->mapped && (uint64_t)(uintptr_t)st->mapped == st->address + st->map_offset;
      if (st->in_place ||
          (st->mapped && st->map_offset == 0 && (st->map_size == VK_WHOLE_SIZE || st->map_size >= st->alloc_size))) {
        // Mapped memory stays mapped and alive: threads outside Vulkan calls may still write to it until the
        // process is stopped.
        if (saved_keep(st, (char *)st->mapped - st->map_offset) != 0) lost++;
      } else {
        // The GPU's memory is the CPU's here: a mapping reads it without queueing behind other work.
        void *p = NULL;
        int pending = 0;
        VkDevice dev = (VkDevice)(uintptr_t)r->owner;
        VkDeviceMemory mem = (VkDeviceMemory)(uintptr_t)r->made[0].handle;
        if (!st->mapped && down.vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, &p) == VK_SUCCESS && p) {
          if (saved_keep(st, p) != 0) lost++;
          st->in_place = st->address && (uint64_t)(uintptr_t)p == st->address;
          down.vkUnmapMemory(dev, mem);
          read_bytes += st->alloc_size;
        } else {
          struct helper h = {0};
          void *copy = malloc(st->alloc_size ? st->alloc_size : 1);
          int ok = copy && helper_open(&h, r->owner) == 0;
          if (ok && (memory_copy(&h, mem, st->alloc_size, copy, 0) != 0 || saved_keep(st, copy) != 0)) ok = 0;
          pending = h.busy;
          helper_close(&h);
          if (!ok) {
            shim_log("memory %llx not read back", (unsigned long long)r->made[0].handle);
            lost++;
          }
          free(copy);
          staged_bytes += st->alloc_size;
        }
        // Reading a buffer makes the driver back all of it with pages that cannot move; with every buffer
        // read and none released, a device short of such pages has its low-memory killer end the session.
        // The device goes without its objects being destroyed anyway (below). Memory a copy that did not
        // finish still reads stays until then.
        if (!st->mapped && !pending) {
          down.vkFreeMemory(dev, mem, shim_allocator());
          if (st->in_place && mmap((void *)(uintptr_t)st->address, place_size(st), PROT_NONE,
                                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE | MAP_FIXED_NOREPLACE, -1, 0) == MAP_FAILED) {
            shim_log("memory at %llx: its place was not kept: %s", (unsigned long long)st->address, strerror(errno));
            st->taken = 1;
            lost++;
          }
        }
      }
      saved_bytes += st->alloc_size;
    }
    if (is_type(r, VK_OBJECT_TYPE_FENCE) && r->made[0].live) {
      struct obj_state *st = state_get(r->made[0].handle, 1);
      st->status = st->in_flight ||
                   down.vkGetFenceStatus((VkDevice)(uintptr_t)r->owner, (VkFence)(uintptr_t)r->made[0].handle) == VK_SUCCESS;
    }
    if (is_type(r, VK_OBJECT_TYPE_EVENT) && r->made[0].live)
      state_get(r->made[0].handle, 1)->status =
          down.vkGetEventStatus((VkDevice)(uintptr_t)r->owner, (VkEvent)(uintptr_t)r->made[0].handle) == VK_EVENT_SET;
    if (is_type(r, VK_OBJECT_TYPE_SEMAPHORE) && r->made[0].live && timeline_semaphore(r) && down.vkGetSemaphoreCounterValue) {
      uint64_t v = 0;
      struct obj_state *st = state_get(r->made[0].handle, 1);
      if (down.vkGetSemaphoreCounterValue((VkDevice)(uintptr_t)r->owner, (VkSemaphore)(uintptr_t)r->made[0].handle, &v) == VK_SUCCESS)
        st->status = (int64_t)(v > st->pending_max ? v : st->pending_max);
    }
  }
  // Let the driver go. The process is stopped and saved next, and a restore builds everything anew, so
  // only what runs threads of the driver's own goes: swapchains (their present threads), then the
  // devices (their queue threads) and instances. The objects in them are left as they are; destroying
  // tens of thousands one by one takes longer than the checkpoint may.
  // Destroying a device frees it and its queues: the loader's pointers in them are kept for the restore.
  for (struct shim_rec *r = recs_head; r; r = r->next)
    if (dispatchable(shim_cmd_objtype[r->cmd]))
      for (size_t i = 0; i < r->nmade; i++)
        if (r->made[i].live && r->made[i].handle) r->made[i].loader = *(uint64_t *)(uintptr_t)r->made[i].handle;
  for (struct shim_rec *r = recs_tail; r; r = r->prev) {
    if (shim_cmd_objtype[r->cmd] != VK_OBJECT_TYPE_SWAPCHAIN_KHR) continue;
    for (size_t i = 0; i < r->nmade; i++)
      if (r->made[i].live && r->made[i].handle) shim_destroy_object(VK_OBJECT_TYPE_SWAPCHAIN_KHR, r->owner, r->made[i].handle);
  }
  for (struct shim_rec *r = recs_tail; r; r = r->prev)
    if (is_type(r, VK_OBJECT_TYPE_DEVICE) && r->made[0].live) {
      shim_log("checkpoint: destroying device %llx", (unsigned long long)r->made[0].handle);
      down.vkDestroyDevice((VkDevice)(uintptr_t)r->made[0].handle, shim_allocator());
    }
  for (struct shim_rec *r = recs_tail; r; r = r->prev)
    if (is_type(r, VK_OBJECT_TYPE_INSTANCE) && r->made[0].live) {
      shim_log("checkpoint: destroying instance %llx", (unsigned long long)r->made[0].handle);
      down.vkDestroyInstance((VkInstance)(uintptr_t)r->made[0].handle, shim_allocator());
    }
  int nrec = 0;
  for (struct shim_rec *r = recs_head; r; r = r->next) nrec++;
  shim_log("checkpoint: %d records", nrec);
  pthread_mutex_unlock(&recs_lock);
  released = 1;
  shim_log("checkpoint: driver let go, %llu MB of device memory saved (%llu MB read and released, %llu MB through the GPU) in %llu ms",
           (unsigned long long)(saved_bytes >> 20), (unsigned long long)(read_bytes >> 20), (unsigned long long)(staged_bytes >> 20),
           (unsigned long long)((now_ns() - began) / 1000000));
  // The gate stays closed: the process is about to be stopped, or, when contents are missing, the save
  // fails and a rebuild opens it.
  if (lost) shim_log("checkpoint: %d allocations not saved; the save fails", lost);
  return lost ? -1 : 0;
}

/* -------------------------------------------------- dma-buf broker */

// During a restore the snapshot coordinator brokers dma-bufs between processes: the process that exported
// memory offers the new buffer under the old buffer's inode, the processes that imported it ask for it.
struct broker_msg {
  uint32_t op;     // 1 offer, 2 ask, 3 done offering, 4 makes this buffer itself, 5 has said what it makes
  uint32_t flags;  // an ask: 1, from a process rebuilding its GPU state (the shim only asks then); 2, it
                   // offers the buffer itself when it has to make it anew; done: 1, its rebuild failed
  uint64_t ino;
};

static int broker_connect(void) {
  int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (s < 0) return -1;
  struct sockaddr_un a = {.sun_family = AF_UNIX};
  int n = snprintf(a.sun_path + 1, sizeof(a.sun_path) - 1, "ddsnap-vkbroker-%d", (int)getuid());
  if (connect(s, (struct sockaddr *)&a, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + (size_t)n)) != 0) {
    close(s);
    return -1;
  }
  struct timeval tv = {20, 0};
  setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
  return s;
}

static int broker_send(int s, uint32_t op, uint32_t flags, uint64_t ino, int fd) {
  struct broker_msg m = {op, flags, ino};
  struct iovec iov = {&m, sizeof(m)};
  char cbuf[CMSG_SPACE(sizeof(int))];
  struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1};
  if (fd >= 0) {
    mh.msg_control = cbuf;
    mh.msg_controllen = sizeof(cbuf);
    struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
    c->cmsg_level = SOL_SOCKET;
    c->cmsg_type = SCM_RIGHTS;
    c->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(c), &fd, sizeof(int));
  }
  return sendmsg(s, &mh, MSG_NOSIGNAL) == sizeof(m) ? 0 : -1;
}

static void broker_offer(uint64_t ino, int fd) {
  int s = broker_connect();
  if (s < 0) return;
  broker_send(s, 1, 0, ino, fd);
  close(s);
}

// Tells the broker this process offers nothing more: asks nobody can answer then end at once. Flag 1: its
// rebuild failed, which fails the restore.
static void broker_done(int failed) {
  int s = broker_connect();
  if (s < 0) return;
  broker_send(s, 3, failed ? 1 : 0, 0, -1);
  close(s);
}

// Whether a broker serves this restore: a thaw needs one; a rebuild after a failed save has none.
static int broker_up;

// The buffer offered under ino. -1 when the broker said there is none to import. -2 when it could not be
// reached or did not answer, or an offer arrived without its descriptor (this process is out of them): the
// exporter may still be making it.
static int broker_ask(uint64_t ino, int offers_it) {
  int s = broker_connect();
  if (s < 0) return -2;
  int fd = -2;
  if (broker_send(s, 2, offers_it ? 3 : 1, ino, -1) == 0) {
    struct broker_msg m;
    struct iovec iov = {&m, sizeof(m)};
    char cbuf[CMSG_SPACE(sizeof(int))];
    struct msghdr mh = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = cbuf, .msg_controllen = sizeof(cbuf)};
    if (recvmsg(s, &mh, MSG_CMSG_CLOEXEC) == sizeof(m)) {
      struct cmsghdr *c = CMSG_FIRSTHDR(&mh);
      int got = -1;
      if (c && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS && c->cmsg_len >= CMSG_LEN(sizeof(int)))
        memcpy(&got, CMSG_DATA(c), sizeof(int));
      if (mh.msg_flags & MSG_CTRUNC) {
        if (got >= 0) close(got);
      } else if (m.op == 0) {
        fd = -1;
        if (got >= 0) close(got);
      } else if (m.op == 1 && got >= 0) {
        fd = got;
      }
    }
  }
  close(s);
  return fd;
}

// An imported allocation is replayed with the buffer its exporter made again. Without one (a buffer the
// driver's own presentation code made, which its owner makes anew) it becomes a plain allocation.
// 1 when it imports the buffer, 0 when it is a plain allocation, -1 when the broker could not be reached.
static int reimport(struct shim_rec *r) {
  if (!r->import_ino) return 0;
  struct rec_vkAllocateMemory *m = (struct rec_vkAllocateMemory *)r;
  struct obj_state *st = r->nmade ? state_get(r->made[0].handle, 0) : NULL;
  int fd = broker_up ? -2 : -1, placed = 0;
  for (int asked = 0; fd == -2 && asked < 3; asked++) {
    if (asked) {
      shim_log("the broker did not answer for dma-buf %llu; asking again", (unsigned long long)r->import_ino);
      usleep(200000);
    }
    fd = broker_ask(r->import_ino, st && st->export_ino);
  }
  if (fd == -2) {
    shim_log("the broker never answered for dma-buf %llu", (unsigned long long)r->import_ino);
    return -1;
  }
  VkBaseOutStructure *prev = (VkBaseOutStructure *)m->pAllocateInfo;
  for (VkBaseOutStructure *s = prev->pNext; s; prev = s, s = s->pNext) {
    if (s->sType != VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR) continue;
    if (fd >= 0) {
      ((VkImportMemoryFdInfoKHR *)s)->fd = fd;
      placed = 1;
    } else {
      shim_log("no exporter offered dma-buf %llu; allocating it anew", (unsigned long long)r->import_ino);
      prev->pNext = s->pNext;
    }
    break;
  }
  // an allocation that became a plain one at an earlier restore has nothing to import into
  if (fd >= 0 && !placed) close(fd);
  // The current broker uses the saved identities. The next save must agree with any new
  // exports and imports made while this session runs, which see the replacement buffer.
  r->import_ino = placed ? import_ino_of(m->pAllocateInfo->pNext, NULL) : 0;
  if (placed && !r->import_ino) {
    close(fd);
    return -1;
  }
  if (st) st->import_ino = r->import_ino;
  return placed;
}

static int reexport(struct shim_rec *r) {
  struct obj_state *st = state_get(r->made[0].handle, 0);
  if (!st || !st->export_ino || !down.vkGetMemoryFdKHR) return 0;
  VkExternalMemoryHandleTypeFlagBits types[] = {VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT};
  for (int i = 0; i < 2; i++) {
    VkMemoryGetFdInfoKHR gi = {VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR, NULL, (VkDeviceMemory)(uintptr_t)r->made[0].handle, types[i]};
    int fd = -1;
    if (down.vkGetMemoryFdKHR((VkDevice)(uintptr_t)r->owner, &gi, &fd) == VK_SUCCESS && fd >= 0) {
      struct stat sb;
      if (fstat(fd, &sb) != 0) {
        close(fd);
        return -1;
      }
      broker_offer(st->export_ino, fd);
      st->export_ino = dmabuf_identity((uint64_t)sb.st_ino);
      close(fd);
      return 0;
    }
  }
  return 0;
}

/* ------------------------------------------------- presentation */

static int swapchain_lost(VkSwapchainKHR sc) {
  pthread_mutex_lock(&recs_lock);
  struct obj_state *st = state_get((uint64_t)(uintptr_t)sc, 0);
  int lost = st && st->lost;
  pthread_mutex_unlock(&recs_lock);
  return lost;
}

static uint64_t now_ns(void);
static uint64_t wait_slice(uint64_t timeout, uint64_t start, int *last);

// After a restore the application's idea of which images it holds is stale: it is told to recreate the
// swapchain, which it does with the old one as oldSwapchain. Waiting for an image is sliced (see waits).
// Whether a swapchain is lost is decided in the same pass through the gate as the call it decides: a restore
// between them would make the answer stale.
VKAPI_ATTR VkResult VKAPI_CALL shim_vkAcquireNextImageKHR(VkDevice device, VkSwapchainKHR sc, uint64_t timeout, VkSemaphore sem,
                                                          VkFence fence, uint32_t *index) {
  uint64_t start = now_ns();
  for (;;) {
    shim_enter_cmd(SHIM_vkAcquireNextImageKHR);
    if (swapchain_lost(sc)) {
      shim_leave();
      return VK_ERROR_OUT_OF_DATE_KHR;
    }
    int last;
    VkResult r = down.vkAcquireNextImageKHR(device, sc, wait_slice(timeout, start, &last), sem, fence, index);
    shim_leave();
    if ((r != VK_TIMEOUT && r != VK_NOT_READY) || last) return r;
  }
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkAcquireNextImage2KHR(VkDevice device, const VkAcquireNextImageInfoKHR *info, uint32_t *index) {
  uint64_t start = now_ns();
  VkAcquireNextImageInfoKHR slice = *info;
  for (;;) {
    shim_enter_cmd(SHIM_vkAcquireNextImage2KHR);
    if (swapchain_lost(info->swapchain)) {
      shim_leave();
      return VK_ERROR_OUT_OF_DATE_KHR;
    }
    int last;
    slice.timeout = wait_slice(info->timeout, start, &last);
    VkResult r = down.vkAcquireNextImage2KHR(device, &slice, index);
    shim_leave();
    if ((r != VK_TIMEOUT && r != VK_NOT_READY) || last) return r;
  }
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkQueuePresentKHR(VkQueue queue, const VkPresentInfoKHR *info) {
  shim_enter_cmd(SHIM_vkQueuePresentKHR);
  int lost = 0;
  for (uint32_t i = 0; i < info->swapchainCount; i++) lost |= swapchain_lost(info->pSwapchains[i]);
  if (!lost) {
    VkResult r = down.vkQueuePresentKHR(queue, info);
    shim_leave();
    return r;
  }
  // the semaphores the present would have waited on are consumed by an empty submit instead
  if (info->waitSemaphoreCount) {
    VkPipelineStageFlags stages[64];
    for (uint32_t i = 0; i < info->waitSemaphoreCount && i < 64; i++) stages[i] = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSubmitInfo si = {VK_STRUCTURE_TYPE_SUBMIT_INFO, NULL, info->waitSemaphoreCount < 64 ? info->waitSemaphoreCount : 64,
                       info->pWaitSemaphores, stages, 0, NULL, 0, NULL};
    down.vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE);
  }
  shim_leave();
  for (uint32_t i = 0; info->pResults && i < info->swapchainCount; i++) info->pResults[i] = VK_ERROR_OUT_OF_DATE_KHR;
  return VK_ERROR_OUT_OF_DATE_KHR;
}

/* ------------------------------------------------------- waits */


// Calls that wait wait in slices, each its own call through the gate. A thread waiting on another
// process (a fence that process's work signals, an image its compositor releases) is then outside the
// driver between slices, so a checkpoint never waits for it; its next slice waits at the gate until the
// restore, and goes on with the rebuilt objects.
#define WAIT_SLICE_NS 20000000ULL

static uint64_t now_ns(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (uint64_t)t.tv_sec * 1000000000ULL + (uint64_t)t.tv_nsec;
}

// The next slice of a wait with [timeout] that started at [start]; 0 when the time is up.
static uint64_t wait_slice(uint64_t timeout, uint64_t start, int *last) {
  uint64_t spent = now_ns() - start;
  uint64_t left = timeout == UINT64_MAX ? UINT64_MAX : (spent >= timeout ? 0 : timeout - spent);
  *last = left <= WAIT_SLICE_NS;
  return *last ? left : WAIT_SLICE_NS;
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkWaitForFences(VkDevice device, uint32_t count, const VkFence *fences, VkBool32 all,
                                                    uint64_t timeout) {
  uint64_t start = now_ns();
  for (;;) {
    int last;
    VkResult r = gen_vkWaitForFences(device, count, fences, all, wait_slice(timeout, start, &last));
    if (r != VK_TIMEOUT || last) return r;
  }
}

VKAPI_ATTR VkResult VKAPI_CALL shim_vkWaitSemaphores(VkDevice device, const VkSemaphoreWaitInfo *info, uint64_t timeout) {
  uint64_t start = now_ns();
  for (;;) {
    int last;
    VkResult r = gen_vkWaitSemaphores(device, info, wait_slice(timeout, start, &last));
    if (r != VK_TIMEOUT || last) return r;
  }
}

// Queue and device idle waits stay the driver's: a fence behind a queue's work can wait for semaphores
// a destroyed swapchain will never signal, where the driver's own idle wait only waits for submitted work.
VKAPI_ATTR VkResult VKAPI_CALL shim_vkQueueWaitIdle(VkQueue queue) { return gen_vkQueueWaitIdle(queue); }
VKAPI_ATTR VkResult VKAPI_CALL shim_vkDeviceWaitIdle(VkDevice device) { return gen_vkDeviceWaitIdle(device); }

// The queues a device handed out.
static int device_queues(uint64_t device, VkQueue *out, int max) {
  int n = 0;
  pthread_mutex_lock(&recs_lock);
  for (struct shim_rec *r = recs_head; r && n < max; r = r->next) {
    if (r->owner != device || (r->cmd != SHIM_vkGetDeviceQueue && r->cmd != SHIM_vkGetDeviceQueue2) || !r->out) continue;
    VkQueue q = (VkQueue)(uintptr_t)((const uint64_t *)r->out)[0];
    int seen = !q;
    for (int i = 0; i < n && !seen; i++) seen = out[i] == q;
    if (!seen) out[n++] = q;
  }
  pthread_mutex_unlock(&recs_lock);
  return n;
}

/* ------------------------------------------------------- restore */

static int dispatchable(VkObjectType t) {
  return t == VK_OBJECT_TYPE_INSTANCE || t == VK_OBJECT_TYPE_PHYSICAL_DEVICE || t == VK_OBJECT_TYPE_DEVICE ||
         t == VK_OBJECT_TYPE_QUEUE || t == VK_OBJECT_TYPE_COMMAND_BUFFER;
}

static int live_handle(uint64_t h) { return h == 0 || hget(h) != NULL; }

static void describe_surface(uint64_t surface) {
  struct hent *e = hget(surface);
  if (!e) {
    shim_log("  surface %llx has no record", (unsigned long long)surface);
    return;
  }
  shim_log("  surface %llx made by %s", (unsigned long long)surface, shim_cmd_names[e->rec->cmd]);
  if (e->rec->cmd != SHIM_vkCreateWaylandSurfaceKHR) return;
  const VkWaylandSurfaceCreateInfoKHR *ci = ((struct rec_vkCreateWaylandSurfaceKHR *)e->rec)->pCreateInfo;
  void *wl = dlopen("libwayland-client.so.0", RTLD_NOW | RTLD_NOLOAD);
  if (!wl) wl = RTLD_DEFAULT;
  int (*get_error)(void *) = (int (*)(void *))dlsym(wl, "wl_display_get_error");
  int (*get_fd)(void *) = (int (*)(void *))dlsym(wl, "wl_display_get_fd");
  uint32_t (*proto)(void *, const void **, uint32_t *) =
      (uint32_t(*)(void *, const void **, uint32_t *))dlsym(wl, "wl_display_get_protocol_error");
  const void *iface = NULL;
  uint32_t id = 0, code = proto && ci->display ? proto(ci->display, &iface, &id) : 0;
  shim_log("  wayland display %p surface %p: fd %d, error %d, protocol error %u on object %u (%s)", (void *)ci->display,
           (void *)ci->surface, get_fd && ci->display ? get_fd(ci->display) : -1,
           get_error && ci->display ? get_error(ci->display) : -1, code, id,
           iface ? *(const char *const *)iface : "-");
}

// What a write puts into one element of a set, when it still exists: the driver reads the object while it
// writes.
static int write_refers_to_live(const VkWriteDescriptorSet *w, uint32_t j, int names_sampler, const struct shim_rec *r) {
  uint64_t h = 0;
  switch (w->descriptorType) {
    case VK_DESCRIPTOR_TYPE_SAMPLER:
      if (w->pImageInfo) h = (uint64_t)(uintptr_t)w->pImageInfo[j].sampler;
      break;
    case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
      if (names_sampler && w->pImageInfo && !made_before((uint64_t)(uintptr_t)w->pImageInfo[j].sampler, r)) return 0;
      if (w->pImageInfo) h = (uint64_t)(uintptr_t)w->pImageInfo[j].imageView;
      break;
    case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
    case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
    case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT:
      if (w->pImageInfo) h = (uint64_t)(uintptr_t)w->pImageInfo[j].imageView;
      break;
    case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER:
      if (w->pTexelBufferView) h = (uint64_t)(uintptr_t)w->pTexelBufferView[j];
      break;
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
    case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
    case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC:
      if (w->pBufferInfo) h = (uint64_t)(uintptr_t)w->pBufferInfo[j].buffer;
      break;
    default:
      break;
  }
  return made_before(h, r);
}

static int replay_update(struct shim_rec *r) {
  struct rec_vkUpdateDescriptorSets *u = (struct rec_vkUpdateDescriptorSets *)r;
  // A write whose elements are not all live any more is replayed as the runs of those that are: at most
  // every other element starts one.
  size_t room = 1;
  for (uint32_t i = 0; i < u->descriptorWriteCount; i++) room += u->pDescriptorWrites[i].descriptorCount / 2 + 1;
  VkWriteDescriptorSet *writes = malloc(room * sizeof(*writes));
  VkCopyDescriptorSet *copies = malloc((u->descriptorCopyCount + 1) * sizeof(*copies));
  if (!writes || !copies) {
    free(writes);
    free(copies);
    shim_log("restore: no memory to replay a descriptor update");
    return -1;
  }
  uint32_t nwrites = 0, ncopies = 0;
  for (uint32_t i = 0; i < u->descriptorWriteCount; i++) {
    const VkWriteDescriptorSet *w = &u->pDescriptorWrites[i];
    if (!set_written_before((uint64_t)(uintptr_t)w->dstSet, r)) continue;
    if (!w->descriptorCount) {
      writes[nwrites++] = *w;
      continue;
    }
    struct range_iter it;
    int has_range = range_begin((uint64_t)(uintptr_t)w->dstSet, w->dstBinding, w->dstArrayElement, w->descriptorCount, &it) >= 0;
    struct slot_coord run_start = {w->dstBinding, w->dstArrayElement};
    uint32_t start = 0;
    for (uint32_t j = 0; j <= w->descriptorCount; j++) {
      struct slot_coord cur = {w->dstBinding, w->dstArrayElement + j};
      if (j < w->descriptorCount && has_range) range_next(&it, &cur);
      int names_sampler = w->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER &&
                          binding_names_sampler((uint64_t)(uintptr_t)w->dstSet, cur.binding);
      if (j < w->descriptorCount && write_refers_to_live(w, j, names_sampler, r)) {
        if (j == start) run_start = cur;
        continue;
      }
      if (j > start) {
        VkWriteDescriptorSet *part = &writes[nwrites++];
        *part = *w;
        if (j - start != w->descriptorCount) {
          part->dstBinding = run_start.binding;
          part->dstArrayElement = run_start.element;
          part->descriptorCount = j - start;
          if (part->pImageInfo) part->pImageInfo += start;
          if (part->pBufferInfo) part->pBufferInfo += start;
          if (part->pTexelBufferView) part->pTexelBufferView += start;
        }
      }
      start = j + 1;
    }
  }
  for (uint32_t i = 0; i < u->descriptorCopyCount; i++) {
    const VkCopyDescriptorSet *c = &u->pDescriptorCopies[i];
    if (set_written_before((uint64_t)(uintptr_t)c->dstSet, r) && set_written_before((uint64_t)(uintptr_t)c->srcSet, r))
      copies[ncopies++] = *c;
  }
  if (nwrites || ncopies) down.vkUpdateDescriptorSets((VkDevice)(uintptr_t)r->owner, nwrites, writes, ncopies, copies);
  free(writes);
  free(copies);
  return 0;
}

// The binds still about live objects, replayed; the driver's result (success when none is left).
static VkResult replay_bind_buffers(struct shim_rec *r) {
  struct rec_vkBindBufferMemory2 *b = (struct rec_vkBindBufferMemory2 *)r;
  VkBindBufferMemoryInfo keep[b->bindInfoCount ? b->bindInfoCount : 1];
  uint32_t n = 0;
  for (uint32_t i = 0; i < b->bindInfoCount; i++)
    if (made_before((uint64_t)(uintptr_t)b->pBindInfos[i].buffer, r) &&
        made_before((uint64_t)(uintptr_t)b->pBindInfos[i].memory, r))
      keep[n++] = b->pBindInfos[i];
  if (n == b->bindInfoCount) {
    shim_replay(r);
    return r->replay_result;
  }
  if (!n) return VK_SUCCESS;
  return down.vkBindBufferMemory2 ? down.vkBindBufferMemory2(b->device, n, keep) : VK_ERROR_FEATURE_NOT_PRESENT;
}

static VkResult replay_bind_images(struct shim_rec *r) {
  struct rec_vkBindImageMemory2 *b = (struct rec_vkBindImageMemory2 *)r;
  VkBindImageMemoryInfo keep[b->bindInfoCount ? b->bindInfoCount : 1];
  uint32_t n = 0;
  for (uint32_t i = 0; i < b->bindInfoCount; i++)
    if (made_before((uint64_t)(uintptr_t)b->pBindInfos[i].image, r) &&
        made_before((uint64_t)(uintptr_t)b->pBindInfos[i].memory, r))
      keep[n++] = b->pBindInfos[i];
  if (n == b->bindInfoCount) {
    shim_replay(r);
    return r->replay_result;
  }
  if (!n) return VK_SUCCESS;
  return down.vkBindImageMemory2 ? down.vkBindImageMemory2(b->device, n, keep) : VK_ERROR_FEATURE_NOT_PRESENT;
}

// A bind of objects that are still live, replayed; a bind about dead ones is left out (VK_SUCCESS).
static VkResult replay_bind(struct shim_rec *r) {
  if (r->cmd == SHIM_vkBindBufferMemory2) return replay_bind_buffers(r);
  if (r->cmd == SHIM_vkBindImageMemory2) return replay_bind_images(r);
  uint64_t object, memory;
  if (r->cmd == SHIM_vkBindBufferMemory) {
    object = (uint64_t)(uintptr_t)((struct rec_vkBindBufferMemory *)r)->buffer;
    memory = (uint64_t)(uintptr_t)((struct rec_vkBindBufferMemory *)r)->memory;
  } else {
    object = (uint64_t)(uintptr_t)((struct rec_vkBindImageMemory *)r)->image;
    memory = (uint64_t)(uintptr_t)((struct rec_vkBindImageMemory *)r)->memory;
  }
  if (!made_before(object, r) || !made_before(memory, r)) return VK_SUCCESS;
  shim_replay(r);
  return r->replay_result;
}

static void *VKAPI_PTR heap_alloc(void *user, size_t size, size_t align, VkSystemAllocationScope scope) {
  void *p = NULL;
  (void)user;
  (void)scope;
  return posix_memalign(&p, align < sizeof(void *) ? sizeof(void *) : align, size) ? NULL : p;
}

static void *VKAPI_PTR heap_realloc(void *user, void *old, size_t size, size_t align, VkSystemAllocationScope scope) {
  if (!size) {
    free(old);
    return NULL;
  }
  void *p = heap_alloc(user, size, align, scope);
  if (!p) return NULL;
  size_t held = old ? malloc_usable_size(old) : 0;
  if (held) memcpy(p, old, held < size ? held : size);
  free(old);
  return p;
}

static void VKAPI_PTR heap_free(void *user, void *p) {
  (void)user;
  free(p);
}

static const VkAllocationCallbacks heap_callbacks = {NULL, heap_alloc, heap_realloc, heap_free, NULL, NULL};

static void modules_drop(struct shim_rec *r, VkShaderModule *made) {
  for (size_t i = 0; made && i < r->nmodules; i++) {
    if (!made[i]) continue;
    down.vkDestroyShaderModule((VkDevice)(uintptr_t)r->owner, made[i], &heap_callbacks);
    pipeline_stage(r, i)->module = VK_NULL_HANDLE;
  }
  free(made);
}

static int modules_make(struct shim_rec *r, VkShaderModule **made) {
  *made = NULL;
  size_t gone = 0;
  for (size_t i = 0; i < r->nmodules; i++) gone += r->modules[i] && r->modules[i]->gone;
  if (!gone) return 0;
  *made = calloc(r->nmodules, sizeof(**made));
  if (!*made) return -1;
  for (size_t i = 0; i < r->nmodules; i++) {
    if (!r->modules[i] || !r->modules[i]->gone) continue;
    struct rec_vkCreateShaderModule *m = (struct rec_vkCreateShaderModule *)r->modules[i];
    VkResult res = down.vkCreateShaderModule((VkDevice)(uintptr_t)r->owner, m->pCreateInfo, &heap_callbacks, &(*made)[i]);
    if (res < 0) {
      shim_log("restore: a destroyed shader module was not made again: %d", res);
      (*made)[i] = VK_NULL_HANDLE;
      modules_drop(r, *made);
      *made = NULL;
      return -1;
    }
    pipeline_stage(r, i)->module = (*made)[i];
  }
  return 0;
}

static size_t inputs_made;  // during a restore

static void inputs_drop(struct shim_rec *r, uint64_t *made) {
  VkDevice dev = (VkDevice)(uintptr_t)r->owner;
  for (size_t i = 0; made && i < r->ninputs; i++) {
    if (!made[i]) continue;
    if (i % 2)
      down.vkDestroyRenderPass(dev, (VkRenderPass)(uintptr_t)made[i], &heap_callbacks);
    else
      down.vkDestroyPipelineLayout(dev, (VkPipelineLayout)(uintptr_t)made[i], &heap_callbacks);
    memset(r->inputs[i].at, 0, sizeof(*made));
  }
  free(made);
}

static VkResult input_again(struct shim_rec *in, uint64_t *made) {
  VkDevice dev = (VkDevice)(uintptr_t)in->owner;
  if (in->cmd == SHIM_vkCreatePipelineLayout)
    return down.vkCreatePipelineLayout(dev, ((struct rec_vkCreatePipelineLayout *)in)->pCreateInfo, &heap_callbacks,
                                       (VkPipelineLayout *)made);
  if (in->cmd == SHIM_vkCreateRenderPass)
    return down.vkCreateRenderPass(dev, ((struct rec_vkCreateRenderPass *)in)->pCreateInfo, &heap_callbacks,
                                   (VkRenderPass *)made);
  return down.vkCreateRenderPass2(dev, ((struct rec_vkCreateRenderPass2 *)in)->pCreateInfo, &heap_callbacks,
                                  (VkRenderPass *)made);
}

// The destroyed layouts and render passes of a pipeline, made for the length of its replay.
static int inputs_make(struct shim_rec *r, uint64_t **made) {
  *made = NULL;
  size_t gone = 0;
  for (size_t i = 0; i < r->ninputs; i++) gone += r->inputs[i].rec && r->inputs[i].rec->gone;
  if (!gone) return 0;
  *made = calloc(r->ninputs, sizeof(**made));
  if (!*made) return -1;
  for (size_t i = 0; i < r->ninputs; i++) {
    if (!r->inputs[i].rec || !r->inputs[i].rec->gone) continue;
    VkResult res = input_again(r->inputs[i].rec, &(*made)[i]);
    if (res < 0) {
      shim_log("restore: a destroyed pipeline layout or render pass was not made again: %d", res);
      (*made)[i] = 0;
      inputs_drop(r, *made);
      *made = NULL;
      return -1;
    }
    memcpy(r->inputs[i].at, &(*made)[i], sizeof(**made));
    inputs_made++;
  }
  return 0;
}

// A derivative is only a hint: one that would name a pipeline this replay does not have is made on its own.
static void derivation_drop(struct pipeline_fields *f) {
  VkPipelineCreateFlags2CreateInfo *f2 = chain_find(f->chain, VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO);
  if (f2) f2->flags &= ~VK_PIPELINE_CREATE_2_DERIVATIVE_BIT;
  *f->flags &= ~VK_PIPELINE_CREATE_DERIVATIVE_BIT;
  *f->base = VK_NULL_HANDLE;
  *f->base_index = -1;
}

static void bases_check(struct shim_rec *r) {
  struct pipeline_fields f;
  for (size_t i = 0; pipeline_fields(r, i, &f); i++)
    if (!made_before((uint64_t)(uintptr_t)*f.base, r)) derivation_drop(&f);
}

static void cache_check(struct shim_rec *r) {
  VkPipelineCache *cache = r->cmd == SHIM_vkCreateComputePipelines    ? &((struct rec_vkCreateComputePipelines *)r)->pipelineCache
                           : r->cmd == SHIM_vkCreateGraphicsPipelines ? &((struct rec_vkCreateGraphicsPipelines *)r)->pipelineCache
                           : r->cmd == SHIM_vkCreateRayTracingPipelinesKHR
                               ? &((struct rec_vkCreateRayTracingPipelinesKHR *)r)->pipelineCache
                               : NULL;
  if (cache && !made_before((uint64_t)(uintptr_t)*cache, r)) *cache = VK_NULL_HANDLE;
}

static struct shim_rec *again_head;

static int libraries_make(struct shim_rec *r);

static int library_again(struct shim_rec *r, uint32_t index) {
  struct rec_vkCreateGraphicsPipelines *g = (struct rec_vkCreateGraphicsPipelines *)r;
  if (!r->again) {
    r->again = calloc(r->nmade, sizeof(*r->again));
    if (!r->again) return -1;
    r->again_next = again_head;
    again_head = r;
  }
  if (r->again[index]) return 0;
  VkShaderModule *modules = NULL;
  uint64_t *inputs = NULL;
  cache_check(r);
  if (libraries_make(r) != 0 || modules_make(r, &modules) != 0 || inputs_make(r, &inputs) != 0) {
    modules_drop(r, modules);
    return -1;
  }
  // Made alone, so an index into the recorded batch means nothing; the record stays as it was.
  VkGraphicsPipelineCreateInfo one = g->pCreateInfos[index];
  VkPipelineCreateFlags2CreateInfo *f2 = chain_find(one.pNext, VK_STRUCTURE_TYPE_PIPELINE_CREATE_FLAGS_2_CREATE_INFO);
  VkPipelineCreateFlags2 kept = f2 ? f2->flags : 0;
  if (one.basePipelineIndex != -1 || !made_before((uint64_t)(uintptr_t)one.basePipelineHandle, r)) {
    struct pipeline_fields f = {NULL, NULL, &one.flags, one.pNext, &one.basePipelineHandle, &one.basePipelineIndex};
    derivation_drop(&f);
  }
  VkPipeline made = VK_NULL_HANDLE;
  VkResult res = down.vkCreateGraphicsPipelines((VkDevice)(uintptr_t)r->owner, g->pipelineCache, 1, &one, &heap_callbacks,
                                                &made);
  if (f2) f2->flags = kept;
  inputs_drop(r, inputs);
  modules_drop(r, modules);
  if (!made) {
    shim_log("restore: a destroyed pipeline library was not made again: %d", res);
    return -1;
  }
  r->again[index] = (uint64_t)(uintptr_t)made;
  return 0;
}

static int libraries_make(struct shim_rec *r) {
  for (size_t i = 0; i < r->nlibraries; i++) {
    struct shim_library *l = &r->libraries[i];
    if (!l->rec || (!l->rec->gone && l->rec->made[l->index].live)) continue;
    if (library_again(l->rec, l->index) != 0) return -1;
    *l->at = (VkPipeline)(uintptr_t)l->rec->again[l->index];
  }
  return 0;
}

static void libraries_drop(void) {
  size_t n = 0;
  while (again_head) {
    struct shim_rec *r = again_head;
    again_head = r->again_next;
    for (size_t i = 0; i < r->nmade; i++) {
      if (!r->again[i]) continue;
      down.vkDestroyPipeline((VkDevice)(uintptr_t)r->owner, (VkPipeline)(uintptr_t)r->again[i], &heap_callbacks);
      n++;
    }
    free(r->again);
    r->again = NULL;
    r->again_next = NULL;
  }
  if (n) shim_log("restore: %zu destroyed pipeline libraries made again for the pipelines linked from them", n);
  if (inputs_made) shim_log("restore: destroyed pipeline layouts and render passes made again %zu times", inputs_made);
  inputs_made = 0;
}

static int replay_create(struct shim_rec *r) {
  VkObjectType t = shim_cmd_objtype[r->cmd];
  if (t == VK_OBJECT_TYPE_QUEUE) {
    // A queue lives in its device's allocations, outside made[]. Replay bypasses the loader
    // trampoline that normally installs the device's dispatch table on the returned queue.
    uint64_t queue = *(uint64_t *)r->out;
    shim_replay(r);
    if (*(uint64_t *)r->out != queue) {
      shim_log("%s: queue address changed on replay", shim_cmd_names[r->cmd]);
      return -1;
    }
    if (queue) *(uint64_t *)(uintptr_t)queue = *(uint64_t *)(uintptr_t)r->owner;
    return 0;
  }
  if (r->cmd == SHIM_vkCreateSwapchainKHR) {
    // The driver may dereference oldSwapchain. Only pass it if that same swapchain was rebuilt.
    struct rec_vkCreateSwapchainKHR *sc = (struct rec_vkCreateSwapchainKHR *)r;
    VkSwapchainCreateInfoKHR *info = (VkSwapchainCreateInfoKHR *)sc->pCreateInfo;
    if (!made_before((uint64_t)(uintptr_t)info->oldSwapchain, r)) info->oldSwapchain = VK_NULL_HANDLE;
  }
  VkShaderModule *modules = NULL;
  uint64_t *inputs = NULL;
  if (t == VK_OBJECT_TYPE_PIPELINE) {
    cache_check(r);
    bases_check(r);
    if (libraries_make(r) != 0 || modules_make(r, &modules) != 0 || inputs_make(r, &inputs) != 0) {
      modules_drop(r, modules);
      return -1;
    }
  }
  // the loader's dispatch pointers, which a fresh object would not have
  size_t n = dispatchable(t) ? r->nmade : 0;
  uint64_t first_small[64], *first = n <= 64 ? first_small : malloc(n * sizeof(*first));
  if (!first) n = 0;
  for (size_t i = 0; i < n; i++)
    first[i] = !r->made[i].handle || !r->made[i].live ? 0
               : r->made[i].loader                  ? r->made[i].loader
                                                    : *(uint64_t *)(uintptr_t)r->made[i].handle;
  steer_plan = r->made;
  steer_count = r->nmade;
  logging = 0;
  log_count = 0;
  shim_replay(r);
  steer_plan = NULL;
  steer_count = 0;
  inputs_drop(r, inputs);
  modules_drop(r, modules);
  if (r->replay_result < 0) {
    shim_log("replay of %s failed: %d", shim_cmd_names[r->cmd], r->replay_result);
    if (r->cmd == SHIM_vkCreateSwapchainKHR) describe_surface((uint64_t)((struct rec_vkCreateSwapchainKHR *)r)->pCreateInfo->surface);
    if (first != first_small) free(first);
    return -1;
  }
  uint64_t *got = r->out;
  int bad = 0;
  for (size_t i = 0; got && i < r->nmade && r->made[i].handle; i++) {
    if (got[i] != r->made[i].handle) {
      shim_log("%s: object came back at %llx, not %llx", shim_cmd_names[r->cmd], (unsigned long long)got[i],
               (unsigned long long)r->made[i].handle);
      bad = 1;
    }
  }
  for (size_t i = 0; i < n; i++)
    if (first[i]) *(uint64_t *)(uintptr_t)r->made[i].handle = first[i];
  if (first != first_small) free(first);
  // objects freed since: destroy them again
  if (t == VK_OBJECT_TYPE_PIPELINE)
    for (size_t i = 0; got && i < r->nmade && r->made[i].handle; i++)
      if (!r->made[i].live)
        down.vkDestroyPipeline((VkDevice)(uintptr_t)r->owner, (VkPipeline)(uintptr_t)got[i], shim_allocator());
  if (t == VK_OBJECT_TYPE_COMMAND_BUFFER || t == VK_OBJECT_TYPE_DESCRIPTOR_SET)
    for (size_t i = 0; got && i < r->nmade && r->made[i].handle; i++)
      if (!r->made[i].live) {
        uint64_t pool = create_info_pool(r);
        if (t == VK_OBJECT_TYPE_COMMAND_BUFFER)
          down.vkFreeCommandBuffers((VkDevice)(uintptr_t)r->owner, (VkCommandPool)(uintptr_t)pool, 1, (VkCommandBuffer *)&got[i]);
        else
          down.vkFreeDescriptorSets((VkDevice)(uintptr_t)r->owner, (VkDescriptorPool)(uintptr_t)pool, 1, (VkDescriptorSet *)&got[i]);
      }
  return bad ? -1 : 0;
}

static int restore_in_place(VkDevice dev, VkDeviceMemory mem, struct obj_state *st) {
  void *p = NULL;
  int ok = 0;
  if (down.vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, &p) != VK_SUCCESS || (uint64_t)(uintptr_t)p != st->address) {
    shim_log("memory %p mapped at %p instead of %llx", (void *)mem, p, (unsigned long long)st->address);
    ok = -1;
  } else if (st->moved) {
    memcpy(p, st->moved, st->alloc_size);
  } else if (saved_has(st) && saved_read(st, 0, p, st->alloc_size) != 0) {
    shim_log("memory %p: its saved contents could not be read", (void *)mem);
    ok = -1;
  }
  if (p && !st->mapped) down.vkUnmapMemory(dev, mem);
  if (st->moved) munmap(st->moved, place_size(st));
  st->moved = NULL;
  saved_drop(st);
  return ok;
}

static int restore_memory(struct shim_rec *r) {
  uint64_t h = r->made[0].handle;
  struct obj_state *st = state_get(h, 1);
  if (st->in_place) return restore_in_place((VkDevice)(uintptr_t)r->owner, (VkDeviceMemory)(uintptr_t)h, st);
  struct helper hp;
  if (helper_open(&hp, r->owner) != 0) return -1;
  VkDevice dev = (VkDevice)(uintptr_t)r->owner;
  VkDeviceMemory mem = (VkDeviceMemory)(uintptr_t)h;
  int host = (hp.props.memoryTypes[st->type_index].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;
  // The mapped range is put back in place first; the writes go through the new mapping below.
  if (st->mapped) host = 0;
  int ok = 0;
  if (saved_has(st) && !st->mapped) {
    void *p = NULL;
    if (host && down.vkMapMemory(dev, mem, 0, VK_WHOLE_SIZE, 0, &p) == VK_SUCCESS && p) {
      if (saved_read(st, 0, p, st->alloc_size) != 0) {
        shim_log("memory %llx: its saved contents could not be read", (unsigned long long)h);
        ok = -1;
      }
      down.vkUnmapMemory(dev, mem);
    } else {
      void *copy = malloc(st->alloc_size ? st->alloc_size : 1);
      if (!copy || saved_read(st, 0, copy, st->alloc_size) != 0 || memory_copy(&hp, mem, st->alloc_size, copy, 1) != 0) {
        shim_log("memory %llx not written back", (unsigned long long)h);
        ok = -1;
      }
      free(copy);
    }
    saved_drop(st);
  }
  if (st->host_import) {
    // The process's own memory, already back as it was when the process stopped: written to it now, the
    // copy from the checkpoint would put older values over it (and over its neighbours on the same pages).
    if (st->mapped) {
      void *p = NULL;
      if (down.vkMapMemory(dev, mem, st->map_offset, st->map_size, 0, &p) != VK_SUCCESS || p != st->mapped) {
        shim_log("imported memory %llx mapped at %p instead of %p", (unsigned long long)h, p, st->mapped);
        ok = -1;
      }
    }
    helper_close(&hp);
    return ok;
  }
  if (st->mapped) {
    // What the mapping held when the process stopped is back at its address (a copy the restore made): newer
    // than the checkpoint's, which was taken while the process still ran.
    uint64_t len = st->map_size == VK_WHOLE_SIZE ? st->alloc_size - st->map_offset : st->map_size;
    if (saved_has(st) && (st->map_offset || len < st->alloc_size)) {
      // a mapping of part of the allocation: the whole of it goes back first, the mapped range again below
      void *copy = malloc(st->alloc_size ? st->alloc_size : 1);
      if (!copy || saved_read(st, 0, copy, st->alloc_size) != 0 || memory_copy(&hp, mem, st->alloc_size, copy, 1) != 0) {
        shim_log("memory %llx: the bytes outside its mapping not written back", (unsigned long long)h);
        ok = -1;
      }
      free(copy);
    }
    void *now = malloc(len ? len : 1);
    if (now) memcpy(now, st->mapped, len);
    VkMemoryMapPlacedInfoEXT placed = {VK_STRUCTURE_TYPE_MEMORY_MAP_PLACED_INFO_EXT, NULL, st->mapped};
    VkMemoryMapInfoKHR mi = {VK_STRUCTURE_TYPE_MEMORY_MAP_INFO_KHR, &placed, VK_MEMORY_MAP_PLACED_BIT_EXT, mem, st->map_offset,
                             st->map_size};
    void *p = NULL;
    VkResult res = down.vkMapMemory2 ? down.vkMapMemory2(dev, &mi, &p) : VK_ERROR_FEATURE_NOT_PRESENT;
    if (res != VK_SUCCESS || p != st->mapped) {
      shim_log("memory %llx mapped at %p instead of %p (%d)", (unsigned long long)h, p, st->mapped, res);
      ok = -1;
    } else if (saved_has(st)) {
      // the shim's own copy: a kernel that maps buffers through the device lets nothing outside the process
      // read them, and the restore's copy of the range is then zeros
      if (saved_read(st, st->map_offset, p, len) != 0) {
        shim_log("memory %llx: its saved contents could not be read", (unsigned long long)h);
        ok = -1;
      }
    } else if (now) {
      memcpy(p, now, len);
    }
    free(now);
    saved_drop(st);
  }
  helper_close(&hp);
  return ok;
}

static void restore_sync(struct shim_rec *r) {
  uint64_t h = r->made[0].handle;
  struct obj_state *st = state_get(h, 1);
  VkDevice dev = (VkDevice)(uintptr_t)r->owner;
  if (is_type(r, VK_OBJECT_TYPE_FENCE)) {
    VkFence f = (VkFence)(uintptr_t)h;
    int now = down.vkGetFenceStatus(dev, f) == VK_SUCCESS;
    if (st->status && !now) {
      VkQueue q = VK_NULL_HANDLE;
      down.vkGetDeviceQueue(dev, device_queue_family(r->owner), 0, &q);
      if (q) down.vkQueueSubmit(q, 0, NULL, f);
    } else if (!st->status && now) {
      down.vkResetFences(dev, 1, &f);
    }
  } else if (is_type(r, VK_OBJECT_TYPE_EVENT)) {
    if (st->status) down.vkSetEvent(dev, (VkEvent)(uintptr_t)h);
  } else if (is_type(r, VK_OBJECT_TYPE_SEMAPHORE) && st->status != 0 && down.vkSignalSemaphore) {
    // a timeline value is unsigned: one with its top bit set is kept in status as a negative number
    VkSemaphoreSignalInfo si = {VK_STRUCTURE_TYPE_SEMAPHORE_SIGNAL_INFO, NULL, (VkSemaphore)(uintptr_t)h, (uint64_t)st->status};
    down.vkSignalSemaphore(dev, &si);
  }
}

// Before anything is made again, the broker is told which buffers this process makes itself: an ask for
// one of those waits for it, an ask for one nobody makes is answered at once.
static void broker_announce(void) {
  int told = 1;
  pthread_mutex_lock(&recs_lock);
  for (struct shim_rec *r = recs_head; r; r = r->next) {
    if (!is_type(r, VK_OBJECT_TYPE_DEVICE_MEMORY) || !r->nmade || !r->made[0].live || r->import_ino) continue;
    struct obj_state *st = state_get(r->made[0].handle, 0);
    if (!st || !st->export_ino) continue;
    int s = broker_connect();
    if (s < 0) {
      told = 0;
      break;
    }
    if (broker_send(s, 4, 0, st->export_ino, -1) != 0) told = 0;
    close(s);
  }
  pthread_mutex_unlock(&recs_lock);
  // Not having said all of it, it does not say it has: asks for its buffers then wait until it is done.
  if (!told) return;
  int s = broker_connect();
  if (s < 0) return;
  broker_send(s, 5, 0, 0, -1);
  close(s);
}

// alone: a rebuild in a process that was never stopped (a failed save), which no broker serves.
// A recorded command must not be replayed once an object it names is destroyed: the driver reads the object, and
// the command buffer is invalid anyway. Gone also when the handle has since been given to a later object, or when
// an object that a view or framebuffer is made of is gone.
static int handle_gone(uint64_t h, uint64_t seq) {
  struct hent *e = hget(h);
  if (!e || e->rec->seq > seq) return 1;
  struct shim_rec *r = e->rec;
  switch (r->cmd) {
    case SHIM_vkCreateImageView:
      return handle_gone((uint64_t)(uintptr_t)((struct rec_vkCreateImageView *)r)->pCreateInfo->image, r->seq);
    case SHIM_vkCreateBufferView:
      return handle_gone((uint64_t)(uintptr_t)((struct rec_vkCreateBufferView *)r)->pCreateInfo->buffer, r->seq);
    case SHIM_vkCreateFramebuffer: {
      const VkFramebufferCreateInfo *f = ((struct rec_vkCreateFramebuffer *)r)->pCreateInfo;
      if (f->flags & VK_FRAMEBUFFER_CREATE_IMAGELESS_BIT) return 0;
      for (uint32_t i = 0; i < f->attachmentCount; i++)
        if (f->pAttachments[i] && handle_gone((uint64_t)(uintptr_t)f->pAttachments[i], r->seq)) return 1;
      return 0;
    }
    case SHIM_vkAllocateCommandBuffers: {
      // a secondary command buffer, which must still hold what the primary took from it
      struct obj_state *st = state_get(h, 0);
      return !st || !st->begin || st->begin->seq > seq || st->unrecorded;
    }
    default:
      return 0;
  }
}

static int command_gone(void *seq, uint64_t h) { return handle_gone(h, *(const uint64_t *)seq); }

static int secondary(uint64_t h) {
  struct hent *e = hget(h);
  return e && e->rec->cmd == SHIM_vkAllocateCommandBuffers &&
         ((struct rec_vkAllocateCommandBuffers *)e->rec)->pAllocateInfo->level == VK_COMMAND_BUFFER_LEVEL_SECONDARY;
}

static int names_gone(const struct obj_state *st, int is_secondary) {
  const VkCommandBufferBeginInfo *info = ((struct rec_vkBeginCommandBuffer *)st->begin)->pBeginInfo;
  // Only a secondary that continues a render pass has these read.
  if (is_secondary && (info->flags & VK_COMMAND_BUFFER_USAGE_RENDER_PASS_CONTINUE_BIT) && info->pInheritanceInfo) {
    uint64_t pass = (uint64_t)(uintptr_t)info->pInheritanceInfo->renderPass;
    uint64_t framebuffer = (uint64_t)(uintptr_t)info->pInheritanceInfo->framebuffer;
    if ((pass && handle_gone(pass, st->begin->seq)) || (framebuffer && handle_gone(framebuffer, st->begin->seq))) return 1;
  }
  for (struct shim_command *c = st->commands->first; c; c = c->next)
    if (shim_command_gone(c, command_gone, &c->seq)) return 1;
  return 0;
}

// Secondary command buffers first: a primary takes their commands as it is recorded. An ended one that names a
// destroyed object is left unrecorded: the application may not submit it anyway. One still being recorded is
// begun, and only the commands that name such objects are left out.
static int commands_replay(void) {
  size_t unrecorded = 0, left_out = 0;
  for (int level = 1; level >= 0; level--)
    for (size_t i = 0; i < scap; i++) {
      uint64_t h = stab[i].handle;
      if (!h || !hget(h)) continue;
      struct obj_state *st = &stab[i].st;
      if (!st->begin || secondary(h) != level) continue;
      if (!st->commands) return -1;
      st->unrecorded = st->ended && names_gone(st, level);
      if (st->unrecorded) {
        unrecorded++;
        continue;
      }
      shim_replay(st->begin);
      if (st->begin->replay_result < 0) {
        shim_log("restore: command buffer %llx did not begin: %d", (unsigned long long)h, st->begin->replay_result);
        return -1;
      }
      for (struct shim_command *c = st->commands->first; c; c = c->next) {
        if (shim_command_gone(c, command_gone, &c->seq)) left_out++;
        else shim_replay_command(c);
      }
      VkResult end = st->ended ? down.vkEndCommandBuffer((VkCommandBuffer)(uintptr_t)h) : VK_SUCCESS;
      if (end < 0) {
        shim_log("restore: command buffer %llx did not end: %d", (unsigned long long)h, end);
        return -1;
      }
    }
  if (unrecorded || left_out)
    shim_log("restore: %zu command buffers left unrecorded and %zu commands left out, they name destroyed objects",
             unrecorded, left_out);
  return 0;
}

static int restore(int alone) {
  shim_log("restore: start");
  if (!alone) gate_register();  // The new address space has no membarrier registration.
  broker_up = !alone;
  if (broker_up) broker_announce();
  pthread_mutex_lock(&arena_lock);
  memset(free_list, 0, sizeof(free_list));  // the old driver's blocks are garbage now; new ones go above
  free_big = NULL;
  __atomic_store_n(&arena_restoring, 1, __ATOMIC_RELEASE);
  pthread_mutex_unlock(&arena_lock);
  pthread_mutex_lock(&recs_lock);
  int failures = 0;
  for (struct shim_rec *r = recs_head; r; r = r->next) {
    // Calls on an instance, device or swapchain that is gone (a GL probe's) made nothing still in use.
    if (((r->cmd == SHIM_vkEnumeratePhysicalDevices || r->cmd == SHIM_vkGetDeviceQueue || r->cmd == SHIM_vkGetDeviceQueue2 ||
          r->cmd == SHIM_vkGetSwapchainImagesKHR) && !live_handle(r->owner)) ||
        (r->cmd == SHIM_vkGetSwapchainImagesKHR &&
         !live_handle((uint64_t)(uintptr_t)((struct rec_vkGetSwapchainImagesKHR *)r)->swapchain)))
      continue;
    if (shim_cmd_kind[r->cmd] == SHIM_CREATE || r->cmd == SHIM_vkEnumeratePhysicalDevices || r->cmd == SHIM_vkGetDeviceQueue ||
        r->cmd == SHIM_vkGetDeviceQueue2 || r->cmd == SHIM_vkGetSwapchainImagesKHR) {
      if (r->cmd == SHIM_vkEnumeratePhysicalDevices && !r->out) {
        uint32_t count = 0;
        steer_plan = r->steer;
        steer_count = r->nsteer;
        logging = 0;
        log_count = 0;
        down.vkEnumeratePhysicalDevices((VkInstance)(uintptr_t)r->owner, &count, NULL);
        steer_plan = NULL;
        steer_count = 0;
        shim_log("restore: physical devices made again (%u, %zu allocations steered)", count, r->nsteer);
        continue;
      }
      if (r->cmd == SHIM_vkEnumeratePhysicalDevices) {
        struct rec_vkEnumeratePhysicalDevices *e = (struct rec_vkEnumeratePhysicalDevices *)r;
        if (e->pPhysicalDeviceCount) *e->pPhysicalDeviceCount = (uint32_t)r->nmade;
      }
      shim_log("restore: %s (%zu handles, first %llx)", shim_cmd_names[r->cmd], r->nmade,
               (unsigned long long)(r->nmade ? r->made[0].handle : 0));
      if (r->cmd == SHIM_vkAllocateDescriptorSets) {
        const VkDescriptorSetAllocateInfo *ai = ((struct rec_vkAllocateDescriptorSets *)r)->pAllocateInfo;
        for (uint32_t i = 0; i < ai->descriptorSetCount; i++)
          if (!made_before((uint64_t)(uintptr_t)ai->pSetLayouts[i], r))
            shim_log("restore: the layout %llx of set %llx is gone", (unsigned long long)(uintptr_t)ai->pSetLayouts[i],
                     (unsigned long long)(i < r->nmade ? r->made[i].handle : 0));
      }
      // What comes after an object that could not be made again may depend on it: the rebuild stops there.
      int imported = is_type(r, VK_OBJECT_TYPE_DEVICE_MEMORY) ? reimport(r) : 0;
      struct obj_state *placed = is_type(r, VK_OBJECT_TYPE_DEVICE_MEMORY) && r->made[0].live ? state_get(r->made[0].handle, 0) : NULL;
      if (placed && placed->in_place && place_clear(placed, alone) != 0) {
        shim_log("restore: the place of memory %llx was not cleared", (unsigned long long)r->made[0].handle);
        failures++;
        break;
      }
      if (imported < 0 || replay_create(r) != 0) {
        failures++;
        break;
      }
      if (is_type(r, VK_OBJECT_TYPE_INSTANCE)) {
        down_instance = (VkInstance)(uintptr_t)r->made[0].handle;
      }
      if (is_type(r, VK_OBJECT_TYPE_DEVICE_MEMORY) && r->made[0].live) {
        // memory made anew in place of an import gets its saved contents too
        if (!imported && restore_memory(r) != 0) {
          failures++;
          break;
        }
        if (reexport(r) != 0) {
          failures++;
          break;
        }
      }
      if (is_type(r, VK_OBJECT_TYPE_SWAPCHAIN_KHR))
        for (size_t i = 0; i < r->nmade; i++)
          if (r->made[i].live && r->made[i].handle) state_get(r->made[i].handle, 1)->lost = 1;
    } else if (r->cmd == SHIM_vkBindBufferMemory || r->cmd == SHIM_vkBindImageMemory || r->cmd == SHIM_vkBindBufferMemory2 ||
               r->cmd == SHIM_vkBindImageMemory2) {
      VkResult res = replay_bind(r);
      if (res < 0) {
        shim_log("replay of %s failed: %d", shim_cmd_names[r->cmd], res);
        failures++;
        break;
      }
    }
  }
  libraries_drop();
  // descriptor writes and command buffers once every object exists
  if (!failures) {
    updates_prune();
    for (struct shim_rec *w = updates_head; w; w = w->cb_next)
      if (replay_update(w) != 0) failures++;
    if (commands_replay() != 0) failures++;
    for (struct shim_rec *r = recs_head; !failures && r; r = r->next)
      if ((is_type(r, VK_OBJECT_TYPE_FENCE) || is_type(r, VK_OBJECT_TYPE_EVENT) || is_type(r, VK_OBJECT_TYPE_SEMAPHORE)) &&
          r->made[0].live)
        restore_sync(r);
  }
  pthread_mutex_unlock(&recs_lock);
  ddsnap_vk_control.failures = failures;
  __atomic_store_n(&arena_restoring, 0, __ATOMIC_RELEASE);
  if (broker_up) broker_done(failures);
  shim_log("restore: done, %d failures (swapchain entry points %p %p)", failures, (void *)down.vkCreateSwapchainKHR,
           (void *)down.vkDestroySwapchainKHR);
  return failures ? -1 : 0;
}
