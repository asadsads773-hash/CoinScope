<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import AppIcon from './AppIcon.vue'
import api from '../utils/api'
import { OUT_OF_SAMPLE_DATASET, canRevealOutOfSample, canRunOutOfSample, digestShort, holdoutDisposition, newIdempotencyKey, observationTypeLabel, outOfSampleCreatePayload, outOfSampleEventLabels, outOfSampleHoldoutLabels, outOfSampleObservationLabels, outOfSampleStatusLabels, outOfSampleValidation, parseCandidates, percent, timestamp, validOutOfSampleList, validOutOfSampleSnapshot } from '../utils/outOfSample.js'

const loading = ref(false)
const action = ref('')
const error = ref('')
const notice = ref('')
const featureEnabled = ref(true)
const tasks = ref([])
const selected = ref(null)
const templates = ref([])
const confirmingHoldout = ref(false)
let disposed = false

const form = reactive({
  idempotencyKey: newIdempotencyKey(),
  dataset: OUT_OF_SAMPLE_DATASET,
  observationType: 'HISTORICAL_BLIND',
  anchorEndMs: '',
  templateId: 'double-ma',
  instId: 'BTC-USDT-SWAP',
  bar: '15m',
  warmupBars: 100,
  initialTrainBars: 602,
  validationBars: 302,
  validationFolds: 2,
  embargoBars: 8,
  labelHorizonBars: 1,
  holdoutBars: 302,
  capital: 200,
  ratePercent: 0.05,
  slippageBps: 2,
  unitVolume: 1,
})
const candidateText = ref(JSON.stringify([
  { parameters: { fast_window: 5, slow_window: 20 } },
  { parameters: { fast_window: 10, slow_window: 30 } },
], null, 2))

const validation = computed(() => outOfSampleValidation(form, candidateText.value))
const activeTemplate = computed(() => templates.value.find(item => item.id === form.templateId))
const allowedBars = computed(() => activeTemplate.value?.allowedBars || ['15m', '1H', '4H'])
const candidates = computed(() => parseCandidates(candidateText.value))
const busy = computed(() => Boolean(action.value))
const latestVersion = computed(() => selected.value?.versions?.at(-1) || null)
const latestResult = computed(() => latestVersion.value?.result || null)
const canRun = computed(() => canRunOutOfSample(selected.value, !candidates.value.error) && !busy.value)
const canReveal = computed(() => canRevealOutOfSample(selected.value) && !busy.value)
const retryingHoldout = computed(() => selected.value?.holdout?.status === 'WAITING_FOR_DATA')

function message(cause, fallback) {
  const detail = cause?.response?.data?.detail || cause?.response?.data?.message || cause?.message || ''
  return /[\u4e00-\u9fff]/.test(detail) ? detail : fallback
}

function upsert(snapshot) {
  const index = tasks.value.findIndex(item => item.taskId === snapshot.taskId)
  if (index >= 0) tasks.value.splice(index, 1, snapshot)
  else tasks.value.unshift(snapshot)
  selected.value = snapshot
}

async function loadTasks() {
  loading.value = true
  try {
    const { data } = await api.get('/quant/out-of-sample/tasks', { timeout: 15000 })
    if (disposed) return
    if (!validOutOfSampleList(data)) throw new Error('任务列表结构无效。')
    featureEnabled.value = data.enabled
    tasks.value = data.tasks
    if (selected.value && data.tasks.some(item => item.taskId === selected.value.taskId)) {
      selected.value = data.tasks.find(item => item.taskId === selected.value.taskId)
    }
  } catch (cause) {
    if (!disposed) error.value = message(cause, '样本外任务列表暂不可用。')
  } finally {
    if (!disposed) loading.value = false
  }
}

