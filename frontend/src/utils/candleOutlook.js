import { validFourHourTradePlan } from './fourHourTradePlan.js'

export const candleOutlookBars = [
  { value: '5m', label: '5 分钟', milliseconds: 300000 },
  { value: '15m', label: '15 分钟', milliseconds: 900000 },
  { value: '1H', label: '1 小时', milliseconds: 3600000 },
  { value: '4H', label: '4 小时', milliseconds: 14400000 },
  { value: '1D', label: '日线', milliseconds: 86400000 },
  { value: '1W', label: '1 周', milliseconds: 604800000 },
]
const numeric = value => typeof value === 'number' && Number.isFinite(value)
const validVolume = value => (typeof value === 'number' || typeof value === 'string' && value.trim() !== '') && Number.isFinite(Number(value)) && Number(value) >= 0
const validTime = value => typeof value === 'string' && /(?:Z|[+-]\d{2}:\d{2})$/.test(value) && Number.isFinite(Date.parse(value))

export function candleOutlookBar(value) {
  return candleOutlookBars.some(bar => bar.value === value) ? value : '1D'
}

export function beijingDateTimeInput(value = Date.now()) {
  const timestamp = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(timestamp) ? new Date(timestamp + 28800000).toISOString().slice(0, 16) : ''
}

export function beijingInputToIso(value) {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(value || '')) return null
  const parsed = Date.parse(`${value}:00+08:00`)
  if (!Number.isFinite(parsed) || beijingDateTimeInput(parsed) !== value) return null
  return new Date(parsed).toISOString()
}

export function candleOutlookTime(value) {
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }).format(parsed) : '—'
}

export function candleSelectionError(selection, now = Date.now()) {
  if (!candleOutlookBars.some(bar => bar.value === selection.bar)) return '请选择支持的研判周期。'
  if (selection.asOf && !validTime(selection.asOf)) return '请选择有效的北京时间。'
  if (selection.asOf && Date.parse(selection.asOf) > now) return '研判时间不能晚于当前北京时间。'
  return ''
}

export function validCandleOutlook(snapshot, selection) {
  if (!snapshot || snapshot.instId !== selection.instId || snapshot.timeframe !== selection.bar || snapshot.source !== 'OKX_PUBLIC' || !['READY', 'INSUFFICIENT_DATA'].includes(snapshot.status) || !['BULLISH', 'BEARISH', 'NEUTRAL'].includes(snapshot.bias) || !Number.isInteger(snapshot.barCount) || snapshot.barCount < 0 || !validTime(snapshot.updatedAt) || !validTime(snapshot.asOf)) return false
  if (selection.asOf && Date.parse(snapshot.asOf) !== Date.parse(selection.asOf)) return false
  if (snapshot.price != null && (!numeric(snapshot.price) || snapshot.price <= 0)) return false
  if (snapshot.candleCloseTime != null && (!validTime(snapshot.candleCloseTime) || Date.parse(snapshot.candleCloseTime) > Date.parse(snapshot.asOf))) return false
  if (snapshot.priceTime != null && (!validTime(snapshot.priceTime) || Date.parse(snapshot.priceTime) !== Date.parse(snapshot.candleCloseTime))) return false
  const indicatorKeys = ['ma50', 'ma120', 'rsi14', 'macdDif', 'macdDea', 'macdHistogram', 'bbMiddle', 'bbUpper', 'bbLower']
  if (snapshot.status === 'READY' && (snapshot.barCount < 120 || !(snapshot.price > 0) || !snapshot.candleCloseTime || !snapshot.priceTime || !validTime(snapshot.dataStartTime) || !validTime(snapshot.candleOpenTime) || Date.parse(snapshot.dataStartTime) > Date.parse(snapshot.candleOpenTime) || typeof snapshot.summary !== 'string' || typeof snapshot.maSummary !== 'string' || !snapshot.indicators || !indicatorKeys.every(key => numeric(snapshot.indicators[key])))) return false
  if (snapshot.candles != null) {
    if (!Array.isArray(snapshot.candles) || snapshot.candles.length > 200) return false
    let previous = -Infinity
    const interval = candleOutlookBars.find(bar => bar.value === selection.bar).milliseconds
    for (const candle of snapshot.candles) {
      const time = Date.parse(candle.datetime)
      if (!validTime(candle.datetime) || time <= previous || snapshot.status === 'READY' && Number.isFinite(previous) && time - previous !== interval || time + interval > Date.parse(snapshot.asOf) || candle.confirmed !== true || !['open', 'high', 'low', 'close'].every(key => numeric(candle[key]) && candle[key] > 0) || !validVolume(candle.volume) || candle.high < Math.max(candle.open, candle.close) || candle.low > Math.min(candle.open, candle.close)) return false
      previous = time
    }
    const last = snapshot.candles.at(-1)
    if (last && (snapshot.price !== last.close || Date.parse(snapshot.candleOpenTime) !== Date.parse(last.datetime) || Date.parse(snapshot.candleCloseTime) !== Date.parse(last.datetime) + interval)) return false
  }
  if (snapshot.tradePlan != null && !validFourHourTradePlan(snapshot.tradePlan, snapshot)) return false
  return true
}
