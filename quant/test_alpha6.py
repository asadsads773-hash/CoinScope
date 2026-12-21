import unittest,tempfile
from unittest.mock import patch
from alpha6 import *
import alpha6_shadow as sh
from alpha6_guard import book

class Checks(unittest.TestCase):
    def test_funding_goes_to_incoming_position(self):
        p=pd.DataFrame({"X":[100.,100.,100.]},index=T[:3])
        f=p*0+1
        w=pd.DataFrame({"X":[1.,-1.]},index=T[:2])
        h=simulate(p,f,w,0)
        np.testing.assert_allclose(h.ret,[-.01,.01])
        self.assertAlmostEqual(stats(h)["total"],-.0001)

    def test_drift_and_exit(self):
        p=pd.DataFrame({"X":[100.,150.,80.]},index=T[:3])
        w=pd.DataFrame({"X":[.5]},index=T[:1])
        self.assertAlmostEqual(stats(simulate(p,p*0,w,.01))["total"],-.109)

    def test_future_invariance(self):
        p,f,r,s=data()
        w,a=signals(p,r,s)
        cut="2025-06-02 04:00"
        for x in [p,r,s]:x.loc[cut:]*=4
        v,b=signals(p,r,s)
        for k,h in {**w,**a}.items():
            pd.testing.assert_frame_equal(h.loc[:cut],{**v,**b}[k].loc[:cut])

    def test_stale(self):
        with self.assertRaises(ValueError):
            book("BTC",lambda _:dict(received=1e9,httpDate="Sun, 13 Dec 2026 13:30:00 GMT"))

    def test_snapshot_recovery(self):
        snap=json.loads(sorted((ROOT/"shadow").glob("[0-9]*.json"))[0].read_bytes())
        with tempfile.TemporaryDirectory() as d,patch.object(sh,"OUT",Path(d)),patch.object(sh.time,"time",return_value=snap["received"]):
            with patch.object(sh,"get",side_effect=OSError):
                self.assertRaises(OSError,sh.cycle,"test")
            self.assertFalse(list(Path(d).glob("*.json")))
            raw={r["source"][len(sh.BASE):]:r for k in ["rates","books"] for r in snap[k].values()}
            def get(url):
                return next(v for k,v in raw.items() if k.split("&")[0]==url.split("&")[0])
            with patch.object(sh,"get",get):
                sh.cycle("test")
                sh.cycle("test")
            self.assertEqual(len(list(Path(d).glob("*.json"))),1)

    def test_depth(self):
        raw=dict(asks=[[101,1]],bids=[[99,1]])
        self.assertRaises(ValueError,sh.trade,2,raw)
        self.assertLess(sh.trade(-1,raw)["px"],99)
        self.assertGreater(sh.trade(1,raw)["px"],101)

    def test_weekly_simulation_and_settlement(self):
        # Explicit offline fixture. No observation or simulated trade enters the research ledger.
        start=int(pd.Timestamp("2025-11-03 04:00",tz="UTC").timestamp())
        now=[start+3]
        def fixture(url):
            s=url.split("symbol=")[1].split("USDT")[0]
            cut=int(now[0]//28800)*28800
            if url.startswith("depth"):
                value=dict(T=now[0]*1000,bids=[[99.99,100]],asks=[[100.01,100]])
            else:
                value=[dict(fundingTime=i*1000,markPrice="100",fundingRate=str((COINS.index(s)-5)*.00001))
                       for i in range(cut-28*86400,cut+1,28800)]
            return dict(data=value)
        with tempfile.TemporaryDirectory() as d,patch.object(sh,"OUT",Path(d)),patch.object(sh,"get",fixture),patch.object(sh.time,"time",side_effect=lambda:now[0]):
            sh.cycle("fixture")
            now[0]+=14400
            sh.cycle("fixture")
            a,b=[json.loads(p.read_bytes()) for p in sorted(Path(d).glob("*.json"))]
            self.assertEqual(len(a["orders"]),6)
            for sign in [1,-1]:
                self.assertAlmostEqual(sum(max(0,sign*v) for v in a["indicative"].values()),.25)
                self.assertEqual(sum(sign*v>0 for v in a["qty"].values()),3)
            self.assertEqual(a["funding"],0)
            self.assertLess(a["nav"],10000)
            self.assertFalse(b["orders"])
            self.assertGreater(b["funding"],0)
            self.assertAlmostEqual(b["nav"]-a["nav"],b["funding"])

if __name__=="__main__":unittest.main()


