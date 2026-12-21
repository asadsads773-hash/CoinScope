<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { getCurrentUser } from '../utils/authSession'
import { isClosePreview, isCloseResult } from '../utils/phaseThree'
import { activeLiveSession, liveOrderStatusLabels, liveStatusLabels, quantLeverageLimit } from '../utils/quantLive'

const props = defineProps({ preset: { type: Object, required: true }, instrument: Object, canOperate: Boolean })
const snapshot = ref(null)
const notional = ref('')
const leverage = ref('')
const loading = ref(false)
const pending = ref(false)
const loadError = ref('')
const actionError = ref('')
const message = ref('')
let controller
let timer
let disposed = false
const sessions = computed(() => snapshot.value?.sessions || [])
const connection = computed(() => snapshot.value?.connection)
const running = computed(() => sessions.value.some(item => item.instId === props.preset.instId && activeLiveSession(item)))
const setupError = computed(() => {
  if (loadError.value) return loadError.value
  if (!connection.value) return '正在检查实盘账户。'
  if (connection.value.environment !== 'REAL' || !connection.value.connected) return connection.value.message || '实盘账户暂未连接。'
  if (!connection.value.tradePermission) return '实盘 API Key 缺少交易权限。'
  if (String(connection.value.acctLv) !== '2') return '请在 OKX 将实盘账户切换为支持逐仓永续的合约模式。'
  if (connection.value.posMode !== 'net_mode') return '请在 OKX 将实盘账户切换为单向持仓。'
  if (running.value) return '该合约已有运行中的实盘策略。'
  return ''
})
const amount = computed(() => Number(notional.value))
const multiplier = computed(() => Number(leverage.value))
const leverageLimit = computed(() => quantLeverageLimit(props.instrument))
const formReady = computed(() => Number.isFinite(amount.value) && amount.value > 0
  && multiplier.value >= 1 && multiplier.value <= leverageLimit.value && Number(multiplier.value.toFixed(8)) === multiplier.value)
const records = computed(() => sessions.value.slice(0, 12))
const activeCount = computed(() => sessions.value.filter(activeLiveSession).length)

async function refresh() {
  if (disposed) return
  clearTimeout(timer)
  controller?.abort()
  controller = new AbortController()
  const { signal } = controller
  loading.value = true
  try {
    const { data } = await api.get('/quant/real/state', { signal, timeout: 90000 })
    if (signal.aborted) return
    if (!Array.isArray(data?.sessions) || !data.connection) throw Error('状态响应不完整')
    snapshot.value = data
    loadError.value = ''
  } catch {
    if (!signal.aborted) loadError.value = '实盘状态暂未更新，请重试。'
  } finally {
    if (!signal.aborted) {
      loading.value = false
      timer = setTimeout(() => { if (!document.hidden) void refresh() }, 10000)
    }
  }
}

function onVisibilityChange() {
  if (!document.hidden && !loading.value) void refresh()
}
function start() {
  if (!props.canOperate || !formReady.value || setupError.value || pending.value) return
  if (!window.confirm(`启动 ${props.preset.instId} 实盘策略？每策略单位 ${amount.value} USDT，逐仓 ${multiplier.value} 倍。`)) return
  return act('/quant/real/sessions', { presetId: props.preset.id, unitNotionalUsdt: amount.value, leverage: multiplier.value, confirmReal: true },
    data => data?.status === 'RUNNING' ? '策略已启动。' : '已提交启动。')
}
async function act(path, payload, success) {
  if (!props.canOperate || pending.value) return
  pending.value = true
  actionError.value = ''
  message.value = ''
  try {
    const response = await api.post(path, payload, { timeout: 180000 })
    message.value = typeof success === 'function' ? success(response.data) : success
  } catch (error) {
    actionError.value = error.response?.data?.detail || '操作结果暂未确认，请先查看实盘运行状态。'
  } finally {
    pending.value = false
    void refresh()
  }
}
async function stop(session) {
  if (!props.canOperate || pending.value || ['STOPPING', 'FLATTENING'].includes(session.status)) return
  pending.value = true
  actionError.value = ''
  message.value = ''
  try {
    const sessionIds = [session.sessionId]
    const { data: preview } = await api.post('/quant/real/sessions/close-batch/preview', { sessionIds }, { timeout: 60000 })
    if (!isClosePreview(preview, true, getCurrentUser()?.accountId, sessionIds)) throw new Error('实盘平仓预览响应无效，未提交任何平仓请求。')
    const item = preview.items[0]
    if (!window.confirm(`确认实盘平仓预览：${item.instId} ${item.bar}，方向 ${item.direction}，可平 ${item.closableVolume ?? '待核对'} 张，关联委托 ${item.orders.length} 笔，排除人工挂单 ${preview.manualOrdersExcluded.length} 笔，有效至 ${new Date(preview.expiresAt).toLocaleString('zh-CN')}。`)) return
    const { data: result } = await api.post('/quant/real/sessions/close-batch', {
      previewId: preview.previewId, sessionIds: preview.selected, confirmClose: true, confirmReal: true,
    }, { timeout: 90000 })
    if (!isCloseResult(result, true)) throw new Error('实盘平仓结果响应无效，请刷新后核对，避免重复操作。')
    message.value = `已受理 ${result.accepted.length} 项，已核实成交 ${result.filled.length} 项，待核对 ${result.unconfirmed.length} 项，拒绝 ${result.rejected.length} 项。`
  } catch (error) {
    actionError.value = error.response?.data?.detail || error.message || '平仓结果暂未确认，请先查看实盘运行状态与交易所持仓。'
  } finally {
    pending.value = false
    void refresh()
  }
}
function confirmFlat(session) {
  if (!props.canOperate || pending.value || !window.confirm(`确认 ${session.instId} 已空仓，并归档旧策略仓位记录？`)) return
  return act(`/quant/real/reconciliation/${encodeURIComponent(session.instId)}/confirm-flat`, {}, '已核对实盘空仓。')
}

