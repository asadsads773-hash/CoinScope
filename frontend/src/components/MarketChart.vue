<script setup>
import { bindChartDismissal } from '../utils/chartTooltip.js'
let unbindTooltip
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as echarts from 'echarts/core'
import { CandlestickChart, BarChart } from 'echarts/charts'
import { DataZoomInsideComponent, GridComponent, TooltipComponent, AxisPointerComponent, MarkAreaComponent } from 'echarts/components'
import { structure4h } from '../utils/structure4h.js'
import { CanvasRenderer } from 'echarts/renderers'
import { useMarketStore } from '../stores/market'
import api from '../utils/api'
import AppIcon from './AppIcon.vue'
import HistoryRangeSelect from './HistoryRangeSelect.vue'
import { quantity } from '../utils/format'
import { instrumentVolumeUnit } from '../utils/instruments'
import { defaultChartZoomStart, historyRanges, historyWindowStart, zoomAfterPrepending, historyPanBeyondStart } from '../utils/chartHistory'
import { chartPriceWindow } from '../utils/chartPriceWindow'
import { marketChartGrids } from '../utils/marketChartLayout'
import { candleAnalysisSelection } from '../utils/candleSelection'

echarts.use([CandlestickChart, BarChart, GridComponent, TooltipComponent, AxisPointerComponent, DataZoomInsideComponent, CanvasRenderer, MarkAreaComponent])

const LIVE_ANIMATION_MS = 180
const HISTORY_EDGE_EPSILON = 0.000001
const props = defineProps({
  instId: { type: String, required: true },
  analysisSelectable: { type: Boolean, default: false },
})
const emit = defineEmits(['candle-select', 'bar-change'])
const market = useMarketStore()
const ranges = [
  { value: '15m', label: '15分钟' },
  { value: '1H', label: '1小时' },
  { value: '4H', label: '4小时' },
  { value: '1D', label: '日线' },
  { value: 'bar:1W', bar: '1W', label: '周线' },
]
const range = ref('15m')
const activityMetric = ref('volume')
const activityUnit = computed(() => activityMetric.value === 'volume' ? instrumentVolumeUnit(props.instId) : props.instId.split('-')[1])
const chartElement = ref(null)
const chartError = ref('')
const chartLoading = ref(false)
const candles = ref([])
const layer = ref('')
const asOf = ref(Date.now())
let clockTimer
const showStructure = computed(() => currentBar.value === '4H' && /^(BTC|QQQ|XAU)-USDT-SWAP$/.test(props.instId))
const analysis = computed(() => showStructure.value && layer.value ? structure4h(candles.value.slice(-63), asOf.value, props.instId) : null)
const levels = computed(() => {
  const pair = analysis.value?.[layer.value]
  return [['support','支撑','#008363'],['resistance','阻力','#c24255']].flatMap(([key,label,color]) =>
    pair?.[key] ? [{ ...pair[key], label, color }] : [])
})
function overlay() {
  return { silent:true, animation:false, label:{ show:false }, data:levels.value.map(p => [
    { yAxis:p.lower, itemStyle:{ color:p.color, opacity:0.16 } }, { yAxis:p.upper },
  ]) }
}
function levelPrice(value) { return value.toLocaleString('zh-CN',{maximumFractionDigits:2}) }
const olderLoading = ref(false)
const hasMore = ref(false)
const historyNote = ref('')
const olderError = ref('')
const extendedHistory = ref(false)
const dataSources = ref([])
let chart
let resizeObserver
let motionPreference
let historyRequestId = 0
let latestLiveTimestamp = 0
let historyController
let olderController
let visibleZoom = { start: 0, end: 100 }
let historyDrag = null
let pendingHistoryPan = 0

const intervalByRange = {
  '15m': 15 * 60_000,
  '1H': 60 * 60_000,
  '4H': 4 * 60 * 60_000,
  '1D': 86_400_000,
  'bar:1W': 7 * 24 * 60 * 60_000,
  '1W': 60 * 60_000,
  '1M': 4 * 60 * 60_000,
  '3M': 24 * 60 * 60_000,
}

