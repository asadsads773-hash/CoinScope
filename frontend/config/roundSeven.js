// Shared strict validator for Round 7 offline migration reports.
const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
export const text = value => typeof value === 'string' && value.trim().length > 0
export const boolean = value => typeof value === 'boolean'
export const finite = Number.isFinite
const count = value => Number.isSafeInteger(value) && value >= 0
const positiveCount = value => Number.isSafeInteger(value) && value > 0
const timestamp = value => Number.isSafeInteger(value) && value > 0
export const hash = value => typeof value === 'string' && /^[a-f0-9]{64}$/i.test(value)
export const iso = value => text(value) && Number.isFinite(Date.parse(value))
const strings = value => Array.isArray(value) && value.every(text)
const stringsUnique = value => strings(value) && new Set(value).size === value.length
const hashMap = value => isObject(value) && Object.keys(value).length > 0 &&
  Object.values(value).every(hash)
const exact = (value, expected) => Array.isArray(value) && Array.isArray(expected) &&
  value.length === expected.length &&
  expected.every((item, index) => value[index] === item)
const sameSet = (value, expected) => Array.isArray(value) && Array.isArray(expected) &&
  value.length === expected.length &&
  [...value].sort().join('\u0000') === [...expected].sort().join('\u0000')
const keysExact = (value, expected) => isObject(value) && sameSet(Object.keys(value), expected)
const sameJson = (left, right) => JSON.stringify(left) === JSON.stringify(right)

