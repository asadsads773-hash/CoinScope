export const PRICE_BEHAVIOR_TASK_TYPE = 'PRICE_BEHAVIOR'
export const PRICE_BEHAVIOR_VERSION = 'price-behavior-v1'
export const PB_H4 = 14_400_000
export const PB_INPUT_BARS = 61
export const PB_MIN_HORIZON = 1
export const PB_MAX_HORIZON = 24

const isRecord = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const number = value => typeof value === 'number' && Number.isFinite(value)
const text = value => typeof value === 'string' && value.trim() !== ''

export const OUTCOMES = ['BREAKOUT', 'INVALIDATED', 'REVERSED', 'UNRESOLVED', 'PENDING', 'DATA_GAP', 'NO_SIGNAL', 'REJECTED', 'UNVERIFIED']
export const DIRECTIONS = ['LONG', 'SHORT', 'NONE']
export const TERMINAL_TASK_STATUSES = ['SUCCEEDED', 'FAILED', 'CANCELLED']

export function parseStatus(value) {
  if (!isRecord(value) || value.taskType !== PRICE_BEHAVIOR_TASK_TYPE) return null
  return {
    taskType: PRICE_BEHAVIOR_TASK_TYPE,
    readEnabled: value.readEnabled === true,
    runEnabled: value.runEnabled === true,
    scheduleEnabled: value.scheduleEnabled === true,
    typeEnabled: value.typeEnabled !== false,
    algorithmVersion: text(value.algorithmVersion) ? value.algorithmVersion : PRICE_BEHAVIOR_VERSION,
    zoneVersion: text(value.zoneVersion) ? value.zoneVersion : 'zones-v1',
    forwardBars: integer(value.forwardBars, 6, PB_MIN_HORIZON, PB_MAX_HORIZON),
    limits: {
      minHorizon: integer(value.limits?.minHorizon, PB_MIN_HORIZON, PB_MIN_HORIZON, PB_MAX_HORIZON),
      maxHorizon: integer(value.limits?.maxHorizon, PB_MAX_HORIZON, PB_MIN_HORIZON, PB_MAX_HORIZON),
      maxObservations: integer(value.limits?.maxObservations, 200, 1, 1000),
      maxRangeDays: integer(value.limits?.maxRangeDays, 31, 1, 366),
    },
    instruments: Array.isArray(value.instruments) ? value.instruments.filter(text) : [],
    typeSetting: parseTypeSetting(value.typeSetting),
  }
}

function parseTypeSetting(value) {
  if (!isRecord(value)) return null
  return {
    taskType: text(value.taskType) ? value.taskType : PRICE_BEHAVIOR_TASK_TYPE,
    enabled: value.enabled !== false,
    updatedBy: text(value.updatedBy) ? value.updatedBy : null,
    updatedAt: text(value.updatedAt) ? value.updatedAt : null,
  }
}

export function parseSummary(value) {
  if (!isRecord(value) || value.enabled !== true || !Array.isArray(value.markets)) return null
  const markets = []
  for (const market of value.markets) {
    if (!isRecord(market) || !text(market.instId) || !Array.isArray(market.directions)) return null
    const directions = []
    for (const direction of market.directions) {
      if (!isRecord(direction) || !DIRECTIONS.includes(direction.direction)) return null
      const performance = direction.performance && isRecord(direction.performance) ? direction.performance : {}
      directions.push({
        direction: direction.direction,
        triggered: integer(direction.triggered),
        breakout: integer(direction.breakout),
        invalidated: integer(direction.invalidated),
        reversed: integer(direction.reversed),
        unresolved: integer(direction.unresolved),
        pending: integer(direction.pending),
        dataGap: integer(direction.dataGap),
        pendingVerification: integer(direction.pendingVerification),
        overlapSkipped: integer(direction.overlapSkipped),
        rebuild: {
          matched: integer(direction.rebuild?.matched),
          mismatch: integer(direction.rebuild?.mismatch),
          unavailable: integer(direction.rebuild?.unavailable),
          unverified: integer(direction.rebuild?.unverified),
        },
        performance: {
          resolved: integer(performance.resolved),
          meanFavorableExcursion: optionalNumber(performance.meanFavorableExcursion),
          meanAdverseExcursion: optionalNumber(performance.meanAdverseExcursion),
          meanForwardReturn: optionalNumber(performance.meanForwardReturn),
        },
      })
    }
    markets.push({
      instId: market.instId,
      directions,
      noSignal: integer(market.noSignal),
      rejected: integer(market.rejected),
      pendingVerification: integer(market.pendingVerification),
      rejectedReasons: market.rejectedReasons && isRecord(market.rejectedReasons)
        ? Object.fromEntries(Object.entries(market.rejectedReasons).filter(([, count]) => number(count)))
        : {},
    })
  }
  return {
    enabled: true,
    from: text(value.from) ? value.from : null,
    to: text(value.to) ? value.to : null,
    horizonBars: integer(value.horizonBars, 6, PB_MIN_HORIZON, PB_MAX_HORIZON),
    algorithmVersion: text(value.algorithmVersion) ? value.algorithmVersion : PRICE_BEHAVIOR_VERSION,
    zoneVersion: text(value.zoneVersion) ? value.zoneVersion : 'zones-v1',
    markets,
    totals: {
      triggered: integer(value.totals?.triggered),
      resolved: integer(value.totals?.resolved),
      pending: integer(value.totals?.pending),
      dataGap: integer(value.totals?.dataGap),
      pendingVerification: integer(value.totals?.pendingVerification),
      observations: integer(value.totals?.observations),
    },
  }
}