const selectedHistoryRange = computed(() => historyRanges.some((item) => item.value === range.value) ? range.value : '')
const currentBar = computed(() => ranges.find(item => item.value === range.value)?.bar || historyRanges.find(item => item.value === range.value)?.bar || range.value)
const resetViewTitle = computed(() => selectedHistoryRange.value ? `恢复${historyRanges.find(item => item.value === range.value).intervalLabel} K 线的完整视图` : '恢复最近 100 根 K 线的默认视图')
const currentIntervalLabel = computed(() => {
  const historyRange = historyRanges.find((item) => item.value === range.value)
  return historyRange?.intervalLabel || ranges.find((item) => item.value === range.value)?.label || '15分钟'
})
const currentViewLabel = computed(() => {
  const historyRange = historyRanges.find((item) => item.value === range.value)
  return historyRange && !extendedHistory.value ? `${historyRange.intervalLabel} K 线` : `${currentIntervalLabel.value} K 线`
})
const dataSourceLabel = computed(() => dataSources.value.includes('mixed') || dataSources.value.length > 1
  ? '行情接口 + 数据库' : dataSources.value[0] === 'database' ? '数据库' : dataSources.value[0] === 'api' ? '行情接口' : '')
const latestLabel = computed(() => {
  const datetime = candles.value.at(-1)?.datetime
  return datetime ? formatDate(datetime, 'date') : '—'
})
const axisFont = 'Cascadia Code, Consolas, Microsoft YaHei, monospace'
const dateFormatters = {
  date: new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }),
  time: new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }),
  short: new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }),
  full: new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }),
}

function formatDate(value, style = 'full') {
  const timestamp = Date.parse(value)
  return Number.isFinite(timestamp) ? dateFormatters[style].format(timestamp) : '—'
}

function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (character) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
  })[character])
}

function chartPrice(value) {
  const price = Number(value)
  return Number.isFinite(price) ? price.toLocaleString('en-US', { maximumSignificantDigits: 8 }) : '—'
}

function priceAxisWindow(price) {
  return chartPriceWindow(candles.value, visibleZoom, price)
}

function candleSeriesData() {
  return candles.value.map((item) => ({
    id: String(Date.parse(item.datetime)),
    value: [item.open, item.close, item.low, item.high],
  }))
}

function activitySeriesData() {
  return candles.value.map(item => ({
    id: String(Date.parse(item.datetime)),
    value: item[activityMetric.value] == null ? null : Number(item[activityMetric.value]),
    itemStyle: { color: Number(item.close) >= Number(item.open) ? '#00876c80' : '#d9576380' },
  }))
}

function syncMotionPreference() {
  chart?.setOption({ animation: !motionPreference?.matches })
}

function defaultZoomStart() {
  const size = candles.value.length
  if (size >= 5 && size <= 100 && !selectedHistoryRange.value)
    return Math.floor(size / 5) * 100 / (size - 1)
  return defaultChartZoomStart(candles.value, range.value)
}

function resetView() {
  if (!chart || !candles.value.length || chartLoading.value) return
  pendingHistoryPan = 0
  renderUpdatedCandles({ start: defaultZoomStart(), end: 100 })
}

function startHistoryDrag(event) {
  if (!chart || chartLoading.value || event.event?.button > 0 || event.event?.touches?.length > 1) return
  const point = [event.offsetX, event.offsetY]
  if (!chart.containPixel({ gridIndex: 0 }, point) && !chart.containPixel({ gridIndex: 1 }, point)) return
  historyDrag = { x: event.offsetX }
  // A new gesture retries a failed page; keep the failed gesture from spinning
  // requests while the pointer is still moving.
  if (olderError.value && hasMore.value) olderError.value = ''
}

