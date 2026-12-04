<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import AppIcon from '../components/AppIcon.vue'
import QuoteTable from '../components/QuoteTable.vue'
import { useMarketStore } from '../stores/market'
import { useTickerPolling } from '../composables/useTickerPolling'
import { normalizeInstId, isBareInstrument, isValidInstrument, overviewInstruments, instrumentLabel, instrumentMarketType } from '../utils/instruments'
import { fetchInstrumentAvailability } from '../utils/instrumentAvailability.js'
import { useInstrumentAvailability } from '../composables/useInstrumentAvailability.js'
import { watchlistMarketInstId, watchlistMarketRows } from '../utils/watchlistMarkets'
import { confirmWatchlistRemoval, watchlistRemovalFeedback } from '../utils/watchlistRemoval'

const market = useMarketStore()
const marketType = ref(readMarketType())
const marketLabel = computed(() => marketType.value === 'swap' ? '永续合约' : '现货')
const listing = computed(() => watchlistMarketRows(market.watchlist, marketType.value))
const visibleInstIds = computed(() => listing.value.rows.map(row => row.instId))
const instIdInput = ref('')
const addError = ref('')
const addedMessage = ref('')
const adding = ref(false)
const historyBars = ['15m', '1H', '4H', '1D']
const historyJobs = computed(() => (market.watchlistHistory?.jobs || []).filter(job => visibleInstIds.value.includes(job.instId) && historyBars.includes(job.bar)))
const historyComplete = computed(() => historyJobs.value.filter(job => job.backfillComplete).length)
const historyWrites = computed(() => historyJobs.value.reduce((total, job) => total + (Number.isFinite(Number(job.importedCandles)) ? Number(job.importedCandles) : 0), 0))
const historyState = job => job.state === 'ERROR' ? '等待重试' : job.backfillComplete && job.state === 'RUNNING' ? '增量更新中' : ({ QUEUED: '排队中', BACKFILL: '历史回补中', FOLLOWING: '持续更新', RUNNING: '正在写入' }[job.state] || '等待任务')
const historyTime = value => value && Number.isFinite(Date.parse(value)) ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }).format(new Date(value)) : '—'
const suggestedIds = computed(() => overviewInstruments.map(item => watchlistMarketInstId(item.instId, marketType.value)))
const { availability: suggestedAvailability } = useInstrumentAvailability(() => suggestedIds.value)
const suggestedInstruments = computed(() => suggestedIds.value
  .filter(instId => suggestedAvailability.value[instId] === 'available')
  .map(instId => ({ instId, symbol: instId.split('-')[0] })))
let disposed = false
let historyTimer
useTickerPolling(() => visibleInstIds.value)
onMounted(() => { historyTimer = window.setInterval(() => { if (document.visibilityState !== 'hidden') void market.syncSavedWatchlist() }, 15000) })
onBeforeUnmount(() => { disposed = true; window.clearInterval(historyTimer) })

function refreshWatchlist() {
  void market.syncSavedWatchlist()
  void market.fetchTickers(visibleInstIds.value)
}

function readMarketType() {
  try { return localStorage.getItem('coinscope.watchlist.market-type') === 'swap' ? 'swap' : 'spot' }
  catch { return 'spot' }
}

function changeMarketType(value) {
  if (adding.value || marketType.value === value) return
  marketType.value = value
  clearFeedback()
  // A request for the previous market must not delay the newly selected quotes.
  if (visibleInstIds.value.length) void market.fetchTickers(visibleInstIds.value)
  try { localStorage.setItem('coinscope.watchlist.market-type', value) } catch { /* The switch still works without persistence. */ }
}

function clearFeedback() {
  addError.value = ''
  addedMessage.value = ''
}

async function addInstrument(rawInstId = instIdInput.value) {
  if (adding.value) return
  clearFeedback()
  const inputId = normalizeInstId(rawInstId)
  if (!inputId) {
    addError.value = `请输入要添加的${marketLabel.value}品种。`
    return
  }
  if (!isValidInstrument(inputId)) {
    addError.value = '请输入有效品种，例如 BTC、QQQ 或 XAUT。'
    return
  }
  const bareInput = isBareInstrument(rawInstId)
  if (!bareInput && inputId.endsWith('-SWAP') !== (marketType.value === 'swap')) {
    addError.value = `请切换到${instrumentMarketType(inputId)}后添加 ${inputId}。`
    return
  }
  const instId = bareInput ? watchlistMarketInstId(inputId, marketType.value) : inputId
  if (!instId) return
  if (visibleInstIds.value.includes(instId)) {
    addedMessage.value = `${instrumentLabel(instId)} 已在自选中。`
    return
  }

  adding.value = true
  try {
    const availability = await fetchInstrumentAvailability([instId])
    if (disposed) return
    if (availability[instId] === 'missing') {
      addError.value = `行情源未上架 ${instId}，请核对交易代码和市场类型。`
      return
    }
    if (availability[instId] === 'inactive') {
      addError.value = `${instId} 当前未开放。`
      return
    }
    if (availability[instId] !== 'available') {
      addError.value = '暂时无法核验该交易对，请稍后重试。'
      return
    }
    await market.addInstrument(instId)
    if (disposed) return
    if (normalizeInstId(instIdInput.value) === inputId) instIdInput.value = ''
    addedMessage.value = `${instrumentLabel(instId)} ${instrumentMarketType(instId)}已加入自选。`
  } catch (error) {
    if (!disposed) addError.value = (error?.message || '添加失败，请稍后重试。').replace(/okx/gi, '行情源')
  } finally {
    if (!disposed) adding.value = false
  }
}

