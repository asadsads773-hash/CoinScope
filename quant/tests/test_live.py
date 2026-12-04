"""Exercise official CTA callbacks against acknowledged exchange snapshots.

Fixtures represent OKX DEMO responses; no network or fabricated matching runs.
"""
import copy
from datetime import datetime, timedelta
from decimal import Decimal
import unittest
from unittest.mock import patch
import uuid

from live import LiveEngine, LiveRegistry
from runner import InputError, INTERVALS, SPECS
from test_runner import request
from vnpy_ctastrategy.base import EngineType


class Clock:
    def __init__(self, value):
        self.value = value

    def __call__(self):
        return self.value

    def advance(self, seconds=1):
        self.value += timedelta(seconds=seconds)


def live_request(template="double-ma", bar="15m", **overrides):
    payload = request(template, bar, SPECS[template]["minimumBars"][bar], flat=True)
    payload.update(sessionId=str(uuid.uuid4()), instId="BTC-USDT-SWAP", unitVolume=1,
                   lotSize=.01, minSize=.01, priceTick=.01,
                   snapshot={"positions": [], "orders": []})
    payload.update(overrides)
    clock = Clock(datetime.fromisoformat(payload["candles"][-1]["datetime"]) + timedelta(seconds=INTERVALS[bar]))
    return payload, clock


def make_engine(template="double-ma", bar="15m", **overrides):
    payload, clock = live_request(template, bar, **overrides)
    return LiveEngine(payload, clock), clock


def snapshot(position=0, orders=()):
    return {"positions": [{"instId": "BTC-USDT-SWAP", "volume": position}] if position else [],
            "orders": list(orders)}


def step_payload(clock, price=100, candles=(), account=None, tick_time=None):
    return {"snapshot": snapshot() if account is None else account,
            "tick": {"datetime": (tick_time or clock()).isoformat(), "price": price,
                     "bidPrice": price - .01, "askPrice": price + .01}, "candles": list(candles)}


def candle_at(time, price=100):
    return {"datetime": time.isoformat(), "open": price, "high": price + 1,
            "low": price - 1, "close": price, "volume": 100, "confirmed": True}


def intents(engine, action=None):
    result = engine.response()["intents"]
    return [row for row in result if row["action"] == action] if action else result


def place(engine, volume=1, price=100, direction="LONG", close=False, stop=False):
    callback = (engine.strategy.cover if direction == "LONG" else engine.strategy.sell) if close else (engine.strategy.buy if direction == "LONG" else engine.strategy.short)
    return callback(price, volume, stop)


def exchange_order(command, clock, traded=0, average=None, status="NOTTRADED"):
    return {"orderId": "OKX-" + command["clientOrderId"], "clientOrderId": command["clientOrderId"],
            "instId": command["instId"], "direction": command.get("direction", "LONG"),
            "volume": command.get("volume", 1), "traded": traded, "status": status,
            "averageFillPrice": average, "updatedAt": clock().isoformat()}


def acknowledge(engine, clock, command, traded=0, average=None, status="NOTTRADED", position=0):
    order = exchange_order(command, clock, traded, average, status)
    engine.sync(snapshot(position, [order]), [{"commandId": command["commandId"], "order": order}])
    return order


