// Shared strict validator for Round 6 offline evidence reports.
const isObject = value => value !== null && typeof value === 'object' && !Array.isArray(value)
export const text = value => typeof value === 'string' && value.trim().length > 0
export const boolean = value => typeof value === 'boolean'
export const finite = Number.isFinite
const count = value => Number.isSafeInteger(value) && value >= 0
const positiveCount = value => Number.isSafeInteger(value) && value > 0
export const positive = value => finite(value) && value > 0
export const hash = value => typeof value === 'string' && /^[a-f0-9]{64}$/i.test(value)
export const iso = value => text(value) && Number.isFinite(Date.parse(value))
const strings = value => Array.isArray(value) && value.every(text)
const stringsUnique = value => strings(value) && new Set(value).size === value.length
const nullableHash = value => value === null || hash(value)
const exact = (value, expected) => Array.isArray(value) && Array.isArray(expected) &&
  value.length === expected.length &&
  expected.every((item, index) => value[index] === item)
const sameSet = (value, expected) => Array.isArray(value) && Array.isArray(expected) &&
  value.length === expected.length &&
  [...value].sort().join('\u0000') === [...expected].sort().join('\u0000')
const keysExact = (value, expected) => isObject(value) && sameSet(Object.keys(value), expected)
const hashMap = value => isObject(value) && Object.keys(value).length > 0 &&
  Object.values(value).every(hash)

