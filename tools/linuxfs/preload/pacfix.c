// A process restored from a session snapshot runs with new pointer authentication keys, so return
// addresses signed before the snapshot fail to authenticate. This owns the first-level SIGILL, SIGSEGV
// and SIGBUS handlers, strips the signature where an old one failed, and passes every other fault on.
#define _GNU_SOURCE
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ucontext.h>

#if defined(__aarch64__)

// Each signal's handler with its SA_SIGINFO and SA_RESETHAND in the top bits, which no user address
// has: one word, so the trampoline never sees a handler with another one's flags.
#define PF_INFO (1ULL << 63)
#define PF_RESET (1ULL << 62)
static uint64_t pf_handlers[_NSIG];
static uint64_t pf_canary;

static uint64_t pf_sign(void) {
  register uint64_t x17 __asm__("x17") = 0x5ca1ab1e0dd5ea1ULL;
  register uint64_t x16 __asm__("x16") = 0x2a;
  __asm__ volatile("hint #8" : "+r"(x17) : "r"(x16));  // pacia1716: a no-op without pointer authentication
  return x17;
}

static uint64_t pf_strip(uint64_t v) {
  register uint64_t x30 __asm__("x30") = v;
  __asm__ volatile("hint #7" : "+r"(x30));  // xpaclri
  return x30;
}

static int pf_fix(int sig, ucontext_t *uc) {
  if (pf_canary == 0 || pf_sign() == pf_canary) return 0;
  mcontext_t *mc = &uc->uc_mcontext;
  if (sig != SIGILL) {
    uint64_t clean = pf_strip(mc->pc);
    if (clean == mc->pc) return 0;
    mc->pc = clean;
    return 1;
  }
  uint32_t insn = *(const uint32_t *)mc->pc;
  switch (insn) {
    case 0xd50323bf:  // autiasp
    case 0xd50323ff:  // autibsp
    case 0xd503239f:  // autiaz
    case 0xd50323df:  // autibz
      mc->regs[30] = pf_strip(mc->regs[30]);
      mc->pc += 4;
      return 1;
    case 0xd503219f:  // autia1716
    case 0xd50321df:  // autib1716
      mc->regs[17] = pf_strip(mc->regs[17]);
      mc->pc += 4;
      return 1;
    case 0xd65f0bff:  // retaa
    case 0xd65f0fff:  // retab
      mc->pc = pf_strip(mc->regs[30]);
      return 1;
  }
  uint32_t op = insn & 0xfffffc00;
  if (op == 0xdac11000 || op == 0xdac11400 || (insn & 0xffffffe0) == 0xdac133e0 || (insn & 0xffffffe0) == 0xdac137e0) {
    unsigned rd = insn & 31;  // autia, autib, autiza, autizb
    if (rd != 31) mc->regs[rd] = pf_strip(mc->regs[rd]);
    mc->pc += 4;
    return 1;
  }
  return 0;
}

static char pf_log_path[256];

static long pf_sys(long n, long a, long b, long c, long d) {
  register long x8 __asm__("x8") = n;
  register long x0 __asm__("x0") = a;
  register long x1 __asm__("x1") = b;
  register long x2 __asm__("x2") = c;
  register long x3 __asm__("x3") = d;
  __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3) : "memory");
  return x0;
}

static void pf_write(int fd, const char *s, long n) { pf_sys(64, fd, (long)s, n, 0); }

// One line on stderr for a fault this does not fix, before the program's own handling.
// One line for a fault: fixed (F, the first few of a process) or passed on to the program (P).
static void pf_report(char kind, int sig, const siginfo_t *si, const ucontext_t *uc) {
  static const char hex[] = "0123456789abcdef";
  char line[160] = "pacfix: X signal xx at pc 0000000000000000 address 0000000000000000 tp 0000000000000000 x0 0000000000000000\n";
  line[8] = kind;
  line[17] = (char)('0' + sig / 10);
  line[18] = (char)('0' + sig % 10);
  uint64_t pc = uc ? uc->uc_mcontext.pc : 0, addr = si ? (uint64_t)(uintptr_t)si->si_addr : 0, tp, x0 = uc ? uc->uc_mcontext.regs[0] : 0;
  __asm__ volatile("mrs %0, tpidr_el0" : "=r"(tp));
  for (int i = 0; i < 16; i++) {
    line[26 + i] = hex[(pc >> (60 - 4 * i)) & 15];
    line[51 + i] = hex[(addr >> (60 - 4 * i)) & 15];
    line[71 + i] = hex[(tp >> (60 - 4 * i)) & 15];
    line[91 + i] = hex[(x0 >> (60 - 4 * i)) & 15];
  }
  if (kind == 'P') pf_write(2, line, 108);
  // and in the rootfs's /tmp, which outlives a session log whose writer is gone
  long fd = pf_sys(56, -100, (long)pf_log_path, 02000 | 0100 | 01, 0600);  // openat(AT_FDCWD, O_APPEND|O_CREAT|O_WRONLY)
  if (fd >= 0) {
    pf_write((int)fd, line, 108);
    pf_sys(57, fd, 0, 0, 0);  // close
  }
}

