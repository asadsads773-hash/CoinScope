<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { authSession } from '../utils/authSession'
import type { AuthSnapshot } from '../types/transport'
import type {
  ResearchJobStatusResponse,
  ResearchJobsPanelState,
  ResearchMarketSettings,
} from '../types/researchJobs'
import {
  RESEARCH_JOBS_TIMEOUT_MILLIS,
  createResearchJobsController,
} from '../utils/researchJobsPanel'
import {
  RESEARCH_MARKETS,
  isTerminalResearchJobStatus,
  normalizeResearchJobStatusResponse,
  normalizeResearchMarketSettings,
  researchJobStatusLabel,
  researchJobStatusTone,
  researchMarketLabel,
} from '../utils/researchJobs'
import {
  marketSetting,
  marketStateLabel,
  marketStateTone,
  safeMarketStateOutcome,
} from '../utils/marketState'

const props = withDefaults(defineProps<{ initialJobId?: string }>(), { initialJobId: '' })
const emit = defineEmits<{ (event: 'job-selected', jobId: string): void }>()

const emptyState = (): ResearchJobsPanelState => ({
  jobs: [],
  selected: null,
  subscription: { status: 'stopped', attempt: 0, lastError: null },
  pendingKey: '',
  pendingSubmissions: [],
  error: '',
  notice: '',
  loading: false,
  submitting: false,
  cancelling: false,
})

const state = ref<ResearchJobsPanelState>(emptyState())
const settings = ref<ResearchMarketSettings | null>(null)
const status = ref<ResearchJobStatusResponse | null>(null)
const settingsError = ref('')
const settingsLoading = ref(false)
const settingBusy = ref('')
const selectedMarket = ref<string>('BTC-USDT-SWAP')
const filterMarket = ref('')
const filterFrom = ref('')
const filterTo = ref('')
const manualJobId = ref('')
const localError = ref('')
const localNotice = ref('')

const currentSession = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot

async function request(
  method: 'GET' | 'POST',
  path: string,
  body?: unknown,
  options?: { headers?: Record<string, string>; timeout?: number },
) {
  try {
    const response = await api.request({
      method,
      url: path,
      data: body,
      headers: options?.headers,
      timeout: options?.timeout ?? RESEARCH_JOBS_TIMEOUT_MILLIS,
    })
    return { status: response.status, data: response.data }
  } catch (error) {
    const response = (error as { response?: { status: number; data: unknown } })?.response
    if (response) return { status: response.status, data: response.data }
    throw error
  }
}

const controller = createResearchJobsController({
  request,
  scope() {
    const user = currentSession().user
    if (!user || typeof user.username !== 'string' || typeof user.accountId !== 'string') return null
    return { username: user.username, accountId: user.accountId }
  },
  getSession: currentSession,
  onStateChange(next) {
    state.value = next
  },
})

function errorDetail(data: unknown, fallback: string): string {
  if (data !== null && typeof data === 'object') {
    const record = data as Record<string, unknown>
    if (typeof record.detail === 'string' && record.detail.trim()) return record.detail
    if (typeof record.message === 'string' && record.message.trim()) return record.message
  }
  return fallback
}

const errorMessage = (error: unknown): string => (
  error instanceof Error && error.message ? error.message : String(error)
)

async function loadSettingsAndStatus(): Promise<void> {
  settingsLoading.value = true
  settingsError.value = ''
  try {
    const [settingsResponse, statusResponse] = await Promise.all([
      request('GET', '/quant/research/market-state/settings'),
      request('GET', '/quant/research/status'),
    ])
    if (settingsResponse.status !== 200) {
      settingsError.value = errorDetail(settingsResponse.data, `市场状态任务设置读取失败（${settingsResponse.status}）。`)
    } else {
      settings.value = normalizeResearchMarketSettings(settingsResponse.data)
      const firstEnabled = settings.value.markets.find(item => item.enabled)
      if (!marketSetting(settings.value, selectedMarket.value) && firstEnabled) {
        selectedMarket.value = firstEnabled.instId
      }
    }
    if (statusResponse.status === 200) {
      status.value = normalizeResearchJobStatusResponse(statusResponse.data)
    }
  } catch (error) {
    settingsError.value = `市场状态任务设置读取失败：${errorMessage(error)}`
  } finally {
    settingsLoading.value = false
  }
}