const GATE_IDS = ['deployment', 'dataIntegrity', 'riskControl', 'ledgerConsistency']
const PHASE_ORDER = [
  'preflight', 'verifyNewShadow', 'verifyGates', 'stopOldWriters',
  'freezeArchives', 'verifyArchive', 'applyDispositions', 'enableReadOnlyGuard',
]
const WRITE_PHASES = ['stopOldWriters', 'freezeArchives', 'applyDispositions', 'enableReadOnlyGuard']
const LEGACY_UNITS = [
  'btc-volatility-control', 'btc-eth-dual-volatility-control', 'trend-risk-control',
  'trend-low-turnover-control', 'dual-asset-equal-weight-benchmark', 'funding-28d-long-short',
  'funding-7d-long-short', 'old-4h-price-action-shadow',
]
const DISPOSITIONS = {
  'btc-volatility-control': 'stop_independent_archive_history',
  'btc-eth-dual-volatility-control': 'stop_independent_archive_history',
  'trend-risk-control': 'stop_independent_archive_history',
  'trend-low-turnover-control': 'stop_independent_archive_history',
  'dual-asset-equal-weight-benchmark': 'research_benchmark',
  'funding-28d-long-short': 'research_factor_benchmark',
  'funding-7d-long-short': 'primary_research_factor',
  'old-4h-price-action-shadow': 'integrate_into_unified_decision',
}
const RUNTIME_STATES = {
  'btc-volatility-control': 'archived',
  'btc-eth-dual-volatility-control': 'archived',
  'trend-risk-control': 'archived',
  'trend-low-turnover-control': 'archived',
  'dual-asset-equal-weight-benchmark': 'research_only',
  'funding-28d-long-short': 'research_only',
  'funding-7d-long-short': 'research_only',
  'old-4h-price-action-shadow': 'integrated_readonly',
}
const ARCHIVE_ENTRIES = [
  ['btc-volatility-control', 'account', 'accounts/btc-volatility-control.json'],
  ['btc-eth-dual-volatility-control', 'account', 'accounts/btc-eth-dual-volatility-control.json'],
  ['trend-risk-control', 'account', 'accounts/trend-risk-control.json'],
  ['trend-low-turnover-control', 'account', 'accounts/trend-low-turnover-control.json'],
  ['dual-asset-equal-weight-benchmark', 'account', 'accounts/dual-asset-equal-weight-benchmark.json'],
  ['funding-28d-long-short', 'account', 'accounts/funding-28d-long-short.json'],
  ['funding-7d-long-short', 'account', 'accounts/funding-7d-long-short.json'],
  ['old-4h-price-action-shadow', 'plan', 'plans/old-4h-shadow.json'],
  ['monitor-snapshot', 'monitor_snapshot', 'monitor/snapshot.json'],
  ['monitor-metadata', 'metadata', 'monitor/metadata.json'],
]
const ARCHIVE_ACCOUNT_REQUIRED = [
  'historyWindowStart', 'initialPrincipalUsdt', 'currentBalanceUsdt', 'positions', 'orders',
  'fills', 'fees', 'slippage', 'funding', 'strategyFreezeFingerprint', 'sourceFingerprint',
  'signals', 'equityCurve', 'gaps', 'nextAdjustmentAt', 'semanticCounts', 'semanticDigest',
]
const PHASE_CONTEXT_KEYS = [
  'preflightSnapshot', 'newShadow', 'gateReceipts', 'stopWritersReceipt',
  'expectedArchive', 'observedArchive', 'dispositions', 'guardReceipt',
]
const SCENARIO_EXPECTED = [
  ['validMigrationPlan', true],
  ['dryRunNoWrites', 'PLANNED'],
  ['validArchive', true],
  ['validCompletionOrder', true],
  ['readOnlyGuardHealthy', true],
  ['missingGateBlocksWrites', false],
  ['staleGateBlocksWrites', false],
  ['missingArchiveIdentityBlocks', false],
  ['tamperedArchiveBlocks', false],
  ['extraArchiveIdentityBlocks', false],
  ['monitorSnapshotDigestBlocks', false],
  ['twoUnifiedWritersBlock', false],
  ['oldWriterStillActiveBlocks', false],
  ['observerNotReadonlyBlocks', false],
  ['monitorNotReadonlyBlocks', false],
  ['wrongDispositionBlocks', false],
  ['duplicateMigrationIdempotent', 'ALREADY_COMPLETE'],
  ['conflictingMigrationBlocks', 'MANUAL_REVIEW'],
  ['partialMigrationBlocks', 'MANUAL_REVIEW'],
  ['failureStopsBeforeLaterWrites', 'HALTED'],
  ['blockedGateZeroCallbacks', 0],
  ['sevenAccountsDistinctPaths', true],
  ['accountHistoryMissingBlocks', false],
  ['duplicateArchivePathBlocks', false],
  ['forgedArchiveRootBlocks', false],
  ['forgedCompletionSignatureBlocks', false],
  ['missingPhaseContextBlocks', false],
]
const PERMISSION_KEYS = [
  'aiOverride', 'archiveMutation', 'database', 'live', 'migrationExecution', 'network', 'orders',
  'recoveryExecution', 'releaseExecution', 'rollbackExecution', 'server',
]
const ROOT_KEYS = [
  'blockers', 'connectionAttemptedByRunner', 'data', 'evidenceRegistry', 'fingerprint', 'id',
  'limitations', 'manifest', 'mode', 'permissions', 'productionAcceptance', 'promotion',
  'q71Migration', 'realTradingAuthorized', 'round', 'scenarios', 'schemaVersion',
  'serverVerification', 'summary', 'version',
]
const DATA_KEYS = [
  'archiveMutationAttempted', 'asOfMs', 'asOfUtc', 'databaseAccessAttempted',
  'expectedAccountIds', 'expectedArchiveEntries', 'fixtureExpectedArchiveRootDigest',
  'fixtureExpectedArchiveRootSigner', 'fixtureExpectedGateEvidence',
  'fixtureTrustedRootSignerIds', 'fixtureTrustedSignerIds', 'gates',
  'migrationExecutionAttempted', 'networkAccessAttempted', 'phaseOrder',
  'serverAccessAttempted', 'sourceHashes', 'stableArtifacts', 'upstream',
]
const UPSTREAM_KEYS = [
  'fileSha256', 'fingerprint', 'id', 'manifest', 'manifestSha256', 'path', 'productionAcceptance',
  'schemaVersion', 'serverVerification', 'version',
]
const SUMMARY_KEYS = [
  'archiveMutations', 'blockerCount', 'currentServerGateCount', 'databaseWrites', 'decision',
  'expectedArchiveEntryCount', 'expectedLegacyUnitCount', 'fixtureScenarios',
  'fixtureScenariosPassed', 'gateCount', 'migrationActionsExecuted', 'networkCalls', 'phaseCount',
  'productionAcceptance', 'productionMigrationVerified', 'realTradingAuthorized', 'serverCommands',
]
const Q71_KEYS = [
  'archiveManifest', 'archiveServicesFixture', 'dispositions', 'fixtureContextDigest',
  'fixtureDispositionRecords', 'fixturePlan', 'fourGates', 'legacyRuntimeFixture', 'orderedPhases',
  'productionDecision', 'receiptAndGuards', 'status', 'stopOldWriters', 'unifiedShadow',
]
const RECEIPT_KEYS = [
  'bindingDigest', 'signature', 'signingAlgorithm', 'gate', 'accountId', 'environment',
  'source', 'sourceFingerprint', 'shadowLedgerFingerprint', 'auditor', 'issuedAt',
  'observedAt', 'validUntil', 'expectedHash', 'observedHash',
]

function hasDenseArrays(value, seen = new Set()) {
  if (value === null || typeof value !== 'object' || seen.has(value)) return true
  seen.add(value)
  if (Array.isArray(value)) {
    for (let index = 0; index < value.length; index += 1) {
      if (!Object.hasOwn(value, index) || !hasDenseArrays(value[index], seen)) return false
    }
    return true
  }
  return Object.values(value).every(item => hasDenseArrays(item, seen))
}

