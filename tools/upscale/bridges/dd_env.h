// DroidDeck: environment lookups shared by the upscale bridges.
#pragma once

#include <stdlib.h>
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

// DroidDeck's per-game Render size (DROIDDECK_UPSCALE_RENDER_SCALE = output / render, 1.0 to 3.0): every quality
// mode a game asks about answers with this ratio, whatever the game's own menu picked. 0 when unset or out of range:
// the game's mode decides, as before.
static float dd_render_scale(void) {
    char buf[16];
    DWORD n = GetEnvironmentVariableA("DROIDDECK_UPSCALE_RENDER_SCALE", buf, sizeof buf);
    if (n == 0 || n >= sizeof buf) return 0.0f;
    float r = (float)atof(buf);
    return (r >= 1.0f && r <= 3.0f) ? r : 0.0f;
}

static int dd_env_is_on(const char *name) {
    char buf[8];
    DWORD n = GetEnvironmentVariableA(name, buf, sizeof buf);
    return n == 1 && buf[0] == '1';
}
