<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import api from '../utils/api'
import { createForwardValidationController } from '../utils/forwardValidation.ts'

const state = ref({
  overview: null, selected: null, sealedLookup: null, loading: false, error: '',
})
const controller = createForwardValidationController(api, next => { state.value = next })
const form = reactive({
  sessionId: '',
  lifecycleVersionId: '',
  startAt: new Date(Date.now() + 60_000).toISOString(),
  minDurationDays: 90,
  minClosedTrades: 20,
  minNetProfitUsdt: 1,
  maxTradingCostUsdt: 10,
  maxRealizedDrawdownUsdt: 10,
  maxEvidenceGapSeconds: 900,
})
const lookupResultId = ref('')

const overview = computed(() => state.value.overview)
const selected = computed(() => state.value.selected)
const sealedLookup = computed(() => state.value.sealedLookup)
const sessions = computed(() => overview.value?.eligibleSessions ?? [])
const observations = computed(() => overview.value?.observations ?? [])
const chosenSession = computed(() => sessions.value.find(item => item.sessionId === form.sessionId) ?? null)
const currentHoldingSealedPass = computed(() => (
  selected.value?.sealedResult?.passed === true && !selected.value?.passed
))

const statusNames = {
  RUNNING_HEALTHY: '运行健康',
  OBSERVING: '观察中',
  INSUFFICIENT_SAMPLE: '样本不足',
  PASSED: '当前通过',
  FAILED: '未通过',
}
const currentEvaluationNames = {
  PASSED: '当前通过',
  EVIDENCE_STALE: '证据过期/断档',
  RUNNING_HEALTHY: '运行健康、未封存',
  OBSERVING: '观察中',
  INSUFFICIENT_SAMPLE: '样本不足',
  FAILED: '未通过',
}
const healthNames = {
  HEALTHY: '健康',
  STALE: '采样过期',
  DEGRADED: '降级',
  STOPPED: '已停止',
  UNKNOWN: '未知',
  NOT_STARTED: '未开始',
}
const conclusionNames = {
  PASSED: '历史封存通过',
  FAILED: '历史封存未通过',
  INSUFFICIENT_SAMPLE: '历史封存样本不足',
}
const tripStatusNames = {
  OPEN: '仅开仓',
  PARTIALLY_CLOSED: '部分平仓',
  CLOSED: '完整闭合',
}
const executionNames = {
  OPEN: '开仓',
  CLOSE: '平仓',
  PRESTART_CLOSE: '起点前仓位平仓（排除）',
  REVERSE_OPEN: '反手开仓（未验）',
}
const exclusionNames = {
  preStart: '起点前账单',
  preStartPosition: '起点前持仓',
  preStartPendingOrder: '起点前挂单',
  preStartPositionClose: '起点前持仓平仓',
  preStartPositionPnl: '起点前平仓净额（USDT）',
  lateRecord: '迟到或基线变化记录',
  manual: '人工单',
  otherVersion: '其他策略版本',
  otherInstance: '其他策略实例',
  otherInstrument: '其他标的',
  real: '实盘记录',
  otherAccount: '其他账户',
  transfer: '资金划转',
  duplicateIgnored: '重复证据',
  ambiguousMatch: '不唯一归属',
  unattributedSettlement: '未归属结算',
  fundingUnattributed: '资金费未归属条数',
  fundingExcludedUsdt: '未归属资金费（USDT）',
  unverifiedOrder: '缺权威版本映射的订单',
  unverifiedFill: '未验证成交',
  missingFill: '缺成交的账单',
  missingBill: '缺账单的成交',
  reverseFill: '反手成交（费用未拆分）',
  multiCurrency: '非 USDT 或币种缺失',
  unclassified: '其他未知账单',
}
const exclusionRows = computed(() => selected.value
  ? Object.entries(selected.value.excluded).map(([key, value]) => ({
      key, label: exclusionNames[key] ?? key, value,
    }))
  : [])
const statusClass = status => ({
  PASSED: 'passed', FAILED: 'failed', INSUFFICIENT_SAMPLE: 'warning',
  RUNNING_HEALTHY: 'healthy', OBSERVING: 'observing',
}[status] ?? 'observing')
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
})
const stamp = value => {
  const millis = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(millis) ? clock.format(new Date(millis)) : '—'
}
const number = (value, digits = 2) => Number.isFinite(value)
  ? value.toLocaleString('zh-CN', { minimumFractionDigits: digits, maximumFractionDigits: digits })
  : '—'
