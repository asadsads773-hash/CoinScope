<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'

const props = defineProps({
  preview: Object,
  result: Object,
  real: Boolean,
  busy: Boolean,
  error: { type: String, default: '' },
})
const emit = defineEmits(['confirm', 'cancel'])

const acknowledged = ref(false)
const realConfirmed = ref(false)
const now = ref(Date.now())
let timer

const stamp = value => {
  const time = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(time)
    ? new Date(time).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const number = (value, digits = 8) => value === null || value === undefined || !Number.isFinite(Number(value))
  ? '未知'
  : Number(value).toLocaleString('en-US', { maximumFractionDigits: digits })
const directionLabel = value => ({ LONG: '多头', SHORT: '空头', FLAT: '无仓位', UNKNOWN: '待核对' }[value] || '待核对')
const expires = computed(() => props.preview ? (typeof props.preview.expiresAt === 'number'
  ? props.preview.expiresAt : Date.parse(props.preview.expiresAt)) : null)
const expired = computed(() => !props.preview || !Number.isFinite(expires.value) || now.value >= expires.value)
const remaining = computed(() => Math.max(0, Math.ceil((expires.value - now.value) / 1000)))
const executableItems = computed(() => (props.preview?.items || []).filter(item => item.excluded !== true))
const needsReconcile = computed(() => executableItems.value.some(item => item.closableVolume == null
  || item.direction === 'UNKNOWN' || item.reconciliationStatus !== 'MATCHED'))
const single = computed(() => props.preview?.scope === 'SINGLE' || props.preview?.items?.length === 1)
const canConfirm = computed(() => Boolean(props.preview) && executableItems.value.length > 0
  && props.preview.environment === (props.real ? 'REAL' : 'DEMO')
  && acknowledged.value && !expired.value && !props.busy
  && (!props.real || realConfirmed.value))
const resultLabel = value => {
  const status = String(value || '').toUpperCase()
  return { ACCEPTED: '已受理', REJECTED: '已拒绝', UNCONFIRMED: '待核对' }[status] || value || '未知'
}
const fillLabel = value => ({ PENDING: '等待成交', PARTIAL: '部分成交', FILLED: '已成交', UNKNOWN: '成交待核对' }[value] || '成交待核对')
const filledBySession = computed(() => new Map((props.result?.filled || []).map(item => [item.sessionId, item])))

watch([() => props.preview?.previewId, () => props.preview?.stateDigest], () => {
  acknowledged.value = false
  realConfirmed.value = false
  now.value = Date.now()
})
onMounted(() => { timer = window.setInterval(() => { now.value = Date.now() }, 1000) })
onBeforeUnmount(() => { window.clearInterval(timer) })
</script>

<template>
  <section class="close-preview panel" aria-label="一键平仓预览">
    <template v-if="result">
      <header><div><h2>平仓执行结果</h2><p>{{ real ? 'OKX 实盘 · 真钱' : 'OKX 模拟盘' }} · 受理不等于已成交，以交易所回执和复查为准。</p></div><button type="button" class="outline-action" @click="emit('cancel')">关闭</button></header>
      <p class="summary">已受理 {{ result.accepted.length }} 项 · 已成交 {{ result.filled.length }} 项 · 已拒绝 {{ result.rejected.length }} 项 · 待核对 {{ result.unconfirmed.length }} 项</p>
      <div class="table-wrap"><table><thead><tr><th>实例</th><th>方向</th><th>受理状态</th><th>成交进度</th><th>委托编号</th><th>原因</th></tr></thead>
        <tbody><tr v-for="item in result.items" :key="item.sessionId">
          <td><code>{{ item.sessionId }}</code></td><td>{{ directionLabel(item.direction) }}</td>
          <td><b :class="String(item.status).toLowerCase()">{{ resultLabel(item.status) }}</b></td>
          <td>{{ fillLabel(item.fillStatus) }}<small>{{ number(item.filledVolume) }} / {{ number(item.closableVolume) }} 张</small><small v-if="item.pendingReconcile">无法完全对账，待核对</small></td>
          <td><code>{{ item.orderId || '未返回' }}</code><small v-if="filledBySession.get(item.sessionId)?.filledVolume > 0">已核实成交 {{ number(filledBySession.get(item.sessionId).filledVolume) }} 张</small></td>
          <td>{{ item.reason || '—' }}</td>
        </tr></tbody>
      </table></div>
      <p v-if="result.unconfirmed.length" class="negative" role="alert">失败或待核对项已保留，请刷新策略、挂单和交易所持仓后单独复查。</p>
    </template>
    <template v-else-if="preview">
      <header>
        <div><h2>{{ single ? '单项平仓预览' : '一键平仓范围预览' }}</h2><p>{{ preview.environment === 'REAL' ? 'OKX 实盘 · 真钱' : 'OKX 模拟盘' }} · 账号 {{ preview.accountId }} · 预览 {{ stamp(preview.createdAt) }}</p></div>
        <button type="button" class="outline-action" :disabled="busy" @click="emit('cancel')">取消</button>
      </header>
      <p :class="['expiry', { negative: expired }]">有效至 {{ stamp(preview.expiresAt) }} · {{ expired ? '预览已过期，必须重新生成' : `剩余约 ${remaining} 秒` }} · 摘要 {{ preview.stateDigest.slice(0, 20) }}…</p>
      <p v-if="!executableItems.length" class="negative" role="alert">本次预览没有可执行策略，不能提交易所平仓。</p>
      <p v-if="needsReconcile" class="negative" role="alert">部分实例的仓位或委托尚未完全对账；确认后服务端仍会复核，无法对账的项会标记为待核对。</p>
      <div class="table-wrap"><table><thead><tr><th>策略实例</th><th>合约 / 周期</th><th>状态</th><th>方向</th><th>策略仓位</th><th>本次可平量</th><th>关联委托</th><th>仅减仓单</th><th>排除 / 原因</th></tr></thead>
        <tbody><tr v-for="item in preview.items" :key="item.sessionId">
          <td><b>{{ item.strategyName }}</b><small><code>{{ item.sessionId }}</code></small></td>
          <td>{{ item.instId }}<small>{{ item.bar }}</small></td><td>{{ item.status }}</td><td>{{ directionLabel(item.direction) }}</td>
          <td>{{ number(item.managedPosition) }} 张</td><td>{{ number(item.closableVolume) }} 张</td>
          <td>{{ item.orders.length }} 笔<small>{{ item.orders.map(order => `${order.clientOrderId || order.orderId}:${order.status}`).join('；') || '无' }}</small></td>
          <td>仅减仓 · {{ item.reduceOnlyOrders.length }} 笔</td><td>{{ item.excluded ? '排除' : '—' }}<small>{{ item.reason || '' }}</small></td>
        </tr></tbody>
      </table></div>
      <div v-if="preview.manualOrdersExcluded.length || preview.manualPositionsExcluded.length" class="exclusions">
        <p v-if="preview.manualOrdersExcluded.length">排除人工/无归属挂单 {{ preview.manualOrdersExcluded.length }} 笔，不撤销。</p>
        <details v-if="preview.manualOrdersExcluded.length"><summary>查看排除挂单</summary><small>{{ preview.manualOrdersExcluded.map(order => `${order.instId || '未知合约'} · ${order.clientOrderId || order.orderId || '无编号'} · ${order.status || '未知状态'}`).join('；') }}</small></details>
        <p v-if="preview.manualPositionsExcluded.length">排除人工/无归属持仓 {{ preview.manualPositionsExcluded.length }} 项，不接管。</p>
        <details v-if="preview.manualPositionsExcluded.length"><summary>查看排除持仓</summary><small>{{ preview.manualPositionsExcluded.map(position => `${position.instId || '未知合约'} · ${number(position.volume)} 张 · ${position.reason || '未纳入自动平仓'}`).join('；') }}</small></details>
      </div>
      <p>确认后服务端会复核快照摘要；若仓位或挂单变化，预览失效。执行仅撤销上述策略挂单，并按其自身仓位使用只减仓委托，不反向开仓。</p>
      <label class="check"><input v-model="acknowledged" type="checkbox" :disabled="expired || busy"> 我已核对环境、账号、实例、方向、可平数量和排他项。</label>
      <label v-if="real" class="check danger"><input v-model="realConfirmed" type="checkbox" :disabled="expired || busy"> 我理解这是实盘账户，将提交真实平仓委托并可能产生滑点和手续费。</label>
      <p v-if="error" class="negative" role="alert">{{ error }}</p>
      <button type="button" class="confirm-close" :disabled="!canConfirm" @click="emit('confirm')">{{ busy ? '正在执行并核对…' : real ? '确认真实平仓' : '确认模拟平仓' }}</button>
    </template>
  </section>
</template>

<style scoped>
.close-preview{display:grid;gap:11px;padding:18px;min-width:0;overflow:hidden}
header{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}h2{margin:0;font-size:17px}header p{margin:4px 0 0;color:var(--muted);font-size:12px}
p,small,li,.check{font-size:11px;line-height:1.7;color:var(--muted)}.summary{color:var(--ink);font-weight:600}.expiry{padding:8px 10px;border-radius:5px;background:var(--paper)}
.negative,.check.danger{color:var(--red)}.table-wrap{max-width:100%;overflow-x:auto}table{width:100%;min-width:940px;border-collapse:collapse;font-size:11px}th,td{padding:8px;border-bottom:1px solid var(--line);text-align:left;vertical-align:top}th{background:var(--paper);color:var(--muted);font-weight:500}td small{display:block;margin-top:3px;overflow-wrap:anywhere}code{overflow-wrap:anywhere}
.exclusions{padding:8px 10px;border:1px solid var(--line);border-radius:5px;background:var(--paper)}.exclusions p{margin:0}.check{display:flex;gap:8px;align-items:flex-start;color:var(--ink)}
.confirm-close{justify-self:start;padding:10px 16px;border:1px solid var(--red);border-radius:5px;background:var(--red);color:white;font-weight:600}.confirm-close:disabled{opacity:.5;cursor:not-allowed}
b.accepted{color:var(--green)}b.rejected,b.unconfirmed{color:var(--red)}
@media(max-width:600px){.close-preview{padding:14px}}
</style>
