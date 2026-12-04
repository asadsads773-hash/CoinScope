import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, reactive, ref, watch } from 'vue'
import * as robustness from '../src/utils/quantRobustness.js'

const template = { id: 'double-ma', name: '双均线', allowedBars: ['1m', '15m', '4H'], warmupBars: { '1m': 100, '15m': 100, '4H': 100 }, parameters: [
  { key: 'fast_window', type: 'integer', min: 2, max: 98, label: '快均线周期', default: 10 },
  { key: 'slow_window', type: 'integer', min: 3, max: 99, label: '慢均线周期', default: 20 },
] }
const instrument = { instId: 'BTC-USDT-SWAP', ctVal: 0.01, minSz: 0.01, lotSz: 0.01, tickSz: 0.1, state: 'live', settleCcy: 'USDT' }
const costs = () => ({ capital: 100000, ratePercent: 0.05, slippageBps: 2 })
const selection = () => ({ template: structuredClone(template), form: { instId: instrument.instId, bar: '15m', unitVolume: 1 }, parameters: { fast_window: 10, slow_window: 20 }, instrument: { ...instrument } })
const period = (number = 0) => ({ start: `2026-10-0${number + 1}T00:00:00Z`, end: `2026-10-0${number + 2}T00:00:00Z`, tradingDays: 2,
  fillCount: 12, closedTradeCount: 4, netReturnPercent: 0.3, stressReturnPercent: -0.1, maxDrawdownPercent: -1.2, stressMaxDrawdownPercent: -1.4,
  totalCost: 0.2, stressTotalCost: 0.4, terminalPositionUnits: -1, terminalExitCost: 0.05 })
function sample(payload) {
  return { method: 'fixed-parameter-chronological', templateId: payload.templateId, instId: payload.instId, bar: payload.bar, bars: payload.bars,
    settings: { capital: payload.capital, rate: payload.rate, slippageBps: payload.slippageBps, unitVolume: payload.unitVolume, contractSize: 0.01, parameters: { ...payload.parameters } },
    baseline: period(), segments: [1, 2, 3].map(number => ({ ...period(number), number })),
    assessment: { status: 'INSUFFICIENT_EVIDENCE', reasons: ['交易次数不足，无法判断稳健性。'] }, warnings: ['未计历史资金费率。'], dataSource: 'OFFLINE_TEST' }
}

test('robustness payload uses current swap parameters, positive costs and contract units without account identity', () => {
  const chosen = selection()
  assert.equal(robustness.robustnessValidation(chosen, costs()), '')
  const payload = robustness.robustnessPayload(chosen, costs())
  assert.deepEqual(payload, { templateId: 'double-ma', instId: 'BTC-USDT-SWAP', bar: '15m', bars: 3000,
    unitVolume: 1, capital: 100000, rate: 0.0005, slippageBps: 2, parameters: { fast_window: 10, slow_window: 20 } })
  assert.equal(Object.hasOwn(payload, 'accountId'), false)
  chosen.parameters.fast_window = 30
  assert.match(robustness.robustnessValidation(chosen, costs()), /快均线周期/)
  chosen.parameters.fast_window = 10
  chosen.instrument.instId = 'ETH-USDT-SWAP'
  assert.match(robustness.robustnessValidation(chosen, costs()), /不一致/)
})

test('zero-cost, missing contract multiplier, flow-test and excessively long warmup cannot be presented as robust strategies', () => {
  const chosen = selection()
  assert.match(robustness.robustnessValidation(chosen, { ...costs(), ratePercent: 0 }), /手续费率/)
  assert.match(robustness.robustnessValidation(chosen, { ...costs(), slippageBps: 0 }), /滑点/)
  assert.equal(robustness.robustnessValidation(chosen, { ...costs(), ratePercent: 0.0001, slippageBps: 0.01 }), '')
  chosen.instrument.ctVal = 0
  assert.match(robustness.robustnessValidation(chosen, costs()), /合约乘数/)
  chosen.instrument.ctVal = 0.01
  chosen.template.warmupBars['15m'] = 2880
  chosen.form.bar = '15m'
  assert.match(robustness.robustnessValidation(chosen, costs()), /每段至少 100 根/)
  chosen.form.bar = '4H'
  assert.equal(robustness.robustnessValidation(chosen, costs()), '')
  chosen.template.id = 'test-strategy'
  assert.match(robustness.robustnessValidation(chosen, costs()), /仅用于检查交易流程/)
})

test('shorter histories remain explicit and change request identity', () => {
  const chosen = selection()
  const inputs = { ...costs(), bars: 400 }
  assert.equal(robustness.robustnessValidation(chosen, inputs), '')
  assert.equal(robustness.robustnessPayload(chosen, inputs).bars, 400)
  assert.notEqual(robustness.robustnessIdentity(chosen, inputs), robustness.robustnessIdentity(chosen, costs()))
  assert.match(robustness.robustnessValidation(chosen, { ...inputs, bars: 399 }), /400 至 3,000/)
})

test('results reject missing or mismatched identities, costs and malformed time segments', () => {
  const payload = robustness.robustnessPayload(selection(), costs())
  const result = sample(payload)
  assert.equal(robustness.validRobustnessResult(result, payload), true)
  for (const bad of [
    { ...result, templateId: 'tsmom' }, { ...result, instId: 'ETH-USDT-SWAP' }, { ...result, bar: '4H' },
    { ...result, settings: { ...result.settings, rate: 0 } }, { ...result, segments: result.segments.slice(1) },
    { ...result, settings: { ...result.settings, parameters: { fast_window: 11, slow_window: 20 } } },
    { ...result, baseline: { ...result.baseline, netReturnPercent: null } },
    { ...result, baseline: { ...result.baseline, start: 'invalid' } },
    { ...result, assessment: { status: 'PROFIT_GUARANTEED', reasons: [] } },
  ]) assert.equal(robustness.validRobustnessResult(bad, payload), false)
  assert.equal(robustness.robustnessPercent(1.234, true), '+1.23%')
  assert.equal(robustness.robustnessPercent(0.004855767, true), '+0.004856%')
  assert.equal(robustness.robustnessPercent(NaN), '—')
})

