import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { candleSelectionError, validCandleOutlook } from '../utils/candleOutlook'

export function useCandleOutlook(resolveSelection) {
  const data = ref(null), loading = ref(false), error = ref('')
  let active = false, disposed = false, generation = 0, controller, timer
  const selection = () => { const value = resolveSelection(); return { instId: value.instId, bar: value.bar, asOf: value.asOf || '', enabled: value.enabled !== false } }
  const identity = value => `${value.instId}|${value.bar}|${value.asOf}|${value.enabled}`
  function stop() {
    window.clearTimeout(timer); timer = undefined; generation += 1
    controller?.abort(); controller = undefined; loading.value = false
  }
  function schedule() {
    if (active && !disposed && selection().enabled && !selection().asOf && document.visibilityState !== 'hidden') timer = window.setTimeout(() => { void refresh() }, 60000)
  }
  async function refresh() {
    stop()
    if (!active || disposed || document.visibilityState === 'hidden') return false
    const requested = selection()
    if (!requested.enabled) { data.value = null; error.value = ''; return false }
    const invalid = candleSelectionError(requested)
    if (invalid) { data.value = null; error.value = invalid; return false }
    const requestGeneration = generation, requestController = new AbortController()
    controller = requestController; loading.value = true; data.value = null; error.value = ''
    try {
      const response = await api.get(`/crypto/${encodeURIComponent(requested.instId)}/candle-outlook`, { params: { bar: requested.bar, ...(requested.asOf ? { asOf: requested.asOf } : {}) }, signal: requestController.signal, timeout: 35000 })
      if (disposed || requestController.signal.aborted || generation !== requestGeneration || identity(selection()) !== identity(requested)) return false
      if (!validCandleOutlook(response.data, requested)) throw new Error('选定 K 线的研判数据不完整，请重试。')
      data.value = response.data
      return true
    } catch (failure) {
      if (!disposed && !requestController.signal.aborted && generation === requestGeneration) {
        data.value = null
        const detail = failure?.response?.data?.detail || failure?.message || ''
        error.value = /[\u4e00-\u9fff]/.test(detail) ? String(detail).replace(/okx/gi, '行情源') : '暂时无法取得选定 K 线的研判，请重试。'
      }
      return false
    } finally {
      if (!disposed && generation === requestGeneration) { loading.value = false; controller = undefined; schedule() }
    }
  }
  const stopWatching = watch(() => identity(selection()), () => { data.value = null; error.value = ''; void refresh() }, { flush: 'sync' })
  function visibilityChanged() { if (document.visibilityState === 'hidden') stop(); else void refresh() }
  onMounted(() => { active = true; document.addEventListener('visibilitychange', visibilityChanged); void refresh() })
  onBeforeUnmount(() => { active = false; disposed = true; stopWatching(); stop(); document.removeEventListener('visibilitychange', visibilityChanged) })
  return { data, loading, error, refresh }
}
