"""Regression tests for the deterministic V12.7 Q71 migration model."""
import ast
import copy
import unittest
from pathlib import Path

import round7_model12 as m

AS_OF = 1_800_000_000_000
SIGNERS = {"local-fixture-auditor": "unit-test-only-v12.7-key"}
ROOTS = {"local-fixture-archive-root": "unit-test-root-key-v12.7"}


def fixture():
    return copy.deepcopy(m.build_fixture_context(AS_OF, SIGNERS, ROOTS))


def clone_gate_context():
    c = fixture()
    return c, c["gateReceipts"]


def rebind_gate(receipt, key="unit-test-only-v12.7-key"):
    signed = m.sign_gate_receipt(receipt, key)
    receipt.clear(); receipt.update(signed)


class GateTests(unittest.TestCase):
    def test_valid_and_bound_receipts(self):
        c, receipts = clone_gate_context()
        result = m.evaluate_gate_set(receipts, expected_ledger=c["expectedLedgerFingerprint"],
                                     expected_account=m.UNIFIED_ACCOUNT_ID, as_of_ms=AS_OF,
                                     trusted_signers=SIGNERS, expected_evidence=c["expectedEvidence"])
        self.assertTrue(result["allValid"])
        self.assertEqual(result["counts"], {g: 1 for g in m.GATE_IDS})

    def test_missing_duplicate_extra_stale_expired_and_mismatched_gates(self):
        c, receipts = clone_gate_context()
        args = dict(expected_ledger=c["expectedLedgerFingerprint"],
                    expected_account=m.UNIFIED_ACCOUNT_ID, as_of_ms=AS_OF,
                    trusted_signers=SIGNERS, expected_evidence=c["expectedEvidence"])
        self.assertIn("missing_gate:ledgerConsistency", m.evaluate_gate_set(receipts[:-1], **args)["blockers"])
        dup = receipts[:-1] + [copy.deepcopy(receipts[0])]
        self.assertIn("duplicate_gate:deployment", m.evaluate_gate_set(dup, **args)["blockers"])
        extra = receipts + [dict(copy.deepcopy(receipts[0]), gate="other")]
        self.assertIn("extra_gate", m.evaluate_gate_set(extra, **args)["blockers"])
        stale = copy.deepcopy(receipts)
        stale[0]["observedAt"] = AS_OF - 400_000
        rebind_gate(stale[0])
        self.assertIn("receipt_stale", m.evaluate_gate_set(stale, **args)["blockers"])
        expired = copy.deepcopy(receipts)
        expired[1]["validUntil"] = AS_OF
        rebind_gate(expired[1])
        self.assertIn("receipt_expired", m.evaluate_gate_set(expired, **args)["blockers"])
        tampered = copy.deepcopy(receipts)
        tampered[2]["auditor"] = "other"
        self.assertIn("binding_digest_mismatch", m.evaluate_gate_set(tampered, **args)["blockers"])
        mismatch = copy.deepcopy(receipts)
        mismatch[3]["observedHash"] = "f" * 64
        rebind_gate(mismatch[3])
        self.assertIn("observed_digest_mismatch", m.evaluate_gate_set(mismatch, **args)["blockers"])
        for field, value, problem in (("accountId", "other", "account_mismatch"),
                                      ("environment", "demo", "environment_mismatch"),
                                      ("source", "", "source_missing"),
                                      ("shadowLedgerFingerprint", "e" * 64, "shadow_ledger_fingerprint_mismatch")):
            changed = copy.deepcopy(receipts[0])
            changed[field] = value
            rebind_gate(changed)
            one = m.validate_gate_receipt(changed, expected_ledger=c["expectedLedgerFingerprint"],
                                          expected_account=m.UNIFIED_ACCOUNT_ID, as_of_ms=AS_OF,
                                          trusted_signers=SIGNERS, expected_evidence=c["expectedEvidence"])
            self.assertIn(problem, one["blockers"])