static int pf_fixed_reported;

// An abort: the process's name and its frames as library+offset, from /proc/self/maps.
static char pf_maps[262144];

static void pf_hex(char **o, uint64_t v) {
  static const char hex[] = "0123456789abcdef";
  char tmp[16];
  int n = 0;
  do tmp[n++] = hex[v & 15];
  while ((v >>= 4) && n < 16);
  while (n) *(*o)++ = tmp[--n];
}

static uint64_t pf_parse_hex(const char **p) {
  uint64_t v = 0;
  for (;; (*p)++) {
    char c = **p;
    int d = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
    if (d < 0) return v;
    v = v * 16 + (uint64_t)d;
  }
}

static void pf_where(char **o, uint64_t a, long len) {
  for (const char *l = pf_maps; l < pf_maps + len;) {
    const char *p = l;
    uint64_t s = pf_parse_hex(&p);
    p++;
    uint64_t e = pf_parse_hex(&p);
    const char *eol = l;
    while (eol < pf_maps + len && *eol != '\n') eol++;
    if (a >= s && a < e) {
      p += 6;  // " rwxp "
      uint64_t off = pf_parse_hex(&p);
      const char *name = eol;
      while (name > p && name[-1] != ' ' && name[-1] != '/') name--;
      for (int k = 0; name < eol && k < 48; k++) *(*o)++ = *name++;
      *(*o)++ = '+';
      pf_hex(o, a - s + off);
      return;
    }
    l = eol + 1;
  }
  *(*o)++ = '?';
  pf_hex(o, a);
}

static long pf_peek(uint64_t at, uint64_t *out, long n);

static void pf_report_abort(const ucontext_t *uc) {
  static char line[2048];
  long fd = pf_sys(56, -100, (long)"/proc/self/maps", 0, 0);
  long len = 0, r;
  while (fd >= 0 && len < (long)sizeof(pf_maps) && (r = pf_sys(63, fd, (long)pf_maps + len, (long)sizeof(pf_maps) - len, 0)) > 0) len += r;
  if (fd >= 0) pf_sys(57, fd, 0, 0, 0);
  char *o = line;
  const char *head = "pacfix: A abort in ";
  while (*head) *o++ = *head++;
  long cf = pf_sys(56, -100, (long)"/proc/self/comm", 0, 0);
  if (cf >= 0) {
    long n = pf_sys(63, cf, (long)o, 15, 0);
    if (n > 0) o += n - (o[n - 1] == '\n');
    pf_sys(57, cf, 0, 0, 0);
  }
  *o++ = ':';
  if (uc) {
    uint64_t frames[16];
    int nf = 0;
    frames[nf++] = uc->uc_mcontext.pc;
    frames[nf++] = uc->uc_mcontext.regs[30] & 0x7fffffffffULL;
    // x29 is a frame pointer only in native code: under an emulator it is whatever the translated code
    // keeps there, and reading through it must not fault (a fault in here ends a Wine process).
    uint64_t fp = uc->uc_mcontext.regs[29], frame[2];
    while (fp && (fp & 7) == 0 && nf < 16 && pf_peek(fp, frame, 2) == 16) {
      frames[nf++] = frame[1] & 0x7fffffffffULL;
      if (frame[0] <= fp) break;
      fp = frame[0];
    }
    for (int i = 0; i < nf && o < line + sizeof(line) - 128; i++) {
      *o++ = ' ';
      pf_where(&o, frames[i], len);
    }
  }
  *o++ = '\n';
  pf_write(2, line, o - line);
  long lf = pf_sys(56, -100, (long)pf_log_path, 02000 | 0100 | 01, 0600);
  if (lf >= 0) {
    pf_write((int)lf, line, o - line);
    pf_sys(57, lf, 0, 0, 0);
  }
}

// A fault passed on: every register, the stack, and what each register points at, read without faulting.
static long pf_peek(uint64_t at, uint64_t *out, long n) {
  struct iovec {
    void *base;
    unsigned long len;
  } local = {out, (unsigned long)n * 8}, remote = {(void *)(uintptr_t)at, (unsigned long)n * 8};
  long me = pf_sys(172, 0, 0, 0, 0);  // getpid
  register long x8 __asm__("x8") = 270;  // process_vm_readv
  register long x0 __asm__("x0") = me;
  register long x1 __asm__("x1") = (long)&local;
  register long x2 __asm__("x2") = 1;
  register long x3 __asm__("x3") = (long)&remote;
  register long x4 __asm__("x4") = 1;
  register long x5 __asm__("x5") = 0;
  __asm__ volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
  return x0;
}

