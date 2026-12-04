"""Exercise the two venue sides, the deadline, and acknowledgement-driven risk."""
from datetime import timedelta
import unittest
from unittest.mock import patch

from test_live import acknowledge, candle_at, intents, make_engine, snapshot, step_payload

class DriftTests(unittest.TestCase):
    def test_two_sides_exit_only_their_filled_position(self):
        for side in (1,-1):
            with self.subTest(side=side):
                engine,clock=make_engine("btc-drift-15m",unitVolume=.05)
                self.assertEqual(intents(engine),[])
                close_time=clock()+timedelta(minutes=15)
                candle=candle_at(clock(),100.0)
                clock.advance(905)
                with patch.object(engine.strategy.signal,"push",return_value=(side,1.0)):
                    engine.step(step_payload(clock,candles=[candle]))
                request,=intents(engine)
                self.assertEqual(request["executionPolicy"],"FOK_ENTRY")
                self.assertEqual(request["entryDeadline"],(close_time+timedelta(seconds=60)).isoformat())
                self.assertEqual(request["direction"],"LONG" if side==1 else "SHORT")
                self.assertEqual(request["volume"],.05)
                acknowledge(engine,clock,request,traded=.05,average=100+side*.01,status="ALLTRADED",position=.05*side)
                self.assertAlmostEqual(engine.strategy.take_profit,100+side*13.81)
                clock.advance(5)
                exit_px=97 if side==1 else 103
                engine.step(step_payload(clock,price=exit_px,account=snapshot(.05*side)))
                exit_intent,=intents(engine)
                self.assertEqual(exit_intent["executionPolicy"],"IOC_EXIT")
                self.assertEqual(exit_intent["offset"],"CLOSE")
                self.assertEqual(exit_intent["volume"],.05)
                self.assertEqual(exit_intent["direction"],"SHORT" if side==1 else "LONG")

    def test_a_delayed_bar_does_not_submit_an_entry(self):
        engine,clock=make_engine("btc-drift-15m")
        candle=candle_at(clock(),100)
        clock.advance(970)
        with patch.object(engine.strategy.signal,"push",return_value=(1,1.0)):
            engine.step(step_payload(clock,candles=[candle]))
        self.assertEqual(intents(engine),[])
