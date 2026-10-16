import test from 'node:test'
import assert from 'node:assert/strict'
import { historyPanBeyondStart, zoomAfterPrepending } from '../src/utils/chartHistory.js'

test('fast right drag retains the part crossing the loaded history boundary', () => {
  const zoom = { start: 5, end: 15 }
  const overflow = historyPanBeyondStart(zoom, 1001, 600, 1000)
  assert.equal(overflow, 10)
  const next = zoomAfterPrepending({ start: 0, end: 10 }, 1001, 1301, overflow)
  assert.equal(next.zoom.start / 100 * 1300, 290)
  assert.equal(next.zoom.end / 100 * 1300, 390)
})

test('ordinary pan inside loaded history requests no extra movement', () => {
  assert.equal(historyPanBeyondStart({ start: 5, end: 15 }, 1001, 400, 1000), 0)
})

test('full width and maximum zoom preserve drag distance in candle units', () => {
  assert.equal(historyPanBeyondStart({ start: 0, end: 100 }, 301, 500, 1000), 150)
  assert.ok(Math.abs(historyPanBeyondStart({ start: 0.05, end: 0.25 }, 1001, 500, 1000) - 0.5) < 1e-10)
})

test('large overflow continues across pages without widening the viewport', () => {
  const next = zoomAfterPrepending({ start: 0, end: 10 }, 1001, 1301, 450)
  assert.equal(next.remainingPan, 150)
  assert.equal(next.zoom.start, 0)
  assert.equal(next.zoom.end / 100 * 1300, 100)
})

test('leftward and invalid-size gestures do not request older pages', () => {
  for (const [delta, width] of [[-100, 1000], [0, 1000], [100, 0], [100, NaN], [Infinity, 1000]]) {
    assert.equal(historyPanBeyondStart({ start: 0, end: 100 }, 301, delta, width), 0)
  }
})
