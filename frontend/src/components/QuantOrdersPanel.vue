<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { instrumentVariants } from '../utils/instruments'
import { paperAccountHeaders } from '../utils/paperAccount'
import { isOrdersEnvelope, isProcessingOrderStatus, safetyOrderStatusLabels } from '../utils/phaseThree'

const props = defineProps({
  real: Boolean,
  canOperate: Boolean,
  refreshToken: { type: Number, default: 0 },
})

const base = computed(() => props.real ? '/quant/real' : '/quant/live')
const pageSize = 100
const payload = ref(null)
const loading = ref(false)
const error = ref('')
const filterError = ref('')
const instFilter = ref('')
const statusFilter = ref('all')
let controller
let timer
let disposed = false
let requestSeq = 0

const stamp = value => {
  const time = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(time)
    ? new Date(time).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const number = (value, digits = 8) => value === null || value === undefined || !Number.isFinite(Number(value))
  ? '未知'
  : Number(value).toLocaleString('en-US', { maximumFractionDigits: digits })
const direction = value => value === 'LONG' ? '买入 / 多' : value === 'SHORT' ? '卖出 / 空' : value || '未知'
const statusClass = status => String(status || 'UNKNOWN').toLowerCase()
const normalizedInst = computed(() => {
  const raw = instFilter.value.trim()
  if (!raw) return ''
  const swap = instrumentVariants(raw).swap
  return swap && /^[A-Z0-9]{1,20}-USDT-SWAP$/.test(swap) ? swap : ''
})
const visible = computed(() => payload.value?.items || [])
const counts = computed(() => {
  const values = payload.value?.items || []
  return {
    processing: values.filter(order => isProcessingOrderStatus(order.status)).length,
    reconciliation: values.filter(order => order.status === 'NEEDS_RECONCILIATION').length,
    filled: values.filter(order => order.status === 'ALLTRADED').length,
    rejected: values.filter(order => order.status === 'REJECTED').length,
    timeout: values.filter(order => order.status === 'TIMEOUT').length,
    simulated: values.filter(order => order.status === 'SIMULATED').length,
  }
})
const filteredTruncated = computed(() => {
  const value = payload.value
  if (!value) return false
  if (value.filteredTruncated === true) return true
  return Number.isFinite(Number(value.matchedCount)) && Number(value.matchedCount) > (value.items?.length || 0)
})
const snapshotRangeNote = computed(() => {
  const value = payload.value
  if (!value) return ''
  const limits = []
  if (value.pendingLimitReached) limits.push('当前挂单达到 100 条读取上限')
  if (value.historyLimitReached) limits.push('历史委托达到 100 条读取上限')
  if (!limits.length && value.possiblyTruncated && !filteredTruncated.value) limits.push('交易所订单快照可能不完整')
  return limits.length ? `交易所读取提示：${limits.join('、')}；未显示部分不能视为不存在。` : ''
})

async function load() {
  if (!props.canOperate || disposed) return
  if (instFilter.value.trim() && !normalizedInst.value) {
    requestSeq++
    controller?.abort()
    payload.value = null
    loading.value = false
    filterError.value = '合约标识无效，请输入完整永续合约，例如 BTC-USDT-SWAP。'
    window.clearTimeout(timer)
    return
  }
  filterError.value = ''
  const seq = ++requestSeq
  controller?.abort()
  controller = new AbortController()
  const { signal } = controller
  const params = { limit: pageSize }
  if (normalizedInst.value) params.instId = normalizedInst.value
  if (statusFilter.value && statusFilter.value !== 'all') params.status = statusFilter.value
  loading.value = true
  error.value = ''
  payload.value = null
  try {
    const { data } = await api.get(`${base.value}/orders`, {
      headers: paperAccountHeaders(), signal, timeout: 30000, params,
    })
    if (seq !== requestSeq || signal.aborted || disposed) return
    if (!isOrdersEnvelope(data, props.real)) throw new Error('订单响应不完整')
    payload.value = data
  } catch (problem) {
    if (seq === requestSeq && !signal.aborted && !disposed) {
      payload.value = null
      error.value = problem.response?.data?.detail || problem.response?.data?.message || '订单记录暂不可用，旧数据已清除。'
    }
  } finally {
    if (seq === requestSeq && !signal.aborted && !disposed) {
      loading.value = false
      window.clearTimeout(timer)
      if (props.canOperate) timer = window.setTimeout(() => { void load() }, 15000)
    }
  }
}

watch([instFilter, statusFilter], () => {
  if (!props.canOperate || disposed) return
  if (instFilter.value.trim() && !normalizedInst.value) {
    requestSeq++
    controller?.abort()
    payload.value = null
    loading.value = false
    filterError.value = '合约标识无效，请输入完整永续合约，例如 BTC-USDT-SWAP。'
    window.clearTimeout(timer)
    return
  }
  void load()
}, { flush: 'sync' })

watch(() => props.canOperate, allowed => {
  if (!allowed) {
    controller?.abort()
    requestSeq++
    payload.value = null
    error.value = ''
    filterError.value = ''
    loading.value = false
    window.clearTimeout(timer)
  } else void load()
})
watch(() => props.real, () => { void load() })
watch(() => props.refreshToken, () => { void load() })
onMounted(() => { void load() })
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  window.clearTimeout(timer)
})
</script>

