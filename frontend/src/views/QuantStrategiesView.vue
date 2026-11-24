<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import AppIcon from '../components/AppIcon.vue'
import QuantRobustnessPanel from '../components/QuantRobustnessPanel.vue'
import QuantIncomePanel from '../components/QuantIncomePanel.vue'
import api from '../utils/api'
import { paperAccountHeaders } from '../utils/paperAccount'
import { allowedQuantBars, quantBars, quantParameterGroups, quantSourceUrl, quantTemplateGroups, quantTemplateOrigin } from '../utils/quantBacktest'
import { activeLiveSession, liveLogText, liveOrderStatusLabels, liveSessionDisplayStatus, liveStatusLabels, quantLiveParameterLabel, quantLivePayload, quantLiveReconciliation, quantLiveSignalVariables, quantLiveValidation, quantLiveVariableLabel } from '../utils/quantLive'
import { useMarketStore } from '../stores/market'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'
import { getCurrentUser } from '../utils/authSession'

const templates = ref([])
const market = useMarketStore()
const engine = ref(null)
const selectedId = ref('double-ma')
const selectedSessionId = ref('')
const templateLoading = ref(true)
const templateError = ref('')
const stateLoading = ref(false)
const stateAttempted = ref(false)
const stateError = ref('')
const actionError = ref('')
const feedback = ref('')
const starting = ref(false)
const stoppingId = ref('')
const confirmingFlat = ref(false)
const activeTab = ref('orders')
const recordPage = ref(1)
const setupOpen = ref(false)
const liveState = ref({ sessions: [], exchange: null, connection: null, instruments: [], pollSeconds: 5 })
const form = reactive({ instId: '', bar: '15m', unitNotionalUsdt: 100 })
const parameters = reactive({})
const instrumentMetadata = ref({})
const instrumentError = ref('')
const instrumentLoading = ref(false)
const template = computed(() => templates.value.find(item => item.id === selectedId.value))
const templateGroups = computed(() => quantTemplateGroups(templates.value))
const parameterGroups = computed(() => quantParameterGroups(template.value))
const bars = computed(() => allowedQuantBars(template.value))
const instruments = computed(() => liveState.value.instruments || [])
const instrument = computed(() => instrumentMetadata.value[form.instId] || instruments.value.find(item => item.instId === form.instId))
const { options: instrumentOptions, status: instrumentOptionsStatus, unavailable: instrumentOptionsUnavailable, retry: retryInstruments } = useWatchlistPerpetuals(market)
const selectionIsWatched = computed(() => instrumentOptions.value.some(item => item.instId === form.instId))
const broker = computed(() => liveState.value.exchange || liveState.value.broker || {})
const connection = computed(() => liveState.value.connection || broker.value.connection || {})
const accountSnapshotFresh = computed(() => connection.value.connected === true && !stateError.value)
const tradingAllowed = computed(() => getCurrentUser()?.canTrade === true)
const account = computed(() => broker.value.account)
const positions = computed(() => accountSnapshotFresh.value ? (broker.value.positions || []).filter(position => Number(position.volume) !== 0) : [])
const sessions = computed(() => liveState.value.sessions || [])
const activeSessions = computed(() => sessions.value.filter(activeLiveSession))
const session = computed(() => sessions.value.find(item => item.sessionId === selectedSessionId.value))
const reconciliation = computed(() => quantLiveReconciliation(session.value, accountSnapshotFresh.value))
const setupReconciliation = computed(() => quantLiveReconciliation(
  sessions.value.find(item => item.instId === form.instId), accountSnapshotFresh.value,
))
const setupHasActiveSessions = computed(() => activeSessions.value.some(item => item.instId === form.instId))
const setupHasManagedPosition = computed(() => sessions.value.some(item =>
  item.instId === form.instId && Number(item.reconciliation?.sessionManagedNetContracts || 0) !== 0,
))
const sessionOrders = computed(() => [...(session.value?.orders || [])].sort((a, b) => Date.parse(b.createdAt) - Date.parse(a.createdAt)))
const sessionTrades = computed(() => {
  const ids = new Set(sessionOrders.value.map(order => order.orderId))
  return (broker.value.trades || []).filter(trade => ids.has(trade.orderId)).sort((a, b) => Date.parse(b.datetime) - Date.parse(a.datetime))
})
const sessionLogs = computed(() => [...(session.value?.logs || [])].reverse())
const records = computed(() => activeTab.value === 'orders' ? sessionOrders.value : sessionTrades.value)
const pages = computed(() => Math.max(1, Math.ceil(records.value.length / 12)))
const visibleRecords = computed(() => records.value.slice((recordPage.value - 1) * 12, recordPage.value * 12))
const sessionVariables = computed(() => quantLiveSignalVariables(session.value))
const waitingStops = computed(() => (session.value?.stops || []).filter(order => order.status === 'WAITING'))
const validation = computed(() => !selectionIsWatched.value ? instrumentOptionsStatus.value || '请选择一个自选永续合约。'
  : instrumentError.value || (instrumentLoading.value ? '正在确认所选永续合约规格…' : quantLiveValidation(template.value, form, parameters, instrument.value)))
