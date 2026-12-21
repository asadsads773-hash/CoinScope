<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import api from '../utils/api'
import { authSession } from '../utils/authSession.js'
import { createResearchJobSubscription } from '../utils/researchSubscription.ts'
import {
  BUDGET_REFERENCE_USDT,
  BACKTEST_API_PATH,
  BACKTEST_MATCHING_RULE,
  BACKTEST_TASK_TYPE,
  allowedBarsFor,
  backtestUnfilledReasonText,
  backtestInputSignature,
  barsForUtcRange,
  buildBacktestInput,
  createPendingBacktestSubmission,
  defaultBacktestConstraints,
  exportUrl,
  isFailedStatus,
  isExplicitBacktestRejection,
  isTemplateRetired,
  isTerminalStatus,
  jobStatusLabel,
  minimumBarsFor,
  newIdempotencyKey,
  normalizeBacktestResult,
  parseBacktestCatalog,
  parseBacktestInstrumentSpec,
  parseJobList,
  parseJobSnapshot,
  parseJobTypes,
  parsePendingBacktestSubmission,
  pendingBacktestStorageKey,
  strategyVersionOf,
  strategyVersionsFor,
  tradesCsv,
  validateBacktestInput,
} from '../utils/researchBacktest.ts'

defineProps({ visible: { type: Boolean, default: true } })

const route = useRoute()
const router = useRouter()
const catalog = ref(null)
const catalogError = ref('')
const catalogLoading = ref(false)
const templates = computed(() => catalog.value?.templates ?? [])
const selectedTemplate = computed(() => templates.value.find(item => item.id === form.templateId) ?? null)
const availableTemplates = computed(() => templates.value.filter(item => !isTemplateRetired(item, form.instId, form.bar)))
const bars = computed(() => {
  const allowed = allowedBarsFor(selectedTemplate.value)
  return allowed.length > 0 ? allowed : ['15m', '1H', '4H']
})
const parameters = reactive({})
const form = reactive({
  templateId: '', strategyVersion: '', instId: '', bar: '4H', bars: 600,
  capital: 10000, executionMode: 'executable', leverage: 1, maxVolumeParticipationRate: 0.01,
  ratePercent: 0.05, slippage: 0, size: 1, priceTick: 0.01,
  minSize: 1, lotSize: 1, includeFunding: false, seed: 20261218,
  startAt: '', endAt: '',
})
const formError = ref('')
const submitting = ref(false)
const instrumentSpec = ref(null)
const instrumentError = ref('')
const instrumentLoading = ref(false)
const jobs = ref([])
const jobsError = ref('')
const loadingJobs = ref(false)
const selectedJobId = ref('')
const manualJobId = ref('')
const jobDetail = ref(null)
const detailError = ref('')
const loadingDetail = ref(false)
const typeState = ref(null)
const typeBusy = ref(false)
const typeMessage = ref('')
const typeError = ref('')
const pendingSubmission = ref(null)
const pendingMessage = ref('')
const pendingBusy = ref(false)
const subscriptionState = ref({ status: 'stopped', attempt: 0, lastError: null })
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const amount = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4, signDisplay: 'exceptZero' })
const operator = computed(() => authSession.value.user?.canTrade === true && !authSession.value.user?.readOnly)
const isSwap = computed(() => form.instId.endsWith('-SWAP'))
const strategyVersions = computed(() => {
  const declared = strategyVersionsFor(selectedTemplate.value)
  return declared.length > 0 ? declared : [strategyVersionOf(selectedTemplate.value, catalog.value?.engine)]
})
const result = computed(() => normalizeBacktestResult(jobDetail.value?.result))
const minimumBars = computed(() => minimumBarsFor(selectedTemplate.value, form.bar))
const barsLocked = computed(() => typeof form.startAt === 'string' && form.startAt.trim() !== ''
  && typeof form.endAt === 'string' && form.endAt.trim() !== '')
const rangeBarCount = computed(() => barsForUtcRange(form.startAt, form.endAt, form.bar))
const backtestType = computed(() => typeState.value?.types.find(item => item.taskType === BACKTEST_TASK_TYPE) ?? null)
const jobsDisabled = computed(() => typeState.value ? !typeState.value.jobsEnabled : false)
const typeDisabled = computed(() => {
  if (!typeState.value) return false
  return jobsDisabled.value || !backtestType.value?.configured || !backtestType.value?.enabled
})
const canSubmit = computed(() => operator.value && !submitting.value && !pendingBusy.value && !typeDisabled.value
  && !!selectedTemplate.value && (!pendingSubmission.value || pendingMatchesCurrent.value))
const currentJob = computed(() => jobs.value.find(item => item.jobId === selectedJobId.value) ?? jobDetail.value)
const pendingMatchesCurrent = computed(() => {
  if (!pendingSubmission.value || !selectedTemplate.value) return false
  const input = buildBacktestInput(form, selectedTemplate.value, catalog.value?.engine, parameters[form.templateId] ?? {})
  return backtestInputSignature(input) === pendingSubmission.value.inputSignature
})

let activeCatalog
let activeJobs
let activeDetail
let activeInstrument
let jobSubscription

function clearDetail() {
  activeDetail?.abort()
  activeDetail = undefined
  jobDetail.value = null
  detailError.value = ''
  loadingDetail.value = false
}

function stopWatching() {
  jobSubscription?.stop()
  jobSubscription = undefined
  subscriptionState.value = { status: 'stopped', attempt: 0, lastError: null }
}

function patchJob(jobId, patch) {
  if (selectedJobId.value === jobId && jobDetail.value?.jobId === jobId) {
    jobDetail.value = parseJobSnapshot({ ...jobDetail.value, ...patch }) ?? jobDetail.value
  }
  jobs.value = jobs.value.map(item => item.jobId === jobId
    ? parseJobSnapshot({ ...item, ...patch }) ?? item : item)
}

function startWatching(jobId) {
  stopWatching()
  const user = authSession.value.user
  if (!user?.accountId || !operator.value) return
  let terminalRefreshPending = false
  const subscription = createResearchJobSubscription({
    jobId,
    jobPath: BACKTEST_API_PATH,
    environment: 'REAL',
    accountId: user.accountId,
    onEvent(event) {
      const data = event?.data
      if (!data || typeof data !== 'object' || Array.isArray(data)) return
      const patch = {}
      if (typeof data.status === 'string' && data.status) patch.status = data.status
      if (typeof data.statusLabel === 'string') patch.statusLabel = data.statusLabel
      if (typeof data.message === 'string') patch.message = data.message
      if (typeof data.progress === 'number' && Number.isFinite(data.progress)) patch.progress = data.progress
      if (Object.keys(patch).length) patchJob(jobId, patch)
      if (data.terminal === true || isTerminalStatus(patch.status)) {
        if (!terminalRefreshPending) {
          terminalRefreshPending = true
          void openJob(jobId)
        }
      }
    },
    onSnapshot(snapshot) {
      const patch = {}
      if (typeof snapshot.status === 'string' && snapshot.status) patch.status = snapshot.status
      if (typeof snapshot.progress === 'number') patch.progress = snapshot.progress
      if (snapshot.result !== undefined && snapshot.result !== null) patch.result = snapshot.result
      if (snapshot.error !== undefined && snapshot.error !== null) {
        patch.error = typeof snapshot.error === 'string' ? snapshot.error : snapshot.error?.message || '任务失败'
      }
      if (Object.keys(patch).length) patchJob(jobId, patch)
      if (isTerminalStatus(patch.status) && !terminalRefreshPending) {
        terminalRefreshPending = true
        void openJob(jobId)
      }
    },
    onState(state) {
      subscriptionState.value = state
    },
    onError(error) {
      if (selectedJobId.value === jobId) detailError.value = error?.message || '任务事件连接失败，正在重试。'
    },
  })
  jobSubscription = subscription
  subscription.start()
}