export function parseObservation(value) {
  if (!isRecord(value) || !number(value.id) || !text(value.instId) || !text(value.dataCutoffAt)) return null
  return {
    id: value.id,
    instId: value.instId,
    timeframe: text(value.timeframe) ? value.timeframe : '4H',
    dataCutoffAt: value.dataCutoffAt,
    observedAt: text(value.observedAt) ? value.observedAt : null,
    direction: DIRECTIONS.includes(value.direction) ? value.direction : 'NONE',
    triggerType: text(value.triggerType) ? value.triggerType : 'NONE',
    sourceStatus: text(value.sourceStatus) ? value.sourceStatus : 'UNKNOWN',
    rejectionReason: text(value.rejectionReason) ? value.rejectionReason : null,
    zoneVersion: text(value.zoneVersion) ? value.zoneVersion : 'zones-v1',
    evaluationVersion: text(value.evaluationVersion) ? value.evaluationVersion : PRICE_BEHAVIOR_VERSION,
    horizonBars: integer(value.horizonBars, 6, PB_MIN_HORIZON, PB_MAX_HORIZON),
    outcome: OUTCOMES.includes(value.outcome) ? value.outcome : 'DATA_GAP',
    outcomeDetail: text(value.outcomeDetail) ? value.outcomeDetail : null,
    windowComplete: value.windowComplete === true,
    barsAvailable: integer(value.barsAvailable),
    overlapSkipped: value.overlapSkipped === true,
    evaluationRevision: integer(value.evaluationRevision, 1, 1),
    correctionCount: integer(value.correctionCount),
    revisions: Array.isArray(value.revisions) ? value.revisions.map(parseRevision).filter(Boolean) : [],
    dataSource: text(value.dataSource) ? value.dataSource : null,
    sourceObservationId: number(value.sourceObservationId) ? value.sourceObservationId : null,
    sourceInputDigest: text(value.sourceInputDigest) ? value.sourceInputDigest : null,
    firstTaskId: text(value.firstTaskId) ? value.firstTaskId : null,
    lastTaskId: text(value.lastTaskId) ? value.lastTaskId : null,
    window: {
      startAt: text(value.window?.startAt) ? value.window.startAt : null,
      endAt: text(value.window?.endAt) ? value.window.endAt : null,
      barsExpected: integer(value.window?.barsExpected, integer(value.horizonBars, 6)),
      barsAvailable: integer(value.window?.barsAvailable, integer(value.barsAvailable)),
      complete: value.window?.complete === true,
    },
    inputWindow: {
      startAt: text(value.inputWindow?.startAt) ? value.inputWindow.startAt : null,
      endAt: text(value.inputWindow?.endAt) ? value.inputWindow.endAt : null,
      bars: integer(value.inputWindow?.bars, PB_INPUT_BARS, 1, 500),
      digest: text(value.inputWindow?.digest) ? value.inputWindow.digest : null,
      sourceDigest: text(value.inputWindow?.sourceDigest) ? value.inputWindow.sourceDigest : null,
      rebuildStatus: text(value.inputWindow?.rebuildStatus) ? value.inputWindow.rebuildStatus : 'UNVERIFIED',
    },
    performance: {
      maxFavorableExcursion: optionalNumber(value.performance?.maxFavorableExcursion),
      maxAdverseExcursion: optionalNumber(value.performance?.maxAdverseExcursion),
      forwardReturn: optionalNumber(value.performance?.forwardReturn),
    },
    signalClose: optionalNumber(value.signalClose),
    triggerPrice: optionalNumber(value.triggerPrice),
    invalidPrice: optionalNumber(value.invalidPrice),
    targetPrice: optionalNumber(value.targetPrice),
    zones: parseZones(value.zones),
    plans: Array.isArray(value.plans) ? value.plans.filter(isRecord).map(plan => ({
      direction: plan.direction,
      trigger: optionalNumber(plan.trigger),
      invalid: optionalNumber(plan.invalid),
      target: optionalNumber(plan.target),
      confirmed: plan.confirmed === true,
    })) : [],
    firstEvaluatedAt: text(value.firstEvaluatedAt) ? value.firstEvaluatedAt : null,
    updatedAt: text(value.updatedAt) ? value.updatedAt : null,
  }
}