function moveHistoryDrag(event) {
  if (!historyDrag || !chart || chartLoading.value) return
  if (event.gestureEvent === 'pinch' || event.event?.touches?.length > 1) {
    pendingHistoryPan = 0
    endHistoryDrag()
    return
  }
  const delta = event.offsetX - historyDrag.x
  historyDrag.x = event.offsetX
  if (delta < 0) {
    pendingHistoryPan = 0
    return
  }
  // Retain only movement beyond the loaded edge, including a fast gesture
  // that crosses it from within the current page. ECharts handles the rest.
  if (delta <= 0 || !hasMore.value || olderError.value) return
  const plotWidth = chart.getModel().getComponent('grid', 0).coordinateSystem.getRect().width
  const overflow = historyPanBeyondStart(visibleZoom, candles.value.length, delta, plotWidth)
  if (!overflow) return
  pendingHistoryPan += overflow
  void loadOlderHistory()
}

function endHistoryDrag() {
  historyDrag = null
}

function syncHistoryViewLabel() {
  const start = historyWindowStart(range.value)
  const firstIndex = Math.floor((candles.value.length - 1) * visibleZoom.start / 100)
  extendedHistory.value = start != null && Date.parse(candles.value[firstIndex]?.datetime) < start
}

function selectHistoryRange(value) {
  if (range.value === value) resetView()
  else range.value = value
}

function historyParams() {
  if (range.value === '1D') return { range: '1Y', limit: 300 }
  return ranges.some(item => item.value === range.value) ? { bar: currentBar.value } : { range: range.value }
}

function usableCandles(values) {
  return Array.isArray(values) ? values.filter(item => Number.isFinite(Date.parse(item?.datetime))
    && ['open', 'close', 'low', 'high'].every(key => item[key] != null && Number.isFinite(Number(item[key])))) : []
}

function mergeCandles(values) {
  return [...new Map(values.map(item => [Date.parse(item.datetime), item])).values()]
    .sort((first, second) => Date.parse(first.datetime) - Date.parse(second.datetime))
}

function rememberSource(page) {
  if (page.source && !dataSources.value.includes(page.source)) dataSources.value = [...dataSources.value, page.source]
}

function renderUpdatedCandles(zoom) {
  visibleZoom = zoom
  syncHistoryViewLabel()
  const tickerPrice = Number(market.tickers[props.instId]?.last)
  const latestClose = Number(candles.value.at(-1)?.close)
  chart?.setOption({
    xAxis: [{ data: candles.value.map(item => item.datetime) }, { data: candles.value.map(item => item.datetime) }],
    yAxis: [priceAxisWindow(Number.isFinite(tickerPrice) && tickerPrice > 0 ? tickerPrice : latestClose), {}],
    dataZoom: [{ ...visibleZoom }],
    series: [{ id: 'market-candles', data: candleSeriesData() }, { id: 'market-activity', data: activitySeriesData() }],
  })
}

async function loadOlderHistory() {
  if (!chart || chartLoading.value || olderLoading.value || !hasMore.value || !candles.value.length) return
  const requestId = historyRequestId
  const before = Date.parse(candles.value[0].datetime)
  const selectedInstId = props.instId
  olderController = new AbortController()
  olderLoading.value = true
  olderError.value = ''
  try {
    const response = await api.get(`/crypto/${encodeURIComponent(selectedInstId)}/history/page`, {
      params: { ...historyParams(), before, limit: 300 }, signal: olderController.signal,
    })
    if (requestId !== historyRequestId) return
    const page = response.data
    const earlier = usableCandles(page.candles).filter(item => Date.parse(item.datetime) < before)
    hasMore.value = Boolean(page.hasMore) && earlier.length > 0
    if (!earlier.length) {
      pendingHistoryPan = 0
      historyNote.value = page.warning || '已到当前可读取历史的起点。'
      return
    }
    const oldLength = candles.value.length
    const previousZoom = { ...visibleZoom }
    candles.value = mergeCandles([...earlier, ...candles.value])
    extendedHistory.value = true
    rememberSource(page)
    historyNote.value = page.warning || (!hasMore.value ? '已到当前可读取历史的起点。' : '')
    const next = zoomAfterPrepending(previousZoom, oldLength, candles.value.length, pendingHistoryPan)
    pendingHistoryPan = hasMore.value ? next.remainingPan : 0
    renderUpdatedCandles(next.zoom)
  } catch (error) {
    if (requestId !== historyRequestId) return
    pendingHistoryPan = 0
    olderError.value = '更早的 K 线读取失败，点击重试。'
  } finally {
    if (requestId === historyRequestId) {
      olderLoading.value = false
      if (pendingHistoryPan > 0 && hasMore.value && !olderError.value && visibleZoom.start <= HISTORY_EDGE_EPSILON) void loadOlderHistory()
    }
  }
}