<template>
  <section class="panel orders-panel" aria-label="统一订单管理">
    <header>
      <div>
        <h2>统一订单与对账</h2>
        <p>{{ real ? 'OKX 实盘 · 真钱' : 'OKX 模拟盘' }} · 策略订单与人工订单分开标识</p>
      </div>
      <button type="button" class="outline-action" :disabled="loading" @click="load">{{ loading ? '读取中…' : '刷新订单' }}</button>
    </header>
    <p v-if="error" class="negative" role="alert">{{ error }}</p>
    <p v-if="filterError" class="negative" role="alert">{{ filterError }}</p>
    <div v-if="payload && !filterError" class="order-summary">
      <span>更新 {{ stamp(payload.at) }}</span>
      <span>处理中（含提交中） {{ counts.processing }}</span>
      <span :class="{ danger: counts.reconciliation }">待对账 {{ counts.reconciliation }}</span>
      <span>已成交 {{ counts.filled }}</span>
      <span :class="{ danger: counts.rejected }">拒单 {{ counts.rejected }}</span>
      <span :class="{ danger: counts.timeout }">回执超时 {{ counts.timeout }}</span>
      <span>仅模拟请求 {{ counts.simulated }}</span>
      <span v-if="filteredTruncated" class="danger">当前筛选结果可能被截断，请缩小筛选并核对完整订单列表。</span>
      <span v-else-if="payload.possiblyTruncated" class="danger">交易所订单快照可能不完整，请查看可查范围说明。</span>
    </div>
    <div class="filters">
      <input v-model="instFilter" type="search" maxlength="40" aria-label="按合约筛选订单" placeholder="完整合约，例如 BTC-USDT-SWAP">
      <select v-model="statusFilter" aria-label="按订单状态筛选">
        <option value="all">全部状态</option>
        <option v-for="(label, key) in safetyOrderStatusLabels" :key="key" :value="key">{{ label }}</option>
      </select>
    </div>
    <p class="range-note">查询范围：交易所当前挂单 + 最近 100 条历史委托（单次读取上限 100 条），并合并本账户本地策略订单与事件台账；超出该窗口或未显示的人工记录需在 OKX 端核对，不能视为不存在。统计仅基于当前返回的条目。</p>
    <p v-if="snapshotRangeNote" class="negative" role="status">{{ snapshotRangeNote }}</p>
    <p v-if="error || filterError" class="unknown">订单记录暂不可用，不能假定没有订单。</p>
    <p v-else-if="payload && !visible.length">当前筛选没有订单记录。</p>
    <div v-else-if="visible.length" class="table-wrap">
      <table>
        <thead><tr><th>环境 / 归属</th><th>合约与方向</th><th>请求与交易所编号</th><th>状态</th><th>价格 / 均价</th><th>数量 / 已成交</th><th>更新时间</th></tr></thead>
        <tbody>
          <tr v-for="order in visible" :key="`${order.ownership}:${order.clientOrderId}:${order.exchangeOrderId || 'none'}`">
            <td><b>{{ real ? '实盘' : '模拟盘' }}</b><small>{{ order.ownership === 'STRATEGY' ? '策略订单' : '人工 / 无归属' }}<template v-if="order.sessionId"> · {{ order.sessionId.slice(0, 8) }}…</template></small></td>
            <td>{{ order.instId }}<small>{{ direction(order.direction) }}<template v-if="order.reduceOnly"> · 只减仓</template></small></td>
            <td><code>{{ order.clientOrderId || '未知请求号' }}</code><small>交易所 {{ order.exchangeOrderId || '未返回' }}</small></td>
            <td><span :class="['status', statusClass(order.status)]">{{ safetyOrderStatusLabels[order.status] || '未知' }}</span>
              <small v-if="order.rejectReason">原因 {{ order.rejectReason }}</small>
              <small v-if="order.timeoutAt">超时 {{ stamp(order.timeoutAt) }}</small>
              <small v-if="order.reconcileState && order.reconcileState !== 'MATCHED'">对账 {{ order.reconcileState }}</small>
            </td>
            <td>{{ number(order.price) }}<small>均价 {{ number(order.averageFillPrice) }}</small></td>
            <td>{{ number(order.volume) }}<small>成交 {{ number(order.traded) }}</small></td>
            <td>{{ stamp(order.updatedAt) }}<details v-if="order.events?.length"><summary>事件 {{ order.events.length }}</summary>
              <ol><li v-for="event in order.events" :key="`${event.at}:${event.status}:${event.source}`">{{ stamp(event.at) }} · {{ safetyOrderStatusLabels[event.status] || event.status }} · {{ event.message || event.source }}</li></ol>
            </details></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p v-else-if="!loading" class="unknown">订单记录状态未知，不能假定没有订单。</p>
  </section>
