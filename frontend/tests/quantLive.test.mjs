import assert from 'node:assert/strict'
import test from 'node:test'
import { activeLiveSession, liveLogText, quantLiveParameterLabel, quantLivePayload, quantLiveValidation, quantLiveVariableLabel } from '../src/utils/quantLive.js'

const template = { id: 'double-ma', allowedBars: ['1m', '15m'], parameters: [{ key: 'fast_window', label: '快均线周期', type: 'integer', min: 2, max: 98 }, { key: 'slow_window', label: '慢均线周期', type: 'integer', min: 3, max: 99 }] }
const form = { instId: 'BTC-USDT-SWAP', bar: '15m', unitVolume: 1 }
const parameters = { fast_window: 10, slow_window: 20 }
const instrument = { instId: form.instId, minSz: 0.01, lotSz: 0.01, tickSz: 0.1, ctVal: 0.01, ctValCcy: 'BTC' }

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
