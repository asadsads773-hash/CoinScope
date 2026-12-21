<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import api from '../utils/api.js'
import {
  EVIDENCE_KINDS, EVIDENCE_KIND_LABELS, EVIDENCE_SOURCES, EVIDENCE_SOURCE_LABELS,
  LIFECYCLE_STATES, allowedTargets, evidenceExpired, lifecycleStateLabel, lifecycleTone,
  readableEvent, transitionLabel, validEvidence, validLifecycleDetail, validLifecycleSnapshot,
} from '../utils/strategyLifecycle.js'
import { getCurrentUser } from '../utils/authSession.js'

const templates = ['double-ma', 'ema-cross', 'boll-channel', 'atr-rsi', 'dual-thrust', 'turtle-signal']
const instruments = ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']
const bars = ['15m', '1H', '4H']
const criteriaLabels = {
  requireResearch: '研究检查',
  requireOutsideSample: '样本外验证',
  requireCostStress: '双倍成本压力',
  requireRiskPolicy: '风险政策',
  requireCandidateReview: '候选复核',
  requireDemoRisk: '模拟盘风险准入',
  requireObservationMinimum: '最短观察期',
  requireReconciliation: '观察账本对账',
}
const loading = ref(false)
const error = ref('')
const notice = ref('')
const snapshot = ref(null)
const detail = ref(null)
const selectedId = ref('')
const filterText = ref('')
const createError = ref('')
const creating = ref(false)
const transitionError = ref('')
const previewError = ref('')
const previewing = ref(false)
const confirming = ref(false)
const preview = ref(null)
const renewalError = ref('')
const renewalBusy = ref(false)
const renewalResult = ref(null)
const evidenceBusy = ref(false)
const evidenceError = ref('')
const evidenceNotice = ref('')
const currentUser = computed(() => getCurrentUser())
const reviewer = computed(() => currentUser.value?.username || currentUser.value?.name || '当前登录操作员')
const versionForm = reactive({
  strategyKey: '',
  displayName: '',
  templateId: 'double-ma',
  instId: 'BTC-USDT-SWAP',
  bar: '4H',
  parametersText: '{\n  "fast_window": 10,\n  "slow_window": 20\n}',
  evidenceTaskId: '',
  researchBudgetEndsAt: '',
})
const criteria = reactive({
  requireResearch: true,
  requireOutsideSample: true,
  requireCostStress: true,
  requireRiskPolicy: true,
  requireCandidateReview: true,
  requireDemoRisk: true,
  requireObservationMinimum: true,
  requireReconciliation: true,
})
const transitionForm = reactive({
  target: '',
  reason: '',
  evidenceTaskId: '',
  evidenceIds: {},
})
const evidenceForm = reactive({
  kind: 'RESEARCH',
  sourceType: 'RESEARCH_JOB',
  sourceId: '',
  sourceVersion: '',
  accountId: currentUser.value?.accountId || '',
  sessionId: '',
})
const manualForm = reactive({ decision: '', reason: '' })
const renewalForm = reactive({
  newPeriodEndsAt: '',
  reason: '',
  evidenceTaskId: '',
})

const versions = computed(() => snapshot.value?.versions || [])
const visibleVersions = computed(() => {
  const needle = filterText.value.trim().toLowerCase()
  if (!needle) return versions.value
  return versions.value.filter(item =>
    [item.strategyKey, item.displayName, item.versionId, item.templateId, item.instId]
      .some(value => String(value || '').toLowerCase().includes(needle)))
})
const targets = computed(() => allowedTargets(detail.value?.lifecycle))
const stateCounts = computed(() => Object.fromEntries(LIFECYCLE_STATES.map(state => [
  state.id, versions.value.filter(item => item.lifecycle?.state === state.id).length,
])))
const selectedCriteria = computed(() => detail.value?.version?.admissionCriteria || {})
const evidenceRequired = computed(() => transitionForm.target &&
  !['PAUSED', 'RETIRED'].includes(transitionForm.target))
const manualReviewRequired = computed(() => detail.value?.lifecycle?.state === 'PENDING_MANUAL_REVIEW'
  && ['OBSERVING', 'RETIRED'].includes(transitionForm.target))
const detailEvidence = computed(() => detail.value?.evidence || [])
const selectedEvidence = computed(() => EVIDENCE_KINDS
  .map(item => ({ kind: item.id, evidenceId: transitionForm.evidenceIds[item.id] }))
  .filter(item => item.evidenceId))
const requiredEvidenceKinds = computed(() => {
  if (!transitionForm.target || !detail.value) return []
  const criteria = detail.value.version?.admissionCriteria || {}
  const required = []
  const add = (kind, field) => { if (criteria[field] !== false) required.push(kind) }
  if (transitionForm.target === 'CANDIDATE' || transitionForm.target === 'OBSERVING'
      || transitionForm.target === 'PENDING_MANUAL_REVIEW') {
    add('RESEARCH', 'requireResearch')
    add('OUT_OF_SAMPLE', 'requireOutsideSample')
    add('COST_STRESS', 'requireCostStress')
    add('RISK_POLICY', 'requireRiskPolicy')
  }
  if (transitionForm.target === 'OBSERVING' || transitionForm.target === 'PENDING_MANUAL_REVIEW') {
    add('CANDIDATE_REVIEW', 'requireCandidateReview')
    add('DEMO_RISK', 'requireDemoRisk')
  }
  if (transitionForm.target === 'PENDING_MANUAL_REVIEW') {
    add('OBSERVATION_MINIMUM', 'requireObservationMinimum')
    add('RECONCILIATION', 'requireReconciliation')
  }
  return required
})
const evidenceReady = computed(() => requiredEvidenceKinds.value.every(kind => {
  const evidenceId = transitionForm.evidenceIds[kind]
  const proof = detailEvidence.value.find(item => item.kind === kind && item.evidenceId === evidenceId)
  return proof && validEvidence(proof) && proof.verdict === 'PASSED' && !evidenceExpired(proof)
}))
const manualReady = computed(() => !manualReviewRequired.value
  || (['APPROVE', 'REJECT'].includes(manualForm.decision) && manualForm.reason.trim().length >= 4))

