#include "../../main/cpp/viture/sdk_bridge.cpp"
#include <cassert>

namespace {
int device;
int display_result;
int mode_result;
int dof_result;
int set_dof_result;
int display_calls;
int mode_calls;
int dof_calls;
int set_dof_calls;
int applied_dof;
int native_display;
int bypass_display;
int mode_changes;

int set_display_mode(XRDeviceProviderHandle handle, int value) {
    assert(handle == &device);
    if (display_result == 0) native_display = value;
    ++display_calls;
    return display_result;
}

int get_native_mode(XRDeviceProviderHandle handle) {
    assert(handle == &device);
    ++mode_calls;
    return mode_result;
}

int get_native_dof(XRDeviceProviderHandle handle) {
    assert(handle == &device);
    ++dof_calls;
    return dof_result;
}

int set_native_dof(XRDeviceProviderHandle handle, int value) {
    assert(handle == &device);
    ++set_dof_calls;
    applied_dof = value;
    return set_dof_result;
}

void reset() {
    session = std::make_unique<Session>();
    session->device = &device;
    session->token = 1;
    session->native_dof = true;
    session->tracking = true;
    native_display = 0x34;
    sdk.api.xr_device_provider_native_get_display_mode = [](XRDeviceProviderHandle) { return native_display; };
    sdk.api.xr_device_provider_native_set_display_mode = set_display_mode;
    sdk.api.xr_device_provider_native_get_mode = get_native_mode;
    sdk.api.xr_device_provider_native_get_dof = get_native_dof;
    sdk.api.xr_device_provider_native_set_dof = set_native_dof;
    display_result = set_dof_result = 0;
    mode_result = 1;
    dof_result = 2;
    display_calls = mode_calls = dof_calls = set_dof_calls = 0;
    applied_dof = -1;
}

void test_capture_revocation() {
    using namespace droiddeck::viture;
    int fds[2];
    assert(pipe(fds) == 0);
    std::mutex mutex;
    std::unique_lock<std::mutex> lock(mutex);
    std::condition_variable ready;
    assert(!capture_allowed(-1));
    assert(capture_allowed(fds[0]));
    assert(wait_for_capture(fds[0], ready, lock, std::chrono::seconds(1), [] { return true; }));
    assert(!wait_for_capture(fds[0], ready, lock, std::chrono::seconds(1), [&] {
        assert(close(fds[1]) == 0);
        return false;
    }));
    assert(!capture_allowed(fds[0]));
    close(fds[0]);
}

int change_display() {
    return device_control(1, 6, 0x3d, 0, [] { return true; });
}
}

int main() {
    test_capture_revocation();
    reset();
    int checks = 0;
    assert(device_control(1, 6, 0x3d, 0, [&] { return ++checks == 1; }) == kControlRevoked);
    assert(display_calls == 0 && set_dof_calls == 0);
    mode_result = 0;
    assert(set_display(*session, 0x41, [] { return mode_calls == 0; }) == kControlRevoked);
    assert(mode_calls == 1 && display_calls == 0 && mode_changes == 0);

    reset();
    session->tracking = false;
    assert(device_control(1, 4, 0, 0, [] { return false; }) == kControlRevoked);
    assert(set_dof_calls == 0);
    assert(device_control(1, 4, 0, 0, [] { return true; }) == 0);
    assert(set_dof_calls == 1 && applied_dof == 0);

    reset();
    session->tracking = false;
    mode_result = 0;
    sdk.api.xr_device_provider_native_set_mode = [](XRDeviceProviderHandle, int mode) {
        ++mode_changes;
        mode_result = mode;
        return 0;
    };
    sdk.api.xr_device_provider_get_display_mode = [](XRDeviceProviderHandle) { return 0x41; };
    sdk.api.xr_device_provider_set_display_mode = [](XRDeviceProviderHandle, int display) {
        bypass_display = display;
        return 0;
    };
    assert(device_control(1, 3, 1, 0x3d, [] { return mode_calls == 0; }) == kControlRevoked);
    assert(mode_calls == 1 && mode_changes == 0 && display_calls == 0 && set_dof_calls == 0);
    set_dof_result = -7;
    assert(device_control(1, 3, 1, 0x3d, [] { return true; }) == -7);
    assert(mode_changes == 2 && mode_result == 0 && bypass_display == 0x41);
    assert(display_calls == 1 && set_dof_calls == 1);
    set_dof_result = 0;
    assert(device_control(1, 3, 1, 0x3d, [] { return true; }) == 0);
    assert(mode_changes == 3 && mode_result == 1 && set_dof_calls == 2);
    assert(applied_dof == VITURE_NATIVE_DOF_0);

    reset();
    assert(change_display() == 0 && native_display == 0x3d);
    assert(display_calls == 1 && mode_calls == 1 && dof_calls == 1 && set_dof_calls == 1);
    assert(applied_dof == VITURE_NATIVE_DOF_0);
    assert(session->saved_dof == 2);
    dof_result = 0;
    assert(change_display() == 0);
    assert(dof_calls == 1 && set_dof_calls == 2 && session->saved_dof == 2);

    reset();
    session->tracking = false;
    assert(change_display() == 0);
    assert(display_calls == 1 && mode_calls == 0 && set_dof_calls == 0);
    assert(session->saved_dof == -1);

    reset();
    session->native_dof = false;
    assert(change_display() == -4);
    assert(display_calls == 0 && mode_calls == 0 && set_dof_calls == 0);

    reset();
    native_display = -5;
    assert(change_display() == -5);
    assert(display_calls == 0);

    reset();
    display_result = -6;
    assert(change_display() == -6);
    assert(display_calls == 1 && mode_calls == 0 && set_dof_calls == 0);

    reset();
    mode_result = -7;
    assert(change_display() == -7);
    assert(dof_calls == 0 && set_dof_calls == 0);

    reset();
    mode_result = 0;
    assert(change_display() == 0);
    assert(dof_calls == 0 && set_dof_calls == 0);

    reset();
    dof_result = -8;
    assert(change_display() == -8);
    assert(set_dof_calls == 0 && session->saved_dof == -1);

    reset();
    set_dof_result = -9;
    assert(change_display() == -9);
    assert(display_calls == 2 && native_display == 0x34);
    assert(set_dof_calls == 2 && applied_dof == VITURE_NATIVE_DOF_0);
    assert(session->pose_error == -10);

    reset();
    sdk.api.xr_device_provider_native_set_dof = [](XRDeviceProviderHandle, int) {
        return ++set_dof_calls == 1 ? -7 : 0;
    };
    assert(change_display() == -7);
    assert(native_display == 0x34 && session->pose_error == 0);

    reset();
    set_dof_result = -9;
    sdk.api.xr_device_provider_native_set_display_mode = [](XRDeviceProviderHandle handle, int value) {
        return value == 0x34 ? -6 : set_display_mode(handle, value);
    };
    assert(change_display() == kNativeDisplayUnconfirmed);
    assert(native_display == 0x3d && session->pose_error == -10);

    sdk.api.GetVersionString = [] { return "2.4.2"; };
    assert(JNI_METHOD(nativeAvailable)(nullptr, nullptr) == JNI_TRUE);
    std::puts("VITURE bridge: native display tracking ownership, failure propagation, and loaded availability passed");
}