static void pf_dump_line(long fd, char *line, char *o) {
  *o++ = '\n';
  pf_write(2, line, o - line);
  if (fd >= 0) pf_write((int)fd, line, o - line);
}

static void pf_report_state(const ucontext_t *uc) {
  static char line[1024];
  long fd = pf_sys(56, -100, (long)pf_log_path, 02000 | 0100 | 01, 0600);
  const mcontext_t *mc = &uc->uc_mcontext;
  for (int r = 0; r <= 31; r++) {
    uint64_t v = r == 31 ? mc->sp : mc->regs[r];
    char *o = line;
    const char *head = "pacfix: R x";
    while (*head) *o++ = *head++;
    *o++ = (char)('0' + r / 10);
    *o++ = (char)('0' + r % 10);
    *o++ = ' ';
    pf_hex(&o, v);
    uint64_t words[4];
    if (v > 4096 && pf_peek(v & ~7ULL, words, 4) == 32)
      for (int k = 0; k < 4; k++) {
        *o++ = ' ';
        pf_hex(&o, words[k]);
      }
    pf_dump_line(fd, line, o);
  }
  for (int row = 0; row < 8; row++) {
    uint64_t words[4];
    uint64_t at = mc->sp + (uint64_t)row * 32;
    if (pf_peek(at, words, 4) != 32) break;
    char *o = line;
    const char *head = "pacfix: S ";
    while (*head) *o++ = *head++;
    pf_hex(&o, at);
    for (int k = 0; k < 4; k++) {
      *o++ = ' ';
      pf_hex(&o, words[k]);
    }
    pf_dump_line(fd, line, o);
  }
  if (fd >= 0) pf_sys(57, fd, 0, 0, 0);
}

static void pf_trampoline(int sig, siginfo_t *si, void *ctx) {
  // a handler that returns to the faulting instruction loops: only the first reports are kept
  static int passed_reported, aborts_reported;
  if (sig == SIGABRT) {
    if (__atomic_fetch_add(&aborts_reported, 1, __ATOMIC_RELAXED) < 20) pf_report_abort(ctx);
  } else if (ctx && pf_fix(sig, ctx)) {
    if (__atomic_fetch_add(&pf_fixed_reported, 1, __ATOMIC_RELAXED) < 20) pf_report('F', sig, si, ctx);
    return;
  } else if (pf_canary != 0 && pf_sign() != pf_canary) {
    // only in a restored process: elsewhere a fault is the program's own business, and Wine's are routine
    int n = __atomic_fetch_add(&passed_reported, 1, __ATOMIC_RELAXED);
    if (n < 20) pf_report('P', sig, si, ctx);
    if (n < 3) pf_report_abort(ctx);  // where, too
    if (n < 1 && ctx) pf_report_state(ctx);
  }
  uint64_t word = __atomic_load_n(&pf_handlers[sig], __ATOMIC_ACQUIRE);
  uintptr_t h = (uintptr_t)(word & ~(PF_INFO | PF_RESET));
  int sent = si && si->si_code <= 0;
  if (h == (uintptr_t)SIG_IGN && sent) return;
  if (h == (uintptr_t)SIG_DFL || h == (uintptr_t)SIG_IGN) {
    // rt_sigaction itself: sigaction() reaches the interposer, which would install this trampoline again
    uint64_t dfl[4] = {0, 0, 0, 0};
    pf_sys(134, sig, (long)dfl, 0, 8);
    if (sent) pf_sys(131, pf_sys(172, 0, 0, 0, 0), pf_sys(178, 0, 0, 0, 0), sig, 0);  // tgkill(getpid(), gettid())
    return;  // a fault repeats and takes the default action
  }
  if (word & PF_RESET) {
    uint64_t seen = word;
    __atomic_compare_exchange_n(&pf_handlers[sig], &seen, (uint64_t)(uintptr_t)SIG_DFL, 0, __ATOMIC_ACQ_REL,
                                __ATOMIC_RELAXED);
  }
  if (word & PF_INFO) ((void (*)(int, siginfo_t *, void *))h)(sig, si, ctx);
  else ((void (*)(int))h)(sig);
}

// One registration at a time, so the handler published is the one whose mask and flags the kernel holds.
// Every signal is blocked meanwhile: a handler on this thread that registers would otherwise wait on itself.
static int pf_registrar;