async function loadCatalog() {
  try {
    const { data } = await api.get('/quant/templates', { timeout: 15000 })
    if (disposed || !Array.isArray(data?.templates)) return
    templates.value = data.templates.filter(item => item?.id && item.id !== 'test-strategy'
      && Array.isArray(item.allowedBars) && item.allowedBars.length)
    const template = templates.value.find(item => item.id === form.templateId)
    if (template) syncTemplate(template, false)
  } catch {
    // The fixed double-ma defaults remain usable if the catalog is temporarily unavailable.
  }
}

function defaultParameters(template) {
  return Object.fromEntries((template?.parameters || []).map(field => [field.key, field.default]))
}

function candidateFixture(template) {
  const first = defaultParameters(template)
  if (template?.id === 'double-ma') {
    const fast = Number(first.fast_window || 10)
    const slow = Number(first.slow_window || 20)
    const candidate = { ...first }
    candidate.fast_window = Math.min(98, fast + 5)
    candidate.slow_window = Math.min(99, Math.max(slow + 10, candidate.fast_window + 1))
    return [{ parameters: first }, { parameters: candidate }]
  }
  return [{ parameters: first }]
}

function syncTemplate(template, resetCandidates = true) {
  if (!template) return
  form.templateId = template.id
  if (!template.allowedBars.includes(form.bar)) form.bar = template.allowedBars[0]
  form.warmupBars = Number(template.warmupBars?.[form.bar] ?? 100)
  if (resetCandidates) candidateText.value = JSON.stringify(candidateFixture(template), null, 2)
}

function syncBar() {
  const template = activeTemplate.value
  if (template && !template.allowedBars.includes(form.bar)) form.bar = template.allowedBars[0]
  form.warmupBars = Number(template?.warmupBars?.[form.bar] ?? form.warmupBars ?? 100)
}

async function createTask() {
  if (validation.value || busy.value) return false
  action.value = 'create'
  error.value = ''
  notice.value = ''
  try {
    const { data } = await api.post('/quant/out-of-sample/tasks', outOfSampleCreatePayload(form),
      { timeout: 60000 })
    if (disposed) return false
    if (!validOutOfSampleSnapshot(data)) throw new Error('任务响应结构无效，未显示任何结果。')
    upsert(data)
    form.idempotencyKey = newIdempotencyKey()
    notice.value = '计划已在调参前锁定；尚未读取开发数据或最终保留期。'
    return true
  } catch (cause) {
    if (!disposed) error.value = message(cause, '锁定样本外计划失败。')
    return false
  } finally {
    if (!disposed) action.value = ''
  }
}

async function runTask() {
  if (!selected.value || !canRun.value || candidates.value.error) return false
  action.value = 'run'
  error.value = ''
  notice.value = ''
  confirmingHoldout.value = false
  try {
    const { data } = await api.post('/quant/out-of-sample/tasks/'
      + encodeURIComponent(selected.value.taskId) + '/runs',
    { candidates: candidates.value.candidates }, { timeout: 300000 })
    if (disposed) return false
    if (!validOutOfSampleSnapshot(data)) throw new Error('滚动验证响应结构无效，未显示任何结果。')
    upsert(data)
    notice.value = data.status === 'WAITING_FOR_NEW_SAMPLE'
      ? '合格数据不足，任务已标记待取得新样本；标准没有缩短。'
      : '训练、冻结标准化与滚动验证已完成；最终保留期仍保持封存。'
    return true
  } catch (cause) {
    if (!disposed) error.value = message(cause, '滚动验证暂未完成，任务状态已保留。')
    const failureMessage = error.value
    action.value = ''
    await reopenSelected(true)
    error.value = failureMessage
    return false
  } finally {
    if (!disposed) action.value = ''
  }
}

