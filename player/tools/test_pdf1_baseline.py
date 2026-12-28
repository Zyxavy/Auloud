import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

import pdf1_baseline


class Pdf1BaselineTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.output = Path(temp.name) / "capture"

    def capture(self, *options):
        with patch.object(sys, "argv", ["pdf1_baseline.py", "tablet", str(self.output), *options]):
            pdf1_baseline.main()

    def test_launch_retry_and_preserved_failure_log(self):
        with patch("subprocess.Popen", side_effect=FileNotFoundError):
            with self.assertRaises(FileNotFoundError):
                self.capture()

        popen = subprocess.Popen

        def failed_adb(command, **kwargs):
            self.assertEqual(command[:4], ["adb", "-s", "tablet", "shell"])
            return popen([sys.executable, "-c", "import sys; print('offline', file=sys.stderr); sys.exit(1)"],
                         **kwargs)

        with patch("subprocess.Popen", failed_adb):
            with self.assertRaises(RuntimeError):
                self.capture()
        log = self.output / "import-20-1.log"
        with patch("subprocess.Popen", failed_adb), self.assertRaises(SystemExit):
            self.capture()
        self.assertEqual(log.read_text().strip(), "offline")

    def test_failed_placement_keeps_rows_and_runs_speech_before_reporting(self):
        def adb(command, **kwargs):
            if command[3] == "pull":
                return subprocess.CompletedProcess(command, 1)
            test = command[command.index("class") + 1]
            status = "OK (1 test)"
            if test.endswith("PdfPlacementTest"):
                rows = [dict(file="reader-20.pdf", page=2, split_text=True, aligned=True),
                        dict(file="reader-20.pdf", page=3, aligned=False)]
                status = "FAILURES!!!"
            elif test.endswith("SpeechBaselineTest"):
                target = command[command.index("target") + 1]
                rows = [dict(count=20, page=1 if target == "early" else 18,
                             target=target, voice_state=state) for state in ("new_driver", "warm")]
                if target == "early":
                    status = "FAILURES!!!"
            else:
                rows = [{}]
            log = "".join("INSTRUMENTATION_STATUS: performanceMeasurements=" + json.dumps(row) + "\n"
                          for row in rows)
            return subprocess.CompletedProcess(command, 0, (log + status).encode())

        with patch("subprocess.run", adb), self.assertRaises(RuntimeError) as error:
            self.capture("--counts", "20", "--trials", "1")
        self.assertIn("placement-20.log", str(error.exception))
        self.assertIn("pull pdf1-20", str(error.exception))
        self.assertIn("speech-20-early-1.log", str(error.exception))
        rows = [json.loads(line) for line in (self.output / "measurements.jsonl").read_text().splitlines()]
        self.assertTrue(rows[1]["split_text"])
        self.assertFalse(rows[2]["aligned"])
        self.assertEqual([row["target"] for row in rows[3:]], ["early", "early", "late", "late"])

    def test_default_report(self):
        def adb(command, **kwargs):
            if command[3] == "pull":
                return subprocess.CompletedProcess(command, 0)
            count = int(command[command.index("count") + 1])
            test = command[command.index("class") + 1]
            if test.endswith("SpeechBaselineTest"):
                target = command[command.index("target") + 1]
                page = 1 if target == "early" else {20: 18, 100: 90, 1000: 900}[count]
                rows = [dict(count=count, page=page, target=target, voice_state=state)
                        for state in ("new_driver", "warm")]
            else:
                rows = [{}] * (11 if test.endswith("PdfPlacementTest") else 1)
            log = "".join("INSTRUMENTATION_STATUS: performanceMeasurements=" + json.dumps(row) + "\n"
                          for row in rows)
            return subprocess.CompletedProcess(command, 0, (log + "OK (1 test)\n").encode())

        with patch("subprocess.run", adb):
            self.capture()
        rows = [json.loads(line) for line in (self.output / "measurements.jsonl").read_text().splitlines()]
        self.assertEqual(len(rows), 3 * (10 + 11 + 40))
        self.assertTrue(all(row["serial"] == "tablet" for row in rows))
        self.assertCountEqual(
            [(r["run"], r["process_trial"]) for r in rows if r["run"].startswith("import-")],
            [(f"import-{count}-{trial}", trial) for count in (20, 100, 1000) for trial in range(1, 11)],
        )
        self.assertCountEqual(
            [(r["count"], r["target"], r["voice_state"], r["process_trial"]) for r in rows if "target" in r],
            [(count, target, state, trial) for count in (20, 100, 1000)
             for target in ("early", "late") for state in ("new_driver", "warm") for trial in range(1, 11)],
        )