function problem(exception) {
  return exception?.response?.data?.detail || exception?.response?.data?.message ||
    exception?.message || '请求未完成，请稍后重试。'
}

function formatTime(value) {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'medium',
  }).format(date)
}

function shortDigest(value) {
  return value ? `${value.slice(0, 12)}…${value.slice(-8)}` : '—'
}

function stateLabel(value) {
  return lifecycleStateLabel(value)
}

function localToIso(value) {
  if (!value) return null
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) throw new Error('请填写有效的日期时间。')
  return date.toISOString()
}

async function loadList(preferredId = selectedId.value) {
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/lifecycle', {
      params: { limit: snapshot.value?.permissions ? 500 : 200 },
    })
    if (!validLifecycleSnapshot(data)) throw new Error('生命周期列表响应未通过完整性与权限边界校验。')
    snapshot.value = data
    if (!data.enabled) {
      detail.value = null
      selectedId.value = ''
      return
    }
    const desired = data.versions.some(item => item.versionId === preferredId)
      ? preferredId : data.versions[0]?.versionId || ''
    if (desired) await loadDetail(desired)
    else {
      selectedId.value = ''
      detail.value = null
    }
  } catch (exception) {
    error.value = problem(exception)
    if (!snapshot.value) {
      snapshot.value = null
      detail.value = null
    }
  } finally {
    loading.value = false
  }
}

async function loadDetail(versionId) {
  if (!versionId) return
  transitioning(versionId)
  const { data } = await api.get(`/quant/research/lifecycle/${encodeURIComponent(versionId)}`)
  if (!validLifecycleDetail(data)) throw new Error('生命周期详情响应未通过审计与权限边界校验。')
  selectedId.value = versionId
  detail.value = data
}

function transitioning(id) {
  if (selectedId.value !== id) {
    preview.value = null
    transitionError.value = ''
    previewError.value = ''
    renewalError.value = ''
    renewalResult.value = null
    transitionForm.target = ''
    transitionForm.reason = ''
    transitionForm.evidenceTaskId = ''
    transitionForm.evidenceIds = {}
    manualForm.decision = ''
    manualForm.reason = ''
    evidenceError.value = ''
    evidenceNotice.value = ''
  }
}

async function selectVersion(versionId) {
  error.value = ''
  notice.value = ''
  try {
    await loadDetail(versionId)
  } catch (exception) {
    error.value = problem(exception)
  }
}

async function createVersion() {
  if (creating.value) return
  createError.value = ''
  let parameters
  try {
    parameters = JSON.parse(versionForm.parametersText)
    if (!parameters || typeof parameters !== 'object' || Array.isArray(parameters)) {
      throw new Error('参数必须是 JSON 对象。')
    }
  } catch (exception) {
    createError.value = exception.message || '策略参数不是有效 JSON。'
    return
  }
  creating.value = true
  try {
    const body = {
      requestId: crypto.randomUUID(),
      strategyKey: versionForm.strategyKey.trim(),
      displayName: versionForm.displayName.trim(),
      templateId: versionForm.templateId,
      instId: versionForm.instId,
      bar: versionForm.bar,
      parameters,
      admissionCriteria: { ...criteria, livePromotionProhibited: true },
      evidenceTaskId: versionForm.evidenceTaskId.trim(),
    }
    const budget = localToIso(versionForm.researchBudgetEndsAt)
    if (budget) body.researchBudgetEndsAt = budget
    const { data } = await api.post('/quant/research/lifecycle/versions', body)
    const versionId = data?.version?.versionId
    if (!versionId) throw new Error('冻结版本响应缺少版本编号。')
    notice.value = '冻结版本已创建；策略内容与准入条件均不可再修改。'
    versionForm.strategyKey = ''
    versionForm.displayName = ''
    versionForm.evidenceTaskId = ''
    await loadList(versionId)
  } catch (exception) {
    createError.value = problem(exception)
  } finally {
    creating.value = false
  }
}

function chooseTarget(target) {
  transitionForm.target = target
  preview.value = null
  transitionError.value = ''
  previewError.value = ''
  transitionForm.evidenceIds = {}
  manualForm.decision = target === 'OBSERVING' ? 'APPROVE' : target === 'RETIRED' ? 'REJECT' : ''
  manualForm.reason = ''
}

function toggleEvidence(kind, evidenceId) {
  if (transitionForm.evidenceIds[kind] === evidenceId) delete transitionForm.evidenceIds[kind]
  else transitionForm.evidenceIds = { ...transitionForm.evidenceIds, [kind]: evidenceId }
  preview.value = null
  transitionError.value = ''
}

