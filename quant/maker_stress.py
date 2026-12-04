"""Offline Maker fill sensitivity on the two possible OHLC extreme orders."""

import argparse
from decimal import Decimal, ROUND_CEILING, ROUND_FLOOR
import json
from pathlib import Path

from robustness import ContractDatasetEngine, run_robustness
from vnpy.trader.constant import Direction, Offset, Status
from vnpy.trader.object import TradeData
from vnpy_ctastrategy.base import StopOrderStatus


class HighFirstMaker(ContractDatasetEngine):
    high_first = True
    _stop_child = None

    def new_bar(self, bar):
        self.bar = bar
        self.datetime = bar.datetime
        extremes = (bar.high_price, bar.low_price) if self.high_first else (bar.low_price, bar.high_price)
        previous = bar.open_price
        if bar.volume > 0:
            for point in (bar.open_price, *extremes, bar.close_price):
                self._reference = point
                self._observe_point(previous, point)
                previous = point
        self._reference = bar.close_price
        self.strategy.on_bar(bar)
        self.update_daily_close(bar.close_price)

    def _observe_point(self, previous, point):
        self._match_limits(point)
        self._trigger_stop(previous, point)

    def send_limit_order(self, direction, offset, price, volume):
        tick = Decimal(str(self.pricetick))
        reference = Decimal(str(self._reference))
        signal = Decimal(str(price))
        if direction == Direction.LONG:
            passive = (min(signal, reference - tick) / tick).to_integral_value(rounding=ROUND_FLOOR)
        else:
            passive = (max(signal, reference + tick) / tick).to_integral_value(rounding=ROUND_CEILING)
        if passive <= 0:
            raise ValueError("Maker stress price is below the smallest positive tick")
        return super().send_limit_order(direction, offset, float(passive * tick), volume)

    def _match_limits(self, point):
        tick = Decimal(str(self.pricetick))
        for key, order in list(self.active_limit_orders.items()):
            if key not in self.active_limit_orders:
                continue
            if order.status == Status.SUBMITTING:
                order.status = Status.NOTTRADED
                self.strategy.on_order(order)
            if key not in self.active_limit_orders:
                continue
            buy = order.direction == Direction.LONG
            distance = Decimal(str(order.price)) - Decimal(str(point))
            if (distance if buy else -distance) < tick:
                continue
            remaining = round(order.volume - order.traded, 12)
            volume = remaining
            if order.offset == Offset.CLOSE:
                position = self._filled_contract_position()
                available = -position if buy else position
                if available <= 0:
                    self.cancel_limit_order(self.strategy, key)
                    continue
                volume = min(volume, float(available / self.unit))
            amount = self._limit_fill_volume(volume)
            if amount:
                self._record_fill(order, amount, order.price, terminal=amount >= volume)

    def _limit_fill_volume(self, volume):
        return volume

    def _record_fill(self, order, volume, price, *, terminal=True):
        order.traded += volume
        order.status = (Status.ALLTRADED if abs(order.traded - order.volume) < 1e-10 else
                        Status.CANCELLED if terminal else Status.PARTTRADED)
        if terminal:
            self.active_limit_orders.pop(order.vt_orderid, None)
        self.trade_count += 1
        trade = TradeData(symbol=order.symbol, exchange=order.exchange, orderid=order.orderid,
                          tradeid=str(self.trade_count), direction=order.direction, offset=order.offset,
                          price=price, volume=volume, datetime=self.datetime, gateway_name=self.gateway_name)
        self.trades[trade.vt_tradeid] = trade
        self.strategy.on_order(order)
        self.strategy.pos += volume if order.direction == Direction.LONG else -volume
        if abs(self.strategy.pos) < 1e-10:
            self.strategy.pos = 0
        self.strategy.on_trade(trade)
        return trade

    def _trigger_stop(self, previous, point):
        if self._stop_child in self.active_limit_orders:
            return
        for handle, stop in list(self.active_stop_orders.items()):
            buy = stop.direction == Direction.LONG
            if (point < stop.price if buy else point > stop.price):
                continue
            volume = stop.volume
            if stop.offset == Offset.CLOSE:
                position = self._filled_contract_position()
                available = -position if buy else position
                if available <= 0:
                    self.cancel_stop_order(self.strategy, handle)
                    continue
                volume = min(volume, float(available / self.unit))
            # A gap triggers at the first available price. A continuous leg
            # triggers at the stop unless its starting price was already through it.
            self._reference = max(previous, stop.price) if buy else min(previous, stop.price)
            child = self.send_limit_order(stop.direction, stop.offset, self._reference, volume)
            self._stop_child = child
            self.active_stop_orders.pop(handle)
            stop.vt_orderids.append(child)
            stop.status = StopOrderStatus.TRIGGERED
            self.strategy.on_stop_order(stop)
            break


class LowFirstMaker(HighFirstMaker):
    high_first = False


def compare_matching(payload):
    return {
        "makerModelVersion": 1,
        "makerAssumptions": [
            "信号使用已收盘 K 线。挂单价格用最近已知路径点加减一个价格步长近似盘口。",
            "有成交量的路径上穿过挂单至少一个价格步长才按委托价撮合。停止单只提交限价子单，最早在后续路径点成交。",
            "两种假设路径分别为开高低收和开低高收，每根 K 线沿相同顺序重放。真实排队、盘口和撮合延迟请通过模拟盘或逐笔行情验证。",
        ],
        "standard": run_robustness(payload),
        "makerHighFirst": run_robustness(payload, engine_type=HighFirstMaker),
        "makerLowFirst": run_robustness(payload, engine_type=LowFirstMaker),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path, help="robustness payload with instrument and confirmed candles")
    args = parser.parse_args()
    report = compare_matching(json.loads(args.input.read_bytes()))
    print(json.dumps(report, ensure_ascii=True, allow_nan=False, indent=2))


if __name__ == "__main__":
    main()