static void pf_register_begin(uint64_t *saved) {
  uint64_t all = ~0ULL;
  pf_sys(135, SIG_SETMASK, (long)&all, (long)saved, 8);  // rt_sigprocmask
  int me = (int)pf_sys(178, 0, 0, 0, 0), owner = 0;
  while (!__atomic_compare_exchange_n(&pf_registrar, &owner, me, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
    // a child forked during another thread's registration: that thread is not in this process
    if (pf_sys(131, pf_sys(172, 0, 0, 0, 0), owner, 0, 0) == -3) continue;  // tgkill(getpid(), owner, 0): ESRCH
    pf_sys(124, 0, 0, 0, 0);  // sched_yield
    owner = 0;
  }
}

static void pf_register_end(const uint64_t *saved) {
  __atomic_store_n(&pf_registrar, 0, __ATOMIC_RELEASE);
  pf_sys(135, SIG_SETMASK, (long)saved, 0, 8);
}

int dd_pac_signal(int sig) __attribute__((visibility("hidden")));
int dd_pac_signal(int sig) { return pf_canary != 0 && (sig == SIGILL || sig == SIGSEGV || sig == SIGBUS || sig == SIGABRT); }

int dd_pac_sigaction(int sig, const struct sigaction *act, struct sigaction *old,
                     int (*real)(int, const struct sigaction *, struct sigaction *)) __attribute__((visibility("hidden")));
int dd_pac_sigaction(int sig, const struct sigaction *act, struct sigaction *old,
                     int (*real)(int, const struct sigaction *, struct sigaction *)) {
  uint64_t saved;
  pf_register_begin(&saved);
  uint64_t prev = __atomic_load_n(&pf_handlers[sig], __ATOMIC_ACQUIRE);
  struct sigaction current;
  int result = real(sig, NULL, &current) != 0 ? -1 : 0;
  if (result == 0 && act) {
    struct sigaction mine = *act;
    mine.sa_sigaction = pf_trampoline;
    mine.sa_flags = (act->sa_flags | SA_SIGINFO) & ~SA_RESETHAND;
    uint64_t word = (uint64_t)(uintptr_t)act->sa_sigaction | ((act->sa_flags & SA_SIGINFO) ? PF_INFO : 0) |
                    ((act->sa_flags & SA_RESETHAND) ? PF_RESET : 0);
    // published before the kernel can enter the trampoline for it
    __atomic_store_n(&pf_handlers[sig], word, __ATOMIC_RELEASE);
    if (real(sig, &mine, NULL) != 0) {
      __atomic_compare_exchange_n(&pf_handlers[sig], &word, prev, 0, __ATOMIC_RELEASE, __ATOMIC_RELAXED);
      result = -1;
    }
  }
  pf_register_end(&saved);
  if (result != 0) return -1;
  if (old) {
    *old = current;
    if (current.sa_sigaction == pf_trampoline) {
      old->sa_sigaction = (void (*)(int, siginfo_t *, void *))(uintptr_t)(prev & ~(PF_INFO | PF_RESET));
      if (!(prev & PF_INFO)) old->sa_flags &= ~SA_SIGINFO;
      if (prev & PF_RESET) old->sa_flags |= SA_RESETHAND;
    }
  }
  return 0;
}

__attribute__((constructor)) static void pf_init(void) {
  // Only sessions that can be snapshotted get restored; elsewhere faults stay the programs' own.
  const char *on = getenv("DD_SNAPSHOTS");
  if (!on || strcmp(on, "1") != 0) return;
  const char *root = getenv("DDNATV_ROOT");
  snprintf(pf_log_path, sizeof(pf_log_path), "%s/tmp/.dd-faults.log", root ? root : "");
  pf_canary = pf_sign();
  if (pf_canary == 0x5ca1ab1e0dd5ea1ULL) {  // no pointer authentication: nothing to fix
    pf_canary = 0;
    return;
  }
  int sigs[] = {SIGILL, SIGSEGV, SIGBUS, SIGABRT};
  for (unsigned i = 0; i < sizeof(sigs) / sizeof(sigs[0]); i++) {
    struct sigaction cur;
    if (sigaction(sigs[i], NULL, &cur) != 0) continue;
    if (cur.sa_handler != SIG_DFL || (cur.sa_flags & SA_SIGINFO)) continue;
    struct sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler = SIG_DFL;
    sigaction(sigs[i], &dfl, NULL);
  }
}

#else

int dd_pac_signal(int sig) __attribute__((visibility("hidden")));
int dd_pac_signal(int sig) {
  (void)sig;
  return 0;
}

int dd_pac_sigaction(int sig, const struct sigaction *act, struct sigaction *old,
                     int (*real)(int, const struct sigaction *, struct sigaction *)) __attribute__((visibility("hidden")));
int dd_pac_sigaction(int sig, const struct sigaction *act, struct sigaction *old,
                     int (*real)(int, const struct sigaction *, struct sigaction *)) {
  return real(sig, act, old);
}

#endif