class LiveTests(unittest.TestCase):
    def test_additional_watchlist_swap_keeps_exchange_units_and_emits_no_warmup_orders(self):
        engine, _ = make_engine(instId="QQQ-USDT-SWAP")
        self.assertEqual(engine.symbol, "QQQ-USDT-SWAP")
        self.assertEqual(engine.unit, Decimal("1"))
        self.assertEqual(engine.lot, Decimal("0.01"))
        self.assertFalse(engine.commands)
        for symbol in ("SOL-USDT-SWAP", "XRP-USDT-SWAP", "QQQ-USDT", "BTC-USD-SWAP", "QQQ-USDT-SWAP?x=1"):
            data, clock = live_request(instId=symbol)
            with self.assertRaises(InputError):
                LiveEngine(data, clock)

    def test_supported_templates_use_original_classes_and_warmup_never_places_orders(self):
        for key, spec in SPECS.items():
            with self.subTest(template=key):
                engine, _ = make_engine(key, spec["allowedBars"][0])
                self.assertIs(type(engine.strategy), spec["class"])
                self.assertEqual(engine.get_engine_type(), EngineType.LIVE)
                self.assertTrue(engine.strategy.inited)
                self.assertTrue(engine.strategy.trading)
                self.assertEqual(engine.response()["status"], "RUNNING")
                self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
                self.assertEqual(intents(engine), [])
                self.assertEqual(engine.response()["runtime"]["stops"], [])

    def test_runtime_does_not_start_minute_bars_or_minute_only_templates(self):
        payload, clock = live_request()
        for changes in ({"bar": "1m"}, {"templateId": "king-keltner"},
                        {"templateId": "multi-signal"}, {"templateId": "multi-timeframe"}):
            with self.subTest(changes=changes), self.assertRaises(InputError) as failure:
                LiveRegistry(clock).start(payload | changes)
            self.assertEqual(failure.exception.status, 400)

    def test_initialization_requires_latest_closed_history_and_clean_contract(self):
        for changed in ("old-history", "existing-position", "existing-order"):
            with self.subTest(changed=changed):
                payload, clock = live_request()
                if changed == "old-history":
                    clock.advance(INTERVALS[payload["bar"]])
                elif changed == "existing-position":
                    payload["snapshot"] = snapshot(1)
                else:
                    payload["snapshot"] = snapshot(orders=[{"instId": payload["instId"], "status": "NOTTRADED"}])
                with self.assertRaises(InputError):
                    LiveEngine(payload, clock)

    def test_crossed_limit_quote_cannot_create_fill_without_exchange_ack(self):
        engine, clock = make_engine()
        place(engine, price=110)
        with patch.object(engine.strategy, "on_trade", wraps=engine.strategy.on_trade) as trades:
            for price in (100, 99, 98):
                clock.advance()
                engine.step(step_payload(clock, price))
            self.assertEqual(trades.call_count, 0)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
        self.assertEqual(len(intents(engine, "PLACE")), 1)

    def test_actual_cumulative_fills_produce_incremental_weighted_prices_and_units_once(self):
        engine, clock = make_engine(unitVolume=2)
        place(engine, volume=2)
        command = intents(engine, "PLACE")[0]
        self.assertEqual(command["volume"], 4)
        with patch.object(engine.strategy, "on_trade", wraps=engine.strategy.on_trade) as callback:
            acknowledge(engine, clock, command, 1, 100, "PARTTRADED", 1)
            second = exchange_order(command, clock, 2, 105, "PARTTRADED")
            engine.sync(snapshot(2, [second]))
            engine.sync(snapshot(2, [second]))
            old = exchange_order(command, clock, 1, 100, "PARTTRADED")
            engine.sync(snapshot(2, [old]))
            final = exchange_order(command, clock, 4, 115, "ALLTRADED")
            engine.sync(snapshot(4, [final]))
            engine.sync(snapshot(4, [final]))
            trades = [call.args[0] for call in callback.call_args_list]
        self.assertEqual([trade.volume for trade in trades], [.5, .5, 1])
        self.assertEqual([trade.price for trade in trades], [100, 110, 125])
        self.assertEqual(sum(trade.volume * trade.price * 2 for trade in trades), 460)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 2)
        self.assertEqual(intents(engine), [])

    def test_terminal_order_ignores_stale_active_snapshot_before_changing_fill(self):
        engine, clock = make_engine()
        place(engine)
        command = intents(engine, "PLACE")[0]
        with patch.object(engine.strategy, "on_trade", wraps=engine.strategy.on_trade) as trades:
            acknowledge(engine, clock, command, .5, 100, "CANCELLED", .5)
            stale = exchange_order(command, clock, .6, 110, "PARTTRADED")
            engine.sync(snapshot(.5, [stale]))
            self.assertEqual(trades.call_count, 1)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], .5)
        self.assertEqual(intents(engine), [])

    def test_stop_trigger_requests_limit_order_and_waits_for_real_fill(self):
        engine, clock = make_engine()
        stop_id = place(engine, price=105, stop=True)[0]
        self.assertEqual(intents(engine), [])
        clock.advance()
        engine.step(step_payload(clock, 106))
        command = intents(engine, "PLACE")[0]
        self.assertEqual(command["type"], "LIMIT")
        self.assertEqual(command["price"], 106)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
        self.assertEqual(engine.response()["runtime"]["stops"][0]["status"], "WAITING")
        clock.advance()
        engine.step(step_payload(clock, 107))
        self.assertEqual(len(intents(engine, "PLACE")), 1)
        acknowledge(engine, clock, command)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
        self.assertEqual(engine.response()["runtime"]["stops"][0]["stopId"], stop_id)
        self.assertEqual(engine.response()["runtime"]["stops"][0]["status"], "TRIGGERED")
        engine.sync(snapshot(1, [exchange_order(command, clock, 1, 106.5, "ALLTRADED")]))
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 1)

    def test_rejected_stop_child_cancels_stop_without_any_fill(self):
        for failure in ("exchange-status", "gateway-error"):
            with self.subTest(failure=failure):
                engine, clock = make_engine()
                place(engine, price=105, stop=True)
                clock.advance()
                engine.step(step_payload(clock, 106))
                command = intents(engine, "PLACE")[0]
                if failure == "gateway-error":
                    engine.sync(snapshot(), [{"commandId": command["commandId"], "error": "账户余额不足"}])
                else:
                    acknowledge(engine, clock, command, status="REJECTED")
                self.assertEqual(engine.response()["runtime"]["stops"][0]["status"], "CANCELLED")
                self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
                self.assertFalse(intents(engine, "PLACE"))

    def test_close_order_caps_to_owned_position_and_wrong_side_is_skipped(self):
        engine, clock = make_engine()
        self.assertEqual(place(engine, direction="SHORT", close=True), [])
        place(engine)
        acknowledge(engine, clock, intents(engine, "PLACE")[0], .4, 100, "CANCELLED", .4)
        self.assertEqual(place(engine, direction="LONG", close=True), [])
        place(engine, volume=50, direction="SHORT", close=True)
        command = intents(engine, "PLACE")[0]
        self.assertEqual(command["offset"], "CLOSE")
        self.assertEqual(command["volume"], .4)

    def test_waiting_close_stop_rechecks_reduced_position_when_triggered(self):
        engine, clock = make_engine()
        place(engine)
        acknowledge(engine, clock, intents(engine, "PLACE")[0], 1, 100, "ALLTRADED", 1)
        place(engine, price=95, direction="SHORT", close=True, stop=True)
        place(engine, volume=.6, direction="SHORT", close=True)
        acknowledge(engine, clock, intents(engine, "PLACE")[0], .6, 101, "ALLTRADED", .4)
        clock.advance()
        engine.step(step_payload(clock, 94, account=snapshot(.4)))
        command = intents(engine, "PLACE")[0]
        self.assertEqual(command["type"], "LIMIT")
        self.assertEqual(command["price"], 94)
        self.assertEqual(command["offset"], "CLOSE")
        self.assertEqual(command["volume"], .4)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], .4)

    def test_bad_quotes_and_bars_do_not_advance_callbacks_or_emit_intents(self):
        for fault in ("stale", "future", "missing-bid", "missing-ask", "crossed-book", "gap", "unconfirmed", "open-bar", "bad-ohlc"):
            with self.subTest(fault=fault):
                engine, clock = make_engine()
                before = engine.response()["runtime"]["lastBarTime"]
                interval = INTERVALS[engine.bar]
                clock.advance(interval)
                body = step_payload(clock, candles=[candle_at(datetime.fromisoformat(before) + timedelta(seconds=interval))])
                if fault == "stale": body["tick"]["datetime"] = (clock() - timedelta(seconds=31)).isoformat()
                if fault == "future": body["tick"]["datetime"] = (clock() + timedelta(seconds=6)).isoformat()
                if fault == "missing-bid": del body["tick"]["bidPrice"]
                if fault == "missing-ask": del body["tick"]["askPrice"]
                if fault == "crossed-book": body["tick"]["bidPrice"] = 101
                if fault == "gap": body["candles"][0]["datetime"] = (datetime.fromisoformat(before) + timedelta(seconds=2 * interval)).isoformat()
                if fault == "unconfirmed": body["candles"][0]["confirmed"] = False
                if fault == "open-bar": body["candles"][0]["datetime"] = clock().isoformat()
                if fault == "bad-ohlc": body["candles"][0]["high"] = 90
                with patch.object(engine.strategy, "on_bar", wraps=engine.strategy.on_bar) as callback:
                    with self.assertRaises(InputError): engine.step(body)
                    self.assertEqual(callback.call_count, 0)
                self.assertEqual(engine.response()["runtime"]["lastBarTime"], before)
                self.assertEqual(intents(engine), [])

    def test_duplicate_quote_still_processes_new_closed_bar_without_double_tick_callback(self):
        engine, clock = make_engine("test-strategy", parameters={"test_trigger": 50})
        new_bar_time = clock()
        clock.advance(INTERVALS[engine.bar] - 30)
        same_tick_time = clock()
        engine.step(step_payload(clock))
        self.assertEqual(engine.strategy.tick_count, 1)
        clock.advance(30)
        body = step_payload(clock, candles=[candle_at(new_bar_time)], tick_time=same_tick_time)
        with patch.object(engine.strategy, "on_bar", wraps=engine.strategy.on_bar) as bars:
            engine.step(body)
            engine.step(body)
            self.assertEqual(bars.call_count, 1)
        self.assertEqual(engine.strategy.tick_count, 1)
        self.assertEqual(engine.response()["runtime"]["lastBarTime"], new_bar_time.isoformat())

    def test_registry_start_is_idempotent_for_normalized_defaults_but_rejects_conflicts(self):
        payload, clock = live_request()
        registry = LiveRegistry(clock)
        first = registry.start(payload)
        explicit = copy.deepcopy(payload)
        explicit["parameters"] = {"fast_window": 10, "slow_window": 20}
        self.assertEqual(registry.start(explicit), first)
        for field, value in (("parameters", {"fast_window": 11, "slow_window": 20}), ("priceTick", .1), ("unitVolume", 2)):
            changed = copy.deepcopy(payload)
            changed[field] = value
            with self.subTest(field=field), self.assertRaises(InputError) as failure:
                registry.start(changed)
            self.assertEqual(failure.exception.status, 409)
        competing = copy.deepcopy(payload)
        competing["sessionId"] = str(uuid.uuid4())
        second = registry.start(competing)
        self.assertEqual(second["status"], "RUNNING")
        self.assertNotEqual(second["sessionId"], first["sessionId"])
        self.assertEqual(registry.get(payload["sessionId"]), first)

    def test_registry_accepts_more_than_fifty_same_contract_instances_without_evicting_any(self):
        payload, clock = live_request()
        registry = LiveRegistry(clock)
        ids = []
        for _ in range(60):
            request_body = copy.deepcopy(payload)
            request_body["sessionId"] = str(uuid.uuid4())
            response = registry.start(request_body)
            ids.append(response["sessionId"])
            self.assertEqual(response["status"], "RUNNING")
            self.assertEqual(response["intents"], [])
        self.assertEqual(len(registry.sessions), 60)
        self.assertEqual(len(set(ids)), 60)
        for session_id in (ids[0], ids[49], ids[50], ids[-1]):
            self.assertEqual(registry.get(session_id)["status"], "RUNNING")

    def test_same_contract_sessions_keep_projected_positions_orders_and_stop_commands_separate(self):
        payload, clock = live_request()
        registry = LiveRegistry(clock)
        first = registry.start(payload)
        another = copy.deepcopy(payload)
        another["sessionId"] = str(uuid.uuid4())
        second = registry.start(another)
        a, b = registry._engine(first["sessionId"]), registry._engine(second["sessionId"])
        place(a, volume=2)
        place(b, direction="SHORT")
        a_filled = acknowledge(a, clock, intents(a, "PLACE")[0], 2, 100, "ALLTRADED", 2)
        b_filled = acknowledge(b, clock, intents(b, "PLACE")[0], 1, 100, "ALLTRADED", -1)
        clock.advance()
        # Their exchange net would be +1; Java supplies each owned virtual book.
        registry.perform("step", {"sessionId": a.session_id, **step_payload(clock, account=snapshot(2, [a_filled]))})
        registry.perform("step", {"sessionId": b.session_id, **step_payload(clock, account=snapshot(-1, [b_filled]))})
        self.assertEqual(a.position, Decimal(2))
        self.assertEqual(b.position, Decimal(-1))
        self.assertEqual((a.status, b.status), ("RUNNING", "RUNNING"))
        place(a, price=80)
        place(b, price=120, direction="SHORT")
        a_pending = acknowledge(a, clock, intents(a, "PLACE")[0], position=2)
        b_pending = acknowledge(b, clock, intents(b, "PLACE")[0], position=-1)
        stopped = registry.perform("stop", {"sessionId": a.session_id, "snapshot": snapshot(2, [a_filled, a_pending])})
        self.assertEqual({row["clientOrderId"] for row in stopped["intents"] if row["action"] == "CANCEL"}, {a_pending["clientOrderId"]})
        self.assertEqual(b.status, "RUNNING")
        self.assertTrue(b.orders[b_pending["clientOrderId"]]["order"].is_active())
        self.assertEqual(b.position, Decimal(-1))

    def test_stop_prunes_places_and_cancels_only_owned_orders_preserving_real_position(self):
        engine, clock = make_engine()
        place(engine)
        first = intents(engine, "PLACE")[0]
        accepted = acknowledge(engine, clock, first, .4, 100, "PARTTRADED", .4)
        place(engine)
        second = intents(engine, "PLACE")[0]
        place(engine, price=120, stop=True)
        manual = {**accepted, "clientOrderId": str(uuid.uuid4()), "orderId": "manual-order", "traded": 0, "status": "NOTTRADED"}
        engine.stop({"snapshot": snapshot(.4, [accepted, manual])})
        commands = intents(engine)
        self.assertTrue(commands)
        self.assertTrue(all(item["action"] == "CANCEL" for item in commands))
        self.assertEqual({item["clientOrderId"] for item in commands}, {first["clientOrderId"], second["clientOrderId"]})
        self.assertNotIn(manual["clientOrderId"], {item["clientOrderId"] for item in commands})
        self.assertEqual(engine.response()["runtime"]["stops"][0]["status"], "CANCELLED")
        self.assertFalse(engine.strategy.trading)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], .4)
        feedback = []
        for command in commands:
            if command["clientOrderId"] == first["clientOrderId"]:
                cancelled = {**accepted, "status": "CANCELLED"}
                feedback.append({"commandId": command["commandId"], "order": cancelled})
            else:
                feedback.append({"commandId": command["commandId"], "clientOrderId": command["clientOrderId"], "absent": True, "absenceReason": "NOT_SUBMITTED"})
        engine.sync(snapshot(.4, [cancelled, manual]), feedback)
        self.assertEqual(engine.response()["status"], "STOPPED")
        self.assertEqual(intents(engine), [])
        self.assertEqual(engine.response()["runtime"]["positionUnits"], .4)

    def test_confirmed_absent_pending_order_allows_stop_to_finish_without_fill(self):
        for reason in ("NOT_SUBMITTED", "EXCHANGE_NOT_FOUND"):
            with self.subTest(reason=reason):
                engine, clock = make_engine()
                place(engine)
                engine.stop({"snapshot": snapshot()})
                command = intents(engine, "CANCEL")[0]
                engine.sync(snapshot(), [{"commandId": command["commandId"], "clientOrderId": command["clientOrderId"], "absent": True, "absenceReason": reason}])
                self.assertEqual(engine.response()["status"], "STOPPED")
                self.assertEqual(intents(engine), [])
                self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)

    def test_absence_feedback_cannot_retire_place_or_another_orders_cancel(self):
        for fault in ("place-command", "wrong-client", "unknown-reason"):
            with self.subTest(fault=fault):
                engine, clock = make_engine()
                place(engine)
                if fault != "place-command": engine.stop({"snapshot": snapshot()})
                command = intents(engine)[0]
                feedback = {"commandId": command["commandId"], "clientOrderId": command["clientOrderId"], "absent": True, "absenceReason": "NOT_SUBMITTED"}
                if fault == "wrong-client": feedback["clientOrderId"] = str(uuid.uuid4())
                if fault == "unknown-reason": feedback["absenceReason"] = "NETWORK_TIMEOUT"
                with self.assertRaises(InputError): engine.sync(snapshot(), [feedback])
                self.assertEqual(intents(engine)[0]["commandId"], command["commandId"])
                self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)

    def test_three_account_position_mismatches_stop_without_adopting_external_position(self):
        engine, clock = make_engine()
        for index in range(3):
            clock.advance()
            engine.step(step_payload(clock, account=snapshot(1)))
            self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
            self.assertEqual(intents(engine), [])
            if index < 2: self.assertEqual(engine.response()["status"], "RUNNING")
        self.assertEqual(engine.response()["status"], "ERROR")
        self.assertFalse(engine.strategy.trading)

    def test_transient_snapshot_mismatch_recovers_when_position_agrees(self):
        engine, clock = make_engine()
        for _ in range(2):
            clock.advance()
            engine.step(step_payload(clock, account=snapshot(1)))
        self.assertEqual(place(engine), [])
        clock.advance()
        engine.step(step_payload(clock))
        self.assertEqual(engine.response()["status"], "RUNNING")
        self.assertTrue(place(engine))

    def test_registry_bad_market_data_enters_error_and_blocks_further_trading(self):
        payload, clock = live_request()
        registry = LiveRegistry(clock)
        registry.start(payload)
        body = step_payload(clock, tick_time=clock() - timedelta(seconds=31))
        body["sessionId"] = payload["sessionId"]
        response = registry.perform("step", body)
        self.assertEqual(response["status"], "ERROR")
        self.assertEqual(response["intents"], [])
        self.assertEqual(response["runtime"]["positionUnits"], 0)

    def test_long_running_history_stays_bounded_without_losing_active_orders_or_fills(self):
        engine, clock = make_engine()
        pending_id = place(engine, price=50)[0].removeprefix("OKX_DEMO.")
        waiting_stop_id = place(engine, price=200, stop=True)[0]
        first_terminal_id = None
        latest_order = None

        # Real exchange acknowledgements drive every fill, alternating buy/sell
        # so historical pruning cannot be hidden by an ever-growing net holding.
        for index in range(1100):
            direction = "LONG" if index % 2 == 0 else "SHORT"
            client_id = place(engine, direction=direction, close=direction == "SHORT")[0].removeprefix("OKX_DEMO.")
            command = next(item for item in intents(engine, "PLACE") if item["clientOrderId"] == client_id)
            if first_terminal_id is None: first_terminal_id = client_id
            latest_order = acknowledge(engine, clock, command, 1, 100, "ALLTRADED", 1 if direction == "LONG" else 0)
            clock.advance()

        self.assertLessEqual(len(engine.orders), 1001)
        self.assertNotIn(first_terminal_id, engine.orders)
        self.assertIn(pending_id, engine.orders)
        self.assertEqual([item["clientOrderId"] for item in intents(engine, "PLACE")], [pending_id])
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)
        with patch.object(engine.strategy, "on_trade", wraps=engine.strategy.on_trade) as callback:
            engine.sync(snapshot(orders=[latest_order]))
            engine.sync(snapshot(orders=[latest_order]))
            self.assertEqual(callback.call_count, 0)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)

        first_cancelled_stop = None
        for _ in range(1100):
            stop_id = place(engine, price=250, stop=True)[0]
            if first_cancelled_stop is None: first_cancelled_stop = stop_id
            engine.strategy.cancel_order(stop_id)
            engine.sync(snapshot())

        self.assertLessEqual(len(engine.stops), 1001)
        self.assertLessEqual(len(engine.stop_quantities), 1001)
        self.assertNotIn(first_cancelled_stop, engine.stops)
        self.assertIn(waiting_stop_id, engine.stops)
        self.assertEqual(engine.stops[waiting_stop_id].status.name, "WAITING")
        public_stops = engine.response()["runtime"]["stops"]
        self.assertIn(waiting_stop_id, {order["stopId"] for order in public_stops if order["status"] == "WAITING"})
        self.assertLessEqual(len(public_stops), 100)
        self.assertIn(pending_id, engine.orders)
        self.assertLessEqual(len(engine.response()["runtime"]["logs"]), 80)
        self.assertEqual(engine.response()["runtime"]["positionUnits"], 0)


if __name__ == "__main__":
    unittest.main()
