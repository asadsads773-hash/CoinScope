<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import api from '../utils/api.js'
import { authSession } from '../utils/authSession.js'
import { quantBars } from '../utils/quantBacktest.js'
import {
  FACTOR_TRIAL_CATEGORY_LABELS,
  canCancelFactorTask,
  canDisableFactorTask,
  canEnableFactorTask,
  canManageFactorTasks,
  collectFactorCandidates,
  createFactorTaskPanelController,
  factorTaskStatusLabel,
  factorTaskTriggerLabel,
  summarizeFactorTrials,
} from '../utils/factorTaskPanel.ts'
import type {
  FactorTaskPanelState,
  FactorTaskTransport,
} from '../utils/factorTaskPanel.ts'
import type { FactorTaskRequest, FactorTaskSummary, FactorTrial } from '../types/factorTasks.ts'
import type { AuthSnapshot } from '../types/transport.ts'

interface ContractOption {
  instId: string
  label?: string
}

interface LegacyFactorRow {
  id: string
  latestPercentile: number | null
  development: { rankIc: number | null; samples: number }
  holdout: { rankIc: number | null; samples: number }
}

interface LegacyResult {
  instId: string
  factors: LegacyFactorRow[]
}

interface LegacyUnavailable {
  instId: string
  detail: string
}

interface LegacyReport {
  snapshot: { bar: string; closedThrough: number }
  holdoutFrom: number
  results: LegacyResult[]
  unavailable: LegacyUnavailable[]
}

const props = withDefaults(defineProps<{
  options: ContractOption[]
  status?: string
  unavailable?: boolean
  visible?: boolean
}>(), {
  status: '',
  unavailable: false,
  visible: true,
})
const emit = defineEmits<{
  retry: []
  review: [instId: string, bar: string]
}>()

const route = useRoute()
const router = useRouter()
const factors = [
  { id: 'momentum', label: '价格动量' },
  { id: 'deviation', label: '价格偏离' },
  { id: 'volatility', label: '实现波动率' },
]
const instIds = ref<string[]>([])
const bar = ref('4H')
const bars = ref(300)
const horizon = ref(3)
const factor = ref('momentum')
const report = ref<LegacyReport | null>(null)
const loading = ref(false)
const error = ref('')
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const percentile = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 })
const ic = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 3, maximumFractionDigits: 3, signDisplay: 'exceptZero' })
let active: AbortController | undefined
let initialized = false

const rows = computed(() => (report.value?.results || []).map(row => ({
  instId: row.instId,
  ...(row.factors.find(item => item.id === factor.value) ?? {
    id: factor.value,
    latestPercentile: null,
    development: { rankIc: null, samples: 0 },
    holdout: { rankIc: null, samples: 0 },
  }),
})).sort((a, b) => (b.latestPercentile ?? -1) - (a.latestPercentile ?? -1)))

const session = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot
const user = computed(() => session().user)
const canManageTasks = computed(() => canManageFactorTasks(user.value))
const operator = canManageTasks
const currentJobId = computed(() => (typeof route.query.job === 'string' && route.query.job.trim() !== ''
  ? route.query.job
  : null))

const emptyTaskState = (): FactorTaskPanelState => ({
  tasks: [],
  schedule: { enabled: false, workerEnabled: false },
  detail: null,
  selectedId: null,
  loadingList: false,
  loadingDetail: false,
  submitting: false,
  error: '',
  actionError: '',
  pendingSubmission: null,
})
const taskState = ref<FactorTaskPanelState>(emptyTaskState())
const scheduleSaving = ref(false)
const actionBusy = ref('')
const copyState = ref('')
const documentVisible = ref(typeof document === 'undefined' || document.visibilityState !== 'hidden')

const transport: FactorTaskTransport = {
  async request(method, path, body, options) {
    const config = {
      signal: options?.signal,
      timeout: options?.timeout,
      headers: options?.headers,
    }
    const response = method === 'GET'
      ? await api.get(path, config)
      : await api.post(path, body ?? {}, config)
    return { status: response.status, data: response.data }
  },
}

const taskController = createFactorTaskPanelController({
  transport,
  onStateChange: next => {
    taskState.value = next
  },
})

