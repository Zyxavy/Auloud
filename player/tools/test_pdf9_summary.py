import unittest

from pdf9_summary import summarize_jumps, summarize_trials


class Pdf9SummaryTest(unittest.TestCase):
    def test_speech_groups_keep_targets_and_driver_states_separate(self):
        rows = [dict(run="speech-20", count=20, target=target, voice_state=state,
                     request_to_onStart_ms=elapsed, serial="private")
                for target in ("early", "late") for state in ("new_driver", "warm")
                for elapsed in range(1, 21)]
        summary = summarize_trials(rows)
        self.assertEqual(len(summary), 4)
        self.assertEqual(summary["20/late/warm/request_to_onStart_ms"],
                         dict(n=20, median=10.5, p95=19, worst=20))
        self.assertNotIn("private", str(summary))

    def test_jump_passes_reject_truncation_and_over_budget(self):
        times = ",".join(map(str, range(200)))
        log = "".join(f"PDF9 pass={i} peak_cache_bytes=2 budget=3 draw_ms={times}\n"
                      for i in range(1, 4)) + "OK (1 test)"
        self.assertEqual(summarize_jumps(log)[2]["reverse_ms"]["p95"], 194)
        for invalid in (log.replace("budget=3", "budget=1"), log.replace("198,199", "198"), log[:-1]):
            with self.assertRaises(ValueError):
                summarize_jumps(invalid)
