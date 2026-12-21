export const riskStatusLabels = {
  READY: '已核对',
  UNKNOWN: '数据未知',
  BLOCKED: '已阻断',
}

export const alertStatusLabels = {
  ACTIVE: '活动',
  ACKNOWLEDGED: '已确认',
  RESOLVED: '已恢复',
}

export const alertSeverityLabels = {
  critical: '紧急',
  important: '重要',
  info: '提示',
}

export function normalizeAlertSeverity(value) {
  const severity = String(value || '').toUpperCase()
  if (severity === 'CRITICAL') return 'critical'
  if (['ERROR', 'WARNING', 'IMPORTANT'].includes(severity)) return 'important'
  return 'info'
}

export const safetyOrderStatusLabels = {
  SIMULATED: '模拟请求',
  SUBMITTING: '提交中',
  UNKNOWN: '状态未知',
  NEEDS_RECONCILIATION: '待核对',
  NOTTRADED: '未成交',
  PARTTRADED: '部分成交',
  ALLTRADED: '已成交',
  CANCELLED: '已撤单',
  REJECTED: '已拒绝',
  TIMEOUT: '回执超时',
}

export const safetyOrderProcessingStatuses = ['SUBMITTING', 'SUBMITTED', 'UNKNOWN', 'NOTTRADED', 'PARTTRADED']

export function isProcessingOrderStatus(status) {
  return safetyOrderProcessingStatuses.includes(status)
}

const environment = real => real ? 'REAL' : 'DEMO'
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const timestamp = value => Number.isFinite(typeof value === 'number' ? value : Date.parse(value))
const finiteOrNull = value => value === null || value === undefined || Number.isFinite(Number(value))
const textOrNull = value => value === null || value === undefined || typeof value === 'string'

export function isRiskSnapshot(data, real) {
  return data?.environment === environment(real)
    && typeof data?.accountId === 'string'
    && timestamp(data?.at)
    && Object.hasOwn(riskStatusLabels, data?.status)
    && typeof data?.newRiskAllowed === 'boolean'
    && object(data?.protection)
    && object(data?.account)
    && object(data?.exposure)
    && object(data?.budget)
    && object(data?.freshness)
    && object(data?.reconciliation)
    && Array.isArray(data?.reconciliation?.mismatched)
    && Array.isArray(data?.blockers)
    && data.blockers.every(item => typeof item?.code === 'string' && typeof item?.message === 'string')
    && ['equity', 'available', 'frozen', 'unrealizedPnl', 'occupiedUsdt', 'availableBufferRatio']
      .every(key => finiteOrNull(data.account[key]))
    && ['positionGrossUsdt', 'pendingOpeningUsdt', 'pendingReduceOnlyUsdt', 'grossRiskUsdt', 'netUsdt']
      .every(key => finiteOrNull(data.exposure[key]))
    && ['limitUsdt', 'remainingUsdt', 'usageRatio', 'minimumAvailableBufferUsdt']
      .every(key => finiteOrNull(data.budget[key]))
}

export function isAlertEnvelope(data, real) {
  return data?.environment === environment(real)
    && timestamp(data?.at)
    && Array.isArray(data?.items)
    && Number.isFinite(Number(data?.total))
    && typeof data?.truncated === 'boolean'
    && data.items.every(alert =>
      (typeof alert?.id === 'number' || typeof alert?.id === 'string')
      && String(alert?.id).length > 0
      && typeof alert?.fingerprint === 'string'
      && typeof alert?.code === 'string'
      && ['CRITICAL', 'ERROR', 'WARNING', 'IMPORTANT', 'INFO', 'critical', 'important', 'info'].includes(alert?.severity)
      && Object.hasOwn(alertStatusLabels, alert?.status)
      && timestamp(alert?.triggeredAt)
      && timestamp(alert?.lastSeenAt)
      && Number.isFinite(Number(alert?.occurrenceCount))
      && typeof alert?.message === 'string')
}

export function isProtectionState(data, real) {
  return data?.environment === environment(real)
    && typeof data?.accountId === 'string'
    && typeof data?.active === 'boolean'
    && typeof data?.reduceOnlyAllowed === 'boolean'
    && textOrNull(data?.reason)
    && (data?.triggeredAt == null || timestamp(data.triggeredAt))
    && (data?.resumedAt == null || timestamp(data.resumedAt))
    && Array.isArray(data?.pendingReconciliation)
}

export function isProtectionPreview(data, real) {
  return typeof data?.previewId === 'string'
    && data?.environment === environment(real)
    && typeof data?.accountId === 'string'
    && timestamp(data?.createdAt)
    && timestamp(data?.expiresAt)
    && typeof data?.stateDigest === 'string'
    && typeof data?.reason === 'string'
    && Array.isArray(data?.affectedSessions)
    && Array.isArray(data?.openingOrders)
    && Array.isArray(data?.reduceOnlyOrders)
    && Array.isArray(data?.manualOrdersExcluded)
    && typeof data?.alreadyActive === 'boolean'
}

export function isOrdersEnvelope(data, real) {
  return data?.environment === environment(real)
    && timestamp(data?.at)
    && Array.isArray(data?.items)
    && data.items.every(order =>
      typeof order?.clientOrderId === 'string'
      && typeof order?.instId === 'string'
      && ['STRATEGY', 'MANUAL'].includes(order?.ownership)
      && Object.hasOwn(safetyOrderStatusLabels, order?.status)
      && typeof order?.direction === 'string'
      && (order?.events == null || Array.isArray(order.events)))
}

