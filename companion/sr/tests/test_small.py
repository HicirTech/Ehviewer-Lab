import unittest

import numpy as np
from PIL import Image

from app import small
from app.gles import GlesError
from app.server import MODELS_DIR, SHADERS_DIR
from test_upscale import page


def difference(one, other):
    return np.abs(one.astype(int) - other.astype(int)).max()


def picture(name):
    return np.asarray(Image.open(SHADERS_DIR / name).convert("RGB"))


class BandsTest(unittest.TestCase):
    def test_every_row_counts_once_and_far_enough_from_a_cut(self):
        for height in (1, small.BAND - 1, small.BAND, small.BAND + 1, 1810, 12000):
            with self.subTest(height=height):
                covered = 0
                for top, first, end in small.bands(height):
                    bottom = top + min(small.BAND, height)
                    self.assertEqual(covered, first)
                    self.assertGreater(end, first)
                    self.assertTrue(top == 0 or first - top >= small.MARGIN)
                    self.assertTrue(bottom == height or bottom - end >= small.MARGIN)
                    covered = end
                self.assertEqual(height, covered)


class DoublerTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.doublers = {"cpu": small.CpuDoubler(MODELS_DIR)}
        try:
            cls.doublers["gpu"] = small.GpuDoubler(SHADERS_DIR)
        except GlesError:
            pass  # No GPU here: the CPU is all there is to test.

    def test_the_result_is_the_stored_one(self):
        for name, doubler in self.doublers.items():
            with self.subTest(name):
                result = doubler.upscale(picture("check-page.png"), 2)

                self.assertLessEqual(difference(result, picture("check-result.png")), 2)

    def test_cuts_leave_no_seams(self):
        rgb = page(700, 300)
        for name, doubler in self.doublers.items():
            with self.subTest(name):
                whole, lower = doubler.upscale(rgb, 2), doubler.upscale(rgb[100:], 2)

                self.assertEqual((1400, 600, 3), whole.shape)
                self.assertLessEqual(difference(whole[200 + 16:], lower[16:]), 1)

    def test_only_doubling_is_offered(self):
        for name, doubler in self.doublers.items():
            with self.subTest(name), self.assertRaises(ValueError):
                doubler.upscale(page(10, 10), 3)


class OpenSmallTest(unittest.TestCase):
    def test_without_a_usable_gpu_it_runs_on_the_cpu(self):
        original = small.GpuDoubler
        self.addCleanup(setattr, small, "GpuDoubler", original)

        def refuse(shaders_dir):
            raise GlesError("no hardware GPU")

        small.GpuDoubler = refuse
        with self.assertLogs("sr", "WARNING"):
            self.assertEqual("cpu", small.open_small(SHADERS_DIR, MODELS_DIR).device)


if __name__ == "__main__":
    unittest.main()
