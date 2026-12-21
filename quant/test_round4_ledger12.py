import copy
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest


sys.path.insert(0, str(Path(__file__).resolve().parent))

import round4_ledger12 as ledger


ACCOUNT = "offline-account"
WINDOW_START = "2026-12-17T00:00:00Z"
WINDOW_END = "2026-12-17T01:00:00Z"
SNAP_AT = "2026-12-17T00:00:00Z"
ORDER_AT = "2026-12-17T00:01:00Z"
ACK_AT = "2026-12-17T00:02:00Z"
FILL_AT = "2026-12-17T00:03:00Z"


def exchange_snapshot(
    *,
    at=SNAP_AT,
    position_mode="hedge",
    ledger_revision=0,
    ledger_event_head=None,
    available_balance=1000.0,
    total_equity=1000.0,
    margin_used=0.0,
    leverages=None,
    positions=None,
    orders=None,
    complete=None,
):
    complete_flags = {
        "balance": True,
        "positions": True,
        "leverage": True,
        "orders": True,
    }
    if complete is not None:
        complete_flags.update(complete)
    snapshot = {
        "accountId": ACCOUNT,
        "positionMode": position_mode,
        "ledgerRevision": ledger_revision,
        "sourceTimestamp": at,
        "complete": complete_flags,
        "balance": {
            "currency": "USDT",
            "totalEquity": total_equity,
            "availableBalance": available_balance,
            "marginUsed": margin_used,
        },
        "leverages": {"BTC": 5.0, "ETH": 5.0} if leverages is None else leverages,
        "positions": [] if positions is None else positions,
        "orders": [] if orders is None else orders,
    }
    if ledger_event_head is not None:
        snapshot["ledgerEventHead"] = ledger_event_head
    return snapshot


def make_ledger(
    position_mode="hedge",
    *,
    state_path=None,
    snapshot=None,
    max_snapshot_age_ms=600_000,
):
    instance = ledger.ExecutionLedger(
        account_id=ACCOUNT,
        position_mode=position_mode,
        state_path=state_path,
        max_snapshot_age_ms=max_snapshot_age_ms,
    )
    injected = (
        exchange_snapshot(
            position_mode=position_mode,
            ledger_revision=instance.revision,
        )
        if snapshot is None
        else snapshot
    )
    instance.ingest_exchange_snapshot(injected)
    return instance


def submit_default(
    instance,
    command_id="cmd-1",
    *,
    strategy_id="strategy-a",
    symbol="BTC",
    side="long",
    quantity=1.0,
    price=100.0,
    at=ORDER_AT,
    reduce_only=False,
    client_order_id=None,
):
    return instance.submit_order(
        command_id,
        strategy_id=strategy_id,
        symbol=symbol,
        side=side,
        quantity=quantity,
        at=at,
        limit_price=price,
        client_order_id=client_order_id,
        reduce_only=reduce_only,
    )