function updateZoomWindow(event) {
  if (!chart || chartLoading.value || !candles.value.length) return
  const selection = event.batch?.[0] || event
  const zoom = Number.isFinite(Number(selection.start)) && Number.isFinite(Number(selection.end))
    ? selection : chart.getOption().dataZoom?.[0]
  if (!zoom) return
  visibleZoom = { start: Number(zoom.start), end: Number(zoom.end) }
  if (visibleZoom.start > HISTORY_EDGE_EPSILON) pendingHistoryPan = 0
  syncHistoryViewLabel()
  const tickerPrice = Number(market.tickers[props.instId]?.last)
  const latestClose = Number(candles.value.at(-1).close)
  chart.setOption({ yAxis: [priceAxisWindow(Number.isFinite(tickerPrice) && tickerPrice > 0 ? tickerPrice : latestClose), {}] })
  if (visibleZoom.start <= 2 && !olderError.value) void loadOlderHistory()
}

function renderChart() {
  if (!chart || !candles.value.length) return
  visibleZoom = { start: defaultZoomStart(), end: 100 }
  const data = candleSeriesData()
  const dates = candles.value.map((item) => item.datetime)
  const latestClose = Number(candles.value.at(-1).close)
  const tickerPrice = Number(market.tickers[props.instId]?.last)
  const priceWindow = priceAxisWindow(Number.isFinite(tickerPrice) && tickerPrice > 0 ? tickerPrice : latestClose)
  const positive = '#00876c'
  const negative = '#d95763'
  chart.setOption({
    animation: !motionPreference?.matches,
    animationDuration: 0,
    // Finish each transition before the next 200 ms market update.
    animationDurationUpdate: LIVE_ANIMATION_MS,
    animationEasingUpdate: 'cubicOut',
    grid: marketChartGrids(),
    axisPointer: { link: [{ xAxisIndex: 'all' }] },
    tooltip: {
      trigger: 'axis', hideDelay: 0, enterable: false,
      confine: true,
      axisPointer: { type: 'cross', lineStyle: { color: '#94a3b8', type: 'dashed' }, label: { backgroundColor: '#334155', fontFamily: axisFont, fontSize: 12 } },
      backgroundColor: '#172735', borderColor: '#172735', padding: [14, 16],
      textStyle: { color: '#f8fafc', fontFamily: axisFont, fontSize: 14 },
      formatter(items) {
        const item = items?.find(value => value.seriesId === 'market-candles')
        if (!item?.data?.value) return ''
        const candle = candles.value[item.dataIndex]
        if (!candle) return ''
        // ECharts prepends its category index to candlestick item values.
        const { open, close, low, high } = candle
        const rows = [['开盘', open], ['最高', high], ['最低', low], ['收盘', close]]
          .map(([label, value]) => `<div class="chart-tooltip-row"><span>${label}</span><strong>${escapeHtml(chartPrice(value))}</strong></div>`)
          .join('')
        const activity = [['成交量', quantity(candle?.volume, instrumentVolumeUnit(props.instId), false)], ['成交额', quantity(candle?.quoteVolume, props.instId.split('-')[1], false)]]
          .map(([label, value]) => `<div class="chart-tooltip-row"><span>${label}</span><strong>${escapeHtml(value)}</strong></div>`).join('')
        const state = candle?.provisional ? ' · 实时预览' : candle?.confirmed === true ? ' · 已收盘' : candle?.confirmed === false ? ' · 未收盘' : ''
        return `<div class="chart-tooltip"><div class="chart-tooltip-heading">${escapeHtml(formatDate(item.axisValue))}${state}</div>${rows}${activity}</div>`
      },
    },
    xAxis: [{
      type: 'category', data: dates, boundaryGap: true,
      axisLine: { lineStyle: { color: '#e4e9ef' } },
      axisTick: { show: false },
      axisLabel: {
        show: false, color: '#64748b', fontFamily: axisFont, fontSize: 13, hideOverlap: true, margin: 14,
        formatter: (value) => formatDate(value, ['1W','1D'].includes(currentBar.value) ? 'date' : intervalByRange[range.value] < 60 * 60_000 ? 'time' : 'short'),
      },
      splitLine: { show: false },
    }, {
      type: 'category', gridIndex: 1, data: dates, boundaryGap: true,
      axisLine: { lineStyle: { color: '#e4e9ef' } }, axisTick: { show: false },
      axisLabel: { color: '#64748b', fontFamily: axisFont, fontSize: 12, hideOverlap: true,
        formatter: value => formatDate(value, ['1W','1D'].includes(currentBar.value) ? 'date' : intervalByRange[range.value] < 3_600_000 ? 'time' : 'short') },
    }],
    yAxis: [{
      ...priceWindow, scale: true, position: 'right',
      axisLine: { show: false }, axisTick: { show: false },
      axisLabel: { color: '#64748b', fontFamily: axisFont, fontSize: 13, margin: 14, width: 78, overflow: 'truncate', formatter: chartPrice },
      splitLine: { lineStyle: { color: '#e4e9ef', type: 'dashed' } },
    }, {
      type: 'value', gridIndex: 1, min: 0, position: 'right', splitNumber: 2,
      axisLine: { show: false }, axisTick: { show: false }, splitLine: { show: false },
      axisLabel: { color: '#64748b', fontFamily: axisFont, fontSize: 11, formatter: value => quantity(value) },
    }],
    dataZoom: [{ type: 'inside', xAxisIndex: [0, 1], start: defaultZoomStart(), end: 100, minValueSpan: 2, throttle: 0 }],
    series: [{
      id: 'market-candles',
      markArea: overlay(),
      type: 'candlestick', data,
      large: false,
      animationDuration: 0,
      itemStyle: { color: positive, color0: negative, borderColor: positive, borderColor0: negative },
      barMaxWidth: 10,
    }, { id: 'market-activity', type: 'bar', xAxisIndex: 1, yAxisIndex: 1, data: activitySeriesData(), barMaxWidth: 10 }],
  }, true)
}

