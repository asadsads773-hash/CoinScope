import assert from 'node:assert/strict'
import test from 'node:test'
import { quantPresetFitsMarket, quantPresetMarket, quantStrategyMarketLabel, quantTuningGroups, quantTuningParameters, quantTuningPreset } from '../src/utils/quantTuning.js'

const template = (id, keys) => ({
  id, allowedBars: ['15m', '4H'],
  parameters: keys.map(key => ({ key, min: 0, max: 120, type: 'number' })),
})

test('selects all eight exact contract and period combinations', () => {
  const expected = [
    ['BTC', '15m', 25, 3.2], ['BTC', '4H', 23, 3.5],
    ['QQQ', '15m', 22, 2.5], ['QQQ', '4H', 20, 3.1],
    ['XAU', '15m', 23, 2.7], ['XAU', '4H', 22, 3],
    ['SPY', '15m', 21, 2.4], ['SPY', '4H', 20, 3],
  ]
  const supertrend = template('supertrend', ['atr_window', 'atr_multiplier'])
  for (const [coin, bar, adx, multiplier] of expected) {
    const preset = quantTuningPreset(`${coin}-USDT-SWAP`, bar)
    assert.equal(preset.adx, adx)
    assert.deepEqual(quantTuningParameters(preset, supertrend, bar), {
      atr_window: bar === '15m' ? 10 : 14, atr_multiplier: multiplier,
    })
  }
  assert.equal(quantTuningPreset('XAUT-USDT', '4H'), null)
  assert.equal(quantTuningPreset('BTC-USDT-SWAP', '1H'), null)
  assert.equal(quantTuningPreset('constructor', '15m'), null)
})

test('apply only parameters supported by the selected strategy schema', () => {
  const preset = quantTuningPreset('QQQ-USDT-SWAP', '15m')
  assert.deepEqual(quantTuningParameters(preset, template('dual-thrust', ['k1', 'k2']), '15m'), { k1: 0.45, k2: 0.45 })
  assert.equal(quantTuningParameters(preset, template('dual-thrust', ['k1']), '15m'), null)
  assert.equal(quantTuningParameters(preset, template('test-strategy', ['test_trigger']), '15m'), null)
})

test('the same ADX can classify differently across periods and groups follow actual strategy rules', () => {
  assert.equal(quantPresetMarket(quantTuningPreset('BTC-USDT-SWAP', '15m'), 23), 'transition')
  assert.equal(quantPresetMarket(quantTuningPreset('BTC-USDT-SWAP', '4H'), 23), 'trend')
  assert.equal(quantPresetMarket(quantTuningPreset('BTC-USDT-SWAP', '4H'), 18), 'range')
  assert.equal(quantPresetMarket(quantTuningPreset('BTC-USDT-SWAP', '4H'), null), 'unknown')
  for (const id of ['double-ma', 'tsmom', 'supertrend', 'atr-rsi', 'boll-channel', 'dual-thrust', 'turtle-signal']) {
    assert.equal(quantStrategyMarketLabel(id), '单边趋势')
    assert.equal(quantPresetFitsMarket(id, 'range'), false)
  }
  assert.equal(quantPresetFitsMarket('adx-regime', 'range'), true)
  assert.equal(quantPresetFitsMarket('squeeze', 'transition'), true)
  assert.deepEqual(quantTuningGroups(['squeeze', 'ema-cross', 'zscore-reversion'].map(id => ({ id })), 'range')
    .map(group => group.label), ['区间震荡', '单边趋势', '震荡转突破'])
})

test('alternative breakout templates use the shared period starting points where a contract has no dedicated preset', () => {
  const qqq = quantTuningPreset('QQQ-USDT-SWAP', '15m')
  assert.deepEqual(quantTuningParameters(qqq, template('turtle-signal', ['entry_window', 'exit_window']), '15m'),
    { entry_window: 20, exit_window: 10 })
  const btc = quantTuningPreset('BTC-USDT-SWAP', '4H')
  assert.deepEqual(quantTuningParameters(btc, template('dual-thrust', ['k1', 'k2']), '4H'), { k1: 0.5, k2: 0.5 })
  assert.deepEqual(quantTuningParameters(btc, template('double-ma', ['fast_window', 'slow_window']), '4H'),
    { fast_window: 20, slow_window: 99 })
  assert.deepEqual(quantTuningParameters(btc, template('ema-cross', ['fast_window', 'slow_window']), '4H'),
    { fast_window: 20, slow_window: 100 })
})
