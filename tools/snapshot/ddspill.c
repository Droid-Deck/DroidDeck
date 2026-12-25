// ddspill <pid> <directory> [max MB [ms]]: moves memory of a program that sits in swap to a file without a name, and
//   maps the file in its place. The process stops only while the copy is compared and mapped: memspill.h.
//   ms: how long a stop may take in a program others wait for. After a longer one it moves less at a time and rests more,
//   and the program is left alone when its stops take twice as long.
// ddspill state <pid>: how much of the moved memory the process has given back.
// Exit status: 0 done, 1 failed, 2 usage, 3 not enough storage, 4 not a process this works on, 5 try again later.
#define _GNU_SOURCE
#include <dirent.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include "memspill.h"

#if defined(__x86_64__)
#define MACHINE EM_X86_64  // for the tests
#else
#define MACHINE EM_AARCH64
#endif

// The session asks for an end here when the player goes back to Steam.
#ifndef STORE_END
#define STORE_END "/tmp/.dd-zram.store.end"
#endif

#define PAGE 4096ULL
#ifndef PIECE
#define PIECE (4ULL << 20)
#endif
#ifndef BETWEEN_STOPS
#define BETWEEN_STOPS 50000  // us
#endif
#define LONGEST_STOP 10  // ms, after which a stop compares no other run
#ifndef LONGEST_WAIT
#define LONGEST_WAIT 100  // ms for the threads to stop, or they go on
#endif
#define SHORTEST_RUN (4 * PAGE)
#define LONGEST_RUN (1ULL << 20)
#define KEEP_FREE (1ULL << 30)
#define SWAPPED(e) (((e) >> 62 & 1) && !((e) >> 58 & 1))  // bit 58: a guard page, which cannot be read

struct run { uint64_t addr, len; };
struct vma { uint64_t start, end; int prot, keep, ours; };

static pid_t target;
static int mem = -1, pagemap = -1;
static int orders = -1, answers = -1;
static pid_t mover;
static uint64_t own[DD_MOVE_OWN][2];
static struct run *runs;
static size_t nruns, room;
static struct vma *vmas;
static size_t nvmas, vroom, mappings;
static double limit;
static uint64_t longest_run = LONGEST_RUN;
static char copy[PIECE], buf[1 << 18];
static uint64_t state_at, table_len, old_table;
static struct dd_spill_table *table;

static double ms(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (double)t.tv_sec * 1e3 + (double)t.tv_nsec / 1e6;
}

static int peek(uint64_t at, void *to, size_t n) { return pread64(mem, to, n, (off64_t)at) == (ssize_t)n ? 0 : -1; }
static int poke(uint64_t at, const void *from, size_t n) { return pwrite64(mem, from, n, (off64_t)at) == (ssize_t)n ? 0 : -1; }

// Finds dd_spill in the session library loaded at base.
static int find_symbols(uint64_t base) {
  Elf64_Ehdr eh;
  // The x86 client has the library too, whose code this cannot run in it.
  if (peek(base, &eh, sizeof eh) || memcmp(eh.e_ident, ELFMAG, SELFMAG) || eh.e_machine != MACHINE) return -1;
  uint64_t dynamic = 0, symtab = 0, strtab = 0;
  for (int i = 0; i < eh.e_phnum; i++) {
    Elf64_Phdr ph;
    if (peek(base + eh.e_phoff + (uint64_t)i * sizeof ph, &ph, sizeof ph)) return -1;
    if (ph.p_type == PT_DYNAMIC) dynamic = base + ph.p_vaddr;
  }
  Elf64_Dyn d;
  for (uint64_t at = dynamic; at && !peek(at, &d, sizeof d) && d.d_tag != DT_NULL; at += sizeof d) {
    // The loader has already turned these into addresses.
    if (d.d_tag == DT_SYMTAB) symtab = d.d_un.d_ptr;
    if (d.d_tag == DT_STRTAB) strtab = d.d_un.d_ptr;
  }
  if (symtab && symtab < base) symtab += base;
  if (strtab && strtab < base) strtab += base;
  Elf64_Sym sym;
  for (uint64_t at = symtab; symtab && at + sizeof sym <= strtab && !state_at; at += sizeof sym) {
    char name[16] = "";
    if (peek(at, &sym, sizeof sym)) return -1;
    if (!sym.st_value || pread64(mem, name, sizeof name, (off64_t)(strtab + sym.st_name)) <= 0) continue;
    if (!strcmp(name, "dd_spill")) state_at = base + sym.st_value;
  }
  return state_at ? 0 : -1;
}