const selected = computed(() => state.value.selected)
const selectedEnabled = computed(() => marketSetting(settings.value, selectedMarket.value))
const activePending = computed(() => state.value.pendingSubmissions.find(item => (
  !item.legacy && item.instId === selectedMarket.value && Object.keys(item.parameters).length === 3
    && item.parameters.market === selectedMarket.value && item.parameters.timeframe === '4H'
    && item.parameters.candleCount === 300
)))
const running = computed(() => selected.value !== null && !isTerminalResearchJobStatus(selected.value.status))
const outcome = computed(() => selected.value?.result ? safeMarketStateOutcome(selected.value.result) : null)
const outcomeInvalid = computed(() => Boolean(selected.value?.result) && outcome.value === null)
const resultJson = computed(() => (
  selected.value?.result === null || selected.value?.result === undefined
    ? '' : JSON.stringify(selected.value.result, null, 2)
))

const stamp = (value: string | null | undefined): string => {
  const parsed = value ? Date.parse(value) : Number.NaN
  return Number.isFinite(parsed)
    ? new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未记录'
}
const shortId = (id: string): string => (id.length <= 16 ? id : `${id.slice(0, 8)}…${id.slice(-4)}`)
const numberValue = (value: unknown, digits = 2): string => (
  typeof value === 'number' && Number.isFinite(value) ? value.toFixed(digits) : '—'
)
const textValue = (value: unknown): string => (
  typeof value === 'string' && value ? value : '—'
)

const evidenceRows = computed(() => {
  const evidence = outcome.value?.evidence
  if (!evidence) return []
  return [
    { label: 'ADX', value: numberValue(evidence.adx) },
    { label: 'ADX 窗口 / 区间', value: `${textValue(evidence.adxWindow)} / ${numberValue(evidence.adxLower, 0)}–${numberValue(evidence.adxUpper, 0)}` },
    { label: '+DI / −DI', value: `${numberValue(evidence.plusDi)} / ${numberValue(evidence.minusDi)}` },
    { label: '采用策略', value: textValue(evidence.selectedStrategy) },
    { label: '动量', value: numberValue(evidence.momentum, 4) },
    { label: 'Z-Score', value: numberValue(evidence.zscore, 3) },
    { label: 'Supertrend', value: textValue(evidence.supertrend) },
    { label: 'Squeeze', value: textValue(evidence.squeeze) },
    { label: '年化波动', value: numberValue(evidence.annualizedVolatility, 4) },
    { label: '仓位系数', value: numberValue(evidence.positionFactor, 3) },
  ]
})

const qualityStatusLabel = (status: string): string => {
  if (status === 'ready') return '就绪'
  if (status === 'stale') return '过期'
  if (status === 'unsupported') return '不支持'
  if (status === 'unavailable') return '不可用'
  return '未知'
}

const qualityTone = (status: string): string => (
  status === 'ready' ? 'positive' : status === 'unsupported' ? '' : 'negative'
)

const qualityRows = computed(() => {
  const quality = outcome.value?.dataQualityStatus
  if (!quality) return []
  return [
    { key: 'candles', status: quality.candles, detail: '已收盘 K 线输入' },
    { key: 'pairedCandles', status: quality.pairedCandles, detail: 'BTC / ETH 配对实际计算结果' },
    { key: 'orderFlow', status: quality.orderFlow, detail: '订单流实际计算结果' },
    { key: 'funding', status: quality.funding, detail: '资金费实际计算结果' },
  ]
})

const sourceCheckRows = computed(() => {
  const checks = outcome.value?.dataQuality.checks
  if (!Array.isArray(checks)) return []
  return checks.flatMap((item, index) => {
    if (item === null || typeof item !== 'object') return []
    const record = item as Record<string, unknown>
    if (typeof record.key !== 'string' || typeof record.status !== 'string') return []
    return [{ rowKey: `${record.key}-${index}`, key: record.key, status: record.status, detail: textValue(record.detail) }]
  })
})

