<script setup>
import { computed, onBeforeUnmount, onMounted, ref, useId } from 'vue'
import api from '../utils/api'
import { getCurrentUser } from '../utils/authSession'

const { compact } = defineProps({ compact: Boolean })
const titleId = useId()
const settings = ref(null)
const saving = ref(false)
const settingsMessage = ref('')
function editSettings() {
  const current = report.value.automation
  settings.value = { enabled: current.enabled, margin: current.margin, leverage: current.leverage, reward: current.reward }
  settingsMessage.value = ''
}
async function saveSettings() {
  if (saving.value) return
  saving.value = true
  try {
    const { data } = await api.post('/quant/live/btc-event-automation', { ...settings.value })
    if (report.value) report.value = { ...report.value, automation: data }
    settings.value = null
    settingsMessage.value = '已保存。新事件按当前参数运行。'
  } catch (e) {
    settingsMessage.value = e?.response?.data?.detail || '设置未确认，请刷新后核对。'
  } finally { saving.value = false }
}
const scanBars = ref(100)
const report = ref(null)
const loading = ref(false)
const error = ref('')
const quarterHour = 15 * 60_000
const retryDelay = 30_000
const closeDelay = 25_000
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const price = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 2 })
const directions = { breakout_up: '向上突破', breakdown: '向下跌破' }
const statuses = { pending: '等待回踩确认', confirmed: '已确认', expired: '超时', invalidated: '已失效' }
const events = computed(() => [...(report.value?.events ?? [])]
  .sort((a, b) => Date.parse(b.breakout_close_bjt) - Date.parse(a.breakout_close_bjt)))
const latest = computed(() => events.value[0])
const newlyClosed = computed(() => latest.value
  && Date.parse(latest.value.breakout_close_bjt) === Date.parse(report.value.latest4hClose))
const displayTime = value => date.format(new Date(value))
const directionClass = event => event.direction === 'long' ? 'positive' : 'negative'
const level = event => `${price.format(event.level_low)}–${price.format(event.level_high)}`
let activeBars = scanBars.value
let request, timer

function scheduleRefresh() {
  clearTimeout(timer)
  if (document.hidden) return
  const nextClose = Date.parse(report.value?.latest15mClose) + quarterHour + closeDelay
  const delay = error.value ? retryDelay : Math.min(quarterHour, Math.max(retryDelay, nextClose - Date.now()))
  timer = setTimeout(load, delay)
}

async function load() {
  if (request || document.hidden) return
  clearTimeout(timer)
  const controller = new AbortController()
  request = controller
  loading.value = true
  try {
    const { data } = await api.get('/quant/breakout-events/btc-4h', {
      params: { bars: activeBars }, signal: controller.signal, timeout: 150000,
    })
    if (data?.instId !== 'BTC-USDT-SWAP' || !Array.isArray(data.events)
        || !Number.isFinite(Date.parse(data.latest4hClose)) || !Number.isFinite(Date.parse(data.latest15mClose))) throw new Error()
    if (!controller.signal.aborted) {
      report.value = data
      error.value = ''
    }
  } catch {
    if (!controller.signal.aborted) error.value = report.value
      ? '更新失败，仍显示上次行情的事件。' : '暂时无法读取 BTC 突破事件。'
  } finally {
    if (request === controller) {
      request = undefined
      loading.value = false
      scheduleRefresh()
    }
  }
}

function scanHistory() {
  activeBars = scanBars.value
  void load()
}

function visibilityChanged() {
  if (document.hidden) clearTimeout(timer)
  else void load()
}

onMounted(() => {
  document.addEventListener('visibilitychange', visibilityChanged)
  void load()
})
onBeforeUnmount(() => {
  clearTimeout(timer)
  request?.abort()
  request = undefined
  document.removeEventListener('visibilitychange', visibilityChanged)
})
</script>