function updateLiveCandle() {
  if (!chart || chartLoading.value || !candles.value.length) return

  const ticker = market.tickers[props.instId]
  if (ticker?.last == null) return
  const price = Number(ticker?.last)
  const timestamp = Date.parse(ticker?.datetime || '')
  const interval = intervalByRange[range.value]
  const lastCandle = candles.value.at(-1)
  const lastStart = Date.parse(lastCandle?.datetime || '')
  if (!Number.isFinite(price) || price <= 0 || !Number.isFinite(timestamp) || !interval || !Number.isFinite(lastStart)) return
  if (timestamp < latestLiveTimestamp) return
  latestLiveTimestamp = timestamp

  // Align bucket boundaries to the timestamps returned by OKX. Daily candles, for
  // example, may use a UTC+8 boundary rather than midnight UTC.
  const offset = ((lastStart % interval) + interval) % interval
  const candleStart = Math.floor((timestamp - offset) / interval) * interval + offset
  if (candleStart < lastStart) return

  if (candleStart === lastStart) {
    if (Number(lastCandle.close) === price) return
    lastCandle.provisional = true
    lastCandle.close = price
    lastCandle.high = Math.max(Number(lastCandle.high), price)
    lastCandle.low = Math.min(Number(lastCandle.low), price)
  } else {
    const oldLength = candles.value.length
    const followingLive = visibleZoom.end >= 99.99
    candles.value.push({
      datetime: new Date(candleStart).toISOString(),
      open: price,
      high: price,
      low: price,
      close: price,
      volume: null,
      quoteVolume: null,
      confirmed: false,
      provisional: true,
    })
    visibleZoom = {
      start: (visibleZoom.start / 100 * (oldLength - 1) + (followingLive ? 1 : 0)) / (candles.value.length - 1) * 100,
      end: followingLive ? 100 : visibleZoom.end * (oldLength - 1) / (candles.value.length - 1),
    }
  }

  chart.setOption({
    xAxis: [{ data: candles.value.map(item => item.datetime) }, { data: candles.value.map(item => item.datetime) }],
    yAxis: [priceAxisWindow(price), {}],
    dataZoom: [{ ...visibleZoom }],
    series: [{ id: 'market-candles', data: candleSeriesData() }, { id: 'market-activity', data: activitySeriesData() }],
  })
}

