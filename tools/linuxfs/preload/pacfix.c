// A process restored from a session snapshot runs with new pointer authentication keys, so return
// addresses signed before the snapshot fail to authenticate. This owns the first-level SIGILL, SIGSEGV
// and SIGBUS handlers, strips the signature where an old one failed, and passes every other fault on.
#define _GNU_SOURCE
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <ucontext.h>

#if defined(__aarch64__)

static uintptr_t pf_handlers[_NSIG];
static uint8_t pf_siginfo[_NSIG];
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

static void pf_trampoline(int sig, siginfo_t *si, void *ctx) {
  if (ctx && pf_fix(sig, ctx)) return;
  uintptr_t h = __atomic_load_n(&pf_handlers[sig], __ATOMIC_ACQUIRE);
  if (h == (uintptr_t)SIG_IGN) return;
  if (h == (uintptr_t)SIG_DFL) {
    struct sigaction dfl;
    memset(&dfl, 0, sizeof(dfl));
    dfl.sa_handler = SIG_DFL;
    sigaction(sig, &dfl, NULL);
    return;  // the instruction faults again and takes the default action
  }
  if (__atomic_load_n(&pf_siginfo[sig], __ATOMIC_RELAXED)) ((void (*)(int, siginfo_t *, void *))h)(sig, si, ctx);
  else ((void (*)(int))h)(sig);
}

int dd_pac_signal(int sig) __attribute__((visibility("hidden")));
int dd_pac_signal(int sig) { return pf_canary != 0 && (sig == SIGILL || sig == SIGSEGV || sig == SIGBUS); }

int dd_pac_sigaction(int sig, const struct sigaction *act, struct sigaction *old,
                     int (*real)(int, const struct sigaction *, struct sigaction *)) __attribute__((visibility("hidden")));
int dd_pac_sigaction(int sig, const struct sigaction *act, struct sigaction *old,
                     int (*real)(int, const struct sigaction *, struct sigaction *)) {
  uintptr_t prev = __atomic_load_n(&pf_handlers[sig], __ATOMIC_ACQUIRE);
  uint8_t prev_info = pf_siginfo[sig];
  struct sigaction current;
  if (real(sig, NULL, &current) != 0) return -1;
  if (act) {
    struct sigaction mine = *act;
    mine.sa_sigaction = pf_trampoline;
    mine.sa_flags = (act->sa_flags | SA_SIGINFO) & ~SA_RESETHAND;
    if (real(sig, &mine, NULL) != 0) return -1;
    pf_siginfo[sig] = (act->sa_flags & SA_SIGINFO) ? 1 : 0;
    __atomic_store_n(&pf_handlers[sig], (uintptr_t)act->sa_sigaction, __ATOMIC_RELEASE);
  }
  if (old) {
    *old = current;
    if (current.sa_sigaction == pf_trampoline) {
      old->sa_sigaction = (void (*)(int, siginfo_t *, void *))prev;
      if (!prev_info) old->sa_flags &= ~SA_SIGINFO;
    }
  }
  return 0;
}

__attribute__((constructor)) static void pf_init(void) {
  // Only sessions that can be snapshotted get restored; elsewhere faults stay the programs' own.
  const char *on = getenv("DD_SNAPSHOTS");
  if (!on || strcmp(on, "1") != 0) return;
  pf_canary = pf_sign();
  if (pf_canary == 0x5ca1ab1e0dd5ea1ULL) {  // no pointer authentication: nothing to fix
    pf_canary = 0;
    return;
  }
  int sigs[] = {SIGILL, SIGSEGV, SIGBUS};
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
