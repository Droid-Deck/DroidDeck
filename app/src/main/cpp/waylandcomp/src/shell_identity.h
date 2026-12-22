#ifndef DROIDDECK_SHELL_IDENTITY_H
#define DROIDDECK_SHELL_IDENTITY_H

#include <stddef.h>
#include <stdio.h>
#include <string.h>

static size_t bounded_strlen(const char *s, size_t max) {
    size_t n = 0;
    while (n < max && s[n]) n++;
    return n;
}

static size_t base_offset(const char *arg, size_t len) {
    size_t base = 0;
    for (size_t i = 0; i < len; i++)
        if (arg[i] == '\\' || arg[i] == '/') base = i + 1;
    return base;
}

static int base_is(const char *arg, size_t len, const char *want) {
    size_t base = base_offset(arg, len);
    size_t n = len - base;
    return n == strlen(want) && memcmp(arg + base, want, n) == 0;
}

static int base_is_explorer(const char *arg, size_t len) {
    size_t base = base_offset(arg, len);
    size_t n = len - base;
    static const char want[] = "explorer.exe";
    if (n != sizeof(want) - 1) return 0;
    for (size_t i = 0; i < n; i++) {
        char c = arg[base + i];
        if (c >= 'A' && c <= 'Z') c = (char)(c - 'A' + 'a');
        if (c != want[i]) return 0;
    }
    return 1;
}

static int is_wine_loader(const char *arg, size_t len, int require_path) {
    static const char *const loaders[] = {"wine", "wine64", "wine-preloader", "wine64-preloader"};
    if (require_path && !memchr(arg, '/', len)) return 0;
    for (size_t i = 0; i < sizeof(loaders) / sizeof(loaders[0]); i++)
        if (base_is(arg, len, loaders[i])) return 1;
    return 0;
}

static int is_trusted_loader_image(const char *base) {
    if (!base || !*base) return 0;
    if (is_wine_loader(base, strlen(base), 0)) return 1;
    if (strcmp(base, "FEX") == 0 || strcmp(base, "FEXInterpreter") == 0) return 1;
    if (strncmp(base, "ld-linux", 8) == 0 || strncmp(base, "ld-2.", 5) == 0 ||
        strcmp(base, "ld.so") == 0) return 1;
    /* proot sessions run every guest program through its own Android-compatible loader. */
    if (strcmp(base, "libproot-loader.so") == 0) return 1;
    return strcmp(base, "libddexec.so") == 0;
}

/* Authenticate the desktop shell from the kernel-reported executable plus the guest
 * command line.  FEX exposes the emulated Wine binary in cmdline while /proc/pid/exe
 * is FEX; native hooks and proot load Wine through ld.so or their own loader.  In all
 * cases the command line must name a real Wine loader plus explorer.exe and the
 * virtual-desktop argument. */
static int droiddeck_shell_identity(const char *exe_path, const char *cmdline, size_t n,
                                    char *name, size_t name_size) {
    int has_explorer = 0, desktop_arg = 0, wine_guest = 0, loader_image = 0;
    if (name && name_size) name[0] = 0;
    if (!cmdline || !n) return 0;

    size_t off = 0;
    int first = 1;
    while (off < n) {
        const char *arg = cmdline + off;
        size_t alen = bounded_strlen(arg, n - off);
        if (alen) {
            if (first && name && name_size) {
                size_t base = base_offset(arg, alen);
                if (base < alen)
                    snprintf(name, name_size, "%.*s", (int)(alen - base), arg + base);
            }
            if (base_is_explorer(arg, alen)) has_explorer = 1;
            if (alen >= 19 && strncmp(arg, "/desktop=droiddeck,", 19) == 0)
                desktop_arg = 1;
            if (is_wine_loader(arg, alen, 1)) wine_guest = 1;
        }
        first = 0;
        off += alen;
        if (off < n) off++;
    }

    if (exe_path && *exe_path) {
        const char *base = exe_path;
        for (const char *p = exe_path; *p; p++)
            if (*p == '/') base = p + 1;
        loader_image = is_trusted_loader_image(base);
        if (is_wine_loader(base, strlen(base), 0)) wine_guest = 1;
    }
    int trusted = loader_image && wine_guest && has_explorer && desktop_arg;
    if (trusted && name && name_size) snprintf(name, name_size, "explorer.exe");
    return trusted;
}

#endif
