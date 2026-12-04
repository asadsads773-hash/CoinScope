"""Research-only entry filter for the pinned vn.py double-MA strategy."""
from vnpy_ctastrategy.strategies.double_ma_strategy import DoubleMaStrategy


class BreakoutFilteredDoubleMa(DoubleMaStrategy):
    breakout_window = 20

    def buy(self, price, volume, *args, **kwargs):
        previous = self.am.close[-self.breakout_window - 1:-1]
        if self.am.close[-1] > max(previous):
            return super().buy(price, volume, *args, **kwargs)
        return []

    def short(self, price, volume, *args, **kwargs):
        previous = self.am.close[-self.breakout_window - 1:-1]
        if self.am.close[-1] < min(previous):
            return super().short(price, volume, *args, **kwargs)
        return []
