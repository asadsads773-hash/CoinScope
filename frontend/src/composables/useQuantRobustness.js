import { computed, onBeforeUnmount, ref, watch } from 'vue'
import api from '../utils/api'
import { robustnessIdentity, robustnessPayload, robustnessValidation, validRobustnessResult } from '../utils/quantRobustness.js'

export function useQuantRobustness(selection, costs) {
  const data = ref(null)
  const loading = ref(false)
  const error = ref('')
  const validation = computed(() => robustnessValidation(selection(), costs))
  const identity = computed(() => robustnessIdentity(selection(), costs))
  let generation = 0
  let disposed = false
  let controller

  function clear() {
    ++generation
    controller?.abort()
    controller = undefined
    data.value = null
    error.value = ''
    loading.value = false
  }
  const stopWatch = watch(identity, clear, { flush: 'sync' })

  async function run() {
    if (disposed || loading.value || validation.value) return false
    clear()
    const currentGeneration = generation
    const currentIdentity = identity.value
    const payload = robustnessPayload(selection(), costs)
    controller = new AbortController()
    loading.value = true
    try {
      const response = await api.post('/quant/robustness', payload, { signal: controller.signal, timeout: 180000 })
      if (disposed || currentGeneration !== generation || currentIdentity !== identity.value) return false
      if (!validRobustnessResult(response.data, payload)) throw new Error('验证结果不完整或与当前参数不一致，请重新验证。')
      data.value = response.data
      return true
    } catch (cause) {
      if (disposed || currentGeneration !== generation || currentIdentity !== identity.value || cause?.code === 'ERR_CANCELED') return false
      const message = cause?.response?.data?.detail || cause?.response?.data?.message || cause?.message || ''
      error.value = /[\u4e00-\u9fff]/.test(message) ? message : '稳健性验证暂未完成，请稍后重试。'
      return false
    } finally {
      if (!disposed && currentGeneration === generation) { loading.value = false; controller = undefined }
    }
  }

  onBeforeUnmount(() => { disposed = true; clear(); stopWatch() })
  return { data, loading, error, validation, run }
}
