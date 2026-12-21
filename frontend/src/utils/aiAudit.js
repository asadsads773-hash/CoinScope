const money = value => {
  if (value === null || value === undefined || value === '') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

const text = (...values) => {
  for (const value of values) {
    if (typeof value === 'string' && value.trim()) return value.trim()
  }
  return null
}

const COST_REASON = Object.freeze({
  ABNORMAL_USAGE: '供应商用量异常',
  AI_TIMEOUT_OUTCOME_UNKNOWN: '调用超时，结果未知',
  AI_TRANSPORT_OUTCOME_UNKNOWN: '通信中断，结果未知',
  DAILY_LIMIT_EXCEEDED: '供应商日额度限制',
  MONTHLY_LIMIT_EXCEEDED: '供应商月额度限制',
  OUTCOME_UNKNOWN: '调用结果未知',
  OVER_RESERVATION: '实际费用超过预留上限',
  PROVIDER_QUOTA_EXHAUSTED: '供应商配额已用尽',
})

function recoveryStateOf(value) {
  return text(value?.recoveryState, value?.recovery?.state)
}

function isRecoveryUnknown(state) {
  return !!state && /(?:UNKNOWN|DISPATCHED|RECOVER)/i.test(state)
}

function costReasonOf(value, cost, recoveryState) {
  const explicit = text(cost?.reason, cost?.costReason, value?.costReason)
  if (explicit) return explicit
  if (isRecoveryUnknown(recoveryState)) return '崩溃恢复结果未知'
  const code = text(cost?.errorCode, cost?.code, value?.errorCode, value?.code)
  if (!code) return null
  return COST_REASON[code] ? `${COST_REASON[code]}（${code}）` : code
}

export function accountingStates(value) {
  if (!value || typeof value !== 'object') return []
  const signatures = [
    value.status, value.errorCode, value.recoveryState, value.recovery?.state,
    value.cost?.status, value.cost?.errorCode, value.cost?.code,
    value.accounting?.status, value.budget?.circuitReason,
  ].filter(entry => typeof entry === 'string').join(' ').toUpperCase()
  const states = []
  const add = state => {
    if (!states.includes(state)) states.push(state)
  }
  if (value.circuitOpen === true || value.paidSchedulingDisabled === true
      || value.cost?.circuitOpen === true || value.budget?.circuitOpen === true
      || /(?:CIRCUIT_OPEN|PAID_SCHEDULING_DISABLED)/.test(signatures)) {
    add('付费调度已熔断')
  }
  if (value.overReservation === true || value.overReserved === true
      || value.cost?.overReservation === true
      || /(?:OVER_RESERV|OVER_SPEND|COST_LIMIT_EXCEEDED)/.test(signatures)) {
    add('超预留：费用超过预留上限')
  }
  if (value.quotaLimited === true || value.cost?.quotaLimited === true
      || /(?:PROVIDER_QUOTA|QUOTA_EXHAUSTED|DAILY_LIMIT|MONTHLY_LIMIT|RATE_LIMIT)/.test(signatures)) {
    add('供应商配额限制')
  }
  if (isRecoveryUnknown(recoveryStateOf(value))) add('崩溃恢复结果未知')
  return states
}

export function formatUsd(value) {
  const number = money(value)
  if (number === null) return '未知'
  return new Intl.NumberFormat('zh-CN', {
    style: 'currency', currency: 'USD', minimumFractionDigits: 2, maximumFractionDigits: 4,
  }).format(number)
}

export function costLabel(cost) {
  if (cost?.status === 'REJECTED') return '未扣费（预算拒绝）'
  if (cost?.status === 'ZERO' && money(cost.amountUsd) === 0) return '未扣费'
  if (!cost || cost.status === 'UNKNOWN' || money(cost.amountUsd) === null) {
    const recovery = recoveryStateOf(cost)
    const reason = costReasonOf(cost, cost, recovery)
    return reason ? `费用未知：${reason}` : '费用未知：原因未提供，按预留上限占用'
  }
  return formatUsd(cost.amountUsd)
}

export function budgetSummary(value) {
  const limit = money(value?.limitUsd)
  const committed = money(value?.committedUsd)
  const reserved = money(value?.reservedUsd)
  const available = money(value?.availableUsd)
  if ([limit, committed, reserved, available].some(entry => entry === null)) return null
  return {
    month: typeof value.month === 'string' ? value.month : '未知月份',
    timezone: value.timezone === 'UTC' ? 'UTC' : value.timezone || 'UTC',
    currency: value.currency === 'USD' ? 'USD' : 'USD',
    limit,
    committed,
    reserved,
    available,
    maxCallCost: money(value.maxCallCostUsd),
    paidCallsDisabled: value.paidCallsDisabled === true || limit <= 0,
    circuitOpen: value.circuitOpen === true || value.paidSchedulingDisabled === true
      || value.scheduling?.circuitOpen === true,
    circuitReason: text(value.circuitReason, value.scheduling?.circuitReason, value.scheduling?.reason),
    overBudget: value.overBudget === true,
  }
}

export function requestMeta(data) {
  if (!data || typeof data !== 'object') return null
  const usage = data.usage || {}
  const current = data.currentCall && typeof data.currentCall === 'object' ? data.currentCall : {}
  const requestId = text(data.requestId, current.requestId)
  const status = text(data.status, current.status) || 'UNKNOWN'
  const sourceRequestId = text(data.sourceRequestId, current.sourceRequestId)
  const recoveryState = recoveryStateOf(data)
  const rawCost = data.cost && typeof data.cost === 'object' ? data.cost : {}
  const costStatus = text(rawCost.status, data.costStatus) || 'UNKNOWN'
  const amountUsd = rawCost.amountUsd !== undefined
    ? rawCost.amountUsd : rawCost.costUsd !== undefined ? rawCost.costUsd : data.costUsd
  const costReason = costReasonOf(data, { ...rawCost, status: costStatus, amountUsd }, recoveryState)
  const normalizedCost = { ...rawCost, status: costStatus, amountUsd, reason: costReason, recoveryState }
  const accounting = accountingStates({ ...data, status, errorCode: data.errorCode || rawCost.errorCode, recoveryState, cost: normalizedCost })
  const cacheHit = current.cacheHit === true || data.cacheHit === true
  const degraded = current.degraded === true || data.degraded === true
  const replayed = current.replayed === true || data.replayed === true
  return {
    requestId,
    status,
    cacheHit,
    degraded,
    replayed,
    sourceRequestId,
    currentCall: {
      requestId,
      status,
      cacheHit,
      degraded,
      replayed,
      result: text(current.result, current.text, data.text),
    },
    cost: costLabel(normalizedCost),
    costReason,
    recoveryState,
    accountingStates: accounting,
    circuitOpen: accounting.includes('付费调度已熔断'),
    usage: {
      input: money(usage.inputTokens),
      output: money(usage.outputTokens),
      total: money(usage.totalTokens),
    },
  }
}

export function auditRows(payload) {
  if (!Array.isArray(payload?.requests)) return []
  return payload.requests.map(item => {
    const requestId = text(item.requestId)
    const status = text(item.status) || 'UNKNOWN'
    const recoveryState = recoveryStateOf(item)
    const rawCost = item.cost && typeof item.cost === 'object' ? item.cost : {}
    const costStatus = text(rawCost.status, item.costStatus) || 'UNKNOWN'
    const amountUsd = rawCost.amountUsd !== undefined
      ? rawCost.amountUsd : rawCost.costUsd !== undefined ? rawCost.costUsd : item.costUsd
    const costReason = costReasonOf(item, { ...rawCost, status: costStatus, amountUsd }, recoveryState)
    const normalizedCost = { ...rawCost, status: costStatus, amountUsd, reason: costReason, recoveryState }
    const cacheHit = item.cacheHit === true
    const degraded = item.degraded === true
    const sourceRequestId = text(item.sourceRequestId)
    const resultPreview = typeof item.resultPreview === 'string' ? item.resultPreview : ''
    const accounting = accountingStates({
      ...item,
      status,
      errorCode: item.errorCode || rawCost.errorCode,
      recoveryState,
      cost: normalizedCost,
      budget: item.budget || payload.budget,
    })
    return {
      requestId,
      action: item.action,
      model: item.model,
      status,
      createdAt: item.createdAt,
      cost: costLabel(normalizedCost),
      costReason,
      recoveryState,
      accountingStates: accounting,
      circuitOpen: accounting.includes('付费调度已熔断'),
      usageTotal: money(item.usage?.totalTokens),
      cacheHit,
      degraded,
      errorCode: item.errorCode || null,
      sourceRequestId,
      currentCall: {
        requestId,
        status,
        cacheHit,
        degraded,
        resultPreview,
      },
      inputPreview: typeof item.inputPreview === 'string' ? item.inputPreview : '',
      resultPreview,
    }
  })
}

export function clipText(value, limit = 260) {
  if (typeof value !== 'string') return ''
  return value.length <= limit ? value : value.slice(0, limit) + '…'
}

export function newIdempotencyKey(prefix = 'ai') {
  const suffix = globalThis.crypto?.randomUUID?.()
    || `${Date.now()}-${Math.random().toString(16).slice(2)}`
  return `${prefix}-${suffix}`.slice(0, 128)
}
