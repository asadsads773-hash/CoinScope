<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { authSession } from '../utils/authSession.js'
import {
  STRATEGY_COMPETITION_PATH,
  buildCompetitionInput,
  newCompetitionKey,
  parseCompetitionJob,
  parseCompetitionJobs,
  parseCompetitionTypes,
} from '../utils/strategyCompetition.ts'

const props = defineProps({
  basePayload: { type: Object, default: null },
  candidates: { type: Array, default: () => [] },
  ready: { type: Boolean, default: false },
})

const operator = computed(() => authSession.value.user?.canTrade === true && !authSession.value.user?.readOnly)
const baselineId = ref('')
const jobs = ref([])
const detail = ref(null)
const typeState = ref(null)
const jobIdInput = ref('')
const loadingJobs = ref(false)
const loadingDetail = ref(false)
const submitting = ref(false)
const toggling = ref(false)
const error = ref('')
const notice = ref('')

let activeRequest
const statusTone = status => status === 'SUCCEEDED' ? 'positive' : status === 'FAILED' ? 'negative' : ''
const amount = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4, signDisplay: 'exceptZero' })
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' })
const money = value => Number.isFinite(value) ? amount.format(value) : '—'
const pct = value => Number.isFinite(value) ? value.toFixed(3) + '%' : '—'
const short = value => typeof value === 'string' && value.length > 12 ? value.slice(0, 12) + '…' : value || '—'
const clock = value => value && Number.isFinite(Date.parse(value)) ? date.format(new Date(value)) : '—'
const rows = computed(() => [...(detail.value?.result?.candidates ?? [])].sort((left, right) => {
  if (left.status === 'BENCHMARK') return 1
  if (right.status === 'BENCHMARK') return -1
  return (left.rank ?? 999) - (right.rank ?? 999) || left.candidateId.localeCompare(right.candidateId)
}))
const registeredMode = computed(() => detail.value?.result?.selectionWindow === 'REGISTERED_VALIDATION')
const canResume = job => job && (job.status === 'QUEUED' || job.status === 'RUNNING')
const canSubmit = computed(() => operator.value && props.ready && !!props.basePayload
  && (props.basePayload.cases?.length ?? 0) >= 2 && !!baselineId.value
  && typeState.value?.effectiveEnabled === true && !submitting.value)

watch(() => props.candidates, items => {
  if (!items.some(item => item.id === baselineId.value)) baselineId.value = items[0]?.id ?? ''
}, { immediate: true, deep: true })

function messageOf(cause, fallback) {
  return cause?.response?.data?.detail || cause?.response?.data?.message || fallback
}

function accept(done) {
  if (detail.value?.jobId === done.jobId) detail.value = done
  jobs.value = [done, ...jobs.value.filter(item => item.jobId !== done.jobId)].slice(0, 50)
  activeRequest = undefined
}

async function loadTypes() {
  if (!operator.value) return
  try {
    const { data } = await api.get(STRATEGY_COMPETITION_PATH + '/types')
    typeState.value = parseCompetitionTypes(data)
  } catch (cause) {
    error.value = messageOf(cause, '暂时无法读取策略竞争开关状态。')
  }
}

async function loadJobs() {
  if (!operator.value) return
  const controller = new AbortController()
  activeRequest = controller
  loadingJobs.value = true
  try {
    const { data } = await api.get(STRATEGY_COMPETITION_PATH, { signal: controller.signal, params: { limit: 30 } })
    jobs.value = parseCompetitionJobs(data)
  } catch (cause) {
    if (!controller.signal.aborted) error.value = messageOf(cause, '暂时无法读取策略竞争任务。')
  } finally {
    if (!controller.signal.aborted) loadingJobs.value = false
  }
}

async function openJob(rawId) {
  const jobId = typeof rawId === 'string' ? rawId.trim() : ''
  if (!jobId) return
  const controller = new AbortController()
  activeRequest = controller
  loadingDetail.value = true
  error.value = ''
  notice.value = ''
  try {
    const { data } = await api.get(STRATEGY_COMPETITION_PATH + '/' + encodeURIComponent(jobId), { signal: controller.signal })
    if (controller.signal.aborted) return
    const job = parseCompetitionJob(data)
    detail.value = job
    jobIdInput.value = job.jobId
    jobs.value = [job, ...jobs.value.filter(item => item.jobId !== job.jobId)]
  } catch (cause) {
    if (!controller.signal.aborted) error.value = messageOf(cause, '无法重开该策略竞争任务。')
  } finally {
    if (!controller.signal.aborted) loadingDetail.value = false
  }
}

