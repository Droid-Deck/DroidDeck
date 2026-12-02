#include "../../main/cpp/questxr/xr_shutdown.h"
#include <cstdio>
#include <cstdlib>
#include <vector>

static void require(bool condition) {
    if (!condition) std::abort();
}

struct Lifecycle {
    XrShutdown shutdown;
    XrShutdown::Clock::time_point now{};
    bool hasSession = true, running = true, destroyed = false;
    XrSessionState state = XR_SESSION_STATE_FOCUSED;
    XrResult requestResult = XR_SUCCESS, endResult = XR_SUCCESS;
    std::vector<char> calls;

    void request() { shutdown.requestExit(now); }

    XrShutdown::Progress poll() {
        return shutdown.poll(hasSession, running, state, destroyed, now, [this] {
            calls.push_back('R');
            return requestResult;
        });
    }

    XrResult event(XrSessionState next) {
        state = next;
        return shutdown.endStoppingSession(state, running, [this] {
            require(state == XR_SESSION_STATE_STOPPING);
            calls.push_back('E');
            return endResult;
        });
    }

    void complete() {
        shutdown.complete(destroyed, [this] { calls.push_back('D'); }, [this] { calls.push_back('F'); });
    }
};

static void normalExit() {
    Lifecycle life;
    require(life.poll() == XrShutdown::Progress::Continue);
    require(life.calls.empty());
    life.request();
    require(life.poll() == XrShutdown::Progress::Continue);
    life.request();
    require(life.poll() == XrShutdown::Progress::Continue);
    require(life.event(XR_SESSION_STATE_VISIBLE) == XR_SUCCESS);
    require(life.event(XR_SESSION_STATE_SYNCHRONIZED) == XR_SUCCESS);
    require(life.calls == std::vector<char>{'R'});
    require(life.event(XR_SESSION_STATE_STOPPING) == XR_SUCCESS);
    require(!life.running);
    require(life.event(XR_SESSION_STATE_STOPPING) == XR_SUCCESS);
    require(life.poll() == XrShutdown::Progress::Complete);
    life.complete();
    life.complete();
    life.request();
    require(life.poll() == XrShutdown::Progress::Complete);
    require(life.calls == std::vector<char>({'R', 'E', 'D', 'F'}));
}

static void onlyEndWhileStopping() {
    for (auto state : {XR_SESSION_STATE_UNKNOWN, XR_SESSION_STATE_IDLE, XR_SESSION_STATE_READY,
                      XR_SESSION_STATE_SYNCHRONIZED, XR_SESSION_STATE_VISIBLE, XR_SESSION_STATE_FOCUSED,
                      XR_SESSION_STATE_LOSS_PENDING, XR_SESSION_STATE_EXITING}) {
        Lifecycle life;
        require(life.event(state) == XR_SUCCESS);
        require(life.running && life.calls.empty());
    }
    Lifecycle life;
    require(life.event(XR_SESSION_STATE_STOPPING) == XR_SUCCESS);
    require(life.calls == std::vector<char>{'E'});
    life.running = true;
    require(life.event(XR_SESSION_STATE_STOPPING) == XR_SUCCESS);
    require(life.calls == std::vector<char>({'E', 'E'}));
}

static void alreadyStopping() {
    Lifecycle life;
    life.state = XR_SESSION_STATE_STOPPING;
    life.request();
    require(life.poll() == XrShutdown::Progress::Continue);
    require(life.calls.empty());
    require(life.event(XR_SESSION_STATE_STOPPING) == XR_SUCCESS);
    require(life.poll() == XrShutdown::Progress::Complete);
    life.complete();
    require(life.calls == std::vector<char>({'E', 'D', 'F'}));
}

static void inactiveOrPartiallyInitialized() {
    for (bool hasSession : {false, true}) {
        Lifecycle life;
        life.hasSession = hasSession;
        life.running = false;
        life.state = XR_SESSION_STATE_IDLE;
        life.request();
        require(life.poll() == XrShutdown::Progress::Complete);
        life.complete();
        life.complete();
        require(life.calls == std::vector<char>({'D', 'F'}));
    }
    Lifecycle failedInitialization;
    failedInitialization.hasSession = false;
    failedInitialization.running = false;
    failedInitialization.complete();
    failedInitialization.complete();
    require(failedInitialization.calls == std::vector<char>({'D', 'F'}));
}

static void forcedDestroy() {
    Lifecycle life;
    life.destroyed = true;
    life.request();
    require(life.poll() == XrShutdown::Progress::Complete);
    life.complete();
    life.complete();
    require(life.running);
    require(life.calls == std::vector<char>{'D'});
}

static void runtimeExitOrLoss() {
    for (auto state : {XR_SESSION_STATE_EXITING, XR_SESSION_STATE_LOSS_PENDING}) {
        Lifecycle life;
        life.state = state;
        life.request();
        require(life.poll() == XrShutdown::Progress::Complete);
        life.complete();
        require(life.calls == std::vector<char>({'D', 'F'}));
    }
}

static void failedRequest() {
    Lifecycle life;
    life.requestResult = XR_ERROR_SESSION_NOT_RUNNING;
    life.request();
    require(life.poll() == XrShutdown::Progress::RequestFailed);
    require(life.poll() == XrShutdown::Progress::RequestFailed);
    require(life.running && life.state == XR_SESSION_STATE_FOCUSED);
    life.complete();
    require(life.calls == std::vector<char>({'R', 'D', 'F'}));
}

static void timeoutDoesNotInventStopping() {
    Lifecycle life;
    life.request();
    require(life.poll() == XrShutdown::Progress::Continue);
    life.now += XrShutdown::timeout - std::chrono::milliseconds(1);
    life.request();
    require(life.poll() == XrShutdown::Progress::Continue);
    life.now += std::chrono::milliseconds(1);
    require(life.poll() == XrShutdown::Progress::TimedOut);
    require(life.running && life.state == XR_SESSION_STATE_FOCUSED);
    life.complete();
    require(life.calls == std::vector<char>({'R', 'D', 'F'}));
}

static void failedEndPreservesRunningState() {
    Lifecycle life;
    life.endResult = XR_ERROR_RUNTIME_FAILURE;
    require(life.event(XR_SESSION_STATE_STOPPING) == XR_ERROR_RUNTIME_FAILURE);
    require(life.running);
    life.complete();
    life.complete();
    require(life.calls == std::vector<char>({'E', 'D', 'F'}));
}

static void initializationFailureFallsBackAfterCleanup() {
    XrShutdown shutdown;
    std::vector<char> calls;
    auto finish = [&] { calls.push_back('A'); };
    shutdown.complete(false, [&] { calls.push_back('D'); }, finish);
    shutdown.complete(false, [&] { calls.push_back('D'); }, finish);
    require(calls == std::vector<char>({'D', 'A'}));
}

static void forcedDestroyWhileExitPending() {
    Lifecycle life;
    life.request();
    require(life.poll() == XrShutdown::Progress::Continue);
    life.destroyed = true;
    require(life.poll() == XrShutdown::Progress::Complete);
    life.complete();
    require(life.calls == std::vector<char>({'R', 'D'}));
}

int main() {
    normalExit();
    onlyEndWhileStopping();
    alreadyStopping();
    inactiveOrPartiallyInitialized();
    forcedDestroy();
    runtimeExitOrLoss();
    failedRequest();
    timeoutDoesNotInventStopping();
    failedEndPreservesRunningState();
    initializationFailureFallsBackAfterCleanup();
    forcedDestroyWhileExitPending();
    std::puts("xr_shutdown_test: 11 lifecycle scenarios passed");
}
