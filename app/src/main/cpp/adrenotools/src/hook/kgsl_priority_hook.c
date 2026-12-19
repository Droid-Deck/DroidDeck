#include <stdarg.h>
#include "hook_impl.h"

// Reads the argument as bionic's own ioctl does (one void* via va_arg); arm64 only.
__attribute__((visibility("default"))) int ioctl(int fd, int request, ...) {
    va_list args;
    va_start(args, request);
    void *arg = va_arg(args, void *);
    va_end(args);
    return hook_ioctl(fd, request, arg);
}