<template>
  <section class="panel btc-events" :aria-labelledby="titleId">
    <div class="btc-events-heading">
      <h2 :id="titleId">BTC 4 小时突破事件</h2>
      <RouterLink v-if="compact" class="outline-action" :to="{ name: 'quant-research', query: { tab: 'candidates' }, hash: '#btc-breakout-events' }">查看事件记录</RouterLink>
    </div>

    <p v-if="report?.automation?.enabled">模拟盘自动监听 · 15 分钟回踩 · 每次 {{ report.automation.margin }} USDT 保证金 × {{ report.automation.leverage }} 倍 · 止盈 {{ report.automation.reward }}R</p>
    <p v-if="report?.automation?.enabled">{{ report.automation.message }}<span v-if="report.automation.lastScan"> · 行情截至 {{ displayTime(report.automation.lastScan) }}</span></p>
    <p v-if="report?.automation?.managementClass === 'UNMANAGED_EVENT'" class="btc-events-boundary">独立事件路线 · 不受冻结版本绑定：{{ report.automation.gateScope }}</p>
    <template v-if="!compact && report?.automation && getCurrentUser()?.canTrade">
      <button v-if="!settings" type="button" class="outline-action" @click="editSettings">模拟事件策略设置</button>
      <form v-else class="btc-events-actions" @submit.prevent="saveSettings">
        <label><input v-model="settings.enabled" type="checkbox"> 自动等待新事件</label>
        <label>保证金 USDT <input v-model.number="settings.margin" type="number" min="0.0001" step="0.0001" required></label>
        <label>逐仓倍数 <input v-model.number="settings.leverage" type="number" min="1" step="0.01" required></label>
        <label>止盈 R <input v-model.number="settings.reward" type="number" min="0.001" step="0.001" required></label>
        <button class="outline-action" :disabled="saving">保存</button>
        <button class="outline-action" type="button" :disabled="saving" @click="settings = null">取消</button>
      </form>
      <p v-if="settingsMessage" role="status">{{ settingsMessage }}</p>
    </template>
    <div role="status">
      <p v-if="loading && !report && !error">正在读取已收盘行情…</p>
      <template v-if="report">
        <p v-if="!newlyClosed">{{ displayTime(report.latest4hClose) }} 收盘未触发新事件。</p>
        <dl v-if="latest" class="btc-events-latest" :class="{ 'btc-events-new': newlyClosed }">
          <div><dt>{{ newlyClosed ? '本根收盘触发' : '最近一次事件' }}</dt><dd :class="directionClass(latest)">{{ directions[latest.type] }} · {{ displayTime(latest.breakout_close_bjt) }}</dd></div>
          <div><dt>关键位区间 · USDT</dt><dd>{{ level(latest) }}</dd></div>
          <div><dt>事件收盘价 · USDT</dt><dd>{{ price.format(latest.breakout_close_price) }}</dd></div>
          <div><dt>15 分钟回踩</dt><dd>{{ statuses[latest.status] }}</dd></div>
        </dl>
        <p v-else>最近 {{ report.bars }} 根 4 小时 K 线内暂无突破事件。</p>
        <p class="btc-events-asof">15 分钟行情截至 {{ displayTime(report.latest15mClose) }}（北京时间）</p>
      </template>
    </div>
    <p v-if="error" class="negative" role="alert">{{ error }} <button class="outline-action" type="button" :disabled="loading" @click="load">重试</button></p>

    <details v-if="!compact && report" class="btc-events-history">
      <summary>历史事件（{{ events.length }} 次）</summary>
      <form class="btc-events-actions" @submit.prevent="scanHistory">
        <label>扫描 <input v-model.number="scanBars" type="number" min="100" max="1200" required :disabled="loading"> 根 4 小时 K 线</label>
        <button class="outline-action" :disabled="loading">{{ loading ? '正在读取…' : '更新范围' }}</button>
      </form>
      <div v-if="events.length" class="btc-events-table" role="region" aria-label="BTC 4 小时突破事件列表" tabindex="0">
        <table>
          <thead><tr><th scope="col">方向与时间</th><th scope="col">关键位区间</th><th scope="col">事件收盘价</th><th scope="col">15 分钟状态</th><th scope="col">确认收盘价</th></tr></thead>
          <tbody>
            <tr v-for="event in events" :key="event.event_id">
              <th scope="row" :class="directionClass(event)">{{ directions[event.type] }}<small>{{ displayTime(event.breakout_close_bjt) }}</small></th>
              <td>{{ level(event) }}</td>
              <td>{{ price.format(event.breakout_close_price) }}</td>
              <td>{{ statuses[event.status] }}<small v-if="event.resolved_bjt">{{ displayTime(event.resolved_bjt) }}</small></td>
              <td>{{ event.confirmation_close_price == null ? '—' : price.format(event.confirmation_close_price) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </details>
  </section>
</template>

<style scoped>
.btc-events { min-width: 0; padding: 16px 20px; border-inline-start: 3px solid var(--accent); scroll-margin-top: 84px; }
.btc-events-heading, .btc-events-actions { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
.btc-events-heading { justify-content: space-between; }
.btc-events h2 { margin: 0; font: 650 18px/1.4 var(--display); }
.btc-events p { margin: 8px 0 0; color: var(--muted); font-size: 13px; line-height: 1.65; }
.btc-events-boundary { color: var(--ink) !important; font-size: 12px !important; }
.btc-events-latest { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 150px), 1fr)); gap: 10px 16px; margin: 10px 0 0; padding: 12px; background: var(--paper); }
.btc-events-new { background: var(--accent-soft); }
.btc-events-latest dt { color: var(--muted); font-size: 12px; }
.btc-events-latest dd { margin: 4px 0 0; color: var(--ink); font-size: 14px; font-weight: 600; }
.btc-events-history { margin-top: 12px; padding-top: 10px; border-top: 1px solid var(--line); }
.btc-events-history summary { width: fit-content; cursor: pointer; font-size: 13px; }
.btc-events-actions { margin-top: 12px; font-size: 13px; }
.btc-events-actions input { width: 72px; min-height: 36px; padding: 6px; border: 1px solid var(--line); border-radius: 4px; background: var(--surface); color: var(--ink); }
.btc-events-table { margin-top: 8px; overflow-x: auto; }
.btc-events-table table { width: 100%; border-collapse: collapse; white-space: nowrap; font-size: 12px; }
.btc-events-table th, .btc-events-table td { padding: 10px 7px; text-align: right; border-bottom: 1px solid var(--line); }
.btc-events-table th:first-child { text-align: left; }
.btc-events-table thead, .btc-events-table small { color: var(--muted); }
.btc-events-table small { display: block; margin-top: 4px; }
</style>
