import { onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'

const refreshMs = 10000

export function useOpenInterest(resolveInstId) {
  const data = ref(null)
  const loading = ref(false)
  const error = ref('')
  let active = false
  let disposed = false
  let timer
  let controller
  let generation = 0

  function stop() {
    window.clearTimeout(timer)
    timer = undefined
    generation += 1
    controller?.abort()
    controller = undefined
    loading.value = false
  }

  function schedule() {
    if (active && !disposed && document.visibilityState !== 'hidden') timer = window.setTimeout(() => { void refresh() }, refreshMs)
  }

  async function refresh() {
    stop()
    if (!active || disposed || document.visibilityState === 'hidden') return false
    const instId = resolveInstId()
    const requestGeneration = generation
    const requestController = new AbortController()
    controller = requestController
    loading.value = true
    try {
      const response = await api.get(`/crypto/${encodeURIComponent(instId)}/open-interest`, { signal: requestController.signal })
      if (disposed || requestController.signal.aborted || requestGeneration !== generation || resolveInstId() !== instId) return false
      const snapshot = response.data
      if (snapshot?.instId !== instId || snapshot.source !== 'OKX' || snapshot.coinSymbol !== instId.split('-')[0] || !Number.isFinite(Date.parse(snapshot.updatedAt)) || ['contracts', 'coinVolume', 'usdValue'].some(key => snapshot[key] !== null && (typeof snapshot[key] !== 'number' || !Number.isFinite(snapshot[key]) || snapshot[key] < 0))) throw new Error('未平仓合约量响应不完整，请重试。')
      if (data.value?.instId === instId && Date.parse(snapshot.updatedAt) < Date.parse(data.value.updatedAt)) return false
      data.value = snapshot
      error.value = ''
      return true
    } catch (failure) {
      if (!disposed && !requestController.signal.aborted && requestGeneration === generation) {
        data.value = null
        const message = failure?.response?.data?.detail || failure?.message || ''
        error.value = /[\u4e00-\u9fff]/.test(message) ? message : '未平仓合约量暂时无法读取，请重试。'
      }
      return false
    } finally {
      if (!disposed && requestGeneration === generation) { loading.value = false; controller = undefined; schedule() }
    }
  }

  const stopWatching = watch(resolveInstId, () => {
    data.value = null
    error.value = ''
    void refresh()
  }, { flush: 'sync' })

  function visibilityChanged() {
    if (document.visibilityState === 'hidden') stop()
    else void refresh()
  }

  onMounted(() => { active = true; document.addEventListener('visibilitychange', visibilityChanged); void refresh() })
  onBeforeUnmount(() => { disposed = true; active = false; stopWatching(); stop(); document.removeEventListener('visibilitychange', visibilityChanged) })
  return { data, loading, error, refresh }
}
