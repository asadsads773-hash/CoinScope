<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import api from '../utils/api'
import { authSession } from '../utils/authSession.js'
import {
  PRICE_BEHAVIOR_TASK_TYPE,
  createPendingSubmission,
  directionLabel,
  inputWindowOf,
  isTerminalTaskStatus,
  newIdempotencyKey,
  outcomeLabel,
  parsePendingSubmission,
  parseObservation,
  parseObservationList,
  parseStatus,
  parseSummary,
  parseTask,
  parseTaskList,
  pendingSubmissionStorageKey,
  percent,
  priceBehaviorRequestSignature,
  taskStatusLabel,
  timeText,
} from '../utils/priceBehavior.js'

const status = ref(null)
const statusError = ref('')
const summary = ref(null)
const summaryError = ref('')
const summaryLoading = ref(false)
const observations = ref([])
const observationTotal = ref(0)
const observationError = ref('')
const observationLoading = ref(false)
const selected = ref(null)
const detailError = ref('')
const detailLoading = ref(false)
const tasks = ref([])
const taskError = ref('')
const taskLoading = ref(false)
const taskDetail = ref(null)
const taskMessage = ref('')
const submitting = ref(false)
const toggling = ref(false)
const pendingSubmission = ref(null)
const pendingMessage = ref('')
const pendingBusy = ref(false)
const filters = reactive({ instId: '', direction: '', outcome: '' })
const form = reactive({ instIds: [], from: '', to: '', horizonBars: 6 })
const operator = computed(() => authSession.value.user?.canTrade === true && !authSession.value.user?.readOnly)
const canRun = computed(() => status.value?.readEnabled === true && status.value?.runEnabled === true
  && status.value?.typeEnabled !== false && operator.value && !pendingBusy.value)

let activeSummary
let activeObservations
let activeDetail
let activeTasks
let activeTaskDetail
let pollTimer
let pollingBusy = false
const refreshedTerminalTasks = new Set()

function abort(controller) {
  controller?.abort()
}

async function loadStatus() {
  statusError.value = ''
  try {
    const { data } = await api.get('/quant/research/price-behavior/status')
    const parsed = parseStatus(data)
    if (!parsed) throw new Error()
    status.value = parsed
    form.horizonBars = parsed.forwardBars
    if (form.instIds.length === 0) form.instIds = [...parsed.instruments]
  } catch {
    statusError.value = '暂时无法读取价格行为研究配置。'
  }
}

async function loadSummary() {
  abort(activeSummary)
  const controller = new AbortController()
  activeSummary = controller
  summaryLoading.value = true
  summaryError.value = ''
  try {
    const { data } = await api.get('/quant/research/price-behavior/summary', {
      signal: controller.signal, params: { horizonBars: status.value?.forwardBars ?? 6 },
    })
    if (controller.signal.aborted) return
    const parsed = parseSummary(data)
    if (!parsed) throw new Error()
    summary.value = parsed
  } catch {
    if (!controller.signal.aborted) summaryError.value = '暂时无法读取价格行为汇总。'
  } finally {
    if (!controller.signal.aborted) summaryLoading.value = false
  }
}

async function loadObservations() {
  abort(activeObservations)
  const controller = new AbortController()
  activeObservations = controller
  observationLoading.value = true
  observationError.value = ''
  try {
    const { data } = await api.get('/quant/research/price-behavior/observations', {
      signal: controller.signal,
      params: {
        horizonBars: status.value?.forwardBars ?? 6,
        instId: filters.instId || undefined,
        direction: filters.direction || undefined,
        outcome: filters.outcome || undefined,
        limit: 50,
      },
    })
    if (controller.signal.aborted) return
    const parsed = parseObservationList(data)
    if (!parsed) throw new Error()
    observations.value = parsed.items
    observationTotal.value = parsed.total
  } catch {
    if (!controller.signal.aborted) observationError.value = '暂时无法读取观察记录。'
  } finally {
    if (!controller.signal.aborted) observationLoading.value = false
  }
}

async function openDirection(instId, direction) {
  filters.instId = instId
  filters.direction = direction
  filters.outcome = ''
  selected.value = null
  await loadObservations()
}

