import assert from 'node:assert/strict'
import test from 'node:test'
import { allowedQuantBars, customQuantParameterValidation, minimumQuantBars, quantParameterGroups, quantPayload, quantSourceUrl, quantTemplateGroups, quantTemplateOrigin, quantValidation } from '../src/utils/quantBacktest.js'

const doubleMa = {
  id: 'double-ma', allowedBars: ['1m', '15m', '1H', '4H'], minimumBars: { '1m': 300, '15m': 300 },
  parameters: [{ key: 'fast_window', label: '快均线周期', type: 'integer', default: 10, min: 2, max: 98 }, { key: 'slow_window', label: '慢均线周期', type: 'integer', default: 20, min: 3, max: 99 }],
}
const boll = { id: 'boll-channel', allowedBars: ['1m', '15m'], minimumBars: { '1m': 1800, '15m': 300 }, parameters: [{ key: 'fixed_size', label: '每次交易张数', type: 'number', default: 1, min: 0.000001, max: 100 }] }
const settings = { instId: 'BTC-USDT', bar: '15m', bars: '1000', capital: '100000', ratePercent: '0.1', slippage: '0', size: '1', priceTick: '0.01' }

test('UI percentage converts once while trade quantity and contract multiplier remain distinct', () => {
  const parameters = { fast_window: '10', slow_window: '20', arbitrary: 99 }
  assert.equal(quantValidation(doubleMa, settings, parameters), '')
  const payload = quantPayload(doubleMa, settings, parameters)
  assert.equal(payload.rate, 0.001)
  assert.equal(payload.size, 1)
  assert.deepEqual(payload.parameters, { fast_window: 10, slow_window: 20 })
  assert.equal(typeof payload.bars, 'number')
  const contractPayload = quantPayload(boll, { ...settings, size: '0.1' }, { fixed_size: '0.25' })
  assert.equal(contractPayload.size, 0.1)
  assert.equal(contractPayload.parameters.fixed_size, 0.25)
})

test('Bollinger template restricts bar intervals and enforces its longer minute warmup', () => {
  assert.deepEqual(allowedQuantBars(boll).map(bar => bar.value), ['1m', '15m'])
  assert.equal(minimumQuantBars(boll, '1m'), 1800)
  assert.match(quantValidation(boll, { ...settings, bar: '1m' }, { fixed_size: 1 }), /1,800/)
  assert.equal(quantValidation(boll, { ...settings, bar: '1m', bars: 1800 }, { fixed_size: 1 }), '')
  assert.match(quantValidation(boll, { ...settings, bar: '4H' }, { fixed_size: 1 }), /支持/)
})

test('moving average periods reject inversion, fractional counts and upstream array overflow', () => {
  for (const parameters of [{ fast_window: 20, slow_window: 20 }, { fast_window: 30, slow_window: 20 }]) assert.match(quantValidation(doubleMa, settings, parameters), /快均线周期需小于/)
  for (const parameters of [{ fast_window: 10.5, slow_window: 20 }, { fast_window: 10, slow_window: 100 }, { fast_window: '', slow_window: 20 }]) assert.notEqual(quantValidation(doubleMa, settings, parameters), '')
})

test('blank, nonfinite and out-of-range cost settings cannot become a valid zero', () => {
  const parameters = { fast_window: 10, slow_window: 20 }
  for (const [key, value] of [['ratePercent', ''], ['ratePercent', 1.1], ['slippage', ''], ['slippage', -1], ['capital', 9999], ['size', 0], ['priceTick', Infinity], ['bars', 1000.5]]) {
    assert.notEqual(quantValidation(doubleMa, { ...settings, [key]: value }, parameters), '', `${key}=${value}`)
  }
  assert.equal(quantValidation(doubleMa, { ...settings, capital: 10000, ratePercent: 0, slippage: 100000, priceTick: 0.00000001 }, parameters), '')
})

test('strategy source links accept HTTPS official GitHub URLs and reject executable schemes', () => {
  const source = 'https://github.com/vnpy/vnpy_ctastrategy/blob/commit/strategy.py'
  assert.equal(quantSourceUrl(source), source)
  for (const value of ['javascript:alert(1)', 'http://github.com/vnpy', 'https://github.com.evil.example/vnpy', undefined]) assert.equal(quantSourceUrl(value), '')
})

test('boolean parameters preserve both true and false instead of becoming numeric values', () => {
  const execution = { id: 'execution-example', allowedBars: ['15m'], parameters: [{ key: 'stop_order', label: '停止单', type: 'boolean', default: false }, { key: 'test_trigger', label: '触发周期', type: 'integer', min: 1, max: 50 }] }
  for (const value of [true, false]) {
    const parameters = { stop_order: value, test_trigger: '10' }
    assert.equal(quantValidation(execution, settings, parameters), '')
    const payload = quantPayload(execution, settings, parameters)
    assert.equal(payload.parameters.stop_order, value)
    assert.equal(typeof payload.parameters.stop_order, 'boolean')
    assert.equal(payload.parameters.test_trigger, 10)
  }
  for (const value of ['false', 'true', 0, 1, '', null]) assert.match(quantValidation(execution, settings, { stop_order: value, test_trigger: 10 }), /开启或关闭/)
  assert.notEqual(quantValidation(execution, settings, { stop_order: false, test_trigger: true }), '')
})

