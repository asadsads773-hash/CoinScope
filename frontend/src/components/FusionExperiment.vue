<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import api from '../utils/api'
import { authSession } from '../utils/authSession.js'
import { useMarketStore } from '../stores/market'
import { useWatchlistPerpetuals } from '../composables/useWatchlistPerpetuals'
import {
  DEFAULT_FUSION_REQUEST,
  FUSION_CURRENT_ALGORITHM_VERSION,
  factorLabel,
  formatExposure,
  formatFactorNumber,
  formatReturn,
  fusionStatusLabel,
  groupLabel,
  newIdempotencyKey,
  normalizeFusionDetail,
  normalizeFusionList,
  normalizeFusionSettings,
  taskIdParam,
  withTaskQuery,
} from '../utils/fusionExperiment.js'

const route = useRoute()
const router = useRouter()
const market = useMarketStore()
const { options, status: watchlistStatus, unavailable, retry } = useWatchlistPerpetuals(market)

const selectedIds = ref([])
const bar = ref(DEFAULT_FUSION_REQUEST.bar)
const bars = ref(DEFAULT_FUSION_REQUEST.bars)
const horizon = ref(DEFAULT_FUSION_REQUEST.horizon)
const settings = ref(null)
const tasks = ref([])
const detail = ref(null)
const selectedGroupId = ref('fusion')
const loading = ref(false)
const submitting = ref(false)
const error = ref('')
const notice = ref('')
const pendingKey = ref('')
let initializedInstruments = false
let listController
let detailController
let submitController

const date = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium',
})
const accountKey = computed(() => authSession.value.user?.accountId ?? '')
const guest = computed(() => !authSession.value.user || authSession.value.user.readOnly === true)
const activeGroup = computed(() => {
  const groups = detail.value?.result?.groups ?? []
  return groups.find(item => item.id === selectedGroupId.value)
    ?? groups.find(item => item.id === 'fusion') ?? null
})
const negativeFactors = computed(() => (detail.value?.result?.factors ?? []).filter(item => item.negativeIncrement))
const isCurrentAlgorithm = computed(() => detail.value?.result?.algorithmVersion === FUSION_CURRENT_ALGORITHM_VERSION)
const canSubmit = computed(() => !guest.value && settings.value?.enabled === true
  && selectedIds.value.length >= 2 && selectedIds.value.length <= 4 && !submitting.value)
const retrying = computed(() => pendingKey.value.length > 0)
const sortedTasks = computed(() => [...tasks.value].sort((left, right) =>
  Date.parse(right.createdAt) - Date.parse(left.createdAt)))

watch(options, value => {
  const available = value.map(item => item.instId)
  if (!initializedInstruments && available.length) {
    const preferred = ['BTC-USDT-SWAP', 'ETH-USDT-SWAP', 'SOL-USDT-SWAP', 'XRP-USDT-SWAP']
      .filter(id => available.includes(id))
    selectedIds.value = (preferred.length >= 2 ? preferred : available).slice(0, 4)
    initializedInstruments = true
    return
  }
  const retained = selectedIds.value.filter(id => available.includes(id))
  if (retained.length !== selectedIds.value.length) selectedIds.value = retained.slice(0, 4)
}, { immediate: true, deep: true })

watch([selectedIds, bar, bars, horizon], () => {
  pendingKey.value = ''
  notice.value = ''
}, { deep: true })

watch(accountKey, () => {
  abortAll()
  detail.value = null
  tasks.value = []
  settings.value = null
  selectedGroupId.value = 'fusion'
  pendingKey.value = ''
  error.value = ''
  notice.value = ''
  if (!guest.value) void loadAll()
}, { immediate: true })

watch(() => route.query.fusionTask, value => {
  const taskId = taskIdParam(value)
  if (!taskId || guest.value || detail.value?.taskId === taskId) return
  void openTask(taskId, false)
})

onBeforeUnmount(abortAll)

function abortAll() {
  listController?.abort()
  detailController?.abort()
  submitController?.abort()
  listController = detailController = submitController = undefined
}

function message(failure, fallback) {
  return failure?.response?.data?.detail || failure?.message || fallback
}

