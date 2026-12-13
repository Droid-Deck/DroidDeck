#include <stdint.h>
#include <unistd.h>

static volatile uint64_t value;

__attribute__((constructor))
static void use_lse_before_preload_init(void) {
    uint64_t old;
    uint64_t increment = 1;
    __asm__ volatile("ldaddal %x1, %x0, [%2]"
                     : "=r"(old)
                     : "r"(increment), "r"(&value)
                     : "memory");
    if (old != 0 || value != 1) _exit(91);
}

void lse_emu_early_dependency_anchor(void) {}