static int find_state(void) {
  char p[64], line[8192];
  snprintf(p, sizeof p, "/proc/%d/maps", target);
  FILE *f = fopen(p, "r");
  uint64_t base = 0;
  // A restored process also has its restorer's copy of the library mapped, below its own: the last one is the program's.
  while (f && fgets(line, sizeof line, f)) {
    unsigned long a, off;
    if (strstr(line, "/libddsession.so") && sscanf(line, "%lx-%*x %*s %lx", &a, &off) == 2 && off == 0) base = a;
  }
  if (f) fclose(f);
  return base ? find_symbols(base) : -1;
}

// Reads from the mover, for so many ms at most.
static int receive(void *to, size_t n, int wait) {
  for (size_t have = 0; have < n;) {
    struct pollfd p = {answers, POLLIN, 0};
    int up = poll(&p, 1, wait);
    if (up < 0 && errno == EINTR) continue;
    ssize_t got = up > 0 ? read(answers, (char *)to + have, n - have) : 0;
    if (got <= 0) return -1;
    have += (size_t)got;
  }
  return 0;
}

static int send_all(const void *from, size_t n) {
  for (size_t sent = 0; sent < n;) {
    ssize_t got = write(orders, (const char *)from + sent, n - sent);
    if (got < 0 && errno == EINTR) continue;
    if (got <= 0) return -1;
    sent += (size_t)got;
  }
  return 0;
}

static double let_go;  // ms the threads were held when the mover ended the stop on its own

// A mover that let go has ended, and may have left that answer behind before the order was sent.
static struct dd_move_answer order_with(uint32_t what, uint64_t value, uint32_t count, const void *more, size_t n) {
  const struct dd_move_order head = {what, count, value};
  struct dd_move_answer a;
  if (!send_all(&head, sizeof head)) send_all(more, n);
  if (receive(&a, sizeof a, 5000)) return (struct dd_move_answer){-EPIPE, 0};
  if (a.result != DD_MOVE_LET_GO) return a;
  let_go = (double)a.value / 1e3;
  return (struct dd_move_answer){-EPIPE, 0};
}

static struct dd_move_answer order(uint32_t what, uint64_t value, const struct dd_move_run *list, uint32_t count) {
  return order_with(what, value, count, list, count * sizeof *list);
}

static int use_table(const void *from, size_t n) {
  return order_with(DD_MOVE_TABLE, n, 0, from, n).result ? -1 : 0;
}

// Starts the mover in the process. 0, 4: never, 5: come back later.
static int connect_mover(int file) {
  struct dd_spill_state s;
  int to[2], from[2];
  if (peek(state_at, &s, sizeof s) || s.magic != DD_SPILL_MAGIC ||
      (s.status != DD_SPILL_IDLE && s.status != DD_SPILL_WRITE && s.status != DD_SPILL_ARMED)) return 4;
  if (pipe2(to, O_CLOEXEC) || pipe2(from, O_CLOEXEC)) return 5;
  orders = to[1], answers = from[0];
  int32_t numbers[3] = {to[0], from[1], file};
  uint32_t me = (uint32_t)getpid(), none = 0;
  struct dd_move_answer hello = {0, 0};
  int ok = !poke(state_at + offsetof(struct dd_spill_state, orders), numbers, sizeof numbers) &&
           !poke(state_at + offsetof(struct dd_spill_state, tool), &me, sizeof me) && !kill(target, SIGURG) &&
           !receive(&hello, sizeof hello, 5000);
  if (!ok) poke(state_at + offsetof(struct dd_spill_state, tool), &none, sizeof none);
  close(to[0]), close(from[1]);
  if (!ok || peek(state_at + offsetof(struct dd_spill_state, own), own, sizeof own)) return 5;
  mover = (pid_t)hello.value;
  return 0;
}