function parseZones(value) {
  const zone = raw => {
    if (!isRecord(raw) || !number(raw.center) || !number(raw.lower) || !number(raw.upper)) return null
    return { center: raw.center, lower: raw.lower, upper: raw.upper, count: integer(raw.count) }
  }
  return {
    support: zone(value?.support),
    resistance: zone(value?.resistance),
    baseSupport: zone(value?.base?.support),
    baseResistance: zone(value?.base?.resistance),
  }
}

export function parseObservationList(value) {
  if (!isRecord(value) || value.enabled !== true || !Array.isArray(value.items)) return null
  const items = value.items.map(parseObservation).filter(Boolean)
  return { total: integer(value.total, items.length), limit: integer(value.limit, items.length), offset: integer(value.offset), items }
}

export function parseTask(value) {
  if (!isRecord(value) || !text(value.taskId)) return null
  return {
    taskId: value.taskId,
    taskType: text(value.taskType) ? value.taskType : PRICE_BEHAVIOR_TASK_TYPE,
    status: text(value.status) ? value.status : 'UNKNOWN',
    progress: integer(value.progress),
    inputDigest: text(value.inputDigest) ? value.inputDigest : null,
    resultDigest: text(value.resultDigest) ? value.resultDigest : null,
    algorithmVersion: text(value.algorithmVersion) ? value.algorithmVersion : PRICE_BEHAVIOR_VERSION,
    failureReason: text(value.failureReason) ? value.failureReason : null,
    attempt: integer(value.attempt),
    maxAttempts: integer(value.maxAttempts),
    recoveryCount: integer(value.recoveryCount),
    createdAt: text(value.createdAt) ? value.createdAt : null,
    startedAt: text(value.startedAt) ? value.startedAt : null,
    finishedAt: text(value.finishedAt) ? value.finishedAt : null,
    parameters: isRecord(value.parameters) ? value.parameters : {},
    result: value.result && typeof value.result === 'object' ? value.result : null,
    events: Array.isArray(value.events) ? value.events.map(parseTaskEvent).filter(Boolean) : [],
  }
}

export function parseTaskList(value) {
  if (!isRecord(value) || !Array.isArray(value.items)) return null
  return value.items.map(parseTask).filter(Boolean)
}

export function newIdempotencyKey(prefix = 'pb') {
  if (globalThis.crypto?.randomUUID) return `${prefix}-${globalThis.crypto.randomUUID()}`
  return `${prefix}-${Date.now()}-${Math.random().toString(16).slice(2)}`
}

export function pendingSubmissionStorageKey(accountId) {
  return text(accountId) ? `coinscope.price-behavior.pending.${accountId}` : ''
}

export function createPendingSubmission(idempotencyKey, request, createdAt = new Date().toISOString()) {
  if (!text(idempotencyKey) || !isRecord(request)) return null
  return {
    idempotencyKey,
    request,
    requestSignature: priceBehaviorRequestSignature(request),
    createdAt: text(createdAt) ? createdAt : new Date().toISOString(),
  }
}