async function bindEvidence() {
  if (evidenceBusy.value || !detail.value) return
  evidenceBusy.value = true
  evidenceError.value = ''
  evidenceNotice.value = ''
  try {
    const body = {
      kind: evidenceForm.kind,
      sourceType: evidenceForm.sourceType,
      sourceId: evidenceForm.sourceId.trim(),
      accountId: evidenceForm.accountId.trim(),
    }
    if (evidenceForm.sourceVersion.trim()) body.sourceVersion = evidenceForm.sourceVersion.trim()
    if (evidenceForm.sessionId.trim()) body.sessionId = evidenceForm.sessionId.trim()
    const { data } = await api.post(
      `/quant/research/lifecycle/${encodeURIComponent(selectedId.value)}/evidence`,
      body,
    )
    if (!data?.evidence?.evidenceId || data.executionRequested !== false ||
        data.accountMutation !== false || data.liveTradingEnabled !== false) {
      throw new Error('正式证据绑定响应未通过无副作用与来源校验。')
    }
    evidenceNotice.value = `已绑定服务端正式证据 ${data.evidence.evidenceId}（${EVIDENCE_KIND_LABELS[data.evidence.kind] || data.evidence.kind}）。`
    evidenceForm.sourceId = ''
    evidenceForm.sourceVersion = ''
    evidenceForm.sessionId = ''
    await loadDetail(selectedId.value)
  } catch (exception) {
    evidenceError.value = problem(exception)
  } finally {
    evidenceBusy.value = false
  }
}

async function createPreview() {
  if (previewing.value || !detail.value || !transitionForm.target) return
  transitionError.value = ''
  previewError.value = ''
  if (!transitionForm.reason.trim()) {
    transitionError.value = '状态变更必须填写理由。'
    return
  }
  if (evidenceRequired.value && !evidenceReady.value) {
    transitionError.value = '缺少必需的服务端正式证据、证据未通过或已过期；已阻断提交。'
    return
  }
  if (!manualReady.value) {
    transitionError.value = '人工审核必须单独填写审核理由；审核人与确认版本由服务端记录。'
    return
  }
  previewing.value = true
  try {
    const body = {
      expectedRevision: detail.value.lifecycle.revision,
      targetState: transitionForm.target,
      reason: transitionForm.reason.trim(),
      evidenceTaskId: transitionForm.evidenceTaskId.trim() || 'formal-evidence',
      evidenceIds: selectedEvidence.value,
    }
    if (manualReviewRequired.value) {
      body.manualReview = { decision: manualForm.decision, reason: manualForm.reason.trim() }
    }
    const { data } = await api.post(
      `/quant/research/lifecycle/${encodeURIComponent(selectedId.value)}/transitions/preview`,
      body,
    )
    if (!data?.previewId || data.executionRequested !== false ||
        data.accountMutation !== false || data.liveTradingEnabled !== false) {
      throw new Error('变更预览响应未通过无副作用边界校验。')
    }
    preview.value = data
  } catch (exception) {
    transitionError.value = problem(exception)
  } finally {
    previewing.value = false
  }
}

async function confirmTransition() {
  if (confirming.value || !preview.value || !detail.value) return
  confirming.value = true
  previewError.value = ''
  const pending = preview.value
  try {
    const body = {
      requestId: crypto.randomUUID(),
      previewId: pending.previewId,
      expectedRevision: pending.expectedRevision,
      targetState: pending.targetState,
      reason: transitionForm.reason.trim(),
      evidenceTaskId: pending.evidenceTaskId || 'formal-evidence',
      evidenceIds: selectedEvidence.value,
    }
    if (manualReviewRequired.value) {
      body.manualReview = { decision: manualForm.decision, reason: manualForm.reason.trim() }
    }
    const { data } = await api.post(
      `/quant/research/lifecycle/${encodeURIComponent(selectedId.value)}/transitions`,
      body,
    )
    if (data?.executionRequested !== false || data?.accountMutation !== false ||
        data?.liveTradingEnabled !== false) {
      throw new Error('状态变更响应出现越权副作用标记，已停止操作。')
    }
    notice.value = `已提交：${stateLabel(data.lifecycle.state)}。未触发委托、账户改动或实盘权限。`
    preview.value = null
    transitionForm.reason = ''
    transitionForm.evidenceTaskId = ''
    transitionForm.target = ''
    transitionForm.evidenceIds = {}
    manualForm.decision = ''
    manualForm.reason = ''
    await loadList(selectedId.value)
  } catch (exception) {
    previewError.value = problem(exception)
    preview.value = null
    try {
      await loadDetail(selectedId.value)
    } catch {
      // Preserve the original approval error and never replay the write.
    }
  } finally {
    confirming.value = false
  }
}

async function renewBudget() {
  if (renewalBusy.value || !detail.value) return
  renewalError.value = ''
  renewalResult.value = null
  if (!renewalForm.reason.trim() || !renewalForm.evidenceTaskId.trim()) {
    renewalError.value = '续期必须填写理由与证据任务号。'
    return
  }
  let end
  try {
    end = localToIso(renewalForm.newPeriodEndsAt)
    if (!end) throw new Error('请填写新的研究预算到期时间。')
  } catch (exception) {
    renewalError.value = exception.message
    return
  }
  renewalBusy.value = true
  try {
    const { data } = await api.post(
      `/quant/research/lifecycle/${encodeURIComponent(selectedId.value)}/budget-renewals`,
      {
        requestId: crypto.randomUUID(),
        expectedRevision: detail.value.lifecycle.revision,
        newPeriodEndsAt: end,
        reason: renewalForm.reason.trim(),
        evidenceTaskId: renewalForm.evidenceTaskId.trim(),
      },
    )
    if (data?.promotion !== false || data?.stateChanged !== false ||
        data?.executionRequested !== false || data?.accountMutation !== false) {
      throw new Error('研究预算续期响应错误地声称晋级或交易副作用，已拒绝采信。')
    }
    renewalResult.value = data
    notice.value = '研究预算已续期；生命周期状态与 revision 未改变，这不是策略晋级。'
    renewalForm.reason = ''
    renewalForm.evidenceTaskId = ''
    renewalForm.newPeriodEndsAt = ''
    await loadList(selectedId.value)
  } catch (exception) {
    renewalError.value = problem(exception)
  } finally {
    renewalBusy.value = false
  }
}