function updateOfficialCandle() {
  const candle = market.streamCandles[`${props.instId}|${currentBar.value}`]
  if (!chart || chartLoading.value || !candle) return
  const timestamp = Date.parse(candle.datetime)
  const oldLength = candles.value.length
  const previousZoom = { ...visibleZoom }
  if (!oldLength) {
    candles.value = [{ ...candle }]
    chartError.value = ''
    rememberSource({ source: 'api' })
    renderChart()
    updateLiveCandle()
    return
  }
  const index = candles.value.findIndex(item => Date.parse(item.datetime) === timestamp)
  if (index >= 0 && Number(candle.volume) < Number(candles.value[index].volume)) return
  if (index >= 0) candles.value[index] = { ...candle }
  else if (timestamp > Date.parse(candles.value.at(-1).datetime)) candles.value.push({ ...candle })
  else return
  const followingLive = previousZoom.end >= 99.99
  const added = candles.value.length - oldLength
  rememberSource({ source: 'api' })
  renderUpdatedCandles({
    start: (previousZoom.start / 100 * (oldLength - 1) + (followingLive ? added : 0)) / Math.max(1, candles.value.length - 1) * 100,
    end: followingLive ? 100 : previousZoom.end * (oldLength - 1) / Math.max(1, candles.value.length - 1),
  })
  // Retain the faster ticker-driven close between official candle updates.
  updateLiveCandle()
}

async function loadHistory() {
  const requestId = ++historyRequestId
  historyController?.abort()
  olderController?.abort()
  historyController = new AbortController()
  const signal = historyController.signal
  const selectedInstId = props.instId
  latestLiveTimestamp = 0
  historyDrag = null
  pendingHistoryPan = 0
  chartLoading.value = true
  chartError.value = ''
  olderLoading.value = false
  olderError.value = ''
  historyNote.value = ''
  hasMore.value = false
  extendedHistory.value = false
  dataSources.value = []
  candles.value = []
  chart?.clear()
  try {
    const params = historyParams()
    const response = await api.get(`/crypto/${encodeURIComponent(selectedInstId)}/history/page`, { params, signal })
    if (requestId !== historyRequestId) return
    const page = response.data
    const windowStart = historyWindowStart(range.value)
    candles.value = mergeCandles(usableCandles(page.candles))
      .filter(item => windowStart == null || Date.parse(item.datetime) >= windowStart)
    hasMore.value = Boolean(page.hasMore)
    historyNote.value = page.warning || ''
    rememberSource(page)
    if (!candles.value.length) {
      chartError.value = selectedHistoryRange.value ? `${currentViewLabel.value}暂无数据。` : '当前交易对暂时没有 K 线数据。'
      return
    }
    await nextTick()
    if (requestId !== historyRequestId) return
    renderChart()
  } catch (error) {
    if (requestId !== historyRequestId) return
    chartError.value = error.code === 'ECONNABORTED'
      ? '行情加载超时，请重新加载。'
      : '暂时无法获取 K 线，请重新加载。'
    candles.value = []
    chart?.clear()
  } finally {
    if (requestId === historyRequestId) {
      chartLoading.value = false
      updateOfficialCandle()
      updateLiveCandle()
    }
  }
}

