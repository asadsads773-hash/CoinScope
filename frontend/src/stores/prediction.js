import { defineStore } from 'pinia'
import { ref } from 'vue'
import api from '../utils/api'
import { paperAccountHeaders } from '../utils/paperAccount'
import { compatibleModels, predictionDefaults } from '../utils/prediction'

const emptyState = () => ({ instrument: 'BTC-USDT-SWAP', bar: '1H', defaults: predictionDefaults,
  data: { count: 0, gaps: 0, latestCandles: [] }, strategies: [], models: [], predictions: [], tasks: [], backtests: [], service: { available: false } })
const failureMessage = (failure, fallback) => failure?.response?.data?.detail || failure?.message || fallback

export const usePredictionStore = defineStore('prediction', () => {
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
        const response = await api.get('/prediction/state', { headers: paperAccountHeaders(), signal: controller.signal })
        if (controller.signal.aborted || requestGeneration !== generation) return false
        const data = response.data
        if (!data?.data || !Array.isArray(data.strategies) || !Array.isArray(data.models)
          || !Array.isArray(data.predictions) || !Array.isArray(data.tasks)
          || (data.backtests != null && !Array.isArray(data.backtests))) throw new Error('预测工作台响应不完整，请刷新重试。')
        state.value = data
        error.value = ''
        return true
      } catch (failure) {
        if (!controller.signal.aborted && requestGeneration === generation) error.value = failureMessage(failure, '预测工作台读取失败，请刷新重试。')
        return false
      } finally {
        if (requestGeneration === generation) {
          pendingRead = undefined
          loading.value = false
        }
      }
    })()
    pendingRead = { controller, promise }
    promise.then(() => { if (pendingRead?.promise === promise) pendingRead = undefined })
    return promise
  }

  async function mutate(path, payload, collection) {
    actionCount.value += 1
    try {
      const response = await api.post(`/prediction${path}`, payload, { headers: paperAccountHeaders(), timeout: 30000 })
      const accepted = response.data
      cancelRefresh()
      if (accepted?.id && collection) state.value[collection] = [accepted, ...state.value[collection].filter(row => row.id !== accepted.id)]
      // A persisted task/version remains accepted if the following read fails.
      await refresh()
      return accepted
    } catch (failure) {
      throw new Error(failureMessage(failure, '操作未完成，请重试。'))
    } finally {
      actionCount.value -= 1
    }
  }

  const saveStrategy = payload => mutate('/strategies', payload, 'strategies')
  const syncData = count => mutate('/data/sync', { count }, 'tasks')
  const train = strategyId => mutate('/models/train', { strategyId }, 'tasks')
  const backtest = strategyId => mutate('/backtests', { strategyId }, 'tasks')
  function predict(strategyId, modelId) {
    if (!compatibleModels(state.value.models, strategyId).some(model => String(model.id) === String(modelId))) {
      return Promise.reject(new Error('请选择当前规则版本训练出的模型。'))
    }
    return mutate('/predict', { strategyId, modelId }, 'predictions')
  }

  return { state, loading, error, actionCount, refresh, cancelRefresh, saveStrategy, syncData, train, backtest, predict }
})
