import hashlib
import json
import sqlite3
import unittest

from reconcile12 import reconcile


class Reconciliation(unittest.TestCase):
    def setUp(self):
        self.db = sqlite3.connect(':memory:')
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE ticks(at INTEGER PRIMARY KEY, nav REAL, payload TEXT, prev TEXT, digest TEXT);
            CREATE TABLE decisions(end INTEGER PRIMARY KEY, data TEXT);
            CREATE TABLE evidence(end INTEGER, sym TEXT, study TEXT, raw TEXT, received INTEGER, PRIMARY KEY(end,sym));
            CREATE TABLE events(seq INTEGER PRIMARY KEY, data TEXT);
        """)
        self.prev = ''
        raw = '{"meta":{},"raw":{}}'
        study = dict(end=0, side=-1, hash=hashlib.sha256(raw.encode()).hexdigest(),
                     unit=.1, minimum=1, lot=.1)
        self.db.execute("INSERT INTO evidence VALUES(0,'BTC',?,?,10)", (json.dumps(study), raw))
        self.rows = {'BTC': dict(study, reason='已影子开仓')}
        self.db.execute('INSERT INTO decisions VALUES(0,?)', (json.dumps(self.rows, ensure_ascii=False),))
        self.order = dict(type='OPEN', sym='BTC', at=100, price=100, qty=.5, side=-1,
                          contracts=5., cash=-.07, stop=104., risk=2.2)
        self.fund = dict(type='FUND', sym='BTC', at=200, rate=.001, cash=.05)
        self.exit = dict(type='EXIT', sym='BTC', at=300, price=105., qty=.5, side=-1,
                         cash=-2.5735)
        self.history = {'BTC': [dict(fundingTime='200', realizedRate='0.001')]}

    def tick(self, t, nav, events, *, partial=False, legacy=False, ask=101):
        quotes = {} if ask is None else {'BTC': dict(bid=100, ask=ask, ts=t-5, bids=100, asks=100)}
        payload = dict(at=t, quotes=quotes, entries=events, history=self.history if t>100 else {})
        if not legacy:
            payload.update(decision=self.rows if t == 100 else None, partial=['QQQ'] if partial else [])
        raw = json.dumps(payload)
        digest = hashlib.sha256((self.prev+raw).encode()).hexdigest()
        self.db.execute('INSERT INTO ticks VALUES(?,?,?,?,?)', (t, nav, raw, self.prev, digest))
        self.db.executemany('INSERT INTO events(data) VALUES(?)', [(json.dumps(e),) for e in events])
        self.prev = digest

    def test_short_funding_exit_reserve_and_read_only(self):
        self.tick(100, 199.3593, [self.order], legacy=True)
        self.tick(250, None, [self.fund], partial=True, ask=None)
        self.tick(300, None, [self.exit], partial=True, ask=105)
        self.tick(400, 197.4065, [])
        self.db.commit()
        self.db.execute('PRAGMA query_only=ON')
        self.assertEqual(reconcile(self.db), dict(ticks=4, events=3, decisions=1, partials=2))
        self.assertFalse(self.db.in_transaction)

    def test_decision_and_evidence_tamper(self):
        self.tick(100, 199.3593, [self.order])
        self.assertEqual(reconcile(self.db)['decisions'], 1)
        self.assertTrue(self.db.in_transaction)
        for sql in ("UPDATE evidence SET raw='{}'", "UPDATE evidence SET study='{}'",
                    "UPDATE decisions SET data=replace(data,'已影子开仓','篡改')",
                    "INSERT INTO decisions VALUES(10,'{}')", 'DELETE FROM decisions',
                    'DELETE FROM events', "UPDATE ticks SET prev='bad'",
                    'UPDATE ticks SET nav=199.43'):
            with self.subTest(sql=sql):
                self.db.execute('SAVEPOINT before')
                self.db.execute(sql)
                with self.assertRaises(ValueError):
                    reconcile(self.db)
                self.db.execute('ROLLBACK TO before')
                self.db.execute('RELEASE before')

    def test_rehashed_funding_tamper(self):
        self.tick(100, 199.3593, [self.order])
        self.tick(250, 199.4593, [dict(self.fund, rate=.002, cash=.10)])
        with self.assertRaises(ValueError):
            reconcile(self.db)

    def test_missing_funding(self):
        self.tick(100, 199.3593, [self.order])
        self.tick(250, 199.3593, [])
        with self.assertRaises(ValueError):
            reconcile(self.db)

    def test_rehashed_quote_tamper(self):
        self.tick(100, 199.3593, [self.order])
        self.tick(300, 197.4065, [self.fund, self.exit], ask=106)
        with self.assertRaises(ValueError):
            reconcile(self.db)

    def test_partial_open(self):
        self.tick(100, None, [self.order], partial=True)
        with self.assertRaises(ValueError):
            reconcile(self.db)

    def test_contract_size(self):
        self.tick(100, 199.3593, [dict(self.order, contracts=6.)])
        with self.assertRaises(ValueError):
            reconcile(self.db)

    def test_unused_evidence_is_allowed(self):
        self.db.execute('DELETE FROM decisions')
        self.tick(50, None, [], partial=True, ask=None)
        self.assertEqual(reconcile(self.db)['decisions'], 0)
