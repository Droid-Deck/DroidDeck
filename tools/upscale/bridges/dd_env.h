// DroidDeck: environment lookups shared by the upscale bridges.
#pragma once

#include <windows.h>

// Copies the first variable in the NULL-terminated list that is set and fits into buf.
static DWORD dd_env_first(const char *const *names, char *buf, DWORD size) {
    for (; *names; names++) {
        DWORD n = GetEnvironmentVariableA(*names, buf, size);
        if (n > 0 && n < size) return n;
    }
    if (size) buf[0] = '\0';
    return 0;
}

static int dd_env_is_on(const char *name) {
    char buf[8];
    DWORD n = GetEnvironmentVariableA(name, buf, sizeof buf);
    return n == 1 && buf[0] == '1';
}
