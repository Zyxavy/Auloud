import tempfile
import unittest
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile

from package_trial import ACTIVITY, inspect_apk, launch_time


class PackageTrialTest(unittest.TestCase):
    def test_launch_requires_expected_activity_and_state(self):
        output = f"Status: ok\nLaunchState: COLD\nActivity: {ACTIVITY}\nTotalTime: 610\n"
        self.assertEqual(launch_time(output, "COLD"), 610)
        for invalid in (
            output.replace("COLD", "HOT"),
            output.replace(ACTIVITY, "other/Activity"),
            output.replace("ok", "timeout"),
            output.replace("610", "0"),
            output.split("TotalTime")[0],
        ):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                launch_time(invalid, "COLD")

    def test_footprint_counts_only_target_resources_and_native_libraries(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "sample.apk"
            with ZipFile(path, "w") as apk:
                apk.writestr("org/bouncycastle/other", b"ignored")
                apk.writestr("org/bouncycastle/pqc/table", b"data")
                apk.writestr("lib/arm64-v8a/test.so", bytes(500), ZIP_DEFLATED)
                apk.writestr("lib/armeabi-v7a/test.so", bytes(300))
            with self.assertRaises(ValueError):
                inspect_apk(path)
            with ZipFile(path, "a") as apk:
                apk.writestr("assets/dexopt/baseline.prof", b"profile")
            report = inspect_apk(path)
            self.assertEqual(report["abis"], ["arm64-v8a", "armeabi-v7a"])
            self.assertEqual(report["table_bytes"], 4)
            self.assertEqual(report["native_raw_bytes"], 800)
            self.assertLess(report["native_apk_bytes"], 800)
            self.assertEqual(report["profile_bytes"], 7)