const trials = computed<FactorTrial[]>(() => taskState.value.detail?.trials ?? [])
const trialSummary = computed(() => summarizeFactorTrials(trials.value))
const candidates = computed(() => collectFactorCandidates(trials.value))
const selected = computed(() => taskState.value.detail)
const leakageCheck = computed(() => selected.value?.leakageCheck ?? null)
const selectedResultSummary = computed(() => selected.value?.resultSummary ?? null)
const selectedSelectionPolicy = computed(() => {
  const direct = selected.value?.trials.find(trial => trial.selectionPolicy)?.selectionPolicy
  if (direct) return direct
  return asRecord(asRecord(selected.value?.result).selectionPolicy)
})
const selectedFamilySize = computed(() => firstNumber(
  selectedResultSummary.value?.familySize,
  selectedSelectionPolicy.value?.familySize,
  selected.value?.progress?.total,
))
const selectedAlpha = computed(() => firstNumber(
  selectedResultSummary.value?.alpha,
  selectedSelectionPolicy.value?.alpha,
))
const selectedDecisionPolicyVersion = computed(() => firstText(
  selectedResultSummary.value?.decisionPolicyVersion,
  selectedSelectionPolicy.value?.decisionPolicyVersion,
  '—',
))
const selectedBucketRule = computed(() => firstText(
  asRecord(selectedResultSummary.value?.bucketRule)?.method,
  asRecord(selectedSelectionPolicy.value?.bucketRule)?.method,
  '—',
))
const selectedIndependentCandidates = computed(() => firstNumber(
  selectedResultSummary.value?.independentCandidateCount,
  0,
))
const selectedDuplicateReuses = computed(() => firstNumber(
  selectedResultSummary.value?.duplicateReuseCount,
  trialSummary.value.duplicate,
))
const taskPermalink = computed(() => {
  if (!selected.value || typeof window === 'undefined') return ''
  const url = new URL('/factors', window.location.origin)
  url.searchParams.set('job', selected.value.id)
  url.hash = 'factor-tasks'
  return url.toString()
})
const pendingMatch = computed(() => {
  const key = taskState.value.pendingSubmission?.idempotencyKey
  return key ? taskState.value.tasks.find(task => task.idempotencyKey === key) ?? null : null
})

watch(() => props.options, options => {
  if (!initialized && options.length) {
    instIds.value = options.slice(0, 2).map(item => item.instId)
    initialized = true
    return
  }
  const remaining = instIds.value.filter(id => options.some(option => option.instId === id))
  if (remaining.length !== instIds.value.length) instIds.value = remaining
}, { immediate: true })
watch([instIds, bar, bars, horizon], clear, { flush: 'sync' })

watch([() => props.visible !== false, documentVisible, canManageTasks], ([visible, tabVisible, allowed]) => {
  if (!allowed) {
    taskController.reset()
    return
  }
  const active = visible && tabVisible
  taskController.setActive(active)
  if (!active) return
  void taskController.loadList()
  const job = currentJobId.value
  if (job && taskState.value.detail?.id !== job) void taskController.loadDetail(job)
}, { immediate: true })

watch(currentJobId, job => {
  if (props.visible === false || !canManageTasks.value) return
  if (job) {
    if (taskState.value.detail?.id !== job) void taskController.loadDetail(job)
  } else if (taskState.value.detail) {
    void taskController.loadDetail(null)
  }
})

const sessionIdentity = computed(() => [
  user.value?.accountId ?? '',
  user.value?.canTrade === true,
  user.value?.readOnly === true,
].join('|'))
function taskLocation(job: string | null) {
  if (route.name === 'factors') {
    return {
      name: 'factors',
      query: { ...route.query, job: job ?? undefined },
      hash: '#factor-tasks',
    }
  }
  return {
    name: 'quant-research',
    query: { ...route.query, tab: 'factors', job: job ?? undefined },
    hash: '#factor-tasks',
  }
}
let sessionIdentityReady = false
watch(sessionIdentity, (next, previous) => {
  if (!sessionIdentityReady) {
    sessionIdentityReady = true
    return
  }
  if (next === previous) return
  taskController.reset()
  if (route.query.job !== undefined) {
    void router.replace(taskLocation(null))
  }
  if (canManageTasks.value && props.visible !== false && documentVisible.value) {
    void taskController.loadList()
  }
}, { immediate: true })

function onVisibilityChange() {
  documentVisible.value = document.visibilityState !== 'hidden'
}
onMounted(() => {
  document.addEventListener('visibilitychange', onVisibilityChange)
})
onBeforeUnmount(() => {
  document.removeEventListener('visibilitychange', onVisibilityChange)
  taskController.dispose()
  active?.abort()
})

function clear() {
  active?.abort()
  active = undefined
  loading.value = false
  error.value = ''
  report.value = null
}

async function scan() {
  if (loading.value || !instIds.value.length) return
  clear()
  const controller = new AbortController()
  active = controller
  loading.value = true
  try {
    const { data } = await api.post('/quant/factors/scan', {
      instIds: instIds.value, bar: bar.value, bars: bars.value, horizon: horizon.value,
    }, { signal: controller.signal, timeout: 150000 })
    if (active !== controller) return
    if (!Array.isArray(data?.results) || !Array.isArray(data?.unavailable) || !data?.snapshot) {
      throw new Error('因子报告不完整，请重新扫描。')
    }
    report.value = data as LegacyReport
  } catch (failure: any) {
    if (active === controller) error.value = failure?.response?.data?.detail
      || '因子扫描暂未完成，请重试。'
  } finally {
    if (active === controller) {
      active = undefined
      loading.value = false
    }
  }
}

function taskRequest(): FactorTaskRequest {
  return { instIds: [...instIds.value], bar: bar.value, bars: bars.value, horizon: horizon.value }
}

async function submitTask() {
  if (!canManageTasks.value || taskState.value.submitting || !instIds.value.length) return
  const result = await taskController.submit(taskRequest())
  if (result.accepted && result.taskId) {
    await router.replace(taskLocation(result.taskId))
  }
}