async function resumeJob(jobId) {
  if (!operator.value || !jobId || loadingDetail.value) return
  loadingDetail.value = true
  error.value = ''
  try {
    const { data } = await api.post(STRATEGY_COMPETITION_PATH + '/' + encodeURIComponent(jobId) + '/resume')
    const job = parseCompetitionJob(data)
    accept(job)
    notice.value = job.status === 'SUCCEEDED'
      ? '任务已按冻结输入恢复并完成。'
      : '任务仍可恢复，当前状态已刷新。'
  } catch (cause) {
    error.value = messageOf(cause, '任务恢复未完成，请稍后重开核对。')
  } finally {
    loadingDetail.value = false
  }
}

async function submit() {
  if (!canSubmit.value) return
  let input
  try {
    input = buildCompetitionInput(props.basePayload, baselineId.value)
  } catch (cause) {
    error.value = cause.message
    return
  }
  const controller = new AbortController()
  activeRequest = controller
  submitting.value = true
  error.value = ''
  notice.value = ''
  try {
    const key = newCompetitionKey()
    const { data } = await api.post(STRATEGY_COMPETITION_PATH, input, {
      signal: controller.signal, timeout: 180000, headers: { 'Idempotency-Key': key },
    })
    if (controller.signal.aborted) return
    const job = parseCompetitionJob(data)
    detail.value = job
    jobIdInput.value = job.jobId
    accept(job)
    notice.value = job.status === 'FAILED'
      ? '任务已登记但计算失败，失败原因已保存。'
      : job.result?.ordinaryReplayOnly
        ? '普通回放比较已完成；未选独立验证冠军，也不会启动策略。'
        : '已登记验证比较完成；最多形成研究候选记录，不会启动策略。'
  } catch (cause) {
    if (!controller.signal.aborted) error.value = messageOf(cause, '策略竞争未完成，请稍后按幂等键重试。')
  } finally {
    if (!controller.signal.aborted) submitting.value = false
  }
}

async function toggleType() {
  if (!operator.value || toggling.value || !typeState.value) return
  toggling.value = true
  error.value = ''
  try {
    const action = typeState.value.enabled ? 'disable' : 'enable'
    const { data } = await api.post(STRATEGY_COMPETITION_PATH + '/types/' + action)
    typeState.value = parseCompetitionTypes(data)
    notice.value = typeState.value.enabled
      ? '策略竞争任务类型已启用。'
      : '策略竞争任务类型已停用；已持久化任务与结果仍可读取。'
  } catch (cause) {
    error.value = messageOf(cause, '策略竞争单项开关更新失败。')
  } finally {
    toggling.value = false
  }
}

onMounted(async () => {
  if (!operator.value) return
  await Promise.all([loadTypes(), loadJobs()])
})
onBeforeUnmount(() => activeRequest?.abort())
</script>

