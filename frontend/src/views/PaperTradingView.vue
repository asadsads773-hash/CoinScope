<script setup>
// Adapted from vn.py TradingWidget and trade monitors, MIT.
// Upstream source and license: integrations/vnpy/upstream/.
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import AppIcon from '../components/AppIcon.vue'
import MarketChart from '../components/MarketChart.vue'
import { useMarketStore } from '../stores/market'
import { usePaperTradingStore } from '../stores/paperTrading'
import { useTickerPolling } from '../composables/useTickerPolling'
import { usePaperTradingPolling } from '../composables/usePaperTradingPolling'
import { createBrowserUuid } from '../utils/browserUuid'

const instruments = ['BTC-USDT', 'ETH-USDT', 'XAUT-USDT']
const instrumentNames = { 'BTC-USDT': '比特币', 'ETH-USDT': '以太坊', 'XAUT-USDT': '黄金代币' }
const statusLabels = { NOTTRADED: '未成交', PARTTRADED: '部分成交', ALLTRADED: '已成交', CANCELLED: '已撤单', REJECTED: '已拒绝', SUBMITTING: '提交中' }
const market = useMarketStore()
const paper = usePaperTradingStore()
const selected = ref('BTC-USDT')
const direction = ref('LONG')
const orderType = ref('MARKET')
const volume = ref('')
const limitPrice = ref('')
const clientOrderId = ref('')
const uncertainSubmission = ref(false)
const activeTab = ref('orders')
const orderFilter = ref('pending')
const feedback = ref('')
const actionError = ref('')
const submitting = ref(false)
const cancelingId = ref('')
const refreshing = ref(false)
const currentTime = ref(Date.now())
const tabButtons = ref([])
let clockTimer
let disposed = false

useTickerPolling(() => instruments)
usePaperTradingPolling()

const account = computed(() => paper.state.account)
const ticker = computed(() => market.tickers[selected.value])
const baseCurrency = computed(() => selected.value.split('-')[0])
const selectedPosition = computed(() => paper.state.positions.find(position => position.instId === selected.value))
const lastPrice = computed(() => finite(ticker.value?.last))
const change = computed(() => finite(ticker.value?.changePercent24h))
const quoteAvailable = computed(() => {
  const quoteTime = Date.parse(ticker.value?.datetime)
  const age = currentTime.value - quoteTime
  return lastPrice.value > 0 && Number.isFinite(quoteTime) && age >= -5000 && age <= 30_000
})
const availableSymbols = computed(() => paper.state.symbols.map(symbol => typeof symbol === 'string' ? symbol : symbol.instId))
const accountReady = computed(() => Boolean(account.value) && !paper.error && availableSymbols.value.includes(selected.value))
const busy = computed(() => submitting.value || paper.actionCount > 0)
const feeRate = computed(() => finite(paper.state.feeRate) ?? 0.001)
const numericVolume = computed(() => validDecimal(volume.value, 8) && Number(volume.value) <= 1_000_000 ? Number(volume.value) : null)
const executionPrice = computed(() => orderType.value === 'MARKET' ? lastPrice.value : validDecimal(limitPrice.value, 8) && Number(limitPrice.value) <= 1_000_000_000 ? Number(limitPrice.value) : null)
const notional = computed(() => numericVolume.value && executionPrice.value > 0 ? numericVolume.value * executionPrice.value : null)
const estimatedFee = computed(() => notional.value === null ? null : notional.value * feeRate.value)
const estimatedTotal = computed(() => notional.value === null ? null : notional.value + (direction.value === 'LONG' ? 1 : -1) * estimatedFee.value)
const totalPnl = computed(() => account.value ? (finite(account.value.realizedPnl) ?? 0) + (finite(account.value.unrealizedPnl) ?? 0) : null)
const pendingOrders = computed(() => paper.state.orders.filter(order => order.status === 'NOTTRADED' || order.status === 'PARTTRADED'))
const displayedOrders = computed(() => [...(orderFilter.value === 'pending' ? pendingOrders.value : paper.state.orders)].sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt)))
const displayedTrades = computed(() => [...paper.state.trades].sort((a, b) => Date.parse(b.datetime) - Date.parse(a.datetime)))
const displayedPositions = computed(() => paper.state.positions.filter(position => Number(position.volume) > 0))
const tabs = computed(() => [
  { value: 'orders', label: '委托', count: pendingOrders.value.length },
  { value: 'trades', label: '成交', count: paper.state.trades.length },
  { value: 'positions', label: '持仓', count: displayedPositions.value.length },
])
const formHint = computed(() => {
  if (uncertainSubmission.value && clientOrderId.value) return '上一笔委托结果待确认。同一委托重试不会重复成交。'
  if (!account.value) return paper.loading ? '正在准备模拟账户…' : '读取账户后即可下单。'
  if (paper.error) return '账户数据暂未更新，请先重试读取账户。'
  if (!accountReady.value) return '该品种暂不支持模拟交易。'
  if (!quoteAvailable.value) return '等待最新报价，行情就绪后即可下单。'
  if (volume.value && !numericVolume.value) return '数量需为正数，最多 1,000,000，保留 8 位小数。'
  if (orderType.value === 'LIMIT' && limitPrice.value && !(executionPrice.value > 0)) return '限价需为正数，最多 1,000,000,000，保留 8 位小数。'
  if (notional.value !== null && direction.value === 'LONG' && estimatedTotal.value > Number(account.value.available)) return '可用 USDT 不足，请减少买入数量。'
  if (numericVolume.value && direction.value === 'SHORT' && numericVolume.value > Number(selectedPosition.value?.available || 0)) return `可卖 ${baseCurrency.value} 不足，请减少卖出数量。`
  return ''
})
const canSubmit = computed(() => !busy.value && accountReady.value && quoteAvailable.value && numericVolume.value > 0 && executionPrice.value > 0 && !formHint.value)
const canRetrySubmission = computed(() => uncertainSubmission.value && Boolean(account.value) && Boolean(clientOrderId.value) && !busy.value)
const formSignature = computed(() => [selected.value, direction.value, orderType.value, volume.value, orderType.value === 'LIMIT' ? limitPrice.value : ''].join('|'))

