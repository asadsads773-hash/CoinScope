import { onBeforeUnmount, onMounted, watch } from 'vue'
import api from '../utils/api'
import { useMarketStore } from '../stores/market'

/** Funding and minute turnover have their own cadence, independent of the price feed. */
export function useMarketMetrics(resolveInstIds) {
  const market = useMarketStore()
  const pending = new Map()
  const lastRequest = new Map()
  let active = false
  let timer
  let generation = 0
  const instIds = () => resolveInstIds().filter(id => id.endsWith('-SWAP'))

  async function request(instId, kind, force) {
    const key = `${instId}|${kind}`
    const cadence = kind === 'funding-rate' ? 30_000 : 60_000
    if (pending.has(key) || !force && Date.now() - (lastRequest.get(key) || 0) < cadence) return
    const controller = new AbortController()
    const requestGeneration = generation
    pending.set(key, controller)
    lastRequest.set(key, Date.now())
    try {
      const { data } = await api.get(`/crypto/${encodeURIComponent(instId)}/${kind}`, {
        signal: controller.signal, timeout: kind === 'turnover' ? 60_000 : 12_000,
      })
      if (!active || requestGeneration !== generation) return
      if (kind === 'funding-rate') market.fundingRates[instId] = data
      else market.turnovers[instId] = data
      delete market.metricErrors[key]
    } catch (error) {
      if (error.code === 'ERR_CANCELED' || !active || requestGeneration !== generation) return
      market.metricErrors[key] = kind === 'funding-rate' ? '资金费率读取失败，稍后自动重试。' : '成交额读取失败，稍后自动重试。'
    } finally {
      if (pending.get(key) === controller) pending.delete(key)
    }
  }

  function refresh(force = false) {
    if (!active || document.visibilityState === 'hidden') return
    for (const instId of instIds()) {
      void request(instId, 'funding-rate', force)
      void request(instId, 'turnover', force)
    }
  }

  function reset() {
    generation += 1
    for (const controller of pending.values()) controller.abort()
    pending.clear()
    refresh(true)
  }

  watch(() => instIds().sort().join(','), reset)
  onMounted(() => {
    active = true
    refresh(true)
    timer = window.setInterval(refresh, 5_000)
    document.addEventListener('visibilitychange', reset)
  })
  onBeforeUnmount(() => {
    active = false
    generation += 1
    window.clearInterval(timer)
    for (const controller of pending.values()) controller.abort()
    document.removeEventListener('visibilitychange', reset)
  })
}
