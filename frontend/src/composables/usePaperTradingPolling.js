import { onBeforeUnmount, onMounted } from 'vue'
import { usePaperTradingStore } from '../stores/paperTrading'

export function usePaperTradingPolling() {
  const paper = usePaperTradingStore()
  let timer
  let disposed = false

  function stop() {
    clearInterval(timer)
    timer = undefined
    paper.cancelRefresh()
  }

  function start() {
    stop()
    if (disposed || document.visibilityState === 'hidden') return
    void paper.refresh()
    timer = setInterval(() => { void paper.refresh() }, 3000)
  }

  onMounted(() => {
    document.addEventListener('visibilitychange', start)
    start()
  })
  onBeforeUnmount(() => {
    disposed = true
    document.removeEventListener('visibilitychange', start)
    stop()
  })
}
