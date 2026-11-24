import { ref } from 'vue'
import api from './api'
import { isValidInstrument } from './instruments'

export const archiveError = ref('')
export const streamCandleBars = Object.freeze(['15m', '1H', '4H', '1W'])
const pendingTickers = new Map()
const pendingCandles = new Map()
let timer
let inFlight = false
let retryDelay = 500
let stopped = false

export function stopStreamArchive() {
  stopped = true
  if (timer) window.clearTimeout(timer)
  timer = undefined
  pendingTickers.clear()
  pendingCandles.clear()
  archiveError.value = ''
}

if (typeof window !== 'undefined') window.addEventListener?.('coinscope:session-ended', stopStreamArchive)

export function queueStreamTickers(tickers) {
  if (stopped) return
  for (const ticker of tickers) {
    if (isValidInstrument(ticker?.instId) && Number(ticker.ts) > 0 && Number(ticker.last) > 0) {
      const previous = pendingTickers.get(ticker.instId)
      if (!previous || Number(ticker.ts) >= Number(previous.ts)) pendingTickers.set(ticker.instId, ticker)
    }
  }
  scheduleSave()
}

export function queueStreamCandles(instId, bar, rows) {
  if (stopped) return
  if (!isValidInstrument(instId) || !streamCandleBars.includes(bar)) return
  for (const data of rows) {
    if (!Array.isArray(data) || data.length < 9 || !['0', '1'].includes(String(data[8]))) continue
    const key = `${instId}|${bar}|${data[0]}`
    const previous = pendingCandles.get(key)
    if (!previous || Number(data[5]) >= Number(previous.data[5]) && !(String(previous.data[8]) === '1' && String(data[8]) !== '1')) pendingCandles.set(key, { instId, bar, data })
  }
  scheduleSave()
}

function scheduleSave() {
  if (stopped || timer || inFlight || !pendingTickers.size && !pendingCandles.size) return
  timer = window.setTimeout(savePending, retryDelay)
}

async function savePending() {
  timer = undefined
  if (stopped || inFlight) return
  const tickers = [...pendingTickers.entries()].slice(0, 32)
  const candles = [...pendingCandles.entries()].slice(0, 128)
  if (!tickers.length && !candles.length) return
  inFlight = true
  try {
    await api.post('/crypto/stream/archive', { tickers: tickers.map(([, value]) => value), candles: candles.map(([, value]) => value) })
    for (const [key, value] of tickers) if (pendingTickers.get(key) === value) pendingTickers.delete(key)
    for (const [key, value] of candles) if (pendingCandles.get(key) === value) pendingCandles.delete(key)
    retryDelay = 500
    archiveError.value = ''
  } catch (failure) {
    if (stopped || failure?.response?.status === 401) { stopStreamArchive(); return }
    archiveError.value = '行情保存暂未完成，正在自动重试。'
    retryDelay = Math.min(Math.max(retryDelay * 2, 1000), 30_000)
  } finally {
    inFlight = false
    scheduleSave()
  }
}
