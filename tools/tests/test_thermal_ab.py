import importlib.util
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("thermal_ab", os.path.join(HERE, "..", "thermal_ab", "thermal_ab.py"))
thermal_ab = importlib.util.module_from_spec(spec)
spec.loader.exec_module(thermal_ab)


class SummaryTest(unittest.TestCase):
    def test_summary_skips_the_first_row_and_averages_the_rest(self):
        rows = [
            "t,cpu_temp,gpu_temp,xo_temp,batt_temp,f_0,f_7,gpu_mhz,gpu_busy,cpu_util,gpu_thermal_lvl",
            "1,99000,99000,99000,300,1000000,2000000,401,0,999,0",
            "2,60000,50000,40000,300,1000000,2000000,401,10,30,0",
            "3,62000,52000,42000,300,1000000,2000000,401,20,40,0",
        ]
        with tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False) as f:
            f.write("\n".join(rows) + "\n")
        try:
            text = thermal_ab.summarise(f.name)
        finally:
            os.unlink(f.name)
        self.assertIn("cpu 60.0->62.0 (avg 61.0, max 62.0)", text)
        self.assertIn("load 35%", text)
        self.assertIn("clocks 1000/2000 MHz", text)
        self.assertIn("busy 15%", text)


if __name__ == "__main__":
    unittest.main()
