<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import { useRouter } from 'vue-router'
import AppIcon from '../components/AppIcon.vue'
import MarketChart from '../components/MarketChart.vue'
import QuoteTable from '../components/QuoteTable.vue'
import InstrumentTypeSwitch from '../components/InstrumentTypeSwitch.vue'
import MarketActivity from '../components/MarketActivity.vue'
import MarketNews from '../components/MarketNews.vue'
import { useMarketStore } from '../stores/market'
import { useTickerPolling } from '../composables/useTickerPolling'
import { money, signed } from '../utils/format'
import { overviewInstruments, instrumentLabel, instrumentMarketType, instrumentName } from '../utils/instruments'

const market = useMarketStore()
const router = useRouter()
const selectedIds = ref(Object.fromEntries(overviewInstruments.map(item => [item.symbol, item.instId])))
const activeSymbol = ref('BTC')
const instruments = computed(() => overviewInstruments.map(item => {
  const selectedId = selectedIds.value[item.symbol]
  return { ...item, family: item.symbol, symbol: selectedId.split('-')[0], instId: selectedId, name: instrumentName(selectedId), marketType: instrumentMarketType(selectedId) }
}))
const overviewIds = computed(() => instruments.value.map(item => item.instId))
const instId = computed({
  get: () => selectedIds.value[activeSymbol.value],
  set: value => {
    const item = instruments.value.find(item => item.instId === value)
    if (item) activeSymbol.value = item.family
    else selectedIds.value[activeSymbol.value] = value
  },
})
const featuredInstrument = computed(() => instruments.value.find(item => item.instId === instId.value) || instruments.value[0])
const featuredTicker = computed(() => market.tickers[instId.value] || null)
const tapeTickers = computed(() => instruments.value.map(item => ({ ...item, ticker: market.tickers[item.instId] || null })))
const loadedMovers = computed(() => tapeTickers.value.filter(item => finiteNumber(item.ticker?.last) !== null && finiteNumber(item.ticker?.changePercent24h) !== null))
const moverDirection = ref('gainers')
const movers = computed(() => loadedMovers.value
  .filter(item => moverDirection.value === 'gainers' ? Number(item.ticker.changePercent24h) >= 0 : Number(item.ticker.changePercent24h) < 0)
  .sort((a, b) => moverDirection.value === 'gainers'
    ? Number(b.ticker.changePercent24h) - Number(a.ticker.changePercent24h)
    : Number(a.ticker.changePercent24h) - Number(b.ticker.changePercent24h)))
const dayRange = computed(() => {
  const low = finiteNumber(featuredTicker.value?.low24h)
  const high = finiteNumber(featuredTicker.value?.high24h)
  const last = finiteNumber(featuredTicker.value?.last)
  if (low === null || high === null || last === null || high < low) return null
  return { position: high === low ? 50 : Math.max(0, Math.min(100, (last - low) / (high - low) * 100)) }
})
const refreshing = ref(false)
const addingInstId = ref('')
const addError = ref('')
const addFeedback = ref('')
let disposed = false

useTickerPolling(overviewIds)
onBeforeUnmount(() => { disposed = true })

function finiteNumber(value) {
  if (value === null || value === undefined || String(value).trim() === '') return null
  const number = Number(value)
  return Number.isFinite(number) ? number : null
}

function changeTone(value) {
  const number = finiteNumber(value)
  return number === null || number === 0 ? 'neutral' : number > 0 ? 'positive' : 'negative'
}

function percentLabel(value) {
  return finiteNumber(value) === null ? '—' : signed(value, 2) + '%'
}

async function refreshNow() {
  if (refreshing.value || market.loading) return
  refreshing.value = true
  try { await market.fetchTickers(overviewIds.value) }
  finally { if (!disposed) refreshing.value = false }
}

async function followInstrument(item) {
  if (addingInstId.value || market.watchlist.includes(item.instId)) return
  addingInstId.value = item.instId
  addError.value = ''
  addFeedback.value = ''
  try {
    await market.addInstrument(item.instId)
    if (!disposed) addFeedback.value = item.symbol + ' 已加入自选'
  } catch (error) {
    if (!disposed) addError.value = error.message || '添加失败，请重试。'
  } finally { if (!disposed) addingInstId.value = '' }
}
</script>