export function parsePendingSubmission(value) {
  if (!isRecord(value) || !text(value.idempotencyKey) || !isRecord(value.request)) return null
  const idempotencyKey = value.idempotencyKey.trim()
  if (idempotencyKey.length < 4 || idempotencyKey.length > 120) return null
  const request = {
    instIds: Array.isArray(value.request.instIds) ? value.request.instIds.filter(text) : [],
    horizonBars: integer(value.request.horizonBars, 6, PB_MIN_HORIZON, PB_MAX_HORIZON),
  }
  if (text(value.request.from)) request.from = value.request.from
  if (text(value.request.to)) request.to = value.request.to
  if (request.instIds.length === 0) return null
  return {
    idempotencyKey,
    request,
    requestSignature: priceBehaviorRequestSignature(request),
    createdAt: text(value.createdAt) ? value.createdAt : null,
  }
}

export function priceBehaviorRequestSignature(value) {
  return JSON.stringify(sortValue(value))
}

export function isTerminalTaskStatus(value) {
  return TERMINAL_TASK_STATUSES.includes(value)
}

export function taskStatusLabel(value) {
  return {
    QUEUED: '排队中',
    RUNNING: '运行中',
    SUCCEEDED: '已完成',
    FAILED: '失败',
    CANCELLED: '已取消',
  }[value] ?? value
}

export function outcomeLabel(value) {
  return {
    BREAKOUT: '突破目标',
    INVALIDATED: '失效',
    REVERSED: '反转回破',
    UNRESOLVED: '窗口内未决',
    PENDING: '未满窗口',
    DATA_GAP: '缺行/不可用',
    NO_SIGNAL: '无信号',
    REJECTED: '拒绝',
    UNVERIFIED: '待核验',
  }[value] ?? value
}

export function directionLabel(value) {
  return { LONG: '多', SHORT: '空', NONE: '—' }[value] ?? value
}

export function percent(value, digits = 2) {
  return number(value) ? `${(value * 100).toFixed(digits)}%` : '—'
}

export function timeText(value) {
  if (!text(value)) return '—'
  const parsed = Date.parse(value)
  if (!Number.isFinite(parsed)) return value
  return new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
}

export function inputWindowOf(observation) {
  if (!observation) return null
  const start = Date.parse(observation.inputWindow?.startAt)
  const end = Date.parse(observation.inputWindow?.endAt)
  return {
    startAt: observation.inputWindow?.startAt ?? null,
    endAt: observation.inputWindow?.endAt ?? null,
    bars: observation.inputWindow?.bars ?? PB_INPUT_BARS,
    durationHours: Number.isFinite(start) && Number.isFinite(end) ? (end - start) / 3_600_000 : null,
    digest: observation.inputWindow?.digest ?? null,
    rebuildStatus: observation.inputWindow?.rebuildStatus ?? 'UNVERIFIED',
  }
}

export function summaryCell(summary, instId, direction) {
  const market = summary?.markets?.find(item => item.instId === instId)
  return market?.directions?.find(item => item.direction === direction) ?? null
}

function integer(value, fallback = 0, minimum = 0, maximum = Number.MAX_SAFE_INTEGER) {
  if (!number(value)) return fallback
  return Math.max(minimum, Math.min(maximum, Math.trunc(value)))
}

function optionalNumber(value) {
  return number(value) ? value : null
}

function parseRevision(value) {
  if (!isRecord(value) || !number(value.revision)) return null
  return {
    revision: integer(value.revision, 1, 1),
    changeType: text(value.changeType) ? value.changeType : 'UNKNOWN',
    applied: value.applied === true,
    taskId: text(value.taskId) ? value.taskId : null,
    attempt: integer(value.attempt),
    rebuildStatus: text(value.rebuildStatus) ? value.rebuildStatus : 'UNVERIFIED',
    outcome: OUTCOMES.includes(value.outcome) ? value.outcome : 'UNVERIFIED',
    reason: text(value.reason) ? value.reason : null,
    createdAt: text(value.createdAt) ? value.createdAt : null,
  }
}

function parseTaskEvent(value) {
  if (!isRecord(value)) return null
  const data = isRecord(value.data) ? value.data : null
  return {
    sequence: integer(value.sequence ?? value.id),
    type: text(value.type) ? value.type : 'UNKNOWN',
    message: text(value.message) ? value.message : text(data?.message) ? data.message : null,
    occurredAt: text(value.occurredAt ?? value.at ?? value.createdAt)
      ? (value.occurredAt ?? value.at ?? value.createdAt)
      : null,
    data,
  }
}

function sortValue(value) {
  if (Array.isArray(value)) return value.map(sortValue)
  if (!isRecord(value)) return value
  return Object.fromEntries(Object.keys(value).sort().map(key => [key, sortValue(value[key])]))
}