function applyQuery(): void {
  void controller.refreshList({
    market: filterMarket.value || undefined,
    from: filterFrom.value ? toInstant(filterFrom.value) : undefined,
    to: filterTo.value ? toInstant(filterTo.value) : undefined,
  })
}

function toInstant(value: string): string {
  const parsed = new Date(value)
  if (!Number.isFinite(parsed.getTime())) throw new Error('时间过滤条件无效。')
  return parsed.toISOString()
}

async function refreshAll(): Promise<void> {
  localError.value = ''
  try {
    checkFilters()
    await Promise.all([loadSettingsAndStatus(), controller.refreshList({
      market: filterMarket.value || undefined,
      from: filterFrom.value ? toInstant(filterFrom.value) : undefined,
      to: filterTo.value ? toInstant(filterTo.value) : undefined,
    })])
  } catch (error) {
    localError.value = errorMessage(error)
  }
}

function checkFilters(): void {
  if (filterFrom.value) toInstant(filterFrom.value)
  if (filterTo.value) toInstant(filterTo.value)
  if (filterFrom.value && filterTo.value && toInstant(filterFrom.value) > toInstant(filterTo.value)) {
    throw new Error('开始时间不能晚于结束时间。')
  }
}

async function submit(): Promise<void> {
  localError.value = ''
  localNotice.value = ''
  if (!selectedEnabled.value) {
    localError.value = '该市场的市场状态任务已停用，请先启用后再提交。'
    return
  }
  await controller.submit({ instId: selectedMarket.value })
}

async function toggleMarket(instId: string): Promise<void> {
  if (settingBusy.value) return
  const enable = !marketSetting(settings.value, instId)
  settingBusy.value = instId
  localError.value = ''
  localNotice.value = ''
  try {
    const response = await request(
      'POST',
      `/quant/research/market-state/settings/${encodeURIComponent(instId)}/${enable ? 'enable' : 'disable'}`,
      {},
    )
    if (response.status !== 200) {
      localError.value = errorDetail(response.data, `市场状态任务设置更新失败（${response.status}）。`)
      return
    }
    settings.value = normalizeResearchMarketSettings(response.data)
    localNotice.value = `${instId} 已${enable ? '启用' : '停用'}；历史记录保留，其他市场不受影响。`
    await loadSettingsAndStatus()
  } catch (error) {
    localError.value = `市场状态任务设置更新失败：${errorMessage(error)}`
  } finally {
    settingBusy.value = ''
  }
}

async function openJob(rawId: string): Promise<void> {
  const jobId = rawId.trim()
  if (!jobId) {
    localError.value = '请输入任务号。'
    return
  }
  localError.value = ''
  manualJobId.value = jobId
  await controller.select(jobId)
}

async function reopen(): Promise<void> {
  await openJob(manualJobId.value)
}

function applyFilters(): void {
  localError.value = ''
  try {
    checkFilters()
    applyQuery()
  } catch (error) {
    localError.value = errorMessage(error)
  }
}

function marketSchedule(instId: string) {
  return status.value?.schedule.markets?.find(item => item.instId === instId) ?? null
}

watch(
  () => state.value.selected?.jobId ?? '',
  jobId => {
    if (jobId) {
      manualJobId.value = jobId
      emit('job-selected', jobId)
    }
  },
)

watch(
  () => props.initialJobId,
  jobId => {
    if (jobId && jobId !== state.value.selected?.jobId) void controller.select(jobId)
  },
)

watch(
  () => [currentSession().user?.username, currentSession().user?.accountId] as const,
  () => {
    if (controller.syncScope()) {
      void controller.initialize()
      void loadSettingsAndStatus()
    }
  },
)

onMounted(async () => {
  await loadSettingsAndStatus()
  await controller.initialize()
  if (props.initialJobId && props.initialJobId !== state.value.selected?.jobId) {
    await controller.select(props.initialJobId)
  }
})

onBeforeUnmount(() => {
  controller.dispose()
})
</script>

