import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import call, patch

from p15_transfer import check_import, main, measure, schedule


class TransferRoutingTest(unittest.TestCase):
    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.host = {"book_id": "ferry", "source_sha256": "a" * 64}
        (self.root / "host.json").write_text(json.dumps(self.host), encoding="utf-8")
        self.runner = self.enterContext(patch("p15_transfer.subprocess.Popen"))
        self.command = self.enterContext(patch("p15_transfer.subprocess.check_output"))
        self.upload = self.enterContext(patch("p15_transfer.upload"))
        self.upload.side_effect = lambda *args: {"send_ns": 12, "total_ns": 20}
        self.enterContext(patch("p15_transfer.time.sleep"))
        self.instrumentation(schedule())

    def instrumentation(self, trials, targets=None):
        lines = ["INSTRUMENTATION_STATUS: stream=  P15_PORT\t4321  "]
        for trial, (_, policy, codec) in enumerate(trials):
            (self.root / f"{codec}-{policy}.zip").write_bytes(b"bundle")
            row = dict(
                self.host,
                trial=trial,
                policy=policy,
                codec=codec,
                pre_registration_ns=4,
                registration_ns=1,
                receipt_ns=6,
            )
            if targets and targets[trial] is not None:
                row["playback_targets_ms"] = targets[trial]
            lines.append("  P15_UPLOAD\t " + json.dumps(row) + "  ")
        lines.append("OK (1 test)")
        self.runner.return_value.__enter__.return_value.stdout = iter(lines)

    def test_playback_saves_four_imports_separately_for_each_transport(self):
        targets = [60000, 900000, 1794000]
        for transport in ("usb", "wifi"):
            with self.subTest(transport=transport):
                self.instrumentation(list(schedule())[2:6], [targets] * 4)
                self.command.return_value = (
                    "5678" if transport == "usb" else "inet 10.0.0.1/24"
                )
                timing = self.root / f"{transport}.json"
                timing.write_text("original", encoding="utf-8")
                main(
                    [
                        "--serial",
                        "tablet",
                        "--root",
                        str(self.root),
                        "--transport",
                        transport,
                        "--playback",
                    ]
                )
                args = self.runner.call_args.args[0]
                for key, value in (("uploads", "4"), ("playback", "true")):
                    index = args.index(key)
                    self.assertEqual(args[index - 1 : index + 2], ["-e", key, value])
                self.assertEqual(timing.read_text(encoding="utf-8"), "original")
                output = self.root / f"{transport}-playback.json"
                result = json.loads(output.read_text(encoding="utf-8"))
                self.assertEqual(result["warmup"], [])
                self.assertEqual(
                    [(r["pair"], r["policy"], r["codec"]) for r in result["rows"]],
                    [
                        (1, "included", "mp3"),
                        (1, "included", "opus"),
                        (1, "omitted", "mp3"),
                        (1, "omitted", "opus"),
                    ],
                )
                self.assertEqual(
                    [r["playback_targets_ms"] for r in result["rows"]], [targets] * 4
                )

    def test_playback_requires_all_targets_even_on_last_import(self):
        self.command.return_value = "inet 10.0.0.1/24"
        for bad in (None, [60000, 900000], [60000, 900000, 1794001]):
            targets = [[60000, 900000, 1794000]] * 3 + [bad]
            self.instrumentation(list(schedule())[2:6], targets)
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                measure("tablet", self.root, playback=True)

    def test_default_uses_wlan_and_receiver_port(self):
        self.command.return_value = "inet 172.31.1.5/24"
        result = measure("tablet", self.root)
        self.assertNotIn("playback", self.runner.call_args.args[0])
        self.assertEqual(result["transport"], "wifi")
        self.assertEqual(self.command.call_count, 1)
        self.assertEqual(
            [c.args[:2] for c in self.upload.call_args_list],
            [("172.31.1.5", 4321)] * 22,
        )

    def test_wifi_rejects_missing_or_non_rfc1918_address_without_fallback(self):
        for ip in (
            "",
            "127.0.0.1",
            "169.254.1.1",
            "172.32.0.1",
            "192.0.2.1",
            "8.8.8.8",
        ):
            self.command.return_value = f"inet {ip}/24"
            with self.subTest(ip=ip), self.assertRaises(ValueError):
                measure("tablet", self.root)
        self.upload.assert_not_called()

    def test_usb_forwards_all_uploads_and_removes_only_allocated_port(self):
        self.command.return_value = "5678\n"
        result = measure("tablet", self.root, "usb")
        self.assertEqual(result["transport"], "usb")
        self.assertEqual(len(result["warmup"]), 2)
        self.assertEqual(len(result["rows"]), 20)
        self.assertEqual(
            [c.args[:2] for c in self.upload.call_args_list], [("127.0.0.1", 5678)] * 22
        )
        self.assertEqual(
            self.command.call_args_list,
            [
                call(
                    ["adb", "-s", "tablet", "forward", "tcp:0", "tcp:4321"],
                    timeout=15,
                    text=True,
                ),
                call(
                    ["adb", "-s", "tablet", "forward", "--remove", "tcp:5678"],
                    timeout=15,
                    text=True,
                ),
            ],
        )

    def test_usb_cleans_up_on_failure_without_retrying_over_wifi(self):
        self.command.return_value = "5678"
        self.upload.side_effect = TimeoutError
        with self.assertRaises(TimeoutError):
            measure("tablet", self.root, "usb")
        self.upload.assert_called_once()
        self.assertEqual(
            self.command.call_args.args[0],
            ["adb", "-s", "tablet", "forward", "--remove", "tcp:5678"],
        )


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