function validMetadata(report) {
  return keysExact(report, ROOT_KEYS) && report.schemaVersion === 'V12.7-round7-1' &&
    report.version === 'V12.7' && report.round === 7 && report.mode === 'offline' &&
    report.promotion === false && report.productionAcceptance === false &&
    report.realTradingAuthorized === false && report.connectionAttemptedByRunner === false &&
    keysExact(report.permissions, PERMISSION_KEYS) &&
    Object.values(report.permissions).every(value => value === false) &&
    keysExact(report.serverVerification, ['current', 'reason', 'status', 'verified']) &&
    report.serverVerification.status === 'UNKNOWN' &&
    report.serverVerification.verified === false &&
    report.serverVerification.current === null &&
    report.serverVerification.reason === 'offline_runner_no_server_access' &&
    hash(report.id) && report.id === report.fingerprint &&
    report.manifest === `round7/runs/${report.id}/manifest.json` &&
    strings(report.limitations) && report.limitations.length > 0
}

function validData(data) {
  if (!keysExact(data, DATA_KEYS) || data.asOfUtc !== '2026-12-17T00:00:00Z' ||
      data.asOfMs !== 1_797_465_600_000 || Date.parse(data.asOfUtc) !== data.asOfMs ||
      ![
        'archiveMutationAttempted', 'databaseAccessAttempted', 'migrationExecutionAttempted',
        'networkAccessAttempted', 'serverAccessAttempted',
      ].every(key => data[key] === false) ||
      !exact(data.expectedAccountIds, LEGACY_UNITS) || !exact(data.gates, GATE_IDS) ||
      !exact(data.phaseOrder, PHASE_ORDER) ||
      !Array.isArray(data.expectedArchiveEntries) ||
      data.expectedArchiveEntries.length !== ARCHIVE_ENTRIES.length ||
      !data.expectedArchiveEntries.every((item, index) => keysExact(item, [
        'entryId', 'kind', 'relativePath',
      ]) && item.entryId === ARCHIVE_ENTRIES[index][0] &&
        item.kind === ARCHIVE_ENTRIES[index][1] &&
        item.relativePath === ARCHIVE_ENTRIES[index][2])) return false
  if (!keysExact(data.upstream, ['round6']) || !isObject(data.upstream.round6)) return false
  const upstream = data.upstream.round6
  if (!keysExact(upstream, UPSTREAM_KEYS) ||
      upstream.path !== 'output/v12-local/round-six.json' ||
      upstream.schemaVersion !== 'V12.6-round6-1' || upstream.version !== 'V12.6' ||
      upstream.productionAcceptance !== false || !hash(upstream.fileSha256) ||
      !hash(upstream.id) || upstream.id !== upstream.fingerprint ||
      upstream.manifest !== `round6/runs/${upstream.id}/manifest.json` ||
      !hash(upstream.manifestSha256) ||
      !keysExact(upstream.serverVerification, ['current', 'reason', 'status', 'verified']) ||
      upstream.serverVerification.status !== 'UNKNOWN' ||
      upstream.serverVerification.verified !== false ||
      upstream.serverVerification.current !== null ||
      upstream.serverVerification.reason !== 'offline_runner_no_server_access') return false
  return keysExact(data.sourceHashes, ['round7_12.py', 'round7_model12.py']) &&
    hashMap(data.sourceHashes) &&
    keysExact(data.stableArtifacts, [
      'compose.v12.yaml', 'scripts/boot-v12.sh', 'scripts/cutover-v12.sh',
      'scripts/guard-archives-v12.sh', 'scripts/publish-v12.sh', 'scripts/verify-v12.py',
    ]) && hashMap(data.stableArtifacts) &&
    exact(data.fixtureTrustedSignerIds, ['local-fixture-auditor']) &&
    exact(data.fixtureTrustedRootSignerIds, ['local-fixture-archive-root']) &&
    data.fixtureExpectedArchiveRootSigner === 'local-fixture-archive-root' &&
    hash(data.fixtureExpectedArchiveRootDigest) &&
    validExpectedGateEvidence(data.fixtureExpectedGateEvidence)
}

function validExpectedGateEvidence(expected) {
  return keysExact(expected, [
    'accountId', 'auditors', 'environment', 'expectedHashes', 'shadowLedgerFingerprint',
    'sourceFingerprints', 'sources',
  ]) && expected.accountId === 'v12-unified-shadow-200usdt' &&
    expected.environment === 'unified_shadow' &&
    hash(expected.shadowLedgerFingerprint) &&
    keysExact(expected.auditors, GATE_IDS) &&
    Object.values(expected.auditors).every(value => value === 'local-fixture-auditor') &&
    keysExact(expected.expectedHashes, GATE_IDS) && hashMap(expected.expectedHashes) &&
    Object.values(expected.expectedHashes).every(value => value === expected.shadowLedgerFingerprint) &&
    keysExact(expected.sourceFingerprints, GATE_IDS) && hashMap(expected.sourceFingerprints) &&
    keysExact(expected.sources, GATE_IDS) &&
    GATE_IDS.every(gate => expected.sources[gate] === `offline-fixture:${gate}`)
}

