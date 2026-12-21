"""Verify retry and visibility-loss callbacks with the production XR code."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCES = (
    'app/src/main/cpp/questxr/quest_xr.cpp',
    'xr-core/src/main/cpp/OpenXrRuntime.cpp',
)


@unittest.skipUnless(shutil.which('c++'), 'needs a C++ compiler')
class XrGuestVisibilityTest(unittest.TestCase):
    def test_retry_is_not_drawing_and_still_receives_visibility_loss(self):
        for path in SOURCES:
            with self.subTest(path=path), tempfile.TemporaryDirectory() as tmp:
                text = (ROOT / path).read_text()
                start = text.index('    void attachGuest(bool attach) {')
                end = text.index('\n    }', start) + len('\n    }')
                method = text[start:end]
                harness = r'''
#include <cassert>
#include <stdexcept>
using jboolean = bool;
struct App { struct Activity { void *clazz = nullptr; } activityValue;
    Activity *activity = &activityValue; } app;
struct Callbacks {
    bool ready = false;
    int activations = 0, deactivations = 0;
    bool onActiveChanged(bool active) {
        if (active) ++activations; else ++deactivations;
        return active && ready;
    }
    bool CallBooleanMethod(void *, int, bool active) { return onActiveChanged(active); }
    bool ExceptionCheck() { return false; }
    void ExceptionDescribe() {}
    void ExceptionClear() {}
} callbacks;
struct Runtime {
    bool guestAttached_ = false, guestVisibilityRequested_ = false;
    Callbacks *callbacks_ = &callbacks, *env_ = &callbacks;
    App *app_ = &app;
    int activeCallback_ = 0;
/* METHOD */
};
int main() {
    Runtime runtime;
    runtime.attachGuest(true);
    runtime.attachGuest(true);
    assert(!runtime.guestAttached_ && callbacks.activations == 2);
    runtime.attachGuest(false);
    runtime.attachGuest(false);
    assert(callbacks.deactivations == 1);
    callbacks.ready = true;
    runtime.attachGuest(true);
    runtime.attachGuest(true);
    assert(runtime.guestAttached_ && callbacks.activations == 3);
    runtime.attachGuest(false);
    assert(!runtime.guestAttached_ && callbacks.deactivations == 2);
}
'''.replace('/* METHOD */', method)
                source = Path(tmp) / 'probe.cpp'
                binary = Path(tmp) / 'probe'
                source.write_text(harness)
                subprocess.run(['c++', '-std=c++17', '-Wall', '-Wextra', '-Werror',
                                str(source), '-o', str(binary)], check=True)
                subprocess.run([str(binary)], check=True, timeout=5)

    def test_recent_guest_frame_requires_confirmed_attachment(self):
        for path in SOURCES:
            with self.subTest(path=path), tempfile.TemporaryDirectory() as tmp:
                text = (ROOT / path).read_text()
                # Extract the actual projection predicate, including its line wrap.
                match = re.search(r'(?:bool )?valid = [^;]*sourceHeader_\.frame_id &&\s*xr_frame_now\(\) - sourceHeader_\.captured_ns < 500000000LL;', text)
                self.assertIsNotNone(match)
                statement = match.group().removeprefix('bool ')
                harness = r'''
#include <cassert>
#include <cstdint>
static int64_t xr_frame_now() { return 1000000000LL; }
static bool projects(bool guestAttached_, bool viewsValid, uint64_t frame,
                     int64_t captured) {
    struct { uint64_t frame_id; int64_t captured_ns; } sourceHeader_{frame, captured};
    bool valid = viewsValid;
    /* PREDICATE */
    return valid;
}
int main() {
    assert(!projects(false, true, 1, 999000000LL));
    assert(projects(true, true, 1, 999000000LL));
    assert(!projects(true, false, 1, 999000000LL));
    assert(!projects(true, true, 0, 999000000LL));
    assert(!projects(true, true, 1, 500000000LL));
}
'''.replace('/* PREDICATE */', statement)
                source = Path(tmp) / 'probe.cpp'
                binary = Path(tmp) / 'probe'
                source.write_text(harness)
                subprocess.run(['c++', '-std=c++17', '-Wall', '-Wextra', '-Werror',
                                str(source), '-o', str(binary)], check=True)
                subprocess.run([str(binary)], check=True, timeout=5)
