import { defineStore } from 'pinia'
import { ref } from 'vue'
import api from '../utils/api'
import { paperAccountHeaders } from '../utils/paperAccount'

const emptyState = () => ({ account: null, positions: [], orders: [], trades: [], symbols: [], feeRate: 0.001, gatewayName: 'PAPER' })

function messageFor(error, fallback) {
  return error?.response?.data?.detail || error?.message || fallback
}

export const usePaperTradingStore = defineStore('paper-trading', () => {
  const state = ref(emptyState())
  const loading = ref(false)
  const error = ref('')
  const actionCount = ref(0)
  let generation = 0
  let pendingRead

  function cancelRefresh() {
    generation += 1
    pendingRead?.controller.abort()
    pendingRead = undefined
    loading.value = false
  }

  function refresh() {
    if (pendingRead) return pendingRead.promise
    const requestGeneration = ++generation
    const controller = new AbortController()
    loading.value = true
    const promise = (async () => {
      try {
        const response = await api.get('/paper-trading/state', { headers: paperAccountHeaders(), signal: controller.signal })
        if (controller.signal.aborted || requestGeneration !== generation) return false
        const data = response.data
        if (!data?.account || !Array.isArray(data.orders) || !Array.isArray(data.trades) || !Array.isArray(data.positions)) {
          throw new Error('模拟账户响应不完整，请刷新重试。')
        }
        state.value = data
        error.value = ''
        return true
      } catch (failure) {
        if (!controller.signal.aborted && requestGeneration === generation) {
          error.value = messageFor(failure, '模拟账户暂时无法读取，请刷新重试。')
        }
        return false
      } finally {
        if (requestGeneration === generation) {
          pendingRead = undefined
          loading.value = false
        }
      }
    })()
    pendingRead = { controller, promise }
    // A synchronous storage failure can finish before pendingRead is assigned.
    promise.then(() => { if (pendingRead?.promise === promise) pendingRead = undefined })
    return promise
  }

  async function mutate(path, payload) {
    actionCount.value += 1
    try {
      const response = await api.post(path, payload, { headers: paperAccountHeaders() })
      cancelRefresh()
      // An accepted order stays accepted even if its following account read fails.
      await refresh()
      return response.data
    } catch (failure) {
      const operationError = new Error(messageFor(failure, '委托操作未完成，请重试。'))
      operationError.uncertain = !failure?.response || failure.response.status >= 500
      operationError.status = failure?.response?.status
      throw operationError
    } finally {
      actionCount.value -= 1
    }
  }

  function placeOrder(payload) {
    return mutate('/paper-trading/orders', payload)
  }

  function cancelOrder(orderId) {
    return mutate(`/paper-trading/orders/${encodeURIComponent(orderId)}/cancel`, {})
  }

  return { state, loading, error, actionCount, refresh, cancelRefresh, placeOrder, cancelOrder }
})
