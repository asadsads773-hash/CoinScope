import { defineStore } from 'pinia'
import { onScopeDispose, ref } from 'vue'
import api from '../utils/api'
import { isRemovedInstrument, isValidInstrument, normalizeInstId } from '../utils/instruments'
import { accountWatchlistKeys, claimLegacyWatchlist } from '../utils/accountStorage.js'
import { expireSession, getCurrentUser, refreshSession } from '../utils/authSession.js'

const initialWatchlist = ['BTC-USDT', 'ETH-USDT']
const watchlistLimit = 32
const watchlistSyncTimeoutMs = 20000
const watchlistLimitMessage = `自选最多保存 ${watchlistLimit} 个品种，请先手动移除不需要的品种后重试；原有自选不会自动删除。`
const assetNames = { BTC: 'Bitcoin', ETH: 'Ethereum', QQQ: '纳指 ETF 合约', XAUT: '黄金代币', XAU: '黄金永续', DOGE: 'Dogecoin', ADA: 'Cardano', LTC: 'Litecoin', DOT: 'Polkadot', LINK: 'Chainlink', AVAX: 'Avalanche' }

function numberOrFallback(value, fallback = null) {
  if (value === null || value === undefined || String(value).trim() === '') return fallback
  const number = Number(value)
  return Number.isFinite(number) ? number : fallback
}

function storedWatchlist(keys) {
  claimLegacyWatchlist(keys)
  const raw = localStorage.getItem(keys.watchlist)
  if (raw === null) return [...initialWatchlist]
  const parsed = JSON.parse(raw)
  if (!Array.isArray(parsed)) throw new Error('自选保存内容无法读取，请检查浏览器存储后重试。')
  // Keep unavailable instruments in storage. Hiding one from current market
  // coverage must not silently erase the user's saved favourites.
  return [...new Set(parsed.filter(item => typeof item === 'string').map(normalizeInstId))]
}

function readWatchlist(keys) {
  try {
    return storedWatchlist(keys).filter(isValidInstrument)
  } catch {
    return [...initialWatchlist]
  }
}

function checkWatchlistAddition(saved, instId) {
  if (!saved.includes(instId) && saved.filter(isValidInstrument).length >= watchlistLimit) throw new Error(watchlistLimitMessage)
}