test('ATR averaging periods cannot exceed the official 100-bar array capacity', () => {
  const atrRsi = { id: 'atr-rsi', parameters: [{ key: 'atr_length', label: 'ATR 周期', type: 'integer', min: 2, max: 99 }, { key: 'atr_ma_length', label: 'ATR 均值周期', type: 'integer', min: 2, max: 99 }] }
  assert.equal(quantValidation(atrRsi, settings, { atr_length: 50, atr_ma_length: 50 }), '')
  assert.match(quantValidation(atrRsi, settings, { atr_length: 50, atr_ma_length: 51 }), /之和需不超过 100/)
})

test('all nine templates remain selectable in metadata groups and unknown future templates are retained', () => {
  const ids = ['double-ma', 'boll-channel', 'atr-rsi', 'dual-thrust', 'king-keltner', 'multi-signal', 'multi-timeframe', 'test-strategy', 'turtle-signal']
  const templates = ids.map(id => ({ id }))
  const grouped = quantTemplateGroups(templates)
  assert.deepEqual(grouped.map(group => group.templates.length), [2, 4, 2, 1])
  assert.deepEqual(grouped.flatMap(group => group.templates.map(template => template.id)).sort(), [...ids].sort())
  const additional = quantTemplateGroups([...templates, { id: 'future-example', category: '其他官方示例' }])
  assert.equal(additional.at(-1).label, '其他官方示例')
  assert.equal(additional.at(-1).templates[0].id, 'future-example')
})

test('additional strategies use their metadata-only interval and warmup limits', () => {
  const multiTimeframe = { id: 'multi-timeframe', allowedBars: ['1m'], minimumBars: { '1m': 1800 }, parameters: [] }
  assert.deepEqual(allowedQuantBars(multiTimeframe).map(bar => bar.value), ['1m'])
  assert.match(quantValidation(multiTimeframe, settings, {}), /支持/)
  assert.match(quantValidation(multiTimeframe, { ...settings, bar: '1m' }, {}), /1,800/)
  assert.equal(quantValidation(multiTimeframe, { ...settings, bar: '1m', bars: 1800 }, {}), '')
  const dualThrust = { id: 'dual-thrust', allowedBars: ['1m', '15m', '1H', '4H'], minimumBars: { '1m': 3000, '15m': 400, '1H': 300, '4H': 300 }, parameters: [] }
  assert.equal(minimumQuantBars(dualThrust, '1m'), 3000)
  assert.match(quantValidation(dualThrust, { ...settings, bar: '15m', bars: 300 }, {}), /400/)
})

test('custom priority groups preserve all upstream examples and distinguish their origins', () => {
  const original = ['double-ma', 'boll-channel', 'atr-rsi', 'dual-thrust', 'king-keltner', 'multi-signal', 'multi-timeframe', 'test-strategy', 'turtle-signal'].map(id => ({ id, origin: 'vnpy' }))
  const custom = ['adx-regime', 'tsmom', 'zscore-reversion', 'supertrend', 'squeeze'].map((id, index) => ({ id, origin: 'coinscope', priority: index < 3 ? 'P0' : 'P1', category: '趋势跟随' }))
  const groups = quantTemplateGroups([...original, ...custom])
  assert.deepEqual(groups.slice(0, 2).map(group => [group.label, group.templates.length]), [['P0 · 核心策略', 3], ['P1 · 趋势与波动', 2]])
  assert.equal(groups.flatMap(group => group.templates).length, 14)
  assert.deepEqual(groups.flatMap(group => group.templates).map(item => item.id).sort(), [...original, ...custom].map(item => item.id).sort())
  assert.equal(quantTemplateOrigin(custom[0]), '自定义策略')
  assert.equal(quantTemplateOrigin(original[0]), 'vn.py 示例')
  assert.equal(quantTemplateOrigin({ id: 'future' }), '策略模板')
  assert.equal(quantSourceUrl(''), '')
})

test('shared volatility controls remain in payload with distinct risk grouping and strict custom thresholds', () => {
  const custom = { id: 'adx-regime', origin: 'coinscope', parameters: [
    { key: 'adx_lower', type: 'number', min: 0, max: 100 }, { key: 'adx_upper', type: 'number', min: 0, max: 100 },
    { key: 'entry_z', type: 'number', min: .1, max: 10 }, { key: 'exit_z', type: 'number', min: 0, max: 10 },
    { key: 'target_volatility', type: 'number', min: 0, max: 200 }, { key: 'volatility_window', type: 'integer', min: 2, max: 100 }, { key: 'max_position', type: 'number', min: .000001, max: 100 },
  ] }
  const params = { adx_lower: 20, adx_upper: 25, entry_z: 2, exit_z: .5, target_volatility: 20, volatility_window: 20, max_position: 1 }
  assert.equal(quantValidation(custom, settings, params), '')
  assert.deepEqual(quantParameterGroups(custom).risk.map(parameter => parameter.key), ['target_volatility', 'volatility_window', 'max_position'])
  assert.equal(quantPayload(custom, settings, params).parameters.target_volatility, 20)
  assert.equal(quantValidation(custom, settings, { ...params, target_volatility: 0 }), '')
  assert.match(quantValidation(custom, settings, { ...params, adx_lower: 25 }), /震荡 ADX/)
  assert.match(quantValidation(custom, settings, { ...params, exit_z: 2 }), /离场 Z-score/)
  assert.notEqual(quantValidation(custom, settings, { ...params, volatility_window: 20.5 }), '')
  assert.equal(customQuantParameterValidation({ id: 'zscore-reversion', origin: 'coinscope' }, { entry_z: 2, exit_z: 3 }), '离场 Z-score 阈值需小于入场阈值。')
})
