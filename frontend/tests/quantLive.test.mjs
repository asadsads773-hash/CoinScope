import assert from 'node:assert/strict'
import test from 'node:test'
import { activeLiveSession, liveLogText, liveSessionDisplayStatus, quantLiveParameterLabel, quantLivePayload, quantLiveReconciliation, quantLiveSignalVariables, quantLiveValidation, quantLiveVariableLabel } from '../src/utils/quantLive.js'

const template = { id: 'double-ma', allowedBars: ['1m', '15m'], parameters: [{ key: 'fast_window', label: '快均线周期', type: 'integer', min: 2, max: 98 }, { key: 'slow_window', label: '慢均线周期', type: 'integer', min: 3, max: 99 }] }
const form = { instId: 'BTC-USDT-SWAP', bar: '15m', unitVolume: 1 }
const parameters = { fast_window: 10, slow_window: 20 }
const instrument = { instId: form.instId, minSz: 0.01, lotSz: 0.01, tickSz: 0.1, ctVal: 0.01, ctValCcy: 'BTC' }

test('retired template metadata blocks new selection only for the exact contract and timeframe', () => {
  const scoped = { id: 'dual-thrust', allowedBars: ['15m', '4H'], parameters: [],
    retiredFor: [{ instId: form.instId, bar: '4H' }] }
  assert.match(quantLiveValidation(scoped, { ...form, bar: '4H' }, {}, instrument), /已从 BTC 永续 4 小时下架/)
  assert.equal(quantLiveValidation(scoped, form, {}, instrument), '')
  const other = { ...form, instId: 'XAU-USDT-SWAP', bar: '4H' }
  assert.equal(quantLiveValidation(scoped, other, {}, { ...instrument, instId: other.instId }), '')
})

const reconciledAt = '2026-11-06T06:10:00Z'
function checkedSession(status = 'EXTERNAL_CHANGE', values = {}) {
  return { status: 'RUNNING', positionUnits: 1, reconciliation: {
    status, actualNetContracts: 0, managedNetContracts: 1, differenceContracts: -1,
    checkedAt: reconciledAt, ...values,
  } }
}

test('a manual close displays the exchange zero without rewriting the historical strategy ledger', () => {
  const session = checkedSession()
  const reconciliation = quantLiveReconciliation(session)
  assert.equal(reconciliation.actualNetContracts, 0)
  assert.equal(reconciliation.managedNetContracts, 1)
  assert.equal(reconciliation.externalFlat, true)
  assert.equal(reconciliation.checkedAt, reconciledAt)
  assert.equal(session.positionUnits, 1)
  assert.deepEqual(liveSessionDisplayStatus(session), { label: '待核对', className: 'reconciliation' })
})

test('a failed refresh hides the old actual position and leaves terminal session states truthful', () => {
  const previous = checkedSession('MATCHED', { actualNetContracts: 1, differenceContracts: 0 })
  assert.equal(quantLiveReconciliation(previous, false).actualNetContracts, null)
  assert.equal(quantLiveReconciliation(previous, false).checkedAt, null)
  assert.equal(liveSessionDisplayStatus(previous, false).label, '等待更新')
  assert.equal(liveSessionDisplayStatus({ ...previous, status: 'ERROR' }).label, '运行异常')
  assert.equal(liveSessionDisplayStatus({ ...previous, status: 'STOPPED' }).label, '已停止')
  assert.equal(liveSessionDisplayStatus({ ...previous, status: 'STOPPING' }).label, '正在停止')
})

test('a fresh account zero remains visible when its per-strategy reconciliation is unavailable', () => {
  const session = checkedSession('UNAVAILABLE', { managedNetContracts: null, differenceContracts: null, message: '委托详情暂未读取完整。' })
  const reconciliation = quantLiveReconciliation(session)
  assert.equal(reconciliation.actualNetContracts, 0)
  assert.equal(reconciliation.managedNetContracts, null)
  assert.equal(reconciliation.differenceContracts, null)
  assert.equal(reconciliation.message, '委托详情暂未读取完整。')
  assert.equal(reconciliation.externalFlat, false)
  assert.equal(liveSessionDisplayStatus(session).label, '等待更新')
})

test('missing or malformed exchange quantities never become an apparent flat position', () => {
  for (const value of [null, undefined, '', false, 'invalid', Number.NaN]) {
    const reconciliation = quantLiveReconciliation(checkedSession('UNAVAILABLE', { actualNetContracts: value }))
    assert.equal(reconciliation.actualNetContracts, null)
    assert.equal(reconciliation.externalFlat, false)
  }
  assert.equal(quantLiveReconciliation(checkedSession('MATCHED', { checkedAt: null })).actualNetContracts, null)
  assert.equal(quantLiveReconciliation({}).actualNetContracts, null)
})

