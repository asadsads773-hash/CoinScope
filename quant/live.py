"""Official CTA callbacks backed by acknowledged OKX DEMO orders.

Java owns authenticated HTTP, durable command links, scheduling and shutdown.
Account snapshots are projected by Java onto each session's owned orders and
virtual position, preserving any unexplained aggregate position difference.
This adapter never matches orders, fabricates fills or holds exchange secrets.
"""
from collections import OrderedDict, deque
from datetime import datetime, timedelta, timezone
from decimal import Decimal, ROUND_HALF_UP, ROUND_DOWN
import math
from threading import RLock
import uuid

from vnpy.trader.constant import Direction, Exchange, Interval, Offset, OrderType, Status
from vnpy.trader.object import BarData, OrderData, TickData, TradeData
from vnpy_ctastrategy.base import EngineType, StopOrder, StopOrderStatus
from vnpy_ctastrategy.strategies.boll_channel_strategy import BollChannelStrategy
from vnpy_ctastrategy.strategies.test_strategy import TestStrategy
from runner import InputError, INTERVALS, number, validate
from instruments import valid_swap
from btc_drift_strategy import TEMPLATE as BTC_DRIFT

SYMBOLS = valid_swap
STATUS = {"NOTTRADED": Status.NOTTRADED, "PARTTRADED": Status.PARTTRADED,
          "ALLTRADED": Status.ALLTRADED, "CANCELLED": Status.CANCELLED, "REJECTED": Status.REJECTED}


def timestamp(value):
    try:
        result = datetime.fromisoformat(value.replace("Z", "+00:00"))
        if result.tzinfo is None:
            raise ValueError()
        return result.astimezone(timezone.utc)
    except (ValueError, AttributeError, TypeError):
        raise InputError("实时行情时间无效。", 422) from None


def decimal(value, label, low=0, high=1000000000):
    if isinstance(value, bool) or not isinstance(value, (str, int, float, Decimal)):
        raise InputError(f"{label}必须为有效数值。")
    try:
        result = Decimal(str(value))
        if not result.is_finite() or result < Decimal(str(low)) or result > Decimal(str(high)):
            raise ValueError()
        return result
    except (ValueError, ArithmeticError):
        raise InputError(f"{label}超出有效范围。") from None


def identifier(value):
    try:
        canonical = str(uuid.UUID(value))
        if canonical != value.lower():
            raise ValueError()
        return canonical
    except (ValueError, AttributeError, TypeError):
        raise InputError("策略运行标识必须为 UUID。") from None


def finite(value):
    if isinstance(value, (str, bool)) or value is None:
        return value
    if isinstance(value, (int, float, Decimal)):
        return float(value) if math.isfinite(float(value)) else None
    return str(value)[:200]