class ShadowAndPlanTests(unittest.TestCase):
    def test_new_shadow_fail_closed(self):
        c = fixture()
        cases = [(("running", False), "new_shadow_not_active"),
                 (("active", False), "new_shadow_not_active"),
                 (("paused", True), "new_shadow_writer_unavailable"),
                 (("error", "bad"), "new_shadow_has_error"),
                 (("initialCapital", 1000), "new_shadow_capital_not_200"),
                 (("writerCount", 2), "new_shadow_writer_or_reconciliation_invalid"),
                 (("reconciled", None), "new_shadow_writer_or_reconciliation_invalid"),
                 (("leverageConsistentByProduct", False), "new_shadow_leverage_policy_invalid"),
                 (("ledgerFingerprint", "a" * 64), "new_shadow_ledger_mismatch"),
                 (("observedAt", AS_OF - 400_000), "new_shadow_snapshot_stale_or_invalid")]
        for (key, value), expected in cases:
            shadow = copy.deepcopy(c["newShadow"])
            shadow[key] = value
            r = m.validate_new_shadow(shadow, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF)
            self.assertFalse(r["valid"])
            self.assertIn(expected, r["blockers"])

    def test_pre_runtime_requires_exactly_one_unified_and_all_old_writers(self):
        c = fixture()
        r = m.validate_pre_runtime(c["runtimeBefore"], expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF)
        self.assertTrue(r["valid"])
        for mutate in (lambda x: x["unifiedShadows"].append(copy.deepcopy(x["unifiedShadows"][0])),
                       lambda x: x["unifiedShadows"].clear(),
                       lambda x: x["legacyUnits"].pop(),
                       lambda x: x["legacyUnits"][0].update(writeEnabled=False),
                       lambda x: x.update(observedAt=AS_OF - 999999)):
            x = copy.deepcopy(c["runtimeBefore"]); mutate(x)
            self.assertFalse(m.validate_pre_runtime(x, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF)["valid"])

    def test_valid_plan_dry_run_and_callback_order_stops_on_failure(self):
        c = fixture()
        plan = m.plan_migration(c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertTrue(plan["allowMigrationWrites"])
        self.assertEqual([x["phase"] for x in plan["plan"]], list(m.PHASE_ORDER))
        dry = m.execute_sequence(c, {}, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS, dry_run=True)
        self.assertEqual((dry["status"], dry["executed"], dry["writeCount"]), ("PLANNED", [], 0))
        calls = []
        def ok(phase):
            calls.append(phase); return True
        failed = dict({p: ok for p in m.PHASE_ORDER})
        failed["freezeArchives"] = lambda p: (calls.append(p), False)[1]
        result = m.execute_sequence(c, failed, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS, dry_run=False)
        self.assertEqual(result["status"], "HALTED")
        self.assertEqual(calls, ["preflight", "verifyNewShadow", "verifyGates", "stopOldWriters", "freezeArchives"])
        self.assertNotIn("verifyArchive", calls)
        self.assertEqual(result["writeCount"], 1)
        self.assertEqual(m.execute_sequence(c, {}, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS, dry_run=False)["status"], "BLOCKED_WITHOUT_EXECUTION")

    def test_failed_gate_prevents_every_write_callback(self):
        c = fixture(); c["gateReceipts"].pop(); calls = []
        result = m.execute_sequence(c, {p: lambda x: calls.append(x) or True for p in m.PHASE_ORDER}, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS, dry_run=False)
        self.assertEqual(result["status"], "BLOCKED"); self.assertEqual(calls, []); self.assertEqual(result["writeCount"], 0)


class ArchiveTests(unittest.TestCase):
    def test_valid_archive_exact_entries_and_monitor_digest(self):
        c = fixture(); r = m.validate_archive(c["expectedArchive"], c["observedArchive"],
                                               expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)
        self.assertTrue(r["valid"]); self.assertIsNotNone(r["archiveDigest"])

    def test_missing_extra_duplicate_identity_and_expected_spec(self):
        c = fixture()
        for name, mutate, problem in [
            ("missing", lambda x: x["entries"].pop(), "missing_archive_entries"),
            ("extra", lambda x: x["entries"].append(dict(copy.deepcopy(x["entries"][0]), entryId="extra", relativePath="x")), "extra_archive_entries"),
            ("duplicate", lambda x: x["entries"].append(copy.deepcopy(x["entries"][0])), "duplicate_archive_identity")]:
            obs = copy.deepcopy(c["observedArchive"]); mutate(obs)
            r = m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)
            self.assertFalse(r["valid"]); self.assertTrue(any(p in b for b in r["blockers"] for p in [problem]))
        exp = copy.deepcopy(c["expectedArchive"]); exp["expectedEntries"].pop()
        r = m.validate_archive(exp, c["observedArchive"], expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)
        self.assertFalse(r["valid"]); self.assertIn("expected_archive_identity_set_mismatch", r["blockers"])

    def test_tamper_size_path_modification_mutable_manifest_and_monitor(self):
        c = fixture()
        cases = [(("sha256", "b" * 64), "archive_entry_field_mismatch"), (("size", 7), "archive_entry_field_mismatch"),
                 (("relativePath", "other"), "archive_entry_field_mismatch"), (("immutable", False), "archive_entry_mutable"),
                 (("modifiedAt", c["observedArchive"]["frozenAt"] + 1), "archive_entry_modified_after_freeze")]
        for (key, value), problem in cases:
            obs = copy.deepcopy(c["observedArchive"]); obs["entries"][-2][key] = value
            r = m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)
            self.assertIn(problem, " ".join(r["blockers"]))
        obs = copy.deepcopy(c["observedArchive"]); obs["immutable"] = False
        self.assertIn("archive_marked_mutable", m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])
        obs = copy.deepcopy(c["observedArchive"]); obs["manifestDigest"] = "c" * 64
        self.assertIn("observed_manifest_digest_mismatch", m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])
        obs = copy.deepcopy(c["observedArchive"]); obs["monitorSnapshotDigest"] = "d" * 64
        self.assertIn("monitor_snapshot_digest_mismatch", m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])

    def test_archive_staleness_and_timestamp_order(self):
        c = fixture(); obs = copy.deepcopy(c["observedArchive"]); obs["observedAt"] = AS_OF - m.MAX_ARCHIVE_AGE_MS - 1
        self.assertIn("archive_observation_stale", m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])
        obs = copy.deepcopy(c["observedArchive"]); obs["observedAt"] = obs["frozenAt"] - 1
        self.assertIn("archive_timestamp_order_invalid", m.validate_archive(c["expectedArchive"], obs, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])