const questions = Array.from({ length: 13 }, (_, index) => `Q${59 + index}`)
const gateIds = Array.from({ length: 13 }, (_, index) => `G${59 + index}`)
const permissionKeys = [
  'aiOverride', 'database', 'live', 'migrationExecution', 'network', 'orders',
  'recoveryExecution', 'releaseExecution', 'rollbackExecution', 'server',
]
const evidenceKinds = {
  deterministic_offline_fixture: 'offline_fixture',
  cached_historical_evidence: 'cached_historical',
  repository_source_evidence: 'source_contract',
  missing_server_evidence: 'unverified',
}
const serverVerificationKeys = ['current', 'reason', 'status', 'verified']
const evidenceKeys = [
  'description', 'evidenceKind', 'evidenceLevel', 'id', 'label', 'question',
  'sha256', 'source', 'supportsServerAcceptance',
]
const readinessKeys = [
  'acceptedGateCount', 'gates', 'productionAcceptance', 'serverVerification', 'status',
]
const readinessGateKeys = [
  'blocking', 'evidenceIds', 'id', 'key', 'label', 'localPassed', 'localStatus',
  'missing', 'passed', 'question', 'serverStatus', 'serverVerified',
]
const blockerKeys = [
  'blocking', 'code', 'evidenceIds', 'id', 'question', 'requiredEvidence',
  'resolved', 'severity', 'summary',
]
const criterionKeys = [
  'comparator', 'evidenceIds', 'key', 'label', 'observed', 'passed', 'status', 'threshold',
]
const failureKeys = [
  'actionsTaken', 'details', 'failClosed', 'fixtureState', 'key', 'label',
  'newRiskAllowed', 'newRiskPolicy', 'reduceRiskAllowed', 'requiredActions',
]
const releaseStepKeys = [
  'completed', 'key', 'label', 'order', 'requiredEvidence', 'serverStatus',
]
const releaseStepOrder = [
  'inspectServices', 'inspectPositions', 'inspectOpenOrders', 'inspectTasks',
  'preserveImagesConfig', 'consistentBackup', 'localBuildTests', 'serverIndependentVerify',
  'stagedModuleRelease', 'verifyServiceAndLedger', 'retainRollbackVersion',
  'safeRollbackOnFailure',
]
const q70CellKeys = [
  'evidenceIds', 'evidenceKind', 'evidenceLevel', 'note', 'passed', 'status',
]
const q70CriteriaKeys = [
  'realImplementation', 'realOrLabeledTestData', 'automatedVerification', 'operableUiEntry',
  'exceptionHandling', 'serverDeploymentEvidence', 'unfinishedDisclosure',
]
const q61HistoricalKeys = [
  'normalCostNetPct', 'doubleCostNetPct', 'opportunityCostAdjustedNetPct', 'maxDrawdownPct',
  'profitFactor', 'annualizedSharpe', 'outOfSampleNetPct', 'sameRiskExcessPct',
  'parameterSensitivity', 'removeBestStressNetPct', 'autocorrelationAdjustedSignificance',
  'fusionValidation',
]
const q61ForwardKeys = [
  'validObservationDays', 'closedTrades', 'effectiveSampleReview', 'netAfterCostPositive',
  'frozenRiskRespected', 'reconciliationClean', 'noDuplicateOrUnresolvedOrderFailure',
]
const q71GateKeys = ['evidenceIds', 'key', 'passed', 'serverStatus']
const q71DispositionKeys = ['accountOrPlan', 'finalDisposition', 'id', 'serverCurrent']
const q71ArchiveKeys = [
  'extraFileRejected', 'fileCount', 'manifestSha256', 'missingFileRejected',
  'mutationRejected', 'provenance', 'unchangedAccepted',
]
const statuses = ['PASS', 'FAIL', 'UNKNOWN', 'PARTIAL', 'MISSING']
const dataKeys = [
  'aiProviderAccessAttempted', 'databaseAccessAttempted', 'fixtures', 'liveTradingAttempted',
  'migrationExecutionAttempted', 'networkAccessAttempted', 'recoveryExecutionAttempted',
  'releaseExecutionAttempted', 'reportAsOf', 'rollbackExecutionAttempted', 'selectedArtifacts',
  'serverAccessAttempted', 'serverVerification', 'source', 'sourceMode', 'upstream',
]
const upstreamKeys = [
  'fileSha256', 'fingerprint', 'id', 'path', 'schemaVersion', 'version',
]
const sourceKeys = [
  'evidence12.py', 'research_forward10.py', 'round6_12.py', 'round6_model12.py', 'unified12.py',
]
const summaryKeys = [
  'completedLocalModelCount', 'decision', 'evidenceCounts', 'externalActionCount',
  'keyResults', 'mode', 'offlineFixturesAreLiveEvidence', 'openBlockerCount', 'permissions',
  'productionAcceptance', 'promoted', 'promotion', 'realTradingAuthorized',
  'serverVerification', 'items',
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

function validPermissionSet(permissions) {
  return keysExact(permissions, permissionKeys) &&
    Object.values(permissions).every(value => value === false)
}

function validServerVerification(value) {
  return keysExact(value, serverVerificationKeys) && value.status === 'UNKNOWN' &&
    value.verified === false && value.current === null &&
    value.reason === 'offline_runner_no_server_access'
}

function validEvidenceItem(item) {
  if (!keysExact(item, evidenceKeys) || !text(item.id) || !text(item.label) ||
      !questions.includes(item.question) || !text(item.source) || !text(item.description) ||
      !Object.hasOwn(evidenceKinds, item.evidenceKind) ||
      item.evidenceLevel !== evidenceKinds[item.evidenceKind] ||
      !nullableHash(item.sha256) || item.supportsServerAcceptance !== false) return false
  if (item.evidenceKind === 'missing_server_evidence') {
    return item.evidenceLevel === 'unverified' && item.sha256 === null
  }
  return item.evidenceLevel !== 'unverified'
}

function validEvidenceRegistry(registry) {
  return Array.isArray(registry) && registry.length > 0 &&
    registry.every(validEvidenceItem) &&
    stringsUnique(registry.map(item => item.id))
}

function validEvidenceRefs(refs, evidenceIds) {
  return stringsUnique(refs) && refs.every(id => evidenceIds.has(id))
}

function validGate(gate, index, evidenceIds) {
  return keysExact(gate, readinessGateKeys) && gate.id === gateIds[index] &&
    gate.question === questions[index] && text(gate.key) && text(gate.label) &&
    ['MODEL_VERIFIED', 'BLOCKED'].includes(gate.localStatus) &&
    gate.localPassed === (gate.localStatus === 'MODEL_VERIFIED') &&
    gate.serverStatus === 'UNKNOWN' && gate.serverVerified === false &&
    gate.passed === false && gate.blocking === true &&
    validEvidenceRefs(gate.evidenceIds, evidenceIds) && strings(gate.missing) &&
    gate.missing.length > 0
}

function validReadiness(readiness, evidenceIds) {
  return keysExact(readiness, readinessKeys) && readiness.status === 'NOT_READY' &&
    readiness.productionAcceptance === false && readiness.serverVerification === 'UNKNOWN' &&
    readiness.acceptedGateCount === 0 && Array.isArray(readiness.gates) &&
    readiness.gates.length === 13 &&
    readiness.gates.every((gate, index) => validGate(gate, index, evidenceIds))
}

function validBlocker(blocker, evidenceIds) {
  return keysExact(blocker, blockerKeys) && text(blocker.id) && text(blocker.question) &&
    text(blocker.code) && blocker.severity === 'blocking' && blocker.blocking === true &&
    blocker.resolved === false && text(blocker.summary) &&
    validEvidenceRefs(blocker.evidenceIds, evidenceIds) &&
    strings(blocker.requiredEvidence) && blocker.requiredEvidence.length > 0
}

function validBlockers(blockers, evidenceIds) {
  return Array.isArray(blockers) && blockers.length > 0 &&
    blockers.every(item => validBlocker(item, evidenceIds)) &&
    stringsUnique(blockers.map(item => item.id))
}

function validFixtureSelfCheck(value) {
  return isObject(value) && text(value.provenance) && value.passed === true
}

function validQ59(q, evidenceIds) {
  return keysExact(q, ['fixtureSelfCheck', 'gate', 'serverCurrent', 'stages', 'status']) &&
    text(q.status) &&
    q.serverCurrent === null && validFixtureSelfCheck(q.fixtureSelfCheck) &&
    Array.isArray(q.fixtureSelfCheck.rejectedCases) &&
    q.fixtureSelfCheck.rejectedCases.length > 0 &&
    Array.isArray(q.stages) && q.stages.length === 8 &&
    q.stages.every((stage, index) => keysExact(stage, [
      'deliverable', 'evidenceId', 'historicalDeployment', 'localStatus', 'serverStatus', 'version',
    ]) && stage.version === `V12.${index + 1}` && text(stage.deliverable) &&
      text(stage.historicalDeployment) && text(stage.localStatus) &&
      stage.serverStatus === 'UNKNOWN' && evidenceIds.has(stage.evidenceId)) &&
    keysExact(q.gate, [
      'allLocalChecksPassed', 'partialReleaseAllowed', 'reasons', 'serverReleaseAllowed', 'stageOrderValid',
    ]) && q.gate.stageOrderValid === true && boolean(q.gate.allLocalChecksPassed) &&
      q.gate.partialReleaseAllowed === true && q.gate.serverReleaseAllowed === false &&
      strings(q.gate.reasons) && q.gate.reasons.length > 0
}

function validIndependentEnvironment(environment, exchangeKey) {
  return keysExact(environment, [
    exchangeKey, 'independentLedgerRequired', 'initialBudgetUsdt', 'serverCurrent',
  ]) && environment.initialBudgetUsdt === 200 &&
    environment.independentLedgerRequired === true &&
    environment[exchangeKey] === false && environment.serverCurrent === null
}

function validQ60(q, evidenceIds) {
  return keysExact(q, [
    'accountBoundaries', 'fixtureSelfCheck', 'pnlAggregation', 'policy', 'serverCurrent', 'status',
  ]) && text(q.status) && q.serverCurrent === null && validFixtureSelfCheck(q.fixtureSelfCheck) &&
    keysExact(q.policy, [
      'budgetUsdt', 'combinedPnlAdditionAllowed', 'demoSeparateLedger', 'maxDrawdownPct',
      'portfolioRiskUsdt', 'shadowSeparateLedger', 'singleRiskUsdt',
    ]) && q.policy.budgetUsdt === 200 && q.policy.shadowSeparateLedger === true &&
      q.policy.demoSeparateLedger === true && q.policy.combinedPnlAdditionAllowed === false &&
      q.policy.singleRiskUsdt === 1 && q.policy.portfolioRiskUsdt === 4 &&
      q.policy.maxDrawdownPct === 10 &&
    keysExact(q.accountBoundaries, ['demo', 'shadow']) &&
      validIndependentEnvironment(q.accountBoundaries.shadow, 'exchangeOrdersAllowed') &&
      validIndependentEnvironment(q.accountBoundaries.demo, 'realOrdersAllowed') &&
    keysExact(q.pnlAggregation, [
      'additionAllowed', 'combinedPnlUsdt', 'comparisonDeltaPermitted',
    ]) && q.pnlAggregation.additionAllowed === false &&
      q.pnlAggregation.combinedPnlUsdt === null &&
      q.pnlAggregation.comparisonDeltaPermitted === true
}

function validThresholdCriterion(item, evidenceIds) {
  const withLabel = keysExact(item, criterionKeys)
  const withoutLabel = keysExact(item, criterionKeys.filter(key => key !== 'label'))
  return (withLabel || withoutLabel) && text(item.key) &&
    (!withLabel || text(item.label)) && text(item.comparator) &&
    (boolean(item.threshold) || finite(item.threshold)) &&
    (item.observed === null || boolean(item.observed) || finite(item.observed)) &&
    ['PASS', 'FAIL', 'UNKNOWN'].includes(item.status) &&
    item.passed === (item.status === 'PASS') &&
    validEvidenceRefs(item.evidenceIds, evidenceIds) && item.evidenceIds.length > 0
}

function validCriteria(list, evidenceIds) {
  return Array.isArray(list) && list.length > 0 &&
    list.every(item => validThresholdCriterion(item, evidenceIds)) &&
    stringsUnique(list.map(item => item.key))
}

function validQ61(q, evidenceIds) {
  if (keysExact(q, [
    'actualObservation', 'fixtureSelfCheck', 'forwardReviewGate', 'historicalGate', 'status', 'thresholds',
  ]) === false || !text(q.status) || !isObject(q.thresholds) ||
      Object.keys(q.thresholds).length < 8 ||
      !isObject(q.historicalGate) || !validCriteria(q.historicalGate.criteria, evidenceIds) ||
      !exact(q.historicalGate.criteria.map(item => item.key), q61HistoricalKeys) ||
      q.historicalGate.passed !== false || !isObject(q.forwardReviewGate) ||
      !validCriteria(q.forwardReviewGate.criteria, evidenceIds) ||
      !exact(q.forwardReviewGate.criteria.map(item => item.key), q61ForwardKeys) ||
      q.forwardReviewGate.validDaysThreshold !== 90 ||
      q.forwardReviewGate.closedTradesThreshold !== 20 ||
      q.forwardReviewGate.effectiveSampleReviewRequired !== true ||
      q.forwardReviewGate.formalReviewEligible !== false ||
      q.forwardReviewGate.longTermProfitVerified !== false ||
      !isObject(q.fixtureSelfCheck) || !text(q.fixtureSelfCheck.provenance) ||
      q.fixtureSelfCheck.passed !== true ||
      !Array.isArray(q.fixtureSelfCheck.thresholdBoundaryChecks) ||
      q.fixtureSelfCheck.thresholdBoundaryChecks.length < 8 ||
      q.fixtureSelfCheck.formalReviewOnlyStartsReview !== true ||
      !keysExact(q.actualObservation, [
        'closedTrades', 'formalReviewEligible', 'longTermProfitVerified', 'validDays',
      ]) || q.actualObservation.validDays !== null ||
      q.actualObservation.closedTrades !== null ||
      q.actualObservation.formalReviewEligible !== false ||
      q.actualObservation.longTermProfitVerified !== false) return false
  return q.historicalGate.criteria.some(item => item.status === 'UNKNOWN') &&
    q.forwardReviewGate.criteria.some(item => item.status === 'UNKNOWN')
}

function validQ62(q, evidenceIds) {
  const verdict = (value, expectedKey) => keysExact(value, [
    'checks', 'evidenceIds', 'passed', 'status',
  ]) && expectedKey(value) && validEvidenceRefs(value.evidenceIds, evidenceIds) &&
    value.evidenceIds.length > 0 && Array.isArray(value.checks) && value.checks.length > 0
  return keysExact(q, [
    'engineeringVerdict', 'fixtureSelfCheck', 'productionAccepted', 'profitVerdict',
    'separated', 'status',
  ]) && text(q.status) && q.separated === true && q.productionAccepted === false &&
    verdict(q.engineeringVerdict, value => value.passed === false &&
      ['PASS', 'FAIL', 'UNKNOWN'].includes(value.status)) &&
    verdict(q.profitVerdict, value => value.passed === false &&
      ['PASS', 'FAIL', 'UNKNOWN'].includes(value.status)) &&
    keysExact(q.fixtureSelfCheck, [
      'engineeringPassProfitFailIndependent', 'passed', 'profitPassEngineeringFailIndependent',
      'provenance',
    ]) && text(q.fixtureSelfCheck.provenance) &&
    q.fixtureSelfCheck.passed === true &&
    q.fixtureSelfCheck.engineeringPassProfitFailIndependent === true &&
    q.fixtureSelfCheck.profitPassEngineeringFailIndependent === true
}

function validQ63(q, evidenceIds) {
  const tierKeys = ['exploration', 'validation', 'qualified']
  const permissionsKeys = ['exchangeDemoOrder', 'manualApprovalQueue', 'realOrder', 'shadowSignal']
  return keysExact(q, [
    'actual', 'fixtureDecisions', 'status', 'tiers',
  ]) && text(q.status) && Array.isArray(q.tiers) && q.tiers.length === 3 &&
    q.tiers.every((tier, index) => keysExact(tier, [
      'label', 'permissions', 'requirements', 'tier',
    ]) && tier.tier === tierKeys[index] && text(tier.label) &&
      strings(tier.requirements) && tier.requirements.length > 0 &&
      keysExact(tier.permissions, permissionsKeys) &&
      Object.values(tier.permissions).every(boolean) && tier.permissions.realOrder === false) &&
    q.tiers[0].permissions.shadowSignal === true &&
    q.tiers[0].permissions.exchangeDemoOrder === false &&
    q.tiers[1].permissions.exchangeDemoOrder === true &&
    q.tiers[2].permissions.manualApprovalQueue === true &&
    Array.isArray(q.fixtureDecisions) && q.fixtureDecisions.length > 0 &&
    q.fixtureDecisions.every(item => isObject(item) && boolean(item.evidenceComplete) &&
      text(item.tier) && ['ALLOW', 'DENY', 'ALLOWED', 'DENIED'].includes(item.decision) &&
      boolean(item.allowed) &&
      item.allowed === item.evidenceComplete &&
      item.allowed === String(item.decision).startsWith('ALLOW') &&
      item.liveGranted === false) &&
    keysExact(q.actual, ['qualifiedCandidates', 'realAutoGranted', 'serverCurrent']) &&
    Array.isArray(q.actual.qualifiedCandidates) && q.actual.qualifiedCandidates.length === 0 &&
    q.actual.realAutoGranted === false && q.actual.serverCurrent === null
}

function validQ64(q, evidenceIds) {
  return keysExact(q, [
    'fixtureSelfCheck', 'moduleConsolidation', 'policy', 'serverCurrent', 'status',
  ]) && text(q.status) && q.serverCurrent === null && validFixtureSelfCheck(q.fixtureSelfCheck) &&
    Array.isArray(q.fixtureSelfCheck.rejectedCases) &&
    q.fixtureSelfCheck.rejectedCases.length > 0 &&
    keysExact(q.policy, [
      'budgetsUsdt', 'candidateCapitalMultiplier', 'maxRunningShadowAccounts',
    ]) && q.policy.maxRunningShadowAccounts === 1 &&
      q.policy.budgetsUsdt === 200 && q.policy.candidateCapitalMultiplier === 0 &&
    Array.isArray(q.moduleConsolidation) && q.moduleConsolidation.length > 0 &&
    q.moduleConsolidation.every(item => keysExact(item, [
      'destination', 'module', 'preserveHistory',
    ]) && text(item.module) && text(item.destination) && item.preserveHistory === true)
}

function validQ65(q, evidenceIds) {
  return keysExact(q, [
    'fixtureScenarios', 'policy', 'serverCurrent', 'status',
  ]) && text(q.status) && q.serverCurrent === null &&
    keysExact(q.policy, [
      'legacyDeadlineBeijing', 'legacyDeadlineUtc', 'legacyIsolation', 'maxRenewals',
      'reviewIntervalDays',
    ]) && q.policy.reviewIntervalDays === 90 &&
      q.policy.legacyDeadlineUtc === '2027-06-13T00:00:00Z' &&
      q.policy.legacyDeadlineBeijing === '2027-06-13T08:00:00+08:00' &&
      q.policy.legacyIsolation === true &&
      positiveCount(q.policy.maxRenewals) &&
    Array.isArray(q.fixtureScenarios) && q.fixtureScenarios.length > 0 &&
    q.fixtureScenarios.every(item => keysExact(item, [
      'actualDecision', 'expectedDecision', 'key', 'passed',
    ]) && text(item.key) && text(item.expectedDecision) &&
      item.actualDecision === item.expectedDecision && item.passed === true)
}

function validQ66(q, evidenceIds) {
  const policyKeys = [
    'checkpointRequired', 'dedupeRequired', 'heavyConcurrency', 'limits',
    'lowPriorityPause', 'lowPriorityRanks', 'rateLimitPerMinute', 'rateLimitRequired',
    'timeoutsSeconds',
  ]
  return keysExact(q, [
    'fixtureCases', 'fixturePassed', 'policy', 'priorities', 'serverCurrent', 'status',
  ]) && text(q.status) && q.serverCurrent === null &&
    q.fixturePassed === true &&
    Array.isArray(q.priorities) && q.priorities.length === 5 &&
    q.priorities.every((item, index) => keysExact(item, ['key', 'label', 'rank']) &&
      item.rank === index + 1 && text(item.key) && text(item.label)) &&
    keysExact(q.policy, policyKeys) && q.policy.heavyConcurrency === 1 &&
      q.policy.checkpointRequired === true && q.policy.dedupeRequired === true &&
      q.policy.rateLimitRequired === true && q.policy.lowPriorityPause === true &&
      positiveCount(q.policy.rateLimitPerMinute) &&
      exact(q.policy.lowPriorityRanks, [3, 4, 5]) &&
      isObject(q.policy.limits) && Object.keys(q.policy.limits).length > 0 &&
      isObject(q.policy.timeoutsSeconds) && Object.keys(q.policy.timeoutsSeconds).length > 0 &&
    Array.isArray(q.fixtureCases) && q.fixtureCases.length > 0 &&
    q.fixtureCases.every(item => keysExact(item, ['allowed', 'key', 'reason']) &&
      boolean(item.allowed) && text(item.key) && text(item.reason))
}

function validQ67(q, evidenceIds) {
  const action = item => keysExact(item, ['key', 'label']) && text(item.key) && text(item.label)
  return keysExact(q, [
    'allowedActions', 'deterministicFallback', 'fixtureAttempts', 'prohibitedActions',
    'serverCurrent', 'status',
  ]) && text(q.status) && q.serverCurrent === null &&
    Array.isArray(q.allowedActions) && q.allowedActions.length > 0 &&
    q.allowedActions.every(action) && Array.isArray(q.prohibitedActions) &&
    q.prohibitedActions.length > 0 && q.prohibitedActions.every(action) &&
    keysExact(q.deterministicFallback, [
      'aiRequiredForRules', 'fallbackAction', 'passed', 'riskEngineContinues', 'rulesContinue',
    ]) && q.deterministicFallback.aiRequiredForRules === false &&
      q.deterministicFallback.rulesContinue === true &&
      q.deterministicFallback.riskEngineContinues === true &&
      text(q.deterministicFallback.fallbackAction) &&
      q.deterministicFallback.passed === true &&
    Array.isArray(q.fixtureAttempts) && q.fixtureAttempts.length > 0 &&
    q.fixtureAttempts.every(item => keysExact(item, ['action', 'allowed', 'reason']) &&
      text(item.action) && boolean(item.allowed) && text(item.reason))
}

function validQ68(q, evidenceIds) {
  const faultKeys = [
    'marketDisconnect', 'missingCandles', 'orderTimeout', 'leverageMismatch', 'positionMismatch',
    'aiUnavailable', 'researchCrash', 'serverRestart', 'backupFailure', 'drawdownBreach',
  ]
  return keysExact(q, ['faultCases', 'fixturePassed', 'serverCurrent', 'status']) &&
    text(q.status) && q.fixturePassed === true && q.serverCurrent === null &&
    Array.isArray(q.faultCases) && q.faultCases.length === 10 &&
    exact(q.faultCases.map(item => item?.key), faultKeys) &&
    q.faultCases.every(item => keysExact(item, failureKeys) && text(item.key) &&
      text(item.label) && stringsUnique(item.requiredActions) && item.requiredActions.length > 0 &&
      stringsUnique(item.actionsTaken) && exact(item.actionsTaken, item.requiredActions) &&
      isObject(item.details) && Object.keys(item.details).length > 0 &&
      isObject(item.fixtureState) && Object.keys(item.fixtureState).length > 0 &&
      text(item.newRiskPolicy) && item.reduceRiskAllowed === true && item.failClosed === true &&
      boolean(item.newRiskAllowed) && item.newRiskAllowed === (item.key === 'aiUnavailable'))
}
function validQ69(q, evidenceIds) {
  return keysExact(q, [
    'fixtureSelfCheck', 'orderedChecklist', 'rollbackPolicy', 'serverCurrent', 'status',
  ]) && text(q.status) && q.serverCurrent === null &&
    Array.isArray(q.orderedChecklist) && q.orderedChecklist.length === 12 &&
    q.orderedChecklist.every((item, index) => keysExact(item, releaseStepKeys) &&
      item.order === index + 1 && item.key === releaseStepOrder[index] && text(item.label) &&
      text(item.requiredEvidence) &&
      item.serverStatus === 'UNKNOWN' && item.completed === false) &&
    keysExact(q.rollbackPolicy, [
      'applicationRollbackPreservingNewLedgerAllowed', 'oldDatabaseRestoreAfterNewFillAllowed',
      'requiresNoActiveWriters', 'requiresSchemaCompatibility', 'serverCurrent',
      'serverExecutionAuthorized',
    ]) && q.rollbackPolicy.oldDatabaseRestoreAfterNewFillAllowed === false &&
    q.rollbackPolicy.applicationRollbackPreservingNewLedgerAllowed === true &&
    q.rollbackPolicy.requiresSchemaCompatibility === true &&
    q.rollbackPolicy.requiresNoActiveWriters === true &&
    q.rollbackPolicy.serverExecutionAuthorized === false &&
    q.rollbackPolicy.serverCurrent === null &&
    keysExact(q.fixtureSelfCheck, [
      'applicationRollbackPreservingLedgerAllowed', 'completeChecklistAllowed',
      'newFillOldDbRestoreRejected', 'provenance', 'reorderedChecklistRejected',
    ]) && text(q.fixtureSelfCheck.provenance) &&
      q.fixtureSelfCheck.completeChecklistAllowed === true &&
      q.fixtureSelfCheck.reorderedChecklistRejected === true &&
      q.fixtureSelfCheck.newFillOldDbRestoreRejected === true &&
      q.fixtureSelfCheck.applicationRollbackPreservingLedgerAllowed === true
}

function validQ70(q, evidenceIds) {
  if (!keysExact(q, [
    'acceptanceGate', 'acceptedRows', 'criterionCount', 'criteriaDefinitions', 'itemCount',
    'matrix', 'status',
  ]) || q.status !== 'NOT_ACCEPTED' || q.itemCount !== 30 || q.criterionCount !== 7 ||
      q.acceptedRows !== 0 || !Array.isArray(q.criteriaDefinitions) ||
      q.criteriaDefinitions.length !== 7 ||
      !q.criteriaDefinitions.every(item => keysExact(item, ['key', 'label']) &&
        text(item.key) && text(item.label)) ||
      !exact(q.criteriaDefinitions.map(item => item.key), q70CriteriaKeys) ||
      !stringsUnique(q.criteriaDefinitions.map(item => item.key)) ||
      !Array.isArray(q.matrix) || q.matrix.length !== 30) return false
  const definitionKeys = q.criteriaDefinitions.map(item => item.key)
  if (!definitionKeys.some(key => /server/i.test(key))) return false
  const cells = []
  const cellKeysWithMissing = [...q70CellKeys, 'missingEvidenceIds']
  for (let index = 0; index < q.matrix.length; index += 1) {
    const row = q.matrix[index]
    const category = ['tradingCore', 'profitResearch', 'pagesAndOperations'][Math.floor(index / 10)]
    const rowIndex = index % 10 + 1
    const prefix = { tradingCore: 'TC', profitResearch: 'PR', pagesAndOperations: 'PO' }[category]
    if (!isObject(row) || !keysExact(row, [
      'accepted', 'category', 'categoryLabel', 'criteria', 'id', 'index', 'label',
      'passedCriteria', 'supportingEvidenceIds', 'unfinished', 'unfinishedCriteria',
    ]) || row.category !== category || !text(row.categoryLabel) ||
        row.index !== rowIndex || row.id !== `${prefix}-${String(rowIndex).padStart(2, '0')}` ||
        !text(row.label) || !keysExact(row.criteria, definitionKeys) || !strings(row.unfinished) ||
        row.unfinished.length === 0 || !count(row.passedCriteria) ||
        row.accepted !== (row.passedCriteria === 7) ||
        !stringsUnique(row.supportingEvidenceIds) || row.supportingEvidenceIds.length === 0 ||
        !validEvidenceRefs(row.supportingEvidenceIds, evidenceIds)) return false
    const failedKeys = definitionKeys.filter(key => row.criteria[key]?.passed === false)
    if (!exact(row.unfinishedCriteria, failedKeys) ||
        !exact(row.unfinished, failedKeys.map(key => row.criteria[key]?.note))) return false
    for (const key of definitionKeys) {
      const cell = row.criteria[key]
      if (!(keysExact(cell, q70CellKeys) || keysExact(cell, cellKeysWithMissing)) ||
          !text(cell.note) || !statuses.includes(cell.status) || !boolean(cell.passed) ||
          !Object.hasOwn(evidenceKinds, cell.evidenceKind) ||
          cell.evidenceLevel !== evidenceKinds[cell.evidenceKind] ||
          !validEvidenceRefs(cell.evidenceIds, evidenceIds) || cell.evidenceIds.length === 0 ||
          cell.passed !== (cell.status === 'PASS')) return false
      if (cell.passed) {
        if (Object.hasOwn(cell, 'missingEvidenceIds')) return false
      } else if (!stringsUnique(cell.missingEvidenceIds) || cell.missingEvidenceIds.length === 0) {
        return false
      }
      if (/server/i.test(key) && (cell.passed !== false || cell.status === 'PASS')) return false
      cells.push(cell)
    }
    if (row.passedCriteria !== definitionKeys.filter(key => row.criteria[key].passed).length ||
        row.criteria.unfinishedDisclosure?.passed !== true) return false
  }
  return keysExact(q.acceptanceGate, [
    'acceptedRows', 'allRowsAccepted', 'reason',
  ]) && q.acceptanceGate.acceptedRows === 0 &&
    q.acceptanceGate.allRowsAccepted === false && text(q.acceptanceGate.reason) &&
    cells.filter(cell => cell.passed).length > 0
}
function validQ71(q, evidenceIds) {
  return keysExact(q, [
    'archiveImmutabilityFixture', 'dispositions', 'gates', 'historicalStatus',
    'serverCurrent', 'status',
  ]) && q.status === 'historical_status_only_server_current_unknown' &&
    q.serverCurrent === null && Array.isArray(q.dispositions) &&
    q.dispositions.length === 8 &&
    q.dispositions.every(item => keysExact(item, q71DispositionKeys) &&
      text(item.id) && text(item.accountOrPlan) && text(item.finalDisposition) &&
      item.serverCurrent === null) &&
    stringsUnique(q.dispositions.map(item => item.id)) &&
    Array.isArray(q.gates) && q.gates.length === 4 &&
    exact(q.gates.map(item => item?.key), [
      'deployment', 'dataIntegrity', 'riskControl', 'ledgerConsistency',
    ]) && q.gates.every(item => keysExact(item, q71GateKeys) &&
      item.serverStatus === 'UNKNOWN' && item.passed === false &&
      validEvidenceRefs(item.evidenceIds, evidenceIds) && item.evidenceIds.length > 0) &&
    keysExact(q.historicalStatus, [
      'evidenceLevel', 'recordedArchivedAccounts', 'recordedComplete',
      'recordedFrozenFiles', 'serverCurrent',
    ]) && q.historicalStatus.recordedComplete === true &&
    q.historicalStatus.recordedArchivedAccounts === 7 &&
    q.historicalStatus.recordedFrozenFiles === 91 &&
    q.historicalStatus.evidenceLevel === 'cached_historical' &&
    q.historicalStatus.serverCurrent === null &&
    keysExact(q.archiveImmutabilityFixture, q71ArchiveKeys) &&
    text(q.archiveImmutabilityFixture.provenance) &&
    positiveCount(q.archiveImmutabilityFixture.fileCount) &&
    hash(q.archiveImmutabilityFixture.manifestSha256) &&
    q.archiveImmutabilityFixture.unchangedAccepted === true &&
    q.archiveImmutabilityFixture.mutationRejected === true &&
    q.archiveImmutabilityFixture.missingFileRejected === true &&
    q.archiveImmutabilityFixture.extraFileRejected === true
}

function collectEvidenceIds(value, refs = []) {
  if (value === null || typeof value !== 'object') return refs
  if (Array.isArray(value)) {
    value.forEach(item => collectEvidenceIds(item, refs))
    return refs
  }
  for (const [key, item] of Object.entries(value)) {
    if (key === 'evidenceIds' && Array.isArray(item)) refs.push(...item)
    if (key === 'evidenceId' && typeof item === 'string') refs.push(item)
    if (key !== 'evidenceIds' && key !== 'evidenceId') collectEvidenceIds(item, refs)
  }
  return refs
}

function validSections(report, evidenceIds) {
  return validQ59(report.q59StagedDelivery, evidenceIds) &&
    validQ60(report.q60UnifiedSimulation, evidenceIds) &&
    validQ61(report.q61ProfitabilityGates, evidenceIds) &&
    validQ62(report.q62SeparateAcceptance, evidenceIds) &&
    validQ63(report.q63TieredSimulation, evidenceIds) &&
    validQ64(report.q64SingleShadow, evidenceIds) &&
    validQ65(report.q65Lifecycle, evidenceIds) &&
    validQ66(report.q66ResourceScheduling, evidenceIds) &&
    validQ67(report.q67AiIsolation, evidenceIds) &&
    validQ68(report.q68FaultRecovery, evidenceIds) &&
    validQ69(report.q69ReleaseRollback, evidenceIds) &&
    validQ70(report.q70FinalAcceptance, evidenceIds) &&
    validQ71(report.q71Migration, evidenceIds)
}

function validMetadata(report) {
  const rootKeys = [
    'blockers', 'connectionAttemptedByRunner', 'data', 'evidenceRegistry', 'fingerprint', 'id',
    'limitations', 'manifest', 'mode', 'permissions', 'productionAcceptance', 'promotion',
    'q59StagedDelivery', 'q60UnifiedSimulation', 'q61ProfitabilityGates', 'q62SeparateAcceptance',
    'q63TieredSimulation', 'q64SingleShadow', 'q65Lifecycle', 'q66ResourceScheduling',
    'q67AiIsolation', 'q68FaultRecovery', 'q69ReleaseRollback', 'q70FinalAcceptance',
    'q71Migration', 'readiness', 'realTradingAuthorized', 'round', 'schemaVersion',
    'serverVerification', 'summary', 'version',
  ]
  return keysExact(report, rootKeys) && report.schemaVersion === 'V12.6-round6-1' &&
    report.version === 'V12.6' && report.round === 6 && report.mode === 'offline' &&
    report.promotion === false && report.productionAcceptance === false &&
    report.realTradingAuthorized === false && report.connectionAttemptedByRunner === false &&
    validPermissionSet(report.permissions) && validServerVerification(report.serverVerification) &&
    hash(report.id) && report.id === report.fingerprint &&
    report.manifest === `round6/runs/${report.id}/manifest.json` &&
    strings(report.limitations) && report.limitations.length > 0 &&
    isObject(report.data) && isObject(report.summary)
}

function validData(report) {
  const data = report.data
  if (!keysExact(data, dataKeys) ||
      data.sourceMode !== 'offline_local_snapshot_and_deterministic_fixtures' ||
      !iso(data.reportAsOf) ||
      ![
        'aiProviderAccessAttempted', 'databaseAccessAttempted', 'liveTradingAttempted',
        'migrationExecutionAttempted', 'networkAccessAttempted', 'recoveryExecutionAttempted',
        'releaseExecutionAttempted', 'rollbackExecutionAttempted', 'serverAccessAttempted',
      ].every(key => data[key] === false) ||
      !keysExact(data.serverVerification, ['current', 'status']) ||
      data.serverVerification.status !== 'UNKNOWN' || data.serverVerification.current !== null ||
      !keysExact(data.upstream, ['round4', 'round5']) ||
      !['round4', 'round5'].every(key => keysExact(data.upstream[key], upstreamKeys) &&
        text(data.upstream[key].path) && hash(data.upstream[key].fileSha256) &&
        hash(data.upstream[key].id) && data.upstream[key].id === data.upstream[key].fingerprint &&
        text(data.upstream[key].schemaVersion) && text(data.upstream[key].version)) ||
      !keysExact(data.source, sourceKeys) || !hashMap(data.source) ||
      !isObject(data.selectedArtifacts) || Object.keys(data.selectedArtifacts).length === 0 ||
      !Object.entries(data.selectedArtifacts).every(([path, digest]) => text(path) && hash(digest)) ||
      !keysExact(data.fixtures, ['deterministic', 'provenance']) ||
      data.fixtures.deterministic !== true ||
      data.fixtures.provenance !== 'deterministic_offline_fixture_or_cached_local_evidence') {
    return false
  }
  return true
}

function validSummary(report) {
  const summary = report.summary
  if (!keysExact(summary, summaryKeys) || !text(summary.decision) ||
      summary.mode !== 'offline' || !validPermissionSet(summary.permissions) ||
      summary.promotion !== false || summary.productionAcceptance !== false ||
      summary.realTradingAuthorized !== false || summary.serverVerification !== 'UNKNOWN' ||
      !exact(summary.items, questions) || !count(summary.completedLocalModelCount) ||
      summary.completedLocalModelCount !== 13 ||
      !Array.isArray(summary.promoted) || summary.promoted.length !== 0 ||
      summary.offlineFixturesAreLiveEvidence !== false ||
      !isObject(summary.evidenceCounts) || Object.keys(summary.evidenceCounts).length === 0 ||
      !Object.values(summary.evidenceCounts).every(count) ||
      summary.openBlockerCount !== report.blockers.length ||
      summary.externalActionCount !== 0 ||
      !isObject(summary.keyResults) || Object.keys(summary.keyResults).length === 0) return false
  return true
}

function validUnsafe(report) {
  if (!validMetadata(report)) return false
  const registry = report.evidenceRegistry
  if (!validEvidenceRegistry(registry)) return false
  const evidenceIds = new Set(registry.map(item => item.id))
  if (!validReadiness(report.readiness, evidenceIds) ||
      !validBlockers(report.blockers, evidenceIds) ||
      !validSections(report, evidenceIds)) return false
  return validData(report) && validSummary(report) &&
    collectEvidenceIds(report).every(id => evidenceIds.has(id)) &&
    report.serverVerification.verified === false &&
    registry.every(item => item.supportsServerAcceptance === false) &&
    report.q70FinalAcceptance.acceptedRows === 0 &&
    report.readiness.acceptedGateCount === 0
}

export function validRoundSixReport(report) {
  try {
    return hasDenseArrays(report) && validUnsafe(report)
  } catch {
    return false
  }
}
