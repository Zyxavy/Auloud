import json
import math
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

from discovery_report import (
    DEFAULT_COUNTS,
    DEFAULT_FORMATS,
    DEFAULT_PAIRS,
    MARKER,
    RECORD_KEYS,
    parse_records,
    summarize,
    summarize_records,
)


def make_row(fmt, count, pair, order, side, **overrides):
    chapters = count if fmt == "epub" else math.ceil(count / 20)
    scale = count // 20
    eager = side == "eager"
    first_ms = (20.0 if eager else 5.0) * scale + pair
    complete_ms = (22.0 if eager else 23.0) * scale + pair
    split_ms = 4.0 * scale + 0.5 * pair
    tag_ms = 2.0 * scale + 0.25 * pair
    split_tag_ms = split_ms + tag_ms + 0.5
    first_split_tag_ms = (split_ms + tag_ms) / chapters
    pss_start_kb = 100_000 + 100 * pair
    pss_peak_kb = pss_start_kb + (8_000 if eager else 5_000) * scale
    return {
        "benchmark": "discovery",
        "format": fmt,
        "side": side,
        "pair": pair,
        "order": order,
        "count": count,
        "chapters": chapters,
        "words": 1_000 * count,
        "sentences": 80 * count,
        "dialogue_sentences": 20 * count,
        "first_ms": first_ms,
        "complete_ms": complete_ms,
        "split_ms": split_ms,
        "tag_ms": tag_ms,
        "split_tag_ms": split_tag_ms,
        "first_split_tag_ms": first_split_tag_ms,
        "pss_start_kb": pss_start_kb,
        "pss_peak_kb": pss_peak_kb,
        "samples": 3,
    } | overrides


def make_dataset(pairs=DEFAULT_PAIRS, formats=DEFAULT_FORMATS, counts=DEFAULT_COUNTS):
    rows = []
    for count in counts:
        for fmt in formats:
            for pair in range(1, pairs + 1):
                sides = ("eager", "lazy") if pair % 2 else ("lazy", "eager")
                for order, side in enumerate(sides, start=1):
                    rows.append(make_row(fmt, count, pair, order, side))
    return rows


def to_jsonl(rows):
    return "\n".join(json.dumps(r) for r in rows) + "\n"


def to_instrument_raw(rows, *, ok_line="OK (1 test)", code=-1, extra_lines=()):
    lines = [
        "INSTRUMENTATION_STATUS: class=app.auloud.player.ingest.DiscoveryBenchmarkTest",
        "INSTRUMENTATION_STATUS: current=1",
        "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
        "INSTRUMENTATION_STATUS: numtests=1",
        "INSTRUMENTATION_STATUS: stream=",
        "app.auloud.player.ingest.DiscoveryBenchmarkTest:",
        "INSTRUMENTATION_STATUS: test=pairedDiscoveryBenchmark",
        "INSTRUMENTATION_STATUS_CODE: 1",
    ]
    for row in rows:
        lines.append(MARKER + json.dumps(row, separators=(",", ":")))
        lines.append("INSTRUMENTATION_STATUS_CODE: 0")
    lines.extend(extra_lines)
    lines.extend(
        [
            "INSTRUMENTATION_STATUS: class=app.auloud.player.ingest.DiscoveryBenchmarkTest",
            "INSTRUMENTATION_STATUS: current=1",
            "INSTRUMENTATION_STATUS: id=AndroidJUnitRunner",
            "INSTRUMENTATION_STATUS: numtests=1",
            "INSTRUMENTATION_STATUS: stream=.",
            "INSTRUMENTATION_STATUS: test=pairedDiscoveryBenchmark",
            "INSTRUMENTATION_STATUS_CODE: 0",
            "INSTRUMENTATION_RESULT: stream=",
            "",
            "Time: 14.321",
            "",
        ]
    )
    if ok_line is not None:
        lines.append(ok_line)
    lines.extend(["", ""])
    if code is not None:
        lines.append(f"INSTRUMENTATION_CODE: {code}")
    return "\n".join(lines) + "\n"


