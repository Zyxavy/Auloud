import shutil
import unittest

from codec_baseline import benchmark


class CodecBaselineTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires FFmpeg")
    def test_five_pairs_for_each_codec_and_source_option(self):
        rows = benchmark(seconds=3, source_bytes=65536)["rows"]
        self.assertEqual(len(rows), 10)
        for bare, full in zip(rows[::2], rows[1::2], strict=True):
            self.assertFalse(bare["source"])
            self.assertTrue(full["source"])
            self.assertEqual(bare["audio_bytes"], full["audio_bytes"])
            self.assertGreater(full["zip_bytes"] - bare["zip_bytes"], 65536)
            for row in (bare, full):
                self.assertEqual(len(row["transfer_ms"]), 5)
                self.assertGreater(min(row["transfer_ms"]), 0)
                self.assertEqual(row["median_ms"], sorted(row["transfer_ms"])[2])
        self.assertLess(rows[4]["audio_bytes"], rows[2]["audio_bytes"])

    def test_invalid_duration(self):
        with self.assertRaises(ValueError):
            benchmark(seconds=0)
