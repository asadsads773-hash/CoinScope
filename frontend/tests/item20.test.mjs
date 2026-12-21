import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  isCapitalEfficiencyReport,
  normalizeCapitalEfficiencyData,
  normalizeCapitalEfficiencyResponse,
} from '../src/utils/capitalEfficiency.ts'
import {
  capitalEfficiencyPath,
  createCapitalEfficiencyPanelController,
} from '../src/utils/capitalEfficiencyPanel.ts'

const FROM = '2026-12-18T00:00:00.000Z'
const TO = '2026-12-18T01:00:00.000Z'
const DIGEST = `sha256:${'a'.repeat(64)}`

const baseReport = (overrides = {}) => ({
  enabled: true,
  scope: 'ACCOUNT_CAPITAL_EFFICIENCY',
  environment: 'DEMO',
  currency: 'USDT',
  accountId: 'acct-demo-a',
  from: FROM,
  to: TO,
  requestedFrom: FROM,
  requestedTo: TO,
  generatedAt: '2026-12-18T01:00:02.000Z',
  windowSeconds: 3600,
  bucketSeconds: 300,
  maxGapSeconds: 1200,
  coverageComplete: true,
  scopeAligned: true,
  complete: true,
  efficiencyAvailable: true,
  zeroDenominator: false,
  zeroMarginCovered: false,
  definition: '资金占用定义为账户级 USDT 线性永续已占用初始保证金。',
  intervalRule: '相邻有效保证金快照按采样时刻左闭右开持有；缺失与长断档记为缺口。',
  formula: 'averageOccupiedCapital = SUM(marginUsed * effectiveDurationSeconds) / SUM(effectiveDurationSeconds)',
  efficiencyFormula: 'intervalEfficiency = netRealizedPnl / averageOccupiedCapital; no annualization',
  coverage: {
    complete: true,
    coverageMilliseconds: 3_600_000,
    coverageSeconds: 3600,
    coverageRatio: 1,
    expiredMilliseconds: 0,
    gapCount: 0,
    gaps: [],
    coveredSegments: [{ from: FROM, to: TO, durationMilliseconds: 3_600_000 }],
    expiredSegments: [],
  },
  samples: {
    inputCount: 5,
    uniqueCount: 5,
    validMarginCount: 4,
    duplicateIgnoredCount: 0,
    conflictingDuplicateCount: 0,
    validIntervalCount: 4,
    zeroMarginIntervalCount: 1,
    outsideAnchorUsed: false,
  },
  denominator: {
    available: true,
    capitalTimeUsdtSeconds: 360_000,
    capitalTimeUsdtHours: 100,
    averageOccupiedUsdt: 100,
    zeroMarginCovered: false,
  },
  numerator: {
    from: FROM,
    to: TO,
    environment: 'DEMO',
    accountId: 'acct-demo-a',
    currency: 'USDT',
    complete: true,
    reasonCode: 'OK',
    billCount: 1,
    tradeBillCount: 1,
    fundingBillCount: 0,
    transferBillCount: 1,
    unclassifiedBillCount: 0,
    netRealizedPnl: -20,
    grossRealizedPnl: -20,
    tradingFees: 0,
    fundingPnl: 0,
    transferIn: 1000,
    transferOut: 0,
    netExternalFlow: 1000,
    billSetDigest: DIGEST,
    watermark: {
      syncStatus: 'COMPLETE',
      syncPhase: 'DONE',
      committed: true,
      reused: false,
      queryCovered: true,
      windowFrom: FROM,
      windowTo: TO,
      coveredFrom: FROM,
      coveredTo: TO,
      runId: 'run-1',
      reasonCode: 'OK',
    },
  },
  efficiency: {
    available: true,
    zeroDenominator: false,
    annualization: 'NONE',
    ratio: -0.2,
    percent: -20,
  },
  reasonCodes: [],
  message: '已在同一时间窗、同一环境与账户下，用已核对净收益除以时间加权平均占用保证金；结果为区间效率，未做年化。',
  ...overrides,
})

