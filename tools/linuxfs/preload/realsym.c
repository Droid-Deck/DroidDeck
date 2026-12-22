#define _GNU_SOURCE
#include <dlfcn.h>
#include <stddef.h>

__attribute__((visibility("hidden"))) void *dd_real_sym(const char *name, const char *const *libs) {
  void *sym = dlsym(RTLD_NEXT, name);
  for (size_t i = 0; !sym && libs && libs[i]; i++) {
    void *handle = dlopen(libs[i], RTLD_LAZY | RTLD_NOLOAD);
    if (!handle) continue;
    sym = dlsym(handle, name);
    if (!sym) dlclose(handle);
  }
  return sym;
}
