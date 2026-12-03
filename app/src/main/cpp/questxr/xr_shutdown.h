#pragma once
#include <openxr/openxr.h>
#include <chrono>

class XrShutdown {
public:
    using Clock = std::chrono::steady_clock;
    enum class Progress { Continue, Complete, RequestFailed, TimedOut };
    static constexpr auto timeout = std::chrono::seconds(3);

    void requestExit(Clock::time_point now) {
        if (requested_ || completed_) return;
        requested_ = true;
        deadline_ = now + timeout;
    }

    template<class RequestExit>
    Progress poll(bool hasSession, bool running, XrSessionState state, bool destroyed,
                  Clock::time_point now, RequestExit requestExit) {
        if (destroyed || completed_) return Progress::Complete;
        if (!requested_) return Progress::Continue;
        if (!hasSession || !running || state == XR_SESSION_STATE_EXITING ||
            state == XR_SESSION_STATE_LOSS_PENDING) return Progress::Complete;
        if (now >= deadline_) return Progress::TimedOut;
        if (!sent_ && state != XR_SESSION_STATE_STOPPING) {
            sent_ = true;
            result_ = requestExit();
        }
        return XR_FAILED(result_) ? Progress::RequestFailed : Progress::Continue;
    }

    template<class EndSession>
    XrResult endStoppingSession(XrSessionState state, bool &running, EndSession endSession) {
        if (state != XR_SESSION_STATE_STOPPING || !running) return XR_SUCCESS;
        const XrResult result = endSession();
        if (XR_SUCCEEDED(result)) running = false;
        return result;
    }

    template<class Cleanup, class Finish>
    void complete(bool destroyed, Cleanup cleanup, Finish finish) {
        if (completed_) return;
        completed_ = true;
        cleanup();
        if (!destroyed) finish();
    }

    XrResult result() const { return result_; }

private:
    bool requested_ = false, sent_ = false, completed_ = false;
    Clock::time_point deadline_{};
    XrResult result_ = XR_SUCCESS;
};
