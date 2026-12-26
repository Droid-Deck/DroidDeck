import sys
from pathlib import Path
import unittest

TOOLS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(TOOLS / "tests"))

from test_droiddeckctl import FakeAdbTest


class DriverCommandTest(FakeAdbTest):
    def test_show_asks_the_driver_command(self):
        self.configure({"driver": {"ok": True, "command": "driver", "mode": "mix",
                                   "android": [], "linux": [{"id": "", "detail": "builtin", "selected": True}],
                                   "session": {"running": False}}})
        code, out = self.run_ctl("driver", "show")
        self.assertEqual(0, code, out)
        self.assertEqual("mix", out["mode"])
        self.assertEqual([{"op": "show"}], [c["request"] for c in self.calls("driver")])

    def test_select_sends_the_id_and_side(self):
        self.configure({"driver": {"ok": True, "selectedNow": {}}})
        code, out = self.run_ctl("driver", "select", "Turnip-Duo-v9.9", "--side", "linux")
        self.assertEqual(0, code, out)
        self.assertEqual([{"op": "select", "id": "Turnip-Duo-v9.9", "side": "linux"}],
                         [c["request"] for c in self.calls("driver")])

    def test_select_defaults_the_side_to_linux(self):
        self.configure({"driver": {"ok": True, "selectedNow": {}}})
        code, out = self.run_ctl("driver", "select", "no-such")
        self.assertEqual(0, code, out)
        self.assertEqual([{"op": "select", "id": "no-such", "side": "linux"}],
                         [c["request"] for c in self.calls("driver")])

    def test_select_passes_the_android_side(self):
        self.configure({"driver": {"ok": True, "selectedNow": {}}})
        code, out = self.run_ctl("driver", "select", "no-such", "--side", "android")
        self.assertEqual(0, code, out)
        self.assertEqual([{"op": "select", "id": "no-such", "side": "android"}],
                         [c["request"] for c in self.calls("driver")])

    def test_a_provider_error_is_reported_with_its_code(self):
        self.configure({"driver": {"ok": False, "error": {"code": "DRIVER_NOT_FOUND",
                                                          "message": "no such driver; list them with `droiddeckctl driver show`"}}})
        code, out = self.run_ctl("driver", "select", "no-such")
        self.assertNotEqual(0, code)
        self.assertEqual("DRIVER_NOT_FOUND", out["error"]["code"])


if __name__ == "__main__":
    unittest.main()
