#pragma once

#include <stdint.h>

#define PM_MAGIC 0x70616d6469706464ULL  // "ddpidmap"
#define PM_ENTRIES 16384
#define PM_PROCESSES 256
#define PM_FRESH_BASE 0x400000

struct pm_entry {
  int32_t virt, real;
};

struct pm_start {
  int32_t virt, real;
  uint64_t saved, live;
};

struct pm_table {
  uint64_t magic;
  int32_t count, fresh;
  struct pm_entry e[PM_ENTRIES];
  struct pm_start starts[PM_PROCESSES];
};

// A reused kernel pid must not inherit the restored process's identity.
static inline uint64_t pm_start_time(const struct pm_start *starts, int32_t virt, int32_t real, uint64_t live) {
  if (starts && live)
    for (int i = 0; i < PM_PROCESSES; i++) {
      const struct pm_start *s = &starts[i];
      if (s->virt == virt && s->real == real && s->live == live && s->saved) return s->saved;
    }
  return live;
}