class ExecutionLedgerTests(unittest.TestCase):
    def test_duplicate_commands_orders_and_fills_are_rejected_or_replayed(self):
        instance = make_ledger()
        first = submit_default(
            instance,
            quantity=2.0,
            client_order_id="client-1",
        )
        self.assertFalse(first["idempotentReplay"])
        self.assertEqual(first["status"], "PENDING_SUBMIT")
        self.assertEqual(first["reservedMargin"], 40.0)

        replay = submit_default(
            instance,
            quantity=2.0,
            client_order_id="client-1",
            at="2026-12-17T00:01:30Z",
        )
        self.assertTrue(replay["idempotentReplay"])
        self.assertEqual(replay["orderId"], first["orderId"])
        self.assertEqual(len(instance.summary()["orders"]), 1)
        self.assertEqual(instance.available_margin(), 960.0)

        with self.assertRaises(ledger.IdempotencyConflict):
            submit_default(
                instance,
                quantity=3.0,
                client_order_id="client-1",
            )

        with self.assertRaises(ledger.DuplicateOrderError):
            submit_default(
                instance,
                command_id="cmd-2",
                quantity=1.0,
                client_order_id="client-1",
                at="2026-12-17T00:01:40Z",
            )

        acknowledged = instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="exchange-1",
            at=ACK_AT,
        )
        self.assertEqual(acknowledged["status"], "OPEN")
        ack_replay = instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="exchange-1",
            at=ACK_AT,
        )
        self.assertTrue(ack_replay["idempotentReplay"])

        partial = instance.record_fill(
            "cmd-1",
            fill_id="fill-1",
            quantity=1.0,
            price=100.0,
            fee=0.1,
            reference_price=99.5,
            at=FILL_AT,
        )
        self.assertEqual(partial["status"], "PARTIALLY_FILLED")
        duplicate_fill = instance.record_fill(
            "cmd-1",
            fill_id="fill-1",
            quantity=1.0,
            price=100.0,
            fee=0.1,
            reference_price=99.5,
            at=FILL_AT,
        )
        self.assertTrue(duplicate_fill["idempotentReplay"])
        self.assertEqual(instance.positions()[0]["quantity"], 1.0)

        with self.assertRaises(ledger.IdempotencyConflict):
            instance.record_fill(
                "cmd-1",
                fill_id="fill-1",
                quantity=1.0,
                price=100.0,
                fee=0.1,
                reference_price=99.5,
                at="2026-12-17T00:03:01Z",
            )
        with self.assertRaises(ledger.IdempotencyConflict):
            instance.record_fill(
                "cmd-1",
                fill_id="fill-1",
                quantity=0.5,
                price=100.0,
                fee=0.1,
                reference_price=99.5,
                at=FILL_AT,
            )

        instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:05Z",
                ledger_revision=instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "client-1",
                        "exchangeOrderId": "exchange-1",
                        "symbol": "BTC",
                        "status": "partially_filled",
                        "filledQuantity": 1.0,
                    }
                ],
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        second = submit_default(
            instance,
            command_id="cmd-2",
            quantity=1.0,
            client_order_id="client-2",
            at="2026-12-17T00:03:10Z",
        )
        with self.assertRaises(ledger.DuplicateOrderError):
            instance.record_ack(
                "cmd-2",
                ack_status="accepted",
                exchange_order_id="exchange-1",
                at="2026-12-17T00:03:20Z",
            )
        self.assertEqual(instance.get_order(command_id="cmd-2")["status"], "PENDING_SUBMIT")
        self.assertEqual(instance.get_order(command_id="cmd-2")["orderId"], second["orderId"])

    def test_partial_fills_release_margin_and_prevent_overfill(self):
        instance = make_ledger()
        order = submit_default(instance, quantity=10.0, price=100.0)
        self.assertEqual(order["reservedMargin"], 200.0)
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="exchange-partial",
            at=ACK_AT,
        )
        first = instance.record_fill(
            "cmd-1",
            fill_id="partial-1",
            quantity=4.0,
            price=100.0,
            fee=0.4,
            reference_price=99.5,
            at=FILL_AT,
        )
        self.assertEqual(first["status"], "PARTIALLY_FILLED")
        self.assertEqual(first["filledQuantity"], 4.0)
        self.assertEqual(first["reservedMargin"], 120.0)
        self.assertEqual(instance.positions()[0]["quantity"], 4.0)
        self.assertEqual(instance.positions()[0]["avgEntryPrice"], 100.0)

        complete = instance.record_fill(
            "cmd-1",
            fill_id="partial-2",
            quantity=6.0,
            price=101.0,
            fee=0.6,
            reference_price=100.0,
            at="2026-12-17T00:03:10Z",
        )
        self.assertEqual(complete["status"], "FILLED")
        self.assertEqual(complete["reservedMargin"], 0.0)
        self.assertEqual(complete["filledQuantity"], 10.0)
        self.assertEqual(complete["averageFillPrice"], 100.6)
        self.assertEqual(complete["openingFees"], 1.0)
        self.assertEqual(instance.positions()[0]["quantity"], 10.0)
        self.assertEqual(instance.positions()[0]["avgEntryPrice"], 100.6)
        self.assertEqual(instance.available_margin(), 1000.0)

        with self.assertRaises(ledger.LedgerConflict):
            instance.record_fill(
                "cmd-1",
                fill_id="partial-overfill",
                quantity=0.1,
                price=101.0,
                at="2026-12-17T00:03:20Z",
            )

    def test_ambiguous_ack_and_lookup_retain_or_release_reservation(self):
        instance = make_ledger()
        submit_default(instance, quantity=1.0, price=100.0)
        ambiguous = instance.record_ack(
            "cmd-1",
            ack_status="ambiguous",
            exchange_order_id="candidate-1",
            at=ACK_AT,
            message="timeout after send",
        )
        self.assertEqual(ambiguous["status"], "ACK_UNKNOWN")
        self.assertEqual(ambiguous["reservedMargin"], 20.0)
        self.assertEqual(instance.available_margin(), 980.0)

        retry = submit_default(
            instance,
            quantity=1.0,
            price=100.0,
            at="2026-12-17T00:02:10Z",
        )
        self.assertTrue(retry["idempotentReplay"])
        self.assertEqual(len(instance.summary()["orders"]), 1)

        indeterminate = instance.resolve_lookup(
            "cmd-1",
            lookup_status="indeterminate",
            at="2026-12-17T00:02:20Z",
            message="lookup timeout",
        )
        self.assertEqual(indeterminate["status"], "ACK_UNKNOWN")
        self.assertEqual(instance.available_margin(), 980.0)
        inconclusive = instance.resolve_lookup(
            "cmd-1",
            lookup_status="not_found",
            definitive=False,
            at="2026-12-17T00:02:30Z",
        )
        self.assertEqual(inconclusive["status"], "ACK_UNKNOWN")
        self.assertEqual(inconclusive["reservedMargin"], 20.0)

        absent = instance.resolve_lookup(
            "cmd-1",
            lookup_status="not_found",
            definitive=True,
            at="2026-12-17T00:02:40Z",
        )
        self.assertEqual(absent["status"], "ABSENT")
        self.assertEqual(absent["reservedMargin"], 0.0)
        self.assertEqual(instance.available_margin(), 1000.0)
        self.assertEqual(len(absent["lookupAttempts"]), 3)

        submit_default(
            instance,
            command_id="cmd-fill-evidence",
            quantity=2.0,
            price=100.0,
            at="2026-12-17T00:02:50Z",
        )
        instance.record_ack(
            "cmd-fill-evidence",
            ack_status="ambiguous",
            at="2026-12-17T00:02:55Z",
        )
        evidenced = instance.record_fill(
            "cmd-fill-evidence",
            fill_id="fill-evidence-1",
            quantity=1.0,
            price=100.0,
            fee=0.1,
            reference_price=99.0,
            exchange_order_id="exchange-evidence",
            at="2026-12-17T00:03:01Z",
        )
        self.assertEqual(evidenced["status"], "PARTIALLY_FILLED")
        self.assertEqual(evidenced["exchangeOrderId"], "exchange-evidence")
        self.assertEqual(evidenced["ackSource"], "fill_evidence")
        self.assertEqual(evidenced["reservedMargin"], 20.0)
        confirmed = instance.resolve_lookup(
            "cmd-fill-evidence",
            lookup_status="found",
            exchange_order_id="exchange-evidence",
            exchange_status="partially_filled",
            at="2026-12-17T00:03:05Z",
        )
        self.assertEqual(confirmed["status"], "PARTIALLY_FILLED")
        instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:08Z",
                ledger_revision=instance.revision,
                orders=[
                    {
                        "commandId": "cmd-fill-evidence",
                        "clientOrderId": confirmed["clientOrderId"],
                        "exchangeOrderId": "exchange-evidence",
                        "symbol": "BTC",
                        "status": "partially_filled",
                        "filledQuantity": 1.0,
                    }
                ],
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )

        submit_default(
            instance,
            command_id="cmd-found",
            quantity=1.0,
            price=100.0,
            at="2026-12-17T00:03:10Z",
        )
        instance.record_ack(
            "cmd-found",
            ack_status="ambiguous",
            at="2026-12-17T00:03:15Z",
        )
        found = instance.resolve_lookup(
            "cmd-found",
            lookup_status="found",
            exchange_order_id="exchange-found",
            exchange_status="open",
            at="2026-12-17T00:03:20Z",
        )
        self.assertEqual(found["status"], "OPEN")
        self.assertEqual(found["reservedMargin"], 20.0)

    def test_complete_order_snapshot_blocks_when_ambiguous_order_is_missing(self):
        instance = make_ledger()
        submit_default(instance, quantity=1.0, price=100.0)
        instance.record_ack(
            "cmd-1",
            ack_status="ambiguous",
            at=ACK_AT,
            message="send timeout",
        )
        report = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:02:10Z",
                ledger_revision=instance.revision,
                orders=[],
            )
        )
        self.assertIn(
            "active_order_missing_from_complete_snapshot:cmd-1",
            report["blockers"],
        )
        self.assertFalse(instance.new_risk_allowed())
        self.assertEqual(instance.get_order(command_id="cmd-1")["reservedMargin"], 20.0)

    def test_lookup_terminal_transitions_are_monotonic_and_filled_needs_details(self):
        canceled_instance = make_ledger()
        submit_default(canceled_instance, quantity=1.0)
        canceled_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="lookup-cancel",
            at=ACK_AT,
        )
        canceled = canceled_instance.resolve_lookup(
            "cmd-1",
            lookup_status="found",
            exchange_order_id="lookup-cancel",
            exchange_status="canceled",
            at="2026-12-17T00:03:00Z",
        )
        self.assertEqual(canceled["status"], "CANCELED")
        self.assertEqual(canceled["reservedMargin"], 0.0)

        rejected_instance = make_ledger()
        submit_default(rejected_instance, quantity=1.0)
        rejected_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="lookup-reject",
            at=ACK_AT,
        )
        with self.assertRaises(ledger.LedgerConflict):
            rejected_instance.resolve_lookup(
                "cmd-1",
                lookup_status="found",
                exchange_order_id="lookup-reject",
                exchange_status="filled",
                at="2026-12-17T00:03:00Z",
            )
        retained = rejected_instance.get_order(command_id="cmd-1")
        self.assertEqual(retained["status"], "OPEN")
        self.assertEqual(retained["reservedMargin"], 20.0)
        rejected = rejected_instance.resolve_lookup(
            "cmd-1",
            lookup_status="found",
            exchange_order_id="lookup-reject",
            exchange_status="rejected",
            at="2026-12-17T00:03:10Z",
        )
        self.assertEqual(rejected["status"], "REJECTED")
        self.assertEqual(rejected["reservedMargin"], 0.0)

    def test_cancel_partial_and_rejected_cancel_release_reservations_correctly(self):
        instance = make_ledger()
        submit_default(instance, quantity=4.0, price=100.0)
        self.assertEqual(instance.get_order(command_id="cmd-1")["reservedMargin"], 80.0)
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="exchange-cancel",
            at=ACK_AT,
        )
        instance.record_fill(
            "cmd-1",
            fill_id="cancel-partial",
            quantity=1.0,
            price=100.0,
            fee=0.1,
            at=FILL_AT,
        )
        pending = instance.request_cancel(
            "cmd-1",
            at="2026-12-17T00:03:10Z",
            reason="strategy exit",
        )
        self.assertEqual(pending["status"], "CANCEL_PENDING")
        self.assertEqual(pending["reservedMargin"], 60.0)

        rejected = instance.record_cancel(
            "cmd-1",
            cancel_status="rejected",
            canceled_quantity=0.0,
            at="2026-12-17T00:03:20Z",
            reason="already executing",
        )
        self.assertEqual(rejected["status"], "PARTIALLY_FILLED")
        self.assertEqual(rejected["reservedMargin"], 60.0)

        instance.request_cancel("cmd-1", at="2026-12-17T00:03:30Z")
        canceled = instance.record_cancel(
            "cmd-1",
            cancel_status="canceled",
            canceled_quantity=3.0,
            at="2026-12-17T00:03:40Z",
        )
        self.assertEqual(canceled["status"], "CANCELED")
        self.assertEqual(canceled["reservedMargin"], 0.0)
        self.assertEqual(instance.positions()[0]["quantity"], 1.0)
        self.assertEqual(instance.available_margin(), 1000.0)

        replay = instance.record_cancel(
            "cmd-1",
            cancel_status="canceled",
            canceled_quantity=3.0,
            at="2026-12-17T00:03:50Z",
        )
        self.assertTrue(replay["idempotentReplay"])
        with self.assertRaises(ledger.LedgerConflict):
            instance.record_cancel(
                "cmd-1",
                cancel_status="canceled",
                canceled_quantity=2.0,
                at="2026-12-17T00:03:55Z",
            )

    def test_partial_fill_while_cancel_pending_preserves_cancel_lifecycle(self):
        instance = make_ledger()
        submit_default(instance, quantity=2.0, price=100.0)
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="cancel-race",
            at=ACK_AT,
        )
        instance.request_cancel("cmd-1", at="2026-12-17T00:02:10Z")
        partial = instance.record_fill(
            "cmd-1",
            fill_id="cancel-race-fill",
            quantity=1.0,
            price=100.0,
            at=FILL_AT,
        )
        self.assertEqual(partial["status"], "CANCEL_PENDING")
        self.assertEqual(partial["filledQuantity"], 1.0)
        self.assertEqual(partial["reservedMargin"], 20.0)
        canceled = instance.record_cancel(
            "cmd-1",
            cancel_status="canceled",
            canceled_quantity=1.0,
            at="2026-12-17T00:03:10Z",
        )
        self.assertEqual(canceled["status"], "CANCELED")
        self.assertEqual(canceled["reservedMargin"], 0.0)
        self.assertEqual(instance.positions()[0]["quantity"], 1.0)

    def test_ambiguous_cancel_requires_zero_quantity_and_retains_reservation(self):
        instance = make_ledger()
        submit_default(instance, quantity=2.0, price=100.0)
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="ambiguous-cancel-exchange",
            at=ACK_AT,
        )
        instance.request_cancel("cmd-1", at="2026-12-17T00:02:10Z")

        with self.assertRaises(ledger.LedgerValidationError):
            instance.record_cancel(
                "cmd-1",
                cancel_status="rejected",
                canceled_quantity=0.01,
                at="2026-12-17T00:02:20Z",
            )
        with self.assertRaises(ledger.LedgerValidationError):
            instance.record_cancel(
                "cmd-1",
                cancel_status="ambiguous",
                canceled_quantity=0.5,
                at="2026-12-17T00:02:20Z",
            )
        pending = instance.get_order(command_id="cmd-1")
        self.assertEqual(pending["status"], "CANCEL_PENDING")
        self.assertEqual(pending["reservedMargin"], 40.0)
        self.assertNotIn("cancelResult", pending)

        ambiguous = instance.record_cancel(
            "cmd-1",
            cancel_status="ambiguous",
            canceled_quantity=0.0,
            at="2026-12-17T00:02:30Z",
            reason="cancel acknowledgement timeout",
        )
        self.assertEqual(ambiguous["status"], "CANCEL_PENDING")
        self.assertEqual(ambiguous["reservedMargin"], 40.0)
        self.assertEqual(ambiguous["cancelResult"]["status"], "ambiguous")
        self.assertEqual(ambiguous["cancelResult"]["canceledQuantity"], 0.0)

        with self.assertRaises(ledger.LedgerValidationError):
            instance.record_cancel(
                "cmd-1",
                cancel_status="ambiguous",
                canceled_quantity=1.0,
                at="2026-12-17T00:02:40Z",
            )
        preserved = instance.get_order(command_id="cmd-1")
        self.assertEqual(preserved["reservedMargin"], 40.0)
        self.assertEqual(
            preserved["cancelResult"]["at"],
            "2026-12-17T00:02:30Z",
        )

        canceled = instance.record_cancel(
            "cmd-1",
            cancel_status="canceled",
            canceled_quantity=2.0,
            at="2026-12-17T00:02:50Z",
        )
        self.assertEqual(canceled["status"], "CANCELED")
        self.assertEqual(canceled["reservedMargin"], 0.0)

    def test_hedge_mode_keeps_two_sided_ownership_for_same_product(self):
        instance = make_ledger("hedge")
        submit_default(
            instance,
            command_id="long-command",
            strategy_id="strategy-long",
            side="long",
            quantity=1.0,
        )
        instance.record_ack(
            "long-command",
            ack_status="accepted",
            exchange_order_id="long-exchange",
            at=ACK_AT,
        )
        instance.record_fill(
            "long-command",
            fill_id="long-fill",
            quantity=1.0,
            price=100.0,
            fee=0.01,
            at=FILL_AT,
        )

        instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:05Z",
                ledger_revision=instance.revision,
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-long",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        submit_default(
            instance,
            command_id="short-command",
            strategy_id="strategy-short",
            side="short",
            quantity=1.0,
            price=110.0,
            at="2026-12-17T00:03:10Z",
        )
        instance.record_ack(
            "short-command",
            ack_status="accepted",
            exchange_order_id="short-exchange",
            at="2026-12-17T00:03:20Z",
        )
        instance.record_fill(
            "short-command",
            fill_id="short-fill",
            quantity=1.0,
            price=110.0,
            fee=0.01,
            at="2026-12-17T00:03:30Z",
        )
        instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:40Z",
                ledger_revision=instance.revision,
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-long",
                        "ownership": "strategy",
                    },
                    {
                        "symbol": "BTC",
                        "side": "short",
                        "quantity": 1.0,
                        "avgEntryPrice": 110.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-short",
                        "ownership": "strategy",
                    },
                ],
            )
        )
        positions = instance.positions()
        self.assertEqual(len(positions), 2)
        self.assertEqual(
            {(row["symbol"], row["side"], row["strategyId"]) for row in positions},
            {
                ("BTC", "long", "strategy-long"),
                ("BTC", "short", "strategy-short"),
            },
        )
        self.assertTrue(instance.new_risk_allowed())

    def test_net_mode_blocks_opposite_new_risk_but_allows_owned_reduction(self):
        instance = make_ledger("net")
        submit_default(instance, quantity=1.0, price=100.0)
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                instance,
                command_id="opposite-pending",
                side="short",
                quantity=1.0,
                price=100.0,
                at="2026-12-17T00:01:10Z",
            )
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="net-long",
            at=ACK_AT,
        )
        instance.record_fill(
            "cmd-1",
            fill_id="net-long-fill",
            quantity=1.0,
            price=100.0,
            fee=0.1,
            at=FILL_AT,
        )
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                instance,
                command_id="opposite-filled",
                side="short",
                quantity=0.5,
                price=100.0,
                at="2026-12-17T00:03:10Z",
            )
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                instance,
                command_id="over-reduce",
                quantity=2.0,
                price=100.0,
                reduce_only=True,
                at="2026-12-17T00:03:10Z",
            )
        reduce_order = submit_default(
            instance,
            command_id="reduce-order",
            quantity=0.5,
            price=100.0,
            reduce_only=True,
            at="2026-12-17T00:03:10Z",
        )
        self.assertEqual(reduce_order["reservedQuantity"], 0.5)
        self.assertEqual(reduce_order["reservedMargin"], 0.0)
        instance.record_ack(
            "reduce-order",
            ack_status="accepted",
            exchange_order_id="reduce-exchange",
            at="2026-12-17T00:03:20Z",
        )
        closed = instance.record_fill(
            "reduce-order",
            fill_id="reduce-fill",
            quantity=0.5,
            price=101.0,
            fee=0.05,
            reference_price=101.5,
            at="2026-12-17T00:03:30Z",
        )
        self.assertEqual(closed["status"], "FILLED")
        self.assertEqual(closed["closingFees"], 0.05)
        self.assertEqual(instance.positions()[0]["quantity"], 0.5)
        self.assertEqual(instance.get_fill("reduce-fill")["realizedPnlGross"], 0.5)

    def test_external_fill_and_snapshot_positions_keep_attribution_separate(self):
        instance = make_ledger()
        external = instance.record_external_fill(
            fill_id="external-1",
            symbol="ETH",
            side="long",
            quantity=1.0,
            price=201.0,
            fee=0.1,
            reference_price=200.0,
            at=ORDER_AT,
            strategy_id="manual-trader",
            ownership="external",
        )
        self.assertEqual(external["ownerType"], "external")
        external_replay = instance.record_external_fill(
            fill_id="external-1",
            symbol="ETH",
            side="long",
            quantity=1.0,
            price=201.0,
            fee=0.1,
            reference_price=200.0,
            at=ORDER_AT,
            strategy_id="manual-trader",
            ownership="external",
        )
        self.assertTrue(external_replay["idempotentReplay"])
        self.assertEqual(len(instance.positions()), 1)
        self.assertEqual(instance.positions()[0]["strategyId"], "manual-trader")
        self.assertFalse(instance.new_risk_allowed())
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                instance,
                command_id="blocked-after-external-fill",
                at="2026-12-17T00:01:10Z",
            )
        with self.assertRaises(ledger.IdempotencyConflict):
            instance.record_external_fill(
                fill_id="external-1",
                symbol="ETH",
                side="long",
                quantity=1.0,
                price=201.0,
                fee=0.1,
                reference_price=200.0,
                at="2026-12-17T00:01:01Z",
                strategy_id="manual-trader",
                ownership="external",
            )
        with self.assertRaises(ledger.IdempotencyConflict):
            instance.record_external_fill(
                fill_id="external-1",
                symbol="ETH",
                side="long",
                quantity=2.0,
                price=201.0,
                at=ORDER_AT,
                strategy_id="manual-trader",
                ownership="external",
            )
        with self.assertRaises(ledger.LedgerValidationError):
            instance.record_external_fill(
                fill_id="external-strategy-conflict",
                symbol="ETH",
                side="long",
                quantity=1.0,
                price=201.0,
                at="2026-12-17T00:01:10Z",
                strategy_id="strategy-a",
                ownership="strategy",
            )

        strategy_instance = make_ledger()
        submit_default(strategy_instance, quantity=1.0, price=100.0)
        strategy_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="strategy-exchange",
            at=ACK_AT,
        )
        strategy_instance.record_fill(
            "cmd-1",
            fill_id="strategy-fill",
            quantity=1.0,
            price=100.0,
            at=FILL_AT,
        )
        imported = strategy_instance.reconcile_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:04:00Z",
                ledger_revision=strategy_instance.revision,
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 2.0,
                        "avgEntryPrice": 107.5,
                        "markPrice": 110.0,
                        "marginUsed": 40.0,
                    }
                ],
            )
        )
        self.assertTrue(imported["reconciled"])
        self.assertEqual(
            imported["positionDifferences"][0]["resolution"],
            "imported_external_unowned_surplus",
        )
        positions = strategy_instance.positions()
        self.assertEqual(len(positions), 2)
        by_owner = {row["ownerType"]: row for row in positions}
        self.assertEqual(by_owner["strategy"]["quantity"], 1.0)
        self.assertEqual(by_owner["strategy"]["avgEntryPrice"], 100.0)
        self.assertEqual(by_owner["external"]["quantity"], 1.0)
        self.assertEqual(by_owner["external"]["avgEntryPrice"], 115.0)

        shortage_report = strategy_instance.reconcile_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:05:00Z",
                ledger_revision=strategy_instance.revision,
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 0.5,
                        "avgEntryPrice": 105.0,
                        "markPrice": 110.0,
                        "marginUsed": 10.0,
                    }
                ],
            )
        )
        self.assertFalse(shortage_report["reconciled"])
        self.assertIn("position_shortage:BTC:long:aggregate", shortage_report["blockers"])
        self.assertFalse(strategy_instance.new_risk_allowed())
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                strategy_instance,
                command_id="blocked-open",
                quantity=1.0,
                price=110.0,
                at="2026-12-17T00:05:10Z",
            )
        reduction = submit_default(
            strategy_instance,
            command_id="risk-reduction",
            quantity=0.5,
            price=110.0,
            reduce_only=True,
            at="2026-12-17T00:05:10Z",
        )
        self.assertEqual(reduction["status"], "PENDING_SUBMIT")
        self.assertEqual(reduction["reservedQuantity"], 0.5)

    def test_snapshot_incompleteness_margin_leverage_and_no_fetch_fail_closed(self):
        fresh = ledger.ExecutionLedger(account_id=ACCOUNT, position_mode="hedge")
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(fresh)

        incomplete = exchange_snapshot(complete={"positions": False})
        incomplete["positions"] = None
        incomplete_report = fresh.ingest_exchange_snapshot(incomplete)
        self.assertIn("snapshot_incomplete:positions", incomplete_report["blockers"])
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(fresh, at="2026-12-17T00:01:10Z")

        skipped_incomplete = make_ledger()
        incomplete_state = exchange_snapshot(
            at="2026-12-17T00:01:00Z",
            ledger_revision=skipped_incomplete.revision,
            complete={"positions": False, "leverage": False},
            positions=[
                {
                    "symbol": "BTC",
                    "side": "long",
                    "quantity": 1.0,
                    "avgEntryPrice": 100.0,
                    "markPrice": 105.0,
                }
            ],
        )
        skipped_incomplete.ingest_exchange_snapshot(incomplete_state)
        self.assertEqual(skipped_incomplete.positions(), [])
        self.assertEqual(
            skipped_incomplete.export_state()["state"]["knownLeverages"],
            {"BTC": 5.0, "ETH": 5.0},
        )
        self.assertFalse(skipped_incomplete.new_risk_allowed())

        too_little = make_ledger(
            snapshot=exchange_snapshot(available_balance=5.0, total_equity=5.0)
        )
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(too_little, quantity=1.0, price=100.0)

        missing_leverage = make_ledger(
            snapshot=exchange_snapshot(leverages={"ETH": 5.0})
        )
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(missing_leverage, quantity=1.0, price=100.0)

        changed_leverage = make_ledger()
        submit_default(changed_leverage, quantity=1.0, price=100.0)
        changed_leverage.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="leverage-order",
            at=ACK_AT,
        )
        changed_leverage.record_fill(
            "cmd-1",
            fill_id="leverage-fill",
            quantity=1.0,
            price=100.0,
            at=FILL_AT,
        )
        leverage_report = changed_leverage.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:04:00Z",
                ledger_revision=changed_leverage.revision,
                leverages={"BTC": 2.0, "ETH": 5.0},
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 105.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        self.assertIn("leverage_changed_with_exposure:BTC", leverage_report["blockers"])
        self.assertFalse(changed_leverage.new_risk_allowed())
        repeated_change = changed_leverage.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:05:00Z",
                ledger_revision=changed_leverage.revision,
                leverages={"BTC": 2.0, "ETH": 5.0},
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 106.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        self.assertIn(
            "leverage_changed_with_exposure:BTC",
            repeated_change["blockers"],
        )
        self.assertFalse(changed_leverage.new_risk_allowed())

        stale_instance = make_ledger()
        stale_snapshot = exchange_snapshot(ledger_revision=stale_instance.revision)
        submit_default(stale_instance, quantity=1.0, price=100.0)
        with self.assertRaises(ledger.LedgerValidationError):
            stale_instance.ingest_exchange_snapshot(stale_snapshot)

    def test_incomplete_orders_snapshot_blocks_even_when_order_list_is_empty(self):
        instance = ledger.ExecutionLedger(account_id=ACCOUNT, position_mode="hedge")
        report = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                ledger_revision=0,
                complete={"orders": False},
                orders=[],
            )
        )
        self.assertIn("snapshot_incomplete:orders", report["blockers"])
        self.assertFalse(report["reconciled"])
        self.assertFalse(instance.new_risk_allowed())
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(instance)

    def test_snapshot_revision_freshness_and_post_fill_reconciliation_are_required(self):
        instance = ledger.ExecutionLedger(account_id=ACCOUNT, position_mode="hedge")
        initial_snapshot = exchange_snapshot(ledger_revision=instance.revision)
        instance.ingest_exchange_snapshot(initial_snapshot)
        initial_revision = instance.revision
        replay = instance.ingest_exchange_snapshot(initial_snapshot)
        self.assertTrue(replay["idempotentReplay"])
        self.assertEqual(instance.revision, initial_revision)
        with self.assertRaises(ledger.LedgerValidationError):
            instance.ingest_exchange_snapshot(
                initial_snapshot,
                observed_at="2026-12-17T00:00:01Z",
            )
        submit_default(instance, client_order_id="fresh-client")
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="fresh-exchange",
            at=ACK_AT,
        )
        instance.record_fill(
            "cmd-1",
            fill_id="fresh-fill",
            quantity=1.0,
            price=100.0,
            at=FILL_AT,
        )
        self.assertIn(
            "position_reconciliation_stale:0!=1",
            instance.risk_blockers(),
        )
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                instance,
                command_id="blocked-after-fill",
                at="2026-12-17T00:03:01Z",
            )

        stale_revision = instance.revision - 1
        with self.assertRaises(ledger.LedgerValidationError):
            instance.ingest_exchange_snapshot(
                exchange_snapshot(
                    at="2026-12-17T00:03:05Z",
                    ledger_revision=stale_revision,
                    positions=[
                        {
                            "symbol": "BTC",
                            "side": "long",
                            "quantity": 1.0,
                            "avgEntryPrice": 100.0,
                            "markPrice": 100.0,
                            "strategyId": "strategy-a",
                            "ownership": "strategy",
                        }
                    ],
                )
            )

        reconciled = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:05Z",
                ledger_revision=instance.revision,
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        self.assertTrue(reconciled["reconciled"])
        self.assertEqual(reconciled["reconciledPositionRevision"], 1)
        self.assertTrue(instance.new_risk_allowed())
        with self.assertRaises(ledger.RiskBlocked):
            submit_default(
                instance,
                command_id="expired-freshness",
                at="2026-12-17T00:04:06Z",
            )
        allowed = submit_default(
            instance,
            command_id="bounded-freshness",
            at="2026-12-17T00:04:05Z",
        )
        self.assertEqual(allowed["status"], "PENDING_SUBMIT")

        observed_stale = ledger.ExecutionLedger(
            account_id=ACCOUNT,
            position_mode="hedge",
        )
        stale_report = observed_stale.ingest_exchange_snapshot(
            exchange_snapshot(ledger_revision=0),
            observed_at="2026-12-17T00:01:01Z",
        )
        self.assertTrue(
            any(
                blocker.startswith("snapshot_source_stale_ms:")
                for blocker in stale_report["blockers"]
            )
        )
        self.assertFalse(observed_stale.new_risk_allowed())

    def test_backdated_orders_fills_and_external_fills_are_rejected(self):
        instance = make_ledger(max_snapshot_age_ms=600_000)
        submit_default(
            instance,
            quantity=2.0,
            client_order_id="chronology-client",
            at="2026-12-17T00:03:00Z",
        )
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="chronology-exchange",
            at="2026-12-17T00:03:10Z",
        )
        first_fill = instance.record_fill(
            "cmd-1",
            fill_id="chronology-fill-one",
            quantity=1.0,
            price=100.0,
            at="2026-12-17T00:03:20Z",
        )
        self.assertEqual(first_fill["filledQuantity"], 1.0)

        with self.assertRaises(ledger.LedgerValidationError) as backdated_order:
            submit_default(
                instance,
                command_id="backdated-order",
                at="2026-12-17T00:03:15Z",
            )
        self.assertIn("account-wide latest activity", str(backdated_order.exception))

        with self.assertRaises(ledger.LedgerValidationError) as backdated_fill:
            instance.record_fill(
                "cmd-1",
                fill_id="chronology-fill-two",
                quantity=1.0,
                price=100.0,
                at="2026-12-17T00:03:15Z",
            )
        self.assertIn("account-wide latest activity", str(backdated_fill.exception))

        with self.assertRaises(ledger.LedgerValidationError) as backdated_external:
            instance.record_external_fill(
                fill_id="backdated-external",
                symbol="ETH",
                side="long",
                quantity=1.0,
                price=200.0,
                at="2026-12-17T00:03:15Z",
            )
        self.assertIn("account-wide latest activity", str(backdated_external.exception))
        self.assertEqual(len(instance.positions()), 1)
        self.assertEqual(instance.get_order(command_id="cmd-1")["filledQuantity"], 1.0)
        self.assertEqual(instance.get_order(command_id="cmd-1")["reservedMargin"], 20.0)

        equal_time_fill = instance.record_fill(
            "cmd-1",
            fill_id="chronology-fill-two",
            quantity=1.0,
            price=100.0,
            at="2026-12-17T00:03:20Z",
        )
        self.assertEqual(equal_time_fill["status"], "FILLED")
        replay = instance.record_fill(
            "cmd-1",
            fill_id="chronology-fill-one",
            quantity=1.0,
            price=100.0,
            at="2026-12-17T00:03:20Z",
        )
        self.assertTrue(replay["idempotentReplay"])

        instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:04:00Z",
                ledger_revision=instance.revision,
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 2.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        with self.assertRaises(ledger.LedgerValidationError) as before_snapshot:
            submit_default(
                instance,
                command_id="before-latest-snapshot",
                at="2026-12-17T00:03:59Z",
            )
        self.assertIn("2026-12-17T00:04:00Z", str(before_snapshot.exception))
        equal_snapshot_order = submit_default(
            instance,
            command_id="equal-latest-snapshot",
            at="2026-12-17T00:04:00Z",
        )
        self.assertEqual(equal_snapshot_order["status"], "PENDING_SUBMIT")

    def test_snapshot_order_transitions_are_monotonic_and_filled_requires_details(self):
        canceled_instance = make_ledger()
        submit_default(
            canceled_instance,
            quantity=2.0,
            client_order_id="cancel-client",
        )
        canceled_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="cancel-exchange",
            at=ACK_AT,
        )
        canceled_report = canceled_instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:00Z",
                ledger_revision=canceled_instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "cancel-client",
                        "exchangeOrderId": "cancel-exchange",
                        "symbol": "BTC",
                        "status": "canceled",
                        "filledQuantity": 0.0,
                    }
                ],
            )
        )
        self.assertTrue(canceled_report["reconciled"])
        canceled_order = canceled_instance.get_order(command_id="cmd-1")
        self.assertEqual(canceled_order["status"], "CANCELED")
        self.assertEqual(canceled_order["reservedMargin"], 0.0)
        with self.assertRaises(ledger.LedgerConflict):
            canceled_instance.record_fill(
                "cmd-1",
                fill_id="terminal-fill",
                quantity=1.0,
                price=100.0,
                at="2026-12-17T00:03:10Z",
            )
        conflict_report = canceled_instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:20Z",
                ledger_revision=canceled_instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "cancel-client",
                        "exchangeOrderId": "cancel-exchange",
                        "symbol": "BTC",
                        "status": "open",
                        "filledQuantity": 0.0,
                    }
                ],
            )
        )
        self.assertTrue(
            any(
                blocker.startswith("terminal_status_conflict:cmd-1:")
                for blocker in conflict_report["blockers"]
            )
        )
        self.assertEqual(
            canceled_instance.get_order(command_id="cmd-1")["status"],
            "CANCELED",
        )

        rejected_instance = make_ledger()
        submit_default(rejected_instance, quantity=1.0)
        rejected_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="reject-exchange",
            at=ACK_AT,
        )
        rejected_report = rejected_instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:00Z",
                ledger_revision=rejected_instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": rejected_instance.get_order(
                            command_id="cmd-1"
                        )["clientOrderId"],
                        "exchangeOrderId": "reject-exchange",
                        "symbol": "BTC",
                        "status": "rejected",
                        "filledQuantity": 0.0,
                    }
                ],
            )
        )
        self.assertTrue(rejected_report["reconciled"])
        self.assertEqual(
            rejected_instance.get_order(command_id="cmd-1")["status"],
            "REJECTED",
        )

        filled_instance = make_ledger()
        submit_default(
            filled_instance,
            quantity=2.0,
            client_order_id="filled-client",
        )
        filled_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="filled-exchange",
            at=ACK_AT,
        )
        filled_report = filled_instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:00Z",
                ledger_revision=filled_instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "filled-client",
                        "exchangeOrderId": "filled-exchange",
                        "symbol": "BTC",
                        "status": "filled",
                        "filledQuantity": 2.0,
                    }
                ],
            )
        )
        self.assertIn("missing_fill_details:cmd-1", filled_report["blockers"])
        self.assertIn(
            "filled_status_requires_complete_fills:cmd-1",
            filled_report["blockers"],
        )
        retained = filled_instance.get_order(command_id="cmd-1")
        self.assertEqual(retained["status"], "OPEN")
        self.assertEqual(retained["reservedMargin"], 40.0)

        partial_instance = make_ledger()
        submit_default(
            partial_instance,
            quantity=2.0,
            client_order_id="partial-cancel-client",
        )
        partial_instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="partial-cancel-exchange",
            at=ACK_AT,
        )
        partial_instance.record_fill(
            "cmd-1",
            fill_id="partial-cancel-fill",
            quantity=1.0,
            price=100.0,
            at=FILL_AT,
        )
        backward = partial_instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:05Z",
                ledger_revision=partial_instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "partial-cancel-client",
                        "exchangeOrderId": "partial-cancel-exchange",
                        "symbol": "BTC",
                        "status": "open",
                        "filledQuantity": 1.0,
                    }
                ],
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        self.assertIn("open_status_with_fills:cmd-1", backward["blockers"])
        self.assertEqual(
            partial_instance.get_order(command_id="cmd-1")["status"],
            "PARTIALLY_FILLED",
        )
        self.assertEqual(
            partial_instance.get_order(command_id="cmd-1")["reservedMargin"],
            20.0,
        )

        partial_cancel = partial_instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:10Z",
                ledger_revision=partial_instance.revision,
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "partial-cancel-client",
                        "exchangeOrderId": "partial-cancel-exchange",
                        "symbol": "BTC",
                        "status": "canceled",
                        "filledQuantity": 1.0,
                    }
                ],
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    }
                ],
            )
        )
        self.assertTrue(partial_cancel["reconciled"])
        partial_canceled = partial_instance.get_order(command_id="cmd-1")
        self.assertEqual(partial_canceled["status"], "CANCELED")
        self.assertEqual(partial_canceled["reservedMargin"], 0.0)
        self.assertEqual(partial_instance.positions()[0]["quantity"], 1.0)

    def test_net_mode_external_pending_block_latches_until_manual_review(self):
        instance = make_ledger("net")
        submit_default(instance, quantity=1.0, price=100.0)
        with self.assertRaises(ledger.RiskBlocked) as blocked:
            instance.record_external_fill(
                fill_id="external-opposite",
                symbol="BTC",
                side="short",
                quantity=1.0,
                price=100.0,
                at="2026-12-17T00:01:30Z",
                strategy_id="external_unowned",
                ownership="external",
            )
        self.assertIn("net_mode_external_fill_conflict", str(blocked.exception))
        self.assertEqual(instance.positions(), [])
        blocker = (
            "net_mode_external_fill_conflict:external-opposite:short"
        )
        self.assertIn(blocker, instance.summary()["latchedRiskBlockers"])
        self.assertFalse(instance.new_risk_allowed())

        instance.record_ack(
            "cmd-1",
            ack_status="rejected",
            exchange_order_id="rejected-net",
            at="2026-12-17T00:02:00Z",
        )
        clean_report = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:02:10Z",
                ledger_revision=instance.revision,
                position_mode="net",
            )
        )
        self.assertEqual(clean_report["blockers"], [])
        self.assertFalse(clean_report["reconciled"])
        self.assertIn(blocker, clean_report["manualBlockers"])
        self.assertFalse(instance.new_risk_allowed())

        cleared = instance.clear_manual_risk_blocker(
            blocker,
            at="2026-12-17T00:02:20Z",
            note="confirmed manual rejection",
        )
        self.assertTrue(cleared["cleared"])
        self.assertTrue(instance.new_risk_allowed())

    def test_net_mode_rechecks_opening_fill_and_snapshot_external_mutation(self):
        instance = make_ledger("net")
        submit_default(
            instance,
            quantity=1.0,
            price=100.0,
            client_order_id="net-recheck-client",
        )
        instance.record_ack(
            "cmd-1",
            ack_status="accepted",
            exchange_order_id="net-recheck-exchange",
            at=ACK_AT,
        )
        snapshot_report = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:03:00Z",
                ledger_revision=instance.revision,
                position_mode="net",
                orders=[
                    {
                        "commandId": "cmd-1",
                        "clientOrderId": "net-recheck-client",
                        "exchangeOrderId": "net-recheck-exchange",
                        "symbol": "BTC",
                        "status": "open",
                        "filledQuantity": 0.0,
                    }
                ],
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "short",
                        "quantity": 1.0,
                        "avgEntryPrice": 110.0,
                        "markPrice": 100.0,
                        "strategyId": "external_unowned",
                        "ownership": "external",
                    }
                ],
            )
        )
        self.assertIn(
            "net_mode_opposite_exposure_and_order:cmd-1:long",
            snapshot_report["blockers"],
        )
        self.assertIn(
            "net_mode_opposite_exposure_and_order:cmd-1:long",
            snapshot_report["manualBlockers"],
        )
        self.assertFalse(instance.new_risk_allowed())

        instance.record_fill(
            "cmd-1",
            fill_id="net-recheck-fill",
            quantity=1.0,
            price=100.0,
            at="2026-12-17T00:03:10Z",
        )
        fill_blocker = "net_mode_opposite_opening_fill:cmd-1:long"
        self.assertIn(fill_blocker, instance.summary()["latchedRiskBlockers"])
        self.assertEqual(len(instance.positions()), 2)
        self.assertIn("position_reconciliation_stale:1!=2", instance.risk_blockers())

        later_report = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:04:00Z",
                ledger_revision=instance.revision,
                position_mode="net",
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "strategy-a",
                        "ownership": "strategy",
                    },
                    {
                        "symbol": "BTC",
                        "side": "short",
                        "quantity": 1.0,
                        "avgEntryPrice": 110.0,
                        "markPrice": 100.0,
                        "strategyId": "external_unowned",
                        "ownership": "external",
                    },
                ],
            )
        )
        self.assertIn(
            "net_mode_snapshot_contains_two_sides",
            later_report["manualBlockers"],
        )
        self.assertIn(fill_blocker, later_report["manualBlockers"])
        self.assertFalse(later_report["reconciled"])
        self.assertFalse(instance.new_risk_allowed())

    def test_leverage_change_with_same_snapshot_exposure_latches_manual_review(self):
        instance = make_ledger()
        first_change = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:01:00Z",
                ledger_revision=instance.revision,
                leverages={"BTC": 2.0, "ETH": 5.0},
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 100.0,
                        "strategyId": "external_unowned",
                        "ownership": "external",
                    }
                ],
            )
        )
        blocker = "leverage_changed_with_exposure:BTC"
        self.assertIn(blocker, first_change["blockers"])
        self.assertTrue(first_change["leverageManualReviewRequired"])
        self.assertEqual(
            instance.export_state()["state"]["knownLeverages"]["BTC"],
            5.0,
        )
        second_change = instance.ingest_exchange_snapshot(
            exchange_snapshot(
                at="2026-12-17T00:02:00Z",
                ledger_revision=instance.revision,
                leverages={"BTC": 2.0, "ETH": 5.0},
                positions=[
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 100.0,
                        "markPrice": 101.0,
                        "strategyId": "external_unowned",
                        "ownership": "external",
                    }
                ],
            )
        )
        self.assertIn(blocker, second_change["manualBlockers"])
        self.assertEqual(
            instance.export_state()["state"]["knownLeverages"]["BTC"],
            5.0,
        )
        self.assertFalse(instance.new_risk_allowed())
        instance.clear_manual_risk_blocker(
            blocker,
            at="2026-12-17T00:02:10Z",
            note="leverage change reviewed",
        )
        self.assertEqual(
            instance.export_state()["state"]["knownLeverages"]["BTC"],
            2.0,
        )
        self.assertTrue(instance.new_risk_allowed())

    def test_state_digest_guard_and_cross_process_file_lock(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "ledger.json"
            initial = ledger.ExecutionLedger(
                account_id=ACCOUNT,
                position_mode="hedge",
                state_path=state_path,
                max_snapshot_age_ms=600_000,
            )
            initial.ingest_exchange_snapshot(
                exchange_snapshot(ledger_revision=initial.revision)
            )
            first = ledger.ExecutionLedger(
                account_id=ACCOUNT,
                position_mode="hedge",
                state_path=state_path,
                max_snapshot_age_ms=600_000,
            )
            stale = ledger.ExecutionLedger(
                account_id=ACCOUNT,
                position_mode="hedge",
                state_path=state_path,
                max_snapshot_age_ms=600_000,
            )
            first.submit_order(
                "first-command",
                strategy_id="strategy-a",
                symbol="BTC",
                side="long",
                quantity=1.0,
                at=ORDER_AT,
                limit_price=100.0,
            )
            with self.assertRaises(ledger.LedgerConflict):
                stale.submit_order(
                    "stale-command",
                    strategy_id="strategy-a",
                    symbol="BTC",
                    side="long",
                    quantity=1.0,
                    at=ORDER_AT,
                    limit_price=100.0,
                )
            reloaded = ledger.ExecutionLedger(state_path=state_path)
            self.assertEqual(
                [order["commandId"] for order in reloaded.summary()["orders"]],
                ["first-command"],
            )

            guard_instance = ledger.ExecutionLedger(
                account_id=ACCOUNT,
                position_mode="hedge",
                state_path=state_path,
                max_snapshot_age_ms=600_000,
            )
            tampered = json.loads(state_path.read_text(encoding="utf-8"))
            tampered["stateDigest"] = "0" * 64
            state_path.write_text(json.dumps(tampered), encoding="utf-8")
            with self.assertRaises(ledger.LedgerValidationError):
                guard_instance.submit_order(
                    "tampered-command",
                    strategy_id="strategy-a",
                    symbol="BTC",
                    side="long",
                    quantity=1.0,
                    at=ORDER_AT,
                    limit_price=100.0,
                )

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            state_path = root / "cross-process.json"
            initial = ledger.ExecutionLedger(
                account_id=ACCOUNT,
                position_mode="hedge",
                state_path=state_path,
                max_snapshot_age_ms=600_000,
            )
            initial.ingest_exchange_snapshot(
                exchange_snapshot(ledger_revision=initial.revision)
            )
            go_path = root / "go"
            child_code = (
                "import json, sys, time\n"
                "from pathlib import Path\n"
                "sys.path.insert(0, sys.argv[1])\n"
                "import round4_ledger12 as ledger\n"
                "instance = ledger.ExecutionLedger(\n"
                "    account_id=sys.argv[4], position_mode='hedge',\n"
                "    state_path=sys.argv[2], max_snapshot_age_ms=600000)\n"
                "ready = Path(sys.argv[3] + '.ready')\n"
                "ready.write_text('ready', encoding='utf-8')\n"
                "go = Path(sys.argv[5])\n"
                "while not go.exists():\n"
                "    time.sleep(0.01)\n"
                "try:\n"
                "    instance.submit_order(\n"
                "        'process-' + sys.argv[6], strategy_id='strategy-a',\n"
                "        symbol='BTC', side='long', quantity=1.0,\n"
                "        at=sys.argv[7], limit_price=100.0)\n"
                "    result = {'ok': True}\n"
                "except Exception as exc:\n"
                "    result = {'ok': False, 'type': type(exc).__name__,\n"
                "              'message': str(exc)}\n"
                "Path(sys.argv[3]).write_text(json.dumps(result), encoding='utf-8')\n"
            )
            quant_directory = str(Path(__file__).resolve().parent)
            result_paths = [root / "result-one.json", root / "result-two.json"]
            processes = [
                subprocess.Popen(
                    [
                        sys.executable,
                        "-c",
                        child_code,
                        quant_directory,
                        str(state_path),
                        str(result_paths[index]),
                        ACCOUNT,
                        str(go_path),
                        str(index),
                        ORDER_AT,
                    ],
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                )
                for index in range(2)
            ]
            try:
                deadline = time.monotonic() + 5.0
                ready_paths = [
                    Path(str(result_path) + ".ready") for result_path in result_paths
                ]
                while time.monotonic() < deadline and not all(
                    path.exists() for path in ready_paths
                ):
                    if any(process.poll() is not None for process in processes):
                        break
                    time.sleep(0.01)
                if not all(path.exists() for path in ready_paths):
                    outputs = [process.communicate(timeout=5) for process in processes]
                    self.fail(f"child processes did not become ready: {outputs}")
                go_path.write_text("go", encoding="utf-8")
                outputs = [process.communicate(timeout=10) for process in processes]
            finally:
                for process in processes:
                    if process.poll() is None:
                        process.terminate()
                        process.wait(timeout=5)
            for process, output in zip(processes, outputs):
                self.assertEqual(process.returncode, 0, output)
            results = [
                json.loads(path.read_text(encoding="utf-8"))
                for path in result_paths
            ]
            self.assertEqual(sum(bool(result["ok"]) for result in results), 1)
            failures = [result for result in results if not result["ok"]]
            self.assertEqual(failures[0]["type"], "LedgerConflict")
            final_state = ledger.ExecutionLedger(state_path=state_path)
            self.assertEqual(len(final_state.summary()["orders"]), 1)

    def test_ledger_schema_v2_rejects_v1_explicitly_without_modification(self):
        self.assertEqual(
            ledger.LEDGER_SCHEMA_VERSION,
            "v12.round4.execution-ledger.v2",
        )
        self.assertIn(
            "v12.round4.execution-ledger.v1",
            ledger.LEGACY_LEDGER_SCHEMA_VERSIONS,
        )
        current = ledger.ExecutionLedger(
            account_id=ACCOUNT,
            position_mode="hedge",
        )
        envelope = current.export_state()
        self.assertEqual(
            envelope["schemaVersion"],
            ledger.LEDGER_SCHEMA_VERSION,
        )
        legacy_state = copy.deepcopy(envelope["state"])
        legacy_state["schemaVersion"] = "v12.round4.execution-ledger.v1"
        legacy_envelope = {
            "schemaVersion": "v12.round4.execution-ledger.v1",
            "stateDigest": ledger.digest_json(legacy_state),
            "state": legacy_state,
        }
        with self.assertRaises(ledger.LegacyLedgerSchemaError) as in_memory:
            ledger.ExecutionLedger(state=legacy_envelope)
        message = str(in_memory.exception).lower()
        self.assertIn("legacy", message)
        self.assertIn("migrate", message)
        self.assertIn("archive", message)

        with tempfile.TemporaryDirectory() as directory:
            legacy_path = Path(directory) / "legacy-v1.json"
            raw = (
                json.dumps(legacy_envelope, ensure_ascii=False, sort_keys=True, indent=2)
                + "\n"
            ).encode("utf-8")
            legacy_path.write_bytes(raw)
            with self.assertRaises(ledger.LegacyLedgerSchemaError):
                ledger.ExecutionLedger(state_path=legacy_path)
            self.assertEqual(legacy_path.read_bytes(), raw)
            self.assertFalse(
                legacy_path.with_name(legacy_path.name + ".lock").exists()
            )

        unsupported = copy.deepcopy(legacy_envelope)
        unsupported["schemaVersion"] = "v12.round4.execution-ledger.v99"
        with self.assertRaises(ledger.LedgerValidationError) as unknown:
            ledger.ExecutionLedger(state=unsupported)
        self.assertNotIsInstance(
            unknown.exception,
            ledger.LegacyLedgerSchemaError,
        )

    def test_atomic_persistence_reloads_ownership_and_detects_tampering(self):
        with tempfile.TemporaryDirectory() as directory:
            state_path = Path(directory) / "ledger.json"
            instance = ledger.ExecutionLedger(
                account_id=ACCOUNT,
                position_mode="hedge",
                state_path=state_path,
            )
            instance.ingest_exchange_snapshot(exchange_snapshot())
            submit_default(
                instance,
                quantity=2.0,
                client_order_id="durable-client",
            )
            instance.record_ack(
                "cmd-1",
                ack_status="accepted",
                exchange_order_id="durable-exchange",
                at=ACK_AT,
            )
            instance.record_fill(
                "cmd-1",
                fill_id="durable-fill",
                quantity=1.0,
                price=100.0,
                fee=0.2,
                at=FILL_AT,
            )

            reloaded = ledger.ExecutionLedger(
                state_path=state_path,
                account_id=ACCOUNT,
                position_mode="hedge",
            )
            self.assertEqual(reloaded.positions(), instance.positions())
            self.assertEqual(reloaded.reservations(), instance.reservations())
            replay = submit_default(
                reloaded,
                quantity=2.0,
                client_order_id="durable-client",
                at="2026-12-17T00:03:10Z",
            )
            self.assertTrue(replay["idempotentReplay"])
            self.assertEqual(replay["filledQuantity"], 1.0)
            self.assertEqual(replay["reservedMargin"], 20.0)

            tampered = json.loads(state_path.read_text(encoding="utf-8"))
            tampered["stateDigest"] = "0" * 64
            state_path.write_text(json.dumps(tampered), encoding="utf-8")
            with self.assertRaises(ledger.LedgerValidationError):
                ledger.ExecutionLedger(state_path=state_path)


def build_q45_fixture(
    *,
    equity,
    bills,
    fills,
    positions,
    funding,
    symbols=None,
    account_id="audit-account",
    mode="offline_export",
):
    normalized_symbols = (
        {"BTC": {"contractMultiplier": 1.0, "currency": "USDT"}}
        if symbols is None
        else symbols
    )
    payloads = {
        "equity": equity,
        "bills": bills,
        "positions": positions,
        "funding": funding,
        "fills": fills,
        "symbols": normalized_symbols,
    }
    sources = {
        source_name: {
            "sourceTimestamp": WINDOW_END,
            "digest": ledger.digest_json(payload),
        }
        for source_name, payload in payloads.items()
    }
    return {
        "schemaVersion": ledger.Q45_FIXTURE_SCHEMA_VERSION,
        "mode": mode,
        "accountId": account_id,
        "window": {"start": WINDOW_START, "end": WINDOW_END},
        "sources": sources,
        "completeness": {
            source_name: True
            for source_name in (
                "equity",
                "bills",
                "positions",
                "funding",
                "fills",
                "symbols",
            )
        },
        **payloads,
    }


def resign_source(fixture, source_name):
    fixture["sources"][source_name]["digest"] = ledger.digest_json(
        fixture[source_name]
    )


class Q45AuditTests(unittest.TestCase):
    def setUp(self):
        self.fixture = ledger.simulate_q45_fixture()

    def test_simulator_balances_equity_fees_funding_and_attribution(self):
        report = ledger.audit_q45(self.fixture)
        self.assertEqual(report["status"], "PASSED")
        self.assertTrue(report["complete"])
        self.assertTrue(report["riskAllowed"])
        self.assertEqual(report["riskBlockers"], [])
        self.assertEqual(report["costBasisMethod"], "moving_weighted_average")
        account = report["account"]
        self.assertEqual(account["tradingNet"], 40.2)
        self.assertEqual(account["marginUsed"], 40.0)
        self.assertEqual(account["availableBalance"], 1048.2)
        self.assertEqual(account["totalEquity"], 1088.2)
        self.assertAlmostEqual(
            account["endingEquity"]
            - account["startingEquity"]
            - account["netDeposits"]
            - account["otherNetCashFlows"],
            account["tradingNet"],
            places=10,
        )

        long_row = report["metrics"]["BTC:long"]
        self.assertEqual(long_row["costBasisMethod"], "moving_weighted_average")
        self.assertEqual(long_row["realizedPnl"], 11.0)
        self.assertEqual(long_row["unrealizedPnl"], 24.0)
        self.assertEqual(long_row["openingFees"], 0.3)
        self.assertEqual(long_row["closingFees"], 0.1)
        self.assertEqual(long_row["settledFunding"], 0.5)
        self.assertEqual(long_row["actualNet"], 35.1)
        self.assertEqual(long_row["marginUsed"], 30.0)
        self.assertEqual(long_row["availableBalance"], 1048.2)
        self.assertEqual(long_row["totalEquity"], 1088.2)

        short_row = report["metrics"]["BTC:short"]
        self.assertEqual(short_row["realizedPnl"], 2.0)
        self.assertEqual(short_row["unrealizedPnl"], 0.0)
        self.assertEqual(short_row["openingFees"], 0.15)
        self.assertEqual(short_row["closingFees"], 0.15)
        self.assertEqual(short_row["settledFunding"], -0.4)
        self.assertEqual(short_row["actualNet"], 1.3)

        external_row = report["metrics"]["ETH:long"]
        self.assertEqual(external_row["realizedPnl"], 0.0)
        self.assertEqual(external_row["unrealizedPnl"], 4.0)
        self.assertEqual(external_row["openingFees"], 0.2)
        self.assertEqual(external_row["closingFees"], 0.0)
        self.assertEqual(external_row["settledFunding"], 0.0)
        self.assertEqual(external_row["actualNet"], 3.8)

        self.assertEqual(report["strategies"]["btc-long"]["actualNet"], 35.1)
        self.assertEqual(report["strategies"]["btc-short"]["actualNet"], 1.3)
        self.assertEqual(report["strategies"]["external_unowned"]["actualNet"], 3.8)
        attribution = report["attribution"]
        self.assertEqual(attribution["strategyAttributedNet"], 36.4)
        self.assertEqual(attribution["externalAttributedNet"], 3.8)
        self.assertEqual(attribution["totalAttributedNet"], 40.2)
        self.assertEqual(attribution["unexplainedDifference"], 0.0)
        self.assertEqual(attribution["attributionResidual"], 0.0)
        self.assertEqual(attribution["billCashTradingNet"], 12.2)
        self.assertEqual(attribution["billExplainedTradingNet"], 40.2)
        self.assertEqual(report["unsettledFunding"], {"count": 1, "amount": -0.25})

        slippage = report["slippage"]
        self.assertEqual(slippage["cost"], 3.0)
        self.assertEqual(slippage["referenceNetBeforeSlippage"], 43.2)
        self.assertEqual(slippage["referenceNetAfterSlippageOnce"], 40.2)
        self.assertEqual(slippage["actualNet"], 40.2)
        self.assertFalse(slippage["actualNetDeductsReferenceSlippageAgain"])
        self.assertTrue(slippage["doubleDeductionInvariant"])
        self.assertTrue(report["invariants"]["slippageDoubleDeductionInvariant"])
        for source_name, source in report["provenance"]["sources"].items():
            self.assertTrue(source["complete"], source_name)
            self.assertTrue(source["digestVerified"], source_name)
            self.assertEqual(source["sourceTimestamp"], WINDOW_END)
        fills_by_id = {
            fill["fillId"]: fill["filledAt"] for fill in self.fixture["fills"]
        }
        funding_by_id = {
            entry["fundingId"]: entry["settledAt"]
            for entry in self.fixture["funding"]
        }
        self.assertLess(
            fills_by_id["sim-fill-short-open"],
            funding_by_id["sim-funding-short"],
        )
        self.assertLess(
            funding_by_id["sim-funding-short"],
            fills_by_id["sim-fill-short-close"],
        )
        self.assertLess(
            fills_by_id["sim-fill-long-open-2"],
            funding_by_id["sim-funding-long"],
        )
        self.assertLess(
            fills_by_id["sim-fill-external-open"],
            funding_by_id["sim-funding-external-unsettled"],
        )

    def test_uphill_slippage_is_analyzed_once_and_not_deducted_again(self):
        fixture = build_q45_fixture(
            equity={
                "startingEquity": 1000.0,
                "endingEquity": 1010.0,
                "netDeposits": 0.0,
                "otherNetCashFlows": 0.0,
                "marginUsed": 10.0,
                "availableBalance": 1000.0,
                "totalEquity": 1010.0,
                "currency": "USDT",
            },
            bills=[],
            fills=[
                {
                    "fillId": "uphill-open",
                    "orderId": "uphill-order",
                    "filledAt": "2026-12-17T00:10:00Z",
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "open",
                    "quantity": 1.0,
                    "price": 110.0,
                    "referencePrice": 100.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-slippage",
                }
            ],
            positions={
                "startingPositions": [],
                "endingPositions": [
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 110.0,
                        "markPrice": 120.0,
                        "marginUsed": 10.0,
                        "strategyId": "strategy-slippage",
                    }
                ],
            },
            funding=[],
        )
        report = ledger.audit_q45(fixture)
        self.assertEqual(report["status"], "PASSED")
        row = report["metrics"]["BTC:long"]
        self.assertEqual(row["actualNet"], 10.0)
        self.assertEqual(row["slippage"]["cost"], 10.0)
        self.assertEqual(row["slippage"]["referenceNetBeforeSlippage"], 20.0)
        self.assertEqual(row["slippage"]["referenceNetAfterSlippageOnce"], 10.0)
        self.assertEqual(row["slippage"]["actualNet"], 10.0)
        self.assertFalse(row["slippage"]["actualNetDeductsReferenceSlippageAgain"])
        self.assertTrue(row["slippage"]["doubleDeductionInvariant"])

    def test_starting_position_unrealized_is_removed_for_period_attribution(self):
        fixture = build_q45_fixture(
            equity={
                "startingEquity": 1020.0,
                "endingEquity": 1035.0,
                "netDeposits": 0.0,
                "otherNetCashFlows": 0.0,
                "marginUsed": 0.0,
                "availableBalance": 1035.0,
                "totalEquity": 1035.0,
                "currency": "USDT",
            },
            bills=[
                {
                    "billId": "close-pnl",
                    "occurredAt": "2026-12-17T00:20:00Z",
                    "category": "trade_pnl",
                    "amount": 35.0,
                    "symbol": "BTC",
                    "side": "long",
                    "strategyId": "strategy-carry",
                }
            ],
            fills=[
                {
                    "fillId": "close-fill",
                    "orderId": "close-order",
                    "filledAt": "2026-12-17T00:20:00Z",
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "close",
                    "quantity": 1.0,
                    "price": 115.0,
                    "referencePrice": 114.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-carry",
                }
            ],
            positions={
                "startingPositions": [
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 80.0,
                        "markPrice": 100.0,
                        "marginUsed": 20.0,
                        "strategyId": "strategy-carry",
                    }
                ],
                "endingPositions": [],
            },
            funding=[],
        )
        report = ledger.audit_q45(fixture)
        self.assertEqual(report["status"], "PASSED")
        row = report["metrics"]["BTC:long"]
        self.assertEqual(row["realizedPnl"], 35.0)
        self.assertEqual(row["startingUnrealizedPnl"], 20.0)
        self.assertEqual(row["unrealizedPnl"], 0.0)
        self.assertEqual(row["periodGrossPnl"], 15.0)
        self.assertEqual(row["actualNet"], 15.0)
        self.assertEqual(row["slippage"]["closingCost"], -1.0)
        self.assertEqual(row["slippage"]["referenceNetBeforeSlippage"], 14.0)
        self.assertEqual(row["slippage"]["referenceNetAfterSlippageOnce"], 15.0)
        self.assertTrue(row["slippage"]["doubleDeductionInvariant"])
        self.assertEqual(report["attribution"]["unexplainedDifference"], 0.0)

    def test_aggregate_ending_positions_apply_unrealized_once(self):
        aggregate = copy.deepcopy(self.fixture)
        for position in aggregate["positions"]["endingPositions"]:
            position.pop("strategyId", None)
            position.pop("ownership", None)
        resign_source(aggregate, "positions")
        report = ledger.audit_q45(aggregate)
        self.assertEqual(report["status"], "PASSED")
        self.assertEqual(report["metrics"]["BTC:long"]["unrealizedPnl"], 24.0)
        self.assertEqual(report["metrics"]["BTC:long"]["actualNet"], 35.1)
        self.assertEqual(report["metrics"]["BTC:long"]["marginUsed"], 30.0)
        self.assertEqual(report["metrics"]["ETH:long"]["unrealizedPnl"], 4.0)
        self.assertEqual(report["metrics"]["ETH:long"]["actualNet"], 3.8)
        self.assertEqual(report["attribution"]["totalAttributedNet"], 40.2)
        self.assertIsNone(report["strategies"]["btc-long"]["marginUsed"])

    def test_aggregate_position_allocates_multiple_owners_without_double_count(self):
        fixture = build_q45_fixture(
            equity={
                "startingEquity": 1000.0,
                "endingEquity": 1030.0,
                "netDeposits": 0.0,
                "otherNetCashFlows": 0.0,
                "marginUsed": 40.0,
                "availableBalance": 990.0,
                "totalEquity": 1030.0,
                "currency": "USDT",
            },
            bills=[],
            fills=[
                {
                    "fillId": "owner-a-open",
                    "orderId": "owner-a-order",
                    "filledAt": "2026-12-17T00:10:00Z",
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "open",
                    "quantity": 1.0,
                    "price": 100.0,
                    "referencePrice": 100.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-a",
                },
                {
                    "fillId": "owner-b-open",
                    "orderId": "owner-b-order",
                    "filledAt": "2026-12-17T00:11:00Z",
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "open",
                    "quantity": 1.0,
                    "price": 110.0,
                    "referencePrice": 110.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-b",
                },
            ],
            positions={
                "startingPositions": [],
                "endingPositions": [
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 2.0,
                        "avgEntryPrice": 105.0,
                        "markPrice": 120.0,
                        "marginUsed": 40.0,
                    }
                ],
            },
            funding=[],
        )
        report = ledger.audit_q45(fixture)
        self.assertEqual(report["status"], "PASSED")
        row = report["metrics"]["BTC:long"]
        self.assertEqual(row["unrealizedPnl"], 30.0)
        self.assertEqual(row["actualNet"], 30.0)
        self.assertEqual(row["averageEntryPrice"], 105.0)
        self.assertEqual(row["marginUsed"], 40.0)
        self.assertEqual(report["strategies"]["strategy-a"]["actualNet"], 20.0)
        self.assertEqual(report["strategies"]["strategy-b"]["actualNet"], 10.0)
        self.assertEqual(report["attribution"]["totalAttributedNet"], 30.0)

    def test_unexplained_equity_difference_blocks_new_risk(self):
        broken = copy.deepcopy(self.fixture)
        broken["equity"]["endingEquity"] += 0.5
        broken["equity"]["totalEquity"] += 0.5
        broken["equity"]["availableBalance"] += 0.5
        resign_source(broken, "equity")
        report = ledger.audit_q45(broken)
        self.assertEqual(report["status"], "BLOCKED")
        self.assertFalse(report["riskAllowed"])
        self.assertEqual(report["account"]["tradingNet"], 40.7)
        self.assertEqual(report["attribution"]["unexplainedDifference"], 0.5)
        self.assertEqual(report["attribution"]["attributionResidual"], 0.5)
        self.assertIn("unexplained_attribution_difference", report["blockers"])
        self.assertIn("unexplained_equity_bill_difference", report["blockers"])
        self.assertFalse(report["invariants"]["accountAttributionBalanced"])
        self.assertFalse(report["invariants"]["equityBillReconciliationBalanced"])

    def test_missing_or_incomplete_sources_yield_null_and_block(self):
        checks = {
            "equity": lambda report: (
                report["account"]["tradingNet"] is None
                and report["account"]["marginUsed"] is None
                and report["metrics"]["BTC:long"]["availableBalance"] is None
            ),
            "bills": lambda report: (
                report["bills"]["available"] is False
                and report["bills"]["tradingCashNet"] is None
                and report["attribution"]["unexplainedDifference"] is None
            ),
            "positions": lambda report: (
                report["metrics"]["BTC:long"]["unrealizedPnl"] is None
                and report["metrics"]["BTC:long"]["actualNet"] is None
            ),
            "funding": lambda report: (
                report["metrics"]["BTC:long"]["settledFunding"] is None
                and report["metrics"]["BTC:long"]["actualNet"] is None
                and report["attribution"]["totalAttributedNet"] is None
            ),
            "fills": lambda report: (
                report["metrics"]["BTC:long"]["realizedPnl"] is None
                and report["metrics"]["BTC:long"]["actualNet"] is None
            ),
            "symbols": lambda report: (
                report["metrics"]["BTC:long"]["realizedPnl"] is None
                and report["metrics"]["BTC:long"]["contractMultiplier"] is None
            ),
        }
        for source_name, assertion in checks.items():
            with self.subTest(missing=source_name):
                missing = copy.deepcopy(self.fixture)
                del missing[source_name]
                report = ledger.audit_q45(missing)
                self.assertEqual(report["status"], "BLOCKED")
                self.assertFalse(report["complete"])
                self.assertFalse(report["riskAllowed"])
                self.assertIn(f"missing_source:{source_name}", report["blockers"])
                self.assertTrue(assertion(report), report["metrics"])

            with self.subTest(incomplete=source_name):
                incomplete = copy.deepcopy(self.fixture)
                incomplete["completeness"][source_name] = False
                report = ledger.audit_q45(incomplete)
                self.assertEqual(report["status"], "BLOCKED")
                self.assertFalse(report["dataComplete"])
                self.assertFalse(report["riskAllowed"])
                self.assertIn(f"incomplete_source:{source_name}", report["blockers"])
                self.assertTrue(assertion(report), report["metrics"])

    def test_digest_timestamp_and_record_completeness_mismatches_fail_closed(self):
        digest_broken = copy.deepcopy(self.fixture)
        digest_broken["funding"][0]["amount"] = 0.75
        report = ledger.audit_q45(digest_broken)
        self.assertIn("source_digest_mismatch:funding", report["blockers"])
        self.assertIsNone(report["metrics"]["BTC:long"]["settledFunding"])
        self.assertFalse(report["riskAllowed"])

        timestamp_broken = copy.deepcopy(self.fixture)
        timestamp_broken["sources"]["equity"]["sourceTimestamp"] = "2026-12-17T00:30:00Z"
        timestamp_report = ledger.audit_q45(timestamp_broken)
        self.assertIn(
            "source_timestamp_before_window_end:equity",
            timestamp_report["blockers"],
        )
        self.assertIsNone(timestamp_report["account"]["tradingNet"])

        unsettled_missing = copy.deepcopy(self.fixture)
        del unsettled_missing["funding"][0]["settled"]
        resign_source(unsettled_missing, "funding")
        unsettled_report = ledger.audit_q45(unsettled_missing)
        self.assertTrue(
            any(
                blocker.startswith("invalid_source:funding:")
                for blocker in unsettled_report["blockers"]
            )
        )
        self.assertIsNone(unsettled_report["metrics"]["BTC:long"]["settledFunding"])
        self.assertFalse(unsettled_report["riskAllowed"])

        unknown_bill = copy.deepcopy(self.fixture)
        unknown_bill["bills"][0]["category"] = "mystery_cash_flow"
        resign_source(unknown_bill, "bills")
        unknown_bill_report = ledger.audit_q45(unknown_bill)
        self.assertTrue(
            any(
                blocker.startswith("invalid_source:bills:")
                for blocker in unknown_bill_report["blockers"]
            )
        )
        self.assertIsNone(unknown_bill_report["bills"]["tradingCashNet"])
        self.assertFalse(unknown_bill_report["riskAllowed"])

    def test_fee_and_funding_bill_mismatches_block_risk(self):
        fee_broken = copy.deepcopy(self.fixture)
        fee_bill = next(
            bill for bill in fee_broken["bills"] if bill["billId"] == "sim-bill-open-fee-long-2"
        )
        fee_bill["amount"] = -0.15
        resign_source(fee_broken, "bills")
        fee_report = ledger.audit_q45(fee_broken)
        self.assertFalse(fee_report["riskAllowed"])
        self.assertIn("bill_component_mismatch", fee_report["blockers"])
        self.assertFalse(fee_report["bills"]["balanced"])
        self.assertTrue(fee_report["bills"]["componentMismatches"])
        self.assertEqual(fee_report["metrics"]["BTC:long"]["openingFees"], 0.3)

        funding_broken = copy.deepcopy(self.fixture)
        funding_bill = next(
            bill
            for bill in funding_broken["bills"]
            if bill["billId"] == "sim-bill-funding-long"
        )
        funding_bill["strategyId"] = "btc-short"
        resign_source(funding_broken, "bills")
        funding_report = ledger.audit_q45(funding_broken)
        self.assertFalse(funding_report["riskAllowed"])
        self.assertIn("bill_component_mismatch", funding_report["blockers"])
        mismatches = funding_report["bills"]["componentMismatches"]
        self.assertTrue(any(row["category"] == "funding" for row in mismatches))
        self.assertEqual(
            funding_report["metrics"]["BTC:long"]["settledFunding"],
            0.5,
        )

    def test_every_source_requires_64_char_digest_and_matching_account(self):
        missing_digest = copy.deepcopy(self.fixture)
        del missing_digest["sources"]["funding"]["digest"]
        missing_report = ledger.audit_q45(missing_digest)
        self.assertFalse(missing_report["riskAllowed"])
        self.assertIn("missing_source_digest:funding", missing_report["blockers"])
        self.assertFalse(
            missing_report["provenance"]["sources"]["funding"]["digestVerified"]
        )
        self.assertIsNone(
            missing_report["metrics"]["BTC:long"]["settledFunding"]
        )

        short_digest = copy.deepcopy(self.fixture)
        short_digest["sources"]["bills"]["digest"] = "abc123"
        short_report = ledger.audit_q45(short_digest)
        self.assertIn("invalid_source_digest:bills", short_report["blockers"])
        self.assertFalse(short_report["bills"]["available"])
        self.assertFalse(short_report["riskAllowed"])

        account_mismatch = copy.deepcopy(self.fixture)
        account_mismatch["fills"][0]["accountId"] = "other-account"
        resign_source(account_mismatch, "fills")
        account_report = ledger.audit_q45(account_mismatch)
        self.assertTrue(
            any(
                blocker.startswith("invalid_source:fills:")
                and "does not match fixture account" in blocker
                for blocker in account_report["blockers"]
            )
        )
        self.assertFalse(account_report["riskAllowed"])

    def test_opposite_effect_fee_fields_must_be_zero(self):
        open_fee = copy.deepcopy(self.fixture)
        open_fill = next(
            fill
            for fill in open_fee["fills"]
            if fill["fillId"] == "sim-fill-long-open-1"
        )
        open_fill["closingFee"] = 0.01
        resign_source(open_fee, "fills")
        open_report = ledger.audit_q45(open_fee)
        self.assertTrue(
            any(
                blocker.startswith("invalid_source:fills:")
                and "closingFee must be zero" in blocker
                for blocker in open_report["blockers"]
            )
        )
        self.assertIsNone(open_report["metrics"]["BTC:long"]["actualNet"])
        self.assertFalse(open_report["riskAllowed"])

        close_fee = copy.deepcopy(self.fixture)
        close_fill = next(
            fill
            for fill in close_fee["fills"]
            if fill["fillId"] == "sim-fill-long-close"
        )
        close_fill["openingFee"] = 0.01
        resign_source(close_fee, "fills")
        close_report = ledger.audit_q45(close_fee)
        self.assertTrue(
            any(
                blocker.startswith("invalid_source:fills:")
                and "openingFee must be zero" in blocker
                for blocker in close_report["blockers"]
            )
        )
        self.assertFalse(close_report["riskAllowed"])

        bill_effect = copy.deepcopy(self.fixture)
        opening_bill = next(
            bill
            for bill in bill_effect["bills"]
            if bill["billId"] == "sim-bill-open-fee-long-1"
        )
        opening_bill["positionEffect"] = "close"
        resign_source(bill_effect, "bills")
        bill_report = ledger.audit_q45(bill_effect)
        self.assertTrue(
            any(
                blocker.startswith("invalid_source:bills:")
                and "conflicts with opening_fee" in blocker
                for blocker in bill_report["blockers"]
            )
        )
        self.assertFalse(bill_report["riskAllowed"])

    def test_moving_weighted_average_cost_matches_execution_ledger(self):
        fixture = build_q45_fixture(
            equity={
                "startingEquity": 1000.0,
                "endingEquity": 1054.0,
                "netDeposits": 0.0,
                "otherNetCashFlows": 0.0,
                "marginUsed": 30.0,
                "availableBalance": 1024.0,
                "totalEquity": 1054.0,
                "currency": "USDT",
            },
            bills=[
                {
                    "billId": "weighted-average-pnl",
                    "occurredAt": "2026-12-17T00:30:00Z",
                    "category": "trade_pnl",
                    "amount": 27.0,
                    "symbol": "BTC",
                    "side": "long",
                    "strategyId": "strategy-average",
                }
            ],
            fills=[
                {
                    "fillId": "average-open-one",
                    "orderId": "average-order-one",
                    "filledAt": "2026-12-17T00:10:00Z",
                    "sequence": 1,
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "open",
                    "quantity": 1.0,
                    "price": 102.0,
                    "referencePrice": 100.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-average",
                },
                {
                    "fillId": "average-open-two",
                    "orderId": "average-order-two",
                    "filledAt": "2026-12-17T00:20:00Z",
                    "sequence": 2,
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "open",
                    "quantity": 1.0,
                    "price": 204.0,
                    "referencePrice": 200.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-average",
                },
                {
                    "fillId": "average-close",
                    "orderId": "average-order-close",
                    "filledAt": "2026-12-17T00:30:00Z",
                    "sequence": 3,
                    "symbol": "BTC",
                    "side": "long",
                    "positionEffect": "close",
                    "quantity": 1.0,
                    "price": 180.0,
                    "referencePrice": 175.0,
                    "openingFee": 0.0,
                    "closingFee": 0.0,
                    "strategyId": "strategy-average",
                },
            ],
            positions={
                "startingPositions": [],
                "endingPositions": [
                    {
                        "symbol": "BTC",
                        "side": "long",
                        "quantity": 1.0,
                        "avgEntryPrice": 153.0,
                        "markPrice": 180.0,
                        "marginUsed": 30.0,
                        "strategyId": "strategy-average",
                    }
                ],
            },
            funding=[],
        )
        report = ledger.audit_q45(fixture)
        self.assertEqual(report["status"], "PASSED")
        self.assertEqual(report["costBasisMethod"], "moving_weighted_average")
        row = report["metrics"]["BTC:long"]
        self.assertEqual(row["costBasisMethod"], "moving_weighted_average")
        self.assertEqual(row["realizedPnl"], 27.0)
        self.assertEqual(row["unrealizedPnl"], 27.0)
        self.assertEqual(row["actualNet"], 54.0)
        self.assertEqual(row["slippage"]["cost"], 1.0)
        self.assertEqual(row["slippage"]["openingCost"], 6.0)
        self.assertEqual(row["slippage"]["closingCost"], -5.0)
        self.assertEqual(row["slippage"]["referenceGrossPnl"], 55.0)
        self.assertTrue(row["slippage"]["doubleDeductionInvariant"])

        execution = make_ledger(max_snapshot_age_ms=600_000)
        submit_default(
            execution,
            command_id="exec-open-one",
            strategy_id="strategy-average",
            quantity=1.0,
            price=102.0,
            at="2026-12-17T00:01:00Z",
            client_order_id="exec-open-one",
        )
        execution.record_ack(
            "exec-open-one",
            ack_status="accepted",
            exchange_order_id="exec-exchange-one",
            at="2026-12-17T00:01:10Z",
        )
        submit_default(
            execution,
            command_id="exec-open-two",
            strategy_id="strategy-average",
            quantity=1.0,
            price=204.0,
            at="2026-12-17T00:01:20Z",
            client_order_id="exec-open-two",
        )
        execution.record_ack(
            "exec-open-two",
            ack_status="accepted",
            exchange_order_id="exec-exchange-two",
            at="2026-12-17T00:01:30Z",
        )
        execution.record_fill(
            "exec-open-one",
            fill_id="exec-fill-one",
            quantity=1.0,
            price=102.0,
            at="2026-12-17T00:02:00Z",
        )
        execution.record_fill(
            "exec-open-two",
            fill_id="exec-fill-two",
            quantity=1.0,
            price=204.0,
            at="2026-12-17T00:02:10Z",
        )
        self.assertEqual(execution.positions()[0]["avgEntryPrice"], 153.0)
        submit_default(
            execution,
            command_id="exec-close",
            strategy_id="strategy-average",
            quantity=1.0,
            price=180.0,
            reduce_only=True,
            at="2026-12-17T00:02:20Z",
            client_order_id="exec-close",
        )
        execution.record_ack(
            "exec-close",
            ack_status="accepted",
            exchange_order_id="exec-exchange-close",
            at="2026-12-17T00:02:30Z",
        )
        execution.record_fill(
            "exec-close",
            fill_id="exec-fill-close",
            quantity=1.0,
            price=180.0,
            at="2026-12-17T00:02:40Z",
        )
        self.assertEqual(
            execution.get_fill("exec-fill-close")["realizedPnlGross"],
            27.0,
        )

    def test_funding_replays_chronologically_and_requires_owner_position(self):
        before_open = copy.deepcopy(self.fixture)
        before_funding = next(
            entry
            for entry in before_open["funding"]
            if entry["fundingId"] == "sim-funding-long"
        )
        before_funding["settledAt"] = "2026-12-17T00:05:00Z"
        resign_source(before_open, "funding")
        before_report = ledger.audit_q45(before_open)
        self.assertFalse(before_report["riskAllowed"])
        self.assertTrue(
            any(
                blocker.startswith("trade_accounting_error:")
                and "has no owned BTC long position" in blocker
                for blocker in before_report["blockers"]
            )
        )
        self.assertIsNone(before_report["metrics"]["BTC:long"]["settledFunding"])

        after_close = copy.deepcopy(self.fixture)
        after_funding = next(
            entry
            for entry in after_close["funding"]
            if entry["fundingId"] == "sim-funding-short"
        )
        after_funding["settledAt"] = "2026-12-17T00:50:00Z"
        resign_source(after_close, "funding")
        after_report = ledger.audit_q45(after_close)
        self.assertFalse(after_report["riskAllowed"])
        self.assertTrue(
            any(
                blocker.startswith("trade_accounting_error:")
                and "has no owned BTC short position" in blocker
                for blocker in after_report["blockers"]
            )
        )

        wrong_side = copy.deepcopy(self.fixture)
        wrong_funding = next(
            entry
            for entry in wrong_side["funding"]
            if entry["fundingId"] == "sim-funding-long"
        )
        wrong_funding["side"] = "short"
        resign_source(wrong_side, "funding")
        wrong_report = ledger.audit_q45(wrong_side)
        self.assertFalse(wrong_report["riskAllowed"])
        self.assertTrue(
            any(
                blocker.startswith("trade_accounting_error:")
                and "has no owned BTC short position" in blocker
                for blocker in wrong_report["blockers"]
            )
        )

    def test_local_export_loading_and_deterministic_simulator(self):
        first_simulation = ledger.simulate_q45_fixture()
        second_simulation = ledger.simulate_q45_fixture()
        self.assertEqual(first_simulation, second_simulation)
        first_report = ledger.audit_q45(first_simulation)
        second_report = ledger.audit_q45(second_simulation)
        self.assertEqual(first_report, second_report)

        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "q45-fixture.json"
            raw = (
                json.dumps(self.fixture, ensure_ascii=False, sort_keys=True, indent=2)
                + "\n"
            ).encode("utf-8")
            path.write_bytes(raw)
            report = ledger.audit_q45(path)
            self.assertEqual(report["status"], "PASSED")
            self.assertEqual(
                report["provenance"]["fileSha256"],
                hashlib.sha256(raw).hexdigest(),
            )
            loaded = ledger.load_q45_fixture(path)
            self.assertEqual(loaded["fileSha256"], hashlib.sha256(raw).hexdigest())

        with self.assertRaises(ledger.Q45AuditError):
            ledger.load_q45_fixture("https://example.invalid/q45.json")
        with self.assertRaises(ledger.Q45AuditError):
            ledger.audit_q45({"schemaVersion": "wrong"})

    def test_explicit_empty_complete_fixture_is_zero_but_missing_is_not(self):
        empty_fixture = build_q45_fixture(
            equity={
                "startingEquity": 100.0,
                "endingEquity": 100.0,
                "netDeposits": 0.0,
                "otherNetCashFlows": 0.0,
                "marginUsed": 0.0,
                "availableBalance": 100.0,
                "totalEquity": 100.0,
                "currency": "USDT",
            },
            bills=[],
            fills=[],
            positions={"startingPositions": [], "endingPositions": []},
            funding=[],
            symbols={},
        )
        passed = ledger.audit_q45(empty_fixture)
        self.assertEqual(passed["status"], "PASSED")
        self.assertTrue(passed["riskAllowed"])
        self.assertEqual(passed["attribution"]["totalAttributedNet"], 0.0)
        self.assertEqual(passed["slippage"]["cost"], 0.0)
        self.assertEqual(passed["metrics"], {})

        missing = copy.deepcopy(empty_fixture)
        del missing["funding"]
        blocked = ledger.audit_q45(missing)
        self.assertEqual(blocked["status"], "BLOCKED")
        self.assertFalse(blocked["riskAllowed"])
        self.assertIn("missing_source:funding", blocked["blockers"])
        self.assertIsNone(blocked["attribution"]["totalAttributedNet"])


if __name__ == "__main__":
    unittest.main()
