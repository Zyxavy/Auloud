import unittest

from live_voice_probe import summarize


class LiveVoiceProbeTest(unittest.TestCase):
    def test_excludes_planned_pauses_and_queue_resets(self):
        report = summarize("""
listen tap attached=false t=80
queue reset
queue id=s1:1 role=Narrator voice=42 override=false ok=true
queue id=s1:2 role=Dialogue voice=-1 override=true ok=true
utterance start id=s1:1 t=100
utterance done id=s1:1 t=150
utterance start id=s1:2 t=185
utterance done id=s1:2 t=250
utterance start id=s1:2:p t=252
utterance done id=s1:2:p t=950
queue id=s1:3 role=Narrator voice=42 override=false ok=true
utterance start id=s1:3 t=975
utterance done id=s1:3 t=1000
queue reset
queue id=s1:1 role=Narrator voice=42 override=false ok=true
utterance start id=s1:1 t=10000
""".splitlines())
        self.assertEqual(report["tap_to_start_ms"], 20)
        self.assertEqual(report["callback_gap_ms"], {"changed": [35], "same": []})
        self.assertEqual(len(report["starts"]), 4)