async function loadAll() {
  listController?.abort()
  const controller = new AbortController()
  listController = controller
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/fusion/experiments', {
      signal: controller.signal, timeout: 15000,
    })
    if (controller.signal.aborted) return
    const normalized = normalizeFusionList(data)
    tasks.value = normalized.tasks
    settings.value = normalized.settings
    const requested = taskIdParam(route.query.fusionTask)
    if (requested) await openTask(requested, false)
    else if (detail.value && !normalized.tasks.some(task => task.taskId === detail.value.taskId)) {
      detail.value = null
    }
  } catch (failure) {
    if (!controller.signal.aborted) error.value = message(failure, '融合任务列表读取失败。')
  } finally {
    if (listController === controller) {
      listController = undefined
      loading.value = false
    }
  }
}

async function openTask(taskId, updateQuery = true) {
  const id = taskIdParam(taskId)
  if (!id || guest.value) return
  detailController?.abort()
  const controller = new AbortController()
  detailController = controller
  error.value = ''
  try {
    const { data } = await api.get(`/quant/research/fusion/experiments/${encodeURIComponent(id)}`, {
      signal: controller.signal, timeout: 30000,
    })
    if (controller.signal.aborted) return
    detail.value = normalizeFusionDetail(data)
    selectedGroupId.value = 'fusion'
    notice.value = ''
    if (updateQuery) await router.replace({ name: 'quant-research', query: withTaskQuery(route.query, id) })
  } catch (failure) {
    if (!controller.signal.aborted) error.value = message(failure, '融合任务详情读取失败。')
  } finally {
    if (detailController === controller) detailController = undefined
  }
}

function keyForRetry() {
  if (!pendingKey.value) pendingKey.value = newIdempotencyKey()
  return pendingKey.value
}

async function submit() {
  if (submitting.value || (!canSubmit.value && !retrying.value)) return
  if (selectedIds.value.length < 2 || selectedIds.value.length > 4 || !settings.value?.enabled) {
    error.value = '请选择 2 至 4 个合约，并确认多因子融合未停用。'
    return
  }
  submitController?.abort()
  const controller = new AbortController()
  submitController = controller
  submitting.value = true
  error.value = ''
  notice.value = retrying.value ? '正在按原幂等键完成或找回任务，不会重复计分。' : '正在冻结训练与验证输入。'
  const idempotencyKey = keyForRetry()
  try {
    const { data } = await api.post('/quant/research/fusion/experiments', {
      instIds: selectedIds.value,
      bar: bar.value,
      bars: bars.value,
      horizon: horizon.value,
      idempotencyKey,
    }, {
      signal: controller.signal,
      timeout: 180000,
      headers: { 'Idempotency-Key': idempotencyKey },
    })
    if (controller.signal.aborted) return
    detail.value = normalizeFusionDetail(data)
    selectedGroupId.value = 'fusion'
    pendingKey.value = ''
    notice.value = detail.value.status === 'SUCCEEDED'
      ? '融合实验完成，结果已持久化，可按任务号重新打开。'
      : `任务已登记但计算失败：${detail.value.failureReason || '未知原因'}`
    await router.replace({
      name: 'quant-research', query: withTaskQuery(route.query, detail.value.taskId),
    })
    await loadAll()
  } catch (failure) {
    if (!controller.signal.aborted) {
      error.value = `${message(failure, '融合实验提交失败。')} 可点击“按原任务键重试”。`
    }
  } finally {
    if (submitController === controller) {
      submitController = undefined
      submitting.value = false
    }
  }
}

async function toggleFeature() {
  if (!settings.value || !settings.value.configuredEnabled) return
  error.value = ''
  notice.value = ''
  try {
    const { data } = await api.put('/quant/research/fusion/settings', {
      enabled: !settings.value.enabled,
    }, { timeout: 15000 })
    settings.value = normalizeFusionSettings(data)
    notice.value = settings.value.enabled ? '多因子融合已恢复。' : '多因子融合已停用，历史结果仍可重开。'
  } catch (failure) {
    error.value = message(failure, '融合开关保存失败。')
  }
}

