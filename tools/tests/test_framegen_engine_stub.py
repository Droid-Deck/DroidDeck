"""The stand-in engine of a standalone compositor build defines every function of the engine's C interface."""
from pathlib import Path
import re
import unittest

SOURCE = Path(__file__).resolve().parents[2] / 'app/src/main/cpp/waylandcomp/src'


def declared(header):
    return set(re.findall(r'^[^\n(#/]*?\b(fge_\w+)\(', header, re.M))


def defined(source):
    return set(re.findall(r'^[^\n(#/;]*?\b(fge_\w+)\([^;{]*\)\s*\{', source, re.M))


class FramegenEngineStubTest(unittest.TestCase):
    def test_stub_and_engine_define_the_whole_interface(self):
        names = declared((SOURCE / 'framegen_engine.h').read_text())
        self.assertIn('fge_configure', names)
        self.assertIn('fge_lsfg_npu_frame', names)
        for file in ('framegen_engine_stub.c', 'framegen_engine.cpp'):
            self.assertEqual(set(), names - defined((SOURCE / file).read_text()), file)

    def test_the_bridge_calls_only_the_interface(self):
        names = declared((SOURCE / 'framegen_engine.h').read_text())
        called = set(re.findall(r'\b(fge_\w+)\(', (SOURCE / 'framegen_bridge.c').read_text()))
        self.assertEqual(set(), called - names)


if __name__ == '__main__':
    unittest.main()
