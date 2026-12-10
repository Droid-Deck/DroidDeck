from importlib.machinery import SourceFileLoader
from importlib.util import module_from_spec, spec_from_loader
from pathlib import Path
import unittest

SNAPD = Path(__file__).resolve().parents[1] / "linuxfs/overlay/usr/local/bin/droiddeck-snapd"


def load():
    loader = SourceFileLoader("droiddeck_snapd", str(SNAPD))
    module = module_from_spec(spec_from_loader(loader.name, loader))
    loader.exec_module(module)
    return module


class DroidDeckSnapdFindTest(unittest.TestCase):
    def setUp(self):
        self.snapd = load()
        self.asked = []
        self.snapd.store_get = lambda path, params=None: self.asked.append((path, dict(params or {}))) or {"results": []}
        self.snapd.load_state = lambda: {"snaps": {}}

    def test_a_common_id_lookup_asks_the_store_for_that_id_only(self):
        self.snapd.find("", None, False, "org.kde.kate.desktop")
        path, params = self.asked[-1]
        self.assertEqual("/snaps/find", path)
        self.assertEqual("org.kde.kate.desktop", params["common-id"])
        self.assertNotIn("featured", params)
        self.assertNotIn("q", params)

    def test_featured_and_text_searches_are_unchanged(self):
        self.snapd.find("", None)
        self.assertEqual("true", self.asked[-1][1]["featured"])
        self.assertNotIn("common-id", self.asked[-1][1])
        self.snapd.find("vlc")
        self.assertEqual("vlc", self.asked[-1][1]["q"])
        self.assertNotIn("featured", self.asked[-1][1])


if __name__ == "__main__":
    unittest.main()