const gapReport = () => {
  const report = baseReport({
    coverageComplete: false,
    scopeAligned: false,
    complete: false,
    efficiencyAvailable: false,
    coverage: {
      complete: false,
      coverageMilliseconds: 2_400_000,
      coverageSeconds: 2400,
      coverageRatio: 2_400_000 / 3_600_000,
      expiredMilliseconds: 1_200_000,
      gapCount: 1,
      gaps: [{
        from: '2026-12-18T00:25:00.000Z',
        to: '2026-12-18T00:45:00.000Z',
        durationMilliseconds: 1_200_000,
        reason: 'MARGIN_UNAVAILABLE',
      }],
      coveredSegments: [
        { from: FROM, to: '2026-12-18T00:25:00.000Z', durationMilliseconds: 1_500_000 },
        { from: '2026-12-18T00:45:00.000Z', to: TO, durationMilliseconds: 900_000 },
      ],
      expiredSegments: [{
        from: '2026-12-18T00:25:00.000Z',
        to: '2026-12-18T00:45:00.000Z',
        durationMilliseconds: 1_200_000,
        reason: 'MARGIN_UNAVAILABLE',
      }],
    },
    denominator: {
      available: true,
      capitalTimeUsdtSeconds: 330_000,
      capitalTimeUsdtHours: 330_000 / 3600,
      averageOccupiedUsdt: 137.5,
      zeroMarginCovered: false,
    },
    efficiency: {
      available: false,
      zeroDenominator: false,
      annualization: 'NONE',
      ratio: null,
      percent: null,
    },
    reasonCodes: ['MARGIN_UNAVAILABLE', 'DENOMINATOR_COVERAGE_INCOMPLETE'],
    message: '保证金快照存在缺口或有效覆盖不足，平均占用仅按有效区间展示，区间效率不计算。',
  })
  return report
}

const zeroReport = () => baseReport({
  zeroDenominator: true,
  zeroMarginCovered: true,
  efficiencyAvailable: false,
  denominator: {
    available: true,
    capitalTimeUsdtSeconds: 0,
    capitalTimeUsdtHours: 0,
    averageOccupiedUsdt: 0,
    zeroMarginCovered: true,
  },
  samples: {
    inputCount: 3,
    uniqueCount: 3,
    validMarginCount: 3,
    duplicateIgnoredCount: 0,
    conflictingDuplicateCount: 0,
    validIntervalCount: 2,
    zeroMarginIntervalCount: 2,
  },
  efficiency: {
    available: false,
    zeroDenominator: true,
    annualization: 'NONE',
    ratio: null,
    percent: null,
  },
  reasonCodes: ['ZERO_AVERAGE_OCCUPIED_CAPITAL'],
  message: '有效覆盖区间内平均占用保证金为零，区间效率不可计算，不按无穷大或零替代。',
})

const disabledReport = () => {
  const sevenDays = 7 * 24 * 60 * 60 * 1000
  const to = '2026-12-18T01:00:00.000Z'
  const from = new Date(Date.parse(to) - sevenDays).toISOString()
  return {
    ...baseReport(),
    enabled: false,
    accountId: null,
    from,
    to,
    requestedFrom: null,
    requestedTo: to,
    windowSeconds: sevenDays / 1000,
    coverageComplete: false,
    scopeAligned: false,
    complete: false,
    efficiencyAvailable: false,
    zeroDenominator: false,
    zeroMarginCovered: false,
    coverage: {
      complete: false,
      coverageMilliseconds: 0,
      coverageSeconds: 0,
      coverageRatio: 0,
      expiredMilliseconds: 0,
      gapCount: 0,
      gaps: [],
      coveredSegments: [],
      expiredSegments: [],
    },
    samples: {
      inputCount: 0,
      uniqueCount: 0,
      validMarginCount: 0,
      duplicateIgnoredCount: 0,
      conflictingDuplicateCount: 0,
      validIntervalCount: 0,
      zeroMarginIntervalCount: 0,
      outsideAnchorUsed: false,
    },
    denominator: {
      available: false,
      capitalTimeUsdtSeconds: null,
      capitalTimeUsdtHours: null,
      averageOccupiedUsdt: null,
      zeroMarginCovered: false,
    },
    numerator: {
      ...baseReport().numerator,
      from,
      to,
      accountId: null,
      complete: false,
      reasonCode: 'CAPITAL_EFFICIENCY_DISABLED',
      billCount: 0,
      tradeBillCount: 0,
      fundingBillCount: 0,
      transferBillCount: 0,
      unclassifiedBillCount: 0,
      netRealizedPnl: null,
      grossRealizedPnl: null,
      tradingFees: null,
      fundingPnl: null,
      transferIn: null,
      transferOut: null,
      netExternalFlow: null,
      billSetDigest: null,
      watermark: {
        syncStatus: 'UNKNOWN',
        syncPhase: null,
        committed: false,
        reused: false,
        queryCovered: false,
        windowFrom: null,
        windowTo: null,
        coveredFrom: null,
        coveredTo: null,
        runId: null,
        reasonCode: 'CAPITAL_EFFICIENCY_DISABLED',
      },
    },
    efficiency: {
      available: false,
      zeroDenominator: false,
      annualization: 'NONE',
      ratio: null,
      percent: null,
    },
    reasonCodes: ['CAPITAL_EFFICIENCY_DISABLED'],
    message: '资本使用效率读取开关未启用；原收益页保持可用。',
  }
}

