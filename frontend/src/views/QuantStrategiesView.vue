<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '../components/AppIcon.vue'
import BtcBreakoutEvents from '../components/BtcBreakoutEvents.vue'
import QuantRobustnessPanel from '../components/QuantRobustnessPanel.vue'
import QuantIncomePanel from '../components/QuantIncomePanel.vue'
import api from '../utils/api'
import { paperAccountHeaders } from '../utils/paperAccount'
import { allowedQuantBars, quantBars, quantParameterGroups, quantSourceUrl, quantTemplateOrigin, quantTemplateParametersValidation, quantTemplateRetired } from '../utils/quantBacktest'
import { activeLiveSession, liveLogText, liveOrderStatusLabels, liveSessionDisplayStatus, liveStatusLabels, quantLeverageLimit, quantLiveParameterLabel, quantLivePayload, quantLiveReconciliation, quantLiveSignalVariables, quantLiveValidation, quantLiveVariableLabel } from '../utils/quantLive'
import { useMarketStore } from '../stores/market'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'
import { useStrategyResearch } from '../composables/useStrategyResearch'
import { getCurrentUser } from '../utils/authSession'
import { quantMarketLabels, quantPresetFitsMarket, quantPresetMarket, quantStrategyMarketLabel, quantTuningGroups, quantTuningParameters, quantTuningPreset } from '../utils/quantTuning.js'
import { quantSelectionQuery, readQuantSelection } from '../utils/quantSelection'

const route = useRoute()
const { real } = defineProps({ real: Boolean })
const venue = real ? '实盘' : '模拟盘'
const executionPath = real ? '/quant/real' : '/quant/live'
const operator = computed(() => getCurrentUser()?.canTrade === true)
const guest = computed(() => getCurrentUser()?.readOnly === true)
const tradingAllowed = computed(() => real ? operator.value && !guest.value : operator.value || getCurrentUser()?.canTradeDemo === true)
const requestedPreset = computed(() => tradingAllowed.value ? readQuantSelection(route.query) : null)
const presetImportError = ref('')
const templates = ref([])
const market = useMarketStore()
const sharedWatchlist = ref(null)
const sharedWatchlistSyncing = ref(false)
const demoFavourites = {
  get watchlist() { return guest.value && sharedWatchlist.value ? sharedWatchlist.value : market.watchlist },
  get watchlistSyncing() { return guest.value ? sharedWatchlistSyncing.value : market.watchlistSyncing },
  get readOnly() { return guest.value },
}
const engine = ref(null)
const selectedId = ref('adx-regime')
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
const form = reactive({ instId: '', bar: '15m', unitNotionalUsdt: real ? '' : 100, leverage: '' })
const parameters = reactive({})
const marketMode = ref('auto')
const parameterOverride = ref('')
const instrumentMetadata = ref({})
const instrumentError = ref('')
const instrumentLoading = ref(false)
const currentLeverage = ref(null)
const leverageLoading = ref(false)
const leverageError = ref(false)
const template = computed(() => templates.value.find(item => item.id === selectedId.value))
const retiredSelection = computed(() => quantTemplateRetired(template.value, form.instId, form.bar))
const selectableTemplates = computed(() => templates.value.filter(item => !quantTemplateRetired(item, form.instId, form.bar)))
const parameterGroups = computed(() => quantParameterGroups(template.value))
const bars = computed(() => allowedQuantBars(template.value))
const tuningPreset = computed(() => quantTuningPreset(form.instId, form.bar))
const { data: marketResearch, loading: marketLoading, error: marketError } = useStrategyResearch(() => ({
  instId: tuningPreset.value && marketMode.value === 'auto' ? form.instId : '',
  bar: form.bar,
}), { refreshOnClose: true })
const observedAdx = computed(() => marketResearch.value?.regime?.adx)
const detectedMarket = computed(() => quantPresetMarket(tuningPreset.value, observedAdx.value))
const selectedMarket = computed(() => marketMode.value === 'auto' ? detectedMarket.value : marketMode.value)
const templateGroups = computed(() => quantTuningGroups(selectableTemplates.value, selectedMarket.value))
const tuningTemplate = computed(() => selectedId.value === 'double-ma'
  ? templates.value.find(item => item.id === 'ema-cross') : template.value)
const tuningParameters = computed(() => quantTuningParameters(tuningPreset.value, tuningTemplate.value, form.bar))
const marketMatchesTemplate = computed(() => quantPresetFitsMarket(selectedId.value, selectedMarket.value))
const matchingPreset = computed(() => marketMatchesTemplate.value
  ? quantTuningParameters(tuningPreset.value, template.value, form.bar) : null)
const presetStatus = computed(() => {
  if (parameterOverride.value === 'edited') return '正在使用手动调整的参数。'
  if (parameterOverride.value === 'research') return `已填入本次复测参数，核对参数和仓位后可手动启动${venue}策略。`
  if (parameterOverride.value === 'preset') return '已手动填入合约周期预设。'
  if (matchingPreset.value) return selectedMarket.value === 'unknown'
    ? '已填入合约周期预设，等待识别行情。'
    : `已应用${quantMarketLabels[selectedMarket.value]}预设。`
  if (!marketMatchesTemplate.value) return `当前模板主要用于${quantStrategyMarketLabel(selectedId.value)}，表单使用模板默认值。`
  return '当前模板使用原始参数。'
})
const instruments = computed(() => liveState.value.instruments || [])
const instrument = computed(() => instrumentMetadata.value[form.instId] || instruments.value.find(item => item.instId === form.instId))
const { options: instrumentOptions, status: instrumentOptionsStatus, unavailable: instrumentOptionsUnavailable, retry: retryInstruments } = useWatchlistPerpetuals(demoFavourites)
const setupInstrumentOptions = computed(() => {
  const ids = instrumentOptions.value
  const candidate = requestedPreset.value
  return candidate && !ids.some(item => item.instId === candidate.instId)
    ? [...ids, { instId: candidate.instId, label: `${candidate.instId} · 复测合约` }] : ids
})
const selectionIsWatched = computed(() => setupInstrumentOptions.value.some(item => item.instId === form.instId))
const broker = computed(() => liveState.value.exchange || liveState.value.broker || {})
const connection = computed(() => liveState.value.connection || broker.value.connection || {})
const accountSnapshotFresh = computed(() => connection.value.connected === true && !stateError.value
  && (!real || connection.value.environment === 'REAL'))
