#define _GNU_SOURCE
#include <dlfcn.h>
#include <link.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <sys/uio.h>

static uintptr_t ntdll_lo, ntdll_hi;

static int find_ntdll(struct dl_phdr_info *info, size_t size, void *data) {
  (void)size;
  (void)data;
  const char *slash = strrchr(info->dlpi_name, '/');
  if (strcmp(slash ? slash + 1 : info->dlpi_name, "ntdll.so") != 0) return 0;
  for (int i = 0; i < info->dlpi_phnum; i++) {
    const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
    if (ph->p_type != PT_LOAD || !(ph->p_flags & PF_X)) continue;
    uintptr_t lo = info->dlpi_addr + ph->p_vaddr;
    __atomic_store_n(&ntdll_hi, lo + ph->p_memsz, __ATOMIC_RELAXED);
    __atomic_store_n(&ntdll_lo, lo, __ATOMIC_RELEASE);
    return 1;
  }
  return 0;
}

__attribute__((visibility("hidden"))) int dd_from_ntdll(const void *caller) {
  uintptr_t pc = (uintptr_t)caller, lo = __atomic_load_n(&ntdll_lo, __ATOMIC_ACQUIRE);
  if (!lo) {
    dl_iterate_phdr(find_ntdll, NULL);
    lo = __atomic_load_n(&ntdll_lo, __ATOMIC_ACQUIRE);
    if (!lo) return 0;
  }
  return pc >= lo && pc < __atomic_load_n(&ntdll_hi, __ATOMIC_RELAXED);
}

/* Bionic's sempool preload does not install the Linux netlink shim. */
__attribute__((visibility("hidden"))) int dd_nl_write(int fd, const void *buf, size_t count, ssize_t *rc) {
  (void)fd; (void)buf; (void)count; (void)rc;
  return 0;
}
__attribute__((visibility("hidden"))) int dd_nl_writev(int fd, const struct iovec *iov, int iovcnt, ssize_t *rc) {
  (void)fd; (void)iov; (void)iovcnt; (void)rc;
  return 0;
}
