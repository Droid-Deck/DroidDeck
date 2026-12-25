import importlib.util
from pathlib import Path
import tempfile
import unittest

SCRIPT = Path(__file__).resolve().parents[1] / "bionic-runtime/ntdll-cmdline.py"
spec = importlib.util.spec_from_file_location("ntdll_cmdline", SCRIPT)
step = importlib.util.module_from_spec(spec)
spec.loader.exec_module(step)


class NtdllCommandLineTest(unittest.TestCase):
    def patch(self, data):
        with tempfile.TemporaryDirectory() as folder:
            path = Path(folder) / "ntdll.so"
            path.write_bytes(data)
            step.main(path)
            return path.read_bytes()

    def test_replaces_the_place_once_and_keeps_the_rest(self):
        once = self.patch(b"head" + step.OLD + b"tail")
        self.assertEqual(b"head" + step.NEW + b"tail", once)
        self.assertEqual(once, self.patch(once))

    def test_a_layer_without_the_known_place_fails_the_build(self):
        for data in (b"another build", step.OLD + step.OLD, step.OLD + step.NEW):
            with self.assertRaises(SystemExit):
                self.patch(data)


if __name__ == "__main__":
    unittest.main()