class LiveEngine:
    def __init__(self, payload, clock):
        self.now = clock
        self.session_id = identifier(payload.get("sessionId"))
        self.template_id = payload.get("templateId")
        self.spec, self.warmup, settings = validate(payload, SYMBOLS)
        self.symbol, self.bar = payload["instId"], payload["bar"]
        self.parameters = settings["parameters"]
        self.unit = decimal(payload.get("unitVolume"), "每策略单位张数", .00000001, 100)
        self.lot = decimal(payload.get("lotSize", .01), "合约数量步长", .00000001, 100)
        self.minimum = decimal(payload.get("minSize", self.lot), "最小委托张数", .00000001, 100)
        self.price_tick = decimal(payload["priceTick"], "价格步长", .00000001, 10000)
        if self.unit % self.lot:
            raise InputError("每策略单位张数必须符合合约数量步长。")
        self.last_bar = self.warmup[-1].datetime
        boundary = int(self.now().timestamp()) // INTERVALS[self.bar] * INTERVALS[self.bar]
        if self.last_bar != datetime.fromtimestamp(boundary - INTERVALS[self.bar], timezone.utc):
            raise InputError("策略初始化需要最新已收盘历史行情。", 422)
        self.logs = deque(maxlen=80)
        self.commands = OrderedDict()
        self.orders = {}
        self.stops = OrderedDict()
        self.stop_quantities = {}
        self.stop_children = {}
        self.position = Decimal(0)
        self.last_tick = None
        self.closing = False
        self.suspended = False
        self.mismatches = 0
        self.status = "STARTING"
        self.message = "正在预热官方策略指标。"
        self.strategy = self.spec["class"](self, self.session_id, f"{self.symbol}.LOCAL", self.parameters)
        if self.spec["class"] is BollChannelStrategy:
            self.strategy.on_bar = self.strategy.on_15min_bar
        snapshot = self._snapshot(payload.get("snapshot"))
        if self._account_position(snapshot) != 0:
            raise InputError("该合约已有持仓，请先处理持仓再启动新策略。", 409)
        if any(order.get("instId") == self.symbol and order.get("status") in ("NOTTRADED", "PARTTRADED")
               for order in snapshot.get("orders", [])):
            raise InputError("该合约已有挂单，请先处理挂单再启动策略。", 409)
        self.strategy.on_init()
        self.strategy.inited = True
        self.strategy.trading = True
        self.status = "RUNNING"
        self.message = "策略已启动，等待新增已收盘 K 线。"
        self.strategy.on_start()
        self.write_log("历史数据仅用于预热；委托由 OKX 官方模拟盘执行。")

    def _snapshot(self, value):
        if not isinstance(value, dict) or not isinstance(value.get("positions"), list) or not isinstance(value.get("orders"), list):
            raise InputError("模拟盘账户快照无效。", 422)
        return value

    def _account_position(self, snapshot):
        return sum((decimal(row.get("volume"), "交易所持仓", -1000000000)
                    for row in snapshot["positions"] if row.get("instId") == self.symbol), Decimal(0))

    def write_log(self, message, strategy=None):
        if self.spec["class"] is TestStrategy and message == "执行市价单测试":
            message = "执行限价开仓测试（按盘口挂单）"
        self.logs.append(f"{self.now().isoformat()}  {str(message)[:1000]}")

    def get_engine_type(self):
        return EngineType.LIVE

    def get_pricetick(self, strategy):
        return float(self.price_tick)

    def get_size(self, strategy):
        return float(self.unit)

    def load_bar(self, vt_symbol, days, interval, callback, use_database):
        return list(self.warmup)

    def load_tick(self, vt_symbol, days, callback):
        return []

    def put_strategy_event(self, strategy):
        pass

    def sync_strategy_data(self, strategy):
        pass

    def send_notification(self, message, strategy=None):
        self.write_log(message)

    send_email = send_notification

    def send_order(self, strategy, direction, offset, price, volume, stop, lock, net):
        if self.closing or self.suspended or self.status != "RUNNING":
            return []
        custom = self.spec.get("origin") == "coinscope"
        quantity = decimal(volume, "策略委托单位", 0 if custom else .00000001, 1000000) * self.unit
        if custom:
            # A complete close uses exact acknowledged contracts, avoiding a
            # float conversion such as (1/3)*3 shaving off one contract lot.
            if offset == Offset.CLOSE and math.isclose(float(volume), abs(strategy.pos), rel_tol=1e-12, abs_tol=1e-12):
                quantity = abs(self.position)
            quantity = (quantity / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot
            if quantity < self.minimum:
                self.write_log("波动率缩放后的委托低于最小合约数量，已跳过。")
                return []
        if quantity < self.minimum or quantity > 100 or quantity % self.lot:
            raise InputError("策略委托张数不符合合约最小数量/步长或超过 100 张单笔上限。")
        rounded = (decimal(price, "策略委托价格", .00000001) / self.price_tick).quantize(Decimal(1), rounding=ROUND_HALF_UP) * self.price_tick
        if rounded <= 0:
            raise InputError("策略委托价格低于最小价格步长。")
        if offset == Offset.CLOSE:
            if direction == Direction.SHORT and self.position <= 0 or direction == Direction.LONG and self.position >= 0:
                self.write_log("平仓信号没有对应的策略持仓，已跳过。")
                return []
            quantity = min(quantity, abs(self.position))
            if quantity < self.minimum or quantity % self.lot:
                raise InputError("剩余策略持仓不满足合约委托数量规则。")
        if stop:
            if sum(item.status == StopOrderStatus.WAITING for item in self.stops.values()) >= 100:
                raise InputError("策略停止单数量超过上限。")
            stop_id = f"STOP.{uuid.uuid4()}"
            order = StopOrder(f"{self.symbol}.LOCAL", direction, offset, float(rounded),
                              float(quantity / self.unit), stop_id, self.session_id, self.now(), lock, net)
            self.stops[stop_id] = order
            self.stop_quantities[stop_id] = quantity
            strategy.on_stop_order(order)
            return [stop_id]
        return [self._place_limit(direction, offset, rounded, quantity)]

    def round_strategy_volume(self, volume):
        """Project templates floor risk quantities; original strategy rules stay unchanged."""
        quantity = decimal(volume, "策略持仓单位", 0, 1000000) * self.unit
        quantity = (quantity / self.lot).to_integral_value(rounding=ROUND_DOWN) * self.lot
        return float(quantity / self.unit) if quantity >= self.minimum else 0.0

    def _place_limit(self, direction, offset, price, quantity):
        if len(self.commands) >= 100 or sum(row["order"].is_active() for row in self.orders.values()) >= 100:
            raise InputError("策略待处理委托数量超过上限。")
        client_id = str(uuid.uuid4())
        order = OrderData(symbol=self.symbol, exchange=Exchange.LOCAL, orderid=client_id,
                          gateway_name="OKX_DEMO", direction=direction, offset=offset,
                          type=OrderType.LIMIT,
                          price=float(price), volume=float(quantity / self.unit), datetime=self.now())
        self.orders[client_id] = {"order": order, "filled": Decimal(0), "cost": Decimal(0), "cancel": False,
                                  "quantity": quantity, "exchangeId": None}
        command_id = str(uuid.uuid4())
        self.commands[command_id] = {"commandId": command_id, "action": "PLACE", "clientOrderId": client_id,
                                     "instId": self.symbol, "direction": direction.name, "offset": offset.name,
                                     "type": "LIMIT", "volume": float(quantity), "price": float(price)}
        return order.vt_orderid

    def route_drift_orders(self, order_ids, deadline=None):
        """Mark only this template's orders for immediate execution by Java."""
        clients = {order_id.removeprefix("OKX_DEMO.") for order_id in order_ids}
        for command in self.commands.values():
            if command["action"] != "PLACE" or command["clientOrderId"] not in clients:
                continue
            command["executionPolicy"] = "FOK_ENTRY" if deadline else "IOC_EXIT"
            if deadline:
                command["entryDeadline"] = deadline.isoformat()

    def cancel_order(self, strategy, vt_orderid):
        if vt_orderid in self.stops:
            order = self.stops[vt_orderid]
            if order.status == StopOrderStatus.WAITING and vt_orderid not in self.stop_children.values():
                order.status = StopOrderStatus.CANCELLED
                strategy.on_stop_order(order)
            return
        client_id = vt_orderid.removeprefix("OKX_DEMO.")
        row = self.orders.get(client_id)
        if not row or row["cancel"] or not row["order"].is_active():
            return
        row["cancel"] = True
        command_id = str(uuid.uuid4())
        self.commands[command_id] = {"commandId": command_id, "action": "CANCEL", "clientOrderId": client_id, "instId": self.symbol}

    def cancel_all(self, strategy):
        for stop_id in list(self.stops):
            self.cancel_order(strategy, stop_id)
        for row in list(self.orders.values()):
            self.cancel_order(strategy, row["order"].vt_orderid)

    def sync(self, snapshot, feedback=()):
        snapshot = self._snapshot(snapshot)
        actual = {row.get("clientOrderId"): row for row in snapshot["orders"] if isinstance(row, dict)}
        for result in feedback:
            command_id = result.get("commandId")
            command = self.commands.get(command_id)
            if command is None:
                continue
            if result.get("absent") is True:
                if command["action"] != "CANCEL" or result.get("clientOrderId") != command["clientOrderId"] or result.get("absenceReason") not in ("NOT_SUBMITTED", "EXCHANGE_NOT_FOUND"):
                    raise InputError("撤单缺失确认与策略命令不一致。", 422)
                client_id = command["clientOrderId"]
                row = self.orders[client_id]
                self.commands.pop(command_id)
                for key, pending in list(self.commands.items()):
                    if pending["action"] == "PLACE" and pending["clientOrderId"] == client_id:
                        self.commands.pop(key)
                row["cancel"] = False
                # Java has checked durable ownership or the exchange's explicit
                # order-not-found code. Retire only the local command, no fills.
                if row["order"].is_active():
                    row["order"].status = Status.CANCELLED
                    self.strategy.on_order(row["order"])
                stop_id = self.stop_children.pop(client_id, None)
                if stop_id:
                    stop_order = self.stops[stop_id]
                    stop_order.status = StopOrderStatus.CANCELLED
                    self.strategy.on_stop_order(stop_order)
                actual.pop(client_id, None)
                continue
            if result.get("error"):
                self.commands.pop(command_id)
                row = self.orders[command["clientOrderId"]]
                row["order"].status = Status.REJECTED if command["action"] == "PLACE" else row["order"].status
                row["cancel"] = False
                stop_id = self.stop_children.pop(command["clientOrderId"], None)
                if stop_id:
                    stop_order = self.stops[stop_id]
                    stop_order.status = StopOrderStatus.CANCELLED
                    self.strategy.on_stop_order(stop_order)
                self.strategy.on_order(row["order"])
                self.fail(f"模拟盘委托处理失败：{str(result['error'])[:500]}")
                continue
            response = result.get("order")
            if not isinstance(response, dict) or response.get("clientOrderId") != command["clientOrderId"]:
                raise InputError("委托回执与策略命令不一致。", 422)
            if command["action"] == "CANCEL" and response.get("status") in ("NOTTRADED", "PARTTRADED"):
                actual[command["clientOrderId"]] = response
                continue  # Cancellation is asynchronous: retry the same command until terminal.
            skipped = result.get("skippedReason")
            if isinstance(skipped, str) and command["action"] == "PLACE" and response.get("status") == "REJECTED":
                self.write_log(skipped)
            actual[command["clientOrderId"]] = response
            self.commands.pop(command_id)
        for client_id, row in list(self.orders.items()):
            response = actual.get(client_id)
            if response is None:
                continue
            if response.get("instId") != self.symbol or response.get("status") not in STATUS:
                raise InputError("交易所委托回执的品种或状态无效。", 422)
            order = row["order"]
            if response.get("direction") != order.direction.name:
                raise InputError("交易所委托方向与策略命令不一致。", 422)
            status = STATUS[response["status"]]
            if not order.is_active() and status in (Status.NOTTRADED, Status.PARTTRADED):
                continue  # Ignore stale active snapshots before changing cumulative fills.
            filled = decimal(response.get("traded"), "实际累计成交张数", 0, 100)
            if filled < row["filled"]:
                continue  # An older REST snapshot must not reverse a processed fill.
            if filled > row["quantity"]:
                raise InputError("累计成交张数超过原委托数量。", 422)
            delta = filled - row["filled"]
            cost = row["cost"]
            trade = None
            if delta:
                average = decimal(response.get("averageFillPrice"), "实际成交均价", .00000001)
                cost = average * filled
                fill_price = (cost - row["cost"]) / delta
                if fill_price <= 0:
                    raise InputError("实际增量成交价格无效。", 422)
                self.position += delta if order.direction == Direction.LONG else -delta
                self.strategy.pos = float(self.position / self.unit)
                trade = TradeData(symbol=self.symbol, exchange=Exchange.LOCAL, gateway_name="OKX_DEMO",
                                  orderid=client_id, tradeid=f"{client_id}:{filled}", direction=order.direction,
                                  offset=order.offset, price=float(fill_price), volume=float(delta / self.unit),
                                  datetime=timestamp(response.get("updatedAt")))
            changed = status != order.status or delta != 0
            order.status, order.traded = status, float(filled / self.unit)
            row["filled"], row["cost"], row["exchangeId"] = filled, cost, response.get("orderId")
            if client_id in self.stop_children:
                stop_order = self.stops[self.stop_children[client_id]]
                stop_order.status = StopOrderStatus.CANCELLED if status == Status.REJECTED else StopOrderStatus.TRIGGERED
                stop_order.vt_orderids = [order.vt_orderid]
                self.stop_children.pop(client_id)
                self.strategy.on_stop_order(stop_order)
            if changed:
                self.strategy.on_order(order)
            if trade:
                self.write_log(f"模拟盘实际成交：{order.direction.name} {delta} 张，成交价 {trade.price}。")
                self.strategy.on_trade(trade)
        if self.closing and not self.commands and not any(row["order"].is_active() for row in self.orders.values()):
            self.status = "ERROR" if self.status == "ERROR" else "STOPPED"
            if self.status == "STOPPED":
                self.message = "策略已停止，本策略挂单已撤销，已成交持仓保留。"
        self._prune_history()

    def _prune_history(self):
        # Durable history belongs to Java/MySQL. Keep recent terminal records,
        # while protecting every unacknowledged command and triggered child.
        pending = {command["clientOrderId"] for command in self.commands.values()} | set(self.stop_children)
        terminal_orders = [key for key, row in self.orders.items() if not row["order"].is_active() and key not in pending]
        for key in terminal_orders[:-1000]:
            self.orders.pop(key)
        protected_stops = set(self.stop_children.values())
        terminal_stops = [key for key, order in self.stops.items() if order.status != StopOrderStatus.WAITING and key not in protected_stops]
        for key in terminal_stops[:-1000]:
            self.stops.pop(key)
            self.stop_quantities.pop(key)

    def step(self, payload):
        snapshot = self._snapshot(payload.get("snapshot"))
        raw_tick = payload.get("tick")
        if not isinstance(raw_tick, dict):
            raise InputError("实时模拟盘报价无效。", 422)
        time = timestamp(raw_tick.get("datetime"))
        if time < self.now() - timedelta(seconds=30) or time > self.now() + timedelta(seconds=5):
            raise InputError("模拟盘报价已过期，未发送新委托。", 422)
        price = number(raw_tick.get("price"), "最新价格", .00000001, 1000000000)
        bid = number(raw_tick.get("bidPrice"), "买一价", .00000001, 1000000000)
        ask = number(raw_tick.get("askPrice"), "卖一价", .00000001, 1000000000)
        if bid > ask:
            raise InputError("模拟盘买卖报价顺序无效。", 422)
        candles = payload.get("candles", [])
        if not isinstance(candles, list) or len(candles) > 300:
            raise InputError("新增 K 线数量无效。", 422)
        new_bars = []
        previous = self.last_bar
        for candle in candles:
            if not isinstance(candle, dict) or candle.get("confirmed") is not True:
                raise InputError("策略只接收已收盘 K 线。", 422)
            bar_time = timestamp(candle.get("datetime"))
            if bar_time <= self.last_bar:
                continue
            if bar_time != previous + timedelta(seconds=INTERVALS[self.bar]) or bar_time + timedelta(seconds=INTERVALS[self.bar]) > self.now():
                raise InputError("实时 K 线有缺口或尚未收盘，未执行交易信号。", 422)
            prices = {key: number(candle.get(key), "K 线价格", .00000001, 1000000000) for key in ("open", "high", "low", "close")}
            if prices["high"] < max(prices["open"], prices["close"]) or prices["low"] > min(prices["open"], prices["close"]):
                raise InputError("实时 K 线价格关系无效。", 422)
            new_bars.append(BarData(symbol=self.symbol, exchange=Exchange.LOCAL, gateway_name="OKX_DEMO",
                                   datetime=bar_time, interval=Interval.MINUTE if self.bar == "15m" else Interval.HOUR,
                                   open_price=prices["open"], high_price=prices["high"], low_price=prices["low"], close_price=prices["close"],
                                   volume=number(candle.get("volume"), "成交量", 0, 1e18)))
            previous = bar_time
        self.sync(snapshot)
        if self.closing:
            return
        # Orders and positions are separate REST snapshots. Allow two polls to
        # settle before treating a difference as an external position change.
        if abs(self._account_position(snapshot) - self.position) >= self.lot:
            self.mismatches += 1
            self.suspended = True
            self.message = "账户持仓与策略成交正在核对，暂不发送新委托。"
            if self.mismatches >= 3:
                self.fail("检测到该合约持仓在策略之外变化，策略已停止，请检查模拟账户。")
            return
        self.mismatches = 0
        self.suspended = False
        fresh = self.last_tick is None or time > self.last_tick
        if fresh:
            self.last_tick = time
        tick = TickData(symbol=self.symbol, exchange=Exchange.LOCAL, gateway_name="OKX_DEMO", datetime=time,
                        last_price=price, bid_price_1=bid, ask_price_1=ask,
                        limit_up=price * 1.1 if self.spec["class"] is TestStrategy else 0,
                        limit_down=price * .9 if self.spec["class"] is TestStrategy else 0)
        if fresh and hasattr(self.strategy, "last_tick"):
            self.strategy.last_tick = tick
        for stop_id, order in list(self.stops.items()):
            if not fresh or order.status != StopOrderStatus.WAITING or stop_id in self.stop_children.values() or time <= order.datetime:
                continue
            crossed = price >= order.price if order.direction == Direction.LONG else price <= order.price
            if crossed:
                quantity = self.stop_quantities[stop_id]
                if order.offset == Offset.CLOSE:
                    if order.direction == Direction.SHORT and self.position <= 0 or order.direction == Direction.LONG and self.position >= 0:
                        self.cancel_order(self.strategy, stop_id)
                        continue
                    quantity = min(quantity, abs(self.position))
                    if quantity < self.minimum or quantity % self.lot:
                        raise InputError("停止单平仓数量不符合合约规格。")
                vt_id = self._place_limit(order.direction, order.offset, Decimal(str(price)), quantity)
                self.stop_children[vt_id.removeprefix("OKX_DEMO.")] = stop_id
                self.write_log(f"停止单触发，已请求模拟盘限价委托：{stop_id}。")
                break  # Ack one fill before evaluating another stop / OCO side.
        for bar in new_bars:
            self.strategy.on_bar(bar)
            self.last_bar = bar.datetime
        if fresh and (self.spec["class"] is TestStrategy or self.template_id == BTC_DRIFT):
            self.strategy.on_tick(tick)
        self.message = "策略正在监听实时模拟行情。"

    def stop(self, payload):
        if payload.get("snapshot") is not None:
            self.sync(payload["snapshot"])
        if not self.closing:
            self.closing = True
            for key, command in list(self.commands.items()):
                if command["action"] == "PLACE":
                    self.commands.pop(key)
            self.cancel_all(self.strategy)
            self.strategy.trading = False
            self.strategy.on_stop()
            self.status = "STOPPING"
            self.message = "正在撤销本策略挂单，已成交持仓保留。"
        self.sync(payload.get("snapshot", {"positions": [], "orders": []}))

    def fail(self, message):
        self.status = "ERROR"
        self.closing = True
        self.message = message
        self.write_log(message)
        for key, command in list(self.commands.items()):
            if command["action"] == "PLACE":
                self.commands.pop(key)
        self.cancel_all(self.strategy)
        self.strategy.trading = False

    def response(self):
        variables = {key: finite(getattr(self.strategy, key, None)) for key in self.strategy.variables}
        waiting = [(key, order) for key, order in self.stops.items() if order.status == StopOrderStatus.WAITING]
        terminal = [(key, order) for key, order in self.stops.items() if order.status != StopOrderStatus.WAITING]
        remaining = max(0, 100 - len(waiting))
        visible_stops = waiting + (terminal[-remaining:] if remaining else [])
        return {"sessionId": self.session_id, "status": self.status, "message": self.message,
                "intents": list(self.commands.values()),
                "runtime": {"positionUnits": float(self.strategy.pos), "variables": variables, "logs": list(self.logs),
                            "lastBarTime": self.last_bar.isoformat(), "lastTickTime": self.last_tick.isoformat() if self.last_tick else None,
                            "stops": [{"stopId": key, "direction": order.direction.name, "offset": order.offset.name,
                                       "price": order.price, "volume": float(self.stop_quantities[key]), "status": order.status.name,
                                       "createdAt": order.datetime.isoformat()}
                                      for key, order in visible_stops]}}


class LiveRegistry:
    def __init__(self, clock=lambda: datetime.now(timezone.utc)):
        self.now = clock
        self.sessions = OrderedDict()
        self.lock = RLock()

    def start(self, payload):
        with self.lock:
            if not isinstance(payload, dict):
                raise InputError("策略启动请求必须为 JSON 对象。")
            session_id = identifier(payload.get("sessionId"))
            if session_id in self.sessions:
                old = self.sessions[session_id]
                _, _, settings = validate(payload, SYMBOLS)
                if any(payload.get(key) != value for key, value in (("templateId", old.template_id), ("instId", old.symbol), ("bar", old.bar))) or decimal(payload.get("unitVolume"), "每策略单位张数") != old.unit or settings["parameters"] != old.parameters or decimal(payload.get("priceTick"), "价格步长") != old.price_tick:
                    raise InputError("同一运行标识不能用于另一组策略配置。", 409)
                return old.response()
            engine = LiveEngine(payload, self.now)
            self.sessions[session_id] = engine
            return engine.response()

    def get(self, session_id):
        with self.lock:
            return self._engine(session_id).response()

    def _engine(self, session_id):
        engine = self.sessions.get(identifier(session_id))
        if engine is None:
            raise InputError("策略运行上下文已失效，请停止后重新启动。", 404)
        return engine

    def perform(self, action, payload):
        with self.lock:
            if not isinstance(payload, dict):
                raise InputError("策略运行请求必须为 JSON 对象。")
            engine = self._engine(payload.get("sessionId"))
            try:
                if action == "step":
                    engine.step(payload)
                elif action == "ack":
                    feedback = payload.get("feedback", [])
                    if not isinstance(feedback, list) or len(feedback) > 100 or any(not isinstance(item, dict) for item in feedback):
                        raise InputError("委托回执列表无效。")
                    engine.sync(payload.get("snapshot"), feedback)
                elif action == "stop":
                    engine.stop(payload)
                else:
                    raise InputError("策略运行操作不存在。", 404)
            except Exception as error:
                engine.fail(str(error) if isinstance(error, InputError) else "官方策略回调异常，策略已停止。")
                if not isinstance(error, InputError):
                    raise
            return engine.response()
