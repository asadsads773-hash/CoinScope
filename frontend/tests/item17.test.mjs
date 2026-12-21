import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import {
  equityChartSeries,
  isEquityHistoryPoint,
  isEquityHistoryReport,
  normalizeEquityHistoryData,
  normalizeEquityHistoryResponse,
} from '../src/utils/equityHistory.ts'
import {
  EQUITY_HISTORY_WINDOW_DAYS,
  createEquityHistoryPanelController,
  equityHistoryPath,
  equityHistoryWindow,
} from '../src/utils/equityHistoryPanel.ts'

const bucketMs = Date.parse('2026-12-18T07:00:00.000Z')
const previousBucketMs = bucketMs - 300_000

const recordedPoint = (overrides = {}) => ({
  bucketStart: new Date(bucketMs).toISOString(),
  bucketStartMs: bucketMs,
  bucketEnd: new Date(bucketMs + 300_000).toISOString(),
  bucketEndMs: bucketMs + 300_000,
  recorded: true,
  sampledAt: new Date(bucketMs + 12_000).toISOString(),
  sampledAtMs: bucketMs + 12_000,
  equity: 1000,
  marginUsed: 250,
  marginSource: 'OKX_BALANCE_USDT_IMR',
  valuationComplete: true,
  marginComplete: true,
  flowComplete: true,
  flowFrom: new Date(previousBucketMs).toISOString(),
  netExternalFlow: 500,
  externalFlowIn: 500,
  externalFlowOut: 0,
  flowBillCount: 1,
  flowDigest: 'a'.repeat(64),
  equityChangeSincePrevious: 700,
  transferAdjustedChangeSincePrevious: 200,
  comparisonFrom: new Date(previousBucketMs).toISOString(),
  comparisonAnchorOutsideWindow: false,
  complete: true,
  reasonCode: 'OK',
  ...overrides,
})

const missingPoint = (overrides = {}) => ({
  bucketStart: new Date(previousBucketMs).toISOString(),
  bucketStartMs: previousBucketMs,
  bucketEnd: new Date(bucketMs).toISOString(),
  bucketEndMs: bucketMs,
  recorded: false,
  sampledAt: null,
  sampledAtMs: null,
  equity: null,
  marginUsed: null,
  marginSource: null,
  valuationComplete: false,
  marginComplete: false,
  flowComplete: false,
  flowFrom: null,
  netExternalFlow: null,
  externalFlowIn: null,
  externalFlowOut: null,
  flowBillCount: null,
  flowDigest: null,
  equityChangeSincePrevious: null,
  transferAdjustedChangeSincePrevious: null,
  comparisonFrom: null,
  comparisonAnchorOutsideWindow: false,
  complete: false,
  reasonCode: 'NO_SAMPLE',
  ...overrides,
})

const report = (overrides = {}) => {
  const points = overrides.points ?? [missingPoint(), recordedPoint()]
  const recorded = points.filter(point => point.recorded).length
  const gaps = overrides.gaps ?? [{
    from: new Date(previousBucketMs).toISOString(),
    to: new Date(bucketMs).toISOString(),
    bucketCount: 1,
    reason: 'NO_SAMPLE',
  }]
  return {
    enabled: true,
    environment: 'DEMO',
    scope: 'ACCOUNT_EQUITY_HISTORY',
    currency: 'USDT',
    accountId: 'okx-demo-99887766',
    identityStatus: 'VERIFIED',
    from: new Date(previousBucketMs).toISOString(),
    to: new Date(bucketMs + 60_000).toISOString(),
    generatedAt: new Date(bucketMs + 20_000).toISOString(),
    timeSemantics: '查询边界含端点；仅 sampledAt 落在窗内的采样计入图表与覆盖计数。',
    bucketSeconds: 300,
    complete: false,
    coverageComplete: false,
    pointCount: points.length,
    recordedBucketCount: recorded,
    missingBucketCount: points.length - recorded,
    incompleteRecordCount: points.filter(point => point.recorded && !point.complete).length,
    gapCount: gaps.length,
    excludedSampleCount: 0,
    outsideWindowAnchorCount: 0,
    comparisonAnchor: null,
    message: '权益曲线按采样桶记录，缺失时间桶断线显示。',
    points,
    gaps,
    ...overrides,
  }
}