test('cost diagnostics accept signed thresholds, preserve old reports and reject malformed new evidence', () => {
  const payload = robustness.robustnessPayload(selection(), costs())
  const result = sample(payload)
  const diagnostic = { grossPnl: 30, grossReturnPercent: 0.03, tradedNotional: 40000,
    terminalExitNotional: 2000, evaluatedNotional: 42000, assumedCostBps: 7, breakEvenCostBps: 7.142857 }
  assert.equal(robustness.validRobustnessResult(result, payload), true)
  result.baseline.costDiagnostics = diagnostic
  assert.equal(robustness.validRobustnessResult(result, payload), true)
  for (const breakEvenCostBps of [-3, 0, 7]) {
    result.baseline.costDiagnostics = { ...diagnostic, breakEvenCostBps }
    assert.equal(robustness.validRobustnessResult(result, payload), true)
  }
  result.baseline.costDiagnostics = { ...diagnostic, tradedNotional: 0, terminalExitNotional: 0, evaluatedNotional: 0, breakEvenCostBps: null }
  assert.equal(robustness.validRobustnessResult(result, payload), true)
  for (const bad of [null, {}, { ...diagnostic, breakEvenCostBps: null },
    { ...diagnostic, breakEvenCostBps: Infinity }, { ...diagnostic, tradedNotional: -1 },
    { ...diagnostic, grossPnl: '30' }, { ...diagnostic, assumedCostBps: 0 }]) {
    result.baseline.costDiagnostics = bad
    assert.equal(robustness.validRobustnessResult(result, payload), false)
  }
  assert.equal(robustness.robustnessCostBps(-0.125), '-0.125 bps')
  assert.equal(robustness.robustnessCostBps(0), '0 bps')
  assert.equal(robustness.robustnessCostBps(null), '无成交')
  assert.equal(robustness.robustnessCostBps(undefined), '—')
})

const composableSource = readFileSync(new URL('../src/composables/useQuantRobustness.js', import.meta.url), 'utf8')
  .replace(/^import .*$/gm, '').replace('export function ', 'function ')
function fixture() {
  const chosen = reactive(selection()), inputs = reactive(costs()), requests = []
  let unmount
  const context = vm.createContext({ computed, ref, watch, AbortController, ...robustness,
    onBeforeUnmount: callback => { unmount = callback },
    api: { post: (path, payload, config) => new Promise((resolve, reject) => requests.push({ path, payload, config, resolve: data => resolve({ data }), reject })) },
  })
  vm.runInContext(`${composableSource}\nglobalThis.useFeed = useQuantRobustness`, context)
  const feed = context.useFeed(() => chosen, inputs)
  return { chosen, inputs, requests, feed, unmount: () => unmount() }
}

test('verification posts only a read-only public endpoint and clears evidence when selected parameters change', async () => {
  const f = fixture()
  const pending = f.feed.run()
  assert.equal(f.requests[0].path, '/quant/robustness')
  assert.equal(f.requests[0].config.headers, undefined)
  assert.equal(f.feed.loading.value, true)
  f.requests[0].resolve(sample(f.requests[0].payload))
  assert.equal(await pending, true)
  assert.ok(f.feed.data.value)
  for (const change of [() => { f.chosen.parameters.fast_window = 11 }, () => { f.inputs.slippageBps = 3 }, () => { f.chosen.form.unitVolume = 2 }, () => { f.chosen.form.bar = '4H' }, () => { f.chosen.instrument.ctValCcy = 'BTC' }, () => { f.chosen.instrument.ctType = 'linear' }]) {
    change()
    assert.equal(f.feed.data.value, null)
    const next = f.feed.run()
    const request = f.requests.at(-1)
    request.resolve(sample(request.payload))
    assert.equal(await next, true)
  }
  f.unmount()
})

test('late responses cannot repopulate old parameter evidence even when transport ignores cancellation', async () => {
  const f = fixture()
  const older = f.feed.run()
  f.chosen.form.bar = '4H'
  assert.equal(f.requests[0].config.signal.aborted, true)
  assert.equal(f.feed.loading.value, false)
  const newer = f.feed.run()
  f.requests[1].resolve(sample(f.requests[1].payload))
  assert.equal(await newer, true)
  f.requests[0].resolve(sample(f.requests[0].payload))
  assert.equal(await older, false)
  assert.equal(f.feed.data.value.bar, '4H')
  f.unmount()
})

test('read failures expose useful Chinese errors and unmounting rejects in-flight evidence', async () => {
  const f = fixture()
  const first = f.feed.run()
  f.requests[0].reject({ response: { data: { detail: '连续历史行情不足，请换用品种或周期。' } } })
  assert.equal(await first, false)
  assert.match(f.feed.error.value, /连续历史行情不足/)
  const pending = f.feed.run()
  assert.equal(f.feed.error.value, '')
  f.unmount()
  assert.equal(f.requests[1].config.signal.aborted, true)
  f.requests[1].resolve(sample(f.requests[1].payload))
  assert.equal(await pending, false)
  assert.equal(f.feed.data.value, null)
})
