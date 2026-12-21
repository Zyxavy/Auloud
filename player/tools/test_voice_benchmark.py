import json
import tempfile
import unittest
import wave
from pathlib import Path
from unittest.mock import patch

from voice_benchmark import run


class VoiceBenchmarkTest(unittest.TestCase):
    def test_alternates_order_and_captures_first_trial_audio(self):
        row = {}

        def adb(command, timeout):
            if "instrument" in command:
                row.update(
                    pack=command[command.index("pack") + 1],
                    threads=int(command[command.index("threads") + 1]),
                    trial=int(command[command.index("trial") + 1]),
                    calls=[{"samples": 2, "hz": 24000}] * 5,
                )
                return b"OK (1 test)"
            if command[-1] == "files/trial.json":
                return json.dumps(row).encode()
            return b"abcd"

        with (
            tempfile.TemporaryDirectory() as tmp,
            patch("subprocess.check_output", adb),
        ):
            out = Path(tmp) / "run"
            run("device", out, [("system", 0), ("micro", 1)], 2, 1)
            rows = (out / "trials.jsonl").read_text().splitlines()
            self.assertEqual(
                [json.loads(r)["pack"] for r in rows],
                ["system", "micro", "micro", "system"],
            )
            with wave.open(str(out / "micro-1-1.wav")) as audio:
                self.assertEqual(audio.getframerate(), 24000)
                self.assertEqual(audio.readframes(2), b"abcd")
            self.assertEqual(len(list(out.glob("*.wav"))), 2)

    def test_varied_passage_rejects_old_test_apk(self):
        row = {"pack": "system", "threads": 0, "trial": 1, "calls": [{}] * 49}
        with (
            tempfile.TemporaryDirectory() as tmp,
            patch(
                "subprocess.check_output",
                side_effect=[b"OK (1 test)", json.dumps(row).encode()],
            ) as adb,
        ):
            with self.assertRaisesRegex(ValueError, "Missing varied passage"):
                run("device", Path(tmp) / "run", [("system", 0)], 1, 12, varied=True)
            self.assertIn("varied", adb.call_args_list[0].args[0])

    def test_failure_preserves_log_without_reading_previous_result(self):
        with (
            tempfile.TemporaryDirectory() as tmp,
            patch("subprocess.check_output", return_value=b"FAILURES!!!"),
        ):
            out = Path(tmp) / "run"
            with self.assertRaises(RuntimeError):
                run("device", out, [("micro", 2)], 1, 1)
            self.assertEqual((out / "micro-2-1.txt").read_bytes(), b"FAILURES!!!")
            self.assertEqual((out / "trials.jsonl").read_bytes(), b"")
