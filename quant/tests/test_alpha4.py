import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from alpha4_options import payoff,settled
from alpha4_combo import bs
from alpha4_engine import fingerprint
from alpha4_forward import digest,parse,store,verify
from alpha4_crossed import side_cost


class ResearchTests(unittest.TestCase):
    def test_inverse_currency(self):
        self.assertAlmostEqual(payoff(100,"C",125),.2)
        self.assertAlmostEqual(payoff(100,"P",80),.25)
        self.assertEqual(payoff(100,"C",75),0)

    def test_opposite_trades_pay_spread_and_fees(self):
        pair=sum(settled([(100,"C",sign,.1)],125) for sign in [1,-1])
        self.assertAlmostEqual(pair,-.01-.0006-.0003)

    def test_price_delta_parity(self):
        c,dc=bs(120,100,"C",.6,.1)
        p,dp=bs(120,100,"P",.6,.1)
        self.assertAlmostEqual(c-p,20)
        self.assertAlmostEqual(dc-dp,1)

    def test_take_liquidity(self):
        book=dict(bids=[[.01,.2]],asks=[[.015,.2]])
        self.assertAlmostEqual(side_cost(book,.1)[0],-.0015)
        self.assertAlmostEqual(side_cost(book,-.1)[0],.001)
        with self.assertRaises(ValueError):
            side_cost(book,.3)

    def test_clock_and_cross(self):
        msg=dict(time=100000,retCode=0,result=dict(b=[["99"]],a=[["100"]]))
        self.assertEqual(parse("BTC_book",json.dumps(msg),101),100)
        with self.assertRaises(ValueError):
            parse("BTC_book",json.dumps(msg),201)
        msg["result"]["b"]=[["101"]]
        with self.assertRaises(ValueError):
            parse("BTC_book",json.dumps(msg),101)

    def test_no_replace_and_detect_edits(self):
        with TemporaryDirectory() as td:
            path=Path(td)/"a.json"
            store(path,b"one")
            with self.assertRaises(FileExistsError):
                store(path,b"two")
            rec=Path(td)/"record.json"
            rec.write_text(json.dumps(dict(sources=dict(a=digest(b"one")))))
            verify(rec)
            path.write_text("edited")
            with self.assertRaises(ValueError):
                verify(rec)

    def test_parameter_and_input_dedupe(self):
        with TemporaryDirectory() as td:
            p=Path(td)/"a"
            p.write_text("x")
            key=fingerprint([p],dict(cost=14))
            self.assertEqual(key,fingerprint([p],dict(cost=14)))
            self.assertNotEqual(key,fingerprint([p],dict(cost=7)))
            p.write_text("y")
            self.assertNotEqual(key,fingerprint([p],dict(cost=14)))