function download() {
  if (!detail.value) return
  const link = document.createElement('a')
  const url = URL.createObjectURL(new Blob([JSON.stringify(detail.value, null, 2)], { type: 'application/json' }))
  link.href = url
  link.download = `多因子融合-${detail.value.taskId}.json`
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function short(value) {
  return typeof value === 'string' && value.length > 16 ? `${value.slice(0, 12)}…` : value || '—'
}

function localTime(value) {
  if (value === null || value === undefined) return '—'
  const stamp = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(stamp) ? date.format(new Date(stamp)) : '—'
}

</script>

<template>
  <section class="fusion-lab" aria-labelledby="multi-factor-fusion-title">
    <header class="panel fusion-head">
      <div>
        <p class="eyebrow">V12 · 25 · 多因子融合</p>
        <h2 id="multi-factor-fusion-title">训练锁权、逐一移除与同向同敞口基准</h2>
        <p>只读取已收盘历史行情；低成本按 10 基点/边，风险固定在总敞口 1.0、多空各 0.5、单品种上限 0.5。页面不触发交易。</p>
      </div>
      <div class="head-actions">
        <RouterLink class="outline-action" :to="{ name: 'quant-research', query: { ...route.query, tab: 'fusion', legacy: 'fusion' } }">
          旧三期融合报告
        </RouterLink>
        <button class="outline-action" type="button" :disabled="loading || guest" @click="loadAll">
          {{ loading ? '刷新中…' : '刷新任务' }}
        </button>
      </div>
    </header>

    <section v-if="guest" class="panel fusion-message" role="status">
      访客不能创建多因子融合任务；请使用普通账号登录后按任务号重开。
    </section>

    <template v-else>
      <section class="panel fusion-settings">
        <div>
          <h3>单项开关</h3>
          <p v-if="settings">
            部署配置 {{ settings.configuredEnabled ? '已启用' : '已关闭' }} · 操作员设置
            {{ settings.operatorEnabled ? '已启用' : '已停用' }}。
            <template v-if="settings.updatedAt">最近更新 {{ localTime(settings.updatedAt) }}（{{ settings.updatedBy || '未知' }}）。</template>
          </p>
          <p v-else>正在读取融合开关…</p>
        </div>
        <button v-if="settings" class="outline-action" type="button"
                :disabled="!settings.configuredEnabled" @click="toggleFeature">
          {{ settings.enabled ? '停用本项' : '恢复本项' }}
        </button>
      </section>

      <section class="panel fusion-create" aria-label="提交融合实验">
        <div class="section-title">
          <div>
            <h3>冻结实验输入</h3>
            <p>因子定义来自 24 的注册表；训练与验证边界按 70% 切分并留出观察期，估权与相关性只读训练样本。</p>
          </div>
          <span class="fixed-rule">固定成本 / 固定风险 / 无后续数据调权</span>
        </div>
        <form @submit.prevent="submit">
          <fieldset :disabled="submitting || !settings?.enabled">
            <legend>永续合约（{{ selectedIds.length }} / 4）</legend>
            <div class="instrument-grid">
              <label v-for="item in options" :key="item.instId">
                <input v-model="selectedIds" type="checkbox" :value="item.instId"
                       :disabled="selectedIds.length >= 4 && !selectedIds.includes(item.instId)" />
                <span>{{ item.label || item.instId }}</span>
                <code>{{ item.instId }}</code>
              </label>
            </div>
            <p v-if="watchlistStatus" class="watchlist-status" role="status">
              {{ watchlistStatus }}
              <button v-if="unavailable" class="outline-action" type="button" @click="retry">重试同步</button>
            </p>
          </fieldset>
          <div class="fusion-controls">
            <label>周期
              <select v-model="bar" :disabled="submitting">
                <option value="15m">15 分钟</option>
                <option value="1H">1 小时</option>
                <option value="4H">4 小时</option>
              </select>
            </label>
            <label>K 线根数
              <input v-model.number="bars" type="number" min="300" max="600" step="1" :disabled="submitting" />
            </label>
            <label>持有 / 观察期
              <select v-model.number="horizon" :disabled="submitting">
                <option v-for="value in [1, 3, 6]" :key="value" :value="value">{{ value }} 根 K 线</option>
              </select>
            </label>
            <button class="primary-action" type="submit" :disabled="submitting || (!canSubmit && !retrying)">
              {{ submitting ? '正在计算…' : retrying ? '按原任务键重试' : '运行融合实验' }}
            </button>
          </div>
          <p class="key-note" v-if="pendingKey">
            原幂等键 <code>{{ pendingKey }}</code> 已保留：超时或断网重试将先按此键查询，不会重复生成实验。
          </p>
          <p v-if="!settings?.enabled" role="status">多因子融合当前已停用；仍可从下方按任务号重开历史结果。</p>
          <p v-if="error" role="alert">{{ error }}</p>
          <p v-if="notice" role="status">{{ notice }}</p>
        </form>
      </section>

      <section v-if="sortedTasks.length" class="panel fusion-history" aria-label="持久化融合任务">
        <div class="section-title">
          <h3>历史任务</h3>
          <p>任务号、输入摘要、版本、结果和失败原因均持久化；重新打开不会重新计算。</p>
        </div>
        <div class="task-list">
          <button v-for="task in sortedTasks" :key="task.taskId" type="button"
                  :class="['task-row', { active: detail?.taskId === task.taskId }]"
                  @click="openTask(task.taskId)">
            <span>
              <code>{{ short(task.taskId) }}</code>
              <small>{{ localTime(task.createdAt) }}</small>
            </span>
            <b :class="`status-${task.status.toLowerCase()}`">{{ fusionStatusLabel(task.status) }}</b>
            <span class="digest">{{ short(task.inputDigest) }}</span>
            <span v-if="task.failureReason" class="task-error">{{ task.failureReason }}</span>
          </button>
        </div>
      </section>

      <section v-if="detail" class="panel fusion-detail" aria-labelledby="fusion-detail-title">
        <div class="section-title">
          <div>
            <p class="eyebrow">任务 {{ detail.taskId }}</p>
            <h2 id="fusion-detail-title">融合实验结果</h2>
          </div>
          <button v-if="detail.result" class="outline-action" type="button" @click="download">下载完整结果</button>
        </div>
        <dl class="task-meta">
          <dt>状态</dt><dd>{{ fusionStatusLabel(detail.status) }} · {{ detail.progress }}%</dd>
          <dt>输入摘要</dt><dd><code>{{ detail.inputDigest }}</code></dd>
          <dt>请求摘要</dt><dd><code>{{ detail.requestDigest }}</code></dd>
          <dt>版本</dt><dd>{{ detail.algorithmVersion }} · {{ detail.strategyVersion }}</dd>
          <dt>开始 / 完成</dt><dd>{{ localTime(detail.startedAt) }} / {{ localTime(detail.finishedAt) }}</dd>
          <template v-if="detail.failureReason">
            <dt>失败原因</dt><dd class="negative">{{ detail.failureCode }} · {{ detail.failureReason }}</dd>
          </template>
        </dl>

        <details v-if="detail.events.length" class="event-log">
          <summary>任务事件 {{ detail.events.length }} 条</summary>
          <ol>
            <li v-for="event in detail.events" :key="event.sequence">
              #{{ event.sequence }} · {{ event.kind }} · {{ localTime(event.at) }}
              <span>{{ event.payload.message || '' }}</span>
            </li>
          </ol>
        </details>

        <template v-if="detail.result">
          <section class="evidence-grid" aria-label="锁定证据">
            <div><small>因子方法版本</small><b>{{ detail.result.factorScan.methodVersion }}</b></div>
            <div><small>注册表摘要</small><b title="registryDigest">{{ short(detail.result.registryDigest) }}</b></div>
            <div><small>因子快照摘要</small><b title="factorScan.inputSha256">{{ short(detail.result.factorScan.inputSha256) }}</b></div>
            <div><small>实验摘要</small><b title="experimentSha256">{{ short(detail.result.experimentSha256) }}</b></div>
            <div><small>训练样本</small><b>{{ detail.result.training.samples }}</b></div>
            <div><small>验证样本</small><b>{{ detail.result.evaluation.samples }}</b></div>
          </section>

          <section class="conditions" aria-label="固定与可比条件">
            <h3>可比条件</h3>
            <dl>
              <dt>周期 / 根数 / 持有</dt><dd>{{ detail.result.conditions.bar || detail.request?.bar }} · {{ detail.request?.bars ?? '—' }} 根 · {{ detail.request?.horizon ?? '—' }} 根</dd>
              <dt>训练区间</dt><dd>{{ localTime(detail.result.training.fromAt) }} 至 {{ localTime(detail.result.training.toAt) }}</dd>
              <dt>验证区间</dt><dd>{{ localTime(detail.result.evaluation.fromAt) }} 至 {{ localTime(detail.result.evaluation.toAt) }}</dd>
              <dt>成本</dt><dd v-if="detail.result.costModel">来源：固定研究假设（非交易所账单）；开仓 {{ detail.result.costModel.openBps }} / 平仓 {{ detail.result.costModel.closeBps }} 基点，按开平名义金额；{{ detail.result.costModel.fundingIncluded ? '含资金费' : '不含资金费' }}；适用范围：策略、基准、单因子、逐一移除全部组。</dd>
              <dd v-else>旧公式：仅策略退出侧 {{ detail.result.conditions.costBpsPerSide }} 基点，基准两侧；不含资金费；无同期同敞口子集贡献分解。</dd>
              <dt>风险与敞口</dt><dd>总敞口 {{ formatExposure(detail.result.conditions.grossExposure) }}，多 / 空各 {{ formatExposure(detail.result.conditions.longExposure) }} / {{ formatExposure(detail.result.conditions.shortExposure) }}，单品种上限 {{ formatExposure(detail.result.conditions.maxInstrumentWeight) }}</dd>
              <dt>交易时点</dt><dd>信号 {{ detail.result.conditions.signalTiming }}，入场 {{ detail.result.conditions.entryTiming }}，退出 {{ detail.result.conditions.exitTiming }}</dd>
              <dt>相关聚类 / 缺失</dt><dd>|ρ| ≥ {{ detail.result.conditions.correlationThreshold }} 同簇；{{ detail.result.conditions.missingPolicy }}；并列 {{ detail.result.conditions.tiePolicy }}</dd>
            </dl>
          </section>

          <section aria-labelledby="factor-contribution-title">
            <div class="section-title">
              <div>
                <h3 id="factor-contribution-title">因子权重、相关与逐一移除贡献</h3>
                <p v-if="isCurrentAlgorithm">贡献 = 同一交易期、同等敞口样本的策略净收益差；覆盖/跳过变化导致的整组差额另列。零增量和负增量均保留。</p>
                <p v-else>旧公式贡献 = 融合净收益 − 移除该因子后重估权重的整组净收益；不同期或覆盖变化未拆分，仅作历史结果保留。</p>
              </div>
              <span v-if="negativeFactors.length" class="warning-badge">{{ negativeFactors.length }} 个负贡献</span>
              <span v-else class="neutral-badge">无负贡献</span>
            </div>
            <div class="table-scroll" role="region" aria-label="因子贡献表" tabindex="0">
              <table>
                <thead>
                  <tr><th>因子</th><th>版本</th><th>训练 IC</th><th>方向</th><th>簇 / 权重</th><th>同 subsets 贡献</th><th>整组策略差额</th><th>跳过 / 覆盖差额</th><th>贡献判断</th><th>缺失（训练 / 验证）</th></tr>
                </thead>
                <tbody>
                  <tr v-for="factor in detail.result.factors" :key="factor.id">
                    <th>{{ factorLabel(factor.id) }}<small>{{ factor.id }}</small></th>
                    <td>v{{ factor.version }} · LB{{ factor.lookback }}</td>
                    <td>{{ formatFactorNumber(factor.trainIc) }}<small>{{ factor.trainIcSamples }} 样本</small></td>
                    <td>{{ factor.orientation > 0 ? '+' : factor.orientation < 0 ? '−' : '0' }}</td>
                    <td>{{ factor.clusterId }}<small>{{ formatExposure(factor.weight) }} 权重</small></td>
                    <td :class="{ negative: factor.negativeIncrement, positive: factor.leaveOneOutDelta > 0 }">
                      {{ isCurrentAlgorithm && factor.comparable === false ? '—' : formatReturn(factor.leaveOneOutDelta) }}
                    </td>
                    <td>{{ isCurrentAlgorithm ? formatReturn(factor.groupStrategyDelta) : '—' }}</td>
                    <td>{{ isCurrentAlgorithm ? formatReturn(factor.coverageAndSkipDelta) : '—' }}</td>
                    <td>
                      <span v-if="isCurrentAlgorithm && factor.comparable === false" class="muted">无可比子集</span>
                      <span v-else-if="factor.negativeIncrement" class="negative">负增量</span>
                      <span v-else-if="factor.noIncrement" class="muted">无增量</span>
                      <span v-else class="positive">正增量</span>
                    </td>
                    <td>{{ factor.missingTraining }} / {{ factor.missingEvaluation }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <section class="correlation" aria-labelledby="factor-correlation-title">
            <h3 id="factor-correlation-title">训练期相关性</h3>
            <div class="table-scroll" role="region" aria-label="训练期相关矩阵" tabindex="0">
              <table>
                <thead>
                  <tr><th>因子</th><th v-for="id in detail.result.correlations.factorIds" :key="id">{{ factorLabel(id) }}</th></tr>
                </thead>
                <tbody>
                  <tr v-for="(id, row) in detail.result.correlations.factorIds" :key="id">
                    <th>{{ factorLabel(id) }}</th>
                    <td v-for="(other, column) in detail.result.correlations.factorIds"
                        :key="other" :class="{ redundant: row !== column && Math.abs(detail.result.correlations.matrix[row][column] ?? 0) >= detail.result.correlations.threshold }">
                      {{ formatFactorNumber(detail.result.correlations.matrix[row]?.[column]) }}
                    </td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>同簇成员共享一个簇权重后再等分；重复因子的移除增量为零，不会重复放大总权重。</p>
          </section>

          <section aria-labelledby="group-summary-title">
            <h3 id="group-summary-title">单因子、融合与同向同敞口基准</h3>
            <div class="table-scroll" role="region" aria-label="融合分组汇总" tabindex="0">
              <table>
                <thead>
                  <tr><th>分组</th><th>净收益</th><th>同向同敞口基准</th><th>相对基准</th><th>成本</th><th>交易期 / 腿</th><th>跳过期</th></tr>
                </thead>
                <tbody>
                  <tr v-for="group in detail.result.groups" :key="group.id"
                      :class="{ selected: activeGroup?.id === group.id }">
                    <th>{{ groupLabel(group) }}<small>{{ group.weightMethod }}</small></th>
                    <td :class="{ negative: group.summary.net < 0 }">{{ formatReturn(group.summary.net) }}</td>
                    <td :class="{ negative: group.summary.benchmarkNet < 0 }">{{ formatReturn(group.summary.benchmarkNet) }}</td>
                    <td :class="{ negative: group.summary.deltaVsBaseline < 0 }">{{ formatReturn(group.summary.deltaVsBaseline) }}</td>
                    <td>{{ formatReturn(group.summary.cost) }}</td>
                    <td>{{ group.summary.periods }} / {{ group.summary.tradeLegs }}</td>
                    <td>{{ group.summary.skippedPeriods }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>基准按每期实际净方向与总敞口持有等权市场篮子；多空两边都计成本，即使净方向为零。</p>
          </section>

          <section v-if="activeGroup" class="periods" aria-labelledby="period-detail-title">
            <div class="section-title">
              <div>
                <h3 id="period-detail-title">逐期时点、方向、敞口与成本</h3>
                <p>{{ groupLabel(activeGroup) }} · 基准 {{ activeGroup.benchmarkMethod }}</p>
              </div>
              <label>查看分组
                <select v-model="selectedGroupId">
                  <option v-for="group in detail.result.groups" :key="group.id" :value="group.id">
                    {{ groupLabel(group) }}
                  </option>
                </select>
              </label>
            </div>
            <div class="table-scroll" role="region" aria-label="逐期交易明细" tabindex="0">
              <table>
                <thead>
                  <tr><th>信号</th><th>入场</th><th>退出</th><th>策略多 / 空 / 总 / 净敞口</th><th>基准多 / 空 / 总 / 净敞口</th><th>策略毛收益</th><th>策略 / 基准成本</th><th>策略净收益</th><th>基准净收益</th><th>基准增量</th><th>缺失因子</th></tr>
                </thead>
                <tbody>
                  <tr v-for="period in activeGroup.periods" :key="period.sampleIndex">
                    <td>{{ localTime(period.signalAt) }}</td>
                    <td>{{ localTime(period.entryAt) }}</td>
                    <td>{{ localTime(period.exitAt) }}</td>
                    <td>
                      {{ formatExposure(period.longExposure) }} / {{ formatExposure(period.shortExposure) }} /
                      {{ formatExposure(period.grossExposure) }} / {{ formatExposure(period.signedExposure) }}
                    </td>
                    <td>
                      {{ formatExposure(period.benchmarkExposure.longExposure) }} / {{ formatExposure(period.benchmarkExposure.shortExposure) }} /
                      {{ formatExposure(period.benchmarkExposure.grossExposure) }} / {{ formatExposure(period.benchmarkExposure.signedExposure) }}
                    </td>
                    <td>{{ formatReturn(period.grossPnl) }}</td>
                    <td>{{ formatReturn(period.cost) }} / {{ formatReturn(period.benchmarkCost) }}</td>
                    <td :class="{ negative: period.net < 0 }">{{ formatReturn(period.net) }}</td>
                    <td :class="{ negative: period.benchmarkNet < 0 }">{{ formatReturn(period.benchmarkNet) }}</td>
                    <td :class="{ negative: period.deltaVsBaseline < 0 }">{{ formatReturn(period.deltaVsBaseline) }}</td>
                    <td>{{ period.missingFactors.length ? period.missingFactors.map(factorLabel).join('、') : '无' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <details v-if="activeGroup.skipped.length">
              <summary>跳过 {{ activeGroup.skipped.length }} 期</summary>
              <ul><li v-for="item in activeGroup.skipped" :key="`${item.signalAt}-${item.reason}`">{{ localTime(item.signalAt) }} · {{ item.reason }}</li></ul>
            </details>
          </section>
        </template>
      </section>
    </template>
  </section>
</template>

<style scoped>
.fusion-lab { display: grid; gap: 16px; min-width: 0; font-variant-numeric: tabular-nums; }
.panel { padding: 18px 20px; min-width: 0; }
.fusion-head, .section-title, .fusion-settings, .task-row { display: flex; align-items: flex-start; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
.fusion-head h2 { font-size: 20px; margin: 2px 0 6px; }
.eyebrow { margin: 0; color: var(--accent); font-size: 11px; font-weight: 700; letter-spacing: .08em; text-transform: uppercase; }
.head-actions { display: flex; gap: 8px; flex-wrap: wrap; }
.fusion-head p, .section-title p, .fusion-settings p, .key-note { margin: 4px 0 0; color: var(--muted); font-size: 12px; line-height: 1.7; }
.fusion-message { color: var(--muted); }
.fusion-settings { align-items: center; }
.fixed-rule { padding: 4px 8px; border-radius: 999px; background: var(--accent-soft); color: var(--accent-strong); font-size: 11px; }
.fusion-create fieldset { border: 1px solid var(--line); border-radius: 6px; padding: 10px 12px; margin: 14px 0 0; }
.fusion-create legend { padding: 0 4px; font-size: 12px; font-weight: 600; }
.instrument-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 190px), 1fr)); gap: 8px; }
.instrument-grid label { display: grid; grid-template-columns: auto 1fr; gap: 2px 7px; align-items: center; padding: 8px; border: 1px solid var(--line); border-radius: 5px; cursor: pointer; }
.instrument-grid input { grid-row: 1 / 3; }
.instrument-grid code { color: var(--muted); font-size: 10px; overflow-wrap: anywhere; }
.watchlist-status { flex-basis: 100%; color: var(--muted); }
.fusion-controls { display: grid; grid-template-columns: repeat(4, minmax(120px, 1fr)); gap: 10px; align-items: end; margin-top: 12px; }
.fusion-controls label, .periods label { display: grid; gap: 5px; color: var(--muted); font-size: 12px; }
.fusion-controls :is(input, select), .periods select { min-height: 38px; padding: 6px 8px; color: var(--ink); background: var(--surface); border: 1px solid var(--control-edge); border-radius: 4px; }
.key-note code { overflow-wrap: anywhere; }
[role='alert'] { color: var(--red); }
.task-list { display: grid; gap: 6px; margin-top: 12px; }
.task-row { width: 100%; align-items: center; text-align: left; border: 1px solid var(--line); border-radius: 6px; padding: 9px 11px; background: var(--surface); color: var(--ink); cursor: pointer; }
.task-row:hover, .task-row.active { border-color: var(--accent); background: var(--accent-soft); }
.task-row > span:first-child { display: grid; gap: 2px; }
.task-row small { color: var(--muted); }
.task-row b, .warning-badge, .neutral-badge { padding: 3px 8px; border-radius: 999px; font-size: 11px; }
.status-succeeded { background: color-mix(in srgb, var(--green) 16%, transparent); color: var(--green); }
.status-failed, .warning-badge { background: color-mix(in srgb, var(--red) 14%, transparent); color: var(--red); }
.status-running, .status-queued { background: var(--accent-soft); color: var(--accent); }
.neutral-badge { background: var(--paper); color: var(--muted); border: 1px solid var(--line); }
.digest, .task-error { color: var(--muted); font: 11px var(--mono); overflow-wrap: anywhere; }
.task-error { color: var(--red); }
.task-meta { display: grid; grid-template-columns: 110px minmax(0, 1fr); gap: 7px 12px; margin: 14px 0; padding: 12px 0; border-block: 1px solid var(--line); font-size: 12px; }
.task-meta dt { color: var(--muted); }
.task-meta dd { margin: 0; overflow-wrap: anywhere; }
.task-meta code { font: 11px var(--mono); }
.event-log { margin: 8px 0 14px; font-size: 12px; }
.event-log ol { margin: 8px 0 0; padding-inline-start: 22px; color: var(--muted); }
.evidence-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(150px, 100%), 1fr)); gap: 8px; margin: 16px 0; }
.evidence-grid > div { padding: 10px; background: var(--paper); border: 1px solid var(--line); border-radius: 5px; }
.evidence-grid small, .evidence-grid b { display: block; }
.evidence-grid small { color: var(--muted); font-size: 11px; }
.evidence-grid b { margin-top: 4px; font: 600 13px var(--mono); overflow-wrap: anywhere; }
.conditions { margin: 16px 0; }
.conditions dl { display: grid; grid-template-columns: 160px minmax(0, 1fr); gap: 6px 12px; margin: 8px 0 0; font-size: 12px; }
.conditions dt { color: var(--muted); }
.conditions dd { margin: 0; }
h3 { margin: 0; font-size: 15px; }
section[aria-labelledby] { margin-top: 18px; }
.table-scroll { overflow-x: auto; margin-top: 10px; }
table { width: 100%; border-collapse: collapse; font-size: 12px; }
th, td { padding: 8px; border-bottom: 1px solid var(--line); white-space: nowrap; text-align: right; }
th:first-child { text-align: left; }
tbody th small, tbody td small { display: block; color: var(--muted); font-size: 10px; font-weight: 400; }
tr.selected { background: var(--accent-soft); }
td.redundant { background: color-mix(in srgb, var(--accent) 12%, transparent); font-weight: 700; }
.negative { color: var(--red); }
.positive { color: var(--green); }
.muted { color: var(--muted); }
.periods .section-title { align-items: end; }
.periods details { margin-top: 10px; font-size: 12px; color: var(--muted); }
@media (max-width: 780px) {
  .panel { padding: 14px 12px; }
  .fusion-controls { grid-template-columns: 1fr 1fr; }
  .task-meta, .conditions dl { grid-template-columns: 1fr; }
  .task-meta dt { margin-top: 5px; }
  .fusion-controls button { grid-column: 1 / -1; }
}
</style>