async function openTask(id: string) {
  await router.replace(taskLocation(id))
  if (taskState.value.detail?.id !== id) await taskController.loadDetail(id)
}

async function runTaskAction(action: 'cancel' | 'disable' | 'enable', task: FactorTaskSummary) {
  if (!canManageTasks.value || actionBusy.value) return
  actionBusy.value = task.id
  try {
    if (action === 'cancel') await taskController.cancel(task.id)
    else if (action === 'disable') await taskController.disable(task.id)
    else await taskController.enable(task.id)
  } finally {
    actionBusy.value = ''
  }
}

async function toggleSchedule() {
  if (!operator.value || scheduleSaving.value) return
  scheduleSaving.value = true
  try {
    const operatorEnabled = taskState.value.schedule.operatorEnabled ?? taskState.value.schedule.enabled
    await taskController.setSchedule(!operatorEnabled)
  } finally {
    scheduleSaving.value = false
  }
}

function refreshTaskList() {
  void taskController.loadList()
}

function refreshTaskDetail() {
  if (selected.value) void taskController.loadDetail(selected.value.id)
}

function formatInstant(value: string | null | undefined): string {
  if (!value) return '—'
  const parsed = Date.parse(value)
  return Number.isFinite(parsed) ? date.format(parsed) : '—'
}

function formatEpoch(value: number | null | undefined): string {
  return value === null || value === undefined ? '—' : date.format(value)
}

function formatNumber(value: number | null | undefined, digits = 4): string {
  return value === null || value === undefined || !Number.isFinite(value) ? '—' : value.toFixed(digits)
}

function formatBps(value: number | null | undefined): string {
  return value === null || value === undefined || !Number.isFinite(value) ? '—' : `${value} bps`
}

function asRecord(value: unknown): Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : {}
}

function firstNumber(...values: unknown[]): number | null {
  for (const value of values) {
    if (typeof value === 'number' && Number.isFinite(value)) return value
  }
  return null
}

function firstText(...values: unknown[]): string {
  for (const value of values) {
    if (typeof value === 'string' && value.trim() !== '') return value
    if (typeof value === 'number' && Number.isFinite(value)) return String(value)
  }
  return '—'
}

function segmentText(segment: FactorTrial['development']): string {
  if (!segment) return '—'
  const icText = segment.rankIc === null ? '—' : ic.format(segment.rankIc)
  const effective = segment.effectiveSamples ?? segment.samples
  return `${icText} · 有效 ${effective ?? '—'} / 样本 ${segment.samples ?? '—'}`
}

function segmentEvidenceText(segment: FactorTrial['development']): string {
  if (!segment) return '未进入该阶段'
  const evidence = asRecord(segment.costEvidence)
  const summary = asRecord(evidence.resultSummary)
  const rule = asRecord(evidence.bucketRule)
  return [
    firstText(rule.method, '未返回分桶规则'),
    `有效 ${firstText(evidence.effectiveSamples, '—')}/${firstText(evidence.totalSamples, '—')}`,
    firstText(summary.status, '未返回结果摘要'),
    firstText(summary.reason, ''),
  ].filter(Boolean).join(' · ')
}

function contributionUndefinedReason(trial: FactorTrial): string {
  if (trial.costAdjustedContribution !== null) return ''
  const evidence = asRecord(trial.development?.costEvidence)
  const summary = asRecord(evidence.resultSummary)
  return firstText(summary.reason, trial.reason, '未给出贡献值')
}

function trialIndependence(trial: FactorTrial): string {
  const result = asRecord(trial.result)
  if (result.holdoutOverlap === true) {
    return `与任务 ${firstText(result.overlapSourceTaskId, '—')} 保留期重叠，非独立`
  }
  if (trial.evidenceUse === 'REUSED_NOT_INDEPENDENT') {
    return `复用任务 ${firstText(result.sourceTaskId, '—')}，非独立`
  }
  if (trial.independentHoldout === true) return '本次独立保留期'
  return firstText(trial.evidenceUse, '非独立/未形成新确认')
}

function trialEvidencePayload(trial: FactorTrial) {
  return {
    evaluationKey: trial.evaluationKey,
    hypothesisKey: trial.hypothesisKey,
    rawMetricsKey: trial.rawMetricsKey,
    status: trial.status,
    stage: trial.stage,
    reason: trial.reason,
    selectionPolicy: trial.selectionPolicy,
    evidenceSummary: trial.evidenceSummary,
    independentHoldout: trial.independentHoldout,
    evidenceUse: trial.evidenceUse,
    development: trial.development?.raw ?? trial.development,
    holdout: trial.holdout?.raw ?? trial.holdout,
    result: trial.result,
  }
}

function prettyEvidence(value: unknown): string {
  return JSON.stringify(value, null, 2)
}