function validSummary(summary, report) {
  return keysExact(summary, SUMMARY_KEYS) && text(summary.decision) &&
    summary.fixtureScenarios === 27 && summary.fixtureScenariosPassed === 27 &&
    summary.migrationActionsExecuted === 0 && summary.archiveMutations === 0 &&
    summary.serverCommands === 0 && summary.networkCalls === 0 && summary.databaseWrites === 0 &&
    summary.productionMigrationVerified === false && summary.productionAcceptance === false &&
    summary.realTradingAuthorized === false && summary.blockerCount === report.blockers.length &&
    summary.currentServerGateCount === 0 && summary.expectedLegacyUnitCount === 8 &&
    summary.expectedArchiveEntryCount === 10 && summary.phaseCount === 8 &&
    summary.gateCount === 4
}

function validScenario(item, index) {
  const [key, expected] = SCENARIO_EXPECTED[index]
  return keysExact(item, ['actual', 'blockers', 'expected', 'key', 'label', 'passed']) &&
    item.key === key && text(item.label) && sameJson(item.expected, expected) &&
    sameJson(item.actual, expected) && item.passed === true && strings(item.blockers) &&
    (index === 16 ? item.blockers.length === 0 : true) &&
    (index >= 22 ? item.blockers.length > 0 : true)
}

function validBlockers(blockers) {
  const expected = [
    ...GATE_IDS.map(gate => ({ gate, id: `BLOCK-GATE-${gate.toUpperCase()}` })),
    { gate: 'archive', id: 'BLOCK-ARCHIVE-CURRENT' },
    { gate: 'runtime', id: 'BLOCK-RUNTIME-CURRENT' },
    { gate: 'migration', id: 'BLOCK-MIGRATION-CURRENT' },
  ]
  return Array.isArray(blockers) && blockers.length === expected.length &&
    blockers.every((item, index) => keysExact(item, [
      'exitCriteria', 'gate', 'id', 'reason', 'severity', 'status',
    ]) && item.id === expected[index].id && item.gate === expected[index].gate &&
      item.status === 'UNKNOWN' && item.severity === 'blocking' &&
      text(item.reason) && text(item.exitCriteria))
}

function validEvidence(registry) {
  if (!Array.isArray(registry) || registry.length !== 3) return false
  const [source, fixture, server] = registry
  return keysExact(source, ['id', 'kind', 'level', 'paths', 'supportsServerAcceptance']) &&
    source.id === 'EV-ROUND7-SOURCE' && source.kind === 'repository_source' &&
    source.level === 'L2_LOCAL_VERIFIED' && source.supportsServerAcceptance === false &&
    exact(source.paths, ['quant/round7_model12.py', 'quant/round7_12.py']) &&
    keysExact(fixture, ['checks', 'fixtureOnly', 'id', 'kind', 'level', 'supportsServerAcceptance']) &&
    fixture.id === 'EV-ROUND7-FIXTURE' && fixture.kind === 'deterministic_offline_fixture' &&
    fixture.level === 'L2_LOCAL_VERIFIED' && fixture.checks === 27 &&
    fixture.fixtureOnly === true && fixture.supportsServerAcceptance === false &&
    keysExact(server, ['id', 'kind', 'level', 'required', 'supportsServerAcceptance']) &&
    server.id === 'EV-ROUND7-SERVER' && server.kind === 'missing_server_evidence' &&
    server.level === 'L0_MISSING' && server.supportsServerAcceptance === false &&
    exact(server.required, [
      'four gate receipts', 'server runtime', 'archive manifest', 'completion receipt',
    ])
}