async function openObservation(id) {
  abort(activeDetail)
  const controller = new AbortController()
  activeDetail = controller
  detailLoading.value = true
  detailError.value = ''
  try {
    const { data } = await api.get(`/quant/research/price-behavior/observations/${encodeURIComponent(id)}`,
      { signal: controller.signal })
    if (controller.signal.aborted) return
    const parsed = parseObservation(data)
    if (!parsed) throw new Error()
    selected.value = parsed
  } catch {
    if (!controller.signal.aborted) detailError.value = '暂时无法读取该观察记录。'
  } finally {
    if (!controller.signal.aborted) detailLoading.value = false
  }
}

async function loadTasks({ idempotencyKey = '', silent = false } = {}) {
  abort(activeTasks)
  const controller = new AbortController()
  activeTasks = controller
  if (!silent) {
    taskLoading.value = true
    taskError.value = ''
  }
  try {
    const { data } = await api.get('/quant/research/price-behavior/tasks', {
      signal: controller.signal,
      params: { limit: 30, idempotencyKey: idempotencyKey || undefined },
    })
    if (controller.signal.aborted) return null
    const parsed = parseTaskList(data)
    if (!parsed) throw new Error()
    if (!idempotencyKey) tasks.value = parsed
    return parsed
  } catch {
    if (!controller.signal.aborted && !silent) taskError.value = '暂时无法读取研究任务。'
    return null
  } finally {
    if (!controller.signal.aborted && !silent) taskLoading.value = false
  }
}

async function fetchTask(taskId, { silent = false } = {}) {
  abort(activeTaskDetail)
  const controller = new AbortController()
  activeTaskDetail = controller
  if (!silent) taskMessage.value = ''
  try {
    const { data } = await api.get(`/quant/research/price-behavior/tasks/${encodeURIComponent(taskId)}`,
      { signal: controller.signal })
    if (controller.signal.aborted) return null
    const parsed = parseTask(data)
    if (!parsed) throw new Error()
    taskDetail.value = parsed
    return parsed
  } catch {
    if (!controller.signal.aborted && !silent) taskMessage.value = '无法重开该任务。'
    return null
  }
}

async function reopenTask(taskId) {
  return fetchTask(taskId)
}

function requestBody() {
  const body = {
    instIds: [...form.instIds],
    horizonBars: Number(form.horizonBars),
  }
  if (form.from) body.from = new Date(form.from).toISOString()
  if (form.to) body.to = new Date(form.to).toISOString()
  return body
}

function pendingStorageKey() {
  return pendingSubmissionStorageKey(authSession.value.user?.accountId)
}