function downloadJson(filename: string, value: unknown) {
  const url = URL.createObjectURL(new Blob([prettyEvidence(value)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function downloadTaskEvidence() {
  if (!selected.value) return
  downloadJson(`因子挖掘任务-${selected.value.id}.json`, selected.value)
}

async function copyTaskLink() {
  if (!taskPermalink.value) return
  try {
    await navigator.clipboard.writeText(taskPermalink.value)
    copyState.value = '已复制'
  } catch {
    copyState.value = '请手动复制固定链接'
  }
  setTimeout(() => { copyState.value = '' }, 2000)
}

function trialTone(trial: FactorTrial): string {
  if (trial.category === 'ACCEPTED') return 'positive'
  if (['FAILED', 'TIMEOUT', 'BUDGET_EXHAUSTED', 'ELIMINATED'].includes(trial.category)) return 'negative'
  return ''
}

function download() {
  if (!report.value) return
  const url = URL.createObjectURL(new Blob([JSON.stringify(report.value, null, 2)], { type: 'application/json' }))
  const link = document.createElement('a')
  link.href = url
  link.download = `因子扫描-${report.value.snapshot.bar}-${report.value.snapshot.closedThrough}.json`
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
</script>

<template>
  <section class="panel candidate-result factor-scan" aria-labelledby="factor-scan-title">
    <header>
      <h2 id="factor-scan-title">自选因子扫描</h2>
      <p>比较自选合约的动量、价格偏离和波动率，再选择合约进入策略复测。</p>
    </header>
    <form @submit.prevent="scan">
      <fieldset class="factor-contracts" :disabled="loading">
        <legend>永续合约（{{ instIds.length }} / 4）</legend>
        <label v-for="item in options" :key="item.instId">
          <input v-model="instIds" type="checkbox" :value="item.instId"
                 :disabled="instIds.length >= 4 && !instIds.includes(item.instId)" />
          {{ item.label }}
        </label>
        <p v-if="status" role="status">
          {{ status }} <button v-if="unavailable" type="button" class="outline-action" @click="emit('retry')">重试同步</button>
        </p>
      </fieldset>
      <div class="factor-controls">
        <label>扫描周期<select v-model="bar" :disabled="loading">
          <option v-for="item in quantBars" :key="item.value" :value="item.value">{{ item.label }}</option>
        </select></label>
        <label>K 线根数<input v-model.number="bars" type="number" min="300" max="600" required :disabled="loading" /></label>
        <label>收益观察期<select v-model.number="horizon" :disabled="loading">
          <option v-for="step in [1, 3, 6]" :key="step" :value="step">{{ step }} 根 K 线</option>
        </select></label>
        <button class="primary-action" type="submit" :disabled="loading || !instIds.length">
          {{ loading ? '正在扫描…' : '即时扫描' }}
        </button>
        <button class="outline-action" type="button" data-testid="factor-task-submit"
                :disabled="!canManageTasks || taskState.submitting || !instIds.length"
                @click="submitTask">
          {{ taskState.submitting ? '正在提交…' : '提交后台任务' }}
        </button>
      </div>
      <p v-if="loading" role="status">正在读取同一时间窗口的已收盘 K 线。</p>
      <p v-if="error" role="alert">{{ error }}</p>
      <p v-if="!canManageTasks" class="factor-readonly-note">仅操作员可查看和操作后台任务；当前账号仍可使用上方即时扫描。</p>
    </form>

    <div class="factor-tasks" aria-labelledby="factor-tasks-title">
      <div class="factor-result-header">
        <h3 id="factor-tasks-title">后台任务与定时调度</h3>
        <div class="factor-task-actions">
          <button class="outline-action" type="button" :disabled="taskState.loadingList" @click="refreshTaskList">
            {{ taskState.loadingList ? '读取中…' : '刷新任务' }}
          </button>
          <button v-if="operator" class="outline-action" type="button" data-testid="factor-schedule-toggle"
                  :disabled="scheduleSaving || taskState.loadingList" @click="toggleSchedule">
            {{ scheduleSaving ? '切换中…' : (taskState.schedule.enabled ? '停用定时调度' : '启用定时调度') }}
          </button>
        </div>
      </div>
      <p class="factor-schedule-state">
        定时调度：<strong>{{ taskState.schedule.enabled ? '已启用' : '未启用' }}</strong>
        <template v-if="taskState.schedule.configuredEnabled === false"> · 部署配置未开启</template>
        · 研究 Worker：<strong>{{ taskState.schedule.workerEnabled ? '已启用' : '未启用' }}</strong>
        · 任务由服务器持久化并在后台执行，关闭页面不会取消任务。
      </p>
      <p v-if="taskState.actionError" role="alert">{{ taskState.actionError }}</p>
      <p v-if="taskState.pendingSubmission" role="status" data-testid="factor-pending-submission">
        <template v-if="pendingMatch">
          已按幂等键定位原任务 <code>{{ pendingMatch.id }}</code>，未自动重发。
          <button class="outline-action" type="button" @click="openTask(pendingMatch.id)">打开原任务</button>
        </template>
        <template v-else>
          提交结果未知，未自动重发。幂等键 <code>{{ taskState.pendingSubmission.idempotencyKey }}</code>；
          请刷新列表按幂等键或任务编号查询状态。
        </template>
      </p>
      <p v-if="taskState.error && !selected" role="alert">{{ taskState.error }}</p>

      <div class="factor-task-table" tabindex="0" role="region" aria-label="因子挖掘任务列表">
        <table data-testid="factor-task-list">
          <thead>
            <tr>
              <th scope="col">任务编号</th><th scope="col">触发来源</th><th scope="col">状态</th>
              <th scope="col">进度</th><th scope="col">输入摘要</th><th scope="col">创建 / 完成</th>
              <th scope="col">失败原因</th><th scope="col">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-if="!taskState.tasks.length">
              <td colspan="8" class="factor-empty">暂无任务记录。提交后台任务后会在此持久化保存。</td>
            </tr>
            <tr v-for="task in taskState.tasks" :key="task.id" :class="{ selected: selected?.id === task.id }">
              <th scope="row"><code>{{ task.id }}</code></th>
              <td>{{ factorTaskTriggerLabel(task.triggerType) }}</td>
              <td><span class="factor-status">{{ factorTaskStatusLabel(task.status) }}</span><small v-if="!task.enabled"> · 已停用</small></td>
              <td>{{ task.progress ? `${task.progress.completed} / ${task.progress.total}` : '—' }}</td>
              <td><code>{{ (task.inputSha256 ?? task.requestSha256 ?? '—').slice(0, 12) }}</code></td>
              <td>{{ formatInstant(task.createdAt) }}<br />{{ formatInstant(task.finishedAt) }}</td>
              <td class="factor-failure">{{ task.failureReason || task.failureCode || '—' }}</td>
              <td class="factor-task-actions">
                <button class="outline-action" type="button" :disabled="actionBusy === task.id" @click="openTask(task.id)">查看</button>
                <button v-if="canManageTasks && canCancelFactorTask(task)" class="outline-action" type="button"
                        :disabled="actionBusy === task.id" @click="runTaskAction('cancel', task)">取消</button>
                <button v-if="canManageTasks && canDisableFactorTask(task)" class="outline-action" type="button"
                        :disabled="actionBusy === task.id" @click="runTaskAction('disable', task)">停用</button>
                <button v-if="canManageTasks && canEnableFactorTask(task)" class="outline-action" type="button"
                        :disabled="actionBusy === task.id" @click="runTaskAction('enable', task)">恢复</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div v-if="selected" class="factor-task-detail" data-testid="factor-task-detail">
        <div class="factor-result-header">
          <h3>任务详情 <code>{{ selected.id }}</code></h3>
          <div class="factor-task-actions">
            <button class="outline-action" type="button" data-testid="factor-task-download"
                    @click="downloadTaskEvidence">下载完整证据</button>
            <button class="outline-action" type="button" data-testid="factor-task-copy-link"
                    @click="copyTaskLink">{{ copyState || '复制固定链接' }}</button>
            <button class="outline-action" type="button" :disabled="taskState.loadingDetail" @click="refreshTaskDetail">
              {{ taskState.loadingDetail ? '读取中…' : '刷新详情' }}
            </button>
          </div>
        </div>
        <p class="factor-permalink" data-testid="factor-task-permalink">
          固定任务页：<code>{{ taskPermalink }}</code>
        </p>
        <p v-if="taskState.error" role="alert">{{ taskState.error }}</p>
        <dl class="factor-task-meta">
          <dt>触发来源</dt><dd>{{ factorTaskTriggerLabel(selected.triggerType) }}</dd>
          <dt>状态</dt><dd>{{ factorTaskStatusLabel(selected.status) }}{{ selected.enabled ? '' : '（已停用）' }}</dd>
          <dt>研究版本</dt><dd>{{ selected.methodVersion ?? '—' }} / {{ selected.codeRevision ?? '—' }}</dd>
          <dt>请求摘要</dt><dd><code>{{ selected.requestSha256 ?? '—' }}</code></dd>
          <dt>输入摘要</dt><dd><code>{{ selected.inputSha256 ?? '—' }}</code></dd>
          <dt>任务计划摘要</dt><dd><code>{{ selected.planSha256 ?? '—' }}</code></dd>
          <dt>试验族 / alpha</dt><dd>{{ selectedFamilySize ?? '—' }} / {{ formatNumber(selectedAlpha, 6) }}</dd>
          <dt>判定政策</dt><dd>版本 {{ selectedDecisionPolicyVersion }} · 分桶 {{ selectedBucketRule }}</dd>
          <dt>共同收盘</dt><dd>{{ formatEpoch(selected.closedThrough) }}</dd>
          <dt>进度</dt><dd>{{ selected.progress ? `${selected.progress.completed} / ${selected.progress.total}` : '—' }}</dd>
          <dt>开始 / 结束</dt><dd>{{ formatInstant(selected.startedAt) }} / {{ formatInstant(selected.finishedAt) }}</dd>
          <dt>失败原因</dt><dd class="factor-failure">{{ selected.failureReason || selected.failureCode || '—' }}</dd>
          <dt>泄漏检查</dt><dd>
            <template v-if="leakageCheck">
              {{ leakageCheck.passed === true ? '通过' : leakageCheck.passed === false ? '未通过' : '未给出结论' }}
              <span v-if="leakageCheck.reason"> · {{ leakageCheck.reason }}</span>
            </template>
            <template v-else>未返回检查结果</template>
          </dd>
        </dl>

        <div class="factor-trial-summary" data-testid="factor-trial-summary">
          <span>全部试验 {{ trialSummary.total }}</span>
          <span>候选 {{ trialSummary.accepted }}</span>
          <span>淘汰 {{ trialSummary.eliminated }}</span>
          <span>失败 {{ trialSummary.failed }}</span>
          <span>超时 {{ trialSummary.timedOut }}</span>
          <span>预算用尽 {{ trialSummary.budgetExhausted }}</span>
          <span>重复复用 {{ trialSummary.duplicate }}</span>
          <span>独立候选 {{ selectedIndependentCandidates }}</span>
          <span>重复非独立 {{ selectedDuplicateReuses }}</span>
          <span>其他 {{ trialSummary.other }}</span>
        </div>

        <details class="factor-task-evidence" data-testid="factor-task-evidence">
          <summary>任务级完整证据与结果摘要</summary>
          <dl class="factor-task-meta">
            <dt>独立候选数</dt><dd>{{ selectedIndependentCandidates }}</dd>
            <dt>重复非独立数</dt><dd>{{ selectedDuplicateReuses }}</dd>
            <dt>判定摘要</dt><dd><code>{{ firstText(selectedResultSummary?.decisionSha256, '—') }}</code></dd>
            <dt>分桶规则</dt><dd>{{ selectedBucketRule }}</dd>
          </dl>
          <pre>{{ prettyEvidence(selected) }}</pre>
        </details>

        <section class="factor-candidates" aria-label="候选因子">
          <h4>候选（{{ candidates.length }}）</h4>
          <p v-if="!candidates.length">本轮没有候选因子；下方仍保留全部淘汰、失败和重复试验记录。</p>
          <ul v-else>
            <li v-for="candidate in candidates" :key="candidate.id">
              <code>{{ candidate.formulaId ?? candidate.id }}</code> · {{ candidate.instId ?? '—' }}
              · 成本后贡献 {{ formatNumber(candidate.costAdjustedContribution) }} bps
              <span v-if="candidate.note"> · {{ candidate.note }}</span>
            </li>
          </ul>
        </section>

        <div class="factor-trial-table" tabindex="0" role="region" aria-label="因子试验明细">
          <table data-testid="factor-trial-table">
            <thead>
              <tr>
                <th scope="col">公式 / 版本</th><th scope="col">合约</th><th scope="col">来源 / 市场</th>
                <th scope="col">预测目标 / 方向</th><th scope="col">回看 / 成本</th><th scope="col">状态</th>
                <th scope="col">阶段</th><th scope="col">理由</th><th scope="col">p / 校正 p</th>
                <th scope="col">成本后贡献</th><th scope="col">失效条件</th><th scope="col">重复关系</th>
                <th scope="col">前段 IC · 样本</th><th scope="col">留出段 IC · 样本</th>
              </tr>
            </thead>
            <tbody>
              <tr v-if="!trials.length">
                <td colspan="14" class="factor-empty">尚无试验明细。</td>
              </tr>
              <tr v-for="trial in trials" :key="trial.evaluationKey">
                <th scope="row"><code>{{ trial.formulaId }}</code><small v-if="trial.formulaVersion"> · {{ trial.formulaVersion }}</small></th>
                <td>{{ trial.instId ?? '—' }}</td>
                <td>{{ trial.source ?? '—' }} / {{ trial.applicableMarket ?? '—' }}</td>
                <td>{{ trial.predictionTarget ?? '—' }} / {{ trial.direction ?? '—' }}</td>
                <td>{{ trial.lookbackBars ?? '—' }} 根 / {{ formatBps(trial.costBps) }}</td>
                <td :class="trialTone(trial)">{{ FACTOR_TRIAL_CATEGORY_LABELS[trial.category] }}<small v-if="trial.status"> · {{ trial.status }}</small></td>
                <td>{{ trial.stage ?? '—' }}</td>
                <td class="factor-reason">{{ trial.reason ?? '—' }}</td>
                <td>{{ formatNumber(trial.pValue) }} / {{ formatNumber(trial.adjustedPValue) }}</td>
                <td>
                  <template v-if="trial.costAdjustedContribution !== null">
                    {{ formatNumber(trial.costAdjustedContribution) }} bps
                  </template>
                  <template v-else>— · {{ contributionUndefinedReason(trial) }}</template>
                </td>
                <td class="factor-reason">{{ trial.invalidationCondition ?? '—' }}</td>
                <td>{{ trial.duplicateOf ?? '—' }}</td>
                <td>{{ segmentText(trial.development) }}</td>
                <td>{{ segmentText(trial.holdout) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <section class="factor-trial-evidence" aria-labelledby="factor-trial-evidence-title">
          <h4 id="factor-trial-evidence-title">逐项完整证据（{{ trials.length }}）</h4>
          <details v-for="trial in trials" :key="`evidence-${trial.evaluationKey}`"
                   data-testid="factor-trial-evidence">
            <summary>
              <code>{{ trial.formulaId }}</code> · {{ trial.instId ?? '—' }} ·
              {{ FACTOR_TRIAL_CATEGORY_LABELS[trial.category] }} · {{ trialIndependence(trial) }}
            </summary>
            <dl class="factor-task-meta">
              <dt>派生证据键</dt><dd><code>{{ trial.evaluationKey }}</code></dd>
              <dt>原始指标键</dt><dd><code>{{ trial.rawMetricsKey ?? '—' }}</code></dd>
              <dt>试验族 / alpha</dt>
              <dd>{{ firstText(trial.selectionPolicy?.familySize, selectedFamilySize, '—') }} /
                {{ formatNumber(firstNumber(trial.selectionPolicy?.alpha, selectedAlpha), 6) }}</dd>
              <dt>开发段分桶</dt><dd>{{ segmentEvidenceText(trial.development) }}</dd>
              <dt>保留段分桶</dt><dd>{{ segmentEvidenceText(trial.holdout) }}</dd>
              <dt>独立性</dt><dd>{{ trialIndependence(trial) }}</dd>
              <dt>成本后贡献</dt>
              <dd>
                <template v-if="trial.costAdjustedContribution !== null">
                  {{ formatNumber(trial.costAdjustedContribution) }} bps
                </template>
                <template v-else>不输出 · {{ contributionUndefinedReason(trial) }}</template>
              </dd>
            </dl>
            <pre>{{ prettyEvidence(trialEvidencePayload(trial)) }}</pre>
          </details>
        </section>
      </div>
    </div>

    <div v-if="report" class="factor-results">
      <div class="factor-result-header">
        <h3>即时扫描结果</h3>
        <button v-if="rows.length" class="outline-action" type="button" @click="download">下载报告与快照</button>
      </div>
      <p>共同收盘 {{ date.format(report.snapshot.closedThrough) }} · 留出时段起点 {{ date.format(report.holdoutFrom) }}（北京时间）</p>
      <ul v-if="report.unavailable.length" class="factor-unavailable">
        <li v-for="item in report.unavailable" :key="item.instId">{{ item.instId }} · {{ item.detail }}</li>
      </ul>
      <template v-if="rows.length">
        <div class="factor-tabs" role="group" aria-label="显示因子">
          <button v-for="item in factors" :key="item.id" class="outline-action" type="button"
                  :aria-pressed="factor === item.id" @click="factor = item.id">{{ item.label }}</button>
        </div>
        <div class="factor-table" tabindex="0" role="region" aria-label="因子扫描结果表">
          <table>
            <thead><tr><th scope="col">合约</th><th scope="col" aria-sort="descending">当前分位</th>
              <th scope="col">前段 IC · 样本数</th><th scope="col">留出段 IC · 样本数</th><th scope="col">复测</th></tr></thead>
            <tbody>
              <tr v-for="row in rows" :key="row.instId">
                <th scope="row">{{ row.instId }}</th>
                <td class="factor-percentile">
                  <span class="factor-mobile-label" aria-hidden="true">当前分位</span>
                  <span>{{ row.latestPercentile == null ? '—' : percentile.format(row.latestPercentile) }}</span>
                  <meter v-if="row.latestPercentile != null" :value="row.latestPercentile" min="0" max="1" aria-hidden="true" />
                </td>
                <td v-for="(segment, index) in [row.development, row.holdout]" :key="index">
                  <span class="factor-mobile-label" aria-hidden="true">{{ index === 0 ? '前段' : '留出段' }} IC · 样本数</span>
                  {{ segment.rankIc == null ? '—' : ic.format(segment.rankIc) }} · {{ segment.samples }}
                </td>
                <td class="factor-review"><button class="outline-action" type="button" :aria-label="`复测 ${row.instId}`"
                            @click="emit('review', row.instId, report.snapshot.bar)">带入复测</button></td>
              </tr>
            </tbody>
          </table>
        </div>
        <p>当前分位以各合约自身前段为参照。IC 衡量因子与后续收益的秩相关，观察窗口不重叠；短横线表示样本不足或序列恒定。</p>
      </template>
    </div>
  </section>
</template>

<style scoped>
.factor-scan { min-width: 0; }
.factor-contracts { display: flex; gap: 8px 16px; flex-wrap: wrap; margin: 14px 0 0; border: 1px solid var(--line); padding: 10px 12px; min-width: 0; }
.factor-contracts legend { padding: 0 4px; font-size: 13px; font-weight: 600; }
.factor-contracts label { display: inline-flex; align-items: center; gap: 5px; font-size: 13px; }
.factor-contracts p { flex-basis: 100%; margin-top: 0; }
.factor-controls { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 130px), 1fr)); align-items: end; gap: 10px; margin-top: 12px; }
.factor-controls label { display: grid; gap: 5px; font-size: 12px; color: var(--muted); }
.factor-controls :is(input, select) { min-height: 38px; width: 100%; padding: 6px 8px; color: var(--ink); background: var(--surface); border: 1px solid var(--control-edge); border-radius: 4px; }
.factor-controls button { justify-self: start; }
.factor-readonly-note { color: var(--muted); font-size: 12px; }
.factor-tasks { margin-top: 18px; padding-top: 10px; border-top: 1px solid var(--line); }
.factor-task-actions { display: flex; flex-wrap: wrap; gap: 6px; }
.factor-schedule-state { font-size: 12px; color: var(--muted); margin: 6px 0 10px; }
.factor-task-table, .factor-trial-table { overflow-x: auto; }
.factor-task-table table, .factor-trial-table table { width: 100%; border-collapse: collapse; font-size: 12px; }
.factor-task-table :is(th, td), .factor-trial-table :is(th, td) { padding: 8px; text-align: left; vertical-align: top; border-bottom: 1px solid var(--line); white-space: nowrap; }
.factor-task-table thead, .factor-trial-table thead { color: var(--muted); }
.factor-task-table tbody th, .factor-trial-table tbody th { font-family: var(--mono); font-weight: 500; }
.factor-task-table tbody tr.selected { background: var(--accent-soft); }
.factor-failure, .factor-reason { max-width: 260px; white-space: normal; overflow-wrap: anywhere; }
.factor-empty { color: var(--muted); text-align: center !important; }
.factor-status { font-weight: 600; }
.factor-task-detail { margin-top: 16px; padding-top: 12px; border-top: 1px dashed var(--line); }
.factor-task-meta { display: grid; grid-template-columns: minmax(90px, max-content) minmax(0, 1fr); gap: 4px 12px; margin: 10px 0; font-size: 12px; }
.factor-task-meta dt { color: var(--muted); }
.factor-permalink { margin: 4px 0 10px; font-size: 12px; overflow-wrap: anywhere; }
.factor-task-evidence, .factor-trial-evidence details { margin: 10px 0; border: 1px solid var(--line); border-radius: 4px; padding: 8px 10px; background: var(--surface); }
.factor-trial-evidence details { margin-top: 6px; }
.factor-task-evidence summary, .factor-trial-evidence summary { cursor: pointer; font-size: 12px; font-weight: 600; }
.factor-task-evidence pre, .factor-trial-evidence pre { max-height: 360px; overflow: auto; margin: 8px 0 0; padding: 10px; border-radius: 4px; background: rgba(0, 0, 0, 0.18); font-size: 11px; line-height: 1.45; white-space: pre-wrap; overflow-wrap: anywhere; }
.factor-task-meta dd { margin: 0; overflow-wrap: anywhere; }
.factor-task-meta code { font-family: var(--mono); }
.factor-trial-summary { display: flex; flex-wrap: wrap; gap: 6px; margin: 10px 0; font-size: 12px; }
.factor-trial-summary span { padding: 3px 8px; border: 1px solid var(--line); border-radius: 10px; background: var(--paper); }
.factor-candidates { margin: 10px 0 14px; }
.factor-candidates h4 { font-size: 13px; margin: 0 0 4px; }
.factor-candidates ul { margin: 0; padding-inline-start: 18px; font-size: 12px; }
.positive { color: var(--green); }
.negative { color: var(--red); }
.factor-results { margin-top: 18px; padding-top: 10px; border-top: 1px solid var(--line); }
.factor-result-header, .factor-tabs { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.factor-result-header { justify-content: space-between; }
.factor-result-header h3 { font-size: 15px; margin: 0; }
.factor-tabs { margin: 12px 0 4px; }
.factor-tabs [aria-pressed='true'] { background: var(--accent-soft); border-color: var(--accent); color: var(--accent-strong); }
.factor-table { overflow-x: auto; }
.factor-table table { width: 100%; border-collapse: collapse; font-size: 12px; }
.factor-table :is(th, td) { padding: 8px; text-align: right; white-space: nowrap; border-bottom: 1px solid var(--line); }
.factor-table :is(th, td):first-child { text-align: left; }
.factor-table thead { color: var(--muted); }
.factor-table tbody :is(th, td) { font-family: var(--mono); }
.factor-percentile span:not(.factor-mobile-label) { display: inline-block; min-width: 6ch; }
.factor-mobile-label { display: none; }
.factor-percentile meter { width: 62px; height: 8px; margin-inline-start: 8px; accent-color: var(--accent); }
.factor-percentile meter::-webkit-meter-optimum-value { background: var(--accent); }
.factor-unavailable { margin: 8px 0; padding-inline-start: 20px; color: var(--muted); font-size: 12px; }
@media (max-width: 640px) {
  .factor-table thead { clip-path: inset(50%); position: absolute; width: 1px; height: 1px; overflow: hidden; }
  .factor-table :is(table, tbody) { display: block; }
  .factor-table tbody tr { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); align-items: center; border-bottom: 1px solid var(--line); padding-block: 6px; }
  .factor-table tbody :is(th, td) { padding: 4px 0; text-align: left; border: 0; white-space: normal; }
  .factor-table tbody th { overflow-wrap: anywhere; }
  .factor-table td.factor-review { grid-area: 1 / 2; justify-self: end; }
  .factor-percentile { grid-column: 1 / -1; }
  .factor-mobile-label { display: block; color: var(--muted); font-family: var(--sans); font-size: 11px; }
  .factor-task-meta { grid-template-columns: minmax(0, 1fr); }
}
</style>