const netMode = computed(() => connection.value.posMode === 'net_mode' || connection.value.posMode === 'net')
const connectionHint = computed(() => {
  if (!tradingAllowed.value) return '当前账户没有模拟盘交易权限。行情研究和策略验证仍可使用。'
  if (stateError.value) return '账户状态暂未更新，请重试连接后启动。'
  if (!connection.value.configured) return '先连接 OKX 模拟盘，账户就绪后即可启动策略。'
  if (!connection.value.connected) return connection.value.message || '模拟盘尚未连接，请检查服务端配置后重试。'
  if (connection.value.acctLv && !['2', '3'].includes(connection.value.acctLv)) return '请在 OKX 模拟盘选择支持逐仓永续的账户模式。'
  if (!netMode.value) return '账户需使用单向持仓模式（net），请在 OKX 模拟盘调整后重试连接。'
  if (setupHasActiveSessions.value) return '该合约已有运行中的策略。'
  if (setupHasManagedPosition.value && setupReconciliation.value.status === 'MATCHED') return '该合约还有已停止策略的留仓。'
  return ''
})
const connectionActionLabel = computed(() => !tradingAllowed.value ? '无交易权限' : stateLoading.value
  ? stateAttempted.value ? '正在刷新…' : '连接中…'
  : instrumentLoading.value ? '读取规格…' : '重试连接')
const connectionPanelTitle = computed(() => {
  if (!tradingAllowed.value) return '当前账户没有模拟盘交易权限'
  if (!stateAttempted.value && stateLoading.value) return '正在读取模拟盘状态'
  if (typeof connection.value.configured !== 'boolean') return '模拟盘连接状态尚未确认'
  return connection.value.configured ? connection.value.connected ? '请调整模拟盘持仓模式' : '等待 OKX 模拟盘连接' : '连接你的 OKX 模拟盘'
})
const connectionPanelDescription = computed(() => !tradingAllowed.value
  ? '行情研究和策略验证仍可使用；模拟盘由获授权的管理员管理。'
  : typeof connection.value.configured !== 'boolean'
  ? stateError.value || '正在确认账户连接状态；公开行情和策略稳健性验证可独立使用。'
  : connection.value.configured ? connectionHint.value : '在服务端配置模拟盘 API，随后在这里读取账户并启动策略。')
const canStart = computed(() => !starting.value && !stoppingId.value && !confirmingFlat.value && !templateLoading.value && !templateError.value && !validation.value && !connectionHint.value && setupReconciliation.value.status !== 'EXTERNAL_CHANGE')
const setupCommand = 'docker compose up -d --force-recreate backend'
let disposed = false
let pollTimer
let stateController
let metadataController
let instrumentController
let instrumentReadSequence = 0
let readSequence = 0
let stateFailures = 0

watch(template, current => {
  if (!current) return
  for (const key of Object.keys(parameters)) delete parameters[key]
  for (const parameter of current.parameters || []) parameters[parameter.key] = parameter.default
  if (!allowedQuantBars(current).some(item => item.value === form.bar)) form.bar = allowedQuantBars(current)[0]?.value || '15m'
  actionError.value = ''
}, { flush: 'sync' })
watch([activeTab, selectedSessionId], () => { recordPage.value = 1 })
watch(pages, count => { if (recordPage.value > count) recordPage.value = count })
watch(instrumentOptions, items => {
  if (form.instId && !items.some(item => item.instId === form.instId)) form.instId = ''
}, { flush: 'sync' })
watch(() => form.instId, () => { actionError.value = ''; void loadInstrument() }, { immediate: true })
watch(tradingAllowed, () => { void loadState() })

