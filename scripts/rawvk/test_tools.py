import os
import sys
import struct
import tempfile
import unittest
import importlib.util

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def load_module(name, rel):
    spec = importlib.util.spec_from_file_location(name, os.path.join(ROOT, rel))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class ScriptTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.parity = load_module("parity", "scripts/rawvk/parity.py")
        cls.logcheck = load_module("check_vvl_log", "scripts/rawvk/check_vvl_log.py")

    def test_parity_identical(self):
        rgba = bytes([10, 20, 30, 255] * 4)
        depth = struct.pack("<4f", 0.5, 0.5, 0.5, 0.5)
        m = self.parity.compare(rgba, depth, rgba, depth, 2e-4, 10)
        self.assertEqual(m["bothNonZero"], 4)
        self.assertEqual(m["closeDepth"], 4)
        self.assertEqual(m["sameColor"], 4)
        self.assertEqual(m["depthMismatchRatio"], 0.0)

    def test_parity_detects_mismatch(self):
        rgba = bytes([10, 20, 30, 255] * 4)
        other = bytes([100, 20, 30, 255] * 4)
        depth = struct.pack("<4f", 0.5, 0.5, 0.5, 0.5)
        depth2 = struct.pack("<4f", 0.25, 0.25, 0.25, 0.25)
        m = self.parity.compare(rgba, depth, other, depth2, 2e-4, 10)
        self.assertEqual(m["closeDepth"], 0)
        self.assertEqual(m["depthMismatchRatio"], 1.0)

    def test_log_checker_known_vuid(self):
        with tempfile.NamedTemporaryFile("w", suffix=".log", delete=False) as f:
            f.write("VUID-VkBufferCopy-size-01988\nEnabling Vulkan validation layers\n")
            path = f.name
        try:
            old = sys.argv
            sys.argv = ["check_vvl_log.py", path, "--require-vvl"]
            try:
                self.assertEqual(self.logcheck.main(), 0)
            finally:
                sys.argv = old
        finally:
            os.unlink(path)


if __name__ == "__main__":
    unittest.main()