</template>

<style scoped>
.orders-panel{display:grid;gap:11px;padding:18px;min-width:0;overflow:hidden}
header{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
h2{margin:0;font-size:16px}header p{margin:4px 0 0;color:var(--muted);font-size:12px}
.order-summary,.filters{display:flex;gap:8px 14px;align-items:center;flex-wrap:wrap;font-size:12px;color:var(--muted)}
.danger,.negative{color:var(--red)}.filters input{flex:1;min-width:210px;padding:8px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink)}
.filters select{padding:8px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink)}
.range-note{margin:0;font-size:11px;line-height:1.7;color:var(--muted)}
.table-wrap{max-width:100%;overflow-x:auto}table{width:100%;min-width:920px;border-collapse:collapse;font-size:11px;font-variant-numeric:tabular-nums}
th,td{padding:10px 8px;border-bottom:1px solid var(--line);text-align:left;vertical-align:top}th{color:var(--muted);font-weight:500;background:var(--paper)}
td small{display:block;margin-top:3px;color:var(--muted);font-size:10px;line-height:1.55}code{overflow-wrap:anywhere}.status{display:inline-block;padding:2px 6px;border-radius:4px;border:1px solid var(--line)}
.status.rejected,.status.timeout,.status.unknown{color:var(--red);border-color:var(--red)}.status.parttraded,.status.notraded,.status.submitting{color:#966114;border-color:#c9aa65}.status.alltraded,.status.simulated{color:var(--green);border-color:var(--green)}
details{margin-top:4px}summary{cursor:pointer;color:var(--muted)}ol{margin:5px 0 0;padding-left:16px;min-width:220px;line-height:1.7}.unknown{padding:10px;border:1px dashed var(--line);border-radius:5px;color:var(--muted);font-size:12px}
@media(max-width:600px){.orders-panel{padding:14px}.filters{display:grid}.filters input{min-width:0;width:100%}}
</style>
