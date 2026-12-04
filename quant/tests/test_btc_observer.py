from datetime import datetime, timedelta, timezone
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from btc_observer import BAR_SECONDS, healthy, next_delay, refresh


class ObserverTest(unittest.TestCase):
    def test_schedules_at_next_close_with_grace(self):
        self.assertEqual(next_delay(0), 180)
        self.assertEqual(next_delay(179), 1)
        self.assertEqual(next_delay(180), BAR_SECONDS)
        self.assertEqual(next_delay(BAR_SECONDS + 1), 179)

    @patch("builtins.print")
    @patch("btc_observer.replay")
    @patch("btc_observer.capture")
    def test_keeps_previous_checkpoint_on_failure_and_uses_it_on_retry(self, capture, replay, _print):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            report = {"status": "ACCUMULATING_EVIDENCE", "eligibleBars": 1, "asOf": "2026-11-27T00:00:00+00:00"}
            capture.return_value = {"candles": [1]}
            replay.return_value = report
            self.assertEqual(refresh(directory, {}, None)[0], 0)
            checkpoint = directory / "observation.json"
            successful_data = checkpoint.read_bytes()
            capture.side_effect = ConnectionError("private gateway details")
            self.assertEqual(refresh(directory, {}, None), (1, 300))
            self.assertEqual(checkpoint.read_bytes(), successful_data)
            status = directory / "collector-status.json"
            self.assertEqual(json.loads(status.read_bytes())["errorType"], "ConnectionError")
            self.assertNotIn("private gateway details", status.read_text())

            capture.side_effect = None
            capture.return_value = {"candles": [1, 2]}
            replay.return_value = dict(report, status="INCOMPLETE_FUNDING", eligibleBars=2, fundingMissingTimes=["gap"])
            self.assertEqual(refresh(directory, {}, None, 1), (0, 300))
            capture.assert_called_with({}, None, {"candles": [1]})
            self.assertEqual(json.loads(checkpoint.read_bytes())["report"]["eligibleBars"], 2)
            self.assertEqual(json.loads(status.read_bytes())["missingFundingEvents"], 1)

    def test_health_reports_stale_or_missing_snapshot(self):
        now = datetime(2026, 11, 27, tzinfo=timezone.utc)
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            self.assertFalse(healthy(directory, now))
            checkpoint = directory / "observation.json"
            checkpoint.write_text(json.dumps({"report": {"asOf": now.isoformat()}}))
            self.assertTrue(healthy(directory, now + timedelta(hours=4)))
            self.assertFalse(healthy(directory, now + timedelta(hours=5)))
