import unittest

from p15_transfer import check_import, schedule


class P15TransferTest(unittest.TestCase):
    def test_each_policy_has_five_alternating_pairs_after_warmup(self):
        trials = list(schedule())
        self.assertEqual(len(trials), 22)
        self.assertEqual(
            {codec for pair, _, codec in trials if pair == 0}, {"mp3", "opus"}
        )
        for policy in ("included", "omitted"):
            actual = [(n, c) for n, p, c in trials if n and p == policy]
            expected = []
            for pair in range(1, 6):
                first, second = ("mp3", "opus") if pair % 2 else ("opus", "mp3")
                expected.extend([(pair, first), (pair, second)])
            self.assertEqual(actual, expected)

    def test_rejects_wrong_import_or_inconsistent_timing(self):
        host = {"book_id": "ferry", "source_sha256": "a" * 64}
        row = dict(
            host,
            trial=3,
            policy="included",
            codec="opus",
            send_ns=12,
            total_ns=20,
            pre_registration_ns=4,
            registration_ns=1,
            receipt_ns=6,
        )
        check_import(host, row, 3, "included", "opus")
        for key, value in {
            "trial": 2,
            "policy": "omitted",
            "codec": "mp3",
            "book_id": "other",
            "source_sha256": "b" * 64,
            "send_ns": 22,
            "receipt_ns": 4,
            "registration_ns": 0,
        }.items():
            with self.subTest(key=key), self.assertRaises(ValueError):
                check_import(host, {**row, key: value}, 3, "included", "opus")