function selectAnalysisCandle(event) {
  if (!props.analysisSelectable || chartLoading.value) return
  const selection = candleAnalysisSelection(event, candles.value, currentBar.value)
  if (selection) {
    layer.value = ''
    emit('candle-select', selection)
  }
}

watch(currentBar, (bar) => {
  if (props.analysisSelectable) emit('bar-change', bar)
})
watch(levels, () => {
  if (chart && !chartLoading.value && candles.value.length) chart.setOption({series:[{id:'market-candles',markArea:overlay()}]})
})
watch(layer, value => {
  clearInterval(clockTimer)
  asOf.value = Date.now()
  if (value) clockTimer = setInterval(() => { asOf.value = Date.now() }, 15000)
})
watch(() => [props.instId, currentBar.value], () => { layer.value = '' })
watch(activityMetric, () => { if (chart && !chartLoading.value && candles.value.length) renderUpdatedCandles({ ...visibleZoom }) })
watch(() => [props.instId, range.value], loadHistory)
watch(() => market.streamCandles[`${props.instId}|${currentBar.value}`], updateOfficialCandle)
watch(
  () => [
    props.instId,
    range.value,
    market.tickers[props.instId]?.last,
    market.tickers[props.instId]?.datetime,
  ],
  updateLiveCandle,
)
onMounted(() => {
  motionPreference = window.matchMedia('(prefers-reduced-motion: reduce)')
  motionPreference.addEventListener('change', syncMotionPreference)
  chart = echarts.init(chartElement.value)
  unbindTooltip = bindChartDismissal(chart)
  chart.on('datazoom', updateZoomWindow)
  chart.on('click', selectAnalysisCandle)
  chart.getZr().on('mousedown', startHistoryDrag)
  chart.getZr().on('mousemove', moveHistoryDrag)
  chart.getZr().on('mouseup', endHistoryDrag)
  chart.getZr().on('globalout', endHistoryDrag)
  resizeObserver = new ResizeObserver(() => chart?.resize())
  resizeObserver.observe(chartElement.value)
  loadHistory()
})
onBeforeUnmount(() => {
  clearInterval(clockTimer)
  unbindTooltip?.()
  historyRequestId += 1
  historyController?.abort()
  olderController?.abort()
  motionPreference?.removeEventListener('change', syncMotionPreference)
  resizeObserver?.disconnect()
  chart?.off('datazoom', updateZoomWindow)
  chart?.off('click', selectAnalysisCandle)
  chart?.getZr().off('mousedown', startHistoryDrag)
  chart?.getZr().off('mousemove', moveHistoryDrag)
  chart?.getZr().off('mouseup', endHistoryDrag)
  chart?.getZr().off('globalout', endHistoryDrag)
  chart?.dispose()
  chart = null
})
</script>