<template>
  <section class="market-state-panel" data-testid="market-state-panel">
    <header class="panel-head">
      <div>
        <h2>市场状态分析 <small>BTC · XAU · QQQ · SPY · 4H</small></h2>
        <p>按市场、周期、版本和收盘时间去重；状态、指标依据、输入摘要、有效样本数与数据质量随任务持久化。未知状态不会填成趋势，研究结果不触发交易。</p>
      </div>
      <button type="button" class="outline-action" :disabled="settingsLoading || state.loading" @click="refreshAll">
        {{ settingsLoading || state.loading ? '读取中…' : '刷新' }}
      </button>
    </header>

    <div class="market-settings" data-testid="market-state-settings">
      <article v-for="item in RESEARCH_MARKETS" :key="item.instId"
               class="market-setting" :data-testid="`market-setting-${item.code}`">
        <div>
          <b>{{ item.code }}</b>
          <span class="setting-state" :class="marketSetting(settings, item.instId) ? 'positive' : 'negative'">
            {{ marketSetting(settings, item.instId) ? '已启用' : '已停用' }}
          </span>
        </div>
        <p>{{ researchMarketLabel(item.instId) }}</p>
        <p v-if="marketSchedule(item.instId)">
          最近收盘 {{ stamp(marketSchedule(item.instId)?.lastClosedAt) }} ·
          最近成功 {{ stamp(marketSchedule(item.instId)?.lastSuccessAt) }}
        </p>
        <p v-if="marketSchedule(item.instId)?.lastError" class="negative">
          {{ marketSchedule(item.instId)?.lastError }}
        </p>
        <p v-else-if="marketSchedule(item.instId)?.lastSkipReason" class="muted">
          本次跳过：{{ marketSchedule(item.instId)?.lastSkipReason }}
        </p>
        <button type="button" :data-testid="`market-toggle-${item.code}`"
                :disabled="settingBusy !== ''" @click="toggleMarket(item.instId)">
          {{ settingBusy === item.instId ? '保存中…' : (marketSetting(settings, item.instId) ? '停用该市场' : '启用该市场') }}
        </button>
      </article>
    </div>

    <p v-if="settingsError" class="job-error" role="alert">{{ settingsError }}</p>

    <div class="submit-bar">
      <label for="market-state-market"><span>市场</span>
        <select id="market-state-market" v-model="selectedMarket">
          <option v-for="item in RESEARCH_MARKETS" :key="item.instId" :value="item.instId"
                  :disabled="!marketSetting(settings, item.instId)">
            {{ item.label }}{{ marketSetting(settings, item.instId) ? '' : '（已停用）' }}
          </option>
        </select>
      </label>
      <span class="task-fixed"><b>任务类型</b> MARKET_STATE_4H</span>
      <button type="button" class="primary-action" data-testid="market-state-submit"
              :disabled="state.submitting || !selectedEnabled || settingsLoading" @click="submit">
        {{ state.submitting ? '提交中…' : (activePending ? '查询待确认任务（不重发）' : '提交 4H 市场状态任务') }}
      </button>
    </div>
    <p v-if="activePending" class="pending-key" data-testid="market-state-pending">
      {{ activePending.instId }} 待确认幂等键 <code>{{ activePending.key }}</code>：仅按精确上下文查询找回，系统不会自动重发。
    </p>

    <p v-if="localError || state.error" class="job-error" role="alert">{{ localError || state.error }}</p>
    <p v-if="localNotice || state.notice" class="job-notice">{{ localNotice || state.notice }}</p>

    <div class="filters">
      <label for="market-state-filter-market"><span>按市场查询</span>
        <select id="market-state-filter-market" v-model="filterMarket">
          <option value="">全部市场</option>
          <option v-for="item in RESEARCH_MARKETS" :key="item.instId" :value="item.instId">{{ item.code }}</option>
        </select>
      </label>
      <label for="market-state-filter-from"><span>收盘时间起</span>
        <input id="market-state-filter-from" v-model="filterFrom" type="datetime-local">
      </label>
      <label for="market-state-filter-to"><span>截止</span>
        <input id="market-state-filter-to" v-model="filterTo" type="datetime-local">
      </label>
      <button type="button" data-testid="market-state-query" @click="applyFilters">按时间查询</button>
    </div>

    <div class="state-grid">
      <section class="job-list" aria-label="市场状态记录">
        <div class="list-head">
          <h3>已记录状态 <small>{{ state.jobs.length }} 条</small></h3>
        </div>
        <p v-if="!state.jobs.length" class="empty">暂无任务记录。可先提交一个市场，或等待服务器在 4H 收盘后自动生成。</p>
        <button v-for="job in state.jobs" :key="job.jobId" type="button" class="job-row"
                :aria-pressed="selected?.jobId === job.jobId"
                :data-testid="`market-state-job-${job.jobId}`" @click="openJob(job.jobId)">
          <span class="job-market">{{ job.marketCode || job.market || job.instId }}</span>
          <span class="job-close">{{ job.closeAt ? stamp(job.closeAt) : stamp(job.createdAt) }}</span>
          <span class="status-chip" :class="researchJobStatusTone(job.status)">{{ researchJobStatusLabel(job.status) }}</span>
          <span class="job-id" :title="job.jobId">{{ shortId(job.jobId) }}</span>
        </button>
      </section>

      <section class="job-detail" data-testid="market-state-detail">
        <div class="reopen-row">
          <label for="market-state-reopen-input">按任务号重开</label>
          <input id="market-state-reopen-input" v-model.trim="manualJobId" data-testid="market-state-reopen-input"
                 placeholder="输入任务号" autocomplete="off" @keyup.enter="reopen">
          <button type="button" data-testid="market-state-reopen" :disabled="state.loading" @click="reopen">重开</button>
        </div>
        <p v-if="!selected" class="empty">选择左侧记录或输入任务号查看状态、依据与数据质量。</p>
        <template v-else>
          <div class="detail-head">
            <h3 :title="selected.jobId">{{ selected.marketCode || selected.market || selected.instId }} · {{ shortId(selected.jobId) }}</h3>
            <span class="status-chip" :class="researchJobStatusTone(selected.status)" data-testid="market-state-status">
              {{ researchJobStatusLabel(selected.status) }}
            </span>
          </div>
          <dl class="job-meta">
            <dt>任务号</dt><dd class="digest">{{ selected.jobId }}</dd>
            <dt>任务类型 / 周期</dt><dd>{{ selected.jobType }} · {{ selected.bar }}</dd>
            <dt>算法版本</dt><dd>{{ selected.algorithmVersion }}</dd>
            <dt>输入摘要</dt><dd class="digest" data-testid="market-state-digest">{{ selected.inputDigest }}</dd>
            <dt>收盘时间</dt><dd>{{ stamp(selected.closeAt) }}</dd>
            <dt>创建 / 完成时间</dt><dd>{{ stamp(selected.createdAt) }} / {{ stamp(selected.finishedAt) }}</dd>
            <dt>尝试次数</dt><dd>{{ selected.attempt }} / {{ selected.maxAttempts }}</dd>
            <dt v-if="selected.dataRange">数据区间</dt>
            <dd v-if="selected.dataRange">{{ stamp(selected.dataRange.start) }} — {{ stamp(selected.dataRange.end) }}</dd>
          </dl>
          <div v-if="selected.error" class="job-error" role="alert" data-testid="market-state-error">
            <b>{{ selected.error.code }}</b>
            <p>{{ selected.error.message }}</p>
            <small v-if="selected.error.at">{{ stamp(selected.error.at) }}</small>
          </div>
          <p v-if="running" class="job-notice">任务仍在执行，事件订阅与只读轮询会自动刷新；可稍后按任务号重开。</p>
          <div class="job-actions">
            <button type="button" :disabled="state.loading" @click="openJob(selected.jobId)">刷新任务</button>
          </div>

          <template v-if="outcome">
            <div class="state-summary" data-testid="market-state-outcome">
              <div class="state-head">
                <span>市场状态</span>
                <strong :class="marketStateTone(outcome.state)" data-testid="market-state-value">
                  {{ marketStateLabel(outcome.state) }}
                </strong>
                <small v-if="outcome.unknown">保持未知，不视为趋势</small>
              </div>
              <dl class="job-meta">
                <dt>市场 / 周期</dt><dd>{{ outcome.market }} · {{ outcome.timeframe }}</dd>
                <dt>收盘截止</dt><dd data-testid="market-state-cutoff">{{ stamp(outcome.cutoff) }}</dd>
                <dt>观察时间</dt><dd>{{ stamp(outcome.observedAt) }}</dd>
                <dt>原始状态</dt><dd>{{ outcome.stateSource || '缺失' }}</dd>
                <dt>有效样本数</dt><dd data-testid="market-state-samples">
                  {{ outcome.effectiveSamples.closedCandles }} 根已收盘 K 线（要求 {{ outcome.effectiveSamples.requiredCandles }}，预热 {{ outcome.effectiveSamples.warmupCandles }}）；配对 {{ outcome.effectiveSamples.pairedCandles }} 根 / {{ outcome.effectiveSamples.pairing }}
                </dd>
              </dl>
              <h4>指标依据</h4>
              <dl class="evidence-grid">
                <template v-for="row in evidenceRows" :key="row.label">
                  <dt>{{ row.label }}</dt><dd>{{ row.value }}</dd>
                </template>
              </dl>
              <h4>数据质量</h4>
              <ul class="quality-list">
                <li v-for="row in qualityRows" :key="row.key">
                  <b>{{ row.key }}</b> <span class="status-chip" :class="qualityTone(row.status)" data-testid="market-data-quality">{{ qualityStatusLabel(row.status) }}</span>
                  <small>{{ row.detail }}</small>
                </li>
              </ul>
              <details v-if="sourceCheckRows.length">
                <summary>来源检查记录（不覆盖实际校验）</summary>
                <ul class="quality-list">
                  <li v-for="row in sourceCheckRows" :key="`source-${row.rowKey}`">
                    <b>{{ row.key }}</b> <span class="status-chip">{{ row.status }}</span>
                    <small>{{ row.detail }}</small>
                  </li>
                </ul>
              </details>
              <p v-if="outcome.effectiveSamples.pairing !== 'btc-eth'" class="muted">
                配对模型仅对 BTC / ETH 启用；本市场不套用 BTC / ETH 条件。
              </p>
              <details v-if="resultJson">
                <summary>原始结果 JSON</summary>
                <pre data-testid="market-state-json">{{ resultJson }}</pre>
              </details>
            </div>
          </template>
          <p v-else-if="outcomeInvalid" class="job-error" role="alert">结果格式无效，无法展示市场状态；不会把缺失结果解释为趋势。</p>
          <p v-else-if="selected.status === 'SUCCEEDED'" class="muted">结果尚未读取，请刷新任务。</p>
        </template>
      </section>
    </div>
  </section>