class RuntimeAndDispositionTests(unittest.TestCase):
    def test_only_one_writer_and_archive_services_read_only(self):
        c = fixture(); r = m.validate_runtime_after(c["runtimeAfter"], expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF)
        self.assertTrue(r["valid"]); self.assertEqual(r["activeUnifiedWriterCount"], 1)
        # Explicit variants preserve list comprehension readability.
        variants = [lambda x: x["unifiedShadows"].append(copy.deepcopy(x["unifiedShadows"][0])),
                    lambda x: x["unifiedShadows"].clear(),
                    lambda x: x["legacyUnits"][0].update(running=True),
                    lambda x: x["legacyUnits"][0].update(writeEnabled=True),
                    lambda x: x["legacyUnits"][0].update(state="running"),
                    lambda x: x["archiveServices"][0].update(readOnly=False),
                    lambda x: x["archiveServices"][1].update(writeEnabled=True),
                    lambda x: x["archiveServices"].clear(),
                    lambda x: x["unifiedShadows"][0].update(ledgerFingerprint="a" * 64)]
        expected = ["expected_exactly_one_unified_shadow_after_cutover", "expected_exactly_one_unified_shadow_after_cutover",
                    "legacy_writer_still_enabled", "legacy_writer_still_enabled", "legacy_runtime_state_mismatch",
                    "archive_service_not_read_only", "archive_service_not_read_only", "archive_service_identity_set_mismatch",
                    "unified_shadow_ledger_mismatch"]
        for mutate, message in zip(variants, expected):
            obj = copy.deepcopy(c["runtimeAfter"]); mutate(obj)
            result = m.validate_runtime_after(obj, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF)
            self.assertFalse(result["valid"]); self.assertTrue(any(b.startswith(message) for b in result["blockers"]))

    def test_exact_eight_dispositions_and_receipt_integrity(self):
        c = fixture(); digest = c["archiveResult"]["archiveDigest"]
        r = m.validate_dispositions(c["dispositions"], expected_archive_digest=digest, as_of_ms=AS_OF)
        self.assertTrue(r["valid"])
        for mutate, problem in [
            (lambda x: x.pop(), "disposition_identity_set_mismatch"),
            (lambda x: x.append(copy.deepcopy(x[0])), "duplicate_disposition_identity"),
            (lambda x: x[0].update(disposition="research_benchmark"), "disposition_mismatch"),
            (lambda x: x[0].update(writeEnabled=True), "disposition_keeps_writer_active"),
            (lambda x: x[0].update(preservedHistory=False), "disposition_history_or_effect_invalid"),
            (lambda x: x[0].update(archiveDigest="f" * 64), "disposition_archive_digest_mismatch"),
            (lambda x: x[0].update(recordedAt=AS_OF - m.MAX_ARCHIVE_AGE_MS - 1), "disposition_timestamp_invalid")]:
            obj = copy.deepcopy(c["dispositions"]); mutate(obj)
            result = m.validate_dispositions(obj, expected_archive_digest=digest, as_of_ms=AS_OF)
            self.assertFalse(result["valid"]); self.assertTrue(any(problem in b for b in result["blockers"]))
        obj = copy.deepcopy(c["dispositions"]); obj[0]["disposition"] = m.DISPOSITIONS[m.LEGACY_UNITS[0]]; obj[0]["receiptDigest"] = "a" * 64
        self.assertIn("disposition_receipt_digest_mismatch:btc-volatility-control", m.validate_dispositions(obj, expected_archive_digest=digest, as_of_ms=AS_OF)["blockers"])