<template>
  <div class="chart-module">
    <div class="chart-toolbar">
      <div class="range-tabs" role="group" aria-label="K 线周期">
        <button v-for="item in ranges" :key="item.value" type="button" :class="['range-tab', { active: range === item.value }]" :aria-pressed="range === item.value" :title="`${item.label} K 线`" @click="range = item.value">{{ item.label }}</button>
      </div>
      <div class="chart-toolbar-actions">
        <HistoryRangeSelect :model-value="selectedHistoryRange" @update:model-value="selectHistoryRange" />
        <button class="chart-reset" type="button" :disabled="chartLoading || !candles.length" :title="resetViewTitle" aria-label="恢复图表默认缩放" @click="resetView"><AppIcon name="chart" /><span>恢复视图</span></button>
      </div>
    </div>
    <div class="activity-toolbar"><span>下方柱状图 · {{ activityUnit }}</span><select v-model="activityMetric" aria-label="切换 K 线成交指标"><option value="volume">成交量</option><option value="quoteVolume">成交额</option></select></div>
    <div v-if="showStructure" class="structure-tools">
      <label>4H 研究图层
        <select v-model="layer"><option value="">关闭</option><option value="base">前 20 根高低点</option><option value="zones">量价聚类</option></select>
      </label>
      <template v-if="layer">
        <span v-if="!analysis">等待最新 61 根连续、已收盘且有成交的 K 线</span>
        <span v-else-if="!levels.length">暂无重复确认的区域</span>
        <span v-for="p in levels" :key="p.label" :style="{borderColor:p.color}">
          {{ p.label }} {{ levelPrice(p.lower) }} – {{ levelPrice(p.upper) }} <template v-if="p.count">· {{ p.count }} 个枢轴</template>
        </span>
        <small v-if="analysis">截至 {{ new Date(analysis.end).toLocaleString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false}) }} 北京时间 · 色带仅表示当前区域，历史时点请关闭图层。</small>
      </template>
    </div>
    <p v-if="analysisSelectable" class="chart-history-note">点击已收盘 K 线，查看截至该根收盘时的行情研判。</p>
    <div class="chart-canvas-wrap" :aria-busy="chartLoading">
      <div ref="chartElement" class="chart-canvas" :aria-label="`${props.instId} ${currentViewLabel}图`" role="img"></div>
      <div v-if="chartLoading" class="chart-overlay" role="status"><span class="loading-dot"></span><span class="chart-state-copy">正在加载 K 线…</span></div>
      <div v-else-if="chartError" class="chart-overlay chart-error" role="alert"><span class="chart-state-copy">{{ chartError }}</span><button class="chart-retry" type="button" @click="loadHistory">重新加载</button></div>
    </div>
    <div class="chart-history-controls">
      <span class="chart-source" role="status"><span v-if="dataSourceLabel">历史：{{ dataSourceLabel }}</span><span v-if="candles.length"> · {{ candles.length.toLocaleString() }} 根</span></span>
      <button class="chart-older" type="button" :disabled="chartLoading || olderLoading || !hasMore" :aria-busy="olderLoading" @click="loadOlderHistory">{{ chartLoading ? '加载历史…' : olderLoading ? '读取中…' : !candles.length ? '暂无历史' : hasMore ? '更早 K 线' : '已到历史起点' }}</button>
    </div>
    <p v-if="olderError" class="chart-history-note error" role="alert">{{ olderError }}<button type="button" @click="loadOlderHistory">重试</button></p>
    <p v-else-if="historyNote" class="chart-history-note" role="status">{{ historyNote }}</p>
    <div class="session-ruler"><span class="chart-footer-label">{{ currentViewLabel }}<span class="chart-axis-unit"> · {{ props.instId.split('-')[1] }}</span></span><span class="chart-date mono">{{ latestLabel }}</span></div>
  </div>
</template>
<style scoped>
.structure-tools {display:flex;flex-wrap:wrap;align-items:center;gap:10px;padding:9px 0;font-size:12px;color:var(--muted)}
.structure-tools select {padding:5px;background:var(--surface);color:var(--ink);border:1px solid var(--line);border-radius:4px}
.structure-tools span {padding-left:7px;border-left:3px solid var(--line);font-variant-numeric:tabular-nums}
.structure-tools small {width:100%;font-size:12px}
</style>
