export const LIFECYCLE_STATES = [
  { id: 'RESEARCH', label: '研究' },
  { id: 'CANDIDATE', label: '候选' },
  { id: 'OBSERVING', label: '模拟观察' },
  { id: 'PAUSED', label: '暂停' },
  { id: 'PENDING_MANUAL_REVIEW', label: '待人工评审' },
  { id: 'RETIRED', label: '淘汰' },
]

export const STATE_LABELS = Object.fromEntries(LIFECYCLE_STATES.map(item => [item.id, item.label]))

export const TRANSITION_LABELS = {
  CANDIDATE: '提交候选',
  OBSERVING: '进入模拟观察',
  PENDING_MANUAL_REVIEW: '提交人工评审',
  PAUSED: '暂停',
  RETIRED: '淘汰',
  RESEARCH: '退回研究',
}

export const EVIDENCE_KINDS = [
  { id: 'RESEARCH', label: '研究检查', sourceHint: '研究作业 / 回测证据' },
  { id: 'OUT_OF_SAMPLE', label: '样本外验证', sourceHint: '样本外冻结版本' },
  { id: 'COST_STRESS', label: '成本压力', sourceHint: '成本压力研究结果' },
  { id: 'RISK_POLICY', label: '风险政策', sourceHint: '服务端风险政策证据' },
  { id: 'CANDIDATE_REVIEW', label: '候选复核', sourceHint: '候选复核证据' },
  { id: 'DEMO_RISK', label: '模拟风险准入', sourceHint: '模拟盘风险证据' },
  { id: 'OBSERVATION_MINIMUM', label: '模拟观察门槛', sourceHint: '第 29 项独立冻结验收' },
  { id: 'RECONCILIATION', label: '观察对账', sourceHint: '第 29 项独立冻结验收' },
]

export const EVIDENCE_SOURCES = [
  { id: 'RESEARCH_JOB', label: '正式研究作业' },
  { id: 'OOS_VERSION', label: '样本外冻结版本' },
  { id: 'FORWARD_OBSERVATION', label: '第 29 项冻结验收' },
]

export const EVIDENCE_KIND_LABELS = Object.fromEntries(EVIDENCE_KINDS.map(item => [item.id, item.label]))
export const EVIDENCE_SOURCE_LABELS = Object.fromEntries(EVIDENCE_SOURCES.map(item => [item.id, item.label]))

export function lifecycleStateLabel(state) {
  return STATE_LABELS[state] || state || '未知'
}

export function transitionLabel(target) {
  return TRANSITION_LABELS[target] || lifecycleStateLabel(target)
}

export function allowedTargets(lifecycle) {
  if (!lifecycle || !Array.isArray(lifecycle.allowedTargets)) return []
  return lifecycle.allowedTargets.filter(target => Object.hasOwn(STATE_LABELS, target))
}

export function lifecycleTone(state) {
  if (state === 'OBSERVING') return 'positive'
  if (state === 'RETIRED' || state === 'PAUSED') return 'negative'
  if (state === 'PENDING_MANUAL_REVIEW') return 'warning'
  return ''
}

export function readableEvent(event) {
  if (!event || typeof event !== 'object') return ''
  if (event.eventType === 'VERSION_CREATED') return `冻结版本 v${event.versionNo ?? '—'}`
  if (event.eventType === 'RESEARCH_BUDGET_RENEWED') return '研究预算续期（不改变生命周期，不是策略晋级）'
  const from = lifecycleStateLabel(event.fromState)
  const to = lifecycleStateLabel(event.toState)
  return `${from} → ${to}`
}

export function validLifecycleSnapshot(document) {
  if (!document || typeof document !== 'object') return false
  if (document.task !== 28 || typeof document.schemaVersion !== 'string') return false
  if (document.executionMode !== 'none' || !Array.isArray(document.versions)) return false
  if (!document.permissions || document.permissions.orders !== false ||
      document.permissions.live !== false || document.permissions.aiOverride !== false) return false
  if (!document.sideEffects || document.sideEffects.orderRequests !== 0 ||
      document.sideEffects.accountMutations !== 0 ||
      document.sideEffects.liveTradingEnabled !== false ||
      document.sideEffects.existingAccountStateChanged !== false) return false
  return document.versions.every(version => validVersion(version) &&
    validLifecycle(version.lifecycle))
}