function resetParameters() {
  for (const key of Object.keys(parameters)) delete parameters[key]
  for (const template of templates.value) {
    parameters[template.id] = Object.fromEntries((template.parameters ?? []).map(field => [
      field.key,
      field.type === 'boolean' ? field.default === true : Number(field.default ?? 0),
    ]))
  }
}

async function loadCatalog() {
  activeCatalog?.abort()
  const controller = new AbortController()
  activeCatalog = controller
  catalogLoading.value = true
  catalogError.value = ''
  try {
    const { data } = await api.get('/quant/templates', { signal: controller.signal })
    if (controller.signal.aborted) return
    const parsed = parseBacktestCatalog(data)
    if (!parsed) throw new Error()
    catalog.value = parsed
    resetParameters()
    if (!templates.value.some(item => item.id === form.templateId)) {
      form.templateId = templates.value[0]?.id ?? ''
      form.strategyVersion = strategyVersions.value[0] ?? ''
    }
    if (!parsed.symbols.includes(form.instId)) {
      form.instId = parsed.symbols.find(item => item.endsWith('-SWAP')) ?? parsed.symbols.find(item => item.endsWith('USDT')) ?? parsed.symbols[0] ?? ''
    }
  } catch {
    if (!controller.signal.aborted) catalogError.value = '暂时无法读取策略目录，请稍后重试。'
  } finally {
    if (!controller.signal.aborted) catalogLoading.value = false
  }
}

async function loadInstrumentSpec(instId) {
  activeInstrument?.abort()
  instrumentSpec.value = null
  instrumentError.value = ''
  if (!instId) {
    instrumentLoading.value = false
    return
  }
  const controller = new AbortController()
  activeInstrument = controller
  instrumentLoading.value = true
  try {
    const { data } = await api.get(`${BACKTEST_API_PATH}/instruments/${encodeURIComponent(instId)}`, { signal: controller.signal })
    if (controller.signal.aborted) return
    const spec = parseBacktestInstrumentSpec(data, instId)
    if (!spec) throw new Error()
    instrumentSpec.value = spec
    const defaults = defaultBacktestConstraints(spec)
    form.size = defaults.size
    form.minSize = defaults.minSize
    form.lotSize = defaults.lotSize
    form.priceTick = defaults.priceTick
  } catch {
    if (!controller.signal.aborted) instrumentError.value = '暂时无法读取该品种的公开合约规格（现货与永续统一由研究服务返回）；请重试，或手工填写不低于交易所规格的约束。'
  } finally {
    if (!controller.signal.aborted) instrumentLoading.value = false
  }
}

async function loadJobs() {
  activeJobs?.abort()
  const controller = new AbortController()
  activeJobs = controller
  loadingJobs.value = true
  jobsError.value = ''
  try {
    const { data } = await api.get(BACKTEST_API_PATH, {
      signal: controller.signal, params: { taskType: BACKTEST_TASK_TYPE, limit: 50 },
    })
    if (controller.signal.aborted) return
    const parsed = parseJobList(data)
    if (!parsed) throw new Error()
    jobs.value = parsed
  } catch {
    if (!controller.signal.aborted) jobsError.value = '暂时无法读取回测任务列表。'
  } finally {
    if (!controller.signal.aborted) loadingJobs.value = false
  }
}

async function loadTypes() {
  typeError.value = ''
  try {
    const { data } = await api.get(`${BACKTEST_API_PATH}/types`)
    const parsed = parseJobTypes(data)
    if (!parsed) throw new Error()
    typeState.value = parsed
  } catch {
    typeState.value = null
    typeError.value = '暂时无法读取研究任务开关，提交仍由服务端校验。'
  }
}

async function openJob(jobId) {
  const normalized = typeof jobId === 'string' ? jobId.trim() : ''
  if (!normalized) return
  clearDetail()
  stopWatching()
  selectedJobId.value = normalized
  if (route?.query?.backtestJob !== normalized && typeof router?.replace === 'function') {
    void router.replace({ name: 'quant-research', query: { ...route.query, tab: 'history', backtestJob: normalized } })
  }
  loadingDetail.value = true
  const controller = new AbortController()
  activeDetail = controller
  try {
    const { data } = await api.get(`${BACKTEST_API_PATH}/${encodeURIComponent(normalized)}`, { signal: controller.signal })
    if (controller.signal.aborted) return
    const parsed = parseJobSnapshot(data)
    if (!parsed) throw new Error()
    jobDetail.value = parsed
    jobs.value = [parsed, ...jobs.value.filter(item => item.jobId !== parsed.jobId)]
    if (!isTerminalStatus(parsed.status)) startWatching(parsed.jobId)
  } catch {
    if (!controller.signal.aborted) detailError.value = '暂时无法读取该回测任务。'
  } finally {
    if (!controller.signal.aborted) loadingDetail.value = false
  }
}

function pendingStorageKey() {
  const accountId = authSession.value.user?.accountId
  return accountId ? pendingBacktestStorageKey(accountId) : ''
}

function restorePending() {
  pendingSubmission.value = null
  pendingMessage.value = ''
  const key = pendingStorageKey()
  if (!key || typeof sessionStorage === 'undefined') return
  try {
    const raw = sessionStorage.getItem(key)
    const parsed = parsePendingBacktestSubmission(raw ? JSON.parse(raw) : null)
    if (parsed) {
      pendingSubmission.value = parsed
      pendingMessage.value = `恢复待确认提交，幂等键 ${parsed.idempotencyKey}。`
    }
  } catch {
    pendingSubmission.value = null
  }
}

function persistPending(record) {
  pendingSubmission.value = record
  pendingMessage.value = ''
  const key = pendingStorageKey()
  if (!key || typeof sessionStorage === 'undefined') return
  try {
    sessionStorage.setItem(key, JSON.stringify(record))
  } catch {
    // The in-memory pending key still prevents duplicate submission in this mount.
  }
}

function clearPending(message = '') {
  pendingSubmission.value = null
  pendingMessage.value = message
  const key = pendingStorageKey()
  if (!key || typeof sessionStorage === 'undefined') return
  try {
    sessionStorage.removeItem(key)
  } catch {
    // Storage may be unavailable in private browsing.
  }
}

function errorDetail(error, fallback) {
  return error?.response?.data?.detail || error?.response?.data?.message || fallback
}

function explicitBusinessRejection(error) {
  return isExplicitBacktestRejection(error?.response?.status)
}