const account = computed(() => broker.value.account)
const positions = computed(() => accountSnapshotFresh.value ? (broker.value.positions || []).filter(position => Number(position.volume) !== 0) : [])
const sessions = computed(() => liveState.value.sessions || [])
const activeSessions = computed(() => sessions.value.filter(activeLiveSession))
const session = computed(() => sessions.value.find(item => item.sessionId === selectedSessionId.value))
const reconciliation = computed(() => quantLiveReconciliation(session.value, accountSnapshotFresh.value))
const setupReconciliation = computed(() => quantLiveReconciliation(
  sessions.value.find(item => item.instId === form.instId), accountSnapshotFresh.value,
))
const setupUsesSameSlot = item => item.instId === form.instId
  && (real || item.templateId === selectedId.value && item.bar === form.bar)
const setupHasActiveSessions = computed(() => activeSessions.value.some(setupUsesSameSlot))
const setupHasManagedPosition = computed(() => sessions.value.some(item =>
  setupUsesSameSlot(item) && Number(item.reconciliation?.sessionManagedNetContracts || 0) !== 0,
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
const validation = computed(() => real && !form.leverage ? '请填写逐仓杠杆。'
  : !selectionIsWatched.value ? instrumentOptionsStatus.value || '请选择一个自选永续合约。'
  : instrumentError.value || (instrumentLoading.value ? '正在确认所选永续合约规格…' : quantLiveValidation(template.value, form, parameters, instrument.value, currentLeverage.value)))
const netMode = computed(() => connection.value.posMode === 'net_mode' || connection.value.posMode === 'net')
const connectionHint = computed(() => {
  if (!tradingAllowed.value) return `当前账户没有${venue}交易权限。行情研究和策略验证仍可使用。`
  if (stateError.value) return '账户状态暂未更新，请重试连接后启动。'
  if (!connection.value.configured) return `先连接 OKX ${venue}，账户就绪后即可启动策略。`
  if (!accountSnapshotFresh.value) return connection.value.message || `${venue}尚未连接，请检查服务端配置后重试。`
  if (real && !connection.value.tradePermission) return '实盘 API 缺少交易权限。'
  if (real ? String(connection.value.acctLv) !== '2' : connection.value.acctLv && !['2', '3'].includes(connection.value.acctLv)) return `请在 OKX ${venue}选择支持逐仓永续的账户模式。`
  if (!netMode.value) return `账户需使用单向持仓模式（net），请在 OKX ${venue}调整后重试连接。`
  if (setupHasActiveSessions.value) return real ? '该合约已有运行中的策略。' : '该合约和周期已有同一模板的模拟实例。'
  if (setupHasManagedPosition.value && setupReconciliation.value.status === 'MATCHED') return '所选策略还有未平的留仓。'
  return ''
})
const connectionActionLabel = computed(() => !tradingAllowed.value ? '无交易权限' : stateLoading.value
  ? stateAttempted.value ? '正在刷新…' : '连接中…'
  : instrumentLoading.value ? '读取规格…' : guest.value ? '刷新模拟盘' : '重试连接')
const connectionPanelTitle = computed(() => {
  if (!tradingAllowed.value) return `当前账户没有${venue}交易权限`
  if (!stateAttempted.value && stateLoading.value) return `正在读取${venue}状态`
  if (typeof connection.value.configured !== 'boolean') return `${venue}连接状态尚未确认`
  return connection.value.configured ? connection.value.connected ? '请核对交易权限和持仓模式' : `等待 OKX ${venue}连接` : `连接你的 OKX ${venue}`
})
const connectionPanelDescription = computed(() => !tradingAllowed.value
  ? '行情研究和策略验证仍可使用；模拟盘由获授权的管理员管理。'
  : typeof connection.value.configured !== 'boolean'
  ? stateError.value || '正在确认账户连接状态；公开行情和策略稳健性验证可独立使用。'
  : connection.value.configured ? connectionHint.value
  : guest.value ? '请联系主账号配置共享模拟盘连接。' : `在服务端配置${venue} API，随后在这里读取账户并启动策略。`)
const canStart = computed(() => tradingAllowed.value && !starting.value && !stoppingId.value && !confirmingFlat.value && !templateLoading.value && !templateError.value && !presetImportError.value && !validation.value && !connectionHint.value && setupReconciliation.value.status !== 'EXTERNAL_CHANGE')
const setupCommand = 'docker compose up -d --force-recreate backend'
let disposed = false
let pollTimer
let stateController
let metadataController
let instrumentController
let leverageController
let sharedWatchlistController
let instrumentReadSequence = 0
let readSequence = 0
let stateFailures = 0

watch(template, current => {
  if (!current) return
  if (!allowedQuantBars(current).some(item => item.value === form.bar)) form.bar = allowedQuantBars(current)[0]?.value || '15m'
}, { flush: 'sync' })
watch([template, () => form.instId, () => form.bar, marketMode], () => {
  restoreParameters()
  actionError.value = ''
}, { flush: 'sync' })
watch([selectedId, () => form.instId, () => form.bar], () => { presetImportError.value = '' })
watch(selectedMarket, () => {
  if (!parameterOverride.value && !starting.value) restoreParameters()
})
watch([activeTab, selectedSessionId], () => { recordPage.value = 1 })
watch(pages, count => { if (recordPage.value > count) recordPage.value = count })
watch([instrumentOptions, requestedPreset], () => {
  const items = setupInstrumentOptions.value
  if (form.instId && !items.some(item => item.instId === form.instId)) form.instId = ''
}, { flush: 'sync' })
watch([requestedPreset, templateLoading], ([preset, loading]) => {
  presetImportError.value = ''
  if (preset && !loading && !templateError.value) applyResearchSelection(preset)
}, { immediate: true })
watch(() => form.instId, () => {
  actionError.value = ''
  form.leverage = ''
  void loadInstrument()
  void loadLeverage()
}, { immediate: true })
watch(tradingAllowed, () => { void loadState(); void loadLeverage() })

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
function restoreParameters() {
  for (const key of Object.keys(parameters)) delete parameters[key]
  for (const parameter of template.value?.parameters || []) parameters[parameter.key] = parameter.default
  Object.assign(parameters, matchingPreset.value)
  parameterOverride.value = ''
}
function markParametersEdited() { parameterOverride.value = 'edited' }
function applyTuningPreset() {
  const updates = tuningParameters.value
  if (!updates) return
  if (selectedId.value !== tuningTemplate.value.id) selectedId.value = tuningTemplate.value.id
  Object.assign(parameters, updates)
  parameterOverride.value = 'preset'
}
function applyResearchSelection(preset) {
  const target = templates.value.find(item => item.id === preset.templateId)
  if (quantTemplateRetired(target, preset.instId, preset.bar)) {
    presetImportError.value = '这组复测参数对应的 BTC 永续 4 小时策略已下架。'
    return
  }
  if (!target || !allowedQuantBars(target).some(bar => bar.value === preset.bar)
      || Object.keys(preset.parameters).some(key => !target.parameters.some(field => field.key === key))) {
    presetImportError.value = '复测参数与当前模板不匹配，请回到候选策略检查。'
    return
  }
  const values = Object.fromEntries(target.parameters.map(field =>
    [field.key, Object.hasOwn(preset.parameters, field.key) ? preset.parameters[field.key] : field.default]))
  const problem = quantTemplateParametersValidation(target, values)
  if (problem) { presetImportError.value = problem; return }
  selectedId.value = target.id
  form.instId = preset.instId
  form.bar = preset.bar
  restoreParameters()
  Object.assign(parameters, values)
  if (!real && preset.unitNotionalUsdt != null) form.unitNotionalUsdt = preset.unitNotionalUsdt
  parameterOverride.value = 'research'
  setupOpen.value = true
}
function candidateLink(selection) {
  return { name: 'quant-candidates', query: quantSelectionQuery(selection) }
}
function stopPolling() { window.clearTimeout(pollTimer); pollTimer = undefined }
function retryConnection() { retryInstruments(); void loadSharedWatchlist(); void loadInstrument(); void loadState(); void loadLeverage() }
async function loadSharedWatchlist() {
  if (!guest.value || !tradingAllowed.value) return
  sharedWatchlistController?.abort()
  sharedWatchlistController = new AbortController()
  const { signal } = sharedWatchlistController
  sharedWatchlistSyncing.value = true
  try {
    const { data } = await api.get('/quant/live/watchlist', { signal })
    if (!signal.aborted && Array.isArray(data)) sharedWatchlist.value = data
  } catch { /* Keep the last available instrument list. */ }
  finally { if (!signal.aborted) sharedWatchlistSyncing.value = false }
}
async function loadLeverage() {
  leverageController?.abort()
  currentLeverage.value = null
  leverageLoading.value = false
  leverageError.value = false
  const id = form.instId
  if (real || disposed || !id || !tradingAllowed.value) return
  const controller = new AbortController()
  leverageController = controller
  leverageLoading.value = true
  try {
    const { data } = await api.get(`/quant/live/leverage/${encodeURIComponent(id)}`, { headers: paperAccountHeaders(), signal: controller.signal })
    if (controller.signal.aborted) return
    if (data?.instId !== id || !Number.isFinite(data.leverage) || data.leverage < 1) throw new Error('Invalid leverage response')
    currentLeverage.value = data.leverage
  } catch {
    if (!controller.signal.aborted) leverageError.value = true
  } finally {
    if (!controller.signal.aborted) leverageLoading.value = false
  }
}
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
    const catalog = Array.isArray(response.data?.templates) ? response.data.templates : []
    templates.value = catalog
      .filter(item => allowedQuantBars(item).length > 0 && (!real || (!item.paperOnly && item.id !== 'test-strategy')))
      .map(item => ({ ...item, parameters: (item.parameters || []).map(parameter => ({ ...parameter, label: quantLiveParameterLabel(item.id, parameter) })) }))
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
    const response = await api.get(`${executionPath}/state`, { headers: paperAccountHeaders(), signal: stateController.signal, timeout: real ? 90000 : 30000 })
    if (disposed || sequence !== readSequence) return
    if (!Array.isArray(response.data?.sessions) || !response.data?.connection || (real && response.data.connection.environment !== 'REAL')) throw new Error('实时策略状态响应不完整，请重试连接。')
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
      stateError.value = readableError(error, `${venue}状态暂未更新，请重试连接。`)
    }
  } finally {
    if (!disposed && sequence === readSequence) { stateAttempted.value = true; stateLoading.value = false; schedulePoll() }
  }
}
async function startStrategy() {
  if (!canStart.value) return
  const payload = quantLivePayload(template.value, form, parameters, instrument.value)
  if (real && !window.confirm(`启动 ${payload.instId} 实盘策略「${template.value.name}」？周期 ${barLabel(payload.bar)}，单位名义金额 ${payload.unitNotionalUsdt} USDT，逐仓 ${payload.leverage} 倍。`)) return
  if (real) payload.confirmReal = true
  starting.value = true
  actionError.value = ''
  feedback.value = ''
  try {
    const response = await api.post(`${executionPath}/sessions`, payload, { headers: paperAccountHeaders(), timeout: 180000 })
    if (disposed) return
    selectedSessionId.value = response.data.sessionId
    feedback.value = payload.leverage == null ? `策略已启动，委托与成交将同步到 OKX ${venue}。`
      : `策略已启动，OKX 已确认逐仓杠杆为 ${payload.leverage} 倍。`
    activeTab.value = 'logs'
    await loadState()
  } catch (error) {
    if (!disposed) {
      actionError.value = readableError(error, '策略启动未确认，请先刷新运行列表，确认状态后重试。')
      if (error?.response?.status === 409) await loadState()
    }
  }
  finally {
    if (!disposed) {
      starting.value = false
      if (payload.leverage != null) void loadLeverage()
    }
  }
}
async function confirmFlatPosition(current = null) {
  const check = current ? quantLiveReconciliation(current, accountSnapshotFresh.value) : setupReconciliation.value
  if (!tradingAllowed.value || !check.canConfirmFlat || confirmingFlat.value || starting.value || stoppingId.value) return
  const symbol = current?.instId || form.instId
  if (real && !window.confirm(`确认 ${symbol} 已空仓，并归档旧实盘策略仓位记录？`)) return
  confirmingFlat.value = true
  actionError.value = ''
  feedback.value = ''
  try {
    const response = await api.post(`${executionPath}/reconciliation/${encodeURIComponent(symbol)}/confirm-flat`, {}, { headers: paperAccountHeaders(), timeout: 30000 })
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
  if (!tradingAllowed.value || !current || stoppingId.value || starting.value || confirmingFlat.value
    || (!activeLiveSession(current) && !Number(current.reconciliation?.sessionManagedNetContracts))) return
  if (['STOPPING', 'FLATTENING'].includes(current.status)) return
  if (real && !window.confirm(`停止 ${current.instId} 实盘策略并平掉该实例的真实持仓？`)) return
  stoppingId.value = current.sessionId
  actionError.value = ''
  feedback.value = ''
  try {
    const response = await api.post(`${executionPath}/sessions/${encodeURIComponent(current.sessionId)}/stop-and-close`, real ? { confirmReal: true } : {}, { headers: paperAccountHeaders(), timeout: 60000 })
    if (disposed) return
    if (response.data?.sessionId === current.sessionId) {
      liveState.value = {
        ...liveState.value,
        sessions: sessions.value.map(item => item.sessionId === current.sessionId ? { ...item, ...response.data } : item),
      }
    }
    feedback.value = response.data?.message || '已提交停止并平仓，等待交易所核对。'
    await loadState()
  } catch (error) { if (!disposed) actionError.value = readableError(error, '停止操作未确认，请刷新状态后重试。') }
  finally { if (!disposed) stoppingId.value = '' }
}
function onVisibilityChange() {
  if (document.visibilityState === 'hidden') { stopPolling(); stateController?.abort() }
  else void loadState()
}
onMounted(() => {
  void loadTemplates()
  void loadSharedWatchlist()
  void loadState()
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => { disposed = true; stopPolling(); metadataController?.abort(); instrumentController?.abort(); leverageController?.abort(); sharedWatchlistController?.abort(); stateController?.abort(); document.removeEventListener('visibilitychange', onVisibilityChange) })
</script>

<template>
  <div class="quant-page quant-live-page page-stack">
    <header class="terminal-page-head quant-page-head">
      <div><h1>{{ venue }}量化</h1><p v-if="guest">操作会作用于主账号的共享模拟盘。</p></div>
      <div class="quant-live-heading-actions"><RouterLink class="outline-action" :to="{ name: 'quant-candidates' }"><AppIcon name="chart" />候选策略</RouterLink><span :class="['quant-connection-badge', { connected: accountSnapshotFresh, 'real-venue': real }]">OKX {{ real ? '实盘（真钱）' : '模拟盘' }}</span><button class="outline-action" type="button" :disabled="!tradingAllowed || stateLoading || instrumentLoading" @click="retryConnection"><AppIcon name="wallet" />{{ connectionActionLabel }}</button></div>
    </header>

    <BtcBreakoutEvents v-if="!real" compact />

    <div v-if="stateError" class="quant-notice quant-error" role="alert"><AppIcon name="help" /><span>{{ stateError }}</span><button class="text-action" :disabled="stateLoading" @click="retryConnection">重新读取</button></div>
    <section v-if="!connection.configured || !accountSnapshotFresh || !netMode || (real && connectionHint && !connection.tradePermission)" class="panel quant-connection-panel" :aria-label="`${venue}连接`">
      <div class="quant-connection-heading"><span class="quant-connection-icon"><AppIcon name="wallet" /></span><div><h2>{{ connectionPanelTitle }}</h2><p>{{ connectionPanelDescription }}</p></div><button v-if="operator && !real" type="button" class="text-action" :aria-expanded="setupOpen" @click="setupOpen = !setupOpen">{{ setupOpen ? '收起配置步骤' : '查看配置步骤' }}<AppIcon :name="setupOpen ? 'arrowUp' : 'arrowDown'" /></button></div>
      <div v-if="operator && !real && setupOpen" class="quant-setup-steps"><p>在 OKX 的「模拟交易」中创建 API，授予读取和交易权限，并将以下变量写入项目本地的 <code>.env</code> 文件：</p><pre>OKX_DEMO_API_KEY=你的模拟盘 API Key
OKX_DEMO_SECRET_KEY=你的模拟盘 Secret Key
OKX_DEMO_PASSPHRASE=你的模拟盘 Passphrase</pre><p>保存后在项目目录执行：</p><pre>{{ setupCommand }}</pre><p>然后点击「重试连接」。账户持仓模式选择「单向持仓（net）」。密钥只保存在服务端本地配置。</p></div>
    </section>

    <section class="quant-metrics panel" :aria-label="`OKX ${venue}账户概况`">
      <div class="quant-metric"><span>账户权益 <small>USDT</small></span><strong>{{ accountSnapshotFresh ? format(account?.equity) : '—' }}</strong><small>OKX {{ venue }}账户</small></div>
      <div class="quant-metric"><span>可用资金 <small>USDT</small></span><strong>{{ accountSnapshotFresh ? format(account?.available) : '—' }}</strong><small>冻结 {{ accountSnapshotFresh ? format(account?.frozen) : '—' }}</small></div>
      <div class="quant-metric"><span>浮动盈亏 <small>USDT</small></span><strong :class="tone(accountSnapshotFresh ? account?.unrealizedPnl : null)">{{ accountSnapshotFresh ? signed(account?.unrealizedPnl) : '—' }}</strong><small>{{ accountSnapshotFresh ? `${positions.length} 个持仓品种` : '等待账户连接' }}</small></div>
      <div class="quant-metric"><span>活动策略实例</span><strong>{{ activeSessions.length }}<small>个</small></strong><small>待核对时暂停新交易</small></div>
    </section>

    <div v-if="templateError" class="quant-notice quant-error" role="alert"><AppIcon name="help" /><span>{{ templateError }}</span><button class="text-action" :disabled="templateLoading" @click="loadTemplates">重新读取模板</button></div>
    <div class="quant-workbench">
      <form id="strategy-setup" class="panel quant-settings" @submit.prevent="startStrategy" :aria-busy="starting">
        <fieldset :disabled="starting || templateLoading || Boolean(templateError)">
          <div class="quant-setting-heading"><div><h2>创建实时策略</h2></div><span class="quant-template-count">{{ selectableTemplates.length || '—' }} 个模板</span></div>
          <p v-if="presetImportError" class="negative quant-field-hint" role="alert">{{ presetImportError }}</p>
          <div v-else-if="parameterOverride === 'research'" class="quant-filled-preset" role="status"><strong>已填入本次复测参数</strong><span>{{ form.instId }}（{{ barLabel(form.bar) }}）{{ template?.name }}</span></div>
          <div v-if="templateLoading" class="quant-template-loading" role="status">正在读取策略模板…</div>
          <div v-else class="quant-template-selector"><select v-model="selectedId" class="quant-template-picker" aria-label="策略模板"><option v-if="retiredSelection" :value="selectedId" disabled>{{ template.name }} · 已下架</option><optgroup v-for="group in templateGroups" :key="group.label" :label="group.label"><option v-for="item in group.templates" :key="item.id" :value="item.id">{{ item.name }}{{ item.id === 'double-ma' ? ' · 原版 SMA' : '' }}</option></optgroup></select><div v-if="template" class="quant-selected-rule"><span class="quant-selected-icon"><AppIcon :name="template.id === 'test-strategy' ? 'settings' : 'command'" /></span><span><strong>{{ template.name }}</strong><small>{{ quantStrategyMarketLabel(template.id) }} · {{ quantTemplateOrigin(template) }}</small></span></div></div>
          <p v-if="template" class="quant-template-description">{{ template.description }}</p>
          <a v-if="quantSourceUrl(template?.sourceUrl)" :href="quantSourceUrl(template.sourceUrl)" target="_blank" rel="noopener noreferrer" class="quant-template-source">查看原版策略源码<AppIcon name="external" /></a>

          <div class="quant-section-label">交易品种与数量</div>
          <div class="quant-fields quant-fields-two"><label class="quant-field"><span>永续合约</span><select v-model="form.instId" aria-label="永续合约" :disabled="!setupInstrumentOptions.length"><option disabled value="">请选择自选合约</option><option v-for="item in setupInstrumentOptions" :key="item.instId" :value="item.instId">{{ item.label }}</option></select></label><label class="quant-field"><span>信号 K 线周期</span><select v-model="form.bar"><option v-for="bar in bars" :key="bar.value" :value="bar.value" :disabled="quantTemplateRetired(template, form.instId, bar.value)">{{ bar.label }}</option></select></label></div>
          <p v-if="instrumentOptionsStatus && !selectionIsWatched" role="status">{{ instrumentOptionsStatus }} <button v-if="instrumentOptionsUnavailable" type="button" class="outline-action" @click="retryInstruments">重试</button><RouterLink v-else-if="!guest && !market.watchlistSyncing && !instrumentOptions.length" :to="{ name: 'watchlist' }">管理自选</RouterLink></p>
          <p v-if="!real && form.instId && activeSessions.some(item => item.instId === form.instId)" class="quant-field-hint">同合约的模拟策略共用净仓与逐仓杠杆，遇到反向开仓会跳过该信号。</p>
          <p v-if="real" class="quant-field-hint">同一合约同时运行一个实盘策略。账户净仓与策略持仓分别核对。</p>
          <label class="quant-field quant-full-field"><span>每策略单位金额<small>名义交易金额</small></span><div class="quant-input-unit"><input v-model="form.unitNotionalUsdt" aria-label="每策略单位金额（USDT）" type="number" min="0.00000001" max="100000000" step="any" required /><span>USDT</span></div></label>
          <p class="quant-field-hint">启动时按最新价格折算合约张数，并按数量步长向下取整；不足最小委托会拒绝启动。实际委托张数 = 策略信号数量 × 折算单位张数，价格变化后金额也会变化。此金额不是保证金，不会改变杠杆。<span v-if="instrument?.ctVal">每张合约代表 {{ quantity(instrument.ctVal) }} {{ instrument.ctValCcy }}。</span></p>
          <label v-if="tradingAllowed" class="quant-field quant-full-field"><span>逐仓杠杆<small>最高 {{ quantLeverageLimit(instrument) }} 倍<span v-if="currentLeverage !== null"> · 当前 {{ currentLeverage }} 倍</span></small></span><div class="quant-input-unit"><input v-model="form.leverage" aria-label="逐仓杠杆" type="number" min="1" :max="quantLeverageLimit(instrument)" step="any" :placeholder="real ? '填写倍数' : '留空沿用当前设置'" :required="real" :disabled="!form.instId" /><span>倍</span></div></label>
          <p v-if="!real && tradingAllowed && form.instId" class="quant-field-hint"><span v-if="leverageLoading" role="status">正在读取当前杠杆。 </span><span v-else-if="leverageError" role="status">暂时无法确认当前杠杆。 </span>留空沿用 OKX 设置。</p>
          <dl class="quant-contract-spec"><div><dt>最小委托</dt><dd>{{ quantity(instrument?.minSz) }} 张</dd></div><div><dt>数量步长</dt><dd>{{ quantity(instrument?.lotSz) }} 张</dd></div><div><dt>价格步长</dt><dd>{{ quantity(instrument?.tickSz) }} USDT</dd></div></dl>

          <div class="quant-section-label quant-section-actions"><span>策略参数</span><button type="button" @click="restoreParameters">恢复当前默认值</button></div>
          <div v-if="tuningPreset" class="quant-tuning">
            <div class="quant-tuning-heading">
              <label class="quant-field quant-tuning-mode">
                <span>行情预设</span>
                <select v-model="marketMode" aria-label="行情预设">
                  <option value="auto">自动识别</option>
                  <option value="trend">单边趋势</option>
                  <option value="range">区间震荡</option>
                  <option value="transition">过渡观察</option>
                </select>
              </label>
              <div class="quant-tuning-market">
                <strong>{{ quantMarketLabels[selectedMarket] }}</strong>
                <span v-if="marketMode === 'auto'">{{ marketLoading ? '读取已收盘 K 线' : marketError ? '行情状态暂不可用' : observedAdx == null ? '等待 ADX' : `ADX ${format(observedAdx, 1)}` }}</span>
                <span v-else>手动选择</span>
              </div>
            </div>
            <p role="status">{{ presetStatus }}</p>
            <div v-if="tuningParameters && (tuningTemplate.id !== selectedId || !marketMatchesTemplate)" class="quant-tuning-actions">
              <button type="button" class="outline-action" @click="applyTuningPreset">
                {{ tuningTemplate.id !== selectedId ? '使用 EMA 双均线预设' : '手动填入周期预设' }}
              </button>
            </div>
            <details>
              <summary>{{ form.instId }}（{{ barLabel(form.bar) }}）预设明细</summary>
              <dl>
                <div><dt>ADX</dt><dd>周期 14，震荡 ≤ 18，趋势 ≥ {{ tuningPreset.adx }}</dd></div>
                <div><dt>EMA</dt><dd>{{ tuningPreset.ema.join(' / ') }}</dd></div>
                <div><dt>Supertrend</dt><dd>{{ tuningPreset.supertrend.join(' / ') }}</dd></div>
                <div><dt>时序动量</dt><dd>{{ tuningPreset.momentum }} 根</dd></div>
                <div v-if="tuningPreset.turtle"><dt>唐奇安</dt><dd>{{ tuningPreset.turtle.join(' / ') }}</dd></div>
                <div v-else><dt>Dual Thrust</dt><dd>K = {{ tuningPreset.dualThrust[1] }} · N = {{ tuningPreset.dualThrust[0] }}（参考）</dd></div>
                <div><dt>Z-score</dt><dd>{{ tuningPreset.zscore[0] }} / ±{{ tuningPreset.zscore[1] }}</dd></div>
                <div><dt>布林通道</dt><dd>20 / {{ tuningPreset.boll }}</dd></div>
                <div><dt>RSI</dt><dd>周期 14，{{ tuningPreset.rsiLower ?? 30 }} 至 {{ 100 - (tuningPreset.rsiLower ?? 30) }}</dd></div>
                <div><dt>波动率挤压</dt><dd>BB 20 / 2 · KC 20 / 1.5</dd></div>
                <div><dt>初始止损参考</dt><dd>{{ tuningPreset.stopAtr }} ATR</dd></div>
              </dl>
              <p>当前模板只填入可执行的字段。初始止损距离、投票和账户风险预算为研究参考。</p>
              <p v-if="selectedId === 'double-ma'">原版双均线使用 SMA，沿用周期窗口。慢均线最多 99 根，推荐的 EMA 参数可切换到 EMA 双均线使用。</p>
              <p v-if="selectedId === 'dual-thrust'">Dual Thrust 取上一日振幅，预设调整上下轨系数。无专用系数时用 0.5。</p>
              <p v-if="selectedId === 'turtle-signal' && !tuningPreset.turtle">此组合使用通用海龟窗口 {{ form.bar === '4H' ? '55 / 20' : '20 / 10' }}。</p>
            </details>
          </div>
          <div class="quant-fields quant-fields-two" @input="markParametersEdited"><label v-for="parameter in parameterGroups.strategy" :key="parameter.key" class="quant-field"><span>{{ quantLiveParameterLabel(template.id, parameter) }}</span><span v-if="parameter.type === 'boolean'" class="quant-toggle-control"><input v-model="parameters[parameter.key]" type="checkbox" role="switch" :aria-label="parameter.label" /><span class="quant-switch" aria-hidden="true"><i></i></span><small>{{ parameters[parameter.key] ? '开启' : '关闭' }}</small></span><input v-else v-model="parameters[parameter.key]" type="number" :min="parameter.min" :max="parameter.max" :step="parameter.type === 'integer' ? 1 : 'any'" required /></label></div>
          <template v-if="parameterGroups.risk.length"><div class="quant-section-label">波动率与仓位控制</div><div class="quant-fields quant-fields-two" @input="markParametersEdited"><label v-for="parameter in parameterGroups.risk" :key="parameter.key" class="quant-field"><span>{{ quantLiveParameterLabel(template.id, parameter) }}</span><input v-model="parameters[parameter.key]" type="number" :min="parameter.min" :max="parameter.max" :step="parameter.type === 'integer' ? 1 : 'any'" required /></label></div><p class="quant-field-hint">目标波动率按年化百分比填写；0 关闭缩放。仓位按相对策略单位缩放，并受最大单位数与合约数量规格限制。</p></template>
          <p v-if="template?.parameters?.some(item => item.key === 'fixed_size')" class="quant-field-hint">「每次交易单位数」在委托时按上方合约张数换算。</p>
          <p class="quant-field-hint quant-warmup-note">启动时先用已收盘历史 K 线预热；预热不下单，随后按实时信号交易。</p>
        </fieldset>
        <div v-if="setupReconciliation.status === 'EXTERNAL_CHANGE'" class="quant-reconciliation-notice" role="status">
          <strong>{{ setupReconciliation.externalFlat ? '当前合约已空仓，历史账本待确认' : '当前合约持仓待核对' }}</strong>
          <p>账户合约净仓 {{ quantity(setupReconciliation.actualNetContracts) }} 张，账户策略账本合计 {{ quantity(setupReconciliation.managedNetContracts) }} 张。</p>
          <template v-if="setupReconciliation.canConfirmFlat">
            <p>确认后会保留历史成交，并以当前空仓作为新策略的起点。</p>
            <button class="outline-action" type="button" :disabled="confirmingFlat || starting || Boolean(stoppingId)" @click="confirmFlatPosition()">{{ confirmingFlat ? '正在确认…' : '确认空仓并归档旧账本' }}</button>
          </template>
          <p v-else-if="setupReconciliation.externalFlat && setupHasActiveSessions">请先停止此合约的活动实例，等待挂单核对完成。</p>
          <p v-else>{{ setupReconciliation.message }}</p>
        </div>
        <div class="quant-run-action"><p v-if="connectionHint" class="quant-start-hint" role="status">{{ connectionHint }}</p><p v-else-if="validation" class="quant-validation" role="status">{{ validation }}</p><button class="primary-action quant-run-button" type="submit" :disabled="!canStart"><AppIcon :name="starting ? 'clock' : 'command'" />{{ starting ? '正在启动…' : '启动策略' }}<AppIcon v-if="!starting" name="arrowRight" /></button><p class="quant-run-note">常规委托使用限价只挂单，手动保护平仓使用只减仓单。</p></div>
      </form>

      <section class="quant-results" aria-label="实时策略运行">
        <div v-if="actionError" class="quant-notice quant-error" role="alert"><AppIcon name="help" /><span>{{ actionError }}</span></div>
        <div v-else-if="feedback" class="quant-notice quant-progress" role="status"><AppIcon name="command" /><span>{{ feedback }}</span><button class="text-action" aria-label="关闭操作提示" @click="feedback = ''"><AppIcon name="close" /></button></div>
        <section class="panel quant-session-panel">
          <div class="quant-live-section-heading"><div><h2>{{ activeSessions.length ? `${activeSessions.length} 个活动策略实例` : '等待策略启动' }}</h2></div><span class="quant-update-note">{{ stateLoading ? '正在更新…' : `每 ${liveState.pollSeconds || 5} 秒同步` }}</span></div>
          <div v-if="!sessions.length" class="quant-session-empty"><p>暂无策略实例。</p></div>
          <div v-else class="quant-session-list"><button v-for="item in sessions" :key="item.sessionId" type="button" :class="['quant-session-item', { selected: selectedSessionId === item.sessionId }]" :aria-pressed="selectedSessionId === item.sessionId" :aria-label="instanceActionLabel('选择', item)" @click="selectedSessionId = item.sessionId"><span><strong>{{ item.strategyName }}</strong><small>{{ item.instId }} · {{ barLabel(item.bar) }}</small><small :title="item.sessionId">实例 {{ shortSessionId(item.sessionId) }}</small></span><span :class="['quant-session-status', `status-${sessionDisplayStatus(item).className}`]"><i></i>{{ sessionDisplayStatus(item).label }}</span></button></div>
        </section>

        <section v-if="session" class="panel quant-runtime-panel">
          <div class="quant-runtime-heading"><div><h3>{{ session.strategyName }}</h3><p>{{ session.instId }}<span>{{ barLabel(session.bar) }}</span><span :title="session.sessionId">实例 {{ shortSessionId(session.sessionId) }}</span></p></div><button v-if="tradingAllowed && (activeLiveSession(session) || Number(session.reconciliation?.sessionManagedNetContracts))" type="button" class="quant-stop-button" :aria-label="instanceActionLabel('停止并平仓', session)" :disabled="Boolean(stoppingId) || starting || ['STOPPING', 'FLATTENING'].includes(session.status)" @click="stopStrategy(session)"><AppIcon name="close" />{{ session.status === 'FLATTENING' ? '正在平仓…' : stoppingId === session.sessionId || session.status === 'STOPPING' ? '正在停止…' : activeLiveSession(session) ? '停止并平仓' : '平掉策略留仓' }}</button><span v-else :class="['quant-session-status', `status-${String(session.status).toLowerCase()}`]">{{ liveStatusLabels[session.status] || session.status }}</span></div>
          <p :class="['quant-runtime-message', { negative: ['ERROR', 'FAILED'].includes(session.status) }]" role="status">{{ session.message || (session.status === 'RUNNING' ? '正在接收实时行情，等待策略交易信号。' : '策略状态已同步。') }}</p>
          <RouterLink v-if="session.templateId !== 'test-strategy' && session.parameters" class="outline-action" :to="candidateLink(session)">用此实例参数复测</RouterLink>
          <div v-if="reconciliation.status !== 'MATCHED'" :class="['quant-reconciliation-notice', { unavailable: reconciliation.status === 'UNAVAILABLE' }]" role="status">
            <strong>{{ reconciliation.externalFlat ? '交易所已显示空仓' : reconciliation.status === 'EXTERNAL_CHANGE' ? '账户持仓待核对' : '账户持仓等待更新' }}</strong>
            <p>{{ reconciliation.message }}</p>
            <p v-if="tradingAllowed && reconciliation.externalFlat && activeLiveSession(session)">停止该实例并等待撤单核对完成后，可在这里确认空仓。历史成交会保留。</p>
            <button v-if="tradingAllowed && reconciliation.canConfirmFlat" class="outline-action" type="button"
              :disabled="confirmingFlat || starting || Boolean(stoppingId)" @click="confirmFlatPosition(session)">{{ confirmingFlat ? '正在确认…' : '确认空仓并归档旧账本' }}</button>
          </div>
          <dl class="quant-runtime-data"><div><dt>账户合约净仓</dt><dd>{{ quantity(reconciliation.actualNetContracts) }} <small>张</small></dd></div><div><dt>本策略管理仓位</dt><dd>{{ quantity(reconciliation.sessionManagedNetContracts) }} <small>张</small></dd></div><div><dt>策略账本持仓（历史）</dt><dd>{{ quantity(session.positionUnits) }} <small>单位</small></dd></div><div><dt>持仓核对时间</dt><dd>{{ dateTime(reconciliation.checkedAt) }}</dd></div><div><dt>最新收盘 K 线</dt><dd>{{ dateTime(session.lastBarTime) }}</dd></div><div><dt>最新实时报价</dt><dd>{{ dateTime(session.lastTickTime) }}</dd></div><div><dt>折算每策略单位</dt><dd>{{ quantity(session.unitVolume) }} <small>张</small></dd></div><div><dt>策略委托</dt><dd>{{ sessionOrders.length }} <small>笔</small></dd></div><div><dt>开始时间</dt><dd>{{ dateTime(session.createdAt) }}</dd></div></dl>
          <div v-if="waitingStops.length" class="quant-trigger-orders"><h4>等待触发委托 <span>{{ waitingStops.length }} 笔</span></h4><ul><li v-for="order in waitingStops" :key="order.stopId"><span :class="order.direction === 'LONG' ? 'positive' : 'negative'">{{ order.direction === 'LONG' ? '买入' : '卖出' }}</span><span>触发价 {{ quantity(order.price) }} USDT</span><span>{{ quantity(order.volume) }} 张</span></li></ul><p>行情触及触发价后提交限价挂单，委托可能因价格变动未成交。</p></div>
          <p v-if="tradingAllowed" class="quant-stop-note">停止并平仓会撤掉本实例的挂单，再用只减仓委托处理本策略仓位。收到成交回执并核对空仓后完成。</p>
        </section>

        <section v-if="session" class="panel quant-records">
          <div class="quant-records-heading"><div role="tablist" aria-label="实时策略明细" class="quant-tabs"><button v-for="tab in [{ id: 'orders', label: '策略委托', count: sessionOrders.length }, { id: 'trades', label: '策略成交', count: sessionTrades.length }, { id: 'logs', label: '运行日志' }, { id: 'variables', label: '当前信号' }]" :id="`live-${tab.id}-tab`" :key="tab.id" type="button" role="tab" :aria-selected="activeTab === tab.id" aria-controls="live-records-panel" :class="{ active: activeTab === tab.id }" @click="activeTab = tab.id">{{ tab.label }}<span v-if="tab.count != null">{{ tab.count }}</span></button></div></div>
          <div id="live-records-panel" role="tabpanel" :aria-labelledby="`live-${activeTab}-tab`">
            <template v-if="activeTab === 'orders' || activeTab === 'trades'"><div v-if="records.length" class="quant-table-scroll"><table class="quant-table"><thead><tr><th>时间</th><th>方向</th><th>价格 · USDT</th><th>数量 · 张</th><th>{{ activeTab === 'orders' ? '状态' : '费用' }}</th></tr></thead><tbody><tr v-for="record in visibleRecords" :key="record.orderId + (record.tradeId || '')"><td>{{ dateTime(activeTab === 'orders' ? record.createdAt : record.datetime) }}</td><td><span :class="['quant-trade-action', record.direction === 'LONG' ? 'buy' : 'sell']">{{ record.direction === 'LONG' ? '买入' : '卖出' }}</span></td><td>{{ activeTab === 'orders' && record.type === 'MARKET' ? '市价' : quantity(record.price) }}<small v-if="activeTab === 'orders'" class="quant-order-filled">{{ record.postOnly ? '只挂单（Maker）' : record.type === 'MARKET' ? '市价' : '普通限价' }}</small></td><td>{{ quantity(record.volume) }}<small v-if="activeTab === 'orders'" class="quant-order-filled">已成交 {{ quantity(record.traded) }}</small></td><td>{{ activeTab === 'orders' ? liveOrderStatusLabels[record.status] || record.status : `${quantity(record.fee)} ${record.feeCcy || ''}` }}</td></tr></tbody></table></div><div v-else class="quant-no-trades"><AppIcon name="command" /><strong>{{ activeTab === 'orders' ? '策略尚未提交委托' : '策略尚未产生成交' }}</strong><span>{{ activeTab === 'orders' ? `收到交易信号后，委托会同步到 OKX ${venue}。` : '成交后记录实际价格、合约张数和费用。' }}</span></div><div v-if="records.length" class="quant-table-pagination"><span>第 {{ recordPage }} / {{ pages }} 页 · 每页 12 笔</span><div><button type="button" aria-label="上一页记录" :disabled="recordPage <= 1" @click="recordPage--"><AppIcon name="arrowLeft" /></button><button type="button" aria-label="下一页记录" :disabled="recordPage >= pages" @click="recordPage++"><AppIcon name="arrowRight" /></button></div></div></template>
            <div v-else-if="activeTab === 'logs'" class="quant-result-logs"><p v-if="!sessionLogs.length" class="quant-log-empty">还没有日志。启动策略后记录启动和行情处理过程。</p><ol v-else aria-label="实时策略日志"><li v-for="(line, index) in sessionLogs" :key="index"><span class="quant-log-line-number" aria-hidden="true">{{ sessionLogs.length - index }}</span><span>{{ liveLogText(line) }}</span></li></ol></div>
            <dl v-else-if="sessionVariables.length" class="quant-result-settings"><div v-for="[key, value] in sessionVariables" :key="key"><dt>{{ quantLiveVariableLabel(key) }}</dt><dd>{{ typeof value === 'boolean' ? value ? '是' : '否' : typeof value === 'number' ? quantity(value) : value }}</dd></div></dl><div v-else class="quant-no-trades"><strong>等待策略信号更新</strong><span>策略完成预热后显示当前计算值。</span></div>
          </div>
        </section>

        <section class="panel quant-position-panel"><div class="quant-live-section-heading"><div><h2>账户持仓</h2></div><span class="quant-update-note">{{ accountSnapshotFresh ? `${positions.length} 个品种` : '等待连接' }}</span></div><div v-if="accountSnapshotFresh && positions.length" class="quant-table-scroll"><table class="quant-table"><thead><tr><th>合约</th><th>保证金模式</th><th>方向</th><th>数量 · 张</th><th>持仓均价</th><th>浮动盈亏 · USDT</th></tr></thead><tbody><tr v-for="position in positions" :key="position.instId + ':' + position.marginMode + ':' + position.posSide"><td>{{ position.instId }}</td><td>{{ position.marginMode === 'isolated' ? '逐仓' : position.marginMode === 'cross' ? '全仓' : '—' }}</td><td :class="Number(position.volume) > 0 ? 'positive' : 'negative'">{{ Number(position.volume) > 0 ? '多头' : '空头' }}</td><td>{{ quantity(Math.abs(Number(position.volume))) }}</td><td>{{ quantity(position.averagePrice) }}</td><td :class="tone(position.unrealizedPnl)">{{ signed(position.unrealizedPnl) }}</td></tr></tbody></table></div><div v-else class="quant-no-trades"><AppIcon name="wallet" /><strong>{{ accountSnapshotFresh ? '当前没有合约持仓' : '连接后显示账户持仓' }}</strong><span>{{ accountSnapshotFresh ? 'OKX 账户净仓，含手动调整。' : '连接后读取 OKX 账户资金与仓位。' }}</span></div></section>
      </section>
    </div>
    <QuantIncomePanel :real="real" :connected="tradingAllowed && accountSnapshotFresh" />
    <QuantRobustnessPanel v-if="!real" :template="template" :form="form" :parameters="parameters" :instrument="instrument" />
  </div>
</template>

<style scoped>
h2 { min-width: 0; overflow-wrap: break-word; }
</style>

<style scoped src="./QuantStrategiesView.css"></style>