export function validLifecycleDetail(document) {
  if (!document || typeof document !== 'object' || document.task !== 28) return false
  if (!validVersion(document.version) || !validLifecycle(document.lifecycle)) return false
  if (!Array.isArray(document.events) || !Array.isArray(document.budgetRenewals)) return false
  if (!Array.isArray(document.evidence) || !Array.isArray(document.manualReviews) ||
      !Array.isArray(document.riskBoundaries) || !Array.isArray(document.sessionBindings)) return false
  if (!Number.isInteger(document.boundSessionCount) || document.boundSessionCount < 0) return false
  if (!document.operationBoundary || document.operationBoundary.executionRequested !== false ||
      document.operationBoundary.accountMutation !== false ||
      document.operationBoundary.liveTradingEnabled !== false) return false
  if (document.evidence.some(item => !validEvidence(item))) return false
  if (document.manualReviews.some(item => !validManualReview(item))) return false
  if (document.riskBoundaries.some(item => !validRiskBoundary(item))) return false
  if (document.sessionBindings.some(item => !validSessionBinding(item))) return false
  return document.events.every(event => event && typeof event.eventId === 'string' &&
    typeof event.actor === 'string' && typeof event.reason === 'string' &&
    Number.isInteger(event.toRevision) && event.toRevision >= 0)
}

function validVersion(version) {
  if (!version || typeof version !== 'object') return false
  if (typeof version.versionId !== 'string' || typeof version.strategyKey !== 'string' ||
      !Number.isInteger(version.versionNo) || version.versionNo < 1 ||
      typeof version.displayName !== 'string' || typeof version.contentDigest !== 'string' ||
      !/^[a-f0-9]{64}$/i.test(version.contentDigest) || version.immutable !== true) return false
  if (!version.admissionCriteria || typeof version.admissionCriteria !== 'object' ||
      version.admissionCriteria.livePromotionProhibited !== true) return false
  return true
}

function validLifecycle(lifecycle) {
  if (!lifecycle || typeof lifecycle !== 'object' ||
      !Object.hasOwn(STATE_LABELS, lifecycle.state) ||
      !Number.isInteger(lifecycle.revision) || lifecycle.revision < 0 ||
      typeof lifecycle.newRiskAllowed !== 'boolean' ||
      !Array.isArray(lifecycle.allowedTargets)) return false
  return lifecycle.allowedTargets.every(target => Object.hasOwn(STATE_LABELS, target))
}

export function validEvidence(item) {
  if (!item || typeof item !== 'object') return false
  if (item.passed !== undefined || item.machineVerdict !== undefined) return false
  if (typeof item.evidenceId !== 'string' || !/^[0-9a-f-]{36}$/i.test(item.evidenceId)) return false
  if (!Object.hasOwn(EVIDENCE_KIND_LABELS, item.kind)) return false
  if (!Object.hasOwn(EVIDENCE_SOURCE_LABELS, item.sourceType)) return false
  if (typeof item.sourceId !== 'string' || !item.sourceId || typeof item.sourceVersion !== 'string') return false
  if (typeof item.accountId !== 'string' || !item.accountId) return false
  if (typeof item.sessionId !== 'string') return false
  if (item.verdict !== 'PASSED' && item.verdict !== 'FAILED') return false
  if (typeof item.issuedAt !== 'string' || typeof item.expiresAt !== 'string') return false
  if (![item.dataSnapshotDigest, item.evidenceDigest].every(value => typeof value === 'string' && /^[a-f0-9]{64}$/i.test(value))) return false
  if (!item.dataSnapshot || typeof item.dataSnapshot !== 'object') return false
  return true
}

export function evidenceExpired(item, now = Date.now()) {
  const time = Date.parse(item?.expiresAt)
  return !Number.isFinite(time) || time <= now || item?.expired === true
}

export function validManualReview(item) {
  if (!item || typeof item !== 'object') return false
  return typeof item.reviewId === 'string' && typeof item.reviewer === 'string' && item.reviewer.length > 0 &&
    typeof item.reason === 'string' && item.reason.length >= 4 &&
    typeof item.confirmedVersionId === 'string' && item.confirmedVersionId.length > 0 &&
    typeof item.contentDigest === 'string' && /^[a-f0-9]{64}$/i.test(item.contentDigest) &&
    (item.decision === 'APPROVE' || item.decision === 'REJECT')
}

function validRiskBoundary(item) {
  return item && typeof item === 'object' && typeof item.boundaryId === 'string' &&
    typeof item.versionId === 'string' && typeof item.sessionId === 'string' &&
    Number.isInteger(item.effectiveRevision) && item.effectiveRevision >= 0 &&
    typeof item.riskBlocked === 'boolean' && typeof item.actor === 'string' &&
    typeof item.reason === 'string' && typeof item.status === 'string'
}

function validSessionBinding(item) {
  return item && typeof item === 'object' && typeof item.sessionId === 'string' &&
    typeof item.accountId === 'string' && typeof item.versionId === 'string' &&
    typeof item.bindingStatus === 'string' && typeof item.managementClass === 'string' &&
    (item.bindingDigest == null || /^[a-f0-9]{64}$/i.test(item.bindingDigest))
}

export function validLifecycleResponse(document) {
  return validLifecycleSnapshot(document) || validLifecycleDetail(document)
}
