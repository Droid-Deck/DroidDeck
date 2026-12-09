/* SPDX-License-Identifier: MIT
 * glibc snapshots its library lookup path before running constructors. Keep
 * that path in the two server linkers, then restore the environment they pass
 * to independently started KDE applications.
 */
#include <stdlib.h>
#include <string.h>

#define MESA_DIR "/usr/local/lib/droiddeck-x11-mesa-26.0.8"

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

__attribute__((constructor))
static void restore_child_environment(void)
{
    remove_our_prefix("LD_LIBRARY_PATH", MESA_DIR);
    remove_our_prefix("LD_PRELOAD", MESA_DIR "/libdroiddeck-server-env.so");
}