function validGateReceipt(receipt, gate, asOfMs, expectedEvidence, trustedSigners) {
  return keysExact(receipt, RECEIPT_KEYS) && receipt.gate === gate &&
    receipt.accountId === 'v12-unified-shadow-200usdt' &&
    receipt.environment === 'unified_shadow' && text(receipt.source) &&
    text(receipt.auditor) && hash(receipt.sourceFingerprint) &&
    hash(receipt.shadowLedgerFingerprint) && hash(receipt.bindingDigest) &&
    hash(receipt.signature) && receipt.signingAlgorithm === 'hmac-sha256' &&
    hash(receipt.expectedHash) && receipt.observedHash === receipt.expectedHash &&
    receipt.accountId === expectedEvidence.accountId &&
    receipt.environment === expectedEvidence.environment &&
    receipt.source === expectedEvidence.sources[gate] &&
    receipt.shadowLedgerFingerprint === expectedEvidence.shadowLedgerFingerprint &&
    receipt.sourceFingerprint === expectedEvidence.sourceFingerprints[gate] &&
    receipt.expectedHash === expectedEvidence.expectedHashes[gate] &&
    receipt.auditor === expectedEvidence.auditors[gate] &&
    trustedSigners.includes(receipt.auditor) &&
    timestamp(receipt.issuedAt) && timestamp(receipt.observedAt) &&
    timestamp(receipt.validUntil) &&
    receipt.issuedAt <= receipt.observedAt && receipt.observedAt <= asOfMs &&
    asOfMs - receipt.observedAt <= 300_000 &&
    asOfMs < receipt.validUntil && receipt.validUntil - receipt.issuedAt > 0 &&
    receipt.validUntil - receipt.issuedAt <= 3_600_000
}

function validGateSection(section, asOfMs, expectedEvidence, trustedSigners) {
  if (!keysExact(section, [
    'currentStatus', 'fixtureOnly', 'fixtureReceipts', 'fixtureValid', 'required',
  ]) || !exact(section.required, GATE_IDS) || section.fixtureOnly !== true ||
      section.fixtureValid !== true || !keysExact(section.currentStatus, GATE_IDS) ||
      !GATE_IDS.every(gate => section.currentStatus[gate] === 'UNKNOWN') ||
      !keysExact(section.fixtureReceipts, GATE_IDS)) return false
  return GATE_IDS.every(gate =>
    validGateReceipt(section.fixtureReceipts[gate], gate, asOfMs, expectedEvidence, trustedSigners))
}

function validFixturePlan(plan) {
  if (!keysExact(plan, [
    'allowMigrationWrites', 'blockers', 'gateSummary', 'plan', 'preRuntime', 'shadow',
  ]) || plan.allowMigrationWrites !== true || !Array.isArray(plan.blockers) ||
      plan.blockers.length !== 0 || !isObject(plan.gateSummary) ||
      !keysExact(plan.gateSummary, ['allValid', 'blockers', 'counts', 'items']) ||
      plan.gateSummary.allValid !== true || !Array.isArray(plan.gateSummary.blockers) ||
      plan.gateSummary.blockers.length !== 0 || !keysExact(plan.gateSummary.counts, GATE_IDS) ||
      !GATE_IDS.every(gate => plan.gateSummary.counts[gate] === 1) ||
      !Array.isArray(plan.gateSummary.items) || plan.gateSummary.items.length !== 4 ||
      !exact(plan.gateSummary.items.map(item => item?.gate), GATE_IDS) ||
      !plan.gateSummary.items.every(item => keysExact(item, [
        'blockers', 'gate', 'receiptDigest', 'valid',
      ]) && Array.isArray(item.blockers) && item.blockers.length === 0 &&
        item.valid === true && hash(item.receiptDigest))) return false
  const shadow = plan.shadow
  const preRuntime = plan.preRuntime
  if (!keysExact(shadow, ['blockers', 'digest', 'valid']) ||
      !Array.isArray(shadow.blockers) || shadow.blockers.length !== 0 ||
      shadow.valid !== true || !hash(shadow.digest) ||
      !keysExact(preRuntime, ['blockers', 'digest', 'valid']) ||
      !Array.isArray(preRuntime.blockers) || preRuntime.blockers.length !== 0 ||
      preRuntime.valid !== true || !hash(preRuntime.digest) ||
      !Array.isArray(plan.plan) || plan.plan.length !== 8) return false
  return plan.plan.every((item, index) => {
    const phase = PHASE_ORDER[index]
    return keysExact(item, ['executed', 'kind', 'order', 'phase', 'status']) &&
      item.order === index + 1 && item.phase === phase &&
      item.kind === (WRITE_PHASES.includes(phase) ? 'write' : 'read') &&
      item.executed === false && item.status === 'planned'
  })
}

