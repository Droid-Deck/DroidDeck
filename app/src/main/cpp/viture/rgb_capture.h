#pragma once
#include <algorithm>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <poll.h>

namespace droiddeck::viture {
inline bool capture_allowed(int fd) {
    pollfd signal{fd, POLLIN, 0};
    return fd >= 0 && poll(&signal, 1, 0) == 0;
}

template <typename Ready>
bool wait_for_capture(int fd, std::condition_variable& ready, std::unique_lock<std::mutex>& lock,
                      std::chrono::milliseconds duration, Ready done) {
    using namespace std::chrono;
    const auto deadline = steady_clock::now() + duration;
    while (capture_allowed(fd)) {
        const auto now = steady_clock::now();
        if (done() || now >= deadline) return true;
        // A silent camera cannot wake the worker when the app revokes capture.
        ready.wait_until(lock, std::min(deadline, now + milliseconds(25)));
    }
    return false;
}
}
