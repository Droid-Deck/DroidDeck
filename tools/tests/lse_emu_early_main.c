#include <stdio.h>

void lse_emu_early_dependency_anchor(void);

int main(void) {
    lse_emu_early_dependency_anchor();
    puts("early lse ok");
    return 0;
}