test('a foreign pending order is pending reconciliation without falsely claiming a manual close', () => {
  const session = checkedSession('EXTERNAL_CHANGE', { managedNetContracts: 0, differenceContracts: 0, message: '发现无归属挂单，等待核对。' })
  const reconciliation = quantLiveReconciliation(session)
  assert.equal(reconciliation.externalFlat, false)
  assert.equal(reconciliation.message, '发现无归属挂单，等待核对。')
  assert.equal(liveSessionDisplayStatus(session).label, '待核对')
  const matched = checkedSession('MATCHED', { managedNetContracts: 0, differenceContracts: 0 })
  assert.equal(liveSessionDisplayStatus(matched).label, '运行中')
})

test('flat confirmation requires a fresh, explicitly eligible exchange-flat reconciliation', () => {
  const eligible = checkedSession('EXTERNAL_CHANGE', { actualNetContracts: 0, managedNetContracts: -1, differenceContracts: 1, canConfirmFlat: true })
  assert.equal(quantLiveReconciliation(eligible).canConfirmFlat, true)
  assert.equal(quantLiveReconciliation(eligible, false).canConfirmFlat, false)
  const external = checkedSession('EXTERNAL_CHANGE', { actualNetContracts: 1, managedNetContracts: 0, differenceContracts: 1, canConfirmFlat: true })
  assert.equal(quantLiveReconciliation(external).canConfirmFlat, false)
})

test('signal variables omit the engine position so it cannot appear as another current account position', () => {
  assert.deepEqual(quantLiveSignalVariables({ variables: { pos: 1, fast_ma0: 100, slow_ma0: 101, inited: true, nested: {}, absent: null } }),
    [['fast_ma0', 100], ['slow_ma0', 101], ['inited', true]])
  assert.deepEqual(quantLiveSignalVariables(null), [])
})

test('recovering instance remains active so its owner can stop it',()=>{
  assert.equal(activeLiveSession({status:'RECOVERING'}),true)
})

test('live payload uses exchange contracts and omits historical account and cost settings', () => {
  assert.equal(quantLiveValidation(template, form, parameters, instrument), '')
  const payload = quantLivePayload(template, { ...form, capital: 100000, rate: 0.001 }, { ...parameters, arbitrary: 99 }, instrument)
  assert.deepEqual(payload, { templateId: 'double-ma', instId: 'BTC-USDT-SWAP', bar: '15m', unitVolume: 1, priceTick: 0.1, parameters })
})

test('contract min size, quantity step, precision and metadata are required', () => {
  for (const volume of ['', null, true, 0, -1, Infinity, 101, 0.001, 0.015, 0.010000001]) assert.notEqual(quantLiveValidation(template, { ...form, unitVolume: volume }, parameters, instrument), '', `${volume}`)
  for (const volume of [0.01, 0.03, 1, 100]) assert.equal(quantLiveValidation(template, { ...form, unitVolume: volume }, parameters, instrument), '')
  assert.notEqual(quantLiveValidation(template, form, parameters), '')
  assert.notEqual(quantLiveValidation(template, form, parameters, { ...instrument, tickSz: null }), '')
})

test('live parameters retain strict ranges, MA order and boolean types', () => {
  assert.notEqual(quantLiveValidation(template, form, { fast_window: 20, slow_window: 10 }, instrument), '')
  assert.notEqual(quantLiveValidation(template, form, { fast_window: 10.5, slow_window: 20 }, instrument), '')
  assert.notEqual(quantLiveValidation(template, { ...form, bar: '4H' }, parameters, instrument), '')
  assert.notEqual(quantLiveValidation(template, { ...form, instId: 'BTC-USDT' }, parameters, instrument), '')
  const execution = { id: 'test-strategy', allowedBars: ['15m'], parameters: [{ key: 'test_stop', label: '停止单', type: 'boolean' }] }
  for (const value of [true, false]) {
    assert.equal(quantLiveValidation(execution, form, { test_stop: value }, instrument), '')
    assert.equal(quantLivePayload(execution, form, { test_stop: value }, instrument).parameters.test_stop, value)
  }
  assert.notEqual(quantLiveValidation(execution, form, { test_stop: 'false' }, instrument), '')
})

test('active states include transition states and structured logs remain readable', () => {
  for (const status of ['STARTING', 'RUNNING', 'STOPPING']) assert.equal(activeLiveSession({ status }), true)
  for (const status of ['STOPPED', 'ERROR', 'FAILED', undefined]) assert.equal(activeLiveSession({ status }), false)
  assert.equal(liveLogText('收到报价'), '收到报价')
  assert.equal(liveLogText({ message: '已撤单', time: '2026-10-10' }), '已撤单')
})

