import test from 'node:test'
import assert from 'node:assert/strict'
import { chartPriceWindow } from '../src/utils/chartPriceWindow.js'

function originalWindow(candles, zoom, price) {
  const total = candles.length
  const visible = candles.slice(Math.floor((total - 1) * zoom.start / 100),
    Math.min(total, Math.ceil((total - 1) * zoom.end / 100) + 1))
  const low = Math.min(...visible.map(item => Number(item.low)))
  const high = Math.max(...visible.map(item => Number(item.high)))
  const center = zoom.end >= 99.99 ? price : (high + low) / 2
  const span = Math.max(high - low, Math.abs(center) * 0.001, Number.EPSILON)
  let min = center - span * 0.55
  let max = center + span * 0.45
  if (min > low) min = low - span * 0.05
  if (max < high) max = high + span * 0.05
  return { min, max }
}

test('retains live and historical price bounds at different zoom levels', () => {
  const candles = Array.from({ length: 300 }, (_, index) => ({ low: String(100 + index), high: 104 + index }))
  for (const zoom of [{ start: 0, end: 100 }, { start: 75, end: 100 }, { start: 12.3, end: 45.6 }]) {
    assert.deepEqual(chartPriceWindow(candles, zoom, 401), originalWindow(candles, zoom, 401))
  }
})

test('keeps both wicks inside the plot when the live price puts either one on an axis boundary', () => {
  const candles = [{low: 100, high: 200}]
  for (const price of [151, 155, 159]) {
    const bounds = chartPriceWindow(candles, {start: 0, end: 100}, price)
    assert.ok(bounds.min <= 95 && bounds.max >= 205)
  }
})

test('retains finite bounds for a single flat candle', () => {
  const candles = [{ low: 0, high: 0 }]
  assert.deepEqual(chartPriceWindow(candles, { start: 0, end: 100 }, 0), originalWindow(candles, { start: 0, end: 100 }, 0))
})

test('handles 150000 visible candles without exceeding the argument stack', () => {
  const candles = Array.from({ length: 150000 }, (_, index) => ({ low: 100 + index, high: 104 + index }))
  const window = chartPriceWindow(candles, { start: 0, end: 100 }, 150101)
  assert.ok(Number.isFinite(window.min) && Number.isFinite(window.max))
  assert.ok(window.min < 100 && window.max > 150103)
})
