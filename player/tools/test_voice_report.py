import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from voice_report import summarize


def make_trial(trial, pack="nano-int8", threads=2, calls=None, **overrides):
    default_calls = [
        {"voice": v, "ms": ms, "samples": n, "hz": 24000}
        for v, ms, n in [
            ("a", 100.0 * trial + 300.0, 24000),
            ("a", 500.0, 24000),
            ("b", 3000.0, 72000),
            ("b", 1000.0, 24000),
            ("a", 1000.0 * trial, 24000),
        ]
    ]
    return {
        "pack": pack,
        "threads": threads,
        "trial": trial,
        "load_ms": 100.0 * trial,
        "pss_start_kb": 100,
        "pss_peak_kb": 150 + 50 * trial,
        "pss_after_kb": 120,
        "thermal_start": 0,
        "thermal_end": 1,
        "calls": calls or default_calls,
    } | overrides


def to_jsonl(rows):
    return "\n".join(json.dumps(r) for r in rows)


class VoiceReportTest(unittest.TestCase):
    def test_metrics_ratio_of_sums_halves_and_voice_switches(self):
        report = summarize(to_jsonl([make_trial(t) for t in (3, 1, 2)]), 3)
        g = report["groups"][0]
        self.assertEqual(g["load_ms"], {"median": 200.0, "min": 100.0, "max": 300.0})
        self.assertEqual(
            g["first_complete_pcm_ms"], {"median": 500.0, "min": 400.0, "max": 600.0}
        )
        self.assertEqual(g["pss_peak_kb"], {"median": 250, "min": 200, "max": 300})
        self.assertAlmostEqual(g["warm_speed_x"]["median"], 6.0 / 6.5)
        self.assertAlmostEqual(g["warm_speed_x"]["min"], 6.0 / 7.5)
        self.assertAlmostEqual(g["warm_speed_x"]["max"], 6.0 / 5.5)
        self.assertIsNone(g["first_half_warm_speed_x"])
        self.assertIsNone(g["last_half_warm_speed_x"])
        self.assertEqual(g["first_minus_repeat_ms"]["median"], -1750)
        self.assertEqual(
            g["same_voice_ms"], {"median": 750.0, "min": 500.0, "max": 1000.0}
        )
        self.assertEqual(
            g["changed_voice_ms"], {"median": 3000.0, "min": 1000.0, "max": 3000.0}
        )

    def test_groups_by_pack_threads_single_voice_and_unknown_thermal(self):
        odd = [
            {"voice": "p1", "ms": m, "samples": 1000, "hz": 1000}
            for m in (300, 250, 999, 500)
        ]
        specs = [
            {"pack": "nano-int8", "threads": 1},
            {"pack": "nano-int8", "threads": 2},
            {"pack": "system", "threads": 0, "thermal_start": -1, "thermal_end": -1},
            {"pack": "piper", "threads": 2, "calls": odd, "load_ms": 50.0},
        ]
        rows = [make_trial(t, **s) for s in specs for t in (1, 2)]
        groups = summarize(to_jsonl(rows), 2)["groups"]
        expected_keys = [
            ("nano-int8", 1),
            ("nano-int8", 2),
            ("piper", 2),
            ("system", 0),
        ]
        self.assertEqual([(g["pack"], g["threads"]) for g in groups], expected_keys)
        self.assertIsNone(groups[2]["changed_voice_ms"])
        self.assertIsNone(groups[2]["first_half_warm_speed_x"])
        self.assertIsNone(groups[2]["last_half_warm_speed_x"])
        self.assertEqual(
            (groups[3]["thermal_start"], groups[3]["thermal_end"]), (None, None)
        )

    def test_rejects_incomplete_duplicate_mismatched_and_invalid(self):
        base = [make_trial(1), make_trial(2)]
        bad = [
            ("", 2),
            ("{bad", 2),
            ("[]", 2),
            (to_jsonl(base), 0),
            (to_jsonl(base[:1]), 2),
            (to_jsonl(base + base[:1]), 2),
            (to_jsonl([make_trial(1), make_trial(3)]), 2),
            (
                to_jsonl(
                    [
                        make_trial(1),
                        {k: v for k, v in make_trial(2).items() if k != "pack"},
                    ]
                ),
                2,
            ),
        ]
        for change in [
            {"calls": make_trial(2)["calls"][:2]},
            {"threads": 0},
            {"threads": 5},
            {"threads": True},
            {"pack": "system", "threads": 1},
            {"pack": "piper", "threads": 1},
            {"load_ms": 0.0},
            {"load_ms": 9999.0},
            {"pss_peak_kb": 90},
            {"pss_after_kb": 0},
            {"thermal_start": -2},
            {"pack": []},
        ]:
            bad.append((to_jsonl([make_trial(1), make_trial(2, **change)]), 2))
        for mod in (
            {"voice": "z"},
            {"hz": 16000},
            {"ms": 0.0},
            {"samples": 0},
            {"hz": 0},
        ):
            t2 = make_trial(2)
            t2["calls"][1] = t2["calls"][1] | mod
            bad.append((to_jsonl([make_trial(1), t2]), 2))
        for raw, trials in bad:
            with self.assertRaises(ValueError):
                summarize(raw, trials)

    def test_varied_halves_use_all_calls_and_require_fresh_paired_text(self):
        calls = [
            {"voice": "a", "ms": ms, "samples": 1000, "hz": 1000}
            for ms in [500] + [250] * 24 + [500] * 24
        ]
        rows = [
            make_trial(t, calls=calls, threads=n, lines=[f"{t}-{i}" for i in range(48)])
            for t in (1, 2)
            for n in (1, 2)
        ]
        g = summarize(to_jsonl(rows), 2)["groups"][0]
        self.assertEqual(g["first_half_warm_speed_x"]["median"], 4.0)
        self.assertEqual(g["last_half_warm_speed_x"]["median"], 2.0)
        self.assertIsNone(g["first_minus_repeat_ms"])
        rows[2]["lines"] = rows[0]["lines"]
        with self.assertRaisesRegex(ValueError, "Mismatched passages"):
            summarize(to_jsonl(rows), 2)
        rows[3]["lines"] = rows[0]["lines"]
        with self.assertRaisesRegex(ValueError, "repeated passages"):
            summarize(to_jsonl(rows), 2)

    def test_cli_outputs_json(self):
        script = Path(__file__).with_name("voice_report.py")
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "run.jsonl"
            path.write_text(to_jsonl([make_trial(1), make_trial(2)]), encoding="utf-8")
            cmd = [sys.executable, str(script), str(path), "--trials", "2"]
            data = json.loads(subprocess.check_output(cmd, text=True))
            self.assertEqual(
                (data["trials"], data["groups"][0]["pack"]), (2, "nano-int8")
            )