function removeInstrument(instId) {
  if (!visibleInstIds.value.includes(instId) || !confirmWatchlistRemoval(instId)) return
  clearFeedback()
  try {
    market.removeInstrument(instId)
    addedMessage.value = watchlistRemovalFeedback(instId)
  } catch {
    addError.value = '自选更改暂时无法保存，请检查浏览器的存储权限。'
  }
}
</script>

<template>
  <div class="page-stack">
    <section class="page-intro watch-page-head">
      <div><h1>{{ market.readOnly ? '默认自选' : '我的自选' }}</h1></div>
      <button class="outline-action" type="button" :disabled="market.loading || !visibleInstIds.length" @click="refreshWatchlist"><AppIcon name="clock" />{{ market.loading ? '刷新中' : '刷新行情' }}</button>
      <p class="watch-intro-copy">{{ market.readOnly ? '点击品种查看 K 线与行情分析。' : '现货与永续合约分别收藏和管理，点击品种查看 K 线与选定时点的研判。' }}</p>
    </section>
    <div class="watch-market-toolbar">
      <div class="instrument-type-switch" role="group" aria-label="自选市场切换">
        <button type="button" :class="{ active: marketType === 'spot' }" :aria-pressed="marketType === 'spot'" :disabled="adding" @click="changeMarketType('spot')">现货</button>
        <button type="button" :class="{ active: marketType === 'swap' }" :aria-pressed="marketType === 'swap'" :disabled="adding" @click="changeMarketType('swap')">永续合约</button>
      </div>
      <span class="watch-market-note">{{ marketType === 'swap' ? '合约成交量以张显示，并给出预估资金费率。' : '现货成交量以基础币数量显示' }}</span>
    </div>
    <section v-if="!market.readOnly" class="watch-add-section">
      <div class="watch-add-heading"><h2>添加{{ marketLabel }}品种</h2><span class="watch-form-hint" id="watch-input-hint">可输入币种或交易对，以行情源实际开放的市场为准。</span></div>
      <form class="add-watch-panel" :aria-busy="adding" @submit.prevent="addInstrument()">
        <AppIcon name="search" />
        <input v-model="instIdInput" :placeholder="`输入${marketLabel}品种，例如 BTC`" maxlength="33" :aria-label="`输入${marketLabel}品种`" aria-describedby="watch-input-hint" :aria-invalid="Boolean(addError)" :disabled="adding" autocomplete="off" @input="clearFeedback" />
        <button class="primary-action" type="submit" :disabled="adding"><AppIcon name="plus" />{{ adding ? '添加中…' : '加入自选' }}</button>
      </form>
      <div v-if="suggestedInstruments.length" class="watch-shortcuts"><span>快捷添加</span><button v-for="item in suggestedInstruments" :key="item.instId" class="watch-shortcut" type="button" :disabled="adding || visibleInstIds.includes(item.instId)" :aria-label="visibleInstIds.includes(item.instId) ? `${item.instId} 已在自选中` : `添加 ${item.instId}`" @click="addInstrument(item.instId)"><AppIcon v-if="!visibleInstIds.includes(item.instId)" name="plus" />{{ item.symbol }}<span v-if="visibleInstIds.includes(item.instId)">已添加</span></button></div>
      <p v-if="addError" class="form-error watch-error" role="alert">{{ addError }}</p>
      <p v-if="addedMessage" class="watch-added-message" role="status">{{ addedMessage }}</p>
      <p v-if="market.watchlistSyncError" class="form-error watch-error" role="status">{{ market.watchlistSyncError }} <button type="button" class="text-action" :disabled="market.watchlistSyncing" @click="market.syncSavedWatchlist()">{{ market.watchlistSyncing ? '同步中…' : '重试同步' }}</button></p>
      <p v-else-if="market.watchlistSyncing" class="watch-added-message" role="status">正在同步自选…</p>
      <p v-else class="watch-added-message">{{ market.watchlistHistory?.enabled === false ? '历史自动入库当前未启用。' : '添加自选并同步后，后台按可用范围回补行情并持续更新。' }}</p>
    </section>
    <section class="panel full-table-panel"><div class="table-panel-heading"><div><h2>关注列表 <span class="title-count">{{ visibleInstIds.length }}</span></h2></div><span class="table-count">{{ marketLabel }}行情</span></div><QuoteTable :inst-ids="visibleInstIds" :tickers="market.tickers" :loading="market.loading" :error="market.error" :empty-message="market.readOnly ? `当前没有${marketLabel}行情。` : `当前没有${marketLabel}自选，从上方添加一个品种。`" :removable="!market.readOnly" @remove="removeInstrument" /></section>
    <section v-if="historyJobs.length" class="panel watch-history" aria-label="自选历史自动入库">
      <div class="watch-history-heading"><div><h2>自动入库</h2><p>{{ historyBars.join(' · ') }}，回补该品种全部可获取历史，并持续追更。</p></div><span>{{ historyComplete }} / {{ historyJobs.length }} 个周期完成回补</span></div>
      <p class="watch-history-total">累计写入或更新 {{ historyWrites.toLocaleString('en-US') }} 根 K 线 · 每 15 秒更新任务状态</p>
      <details><summary>查看各品种与周期的进度</summary><div class="watch-history-jobs"><article v-for="job in historyJobs" :key="`${job.instId}|${job.bar}`"><div><strong>{{ job.instId }}</strong><span>{{ job.bar }}</span><b :class="{ negative: job.state === 'ERROR' }">{{ historyState(job) }}</b></div><p>已写入或更新 {{ Number(job.importedCandles || 0).toLocaleString('en-US') }} 根 · {{ Number(job.importedPages || 0).toLocaleString('en-US') }} 页</p><p>已存范围 {{ historyTime(job.oldestTime) }} — {{ historyTime(job.latestTime) }} 北京时间</p><p v-if="job.lastError" class="negative">{{ job.lastError }}<template v-if="job.nextRetryAt"> · 下次重试 {{ historyTime(job.nextRetryAt) }}</template></p></article></div></details>
    </section>
  </div>
