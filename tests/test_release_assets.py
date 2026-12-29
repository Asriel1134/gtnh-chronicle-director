"""Release tag contract; no network or publication."""
import sys
from pathlib import Path
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "tools"))
from release_assets import check_tag, source_version

class ReleaseTagTests(unittest.TestCase):
    def test_current_version(self):
        check_tag("v" + source_version(), source_version())
    def test_valid(self):
        check_tag("v1.2.3", "1.2.3")
        check_tag("v0.0.0", "0.0.0")
    def test_mismatch(self):
        with self.assertRaises(ValueError):
            check_tag("v1.2.4", "1.2.3")
    def test_malformed(self):
        for tag in ["1.2.3", "v01.2.3", "v1.2", "v1.2.3-beta", "v1.2.3+dev", "v1.2.3\n", "v1.2.3; echo bad"]:
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                check_tag(tag, "1.2.3")

if __name__ == "__main__":
    unittest.main()