watch(formSignature, () => {
  clientOrderId.value = ''
  uncertainSubmission.value = false
  feedback.value = ''
  actionError.value = ''
}, { flush: 'sync' })
watch(selected, () => {
  volume.value = ''
  limitPrice.value = ''
}, { flush: 'sync' })
onMounted(() => { clockTimer = window.setInterval(() => { currentTime.value = Date.now() }, 1000) })
onBeforeUnmount(() => {
  disposed = true
  window.clearInterval(clockTimer)
})

function finite(value) {
  if (value === null || value === undefined || value === '') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

function validDecimal(value, precision) {
  return new RegExp(`^\\d+(?:\\.\\d{1,${precision}})?$`).test(String(value)) && Number.isFinite(Number(value)) && Number(value) > 0
}

function format(value, decimals = 2) {
  const number = finite(value)
  return number === null ? '—' : number.toLocaleString('en-US', { minimumFractionDigits: decimals, maximumFractionDigits: decimals })
}

function quantity(value) {
  const number = finite(value)
  return number === null ? '—' : number.toLocaleString('en-US', { maximumFractionDigits: 8 })
}

function price(value) {
  const number = finite(value)
  return number === null ? '—' : number.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 8 })
}

function signed(value) {
  const number = finite(value)
  return number === null ? '—' : `${number > 0 ? '+' : ''}${format(number)}`
}

function tone(value) {
  const number = finite(value)
  return number > 0 ? 'positive' : number < 0 ? 'negative' : 'neutral'
}