async function reopen(taskId, preserveError = false) {
  if (busy.value) return false
  action.value = 'reopen'
  if (!preserveError) error.value = ''
  notice.value = ''
  confirmingHoldout.value = false
  try {
    const { data } = await api.get('/quant/out-of-sample/tasks/' + encodeURIComponent(taskId),
      { timeout: 15000 })
    if (disposed) return false
    if (!validOutOfSampleSnapshot(data)) throw new Error('任务详情结构无效，未显示任何结果。')
    selected.value = data
    notice.value = '已按任务编号恢复持久化版本、结果和查看日志。'
    return true
  } catch (cause) {
    if (!disposed && !preserveError) error.value = message(cause, '按任务编号重开失败。')
    return false
  } finally {
    if (!disposed) action.value = ''
  }
}

async function reopenSelected(preserveError = false) {
  return selected.value ? reopen(selected.value.taskId, preserveError) : false
}

function askHoldout() {
  if (!canReveal.value) return
  error.value = ''
  confirmingHoldout.value = true
}

async function revealHoldout() {
  if (!selected.value || !canReveal.value || !confirmingHoldout.value) return false
  action.value = 'holdout'
  error.value = ''
  notice.value = ''
  confirmingHoldout.value = false
  try {
    const { data } = await api.post('/quant/out-of-sample/tasks/'
      + encodeURIComponent(selected.value.taskId) + '/holdout', {}, { timeout: 300000 })
    if (disposed) return false
    if (!validOutOfSampleSnapshot(data)) throw new Error('保留期响应结构无效，未显示任何结果。')
    upsert(data)
    notice.value = holdoutDisposition(data)
    return true
  } catch (cause) {
    if (!disposed) error.value = message(cause,
      '最终保留期查看未完成；请以持久化状态为准，已打开或中断的窗口不会因重试被当作新样本。')
    const failureMessage = error.value
    action.value = ''
    await reopenSelected(true)
    error.value = failureMessage
    return false
  } finally {
    if (!disposed) action.value = ''
  }
}

async function disableTask() {
  if (!selected.value || !selected.value.taskEnabled || busy.value) return false
  action.value = 'disable'
  error.value = ''
  notice.value = ''
  try {
    const { data } = await api.post('/quant/out-of-sample/tasks/'
      + encodeURIComponent(selected.value.taskId) + '/disable', {}, { timeout: 15000 })
    if (disposed) return false
    if (!validOutOfSampleSnapshot(data)) throw new Error('停用响应结构无效。')
    upsert(data)
    notice.value = '仅停用本项任务；历史版本、查看日志和已消耗的保留期均保留。'
    return true
  } catch (cause) {
    if (!disposed) error.value = message(cause, '停用样本外任务失败。')
    return false
  } finally {
    if (!disposed) action.value = ''
  }
}

function foldRows(version) {
  return (version?.result?.folds || []).map(fold => ({
    number: fold.number,
    training: fold.training,
    validation: fold.validation,
    selectedParameters: fold.selectedParameters,
    parameterDigest: fold.parameterDigest,
  }))
}

function eventDetail(event) {
  if (!event?.detail) return ''
  return JSON.stringify(event.detail)
}