function validCompletionFixture(receipt, fixturePlan, asOfMs, trustedSigners) {
  if (!keysExact(receipt, [
    'accountId', 'archiveDigest', 'completedAt', 'completedBy', 'dispositionsDigest',
    'environment', 'executedActions', 'gateReceiptDigests', 'migrationId', 'offlineFixture',
    'phaseReceipts', 'receiptDigest', 'runtimeDigest', 'signature', 'signer',
    'signingAlgorithm', 'startedAt', 'status',
  ]) || receipt.accountId !== 'v12-unified-shadow-200usdt' ||
      receipt.environment !== 'unified_shadow' || receipt.status !== 'completed' ||
      !text(receipt.completedBy) || !receipt.migrationId.startsWith('migration-') ||
      receipt.executedActions !== 27 || receipt.offlineFixture !== true ||
      !hash(receipt.archiveDigest) || !hash(receipt.runtimeDigest) ||
      !hash(receipt.dispositionsDigest) || !hash(receipt.receiptDigest) ||
      !hash(receipt.signature) || receipt.signingAlgorithm !== 'hmac-sha256' ||
      receipt.signer !== 'local-fixture-auditor' || !trustedSigners.includes(receipt.signer) ||
      !timestamp(receipt.startedAt) || !timestamp(receipt.completedAt) ||
      receipt.startedAt > receipt.completedAt || receipt.completedAt > asOfMs ||
      !keysExact(receipt.gateReceiptDigests, GATE_IDS) ||
      !GATE_IDS.every((gate, index) =>
        receipt.gateReceiptDigests[gate] === fixturePlan.gateSummary.items[index].receiptDigest) ||
      !Array.isArray(receipt.phaseReceipts) || receipt.phaseReceipts.length !== 8) return false
  let previous = receipt.startedAt
  return receipt.phaseReceipts.every((phase, index) => {
    const valid = keysExact(phase, [
      'completedAt', 'evidenceDigest', 'evidenceKind', 'order', 'phase', 'receiptDigest',
      'startedAt', 'status',
    ]) && phase.order === index + 1 && phase.phase === PHASE_ORDER[index] &&
      phase.evidenceKind === PHASE_CONTEXT_KEYS[index] &&
      phase.status === 'completed' && timestamp(phase.startedAt) &&
      timestamp(phase.completedAt) && phase.startedAt >= previous &&
      phase.completedAt >= phase.startedAt && phase.completedAt <= receipt.completedAt &&
      hash(phase.evidenceDigest) && hash(phase.receiptDigest)
    if (valid) previous = phase.completedAt
    return valid
  })
}