function dateTime(value) {
  const timestamp = Date.parse(value)
  return Number.isFinite(timestamp) ? new Intl.DateTimeFormat('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(timestamp) : '—'
}

function readableError(error, fallback) {
  const message = error?.response?.data?.detail || error?.message || String(error || '')
  return /[\u4e00-\u9fff]/.test(message) ? message : fallback
}

function useLatestPrice() {
  if (lastPrice.value > 0 && !busy.value) limitPrice.value = lastPrice.value.toFixed(8).replace(/\.?0+$/, '')
}

function fillFraction(fraction) {
  if (!accountReady.value || !quoteAvailable.value || busy.value || !(executionPrice.value > 0)) return
  const maximum = direction.value === 'LONG'
    ? Number(account.value.available) / (executionPrice.value * (1 + feeRate.value))
    : Number(selectedPosition.value?.available || 0)
  const amount = Math.floor(Math.min(maximum * fraction, 1_000_000) * 1e8) / 1e8
  volume.value = amount > 0 ? amount.toFixed(8).replace(/\.?0+$/, '') : ''
}

async function submitOrder() {
  if (!canSubmit.value && !canRetrySubmission.value) return
  submitting.value = true
  feedback.value = ''
  actionError.value = ''
  const submittedDirection = direction.value
  const submittedBase = baseCurrency.value
  try {
    clientOrderId.value ||= createBrowserUuid()
    const payload = { clientOrderId: clientOrderId.value, instId: selected.value, direction: direction.value, type: orderType.value, volume: volume.value }
    if (orderType.value === 'LIMIT') payload.price = limitPrice.value
    const order = await paper.placeOrder(payload)
    if (disposed) return
    clientOrderId.value = ''
    uncertainSubmission.value = false
    volume.value = ''
    activeTab.value = 'orders'
    if (order?.status === 'ALLTRADED') {
      orderFilter.value = 'all'
      feedback.value = `${submittedDirection === 'LONG' ? '买入' : '卖出'}已成交 · ${quantity(order.traded ?? order.volume)} ${submittedBase}`
    } else {
      orderFilter.value = 'pending'
      feedback.value = `委托已接受 · ${statusLabels[order?.status] || '等待成交'}`
    }
  } catch (error) {
    if (!disposed) {
      uncertainSubmission.value = Boolean(error?.uncertain)
      actionError.value = readableError(error, uncertainSubmission.value ? '委托暂未确认，请重试。同一委托重试不会重复下单。' : '委托未完成，请检查输入后重试。')
    }
  } finally {
    if (!disposed) submitting.value = false
  }
}

async function cancelOrder(order) {
  if (busy.value || cancelingId.value) return
  cancelingId.value = order.orderId
  actionError.value = ''
  feedback.value = ''
  try {
    const result = await paper.cancelOrder(order.orderId)
    if (!disposed) feedback.value = result?.status === 'ALLTRADED' ? '该委托已成交，无法撤单。' : '委托已撤单，冻结资金或数量已释放。'
  } catch (error) {
    if (!disposed) actionError.value = readableError(error, '撤单未完成，请重试。')
  } finally {
    if (!disposed) cancelingId.value = ''
  }
}

async function refreshAccount() {
  if (refreshing.value || busy.value) return
  refreshing.value = true
  try { await paper.refresh() } finally { if (!disposed) refreshing.value = false }
}

function selectPosition(position) {
  if (busy.value || !instruments.includes(position.instId)) return
  selected.value = position.instId
  direction.value = 'SHORT'
  volume.value = Number(position.available) > 0 ? Number(position.available).toFixed(8).replace(/\.?0+$/, '') : ''
  document.getElementById('paper-volume')?.focus()
}

function moveTab(event, index) {
  let nextIndex
  if (event.key === 'ArrowRight') nextIndex = (index + 1) % tabs.value.length
  else if (event.key === 'ArrowLeft') nextIndex = (index - 1 + tabs.value.length) % tabs.value.length
  else if (event.key === 'Home') nextIndex = 0
  else if (event.key === 'End') nextIndex = tabs.value.length - 1
  else return
  event.preventDefault()
  activeTab.value = tabs.value[nextIndex].value
  tabButtons.value[nextIndex]?.focus()
}
</script>

<template>
  <div class="page-stack paper-workspace">
    <header class="paper-heading">
      <div><div class="eyebrow"><span class="eyebrow-line"></span>现货交易工作台</div><h1>模拟交易</h1></div>
      <div class="paper-heading-actions"><span class="paper-mode"><span aria-hidden="true"></span>虚拟资金</span><button class="outline-action" :disabled="refreshing || busy || paper.loading" :aria-busy="refreshing" @click="refreshAccount"><AppIcon name="wallet" />{{ refreshing ? '读取中…' : '刷新账户' }}</button></div>
    </header>

    <section class="paper-account panel" aria-label="模拟账户概况" :aria-busy="!account && paper.loading">
      <div class="paper-account-intro"><span>账户权益 <small>USDT</small></span><strong>{{ format(account?.equity) }}</strong><p>初始资金 <b>{{ format(account?.initialBalance ?? 100000, 0) }}</b> USDT</p></div>
      <dl class="paper-account-metrics">
        <div><dt>可用资金</dt><dd>{{ format(account?.available) }}</dd></div>
        <div><dt>冻结资金</dt><dd>{{ format(account?.frozen) }}</dd></div>
        <div><dt>累计盈亏</dt><dd :class="tone(totalPnl)">{{ signed(totalPnl) }}</dd></div>
        <div><dt>已实现盈亏</dt><dd :class="tone(account?.realizedPnl)">{{ signed(account?.realizedPnl) }}</dd></div>
        <div><dt>累计手续费</dt><dd>{{ format(account?.fees) }}</dd></div>
      </dl>
      <div v-if="account?.valuationComplete === false" class="paper-valuation-note">部分持仓报价暂不可用，权益与浮动盈亏待行情恢复后更新。</div>
    </section>

    <div v-if="paper.error" class="paper-notice paper-notice-error" role="alert"><span>{{ readableError(paper.error, '模拟账户暂时无法读取，请重试。') }}</span><button :disabled="paper.loading || busy" @click="refreshAccount">{{ paper.loading ? '读取中…' : '重试读取' }}</button></div>
    <div v-else-if="!account" class="paper-notice" role="status"><span>{{ paper.loading ? '正在加载模拟账户和交易记录…' : '模拟账户尚未就绪，请刷新账户。' }}</span><button v-if="!paper.loading" @click="refreshAccount">刷新账户</button></div>

    <div class="paper-terminal">
      <section :class="['paper-ticket', 'panel', { 'paper-ticket-sell': direction === 'SHORT' }]" aria-labelledby="paper-ticket-title">
        <div class="paper-ticket-heading"><h2 id="paper-ticket-title">交易委托</h2><span>现货</span></div>
        <form class="paper-order-form" novalidate @submit.prevent="submitOrder">
          <fieldset :disabled="busy">
            <div class="paper-field"><label for="paper-instrument">交易品种</label><select id="paper-instrument" v-model="selected"><option v-for="instId in instruments" :key="instId" :value="instId">{{ instId }} · {{ instrumentNames[instId] }}</option></select></div>
            <div class="paper-direction-switch" role="group" aria-label="买卖方向"><button type="button" :class="{ active: direction === 'LONG' }" :aria-pressed="direction === 'LONG'" @click="direction = 'LONG'">买入</button><button type="button" :class="{ active: direction === 'SHORT' }" :aria-pressed="direction === 'SHORT'" @click="direction = 'SHORT'">卖出</button></div>
            <div class="paper-type-switch" role="group" aria-label="委托类型"><button type="button" :class="{ active: orderType === 'MARKET' }" :aria-pressed="orderType === 'MARKET'" @click="orderType = 'MARKET'">市价委托</button><button type="button" :class="{ active: orderType === 'LIMIT' }" :aria-pressed="orderType === 'LIMIT'" @click="orderType = 'LIMIT'">限价委托</button></div>
            <div v-if="orderType === 'LIMIT'" class="paper-field"><div class="paper-field-label"><label for="paper-limit-price">委托价格</label><button type="button" :disabled="!quoteAvailable" @click="useLatestPrice">使用最新价</button></div><div class="paper-input-wrap"><input id="paper-limit-price" v-model.trim="limitPrice" type="text" inputmode="decimal" autocomplete="off" placeholder="请输入限价" aria-describedby="paper-price-note" :aria-invalid="Boolean(limitPrice && !(executionPrice > 0))"><span>USDT</span></div><small id="paper-price-note">行情触及限价后撮合，按成交金额收取手续费。</small></div>
            <div v-else class="paper-field"><span class="paper-field-name">参考价格</span><div class="paper-reference-price"><strong>{{ format(lastPrice) }}</strong><span>USDT</span></div><small>按撮合时最新报价成交，实际金额可能变化。</small></div>
            <div class="paper-field"><label for="paper-volume">{{ direction === 'LONG' ? '买入' : '卖出' }}数量</label><div class="paper-input-wrap"><input id="paper-volume" v-model.trim="volume" type="text" inputmode="decimal" autocomplete="off" placeholder="请输入数量" aria-describedby="paper-volume-note paper-form-hint" :aria-invalid="Boolean(volume && !numericVolume)"><span>{{ baseCurrency }}</span></div><small id="paper-volume-note">数量最多保留 8 位小数。</small></div>
            <div class="paper-fractions" role="group" aria-label="按可用资金或持仓填写数量"><button v-for="fraction in [0.25, 0.5, 0.75]" :key="fraction" type="button" :disabled="!accountReady || !quoteAvailable || !(executionPrice > 0)" @click="fillFraction(fraction)">{{ fraction * 100 }}%</button><span>{{ direction === 'LONG' ? '可用资金' : '可卖数量' }}</span></div>
            <dl class="paper-order-resources"><div><dt>可用 USDT</dt><dd>{{ format(account?.available) }}</dd></div><div><dt>可卖 {{ baseCurrency }}</dt><dd>{{ quantity(selectedPosition?.available ?? (account ? 0 : null)) }}</dd></div></dl>
            <dl class="paper-order-estimate"><div><dt>预计成交金额</dt><dd>{{ format(notional) }} <small>USDT</small></dd></div><div><dt>手续费 <small>{{ format(feeRate * 100, 1) }}%</small></dt><dd>{{ format(estimatedFee, 4) }} <small>USDT</small></dd></div><div class="paper-estimate-total"><dt>{{ direction === 'LONG' ? '预计支出' : '预计收入' }}</dt><dd>{{ format(estimatedTotal) }} <small>USDT</small></dd></div></dl>
            <p v-if="formHint" id="paper-form-hint" class="paper-form-hint" role="status">{{ formHint }}</p>
            <button type="submit" class="paper-submit" :disabled="!canSubmit && !canRetrySubmission" :aria-busy="submitting">{{ submitting ? '正在提交…' : canRetrySubmission ? '重试确认委托' : `${direction === 'LONG' ? '买入' : '卖出'} ${baseCurrency}` }}<AppIcon v-if="!submitting" name="arrowRight" /></button>
          </fieldset>
          <p class="paper-ticket-note">仅使用虚拟资金进行现货买卖。</p>
        </form>
      </section>

      <section class="paper-market panel" aria-labelledby="paper-market-title">
        <div class="paper-quote-heading"><div><span class="eyebrow">{{ instrumentNames[selected] }} · 现货</span><h2 id="paper-market-title">{{ selected }}</h2></div><span :class="['paper-feed-status', { 'is-ready': quoteAvailable }]"><span aria-hidden="true"></span>{{ quoteAvailable ? '最新报价' : market.loading ? '行情读取中' : '等待报价' }}</span></div>
        <div class="paper-quote-summary"><div class="paper-last-price"><strong>{{ format(lastPrice) }}</strong><span>USDT</span><span v-if="change !== null" :class="['change-pill', tone(change)]">{{ signed(change) }}% <small>24h</small></span></div><dl><div><dt>24h 最高</dt><dd>{{ format(ticker?.high24h) }}</dd></div><div><dt>24h 最低</dt><dd>{{ format(ticker?.low24h) }}</dd></div><div><dt>报价时间</dt><dd>{{ dateTime(ticker?.datetime) }}</dd></div></dl></div>
        <div v-if="market.error" class="paper-market-error" role="alert"><span>{{ readableError(market.error, '行情暂时无法读取，请重试。') }}</span><button :disabled="market.loading" @click="market.fetchTickers(instruments)">重试行情</button></div>
        <MarketChart :inst-id="selected" />
      </section>
    </div>

    <div v-if="actionError" class="paper-notice paper-notice-error" role="alert"><span>{{ actionError }}</span><button v-if="canRetrySubmission || (clientOrderId && canSubmit)" :disabled="busy" @click="submitOrder">{{ canRetrySubmission ? '重试确认委托' : '重试委托' }}</button></div>
    <div v-else-if="feedback" class="paper-notice paper-notice-success" role="status"><span>{{ feedback }}</span><button aria-label="关闭交易提示" @click="feedback = ''"><AppIcon name="close" /></button></div>

    <section class="paper-records panel" aria-label="交易记录">
      <div class="paper-records-heading"><div class="paper-record-tabs" role="tablist" aria-label="交易记录类型"><button v-for="(tab, index) in tabs" :id="`paper-tab-${tab.value}`" :key="tab.value" :ref="element => { tabButtons[index] = element }" role="tab" :class="{ active: activeTab === tab.value }" :aria-selected="activeTab === tab.value" :aria-controls="`paper-panel-${tab.value}`" :tabindex="activeTab === tab.value ? 0 : -1" @click="activeTab = tab.value" @keydown="moveTab($event, index)">{{ tab.label }}<span>{{ tab.count }}</span></button></div><div v-if="activeTab === 'orders'" class="paper-order-filter" role="group" aria-label="筛选委托"><button :class="{ active: orderFilter === 'pending' }" :aria-pressed="orderFilter === 'pending'" @click="orderFilter = 'pending'">未成交</button><button :class="{ active: orderFilter === 'all' }" :aria-pressed="orderFilter === 'all'" @click="orderFilter = 'all'">全部</button></div><span v-else class="paper-records-unit">金额单位 USDT</span></div>
      <div v-show="activeTab === 'orders'" id="paper-panel-orders" class="paper-record-panel" role="tabpanel" aria-labelledby="paper-tab-orders" tabindex="0">
        <div v-if="displayedOrders.length" class="paper-table-scroll"><table class="paper-table"><caption class="sr-only">{{ orderFilter === 'pending' ? '未成交委托' : '全部委托' }}</caption><thead><tr><th scope="col">时间 / 委托编号</th><th scope="col">品种</th><th scope="col">方向</th><th scope="col">类型</th><th scope="col" class="paper-numeric">委托价格</th><th scope="col" class="paper-numeric">数量 / 已成交</th><th scope="col">状态</th><th scope="col">操作</th></tr></thead><tbody><tr v-for="order in displayedOrders" :key="order.orderId"><td><span>{{ dateTime(order.createdAt) }}</span><small class="paper-row-id" :title="order.orderId">{{ String(order.orderId).slice(0, 8) }}</small></td><td class="paper-symbol">{{ order.instId }}</td><td :class="order.direction === 'LONG' ? 'positive' : 'negative'">{{ order.direction === 'LONG' ? '买入' : '卖出' }}</td><td>{{ order.type === 'MARKET' ? '市价' : '限价' }}</td><td class="paper-numeric">{{ order.type === 'MARKET' ? '市价' : price(order.price) }}</td><td class="paper-numeric">{{ quantity(order.volume) }}<small class="paper-row-id">{{ quantity(order.traded) }}</small></td><td><span :class="['paper-order-status', `paper-status-${String(order.status).toLowerCase()}`]">{{ statusLabels[order.status] || order.status }}</span></td><td><button v-if="['NOTTRADED', 'PARTTRADED'].includes(order.status)" class="paper-row-action" :disabled="busy || Boolean(cancelingId) || !accountReady" :aria-label="`撤销 ${order.instId} 委托 ${String(order.orderId).slice(0, 8)}`" @click="cancelOrder(order)">{{ cancelingId === order.orderId ? '撤单中…' : '撤单' }}</button><span v-else class="paper-no-action">—</span></td></tr></tbody></table></div>
        <div v-else class="paper-empty"><AppIcon name="command" /><strong>{{ !account ? paper.loading ? '正在读取委托…' : '委托记录暂不可用' : orderFilter === 'pending' ? '暂无未成交委托' : '还没有委托记录' }}</strong><p>{{ account ? orderFilter === 'pending' ? '限价单等待成交时会显示在这里，可随时撤单。' : '从左侧交易面板提交第一笔模拟委托。' : '账户加载后会显示你的委托记录。' }}</p></div>
      </div>
      <div v-show="activeTab === 'trades'" id="paper-panel-trades" class="paper-record-panel" role="tabpanel" aria-labelledby="paper-tab-trades" tabindex="0">
        <div v-if="displayedTrades.length" class="paper-table-scroll"><table class="paper-table"><caption class="sr-only">成交记录</caption><thead><tr><th scope="col">成交时间</th><th scope="col">品种</th><th scope="col">方向</th><th scope="col" class="paper-numeric">成交价格</th><th scope="col" class="paper-numeric">成交数量</th><th scope="col" class="paper-numeric">成交金额</th><th scope="col" class="paper-numeric">手续费</th></tr></thead><tbody><tr v-for="trade in displayedTrades" :key="trade.tradeId"><td>{{ dateTime(trade.datetime) }}</td><td class="paper-symbol">{{ trade.instId }}</td><td :class="trade.direction === 'LONG' ? 'positive' : 'negative'">{{ trade.direction === 'LONG' ? '买入' : '卖出' }}</td><td class="paper-numeric">{{ price(trade.price) }}</td><td class="paper-numeric">{{ quantity(trade.volume) }}</td><td class="paper-numeric">{{ format(trade.notional) }}</td><td class="paper-numeric">{{ format(trade.fee, 4) }}</td></tr></tbody></table></div>
        <div v-else class="paper-empty"><AppIcon name="chart" /><strong>{{ account ? '还没有成交记录' : '成交记录等待账户加载' }}</strong><p>委托成交后，成交价格、数量和手续费会显示在这里。</p></div>
      </div>
      <div v-show="activeTab === 'positions'" id="paper-panel-positions" class="paper-record-panel" role="tabpanel" aria-labelledby="paper-tab-positions" tabindex="0">
        <div v-if="displayedPositions.length" class="paper-table-scroll"><table class="paper-table"><caption class="sr-only">现货持仓</caption><thead><tr><th scope="col">品种</th><th scope="col" class="paper-numeric">持仓数量</th><th scope="col" class="paper-numeric">可卖 / 冻结</th><th scope="col" class="paper-numeric">平均买入价</th><th scope="col" class="paper-numeric">最新价</th><th scope="col" class="paper-numeric">持仓市值</th><th scope="col" class="paper-numeric">浮动盈亏</th><th scope="col">操作</th></tr></thead><tbody><tr v-for="position in displayedPositions" :key="position.instId"><td class="paper-symbol">{{ position.instId }}</td><td class="paper-numeric">{{ quantity(position.volume) }}</td><td class="paper-numeric">{{ quantity(position.available) }}<small class="paper-row-id">{{ quantity(position.frozen) }}</small></td><td class="paper-numeric">{{ price(position.averagePrice) }}</td><td class="paper-numeric">{{ price(position.lastPrice) }}</td><td class="paper-numeric">{{ format(position.marketValue) }}</td><td :class="['paper-numeric', tone(position.unrealizedPnl)]">{{ signed(position.unrealizedPnl) }}</td><td><button class="paper-row-action paper-sell-action" :disabled="busy || !accountReady || !(Number(position.available) > 0)" :aria-label="`填写 ${position.instId} 卖出委托`" @click="selectPosition(position)">卖出</button></td></tr></tbody></table></div>
        <div v-else class="paper-empty"><AppIcon name="wallet" /><strong>{{ account ? '当前没有现货持仓' : '持仓等待账户加载' }}</strong><p>买入成交后，这里会显示可卖数量、持仓成本和浮动盈亏。</p></div>
      </div>
    </section>
  </div>
</template>

<style scoped src="./PaperTradingView.css"></style>
