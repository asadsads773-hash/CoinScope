"""Independent, read-only replay of the V12 USDT shadow journal."""
import hashlib
import json
import math
import sqlite3


WINDOW = 14_400_000
FEE = 14 / 10_000


def _require(ok, message):
    if not ok:
        raise ValueError(message)


def _positive(value):
    return type(value) in (float, int) and math.isfinite(value) and value > 0


def _same(value, expected, message):
    _require(type(value) in (float, int) and abs(value - expected) < 1e-8, message)


def _digest(text):
    return hashlib.sha256(text.encode('utf-8')).hexdigest()


def _decision(db, end, at, payload):
    saved = db.execute('SELECT data FROM decisions WHERE end=?', (end,)).fetchone()
    _require(saved is not None, 'missing decision')
    rows = json.loads(saved[0])
    # The original journal links studies but predates reason hashing.
    if 'decision' in payload:
        _require(payload['decision'] == rows, 'decision hash mismatch')
    seen = set()
    for sym, study, raw, received in db.execute(
            'SELECT sym,study,raw,received FROM evidence WHERE end=?', (end,)):
        data = json.loads(study)
        _require(end <= received <= at and data['hash'] == _digest(raw), 'decision source')
        _require(data.get('end', end) == end and sym in rows, 'decision epoch')
        actual = rows[sym].copy()
        _require(bool(actual.pop('reason')), 'missing reason')
        _require(actual == data, 'study changed')
        seen.add(sym)
    _require(seen and seen == rows.keys(), 'decision coverage')
    return rows


def _price(book, side, t):
    _require(0 <= t - book['ts'] <= 30_000, 'quote age')
    _require(_positive(book['bid']) and _positive(book['ask'])
             and book['bid'] <= book['ask'], 'invalid spread')
    return book['ask' if side == 1 else 'bid']


def _settlements(history, positions, paid, t):
    due = {}
    for sym, p in positions.items():
        for item in history.get(sym, []):
            ts = int(item['fundingTime'])
            if p['at'] < ts <= t:
                key = sym, ts
                rate = float(item['realizedRate'])
                _require(math.isfinite(rate) and key not in due, 'invalid funding history')
                if key in paid:
                    _same(rate, paid[key], 'historical rate changed')
                else:
                    due[key] = rate
    return due


def _replay(db):
    entries = iter(db.execute('SELECT data FROM events ORDER BY seq'))
    positions, paid = {}, {}
    previous, last_end = '', None
    cash = 200.0
    ticks = events = decisions = partials = 0
    for t, nav, raw, parent, digest in db.execute(
            'SELECT at,nav,payload,prev,digest FROM ticks ORDER BY at'):
        _require(parent == previous and _digest(previous + raw) == digest, 'broken tick chain')
        previous = digest
        payload = json.loads(raw)
        _require(payload['at'] == t, 'tick timestamp')
        partial = payload.get('partial', [])
        _require(isinstance(partial, list) and all(isinstance(s, str) and s for s in partial)
                 and bool(partial) == (nav is None), 'partial status')
        ticks += 1
        partials += int(bool(partial))
        end = t // WINDOW * WINDOW
        decision = None
        if not partial and last_end != end:
            decision = _decision(db, end, t, payload)
            last_end = end
            decisions += 1
        else:
            _require(payload.get('decision') is None, 'unexpected decision')

        books = payload['quotes']
        due = _settlements(payload['history'], positions, paid, t)
        for event in payload['entries']:
            row = next(entries, None)
            _require(row is not None and json.loads(row[0]) == event, 'event mismatch')
            events += 1
            kind, sym = event['type'], event['sym']
            if kind == 'FUND':
                key = sym, event['at']
                _require(key in due, 'unknown or duplicate funding')
                rate = paid[key] = due.pop(key)
                _same(event['rate'], rate, 'settled rate')
                p = positions[sym]
                delta = -p['side'] * p['price'] * p['qty'] * rate
            else:
                side, qty = event['side'], event['qty']
                _require(kind in ('OPEN', 'EXIT') and event['at'] == t and
                         type(side) is int and side in (-1, 1) and _positive(qty), 'invalid fill')
                if kind == 'OPEN':
                    _require(decision is not None and t - end <= 900_000 and
                             sym not in positions and decision[sym]['side'] == side, 'unapproved open')
                    d, contracts = decision[sym], event['contracts']
                    _require(all(_positive(d[k]) for k in ('lot', 'unit', 'minimum'))
                             and _positive(contracts) and contracts >= d['minimum'], 'minimum size')
                    lots = contracts / d['lot']
                    _same(lots, round(lots), 'lot size')
                    _same(qty, contracts * d['unit'], 'contract conversion')
                    price = _price(books[sym], side, t)
                    positions[sym] = event
                    delta = -price * qty * FEE
                else:
                    p = positions.pop(sym)
                    _require(side == p['side'] and qty == p['qty'] and t > p['at'], 'close mismatch')
                    price = _price(books[sym], -side, t)
                    delta = qty * (side * (price - p['price']) - price * FEE)
                _require(event['price'] == price, 'wrong quote side')
            _same(event['cash'], delta, 'cash flow')
            cash += delta
        _require(not due, 'unbooked funding')
        if not partial:
            equity = cash
            for sym, p in positions.items():
                mark = _price(books[sym], -p['side'], t)
                equity += p['qty'] * (p['side'] * (mark - p['price']) - mark * FEE)
            _same(nav, equity, 'equity excluding exit reserve or incorrect')

    _require(next(entries, None) is None, 'orphan event')
    _require(db.execute('SELECT count(*) FROM decisions').fetchone()[0] == decisions, 'orphan decision')
    return dict(ticks=ticks, events=events, decisions=decisions, partials=partials)


def reconcile(db):
    """Use one consistent read snapshot, leaving any caller transaction intact."""
    own = not db.in_transaction
    try:
        if own:
            db.execute('BEGIN')
        return _replay(db)
    except (sqlite3.Error, KeyError, TypeError, IndexError, AttributeError,
            ArithmeticError, ValueError) as exc:
        raise ValueError('inconsistent V12 journal') from exc
    finally:
        if own and db.in_transaction:
            db.rollback()
