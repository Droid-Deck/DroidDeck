import unittest

from live import intervals


class LayerTests(unittest.TestCase):
    def test_overlap_and_pending_fences(self):
        self.assertEqual(
            intervals(
                [
                    "1.0 1.0",
                    "8333333",
                    "0 10 0",
                    "0 20 0",
                    "2.0 1.1",
                    "0 20 0",
                    "0 40 0",
                    "0 9223372036854775807 0",
                    "3.0 1.2",
                    "0 40 0",
                    "0 70 0",
                    "0 0 0",
                ]
            ),
            [20, 30],
        )

    def test_reject_partial_stalled_or_wrapped_trace(self):
        for tail in [[], ["2 2"], ["2 2", "0 1 0"], ["2 2", "0 5 0"]]:
            with self.subTest(tail=tail), self.assertRaises(ValueError):
                intervals(["1 1", "0 1 0"] + tail)