onMounted(loadList)
</script>

<template>
  <section class="lifecycle panel" aria-label="策略生命周期与准入">
    <header class="lifecycle-head">
      <div>
        <span class="eyebrow">第 28 项 · Java 控制面</span>
        <h2>策略生命周期与准入</h2>
        <p>冻结版本、准入条件、状态与审计全部由 Java 管理。页面只登记控制面事实，不启动策略、不调用交易所、不改账户、不开通实盘。</p>
      </div>
      <div class="boundary-chips" aria-label="操作边界">
        <span>委托 0</span><span>账户改动 0</span><span>实盘 关闭</span>
        <span>预算续期 ≠ 晋级</span>
      </div>
    </header>

    <p v-if="error" class="alert" role="alert">{{ error }} <button class="link" @click="loadList()">重试</button></p>
    <p v-if="notice" class="success" role="status">{{ notice }}</p>

    <div class="state-strip" aria-label="版本状态统计">
      <article v-for="state in LIFECYCLE_STATES" :key="state.id">
        <small>{{ state.label }}</small><strong>{{ stateCounts[state.id] || 0 }}</strong>
      </article>
    </div>

    <details class="freeze-card" open>
      <summary>冻结新策略版本 <span>创建后内容、参数与准入条件不可修改</span></summary>
      <form class="freeze-grid" @submit.prevent="createVersion">
        <label>策略键<input v-model="versionForm.strategyKey" required pattern="[A-Za-z0-9][A-Za-z0-9._:-]{1,119}" placeholder="btc-4h-double-ma" /></label>
        <label>显示名称<input v-model="versionForm.displayName" required maxlength="160" placeholder="BTC 4H 双均线 v1" /></label>
        <label>模板<select v-model="versionForm.templateId"><option v-for="item in templates" :key="item" :value="item">{{ item }}</option></select></label>
        <label>合约<select v-model="versionForm.instId"><option v-for="item in instruments" :key="item" :value="item">{{ item }}</option></select></label>
        <label>周期<select v-model="versionForm.bar"><option v-for="item in bars" :key="item" :value="item">{{ item }}</option></select></label>
        <label>证据任务号<input v-model="versionForm.evidenceTaskId" required maxlength="120" placeholder="任务编号" /></label>
        <label>研究预算到期（可选）<input v-model="versionForm.researchBudgetEndsAt" type="datetime-local" /></label>
        <label class="wide">策略参数（JSON）<textarea v-model="versionForm.parametersText" rows="4" spellcheck="false"></textarea></label>
        <fieldset class="wide criteria-fields">
          <legend>冻结准入条件</legend>
          <label v-for="(label,key) in criteriaLabels" :key="key"><input v-model="criteria[key]" type="checkbox" />{{ label }}</label>
          <span class="fixed-prohibition">实盘晋级：始终禁止</span>
        </fieldset>
        <div class="wide form-actions">
          <button class="primary" :disabled="creating">{{ creating ? '正在冻结…' : '冻结版本' }}</button>
          <span>创建后如参数或准入条件变化，必须新建版本。</span>
        </div>
        <p v-if="createError" class="alert wide" role="alert">{{ createError }}</p>
      </form>
    </details>

    <p v-if="snapshot && !snapshot.enabled" class="alert" role="alert">策略生命周期控制面未启用；既有策略、账户与页面保持不变。</p>

    <div v-else class="lifecycle-grid">
      <aside class="version-list">
        <div class="list-head">
          <h3>冻结版本 <small>{{ visibleVersions.length }} / {{ versions.length }}</small></h3>
          <button class="link" :disabled="loading" @click="loadList()">{{ loading ? '刷新中…' : '刷新' }}</button>
        </div>
        <input v-model="filterText" class="filter" aria-label="筛选策略版本" placeholder="按策略键、名称、合约或版本筛选" />
        <p v-if="!visibleVersions.length" class="empty">还没有冻结版本。先在上方冻结一个有证据任务号的策略版本。</p>
        <button
          v-for="item in visibleVersions" :key="item.versionId"
          class="version-card" :aria-pressed="selectedId===item.versionId"
          @click="selectVersion(item.versionId)">
          <span>
            <b>{{ item.displayName }}</b>
            <small>{{ item.strategyKey }} · v{{ item.versionNo }} · {{ item.instId }} · {{ item.bar }}</small>
          </span>
          <span class="state-pill" :class="lifecycleTone(item.lifecycle.state)">{{ stateLabel(item.lifecycle.state) }}</span>
          <small class="digest">rev {{ item.lifecycle.revision }} · {{ shortDigest(item.contentDigest) }}</small>
        </button>
      </aside>

      <article v-if="detail" class="detail-card">
        <header class="detail-head">
          <div>
            <span class="eyebrow">{{ detail.version.strategyKey }} · v{{ detail.version.versionNo }}</span>
            <h3>{{ detail.version.displayName }}</h3>
            <p>{{ detail.version.templateId }} · {{ detail.version.instId }} · {{ detail.version.bar }} · 证据 {{ detail.version.evidenceTaskId }}</p>
          </div>
          <div class="state-block">
            <span class="state-pill large" :class="lifecycleTone(detail.lifecycle.state)">{{ stateLabel(detail.lifecycle.state) }}</span>
            <small>revision {{ detail.lifecycle.revision }}</small>
          </div>
        </header>

        <div class="risk-boundary" :class="{ blocked: !detail.lifecycle.newRiskAllowed }">
          <b>{{ detail.lifecycle.newRiskAllowed ? '新风险门禁：允许' : '新风险门禁：阻断' }}</b>
          <span v-if="detail.lifecycle.newRiskAllowed">仅当绑定版本处于“模拟观察”时，Java 才允许新增模拟风险。</span>
          <span v-else>暂停、淘汰、候选、研究及待评审状态均阻止新增风险；已有减仓与平仓通道独立保留。</span>
          <small>绑定实例 {{ detail.boundSessionCount }} · 活动审计 {{ detail.events.length }} 条</small>
        </div>

        <dl class="meta-grid">
          <div><dt>版本编号</dt><dd :title="detail.version.versionId">{{ detail.version.versionId }}</dd></div>
          <div><dt>内容摘要</dt><dd :title="detail.version.contentDigest">{{ shortDigest(detail.version.contentDigest) }}</dd></div>
          <div><dt>准入摘要</dt><dd :title="detail.version.admissionDigest">{{ shortDigest(detail.version.admissionDigest) }}</dd></div>
          <div><dt>冻结时间</dt><dd>{{ formatTime(detail.version.frozenAt) }}</dd></div>
          <div><dt>冻结主体</dt><dd>{{ detail.version.createdBy }}</dd></div>
          <div><dt>研究预算到期</dt><dd>{{ formatTime(detail.lifecycle.researchBudgetEndsAt) }}</dd></div>
          <div><dt>观察起点</dt><dd>{{ formatTime(detail.lifecycle.observationStartedAt) }}</dd></div>
          <div><dt>预算续期次数</dt><dd>{{ detail.lifecycle.budgetRenewalCount }}</dd></div>
        </dl>

        <section class="criteria-view">
          <h4>冻结准入条件</h4>
          <div class="gate-grid">
            <span v-for="(label,key) in criteriaLabels" :key="key" :class="{ required: selectedCriteria[key] }">
              {{ label }} <b>{{ selectedCriteria[key] ? '必须' : '不要求' }}</b>
            </span>
            <span class="required">实盘晋级 <b>禁止</b></span>
          </div>
          <details>
            <summary>冻结参数与摘要</summary>
            <pre>{{ JSON.stringify(detail.version.parameters, null, 2) }}</pre>
            <p>内容 {{ detail.version.contentDigest }}</p>
            <p>策略 {{ detail.version.strategyDigest }}</p>
            <p>准入 {{ detail.version.admissionDigest }}</p>
          </details>
        </section>

        <section class="evidence-card">
          <div class="section-head"><h4>正式准入证据</h4><span>机器判定只能来自服务端正式证据 ID，前端不提供通过/失败判定表单</span></div>
          <form class="evidence-bind-grid" @submit.prevent="bindEvidence">
            <label>证据门槛<select v-model="evidenceForm.kind"><option v-for="item in EVIDENCE_KINDS" :key="item.id" :value="item.id">{{ item.label }}</option></select></label>
            <label>正式来源<select v-model="evidenceForm.sourceType"><option v-for="item in EVIDENCE_SOURCES" :key="item.id" :value="item.id">{{ item.label }}</option></select></label>
            <label>来源 ID<input v-model="evidenceForm.sourceId" required maxlength="160" placeholder="研究作业 ID / OOS 任务 ID / 观察 ID" /></label>
            <label>来源版本（可空）<input v-model="evidenceForm.sourceVersion" maxlength="200" placeholder="OOS 填写整数版本号" /></label>
            <label>账户 ID<input v-model="evidenceForm.accountId" required maxlength="128" placeholder="绑定账户 UUID" /></label>
            <label>实例 ID（可空）<input v-model="evidenceForm.sessionId" maxlength="128" placeholder="第 29 项观察实例 ID" /></label>
            <div class="wide form-actions"><button class="primary" :disabled="evidenceBusy">{{ evidenceBusy ? '正在核验证据源…' : '绑定正式证据' }}</button><span>服务端核验来源、版本、账户/实例、数据快照、判定、有效期与摘要。</span></div>
            <p v-if="evidenceError" class="alert wide" role="alert">{{ evidenceError }}</p>
            <p v-if="evidenceNotice" class="success wide" role="status">{{ evidenceNotice }}</p>
          </form>
          <div v-if="detailEvidence.length" class="evidence-list">
            <article v-for="item in detailEvidence" :key="item.evidenceId" :class="['evidence-row', { expired: evidenceExpired(item) }]">
              <button type="button" :aria-pressed="transitionForm.evidenceIds[item.kind] === item.evidenceId"
                      :disabled="item.verdict !== 'PASSED' || evidenceExpired(item)" @click="toggleEvidence(item.kind, item.evidenceId)">
                {{ transitionForm.evidenceIds[item.kind] === item.evidenceId ? '已选择用于本次提交' : '选择用于本次提交' }}
              </button>
              <div><b>{{ EVIDENCE_KIND_LABELS[item.kind] || item.kind }}</b> · {{ EVIDENCE_SOURCE_LABELS[item.sourceType] || item.sourceType }} {{ item.sourceId }}
                <small>版本 {{ item.versionId }} · 账户 {{ item.accountId }} · 实例 {{ item.sessionId || '—' }}</small>
                <small>判定 {{ item.verdict }} · 生效 {{ formatTime(item.issuedAt) }} · 到期 {{ formatTime(item.expiresAt) }} {{ evidenceExpired(item) ? '（已过期）' : '' }}</small>
                <small>快照 {{ shortDigest(item.dataSnapshotDigest) }} · 证据摘要 {{ shortDigest(item.evidenceDigest) }}</small>
              </div>
            </article>
          </div>
          <p v-else class="empty">尚未绑定正式证据。候选、样本外、成本压力和模拟观察门槛都必须先绑定服务端证据 ID。</p>
          <details v-if="detail.manualReviews.length">
            <summary>独立人工审核记录（{{ detail.manualReviews.length }}）</summary>
            <ul><li v-for="review in detail.manualReviews" :key="review.reviewId">{{ review.reviewer }} · {{ review.decision }} · {{ review.reason }} · 确认版本 {{ review.confirmedVersionId }} · {{ shortDigest(review.evidenceBundleDigest) }}</li></ul>
          </details>
        </section>

        <section class="transition-card">
          <div class="section-head"><h4>状态变更</h4><span>先预览，再由同一操作员确认；过期或并发冲突不会重放</span></div>
          <div v-if="targets.length" class="target-list">
            <button v-for="target in targets" :key="target" :aria-pressed="transitionForm.target===target"
                    @click="chooseTarget(target)">{{ transitionLabel(target) }}</button>
          </div>
          <p v-else class="empty">该版本已淘汰，没有后续转换。</p>
          <template v-if="transitionForm.target">
            <div class="transition-inputs">
              <label>理由<textarea v-model="transitionForm.reason" rows="2" maxlength="500" placeholder="说明为何满足或不满足本次转换条件"></textarea></label>
              <label>证据任务号<input v-model="transitionForm.evidenceTaskId" maxlength="120" placeholder="不能只填回测排名" /></label>
            </div>
            <div v-if="evidenceRequired" class="evidence-fields">
              <b>本次所需正式证据</b>
              <span v-for="kind in requiredEvidenceKinds" :key="kind" :class="['evidence-chip',
                { ready: transitionForm.evidenceIds[kind] && detailEvidence.some(item =>
                  item.kind === kind && item.evidenceId === transitionForm.evidenceIds[kind]
                  && item.verdict === 'PASSED' && !evidenceExpired(item)) }]">
                {{ EVIDENCE_KIND_LABELS[kind] || kind }}
                · {{ transitionForm.evidenceIds[kind] ? shortDigest(transitionForm.evidenceIds[kind]) : '未绑定' }}
              </span>
              <small v-if="!evidenceReady" class="negative">缺少、未通过或已过期的正式证据会阻断预览。</small>
            </div>
            <div v-if="manualReviewRequired" class="transition-inputs manual-review">
              <label>审核人（登录主体，只读）<input :value="reviewer" readonly /></label>
              <label>人工审核结论<select v-model="manualForm.decision"><option value="APPROVE">确认通过</option><option value="REJECT">确认淘汰</option></select></label>
              <label>确认版本（只读）<input :value="detail.version.versionId" readonly /></label>
              <label>确认内容摘要（只读）<input :value="detail.version.contentDigest" readonly /></label>
              <label class="wide">人工审核理由<textarea v-model="manualForm.reason" rows="2" maxlength="500" placeholder="人工审核单独保存审核人、理由和确认版本"></textarea></label>
            </div>
            <div class="form-actions">
              <button class="primary" :disabled="previewing || confirming || !evidenceReady || !manualReady" @click="createPreview">
                {{ previewing ? '正在生成预览…' : `预览：${transitionLabel(transitionForm.target)}` }}
              </button>
              <span>预览默认 300 秒内有效，且绑定当前 revision {{ detail.lifecycle.revision }}。</span>
            </div>
            <p v-if="transitionError" class="alert" role="alert">{{ transitionError }}</p>
            <div v-if="preview" class="preview-box">
              <b>待确认：{{ stateLabel(preview.fromState) }} → {{ stateLabel(preview.targetState) }}</b>
              <span>预览 {{ preview.previewId }}</span>
              <span>到期 {{ formatTime(preview.expiresAt) }} · 证据摘要 {{ shortDigest(preview.evidenceDigest) }}</span>
              <span>预览未触发委托、账户改动或实盘权限。</span>
              <button class="danger" :disabled="confirming" @click="confirmTransition">{{ confirming ? '正在提交…' : '确认提交' }}</button>
            </div>
            <p v-if="previewError" class="alert" role="alert">{{ previewError }}</p>
          </template>
        </section>

        <section class="budget-card">
          <div class="section-head"><h4>研究预算续期</h4><span>只延长研究预算，绝不改变状态或 revision，也不是晋级</span></div>
          <div class="budget-grid">
            <label>新的预算到期时间<input v-model="renewalForm.newPeriodEndsAt" type="datetime-local" /></label>
            <label>理由<input v-model="renewalForm.reason" maxlength="500" placeholder="为何继续研究预算" /></label>
            <label>证据任务号<input v-model="renewalForm.evidenceTaskId" maxlength="120" /></label>
            <button :disabled="renewalBusy" @click="renewBudget">{{ renewalBusy ? '正在续期…' : '仅续研究预算' }}</button>
          </div>
          <p v-if="renewalError" class="alert" role="alert">{{ renewalError }}</p>
          <p v-if="renewalResult" class="success" role="status">
            已续期至 {{ formatTime(renewalResult.renewal.newPeriodEndsAt) }}；状态 {{ stateLabel(renewalResult.lifecycleAfter.state) }}，revision {{ renewalResult.lifecycleAfter.revision }}，promotion=false。
          </p>
        </section>

        <section class="audit-card">
          <div class="section-head"><h4>不可变审计链</h4><span>主体、理由、前后状态、时间、任务号、版本与摘要</span></div>
          <div class="scroll">
            <table aria-label="策略生命周期审计记录">
              <thead><tr><th>时间</th><th>动作</th><th>主体与理由</th><th>证据与版本</th><th>revision</th><th>摘要</th></tr></thead>
              <tbody>
                <tr v-for="event in detail.events" :key="event.eventId">
                  <td>{{ formatTime(event.occurredAt) }}</td>
                  <td><b>{{ readableEvent(event) }}</b><small>{{ event.eventType }}</small></td>
                  <td>{{ event.actor }}<small>{{ event.reason }}</small></td>
                  <td>{{ event.evidenceTaskId }}<small>v{{ event.versionNo }} · {{ shortDigest(event.contentDigest) }}</small></td>
                  <td>{{ event.fromRevision }} → {{ event.toRevision }}</td>
                  <td :title="event.admissionDigest">{{ shortDigest(event.admissionDigest) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>
      </article>
      <p v-else class="empty detail-empty">{{ loading ? '正在读取策略生命周期…' : '选择左侧版本查看准入、转换和审计记录。' }}</p>
    </div>
  </section>
</template>

<style scoped>
.lifecycle{display:grid;gap:16px;min-width:0;padding:20px;font-variant-numeric:tabular-nums}
.lifecycle-head{display:flex;justify-content:space-between;gap:18px;align-items:flex-start;flex-wrap:wrap}
.eyebrow{font:600 11px var(--mono);letter-spacing:.08em;color:var(--accent);text-transform:uppercase}
h2,h3,h4,p,dl,dd{margin:0}h2{font-size:21px;margin-top:3px}.lifecycle-head p{max-width:760px;margin-top:7px;color:var(--muted);font-size:12px;line-height:1.7}
.boundary-chips{display:flex;gap:6px;flex-wrap:wrap}.boundary-chips span,.state-pill{font-size:11px;padding:4px 8px;border-radius:999px;background:var(--paper);border:1px solid var(--line)}
.state-strip{display:grid;grid-template-columns:repeat(6,minmax(0,1fr));gap:8px}
.state-strip article{padding:11px 12px;border:1px solid var(--line);border-radius:8px;background:var(--paper);display:grid;gap:2px}
.state-strip small{color:var(--muted);font-size:11px}.state-strip strong{font:600 21px var(--mono)}
.freeze-card,.criteria-view,.evidence-card,.transition-card,.budget-card,.audit-card{border:1px solid var(--line);border-radius:10px;padding:15px;background:var(--paper);min-width:0}
.freeze-card>summary{cursor:pointer;font-weight:600}.freeze-card>summary span{font-weight:400;font-size:11px;color:var(--muted);margin-left:8px}
.freeze-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:11px;margin-top:14px}
label{display:grid;gap:5px;font-size:11px;color:var(--muted)}input,select,textarea{font:inherit;font-size:13px;color:var(--ink);background:var(--surface);border:1px solid var(--line);border-radius:5px;padding:8px;min-width:0}
textarea{resize:vertical;font-family:var(--mono)}input[type=checkbox]{width:auto;padding:0;margin:0;accent-color:var(--accent)}
.wide{grid-column:1/-1}.criteria-fields,.evidence-fields{border:1px solid var(--line);border-radius:7px;display:flex;gap:8px 16px;flex-wrap:wrap;padding:10px 12px;margin:0}
.criteria-fields label,.evidence-fields label{display:flex;align-items:center;gap:6px;color:var(--ink);font-size:12px}
legend{font-size:11px;color:var(--muted);padding:0 5px}legend small{font-size:10px}
.fixed-prohibition{color:var(--red);font-size:11px;margin-left:auto}
.form-actions{display:flex;align-items:center;gap:10px;flex-wrap:wrap}.form-actions span,.section-head span,.risk-boundary span,.preview-box span{font-size:11px;color:var(--muted)}
button{font:inherit;font-size:12px;padding:8px 11px;border-radius:6px;border:1px solid var(--line);background:var(--surface);color:var(--ink);cursor:pointer}
button:hover,button[aria-pressed=true]{border-color:var(--accent);color:var(--accent);background:var(--accent-soft)}button:disabled{opacity:.5;cursor:not-allowed}
button.primary{background:var(--accent);color:#fff;border-color:var(--accent)}button.danger{background:var(--red);color:#fff;border-color:var(--red)}.link{background:none;border:0;color:var(--accent);padding:4px}
.alert,.success{padding:10px 12px;border-radius:7px;font-size:12px;line-height:1.6}.alert{background:#fff1f0;color:#a12622;border:1px solid #f1b5b1}.success{background:#eaf8ef;color:#176a38;border:1px solid #a9dfbc}
.lifecycle-grid{display:grid;grid-template-columns:minmax(250px,.78fr) minmax(0,1.9fr);gap:15px;min-width:0}
.version-list{display:grid;gap:8px;align-content:start;min-width:0}.list-head{display:flex;justify-content:space-between;align-items:center}
.list-head small{color:var(--muted);font-weight:400}.filter{width:100%}
.version-card{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:4px 8px;text-align:left;padding:11px;border-radius:8px}
.version-card>span:first-child{display:grid;gap:2px}.version-card b{font-size:13px}.version-card small{font-size:10px;color:var(--muted);overflow-wrap:anywhere}
.version-card .digest{grid-column:1/-1;font-family:var(--mono)}.state-pill{white-space:nowrap;text-align:center}.state-pill.large{font-size:13px;padding:6px 12px}
.state-pill.positive{color:#176a38;border-color:#a9dfbc;background:#eaf8ef}.state-pill.negative{color:#a12622;border-color:#f1b5b1;background:#fff1f0}.state-pill.warning{color:#855300;border-color:#e9cb82;background:#fff8e5}
.detail-card{display:grid;gap:14px;min-width:0}.detail-head{display:flex;justify-content:space-between;gap:12px;align-items:flex-start}.detail-head h3{font-size:19px;margin-top:2px}.detail-head p{margin-top:4px;color:var(--muted);font-size:11px}
.state-block{display:grid;gap:4px;justify-items:end}.state-block small{color:var(--muted);font-size:10px}
.risk-boundary{display:flex;gap:7px;align-items:center;flex-wrap:wrap;border:1px solid #a9dfbc;background:#eaf8ef;border-radius:8px;padding:10px 12px;font-size:12px}.risk-boundary.blocked{border-color:#f1b5b1;background:#fff7f6}.risk-boundary small{margin-left:auto;font-size:10px;color:var(--muted)}
.meta-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:9px}.meta-grid div{background:var(--surface);border:1px solid var(--line);border-radius:7px;padding:9px;min-width:0}
dt{font-size:10px;color:var(--muted)}dd{font:11px var(--mono);margin-top:4px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
h4{font-size:13px}.criteria-view{display:grid;gap:10px}.gate-grid{display:flex;gap:6px;flex-wrap:wrap}.gate-grid span{font-size:11px;border:1px solid var(--line);border-radius:5px;padding:5px 7px;background:var(--surface);color:var(--muted)}.gate-grid span.required{border-color:#a9dfbc;color:#176a38}.gate-grid b{font-weight:600}
details summary{cursor:pointer;font-size:11px;color:var(--accent)}pre{font:11px/1.6 var(--mono);background:var(--surface);padding:10px;border-radius:6px;overflow:auto;margin:8px 0}.criteria-view p{font:10px var(--mono);color:var(--muted);overflow-wrap:anywhere;margin-top:4px}
.transition-card,.budget-card,.audit-card{display:grid;gap:10px}.section-head{display:flex;align-items:baseline;gap:10px;flex-wrap:wrap}.section-head span{margin-left:auto}
.evidence-card{display:grid;gap:10px}.evidence-bind-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:9px;align-items:end}.evidence-list{display:grid;gap:7px}.evidence-row{display:flex;gap:9px;align-items:flex-start;border:1px solid var(--line);border-radius:7px;padding:9px;background:var(--surface)}.evidence-row>div{display:grid;gap:2px;min-width:0}.evidence-row small{color:var(--muted);font-size:10px;overflow-wrap:anywhere}.evidence-row.expired{border-color:#f1b5b1;background:#fff7f6}.evidence-row button{white-space:nowrap}.evidence-fields{display:flex!important;align-items:center;gap:7px;flex-wrap:wrap;border:1px solid var(--line);border-radius:7px;padding:9px 11px}.evidence-chip{font-size:11px;border:1px solid var(--line);border-radius:5px;padding:4px 6px;color:var(--muted)}.evidence-chip.ready{border-color:#a9dfbc;color:#176a38;background:#eaf8ef}.manual-review{border-top:1px dashed var(--line);padding-top:10px}.manual-review .wide{grid-column:1/-1}.negative{color:#a12622}
.target-list{display:flex;gap:7px;flex-wrap:wrap}.transition-inputs{display:grid;grid-template-columns:minmax(0,1.5fr) minmax(0,1fr);gap:10px}
.preview-box{display:flex;gap:7px;align-items:center;flex-wrap:wrap;border:1px dashed var(--accent);border-radius:8px;padding:11px;background:var(--accent-soft)}.preview-box span{font-family:var(--mono)}.preview-box button{margin-left:auto}
.budget-grid{display:grid;grid-template-columns:minmax(170px,.8fr) minmax(0,1.3fr) minmax(130px,.8fr) auto;gap:9px;align-items:end}
.scroll{overflow:auto;border:1px solid var(--line);border-radius:7px}table{width:100%;border-collapse:collapse;text-align:left;font-size:11px}th,td{padding:9px;border-bottom:1px solid var(--line);vertical-align:top}th{white-space:nowrap;color:var(--muted);background:var(--surface)}td{overflow-wrap:anywhere}td small{display:block;color:var(--muted);font-size:10px;margin-top:2px}
.empty{padding:20px;color:var(--muted);font-size:12px;text-align:center}.detail-empty{border:1px dashed var(--line);border-radius:10px}
@media(max-width:1100px){.freeze-grid,.evidence-bind-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.meta-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.budget-grid{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media(max-width:900px){.lifecycle-grid{grid-template-columns:minmax(0,1fr)}.state-strip{grid-template-columns:repeat(3,minmax(0,1fr))}.version-list{max-height:none}}
@media(max-width:600px){.lifecycle{padding:12px}.freeze-grid,.meta-grid,.transition-inputs,.budget-grid,.evidence-bind-grid{grid-template-columns:minmax(0,1fr)}.state-strip{grid-template-columns:repeat(2,minmax(0,1fr))}.detail-head{align-items:flex-start}.state-block{justify-items:start}.risk-boundary small{margin-left:0}.preview-box button{margin-left:0}}
</style>