<template>
  <section id="strategy-competition" class="panel competition" aria-labelledby="competition-title">
    <div class="competition-heading">
      <div>
        <h2 id="competition-title">策略竞争任务</h2>
        <p>相同资金、数据、交易时点、风险约束与成本口径独立比较。没有可信登记时只作普通回放，不选独立验证冠军；最终保留期封存且不参与比较，研究候选不启动策略。</p>
      </div>
      <span v-if="typeState" class="badge" :class="typeState.effectiveEnabled ? 'positive' : 'negative'">
        {{ typeState.effectiveEnabled ? '任务入口已启用' : '任务入口已停用' }}
      </span>
    </div>

    <p v-if="!operator" role="status">仅操作员可以发起、重开或停用策略竞争任务。</p>
    <template v-else>
      <div class="competition-tools">
        <label>基准候选
          <select v-model="baselineId" :disabled="!candidates.length">
            <option v-for="item in candidates" :key="item.id" :value="item.id">{{ item.name }}</option>
          </select>
        </label>
        <button type="button" class="outline-action" :disabled="!canSubmit" @click="submit">
          {{ submitting ? '正在比较…' : '运行策略竞争' }}
        </button>
        <button v-if="typeState" type="button" class="outline-action" :disabled="toggling" @click="toggleType">
          {{ toggling ? '更新中…' : typeState.enabled ? '单项停用' : '恢复入口' }}
        </button>
      </div>
      <p v-if="!ready || candidates.length < 2" role="status">先在下方复测设置中选择至少两套候选，再指定基准提交竞争。</p>
      <p v-if="typeState && !typeState.effectiveEnabled" class="negative" role="status">
        当前入口关闭（{{ typeState.reason }}），不能新建任务；历史记录仍可读取。
      </p>

      <form class="competition-reopen" @submit.prevent="openJob(jobIdInput)">
        <label>按任务号重开 <input v-model.trim="jobIdInput" placeholder="输入已登记的竞争任务编号" maxlength="64" /></label>
        <button class="outline-action" :disabled="loadingDetail || !jobIdInput">重开</button>
        <button class="outline-action" type="button" :disabled="loadingJobs" @click="loadJobs">
          {{ loadingJobs ? '刷新中…' : '刷新任务' }}
        </button>
      </form>
      <p v-if="error" class="negative" role="alert">{{ error }}</p>
      <p v-if="notice" role="status">{{ notice }}</p>

      <div v-if="jobs.length" class="competition-jobs" role="region" aria-label="已登记的策略竞争任务" tabindex="0">
        <table>
          <thead><tr><th scope="col">任务号</th><th scope="col">状态</th><th scope="col">版本</th><th scope="col">输入摘要</th><th scope="col">创建时间</th><th scope="col">操作</th></tr></thead>
          <tbody>
            <tr v-for="job in jobs" :key="job.jobId" :class="{ chosen: detail?.jobId === job.jobId }">
              <th scope="row">{{ short(job.jobId) }}</th>
              <td :class="statusTone(job.status)">{{ job.statusLabel }}</td>
              <td>{{ job.strategyVersion }}</td>
              <td :title="job.inputDigest">{{ short(job.inputDigest) }}</td>
              <td>{{ clock(job.createdAt) }}</td>
              <td>
                <button type="button" class="outline-action" @click="openJob(job.jobId)">打开</button>
                <button v-if="canResume(job)" type="button" class="outline-action" :disabled="loadingDetail" @click="resumeJob(job.jobId)">恢复</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <article v-if="detail" class="competition-detail" aria-live="polite">
        <dl class="competition-meta">
          <div><dt>任务号</dt><dd>{{ detail.jobId }}</dd></div>
          <div><dt>状态</dt><dd :class="statusTone(detail.status)">{{ detail.statusLabel }}</dd></div>
          <div><dt>算法版本</dt><dd>{{ detail.algorithmVersion }}</dd></div>
          <div><dt>策略版本</dt><dd>{{ detail.strategyVersion }}</dd></div>
          <div><dt>输入摘要</dt><dd :title="detail.inputDigest">{{ detail.inputDigest }}</dd></div>
          <div><dt>完成时间</dt><dd>{{ clock(detail.finishedAt) }}</dd></div>
        </dl>
        <p v-if="detail.error" class="negative" role="alert">失败原因：{{ detail.error }}</p>

        <template v-if="detail.result">
          <p class="competition-decision" :class="detail.result.ordinaryReplayOnly ? '' : detail.result.allEliminated ? 'negative' : 'positive'">
            {{ detail.result.ordinaryReplayOnly
              ? '普通回放比较：没有可信验证登记，不选独立验证冠军，也不形成候选记录。'
              : detail.result.allEliminated
                ? '全部候选淘汰，未形成候选记录，无合格策略。'
                : `形成研究候选记录：${detail.result.champion}（未晋级、未启动策略）。` }}
          </p>
          <dl class="competition-meta">
            <div><dt>独立资金 · USDT</dt><dd>{{ money(detail.result.capitalAmountUsdt) }}（不合并）</dd></div>
            <div><dt>基准候选</dt><dd>{{ detail.result.baselineId }}</dd></div>
            <div><dt>成本口径</dt><dd>{{ detail.result.costBaseBps }} / {{ detail.result.costStressBps }} bps</dd></div>
            <div><dt>比较模式</dt><dd>{{ registeredMode ? '已登记验证比较' : '普通回放比较（非冠军选拔）' }}</dd></div>
            <div><dt>预算边界</dt><dd>受限研究预算 · 部署 {{ money(detail.result.deployedCapitalUsdt) }} USDT</dd></div>
            <div><dt>合格策略</dt><dd>{{ detail.result.noQualifiedStrategy ? '无' : '有研究候选记录' }}</dd></div>
            <div><dt>数据完整性</dt><dd>{{ detail.result.dataStatus }} · {{ detail.result.dataComputedCount }}/{{ detail.result.dataCandidateCount }} 个候选 · {{ detail.result.dataBars }} 根 · 预热 {{ detail.result.dataWarmupBars }} 根</dd></div>
            <div><dt>历史资金费</dt><dd>{{ detail.result.dataFundingEvents }} 次</dd></div>
          </dl>

          <div class="competition-table-wrap" role="region" aria-label="策略竞争验证期排名" tabindex="0">
            <table>
              <thead><tr>
                <th scope="col">排名</th><th scope="col">候选</th><th scope="col">状态</th>
                <th scope="col">验证净表现</th><th scope="col">双倍成本净表现</th><th scope="col">最大回撤</th>
                <th scope="col">样本量</th><th scope="col">基准增量</th><th scope="col">数据</th><th scope="col">淘汰理由</th>
              </tr></thead>
              <tbody>
                <tr v-for="row in rows" :key="row.candidateId">
                  <td>{{ row.rank ?? '—' }}</td>
                  <th scope="row">{{ row.name }}<small>{{ row.candidateVersion }}</small></th>
                  <td>{{ row.status === 'BENCHMARK' ? '基准' : row.status === 'QUALIFIED' ? '候选记录' : row.status === 'REPLAY_RANKED' ? '回放通过（非冠军）' : '淘汰' }}<span v-if="row.tied"> · 并列</span></td>
                  <td :class="(row.netUsdt ?? 0) < 0 ? 'negative' : 'positive'">{{ money(row.netUsdt) }}</td>
                  <td :class="(row.stressNetUsdt ?? 0) < 0 ? 'negative' : 'positive'">{{ money(row.stressNetUsdt) }}</td>
                  <td>{{ pct(row.maxDrawdownPercent) }}</td>
                  <td>{{ row.closedTradeCount ?? '—' }} 笔 / {{ row.tradingDays == null ? '—' : row.tradingDays.toFixed(1) }} 天</td>
                  <td>{{ row.status === 'BENCHMARK' ? '—' : money(row.benchmarkNetDeltaUsdt) }}</td>
                  <td>{{ row.dataComplete ? '完整' : '不完整' }}</td>
                  <td>
                    <span v-if="row.status === 'QUALIFIED'">{{ row.tied ? '并列排名，按候选编号稳定排序' : '通过登记验证，仅形成研究候选记录' }}</span>
                    <span v-else-if="row.status === 'REPLAY_RANKED'">普通回放通过约束，但不产生独立验证冠军或候选记录</span>
                    <span v-else-if="row.status === 'BENCHMARK'">基准，不参与排名</span>
                    <ul v-else-if="row.eliminationReasons.length">
                      <li v-for="reason in row.eliminationReasons" :key="reason.code">{{ reason.message }}</li>
                    </ul>
                    <span v-else>未通过</span>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-if="detail.result.holdoutWindow" class="note">最终保留期已封存（{{ clock(detail.result.holdoutWindow.from) }} 至 {{ clock(detail.result.holdoutWindow.to) }}），与选择 K 线及输入窗口隔离，本次未读取、未参与比较。</p>
          <details class="note">
            <summary>口径与限制</summary>
            <ul><li v-for="warning in detail.result.warnings" :key="warning">{{ warning }}</li></ul>
          </details>
        </template>
      </article>
    </template>
  </section>
