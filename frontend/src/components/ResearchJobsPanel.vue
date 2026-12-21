<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { authSession } from '../utils/authSession'
import type { AuthSnapshot } from '../types/transport'
import type { ResearchJobsPanelState } from '../types/researchJobs'
import {
  RESEARCH_BAR,
  RESEARCH_INST_ID,
  RESEARCH_JOB_TYPE,
  RESEARCH_MARKETS,
  isTerminalResearchJobStatus,
  researchJobStatusLabel,
  researchJobStatusTone,
  researchSubscriptionLabel,
} from '../utils/researchJobs'
import { marketStateLabel, safeMarketStateOutcome } from '../utils/marketState'
import {
  RESEARCH_JOBS_TIMEOUT_MILLIS,
  createResearchJobsController,
} from '../utils/researchJobsPanel'

const props = withDefaults(defineProps<{ initialJobId?: string }>(), { initialJobId: '' })
const emit = defineEmits<{ (event: 'job-selected', jobId: string): void }>()

const state = ref<ResearchJobsPanelState>({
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
const recoveryInput = ref('')
const manualJobId = ref('')
const selectedMarket = ref<string>(RESEARCH_INST_ID)
const currentSession = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot

const controller = createResearchJobsController({
  async request(method, path, body, options) {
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
  },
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

watch(() => state.value.pendingKey, key => {
  if (key) recoveryInput.value = key
}, { immediate: true })

watch(
  () => [currentSession().user?.username, currentSession().user?.accountId] as const,
  () => {
    if (controller.syncScope()) void controller.initialize()
  },
)

onMounted(() => {
  void controller.initialize().then(() => {
    if (props.initialJobId && props.initialJobId !== state.value.selected?.jobId) {
      return controller.select(props.initialJobId)
    }
    return undefined
  })
})
onBeforeUnmount(() => {
  controller.dispose()
})

const selected = computed(() => state.value.selected)
const outcome = computed(() => selected.value?.result ? safeMarketStateOutcome(selected.value.result) : null)
const running = computed(() => selected.value !== null && !isTerminalResearchJobStatus(selected.value.status))
const activePending = computed(() => state.value.pendingSubmissions.find(item => (
  !item.legacy && item.instId === selectedMarket.value && item.jobType === RESEARCH_JOB_TYPE
    && item.bar === RESEARCH_BAR && Object.keys(item.parameters).length === 3
    && item.parameters.market === selectedMarket.value && item.parameters.timeframe === RESEARCH_BAR
    && item.parameters.candleCount === 300
)))
const resultText = computed(() => {
  const value = selected.value?.result
  if (value === null || value === undefined) return ''
  try {
    return JSON.stringify(value, null, 2)
  } catch {
    return String(value)
  }
})
const submitLabel = computed(() => (
  activePending.value ? '查询该市场待确认任务（不重发）' : '提交 4H 市场状态任务'
))
const streamLabel = computed(() => researchSubscriptionLabel(state.value.subscription.status))
const streamTone = computed(() => {
  const status = state.value.subscription.status
  if (status === 'streaming') return 'positive'
  if (status === 'failed') return 'negative'
  if (status === 'polling') return 'active'
  return ''
})

const stamp = (value: string | null | undefined): string => {
  const parsed = value ? Date.parse(value) : Number.NaN
  return Number.isFinite(parsed)
    ? new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未记录'
}
const shortId = (id: string): string => (id.length <= 14 ? id : `${id.slice(0, 8)}…${id.slice(-4)}`)
const statusLabel = (status: string): string => researchJobStatusLabel(status)
const tone = (status: string): string => researchJobStatusTone(status)

function submit(): void {
  void controller.submit({ instId: selectedMarket.value })
}
function recover(): void {
  void controller.recoverByKey(recoveryInput.value)
}
function openJob(jobId: string): void {
  manualJobId.value = jobId
  void controller.select(jobId)
}
function openManual(): void {
  void controller.select(manualJobId.value)
}
function reload(): void {
  const jobId = selected.value?.jobId
  if (jobId) void controller.select(jobId)
}
function cancel(): void {
  void controller.cancel()
}
function refresh(): void {
  void controller.refreshList()
}

watch(
  () => state.value.selected?.jobId ?? '',
  jobId => {
    if (jobId) emit('job-selected', jobId)
  },
)

watch(
  () => props.initialJobId,
  jobId => {
    if (jobId && jobId !== state.value.selected?.jobId) void controller.select(jobId)
  },
)
</script>

<template>
  <section class="research-jobs" data-testid="research-jobs-panel">
    <header class="jobs-head">
      <div>
        <h2>研究任务 <small>四市场 4H · 服务器执行</small></h2>
        <p>
          Java 校验操作员身份、冻结输入并记录幂等键；研究服务只负责排队与计算，不持有交易权限，也不会启动策略或下单。
        </p>
      </div>
      <button type="button" class="outline-action" :disabled="state.loading" @click="refresh">
        {{ state.loading ? '读取中…' : '刷新列表' }}
      </button>
    </header>

    <div class="submit-bar">
      <div class="task-fixed">
        <span><b>任务类型</b> {{ RESEARCH_JOB_TYPE }}</span>
        <label><b>市场</b>
          <select v-model="selectedMarket" data-testid="research-job-market">
            <option v-for="item in RESEARCH_MARKETS" :key="item.instId" :value="item.instId">{{ item.label }}</option>
          </select>
        </label>
        <span><b>周期</b> {{ RESEARCH_BAR }}</span>
      </div>
      <button type="button" class="primary-action" data-testid="research-job-submit"
              :disabled="state.submitting" @click="submit">
        {{ state.submitting ? '提交中…' : submitLabel }}
      </button>
    </div>

    <div v-if="state.pendingSubmissions.length" class="pending-key" data-testid="research-job-pending">
      <p v-for="pending in state.pendingSubmissions" :key="pending.key">
        <template v-if="pending.legacy">旧版待确认幂等键 <code>{{ pending.key }}</code>：上下文缺失，仅允许人工按唯一幂等键核对找回。</template>
        <template v-else>{{ pending.instId }} · {{ pending.bar }} 待确认幂等键 <code>{{ pending.key }}</code>：
          提交结果未知，只按任务上下文查询找回，系统不会自动重发。</template>
      </p>
    </div>

    <div class="recover-row">
      <label for="research-recovery-key">按幂等键找回</label>
      <input id="research-recovery-key" v-model.trim="recoveryInput" data-testid="research-recovery-key"
             type="text" autocomplete="off" placeholder="web-…" @keyup.enter="recover">
      <button type="button" data-testid="research-job-recover" @click="recover">查询找回</button>
    </div>

    <p v-if="state.error" class="job-error" role="alert">{{ state.error }}</p>
    <p v-if="state.notice" class="job-notice">{{ state.notice }}</p>

    <div class="jobs-grid">
      <section class="job-list" aria-label="研究任务列表">
        <div class="list-head">
          <h3>最近任务 <small>{{ state.jobs.length }} 条</small></h3>
          <div class="lookup">
            <input v-model.trim="manualJobId" aria-label="任务编号" placeholder="任务编号" @keyup.enter="openManual">
            <button type="button" @click="openManual">打开</button>
          </div>
        </div>
        <p v-if="!state.jobs.length" class="empty">暂无任务记录，可先提交一个 BTC 4H 任务。</p>
        <button v-for="job in state.jobs" :key="job.jobId" type="button" class="job-row"
                :aria-pressed="selected?.jobId === job.jobId" @click="openJob(job.jobId)">
          <span class="job-id" :title="job.jobId">{{ shortId(job.jobId) }}</span>
          <span class="status-chip" :class="tone(job.status)">{{ statusLabel(job.status) }}</span>
          <span class="job-progress">{{ job.progress }}%</span>
          <span class="job-time">{{ stamp(job.createdAt) }}</span>
        </button>
      </section>

      <section class="job-detail" data-testid="research-job-detail">
        <p v-if="!selected" class="empty">选择任务或输入任务编号查看详情。</p>
        <template v-else>
          <div class="detail-head">
            <h3 :title="selected.jobId">任务 {{ shortId(selected.jobId) }}</h3>
            <span class="status-chip" :class="tone(selected.status)" data-testid="research-job-status">
              {{ statusLabel(selected.status) }}
            </span>
          </div>
          <div class="progress" role="progressbar" aria-label="任务进度"
               :aria-valuenow="selected.progress" aria-valuemin="0" aria-valuemax="100">
            <span class="progress-track"><i :style="{ width: selected.progress + '%' }"></i></span>
            <b data-testid="research-job-progress">{{ selected.progress }}%</b>
          </div>
          <dl class="job-meta">
            <dt>任务类型</dt><dd>{{ selected.jobType }}</dd>
            <dt>合约 / 周期</dt><dd>{{ selected.instId }} · {{ selected.bar }}</dd>
            <dt>算法版本</dt><dd>{{ selected.algorithmVersion }}</dd>
            <dt>输入摘要</dt><dd class="digest">{{ selected.inputDigest }}</dd>
            <dt>幂等键</dt><dd class="digest">{{ selected.idempotencyKey }}</dd>
            <dt>创建时间</dt><dd>{{ stamp(selected.createdAt) }}</dd>
            <dt>开始时间</dt><dd>{{ stamp(selected.startedAt) }}</dd>
            <dt>结束时间</dt><dd>{{ stamp(selected.finishedAt) }}</dd>
            <dt>尝试次数</dt><dd>{{ selected.attempt }} / {{ selected.maxAttempts }}</dd>
            <template v-if="selected.dataRange">
              <dt>数据区间</dt>
              <dd>{{ stamp(selected.dataRange.start) }} — {{ stamp(selected.dataRange.end) }}</dd>
            </template>
            <dt>事件订阅</dt>
            <dd>
              <span class="stream-state" data-testid="research-job-stream-state" :class="streamTone">
                {{ streamLabel }}
              </span>
              <small v-if="state.subscription.status === 'polling'">事件流不可用，已降级为只读状态轮询。</small>
              <small v-if="state.subscription.lastError">{{ state.subscription.lastError }}</small>
            </dd>
          </dl>
          <p v-if="selected.cancelRequested" class="job-notice">已请求取消，等待 Worker 停止并落库终态。</p>
          <div v-if="selected.error" class="job-error" role="alert">
            <b>{{ selected.error.code }}</b>
            <p>{{ selected.error.message }}</p>
            <small v-if="selected.error.at">{{ stamp(selected.error.at) }}</small>
          </div>
          <div class="job-actions">
            <button v-if="running" type="button" data-testid="research-job-cancel"
                    :disabled="state.cancelling" @click="cancel">
              {{ state.cancelling ? '取消中…' : '取消任务' }}
            </button>
            <button type="button" @click="reload">刷新任务</button>
          </div>
          <div v-if="resultText" class="result-block">
            <h4>计算结果</h4>
            <p v-if="outcome" class="job-state">
              市场状态：<b :class="outcome.state">{{ marketStateLabel(outcome.state) }}</b>
              <span v-if="outcome.unknown">（保持未知，不视为趋势）</span>
              · 有效样本 {{ outcome.effectiveSamples.closedCandles }} 根
              · 收盘 {{ stamp(outcome.cutoff) }}
            </p>
            <pre data-testid="research-job-result">{{ resultText }}</pre>
          </div>
        </template>
      </section>
    </div>
  </section>
</template>

<style scoped>
.research-jobs{display:grid;gap:14px;min-width:0}
.jobs-head{display:flex;align-items:flex-start;justify-content:space-between;gap:16px;flex-wrap:wrap}
h2{font-size:17px;margin:0}h2 small{font-size:12px;font-weight:400;color:var(--muted);margin-left:6px}
h3{font-size:15px;margin:0}h3 small{font-size:12px;font-weight:400;color:var(--muted);margin-left:6px}
h4{font-size:14px;margin:0 0 8px}
p{margin:0;font-size:12px;line-height:1.75;color:var(--muted);overflow-wrap:anywhere}
.submit-bar{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap;
  padding:14px 16px;border:1px solid var(--line);border-radius:7px;background:var(--paper)}
.task-fixed{display:flex;gap:18px;flex-wrap:wrap;font-size:13px}
.task-fixed b{font-weight:600;color:var(--muted);margin-right:4px;font-size:12px}
button,input{font:inherit;font-size:13px;color:var(--ink);background:var(--surface);
  border:1px solid var(--line);border-radius:5px;padding:8px 10px}
button{cursor:pointer}
button:hover:not(:disabled){background:var(--accent-soft);color:var(--accent)}
button:disabled{opacity:.55;cursor:not-allowed}
.primary-action{background:var(--accent);border-color:var(--accent);color:#fff}
.primary-action:hover:not(:disabled){background:var(--accent);color:#fff;filter:brightness(1.05)}
.pending-key{padding:10px 14px;border:1px dashed var(--amber,var(--accent));border-radius:6px;background:var(--paper)}
.pending-key code{font-family:var(--mono);font-size:12px;color:var(--ink);overflow-wrap:anywhere}
.recover-row{display:flex;align-items:center;gap:8px;flex-wrap:wrap}
.recover-row label{font-size:12px;color:var(--muted)}
.recover-row input{min-width:0;flex:1;font-family:var(--mono)}
.job-error{padding:10px 14px;border:1px solid var(--red);border-radius:6px;color:var(--red);background:var(--paper)}
.job-notice{padding:10px 14px;border:1px solid var(--line);border-radius:6px;color:var(--accent);background:var(--paper)}
.jobs-grid{display:grid;grid-template-columns:minmax(0,1fr) minmax(0,1.35fr);gap:16px;align-items:start}
.job-list,.job-detail{display:grid;gap:10px;min-width:0;padding:16px;border:1px solid var(--line);border-radius:7px;background:var(--paper)}
.list-head,.detail-head{display:flex;align-items:center;justify-content:space-between;gap:10px;flex-wrap:wrap}
.lookup{display:flex;gap:6px;min-width:0}
.lookup input{width:150px;min-width:0}
.job-row{display:grid;grid-template-columns:minmax(80px,1fr) auto auto;gap:4px 10px;align-items:center;
  width:100%;text-align:left;padding:9px 10px}
.job-row[aria-pressed="true"]{border-color:var(--accent);background:var(--accent-soft)}
.job-id{font-family:var(--mono);font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.job-progress{font-family:var(--mono);font-size:12px;text-align:right}
.job-time{grid-column:1 / -1;font-size:11px;color:var(--muted)}
.status-chip{display:inline-flex;align-items:center;padding:2px 8px;border:1px solid var(--line);border-radius:999px;
  font-size:11px;white-space:nowrap;color:var(--muted)}
.status-chip.positive,.stream-state.positive{color:var(--green);border-color:var(--green)}
.status-chip.negative,.stream-state.negative{color:var(--red);border-color:var(--red)}
.status-chip.active,.stream-state.active{color:var(--accent);border-color:var(--accent)}
.progress{display:flex;align-items:center;gap:10px}
.progress-track{position:relative;flex:1;height:8px;border-radius:999px;background:var(--surface);overflow:hidden}
.progress-track i{position:absolute;inset:0 auto 0 0;border-radius:999px;background:var(--accent);transition:width .25s ease}
.progress b{font-family:var(--mono);font-size:12px;min-width:38px;text-align:right}
.job-meta{display:grid;grid-template-columns:auto minmax(0,1fr);gap:6px 14px;margin:0;padding-top:10px;border-top:1px solid var(--line)}
.job-meta dt{font-size:12px;color:var(--muted)}
.job-meta dd{margin:0;font-size:12px;text-align:right;font-family:var(--mono);overflow-wrap:anywhere}
.job-meta dd.digest{font-size:11px;word-break:break-all}
.job-meta small{font-size:11px;color:var(--muted);display:block}
.stream-state{display:inline-flex;align-items:center;padding:1px 8px;border:1px solid var(--line);border-radius:999px;font-size:11px}
.job-actions{display:flex;gap:8px;flex-wrap:wrap}
.result-block{display:grid;gap:6px}
.job-state{font-size:12px;color:var(--muted)}
.job-state b.positive{color:var(--green)}
.job-state b.active{color:var(--accent)}
.result-block pre{margin:0;padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--surface);
  font-family:var(--mono);font-size:11px;line-height:1.6;max-height:320px;overflow:auto;white-space:pre-wrap;word-break:break-word}
.empty{padding:10px 0;color:var(--muted)}
@media(max-width:1050px){.jobs-grid{grid-template-columns:minmax(0,1fr)}}
@media(max-width:600px){
  .job-list,.job-detail,.submit-bar{padding:12px}
  .recover-row input,.lookup input{width:100%;flex:1}
  .lookup{width:100%}
  .job-meta{grid-template-columns:1fr;gap:2px}
  .job-meta dd{text-align:left;margin-bottom:6px}
}
</style>
