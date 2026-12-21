export const fusionNames = {
  baseline: '双均线 20/99', atr: 'ATR 成本过滤', logistic: 'ATR + 逻辑回归', qlib: 'ATR + Qlib 岭回归',
}

function numbers(source, fields) {
  const result = {}
  for (const key of fields.split(' ')) {
    const value = source?.[key]
    const decimal = typeof value === 'string' && /^[+-]?(?:\d+\.?\d*|\.\d+)(?:e[+-]?\d+)?$/i.test(value.trim())
    if ((typeof value === 'number' || decimal) && Number.isFinite(Number(value))) result[key] = Number(value)
  }
  return result
}

function counts(source, fields) {
  return Object.fromEntries(Object.entries(numbers(source, fields)).filter(([, v]) => Number.isSafeInteger(v) && v >= 0))
}

function timestamp(value) {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}T.*(?:Z|[+-]\d\d:\d\d)$/i.test(value)) return undefined
  return Number.isFinite(Date.parse(value)) ? value : undefined
}

function segmentSummary(scenarios, key) {
  if (!Array.isArray(scenarios)) return undefined
  const group = scenarios.find(entry => entry?.templateId === key)
  if (!Array.isArray(group?.windows) || group.windows.length !== 3) return undefined
  const windows = group.windows.map(w => ({
    ...numbers(w, 'stressNetUsdt'), ...counts(w, 'closedTrades'),
  }))
  if (windows.some(w => w.stressNetUsdt === undefined || w.closedTrades === undefined)) return undefined
  const result = { windows, positiveWindows: windows.filter(w => w.stressNetUsdt > 0).length }
  if (typeof group.paperEligible === 'boolean') result.paperEligible = group.paperEligible
  return result
}

function forwardSummary(forward) {
  if (!forward?.accounts) return undefined
  const accounts = {}
  for (const key of Object.keys(fusionNames)) {
    const account = forward.accounts[key]
    const fields = numbers(account, 'netRealizedPnlUsdt unrealizedPnlUsdt netMarkedPnlUsdt stressMarkedPnlUsdt maxMarkedDrawdownUsdt')
    if (!Object.keys(fields).length) continue
    accounts[key] = { ...fields, ...counts(account, 'closedTrades') }
    if (typeof account.reviewReady === 'boolean') accounts[key].reviewReady = account.reviewReady
    if (['READY_FOR_REVIEW', 'ACCUMULATING_EVIDENCE'].includes(account.status)) accounts[key].status = account.status
  }
  if (!Object.keys(accounts).length) return undefined
  const observation = counts(forward, 'bars missed reviewDays reviewClosedTrades')
  if (observation.bars >= observation.missed) observation.observedBars = observation.bars - observation.missed
  return {
    from: timestamp(forward.from), ...observation,
    accounts, pnlBasis: '前向模拟。估值净收益含已实现盈亏、浮动盈亏和估算退出费。复核资格仅表示样本达到门槛。',
  }
}

export function projectFusionReport(data, scenario = 'normal') {
  const from = timestamp(data?.from)
  const to = timestamp(data?.to)
  if (!from || !to || Date.parse(from) >= Date.parse(to)) throw Error('缺少有效实验时间范围')
  if ((data.instId != null && data.instId !== 'BTC-USDT-SWAP') || (data.bar != null && data.bar !== '4H')) {
    throw Error('融合实验合约或周期不符')
  }
  const runs = {}
  for (const key of Object.keys(fusionNames)) {
    const run = data.runs?.[key]
    const pnl = numbers(run, 'vnBase vnStress stressDelta maxWindowDrawdown')
    if (pnl.vnStress === undefined) continue
    const barReplay = run?.nautilus?.[scenario]
    runs[key] = {
      ...pnl, ...counts(run, 'allowed closedTrades'),
      skipped: numbers(run.skippedBaseline, 'missedProfit avoidedLoss associatedCost'),
      barReplay: { ...numbers(barReplay, 'base stress'), ...counts(barReplay, 'closedTrades') },
    }
    const attribution = numbers(run.tradeDiagnostics, 'closedNetUsdt markedNetUsdt withoutBestUsdt breakEvenCostBps')
    if (attribution.withoutBestUsdt !== undefined) {
      runs[key].tradeDiagnostics = { ...attribution, ...counts(run.tradeDiagnostics, 'markedExits') }
    }
    const segments = segmentSummary(data.vnpy?.scenarios, key)
    if (segments) runs[key].segments = segments
  }
  if (!runs.baseline) throw Error('缺少对照组压力净收益')
  const worker = data.workerStatus
  return {
    plan: typeof data.plan === 'string' ? data.plan.slice(0, 100) : undefined,
    instId: 'BTC-USDT-SWAP', bar: '4H', from, to, updatedAt: timestamp(data.updatedAt),
    mode: ['watch', 'replay'].includes(data.mode) ? data.mode : undefined,
    ...counts(data, 'matched'), runs,
    replayBasis: '各组历史收益来自 4H K 线撮合。tradeDiagnostics 为先高后低路径的压力收益归因，含段末估值。L2 检查仅覆盖单个入场样本。',
    depthCheckCount: Array.isArray(data.depthChecks) ? data.depthChecks.filter(d => timestamp(d?.signalAt) && timestamp(d?.observedUntil)).length : undefined,
    workerStatus: ['REFRESHING', 'RETRY', 'READY'].includes(worker?.phase)
      ? { phase: worker.phase, lastAttemptAt: timestamp(worker.lastAttemptAt), nextRetryAt: timestamp(worker.nextRetryAt) }
      : undefined,
    forward: forwardSummary(data.forward),
  }
}
