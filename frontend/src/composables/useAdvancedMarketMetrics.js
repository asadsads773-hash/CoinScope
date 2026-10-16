import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { validAdvancedMarketMetrics } from '../utils/advancedMarketMetrics'

export function useAdvancedMarketMetrics(resolveInstId) {
  const data = ref(null), loading = ref(false), error = ref('')
  let active = false, disposed = false, generation = 0, controller, timer
  function stop() { window.clearTimeout(timer); timer = undefined; generation += 1; controller?.abort(); controller = undefined; loading.value = false }
  function schedule() { if (active && !disposed && document.visibilityState !== 'hidden') timer = window.setTimeout(() => { void refresh() }, 60000) }
  async function refresh() {
    stop()
    if (!active || disposed || document.visibilityState === 'hidden') return false
    const instId = resolveInstId()
    if (!/^(BTC|ETH)-USDT-SWAP$/.test(instId || '')) { data.value = null; error.value = ''; return false }
    const requestGeneration = generation, requestController = new AbortController()
    controller = requestController; loading.value = true
    try {
      const response = await api.get(`/crypto/${encodeURIComponent(instId)}/advanced-metrics`, { signal: requestController.signal, timeout: 30000 })
      if (disposed || requestController.signal.aborted || generation !== requestGeneration || resolveInstId() !== instId) return false
      if (!validAdvancedMarketMetrics(response.data, instId)) throw new Error('杠杆风险与跨交易所强平数据响应不完整，请重试。')
      if (data.value?.instId === instId && Date.parse(response.data.updatedAt) < Date.parse(data.value.updatedAt)) return false
      data.value = response.data; error.value = ''; return true
    } catch (failure) {
      if (!disposed && !requestController.signal.aborted && generation === requestGeneration) {
        data.value = null
        const detail = failure?.response?.data?.detail || failure?.message || ''
        error.value = /[\u4e00-\u9fff]/.test(detail) ? detail : '杠杆风险与跨交易所强平数据暂时无法读取，请重试。'
      }
      return false
    } finally { if (!disposed && generation === requestGeneration) { loading.value = false; controller = undefined; schedule() } }
  }
  const stopWatching = watch(resolveInstId, () => { data.value = null; error.value = ''; void refresh() }, { flush: 'sync' })
  function visibilityChanged() { if (document.visibilityState === 'hidden') stop(); else void refresh() }
  onMounted(() => { active = true; document.addEventListener('visibilitychange', visibilityChanged); void refresh() })
  onBeforeUnmount(() => { active = false; disposed = true; stopWatching(); stop(); document.removeEventListener('visibilitychange', visibilityChanged) })
  return { data, loading, error, refresh }
}