async function sendBacktest(key, input, retrying = false) {
  const busy = retrying ? pendingBusy : submitting
  busy.value = true
  try {
    const { data } = await api.post(BACKTEST_API_PATH, {
      taskType: BACKTEST_TASK_TYPE, idempotencyKey: key, input,
    }, { timeout: 30000 })
    const snapshot = parseJobSnapshot(data)
    if (!snapshot) throw new Error()
    clearPending(`幂等键 ${key} 已确认，任务号 ${snapshot.jobId}。`)
    jobs.value = [snapshot, ...jobs.value.filter(item => item.jobId !== snapshot.jobId)]
    selectedJobId.value = snapshot.jobId
    await openJob(snapshot.jobId)
    return true
  } catch (error) {
    const detail = errorDetail(error, '回测任务提交失败，请稍后重试。')
    if (explicitBusinessRejection(error)) {
      clearPending(`服务端已明确拒绝提交（${error.response.status}），待确认幂等键已清除。`)
      formError.value = detail
    } else {
      pendingMessage.value = `提交结果未知，已保留幂等键 ${key}。请先按该键查询或复用同一键重试，切勿用新键重复提交。`
      formError.value = detail
    }
    return false
  } finally {
    busy.value = false
  }
}

async function submit() {
  if (!canSubmit.value || pendingBusy.value) return
  const message = validateBacktestInput(form, selectedTemplate.value, catalog.value)
  formError.value = message
  if (message) return
  const input = buildBacktestInput(form, selectedTemplate.value, catalog.value?.engine, parameters[form.templateId] ?? {})
  if (pendingSubmission.value) {
    if (!pendingMatchesCurrent.value) {
      formError.value = '存在结果未知的待确认提交；请先按幂等键查询或复用原输入重试，完成后才能提交不同输入。'
      return
    }
    await sendBacktest(pendingSubmission.value.idempotencyKey, pendingSubmission.value.input)
    return
  }
  const key = newIdempotencyKey()
  const record = createPendingBacktestSubmission(key, input, new Date().toISOString())
  persistPending(record)
  await sendBacktest(record.idempotencyKey, record.input)
}

async function retryPending() {
  if (!pendingSubmission.value || pendingBusy.value || submitting.value) return
  formError.value = ''
  await sendBacktest(pendingSubmission.value.idempotencyKey, pendingSubmission.value.input, true)
}

async function recoverPending(silent = false) {
  if (!pendingSubmission.value || pendingBusy.value) return false
  pendingBusy.value = true
  if (!silent) pendingMessage.value = `正在按幂等键 ${pendingSubmission.value.idempotencyKey} 查询已登记任务…`
  try {
    const { data } = await api.get(BACKTEST_API_PATH, {
      params: { taskType: BACKTEST_TASK_TYPE, limit: 100 },
    })
    const parsed = parseJobList(data)
    if (!parsed) throw new Error()
    jobs.value = parsed
    const key = pendingSubmission.value.idempotencyKey
    const found = parsed.find(item => item.idempotencyKey === key)
    if (!found) {
      pendingMessage.value = `任务列表尚未找到幂等键 ${key}；可复用同一幂等键重试，服务端会按同键同参去重。`
      return false
    }
    formError.value = ''
    clearPending(`已按幂等键 ${key} 找回任务 ${found.jobId}。`)
    await openJob(found.jobId)
    return true
  } catch (error) {
    if (!silent) pendingMessage.value = errorDetail(error, '按幂等键查询失败，请稍后重试；待确认幂等键仍保留。')
    return false
  } finally {
    pendingBusy.value = false
  }
}

async function cancelJob(jobId) {
  if (!jobId) return
  try {
    const { data } = await api.post(`${BACKTEST_API_PATH}/${encodeURIComponent(jobId)}/cancel`, {})
    const snapshot = parseJobSnapshot(data)
    if (snapshot) jobs.value = jobs.value.map(item => item.jobId === snapshot.jobId ? snapshot : item)
    if (selectedJobId.value === jobId) await openJob(jobId)
  } catch (error) {
    detailError.value = error?.response?.data?.detail || '任务取消失败。'
  }
}

async function toggleType(enabled) {
  if (typeBusy.value) return
  typeBusy.value = true
  typeMessage.value = ''
  try {
    await api.post(`${BACKTEST_API_PATH}/types/${BACKTEST_TASK_TYPE}/${enabled ? 'enable' : 'disable'}`, {})
    await loadTypes()
    typeMessage.value = enabled ? '已启用该回测任务类型。' : '已停用该回测任务类型。'
  } catch (error) {
    typeMessage.value = error?.response?.data?.detail || '任务类型开关操作失败。'
  } finally {
    typeBusy.value = false
  }
}