// Whoever waits for the end of the tool may look at the processes of the session next: the mover is gone by then.
static void end_mover(void) {
  if (orders >= 0) close(orders);
  char rest[64];
  struct pollfd p = {answers, POLLIN, 0};
  while (mover && poll(&p, 1, 2000) > 0 && read(answers, rest, sizeof rest) > 0) {}
  for (int i = 0; i < 2000 && mover && !kill(mover, 0); i++) usleep(1000);
}

static int by_start(const void *a, const void *b) {
  const struct dd_spill_run *x = a, *y = b;
  return x->start < y->start ? -1 : x->start > y->start;
}

// A table for the pages about to be moved and those a file from an earlier time is mapped at. The bits of the new ones
// are set as they move.
static int build_table(void) {
  struct dd_spill_run *all = calloc(nvmas + nruns + 1, sizeof *all);
  uint64_t n = 0, count = 0, pages = 0;
  for (size_t i = 0; i < nvmas; i++)
    if (vmas[i].ours) all[count++] = (struct dd_spill_run){vmas[i].start, vmas[i].end, 0};
  for (size_t i = 0; i < nruns; i++) all[count++] = (struct dd_spill_run){runs[i].addr, runs[i].addr + runs[i].len, 0};
  qsort(all, count, sizeof *all, by_start);
  for (uint64_t i = 0; i < count; i++) {
    if (n && all[i].start <= all[n - 1].end) { if (all[i].end > all[n - 1].end) all[n - 1].end = all[i].end; }
    else all[n++] = all[i];
  }
  for (uint64_t i = 0; i < n; i++) all[i].first = pages, pages += (all[i].end - all[i].start) / PAGE;
  table_len = 8 + n * sizeof *all + (pages + 63) / 64 * 8;
  table = calloc(1, table_len + 8);
  table->count = n;
  memcpy(table->runs, all, n * sizeof *all);
  uint64_t *bits = (uint64_t *)&table->runs[n];
  for (size_t i = 0, k = 0; i < nvmas; i++) {
    if (!vmas[i].ours) continue;
    while (all[k].end < vmas[i].end) k++;
    uint64_t bit = all[k].first + (vmas[i].start - all[k].start) / PAGE, end = bit + (vmas[i].end - vmas[i].start) / PAGE;
    for (; bit < end; bit++) bits[bit / 64] |= 1ULL << bit % 64;
  }
  free(all);
  return 0;
}

// Private memory without a file behind it, as mapped now, and all that is mapped to a file of this tool:
// a discard has to find that also when it could not be read at this moment.
// Never memory of a file: a discard gives that the bytes of the file again, not the zeroes moved memory gets.
// Only up to last, when it is given: the kernel takes a while for each mapping.
static int read_maps_to(int flags, uint64_t last) {
  static char line[8192], all[1 << 16];
  char p[64];
  snprintf(p, sizeof p, "/proc/%d/%s", target, flags ? "smaps" : "maps");
  FILE *f = fopen(p, "r");
  if (!f) return -1;
  setvbuf(f, all, _IOFBF, sizeof all);
  size_t seen = 0;
  int ours = 0, whole = 1;
  nvmas = 0;
  while (fgets(line, sizeof line, f)) {
    if (!strncmp(line, "VmFlags:", 8)) {
      // Memory with rules of its own: locked, left out of or wiped in a fork, watched by userfaultfd.
      if (ours && (strstr(line, " lo") || strstr(line, " dc") || strstr(line, " wf") || strstr(line, " um") || strstr(line, " uw")))
        vmas[nvmas - 1].keep = 1;
      continue;
    }
    char *at, *name;
    uint64_t a = strtoull(line, &at, 16);
    if (at == line || *at != '-') continue;
    uint64_t b = strtoull(at + 1, &at, 16);
    if (*at != ' ' || strlen(at) < 6) continue;
    if (a >= last) { whole = 0; break; }
    const char *perm = name = at + 1;
    for (int field = 0; field < 4; field++) name += strcspn(name, " "), name += strspn(name, " ");
    name[strcspn(name, "\n")] = 0;
    ours = 0;
    seen++;
    int moved = name[0] == '/' && strstr(name, "/" DD_SPILL_NAME) != NULL, usable = perm[0] == 'r' && perm[2] != 'x' && perm[3] == 'p';
    if (!moved && (!usable || (name[0] && strcmp(name, "[heap]") && strncmp(name, "[anon:", 6)))) continue;
    ours = 1;
    if (nvmas == vroom) vmas = realloc(vmas, (vroom = vroom ? vroom * 2 : 4096) * sizeof *vmas);
    vmas[nvmas++] = (struct vma){a, b, usable ? PROT_READ | (perm[1] == 'w' ? PROT_WRITE : 0) : -1,
                                 !usable || (a <= old_table && old_table < b), moved};
  }
  fclose(f);
  if (whole) mappings = seen;
  return 0;
}