test('equity history validator accepts a recorded bucket and a missing bucket', () => {
  assert.equal(isEquityHistoryReport(report(), 'DEMO'), true)
  assert.equal(isEquityHistoryPoint(recordedPoint()), true)
  assert.equal(isEquityHistoryPoint(missingPoint()), true)
  assert.equal(normalizeEquityHistoryData(report(), 'DEMO').scope, 'ACCOUNT_EQUITY_HISTORY')
  assert.equal(normalizeEquityHistoryResponse({ data: report() }, 'DEMO').recordedBucketCount, 1)
})

test('equity history validator rejects environment, currency and scope mismatches', () => {
  assert.equal(isEquityHistoryReport(report({ environment: 'REAL' }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ currency: 'BTC' }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ scope: 'ACCOUNT_LINEAR_SWAP_7D' }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ environment: 'REAL' }), 'REAL'), true)
  assert.throws(() => normalizeEquityHistoryData(report({ environment: 'REAL' }), 'DEMO'))
})

test('a missing bucket may never carry measured numbers', () => {
  assert.equal(isEquityHistoryPoint(missingPoint({ equity: 0 })), false)
  assert.equal(isEquityHistoryPoint(missingPoint({ marginUsed: 0 })), false)
  assert.equal(isEquityHistoryPoint(missingPoint({ netExternalFlow: 0 })), false)
  assert.equal(isEquityHistoryPoint(missingPoint({ sampledAtMs: bucketMs })), false)
  assert.equal(isEquityHistoryPoint(missingPoint({ equityChangeSincePrevious: 0 })), false)
  assert.equal(isEquityHistoryPoint(missingPoint({
    transferAdjustedChangeSincePrevious: 0,
  })), false)
  assert.equal(isEquityHistoryPoint(missingPoint({ flowBillCount: 0 })), false)
})

test('a recorded bucket must be self-consistent about completeness', () => {
  assert.equal(isEquityHistoryPoint(recordedPoint({
    valuationComplete: false,
    equity: 1000,
  })), false)
  assert.equal(isEquityHistoryPoint(recordedPoint({
    valuationComplete: false,
    equity: null,
  })), true)
  assert.equal(isEquityHistoryPoint(recordedPoint({
    flowComplete: false,
    netExternalFlow: 500,
  })), false)
  assert.equal(isEquityHistoryPoint(recordedPoint({
    flowComplete: false,
    netExternalFlow: null,
    externalFlowIn: null,
    externalFlowOut: null,
    flowBillCount: null,
  })), true)
  assert.equal(isEquityHistoryPoint(recordedPoint({ sampledAtMs: bucketMs })), false)
})

test('time buckets and actual sampledAt boundaries are both enforced', () => {
  assert.equal(isEquityHistoryPoint(recordedPoint({
    bucketEndMs: bucketMs + 600_000,
  })), false)
  assert.equal(isEquityHistoryPoint(recordedPoint({
    sampledAt: new Date(bucketMs + 300_000).toISOString(),
    sampledAtMs: bucketMs + 300_000,
  })), false)
  assert.equal(isEquityHistoryReport(report({
    points: [recordedPoint({
      bucketStart: new Date(bucketMs - 300_000).toISOString(),
      bucketStartMs: bucketMs - 300_000,
      bucketEnd: new Date(bucketMs).toISOString(),
      bucketEndMs: bucketMs,
      sampledAt: new Date(bucketMs + 12_000).toISOString(),
      sampledAtMs: bucketMs + 12_000,
    })],
    pointCount: 1,
    recordedBucketCount: 1,
    missingBucketCount: 0,
  }), 'DEMO'), false)
})