function format(value, decimals = 2) {
  if (value === null || value === undefined || value === '' || !Number.isFinite(Number(value))) return '—'
  return Number(value).toLocaleString('en-US', { minimumFractionDigits: decimals, maximumFractionDigits: decimals })
}
function quantity(value) { return format(value, 8).replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '') }
function signed(value) { return value === null || value === undefined ? '—' : `${Number(value) > 0 ? '+' : ''}${format(value)}` }
function tone(value) { return Number(value) > 0 ? 'positive' : Number(value) < 0 ? 'negative' : '' }
function dateTime(value) {
  if (!value) return '—'
  const date = new Date(value)
  return Number.isFinite(date.getTime()) ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).format(date) : '—'
}
function barLabel(value) { return quantBars.find(bar => bar.value === value)?.label || value }
function shortSessionId(value) {
  const id = String(value || '')
  return id.length > 12 ? `${id.slice(0, 8)}…${id.slice(-4)}` : id || '—'
}
function instanceActionLabel(action, current) {
  return `${action} ${current.strategyName} · ${current.instId} · ${barLabel(current.bar)} · 实例 ${current.sessionId}`
}
function sessionDisplayStatus(current) { return liveSessionDisplayStatus(current, accountSnapshotFresh.value) }
function readableError(error, fallback) {
  const message = error?.response?.data?.detail || error?.response?.data?.message || error?.message || ''
  return /[\u4e00-\u9fff]/.test(message) ? message : fallback
}
function restoreParameters() { for (const parameter of template.value?.parameters || []) parameters[parameter.key] = parameter.default }
function stopPolling() { window.clearTimeout(pollTimer); pollTimer = undefined }
function retryConnection() { retryInstruments(); void loadInstrument(); void loadState() }
async function loadInstrument() {
  instrumentController?.abort()
  const sequence = ++instrumentReadSequence
  instrumentError.value = ''
  instrumentLoading.value = false
  const id = form.instId
  if (!id || instrumentMetadata.value[id]) return
  instrumentController = new AbortController()
  instrumentLoading.value = true
  try {
    const response = await api.get(`/quant/live/instruments/${encodeURIComponent(id)}`, { signal: instrumentController.signal })
    if (disposed || sequence !== instrumentReadSequence) return
    if (response.data?.instId !== id || response.data?.state !== 'live' || response.data?.settleCcy !== 'USDT') throw new Error('所选品种没有可用的 USDT 永续合约。可先到市场研究查看信号。')
    instrumentMetadata.value[id] = response.data
  } catch (error) {
    if (!disposed && sequence === instrumentReadSequence && error?.code !== 'ERR_CANCELED') instrumentError.value = readableError(error, '所选合约规格暂时无法读取，请重试；也可先查看市场研究。')
  } finally { if (!disposed && sequence === instrumentReadSequence) instrumentLoading.value = false }
}
function schedulePoll() {
  stopPolling()
  if (disposed || !tradingAllowed.value || document.visibilityState === 'hidden') return
  const normalSeconds = Math.max(3, Number(liveState.value.pollSeconds) || 5)
  const delaySeconds = stateFailures ? Math.min(60, Math.max(15, normalSeconds) * 2 ** Math.min(stateFailures - 1, 3)) : normalSeconds
  pollTimer = window.setTimeout(() => { void loadState() }, delaySeconds * 1000)
}
async function loadTemplates() {
  metadataController?.abort()
  metadataController = new AbortController()
  templateLoading.value = true
  templateError.value = ''
  try {
    const response = await api.get('/quant/templates', { signal: metadataController.signal })
    if (disposed) return
    templates.value = Array.isArray(response.data?.templates) ? response.data.templates.filter(item => allowedQuantBars(item).length > 0).map(item => ({ ...item, parameters: (item.parameters || []).map(parameter => ({ ...parameter, label: quantLiveParameterLabel(item.id, parameter) })) })) : []
    engine.value = response.data?.engine || null
    if (!templates.value.length) throw new Error('暂未读取到策略模板，请重试。')
    if (!template.value) selectedId.value = templates.value[0].id
  } catch (error) {
    if (!disposed && error?.code !== 'ERR_CANCELED') templateError.value = readableError(error, '策略模板暂未读取成功，请重试。')
  } finally { if (!disposed) templateLoading.value = false }
}
async function loadState() {
  stopPolling()
  stateController?.abort()
  const sequence = ++readSequence
  if (!tradingAllowed.value) {
    liveState.value = { sessions: [], exchange: null, connection: null, instruments: [], pollSeconds: 5 }
    stateAttempted.value = true
    stateLoading.value = false
    stateError.value = ''
    return
  }
  stateController = new AbortController()
  stateLoading.value = true
  try {
    const response = await api.get('/quant/live/state', { headers: paperAccountHeaders(), signal: stateController.signal, timeout: 30000 })
    if (disposed || sequence !== readSequence) return
    if (!Array.isArray(response.data?.sessions) || !response.data?.connection) throw new Error('实时策略状态响应不完整，请重试连接。')
    liveState.value = response.data
    // Existing state responses already contain validated contract metadata.
    if (instruments.value.some(item => item.instId === form.instId)) instrumentError.value = ''
    stateError.value = ''
    stateFailures = connection.value.configured && !connection.value.connected ? Math.min(stateFailures + 1, 4) : 0
    if (!sessions.value.some(item => item.sessionId === selectedSessionId.value)) selectedSessionId.value = activeSessions.value[0]?.sessionId || sessions.value[0]?.sessionId || ''
  } catch (error) {
    if (!disposed && sequence === readSequence && error?.code !== 'ERR_CANCELED') {
      if (error?.response?.status === 403) liveState.value = { sessions: [], exchange: null, connection: null, instruments: [], pollSeconds: 5 }
      stateFailures = Math.min(stateFailures + 1, 4)
      stateError.value = readableError(error, '模拟盘状态暂未更新，请重试连接。')
    }
  } finally {
    if (!disposed && sequence === readSequence) { stateAttempted.value = true; stateLoading.value = false; schedulePoll() }
  }
}
async function startStrategy() {
  if (!canStart.value) return
  const payload = quantLivePayload(template.value, form, parameters, instrument.value)
  starting.value = true
  actionError.value = ''
  feedback.value = ''
  try {
    const response = await api.post('/quant/live/sessions', payload, { headers: paperAccountHeaders(), timeout: 180000 })
    if (disposed) return
    selectedSessionId.value = response.data.sessionId
    feedback.value = '策略已启动，委托与成交将同步到 OKX 模拟盘。'
    activeTab.value = 'logs'
    await loadState()
  } catch (error) {
    if (!disposed) {
      actionError.value = readableError(error, '策略启动未确认，请先刷新运行列表，确认状态后重试。')
      if (error?.response?.status === 409) await loadState()
    }
  }
  finally { if (!disposed) starting.value = false }
}
async function confirmFlatPosition() {
  if (!tradingAllowed.value || !setupReconciliation.value.canConfirmFlat || confirmingFlat.value || starting.value || stoppingId.value) return
  const symbol = form.instId
  confirmingFlat.value = true
  actionError.value = ''
  feedback.value = ''
  try {
    const response = await api.post(`/quant/live/reconciliation/${encodeURIComponent(symbol)}/confirm-flat`, {}, { headers: paperAccountHeaders(), timeout: 30000 })
    if (disposed) return
    feedback.value = response.data?.message || `${symbol} 已确认空仓，历史成交已归档。`
    await loadState()
  } catch (error) {
    if (!disposed) {
      actionError.value = readableError(error, '空仓确认未完成，请刷新后核对仓位与挂单。')
      await loadState()
    }
  } finally { if (!disposed) confirmingFlat.value = false }
}
async function stopStrategy(current) {
  if (!tradingAllowed.value || !current || stoppingId.value || starting.value || confirmingFlat.value || !activeLiveSession(current)) return
  stoppingId.value = current.sessionId
  actionError.value = ''
  feedback.value = ''
  try {
    const response = await api.post(`/quant/live/sessions/${encodeURIComponent(current.sessionId)}/stop`, {}, { headers: paperAccountHeaders(), timeout: 60000 })
    if (disposed) return
    if (response.data?.sessionId === current.sessionId) {
      liveState.value = {
        ...liveState.value,
        sessions: sessions.value.map(item => item.sessionId === current.sessionId ? { ...item, ...response.data } : item),
      }
    }
    feedback.value = '已提交停止，策略挂单与保护单将撤销，已成交持仓保留。'
    await loadState()
  } catch (error) { if (!disposed) actionError.value = readableError(error, '停止操作未确认，请刷新状态后重试。') }
  finally { if (!disposed) stoppingId.value = '' }
}
function onVisibilityChange() {
  if (document.visibilityState === 'hidden') { stopPolling(); stateController?.abort() }
  else void loadState()
}
onMounted(() => { void loadTemplates(); void loadState(); document.addEventListener('visibilitychange', onVisibilityChange) })
onBeforeUnmount(() => { disposed = true; stopPolling(); metadataController?.abort(); instrumentController?.abort(); stateController?.abort(); document.removeEventListener('visibilitychange', onVisibilityChange) })
</script>