class DiscoveryReportTest(unittest.TestCase):
    def test_parses_am_instrument_raw_output_and_summarizes_metrics(self):
        rows = make_dataset()
        for row in rows:
            if row["format"] == "pdf" and row["count"] == 20:
                if row["pair"] == 4:
                    row["first_ms"] = 12.0
                elif row["pair"] == 5 and row["side"] == "lazy":
                    row["first_ms"] = row["complete_ms"]
                    row["complete_ms"] += 5.0
        raw = "\ufeff" + to_instrument_raw(rows).replace("\n", "\r\n")
        report = summarize(raw)

        self.assertEqual(report["benchmark"], "discovery")
        self.assertEqual(report["pairs"], 5)
        self.assertEqual(report["formats"], ["epub", "pdf"])
        self.assertEqual(report["counts"], [20, 100])
        self.assertEqual(report["records"], 40)
        self.assertEqual(list(report["workloads"]), ["epub_20", "epub_100", "pdf_20", "pdf_100"])

        epub20 = report["workloads"]["epub_20"]
        self.assertEqual(
            (
                epub20["chapters"],
                epub20["words"],
                epub20["sentences"],
                epub20["dialogue_sentences"],
            ),
            (20, 20_000, 1_600, 400),
        )
        self.assertEqual(epub20["eager"]["first_ms"], {"median": 23.0, "min": 21.0, "max": 25.0})
        self.assertEqual(epub20["lazy"]["first_ms"], {"median": 8.0, "min": 6.0, "max": 10.0})
        self.assertEqual(epub20["eager"]["complete_ms"], {"median": 25.0, "min": 23.0, "max": 27.0})
        self.assertEqual(epub20["lazy"]["complete_ms"], {"median": 26.0, "min": 24.0, "max": 28.0})
        self.assertEqual(
            epub20["lazy"]["split_tag_ms"], {"median": 8.75, "min": 7.25, "max": 10.25}
        )
        self.assertEqual(
            epub20["lazy"]["pss_peak_kb"], {"median": 105_300, "min": 105_100, "max": 105_500}
        )
        self.assertEqual(epub20["paired"]["pairs"], 5)
        self.assertEqual(epub20["paired"]["lazy_first_wins"], 5)
        self.assertEqual(epub20["paired"]["eager_first_wins"], 0)
        self.assertEqual(epub20["paired"]["first_ties"], 0)
        self.assertEqual(
            epub20["paired"]["lazy_minus_eager_first_ms"],
            {"median": -15.0, "min": -15.0, "max": -15.0},
        )
        self.assertAlmostEqual(epub20["paired"]["eager_over_lazy_first_x"]["median"], 23.0 / 8.0)
        self.assertEqual(
            epub20["paired"]["lazy_minus_eager_pss_peak_kb"],
            {"median": -3_000, "min": -3_000, "max": -3_000},
        )

        pdf20 = report["workloads"]["pdf_20"]
        self.assertEqual(pdf20["chapters"], 1)
        self.assertEqual(pdf20["paired"]["lazy_first_wins"], 3)
        self.assertEqual(pdf20["paired"]["eager_first_wins"], 1)
        self.assertEqual(pdf20["paired"]["first_ties"], 1)
        self.assertEqual(report["workloads"]["pdf_100"]["chapters"], 5)

    def test_parses_raw_jsonl_class_prefix_and_concatenated_runs(self):
        rows = make_dataset()
        expected = summarize(to_instrument_raw(rows))

        self.assertEqual(summarize(to_jsonl(rows)), expected)

        prefixed = "\n".join(
            [
                "app.auloud.player.ingest.DiscoveryBenchmarkTest:" + MARKER + json.dumps(rows[0]),
                *(MARKER + json.dumps(r) for r in rows[1:]),
                "OK (1 test)",
            ]
        )
        self.assertEqual(summarize(prefixed), expected)

        part1 = to_instrument_raw([r for r in rows if r["count"] == 20])
        part2 = to_instrument_raw([r for r in rows if r["count"] == 100])
        self.assertEqual(summarize(part1 + part2), expected)

    def test_rejects_failed_or_truncated_instrumentation(self):
        rows = make_dataset()
        good = to_instrument_raw(rows)
        part1 = to_instrument_raw([r for r in rows if r["count"] == 20])
        part2_truncated = to_instrument_raw(
            [r for r in rows if r["count"] == 100], ok_line=None, code=None
        )

        bad_inputs = [
            "",
            "   \n\t\n",
            to_instrument_raw(
                rows,
                ok_line="FAILURES!!!",
                extra_lines=[
                    "INSTRUMENTATION_STATUS: stack=java.lang.IllegalStateException: early mismatch",
                    "INSTRUMENTATION_STATUS_CODE: -2",
                ],
            ),
            to_instrument_raw(rows, code=0),
            to_instrument_raw(rows, code=None),
            to_instrument_raw(rows, ok_line="OK (0 tests)"),
            to_instrument_raw(rows, ok_line=None),
            to_instrument_raw(rows, extra_lines=["INSTRUMENTATION_STATUS_CODE: -3"]),
            to_instrument_raw(rows, extra_lines=["INSTRUMENTATION_STATUS: stack=boom"]),
            to_instrument_raw(rows, extra_lines=["INSTRUMENTATION_FAILED: bad component"]),
            to_instrument_raw(rows, extra_lines=["INSTRUMENTATION_ABORTED: killed"]),
            to_instrument_raw(
                rows, extra_lines=["INSTRUMENTATION_RESULT: shortMsg=Process crashed."]
            ),
            to_instrument_raw(
                rows, extra_lines=["INSTRUMENTATION_STATUS: Error=Unable to find runner"]
            ),
            part1 + part2_truncated,
            good.replace(MARKER, "performanceMeasurements=", 1),
            good.replace('"samples":3}', '"samples":3', 1),
            to_jsonl(rows)[:-5],
            to_jsonl(rows) + "not-json\n",
            "[]\n",
        ]
        for raw in bad_inputs:
            with self.assertRaises(ValueError):
                summarize(raw)

    def test_rejects_bad_alternation_duplicates_and_partial_records(self):
        base = make_dataset()

        bad_alt = [dict(r) for r in base]
        for r in bad_alt:
            if r["format"] == "epub" and r["count"] == 20 and r["pair"] == 2:
                r["side"] = "eager" if r["order"] == 1 else "lazy"
        with self.assertRaises(ValueError):
            summarize_records(bad_alt)

        swapped = [dict(r) for r in base]
        swapped[0], swapped[1] = swapped[1], swapped[0]
        with self.assertRaises(ValueError):
            summarize_records(swapped)

        with self.assertRaises(ValueError):
            summarize_records(base + [dict(base[0])])

        with self.assertRaises(ValueError):
            summarize_records(base[:-1])

        with self.assertRaises(ValueError):
            summarize_records([r for r in base if r["format"] == "epub"])

        with self.assertRaises(ValueError):
            summarize_records(base + [make_row("epub", 50, 1, 1, "eager")])

        for missing_key in ("benchmark", "first_ms", "first_split_tag_ms", "samples"):
            partial = [dict(r) for r in base]
            del partial[0][missing_key]
            with self.assertRaises(ValueError):
                summarize_records(partial)

        wrong_bench = [dict(r) for r in base]
        wrong_bench[0]["benchmark"] = "import"
        with self.assertRaises(ValueError):
            summarize_records(wrong_bench)

    def test_rejects_invalid_counts_parity_durations_and_pss(self):
        base = make_dataset()
        mutations = [
            (0, {"chapters": 19}),
            (10, {"chapters": 2}),
            (1, {"words": base[1]["words"] + 1}),
            (1, {"sentences": base[1]["sentences"] + 1}),
            (1, {"dialogue_sentences": base[1]["dialogue_sentences"] - 1}),
            (0, {"words": 0}),
            (0, {"sentences": 0}),
            (0, {"dialogue_sentences": 0}),
            (0, {"dialogue_sentences": base[0]["sentences"] + 1}),
            (0, {"first_ms": 0.0}),
            (0, {"first_ms": -1.0}),
            (0, {"complete_ms": float("nan")}),
            (0, {"split_ms": float("inf")}),
            (0, {"tag_ms": True}),
            (0, {"first_ms": base[0]["complete_ms"] + 0.1}),
            (0, {"first_split_tag_ms": base[0]["split_tag_ms"] + 0.1}),
            (0, {"split_tag_ms": base[0]["split_ms"] + base[0]["tag_ms"] - 0.1}),
            (0, {"pss_start_kb": 0}),
            (0, {"pss_peak_kb": base[0]["pss_start_kb"] - 1}),
            (0, {"samples": 1}),
            (0, {"pss_peak_kb": True}),
            (0, {"pss_start_kb": 100.5}),
        ]
        for idx, patch in mutations:
            mutated = [dict(r) for r in base]
            mutated[idx] = mutated[idx] | patch
            with self.assertRaises(ValueError, msg=f"Should reject {patch}"):
                summarize_records(mutated)

        nan_jsonl = to_jsonl(base).replace(
            f'"first_ms": {base[0]["first_ms"]}', '"first_ms": NaN', 1
        )
        with self.assertRaises(ValueError):
            parse_records(nan_jsonl)

    def test_cli_saves_normalized_jsonl_without_machine_paths_and_round_trips(self):
        script = Path(__file__).with_name("discovery_report.py")
        rows = make_dataset()
        rows[0]["extra_host_path"] = r"C:\Users\secret\capture.txt"
        raw_log = to_instrument_raw(
            rows,
            extra_lines=[
                "INSTRUMENTATION_STATUS: note=/data/user/0/app.auloud.player/cache/run",
            ],
        )

        with tempfile.TemporaryDirectory(prefix="auloud_machine_path_") as tmp:
            tmp_dir = Path(tmp)
            capture_path = tmp_dir / "capture.txt"
            saved_jsonl = tmp_dir / "out" / "normalized.jsonl"
            capture_path.write_text(raw_log, encoding="utf-8")

            proc = subprocess.run(
                [
                    sys.executable,
                    str(script),
                    str(capture_path),
                    "--save-jsonl",
                    str(saved_jsonl),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(proc.returncode, 0, proc.stderr)
            report = json.loads(proc.stdout)
            self.assertEqual(report["records"], 40)
            self.assertNotIn("auloud_machine_path_", proc.stdout)
            self.assertNotIn("secret", proc.stdout)
            self.assertNotIn("/data/user/0", proc.stdout)

            saved_text = saved_jsonl.read_text(encoding="utf-8")
            self.assertNotIn("auloud_machine_path_", saved_text)
            self.assertNotIn("secret", saved_text)
            self.assertNotIn("/data/user/0", saved_text)
            saved_lines = saved_text.splitlines()
            self.assertEqual(len(saved_lines), 40)
            self.assertEqual(tuple(json.loads(saved_lines[0]).keys()), RECORD_KEYS)

            rerun = subprocess.run(
                [sys.executable, str(script), "-"],
                input=saved_text,
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(rerun.returncode, 0, rerun.stderr)
            self.assertEqual(json.loads(rerun.stdout), report)

            bad_capture = tmp_dir / "bad.txt"
            bad_saved = tmp_dir / "should_not_exist.jsonl"
            bad_capture.write_text(to_instrument_raw(rows, ok_line="FAILURES!!!"), encoding="utf-8")
            failed = subprocess.run(
                [
                    sys.executable,
                    str(script),
                    str(bad_capture),
                    "--save-jsonl",
                    str(bad_saved),
                ],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(failed.returncode, 0)
            self.assertFalse(bad_saved.exists())


if __name__ == "__main__":
    unittest.main()