test('identity status must agree with the reported account id', () => {
  assert.equal(isEquityHistoryReport(report({
    accountId: null,
    identityStatus: 'PENDING_VERIFICATION',
    points: [],
    gaps: [],
    pointCount: 0,
    recordedBucketCount: 0,
    missingBucketCount: 0,
    incompleteRecordCount: 0,
    gapCount: 0,
  }), 'DEMO'), true)
  assert.equal(isEquityHistoryReport(report({
    accountId: null,
    identityStatus: 'VERIFIED',
  }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({
    identityStatus: 'PENDING_VERIFICATION',
  }), 'DEMO'), false)
})

test('an outside-window comparison anchor is marked and never counted as a sample', () => {
  const anchorBucketMs = bucketMs - 3_600_000
  const anchorSampledAt = anchorBucketMs + 12_000
  const anchor = {
    sampledAt: new Date(anchorSampledAt).toISOString(),
    sampledAtMs: anchorSampledAt,
    bucketStart: new Date(anchorBucketMs).toISOString(),
    bucketStartMs: anchorBucketMs,
    outsideQueryWindow: true,
    equity: 900,
    complete: true,
  }
  const anchored = report({
    from: new Date(bucketMs - 300_000).toISOString(),
    points: [recordedPoint({
      comparisonFrom: anchor.sampledAt,
      comparisonAnchorOutsideWindow: true,
    })],
    pointCount: 1,
    recordedBucketCount: 1,
    missingBucketCount: 0,
    excludedSampleCount: 1,
    outsideWindowAnchorCount: 1,
    comparisonAnchor: anchor,
    gaps: [],
    gapCount: 0,
  })
  assert.equal(isEquityHistoryReport(anchored, 'DEMO'), true)
  assert.equal(isEquityHistoryReport(report({
    outsideWindowAnchorCount: 1,
    comparisonAnchor: anchor,
  }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({
    points: [recordedPoint({ comparisonAnchorOutsideWindow: true })],
    outsideWindowAnchorCount: 0,
  }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({
    from: new Date(bucketMs - 300_000).toISOString(),
    points: [recordedPoint({
      comparisonFrom: new Date(anchorSampledAt + 1).toISOString(),
      comparisonAnchorOutsideWindow: true,
    })],
    pointCount: 1,
    recordedBucketCount: 1,
    missingBucketCount: 0,
    excludedSampleCount: 1,
    outsideWindowAnchorCount: 1,
    comparisonAnchor: anchor,
    gaps: [],
    gapCount: 0,
  }), 'DEMO'), false)
})

test('envelope counters must match the delivered points and gaps', () => {
  assert.equal(isEquityHistoryReport(report({ recordedBucketCount: 5 }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ missingBucketCount: 0 }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ pointCount: 9 }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ gapCount: 4 }), 'DEMO'), false)
  assert.equal(isEquityHistoryReport(report({ incompleteRecordCount: 3 }), 'DEMO'), false)
})

test('a disabled response carries no points and no gaps', () => {
  const disabled = report({
    enabled: false,
    points: [],
    gaps: [],
    pointCount: 0,
    recordedBucketCount: 0,
    missingBucketCount: 0,
    incompleteRecordCount: 0,
    gapCount: 0,
  })
  assert.equal(isEquityHistoryReport(disabled, 'DEMO'), true)
  assert.equal(isEquityHistoryReport(report({ enabled: false }), 'DEMO'), false)
})

test('an account that has never been sampled reports the whole window as missing', () => {
  const unsampled = report({
    points: [],
    gaps: [{
      from: new Date(previousBucketMs).toISOString(),
      to: new Date(bucketMs).toISOString(),
      bucketCount: 2016,
      reason: 'ACCOUNT_ID_UNAVAILABLE',
    }],
    pointCount: 0,
    recordedBucketCount: 0,
    missingBucketCount: 2016,
    incompleteRecordCount: 0,
    gapCount: 1,
  })
  assert.equal(isEquityHistoryReport(unsampled, 'DEMO'), true)
  assert.equal(isEquityHistoryReport(report({ missingBucketCount: 2016 }), 'DEMO'), false)
})

test('chart series keep real nulls instead of zero', () => {
  const series = equityChartSeries([missingPoint(), recordedPoint()])
  assert.equal(series.length, 2)
  assert.equal(series[0].equity, null)
  assert.equal(series[0].transferAdjustedChangeSincePrevious, null)
  assert.equal(series[1].equity, 1000)
  assert.equal(series[1].transferAdjustedChangeSincePrevious, 200)
  assert.equal(series.some(point => point.equity === 0), false)
})