<template>
  <div class="quant-page quant-live-page page-stack">
    <header class="terminal-page-head quant-page-head">
      <div><h1>量化策略</h1></div>
      <div class="quant-live-heading-actions"><RouterLink class="outline-action" :to="{ name: 'market-research', query: { instId: form.instId, bar: form.bar } }"><AppIcon name="chart" />市场研究</RouterLink><span :class="['quant-connection-badge', { connected: accountSnapshotFresh }]"><i></i>OKX 模拟盘 · 实时交易</span><button class="outline-action" type="button" :disabled="!tradingAllowed || stateLoading || instrumentLoading" @click="retryConnection"><AppIcon name="wallet" />{{ connectionActionLabel }}</button></div>
    </header>

    <div v-if="stateError" class="quant-notice quant-error" role="alert"><AppIcon name="help" /><span>{{ stateError }}</span><button class="text-action" :disabled="stateLoading" @click="retryConnection">重新读取</button></div>
    <section v-if="!connection.configured || !connection.connected || !netMode" class="panel quant-connection-panel" aria-label="模拟盘连接">
      <div class="quant-connection-heading"><span class="quant-connection-icon"><AppIcon name="wallet" /></span><div><h2>{{ connectionPanelTitle }}</h2><p>{{ connectionPanelDescription }}</p></div><button v-if="tradingAllowed" type="button" class="text-action" :aria-expanded="setupOpen" @click="setupOpen = !setupOpen">{{ setupOpen ? '收起配置步骤' : '查看配置步骤' }}<AppIcon :name="setupOpen ? 'arrowUp' : 'arrowDown'" /></button></div>
      <div v-if="tradingAllowed && setupOpen" class="quant-setup-steps"><p>在 OKX 的「模拟交易」中创建 API，授予读取和交易权限，并将以下变量写入项目本地的 <code>.env</code> 文件：</p><pre>OKX_DEMO_API_KEY=你的模拟盘 API Key