</template>

<style scoped>
.watch-page-head { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 7px 16px; }
.watch-page-head > .outline-action { align-self: center; }
.watch-page-head .watch-intro-copy { grid-column: 1 / -1; margin: 0; line-height: 1.7; }
.watch-market-toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: 10px 16px; }
.watch-market-note { color: var(--muted); font-size: 12px; line-height: 1.7; }
.watch-history { padding: 24px; }
.watch-history-heading { display: flex; justify-content: space-between; align-items: flex-start; gap: 20px; }
.watch-history-heading h2 { margin: 5px 0 10px; font-size: 20px; }
.watch-history-heading p, .watch-history-total, .watch-history-jobs p { margin: 6px 0; color: var(--muted); font-size: 12px; line-height: 1.7; overflow-wrap: anywhere; }
.watch-history-heading > span { color: var(--muted); font-size: 12px; white-space: nowrap; padding-top: 10px; }
.watch-history-total { margin: 14px 0; }
.watch-history summary { cursor: pointer; color: var(--ink); font-size: 13px; }
.watch-history-jobs { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; margin-top: 16px; }
.watch-history-jobs article { border: 1px solid var(--line); border-radius: 10px; padding: 14px; min-width: 0; }
.watch-history-jobs article > div { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; font-size: 12px; }
.watch-history-jobs b { margin-left: auto; color: var(--muted); font-size: 11px; font-weight: 500; }
@media(max-width:600px) { .watch-market-toolbar { align-items: flex-start; flex-direction: column; gap: 8px; } .watch-market-note { font-size: 11px; } }
@media(max-width:480px) {
  .watch-page-head > .outline-action { min-height: 40px; }
  .add-watch-panel { display: grid; grid-template-columns: 18px minmax(0, 1fr); gap: 8px; padding: 8px 10px; }
  .add-watch-panel input { width: 100%; height: 38px; }
  .add-watch-panel .primary-action { grid-column: 1 / -1; width: 100%; min-height: 42px; }
  .watch-history-heading > span { white-space: normal; }
}
@media(max-width:700px) { .watch-history { padding: 18px; } .watch-history-heading { flex-direction: column; gap: 0; } .watch-history-heading > span { padding-top: 0; } .watch-history-jobs { grid-template-columns: 1fr; } }
</style>