function validMigration(report) {
  const q = report.q71Migration
  if (!keysExact(q, Q71_KEYS) ||
      q.status !== 'fixture_verified_server_current_unknown_not_executed' ||
      q.productionDecision !== 'HOLD_MANUAL_REVIEW' ||
      !hash(q.fixtureContextDigest) ||
      !validGateSection(
        q.fourGates, report.data.asOfMs, report.data.fixtureExpectedGateEvidence,
        report.data.fixtureTrustedSignerIds,
      ) ||
      !validFixturePlan(q.fixturePlan)) return false

  if (!Array.isArray(q.orderedPhases) || q.orderedPhases.length !== 8 ||
      !q.orderedPhases.every((item, index) => keysExact(item, [
        'classification', 'evidenceKind', 'fixtureEvidenceDigest', 'order', 'phase',
        'productionStatus',
      ]) && item.order === index + 1 && item.phase === PHASE_ORDER[index] &&
        item.classification === (WRITE_PHASES.includes(item.phase) ? 'write' : 'read_only') &&
        item.evidenceKind === PHASE_CONTEXT_KEYS[index] &&
        hash(item.fixtureEvidenceDigest) &&
        item.productionStatus === 'NOT_EXECUTED')) return false

  const stop = q.stopOldWriters
  if (!keysExact(stop, ['currentStatus', 'externalExecution', 'plannedWriters']) ||
      stop.currentStatus !== 'UNKNOWN' || stop.externalExecution !== false ||
      !Array.isArray(stop.plannedWriters) || stop.plannedWriters.length !== 8 ||
      !stop.plannedWriters.every((item, index) => keysExact(item, [
        'stopBeforeFreeze', 'unitId', 'writeEnabledAfter',
      ]) && item.unitId === LEGACY_UNITS[index] && item.stopBeforeFreeze === true &&
        item.writeEnabledAfter === false)) return false

  const archive = q.archiveManifest
  if (!keysExact(archive, [
    'accountHistoryRequiredFields', 'currentArchiveStatus', 'currentArchiveVerified',
    'expectedIdentities', 'expectedIdentityCount', 'fixtureAccountHistoryCount',
    'fixtureFrozenAt', 'fixtureIntegrityValid', 'fixtureManifestDigest', 'fixtureObservedAt',
    'fixtureObservedDigest', 'fixtureRootSignature', 'fixtureRootSigned', 'fixtureRootSigner',
    'monitorSnapshotEntryId',
  ]) || archive.currentArchiveStatus !== 'UNKNOWN' ||
      archive.currentArchiveVerified !== null || archive.expectedIdentityCount !== 10 ||
      !exact(archive.expectedIdentities, ARCHIVE_ENTRIES.map(item => item[0])) ||
      !exact(archive.accountHistoryRequiredFields, ARCHIVE_ACCOUNT_REQUIRED) ||
      archive.fixtureAccountHistoryCount !== 7 ||
      !timestamp(archive.fixtureFrozenAt) || !timestamp(archive.fixtureObservedAt) ||
      archive.fixtureFrozenAt >= archive.fixtureObservedAt ||
      archive.fixtureObservedAt > report.data.asOfMs ||
      archive.fixtureObservedAt - archive.fixtureFrozenAt > 86_400_000 ||
      archive.monitorSnapshotEntryId !== 'monitor-snapshot' ||
      archive.fixtureRootSigned !== true ||
      archive.fixtureRootSigner !== report.data.fixtureExpectedArchiveRootSigner ||
      !report.data.fixtureTrustedRootSignerIds.includes(archive.fixtureRootSigner) ||
      !hash(archive.fixtureRootSignature) ||
      archive.fixtureIntegrityValid !== true ||
      !hash(archive.fixtureManifestDigest) ||
      archive.fixtureManifestDigest !== report.data.fixtureExpectedArchiveRootDigest ||
      archive.fixtureObservedDigest !== archive.fixtureManifestDigest) return false

  const shadow = q.unifiedShadow
  if (!keysExact(shadow, [
    'currentActiveWriterCount', 'currentStatus', 'expectedAccountId', 'expectedEnvironment',
    'fixtureActiveWriterCount', 'fixtureAfter', 'fixtureBefore',
  ]) || shadow.expectedAccountId !== 'v12-unified-shadow-200usdt' ||
      shadow.expectedEnvironment !== 'unified_shadow' ||
      shadow.currentActiveWriterCount !== null || shadow.currentStatus !== 'UNKNOWN' ||
      shadow.fixtureActiveWriterCount !== 1 ||
      !keysExact(shadow.fixtureBefore, [
        'accountId', 'active', 'environment', 'error', 'initialCapital', 'ledgerFingerprint',
        'leverageConsistentByProduct', 'mode', 'observedAt', 'paused', 'reconciled',
        'running', 'writeEnabled', 'writerCount',
      ]) || shadow.fixtureBefore.accountId !== 'v12-unified-shadow-200usdt' ||
      shadow.fixtureBefore.environment !== 'unified_shadow' || shadow.fixtureBefore.mode !== 'shadow' ||
      shadow.fixtureBefore.active !== true || shadow.fixtureBefore.error !== null ||
      shadow.fixtureBefore.initialCapital !== 200 ||
      shadow.fixtureBefore.leverageConsistentByProduct !== true ||
      shadow.fixtureBefore.ledgerFingerprint !==
        report.data.fixtureExpectedGateEvidence.shadowLedgerFingerprint ||
      !timestamp(shadow.fixtureBefore.observedAt) ||
      report.data.asOfMs - shadow.fixtureBefore.observedAt > 300_000 ||
      shadow.fixtureBefore.observedAt > report.data.asOfMs ||
      shadow.fixtureBefore.paused !== false || shadow.fixtureBefore.reconciled !== true ||
      shadow.fixtureBefore.running !== true || shadow.fixtureBefore.writeEnabled !== true ||
      shadow.fixtureBefore.writerCount !== 1 ||
      !keysExact(shadow.fixtureAfter, [
        'accountId', 'active', 'environment', 'ledgerFingerprint', 'mode', 'reconciled',
        'running', 'writeEnabled', 'writerCount',
      ]) || shadow.fixtureAfter.accountId !== 'v12-unified-shadow-200usdt' ||
      shadow.fixtureAfter.environment !== 'unified_shadow' ||
      shadow.fixtureAfter.active !== true || shadow.fixtureAfter.mode !== 'shadow' ||
      shadow.fixtureAfter.reconciled !== true || shadow.fixtureAfter.running !== true ||
      shadow.fixtureAfter.writeEnabled !== true || shadow.fixtureAfter.writerCount !== 1 ||
      !hash(shadow.fixtureAfter.ledgerFingerprint)) return false

  if (!Array.isArray(q.archiveServicesFixture) || q.archiveServicesFixture.length !== 2 ||
      !q.archiveServicesFixture.every((item, index) => keysExact(item, [
        'archiveMode', 'readOnly', 'running', 'serviceId', 'writeEnabled',
      ]) && item.serviceId === ['observer', 'monitor'][index] &&
        item.running === true && item.archiveMode === true && item.readOnly === true &&
        item.writeEnabled === false)) return false

  if (!Array.isArray(q.legacyRuntimeFixture) || q.legacyRuntimeFixture.length !== 8 ||
      !q.legacyRuntimeFixture.every((item, index) => keysExact(item, [
        'archiveOnly', 'running', 'state', 'unitId', 'writeEnabled',
      ]) && item.unitId === LEGACY_UNITS[index] && item.running === false &&
        item.writeEnabled === false && item.archiveOnly === true &&
        item.state === RUNTIME_STATES[item.unitId])) return false

  if (!Array.isArray(q.dispositions) || q.dispositions.length !== 8 ||
      !q.dispositions.every((item, index) => keysExact(item, [
        'archiveKind', 'artifactType', 'disposition', 'fixture', 'label', 'relativePath', 'unitId',
      ]) && item.unitId === LEGACY_UNITS[index] &&
        item.disposition === DISPOSITIONS[item.unitId] &&
        item.label === item.disposition && item.fixture === true &&
        item.artifactType === ARCHIVE_ENTRIES[index][1] &&
        item.archiveKind === ARCHIVE_ENTRIES[index][1] &&
        item.relativePath === ARCHIVE_ENTRIES[index][2])) return false

  const records = q.fixtureDispositionRecords
  if (!Array.isArray(records) || records.length !== 8 ||
      !records.every((item, index) => keysExact(item, [
        'archiveDigest', 'archiveEntryId', 'disposition', 'effective', 'independentRunActive',
        'preservedHistory', 'receiptDigest', 'recordedAt', 'unitId', 'writeEnabled',
      ]) && item.unitId === LEGACY_UNITS[index] &&
        item.disposition === DISPOSITIONS[item.unitId] &&
        item.independentRunActive === false && item.writeEnabled === false &&
        item.effective === true && item.preservedHistory === true &&
        timestamp(item.recordedAt) && item.archiveEntryId === item.unitId &&
        hash(item.archiveDigest) && hash(item.receiptDigest)) ||
      !records.every(item => item.archiveDigest === records[0].archiveDigest)) return false

  const receipts = q.receiptAndGuards
  if (!keysExact(receipts, [
    'completionFixture', 'completionFixtureValid', 'currentCompletionReceipt',
    'currentGuardStatus', 'guardFixture', 'guardFixtureHealthy', 'idempotency',
  ]) || receipts.completionFixtureValid !== true ||
      receipts.currentCompletionReceipt !== null || receipts.currentGuardStatus !== 'UNKNOWN' ||
      receipts.guardFixtureHealthy !== true ||
      !validCompletionFixture(
        receipts.completionFixture, q.fixturePlan, report.data.asOfMs,
        report.data.fixtureTrustedSignerIds,
      ) ||
      !keysExact(receipts.guardFixture, [
        'archiveDigest', 'blockers', 'healthy', 'runtimeDigest', 'writesAllowed',
      ]) || receipts.guardFixture.healthy !== true ||
      !Array.isArray(receipts.guardFixture.blockers) ||
      receipts.guardFixture.blockers.length !== 0 ||
      receipts.guardFixture.writesAllowed !== false ||
      receipts.guardFixture.archiveDigest !== receipts.completionFixture.archiveDigest ||
      receipts.guardFixture.runtimeDigest !== receipts.completionFixture.runtimeDigest ||
      receipts.completionFixture.archiveDigest !== records[0].archiveDigest ||
      !keysExact(receipts.idempotency, [
        'conflictingOrPartialState', 'sameCompletedReceipt', 'writesOnReplay',
      ]) || receipts.idempotency.sameCompletedReceipt !== 'ALREADY_COMPLETE' ||
      receipts.idempotency.conflictingOrPartialState !== 'MANUAL_REVIEW' ||
      receipts.idempotency.writesOnReplay !== false) return false

  const phases = receipts.completionFixture.phaseReceipts
  if (q.orderedPhases.some((phase, index) =>
        phase.fixtureEvidenceDigest !== phases[index].evidenceDigest) ||
      phases[1].evidenceDigest !== q.fixturePlan.shadow.digest ||
      phases[5].evidenceDigest !== receipts.completionFixture.archiveDigest ||
      phases[6].evidenceDigest !== receipts.completionFixture.dispositionsDigest ||
      archive.fixtureFrozenAt < phases[3].completedAt ||
      archive.fixtureFrozenAt < phases[4].startedAt ||
      archive.fixtureFrozenAt > phases[4].completedAt ||
      archive.fixtureObservedAt < phases[5].startedAt ||
      archive.fixtureObservedAt > phases[5].completedAt) return false

  return true
}

function validUnsafe(report) {
  if (!validMetadata(report) || !validData(report.data) ||
      !validSummary(report.summary, report) || !validBlockers(report.blockers) ||
      !validEvidence(report.evidenceRegistry) ||
      !Array.isArray(report.scenarios) || report.scenarios.length !== SCENARIO_EXPECTED.length ||
      !report.scenarios.every((item, index) => validScenario(item, index)) ||
      !validMigration(report)) return false
  return report.data.upstream.round6.version === 'V12.6' &&
    report.evidenceRegistry.every(item => item.supportsServerAcceptance === false) &&
    report.serverVerification.verified === false &&
    report.summary.currentServerGateCount === 0
}

export function validRoundSevenReport(report) {
  try {
    return hasDenseArrays(report) && validUnsafe(report)
  } catch {
    return false
  }
}