static int read_maps(int flags) { return read_maps_to(flags, UINT64_MAX); }

// Whether the table has every page such a file is mapped at now. It was made while the program ran.
static int table_covers(void) {
  const uint64_t *bits = (const uint64_t *)&table->runs[table->count];
  for (size_t i = 0, k = 0; i < nvmas; i++) {
    if (!vmas[i].ours) continue;
    while (k < table->count && table->runs[k].end < vmas[i].end) k++;
    if (k == table->count || table->runs[k].start > vmas[i].start) return 0;
    uint64_t bit = table->runs[k].first + (vmas[i].start - table->runs[k].start) / PAGE, end = bit + (vmas[i].end - vmas[i].start) / PAGE;
    for (; bit < end; bit++)
      if (!(bits[bit / 64] >> bit % 64 & 1)) return 0;
  }
  return 1;
}

static int of_mover(uint64_t start, uint64_t end) {
  for (int i = 0; i < DD_MOVE_OWN; i++)
    if (start < own[i][1] && end > own[i][0]) return 1;
  return 0;
}

static void find_runs(void) {
  static uint64_t e[4096];
  for (size_t v = 0; v < nvmas; v++) {
    uint64_t start = 0, pg = vmas[v].start / PAGE, end = vmas[v].end / PAGE;
    if (vmas[v].keep) continue;
    while (pg < end) {
      size_t n = end - pg < 4096 ? (size_t)(end - pg) : 4096;
      ssize_t got = pread64(pagemap, e, n * 8, (off64_t)(pg * 8)) / 8;
      if (got <= 0) break;
      for (ssize_t i = 0; i <= got; i++) {
        int in = i < got && SWAPPED(e[i]) && (!start || (pg + (uint64_t)i) * PAGE - start < longest_run);
        uint64_t at = (pg + (uint64_t)i) * PAGE;
        if (in && !start) start = at;
        if (!in && start) {
          if (at - start >= SHORTEST_RUN && !of_mover(start, at)) {
            if (nruns == room) runs = realloc(runs, (room = room ? room * 2 : 4096) * sizeof *runs);
            runs[nruns++] = (struct run){start, at - start};
          }
          start = i < got && SWAPPED(e[i]) ? at : 0;
        }
      }
      pg += (uint64_t)got;
    }
  }
}

static int prot_of(const struct run *r) {
  size_t lo = 0, hi = nvmas;
  while (lo < hi) {
    size_t mid = (lo + hi) / 2;
    if (vmas[mid].end <= r->addr) lo = mid + 1;
    else hi = mid;
  }
  return lo < nvmas && vmas[lo].start <= r->addr && r->addr + r->len <= vmas[lo].end ? vmas[lo].prot : -1;
}

static int still_swapped(const struct run *r) {
  static uint64_t e[LONGEST_RUN / PAGE];
  size_t n = r->len / PAGE;
  if (pread64(pagemap, e, n * 8, (off64_t)(r->addr / PAGE * 8)) != (ssize_t)(n * 8)) return 0;
  for (size_t i = 0; i < n; i++)
    if (!SWAPPED(e[i])) return 0;
  return 1;
}

static int open_target(const char *pid) {
  char p[64];
  target = atoi(pid);
  snprintf(p, sizeof p, "/proc/%d/mem", target), mem = open(p, O_RDWR | O_CLOEXEC);
  snprintf(p, sizeof p, "/proc/%d/pagemap", target), pagemap = open(p, O_RDONLY | O_CLOEXEC);
  return target > 1 && mem >= 0 && pagemap >= 0 ? 0 : -1;
}