test('the equity history window covers the last seven days', () => {
  const window = equityHistoryWindow(bucketMs)
  assert.equal(window.to, new Date(bucketMs).toISOString())
  assert.equal(window.from, new Date(bucketMs - 7 * 24 * 60 * 60 * 1000).toISOString())
  assert.equal(EQUITY_HISTORY_WINDOW_DAYS, 7)
  const path = equityHistoryPath('DEMO', window.from, window.to)
  assert.match(path, /^\/quant\/live\/equity-history\?from=.*&to=.*$/)
  assert.match(equityHistoryPath('REAL', window.from, window.to), /^\/quant\/real\/equity-history\?/)
})

test('the panel controller keeps environments isolated and never fabricates data', async () => {
  const requests = []
  const controller = createEquityHistoryPanelController({
    now: () => bucketMs,
    read: async (environment, path) => {
      requests.push([environment, path])
      return report({ environment })
    },
  })
  await controller.load({ environment: 'DEMO', connected: true })
  let state = controller.getState()
  assert.equal(state.report.environment, 'DEMO')
  assert.equal(state.error, '')
  assert.equal(state.loading, false)
  await controller.load({ environment: 'REAL', connected: true })
  state = controller.getState()
  assert.equal(state.report.environment, 'REAL')
  assert.equal(requests[0][0], 'DEMO')
  assert.equal(requests[1][0], 'REAL')
  assert.match(requests[0][1], /^\/quant\/live\/equity-history/)
  assert.match(requests[1][1], /^\/quant\/real\/equity-history/)
  controller.dispose()
})

test('the panel controller reports failures instead of substituting values', async () => {
  const controller = createEquityHistoryPanelController({
    read: async () => { throw Error('boom') },
  })
  await controller.load({ environment: 'DEMO', connected: true })
  const state = controller.getState()
  assert.equal(state.report, null)
  assert.notEqual(state.error, '')
  controller.dispose()
})

test('the equity chart keeps null breaks and never maps null to zero', () => {
  const source = readFileSync(new URL('../src/components/QuantEquityChart.vue', import.meta.url), 'utf8')
  assert.match(source, /variant: \{ type: String, default: 'daily' \}/)
  assert.match(source, /connectNulls: false/)
  assert.match(source, /value\(point\.equity\)/)
  assert.match(source, /value\(point\.transferAdjustedChangeSincePrevious\)/)
  assert.doesNotMatch(source, /Number\(point\.equity\)/)
  assert.doesNotMatch(source, /Number\(point\.transferAdjustedChangeSincePrevious\)/)
  assert.doesNotMatch(source, /connectNulls: true/)
  assert.match(source, /const unavailable = '不可用'/)
})

test('the equity history panel states the口径 difference and mounts only in income mode', () => {
  const source = readFileSync(new URL('../src/components/QuantEquityHistoryPanel.vue', import.meta.url), 'utf8')
  for (const text of [
    '权益曲线', '剔除划转后的变化', '实际权益', '资金占用',
    '已实现净收益', '不可直接相减', '不可用', '后台定时采样',
    '身份待核实', '身份已核验', '窗外采样排除', '窗外对比锚点',
    'sampledAt', '不计入本次窗内采样数',
  ]) assert.match(source, new RegExp(text))
  assert.match(source, /<script setup lang="ts">/)
  assert.match(source, /import type \{/)
  assert.match(source, /createEquityHistoryPanelController/)
  assert.match(source, /createQuantRequestClient/)
  assert.match(source, /createQuantScope/)
  assert.match(source, /v-if="enabled"/)
  assert.match(source, /variant="snapshot"/)
  assert.match(source, /report\.value\?\.enabled === true/)
  assert.doesNotMatch(source, /connectNulls:\s*true/)
  assert.doesNotMatch(source, /\?\?\s*0/)

  const desk = readFileSync(new URL('../src/components/AccountDesk.vue', import.meta.url), 'utf8')
  assert.match(desk, /import QuantEquityHistoryPanel from '\.\/QuantEquityHistoryPanel\.vue'/)
  const mounts = desk.match(/<QuantEquityHistoryPanel\b[^>]*\/>/g) || []
  assert.equal(mounts.length, 1)
  assert.match(mounts[0], /v-if="income"/)
  assert.match(mounts[0], /:key="identity"/)
  assert.match(mounts[0], /:real="env==='real'"/)
  assert.match(mounts[0], /:connected="!!snapshot"/)
  assert.match(mounts[0], /:reload-token="requestId"/)
})
