"""Integration, tamper and idempotency tests for V12.7 archival publication."""
import ast
import json
import shutil
import tempfile
import unittest
from pathlib import Path

import round7_12 as runner
import round7_model12 as model

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / 'output' / 'v12-local'


def copy_upstream(target):
    target.mkdir(parents=True)
    report = json.loads((SOURCE / 'round-six.json').read_text(encoding='utf8'))
    shutil.copy2(SOURCE / 'round-six.json', target / 'round-six.json')
    rel = report['manifest']
    src_manifest = SOURCE / rel
    dst_manifest = target / rel
    dst_manifest.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(src_manifest, dst_manifest)
    return report


class PublicationTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.folder = Path(self.tmp.name) / 'v12-local'
        self.upstream = copy_upstream(self.folder)

    def test_publish_contract_permissions_hash_and_idempotency(self):
        first = runner.publish(self.folder)
        r = first['report']
        self.assertEqual(r['schemaVersion'], 'V12.7-round7-1')
        self.assertEqual(r['version'], 'V12.7')
        self.assertEqual(r['round'], 7)
        self.assertEqual(r['mode'], 'offline')
        self.assertFalse(r['promotion'])
        self.assertFalse(r['productionAcceptance'])
        self.assertFalse(r['realTradingAuthorized'])
        self.assertFalse(r['connectionAttemptedByRunner'])
        self.assertEqual(r['serverVerification']['status'], 'UNKNOWN')
        self.assertTrue(all(v is False for v in r['permissions'].values()))
        self.assertIn('migrationExecution', r['permissions'])
        self.assertIn('archiveMutation', r['permissions'])
        self.assertEqual(r['summary']['migrationActionsExecuted'], 0)
        self.assertEqual(r['summary']['archiveMutations'], 0)
        self.assertEqual(r['summary']['serverCommands'], 0)
        self.assertEqual(r['summary']['networkCalls'], 0)
        self.assertEqual(r['summary']['fixtureScenarios'], r['summary']['fixtureScenariosPassed'])
        self.assertEqual(r['q71Migration']['status'], 'fixture_verified_server_current_unknown_not_executed')
        self.assertEqual(r['q71Migration']['productionDecision'], 'HOLD_MANUAL_REVIEW')
        self.assertEqual(len(r['q71Migration']['dispositions']), 8)
        self.assertEqual(len(r['q71Migration']['archiveManifest']['accountHistoryRequiredFields']), 17)
        paths = [x['relativePath'] for x in r['data']['expectedArchiveEntries']]
        self.assertEqual(len(paths), len(set(paths)))
        self.assertTrue(all(x['relativePath'] == "accounts/" + x['entryId'] + ".json"
                            for x in r['data']['expectedArchiveEntries'][:7]))
        self.assertEqual(r['data']['expectedArchiveEntries'][7]['kind'], "plan")
        self.assertTrue(r['q71Migration']['archiveManifest']['fixtureRootSigned'])
        essential = {'sevenAccountsDistinctPaths', 'accountHistoryMissingBlocks',
                     'duplicateArchivePathBlocks', 'forgedArchiveRootBlocks',
                     'forgedCompletionSignatureBlocks', 'missingPhaseContextBlocks'}
        self.assertTrue(essential.issubset({x['key'] for x in r['scenarios']}))
        serialized = json.dumps(r, ensure_ascii=False)
        self.assertNotIn(runner.FIXTURE_TRUSTED_SIGNERS["local-fixture-auditor"], serialized)
        self.assertNotIn(runner.FIXTURE_TRUSTED_ROOT_SIGNERS["local-fixture-archive-root"], serialized)
        self.assertEqual(r['data']['upstream']['round6']['id'], self.upstream['id'])
        self.assertEqual(len(r['data']['phaseOrder']), 8)
        self.assertEqual(len(r['data']['gates']), 4)
        self.assertGreaterEqual(r['summary']['expectedArchiveEntryCount'], 10)
        self.assertEqual(len(r['evidenceRegistry']), 3)
        self.assertTrue(all(not x['supportsServerAcceptance'] for x in r['evidenceRegistry']))
        self.assertEqual(len(first['id']), 64)
        archived = Path(first['archivePath']).parent / 'report.json'
        self.assertEqual(archived.read_bytes(), Path(first['reportPath']).read_bytes())
        self.assertEqual(runner._file_hash(archived), first['reportSha256'])
        manifest = json.loads(Path(first['archivePath']).read_text(encoding='utf8'))
        self.assertEqual(manifest['hashes']['report.json'], first['reportSha256'])
        self.assertEqual(manifest['identity'], runner.experiment_identity(
            runner._upstream(self.folder)))
        second = runner.publish(self.folder)
        self.assertEqual(second['id'], first['id'])
        self.assertEqual(second['reportSha256'], first['reportSha256'])
        self.assertEqual(second['manifestSha256'], first['manifestSha256'])
        self.assertEqual(len(list((self.folder / 'round7' / 'runs').iterdir())), 1)

    def test_archived_report_tamper_rejected_and_root_pointer_repaired(self):
        first = runner.publish(self.folder)
        archived = Path(first['archivePath']).parent / 'report.json'
        original = archived.read_bytes()
        archived.write_bytes(original + b' ')
        with self.assertRaisesRegex(ValueError, 'archived report hash mismatch'):
            runner.publish(self.folder)
        archived.write_bytes(original)
        root = Path(first['reportPath'])
        root.write_bytes(root.read_bytes() + b' ')
        repaired = runner.publish(self.folder)
        self.assertEqual(root.read_bytes(), archived.read_bytes())
        self.assertEqual(repaired['reportSha256'], first['reportSha256'])

    def test_upstream_report_tamper_is_rejected(self):
        path = self.folder / 'round-six.json'
        data = json.loads(path.read_text(encoding='utf8'))
        data['summary']['productionAcceptance'] = True
        path.write_text(json.dumps(data), encoding='utf8')
        with self.assertRaisesRegex(ValueError, 'upstream report hash mismatch'):
            runner.publish(self.folder)

    def test_no_network_process_or_archive_mutation_imports(self):
        blocked = {'socket','requests','urllib','subprocess','paramiko','docker','os'}
        for name in ('round7_model12.py', 'round7_12.py'):
            tree = ast.parse((ROOT / 'quant' / name).read_text(encoding='utf8'))
            imports = set()
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    imports.update(alias.name.split('.')[0] for alias in node.names)
                elif isinstance(node, ast.ImportFrom) and node.module:
                    imports.add(node.module.split('.')[0])
            self.assertTrue(imports.isdisjoint(blocked), (name, imports & blocked))

    def test_report_cannot_claim_current_server_or_executed_migration(self):
        report = runner.study(runner._upstream(self.folder))
        self.assertFalse(report['productionAcceptance'])
        self.assertFalse(report['realTradingAuthorized'])
        self.assertEqual(report['serverVerification']['status'], 'UNKNOWN')
        self.assertIsNone(report['serverVerification']['current'])
        self.assertTrue(all(x['status'] == 'UNKNOWN' for x in report['blockers']))
        self.assertEqual(report['q71Migration']['productionDecision'], 'HOLD_MANUAL_REVIEW')
        self.assertTrue(all(x['productionStatus'] == 'NOT_EXECUTED'
                            for x in report['q71Migration']['orderedPhases']))
        self.assertFalse(report['q71Migration']['stopOldWriters']['externalExecution'])
        self.assertIsNone(report['q71Migration']['archiveManifest']['currentArchiveVerified'])
        self.assertIsNone(report['q71Migration']['unifiedShadow']['currentActiveWriterCount'])
        self.assertIsNone(report['q71Migration']['receiptAndGuards']['currentCompletionReceipt'])


if __name__ == '__main__':
    unittest.main()