OKX_DEMO_SECRET_KEY=你的模拟盘 Secret Key
OKX_DEMO_PASSPHRASE=你的模拟盘 Passphrase</pre><p>保存后在项目目录执行：</p><pre>{{ setupCommand }}</pre><p>然后点击「重试连接」。账户持仓模式选择「单向持仓（net）」。密钥只保存在服务端本地配置。</p></div>
    </section>

    <section class="quant-metrics panel" aria-label="OKX 模拟账户概况">
      <div class="quant-metric"><span>账户权益 <small>USDT</small></span><strong>{{ accountSnapshotFresh ? format(account?.equity) : '—' }}</strong><small>OKX 模拟盘账户</small></div>
      <div class="quant-metric"><span>可用资金 <small>USDT</small></span><strong>{{ accountSnapshotFresh ? format(account?.available) : '—' }}</strong><small>冻结 {{ accountSnapshotFresh ? format(account?.frozen) : '—' }}</small></div>
      <div class="quant-metric"><span>浮动盈亏 <small>USDT</small></span><strong :class="tone(accountSnapshotFresh ? account?.unrealizedPnl : null)">{{ accountSnapshotFresh ? signed(account?.unrealizedPnl) : '—' }}</strong><small>{{ accountSnapshotFresh ? `${positions.length} 个持仓品种` : '等待账户连接' }}</small></div>
      <div class="quant-metric"><span>活动策略实例</span><strong>{{ activeSessions.length }}<small>个</small></strong><small>待核对时暂停新交易</small></div>
    </section>

    <QuantIncomePanel :connected="tradingAllowed && accountSnapshotFresh" />
    <div v-if="templateError" class="quant-notice quant-error" role="alert"><AppIcon name="help" /><span>{{ templateError }}</span><button class="text-action" :disabled="templateLoading" @click="loadTemplates">重新读取模板</button></div>
    <div class="quant-workbench">
      <form class="panel quant-settings" @submit.prevent="startStrategy" :aria-busy="starting">
        <fieldset :disabled="starting || templateLoading || Boolean(templateError)">
          <div class="quant-setting-heading"><div><h2>创建实时策略</h2></div><span class="quant-template-count">{{ templates.length || '—' }} 个模板</span></div>
          <div v-if="templateLoading" class="quant-template-loading" role="status">正在读取策略模板…</div>
          <div v-else class="quant-template-selector"><select v-model="selectedId" class="quant-template-picker" aria-label="策略模板"><optgroup v-for="group in templateGroups" :key="group.label" :label="group.label"><option v-for="item in group.templates" :key="item.id" :value="item.id">{{ item.name }}{{ item.origin === 'coinscope' ? ' · 自定义' : '' }}</option></optgroup></select><div v-if="template" class="quant-selected-rule"><span class="quant-selected-icon"><AppIcon :name="template.id === 'test-strategy' ? 'settings' : 'command'" /></span><span><strong>{{ template.name }}</strong><small>{{ quantTemplateOrigin(template) }}{{ template.priority ? ` · ${template.priority}` : '' }}</small></span></div></div>
          <p v-if="template" class="quant-template-description">{{ template.description }}</p>
          <a v-if="quantSourceUrl(template?.sourceUrl)" :href="quantSourceUrl(template.sourceUrl)" target="_blank" rel="noopener noreferrer" class="quant-template-source">查看原版策略源码<AppIcon name="external" /></a>

          <div class="quant-section-label">交易品种与数量</div>
          <div class="quant-fields quant-fields-two"><label class="quant-field"><span>模拟永续合约</span><select v-model="form.instId" aria-label="模拟永续合约" :disabled="!instrumentOptions.length"><option disabled value="">请选择自选合约</option><option v-for="item in instrumentOptions" :key="item.instId" :value="item.instId">{{ item.label }}</option></select></label><label class="quant-field"><span>信号 K 线周期</span><select v-model="form.bar"><option v-for="bar in bars" :key="bar.value" :value="bar.value">{{ bar.label }}</option></select></label></div>
          <p v-if="instrumentOptionsStatus" role="status">{{ instrumentOptionsStatus }} <button v-if="instrumentOptionsUnavailable" type="button" class="outline-action" @click="retryInstruments">重试</button><RouterLink v-else-if="!market.watchlistSyncing && !instrumentOptions.length" :to="{ name: 'watchlist' }">管理自选</RouterLink></p>
          <p class="quant-field-hint">自选现货对应到永续候选；确认该合约实际存在、数量规格及模拟盘交易条件后才能启动。</p>
          <p class="quant-field-hint">同合约可运行多个实例，各实例分别记录委托和策略持仓；交易所单向账户展示合并净仓。</p>
          <label class="quant-field quant-full-field"><span>每策略单位金额<small>名义交易金额</small></span><div class="quant-input-unit"><input v-model="form.unitNotionalUsdt" aria-label="每策略单位金额（USDT）" type="number" min="0.00000001" max="100000000" step="any" required /><span>USDT</span></div></label>
          <p class="quant-field-hint">启动时按最新价格折算合约张数，并按数量步长向下取整；不足最小委托会拒绝启动。实际委托张数 = 策略信号数量 × 折算单位张数，价格变化后金额也会变化。此金额不是保证金，不会改变杠杆。<span v-if="instrument?.ctVal">每张合约代表 {{ quantity(instrument.ctVal) }} {{ instrument.ctValCcy }}。</span></p>
          <dl class="quant-contract-spec"><div><dt>最小委托</dt><dd>{{ quantity(instrument?.minSz) }} 张</dd></div><div><dt>数量步长</dt><dd>{{ quantity(instrument?.lotSz) }} 张</dd></div><div><dt>价格步长</dt><dd>{{ quantity(instrument?.tickSz) }} USDT</dd></div></dl>

          <div class="quant-section-label quant-section-actions"><span>策略参数</span><button type="button" @click="restoreParameters">恢复默认</button></div>
          <div class="quant-fields quant-fields-two"><label v-for="parameter in parameterGroups.strategy" :key="parameter.key" class="quant-field"><span>{{ quantLiveParameterLabel(template.id, parameter) }}</span><span v-if="parameter.type === 'boolean'" class="quant-toggle-control"><input v-model="parameters[parameter.key]" type="checkbox" role="switch" :aria-label="parameter.label" /><span class="quant-switch" aria-hidden="true"><i></i></span><small>{{ parameters[parameter.key] ? '开启' : '关闭' }}</small></span><input v-else v-model="parameters[parameter.key]" type="number" :min="parameter.min" :max="parameter.max" :step="parameter.type === 'integer' ? 1 : 'any'" required /></label></div>
          <template v-if="parameterGroups.risk.length"><div class="quant-section-label">波动率与仓位控制</div><div class="quant-fields quant-fields-two"><label v-for="parameter in parameterGroups.risk" :key="parameter.key" class="quant-field"><span>{{ quantLiveParameterLabel(template.id, parameter) }}</span><input v-model="parameters[parameter.key]" type="number" :min="parameter.min" :max="parameter.max" :step="parameter.type === 'integer' ? 1 : 'any'" required /></label></div><p class="quant-field-hint">目标波动率按年化百分比填写；0 关闭缩放。仓位按相对策略单位缩放，并受最大单位数与合约数量规格限制。</p></template>
          <p v-if="template?.parameters?.some(item => item.key === 'fixed_size')" class="quant-field-hint">「每次交易单位数」在委托时按上方合约张数换算。</p>
          <p class="quant-field-hint quant-warmup-note">启动时先用已收盘历史 K 线预热；预热不下单，随后按实时信号交易。</p>
          <p class="quant-field-hint">开仓、平仓和条件触发后的委托均使用限价只挂单（Maker）。</p>
        </fieldset>
        <div v-if="setupReconciliation.status === 'EXTERNAL_CHANGE'" class="quant-reconciliation-notice" role="status">
          <strong>{{ setupReconciliation.externalFlat ? '当前合约已空仓，历史账本待确认' : '当前合约持仓待核对' }}</strong>
          <p>账户合约净仓 {{ quantity(setupReconciliation.actualNetContracts) }} 张，账户策略账本合计 {{ quantity(setupReconciliation.managedNetContracts) }} 张。</p>
          <template v-if="setupReconciliation.canConfirmFlat">
            <p>确认后会保留历史成交，并以当前空仓作为新策略的起点。</p>
            <button class="outline-action" type="button" :disabled="confirmingFlat || starting || Boolean(stoppingId)" @click="confirmFlatPosition">{{ confirmingFlat ? '正在确认…' : '确认空仓并归档旧账本' }}</button>
          </template>
          <p v-else-if="setupReconciliation.externalFlat && setupHasActiveSessions">请先停止此合约的活动实例，等待挂单核对完成。</p>
          <p v-else>{{ setupReconciliation.message }}</p>
        </div>
        <div class="quant-run-action"><p v-if="connectionHint" class="quant-start-hint" role="status">{{ connectionHint }}</p><p v-else-if="validation" class="quant-validation" role="status">{{ validation }}</p><button class="primary-action quant-run-button" type="submit" :disabled="!canStart"><AppIcon :name="starting ? 'clock' : 'command'" />{{ starting ? '正在启动…' : '启动实时策略' }}<AppIcon v-if="!starting" name="arrowRight" /></button><p class="quant-run-note">OKX 模拟盘 · 单向持仓 · 逐仓 · 限价只挂单（Maker）</p></div>
      </form>

      <section class="quant-results" aria-label="实时策略运行">
        <div v-if="actionError" class="quant-notice quant-error" role="alert"><AppIcon name="help" /><span>{{ actionError }}</span></div>
        <div v-else-if="feedback" class="quant-notice quant-progress" role="status"><AppIcon name="command" /><span>{{ feedback }}</span><button class="text-action" aria-label="关闭操作提示" @click="feedback = ''"><AppIcon name="close" /></button></div>
        <QuantRobustnessPanel :template="template" :form="form" :parameters="parameters" :instrument="instrument" />
        <section class="panel quant-session-panel">
          <div class="quant-live-section-heading"><div><h2>{{ activeSessions.length ? `${activeSessions.length} 个活动策略实例` : '等待策略启动' }}</h2></div><span class="quant-update-note">{{ stateLoading ? '正在更新…' : `每 ${liveState.pollSeconds || 5} 秒同步` }}</span></div>
          <div v-if="!sessions.length" class="quant-session-empty"><p>暂无策略实例。</p></div>
          <div v-else class="quant-session-list"><button v-for="item in sessions" :key="item.sessionId" type="button" :class="['quant-session-item', { selected: selectedSessionId === item.sessionId }]" :aria-pressed="selectedSessionId === item.sessionId" :aria-label="instanceActionLabel('选择', item)" @click="selectedSessionId = item.sessionId"><span><strong>{{ item.strategyName }}</strong><small>{{ item.instId }} · {{ barLabel(item.bar) }}</small><small :title="item.sessionId">实例 {{ shortSessionId(item.sessionId) }}</small></span><span :class="['quant-session-status', `status-${sessionDisplayStatus(item).className}`]"><i></i>{{ sessionDisplayStatus(item).label }}</span></button></div>
        </section>

        <section v-if="session" class="panel quant-runtime-panel">
          <div class="quant-runtime-heading"><div><h3>{{ session.strategyName }}</h3><p>{{ session.instId }}<span>{{ barLabel(session.bar) }}</span><span :title="session.sessionId">实例 {{ shortSessionId(session.sessionId) }}</span></p></div><button v-if="activeLiveSession(session)" type="button" class="quant-stop-button" :aria-label="instanceActionLabel('停止', session)" :disabled="Boolean(stoppingId) || starting" @click="stopStrategy(session)"><AppIcon name="close" />{{ stoppingId === session.sessionId || session.status === 'STOPPING' ? '正在停止…' : '停止策略' }}</button><span v-else :class="['quant-session-status', `status-${String(session.status).toLowerCase()}`]">{{ liveStatusLabels[session.status] || session.status }}</span></div>
          <p :class="['quant-runtime-message', { negative: ['ERROR', 'FAILED'].includes(session.status) }]" role="status">{{ session.message || (session.status === 'RUNNING' ? '正在接收实时行情，等待策略交易信号。' : '策略状态已同步。') }}</p>
          <div v-if="reconciliation.status !== 'MATCHED'" :class="['quant-reconciliation-notice', { unavailable: reconciliation.status === 'UNAVAILABLE' }]" role="status"><strong>{{ reconciliation.externalFlat ? '交易所已显示空仓' : reconciliation.status === 'EXTERNAL_CHANGE' ? '账户持仓待核对' : '账户持仓等待更新' }}</strong><p>{{ reconciliation.message }}</p><p v-if="reconciliation.status === 'EXTERNAL_CHANGE'">策略账本保留历史成交归属，账本数字不代表当前交易所持仓。</p></div>
          <dl class="quant-runtime-data"><div><dt>账户合约净仓</dt><dd>{{ quantity(reconciliation.actualNetContracts) }} <small>张</small></dd></div><div><dt>本策略管理仓位</dt><dd>{{ quantity(reconciliation.sessionManagedNetContracts) }} <small>张</small></dd></div><div><dt>策略账本持仓（历史）</dt><dd>{{ quantity(session.positionUnits) }} <small>单位</small></dd></div><div><dt>持仓核对时间</dt><dd>{{ dateTime(reconciliation.checkedAt) }}</dd></div><div><dt>最新收盘 K 线</dt><dd>{{ dateTime(session.lastBarTime) }}</dd></div><div><dt>最新实时报价</dt><dd>{{ dateTime(session.lastTickTime) }}</dd></div><div><dt>折算每策略单位</dt><dd>{{ quantity(session.unitVolume) }} <small>张</small></dd></div><div><dt>策略委托</dt><dd>{{ sessionOrders.length }} <small>笔</small></dd></div><div><dt>开始时间</dt><dd>{{ dateTime(session.createdAt) }}</dd></div></dl>
          <div v-if="waitingStops.length" class="quant-trigger-orders"><h4>等待触发委托 <span>{{ waitingStops.length }} 笔</span></h4><ul><li v-for="order in waitingStops" :key="order.stopId"><span :class="order.direction === 'LONG' ? 'positive' : 'negative'">{{ order.direction === 'LONG' ? '买入' : '卖出' }}</span><span>触发价 {{ quantity(order.price) }} USDT</span><span>{{ quantity(order.volume) }} 张</span></li></ul><p>行情触及触发价后提交限价挂单，委托可能因价格变动未成交。</p></div>
          <p class="quant-stop-note">停止策略会撤销本策略的挂单与保护单，保留已成交持仓。持仓可在 OKX 模拟盘管理。</p>
        </section>

        <section v-if="session" class="panel quant-records">
          <div class="quant-records-heading"><div role="tablist" aria-label="实时策略明细" class="quant-tabs"><button v-for="tab in [{ id: 'orders', label: '策略委托', count: sessionOrders.length }, { id: 'trades', label: '策略成交', count: sessionTrades.length }, { id: 'logs', label: '运行日志' }, { id: 'variables', label: '当前信号' }]" :id="`live-${tab.id}-tab`" :key="tab.id" type="button" role="tab" :aria-selected="activeTab === tab.id" aria-controls="live-records-panel" :class="{ active: activeTab === tab.id }" @click="activeTab = tab.id">{{ tab.label }}<span v-if="tab.count != null">{{ tab.count }}</span></button></div></div>
          <div id="live-records-panel" role="tabpanel" :aria-labelledby="`live-${activeTab}-tab`">
            <template v-if="activeTab === 'orders' || activeTab === 'trades'"><div v-if="records.length" class="quant-table-scroll"><table class="quant-table"><thead><tr><th>时间</th><th>方向</th><th>价格 · USDT</th><th>数量 · 张</th><th>{{ activeTab === 'orders' ? '状态' : '费用' }}</th></tr></thead><tbody><tr v-for="record in visibleRecords" :key="record.orderId + (record.tradeId || '')"><td>{{ dateTime(activeTab === 'orders' ? record.createdAt : record.datetime) }}</td><td><span :class="['quant-trade-action', record.direction === 'LONG' ? 'buy' : 'sell']">{{ record.direction === 'LONG' ? '买入' : '卖出' }}</span></td><td>{{ activeTab === 'orders' && record.type === 'MARKET' ? '市价' : quantity(record.price) }}<small v-if="activeTab === 'orders'" class="quant-order-filled">{{ record.postOnly ? '只挂单（Maker）' : record.type === 'MARKET' ? '市价' : '普通限价' }}</small></td><td>{{ quantity(record.volume) }}<small v-if="activeTab === 'orders'" class="quant-order-filled">已成交 {{ quantity(record.traded) }}</small></td><td>{{ activeTab === 'orders' ? liveOrderStatusLabels[record.status] || record.status : `${quantity(record.fee)} ${record.feeCcy || ''}` }}</td></tr></tbody></table></div><div v-else class="quant-no-trades"><AppIcon name="command" /><strong>{{ activeTab === 'orders' ? '策略尚未提交委托' : '策略尚未产生成交' }}</strong><span>{{ activeTab === 'orders' ? '收到交易信号后，委托会同步到 OKX 模拟盘。' : '成交后，这里会显示实际价格、合约张数和费用。' }}</span></div><div v-if="records.length" class="quant-table-pagination"><span>第 {{ recordPage }} / {{ pages }} 页 · 每页 12 笔</span><div><button type="button" aria-label="上一页记录" :disabled="recordPage <= 1" @click="recordPage--"><AppIcon name="arrowLeft" /></button><button type="button" aria-label="下一页记录" :disabled="recordPage >= pages" @click="recordPage++"><AppIcon name="arrowRight" /></button></div></div></template>
            <div v-else-if="activeTab === 'logs'" class="quant-result-logs"><p v-if="!sessionLogs.length" class="quant-log-empty">启动和行情处理日志会显示在这里。</p><ol v-else aria-label="实时策略日志"><li v-for="(line, index) in sessionLogs" :key="index"><span class="quant-log-line-number" aria-hidden="true">{{ sessionLogs.length - index }}</span><span>{{ liveLogText(line) }}</span></li></ol></div>
            <dl v-else-if="sessionVariables.length" class="quant-result-settings"><div v-for="[key, value] in sessionVariables" :key="key"><dt>{{ quantLiveVariableLabel(key) }}</dt><dd>{{ typeof value === 'boolean' ? value ? '是' : '否' : typeof value === 'number' ? quantity(value) : value }}</dd></div></dl><div v-else class="quant-no-trades"><strong>等待策略信号更新</strong><span>策略完成预热后，会显示当前计算值。</span></div>
          </div>
        </section>

        <section class="panel quant-position-panel"><div class="quant-live-section-heading"><div><h2>账户持仓</h2></div><span class="quant-update-note">{{ accountSnapshotFresh ? `${positions.length} 个品种` : '等待连接' }}</span></div><div v-if="accountSnapshotFresh && positions.length" class="quant-table-scroll"><table class="quant-table"><thead><tr><th>合约</th><th>保证金模式</th><th>方向</th><th>数量 · 张</th><th>持仓均价</th><th>浮动盈亏 · USDT</th></tr></thead><tbody><tr v-for="position in positions" :key="position.instId + ':' + position.marginMode + ':' + position.posSide"><td>{{ position.instId }}</td><td>{{ position.marginMode === 'isolated' ? '逐仓' : position.marginMode === 'cross' ? '全仓' : '—' }}</td><td :class="Number(position.volume) > 0 ? 'positive' : 'negative'">{{ Number(position.volume) > 0 ? '多头' : '空头' }}</td><td>{{ quantity(Math.abs(Number(position.volume))) }}</td><td>{{ quantity(position.averagePrice) }}</td><td :class="tone(position.unrealizedPnl)">{{ signed(position.unrealizedPnl) }}</td></tr></tbody></table></div><div v-else class="quant-no-trades"><AppIcon name="wallet" /><strong>{{ accountSnapshotFresh ? '当前没有合约持仓' : '连接后显示模拟盘持仓' }}</strong><span>{{ accountSnapshotFresh ? '这里显示 OKX 账户的实际净仓，包含手动调整。' : '这里读取 OKX 模拟账户的实际资金与仓位。' }}</span></div></section>
      </section>
    </div>
  </div>
</template>

<style scoped src="./QuantStrategiesView.css"></style>