test('ATR mean capacity still applies during live warmup', () => {
  const atr = { id: 'atr-rsi', parameters: [{ key: 'atr_length', type: 'integer', min: 2, max: 99 }, { key: 'atr_ma_length', type: 'integer', min: 2, max: 99 }] }
  assert.equal(quantLiveValidation(atr, form, { atr_length: 50, atr_ma_length: 50 }, instrument), '')
  assert.notEqual(quantLiveValidation(atr, form, { atr_length: 50, atr_ma_length: 51 }, instrument), '')
})

test('live parameter copy describes quote callbacks and mapped strategy units accurately', () => {
  assert.equal(quantLiveParameterLabel('test-strategy', { key: 'test_trigger', label: '根 K 线' }), '每项测试间隔（次报价）')
  assert.equal(quantLiveParameterLabel('turtle-signal', { key: 'fixed_size', label: '每个持仓单位张数' }), '每次交易单位数')
  assert.equal(quantLiveVariableLabel('tick_count'), '实时报价计数')
})

test('live custom strategy validates ADX and reversion thresholds while preserving annual-percent risk parameters', () => {
  const custom = { id: 'adx-regime', origin: 'coinscope', allowedBars: ['15m'], parameters: [
    { key: 'adx_lower', type: 'number', min: 0, max: 100 }, { key: 'adx_upper', type: 'number', min: 0, max: 100 },
    { key: 'entry_z', type: 'number', min: .1, max: 10 }, { key: 'exit_z', type: 'number', min: 0, max: 10 },
    { key: 'target_volatility', type: 'number', min: 0, max: 200 }, { key: 'volatility_window', type: 'integer', min: 2, max: 100 }, { key: 'max_position', type: 'number', min: .000001, max: 100 },
  ] }
  const values = { adx_lower: 20, adx_upper: 25, entry_z: 2, exit_z: .5, target_volatility: 20, volatility_window: 20, max_position: 1 }
  assert.equal(quantLiveValidation(custom, form, values, instrument), '')
  assert.equal(quantLivePayload(custom, form, values, instrument).parameters.target_volatility, 20)
  assert.match(quantLiveValidation(custom, form, { ...values, adx_lower: 30 }, instrument), /震荡 ADX/)
  assert.match(quantLiveValidation(custom, form, { ...values, exit_z: 3 }, instrument), /离场 Z-score/)
  assert.equal(quantLiveParameterLabel('adx-regime', { key: 'target_volatility' }), '目标年化波动率（%）')
  assert.equal(quantLiveVariableLabel('risk_factor'), '仓位缩放系数')
})


test('USDT input sends notional only and leaves exchange rounding to the server', () => {
  const amountForm = { instId: form.instId, bar: form.bar, unitNotionalUsdt: 100 }
  assert.equal(quantLiveValidation(template, amountForm, parameters, instrument), '')
  const payload = quantLivePayload(template, amountForm, parameters, instrument)
  assert.equal(payload.unitNotionalUsdt, 100)
  assert.equal(Object.hasOwn(payload, 'unitVolume'), false)
  for (const value of ['', null, true, 0, -1, Infinity, 100000001, 0.000000001])
    assert.notEqual(quantLiveValidation(template, { ...amountForm, unitNotionalUsdt: value }, parameters, instrument), '')
})

test('isolated leverage is sent only when entered and respects the selected contract limit', () => {
  const spec = { ...instrument, maxLeverage: 10 }
  assert.equal(Object.hasOwn(quantLivePayload(template, { ...form, leverage: '' }, parameters, spec), 'leverage'), false)
  assert.equal(quantLiveValidation(template, { ...form, leverage: 2.5 }, parameters, spec), '')
  assert.equal(quantLivePayload(template, { ...form, leverage: 2.5 }, parameters, spec).leverage, 2.5)
  for (const leverage of [0, 0.5, 10.01, Infinity, true, 2.000000001]) {
    assert.match(quantLiveValidation(template, { ...form, leverage }, parameters, spec), /逐仓杠杆/)
  }
})

test('strategy leverage is capped at twenty and cannot inherit a known higher value', () => {
  const spec = { ...instrument, maxLeverage: 100 }
  assert.equal(quantLiveValidation(template, { ...form, leverage: 20 }, parameters, spec, 100), '')
  assert.equal(quantLiveValidation(template, { ...form, leverage: '' }, parameters, spec, 20), '')
  assert.match(quantLiveValidation(template, { ...form, leverage: 20.01 }, parameters, spec), /1 至 20 倍/)
  assert.match(quantLiveValidation(template, { ...form, leverage: '' }, parameters, spec, 100), /当前逐仓杠杆为 100 倍/)
})
