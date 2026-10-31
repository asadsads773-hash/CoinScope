import test from 'node:test'
import assert from 'node:assert/strict'
import { candleAnalysisSelection } from '../src/utils/candleSelection.js'

const click = (dataIndex = 0, extra = {}) => ({ seriesId: 'market-candles', dataIndex, ...extra })
const closed = (datetime, extra = {}) => ({ datetime, confirmed: true, ...extra })
const now = Date.parse('2026-10-14T10:00:00Z')

test('uses the clicked full data index rather than series index, axis value or mutable event price', () => {
  const candles = [closed('2026-10-14T00:00:00Z'), closed('2026-10-14T01:00:00Z'), closed('2026-10-14T02:00:00Z')]
  const event = click(2, { seriesIndex: 0, axisValue: candles[0].datetime, value: [999, 999999999] })
  assert.deepEqual(candleAnalysisSelection(event, candles, '1H', now), { bar: '1H', asOf: '2026-10-14T03:00:00.000Z' })
  assert.equal(candles[2].datetime, '2026-10-14T02:00:00Z')
})

test('each actual chart bar closes after its own interval, including the five minute one-day view', () => {
  const open = '2026-10-12T16:00:00Z'
  for (const [bar, seconds] of [['1m', 60], ['5m', 300], ['15m', 900], ['1H', 3600], ['4H', 14400], ['1D', 86400]]) {
    assert.deepEqual(candleAnalysisSelection(click(), [closed(open)], bar, now), {
      bar, asOf: new Date(Date.parse(open) + seconds * 1000).toISOString(),
    })
  }
  assert.deepEqual(candleAnalysisSelection(click(), [closed(open)], '5m', now), { bar: '5m', asOf: '2026-10-12T16:05:00.000Z' })
  for (const rangeAlias of ['bar:1W', '1M', '3M', '1Y', 'unsupported']) {
    assert.equal(candleAnalysisSelection(click(), [closed(open)], rangeAlias, now), null)
  }
})

test('a weekly candle is selectable only at the following Monday midnight in Beijing', () => {
  const candle = closed('2026-10-05T00:00:00+08:00')
  const closedAt = Date.parse('2026-10-12T00:00:00+08:00')
  assert.equal(candleAnalysisSelection(click(), [candle], '1W', closedAt - 1), null)
  assert.deepEqual(candleAnalysisSelection(click(), [candle], '1W', closedAt), {
    bar: '1W', asOf: '2026-10-11T16:00:00.000Z',
  })
  assert.equal(candleAnalysisSelection(click(), [{ ...candle, provisional: true }], '1W', closedAt), null)
  assert.equal(candleAnalysisSelection(click(), [{ ...candle, confirmed: false }], '1W', closedAt), null)
})

test('a Shanghai daily candle stays ineligible until the following Shanghai midnight', () => {
  const candle = closed('2026-10-13T00:00:00+08:00')
  const close = Date.parse('2026-10-14T00:00:00+08:00')
  assert.equal(candleAnalysisSelection(click(), [candle], '1D', close - 1), null)
  assert.deepEqual(candleAnalysisSelection(click(), [candle], '1D', close), {
    bar: '1D', asOf: '2026-10-13T16:00:00.000Z',
  })
})

test('confirmed flags cannot move an unfinished candle or its close into the analysis future', () => {
  const candle = closed('2026-10-14T09:45:00Z')
  assert.equal(candleAnalysisSelection(click(), [candle], '15m', now - 1), null)
  assert.deepEqual(candleAnalysisSelection(click(), [candle], '15m', now), {
    bar: '15m', asOf: '2026-10-14T10:00:00.000Z',
  })
  assert.equal(candleAnalysisSelection(click(), [closed('2026-10-14T10:00:00Z')], '1m', now), null)
})

test('rejects provisional ticker-mutated closes and all non-boolean confirmation values', () => {
  const timestamp = '2026-10-12T16:00:00Z'
  for (const extra of [{ provisional: true }, { confirmed: false }, { confirmed: null }, { confirmed: 'true' }, { confirmed: 1 }]) {
    assert.equal(candleAnalysisSelection(click(), [closed(timestamp, extra)], '1m', now), null)
  }
  assert.deepEqual(candleAnalysisSelection(click(), [closed(timestamp, { provisional: false })], '1m', now), {
    bar: '1m', asOf: '2026-10-12T16:01:00.000Z',
  })
})

test('volume series, missing series and out-of-range or nonintegral candle indices never select a candle', () => {
  const candles = [closed('2026-10-12T16:00:00Z')]
  for (const event of [null, {}, { dataIndex: 0 }, click(0, { seriesId: 'market-activity' }),
    click(-1), click(1), click(.5), click('0'), click(NaN), click(Infinity)]) {
    assert.equal(candleAnalysisSelection(event, candles, '1H', now), null)
  }
  assert.equal(candleAnalysisSelection(click(), [], '1H', now), null)
})

test('invalid candle timestamps or nonfinite clocks cannot emit an analysis request', () => {
  for (const datetime of [undefined, null, '', 'invalid-time']) {
    assert.equal(candleAnalysisSelection(click(), [closed(datetime)], '1H', now), null)
  }
  for (const clock of [NaN, Infinity, -Infinity]) {
    assert.equal(candleAnalysisSelection(click(), [closed('2026-10-12T16:00:00Z')], '1H', clock), null)
  }
})
