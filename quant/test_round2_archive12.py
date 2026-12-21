"""Unit tests for offline V12 risk evidence. Synthetic series here are fixtures only."""
import ast
import hashlib
import math
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import round2_archive12 as archive


class ArchiveTests(unittest.TestCase):
    def test_missing_caches_are_not_flat_returns(self):
        with tempfile.TemporaryDirectory() as directory:
            result = archive.archive(directory)
            self.assertFalse(list(Path(directory).iterdir()))
        self.assertEqual(3, len(result['missing']))
        self.assertEqual([], result['pair'])
        for row in result['items']:
            self.assertIn('X', row['sample'])
            self.assertNotIn('0.00', row['finding'])

    def test_evidence_mutation_rejected_before_read(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            folder = root/'output'/'alpha07'
            folder.mkdir(parents=True)
            evidence = folder/'results.csv'
            evidence.write_bytes(b'first')
            expected = hashlib.sha256(b'first').hexdigest()
            (folder/'manifest.sha256').write_text(
                expected+'  output/alpha07/results.csv\n', encoding='utf-8')
            src = archive._Sources(root)
            self.assertEqual(b'first', src.read('alpha07/results.csv'))
            evidence.write_bytes(b'changed')
            with self.assertRaises(ValueError):
                src.read('alpha07/results.csv')

    def test_pair_has_no_access_to_execution_price_or_later_data(self):
        btc = [100+math.sin(i) for i in range(169)]
        eth = [v**1.4 for v in btc]
        expected = archive._pair_signal([btc,eth],169)
        self.assertIsNotNone(expected)
        self.assertAlmostEqual(1.4,expected[1])
        self.assertEqual(expected, archive._pair_signal([btc+[5,0],eth+[9999,0]],169))
        with self.assertRaises(ValueError):
            archive._pair_signal([btc,eth],168)
        self.assertIsNone(archive._pair_signal([btc,btc],169))
        self.assertIsNone(archive._pair_signal([[1]*169,eth],169))

    def test_pair_funding_and_both_roundtrips_reconcile(self):
        size = (archive.END-archive.START)//archive.FOUR_HOURS
        prices = [100.]*size
        # Fixed prices, long ETH receives no funding and short BTC receives 0.01/unit.
        histories = [(prices,[.01]*size),(prices,[0.]*size)]
        with patch.object(archive,'_history',side_effect=histories), \
                patch.object(archive,'_pair_signal',return_value=(.4,1.)):
            _, results = archive._pair(None)
        self.assertEqual(8,len(results))
        review = [r for r in results if r['start']==2025]
        for row in review:
            self.assertEqual(51,row['weeks'])
            self.assertEqual(0,row['price'])
            weekly = .2*42*.01/100 - .4*2*row['bp']/10000
            expected = 200*((1+weekly)**51-1)
            self.assertAlmostEqual(expected,row['net'])
            self.assertAlmostEqual(expected-10,row['economic']['5'])
            self.assertAlmostEqual(row['net'],row['funding']-row['cost'])

    def test_legacy_grid_rejects_six_legs_from_flat(self):
        # Check the illustrative grid without importing shadow code or an exchange client.
        source = Path(__file__).with_name('alpha6_shadow.py').read_text(encoding='utf-8')
        node, = (n for n in ast.parse(source).body if isinstance(n,ast.Assign)
                 and getattr(n.targets[0],'id',None)=='MINIMUM')
        self.assertEqual(archive.MINIMUM,tuple(ast.literal_eval(node.value.args[0].args[1])))
        self.assertEqual(5,sum(m <= 200/12 for m in archive.MINIMUM))

    @unittest.skipUnless((archive.ROOT/'output/alpha07/manifest.sha256').exists()
                         and (archive.ROOT/'output/alpha06/manifest.sha256').exists()
                         and (archive.ROOT/'output/alpha08/manifest.sha256').exists()
                         and (archive.ROOT/'output/alpha03/evidence.lock').exists()
                         and (archive.ROOT/'output/alpha04/evidence.lock').exists(),
                         'historical evidence caches unavailable')
    def test_actual_locked_archive(self):
        result = archive.archive()
        self.assertEqual([],result['missing'])
        self.assertIn('19.04%',result['items'][0]['finding'])
        self.assertTrue(all('2026' not in key for key in result['sources']))
        self.assertEqual(8,len(result['pair']))
        for row in result['pair']:
            self.assertLessEqual(row['end'],2025)
            self.assertEqual(0,row['gridPass'])
            self.assertAlmostEqual(row['price']+row['funding']-row['cost'],row['net'])
            self.assertLess(row['economic']['5'],0)


if __name__=='__main__':
    unittest.main()