<template>
  <div class="page-stack market-terminal">
    <section class="terminal-page-head">
      <div><h1>行情概览</h1></div>
      <div class="terminal-controls"><RouterLink class="outline-action" to="/quant-research"><AppIcon name="command" />量化研究</RouterLink><button class="outline-action" :disabled="refreshing || market.loading" :aria-busy="refreshing" @click="refreshNow"><AppIcon name="clock" />{{ refreshing ? '刷新中…' : '刷新行情' }}</button></div>
    </section>

    <section class="dashboard-grid">
      <section class="market-tape" :aria-label="'选择 ' + instruments.map(item => item.symbol).join('、')">
        <button v-for="item in tapeTickers" :key="item.instId" :class="['tape-quote', { active: instId === item.instId }]" :aria-pressed="instId === item.instId" @click="instId = item.instId">
          <span class="tape-instrument"><b>{{ item.instId.split('-')[0] }}<span class="tape-market-type">{{ item.marketType }}</span></b><small>{{ item.name }}</small></span>
          <span :class="['tape-quote-values', { 'quote-placeholder': !item.ticker }]"><strong>{{ money(item.ticker?.last, item.ticker?.quoteCcy) }}</strong><small :class="changeTone(item.ticker?.changePercent24h)">{{ percentLabel(item.ticker?.changePercent24h) }}</small></span>
        </button>
      </section>

      <div class="panel chart-panel">
        <div class="quote-console">
          <div class="panel-topline"><div><h2>{{ instrumentLabel(instId) }} <span class="title-ticker">{{ featuredInstrument.name }}</span></h2></div><button class="square-action" :aria-label="'查看 ' + featuredInstrument.symbol + ' 详情'" @click="router.push('/markets/' + instId)"><AppIcon name="arrowRight" /></button></div>
          <InstrumentTypeSwitch :inst-id="instId" @select="instId = $event" />
          <div class="featured-summary">
            <div class="featured-price-block"><span class="featured-price-label">最新价格</span><div class="featured-price"><strong>{{ money(featuredTicker?.last, featuredTicker?.quoteCcy) }}</strong><span v-if="finiteNumber(featuredTicker?.changePercent24h) !== null" :class="['change-pill', changeTone(featuredTicker.changePercent24h)]">{{ percentLabel(featuredTicker.changePercent24h) }}<span>24h</span></span></div></div>
            <dl class="featured-stats"><div><dt>24h 最高</dt><dd>{{ money(featuredTicker?.high24h, featuredTicker?.quoteCcy) }}</dd></div><div><dt>24h 最低</dt><dd>{{ money(featuredTicker?.low24h, featuredTicker?.quoteCcy) }}</dd></div><MarketActivity :inst-id="instId" /></dl>
          </div>
          <div :class="['day-range', { 'is-unavailable': !dayRange }]"><div class="day-range-labels"><span>{{ money(featuredTicker?.low24h, featuredTicker?.quoteCcy) }}</span><span>24h 价格区间</span><span>{{ money(featuredTicker?.high24h, featuredTicker?.quoteCcy) }}</span></div><div class="day-range-track" aria-hidden="true"><span v-if="dayRange" class="day-range-marker" :style="{ left: dayRange.position + '%' }"></span></div></div>
        </div>
        <div class="chart-host"><MarketChart :inst-id="instId" /></div>
      </div>

      <aside class="panel movers-panel">
        <div class="panel-topline"><div><h2>市场表现</h2></div><AppIcon name="chart" class="muted-icon" /></div>
        <div class="mover-tabs" aria-label="涨跌榜排序"><button :class="['mover-tab', { active: moverDirection === 'gainers' }]" :aria-pressed="moverDirection === 'gainers'" @click="moverDirection = 'gainers'">涨幅榜</button><button :class="['mover-tab', { active: moverDirection === 'losers' }]" :aria-pressed="moverDirection === 'losers'" @click="moverDirection = 'losers'">跌幅榜</button></div>
        <div v-if="movers.length" class="mover-list"><button v-for="item in movers" :key="item.instId" class="mover-row" @click="instId = item.instId"><span class="mover-name"><strong>{{ item.symbol }}</strong><small>{{ item.name }}</small></span><span class="mover-value"><strong>{{ money(item.ticker.last, item.ticker.quoteCcy) }}</strong><small :class="changeTone(item.ticker.changePercent24h)">{{ percentLabel(item.ticker.changePercent24h) }}</small></span></button></div>
        <div v-else class="movers-empty"><AppIcon name="chart" /><strong>{{ loadedMovers.length ? (moverDirection === 'gainers' ? '暂无上涨品种' : '暂无下跌品种') : '等待行情' }}</strong><span>{{ loadedMovers.length ? '切换榜单查看其他品种。' : '报价载入后会显示 24 小时涨跌。' }}</span></div>
        <p class="mover-scope">{{ instruments.map(item => item.symbol).join('、') }}<span>已载入 {{ loadedMovers.length }}/{{ instruments.length }}</span></p>
        <div v-if="!market.readOnly" class="overview-follow"><span class="overview-follow-label">添加到自选</span><div class="watch-shortcuts"><button v-for="item in instruments" :key="item.instId" class="watch-shortcut" :disabled="Boolean(addingInstId) || market.watchlist.includes(item.instId)" :aria-label="item.symbol + (market.watchlist.includes(item.instId) ? ' 已在自选中' : ' 加入自选')" @click="followInstrument(item)"><span v-if="addingInstId === item.instId" class="button-loading" aria-hidden="true"></span><AppIcon v-else-if="!market.watchlist.includes(item.instId)" name="plus" />{{ item.symbol }}<span v-if="market.watchlist.includes(item.instId)">已添加</span></button></div><p v-if="addError" class="form-error" role="alert">{{ addError }}</p><p v-else-if="addFeedback" class="form-feedback" role="status">{{ addFeedback }}</p></div>
      </aside>
    </section>

    <section class="section-block terminal-watchlist"><div class="section-heading"><div><h2>关注行情 <span class="table-count">3</span></h2></div><button class="text-action" @click="router.push('/watchlist')">{{ market.readOnly ? '查看默认自选' : '管理自选' }} <AppIcon name="arrowRight" /></button></div><div class="panel table-panel"><QuoteTable :inst-ids="overviewIds" :tickers="market.tickers" :loading="market.loading" :error="market.error" /></div></section>

    <section class="section-block terminal-news" aria-label="市场资讯">
      <MarketNews />
    </section>
  </div>
</template>

<style scoped>
h2 { min-width: 0; overflow-wrap: break-word; }
</style>