onMounted(() => {
  featureEnabled.value = true
  loadCatalog()
  loadTasks()
})
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <section class="panel oos-panel" aria-label="样本外验证任务" :aria-busy="loading || busy">
    <header class="oos-header">
      <div><h2>样本外验证</h2><p>调参前锁定训练、滚动验证、间隔和最终保留期。最终保留期默认封存；数据未备齐时不打开样本，样本一旦打开或进程中断，窗口不得重新独立使用。</p></div>
      <button class="outline-action" type="button" :disabled="busy || loading" @click="loadTasks">
        <AppIcon name="clock" />{{ loading ? '读取中…' : '刷新任务' }}
      </button>
    </header>
    <p v-if="error" class="oos-alert error" role="alert">{{ error }}</p>
    <p v-if="notice" class="oos-alert success" role="status">{{ notice }}</p>
    <p v-if="featureEnabled === false" class="oos-alert waiting" role="status">样本外验证功能当前关闭；原稳健性测试、策略页和 `/live/*` 不受影响。</p>

    <div v-if="featureEnabled" class="oos-layout">
      <div class="oos-column">
        <section class="oos-card">
          <h3>锁定新计划</h3>
          <p class="oos-note">锁定后区间、间隔和成本不可修改。每次运行只读取到滚动验证末，不会读取最终保留期。</p>
          <div class="oos-grid">
            <label><span>研究数据集</span><input :value="form.dataset" readonly aria-label="研究数据集" /></label>
            <label><span>观察类型</span><select v-model="form.observationType" aria-label="观察类型">
              <option v-for="(label, key) in outOfSampleObservationLabels" :key="key" :value="key">{{ label }}</option>
            </select></label>
            <label><span>策略模板</span><select v-model="form.templateId" @change="syncTemplate(activeTemplate)">
              <option v-for="item in templates" :key="item.id" :value="item.id">{{ item.name }}</option>
              <option v-if="!templates.length" value="double-ma">双均线策略</option>
            </select></label>
            <label><span>永续合约</span><input v-model.trim="form.instId" aria-label="永续合约" placeholder="BTC-USDT-SWAP" /></label>
            <label><span>周期</span><select v-model="form.bar" @change="syncBar">
              <option v-for="bar in allowedBars" :key="bar" :value="bar">{{ bar }}</option>
            </select></label>
            <label><span>预热根数</span><input v-model="form.warmupBars" type="number" min="0" max="2000" step="1" /></label>
            <label><span>初始训练根数</span><input v-model="form.initialTrainBars" type="number" min="301" max="3000" step="1" /></label>
            <label><span>每折验证根数</span><input v-model="form.validationBars" type="number" min="301" max="3000" step="1" /></label>
            <label><span>滚动验证折数</span><input v-model="form.validationFolds" type="number" min="2" max="12" step="1" /></label>
            <label><span>间隔根数</span><input v-model="form.embargoBars" type="number" min="1" max="1000" step="1" /></label>
            <label><span>标签跨度</span><input v-model="form.labelHorizonBars" type="number" min="1" max="20" step="1" /></label>
            <label><span>最终保留根数</span><input v-model="form.holdoutBars" type="number" min="301" max="3000" step="1" /></label>
            <label><span>保留期截止 · 毫秒（可选）</span><input v-model="form.anchorEndMs" type="number" min="1" step="1" placeholder="默认最近已收盘边界" /></label>
            <label><span>验证资金 · USDT</span><input v-model="form.capital" type="number" min="200" max="100000000" step="any" /></label>
            <label><span>每单位张数</span><input v-model="form.unitVolume" type="number" min="0.00000001" max="100" step="any" /></label>
            <label><span>单边手续费 · %</span><input v-model="form.ratePercent" type="number" min="0.0001" max="1" step="0.0001" /></label>
            <label><span>单边滑点 · bps</span><input v-model="form.slippageBps" type="number" min="0.01" max="100" step="0.01" /></label>
          </div>
          <label class="oos-candidates"><span>参数候选池 · 1–12 个固定参数版本</span>
            <textarea v-model="candidateText" rows="7" spellcheck="false" aria-label="参数候选 JSON"></textarea>
          </label>
          <p class="oos-note">历史盲测使用已经结束的窗口；预注册前向观察必须在结果窗口结束前锁定，并填写未来且与周期对齐的截止时间。两者都会绑定数据集、合约、周期与精确区间。</p>
          <p v-if="validation" class="oos-validation" role="status">{{ validation }}</p>
          <div class="oos-actions">
            <span>幂等键 {{ digestShort(form.idempotencyKey) }}</span>
            <button class="outline-action" type="button" :disabled="!form.idempotencyKey || busy || Boolean(validation)" @click="createTask">
              <AppIcon :name="action === 'create' ? 'clock' : 'chart'" />{{ action === 'create' ? '正在锁定…' : '锁定计划' }}
            </button>
          </div>
        </section>

        <section class="oos-card">
          <h3>任务登记</h3>
          <p v-if="!tasks.length && !loading" class="oos-empty">尚无任务。先锁定计划，再运行滚动验证。</p>
          <div class="oos-task-list">
            <button v-for="task in tasks" :key="task.taskId" type="button"
                    :aria-pressed="selected?.taskId === task.taskId" @click="reopen(task.taskId)">
              <span><strong>{{ task.taskId }}</strong><small>{{ task.plan.templateId }} · {{ task.plan.instId }} · {{ task.plan.bar }}</small></span>
              <span><b>{{ outOfSampleStatusLabels[task.status] || task.status }}</b><small>{{ timestamp(task.createdAtMs) }}</small></span>
            </button>
          </div>
        </section>
      </div>

      <div class="oos-column">
        <section v-if="!selected" class="oos-card oos-empty">
          <h3>按任务编号重开</h3>
          <p>选择左侧任务后，可查看冻结计划、输入摘要、参数版本、失败原因、查看日志及保留期状态。</p>
        </section>
        <template v-else>
          <section class="oos-card">
            <div class="oos-detail-head">
              <div><h3>任务 {{ selected.taskId }}</h3><p>{{ outOfSampleStatusLabels[selected.status] || selected.status }} · 任务{{ selected.taskEnabled ? '启用' : '已停用' }}</p></div>
              <button class="outline-action danger" type="button" :disabled="!selected.taskEnabled || busy" @click="disableTask">
                {{ selected.taskEnabled ? '停用本项' : '已停用' }}
              </button>
            </div>
            <dl class="oos-meta">
              <dt>计划摘要</dt><dd>{{ digestShort(selected.planDigest) }}</dd>
              <dt>保留期键</dt><dd>{{ digestShort(selected.holdoutKey) }}</dd>
              <dt>数据集 / 观察类型</dt><dd>{{ selected.plan.dataset }} · {{ observationTypeLabel(selected.plan.observationType) }}</dd>
              <dt>执行锁摘要</dt><dd>{{ digestShort(selected.plan.executionLockDigest) }}</dd>
              <dt>策略版本 / 代码</dt><dd>{{ selected.plan.executionLock.strategyVersion }} · {{ digestShort(selected.plan.executionLock.strategyCodeDigest) }}</dd>
              <dt>合约规格</dt><dd>ctVal {{ selected.plan.executionLock.contract.ctVal }} · tickSz {{ selected.plan.executionLock.contract.tickSz }} · lotSz {{ selected.plan.executionLock.contract.lotSz }} · 撮合 {{ selected.plan.executionLock.matchingRule }}</dd>
              <dt>训练起点</dt><dd>{{ timestamp(selected.plan.trainStartMs) }}</dd>
              <dt>滚动验证终点</dt><dd>{{ timestamp(selected.plan.developmentEndMs) }}</dd>
              <dt>间隔</dt><dd>{{ selected.plan.embargoBars }} 根（标签跨度 {{ selected.plan.labelHorizonBars }} 根）</dd>
              <dt>最终保留期</dt><dd>{{ timestamp(selected.plan.holdoutStartMs) }} 至 {{ timestamp(selected.plan.holdoutEndMs) }} · {{ selected.plan.holdoutBars }} 根</dd>
              <dt>成本假设</dt><dd>资金 {{ selected.plan.costs.capital }} · 手续费 {{ selected.plan.costs.rate }} · 滑点 {{ selected.plan.costs.slippageBps }} bps</dd>
            </dl>
            <p v-if="selected.failureReason" class="oos-alert waiting" role="status">{{ selected.failureReason }}</p>
            <div class="oos-actions">
              <span>{{ selected.versions.length ? '再次运行将冻结新参数版本' : '候选参数只在训练窗内选择' }}</span>
              <button class="outline-action" type="button" :disabled="!canRun" @click="runTask">
                <AppIcon :name="action === 'run' ? 'clock' : 'chart'" />{{ action === 'run' ? '正在滚动验证…' : selected.versions.length ? '重新调参并运行新版本' : '运行训练与滚动验证' }}
              </button>
            </div>
          </section>

          <section class="oos-card">
            <h3>冻结版本</h3>
            <p v-if="!selected.versions.length" class="oos-empty">尚未运行；计划已经锁定，但没有任何训练或保留期结果。</p>
            <article v-for="version in selected.versions" :key="version.number" class="oos-version">
              <div class="oos-version-head">
                <div><strong>版本 {{ version.number }} · {{ version.version || '尚未冻结' }}</strong><small>{{ version.status }}</small></div>
                <span>{{ version.failureReason || '' }}</span>
              </div>
              <dl class="oos-meta compact">
                <dt>输入摘要</dt><dd>{{ digestShort(version.inputDigest) }}</dd>
                <dt>参数摘要</dt><dd>{{ digestShort(version.parameterDigest) }}</dd>
                <dt>候选摘要</dt><dd>{{ digestShort(version.candidateDigest) }}</dd>
                <dt>结果摘要</dt><dd>{{ digestShort(version.resultDigest) }}</dd>
                <dt v-if="version.result">执行锁摘要</dt><dd v-if="version.result">{{ digestShort(version.result.executionLockDigest) }}</dd>
              </dl>
              <template v-if="version.result">
                <div class="oos-table-wrap"><table>
                  <caption>滚动验证各折训练与验证表现</caption>
                  <thead><tr><th>折</th><th>训练净收益</th><th>验证净收益</th><th>验证双倍成本</th><th>验证平仓数</th><th>冻结参数摘要</th></tr></thead>
                  <tbody><tr v-for="fold in foldRows(version)" :key="fold.number">
                    <th>{{ fold.number }}</th>
                    <td>{{ percent(fold.training?.netReturnPercent) }}</td>
                    <td>{{ percent(fold.validation?.netReturnPercent) }}</td>
                    <td>{{ percent(fold.validation?.stressReturnPercent) }}</td>
                    <td>{{ fold.validation?.closedTradeCount ?? '—' }}</td>
                    <td>{{ digestShort(fold.parameterDigest) }}</td>
                  </tr></tbody>
                </table></div>
                <dl class="oos-meta compact">
                  <dt>选定参数</dt><dd>{{ JSON.stringify(version.result.selectedParameters) }}</dd>
                  <dt>标准化证据</dt><dd>训练日收益均值 {{ version.result.standardization.meanDailyReturn }} · 尺度 {{ version.result.standardization.scaleDailyReturn }} · {{ version.result.standardization.sampleCount }} 样本</dd>
                  <dt>标准化截止</dt><dd>{{ timestamp(version.result.standardization.maxObservedAt) }} · {{ digestShort(version.result.standardization.fitDigest) }}</dd>
                  <dt>标签边界</dt><dd v-for="fold in version.result.folds" :key="'b' + fold.number">第 {{ fold.number }} 折：{{ fold.training.labelBoundary.labelEndAt }} / {{ fold.validation.labelBoundary.labelEndAt }}</dd>
                </dl>
              </template>
            </article>
          </section>

          <section class="oos-card">
            <h3>最终保留期 · {{ outOfSampleHoldoutLabels[selected.holdout.status] }}</h3>
            <p :class="['oos-holdout-state', selected.holdout.status.toLowerCase()]">{{ holdoutDisposition(selected) }}</p>
            <div v-if="canReveal" class="oos-confirm">
              <button v-if="!confirmingHoldout" class="outline-action danger" type="button" :disabled="busy" @click="askHoldout">
                <AppIcon name="chart" />{{ retryingHoldout ? '数据备齐后重试原版本' : '显式查看最终保留期' }}
              </button>
              <template v-else>
                <p role="alert">{{ retryingHoldout
                  ? '确认后先仅查询覆盖元数据，不读取 K 线；只有完整备齐才原子预占并打开样本，打开后仍不可重标为独立新样本。'
                  : '确认后将原子预占并读取该窗口，永久记入查看日志；同窗口之后不能重标为独立新样本。' }}</p>
                <button class="outline-action danger" type="button" :disabled="busy" @click="revealHoldout">
                  {{ action === 'holdout' ? '正在检查、打开并计算证据…'
                    : retryingHoldout ? '我已了解，重试原版本' : '我已了解，首次查看' }}
                </button>
                <button class="outline-action" type="button" :disabled="busy" @click="confirmingHoldout = false">取消</button>
              </template>
            </div>
            <p v-else-if="selected.holdout.status === 'UNSEEN' && selected.taskEnabled" class="oos-note">
              需先完成滚动验证，或该视图当前只读；普通三段测试不能替代这里。
            </p>
            <template v-if="selected.holdout.status === 'WAITING_FOR_DATA' && selected.taskEnabled">
              <p class="oos-note">尚未读取任何留出 K 线；该窗口未消耗，取得完整数据后可继续用同一版本重试。</p>
            </template>
            <p v-else-if="selected.status === 'NEEDS_PLAN_REBUILD'" class="oos-alert error" role="alert">
              规格、算法或策略代码版本已变化；必须新建计划并重新冻结版本，不能更新本次摘要继续。
            </p>
            <template v-if="selected.holdout.status === 'COMPLETED' && selected.holdout.result">
              <p v-if="selected.viewDisposition === 'REPEATED_CACHED_VIEW'" class="oos-alert waiting" role="status">本次只返回首次查看的持久化缓存，不再产生新的独立证据。</p>
              <dl class="oos-meta compact">
                <dt>观察类型 / 证据</dt><dd>{{ observationTypeLabel(selected.plan.observationType) }} · {{ selected.holdout.result.evidenceVersion || '—' }}</dd>
                <dt>保留期净收益</dt><dd>{{ percent(selected.holdout.result.holdout.netReturnPercent) }}</dd>
                <dt>双倍成本收益</dt><dd>{{ percent(selected.holdout.result.holdout.stressReturnPercent) }}</dd>
                <dt>最大回撤</dt><dd>{{ percent(selected.holdout.result.holdout.maxDrawdownPercent) }}</dd>
                <dt>成交 / 完整平仓</dt><dd>{{ selected.holdout.result.holdout.fillCount }} / {{ selected.holdout.result.holdout.closedTradeCount }}</dd>
                <dt>冻结标准化应用</dt><dd>{{ selected.holdout.result.holdout.standardizationApplied?.zScore ?? '不可计算' }} · {{ digestShort(selected.holdout.result.holdout.standardizationApplied?.frozenFitDigest) }}</dd>
                <dt>输入 / 结果摘要</dt><dd>{{ digestShort(selected.holdout.inputDigest) }} / {{ digestShort(selected.holdout.resultDigest) }}</dd>
                <dt>执行锁摘要</dt><dd>{{ digestShort(selected.holdout.result.executionLockDigest) }}</dd>
              </dl>
            </template>
            <p v-if="selected.holdout.failureReason" class="oos-alert error" role="alert">{{ selected.holdout.failureReason }}</p>
          </section>

          <section class="oos-card">
            <h3>查看日志</h3>
            <ol class="oos-log">
              <li v-for="event in selected.viewLog" :key="event.id">
                <span>{{ timestamp(event.occurredAtMs) }}</span>
                <strong>{{ outOfSampleEventLabels[event.eventType] || event.eventType }}</strong>
                <small>{{ event.actor }}{{ event.version ? ' · 版本 ' + event.version : '' }} · {{ eventDetail(event) }}</small>
              </li>
            </ol>
          </section>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped src="./QuantOutOfSamplePanel.css"></style>
