import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from adaptive_capacity import midpoint, next_higher, rounded_rate


class AdaptiveCapacityTest(unittest.TestCase):

    def test_growth_is_rounded_and_always_advances(self):
        self.assertEqual(rounded_rate(153, 100), 200)
        self.assertEqual(next_higher(100, 1.01, 100), 200)
        self.assertEqual(next_higher(1000, 1.4, 100), 1400)

    def test_midpoint_stays_inside_wide_interval(self):
        self.assertEqual(midpoint(1000, 1600, 100), 1300)


if __name__ == "__main__":
    unittest.main()