test('capital efficiency validator accepts the hand-calculated interval, gaps, zero margin and disabled states', () => {
  assert.equal(isCapitalEfficiencyReport(baseReport(), 'DEMO'), true)
  assert.equal(isCapitalEfficiencyReport(baseReport({
    environment: 'REAL',
    numerator: { ...baseReport().numerator, environment: 'REAL' },
  }), 'REAL'), true)
  assert.equal(isCapitalEfficiencyReport(gapReport(), 'DEMO'), true)
  assert.equal(isCapitalEfficiencyReport(zeroReport(), 'DEMO'), true)
  assert.equal(isCapitalEfficiencyReport(disabledReport(), 'DEMO'), true)
  assert.equal(normalizeCapitalEfficiencyData(baseReport(), 'DEMO').efficiency.percent, -20)
  assert.equal(normalizeCapitalEfficiencyResponse({ data: baseReport() }, 'DEMO').scope,
    'ACCOUNT_CAPITAL_EFFICIENCY')
})

test('capital efficiency validator rejects environment, scope, currency and account mismatches', () => {
  assert.equal(isCapitalEfficiencyReport(baseReport({ environment: 'REAL' }), 'DEMO'), false)
  assert.equal(isCapitalEfficiencyReport(baseReport({ scope: 'ACCOUNT_LINEAR_SWAP_7D' }), 'DEMO'), false)
  assert.equal(isCapitalEfficiencyReport(baseReport({ currency: 'BTC' }), 'DEMO'), false)
  const wrongAccount = baseReport()
  wrongAccount.numerator = { ...wrongAccount.numerator, accountId: 'other-account' }
  wrongAccount.scopeAligned = false
  wrongAccount.complete = false
  wrongAccount.efficiencyAvailable = false
  wrongAccount.efficiency = { ...wrongAccount.efficiency, available: false, ratio: null, percent: null }
  wrongAccount.reasonCodes = ['INCOME_RANGE_MISMATCH']
  assert.equal(isCapitalEfficiencyReport(wrongAccount, 'DEMO'), false)
  assert.throws(() => normalizeCapitalEfficiencyData(baseReport({ environment: 'REAL' }), 'DEMO'))
})

test('efficiency and its numerator/denominator arithmetic are verified independently of labels', () => {
  const forgedPercent = baseReport()
  forgedPercent.efficiency = { ...forgedPercent.efficiency, percent: -25 }
  assert.equal(isCapitalEfficiencyReport(forgedPercent, 'DEMO'), false)

  const forgedAverage = baseReport()
  forgedAverage.denominator = { ...forgedAverage.denominator, averageOccupiedUsdt: 90 }
  assert.equal(isCapitalEfficiencyReport(forgedAverage, 'DEMO'), false)

  const incomeFormulaBroken = baseReport()
  incomeFormulaBroken.numerator = {
    ...incomeFormulaBroken.numerator,
    netRealizedPnl: -19,
  }
  assert.equal(isCapitalEfficiencyReport(incomeFormulaBroken, 'DEMO'), false)

  const rangeMismatch = gapReport()
  rangeMismatch.numerator = { ...rangeMismatch.numerator, to: '2026-12-18T00:59:00.000Z' }
  assert.equal(isCapitalEfficiencyReport(rangeMismatch, 'DEMO'), false)
})