export function isEvidence(data, real, sessionId) {
  return data?.environment === environment(real)
    && data?.session?.sessionId === sessionId
    && typeof data?.session?.instId === 'string'
    && Array.isArray(data?.requestIds)
    && Array.isArray(data?.orders)
    && Array.isArray(data?.trades)
    && Array.isArray(data?.positions)
    && Array.isArray(data?.exitOrders)
    && object(data?.bills)
    && object(data?.evidenceIds)
    && ['requestIds', 'orderIds', 'tradeIds', 'billIds', 'exitOrderIds', 'exitTradeIds', 'fundingBillIds']
      .every(key => Array.isArray(data.evidenceIds[key]))
    && object(data?.identity)
    && typeof data.identity.matched === 'boolean'
    && Array.isArray(data.identity.mismatches)
    && object(data?.positionCheck)
    && typeof data.positionCheck.reconciled === 'boolean'
    && object(data?.closure)
    && typeof data.closure.complete === 'boolean'
    && Array.isArray(data.closure.pending)
    && object(data?.funding)
    && ['MISSING', 'NONE_OCCURRED', 'ATTRIBUTED'].includes(data.funding.status)
    && Array.isArray(data.funding.billIds)
    && typeof data?.complete === 'boolean'
    && typeof data?.evidenceComplete === 'boolean'
    && typeof data?.cycleComplete === 'boolean'
    && Array.isArray(data?.missing)
}

const closeDirections = ['LONG', 'SHORT', 'FLAT', 'UNKNOWN']
const closeStatuses = ['ACCEPTED', 'REJECTED', 'UNCONFIRMED']
const fillStatuses = ['PENDING', 'PARTIAL', 'FILLED', 'UNKNOWN']
const sameSet = (left, right) => left.size === right.size && [...left].every(value => right.has(value))

function isCloseOrder(order) {
  return object(order)
    && typeof order.clientOrderId === 'string'
    && typeof order.status === 'string'
    && textOrNull(order.direction)
    && finiteOrNull(order.volume)
    && finiteOrNull(order.traded)
}

export function isClosePreview(data, real, accountId, expectedSessionIds) {
  if (typeof data?.previewId !== 'string' || !data.previewId
      || data?.environment !== environment(real)
      || typeof data?.accountId !== 'string' || !data.accountId
      || typeof accountId !== 'string' || data.accountId !== accountId
      || !timestamp(data?.createdAt) || !timestamp(data?.expiresAt)
      || Number(data.expiresAt) <= Number(data.createdAt)
      || typeof data?.stateDigest !== 'string' || !data.stateDigest
      || !Array.isArray(data?.items) || !data.items.length
      || !Array.isArray(data?.selected)
      || !Array.isArray(data?.manualOrdersExcluded)
      || !Array.isArray(data?.manualPositionsExcluded)) return false
  const selected = data.selected.filter(value => typeof value === 'string')
  const itemIds = data.items.map(item => item?.sessionId)
  if (selected.length !== data.selected.length || !data.items.every(item => typeof item?.sessionId === 'string')
      || !sameSet(new Set(selected), new Set(itemIds))
      || data.scope !== (data.items.length === 1 ? 'SINGLE' : 'BATCH')) return false
  if (expectedSessionIds !== undefined) {
    if (!Array.isArray(expectedSessionIds) || expectedSessionIds.some(value => typeof value !== 'string')
        || !sameSet(new Set(expectedSessionIds), new Set(itemIds))) return false
  }
  return data.items.every(item =>
    typeof item?.sessionId === 'string' && typeof item?.strategyName === 'string'
    && typeof item?.instId === 'string' && typeof item?.bar === 'string' && typeof item?.status === 'string'
    && closeDirections.includes(item?.direction) && item?.reduceOnly === true
    && finiteOrNull(item?.managedPosition) && finiteOrNull(item?.closableVolume)
    && typeof item?.reconciliationStatus === 'string'
    && Array.isArray(item?.orders) && item.orders.every(isCloseOrder)
    && Array.isArray(item?.reduceOnlyOrders) && item.reduceOnlyOrders.every(isCloseOrder)
    && typeof item?.excluded === 'boolean' && textOrNull(item?.reason))
}

export function isCloseResult(data, real) {
  return data?.environment === environment(real)
    && Array.isArray(data?.accepted) && data.accepted.every(item => typeof item?.sessionId === 'string')
    && Array.isArray(data?.filled) && data.filled.every(item =>
      typeof item?.sessionId === 'string' && Number.isFinite(Number(item?.filledVolume))
      && fillStatuses.includes(item?.fillStatus))
    && Array.isArray(data?.unconfirmed) && data.unconfirmed.every(item => typeof item?.sessionId === 'string')
    && Array.isArray(data?.rejected) && data.rejected.every(item => typeof item?.sessionId === 'string')
    && typeof data?.complete === 'boolean'
    && Array.isArray(data?.items)
    && data.items.every(item =>
      typeof item?.sessionId === 'string' && closeStatuses.includes(item?.status)
      && closeDirections.includes(item?.direction) && item?.reduceOnly === true
      && finiteOrNull(item?.closableVolume) && Number.isFinite(Number(item?.filledVolume))
      && fillStatuses.includes(item?.fillStatus) && typeof item?.pendingReconcile === 'boolean')
}

export function protectionActive(state) {
  return state?.protection?.active === true || state?.active === true
}

export function safetyBlocked(state) {
  return state?.loaded === true
    && (state?.newRiskAllowed !== true || protectionActive(state))
}

export function riskStatusLabel(status) {
  return riskStatusLabels[status] || '未知'
}
