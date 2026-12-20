import json
import unittest

from endurance_report import assembly, summarize


class EnduranceReportTest(unittest.TestCase):
    def setUp(self):
        sample = {
            "voice": "system",
            "interactive": False,
            "held": True,
            "arm64": False,
            "plugged": 0,
            "pss_kb": 5000,
            "level": 95,
            "charge_uah": 9000,
            "temp_deci_c": 320,
            "thermal": 0,
            "underruns": -1,
        }
        self.rows = [
            dict(sample, time_ms=0, completed=0),
            {"time_ms": 1000, "event": "start", "id": "s1:1"},
            {"time_ms": 6000, "event": "done", "id": "s1:1"},
            {"time_ms": 6200, "event": "start", "id": "s1:2"},
            {"time_ms": 12000, "event": "done", "id": "s1:2"},
            {"time_ms": 13500, "event": "start", "id": "s1:3"},
            dict(sample, time_ms=15000, completed=2, pss_kb=5600, level=94),
        ]

    def report(self):
        return summarize("\n".join(map(json.dumps, self.rows)), 15)

    def test_counts_only_complete_intervals(self):
        summary = self.report()
        self.assertEqual(summary["gap_p95_ms"], 1500)
        self.assertEqual(summary["gaps_over_1s"], 1)
        self.assertEqual(summary["completed"], 2)
        self.assertEqual(summary["pss_last_kb"], 5600)
        self.assertEqual(summary["level"], [95, 94])

    def test_rejects_incomplete_or_incomparable_sessions(self):
        for change in (
            {"time_ms": 14999},
            {"completed": 3},
            {"interactive": True},
            {"held": False},
            {"plugged": 1},
            {"arm64": True},
            {"voice": "piper"},
        ):
            with self.subTest(change=change), self.assertRaises(ValueError):
                rows = self.rows[:-1] + [self.rows[-1] | change]
                summarize("\n".join(map(json.dumps, rows)), 15)

    def test_dropped_completion_fails(self):
        del self.rows[2]
        with self.assertRaises(ValueError):
            self.report()

    def test_assembly_requires_equal_work_and_alternating_pairs(self):
        sample = {
            "arm64": False,
            "interactive": False,
            "plugged": 0,
            "charge_uah": 10000,
        }
        rows = [
            {
                "pair": i // 2 + 1,
                "native": i % 4 in (1, 2),
                "loops": 1,
                "samples": 3600000,
                "duration_ms": 150000,
                "cpu_ms": 55,
                "elapsed_ms": 64,
                "thread_ns": 50000000,
                "before": sample,
                "after": sample | {"charge_uah": 9900 - i},
            }
            for i in range(10)
        ]

        def report():
            return assembly("\n".join(map(json.dumps, rows)))

        self.assertEqual(report()["kotlin"]["drain_uah"]["median"], 104)
        self.assertEqual(report()["native"]["drain_uah"]["median"], 105)
        for charge in (-2147483648, 0, 10001):
            rows[0]["after"]["charge_uah"] = charge
            self.assertIsNone(report()["kotlin"]["drain_uah"])
        rows[0]["after"]["charge_uah"] = 9900
        for change in (
            {"native": True},
            {"samples": 0},
            {"loops": 2},
            {"after": sample | {"plugged": 1}},
        ):
            first = rows[0]
            rows[0] = first | change
            with self.assertRaises(ValueError):
                report()
            rows[0] = first
        rows.pop()
        with self.assertRaises(ValueError):
            report()