test('a gap cannot coexist with a claimed complete efficiency or be treated as zero margin', () => {
  const gapButAvailable = gapReport()
  gapButAvailable.coverageComplete = true
  gapButAvailable.coverage = { ...gapButAvailable.coverage, complete: true }
  gapButAvailable.efficiencyAvailable = true
  gapButAvailable.efficiency = baseReport().efficiency
  assert.equal(isCapitalEfficiencyReport(gapButAvailable, 'DEMO'), false)

  const fullCoverageWithGap = baseReport()
  fullCoverageWithGap.coverage = {
    ...fullCoverageWithGap.coverage,
    gapCount: 1,
    gaps: gapReport().coverage.gaps,
  }
  assert.equal(isCapitalEfficiencyReport(fullCoverageWithGap, 'DEMO'), false)

  const zeroAsMissing = gapReport()
  zeroAsMissing.denominator = { ...zeroAsMissing.denominator, averageOccupiedUsdt: 0 }
  assert.equal(isCapitalEfficiencyReport(zeroAsMissing, 'DEMO'), false)
})

test('coverage segments and reused sync watermarks must reconcile with the denominator and query window', () => {
  const reused = baseReport()
  reused.numerator = {
    ...reused.numerator,
    watermark: {
      ...reused.numerator.watermark,
      syncStatus: 'RUNNING',
      reused: true,
    },
  }
  assert.equal(isCapitalEfficiencyReport(reused, 'DEMO'), true)
  assert.equal(isCapitalEfficiencyReport(gapReport(), 'DEMO'), true)

  const uncommitted = baseReport()
  uncommitted.numerator = {
    ...uncommitted.numerator,
    watermark: {
      ...uncommitted.numerator.watermark,
      committed: false,
      coveredFrom: null,
      coveredTo: null,
      queryCovered: true,
      reused: true,
    },
  }
  assert.equal(isCapitalEfficiencyReport(uncommitted, 'DEMO'), false)

  const falseCoverage = baseReport()
  falseCoverage.numerator = {
    ...falseCoverage.numerator,
    watermark: { ...falseCoverage.numerator.watermark, queryCovered: false },
  }
  assert.equal(isCapitalEfficiencyReport(falseCoverage, 'DEMO'), false)

  const completeReused = baseReport()
  completeReused.numerator = {
    ...completeReused.numerator,
    watermark: { ...completeReused.numerator.watermark, reused: true },
  }
  assert.equal(isCapitalEfficiencyReport(completeReused, 'DEMO'), false)

  const expiredMismatch = gapReport()
  expiredMismatch.coverage = {
    ...expiredMismatch.coverage,
    expiredMilliseconds: 1_000_000,
  }
  assert.equal(isCapitalEfficiencyReport(expiredMismatch, 'DEMO'), false)

  const segmentMismatch = baseReport()
  segmentMismatch.coverage = {
    ...segmentMismatch.coverage,
    coveredSegments: [{ from: FROM, to: TO, durationMilliseconds: 3_500_000 }],
  }
  assert.equal(isCapitalEfficiencyReport(segmentMismatch, 'DEMO'), false)

  const missingExpiredSegment = gapReport()
  missingExpiredSegment.coverage = {
    ...missingExpiredSegment.coverage,
    expiredSegments: [],
  }
  assert.equal(isCapitalEfficiencyReport(missingExpiredSegment, 'DEMO'), false)

  const overlappingSegments = baseReport()
  overlappingSegments.coverageComplete = false
  overlappingSegments.scopeAligned = false
  overlappingSegments.complete = false
  overlappingSegments.efficiencyAvailable = false
  overlappingSegments.coverage = {
    ...overlappingSegments.coverage,
    complete: false,
    coverageMilliseconds: 1_800_000,
    coverageSeconds: 1800,
    coverageRatio: 0.5,
    expiredMilliseconds: 2_400_000,
    gapCount: 1,
    gaps: [{
      from: '2026-12-18T00:20:00.000Z',
      to: TO,
      durationMilliseconds: 2_400_000,
      reason: 'SAMPLE_EXPIRED',
    }],
    coveredSegments: [{ from: FROM, to: '2026-12-18T00:30:00.000Z', durationMilliseconds: 1_800_000 }],
    expiredSegments: [{
      from: '2026-12-18T00:20:00.000Z',
      to: TO,
      durationMilliseconds: 2_400_000,
      reason: 'SAMPLE_EXPIRED',
    }],
  }
  overlappingSegments.efficiency = {
    available: false,
    zeroDenominator: false,
    annualization: 'NONE',
    ratio: null,
    percent: null,
  }
  overlappingSegments.reasonCodes = ['SAMPLE_EXPIRED', 'DENOMINATOR_COVERAGE_INCOMPLETE']
  assert.equal(isCapitalEfficiencyReport(overlappingSegments, 'DEMO'), false)
})

