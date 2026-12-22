"""dd-directcontroller's DirectInput DLLs read the controller rings the app (FakeInputWriter.java) and fakeinput's
uinput writer (fakeinput_steam.cpp) write; their layout lives in dinput/src/ring.rs. These checks keep both sides in
step: header offsets, sizes, snapshot order, the uinput description and the Steam pad node range."""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
RING = ROOT / 'tools/bionic-runtime/dd-directcontroller/dinput/src/ring.rs'
WRITER = ROOT / 'app/src/main/java/com/droiddeck/launcher/input/FakeInputWriter.java'
FAKEINPUT = ROOT / 'app/src/main/cpp/fakeinput_steam.cpp'


def rust_const(name):
    m = re.search(rf'pub const {name}: [^=]+ = ([^;]+);', RING.read_text())
    if not m:
        raise AssertionError(f'{name} not in ring.rs')
    return m.group(1)


def rust_int(name):
    return int(rust_const(name).replace('_', ''), 0)


def java_int(name):
    m = re.search(rf'static final int {name} = (0x[0-9A-Fa-f]+|\d+);', WRITER.read_text())
    if not m:
        raise AssertionError(f'{name} not in FakeInputWriter.java')
    return int(m.group(1), 0)


EVDEV = {'BTN_A': 0x130, 'BTN_B': 0x131, 'BTN_X': 0x133, 'BTN_Y': 0x134, 'BTN_TL': 0x136, 'BTN_TR': 0x137,
         'BTN_SELECT': 0x13a, 'BTN_START': 0x13b, 'BTN_MODE': 0x13c, 'BTN_THUMBL': 0x13d, 'BTN_THUMBR': 0x13e,
         'ABS_X': 0x00, 'ABS_Y': 0x01, 'ABS_RX': 0x03, 'ABS_RY': 0x04, 'ABS_GAS': 0x09, 'ABS_BRAKE': 0x0a,
         'ABS_HAT0X': 0x10, 'ABS_HAT0Y': 0x11}


def cpp_list(name):
    m = re.search(rf'{name}\[\d*\] = \{{([^}}]*)\}};', FAKEINPUT.read_text())
    if not m:
        raise AssertionError(f'{name} not in fakeinput_steam.cpp')
    return [EVDEV[t.strip()] for t in m.group(1).split(',') if t.strip()]


def rust_list(name):
    return [int(v.strip(), 0) for v in rust_const(name).strip('[]').split(',') if v.strip()]


class RingLayout(unittest.TestCase):
    def test_header_matches_the_app_writer(self):
        self.assertEqual(rust_int('MAGIC'), java_int('RING_MAGIC'))
        self.assertEqual(rust_int('VERSION'), java_int('RING_VERSION'))
        self.assertEqual(rust_int('CAPACITY'), java_int('RING_CAPACITY_EVENTS'))
        self.assertEqual(rust_int('EVENT_SIZE'), java_int('EVENT_SIZE'))
        self.assertEqual(rust_int('HEADER_SIZE'), java_int('RING_HEADER_SIZE'))
        for rust, java in [('OFF_MAGIC', 'RING_MAGIC_OFFSET'), ('OFF_VERSION', 'RING_VERSION_OFFSET'),
                           ('OFF_EVENT_SIZE', 'RING_EVENT_SIZE_OFFSET'), ('OFF_CAPACITY', 'RING_CAPACITY_OFFSET'),
                           ('OFF_WRITE_SEQ', 'RING_WRITE_SEQ_OFFSET'), ('OFF_GENERATION', 'RING_GENERATION_OFFSET'),
                           ('OFF_SNAP_SEQ', 'RING_SNAPSHOT_SEQ_OFFSET'), ('OFF_SNAP_BUTTONS', 'RING_SNAPSHOT_BUTTONS_OFFSET'),
                           ('OFF_SNAP_AXES', 'RING_SNAPSHOT_AXES_OFFSET')]:
            self.assertEqual(rust_int(rust), java_int(java), rust)

    def test_snapshot_order_matches_both_writers(self):
        m = re.search(r'BUTTON_MAP = \{([^}]*)\};', WRITER.read_text())
        java_buttons = [EVDEV[t.strip()] for t in m.group(1).split(',') if t.strip()]
        self.assertEqual(rust_list('SNAP_BUTTON_CODES'), java_buttons)
        self.assertEqual(rust_list('SNAP_BUTTON_CODES'), cpp_list('kSnapshotButtons'))
        self.assertEqual(rust_list('SNAP_AXIS_CODES'), cpp_list('kSnapshotAxisCodes'))
        # writeSnapshotLocked: X Y RX RY, then the right trigger (GAS) before the left (BRAKE), then the hat
        text = WRITER.read_text()
        body = text[text.index('private void writeSnapshotLocked'):]
        order = re.findall(r'RING_SNAPSHOT_AXES_OFFSET(?: \+ (\d+))?, clampShort\(this\.(\w+)\)', body)[:8]
        self.assertEqual([n for _, n in order], ['prevThumbLX', 'prevThumbLY', 'prevThumbRX', 'prevThumbRY',
                                                  'prevTriggerR', 'prevTriggerL', 'prevHatX', 'prevHatY'])

    def test_uinput_description_follows_the_events(self):
        cpp = FAKEINPUT.read_text()
        self.assertIn('UINPUT_FILE_SIZE = FAKE_INPUT_RING_SIZE + sizeof(UinputDescription)', cpp)
        self.assertEqual(rust_int('DESC_MAGIC'), int(re.search(r'UINPUT_DESCRIPTION_MAGIC = (0x[0-9a-fA-F]+);', cpp).group(1), 16))
        self.assertEqual(rust_int('UINPUT_FIRST'), int(re.search(r'UINPUT_EVENT_BASE = (\d+);', cpp).group(1)))
        self.assertEqual(rust_int('UINPUT_LAST'), int(re.search(r'UINPUT_EVENT_LIMIT = (\d+);', cpp).group(1)) - 1)
        fields = re.search(r'struct UinputDescription \{(.*?)\};', cpp, re.S).group(1)
        self.assertEqual([re.search(r'(\w+)\s*[\[;]', l).group(1) for l in fields.strip().splitlines()],
                         ['magic', 'owner_pid', 'id', 'ff_effects_max', 'name', 'phys', 'evbits', 'keybits', 'absbits',
                          'ffbits', 'absinfo'], 'the field order ring.rs D_* offsets assume')
        # with Linux's EV_MAX 0x1f, KEY_MAX 0x2ff, ABS_MAX 0x3f, FF_MAX 0x7f, UINPUT_MAX_NAME_SIZE 80
        self.assertEqual((rust_int('D_NAME'), rust_int('D_EVBITS'), rust_int('D_KEYBITS'), rust_int('D_ABSBITS'),
                          rust_int('D_ABSINFO'), rust_int('DESC_SIZE')), (20, 164, 168, 264, 288, 1824))


if __name__ == '__main__':
    unittest.main()
