#pragma once

#include <fcntl.h>
#include <unistd.h>

#define FOLDER_SIGNAL 63
#define WATCH_SIGNAL 62
#define LISTING_SIGNAL 61

/* A program may close descriptors it did not open, and the number then names something else. */
static inline int still(int fd, int mark) { return fcntl(fd, F_GETSIG) == mark && fcntl(fd, F_GETOWN) == 0; }

/* The next file a program opens gets the lowest free number, so a number up here is not soon its own. */
static inline int out_of_the_way(int fd, int mark) {
  int high = fd < 0 ? -1 : fcntl(fd, F_DUPFD_CLOEXEC, 512);
  if (high >= 0) {
    close(fd);
    fd = high;
  }
  if (fd >= 0 && fcntl(fd, F_SETSIG, mark) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}
