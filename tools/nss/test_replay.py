import tempfile
import unittest
from pathlib import Path

import numpy as np

from odin import times
from replay import lut, raw


class ReplayTests(unittest.TestCase):
    def test_every_phase_selects_nine_unique_taps(self):
        for row in range(2):
            for col in range(2):
                table = lut(row, col).numpy()[0]
                for tile in range(4):
                    dy, dx, index = table[3:, tile]
                    self.assertEqual(len(set(index)), 9)
                    np.testing.assert_array_equal(index, (dx + 2) * 6 + dy + 2)
                    np.testing.assert_array_equal((tile // 2 + dy) % 2, row)
                    np.testing.assert_array_equal((tile % 2 + dx) % 2, col)

    def test_nchw_and_invalid_results(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "out.raw"
            np.arange(8, dtype="f").tofile(path)
            self.assertEqual(raw(path, 2, 2, 2)[0, 1, 0, 0], 4)
            with self.assertRaises(ValueError):
                raw(path, 2, 2, 3)
            np.array([np.nan], dtype="f").tofile(path)
            with self.assertRaises(ValueError):
                raw(path, 1, 1, 1)

    def test_only_graph_calls(self):
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "profile.csv"
            path.write_text(
                "1,INIT,50,US,NETRUN,ROOT,init\n"
                "2,EXECUTE,34,US,NETRUN,ROOT,Graph 0\n"
                "2,EXECUTE,28,US,BACKEND,ROOT,RPC\n"
                "2,EXECUTE,8,COUNT,BACKEND,ROOT,threads\n"
            )
            self.assertEqual(times(path), [34])