</template>

<style scoped>
.competition{display:grid;gap:14px;padding:18px;min-width:0}
.competition-heading{display:flex;align-items:flex-start;justify-content:space-between;gap:14px}
.competition-heading p,.note,.competition-tools label,.competition-reopen label{font-size:12px;color:var(--muted);line-height:1.7}
.competition-tools,.competition-reopen{display:flex;align-items:flex-end;gap:10px;flex-wrap:wrap}
.competition-tools select,.competition-reopen input{display:block;margin-top:5px;padding:8px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink);font:inherit;font-size:13px}
.competition-reopen{justify-content:flex-start;padding-top:10px;border-top:1px solid var(--line)}
.competition-jobs,.competition-table-wrap{overflow-x:auto;max-width:100%}
table{width:100%;border-collapse:collapse;font-size:12px;min-width:760px}
th,td{padding:8px 9px;border-bottom:1px solid var(--line);text-align:left;vertical-align:top}
thead th{color:var(--muted);font-weight:600;white-space:nowrap}
tbody th small{display:block;color:var(--muted);font-weight:400;margin-top:3px}
.chosen{background:var(--accent-soft)}
.positive{color:var(--green)}.negative{color:var(--red)}
.competition-detail{display:grid;gap:12px;padding-top:12px;border-top:1px solid var(--line)}
.competition-meta{display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:8px;margin:0}
.competition-meta div{padding:9px 10px;background:var(--paper);border-radius:6px;min-width:0}
.competition-meta dt{font-size:11px;color:var(--muted);margin-bottom:4px}
.competition-meta dd{margin:0;font:12px var(--mono);overflow-wrap:anywhere}
.competition-decision{font-weight:600;font-size:14px;margin:0}
ul{margin:0;padding-left:17px}
@media(max-width:640px){.competition{padding:12px}.competition-heading{display:grid}.competition-meta{grid-template-columns:minmax(0,1fr)}}
</style>