watch(() => props.preset.id, () => { actionError.value = ''; message.value = '' })
onMounted(() => { void refresh(); document.addEventListener('visibilitychange', onVisibilityChange) })
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  clearTimeout(timer)
  document.removeEventListener('visibilitychange', onVisibilityChange)
})
</script>

<template>
  <section class="panel real-execution" id="real-execution" aria-labelledby="real-execution-title">
    <div class="execution-head">
      <div><h2 id="real-execution-title">实盘策略</h2><p>{{ activeCount }} 个运行中 · OKX 真钱账户</p></div>
      <button type="button" class="outline-action" :disabled="loading" @click="refresh">{{ loading ? '更新中…' : '刷新策略状态' }}</button>
    </div>
    <form v-if="canOperate" class="execution-form" @submit.prevent="start">
      <div class="execution-preset"><strong>{{ preset.name }}</strong><span>{{ preset.instId }} · {{ preset.bar }} · {{ preset.summary }}</span></div>
      <div class="execution-inputs">
        <label>每策略单位名义金额（USDT）<input v-model="notional" type="number" min="0.00000001" step="any" required :disabled="pending" /></label>
        <label>逐仓杠杆（1 至 {{ leverageLimit }} 倍）<input v-model="leverage" type="number" min="1" :max="leverageLimit" step="any" required :disabled="pending" /></label>
      </div>
      <p v-if="setupError" role="status">{{ setupError }}</p>
      <button class="primary-action" type="submit" :disabled="!!setupError || !formReady || pending">{{ pending ? '正在处理…' : '启动策略' }}</button>
    </form>
    <p v-if="!canOperate && loadError" role="alert">{{ loadError }}</p>
    <p v-if="actionError" class="negative" role="alert">{{ actionError }}</p>
    <p v-else-if="message" role="status">{{ message }}</p>
    <section class="execution-instances" aria-label="实盘策略实例">
      <h3>运行记录</h3>
      <p v-if="!records.length">{{ loading && !snapshot ? '正在读取策略实例…' : '暂无实盘策略实例。' }}</p>
      <article v-for="session in records" :key="session.sessionId" class="execution-session">
        <div class="execution-session-head">
          <div><strong>{{ session.strategyName }}</strong><span>{{ session.instId }} · {{ session.bar }} · {{ liveStatusLabels[session.status] || session.status }}</span></div>
          <button v-if="canOperate && (activeLiveSession(session) || Number(session.reconciliation?.sessionManagedNetContracts))" type="button" class="outline-action" :disabled="pending || ['STOPPING', 'FLATTENING'].includes(session.status)" @click="stop(session)">{{ session.status === 'FLATTENING' ? '正在平仓…' : activeLiveSession(session) ? '停止并平仓' : '平掉策略留仓' }}</button>
          <button v-else-if="canOperate && session.reconciliation?.canConfirmFlat" type="button" class="outline-action" :disabled="pending" @click="confirmFlat(session)">确认空仓</button>
        </div>
        <p v-if="session.message">{{ session.message }}</p>
        <p v-if="session.reconciliation?.status === 'EXTERNAL_CHANGE'">{{ session.reconciliation.message }}</p>
        <details v-if="session.orders?.length"><summary>委托 {{ session.orders.length }} 笔</summary>
          <ul><li v-for="order in session.orders" :key="order.orderId">{{ order.direction === 'LONG' ? '买入' : '卖出' }} {{ order.volume }} 张 · {{ order.price }} · {{ liveOrderStatusLabels[order.status] || order.status }}</li></ul>
        </details>
      </article>
    </section>
  </section>
</template>

<style scoped>
.real-execution { min-width: 0; padding: 20px; }
.execution-head, .execution-session-head { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px 12px; }
h2, h3, p { margin: 0; }
h2 { font: 650 17px/1.4 var(--display); }
h3 { font: 650 14px/1.4 var(--display); }
p { margin-top: 6px; color: var(--muted); font-size: 12px; line-height: 1.55; }
.execution-form { display: grid; justify-items: start; gap: 12px; margin-top: 14px; padding: 14px; border-inline-start: 3px solid var(--line-strong); background: var(--paper); }
.execution-preset, .execution-session-head > div { display: grid; gap: 4px; }
.execution-preset span, .execution-session-head span { color: var(--muted); font: 12px/1.5 var(--mono); }
.execution-inputs { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; width: min(100%, 540px); }
.execution-inputs label { display: grid; gap: 6px; color: var(--muted); font-size: 12px; }
.execution-inputs input { width: 100%; min-height: 40px; padding: 8px 10px; border: 1px solid var(--line-strong); border-radius: 4px; background: var(--surface); color: var(--ink); font: 14px var(--mono); }
.execution-instances { border-top: 1px solid var(--line); padding-top: 12px; margin-top: 15px; }
.execution-session { border-bottom: 1px solid var(--line); padding: 10px 0; font-size: 13px; }
.execution-session details { margin-top: 7px; color: var(--muted); }
.execution-session summary { cursor: pointer; }
@media (max-width: 460px) { .real-execution { padding: 14px; } .execution-inputs { grid-template-columns: 1fr; } }
</style>
