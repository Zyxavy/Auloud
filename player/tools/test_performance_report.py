import json
import unittest

from performance_report import MARKER, summarize


def capture(rows):
    return "\n".join([*(MARKER + json.dumps(row) for row in rows), "OK (2 tests)"])


class PerformanceReportTest(unittest.TestCase):
    def setUp(self):
        self.rows = []
        for trial in range(1, 6):
            for fmt, chapters in [("epub", 21), ("pdf", 2)]:
                self.rows.append(
                    {
                        "trial": trial,
                        "format": fmt,
                        "chapters": chapters,
                        "count": 21,
                        "first_ms": trial,
                        "complete_ms": 8,
                        "reopen_ms": 1,
                        "pss_start_kb": 100,
                        "pss_peak_kb": 150,
                        "samples": 2,
                    }
                )
            starts = [10 + trial + i * (100 + trial) for i in range(8)]
            self.rows.append(
                {
                    "trial": trial,
                    "format": "speech",
                    "voice": "offline",
                    "starts_ms": starts,
                    "ends_ms": [t + 100 for t in starts],
                }
            )

    def test_real_trial_groups_and_pooled_gaps(self):
        self.rows[-1]["starts_ms"][-1] += 40
        report = summarize(capture(self.rows), 5, 21)
        self.assertEqual(report["epub"]["first_ms"], {"min": 1, "median": 3, "max": 5})
        self.assertEqual(report["speech"]["first_callback_ms"]["median"], 13)
        self.assertEqual(report["speech"]["callback_gaps"], 35)
        self.assertEqual(report["speech"]["gap_p95_ms"], 5)

    def test_android_runner_prefixes_first_measurement_with_class(self):
        output = "app.auloud.player.ingest.ImportBaselineTest:" + capture(self.rows)
        self.assertEqual(summarize(output, 5, 21)["epub"]["first_ms"]["min"], 1)

    def test_reject_failed_duplicate_or_missing_trials(self):
        for output in [
            capture(self.rows).replace("OK (2 tests)", "FAILURES!!!"),
            capture(self.rows + self.rows[:1]),
            capture(self.rows[:-1]),
        ]:
            with self.assertRaises(ValueError):
                summarize(output, 5, 21)

    def test_inconsistent_measurements(self):
        for index, change in [
            (0, {"first_ms": 10}),
            (0, {"pss_peak_kb": 10}),
            (1, {"chapters": 1}),
            (2, {"voice": "another"}),
            (2, {"ends_ms": [10] * 8}),
            (2, {"starts_ms": []}),
        ]:
            rows = self.rows.copy()
            rows[index] = rows[index] | change
            with self.assertRaises(ValueError):
                summarize(capture(rows), 5, 21)