</template>

<style scoped>
.market-state-panel{display:grid;gap:14px;min-width:0}
.panel-head{display:flex;justify-content:space-between;align-items:flex-start;gap:16px;flex-wrap:wrap}
h2{font-size:18px;margin:0}h2 small{font-size:12px;font-weight:400;color:var(--muted);margin-left:6px}
h3{font-size:15px;margin:0}h3 small{font-size:12px;font-weight:400;color:var(--muted);margin-left:6px}
h4{font-size:13px;margin:14px 0 8px}
p{margin:0;font-size:12px;line-height:1.7;color:var(--muted);overflow-wrap:anywhere}
.market-settings{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}
.market-setting{display:grid;gap:6px;padding:12px;border:1px solid var(--line);border-radius:7px;background:var(--paper);align-content:start}
.market-setting>div{display:flex;justify-content:space-between;align-items:center;gap:8px}
.market-setting b{font-size:15px}
.setting-state{font-size:11px;border:1px solid var(--line);border-radius:999px;padding:1px 8px}
.setting-state.positive{color:var(--green);border-color:var(--green)}
.setting-state.negative{color:var(--red);border-color:var(--red)}
.submit-bar,.filters,.reopen-row{display:flex;align-items:flex-end;gap:10px;flex-wrap:wrap}
.submit-bar,.filters{padding:12px 14px;border:1px solid var(--line);border-radius:7px;background:var(--paper)}
.task-fixed{font-size:12px;color:var(--muted);padding-bottom:8px}.task-fixed b{margin-right:4px;color:var(--ink)}
label{display:grid;gap:4px;font-size:12px;color:var(--muted)}
button,input,select{font:inherit;font-size:13px;color:var(--ink);background:var(--surface);border:1px solid var(--line);border-radius:5px;padding:7px 9px}
button{cursor:pointer}button:hover:not(:disabled){background:var(--accent-soft);color:var(--accent)}
button:disabled{opacity:.55;cursor:not-allowed}
.primary-action{background:var(--accent);border-color:var(--accent);color:#fff}
.primary-action:hover:not(:disabled){background:var(--accent);color:#fff;filter:brightness(1.05)}
.pending-key,.job-notice{padding:10px 14px;border:1px solid var(--line);border-radius:6px;background:var(--paper);color:var(--accent)}
.pending-key code{font-family:var(--mono);color:var(--ink);overflow-wrap:anywhere}
.job-error{padding:10px 14px;border:1px solid var(--red);border-radius:6px;color:var(--red);background:var(--paper)}
.state-grid{display:grid;grid-template-columns:minmax(0,0.9fr) minmax(0,1.6fr);gap:16px;align-items:start}
.job-list,.job-detail{display:grid;gap:10px;min-width:0;padding:16px;border:1px solid var(--line);border-radius:7px;background:var(--paper)}
.list-head,.detail-head{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap}
.job-row{display:grid;grid-template-columns:auto 1fr auto;gap:4px 8px;align-items:center;width:100%;text-align:left}
.job-row[aria-pressed="true"]{border-color:var(--accent);background:var(--accent-soft)}
.job-market{font-weight:600}.job-close{font-size:11px;color:var(--muted)}.job-id{grid-column:1 / -1;font-family:var(--mono);font-size:11px;color:var(--muted);overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.status-chip{display:inline-flex;align-items:center;padding:2px 8px;border:1px solid var(--line);border-radius:999px;font-size:11px;white-space:nowrap;color:var(--muted)}
.status-chip.positive{color:var(--green);border-color:var(--green)}
.status-chip.negative{color:var(--red);border-color:var(--red)}
.status-chip.active{color:var(--accent);border-color:var(--accent)}
.reopen-row input{flex:1;min-width:140px;font-family:var(--mono)}
.job-meta{display:grid;grid-template-columns:auto minmax(0,1fr);gap:5px 14px;margin:0;padding-top:8px;border-top:1px solid var(--line)}
.job-meta dt{font-size:12px;color:var(--muted)}.job-meta dd{margin:0;font-size:12px;text-align:right;font-family:var(--mono);overflow-wrap:anywhere}
.job-meta dd.digest{font-size:11px;word-break:break-all}
.state-summary{padding-top:10px;border-top:1px solid var(--line)}
.state-head{display:flex;align-items:center;gap:10px;flex-wrap:wrap;font-size:13px}
.state-head span{color:var(--muted)}.state-head strong{font-size:20px}.state-head strong.positive{color:var(--green)}.state-head strong.active{color:var(--accent)}.state-head small{color:var(--muted)}
.evidence-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:5px 18px;margin:0}
.evidence-grid dt{font-size:12px;color:var(--muted)}.evidence-grid dd{margin:0;font-family:var(--mono);font-size:12px;text-align:right}
.quality-list{list-style:none;margin:0;padding:0;display:grid;gap:6px}
.quality-list li{font-size:12px;display:flex;gap:8px;align-items:center;flex-wrap:wrap}
.quality-list small{color:var(--muted)}
.muted{color:var(--muted)}.negative{color:var(--red)}.positive{color:var(--green)}.active{color:var(--accent)}
.empty{padding:8px 0}
pre{margin:8px 0 0;padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--surface);font-family:var(--mono);font-size:11px;line-height:1.6;max-height:360px;overflow:auto;white-space:pre-wrap;word-break:break-word}
@media(max-width:1050px){.state-grid{grid-template-columns:minmax(0,1fr)}.market-settings{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media(max-width:600px){.job-list,.job-detail,.submit-bar,.filters{padding:12px}.market-settings{grid-template-columns:minmax(0,1fr)}.job-meta{grid-template-columns:1fr;gap:2px}.job-meta dd{text-align:left;margin-bottom:6px}.evidence-grid{grid-template-columns:1fr}}
</style>
