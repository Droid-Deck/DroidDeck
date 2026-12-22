#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc != 3) return 2;
    char *end;
    errno = 0;
    unsigned long long left = strtoull(argv[2], &end, 10);
    int fd = -1;
    if (errno || *end || argv[2][0] < '0' || argv[2][0] > '9') {
        // Preserve dd's count syntax and the writer path that excludes its tree from snapshots.
        execl("/bin/bash", "bash", "-c",
              "dd=$(command -v gnudd || echo dd)\n"
              "\"$dd\" of=\"$1\" oflag=append conv=notrunc iflag=count_bytes count=\"$2\" bs=65536 status=none\n"
              "exec -a \"$0\" cat >/dev/null", argv[0], argv[1], argv[2], (char *)NULL);
        perror("/bin/bash");
    } else {
        signal(SIGXFSZ, SIG_IGN);
        signal(SIGPIPE, SIG_IGN);
        fd = open(argv[1], O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0666);
        if (fd < 0) perror(argv[1]);
    }
    int failed = fd < 0;
    // Keep draining after the cap or an output failure. Closing stdin would SIGPIPE the session.
    char buf[65536];
    for (;;) {
        if (fd >= 0 && !left) {
            if (close(fd) < 0) failed = 1;
            fd = -1;
        }
        ssize_t n = read(STDIN_FILENO, buf, sizeof(buf));
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) {
            if (n < 0) failed = 1;
            break;
        }
        if (fd < 0) continue;
        size_t count = (unsigned long long)n > left ? (size_t)left : (size_t)n;
        for (size_t at = 0; at < count;) {
            ssize_t written = write(fd, buf + at, count - at);
            if (written < 0 && errno == EINTR) continue;
            if (written <= 0) {
                if (written < 0) perror(argv[1]);
                failed = 1;
                left = 0;
                break;
            }
            at += written;
            left -= written;
        }
    }
    if (fd >= 0 && close(fd) < 0) failed = 1;
    return failed;
}