export const useMarketStore = defineStore('market', () => {
  const readOnly = getCurrentUser()?.readOnly === true
  const storageKeys = accountWatchlistKeys()
  const watchlistKey = storageKeys.watchlist
  const pendingWatchlistKey = storageKeys.pending
  const watchlist = ref(readOnly ? [...initialWatchlist, 'BTC-USDT-SWAP', 'ETH-USDT-SWAP'] : readWatchlist(storageKeys))
  const watchlistSyncError = ref('')
  const watchlistSyncing = ref(false)
  const watchlistHistory = ref(null)
  const tickers = ref({})
  const streamCandles = ref({})
  const fundingRates = ref({})
  const turnovers = ref({})
  const metricErrors = ref({})
  const loading = ref(false)
  const error = ref('')
  const lastUpdated = ref(null)
  const feedMode = ref('connecting')
  const pendingTickerRequests = new Map()
  let tickerRequestCount = 0
  let watchlistController
  let watchlistRequest
  let watchlistResync = false
  let watchlistMigrated = false
  let watchlistDisposed = false
  let watchlistRetryTimer
  const volatilePendingWatchlist = {}

  function readPendingWatchlist() {
    try {
      const parsed = JSON.parse(localStorage.getItem(pendingWatchlistKey) || '{}')
      return { ...(parsed && typeof parsed === 'object' && !Array.isArray(parsed) ? parsed : {}), ...volatilePendingWatchlist }
    } catch { return { ...volatilePendingWatchlist } }
  }

  function enqueueWatchlist(instIds, operation) {
    const pending = readPendingWatchlist()
    for (const instId of instIds) {
      const change = { operation, token: `${Date.now()}-${Math.random().toString(36).slice(2)}` }
      pending[instId] = change
      volatilePendingWatchlist[instId] = change
    }
    watchlistController?.abort()
    if (watchlistRequest) watchlistResync = true
    try {
      localStorage.setItem(pendingWatchlistKey, JSON.stringify(pending))
      for (const instId of instIds) delete volatilePendingWatchlist[instId]
    } catch { watchlistSyncError.value = '自选已保存，待同步操作暂时无法存储；请保持页面打开并重试同步。' }
  }

  function applySavedWatchlist(data) {
    if (!Array.isArray(data?.instIds) || data.instIds.some(id => typeof id !== 'string' || !isValidInstrument(id))) throw new Error('自选同步响应不完整，请稍后重试。')
    const next = new Set(data.instIds)
    for (const [id, change] of Object.entries(readPendingWatchlist())) {
      if (!isValidInstrument(id)) continue
      if (change.operation === 'add') next.add(id)
      else if (change.operation === 'remove') next.delete(id)
    }
    const unavailable = storedWatchlist(storageKeys).filter(id => !isValidInstrument(id))
    const saved = [...next, ...unavailable]
    if (JSON.stringify(storedWatchlist(storageKeys)) !== JSON.stringify(saved)) localStorage.setItem(watchlistKey, JSON.stringify(saved))
    watchlist.value = [...next]
    watchlistHistory.value = data.history || null
    watchlistSyncError.value = ''
  }

  function syncSavedWatchlist() {
    if (readOnly || watchlistDisposed || typeof window === 'undefined') return Promise.resolve(false)
    // Polls and focus events share the current work. Only an actual local edit
    // schedules another pass; otherwise slow/failed requests bypass retry delay.
    if (watchlistRequest) return watchlistRequest
    window.clearTimeout(watchlistRetryTimer)
    watchlistSyncing.value = true
    watchlistController = new AbortController()
    const controller = watchlistController
    const signal = controller.signal
    const config = { signal, headers: { 'X-Session-Account': storageKeys.accountId } }
    let timedOut = false
    const deadline = window.setTimeout(() => { timedOut = true; controller.abort() }, watchlistSyncTimeoutMs)
    const exchange = action => new Promise((resolve, reject) => {
      let settled = false
      const finish = (callback, value) => {
        if (settled) return
        settled = true
        signal.removeEventListener('abort', onAbort)
        callback(value)
      }
      const onAbort = () => finish(reject, Object.assign(new Error('Watchlist request cancelled'), { code: 'ERR_CANCELED' }))
      if (signal.aborted) { onAbort(); return }
      signal.addEventListener('abort', onAbort, { once: true })
      // Some embedded-browser transports ignore abort or never settle. Release
      // the single-flight slot independently and ignore their late completion.
      Promise.resolve().then(() => {
        if (signal.aborted) { onAbort(); return }
        return action()
      }).then(value => finish(resolve, value), error => finish(reject, error))
    })
    // Assign the request before reading storage: synchronous failures must also
    // release the single-flight reference so a repaired store can retry.
    watchlistRequest = Promise.resolve().then(async () => {
      try {
        if (signal.aborted || watchlistDisposed) return false
        const session = await refreshSession(true)
        if (session.user?.accountId !== storageKeys.accountId) { expireSession(); return false }
        if (signal.aborted || watchlistDisposed) return false
        // Merge old per-origin favourites once per app opening. Server-side
        // deletion tombstones prevent an older port/tab from reviving removals.
        const legacyInstIds = watchlistMigrated ? null : storedWatchlist(storageKeys).filter(isValidInstrument)
        if (legacyInstIds?.length > watchlistLimit) throw new Error(watchlistLimitMessage)
        let response = watchlistMigrated
          ? await exchange(() => api.get('/crypto/watchlist', config))
          : await exchange(() => api.post('/crypto/watchlist/migrate', { instIds: legacyInstIds }, config))
        if (signal.aborted || watchlistDisposed) return false
        watchlistMigrated = true
        for (const [id, change] of Object.entries(readPendingWatchlist())) {
          if (!isValidInstrument(id) || !['add', 'remove'].includes(change.operation)) continue
          if (signal.aborted || watchlistDisposed) return false
          response = change.operation === 'add'
            ? await exchange(() => api.post(`/crypto/watchlist/${encodeURIComponent(id)}`, {}, config))
            : await exchange(() => api.delete(`/crypto/watchlist/${encodeURIComponent(id)}`, config))
          if (signal.aborted || watchlistDisposed) return false
          const remaining = readPendingWatchlist()
          if (remaining[id]?.token === change.token) delete remaining[id]
          localStorage.setItem(pendingWatchlistKey, JSON.stringify(remaining))
          if (volatilePendingWatchlist[id]?.token === change.token) delete volatilePendingWatchlist[id]
        }
        if (signal.aborted || watchlistDisposed) return false
        if (getCurrentUser()?.accountId !== storageKeys.accountId) { expireSession(); return false }
        applySavedWatchlist(response.data)
        return true
      } catch (error) {
        if ((!signal.aborted || timedOut) && !watchlistDisposed) {
          watchlistSyncError.value = timedOut ? '自选同步超时，已保留当前自选，将自动重试。'
            : error?.message === watchlistLimitMessage ? watchlistLimitMessage : '自选已保存在当前浏览器，服务器同步未完成，将自动重试。'
          watchlistRetryTimer = window.setTimeout(() => { void syncSavedWatchlist() }, 30000)
        }
        return false
      } finally {
        window.clearTimeout(deadline)
        if (watchlistController === controller) watchlistController = undefined
        watchlistRequest = undefined
        watchlistSyncing.value = false
        if (watchlistResync && !watchlistDisposed) { watchlistResync = false; void syncSavedWatchlist() }
      }
    })
    return watchlistRequest
  }

  function syncWatchlist() {
    if (readOnly) return
    try { watchlist.value = storedWatchlist(storageKeys).filter(isValidInstrument) } catch { /* Preserve the last readable list. */ }
  }

  function updateWatchlist(update) {
    // Another tab may have added or removed an instrument while this tab was
    // open or waiting for ticker validation. Always modify the latest storage.
    const saved = storedWatchlist(storageKeys)
    const next = update(saved)
    if (JSON.stringify(next) !== JSON.stringify(saved)) localStorage.setItem(watchlistKey, JSON.stringify(next))
    watchlist.value = next.filter(isValidInstrument)
  }

  if (!readOnly && typeof window !== 'undefined') {
    const refreshSaved = () => { syncWatchlist(); void syncSavedWatchlist() }
    const onStorage = event => {
      if (![watchlistKey, pendingWatchlistKey, null].includes(event.key)) return
      if (watchlistRequest) { watchlistResync = true; watchlistController?.abort() }
      refreshSaved()
    }
    const onVisibility = () => { if (document.visibilityState !== 'hidden') refreshSaved() }
    window.addEventListener('storage', onStorage)
    window.addEventListener('focus', refreshSaved)
    window.addEventListener('online', refreshSaved)
    document.addEventListener('visibilitychange', onVisibility)
    void syncSavedWatchlist()
    onScopeDispose(() => {
      watchlistDisposed = true
      watchlistController?.abort()
      window.clearTimeout(watchlistRetryTimer)
      window.removeEventListener('storage', onStorage)
      window.removeEventListener('focus', refreshSaved)
      window.removeEventListener('online', refreshSaved)
      document.removeEventListener('visibilitychange', onVisibility)
    })
  }

  function applyTicker(ticker) {
    const instId = ticker?.instId
    const timestamp = Date.parse(ticker?.datetime)
    if (!isValidInstrument(instId) || !Number.isFinite(timestamp)) return false
    const previousTimestamp = Date.parse(tickers.value[instId]?.datetime)
    if (Number.isFinite(previousTimestamp) && timestamp < previousTimestamp) return false
    tickers.value[instId] = ticker
    return true
  }

  function fetchTickers(instIds = watchlist.value) {
    const uniqueInstIds = [...new Set(instIds.map(normalizeInstId).filter(isValidInstrument))].sort()
    if (!uniqueInstIds.length) return Promise.resolve(false)
    const requestKey = uniqueInstIds.join(',')
    if (pendingTickerRequests.has(requestKey)) return pendingTickerRequests.get(requestKey)
    tickerRequestCount += 1
    loading.value = true
    error.value = ''
    const request = (async () => {
      try {
        const batches = []
        // The provider reads SPOT and SWAP separately. Parallel market batches
        // let one market paint immediately without waiting for the other.
        for (const swap of [false, true]) {
          const ids = uniqueInstIds.filter(id => id.endsWith('-SWAP') === swap)
          for (let offset = 0; offset < ids.length; offset += 32) batches.push(ids.slice(offset, offset + 32))
        }
        const results = await Promise.allSettled(batches.map(async batch => {
          const response = await api.get('/crypto/tickers', { params: { instIds: batch.join(',') } })
          if (!Array.isArray(response.data)) throw new Error('Invalid ticker response.')
          for (const ticker of response.data) applyTicker(ticker)
        }))
        const failed = results.find(result => result.status === 'rejected')
        if (failed) {
          error.value = String(failed.reason?.response?.data?.detail || '行情暂时无法读取，请稍后重试。').replace(/okx/gi, '行情源')
          return false
        }
        lastUpdated.value = Date.now()
        return true
      } finally {
        pendingTickerRequests.delete(requestKey)
        tickerRequestCount -= 1
        loading.value = tickerRequestCount > 0
      }
    })()
    pendingTickerRequests.set(requestKey, request)
    return request
  }

  function applyStreamTicker(rawTicker) {
    const instId = rawTicker?.instId
    const last = Number(rawTicker?.last)
    const open24h = Number(rawTicker?.open24h)
    const timestamp = Number(rawTicker?.ts)
    if (!isValidInstrument(instId) || !Number.isFinite(last) || last <= 0 || !Number.isFinite(open24h)
      || !Number.isFinite(timestamp) || timestamp <= 0 || !Number.isFinite(new Date(timestamp).getTime())) return false

    const [baseCcy, quoteCcy] = instId.split('-')
    const change24h = last - open24h
    return applyTicker({
      ...tickers.value[instId],
      instId,
      name: tickers.value[instId]?.name || (assetNames[baseCcy] || baseCcy),
      baseCcy,
      quoteCcy,
      exchange: instId.endsWith('-SWAP') ? 'SWAP' : 'SPOT',
      datetime: new Date(timestamp).toISOString(),
      last,
      open24h,
      change24h,
      changePercent24h: open24h === 0 ? null : (change24h / open24h) * 100,
      high24h: numberOrFallback(rawTicker.high24h, tickers.value[instId]?.high24h),
      low24h: numberOrFallback(rawTicker.low24h, tickers.value[instId]?.low24h),
      volume24h: rawTicker.vol24h ?? tickers.value[instId]?.volume24h ?? null,
      volumeCcy24h: rawTicker.volCcy24h ?? tickers.value[instId]?.volumeCcy24h ?? null,
      turnover24h: instId.endsWith('-SWAP') ? null : rawTicker.volCcy24h ?? tickers.value[instId]?.turnover24h ?? null,
    })
  }

  function commitStreamUpdate() {
    lastUpdated.value = Date.now()
    error.value = ''
  }

  function applyCandle(instId, bar, candle) {
    if (!isValidInstrument(instId) || !candle) return
    const timestamp = Date.parse(candle.datetime)
    const values = [candle.open, candle.high, candle.low, candle.close, candle.volume].map(value => numberOrFallback(value))
    if (!Number.isFinite(timestamp) || timestamp <= 0 || values.some(value => value == null)) return
    const [open, high, low, close, volume] = values
    if (Math.min(open, high, low, close) <= 0 || volume < 0 || high < Math.max(open, close) || low > Math.min(open, close)) return
    const key = `${instId}|${bar}`
    const previous = streamCandles.value[key]
    if (previous && (timestamp < Date.parse(previous.datetime) || timestamp === Date.parse(previous.datetime) && volume < previous.volume)) return
    if (previous?.confirmed && timestamp === Date.parse(previous.datetime) && candle.confirmed !== true) return
    streamCandles.value[key] = { datetime: new Date(timestamp).toISOString(), open, high, low, close, volume,
      quoteVolume: numberOrFallback(candle.quoteVolume), confirmed: candle.confirmed === true }
  }

  function applyStreamCandle(instId, bar, row) {
    if (!Array.isArray(row) || row.length < 9) return
    const timestamp = Number(row[0])
    if (!Number.isFinite(timestamp) || timestamp <= 0 || !Number.isFinite(new Date(timestamp).getTime())) return
    applyCandle(instId, bar, { datetime: new Date(timestamp).toISOString(), open: row[1], high: row[2], low: row[3], close: row[4],
      volume: row[5], quoteVolume: row[7], confirmed: String(row[8]) === '1' })
  }

  function applyRestCandles(instId, bar, candles) {
    if (!Array.isArray(candles)) return
    for (const candle of candles) applyCandle(instId, bar, candle)
  }

  async function addInstrument(rawInstId) {
    if (readOnly) throw new Error('访客账号仅可浏览。')
    const instId = normalizeInstId(rawInstId)
    if (isRemovedInstrument(instId)) throw new Error('该交易对已移出行情范围。')
    if (!isValidInstrument(instId)) throw new Error('请输入有效品种，例如 BTC、QQQ 或 XAUT。')
    checkWatchlistAddition(storedWatchlist(storageKeys), instId)
    const fetched = await fetchTickers([instId])
    if (!fetched || !tickers.value[instId]) throw new Error(error.value || `暂时没有 ${instId} 的行情。`)
    updateWatchlist(saved => {
      checkWatchlistAddition(saved, instId)
      return saved.includes(instId) ? saved : [...saved, instId]
    })
    if (typeof window !== 'undefined') { enqueueWatchlist([instId], 'add'); void syncSavedWatchlist() }
    return instId
  }

  function removeInstrument(instId) {
    removeInstruments([instId])
  }

  function removeInstruments(instIds) {
    if (readOnly) return
    const removed = new Set(instIds.map(normalizeInstId))
    updateWatchlist(saved => saved.filter(item => !removed.has(item)))
    if (typeof window !== 'undefined') { enqueueWatchlist([...removed].filter(isValidInstrument), 'remove'); void syncSavedWatchlist() }
  }

  return { readOnly, watchlist, watchlistSyncError, watchlistSyncing, watchlistHistory, tickers, streamCandles, fundingRates, turnovers, metricErrors, loading, error, lastUpdated, feedMode, fetchTickers, applyStreamTicker, applyStreamCandle, applyRestCandles, commitStreamUpdate, addInstrument, removeInstrument, removeInstruments, syncWatchlist, syncSavedWatchlist }
})
