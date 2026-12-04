"""USDT ledger for a flat-start linear swap, with signed charges and fill audit."""

import argparse
from decimal import Decimal
import json
from pathlib import Path


ZERO = Decimal(0)


def decimal(value):
    try:
        parsed = Decimal(str(value))
    except ArithmeticError as exc:
        raise ValueError("invalid ledger decimal") from exc
    if not parsed.is_finite():
        raise ValueError("nonfinite ledger decimal")
    return parsed


class TradeLedger:
    def __init__(self, contract_value):
        self.contract_value = decimal(contract_value)
        if self.contract_value <= 0:
            raise ValueError("contract value must be positive")
        self.position = self.average_price = self.realized = self.fees = self.funding = ZERO
        self.closed_trades = 0
        self.entries = []

    def fill(self, identity, timestamp, side, contracts, price, fee, reference, reason):
        contracts, price, fee = map(decimal, (contracts, price, fee))
        reference = decimal(reference) if reference is not None else None
        if side not in {"buy", "sell"} or min(contracts, price) <= 0 or reference is not None and reference <= 0:
            raise ValueError("invalid fill")
        sign = 1 if side == "buy" else -1
        change = sign * contracts
        before = self.position
        after = before + change
        realized = ZERO
        if before and before * change < 0:
            realized = min(abs(before), contracts) * self.contract_value * (price - self.average_price)
            if before < 0:
                realized = -realized
            if not after or before * after < 0:
                self.closed_trades += 1
                self.average_price = price if after else ZERO
        else:
            self.average_price = (abs(before) * self.average_price + contracts * price) / abs(after)
        self.position = after
        self.realized += realized
        self.fees += fee
        deviation = None if reference is None else sign * (price - reference) * contracts * self.contract_value
        self.entries.append({"type": "fill", "id": identity, "timestamp": timestamp, "side": side,
                             "contracts": contracts, "price": price, "referencePrice": reference,
                             "executionCostUsdt": deviation, "realizedPnlUsdt": realized,
                             "feePnlUsdt": fee, "positionAfter": after, "reason": reason})

    def settle_funding(self, identity, timestamp, cashflow):
        cashflow = decimal(cashflow)
        self.funding += cashflow
        self.entries.append({"type": "funding", "id": identity, "timestamp": timestamp,
                             "fundingPnlUsdt": cashflow, "positionAtSettlement": self.position})

    def unrealized(self, mark):
        return (decimal(mark) - self.average_price) * self.position * self.contract_value

    def report(self, mark, *, funding_complete):
        unrealized = ZERO if not self.position else self.unrealized(mark) if mark is not None else None
        known_net = self.realized + self.fees + self.funding
        return {"positionContracts": self.position, "averagePrice": self.average_price if self.position else None,
                "closedTrades": self.closed_trades, "grossRealizedPnlUsdt": self.realized,
                "feePnlUsdt": self.fees, "fundingPnlRecordedUsdt": self.funding, "fundingComplete": funding_complete,
                "netRealizedPnlUsdt": known_net if funding_complete else None, "unrealizedPnlUsdt": unrealized,
                "executionReferencesMissing": sum(row.get("type") == "fill" and row["referencePrice"] is None
                                                  for row in self.entries), "entries": self.entries}


def exchange_ledger(document):
    """Import complete BTC swap fill and funding bill exports for an explicitly flat window."""
    symbol = "BTC-USDT-SWAP"
    if document["instId"] != symbol or decimal(document["openingContracts"]) != 0 or document["fillsComplete"] is not True:
        raise ValueError("import requires all BTC swap fills from a reconciled flat start")
    if type(document["fundingComplete"]) is not bool:
        raise ValueError("funding completeness flag required")
    start, end = int(document["fromMillis"]), int(document["toMillis"])
    if not 0 < start < end:
        raise ValueError("invalid ledger window")
    ledger = TradeLedger(document["contractValue"])
    events = {}
    references = document.get("signalPriceByClientOrder", {})
    for kind, rows, id_key, time_key in (("fill", document["fills"], "tradeId", "fillTime"),
                                         ("funding", document["fundingBills"], "billId", "ts")):
        for row in rows:
            identity, timestamp = str(row[id_key]), int(row[time_key])
            if not identity.isascii() or not identity.isdecimal() or not start <= timestamp < end or row["instId"] != symbol:
                raise ValueError("event is outside the selected ledger scope")
            key = (kind, identity)
            if key in events and events[key][1] != row:
                raise ValueError("conflicting duplicate exchange event")
            events[key] = (timestamp, row)
    ordered = sorted(events, key=lambda key: (events[key][0], key[0] == "fill", int(key[1])))
    for kind, identity in ordered:
        timestamp, row = events[kind, identity]
        if kind == "fill":
            if row["feeCcy"] != "USDT" or row.get("posSide", "net") != "net":
                raise ValueError("USDT fee and net position mode required")
            ledger.fill(identity, timestamp, row["side"], row["fillSz"], row["fillPx"], row["fee"],
                        references.get(row.get("clOrdId")), "exchange_fill")
        else:
            if row["ccy"] != "USDT" or (str(row["type"]) != "8" and str(row.get("subType")) not in {"173", "174"}):
                raise ValueError("USDT funding bill required")
            ledger.settle_funding(identity, timestamp, row["pnl"])
    if ledger.position != decimal(document["endingContracts"]):
        raise ValueError("fills do not reconcile to the supplied ending contracts")
    mark = document.get("markPrice")
    if mark is not None and decimal(mark) <= 0:
        raise ValueError("invalid mark")
    return {"source": "OKX_IMPORTED", "instId": symbol, "fromMillis": start, "toMillis": end,
            **ledger.report(mark, funding_complete=document["fundingComplete"])}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    args = parser.parse_args()
    print(json.dumps(exchange_ledger(json.loads(args.input.read_bytes())), indent=2, default=str))


if __name__ == "__main__":
    main()
