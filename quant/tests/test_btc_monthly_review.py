from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from btc_monthly_review import CHINA, ReviewWorker, calendar_month, publish, run_month


class BtcMonthlyReviewTests(unittest.TestCase):
    @patch.dict("os.environ", {}, clear=True)
    @patch("btc_monthly_review.generate_notes")
    def test_settings_survive_restart_and_rotation_refreshes_cached_notes(self, generate_notes):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            month = calendar_month(datetime.now(CHINA))
            report = {"month": month, "fourHour": []}
            publish(directory / f"{month}.json", report)
            worker = ReviewWorker(directory, directory, None)
            generate_notes.side_effect = ["first notes", "new notes"]

            self.assertEqual(worker.save({"enabled": True, "model": "test-model", "apiKey": "first-key"}),
                             {"enabled": True, "model": "test-model", "hasKey": True})
            run_month(directory, directory, None)
            self.assertEqual(worker.report()["ai"]["text"], "first notes")
            run_month(directory, directory, None)
            generate_notes.assert_called_once_with(report, "first-key", "test-model")

            restarted = ReviewWorker(directory, directory, None)
            self.assertEqual(restarted.settings(), worker.settings())
            restarted.save({"enabled": True, "model": "test-model", "apiKey": "second-key"})
            self.assertEqual(restarted.report()["ai"]["phase"], "WAITING")
            run_month(directory, directory, None)
            generate_notes.assert_called_with(report, "second-key", "test-model")
            self.assertEqual(restarted.report()["ai"]["text"], "new notes")
            restarted.save({"enabled": False, "model": "test-model"})
            self.assertEqual(restarted.report()["ai"], {"phase": "DISABLED"})
            self.assertTrue(restarted.settings()["hasKey"])

    @patch.dict("os.environ", {"OPENAI_API_KEY": "deployment-key", "OPENAI_MODEL": "deployment-model"}, clear=True)
    def test_blank_key_preserves_existing_credentials_and_invalid_settings_are_rejected(self):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            self.assertEqual(worker.settings(), {"enabled": True, "model": "deployment-model", "hasKey": True})
            with self.assertRaises(ValueError):
                worker.save({"enabled": True, "model": "bad-model\nvalue", "apiKey": "test"})
            with self.assertRaises(ValueError):
                worker.save({"enabled": True, "model": "test-model", "apiKey": "bad\r\nkey"})
            self.assertEqual(worker.save({"enabled": True, "model": "another-model"}),
                             {"enabled": True, "model": "another-model", "hasKey": True})
            self.assertNotIn("deployment-key", (directory / "ai-settings.json").read_text())

    def test_manual_run_is_queued_once_and_report_matches_queue_state(self):
        with TemporaryDirectory() as temporary:
            directory = Path(temporary)
            worker = ReviewWorker(directory, directory, None)
            self.assertTrue(worker.refresh())
            self.assertFalse(worker.refresh())
            self.assertEqual(worker.report()["state"]["phase"], "RUNNING")
