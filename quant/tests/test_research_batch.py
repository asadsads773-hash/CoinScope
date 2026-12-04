from hashlib import sha256
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from research_batch import CASES, run_batch
from research_factors import BreakoutFilteredDoubleMa, DoubleMaStrategy
from runner import templates


class ResearchBatchTest(unittest.TestCase):
    def test_factor_gates_entries_using_only_previous_closes(self):
        model = BreakoutFilteredDoubleMa(None, "fixture", "BTC-USDT-SWAP.LOCAL", {})
        model.am = SimpleNamespace(close=[100] * 20 + [100])

        with patch.object(DoubleMaStrategy, "buy", return_value=["buy"]) as buy, \
                patch.object(DoubleMaStrategy, "short", return_value=["short"]) as short:
            self.assertEqual(model.buy(100, 1), [])
            self.assertEqual(model.short(100, 1), [])
            model.am.close[-1] = 101
            self.assertEqual(model.buy(101, 1), ["buy"])
            model.am.close[-1] = 99
            self.assertEqual(model.short(99, 1), ["short"])
            buy.assert_called_once_with(101, 1)
            short.assert_called_once_with(99, 1)
        self.assertIs(BreakoutFilteredDoubleMa.sell, DoubleMaStrategy.sell)
        self.assertIs(BreakoutFilteredDoubleMa.cover, DoubleMaStrategy.cover)
        self.assertNotIn(CASES[1][0], {row["id"] for row in templates()["templates"]})

    def test_batch_preserves_each_input_hash_and_signed_delta(self):
        inputs = [b'{"fixture": 1}', b'{"fixture": 2}']

        def compare(data, digest, cases):
            self.assertEqual(cases, CASES)
            return {"inputSha256": digest, "scenarios": [
                {"stressNetUsdt": 2}, {"stressNetUsdt": data["fixture"] - 1},
            ]}

        with patch("research_batch.compare", side_effect=compare):
            report = run_batch(inputs)
            with self.assertRaisesRegex(ValueError, "distinct snapshot"):
                run_batch([inputs[0], inputs[0]])
        self.assertEqual([row["inputSha256"] for row in report["runs"]],
                         [sha256(source).hexdigest() for source in inputs])
        self.assertEqual([row["stressDeltaUsdt"] for row in report["runs"]], [-2, -1])