class CompletionAndGuardTests(unittest.TestCase):
    def test_valid_completion_and_phase_sequence_failures(self):
        c = fixture(); r = m.validate_completion_evidence(c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertTrue(r["allValid"], r["blockers"])
        receipt = c["completionReceipt"]
        mutations = [(lambda x: x["phaseReceipts"].pop(), "phase_sequence_incomplete_reordered_or_skipped"),
                     (lambda x: x["phaseReceipts"].__setitem__(slice(0,2), x["phaseReceipts"][1::-1]), "phase_sequence_incomplete_reordered_or_skipped"),
                     (lambda x: x["phaseReceipts"][0].update(status="failed"), "phase_order_or_status_invalid"),
                     (lambda x: x["gateReceiptDigests"].pop("ledgerConsistency"), "completion_gate_receipt_set_invalid"),
                     (lambda x: x.update(status="partial"), "completion_status_not_completed"),
                     (lambda x: x.update(archiveDigest="a" * 64), "completion_archive_digest_mismatch")]
        for mutate, problem in mutations:
            rc = copy.deepcopy(receipt); mutate(rc)
            if problem not in ("completion_archive_digest_mismatch",):
                rc["receiptDigest"] = m.digest_value({k:v for k,v in rc.items() if k!="receiptDigest"})
            cc = copy.deepcopy(c); cc["completionReceipt"] = rc
            result = m.validate_completion_evidence(cc, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
            self.assertFalse(result["allValid"]); self.assertIn(problem, " ".join(result["blockers"]))
        rc = copy.deepcopy(receipt); rc["completedBy"] = "tamper"
        cc = copy.deepcopy(c); cc["completionReceipt"] = rc
        self.assertIn("completion_receipt_digest_mismatch", m.validate_completion_evidence(cc, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["blockers"])

    def test_duplicate_migration_idempotency_and_conflicts(self):
        c = fixture()
        candidate, validation = m.completion_candidate_digest(c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertTrue(validation["allValid"]); self.assertEqual(len(candidate), 64)
        self.assertEqual(m.decide_existing_migration(None, c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["decision"], "EXECUTE")
        done = {"status":"completed", "migrationId":c["migrationId"], "accountId":m.UNIFIED_ACCOUNT_ID,
                "candidateDigest":candidate, "receiptDigest":c["completionReceipt"]["receiptDigest"],
                "completionReceipt":c["completionReceipt"]}
        self.assertEqual(m.decide_existing_migration(done, c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["decision"], "ALREADY_COMPLETE")
        self.assertFalse(m.decide_existing_migration(done, c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["allowWrites"])
        partial = m.decide_existing_migration(dict(done, status="partial"), c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertEqual(partial["decision"], "MANUAL_REVIEW")
        self.assertEqual(m.decide_existing_migration(dict(done, candidateDigest="b"*64), c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["decision"], "MANUAL_REVIEW")
        self.assertEqual(m.decide_existing_migration(dict(done, migrationId="m2"), c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["decision"], "MANUAL_REVIEW")
        self.assertEqual(m.decide_existing_migration(dict(done, receiptDigest="b"*64), c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["decision"], "MANUAL_REVIEW")
        self.assertFalse(m.decide_existing_migration({}, c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)["allowWrites"])
        replay = copy.deepcopy(c); replay["existingMigration"] = done; calls = []
        result = m.execute_sequence(replay, {p: lambda x: calls.append(x) or True for p in m.PHASE_ORDER},
                                    as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS, dry_run=False)
        self.assertEqual(result["status"], "ALREADY_COMPLETE"); self.assertEqual(calls, []); self.assertEqual(result["writeCount"], 0)
        conflicted = copy.deepcopy(c); conflicted["existingMigration"] = dict(done, candidateDigest="b"*64)
        result = m.execute_sequence(conflicted, {p: lambda x: calls.append(x) or True for p in m.PHASE_ORDER},
                                    as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS, dry_run=False)
        self.assertEqual(result["status"], "MANUAL_REVIEW"); self.assertEqual(calls, [])

    def test_readonly_guard_detects_drift_and_unexpected_writes(self):
        c = fixture(); d = c["archiveResult"]["archiveDigest"]
        current = {"expectedArchive": c["expectedArchive"], "observedArchive": c["observedArchive"],
                   "runtime": c["runtimeAfter"], "guardWriteAttempted": False}
        r = m.evaluate_readonly_guard(d, current, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)
        self.assertTrue(r["healthy"]); self.assertFalse(r["writesAllowed"])
        obj = copy.deepcopy(current); obj["guardWriteAttempted"] = True
        self.assertIn("unexpected_guard_write_attempt", m.evaluate_readonly_guard(d, obj, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])
        obj = copy.deepcopy(current); obj["runtime"]["legacyUnits"][0]["writeEnabled"] = True
        self.assertFalse(m.evaluate_readonly_guard(d, obj, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["healthy"])
        self.assertIn("archive_changed_after_original_receipt", m.evaluate_readonly_guard("a"*64, current, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])

    def test_no_network_process_or_runtime_mutation_imports(self):
        tree = ast.parse((Path(__file__).parent/'round7_model12.py').read_text(encoding='utf-8'))
        names = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.Import): names.update(x.name.split('.')[0] for x in node.names)
            if isinstance(node, ast.ImportFrom) and node.module: names.add(node.module.split('.')[0])
        self.assertTrue(names.isdisjoint({'socket','requests','urllib','subprocess','docker','paramiko'}))
        self.assertNotIn('os', names)


class TrustAndTimelineTests(unittest.TestCase):
    def test_gate_signature_unknown_signer_wrong_key_and_expected_source(self):
        c = fixture(); receipt = copy.deepcopy(c["gateReceipts"][0])
        args = dict(expected_ledger=c["expectedLedgerFingerprint"],
                    expected_account=m.UNIFIED_ACCOUNT_ID, as_of_ms=AS_OF,
                    trusted_signers=SIGNERS, expected_evidence=c["expectedEvidence"])
        altered = copy.deepcopy(receipt); altered["sourceFingerprint"] = "f" * 64
        altered = m.sign_gate_receipt(altered, "unit-test-only-v12.7-key")
        self.assertIn("trusted_expected_mismatch:sourceFingerprint",
                      m.validate_gate_receipt(altered, **args)["blockers"])
        wrong = copy.deepcopy(receipt)
        wrong = m.sign_gate_receipt(wrong, "different-untrusted-key")
        self.assertIn("signature_mismatch", m.validate_gate_receipt(wrong, **args)["blockers"])
        unknown = copy.deepcopy(receipt); unknown["auditor"] = "unknown-signer"
        unknown = m.sign_gate_receipt(unknown, "unit-test-only-v12.7-key")
        self.assertIn("unknown_trusted_signer", m.validate_gate_receipt(unknown, **args)["blockers"])
        self.assertIn("trusted_expected_evidence_missing",
                      m.validate_gate_receipt(receipt, expected_ledger=c["expectedLedgerFingerprint"],
                        expected_account=m.UNIFIED_ACCOUNT_ID, as_of_ms=AS_OF,
                        trusted_signers=SIGNERS, expected_evidence={})["blockers"])

    def test_pre_runtime_rejects_other_environment_closed_and_bad_ledger(self):
        base = fixture()["runtimeBefore"]
        for key, value, problem in [
            ("accountId", "other", "pre_shadow_identity_mismatch"),
            ("environment", "real", "pre_shadow_identity_mismatch"),
            ("running", False, "pre_shadow_not_active_writer"),
            ("writeEnabled", False, "pre_shadow_not_active_writer"),
            ("writerCount", 99, "pre_shadow_writer_or_reconciliation_invalid"),
            ("reconciled", None, "pre_shadow_writer_or_reconciliation_invalid"),
            ("paused", True, "pre_shadow_paused_or_error"),
            ("initialCapital", 1000, "pre_shadow_capital_not_200"),
            ("ledgerFingerprint", "a" * 64, "pre_shadow_ledger_mismatch")]:
            obj = copy.deepcopy(base); obj["unifiedShadows"][0][key] = value
            result = m.validate_pre_runtime(obj, expected_ledger=fixture()["expectedLedgerFingerprint"], as_of_ms=AS_OF)
            self.assertFalse(result["valid"]); self.assertIn(problem, result["blockers"])

    def test_registered_max_age_and_prefix_policy_are_enforced(self):
        c = fixture(); expected = copy.deepcopy(c["expectedArchive"]); observed = copy.deepcopy(c["observedArchive"])
        expected["maxAgeMs"] = 0
        body = {k: expected.get(k) for k in ("archiveId","accountId","shadowLedgerFingerprint","issuedAt","frozenAt","validUntil","maxAgeMs","expectedEntries")}
        expected["manifestDigest"] = m.digest_value(body); observed["manifestDigest"] = expected["manifestDigest"]
        self.assertIn("archive_max_age_policy_invalid", m.validate_archive(expected, observed,
            expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])
        expected = copy.deepcopy(c["expectedArchive"]); observed = copy.deepcopy(c["observedArchive"])
        expected["maxAgeMs"] = 1000
        body = {k: expected.get(k) for k in ("archiveId","accountId","shadowLedgerFingerprint","issuedAt","frozenAt","validUntil","maxAgeMs","expectedEntries")}
        expected["manifestDigest"] = m.digest_value(body); observed["manifestDigest"] = expected["manifestDigest"]
        self.assertIn("archive_observation_stale", m.validate_archive(expected, observed,
            expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])

    def test_post_runtime_observed_before_migration_cannot_finish(self):
        c = fixture(); runtime = copy.deepcopy(c["runtimeAfter"])
        runtime["observedAt"] = c["completionReceipt"]["startedAt"] - 1
        runtime_check = m.validate_runtime_after(runtime, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF)
        self.assertTrue(runtime_check["valid"])
        obj = copy.deepcopy(c); obj["runtimeAfter"] = runtime
        phase_digests = m.phase_evidence_digests(obj)
        receipt = m.build_completion_receipt(
            migration_id=c["migrationId"], started_at=c["completionReceipt"]["startedAt"],
            completed_at=c["completionReceipt"]["completedAt"], gate_summary=c["gateSummary"],
            archive_digest=c["archiveResult"]["archiveDigest"],
            runtime_digest=runtime_check["runtimeDigest"],
            dispositions_digest=c["dispositionResult"]["dispositionsDigest"],
            phase_evidence=phase_digests, signing_key=SIGNERS["local-fixture-auditor"],
            completed_by="offline-fixture-operator")
        obj["completionReceipt"] = receipt
        result = m.validate_completion_evidence(obj, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertFalse(result["allValid"])
        self.assertIn("post_runtime_observation_outside_completion_window", result["blockers"])


class EightAccountArchiveAndSignedCompletionTests(unittest.TestCase):
    def test_seven_accounts_have_distinct_paths_and_old_plan_is_separate(self):
        c = fixture(); expected = c["expectedArchive"]["expectedEntries"]
        self.assertEqual(len(m.ARCHIVE_ACCOUNTS), 7)
        self.assertEqual([x["entryId"] for x in expected[:7]], list(m.LEGACY_UNITS[:7]))
        self.assertEqual(len({x["relativePath"] for x in expected}), len(expected))
        self.assertTrue(all(x["relativePath"] == "accounts/" + x["entryId"] + ".json"
                            for x in expected[:7]))
        self.assertEqual(expected[7]["entryId"], "old-4h-price-action-shadow")
        self.assertEqual(expected[7]["kind"], "plan")
        self.assertEqual(expected[7]["relativePath"], "plans/old-4h-shadow.json")
        self.assertTrue(all(x["kind"] == "account" for x in expected[:7]))
        observed = copy.deepcopy(c["observedArchive"])
        observed["entries"][4]["relativePath"] = observed["entries"][7]["relativePath"]
        result = m.validate_archive(c["expectedArchive"], observed, expected_ledger=c["expectedLedgerFingerprint"],
                                    as_of_ms=AS_OF, trusted_root_signers=ROOTS)
        self.assertFalse(result["valid"])
        self.assertTrue(any("duplicate_archive_relative_path" in x or "field_mismatch" in x for x in result["blockers"]))

    def test_account_history_required_fields_nonempty_and_semantic_digest(self):
        c = fixture(); base = c["observedArchive"]["entries"][0]["history"]
        self.assertTrue(m.validate_account_history(base, frozen_at=c["expectedArchive"]["frozenAt"])["valid"])
        for field in ("initialPrincipalUsdt", "positions", "orders", "fills", "fees", "slippage",
                      "funding", "strategyFreezeFingerprint", "sourceFingerprint", "signals",
                      "equityCurve", "gaps", "nextAdjustmentAt", "semanticCounts", "semanticDigest"):
            changed = copy.deepcopy(base); changed.pop(field)
            self.assertFalse(m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])["valid"], field)
        for field in m.ARCHIVE_ACCOUNT_LISTS:
            changed = copy.deepcopy(base); changed[field] = []
            changed["semanticCounts"][field] = 0
            changed["semanticDigest"] = m.digest_value({k: changed[k] for k in m.ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
            result = m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])
            self.assertFalse(result["valid"]); self.assertIn("account_history_list_empty_or_invalid:" + field, result["blockers"])
        changed = copy.deepcopy(base); changed["initialPrincipalUsdt"] = -1
        changed["semanticDigest"] = m.digest_value({k: changed[k] for k in m.ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
        self.assertIn("account_initial_principal_invalid", m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])["blockers"])
        changed = copy.deepcopy(base); changed["orders"][0]["orderId"] = "tampered"
        self.assertIn("account_semantic_digest_mismatch", m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])["blockers"])
        obj = copy.deepcopy(c); obj["observedArchive"]["entries"][0]["history"]["orders"] = []
        r = m.validate_archive(obj["expectedArchive"], obj["observedArchive"], expected_ledger=c["expectedLedgerFingerprint"],
                               as_of_ms=AS_OF, trusted_root_signers=ROOTS)
        self.assertFalse(r["valid"]); self.assertIn("account_history:btc-volatility-control:account_history_list_empty_or_invalid:orders", r["blockers"])

    def test_archive_root_requires_trusted_signature_and_equal_frozen_at(self):
        c = fixture(); expected = copy.deepcopy(c["expectedArchive"]); observed = copy.deepcopy(c["observedArchive"])
        expected["frozenAt"] -= 1
        body = {k: expected.get(k) for k in ("archiveId","accountId","shadowLedgerFingerprint","issuedAt","frozenAt","validUntil","maxAgeMs","expectedEntries","rootSigner","rootProtocol")}
        expected["manifestDigest"] = m.digest_value(body); expected["rootSignature"] = "a" * 64
        observed["frozenAt"] = expected["frozenAt"]; observed["manifestDigest"] = expected["manifestDigest"]; observed["rootSignature"] = expected["rootSignature"]
        r = m.validate_archive(expected, observed, expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)
        self.assertIn("archive_root_signature_mismatch", r["blockers"])
        r = m.validate_archive(c["expectedArchive"], c["observedArchive"], expected_ledger=c["expectedLedgerFingerprint"],
                               as_of_ms=AS_OF, trusted_root_signers={"other-root": "unit-test-root-key-v12.7"})
        self.assertIn("unknown_trusted_archive_root", r["blockers"])
        observed = copy.deepcopy(c["observedArchive"]); observed["frozenAt"] -= 1
        self.assertIn("observed_frozen_at_mismatch", m.validate_archive(c["expectedArchive"], observed,
            expected_ledger=c["expectedLedgerFingerprint"], as_of_ms=AS_OF, trusted_root_signers=ROOTS)["blockers"])

    def test_completion_requires_signed_actor_action_count_and_digests(self):
        c = fixture(); receipt = c["completionReceipt"]
        base = m.validate_completion_receipt(receipt, as_of_ms=AS_OF,
            expected_archive_digest=c["archiveResult"]["archiveDigest"],
            expected_runtime_digest=c["runtimeResult"]["runtimeDigest"],
            expected_dispositions_digest=c["dispositionResult"]["dispositionsDigest"],
            expected_gate_digests={gate: next(x["receiptDigest"] for x in c["gateSummary"]["items"] if x["gate"] == gate) for gate in m.GATE_IDS},
            expected_phase_digests=c["phaseEvidence"], trusted_signers=SIGNERS)
        self.assertTrue(base["valid"], base["blockers"])
        for mutate in (lambda r: r.update(completedBy="forged-operator"),
                       lambda r: r.update(executedActions=99),
                       lambda r: r.update(signature="a" * 64)):
            changed = copy.deepcopy(receipt); mutate(changed)
            changed["receiptDigest"] = m.digest_value({k:v for k,v in changed.items() if k not in ("receiptDigest","signature")})
            result = m.validate_completion_receipt(changed, as_of_ms=AS_OF,
                expected_archive_digest=c["archiveResult"]["archiveDigest"],
                expected_runtime_digest=c["runtimeResult"]["runtimeDigest"],
                expected_dispositions_digest=c["dispositionResult"]["dispositionsDigest"],
                expected_gate_digests={gate: next(x["receiptDigest"] for x in c["gateSummary"]["items"] if x["gate"] == gate) for gate in m.GATE_IDS},
                expected_phase_digests=c["phaseEvidence"], trusted_signers=SIGNERS)
            self.assertFalse(result["valid"])
            forged_context = copy.deepcopy(c); forged_context["completionReceipt"] = changed
            candidate_test, _ = m.completion_candidate_digest(c, as_of_ms=AS_OF,
                trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
            forged_existing = {"status":"completed", "migrationId":c["migrationId"],
                "accountId":m.UNIFIED_ACCOUNT_ID, "candidateDigest":candidate_test,
                "receiptDigest":changed["receiptDigest"], "completionReceipt":changed}
            decision = m.decide_existing_migration(forged_existing, forged_context, as_of_ms=AS_OF,
                trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
            self.assertEqual(decision["decision"], "MANUAL_REVIEW")
        candidate, validated = m.completion_candidate_digest(c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertTrue(validated["allValid"])
        completed = {"status":"completed", "migrationId":c["migrationId"], "accountId":m.UNIFIED_ACCOUNT_ID,
                     "candidateDigest":candidate, "receiptDigest":receipt["receiptDigest"], "completionReceipt":receipt}
        forged = copy.deepcopy(completed); forged["completionReceipt"]["completedBy"] = "forged"
        forged["receiptDigest"] = receipt["receiptDigest"]
        decision = m.decide_existing_migration(forged, c, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
        self.assertEqual(decision["decision"], "MANUAL_REVIEW")

    def test_phase_evidence_is_unique_and_missing_context_fails(self):
        c = fixture(); digests = c["phaseEvidence"]
        self.assertEqual(set(digests), set(m.PHASE_ORDER))
        self.assertEqual(len(set(digests.values())), len(m.PHASE_ORDER))
        for key in ("preflightSnapshot", "newShadow", "stopWritersReceipt", "guardReceipt", "runtimeBefore", "runtimeAfter"):
            changed = copy.deepcopy(c); changed.pop(key)
            result = m.validate_completion_evidence(changed, as_of_ms=AS_OF, trusted_signers=SIGNERS, trusted_root_signers=ROOTS)
            self.assertFalse(result["allValid"], key)
            self.assertTrue(result["blockers"], key)


class StrictAccountHistoryRecordTests(unittest.TestCase):
    def test_each_record_type_rejects_minimal_object_and_broken_reference(self):
        c = fixture(); base = c["observedArchive"]["entries"][0]["history"]
        for field in m.ARCHIVE_ACCOUNT_LISTS:
            changed = copy.deepcopy(base); changed[field] = [{"x": 1}]
            changed["semanticCounts"][field] = 1
            changed["semanticDigest"] = m.digest_value({k: changed[k] for k in m.ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
            result = m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])
            self.assertFalse(result["valid"], field)
        broken_cases = [
            ("fills", 0, "orderId", "missing-order"),
            ("fees", 0, "fillId", "missing-fill"),
            ("slippage", 0, "fillId", "missing-fill"),
            ("equityCurve", -1, "equity", base["currentBalanceUsdt"] + 1),
            ("funding", 0, "settledAt", c["expectedArchive"]["frozenAt"] + 1),
            ("gaps", 0, "reason", ""),
            ("nextAdjustmentAt", None, None, {"at": c["expectedArchive"]["frozenAt"], "schedule": ""}),
        ]
        for field, index, key, value in broken_cases:
            changed = copy.deepcopy(base)
            if field == "nextAdjustmentAt":
                changed[field] = value
            else:
                changed[field][index][key] = value
            changed["semanticDigest"] = m.digest_value({k: changed[k] for k in m.ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
            result = m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])
            self.assertFalse(result["valid"], (field, key))
        changed = copy.deepcopy(base); changed["fills"][0]["quantity"] = 0.02
        changed["semanticDigest"] = m.digest_value({k: changed[k] for k in m.ARCHIVE_ACCOUNT_REQUIRED if k != "semanticDigest"})
        self.assertIn("order_overfilled:fixture-order-btc-volatility-control",
                      m.validate_account_history(changed, frozen_at=c["expectedArchive"]["frozenAt"])["blockers"])

    def test_all_seven_accounts_carry_valid_distinct_histories(self):
        c = fixture(); histories = c["observedArchive"]["entries"]
        self.assertEqual(len(m.ARCHIVE_ACCOUNTS), 7)
        for entry in histories[:7]:
            self.assertEqual(entry["kind"], "account")
            self.assertTrue(m.validate_account_history(entry["history"], frozen_at=c["expectedArchive"]["frozenAt"])["valid"])
            self.assertEqual(entry["history"]["semanticCounts"],
                             {name: len(entry["history"][name]) for name in m.ARCHIVE_ACCOUNT_LISTS})
        self.assertEqual(len({e["history"]["semanticDigest"] for e in histories[:7]}), 7)
        self.assertEqual(histories[7]["history"] if "history" in histories[7] else None, None)

    def test_preflight_and_new_shadow_time_windows_and_runtime_binding(self):
        c = fixture()
        valid = m.validate_completion_evidence(c, as_of_ms=AS_OF, trusted_signers=SIGNERS,
                                               trusted_root_signers=ROOTS)
        self.assertTrue(valid["allValid"], valid["blockers"])
        moved = copy.deepcopy(c); moved["newShadow"]["observedAt"] = AS_OF - 99_000
        result = m.validate_completion_evidence(moved, as_of_ms=AS_OF, trusted_signers=SIGNERS,
                                                trusted_root_signers=ROOTS)
        self.assertFalse(result["allValid"])
        self.assertIn("new_shadow_outside_verify_phase", result["blockers"])
        self.assertIn("phase_specific_evidence_digest_mismatch:verifyNewShadow", result["blockers"])
        moved = copy.deepcopy(c); moved["runtimeBefore"]["observedAt"] = AS_OF - 115_000
        result = m.validate_completion_evidence(moved, as_of_ms=AS_OF, trusted_signers=SIGNERS,
                                                trusted_root_signers=ROOTS)
        self.assertFalse(result["allValid"])
        self.assertIn("runtime_before_outside_preflight_phase", result["blockers"])
        self.assertIn("phase_specific_evidence_digest_mismatch:preflight", result["blockers"])
        moved = copy.deepcopy(c); moved["runtimeBefore"]["legacyUnits"][0]["evidenceMutation"] = True
        result = m.validate_completion_evidence(moved, as_of_ms=AS_OF, trusted_signers=SIGNERS,
                                                trusted_root_signers=ROOTS)
        self.assertFalse(result["allValid"])
        self.assertIn("phase_specific_evidence_digest_mismatch:preflight", result["blockers"])


if __name__ == '__main__':
    unittest.main()