const days = value => Number.isFinite(value) ? `${value.toFixed(2)} 天` : '—'
const exclusionValue = (key, value) => key.endsWith('Pnl') || key.endsWith('Usdt')
  ? number(value) : String(value)

function chooseSession() {
  if (!chosenSession.value && sessions.value[0]) form.sessionId = sessions.value[0].sessionId
  syncSelectedSession()
}
function syncSelectedSession() {
  form.lifecycleVersionId = chosenSession.value?.lifecycleVersionId ?? ''
}
async function load(observationId) {
  await controller.load(observationId)
  chooseSession()
}
async function select(observationId) {
  await controller.select(observationId)
  lookupResultId.value = state.value.selected?.sealedResult?.acceptanceId ?? ''
}
async function freeze() {
  if (!chosenSession.value?.canFreezeNewObservation) return
  await controller.freeze({
    sessionId: form.sessionId,
    lifecycleVersionId: form.lifecycleVersionId,
    startAt: form.startAt,
    minDurationDays: Number(form.minDurationDays),
    minClosedTrades: Number(form.minClosedTrades),
    minNetProfitUsdt: Number(form.minNetProfitUsdt),
    maxTradingCostUsdt: Number(form.maxTradingCostUsdt),
    maxRealizedDrawdownUsdt: Number(form.maxRealizedDrawdownUsdt),
    maxEvidenceGapSeconds: Number(form.maxEvidenceGapSeconds),
  })
}
async function sample() {
  if (selected.value) await controller.sample(selected.value.observationId)
}
async function lookupSealed() {
  const id = lookupResultId.value.trim()
  if (id) await controller.lookupSealed(id)
}
async function copyAcceptance() {
  const id = selected.value?.sealedResult?.acceptanceId
  if (id && navigator.clipboard) await navigator.clipboard.writeText(id)
}
onMounted(() => load())
</script>

