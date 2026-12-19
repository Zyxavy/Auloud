import unittest

from stream_benchmark import schedule, summarize


def trial(pack, number):
    start = [100 * number]
    gaps = list(range(7 * (number - 1), 7 * number))
    for gap in gaps:
        start.append(start[-1] + 100 + gap)
    return {
        "pack": pack,
        "trial": number,
        "lines": list(range(8)),
        "starts_ms": start,
        "ends_ms": [v + 100 for v in start],
        "first_ms": start[0],
        "gaps_ms": gaps,
        "pss_peak_kb": 200,
        "pss_start_kb": 100,
        "underruns": number,
        "peak_buffer_bytes": 500,
        "stop_ms": 1,
        "restart_ms": 200,
        "interactive_start": False,
        "interactive_end": number == 1,
    }


class StreamBenchmarkTest(unittest.TestCase):
    def test_nearest_rank_across_all_gaps(self):
        rows = [trial(p, n) for p, n in schedule()]
        result = summarize(rows)["piper"]
        self.assertEqual(result["p95_gap_ms"], 33)
        self.assertEqual(result["max_gap_ms"], 34)
        self.assertEqual(result["first_ms"], [300, 100, 500])
        self.assertEqual(result["underruns"], 15)
        self.assertEqual(result["screen_off_at_both_ends"], 4)

    def test_rejects_missing_out_of_order_and_mismatched_results(self):
        rows = [trial(p, n) for p, n in schedule()]
        for bad in [rows[:-1], rows[::-1], rows[:1] + rows[:1] + rows[2:]]:
            with self.assertRaises(ValueError):
                summarize(bad)
        for change in (
            {"lines": []},
            {"gaps_ms": [0] * 7},
            {"first_ms": -1},
            {"pss_start_kb": -1},
        ):
            with self.assertRaises(ValueError):
                summarize([rows[0] | change] + rows[1:])