test('zero average occupation stays verified coverage but withholds the ratio', () => {
  const zero = zeroReport()
  assert.equal(isCapitalEfficiencyReport(zero, 'DEMO'), true)
  const infinite = {
    ...zero,
    efficiencyAvailable: true,
    efficiency: { ...zero.efficiency, available: true, ratio: null, percent: null },
  }
  assert.equal(isCapitalEfficiencyReport(infinite, 'DEMO'), false)
})

test('disabled report can never carry measurements or an efficiency value', () => {
  assert.equal(isCapitalEfficiencyReport(disabledReport(), 'DEMO'), true)
  const leaking = disabledReport()
  leaking.accountId = 'acct-demo-a'
  assert.equal(isCapitalEfficiencyReport(leaking, 'DEMO'), false)
  const nonzero = disabledReport()
  nonzero.samples = { ...nonzero.samples, inputCount: 1 }
  assert.equal(isCapitalEfficiencyReport(nonzero, 'DEMO'), false)
})

test('capital efficiency paths and controller keep environments isolated and discard late responses', async () => {
  assert.equal(capitalEfficiencyPath('DEMO'), '/quant/live/capital-efficiency')
  assert.equal(capitalEfficiencyPath('REAL'), '/quant/real/capital-efficiency')
  const requests = []
  const pending = []
  const controller = createCapitalEfficiencyPanelController({
    read: (environment, path, options) => new Promise((resolve, reject) => {
      requests.push([environment, path, options])
      pending.push({ resolve, reject })
    }),
  })
  const demo = controller.load({ environment: 'DEMO', connected: true })
  const real = controller.load({ environment: 'REAL', connected: true })
  assert.equal(requests.length, 2)
  assert.match(requests[0][1], /^\/quant\/live\/capital-efficiency$/)
  assert.match(requests[1][1], /^\/quant\/real\/capital-efficiency$/)
  assert.equal(requests[0][2].signal.aborted, true)
  pending[1].resolve(baseReport({ environment: 'REAL', numerator: {
    ...baseReport().numerator,
    environment: 'REAL',
  } }))
  await real
  assert.equal(controller.getState().report.environment, 'REAL')
  pending[0].resolve(baseReport())
  await demo
  assert.equal(controller.getState().report.environment, 'REAL')
  controller.dispose()
})

test('panel controller times out, aborts and clears on disconnect instead of substituting zeros', async () => {
  let timeoutCallback
  let aborted = false
  const controller = createCapitalEfficiencyPanelController({
    setTimeout: callback => {
      timeoutCallback = callback
      return 1
    },
    clearTimeout: () => {},
    read: (_environment, _path, options) => new Promise((_resolve, reject) => {
      options.signal.addEventListener('abort', () => {
        aborted = true
        reject(new Error('aborted'))
      })
    }),
  })
  const pending = controller.load({ environment: 'DEMO', connected: true })
  assert.equal(controller.getState().loading, true)
  timeoutCallback()
  await pending
  assert.equal(aborted, true)
  assert.equal(controller.getState().report, null)
  assert.match(controller.getState().error, /超时/)
  await controller.load({ environment: 'DEMO', connected: false })
  assert.equal(controller.getState().report, null)
  assert.equal(controller.getState().error, '')
  controller.dispose()
})

test('income page wires the panel and provides the original-page fallback', () => {
  const panel = readFileSync(
    new URL('../src/components/QuantCapitalEfficiencyPanel.vue', import.meta.url), 'utf8')
  const desk = readFileSync(new URL('../src/components/AccountDesk.vue', import.meta.url), 'utf8')
  assert.match(panel, /资本使用效率/)
  assert.match(panel, /平均占用保证金/)
  assert.match(panel, /资金占用时间/)
  assert.match(panel, /同期净收益/)
  assert.match(panel, /区间效率/)
  assert.match(panel, /不年化/)
  assert.match(panel, /data-testid="capital-efficiency-value"/)
  assert.match(panel, /data-testid="capital-gap-list"/)
  assert.match(panel, /data-testid="capital-covered-segments"/)
  assert.match(panel, /data-testid="capital-watermark"/)
  assert.match(panel, /已覆盖段/)
  assert.match(panel, /已提交覆盖水位/)
  assert.match(panel, /SAMPLE_EXPIRED/)
  assert.match(panel, /回退到原收益页/)
  assert.match(desk, /QuantCapitalEfficiencyPanel/)
  assert.match(desk, /route\.query\.capital !== 'off'/)
})