<template>
  <section class="forward-validation" aria-label="前向盈利验证">
    <header>
      <div>
        <h2>前向盈利验证 <small>OKX 模拟盘 · 第 28 生命周期版本绑定</small></h2>
        <p>一笔完整闭合往返只计一个样本；部分平仓成交、同周期多笔账单不会重复增加样本。当前健康度与历史封存凭证分开显示。</p>
      </div>
      <button type="button" class="outline-action" :disabled="state.loading" @click="load(selected?.observationId)">
        {{ state.loading ? '读取中…' : '刷新' }}
      </button>
    </header>

    <p v-if="state.error" role="alert" class="notice failed">{{ state.error }}</p>
    <p v-else-if="overview && !overview.enabled" class="notice">{{ overview.message }}</p>
    <p v-else-if="overview && !overview.accountAvailable" class="notice">{{ overview.message }}</p>
    <template v-else-if="overview">
      <p class="notice">{{ overview.message }}</p>
      <div class="layout">
        <aside>
          <h3>冻结的观察</h3>
          <p v-if="!observations.length" class="empty">尚无观察。缺少起始基线、完整区间或权威归属时不会显示当前通过。</p>
          <button v-for="item in observations" :key="item.observationId" type="button" class="observation"
                  :aria-pressed="selected?.observationId === item.observationId"
                  @click="select(item.observationId)">
            <span :class="statusClass(item.status)">{{ statusNames[item.status] }}</span>
            <b>{{ item.strategy.strategyName }} · {{ item.strategy.instId }}</b>
            <small>{{ stamp(item.startAt) }} 起 · {{ item.observationId.slice(0, 8) }}</small>
            <small v-if="item.sealedResult">{{ conclusionNames[item.sealedResult.conclusion] }}</small>
          </button>

          <div class="lookup">
            <h3>按验收 ID 只读查验</h3>
            <p>该入口只发送 GET，不确认、不启动、不停止，也不发单。</p>
            <label>封存验收 ID
              <input v-model.trim="lookupResultId" type="text" aria-label="封存验收 ID">
            </label>
            <button type="button" class="primary" :disabled="state.loading || !lookupResultId" @click="lookupSealed">
              查验 28 只读凭证
            </button>
          </div>

          <form v-if="overview.freezeEnabled" @submit.prevent="freeze">
            <h3>开始前冻结标准</h3>
            <p>只创建不可变观察；版本、账户与会话来自第 28 权威绑定，前端不能手填版本归属。</p>
            <label>已绑定的策略实例
              <select v-model="form.sessionId" required @change="syncSelectedSession">
                <option v-for="session in sessions" :key="session.sessionId" :value="session.sessionId"
                        :disabled="!session.canFreezeNewObservation">
                  {{ session.strategyName }} · {{ session.instId }} · {{ session.lifecycleState }} · {{ session.bindingStatus }}
                </option>
              </select>
            </label>
            <div v-if="chosenSession" class="binding-note">
              <span>生命周期版本</span><code>{{ chosenSession.lifecycleVersionId }}</code>
              <span>策略摘要 / 绑定</span><code>{{ chosenSession.strategyDigest }} · {{ chosenSession.bindingStatus }}</code>
            </div>
            <label>观察起点（ISO，带时区）
              <input v-model.trim="form.startAt" type="text" required aria-label="观察起点">
            </label>
            <div class="fields">
              <label>最短期限（天）
                <input v-model.number="form.minDurationDays" type="number" min="90" max="3650" required>
              </label>
              <label>最少闭合往返
                <input v-model.number="form.minClosedTrades" type="number" min="20" required>
              </label>
              <label>净收益下限（USDT）
                <input v-model.number="form.minNetProfitUsdt" type="number" min="0.000001" step="0.000001" required>
              </label>
              <label>最大交易成本（USDT）
                <input v-model.number="form.maxTradingCostUsdt" type="number" min="0" step="0.000001" required>
              </label>
              <label>最大已实现回撤（USDT）
                <input v-model.number="form.maxRealizedDrawdownUsdt" type="number" min="0" step="0.000001" required>
              </label>
              <label>最大采样间隔（秒）
                <input v-model.number="form.maxEvidenceGapSeconds" type="number" min="60" max="86400" required>
              </label>
            </div>
            <button type="submit" class="primary"
                    :disabled="state.loading || !chosenSession?.canFreezeNewObservation">
              冻结观察标准
            </button>
          </form>
        </aside>

        <div v-if="selected" class="detail">
          <section class="summary">
            <div>
              <span class="status" :class="statusClass(selected.status)">{{ statusNames[selected.status] }}</span>
              <h3>{{ selected.strategy.strategyName }} · {{ selected.strategy.instId }}</h3>
              <p>{{ selected.message }}</p>
              <p v-if="selected.identityStatus === 'UNVERIFIED'" class="notice failed">
                身份未验证：旧记录缺少第 28 生命周期版本或权威摘要，不能计入通过。
              </p>
            </div>
            <dl>
              <div><dt>当前健康</dt><dd>{{ healthNames[selected.currentHealth.status] }}</dd></div>
              <div><dt>当前判定</dt><dd>{{ currentEvaluationNames[selected.currentEvaluation.status] }}</dd></div>
              <div><dt>有效观察期</dt><dd>{{ days(selected.validObservationDays) }} / {{ days(selected.requiredObservationDays) }}</dd></div>
              <div><dt>完整闭合往返</dt><dd>{{ selected.metrics.closedTradeCount }} / {{ selected.criteria.minClosedTrades }}</dd></div>
              <div><dt>USDT 成本后净额</dt><dd>{{ number(selected.metrics.netAfterCostUsdt) }} USDT</dd></div>
              <div><dt>交易成本 / 资金费</dt><dd>{{ number(selected.metrics.tradingCostsUsdt) }} / {{ number(selected.metrics.fundingPnl) }} USDT</dd></div>
              <div><dt>已实现回撤</dt><dd>{{ number(selected.metrics.realizedDrawdownUsdt) }} / {{ number(selected.criteria.maxRealizedDrawdownUsdt) }} USDT</dd></div>
              <div><dt>最近采样 / 下次到期</dt><dd>{{ selected.lastSampledAt ? stamp(selected.lastSampledAt) : '尚未采样' }} / {{ stamp(selected.sampling.nextDueAt) }}</dd></div>
            </dl>
            <button v-if="overview.samplingEnabled" type="button" class="primary" :disabled="state.loading"
                    @click="sample">记录只读采样检查点</button>
          </section>

          <p v-if="selected.passed" class="notice passed">
            当前证据健康，且历史窗口存在封存通过凭证；仍不得用该结果替代新的前向观察。
          </p>
          <p v-else-if="currentHoldingSealedPass" class="notice failed">
            历史窗口曾封存通过，但当前采样过期、账本断档或证据发生变化，当前不得显示通过。
          </p>
          <p v-else class="notice">当前不是前向通过；运行健康、历史封存结果与当前判定分别核验。</p>

          <section v-if="selected.sealedResult" class="panel sealed">
            <div class="section-title">
              <h3>封存验收凭证</h3>
              <span :class="selected.sealedResult.passed ? 'status passed' : 'status failed'">
                {{ conclusionNames[selected.sealedResult.conclusion] }}
              </span>
            </div>
            <dl class="identity">
              <div class="wide"><dt>验收 ID</dt><dd><code>{{ selected.sealedResult.acceptanceId }}</code></dd></div>
              <div><dt>窗口截止</dt><dd>{{ stamp(selected.sealedResult.windowEndAt) }}</dd></div>
              <div><dt>封存时间 / 执行者</dt><dd>{{ stamp(selected.sealedResult.sealedAt) }} · {{ selected.sealedResult.sealedBy }}</dd></div>
              <div><dt>模型版本</dt><dd>{{ selected.sealedResult.modelVersion }}</dd></div>
              <div><dt>对账结论</dt><dd>{{ selected.sealedResult.reconciliationVerdict }}</dd></div>
              <div><dt>净利 / 费用 / 资金费</dt><dd>{{ number(selected.sealedResult.netProfitUsdt) }} / {{ number(selected.sealedResult.feeUsdt) }} / {{ number(selected.sealedResult.fundingFeeUsdt) }} USDT</dd></div>
              <div><dt>闭合往返</dt><dd>{{ selected.sealedResult.closedRoundTripCount }}</dd></div>
              <div class="wide"><dt>来源摘要</dt><dd><code>{{ selected.sealedResult.sourceDigest }}</code></dd></div>
              <div class="wide"><dt>标准摘要</dt><dd><code>{{ selected.sealedResult.criteriaDigest }}</code></dd></div>
            </dl>
            <button type="button" class="outline-action" data-testid="copy-acceptance" @click="copyAcceptance">
              复制验收 ID
            </button>
          </section>
          <section v-else class="panel">
            <h3>历史验收凭证</h3>
            <p class="empty">尚未封存。只有窗口完整、证据对账通过并写入不可变凭证后才形成可查验 ID。</p>
          </section>

          <section v-if="sealedLookup" class="panel lookup-result">
            <h3>28 只读查验结果</h3>
            <p>{{ sealedLookup.message }}</p>
            <dl class="identity">
              <div class="wide"><dt>验收 ID</dt><dd><code>{{ sealedLookup.acceptance.acceptanceId }}</code></dd></div>
              <div><dt>结论</dt><dd>{{ conclusionNames[sealedLookup.acceptance.conclusion] }}</dd></div>
              <div><dt>窗口截止</dt><dd>{{ stamp(sealedLookup.acceptance.windowEndAt) }}</dd></div>
              <div><dt>生命周期版本</dt><dd><code>{{ sealedLookup.lifecycleVersionId }}</code></dd></div>
              <div><dt>策略摘要</dt><dd><code>{{ sealedLookup.strategyDigest }}</code></dd></div>
            </dl>
          </section>

          <section class="panel">
            <h3>冻结身份与标准</h3>
            <dl class="identity">
              <div><dt>环境 / 账户</dt><dd>{{ selected.environment }} · {{ selected.accountId }}</dd></div>
              <div><dt>策略实例</dt><dd><code>{{ selected.strategy.sessionId }}</code></dd></div>
              <div class="wide"><dt>28 生命周期版本</dt><dd><code>{{ selected.strategy.lifecycleVersionId }}</code></dd></div>
              <div><dt>身份状态</dt><dd>{{ selected.strategy.identityStatus }}</dd></div>
              <div><dt>绑定时间</dt><dd>{{ stamp(selected.strategy.lifecycleBoundAtMs) }}</dd></div>
              <div class="wide"><dt>策略参数摘要</dt><dd><code>{{ selected.strategy.parametersDigest }}</code></dd></div>
              <div class="wide"><dt>冻结策略摘要</dt><dd><code>{{ selected.strategy.strategyDigest }}</code></dd></div>
              <div><dt>冻结时间 / 冻结人</dt><dd>{{ stamp(selected.frozenAt) }} · {{ selected.frozenBy }}</dd></div>
              <div><dt>观察起点 / 最早期满</dt><dd>{{ stamp(selected.startAt) }} / {{ stamp(selected.requiredEndAt) }}</dd></div>
              <div><dt>证据模型</dt><dd>{{ selected.evidenceModelVersion }}</dd></div>
              <div><dt>标准摘要</dt><dd><code>{{ selected.criteria.criteriaDigest }}</code></dd></div>
            </dl>
            <p v-if="selected.requiresNewObservation" class="notice failed">
              生命周期版本或策略摘要已变化，本观察保持失败关闭；必须为新版本和新的起点另行冻结观察。
            </p>
          </section>

          <section class="panel">
            <h3>起点基线与迟到控制</h3>
            <dl class="identity">
              <div><dt>基线状态</dt><dd>{{ selected.baseline.status }}</dd></div>
              <div><dt>起点前持仓 / 挂单 / 受管订单</dt><dd>{{ selected.baseline.preStartPositionCount }} / {{ selected.baseline.preStartPendingOrderCount }} / {{ selected.baseline.preStartOrderCount }}</dd></div>
              <div><dt>基线冻结时间</dt><dd>{{ stamp(selected.baseline.frozenAt) }}</dd></div>
              <div><dt>迟到或基线变化记录</dt><dd>{{ selected.excluded.lateRecord }}</dd></div>
              <div v-if="selected.baseline.positionDigest" class="wide"><dt>持仓摘要</dt><dd><code>{{ selected.baseline.positionDigest }}</code></dd></div>
              <div v-if="selected.baseline.sourceDigest" class="wide"><dt>基线来源摘要</dt><dd><code>{{ selected.baseline.sourceDigest }}</code></dd></div>
            </dl>
          </section>

          <section v-if="selected.integrityFailures.length || selected.passFailures.length || selected.warnings.length" class="panel">
            <h3>阻断、未通过或未验原因</h3>
            <ul>
              <li v-for="reason in selected.integrityFailures" :key="`i-${reason}`">{{ reason }}</li>
              <li v-for="reason in selected.passFailures" :key="`p-${reason}`">{{ reason }}</li>
              <li v-for="reason in selected.warnings" :key="`w-${reason}`">{{ reason }}</li>
            </ul>
          </section>

          <section class="panel">
            <h3>完整闭合往返交易 · {{ selected.roundTrips.length }} 组</h3>
            <p>闭合样本按仓位周期计数，部分平仓仍留在同一组；同一平仓委托拆分多笔成交不会增加闭合笔数。</p>
            <p v-if="!selected.roundTrips.length" class="empty">尚无受管开仓证据形成的往返交易。</p>
            <div v-else class="scroll">
              <table>
                <thead><tr><th>状态</th><th>方向</th><th>开仓 / 平仓量</th><th>开仓时间</th><th>闭合时间</th><th>开仓/平仓成交</th><th>交易费 / 资金费</th><th>USDT 净额</th><th>往返 ID</th></tr></thead>
                <tbody>
                  <tr v-for="trip in selected.roundTrips" :key="trip.roundTripId">
                    <td>{{ tripStatusNames[trip.status] }}</td><td>{{ trip.direction }}</td>
                    <td>{{ number(trip.openQuantity, 4) }} / {{ number(trip.closedQuantity, 4) }}</td>
                    <td>{{ stamp(trip.openedAt) }}</td><td>{{ trip.closedAt ? stamp(trip.closedAt) : '—' }}</td>
                    <td>{{ trip.openFillCount }} / {{ trip.closeFillCount }}</td>
                    <td>{{ number(trip.fees) }} / {{ number(trip.funding) }}</td>
                    <td>{{ number(trip.net) }}</td><td><code>{{ trip.roundTripId.slice(0, 12) }}</code></td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <section class="panel">
            <h3>成交、账单与订单归属 · {{ selected.matchedTrades.length }} 条</h3>
            <p>逐条使用权威成交 ID、订单 ID、仓位方向和账单金额交叉核对；反手成交无法无歧义分摊费用时保持未验。</p>
            <p v-if="!selected.matchedTrades.length" class="empty">尚无可归属到冻结实例与生命周期版本的成交。</p>
            <div v-else class="scroll">
              <table>
                <thead><tr><th>时间</th><th>执行</th><th>买卖 / 仓位</th><th>数量</th><th>成交 ID</th><th>账单</th><th>订单</th><th>盈亏</th><th>手续费</th><th>净额</th></tr></thead>
                <tbody>
                  <tr v-for="fill in selected.matchedTrades" :key="fill.fillId">
                    <td>{{ stamp(fill.ts) }}</td><td>{{ executionNames[fill.executionKind] }}</td>
                    <td>{{ fill.side }} / {{ fill.posSide }}</td><td>{{ number(fill.size, 4) }}</td>
                    <td>{{ fill.fillId }}</td><td>{{ fill.billId }}</td>
                    <td>{{ fill.orderId || fill.clientOrderId || '—' }}</td>
                    <td>{{ number(fill.pnl) }}</td><td>{{ number(fill.fee) }}</td><td>{{ number(fill.net) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
          </section>

          <section class="panel">
            <h3>币种、费用与排除计量</h3>
            <p>验收净利仅使用明确结算为 USDT 的金额；多币种、缺失手续费币种、未归属资金费和未知账单均单独计量并阻断通过。</p>
            <div class="excluded">
              <div v-for="row in exclusionRows" :key="row.key">
                <span>{{ row.label }}</span><b>{{ exclusionValue(row.key, row.value) }}</b>
              </div>
            </div>
          </section>

          <section class="panel">
            <h3>持续采样、故障与区间完整性</h3>
            <p>有效时间要求相邻采样不超过阈值、策略持续运行、账本覆盖至采样时刻、成交分页完整，且区间内没有停止或采样故障事件。</p>
            <p>下次到期：{{ stamp(selected.sampling.nextDueAt) }}；中断 {{ selected.interruptionCount }}，重启 {{ selected.restartCount }}，采样故障 {{ selected.faultCount }}。</p>
            <p v-if="!selected.gaps.length" class="empty">当前未记录覆盖缺口；仍以基线、事件和封存状态为准。</p>
            <div v-else class="scroll">
              <table>
                <thead><tr><th>缺口开始</th><th>缺口结束</th><th>时长</th><th>原因</th></tr></thead>
                <tbody><tr v-for="gap in selected.gaps" :key="gap.from + gap.reason">
                  <td>{{ stamp(gap.from) }}</td><td>{{ stamp(gap.to) }}</td>
                  <td>{{ number(gap.durationSeconds, 0) }} 秒</td><td>{{ gap.reason }}</td>
                </tr></tbody>
              </table>
            </div>
            <details>
              <summary>采样证据 · {{ selected.samples.length }} 个检查点</summary>
              <div class="scroll">
                <table>
                  <thead><tr><th>采样时间</th><th>实例状态</th><th>账单水位</th><th>覆盖截止</th><th>成交/账单</th><th>版本</th><th>摘要</th></tr></thead>
                  <tbody><tr v-for="item in selected.samples" :key="item.sampledAt">
                    <td>{{ stamp(item.sampledAt) }}</td><td>{{ item.sessionStatus }}</td>
                    <td>{{ item.ledgerStatus }}</td><td>{{ item.ledgerCoveredTo ? stamp(item.ledgerCoveredTo) : '—' }}</td>
                    <td>{{ item.fillCount }} / {{ item.billCount }}</td>
                    <td>{{ item.versionId.slice(0, 12) }}</td><td><code>{{ item.evidenceDigest.slice(0, 12) }}</code></td>
                  </tr></tbody>
                </table>
              </div>
            </details>
          </section>
        </div>
        <div v-else class="detail empty">选择一条观察查看当前健康、历史封存凭证、起点基线与完整闭合往返。</div>
      </div>
    </template>
  </section>
</template>

<style scoped>
.forward-validation{display:grid;gap:14px;min-width:0;font-variant-numeric:tabular-nums}
header{display:flex;align-items:flex-start;justify-content:space-between;gap:14px}
h2,h3,p,dl,dd{margin:0}h2{font-size:20px}h2 small{font-size:12px;color:var(--muted);font-weight:400}
h3{font-size:15px}p,small,dt{font-size:12px;line-height:1.7;color:var(--muted)}
.notice{padding:11px 14px;border-radius:6px;background:var(--paper);border-left:3px solid var(--accent)}
.notice.passed,.status.passed{color:var(--green)}.notice.failed,.status.failed{color:var(--red)}
.layout{display:grid;grid-template-columns:minmax(250px,.76fr) minmax(0,2fr);gap:16px;align-items:start}
aside,.detail,.panel,.lookup{background:var(--surface);border:1px solid var(--line);border-radius:7px;padding:16px}
aside{display:grid;gap:12px}.detail{display:grid;gap:14px;min-width:0}.detail.empty{min-height:180px;display:grid;place-items:center}
.observation{display:grid;gap:5px;width:100%;padding:11px;text-align:left;border:1px solid var(--line);border-radius:6px;background:var(--paper);cursor:pointer}
.observation[aria-pressed=true]{border-color:var(--accent);box-shadow:inset 3px 0 var(--accent)}
.observation b{font-size:13px}.observation small{overflow-wrap:anywhere}
.status{font-size:12px;font-weight:700}.status.warning{color:#b7791f}.status.healthy{color:#24745c}.status.observing{color:var(--accent)}
form,.lookup{display:grid;gap:9px}.lookup{border-top:1px solid var(--line);border-radius:0;padding:12px 0 0}
label{display:grid;gap:4px;font-size:12px;color:var(--muted)}
input,select{width:100%;font:inherit;font-size:12px;padding:7px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink)}
.fields{display:grid;grid-template-columns:1fr 1fr;gap:8px}
button{font:inherit;font-size:12px;cursor:pointer}.primary{padding:8px 12px;border:0;border-radius:5px;background:var(--accent);color:white}
button:disabled{opacity:.55;cursor:wait}
.summary{display:grid;grid-template-columns:minmax(0,1fr) minmax(280px,1.4fr);gap:18px;align-items:start}
.summary>div{display:grid;gap:6px}.summary dl,.identity{display:grid;grid-template-columns:1fr 1fr;gap:8px 14px}
.summary dl>div,.identity>div{padding:8px;background:var(--paper);border-radius:5px;min-width:0}
.identity .wide{grid-column:1/-1}
dd{font-size:12px;margin-top:3px;overflow-wrap:anywhere;text-align:left}
code{font-family:ui-monospace,SFMono-Regular,Consolas,monospace;font-size:11px;overflow-wrap:anywhere}
.summary .primary{margin-top:12px}.excluded{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:8px;margin:10px 0}
.excluded>div{display:flex;justify-content:space-between;gap:8px;padding:8px;background:var(--paper);border-radius:5px;font-size:12px}
.scroll{overflow-x:auto;max-width:100%}table{border-collapse:collapse;width:100%;font-size:12px;white-space:nowrap}
th,td{padding:8px;border-bottom:1px solid var(--line);text-align:right}th:first-child,td:first-child{text-align:left}
thead th{color:var(--muted);font-weight:500}ul{margin:9px 0 0;padding-left:18px;font-size:12px;color:var(--red);line-height:1.7}
details{margin-top:10px}summary{cursor:pointer;font-size:13px}.empty{color:var(--muted);font-size:12px}
.panel h3{margin-bottom:8px}.section-title{display:flex;justify-content:space-between;gap:12px;align-items:center}
.binding-note{display:grid;gap:4px;padding:9px;background:var(--paper);border-radius:5px}
.binding-note span{font-size:11px;color:var(--muted)}
@media(max-width:900px){.layout,.summary{grid-template-columns:minmax(0,1fr)}.excluded{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media(max-width:560px){header{align-items:stretch;flex-direction:column}.summary dl,.identity,.fields{grid-template-columns:minmax(0,1fr)}aside,.detail,.panel{padding:12px}.excluded{grid-template-columns:minmax(0,1fr)}}
</style>