// Whether the kernel may write to memory of the process while all its threads are stopped.
static int async_io(void) {
  char p[64], name[512];
  snprintf(p, sizeof p, "/proc/%d/fd", target);
  DIR *d = opendir(p);
  int found = 0;
  for (struct dirent *e; d && !found && (e = readdir(d));) {
    ssize_t n = readlinkat(dirfd(d), e->d_name, name, sizeof name - 1);
    if (n > 0) name[n] = 0, found = !strcmp(name, "anon_inode:[io_uring]");
  }
  if (d) closedir(d);
  snprintf(p, sizeof p, "/proc/%d/maps", target);
  FILE *f = fopen(p, "r");
  while (f && !found && fgets(name, sizeof name, f)) found = strstr(name, "/[aio]") != NULL;
  if (f) fclose(f);
  return found;
}

// How many mappings the process may have, half of what the kernel allows. Without room for more, its own mprotect() fails.
static size_t most_mappings(void) {
  unsigned long n = 65530;
  FILE *f = fopen("/proc/sys/vm/max_map_count", "r");
  if (f && fscanf(f, "%lu", &n) != 1) n = 65530;
  if (f) fclose(f);
  return n / 2;
}

struct part { struct run r; uint64_t at; };

// Copies the next runs that are still in swap to the file while the process runs. Reading brings them back from swap.
static size_t take(struct part *parts, size_t *next, size_t *gone, int out, uint64_t off) {
  size_t n = 0;
  uint64_t have = 0;
  for (; *next < nruns && n < DD_MOVE_RUNS && have + runs[*next].len <= PIECE; ++*next) {
    struct run r = runs[*next];
    if (!still_swapped(&r) || pread64(mem, copy + have, r.len, (off64_t)r.addr) != (ssize_t)r.len) { ++*gone; continue; }
    parts[n++] = (struct part){r, have};
    have += r.len;
  }
  if (!have) return 0;
  // On storage before anything depends on it, and out of the page cache, where it would push out files that are in use.
  if (pwrite64(out, copy, have, (off64_t)off) != (ssize_t)have ||
      sync_file_range(out, (off_t)off, (off_t)have, SYNC_FILE_RANGE_WAIT_BEFORE | SYNC_FILE_RANGE_WRITE | SYNC_FILE_RANGE_WAIT_AFTER)) return SIZE_MAX;
  posix_fadvise(out, (off_t)off, (off_t)have, POSIX_FADV_DONTNEED);
  return n;
}

// With every thread stopped: whether the run still reads as it was copied.
static int same(const struct part *p) {
  for (uint64_t k = 0; k < p->r.len; k += sizeof buf) {
    size_t n = p->r.len - k < sizeof buf ? (size_t)(p->r.len - k) : sizeof buf;
    if (peek(p->r.addr + k, buf, n) || memcmp(buf, copy + p->at + k, n)) return 0;
  }
  return 1;
}

// The app pauses the session, the player is back in Steam, or a save is about to stop the process itself (end_spills() in
// ddsnap.c).
static int asked_to_end(void) {
  sigset_t s;
  return !access("/tmp/.dd-zram.hold", F_OK) || !access(STORE_END, F_OK) || (!sigpending(&s) && sigismember(&s, SIGTERM));
}

// A tool that was killed before it took the name off its file leaves an empty one.
static void remove_leftovers(const char *directory) {
  DIR *d = opendir(directory);
  if (!d) return;
  for (struct dirent *e; (e = readdir(d));)
    if (!strncmp(e->d_name, DD_SPILL_NAME, sizeof DD_SPILL_NAME - 1)) unlinkat(dirfd(d), e->d_name, 0);
  closedir(d);
}

struct stops { double longest, together, holding; size_t count, over; };

// Every stop counts towards what is reported, also one that only arms the mover or finds the table out of date.
static void stopped(struct stops *s, double t) {
  s->together += t, s->count++;
  if (t > s->longest) s->longest = t;
  if (limit && t > limit) s->over++;
}

// The stop that ends with this answer to DD_MOVE_GO, also one the mover had already ended on its own.
static void stopped_at_go(struct stops *s, struct dd_move_answer g) {
  if (!g.result) stopped(s, (double)g.value / 1e3);
  else if (let_go) stopped(s, let_go);
}