function persistPending(record) {
  pendingSubmission.value = record
  pendingMessage.value = ''
  const key = pendingStorageKey()
  if (!key || typeof sessionStorage === 'undefined') return
  try {
    sessionStorage.setItem(key, JSON.stringify(record))
  } catch {
    // The in-memory record still prevents duplicate submission in this mount.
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

function restorePending() {
  pendingSubmission.value = null
  pendingMessage.value = ''
  const key = pendingStorageKey()
  if (!key || typeof sessionStorage === 'undefined') return
  try {
    const raw = sessionStorage.getItem(key)
    const parsed = parsePendingSubmission(raw ? JSON.parse(raw) : null)
    if (!parsed) return
    pendingSubmission.value = parsed
    pendingMessage.value = `恢复待确认提交，幂等键 ${parsed.idempotencyKey}。`
  } catch {
    pendingSubmission.value = null
  }
}

function explicitRejection(error) {
  const status = error?.response?.status
  return Number.isInteger(status) && status >= 400 && status < 500 && status !== 408
}

async function sendTask(key, request, retrying = false) {
  const busy = retrying ? pendingBusy : submitting
  busy.value = true
  taskMessage.value = ''
  try {
    const { data } = await api.post('/quant/research/price-behavior/tasks',
      { ...request, idempotencyKey: key }, { timeout: 30000 })
    const parsed = parseTask(data)
    if (!parsed) throw new Error()
    taskDetail.value = parsed
    clearPending(`幂等键 ${key} 已确认，任务号 ${parsed.taskId}。`)
    await Promise.all([loadTasks(), loadSummary(), loadObservations()])
    taskMessage.value = `任务 ${parsed.taskId} 已登记（状态：${taskStatusLabel(parsed.status)}）。`
    refreshedTerminalTasks.delete(parsed.taskId)
    return true
  } catch (error) {
    const detail = error?.response?.data?.detail || '研究任务提交失败。'
    if (explicitRejection(error)) {
      clearPending(`服务端已明确拒绝提交（${error.response.status}），待确认幂等键已清除。`)
      taskMessage.value = detail
    } else {
      pendingMessage.value = `提交结果未知，已保留幂等键 ${key}。请先按该键查询或复用同一键重试。`
      taskMessage.value = detail
    }
    return false
  } finally {
    busy.value = false
  }
}

async function submitTask() {
  if (!canRun.value || submitting.value || pendingBusy.value) return
  if (form.instIds.length === 0) {
    taskMessage.value = '至少选择一个市场。'
    return
  }
  const request = requestBody()
  if (pendingSubmission.value) {
    if (priceBehaviorRequestSignature(request) !== pendingSubmission.value.requestSignature) {
      taskMessage.value = '存在结果未知的待确认提交；请先查询或复用原输入，避免生成重复任务。'
      return
    }
    await sendTask(pendingSubmission.value.idempotencyKey, pendingSubmission.value.request, true)
    return
  }
  const key = newIdempotencyKey()
  const record = createPendingSubmission(key, request)
  persistPending(record)
  await sendTask(record.idempotencyKey, record.request)
}

async function recoverPending(silent = false) {
  if (!pendingSubmission.value || pendingBusy.value) return false
  pendingBusy.value = true
  if (!silent) pendingMessage.value = `正在按幂等键 ${pendingSubmission.value.idempotencyKey} 查询已登记任务…`
  try {
    const found = await loadTasks({ idempotencyKey: pendingSubmission.value.idempotencyKey, silent: true })
    if (!found) throw new Error()
    const key = pendingSubmission.value.idempotencyKey
    const existing = found.find(item => item.idempotencyKey === key)
    if (!existing) {
      pendingMessage.value = `任务列表尚未找到幂等键 ${key}；可复用同一幂等键重试。`
      return false
    }
    clearPending(`已按幂等键 ${key} 找回任务 ${existing.taskId}。`)
    await fetchTask(existing.taskId)
    return true
  } catch {
    if (!silent) pendingMessage.value = '按幂等键查询失败，请稍后重试；待确认幂等键仍保留。'
    return false
  } finally {
    pendingBusy.value = false
  }
}

async function retryPending() {
  if (!pendingSubmission.value || pendingBusy.value) return
  await sendTask(pendingSubmission.value.idempotencyKey, pendingSubmission.value.request, true)
}

async function toggleType() {
  if (!operator.value || toggling.value) return
  toggling.value = true
  taskMessage.value = ''
  try {
    const action = status.value?.typeEnabled === false ? 'enable' : 'disable'
    await api.post(`/quant/research/price-behavior/types/${PRICE_BEHAVIOR_TASK_TYPE}/${action}`, {})
    await loadStatus()
    taskMessage.value = action === 'disable' ? '已停用价格行为研究任务类型。' : '已恢复价格行为研究任务类型。'
  } catch (error) {
    taskMessage.value = error?.response?.data?.detail || '任务类型开关操作失败。'
  } finally {
    toggling.value = false
  }
}

function cell(instId, direction) {
  return summary.value?.markets.find(item => item.instId === instId)?.directions
    .find(item => item.direction === direction) ?? null
}

function performanceText(value) {
  return value == null ? '—' : percent(value)
}

function isActiveTask(task) {
  return task?.status === 'QUEUED' || task?.status === 'RUNNING'
}

async function pollActiveTasks() {
  if (pollingBusy || !operator.value || typeof document !== 'undefined' && document.hidden) return
  const tracked = new Set(tasks.value.filter(isActiveTask).map(task => task.taskId))
  if (isActiveTask(taskDetail.value)) tracked.add(taskDetail.value.taskId)
  if (tracked.size === 0) return
  pollingBusy = true
  let refreshResults = false
  try {
    const refreshed = await loadTasks({ silent: true })
    if (refreshed) {
      for (const task of refreshed) {
        if (isTerminalTaskStatus(task.status) && !refreshedTerminalTasks.has(task.taskId)) {
          refreshedTerminalTasks.add(task.taskId)
          refreshResults = true
        }
      }
      for (const taskId of tracked) {
        if (!refreshed.some(task => task.taskId === taskId && isActiveTask(task))) {
          refreshedTerminalTasks.add(taskId)
          refreshResults = true
        }
      }
    }
    if (isActiveTask(taskDetail.value)) {
      const detail = await fetchTask(taskDetail.value.taskId, { silent: true })
      if (detail && isTerminalTaskStatus(detail.status) && !refreshedTerminalTasks.has(detail.taskId)) {
        refreshedTerminalTasks.add(detail.taskId)
        refreshResults = true
      }
    }
    if (refreshResults) await Promise.all([loadSummary(), loadObservations()])
  } finally {
    pollingBusy = false
  }
}

onMounted(async () => {
  await loadStatus()
  if (!status.value?.readEnabled) return
  if (operator.value) restorePending()
  const [, , loadedTasks] = await Promise.all([
    loadSummary(),
    loadObservations(),
    operator.value ? loadTasks() : Promise.resolve([]),
  ])
  if (pendingSubmission.value && operator.value) {
    const existing = (loadedTasks || []).find(task =>
      task.idempotencyKey === pendingSubmission.value.idempotencyKey)
    if (existing) {
      clearPending(`已按幂等键 ${pendingSubmission.value.idempotencyKey} 找回任务 ${existing.taskId}。`)
      await fetchTask(existing.taskId)
    } else {
      await recoverPending(true)
    }
  }
  if (operator.value) pollTimer = setInterval(() => void pollActiveTasks(), 3000)
})

onBeforeUnmount(() => {
  if (pollTimer) clearInterval(pollTimer)
  pollTimer = null
  abort(activeSummary)
  abort(activeObservations)
  abort(activeDetail)
  abort(activeTasks)
  abort(activeTaskDetail)
})
</script>

<template>
  <section class="panel price-behavior" aria-labelledby="price-behavior-title">
    <header>
      <div>
        <h2 id="price-behavior-title">价格行为研究 · 07/08 区域与触发复盘</h2>
        <p>信号只读取原截止时点的 61 根已收盘 4H K 线；后续行情仅用于研究评估，摘要不一致或不可重建的记录标为待核验，未满窗口和缺行单列。</p>
      </div>
      <div class="pb-actions">
        <RouterLink class="outline-action" to="/workbench">工作台观察记录 →</RouterLink>
        <button v-if="operator" class="outline-action" :disabled="toggling" @click="toggleType">
          {{ status?.typeEnabled === false ? '恢复任务类型' : '单项停用' }}
        </button>
      </div>
    </header>

    <p v-if="statusError" class="negative" role="alert">{{ statusError }}</p>
    <p v-else-if="status && !status.readEnabled" class="pb-disabled" role="status">
      价格行为研究读取未启用。设置 <code>COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED=true</code> 后才显示观察汇总。
    </p>
    <template v-else-if="status">
      <div class="pb-meta">
        <span>版本 {{ status.algorithmVersion }}</span>
        <span>区域 {{ status.zoneVersion }}</span>
        <span>前瞻 {{ status.forwardBars }} 根 4H</span>
        <span :class="status.typeEnabled ? '' : 'negative'">任务类型 {{ status.typeEnabled ? '启用' : '停用' }}</span>
        <span>默认窗口 30 天</span>
      </div>

      <p v-if="summaryError" class="negative" role="alert">{{ summaryError }}</p>
      <div v-if="summaryLoading" class="pb-muted">正在读取汇总…</div>
      <div v-else-if="summary" class="pb-summary" aria-label="价格行为按市场和方向汇总">
        <article v-for="market in summary.markets" :key="market.instId" class="pb-market">
          <header>
            <h3>{{ market.instId }}</h3>
              <small>无信号 {{ market.noSignal }} · 拒绝 {{ market.rejected }} · 待核验 {{ market.pendingVerification }}</small>
          </header>
          <div class="pb-directions">
            <button v-for="direction in market.directions" :key="direction.direction"
                    class="pb-direction" :aria-pressed="filters.instId===market.instId && filters.direction===direction.direction"
                    @click="openDirection(market.instId, direction.direction)">
              <span class="pb-side" :class="direction.direction==='LONG'?'positive':'negative'">{{ directionLabel(direction.direction) }}向</span>
              <b>{{ direction.triggered }} <small>触发</small></b>
              <span>突破 {{ direction.breakout }} · 失效 {{ direction.invalidated }} · 反转 {{ direction.reversed }}</span>
              <span>未决 {{ direction.unresolved }} · 未满 {{ direction.pending }} · 缺行 {{ direction.dataGap }}</span>
              <span>待核验 {{ direction.pendingVerification }} · 重叠跳过 {{ direction.overlapSkipped }}</span>
              <span>复算 匹配 {{ direction.rebuild.matched }} · 错配 {{ direction.rebuild.mismatch }} · 不可重建 {{ direction.rebuild.unavailable }} · 未核验 {{ direction.rebuild.unverified }}</span>
              <span>均值 MFE {{ performanceText(direction.performance.meanFavorableExcursion) }} · MAE {{ performanceText(direction.performance.meanAdverseExcursion) }} · 收益 {{ performanceText(direction.performance.meanForwardReturn) }}</span>
            </button>
          </div>
          <details v-if="Object.keys(market.rejectedReasons).length" class="pb-reasons">
            <summary>拒绝原因</summary>
            <p v-for="(count, reason) in market.rejectedReasons" :key="reason">{{ reason }} · {{ count }}</p>
          </details>
        </article>
        <p class="pb-note">汇总按方向分别去重；只有 61 根摘要匹配的记录计入有效结果。重叠前瞻窗口只保留首个非重叠样本，重复任务复用同一观察行，不重复计数。</p>
      </div>

      <section class="pb-observations" aria-labelledby="pb-obs-title">
        <div class="pb-section-head">
          <h3 id="pb-obs-title">观察记录 <small>总 {{ observationTotal }} 条</small></h3>
          <div class="pb-filters">
            <select v-model="filters.instId" aria-label="市场筛选" @change="loadObservations">
              <option value="">全部市场</option>
              <option v-for="instId in status.instruments" :key="instId" :value="instId">{{ instId }}</option>
            </select>
            <select v-model="filters.direction" aria-label="方向筛选" @change="loadObservations">
              <option value="">全部方向</option>
              <option value="LONG">多</option><option value="SHORT">空</option><option value="NONE">无方向</option>
            </select>
            <select v-model="filters.outcome" aria-label="结果筛选" @change="loadObservations">
              <option value="">全部结果</option>
              <option v-for="outcome in ['BREAKOUT','INVALIDATED','REVERSED','UNRESOLVED','PENDING','DATA_GAP','NO_SIGNAL','REJECTED','UNVERIFIED']" :key="outcome" :value="outcome">{{ outcomeLabel(outcome) }}</option>
            </select>
          </div>
        </div>
        <p v-if="observationError" class="negative" role="alert">{{ observationError }}</p>
        <p v-if="observationLoading" class="pb-muted">正在读取观察记录…</p>
        <div v-else-if="observations.length" class="pb-table-wrap">
          <table class="pb-table">
            <thead><tr><th>数据截止（UTC）</th><th>市场</th><th>方向</th><th>触发</th><th>结果</th><th>窗口</th><th>复算</th><th>输入窗口</th><th></th></tr></thead>
            <tbody>
              <tr v-for="row in observations" :key="row.id">
                <td>{{ row.dataCutoffAt }}</td>
                <td>{{ row.instId }}</td>
                <td>{{ directionLabel(row.direction) }}</td>
                <td>{{ row.triggerType }}</td>
                <td><span :class="['pb-outcome', row.outcome.toLowerCase()]">{{ outcomeLabel(row.outcome) }}</span></td>
                <td>{{ row.barsAvailable }}/{{ row.window.barsExpected }} {{ row.windowComplete ? '已满' : '未满' }}</td>
                <td>{{ row.inputWindow.rebuildStatus }}</td>
                <td>{{ inputWindowOf(row)?.bars }} 根</td>
                <td><button class="pb-link" @click="openObservation(row.id)">查看</button></td>
              </tr>
            </tbody>
          </table>
        </div>
        <p v-else class="pb-muted">暂无观察记录。</p>
      </section>

      <section v-if="selected" class="pb-detail" aria-labelledby="pb-detail-title">
        <div class="pb-section-head">
          <h3 id="pb-detail-title">观察 #{{ selected.id }} · {{ selected.instId }}</h3>
          <button class="pb-link" @click="selected = null">关闭</button>
        </div>
        <p v-if="detailError" class="negative" role="alert">{{ detailError }}</p>
        <p v-if="detailLoading" class="pb-muted">正在读取详情…</p>
        <template v-else>
          <dl class="pb-detail-grid">
            <dt>数据截止</dt><dd>{{ selected.dataCutoffAt }}</dd>
            <dt>观察时间</dt><dd>{{ selected.observedAt }}</dd>
            <dt>方向 / 触发</dt><dd>{{ directionLabel(selected.direction) }} / {{ selected.triggerType }}</dd>
            <dt>结果</dt><dd>{{ outcomeLabel(selected.outcome) }} · {{ selected.outcomeDetail }}</dd>
            <dt>前瞻窗口</dt><dd>{{ selected.window.startAt }} → {{ selected.window.endAt }}（{{ selected.window.barsAvailable }}/{{ selected.window.barsExpected }}）</dd>
            <dt>输入窗口</dt><dd>{{ selected.inputWindow.startAt }} → {{ selected.inputWindow.endAt }} · {{ selected.inputWindow.bars }} 根</dd>
            <dt>输入摘要</dt><dd class="mono">{{ selected.inputWindow.sourceDigest || selected.inputWindow.digest || '—' }}</dd>
            <dt>复算</dt><dd>{{ selected.inputWindow.rebuildStatus }}</dd>
            <dt>评估修订</dt><dd>revision {{ selected.evaluationRevision }} · 更正 {{ selected.correctionCount }} 次</dd>
            <dt>数据来源</dt><dd>{{ selected.dataSource || '—' }}</dd>
            <dt>后续表现</dt><dd>MFE {{ performanceText(selected.performance.maxFavorableExcursion) }} · MAE {{ performanceText(selected.performance.maxAdverseExcursion) }} · 收益 {{ performanceText(selected.performance.forwardReturn) }}</dd>
            <dt>重叠 / 任务</dt><dd>{{ selected.overlapSkipped ? '重叠已跳过统计' : '计入' }} · {{ selected.lastTaskId || '—' }}</dd>
          </dl>
          <div class="pb-zones">
            <article v-if="selected.zones.support"><h4>支撑</h4><p>{{ selected.zones.support.lower }} – {{ selected.zones.support.center }} – {{ selected.zones.support.upper }} · {{ selected.zones.support.count }} 点</p></article>
            <article v-if="selected.zones.resistance"><h4>阻力</h4><p>{{ selected.zones.resistance.lower }} – {{ selected.zones.resistance.center }} – {{ selected.zones.resistance.upper }} · {{ selected.zones.resistance.count }} 点</p></article>
            <article v-for="plan in selected.plans" :key="plan.direction"><h4>{{ directionLabel(plan.direction) }}计划</h4><p>触发 {{ plan.trigger }} · 失效 {{ plan.invalid }} · 目标 {{ plan.target }} · {{ plan.confirmed ? '已确认' : '未确认' }}</p></article>
          </div>
          <details v-if="selected.revisions.length" class="pb-revisions">
            <summary>修订链（{{ selected.revisions.length }}）</summary>
            <ol>
              <li v-for="revision in selected.revisions" :key="`${revision.revision}-${revision.taskId}`">
                #{{ revision.revision }} · {{ revision.changeType }} · {{ revision.applied ? '已应用' : '未覆盖已核验结论' }}
                · {{ outcomeLabel(revision.outcome) }} · {{ revision.rebuildStatus }}
                <span v-if="revision.taskId">· {{ revision.taskId }}</span>
                <small v-if="revision.reason">· {{ revision.reason }}</small>
              </li>
            </ol>
          </details>
        </template>
      </section>

      <section v-if="operator" class="pb-tasks" aria-labelledby="pb-task-title">
        <div class="pb-section-head"><h3 id="pb-task-title">研究任务</h3><small>任务号绑定输入摘要、版本、结果和失败原因；可按任务号重开。</small></div>
        <div v-if="pendingSubmission" class="pb-pending" role="status">
          <p><strong>待确认提交</strong> · 幂等键 <code>{{ pendingSubmission.idempotencyKey }}</code> · {{ timeText(pendingSubmission.createdAt) }}</p>
          <p>{{ pendingMessage || '提交结果未知；请先按幂等键查询，或用同一键重试。' }}</p>
          <div class="pb-actions">
            <button type="button" :disabled="pendingBusy || submitting" @click="recoverPending(false)">{{ pendingBusy ? '查询中…' : '按幂等键查询' }}</button>
            <button type="button" :disabled="pendingBusy || submitting" @click="retryPending">复用同一键重试</button>
          </div>
        </div>
        <form class="pb-form" @submit.prevent="submitTask">
          <fieldset>
            <legend>市场</legend>
            <label v-for="instId in status.instruments" :key="instId"><input v-model="form.instIds" type="checkbox" :value="instId"> {{ instId }}</label>
          </fieldset>
          <label>前瞻窗口 <input v-model.number="form.horizonBars" type="number" :min="status.limits.minHorizon" :max="status.limits.maxHorizon"></label>
          <label>从（可选） <input v-model="form.from" type="datetime-local"></label>
          <label>到（可选） <input v-model="form.to" type="datetime-local"></label>
          <button type="submit" :disabled="submitting || pendingBusy || !canRun">{{ submitting ? '提交中…' : pendingSubmission ? '复用同一幂等键重试' : '提交价格行为研究' }}</button>
        </form>
        <p v-if="taskMessage" class="pb-message">{{ taskMessage }}</p>
        <p v-if="!canRun" class="pb-muted">任务运行未启用：需要读取与运行开关打开、任务类型启用且使用操作员账号。</p>
        <p v-if="taskError" class="negative" role="alert">{{ taskError }}</p>
        <p v-if="taskLoading" class="pb-muted">正在读取任务…</p>
        <ul v-else-if="tasks.length" class="pb-task-list">
          <li v-for="task in tasks" :key="task.taskId">
            <button class="pb-link" @click="reopenTask(task.taskId)">{{ task.taskId }}</button>
            <span>{{ taskStatusLabel(task.status) }} · {{ task.progress }}% · 尝试 {{ task.attempt }}/{{ task.maxAttempts || '—' }} · 恢复 {{ task.recoveryCount }} 次 · {{ timeText(task.createdAt) }}</span>
            <small>{{ task.failureReason || task.inputDigest?.slice(0, 16) || '—' }}</small>
          </li>
        </ul>
        <p v-else class="pb-muted">尚无价格行为研究任务。</p>
        <div v-if="taskDetail" class="pb-task-detail">
          <h4>{{ taskDetail.taskId }} · {{ taskStatusLabel(taskDetail.status) }}</h4>
          <p>输入摘要 <span class="mono">{{ taskDetail.inputDigest || '—' }}</span> · 结果摘要 <span class="mono">{{ taskDetail.resultDigest || '—' }}</span></p>
          <p>版本 {{ taskDetail.algorithmVersion }} · 尝试 {{ taskDetail.attempt }}/{{ taskDetail.maxAttempts || '—' }} · 租约失效恢复 {{ taskDetail.recoveryCount }} 次</p>
          <p v-if="taskDetail.failureReason" class="negative">{{ taskDetail.failureReason }}</p>
          <p v-if="taskDetail.result?.totals">触发 {{ taskDetail.result.totals.triggered }} · 待核验 {{ taskDetail.result.totals.pendingVerification }} · 已结 {{ taskDetail.result.totals.resolved }} · 未满 {{ taskDetail.result.totals.pending }} · 缺行 {{ taskDetail.result.totals.dataGap }}</p>
          <p v-if="taskDetail.result?.marketErrors && Object.keys(taskDetail.result.marketErrors).length" class="negative">
            行情源不可用：{{ Object.entries(taskDetail.result.marketErrors).map(([key, value]) => `${key}: ${value}`).join('；') }}
          </p>
          <details v-if="taskDetail.events?.length" class="pb-events">
            <summary>任务事件（{{ taskDetail.events.length }}）</summary>
            <ol>
              <li v-for="event in taskDetail.events" :key="`${event.sequence}-${event.type}`">
                #{{ event.sequence }} · {{ event.type }} · {{ event.message || '状态更新' }}
                <small v-if="event.occurredAt">· {{ timeText(event.occurredAt) }}</small>
              </li>
            </ol>
          </details>
          <button class="pb-link" @click="taskDetail = null">收起</button>
        </div>
      </section>
    </template>
  </section>
</template>

<style scoped>
.price-behavior{display:grid;gap:14px;min-width:0}
header{display:flex;justify-content:space-between;align-items:flex-start;gap:12px;flex-wrap:wrap}
h2,h3,h4,p{margin:0}
h2{font-size:17px}h3{font-size:15px}h4{font-size:12px}
p,small,dt{font-size:12px;color:var(--muted);line-height:1.65;overflow-wrap:anywhere}
.pb-actions{display:flex;gap:8px;flex-wrap:wrap}
.pb-meta{display:flex;gap:8px 16px;flex-wrap:wrap;font-size:12px;color:var(--muted)}
.pb-disabled{padding:14px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}
.pb-summary{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px}
.pb-market{padding:14px;border:1px solid var(--line);border-radius:7px;background:var(--paper);display:grid;gap:10px}
.pb-market header{display:flex;justify-content:space-between;gap:8px}
.pb-directions{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
.pb-direction{display:grid;gap:5px;text-align:left;padding:10px;border:1px solid var(--line);border-radius:6px;background:var(--surface);cursor:pointer;font-size:12px;color:var(--muted)}
.pb-direction[aria-pressed=true]{border-color:var(--accent);box-shadow:0 0 0 1px var(--accent)}
.pb-direction b{font-size:16px;color:var(--ink)}.pb-direction b small{font-size:11px}
.pb-side{font-size:13px;font-weight:700}
.pb-reasons summary{font-size:12px;cursor:pointer}
.pb-note{font-size:11px}
.pb-section-head{display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap}
.pb-filters{display:flex;gap:6px;flex-wrap:wrap}
select,input,button{font:inherit;font-size:12px;color:var(--ink);background:var(--surface);border:1px solid var(--line);border-radius:5px;padding:6px}
button{cursor:pointer}
.pb-table-wrap{overflow:auto;border:1px solid var(--line);border-radius:7px}
.pb-table{width:100%;border-collapse:collapse;font-size:12px;min-width:900px}
.pb-table th,.pb-table td{padding:8px;border-bottom:1px solid var(--line);text-align:left;white-space:nowrap}
.pb-table th{background:var(--paper);color:var(--muted);font-weight:600}
.pb-outcome{padding:2px 6px;border-radius:4px;background:var(--paper)}
.pb-outcome.breakout{color:var(--green)}.pb-outcome.invalidated,.pb-outcome.rejected{color:var(--red)}
.pb-outcome.pending{color:var(--accent)}.pb-outcome.data_gap{color:var(--muted)}
.pb-link{padding:2px 0;border:0;background:none;color:var(--accent);text-decoration:underline}
.pb-detail{padding:14px;border:1px solid var(--line);border-radius:7px;background:var(--paper);display:grid;gap:10px}
.pb-detail-grid{display:grid;grid-template-columns:110px minmax(0,1fr);gap:6px 12px;margin:0}
.pb-detail-grid dd{margin:0;font-size:12px;overflow-wrap:anywhere}
.mono{font-family:var(--mono);font-size:11px}
.pb-zones{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px}
.pb-zones article{padding:8px;border:1px solid var(--line);border-radius:5px;background:var(--surface)}
.pb-form{display:flex;gap:10px;align-items:flex-end;flex-wrap:wrap}
.pb-form fieldset{display:flex;gap:8px;flex-wrap:wrap;border:1px solid var(--line);border-radius:5px;padding:6px 8px}
.pb-form legend{font-size:11px;color:var(--muted)}
.pb-form label{display:grid;gap:4px;font-size:11px;color:var(--muted)}
.pb-form button{background:var(--accent);color:white;border-color:var(--accent)}
.pb-message{font-size:12px;color:var(--accent)}
.pb-muted{font-size:12px;color:var(--muted)}
.pb-pending{display:grid;gap:5px;padding:10px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}
.pb-pending p{font-size:12px;color:var(--muted)}
.pb-pending code{font-family:var(--mono);color:var(--ink)}
.pb-task-list{list-style:none;margin:0;padding:0;display:grid;gap:6px}
.pb-task-list li{display:grid;grid-template-columns:1fr auto;gap:2px 12px;padding:8px;border:1px solid var(--line);border-radius:5px;background:var(--paper)}
.pb-task-list li small{grid-column:1/-1}
.pb-task-detail{padding:10px;border:1px solid var(--line);border-radius:6px;background:var(--surface);display:grid;gap:5px}
.pb-events,.pb-revisions{padding:10px;border:1px solid var(--line);border-radius:6px;background:var(--surface)}
.pb-events summary,.pb-revisions summary{font-size:12px;color:var(--muted);cursor:pointer}
.pb-events ol,.pb-revisions ol{margin:8px 0 0;padding-left:20px;display:grid;gap:5px;font-size:12px;color:var(--muted)}
.pb-events small,.pb-revisions small{color:var(--muted)}
@media(max-width:900px){.pb-summary,.pb-directions,.pb-zones{grid-template-columns:1fr}.pb-detail-grid{grid-template-columns:1fr}}
</style>
