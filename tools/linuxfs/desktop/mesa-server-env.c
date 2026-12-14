/* SPDX-License-Identifier: MIT
 * glibc snapshots its library lookup path before running constructors. Keep
 * that path in the two server linkers, then restore the environment they pass
 * to independently started KDE applications.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define MESA_DIR "/usr/local/lib/droiddeck-x11-mesa-26.0.8"
#define HELPER MESA_DIR "/libdroiddeck-server-env.so"

static void remove_our_prefix(const char *name, const char *prefix)
{
    const char *value = getenv(name);
    size_t len = strlen(prefix);
    if (!value || strncmp(value, prefix, len))
        return;
    if (value[len] == ':')
        setenv(name, value + len + 1, 1);
    else if (value[len] == '\0')
        unsetenv(name);
}

static void remove_our_preload(const char *loaded)
{
    const char *value = getenv("LD_PRELOAD");
    char *copy = value ? strdup(value) : NULL;
    if (!copy)
        return;
    char *out = copy, *next;
    int removed = 0;
    for (char *entry = strtok_r(copy, ": ", &next); entry; entry = strtok_r(NULL, ": ", &next)) {
        if (!strcmp(entry, HELPER) || (loaded && !strcmp(entry, loaded))) {
            removed = 1;
            continue;
        }
        size_t len = strlen(entry);
        if (out != copy)
            *out++ = ':';
        memmove(out, entry, len);
        out += len;
    }
    if (removed) {
        *out = '\0';
        if (out == copy)
            unsetenv("LD_PRELOAD");
        else
            setenv("LD_PRELOAD", copy, 1);
    }
    free(copy);
}

__attribute__((constructor))
static void restore_child_environment(void)
{
    Dl_info info;
    remove_our_prefix("LD_LIBRARY_PATH", MESA_DIR);
    remove_our_preload(dladdr(&restore_child_environment, &info) ? info.dli_fname : NULL);

    /* The worker that finally loads KWin can have a different PID from its launcher. */
    const char *kwin = getenv("DD_XWAYLAND_KWIN_PID");
    if (kwin && !strcmp(kwin, "self")) {
        char pid[32];
        snprintf(pid, sizeof(pid), "%ld", (long)getpid());
        setenv("DD_XWAYLAND_KWIN_PID", pid, 1);
    }
}
