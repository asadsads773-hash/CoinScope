import copy
import unittest

from strategy_competition import ALGORITHM_VERSION, CompetitionError, run_competition


START = "2026-01-01T00:00:00+00:00"
END = "2026-03-01T00:00:00+00:00"
HOLDOUT_END = "2026-04-01T00:00:00+00:00"
DIGEST_A = "a" * 64
DIGEST_B = "b" * 64


def case(candidate_id, net, stress, *, drawdown=1.0, trades=20, days=60.0,
         template_id=None, parameters=None):
    segment = {"start": START, "end": END, "stressNetPnl": stress / 3,
               "closedTradeCount": max(1, trades // 3)}
    baseline = {"netPnl": net, "stressNetPnl": stress, "maxDrawdownPercent": drawdown,
                "stressMaxDrawdownPercent": drawdown, "closedTradeCount": trades,
                "tradingDays": days, "totalCost": 1.0, "stressTotalCost": 2.0}
    return {
        "id": candidate_id, "candidateId": candidate_id,
        "templateId": template_id or candidate_id, "name": candidate_id,
        "parameters": parameters or {}, "stressNetPnl": stress, "fundingPnl": 0.0,
        "stressTotalCost": 2.0, "stressMaxDrawdownPercent": drawdown,
        "closedTradeCount": trades, "segments": [copy.deepcopy(segment) for _ in range(3)],
        "assessment": {"status": "NO_FAILURE_DETECTED", "reasons": []},
        "paths": {"highFirst": {"baseline": copy.deepcopy(baseline)}},
    }


def report(cases, *, start=START, end=END):
    return {"engine": {"name": "local-double", "version": "fixture"},
            "instId": "BTC-USDT-SWAP", "bar": "4H", "bars": 500, "warmupBars": 100,
            "inputDigest": "f" * 64, "fundingEvents": 12,
            "start": start, "end": end, "cases": cases}


def request(cases, *, baseline="baseline", risk=None, capital=10000):
    return {
        "instId": "BTC-USDT-SWAP", "bar": "4H", "capital": capital, "rate": 0.0005,
        "slippageBps": 2, "unitVolume": 1, "includeFunding": True,
        "baselineId": baseline,
        "risk": risk or {"minClosedTrades": 10, "minTradingDays": 30, "maxDrawdownPercent": 10},
        "cases": [{"candidateId": row["id"], "templateId": row["templateId"],
                   "parameters": row["parameters"]} for row in cases],
    }


def evaluator(*cases):
    by_id = {row["id"]: row for row in cases}

    def evaluate(payload):
        selected = []
        for item in payload["cases"]:
            row = copy.deepcopy(by_id[item["candidateId"]])
            row.update(id=item["candidateId"], candidateId=item["candidateId"],
                       templateId=item["templateId"], parameters=item["parameters"],
                       strategyVersion=payload["candidateVersions"][item["candidateId"]])
            selected.append(row)
        return report(selected)

    return evaluate


def registered(payload, cases, *, validation=(START, END), holdout=(END, HOLDOUT_END),
               evidence=None):
    candidates = [{
        "candidateId": row["id"], "templateId": row["templateId"],
        "parameters": row["parameters"], "strategyVersion": "v-" + row["id"],
    } for row in cases]
    target = cases[-1]
    item = {
        "taskType": "OUT_OF_SAMPLE", "taskId": "oos-1", "versionNumber": 1,
        "candidateId": target["id"], "strategyVersion": "v-" + target["id"],
        "window": {"from": validation[0], "to": validation[1]},
        "inputDigest": DIGEST_A, "resultDigest": DIGEST_B, "verified": True,
    }
    if evidence:
        item.update(evidence)
    payload["registration"] = {
        "validationWindow": {"from": validation[0], "to": validation[1]},
        "holdoutWindow": {"from": holdout[0], "to": holdout[1]},
        "candidates": candidates,
        "evidence": [item],
    }
    return payload


class StrategyCompetitionTests(unittest.TestCase):
    def test_ordinary_replay_without_registration_never_selects_champion(self):
        baseline, alpha, beta = case("baseline", 5, 4), case("alpha", 20, 14), case("beta", 12, 8)
        result = run_competition(request([baseline, alpha, beta]), evaluator(baseline, alpha, beta))
        rows = {row["candidateId"]: row for row in result["candidates"]}
        self.assertEqual(result["selection"]["window"], "ORDINARY_REPLAY_COMPARISON")
        self.assertTrue(result["ordinaryReplayOnly"])
        self.assertIsNone(result["champion"])
        self.assertIsNone(result["candidateRecord"])
        self.assertFalse(result["selection"]["independentValidationChampion"])
        self.assertEqual(rows["alpha"]["status"], "REPLAY_RANKED")
        self.assertEqual(result["ranking"], ["alpha", "beta"])

    def test_shuffled_candidate_order_recomputes_identical_ranking_and_digests(self):
        baseline, alpha, beta = case("baseline", 5, 4), case("alpha", 20, 14), case("beta", 12, 8)
        first = run_competition(request([baseline, alpha, beta]), evaluator(baseline, alpha, beta))
        second = run_competition(request([beta, baseline, alpha]), evaluator(baseline, alpha, beta))
        self.assertEqual(first["ranking"], ["alpha", "beta"])
        self.assertEqual(first["ranking"], second["ranking"])
        self.assertEqual(first["inputDigest"], second["inputDigest"])
        self.assertEqual(first["outputDigest"], second["outputDigest"])

    def test_verified_registration_selects_candidate_only_champion(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = registered(request([baseline, alpha]), [baseline, alpha])
        result = run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(result["selection"]["window"], "REGISTERED_VALIDATION")
        self.assertTrue(result["registration"]["registrationVerified"])
        self.assertIsInstance(result["registration"]["evidence"], list)
        self.assertEqual(result["registration"]["evidence"][0]["candidateId"], "alpha")
        self.assertEqual(result["champion"], "alpha")
        self.assertEqual(result["candidateRecord"]["state"], "CANDIDATE_ONLY")
        self.assertFalse(result["candidateRecord"]["promotion"])
        self.assertFalse(result["candidateRecord"]["executionStarted"])
        self.assertEqual(result["selection"]["holdoutWindow"]["from"], END)

    def test_same_input_is_byte_for_byte_recomputable(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = request([baseline, alpha], risk={"minClosedTrades": 10, "minTradingDays": 30,
                                                    "maxDrawdownPercent": 20})
        first = run_competition(payload, evaluator(baseline, alpha))
        second = run_competition(copy.deepcopy(payload), evaluator(baseline, alpha))
        self.assertEqual(first, second)

    def test_exact_tie_shares_rank_and_uses_id_only_for_stable_order(self):
        baseline, alpha, beta = case("baseline", 0, 0), case("alpha", 20, 10), case("beta", 20, 10)
        result = run_competition(request([baseline, alpha, beta]), evaluator(baseline, alpha, beta))
        rows = {row["candidateId"]: row for row in result["candidates"]}
        self.assertEqual(rows["alpha"]["rank"], 1)
        self.assertEqual(rows["beta"]["rank"], 1)
        self.assertEqual(rows["alpha"]["tiedWith"], ["beta"])
        self.assertEqual(rows["beta"]["tiedWith"], ["alpha"])
        self.assertTrue(rows["alpha"]["tied"])
        self.assertEqual(result["ranking"], ["alpha", "beta"])
        self.assertIsNone(result["champion"])

    def test_all_losing_candidates_leave_no_champion(self):
        baseline, alpha, beta = case("baseline", -1, -2), case("alpha", -5, -8), case("beta", -3, -6)
        result = run_competition(request([baseline, alpha, beta]), evaluator(baseline, alpha, beta))
        rows = {row["candidateId"]: row for row in result["candidates"]}
        self.assertEqual(rows["alpha"]["status"], "ELIMINATED")
        self.assertIn("NON_POSITIVE_NET", [reason["code"] for reason in rows["alpha"]["eliminationReasons"]])
        self.assertTrue(result["allEliminated"])
        self.assertTrue(result["noQualifiedStrategy"])
        self.assertIsNone(result["champion"])
        self.assertIsNone(result["candidateRecord"])

    def test_insufficient_sample_is_eliminated_without_shortening_threshold(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 50, 40, trades=5)
        result = run_competition(request([baseline, alpha]), evaluator(baseline, alpha))
        row = next(item for item in result["candidates"] if item["candidateId"] == "alpha")
        self.assertEqual(row["status"], "ELIMINATED")
        self.assertIn("INSUFFICIENT_SAMPLE", [reason["code"] for reason in row["eliminationReasons"]])
        self.assertEqual(row["metrics"]["closedTradeCount"], 5)

    def test_one_sided_market_requires_increment_over_baseline(self):
        baseline = case("baseline", 120, 110)
        alpha, beta = case("alpha", 80, 70), case("beta", 100, 90)
        result = run_competition(request([baseline, alpha, beta]), evaluator(baseline, alpha, beta))
        rows = {row["candidateId"]: row for row in result["candidates"]}
        for candidate in ("alpha", "beta"):
            self.assertFalse(rows[candidate]["eligible"])
            self.assertIn("BENCHMARK_NOT_BEATEN",
                          [reason["code"] for reason in rows[candidate]["eliminationReasons"]])
        self.assertTrue(result["allEliminated"])

    def test_doubled_cost_turns_a_profitable_candidate_into_eliminated(self):
        baseline, alpha, beta = case("baseline", 5, 5), case("alpha", 20, -1), case("beta", 15, 8)
        result = run_competition(request([baseline, alpha, beta]), evaluator(baseline, alpha, beta))
        rows = {row["candidateId"]: row for row in result["candidates"]}
        self.assertEqual(rows["alpha"]["status"], "ELIMINATED")
        self.assertEqual([reason["code"] for reason in rows["alpha"]["eliminationReasons"]],
                         ["COST_STRESS_FAILED"])
        self.assertEqual(rows["beta"]["status"], "REPLAY_RANKED")
        self.assertIsNone(result["champion"])
        self.assertEqual(result["cost"]["stressMultiplier"], 2)
        self.assertAlmostEqual(result["cost"]["stressBps"], result["cost"]["baseBps"] * 2)

    def test_mixed_failures_can_eliminate_every_candidate(self):
        baseline = case("baseline", 5, 5)
        sample, cost, drawdown = (case("sample", 40, 30, trades=3), case("cost", 20, -1),
                                  case("drawdown", 30, 20, drawdown=15))
        result = run_competition(request([baseline, sample, cost, drawdown]),
                                 evaluator(baseline, sample, cost, drawdown))
        codes = {row["candidateId"]: [reason["code"] for reason in row["eliminationReasons"]]
                 for row in result["candidates"] if row["candidateId"] != "baseline"}
        self.assertIn("INSUFFICIENT_SAMPLE", codes["sample"])
        self.assertIn("COST_STRESS_FAILED", codes["cost"])
        self.assertIn("DRAWDOWN_LIMIT", codes["drawdown"])
        self.assertEqual(result["ranking"], ["sample", "drawdown", "cost"])
        self.assertTrue(result["allEliminated"])
        self.assertIsNone(result["champion"])
        self.assertIsNone(result["candidateRecord"])

    def test_overlapping_registered_windows_are_rejected(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = registered(request([baseline, alpha]), [baseline, alpha],
                             validation=(START, HOLDOUT_END),
                             holdout=("2026-02-15T00:00:00+00:00", HOLDOUT_END))
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "HOLDOUT_OVERLAPS_SELECTION")

    def test_holdout_candle_and_input_window_are_isolated(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = registered(request([baseline, alpha]), [baseline, alpha])
        payload["candles"] = [{"datetime": "2026-03-05T00:00:00+00:00"}]
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "HOLDOUT_LEAKAGE")
        payload = registered(request([baseline, alpha]), [baseline, alpha])
        payload["start"] = "2026-03-05T00:00:00+00:00"
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "HOLDOUT_LEAKAGE")

    def test_validation_window_must_cover_replay_range(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = registered(request([baseline, alpha]), [baseline, alpha],
                             validation=("2026-01-10T00:00:00+00:00", END))
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "SELECTION_WINDOW_MISMATCH")

    def test_direct_window_declaration_is_rejected(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = request([baseline, alpha])
        payload["holdoutWindow"] = {"from": END, "to": HOLDOUT_END}
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "REGISTRATION_INVALID")

    def test_extra_missing_and_duplicate_engine_candidates_are_rejected(self):
        baseline, alpha, extra = (case("baseline", 1, 1), case("alpha", 8, 6),
                                  case("extra", 20, 18))
        payload = request([baseline, alpha])
        for cases in ([baseline, alpha, extra], [baseline],
                      [baseline, alpha, alpha]):
            with self.assertRaises(CompetitionError) as failure:
                run_competition(payload, lambda _, rows=cases: report(copy.deepcopy(rows)))
            self.assertEqual(failure.exception.code, "CANDIDATE_SET_MISMATCH")

    def test_engine_parameters_and_versions_must_match_frozen_request(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)

        def wrong(payload):
            result = evaluator(baseline, alpha)(payload)
            result["cases"][1]["parameters"] = {"fast_window": 999}
            return result

        with self.assertRaises(CompetitionError) as failure:
            run_competition(request([baseline, alpha]), wrong)
        self.assertEqual(failure.exception.code, "CANDIDATE_SET_MISMATCH")

        def wrong_version(payload):
            result = evaluator(baseline, alpha)(payload)
            result["cases"][1]["strategyVersion"] = "other-version"
            return result

        with self.assertRaises(CompetitionError) as failure:
            run_competition(request([baseline, alpha]), wrong_version)
        self.assertEqual(failure.exception.code, "CANDIDATE_SET_MISMATCH")

    def test_same_template_different_parameters_have_distinct_identity(self):
        first = case("double-ma-fast", 5, 4, template_id="double-ma",
                     parameters={"fast_window": 8, "slow_window": 21})
        second = case("double-ma-slow", 12, 10, template_id="double-ma",
                      parameters={"fast_window": 12, "slow_window": 34})
        baseline = case("baseline", 1, 1)
        result = run_competition(request([baseline, first, second], baseline="baseline"),
                                 evaluator(baseline, first, second))
        ids = [row["candidateId"] for row in result["candidates"]]
        self.assertEqual(set(ids), {"baseline", "double-ma-fast", "double-ma-slow"})
        self.assertNotEqual(result["candidates"][1]["candidateVersion"],
                            result["candidates"][2]["candidateVersion"])

    def test_registered_unregistered_reference_and_wrong_evidence_fail_closed(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = registered(request([baseline, alpha]), [baseline, alpha])
        payload["registration"]["evidence"][0]["resultDigest"] = "not-a-digest"
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "EVIDENCE_INVALID")
        payload = registered(request([baseline, alpha]), [baseline, alpha],
                             evidence={"window": {"from": "2026-03-01T00:00:00+00:00",
                                                  "to": "2026-03-10T00:00:00+00:00"}})
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "EVIDENCE_WINDOW_MISMATCH")
        payload = registered(request([baseline, alpha]), [baseline, alpha],
                             evidence={"strategyVersion": "wrong-version"})
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "EVIDENCE_VERSION_MISMATCH")

    def test_small_capital_is_supported_as_limited_research_budget(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        result = run_competition(request([baseline, alpha], capital=200),
                                 evaluator(baseline, alpha))
        self.assertEqual(result["capital"]["amountUsdt"], 200)
        self.assertEqual(result["capital"]["scope"], "PER_CANDIDATE_INDEPENDENT")
        self.assertFalse(result["capital"]["merged"])
        self.assertTrue(result["budget"]["limited"])
        self.assertTrue(result["budget"]["smallCapital"])
        self.assertEqual(result["budget"]["deployedCapitalUsdt"], 0)
        self.assertEqual(result["budget"]["ordersSubmitted"], 0)

    def test_capital_is_independent_and_output_never_claims_exchange_fills(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        result = run_competition(request([baseline, alpha]), evaluator(baseline, alpha))
        self.assertEqual(result["capital"], {
            "amountUsdt": 10000.0, "scope": "PER_CANDIDATE_INDEPENDENT",
            "merged": False, "aggregateCapitalUsdt": None})
        self.assertEqual(result["executionMode"], "research")
        self.assertFalse(result["paperFillsConfirmedByExchange"])
        self.assertFalse(result["strategyStarted"])
        self.assertEqual(result["ordersSubmitted"], 0)
        self.assertIsNone(result["candidateRecord"])
        self.assertFalse(result["selection"]["holdoutUsedForComparison"])

    def test_references_are_bounded_sorted_and_bound_into_digest(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = request([baseline, alpha])
        payload["references"] = [
            {"taskType": "OUT_OF_SAMPLE", "taskId": "oos-2", "inputDigest": DIGEST_A,
             "resultDigest": DIGEST_B, "algorithmVersion": "oos-walk-forward-2", "verified": True},
            {"taskType": "BACKTEST", "taskId": "bt-1", "inputDigest": DIGEST_A,
             "resultDigest": DIGEST_B, "algorithmVersion": "backtest-1", "verified": True},
        ]
        result = run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual([item["taskId"] for item in result["references"]], ["bt-1", "oos-2"])
        self.assertEqual(len(result["referenceDigest"]), 64)
        payload["references"][0]["taskId"] = "oos-3"
        changed = run_competition(payload, evaluator(baseline, alpha))
        self.assertNotEqual(result["inputDigest"], changed["inputDigest"])

    def test_unverified_and_unknown_reference_fail_closed(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = request([baseline, alpha])
        payload["references"] = [{"taskType": "BACKTEST", "taskId": "bt-1",
                                  "inputDigest": DIGEST_A, "resultDigest": DIGEST_B,
                                  "algorithmVersion": "backtest-1"}]
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "REFERENCE_UNVERIFIED")
        payload["references"] = [{"taskType": "ORDER", "taskId": "x", "inputDigest": DIGEST_A,
                                  "resultDigest": DIGEST_B, "algorithmVersion": "v", "verified": True}]
        with self.assertRaises(CompetitionError) as failure:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(failure.exception.code, "REFERENCE_INVALID")

    def test_missing_baseline_and_failed_baseline_are_rejected(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        payload = request([baseline, alpha])
        payload["baselineId"] = "absent"
        with self.assertRaises(CompetitionError) as missing:
            run_competition(payload, evaluator(baseline, alpha))
        self.assertEqual(missing.exception.code, "BASELINE_MISSING")
        payload["baselineId"] = "baseline"
        failed_baseline = {**baseline, "error": "no data"}
        with self.assertRaises(CompetitionError) as unavailable:
            run_competition(payload, evaluator(failed_baseline, alpha))
        self.assertEqual(unavailable.exception.code, "BASELINE_UNAVAILABLE")

    def test_failed_candidate_is_recorded_then_eliminated(self):
        baseline, alpha = case("baseline", 1, 1), case("alpha", 8, 6)
        failed_alpha = {"id": "alpha", "candidateId": "alpha", "templateId": "alpha",
                        "name": "alpha", "parameters": {}, "error": "bad input"}
        result = run_competition(request([baseline, alpha]),
                                 evaluator(baseline, failed_alpha))
        row = next(item for item in result["candidates"] if item["candidateId"] == "alpha")
        self.assertEqual(row["status"], "ELIMINATED")
        self.assertEqual(row["eliminationReasons"][0]["code"], "EXECUTION_ERROR")
        self.assertFalse(row["dataComplete"])
        self.assertEqual(result["dataIntegrity"]["status"], "INCOMPLETE")
        self.assertEqual(result["dataIntegrity"]["computedCount"], 1)
        self.assertEqual(result["algorithmVersion"], ALGORITHM_VERSION)


if __name__ == "__main__":
    unittest.main()