function downloadCsv() {
  const view = result.value
  if (!view) return
  const url = URL.createObjectURL(new Blob(['\ufeff' + tradesCsv(view, currentJob.value)], { type: 'text/csv;charset=utf-8' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `回测成交明细-${currentJob.value?.jobId ?? 'backtest'}.csv`
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function downloadJson() {
  const view = result.value
  if (!view) return
  const payload = {
    jobId: currentJob.value?.jobId ?? null,
    idempotencyKey: currentJob.value?.idempotencyKey ?? null,
    inputDigest: currentJob.value?.inputDigest ?? view.inputDigest,
    requestDigest: currentJob.value?.requestDigest ?? null,
    strategyVersion: currentJob.value?.strategyVersion ?? view.strategyVersion,
    algorithmVersion: currentJob.value?.algorithmVersion ?? view.algorithmVersion,
    matchingRule: view.matchingRule || BACKTEST_MATCHING_RULE,
    executionMode: view.executionMode,
    executionValidation: view.executionValidation,
    startingBudget: view.startingBudget,
    budgetReferenceUsdt: view.budgetReferenceUsdt ?? BUDGET_REFERENCE_USDT,
    seed: view.seed,
    dataRange: view.dataRange,
    contract: view.contract,
    funding: view.funding,
    metrics: view.metrics,
    equity: view.equity,
    trades: view.trades,
    unfilledOrders: view.unfilled,
    reconciliation: view.reconciliation,
    warnings: view.warnings,
  }
  const url = URL.createObjectURL(new Blob([JSON.stringify(payload, null, 2)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `回测结果-${currentJob.value?.jobId ?? 'backtest'}.json`
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function jobStatusText(job) {
  return jobStatusLabel(job?.status ?? '', job?.statusLabel)
}

function statusTone(job) {
  if (isFailedStatus(job?.status)) return 'negative'
  if (isTerminalStatus(job?.status)) return 'positive'
  return ''
}

function subscriptionText() {
  const labels = { connecting: '连接中', streaming: '实时推送', retrying: '重连中', polling: '只读轮询', stopped: '已停止', failed: '连接失败' }
  return labels[subscriptionState.value.status] || subscriptionState.value.status
}

function metricLabel(key) {
  return {
    totalReturn: '总收益率（%）', endBalance: '期末权益（USDT）', totalNetPnl: '总净损益（USDT）',
    maxDrawdown: '最大回撤（USDT）', maxDdPercent: '最大回撤（%）', totalTradeCount: '成交笔数',
    totalCommission: '手续费合计（USDT）', totalSlippage: '滑点成本合计（USDT）',
    totalFunding: '资金费合计（USDT）', fundingPnl: '资金费损益（USDT）', totalDays: '回测交易日数',
    sharpeRatio: '夏普比率', winRate: '胜率', profitFactor: '盈亏比', averageTrade: '平均每笔损益',
    closedTradeCount: '已平仓交易数', openTradeCount: '未平仓交易数', startingEquity: '起始权益（USDT）',
    tradeNetPnl: '逐笔净损益（USDT）', endingUnrealizedPnl: '期末浮动盈亏（USDT）',
    endingPosition: '期末持仓（张）',
  }[key] || key
}

function metricText(key, value) {
  if (value === null || value === undefined) return '—'
  if (['totalReturn', 'maxDdPercent'].includes(key)) return `${amount.format(value)}%`
  if (['totalTradeCount', 'totalDays', 'closedTradeCount', 'openTradeCount'].includes(key)) return String(Math.round(value))
  return amount.format(value)
}

function executionModeText(mode) {
  return mode === 'research' ? '无资金约束研究回放'
    : mode === 'executable' ? '资金规模可执行验证'
      : '执行口径未知'
}

function booleanText(value) {
  if (typeof value !== 'boolean') return '未记录'
  return value ? '是' : '否'
}

function usdtText(value) {
  return value === null || value === undefined ? '—' : `${amount.format(value)} USDT`
}

function numberText(value) {
  return value === null || value === undefined ? '—' : amount.format(value)
}

function participationText(value) {
  if (value === null || value === undefined) return '—'
  return `${amount.format(value * 100)}%（${amount.format(value)}）`
}

function formatTime(value) {
  const parsed = typeof value === 'number' ? value : value ? Date.parse(value) : Number.NaN
  return Number.isFinite(parsed) ? date.format(new Date(parsed)) : (value || '未知')
}

watch(() => form.templateId, () => {
  form.strategyVersion = strategyVersions.value[0] ?? ''
  if (selectedTemplate.value && !allowedBarsFor(selectedTemplate.value).includes(form.bar)) {
    form.bar = allowedBarsFor(selectedTemplate.value)[0] ?? form.bar
  }
})
watch([() => form.startAt, () => form.endAt, () => form.bar], () => {
  if (barsLocked.value && rangeBarCount.value !== null) form.bars = rangeBarCount.value
})
watch([() => form.instId, () => form.bar, availableTemplates], () => {
  if (availableTemplates.value.length > 0 && !availableTemplates.value.some(item => item.id === form.templateId)) {
    form.templateId = availableTemplates.value[0].id
  }
})
watch(() => form.instId, instId => {
  if (!instId.endsWith('-SWAP')) {
    form.includeFunding = false
    form.leverage = 1
  }
  void loadInstrumentSpec(instId)
}, { immediate: true })

onMounted(async () => {
  await loadCatalog()
  if (!operator.value) return
  restorePending()
  await Promise.all([loadJobs(), loadTypes()])
  if (pendingSubmission.value) {
    const existing = jobs.value.find(item => item.idempotencyKey === pendingSubmission.value.idempotencyKey)
    if (existing) {
      clearPending(`已按幂等键找回任务 ${existing.jobId}。`)
      await openJob(existing.jobId)
      return
    }
    if (await recoverPending(true)) return
  }
  const initialJob = typeof route?.query?.backtestJob === 'string' ? route.query.backtestJob.trim() : ''
  if (initialJob) await openJob(initialJob)
})
onBeforeUnmount(() => {
  stopWatching()
  activeCatalog?.abort()
  activeJobs?.abort()
  activeDetail?.abort()
  activeInstrument?.abort()
})
</script>

<template>
  <section class="panel research-backtest" aria-labelledby="research-backtest-title">
    <header>
      <h2 id="research-backtest-title">历史回测任务</h2>
      <p>固定历史输入、撮合规则、下单约束与成本，按任务号保存成交明细、净值、指标与未成交原因。同一输入与版本重跑，交易明细与指标应一致。</p>
    </header>

    <p v-if="!operator" class="negative" role="alert">当前账号没有回测研究权限，请使用操作员账号。</p>

    <section v-if="operator && pendingSubmission" class="backtest-pending" data-testid="backtest-pending" aria-label="待确认回测提交">
      <div>
        <strong>待确认提交</strong>
        <p>幂等键 <code>{{ pendingSubmission.idempotencyKey }}</code> · 保存时间 {{ formatTime(pendingSubmission.createdAt) }}</p>
        <p v-if="pendingMessage" role="status">{{ pendingMessage }}</p>
        <p v-if="!pendingMatchesCurrent">当前表单与待确认输入不同；请先查询或复用原输入重试，避免生成重复任务。</p>
      </div>
      <div class="backtest-actions">
        <button class="outline-action" type="button" :disabled="pendingBusy || submitting" @click="recoverPending(false)">{{ pendingBusy ? '正在查询…' : '按幂等键查询' }}</button>
        <button class="outline-action" type="button" :disabled="pendingBusy || submitting" @click="retryPending">复用同一键重试提交</button>
      </div>
    </section>

    <form v-if="operator" @submit.prevent="submit">
      <div class="backtest-fields">
        <label>策略版本
          <select v-model="form.templateId" :disabled="submitting">
            <option v-for="item in availableTemplates" :key="item.id" :value="item.id">{{ item.name || item.id }}（{{ item.id }}）</option>
          </select>
        </label>
        <label>版本
          <select v-model="form.strategyVersion" :disabled="submitting">
            <option v-for="version in strategyVersions" :key="version" :value="version">{{ version }}</option>
          </select>
        </label>
        <label>品种
          <select v-model="form.instId" :disabled="submitting">
            <option v-for="symbol in catalog?.symbols ?? []" :key="symbol" :value="symbol">{{ symbol }}</option>
          </select>
        </label>
        <label>周期
          <select v-model="form.bar" :disabled="submitting">
            <option v-for="bar in bars" :key="bar" :value="bar">{{ bar }}</option>
          </select>
        </label>
        <label>K 线根数（含预热；{{ barsLocked ? '按区间自动计算' : `${minimumBars}–${catalog?.maxBars ?? 3000}` }}）
          <input v-model.number="form.bars" type="number" :min="minimumBars" :max="catalog?.maxBars ?? 3000" :disabled="barsLocked" required />
        </label>
        <label>{{ form.executionMode === 'executable' ? '可执行本金（USDT）' : '研究起始预算（USDT）' }}
          <input v-model.number="form.capital" type="number" min="10" max="100000000" step="any" required />
        </label>
        <label>执行口径
          <select v-model="form.executionMode" :disabled="submitting">
            <option value="executable">资金规模可执行验证</option>
            <option value="research">无资金约束研究回放</option>
          </select>
        </label>
        <label v-if="form.executionMode === 'executable'">{{ isSwap ? '杠杆倍数' : '杠杆倍数（现货固定 1）' }}
          <input v-model.number="form.leverage" type="number" min="1" max="100" step="any"
                 :disabled="!isSwap" required />
        </label>
        <label v-if="form.executionMode === 'executable'">单 K 线最大成交量参与率
          <input v-model.number="form.maxVolumeParticipationRate" type="number" min="0.000001" max="1"
                 step="any" required />
        </label>
        <label>单边手续费（%）
          <input v-model.number="form.ratePercent" type="number" min="0" max="1" step="any" required />
        </label>
        <label>单边滑点（USDT）
          <input v-model.number="form.slippage" type="number" min="0" max="100000" step="any" required />
        </label>
        <label>合约乘数
          <input v-model.number="form.size" type="number" min="0.000001" max="100" step="any" required />
        </label>
        <label>最小价格步长
          <input v-model.number="form.priceTick" type="number" min="0.00000001" max="10000" step="any" required />
        </label>
        <label>最小下单量
          <input v-model.number="form.minSize" type="number" min="0.000001" max="100" step="any" required />
        </label>
        <label>下单步长
          <input v-model.number="form.lotSize" type="number" min="0.000001" max="100" step="any" required />
        </label>
        <label>随机种子
          <input v-model.number="form.seed" type="number" min="0" max="2147483647" step="1" required />
        </label>
        <label>区间开始（UTC，可留空）
          <input v-model="form.startAt" type="datetime-local" />
        </label>
        <label>区间结束（UTC，可留空）
          <input v-model="form.endAt" type="datetime-local" />
        </label>
        <label class="backtest-toggle">资金费口径
          <select v-model="form.includeFunding">
            <option :value="false">仅交易成本</option>
            <option :value="true" :disabled="!isSwap">交易成本与历史资金费</option>
          </select>
        </label>
      </div>

      <details v-if="selectedTemplate?.parameters?.length" class="backtest-parameters">
        <summary>策略参数（{{ selectedTemplate.parameters.length }} 项）</summary>
        <div class="backtest-fields">
          <label v-for="field in selectedTemplate.parameters" :key="field.key">{{ field.label || field.key }}
            <input v-if="field.type === 'boolean'" v-model="parameters[form.templateId][field.key]" type="checkbox" />
            <input v-else v-model.number="parameters[form.templateId][field.key]" type="number"
                   :min="field.min" :max="field.max" :step="field.type === 'integer' ? 1 : 'any'" />
          </label>
        </div>
      </details>

      <p class="backtest-meta">撮合规则 {{ BACKTEST_MATCHING_RULE }} · {{ form.executionMode === 'executable' ? '可执行本金' : '研究起始预算' }} {{ amount.format(form.capital) }} USDT（参考 {{ BUDGET_REFERENCE_USDT }} USDT，仅作对照，不是默认额度）。</p>
      <p v-if="form.executionMode === 'research'" class="backtest-boundary backtest-boundary-warning"
         data-testid="backtest-research-form-warning">
        <strong>无资金约束研究回放</strong>：不限制本金、杠杆或现货购买力及流动性，名义成交可超过本金；不得据此判断资金可执行性。
      </p>
      <p v-else class="backtest-boundary" data-testid="backtest-executable-form-boundary">
        <strong>资金规模可执行验证</strong>：冻结本金、{{ isSwap ? '杠杆' : '现货购买力' }}、已占用/预留/可用资金、数量规格和单 K 线成交量参与率；资金或流动性不足时记录为拒绝或未成交。
      </p>
      <p class="backtest-matching-boundary" data-testid="backtest-matching-form-boundary">
        理想撮合边界：下一根 K 线开盘 OHLC，不模拟盘口深度、部分成交、盘中路径或强平。
      </p>
      <p class="backtest-meta">起止时间为 UTC、含预热的完整输入区间；填写起止时间后根数自动计算并锁定。留空时按根数取最新连续已收盘窗口。</p>
      <p v-if="instrumentLoading" role="status">正在读取公开合约规格…</p>
      <p v-if="instrumentSpec" class="backtest-meta">公开合约规格：面值 {{ instrumentSpec.ctVal }} · 最小量 {{ instrumentSpec.minSz }} · 步长 {{ instrumentSpec.lotSz }} · 价格刻度 {{ instrumentSpec.tickSz }}（当前表单按不低于该规格取值，提交时由服务端一并冻结）。</p>
      <p v-if="!isSwap" class="backtest-meta">现货口径只计交易成本；资金费需选择 USDT 永续合约。</p>
      <p v-if="instrumentError" role="alert">{{ instrumentError }} <button class="outline-action" type="button" @click="loadInstrumentSpec(form.instId)">重试读取规格</button></p>
      <div class="backtest-actions">
        <button class="outline-action" type="submit" :disabled="!canSubmit">{{ submitting ? '正在提交…' : pendingSubmission && pendingMatchesCurrent ? '复用同一幂等键重试' : '发起回测任务' }}</button>
        <button class="outline-action" type="button" :disabled="submitting" @click="form.capital = BUDGET_REFERENCE_USDT">采用参考预算 {{ BUDGET_REFERENCE_USDT }} USDT</button>
        <span v-if="jobsDisabled" class="negative">研究任务总开关当前未启用。</span>
        <span v-else-if="backtestType && !backtestType.configured" class="negative">该回测任务类型未配置。</span>
        <span v-else-if="typeState && !backtestType" class="negative">该回测任务类型未配置。</span>
        <span v-else-if="typeDisabled" class="negative">该回测任务类型当前已停用。</span>
        <button v-if="backtestType && !backtestType.enabled" class="outline-action" type="button" :disabled="typeBusy" @click="toggleType(true)">启用该任务类型</button>
      </div>
      <p v-if="catalogLoading" role="status">正在读取策略目录…</p>
      <p v-if="catalogError" role="alert">{{ catalogError }} <button class="outline-action" type="button" @click="loadCatalog">重试</button></p>
      <p v-if="formError" class="negative" role="alert">{{ formError }}</p>
    </form>

    <section v-if="operator" class="backtest-jobs" aria-label="回测任务列表">
      <header class="backtest-subhead">
        <h3>任务记录</h3>
        <div class="backtest-actions backtest-lookup">
          <input v-model.trim="manualJobId" aria-label="按任务号打开" placeholder="输入任务号" @keyup.enter="openJob(manualJobId)" />
          <button class="outline-action" type="button" :disabled="!manualJobId" @click="openJob(manualJobId)">按任务号打开</button>
          <button class="outline-action" type="button" :disabled="loadingJobs" @click="loadJobs">刷新列表</button>
          <button v-if="backtestType?.configured" class="outline-action" type="button" :disabled="typeBusy" @click="toggleType(!backtestType.enabled)">{{ backtestType.enabled ? '停用该任务类型' : '启用该任务类型' }}</button>
          <span v-else-if="backtestType" class="negative">未配置</span>
          <button v-else class="outline-action" type="button" :disabled="typeBusy" @click="toggleType(true)">启用该任务类型</button>
        </div>
      </header>
      <p v-if="typeMessage" role="status">{{ typeMessage }}</p>
      <p v-if="typeError" role="alert">{{ typeError }}</p>
      <p v-if="jobsError" role="alert">{{ jobsError }}</p>
      <p v-if="loadingJobs" role="status">正在读取任务列表…</p>
      <p v-if="!loadingJobs && !jobs.length" class="backtest-empty">还没有历史回测任务。</p>
      <ul v-else class="backtest-job-list">
        <li v-for="job in jobs" :key="job.jobId">
          <button type="button" class="backtest-job" :aria-pressed="job.jobId === selectedJobId" @click="openJob(job.jobId)">
            <span class="backtest-job-title">{{ job.jobId }}</span>
            <span :class="['backtest-job-status', statusTone(job)]">{{ jobStatusText(job) }}</span>
            <span class="backtest-job-meta">{{ job.strategyVersion || '版本未知' }} · {{ job.inputDigest ? job.inputDigest.slice(0, 12) : '无输入摘要' }}</span>
            <span class="backtest-job-time">{{ formatTime(job.createdAt) }}</span>
          </button>
        </li>
      </ul>
    </section>

    <section v-if="operator && selectedJobId" class="backtest-detail" aria-label="回测任务详情">
      <header class="backtest-subhead">
        <h3>任务 {{ selectedJobId }}</h3>
        <div class="backtest-actions">
          <button v-if="currentJob && !isTerminalStatus(currentJob.status)" class="outline-action" type="button" @click="cancelJob(selectedJobId)">取消任务</button>
          <a class="outline-action" :href="exportUrl(selectedJobId, 'json')" download>导出 JSON</a>
          <a class="outline-action" :href="exportUrl(selectedJobId, 'csv')" download>导出 CSV</a>
          <button class="outline-action" type="button" :disabled="!result" @click="downloadCsv">本地导出成交明细</button>
          <button class="outline-action" type="button" :disabled="!result" @click="downloadJson">本地导出结果</button>
        </div>
      </header>
      <p v-if="loadingDetail" role="status">正在读取任务详情…</p>
      <p v-if="detailError" role="alert">{{ detailError }}</p>
      <template v-if="jobDetail">
        <dl class="backtest-facts">
          <dt>状态</dt><dd>{{ jobStatusText(jobDetail) }}</dd>
          <dt>策略模板</dt><dd>{{ jobDetail.strategyTemplateId || '未记录' }}</dd>
          <dt>策略版本</dt><dd>{{ jobDetail.strategyVersion || '未记录' }}</dd>
          <dt>算法版本</dt><dd>{{ jobDetail.algorithmVersion || '未记录' }}</dd>
          <dt>{{ result?.executionMode === 'executable' ? '可执行本金' : '研究起始预算' }}</dt>
          <dd>{{ jobDetail.startingBudget === null ? '未记录' : amount.format(jobDetail.startingBudget) + ' USDT' }}（参考 {{ jobDetail.budgetReferenceUsdt ?? BUDGET_REFERENCE_USDT }} USDT，仅作对照）</dd>
          <dt>幂等键</dt><dd>{{ jobDetail.idempotencyKey || '未记录' }}</dd>
          <dt>输入摘要</dt><dd>{{ jobDetail.inputDigest || '未记录' }}</dd>
          <dt>请求摘要</dt><dd>{{ jobDetail.requestDigest || '未记录' }}</dd>
          <dt>事件订阅</dt><dd>{{ subscriptionText() }}<template v-if="subscriptionState.lastError"> · {{ subscriptionState.lastError }}</template></dd>
          <dt>失败原因</dt><dd>{{ jobDetail.error || '无' }}</dd>
        </dl>
        <template v-if="result">
          <div v-if="!result.executionValidation" class="backtest-boundary backtest-boundary-danger"
               role="alert" data-testid="backtest-execution-unknown">
            <strong>执行口径未知，不能视为资金可执行验证</strong>
            <p>该结果缺少完整、可校验的执行验证信息；仅可按历史研究结果查看，不能用于判断本金、杠杆、购买力或流动性是否可执行。</p>
          </div>
          <div v-else-if="result.executionValidation.mode === 'research'"
               class="backtest-boundary backtest-boundary-warning" role="alert"
               data-testid="backtest-research-result-warning">
            <strong>无资金约束回放</strong>
            <p>本次没有资金约束：不限制本金、杠杆或现货购买力及流动性，名义成交可超过本金，不得据此判断可执行性。</p>
          </div>
          <div v-else class="backtest-boundary backtest-boundary-ok"
               data-testid="backtest-executable-result-boundary">
            <strong>资金规模可执行验证</strong>
            <p>本金、杠杆或现货购买力、已占用/预留/可用资金、数量规格和单 K 线成交量参与率已冻结；受限委托记录为拒绝或未成交。</p>
          </div>
          <p class="backtest-matching-boundary" data-testid="backtest-matching-result-boundary">
            理想撮合边界：下一根 K 线开盘 OHLC，无盘口深度/部分成交/盘中路径/强平。
          </p>
          <dl class="backtest-facts">
            <dt>结果起始预算</dt>
            <dd>{{ result.startingBudget === null ? '未记录' : amount.format(result.startingBudget) + ' USDT' }}（必须与任务记录一致）</dd>
            <dt>撮合规则</dt><dd>{{ result.matchingRule || BACKTEST_MATCHING_RULE }}</dd>
            <dt>执行口径</dt>
            <dd>{{ result.executionValidation ? executionModeText(result.executionValidation.mode) : '执行口径未知' }}</dd>
            <dt>随机种子</dt><dd>{{ result.seed === null ? '未记录' : result.seed }}</dd>
            <dt>输入区间（含预热）</dt>
            <dd>{{ formatTime(result.dataRange.inputStart || jobDetail.input?.startAt) }} 至 {{ formatTime(result.dataRange.inputEnd || jobDetail.input?.endAt) }}<template v-if="result.dataRange.bars !== null"> · 共 {{ result.dataRange.bars }} 根</template></dd>
            <dt>实际交易区间</dt>
            <dd>{{ formatTime(result.dataRange.start) }} 至 {{ formatTime(result.dataRange.end) }}</dd>
            <dt>合约约束</dt>
            <dd v-if="result.contract">面值 {{ result.contract.ctVal ?? result.contract.size ?? '—' }} · 最小量 {{ result.contract.minSz ?? result.contract.minSize ?? '—' }} · 步长 {{ result.contract.lotSz ?? result.contract.lotSize ?? '—' }} · 价格刻度 {{ result.contract.tickSz ?? result.contract.priceTick ?? '—' }}</dd>
            <dd v-else>未冻结</dd>
            <dt>资金费口径</dt>
            <dd>{{ result.funding.enabled === null ? '未记录' : result.funding.enabled ? '启用' : '关闭' }} · 结算事件 {{ result.funding.configuredEvents === null ? '—' : result.funding.configuredEvents }}，实际扣收 {{ result.funding.chargedEvents === null ? '—' : result.funding.chargedEvents }} · 净额 {{ result.funding.pnl === null ? '未记录' : amount.format(result.funding.pnl) + ' USDT' }}（负为支出）</dd>
          </dl>
          <dl v-if="result.executionValidation" class="backtest-facts">
            <dt>资金模型</dt><dd>{{ result.executionValidation.fundsModel }}</dd>
            <dt>资本约束 / 流动性约束</dt>
            <dd>{{ booleanText(result.executionValidation.capitalConstrained) }} / {{ booleanText(result.executionValidation.liquidityConstrained) }}</dd>
            <dt>{{ result.executionValidation.mode === 'executable' ? '冻结本金' : '起始预算（仅归一化）' }}</dt>
            <dd>{{ usdtText(result.executionValidation.constraints.startingCapital) }}</dd>
            <dt>杠杆 / 现货购买力</dt>
            <dd>杠杆 {{ numberText(result.executionValidation.constraints.leverage) }} · 最大杠杆 {{ numberText(result.executionValidation.constraints.maxLeverage) }} · 现货购买力 {{ usdtText(result.executionValidation.constraints.spotBuyingPower) }}</dd>
            <dt>流动性口径</dt>
            <dd>{{ result.executionValidation.constraints.liquidityPolicy }} · 单 K 线最大参与率 {{ participationText(result.executionValidation.constraints.maxVolumeParticipationRate) }} · 成交单位 {{ result.executionValidation.constraints.volumeUnit }}</dd>
            <dt>数量规格口径</dt><dd>{{ result.executionValidation.constraints.quantityRule }}</dd>
            <dt>初始资金 / 期末占用 / 期末预留 / 期末可用</dt>
            <dd>{{ usdtText(result.executionValidation.capitalUsage.initialCapital) }} / {{ usdtText(result.executionValidation.capitalUsage.endingOccupiedCapital) }} / {{ usdtText(result.executionValidation.capitalUsage.endingReservedCapital) }} / {{ usdtText(result.executionValidation.capitalUsage.endingAvailableCapital) }}</dd>
            <dt>峰值单笔名义额</dt><dd>{{ usdtText(result.executionValidation.capitalUsage.peakOrderNotional) }}</dd>
            <dt>拒绝 / 流动性顺延 / 期末未成交</dt>
            <dd>{{ numberText(result.executionValidation.counts.rejectedOrders) }} / {{ numberText(result.executionValidation.counts.liquidityDeferredOrders) }} / {{ numberText(result.executionValidation.counts.unfilledAtEnd) }}</dd>
            <dt>撮合模型</dt><dd>{{ result.executionValidation.matchingModel }}</dd>
            <dt>理想撮合标记</dt><dd>{{ booleanText(result.executionValidation.idealizedMatching) }}</dd>
          </dl>
          <template v-if="result.executionValidation?.limitations.length">
            <h4>执行验证边界</h4>
            <ul class="backtest-unfilled">
              <li v-for="(limitation, index) in result.executionValidation.limitations" :key="index">{{ limitation }}</li>
            </ul>
          </template>

          <h4>指标</h4>
          <dl class="backtest-facts">
            <template v-for="(value, key) in result.metrics" :key="key">
              <dt>{{ metricLabel(key) }}</dt><dd>{{ metricText(key, value) }}</dd>
            </template>
          </dl>

          <h4>首尾权益与逐笔损益核对</h4>
          <dl class="backtest-facts">
            <dt>期初权益</dt><dd>{{ result.reconciliation.startingEquity === null ? '—' : amount.format(result.reconciliation.startingEquity) }}</dd>
            <dt>期末权益</dt><dd>{{ result.reconciliation.endingEquity === null ? '—' : amount.format(result.reconciliation.endingEquity) }}</dd>
            <dt>权益净损益</dt><dd>{{ result.reconciliation.equityNetPnl === null ? '—' : amount.format(result.reconciliation.equityNetPnl) }}</dd>
            <dt>逐笔净损益</dt><dd>{{ result.reconciliation.tradeNetPnl === null ? '—' : amount.format(result.reconciliation.tradeNetPnl) }}</dd>
            <dt v-if="result.metrics.endingUnrealizedPnl !== undefined">期末浮动盈亏</dt>
            <dd v-if="result.metrics.endingUnrealizedPnl !== undefined">{{ metricText('endingUnrealizedPnl', result.metrics.endingUnrealizedPnl) }}</dd>
            <dt>差异</dt>
            <dd :class="result.reconciliation.reconciled === false ? 'negative' : ''">{{ result.reconciliation.difference === null ? '—' : amount.format(result.reconciliation.difference) }}</dd>
            <dt>权益恒等式误差</dt><dd>{{ result.reconciliation.identityError === null ? '—' : amount.format(result.reconciliation.identityError) }}</dd>
            <dt>报表与账本差异</dt><dd>{{ result.reconciliation.reportedMinusLedger === null ? '—' : amount.format(result.reconciliation.reportedMinusLedger) }}</dd>
            <dt>最大日权益误差</dt><dd>{{ result.reconciliation.maxDailyError === null ? '—' : amount.format(result.reconciliation.maxDailyError) }}</dd>
            <dt>核对结论</dt>
            <dd>{{ result.reconciliation.reconciled === null ? '无法核对' : result.reconciliation.reconciled ? '一致' : '不一致' }}</dd>
            <dt>核对来源</dt><dd>{{ result.reconciliation.source === 'backend' ? '服务端记录' : result.reconciliation.source === 'derived' ? '页面按成交与净值推导' : '缺少数据' }}</dd>
            <template v-if="result.reconciliation.identity">
              <dt>核对恒等式</dt><dd>{{ result.reconciliation.identity }}</dd>
            </template>
          </dl>

          <h4>成交明细（{{ result.trades.length }} 笔）</h4>
          <p v-if="!result.trades.length">本次没有成交记录。</p>
          <div v-else class="backtest-table-wrap" role="region" aria-label="成交明细表" tabindex="0">
            <table class="backtest-table">
              <thead><tr><th scope="col">成交时间</th><th scope="col">报单时间</th><th scope="col">延迟 K 线</th><th scope="col">方向</th><th scope="col">开平</th><th scope="col">价格</th><th scope="col">数量</th><th scope="col">手续费</th><th scope="col">滑点</th><th scope="col">资金费</th><th scope="col">净损益</th></tr></thead>
              <tbody>
                <tr v-for="trade in result.trades" :key="trade.tradeId + trade.datetime">
                  <td>{{ trade.datetime }}</td>
                  <td>{{ trade.submittedAt || '—' }}</td>
                  <td>{{ trade.barsToFill === null ? '—' : trade.barsToFill }}</td>
                  <td>{{ trade.direction }}</td>
                  <td>{{ trade.offset }}</td>
                  <td>{{ trade.price === null ? '—' : amount.format(trade.price) }}</td>
                  <td>{{ trade.volume === null ? '—' : amount.format(trade.volume) }}</td>
                  <td>{{ trade.fee === null ? '—' : amount.format(trade.fee) }}</td>
                  <td>{{ trade.slippage === null ? '—' : amount.format(trade.slippage) }}</td>
                  <td>{{ trade.fundingFee === null ? '—' : amount.format(trade.fundingFee) }}</td>
                  <td :class="trade.netPnl > 0 ? 'positive' : trade.netPnl < 0 ? 'negative' : ''">{{ trade.netPnl === null ? '—' : amount.format(trade.netPnl) }}</td>
                </tr>
              </tbody>
            </table>
          </div>

          <h4>净值（{{ result.equity.length }} 点）</h4>
          <div v-if="result.equity.length" class="backtest-table-wrap" role="region" aria-label="净值表" tabindex="0">
            <table class="backtest-table">
              <thead><tr><th scope="col">日期</th><th scope="col">权益</th><th scope="col">回撤</th><th scope="col">当日净损益</th></tr></thead>
              <tbody>
                <tr v-for="point in result.equity" :key="point.date">
                  <td>{{ point.date }}</td>
                  <td>{{ point.balance === null ? '—' : amount.format(point.balance) }}</td>
                  <td>{{ point.drawdown === null ? '—' : amount.format(point.drawdown) }}</td>
                  <td>{{ point.netPnl === null ? '—' : amount.format(point.netPnl) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else>没有净值记录。</p>

          <h4>未成交原因与拒绝记录（{{ result.unfilled.length }} 条）</h4>
          <p v-if="!result.unfilled.length">没有未成交或拒绝记录。</p>
          <ul v-else class="backtest-unfilled backtest-unfilled-audit" data-testid="backtest-unfilled-audit">
            <li v-for="(item, index) in result.unfilled" :key="index" class="backtest-unfilled-item">
              <div>
                <strong>{{ item.datetime || '时间未知' }} · {{ backtestUnfilledReasonText(item) }}</strong>
                <code v-if="item.reasonCode || item.reason">{{ item.reasonCode || item.reason }}</code>
                <span v-if="item.status">状态 {{ item.status }}</span>
                <span v-if="item.side">方向 {{ item.side }}</span>
                <span v-if="item.price !== null">价格 {{ amount.format(item.price) }}</span>
              </div>
              <div v-if="item.requestedVolume !== null || item.normalisedVolume !== null || item.fillableVolume !== null || item.liquidityCap !== null">
                <span v-if="item.requestedVolume !== null">申请数量 {{ amount.format(item.requestedVolume) }}</span>
                <span v-if="item.normalisedVolume !== null">规格化数量 {{ amount.format(item.normalisedVolume) }}</span>
                <span v-if="item.fillableVolume !== null">可成交数量 {{ amount.format(item.fillableVolume) }}</span>
                <span v-if="item.liquidityCap !== null">流动性上限 {{ amount.format(item.liquidityCap) }}</span>
              </div>
              <div v-if="item.requiredFunds !== null || item.availableFunds !== null || item.occupiedFunds !== null || item.reservedFunds !== null">
                <span v-if="item.requiredFunds !== null">所需资金 {{ usdtText(item.requiredFunds) }}</span>
                <span v-if="item.availableFunds !== null">可用资金 {{ usdtText(item.availableFunds) }}</span>
                <span v-if="item.occupiedFunds !== null">已占用资金 {{ usdtText(item.occupiedFunds) }}</span>
                <span v-if="item.reservedFunds !== null">预留资金 {{ usdtText(item.reservedFunds) }}</span>
              </div>
              <div v-if="item.liquidityBlockedBars !== null">
                流动性受限 K 线 {{ numberText(item.liquidityBlockedBars) }} 根
              </div>
              <div v-if="item.detail">{{ item.detail }}</div>
            </li>
          </ul>

          <h4>口径与告警</h4>
          <ul v-if="result.warnings.length" class="backtest-unfilled">
            <li v-for="(warning, index) in result.warnings" :key="index">{{ warning }}</li>
          </ul>
          <p v-else>没有额外告警。</p>
        </template>
      </template>
    </section>
  </section>
</template>

<style scoped>
.research-backtest{min-width:0;display:grid;gap:14px}
.research-backtest header p{margin-top:6px;font-size:12px;color:var(--muted);line-height:1.7}
.backtest-fields{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,190px),1fr));gap:10px;margin-top:12px}
.backtest-fields label{display:grid;gap:5px;font-size:12px;color:var(--muted)}
.backtest-fields :is(input,select){min-height:38px;width:100%;padding:6px 8px;color:var(--ink);background:var(--surface);border:1px solid var(--control-edge);border-radius:4px}
.backtest-fields input[type=checkbox]{min-height:auto;width:auto}
.backtest-parameters{margin-top:12px;border:1px solid var(--line);border-radius:5px;padding:8px 12px}
.backtest-parameters summary{cursor:pointer;font-size:13px}
.backtest-meta{margin-top:12px;font-size:12px;color:var(--muted);line-height:1.7}
.backtest-boundary{margin:12px 0 0;padding:10px 12px;border:1px solid var(--line);border-left:3px solid var(--accent);border-radius:5px;background:var(--paper);font-size:12px;line-height:1.7;overflow-wrap:anywhere}
.backtest-boundary p{margin:4px 0 0;color:var(--muted)}
.backtest-boundary-warning{border-left-color:var(--warning, #d6a100);background:var(--paper)}
.backtest-boundary-danger{border-left-color:var(--negative, #b42318)}
.backtest-boundary-ok{border-left-color:var(--positive, #16803c)}
.backtest-matching-boundary{margin:8px 0 0;font-size:12px;color:var(--muted);line-height:1.7}
.backtest-actions{display:flex;flex-wrap:wrap;align-items:center;gap:8px;margin-top:12px}
.backtest-lookup{margin-top:0}
.backtest-lookup input{min-height:36px;padding:6px 8px;color:var(--ink);background:var(--surface);border:1px solid var(--control-edge);border-radius:4px;font-size:12px;max-width:190px}
.backtest-pending{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:10px;border:1px solid var(--warning, #d6a100);background:var(--paper);border-radius:5px;padding:10px 12px;font-size:12px}
.backtest-pending p{margin:4px 0 0;color:var(--muted);line-height:1.7;overflow-wrap:anywhere}
.backtest-pending code{font-family:var(--mono);color:var(--ink)}
.backtest-subhead{display:flex;flex-wrap:wrap;align-items:center;justify-content:space-between;gap:8px;margin-top:6px}
.backtest-subhead h3{margin:0;font-size:15px}
.backtest-job-list{list-style:none;margin:10px 0 0;padding:0;display:grid;gap:6px}
.backtest-job{width:100%;display:grid;grid-template-columns:minmax(0,1.4fr) auto minmax(0,1fr) auto;gap:10px;align-items:center;text-align:left;background:var(--surface);border:1px solid var(--line);border-radius:5px;padding:8px 10px;font-size:12px}
.backtest-job:hover,.backtest-job[aria-pressed=true]{background:var(--accent-soft);border-color:var(--accent)}
.backtest-job-title{font-family:var(--mono);overflow-wrap:anywhere}
.backtest-job-meta,.backtest-job-time{color:var(--muted);overflow-wrap:anywhere}
.backtest-facts{display:grid;grid-template-columns:repeat(auto-fit,minmax(min(100%,260px),1fr));gap:4px 14px;margin:10px 0 0;font-size:12px}
.backtest-facts dt{color:var(--muted)}
.backtest-facts dd{margin:0;font-family:var(--mono);overflow-wrap:anywhere}
.backtest-table-wrap{overflow-x:auto;margin-top:8px}
.backtest-table{width:100%;border-collapse:collapse;font-size:12px}
.backtest-table :is(th,td){padding:6px 8px;text-align:right;white-space:nowrap;border-bottom:1px solid var(--line)}
.backtest-table :is(th,td):first-child{text-align:left}
.backtest-table thead{color:var(--muted)}
.backtest-table tbody :is(th,td){font-family:var(--mono)}
.backtest-unfilled{margin:8px 0 0;padding-inline-start:20px;font-size:12px;color:var(--muted);line-height:1.8}
.backtest-unfilled-audit{display:grid;gap:8px;padding-inline-start:20px}
.backtest-unfilled-item{display:grid;gap:3px;overflow-wrap:anywhere}
.backtest-unfilled-item>div:not(:first-child){font-size:11px;color:var(--muted)}
.backtest-unfilled-item span+span{margin-left:10px}
.backtest-unfilled-item code{margin-left:8px;font-family:var(--mono);color:var(--ink)}
.backtest-empty{font-size:12px;color:var(--muted);margin-top:8px}
h4{margin:16px 0 0;font-size:13px}
@media(max-width:640px){
  .backtest-job{grid-template-columns:minmax(0,1fr) auto}
  .backtest-job-meta,.backtest-job-time{grid-column:1 / -1}
}
</style>