static int move_memory(const char *directory, uint64_t max) {
  char p[512];
  struct statvfs fs;
  if (asked_to_end()) { puts("not now"); return 5; }
  if (statvfs(directory, &fs)) { perror("ddspill"); return 1; }
  remove_leftovers(directory);
  snprintf(p, sizeof p, "%s/" DD_SPILL_NAME "%d", directory, getpid());
  int out = open(p, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
  if (out < 0) { perror("ddspill"); return 1; }
  unlink(p);
  int why = connect_mover(out);
  if (why) { puts(why == 4 ? "not a process this works on" : "no answer from the process"); return why; }
  const int wait = limit ? LONGEST_WAIT / 8 : LONGEST_WAIT;
  struct stops seen = {0};
  why = DD_MOVE_LATER;
  for (int tries = 0; tries < 20 && why == DD_MOVE_LATER; tries++) {
    if (tries) usleep(100000);
    struct dd_move_answer h = order(DD_MOVE_HOLD, (uint64_t)wait, NULL, 0);
    why = (int)h.result;
    if (why == DD_MOVE_LATER && h.value) seen.holding += (double)h.value / 1e3, stopped(&seen, (double)h.value / 1e3);
    if (why) continue;
    struct dd_move_answer g = order(DD_MOVE_GO, 0, NULL, 0);
    if (!g.result) seen.holding += (double)h.value / 1e3;
    stopped_at_go(&seen, g);
    if (g.result) { puts("the mover had let go"); return 5; }
  }
  if (why == DD_MOVE_NEVER) { puts("cannot change how it gives memory back"); return 4; }
  if (why) { puts(why == DD_MOVE_LATER ? "busy" : "it does not stop"); return 5; }

  struct dd_spill_state s;
  uint64_t off = 0, total = 0;
  if (peek(state_at, &s, sizeof s)) return 1;
  old_table = s.table;
  if (async_io()) { puts("the kernel writes to its memory on its own"); return 4; }
  if (read_maps(1)) return 1;
  find_runs();
  for (size_t i = 0; i < nruns; i++) {
    if (total + runs[i].len > max || i == 8192) nruns = i;
    else total += runs[i].len;
  }
  if (!nruns) { puts("nothing to move"); return 0; }
  if ((uint64_t)fs.f_bavail * fs.f_frsize < KEEP_FREE + total) { puts("not enough storage"); return 3; }
  // With its room set aside the file cannot fail for want of storage once the process depends on it.
  if (fallocate(out, 0, 0, (off_t)total)) { puts("not enough storage"); return 3; }

  static struct part parts[DD_MOVE_RUNS];
  struct dd_move_run list[DD_MOVE_RUNS];
  struct dd_move_answer a;
  const size_t most = most_mappings();
  double budget = limit ? limit / 2 : LONGEST_STOP;
  size_t far = 0, gone = 0, i = 0, n = 0, k = 0;
  uint64_t moved = 0, base = 0;
  int bad = 0, installed = 0, waits = 0, unwritten = 0, crowded = 0;
  const char *ended = "";
  while (!bad && !crowded && !asked_to_end()) {
    if (k == n) {
      base = off, k = 0;
      n = take(parts, &i, &gone, out, base);
      if (n == SIZE_MAX) { n = k, bad = unwritten = 1; break; }
      if (!n) break;
      if (read_maps(0)) { bad = 1; break; }
      off = base + parts[n - 1].at + parts[n - 1].r.len;
    }
    if (!table) build_table();
    a = order(DD_MOVE_HOLD, (uint64_t)wait, NULL, 0);
    if (a.result == DD_MOVE_LATER && a.value) {
      seen.holding += (double)a.value / 1e3, stopped(&seen, (double)a.value / 1e3);
      far += limit && (double)a.value / 1e3 > 2 * limit;
      if (far >= 5 && far * 4 > seen.count) { ended = "; its stops take too long"; break; }
    }
    if (a.result == DD_MOVE_LATER && ++waits < 100) { usleep(20000); continue; }
    if (a.result) {
      ended = a.result == DD_MOVE_LATER ? "; busy" : a.result == DD_MOVE_STUCK ? "; it did not stop in time" : "; the mover is gone";
      bad = 1;
      break;
    }
    double since = ms() - (double)a.value / 1e3;
    seen.holding += (double)a.value / 1e3;
    uint32_t count = 0;
    const int first = !installed;
    if (first) {
      bad = read_maps(0);
      if (!bad && !table_covers()) {
        struct dd_move_answer g = order(DD_MOVE_GO, 0, NULL, 0);
        stopped_at_go(&seen, g);
        free(table), table = NULL;
        if (g.result) { ended = "; the mover had let go", bad = 1; break; }
        if (++waits == 100 || read_maps(0)) { ended = "; busy", bad = 1; break; }
        continue;
      }
      if (!bad) bad = use_table(table, table_len) != 0, installed = 1;
    } else {
      bad = read_maps_to(0, parts[n - 1].r.addr + parts[n - 1].r.len);
    }
    for (; k < n && !first && !bad && !crowded && (!count || ms() - since < budget); k++) {
      struct part *q = &parts[k];
      int prot = prot_of(&q->r);
      if (prot < 0 || !same(q)) { gone++; continue; }
      if (mappings + 2 * (count + 1) > most) { crowded = 1; break; }
      list[count++] = (struct dd_move_run){q->r.addr, q->r.len, base + q->at, (uint64_t)prot};
    }
    if (count) {
      a = order(DD_MOVE_MAP, 0, list, count);
      if (a.result) printf("mmap: %lld\n", (long long)a.result), bad = 1;
      for (int64_t m = 0; m < a.value; m++) moved += list[m].bytes;
      mappings += 2 * count;
    }
    a = order(DD_MOVE_GO, 0, NULL, 0);
    // Without an answer the time is not known: no longer than until now.
    double t = !a.result ? (double)a.value / 1e3 : let_go ? let_go : ms() - since;
    stopped(&seen, t);
    if (a.result) { ended = "; the mover had let go"; bad = 1; break; }
    double rest = BETWEEN_STOPS;
    if (limit && t > limit) {
      budget /= 2, far += t > 2 * limit;
      if (far >= 5 && far * 4 > seen.count) { ended = "; its stops take too long"; break; }
      if (t * 20e3 > rest) rest = t * 20e3;
    } else if (limit) {
      budget = budget * 1.2 < limit / 2 ? budget * 1.2 : limit / 2;
    }
    for (; rest > 0 && !asked_to_end(); rest -= BETWEEN_STOPS) usleep(BETWEEN_STOPS);
  }
  if (off < total && ftruncate(out, (off_t)off)) perror("ddspill");
  if (fdatasync(out)) bad = unwritten = 1;
  char beyond[96] = "";
  if (limit) snprintf(beyond, sizeof beyond, "%zu over %.3g ms, %.1f ms on average to hold it, ", seen.over, limit,
                      seen.count ? seen.holding / (double)seen.count : 0);
  printf("moved %llu MB in %zu stops, longest %.1f ms, %stogether %.0f ms; %zu runs, %zu used again meanwhile%s%s%s%s\n",
         (unsigned long long)moved >> 20, seen.count, seen.longest, beyond, seen.together, nruns, gone, i < nruns || k < n ? "; stopped early" : "",
         crowded ? "; too many mappings" : "", unwritten ? "; storage did not take all of it" : "", ended);
  return bad;
}

int main(int argc, char **argv) {
  if (argc < 3) return 2;
  if (sysconf(_SC_PAGESIZE) != (long)PAGE) return 4;
  setvbuf(stdout, NULL, _IOLBF, 0);
  // asked_to_end() looks for SIGTERM.
  sigset_t all;
  sigfillset(&all);
  sigprocmask(SIG_BLOCK, &all, NULL);
  if (!strcmp(argv[1], "state")) {
    struct dd_spill_state now;
    if (open_target(argv[2]) || find_state() || peek(state_at, &now, sizeof now)) return 1;
    printf("status %d, given back %llu KB, zeroed %llu KB, %llu lookups, %u moves\n", now.status, (unsigned long long)now.discarded >> 10,
           (unsigned long long)now.zeroed >> 10, (unsigned long long)now.lookups, now.moves);
    return 0;
  }
  if (open_target(argv[1]) || find_state()) { puts("not a process this works on"); return 4; }
  double asked = argc > 4 ? atof(argv[4]) : 0;
  if (asked > 0) limit = asked, longest_run = LONGEST_RUN / 4;
  int ret = move_memory(argv[2], argc > 3 ? strtoull(argv[3], 0, 10) << 20 : 1ULL << 30);
  end_mover();
  return ret;
}
