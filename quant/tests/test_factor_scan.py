import json
from math import exp
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory
import unittest

from factor_scan import INTERVALS, scan


def snapshot(closes):
    return {"bar": "4H", "bars": 300, "horizon": 6, "closedThrough": 125_000 * INTERVALS["4H"],
            "series": [{"instId": "BTC-USDT-SWAP", "closes": closes}]}


class FactorScanTest(unittest.TestCase):
    def test_holdout_never_influences_development_and_windows_do_not_overlap(self):
        closes = [exp(index ** 2 / 50_000) for index in range(300)]
        original = scan(snapshot(closes))
        modified = scan(snapshot(closes[:216] + list(reversed(closes[216:]))))
        reference = original["results"][0]["factors"][0]
        updated = modified["results"][0]["factors"][0]
        self.assertEqual(reference["development"], {"samples": 32, "rankIc": 1.0})
        self.assertEqual(reference["development"], updated["development"])
        self.assertEqual(reference["holdout"], {"samples": 13, "rankIc": 1.0})
        self.assertNotEqual(reference["holdout"], updated["holdout"])
        self.assertNotEqual(original["inputSha256"], modified["inputSha256"])

    def test_flat_prices_have_no_ic_and_rank_ties_are_midpoint(self):
        rows = scan(snapshot([50] * 300))["results"][0]["factors"]
        self.assertEqual(rows[0]["latestPercentile"], 0.5)
        self.assertIsNone(rows[0]["development"]["rankIc"])
        self.assertEqual(rows[1]["holdout"], {"samples": 0, "rankIc": None})

    def test_replays_a_downloaded_snapshot(self):
        data = snapshot([1 + index / 7 for index in range(300)])
        with TemporaryDirectory() as temp:
            path = Path(temp) / "report.json"
            path.write_text(json.dumps({"snapshot": data}), encoding="utf-8")
            command = [sys.executable, str(Path(__file__).resolve().parents[1] / "factor_scan.py"), str(path)]
            completed = subprocess.run(command, check=True, capture_output=True)
            self.assertEqual(json.loads(completed.stdout), scan(data))

    def test_rejects_partial_and_nonfinite_snapshots(self):
        for closes in ([1] * 299, [1] * 299 + [float("inf")]):
            with self.subTest(closes=len(closes)), self.assertRaises(ValueError):
                scan(snapshot(closes))
