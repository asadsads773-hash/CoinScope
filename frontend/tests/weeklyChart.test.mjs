import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { computed, nextTick, ref } from 'vue'
import { defaultChartZoomStart, historyRanges, historyWindowStart, zoomAfterPrepending, historyPanBeyondStart } from '../src/utils/chartHistory.js'
import { chartPriceWindow } from '../src/utils/chartPriceWindow.js'
import { marketChartGrids } from '../src/utils/marketChartLayout.js'
import { candleAnalysisSelection } from '../src/utils/candleSelection.js'
import { instrumentVolumeUnit } from '../src/utils/instruments.js'
import { quantity } from '../src/utils/format.js'

const WEEK = 7 * 24 * 60 * 60 * 1000
const source = readFileSync(new URL('../src/components/MarketChart.vue', import.meta.url), 'utf8')
  .match(/<script setup>([\s\S]*?)<\/script>/)[1]
  .replace(/^import .*$/gm, '')

function candle(timestamp, extra = {}) {
  return { datetime: new Date(timestamp).toISOString(), open: 100, high: 105, low: 95, close: 100,
    volume: 10, quoteVolume: 1000, confirmed: true, ...extra }
}

function fixture(pages = []) {
  const requests = [], rendered = []
  const market = { tickers: {}, streamCandles: {} }
  const props = { instId: 'BTC-USDT', analysisSelectable: true }
  const chart = { clear() {}, setOption: option => rendered.push(option) }
  const context = vm.createContext({
    ref, computed, nextTick, AbortController, console,
    defineProps: () => props, defineEmits: () => () => {}, useMarketStore: () => market,
    defaultChartZoomStart, historyRanges, historyWindowStart, zoomAfterPrepending, historyPanBeyondStart,
    chartPriceWindow, marketChartGrids, candleAnalysisSelection, instrumentVolumeUnit, quantity,
    api: { get: async (path, config) => {
      requests.push({ path, params: { ...config.params }, signal: config.signal })
      return { data: pages[requests.length - 1] || { candles: [], hasMore: false } }
    } },
    echarts: { use(components) {
      assert.ok(components.includes(context.DataZoomInsideComponent), 'inside zoom must be registered for both grids')
    } }, CandlestickChart: {}, BarChart: {}, GridComponent: {}, TooltipComponent: {},
    AxisPointerComponent: {}, DataZoomInsideComponent: {}, CanvasRenderer: {}, MarkAreaComponent: {},
    // Exercise the real loaders explicitly; browser mounting, events and automatic
    // watch scheduling belong to the browser integration checks.
    watch() {}, onMounted() {}, onBeforeUnmount() {},
  })
  vm.runInContext(`${source}\nglobalThis.chartState = {
    ranges, range, currentBar, selectedHistoryRange, candles, chartError,
    loadHistory, loadOlderHistory, updateLiveCandle,
    attachChart(value) { chart = value }, zoom() { return { ...visibleZoom } },
  }`, context, { filename: 'MarketChart.vue' })
  const state = context.chartState
  state.attachChart(chart)
  return { state, requests, market, rendered }
}

test('chart offers weekly candles instead of one minute and keeps the one-week lookback distinct', async () => {
  const { state, requests } = fixture()
  assert.equal(state.range.value, '15m')
  assert.equal(state.ranges.some(item => item.value === '1m'), false)
  assert.equal(state.ranges.some(item => item.value === 'bar:1W'), true)
  await state.loadHistory()
  assert.deepEqual(requests[0].params, { bar: '15m' })

  state.range.value = 'bar:1W'
  await state.loadHistory()
  assert.equal(state.currentBar.value, '1W')
  assert.equal(state.selectedHistoryRange.value, '')
  assert.equal(requests[1].path, '/crypto/BTC-USDT/history/page')
  assert.deepEqual(requests[1].params, { bar: '1W' })

  state.range.value = '1W'
  await state.loadHistory()
  assert.equal(state.currentBar.value, '1H')
  assert.equal(state.selectedHistoryRange.value, '1W')
  assert.deepEqual(requests[2].params, { range: '1W' })
})

test('weekly history retains the full page, shows the latest 100 bars and pages by millisecond cursor', async () => {
  const firstOpen = Date.parse('2020-01-05T16:00:00Z')
  const initial = Array.from({ length: 300 }, (_, index) => candle(firstOpen + index * WEEK))
  const earlier = [candle(firstOpen - 2 * WEEK), candle(firstOpen - WEEK)]
  const { state, requests } = fixture([
    { candles: initial, hasMore: true, source: 'database' },
    { candles: earlier, hasMore: true, source: 'database' },
  ])
  state.range.value = 'bar:1W'
  await state.loadHistory()
  assert.equal(state.chartError.value, '')
  assert.equal(state.candles.value.length, 300)
  assert.equal(state.candles.value[0].datetime, initial[0].datetime)
  assert.equal(state.candles.value.at(-1).datetime, initial.at(-1).datetime)
  const zoom = state.zoom()
  assert.ok(Math.abs(zoom.start / 100 * 299 - 200) < 1e-9)
  assert.equal(zoom.end, 100)

  await state.loadOlderHistory()
  assert.deepEqual(requests[1].params, { bar: '1W', before: firstOpen, limit: 300 })
  assert.equal(state.candles.value.length, 302)
  assert.equal(state.candles.value[0].datetime, earlier[0].datetime)
  const pagedZoom = state.zoom()
  assert.ok(Math.abs(pagedZoom.start / 100 * 301 - 202) < 1e-9)
  assert.equal(pagedZoom.end, 100)
})

test('weekly ticker previews keep the official Monday Shanghai phase and create only an unfinished next-week bar', async () => {
  const weekOpen = Date.parse('2026-10-11T16:00:00Z') // Monday 00:00 in Shanghai.
  const { state, market } = fixture([{ candles: [candle(weekOpen, { confirmed: false })], hasMore: false }])
  state.range.value = 'bar:1W'
  await state.loadHistory()

  function tick(datetime, last) {
    market.tickers['BTC-USDT'] = { datetime, last }
    state.updateLiveCandle()
  }
  tick('2026-10-14T02:00:00Z', 101)
  tick('2026-10-18T15:59:59Z', 102)
  assert.equal(state.candles.value.length, 1)
  assert.equal(state.candles.value[0].datetime, new Date(weekOpen).toISOString())
  assert.equal(state.candles.value[0].close, 102)

  tick('2026-10-18T16:00:00Z', 110)
  tick('2026-10-19T05:00:00Z', 112)
  tick('2026-10-20T14:00:00Z', 113)
  assert.equal(state.candles.value.length, 2)
  const next = state.candles.value.at(-1)
  assert.equal(next.datetime, '2026-10-18T16:00:00.000Z')
  assert.equal(next.open, 110)
  assert.equal(next.close, 113)
  assert.equal(next.confirmed, false)
  assert.equal(next.provisional, true)
  assert.equal(next.volume, null)
  assert.equal(next.quoteVolume, null)
  assert.equal(candleAnalysisSelection({ seriesId: 'market-candles', dataIndex: 1 }, state.candles.value, '1W', Date.parse('2026-10-26T00:00:00Z')), null)
})
