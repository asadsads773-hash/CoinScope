import copy
import unittest
from datetime import datetime, timedelta, timezone
from unittest.mock import patch

import out_of_sample as oos
from out_of_sample import (
    ALGORITHM_VERSION,
    DATASET,
    EVIDENCE_VERSION,
    build_plan,
    candles_digest,
    execution_lock_digest,
    holdout_key,
    input_digest,
    instrument_digest,
    parameter_digest,
    run_out_of_sample,
)
from runner import InputError
from test_runner import request


INSTRUMENT = {
    "instId": "BTC-USDT-SWAP", "ctType": "linear", "settleCcy": "USDT",
    "ctValCcy": "BTC", "state": "live", "ctVal": .01,
    "lotSz": .01, "minSz": .01, "tickSz": .01,
}


def fixture():
    warmup, initial, validation, folds, embargo, horizon, holdout = 100, 301, 301, 2, 8, 1, 301
    dev_bars = initial + folds * (embargo + validation) + embargo
    total = warmup + dev_bars + holdout
    raw = request("double-ma", "15m", total)
    anchor = datetime.fromisoformat(raw["candles"][-1]["datetime"]) + timedelta(minutes=15)
    plan = build_plan(plan_payload(anchor))
    return raw, plan


def plan_payload(anchor, **overrides):
    base = {
        "templateId": "double-ma", "instId": "BTC-USDT-SWAP", "bar": "15m",
        "anchorEndMs": int(anchor.timestamp() * 1000), "warmupBars": 100,
        "initialTrainBars": 301, "validationBars": 301,
        "validationFolds": 2, "embargoBars": 8,
        "labelHorizonBars": 1, "holdoutBars": 301,
        "costs": {"capital": 100000, "rate": .0005, "slippageBps": 2, "unitVolume": 1},
        "dataset": DATASET, "observationType": "HISTORICAL_BLIND",
        "instrument": INSTRUMENT,
    }
    base.update(overrides)
    return base


def development_payload(raw, plan, candidates=None, mutate=None):
    required = plan["warmupBars"] + (
        plan["developmentEndMs"] - plan["trainStartMs"]) // 900_000
    candles = copy.deepcopy(raw["candles"][:required])
    if mutate:
        mutate(candles)
    candidates = candidates or [
        {"parameters": {"fast_window": 5, "slow_window": 20}},
        {"parameters": {"fast_window": 10, "slow_window": 30}},
    ]
    payload = {
        "mode": "development", "templateId": "double-ma", "instId": "BTC-USDT-SWAP",
        "bar": "15m", "bars": len(candles), "capital": 100000, "rate": .0005,
        "slippageBps": 2, "unitVolume": 1, "priceTick": .01, "instrument": INSTRUMENT,
        "candles": candles, "plan": plan, "planDigest": plan["planDigest"],
        "holdoutKey": plan["holdoutKey"], "candidates": candidates,
        "dataDigest": candles_digest(candles), "instrumentDigest": instrument_digest(INSTRUMENT),
    }
    return payload


def holdout_payload(raw, plan, development, instrument=None):
    start = (plan["holdoutStartMs"] - plan["warmupBars"] * 900_000 - plan["inputStartMs"]) // 900_000
    candles = copy.deepcopy(raw["candles"][start:])
    data_digest = candles_digest(candles)
    current_instrument = INSTRUMENT if instrument is None else instrument
    return {
        "mode": "holdout", "templateId": "double-ma", "instId": "BTC-USDT-SWAP",
        "bar": "15m", "bars": len(candles), "capital": 100000, "rate": .0005,
        "slippageBps": 2, "unitVolume": 1, "priceTick": current_instrument["tickSz"],
        "instrument": current_instrument,
        "candles": candles, "plan": plan, "planDigest": plan["planDigest"],
        "holdoutKey": plan["holdoutKey"], "parameters": development["selectedParameters"],
        "parameterDigest": development["parameterDigest"],
        "standardization": development["standardization"],
        "dataDigest": data_digest,
        "instrumentDigest": instrument_digest(current_instrument),
    }


class OutOfSampleTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw, cls.plan = fixture()
        cls.development = run_out_of_sample(development_payload(cls.raw, cls.plan))

    def test_demo_budget_boundary(self):
        data = plan_payload(datetime(2026, 1, 1, tzinfo=timezone.utc))
        data["costs"]["capital"] = 200
        self.assertEqual(build_plan(data)["costs"]["capital"], "200")
        data["costs"]["capital"] = 199
        with self.assertRaises(InputError):
            build_plan(data)

    def test_plan_locks_boundaries_embargo_and_quality_standards_before_tuning(self):
        plan = self.plan
        self.assertEqual(plan["algorithmVersion"], ALGORITHM_VERSION)
        self.assertEqual(plan["validationFolds"], 2)
        self.assertGreaterEqual(plan["embargoBars"], plan["labelHorizonBars"])
        self.assertEqual(plan["holdoutEndMs"] - plan["holdoutStartMs"], plan["holdoutBars"] * 900_000)
        self.assertEqual(plan["planDigest"], self.development["planDigest"])
        self.assertEqual(plan["dataset"], DATASET)
        self.assertEqual(plan["observationType"], "HISTORICAL_BLIND")
        self.assertEqual(self.development["evidenceVersion"], EVIDENCE_VERSION)
        self.assertEqual(self.development["executionLock"], plan["executionLock"])
        self.assertEqual(self.development["executionLockDigest"],
                         execution_lock_digest(plan["executionLock"]))
        self.assertEqual(self.development["holdout"]["state"], "SEALED")
        self.assertIsNone(self.development["holdout"]["result"])
        self.assertIsNone(self.development["holdout"]["inputDigest"])

    def test_training_never_reads_validation_or_changes_standardization(self):
        interval = 900_000
        fold_one_validation_index = (
            self.plan["trainStartMs"] + self.plan["initialTrainBars"] * interval
            + self.plan["embargoBars"] * interval - self.plan["inputStartMs"]
        ) // interval

        def mutate(candles):
            for row in candles[fold_one_validation_index:]:
                for key in ("open", "high", "low", "close"):
                    row[key] *= 2

        altered = run_out_of_sample(development_payload(self.raw, self.plan, mutate=mutate))
        self.assertEqual(
            self.development["folds"][0]["selectedParameters"],
            altered["folds"][0]["selectedParameters"],
        )
        self.assertEqual(
            self.development["folds"][0]["training"]["netReturnPercent"],
            altered["folds"][0]["training"]["netReturnPercent"],
        )
        self.assertEqual(
            self.development["folds"][0]["training"]["standardization"],
            altered["folds"][0]["training"]["standardization"],
        )
        fitted = altered["folds"][0]["training"]["standardization"]
        self.assertLessEqual(fitted["maxObservedAt"], self.plan["trainStartMs"]
                             + self.plan["initialTrainBars"] * interval)

    def test_label_horizon_ends_at_or_before_each_window_boundary(self):
        for fold in self.development["folds"]:
            train = fold["training"]
            validation = fold["validation"]
            self.assertLessEqual(
                datetime.fromisoformat(train["labelBoundary"]["labelEndAt"]),
                datetime.fromisoformat(train["labelBoundary"]["windowEnd"]),
            )
            self.assertLessEqual(
                datetime.fromisoformat(validation["labelBoundary"]["labelEndAt"]),
                datetime.fromisoformat(validation["labelBoundary"]["windowEnd"]),
            )
            self.assertEqual(train["truncatedBoundaryBars"], self.plan["labelHorizonBars"])
        self.assertEqual(self.development["folds"][0]["training"]["closedTradeCount"] > 0, True)

    def test_parameters_are_frozen_before_validation_and_retuning_changes_version(self):
        fold = self.development["folds"][0]
        self.assertEqual(
            [row["parameterDigest"] for row in fold["candidateScores"]].count(fold["parameterDigest"]),
            1,
        )
        retuned = run_out_of_sample(development_payload(
            self.raw, self.plan,
            candidates=[{"parameters": {"fast_window": 7, "slow_window": 25}}],
        ))
        self.assertNotEqual(self.development["version"], retuned["version"])
        self.assertNotEqual(self.development["parameterDigest"], retuned["parameterDigest"])
        self.assertNotEqual(self.development["inputDigest"], retuned["inputDigest"])

    def test_one_missing_bar_waits_for_new_sample_without_shortening_standard(self):
        payload = development_payload(self.raw, self.plan)
        payload["candles"] = payload["candles"][:-1]
        payload["bars"] = len(payload["candles"])
        waiting = run_out_of_sample(payload)
        self.assertEqual(waiting["status"], "WAITING_FOR_NEW_SAMPLE")
        self.assertEqual(waiting["missingBars"], 1)
        self.assertEqual(
            waiting["requiredBars"],
            self.plan["warmupBars"]
            + (self.plan["developmentEndMs"] - self.plan["trainStartMs"]) // 900_000,
        )
        self.assertNotIn("folds", waiting)
        self.assertNotIn("selectedParameters", waiting)

    def test_holdout_key_is_bound_to_window_not_to_retuned_parameters(self):
        plan = self.plan
        key = holdout_key(plan)
        self.assertEqual(key, self.development["holdoutKey"])
        self.assertNotEqual(
            parameter_digest({"fast_window": 5, "slow_window": 20}),
            parameter_digest({"fast_window": 7, "slow_window": 25}),
        )
        moved = build_plan(plan_payload(
            datetime.fromtimestamp((plan["holdoutEndMs"] + 900_000) / 1000, timezone.utc)
        ))
        self.assertNotEqual(key, holdout_key(moved))
        shifted = build_plan(plan_payload(
            datetime.fromtimestamp((plan["holdoutEndMs"] + 900_000) / 1000, timezone.utc)
        ))
        self.assertNotEqual(key, holdout_key(shifted))
        self.assertEqual(plan["holdoutBars"], 301)
        self.assertGreater(
            min(plan["holdoutEndMs"], shifted["holdoutEndMs"])
            - max(plan["holdoutStartMs"], shifted["holdoutStartMs"]),
            300 * 900_000 - 900_000,
        )
        base_basis = oos._holdout_basis(plan)
        for changed in (
            {"dataset": "another-dataset"},
            {"instId": "ETH-USDT-SWAP"},
            {"bar": "1H"},
            {"holdoutStartMs": plan["holdoutStartMs"] + 900_000},
            {"holdoutEndMs": plan["holdoutEndMs"] + 900_000},
            {"observationType": "PREREGISTERED_FORWARD"},
        ):
            variant = copy.deepcopy(plan)
            variant.update(changed)
            self.assertNotEqual(base_basis, oos._holdout_basis(variant), changed)

    def test_preregistered_forward_observation_is_explicitly_distinct(self):
        forward = build_plan(plan_payload(
            datetime.fromtimestamp(self.plan["holdoutEndMs"] / 1000, timezone.utc),
            observationType="PREREGISTERED_FORWARD",
        ))
        self.assertEqual(forward["observationType"], "PREREGISTERED_FORWARD")
        self.assertNotEqual(forward["holdoutKey"], self.plan["holdoutKey"])
        report = run_out_of_sample(development_payload(self.raw, forward))
        self.assertEqual(report["status"], "READY_FOR_HOLDOUT")
        self.assertEqual(report["observationType"], "PREREGISTERED_FORWARD")
        self.assertEqual(report["holdout"]["observationType"], "PREREGISTERED_FORWARD")

    def test_execution_lock_changes_require_a_new_plan(self):
        changed_instrument = copy.deepcopy(INSTRUMENT)
        changed_instrument["ctVal"] = .02
        payloads = [
            ("ctVal", holdout_payload(
                self.raw, self.plan, self.development, instrument=changed_instrument)),
        ]
        matching = holdout_payload(self.raw, self.plan, self.development)
        matching["matchingRule"] = "another-matching-rule"
        payloads.append(("matchingRule", matching))
        for label, payload in payloads:
            with self.subTest(label=label):
                with self.assertRaises(InputError) as failure:
                    run_out_of_sample(payload)
                self.assertEqual(failure.exception.status, 422)
                self.assertEqual(failure.exception.code, "NEEDS_PLAN_REBUILD")
                self.assertIn("需要重建方案", str(failure.exception))

        code_payload = holdout_payload(self.raw, self.plan, self.development)
        with patch.object(oos, "strategy_code_digest", return_value="f" * 64):
            with self.assertRaises(InputError) as code_failure:
                run_out_of_sample(code_payload)
        self.assertEqual(code_failure.exception.code, "NEEDS_PLAN_REBUILD")

        engine_payload = holdout_payload(self.raw, self.plan, self.development)
        changed_engine = {**oos.engine_info(), "ctaCommit": "0" * 40}
        with patch.object(oos, "engine_info", return_value=changed_engine):
            with self.assertRaises(InputError) as engine_failure:
                run_out_of_sample(engine_payload)
        self.assertEqual(engine_failure.exception.code, "NEEDS_PLAN_REBUILD")

        version_payload = holdout_payload(self.raw, self.plan, self.development)
        version_payload["strategyVersion"] = "2.0.0"
        with patch.dict(oos.STRATEGY_VERSIONS,
                        {"double-ma": ("1.0.0", "2.0.0")}, clear=False):
            with self.assertRaises(InputError) as version_failure:
                run_out_of_sample(version_payload)
        self.assertEqual(version_failure.exception.code, "NEEDS_PLAN_REBUILD")

    def test_holdout_applies_frozen_standardization_and_rejects_tampering(self):
        # All data in this test are synthetic local fixtures, never a formal holdout.
        payload = holdout_payload(self.raw, self.plan, self.development)
        result = run_out_of_sample(payload)
        self.assertEqual(result["status"], "COMPLETED")
        self.assertTrue(result["holdout"]["independent"])
        self.assertEqual(
            result["holdout"]["standardizationApplied"]["frozenFitDigest"],
            self.development["standardization"]["fitDigest"],
        )
        self.assertEqual(result["inputDigest"], input_digest(
            "holdout", payload["planDigest"], payload["parameterDigest"],
            payload["dataDigest"], payload["instrumentDigest"],
        ))
        tampered = copy.deepcopy(payload)
        tampered["standardization"]["meanDailyReturn"] = 99
        with self.assertRaisesRegex(InputError, "标准化证据摘要"):
            run_out_of_sample(tampered)

    def test_plan_tampering_and_insufficient_embargo_are_rejected(self):
        plan = copy.deepcopy(self.plan)
        plan["holdoutStartMs"] += 900_000
        with self.assertRaises(InputError):
            holdout_key(plan)
        bad = plan_payload(
            datetime.fromtimestamp(self.plan["holdoutEndMs"] / 1000, timezone.utc),
            embargoBars=0,
        )
        with self.assertRaises(InputError):
            build_plan(bad)


if __name__ == "__main__":
    unittest.main()
