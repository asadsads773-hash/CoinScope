<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'
import { environmentKeys, finalStateKeys, finite, incomePeriodKeys, iso, layerKeys, positive, timestamp, validRoundFiveReport } from '../../config/roundFive.js'

const props = defineProps({ offlineReport: Object })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')
const workbenchMode = ref('fixture')
const selectedEnvironment = ref('demo')
const realAuthorizationFixture = ref(false)
const environmentBlocked = ref('')
const environmentScenario = ref('defaultDemo')
const strategyPane = ref('overview')
const decisionName = ref('trade')
const enabledLayers = ref(null)
const layerSymbol = ref('BTC')
const selectedMarkerId = ref('')
const incomeMode = ref('shadow')
const incomePeriod = ref('today')
const calendarBasis = ref('natural')
const selectedCalendarDate = ref('')
const selectedCycleIndex = ref(0)
const aiView = ref('actual')
const reportType = ref('daily')
const notificationSeverity = ref('all')
const notificationScope = ref('all')
const selectedNotificationId = ref('')
const selectedRiskAction = ref('pause_open')
const selectedFinalState = ref('verifiedApplied')
const healthView = ref('actual')

const report = computed(() => {
  const value = embedded ? props.offlineReport : latest.value
  return validRoundFiveReport(value) ? value : null
})

const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})
const secondFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
})
const clock = value => {
  if (iso(value)) return timeFormatter.format(new Date(value))
  if (timestamp(value)) return secondFormatter.format(new Date(Number(value)))
  return '—'
}
const dateOnly = value => iso(value)
  ? new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date(value))
  : '—'
const amount = (value, digits = 3) => finite(value) ? value.toFixed(digits) : '—'
const signed = (value, digits = 3) => finite(value)
  ? `${value >= 0 ? '+' : ''}${value.toFixed(digits)}` : '—'
const percent = (value, digits = 2) => finite(value) ? `${value.toFixed(digits)}%` : '—'
const fraction = (value, digits = 2) => finite(value) ? `${(value * 100).toFixed(digits)}%` : '—'
const compact = value => finite(value)
  ? value.toLocaleString('zh-CN', { maximumFractionDigits: 4 }) : '—'
const bytes = value => !finite(value) ? '—' : value >= 1024 ** 3
  ? `${(value / 1024 ** 3).toFixed(1)} GiB` : `${(value / 1024 ** 2).toFixed(1)} MiB`
const duration = value => !finite(value) ? '—'
  : value >= 86400 ? `${(value / 86400).toFixed(2)} 天`
    : value >= 3600 ? `${(value / 3600).toFixed(2)} 小时`
      : value >= 60 ? `${(value / 60).toFixed(1)} 分钟`
        : `${value.toFixed(1)} 秒`
const boolName = (value, yes = '是', no = '否') => value ? yes : no
const sideName = value => value === 1 || value === 'long' ? '多'
  : value === -1 || value === 'short' ? '空' : '无方向'
const decisionNameZh = value => ({ trade: '交易', wait: '等待', reject: '拒绝' }[value] ?? value)
const environmentName = value => report.value?.q48AutoTrading.policies[value]?.label
  ?? ({ shadow: '影子观察', demo: 'OKX 模拟盘', real: 'OKX 实盘' }[value] ?? value)
const layerName = key => report.value?.q51ChartLayers.matrix.layers.find(item => item.key === key)?.label ?? key
const statusName = value => ({
  HEALTHY: '正常', DEGRADED: '降级', STALE: '已过期', DOWN: '故障', UNKNOWN: '未知',
  open: '未解决', resolved: '已解决',
})[value] ?? value
const severityName = value => ({ emergency: '紧急', important: '重要', normal: '普通', all: '全部' }[value] ?? value)
const modeName = value => ({ backtest: '回测', shadow: '影子', demo: '模拟盘', live: '实盘' }[value] ?? value)
const reportTitle = value => ({
  daily: '日报', weekly: '周报', noTrade: '无交易日夹具', completeWeekly: '完整复核周报夹具',
}[value] ?? value)
const panelReason = value => ({
  no_live_probe_in_offline_runner: '离线运行器未执行实时探针',
  exchange_account_not_verified: '真实交易所账户未核验',
  ai_preview_only_no_actual_ai_task: '仅 Agent 预览，无实际 AI 任务',
  exchange_positions_not_verified: '交易所持仓未核验',
  exchange_orders_not_verified: '交易所活动订单未核验',
  exchange_fills_not_verified: '交易所成交未核验',
  runtime_risk_events_not_verified: '运行期风控事件未核验',
  scheduler_daemon_not_running: '调度守护进程未运行',
})[value] ?? value

const envPolicy = computed(() => report.value?.q48AutoTrading.policies[selectedEnvironment.value] ?? null)
const envScenario = computed(() => report.value?.q48AutoTrading.switchScenarios.find(item => item.name === environmentScenario.value) ?? null)
function chooseEnvironment(key) {
  if (!report.value || !environmentKeys.includes(key)) return
  if (key === 'real' && !realAuthorizationFixture.value) {
    environmentBlocked.value = 'real_independent_authorization_required'
    environmentScenario.value = 'demoToRealWithoutAuthorization'
    return
  }
  selectedEnvironment.value = key
  environmentBlocked.value = ''
  environmentScenario.value = key === 'real' ? 'demoToRealWithIndependentAuthorization'
    : key === 'shadow' ? 'demoToShadow' : 'defaultDemo'
}
function toggleRealFixture(event) {
  realAuthorizationFixture.value = Boolean(event.target.checked)
  environmentBlocked.value = ''
}
function changeNotificationScope(event) {
  notificationScope.value = event.target.value
  selectedNotificationId.value = ''
}

const selectedDecision = computed(() => report.value?.q50DecisionTrace.decisionFixtures
  .find(item => item.name === decisionName.value) ?? null)

const layers = computed(() => report.value?.q51ChartLayers.matrix.layers ?? [])
const activeLayerKeys = computed(() => enabledLayers.value ?? report.value?.q51ChartLayers.defaultEnabledLayers ?? [])
const activeLayerSet = computed(() => new Set(activeLayerKeys.value))
const markerSymbols = computed(() => [...new Set(layers.value.flatMap(layer => layer.markers.map(marker => marker.symbol)))])
const activeLayerSymbol = computed(() => markerSymbols.value.includes(layerSymbol.value)
  ? layerSymbol.value : markerSymbols.value[0] ?? '')
const visibleMarkers = computed(() => layers.value
  .filter(layer => activeLayerSet.value.has(layer.key))
  .flatMap(layer => layer.markers)
  .filter(marker => marker.symbol === activeLayerSymbol.value))
const selectedMarker = computed(() => {
  const found = layers.value.flatMap(layer => layer.markers).find(marker => marker.id === selectedMarkerId.value)
  if (found && activeLayerSet.value.has(found.layer) && found.symbol === activeLayerSymbol.value) return found
  return visibleMarkers.value[0] ?? null
})
const markerPlot = computed(() => {
  const markers = visibleMarkers.value.filter(marker => positive(marker.price))
  if (!markers.length) return { width: 760, height: 250, points: [], minPrice: 0, maxPrice: 0, start: 0, end: 0 }
  const prices = markers.map(marker => marker.price)
  const times = markers.map(marker => Date.parse(marker.atUtc))
  const minPrice = Math.min(...prices), maxPrice = Math.max(...prices)
  const start = Math.min(...times), end = Math.max(...times)
  const priceSpan = maxPrice - minPrice || 1
  const timeSpan = end - start || 1
  return {
    width: 760, height: 250, minPrice, maxPrice, start, end,
    points: markers.map(marker => {
      const x = times.length === 1 ? 380 : 52 + 660 * ((Date.parse(marker.atUtc) - start) / timeSpan)
      const y = 26 + 178 * ((maxPrice - marker.price) / priceSpan)
      return {
        ...marker, x: Math.round(x * 10) / 10, y: Math.round(y * 10) / 10,
        labelY: Math.max(16, Math.round(y) - 11),
        shortLabel: layerName(marker.layer),
      }
    }),
  }
})
function toggleLayer(key) {
  if (!report.value || !layerKeys.includes(key)) return
  const next = new Set(activeLayerKeys.value)
  if (next.has(key)) next.delete(key)
  else next.add(key)
  enabledLayers.value = layerKeys.filter(item => next.has(item))
}
function restoreLayers() {
  enabledLayers.value = report.value ? [...report.value.q51ChartLayers.defaultEnabledLayers] : []
}
function selectMarker(id) {
  selectedMarkerId.value = id
}

const incomeModes = computed(() => Object.entries(report.value?.q52IncomeCenter.modes ?? {}))
const incomeSelectedMode = computed(() => report.value?.q52IncomeCenter.modes[incomeMode.value] ?? null)
const selectedIncomePeriod = computed(() => report.value?.q52IncomeCenter.fixture.periods[incomePeriod.value] ?? null)
const selectedIncomeAttribution = computed(() => report.value?.q52IncomeCenter.fixture.periodAttribution[incomePeriod.value]
  ?? report.value?.q52IncomeCenter.fixture.attribution ?? null)
const selectedCalendarDay = computed(() => {
  const calendar = report.value?.q52IncomeCenter.fixture.calendar ?? []
  return calendar.find(day => day.beijingDate === selectedCalendarDate.value) ?? calendar.at(-1) ?? null
})
const selectedSettlementCycle = computed(() => report.value?.q52IncomeCenter.fixture.settlementCycles[selectedCycleIndex.value]
  ?? report.value?.q52IncomeCenter.fixture.settlementCycles[0] ?? null)

const cachedResearchTask = computed(() => report.value?.q53AiResearch.cachedDeterministicResearchTask ?? null)
const fixtureResearchTask = computed(() => report.value?.q53AiResearch.taskLedgerFixture ?? null)

const selectedReport = computed(() => {
  const section = report.value?.q54OperatingReports
  if (!section) return null
  return {
    daily: section.dailyReportFixture, weekly: section.weeklyReportFixture,
    noTrade: section.noTradeReportFixture, completeWeekly: section.weeklyProfitabilityCompleteFixture,
  }[reportType.value]
})

const notificationRecords = computed(() => report.value?.q55Notifications.snapshot.records ?? [])
const notificationScopes = computed(() => ['all', ...new Set(notificationRecords.value.map(record => record.scope))])
const visibleNotifications = computed(() => notificationRecords.value.filter(record =>
  (notificationSeverity.value === 'all' || record.severity === notificationSeverity.value) &&
  (notificationScope.value === 'all' || record.scope === notificationScope.value)))
const selectedNotification = computed(() => {
  const found = visibleNotifications.value.find(record => record.id === selectedNotificationId.value)
  return found ?? visibleNotifications.value[0] ?? null
})

const riskMatrixAction = computed(() => report.value?.q56RiskControls.actionMatrix.actions
  .find(item => item.action === selectedRiskAction.value) ?? null)
const riskPreview = computed(() => report.value?.q56RiskControls.previewFixtures[selectedRiskAction.value] ?? null)
const riskConfirmation = computed(() => report.value?.q56RiskControls.confirmationFixtures[selectedRiskAction.value] ?? null)
const selectedFinalFixture = computed(() => report.value?.q56RiskControls.finalStateFixtures[selectedFinalState.value] ?? null)

const healthSnapshot = computed(() => {
  if (!report.value) return null
  const section = report.value.q57ServerHealth
  if (healthView.value === 'actual') return section.actualSnapshot
  return section.healthFixtures[healthView.value] ?? section.actualSnapshot
})
const healthFixtures = computed(() => report.value
  ? Object.entries(report.value.q57ServerHealth.healthFixtures) : [])

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-five', {
      signal: controller.signal, timeout: 12000,
    })
    if (controller.signal.aborted) return
    if (!validRoundFiveReport(data)) throw new Error()
    latest.value = data
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    error.value = [401, 403].includes(status) ? '当前账户无权查看第五轮工作台与运营报告。' :
      [404, 503].includes(status) ? '第五轮结果暂不可用，请检查本机报告和登录服务。' :
        '第五轮结果读取失败或校验未通过。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-five" aria-label="V12 第五轮工作台与运营">
    <header>
      <h2>工作台与运营中心 <small>V12 · 第五轮</small></h2>
      <span class="badge">本地离线 · 0 网络调用 · 0 风险执行</span>
      <small v-if="report" class="stamp">
        报告时点 {{ clock(report.data.reportAsOf) }} 北京时间
      </small>
      <button v-if="!embedded" type="button" class="outline-action" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>

    <p v-if="error || (embedded && !report)" role="alert" class="panel block loss">
      {{ error || '此离线报告未通过校验，无法展示。' }}
    </p>
    <p v-else-if="loading && !report" role="status" class="panel block">正在读取第五轮报告…</p>

    <template v-if="report">
      <section class="console" aria-label="第五轮结论总览">
        <div class="console-lead">
          <small>真实运营核验</small>
          <strong>未核验</strong>
          <span>liveOperationalVerified = {{ report.summary.liveOperationalVerified }}</span>
        </div>
        <div class="console-decision">
          <span class="q">SUMMARY · {{ report.schemaVersion }}</span>
          <h3>{{ report.summary.decision }}</h3>
          <p>12 个离线夹具覆盖 Q47–Q58 展示与失败关闭合同，不构成生产运行、通知送达或实盘执行证据。</p>
        </div>
        <dl class="console-metrics">
          <div><dt>当前数据 / 首页UI / 夹具</dt><dd>{{ report.summary.keyResults.workbenchCurrentDataAvailablePanels }} / {{ report.summary.keyResults.workbenchCurrentUiPresentPanels }} / {{ report.summary.keyResults.workbenchFixturePanelCount }}</dd></div>
          <div><dt>实际 AI 任务 / 调用</dt><dd>{{ report.summary.keyResults.actualAiTaskCount }} / {{ report.summary.keyResults.aiReportedCalls }}</dd></div>
          <div><dt>消息策略夹具</dt><dd>{{ report.summary.keyResults.notificationSeverityCount }} 类</dd></div>
          <div><dt>风险动作预览</dt><dd>{{ report.summary.keyResults.riskPreviewCount }} 个</dd></div>
          <div><dt>模型执行 / 网络调用</dt><dd>{{ report.summary.keyResults.modelExecutionCount }} / {{ report.summary.keyResults.networkCallCount }}</dd></div>
          <div><dt>健康实际状态</dt><dd class="warn-text">{{ statusName(report.q57ServerHealth.actualSnapshot.overallStatus) }}</dd></div>
        </dl>
        <p class="console-foot">
          <span>ID {{ report.id }}</span>
          <span>schema {{ report.schemaVersion }}</span>
          <span>mode {{ report.mode }}</span>
          <span>permissions 全部 false</span>
          <span>promotion {{ report.promotion }}</span>
        </p>
      </section>

      <section class="boundary-banner" role="note" aria-label="离线证据与真实运营边界">
        <div>
          <span class="flag">OFFLINE</span>
          <strong>夹具验证合同，真实运营仍为未核验</strong>
        </div>
        <p>所有订单、消息投递、风险动作和健康检查均为本地模型或快照。页面只读，外部渠道未授权，八项环境权限全部保持 false。</p>
        <div class="boundary-grid">
          <span>networkAccessAttempted = {{ report.data.networkAccessAttempted }}</span>
          <span>liveTradingAttempted = {{ report.data.liveTradingAttempted }}</span>
          <span>databaseAccessAttempted = {{ report.data.databaseAccessAttempted }}</span>
          <span>serverAccessAttempted = {{ report.data.serverAccessAttempted }}</span>
          <span>offlineFixturesAreLiveEvidence = {{ report.summary.offlineFixturesAreLiveEvidence }}</span>
          <span>operationalCompliance = {{ report.summary.operationalCompliance }}</span>
        </div>
      </section>

      <nav class="qnav" aria-label="第五轮 Q47 至 Q58 章节">
        <a href="#q47">Q47 工作台</a><a href="#q48">Q48 自动交易</a>
        <a href="#q49">Q49 策略详情</a><a href="#q50">Q50 决策解释</a>
        <a href="#q51">Q51 图层</a><a href="#q52">Q52 收益</a>
        <a href="#q53">Q53 AI 研究</a><a href="#q54">Q54 报告</a>
        <a href="#q55">Q55 通知</a><a href="#q56">Q56 风控</a>
        <a href="#q57">Q57 健康</a><a href="#q58">Q58 视觉</a>
      </nav>

      <section id="q47" class="panel block" aria-label="Q47 统一交易工作台">
        <div class="section-head">
          <div><span class="q">Q47</span><h3>统一交易工作台 · 当前态与夹具完整态严格分离</h3></div>
          <span class="status-pill warn">真实运营状态未核验</span>
        </div>
        <div class="coverage-strip">
          <div><small>当前缓存数据可生成</small><b>{{ report.q47Workbench.currentDataAvailability.availableCount }} / {{ report.q47Workbench.currentDataAvailability.panelCount }}</b><span>仅表示数据模型可填充，不代表现有首页已展示</span></div>
          <div><small>当前首页 UI 实际呈现</small><b>{{ report.q47Workbench.currentUiSummary.presentPanelCount }} / 12</b><span>完整 {{ report.q47Workbench.currentUiSummary.completePanelCount }} 个 · 当前离线快照不计线上完整度</span></div>
          <div><small>离线夹具覆盖</small><b>{{ report.q47Workbench.fixtureCoverage.availableCount }} / {{ report.q47Workbench.fixtureCoverage.panelCount }}</b><span>缓存年龄 {{ duration(report.q47Workbench.cachedEvidence.dataAgeSecondsAtReport) }} · 最新 4H {{ clock(report.q47Workbench.cachedEvidence.latest4HCloseUtc) }}</span></div>
        </div>
        <div class="segmented" role="group" aria-label="Q47 工作台证据视图">
          <button type="button" :aria-pressed="workbenchMode === 'actual'" @click="workbenchMode = 'actual'">当前真实可用项</button>
          <button type="button" :aria-pressed="workbenchMode === 'fixture'" @click="workbenchMode = 'fixture'">确定性离线夹具</button>
        </div>
        <template v-if="workbenchMode === 'actual'">
          <div class="scroll">
            <table>
              <thead><tr><th>面板</th><th>当前缓存数据</th><th>首页 UI</th><th>来源 / 完整度</th><th>缺口或原因</th></tr></thead>
              <tbody>
                <tr v-for="panel in report.q47Workbench.currentDataAvailability.panels" :key="panel.key">
                  <th>{{ panel.label }}</th>
                  <td><span :class="['tag', panel.available ? 'ok' : 'warning']">{{ panel.available ? '可用' : '未知' }}</span></td>
                  <td><span :class="['tag', report.q47Workbench.currentUiDisplay.find(item => item.key === panel.key)?.present ? 'warning' : 'bad']">{{ report.q47Workbench.currentUiDisplay.find(item => item.key === panel.key)?.present ? '部分呈现' : '未呈现' }}</span></td>
                  <td class="reason-cell">{{ report.q47Workbench.currentUiDisplay.find(item => item.key === panel.key)?.source }}<br><small>{{ report.q47Workbench.currentUiDisplay.find(item => item.key === panel.key)?.completeness }}</small></td>
                  <td class="reason-cell">{{ report.q47Workbench.currentUiDisplay.find(item => item.key === panel.key)?.gap || (panel.reason ? panelReason(panel.reason) : '当前快照或本地报告可用') }}<small v-if="panel.reason" class="block-note">{{ panelReason(panel.reason) }} · {{ panel.reason }}</small></td>
                </tr>
              </tbody>
            </table>
          </div>
          <p class="local-banner">{{ report.q47Workbench.currentAvailabilityMeaning }}</p>
        </template>
        <template v-else>
          <p class="local-banner">确定性完整态夹具 · 不是实盘账户、真实订单或当前服务器状态。账户金额和订单仅用于验证界面字段。</p>
          <div class="metric-grid dense">
            <article><small>夹具环境</small><strong>{{ environmentName(report.q47Workbench.fixtureState.environment.active) }}</strong><span>default = {{ report.q47Workbench.fixtureState.environment.default }}</span></article>
            <article><small>账户权益</small><strong>{{ amount(report.q47Workbench.fixtureState.account.equityUsdt, 2) }}</strong><span>本金 {{ amount(report.q47Workbench.fixtureState.account.actualPrincipalUsdt, 2) }} USDT</span></article>
            <article><small>今日 / 累计净收益</small><strong>{{ signed(report.q47Workbench.fixtureState.account.todayNetPnlUsdt, 2) }}</strong><span>累计 {{ signed(report.q47Workbench.fixtureState.account.cumulativeNetPnlUsdt, 2) }} USDT</span></article>
            <article><small>当前回撤</small><strong>{{ amount(report.q47Workbench.fixtureState.account.currentDrawdownUsdt, 2) }}</strong><span>主策略 {{ report.q47Workbench.fixtureState.strategyEvidence.primaryStrategy }}</span></article>
          </div>
          <div class="subhead"><div><span class="q">Q47</span><h4>四市场状态、证据、成本与等待条件</h4></div><span class="note">市场计划数 {{ report.q47Workbench.cachedEvidence.marketPlanCount }}</span></div>
          <div class="scroll">
            <table>
              <thead><tr><th>市场</th><th>方向</th><th>趋势 / 波动</th><th>形态</th><th>成本闸门</th><th>风险预算</th><th>等待理由</th></tr></thead>
              <tbody>
                <tr v-for="market in report.q47Workbench.fixtureState.markets" :key="market.symbol">
                  <th>{{ market.symbol }} <small>{{ clock(market.asOfUtc) }}</small></th>
                  <td>{{ sideName(market.side) }} <small :class="market.sideNumeric > 0 ? 'gain' : market.sideNumeric < 0 ? 'loss' : ''">{{ signed(market.score, 2) }}</small></td>
                  <td>{{ market.trend }} / {{ market.volatility }}</td>
                  <td>{{ market.pattern }}</td>
                  <td><span :class="['tag', market.costGatePass ? 'ok' : 'bad']">{{ market.costGatePass ? '通过' : '拒绝' }}</span></td>
                  <td>单笔 {{ amount(report.q47Workbench.fixtureState.strategyEvidence.riskBudget.singleTradeUsdt, 2) }}<br><small>组合 {{ amount(report.q47Workbench.fixtureState.strategyEvidence.riskBudget.portfolioUsdt, 2) }} · 已用未知</small></td>
                  <td class="reason-cell">{{ report.q47Workbench.fixtureState.waitReason.perMarket.find(item => item.symbol === market.symbol)?.reason || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="two-col">
            <article class="trace-card">
              <h4>主策略与多空证据</h4>
              <dl class="kv">
                <dt>主策略</dt><dd>{{ report.q47Workbench.fixtureState.strategyEvidence.primaryStrategy }}</dd>
                <dt>多头证据</dt><dd>{{ report.q47Workbench.fixtureState.strategyEvidence.longEvidence }}</dd>
                <dt>空头证据</dt><dd>{{ report.q47Workbench.fixtureState.strategyEvidence.shortEvidence }}</dd>
                <dt>交易成本</dt><dd>{{ report.q47Workbench.fixtureState.strategyEvidence.tradeCost }}</dd>
                <dt>等待摘要</dt><dd>{{ report.q47Workbench.fixtureState.waitReason.summary }}</dd>
                <dt>AI 辅助</dt><dd>不可用 · {{ report.q47Workbench.fixtureState.waitReason.aiAnalysis.reason }}</dd>
              </dl>
            </article>
            <article class="trace-card">
              <h4>持仓、订单、成交与风控事件</h4>
              <p v-for="position in report.q47Workbench.fixtureState.positions" :key="position.positionId">持仓 · {{ position.symbol }} {{ sideName(position.side) }} {{ position.contracts }} 张 · 入场 {{ amount(position.entryPrice, 2) }}</p>
              <p v-for="order in report.q47Workbench.fixtureState.orders" :key="order.orderId">活动订单 · {{ order.symbol }} {{ order.purpose }} {{ order.status }} · {{ order.quantity }} 张</p>
              <p v-for="fill in report.q47Workbench.fixtureState.fills" :key="fill.fillId">成交 · {{ fill.symbol }} {{ fill.quantity }} 张 @ {{ amount(fill.price, 2) }}</p>
              <p v-for="event in report.q47Workbench.fixtureState.riskEvents" :key="event.eventId">风控 · {{ event.level }} · {{ event.reason }}</p>
              <p>研究状态 · 调度未运行 · AI 调用 {{ report.q47Workbench.fixtureState.researchStatus.aiCalls }}</p>
            </article>
          </div>
          <div class="subhead"><div><span class="q">Q47</span><h4>最近决策 · {{ report.q47Workbench.fixtureState.decisions.length }} 项</h4></div></div>
          <div class="scroll compact-table">
            <table>
              <thead><tr><th>市场</th><th>动作</th><th>原因</th><th>来源</th></tr></thead>
              <tbody>
                <tr v-for="decision in report.q47Workbench.fixtureState.decisions" :key="decision.decisionId">
                  <th>{{ decision.symbol }}</th><td>{{ decision.action }}</td>
                  <td class="reason-cell">{{ decision.reasons.join(' · ') }}</td>
                  <td class="reason-cell mono">{{ decision.provenance }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
      </section>

      <section id="q48" class="panel block" aria-label="Q48 一个自动交易模块">
        <div class="section-head">
          <div><span class="q">Q48</span><h3>自动交易模块 · 三环境只切换视图，永不自动启动</h3></div>
          <span class="status-pill ok">状态机夹具通过</span>
        </div>
        <div class="environment-switch" role="group" aria-label="自动交易环境切换">
          <button v-for="key in report.q48AutoTrading.environmentOrder" :key="key" type="button"
                  :class="['env-button', key, { selected: selectedEnvironment === key }]"
                  :aria-pressed="selectedEnvironment === key" @click="chooseEnvironment(key)">
            <span>{{ environmentName(key) }}</span>
            <small>{{ key === 'shadow' ? '只读公开行情' : key === 'demo' ? '默认 · 模拟订单' : '真实资金 · 独立授权' }}</small>
          </button>
        </div>
        <label class="check-line">
          <input :checked="realAuthorizationFixture" type="checkbox" @change="toggleRealFixture" />
          <span>使用“独立授权”夹具允许预览实盘视图。此操作只切换本页只读展示，不启动、不停止、不发送任何订单。</span>
        </label>
        <p v-if="environmentBlocked" class="warning-line" role="status">实盘切换被阻断 · {{ environmentBlocked }}。策略与账户状态保持不变。</p>
        <div class="three-col">
          <article class="trace-card" v-if="envPolicy">
            <span class="tag" :class="selectedEnvironment === 'real' ? 'bad' : 'ok'">{{ envPolicy.environment }}</span>
            <h4>{{ envPolicy.label }}</h4>
            <dl class="kv">
              <dt>账户命名空间</dt><dd class="mono">{{ envPolicy.accountNamespace }}</dd>
              <dt>账本命名空间</dt><dd class="mono">{{ envPolicy.ledgerNamespace }}</dd>
              <dt>风险命名空间</dt><dd class="mono">{{ envPolicy.riskNamespace }}</dd>
              <dt>独立授权</dt><dd>{{ boolName(envPolicy.requiresIndependentAuthorization, '是', '否') }}</dd>
              <dt>订单权限</dt><dd>影子 {{ boolName(envPolicy.shadowOrders) }} · 模拟 {{ boolName(envPolicy.demoOrders) }} · 实盘 {{ boolName(envPolicy.realOrders) }}</dd>
            </dl>
          </article>
          <article class="trace-card">
            <h4>切换结果预览</h4>
            <dl class="kv" v-if="envScenario">
              <dt>场景</dt><dd class="mono">{{ envScenario.name }}</dd>
              <dt>请求 → 生效</dt><dd>{{ envScenario.decision.requestedEnvironment }} → {{ envScenario.decision.activeEnvironment }}</dd>
              <dt>允许切换</dt><dd>{{ boolName(envScenario.decision.allowed) }}</dd>
              <dt>自动启动 / 停止</dt><dd>{{ boolName(envScenario.decision.autoStarted) }} / {{ boolName(envScenario.decision.autoStopped) }}</dd>
              <dt>运行实例</dt><dd>{{ envScenario.decision.sessionIdsAfter.join(' · ') }}</dd>
            </dl>
            <p>启动策略必须另行授权和确认。本报告不提供启动按钮，环境切换不会创建、停止或迁移策略实例。</p>
          </article>
          <article class="trace-card">
            <h4>隔离与缓存证据</h4>
            <p>账户、资金、订单、权限、风险、账本均按 <b>{{ report.q48AutoTrading.isolation.accounts.join(' / ') }}</b> 隔离。</p>
            <p>影子可向交易所下单 · {{ report.q48AutoTrading.isolation.shadowCanSendExchangeOrders }}</p>
            <p>模拟盘可发送真实订单 · {{ report.q48AutoTrading.isolation.demoCanSendRealOrders }}</p>
            <p>本地快照活动 · {{ report.q48AutoTrading.cachedRuntimeEvidence.localSnapshotActive }} · {{ clock(report.q48AutoTrading.cachedRuntimeEvidence.localSnapshotAtUtc) }}</p>
            <button type="button" class="outline-action" disabled>启动策略（离线报告禁用）</button>
          </article>
        </div>
        <details class="fold">
          <summary>六个切换场景与失败关闭夹具</summary>
          <div class="scroll">
            <table>
              <thead><tr><th>场景</th><th>请求</th><th>生效</th><th>允许</th><th>自动启动</th><th>实例不变</th><th>原因</th></tr></thead>
              <tbody>
                <tr v-for="scenario in report.q48AutoTrading.switchScenarios" :key="scenario.name">
                  <th>{{ scenario.name }}</th><td>{{ scenario.decision.requestedEnvironment }}</td>
                  <td>{{ scenario.decision.activeEnvironment }}</td><td>{{ boolName(scenario.decision.allowed) }}</td>
                  <td>{{ boolName(scenario.decision.autoStarted) }}</td>
                  <td>{{ boolName(JSON.stringify(scenario.decision.sessionIdsBefore) === JSON.stringify(scenario.decision.sessionIdsAfter)) }}</td>
                  <td class="reason-cell">{{ scenario.decision.reasons.join(' · ') || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>

      <section id="q49" class="panel block" aria-label="Q49 统一策略详情">
        <div class="section-head">
          <div><span class="q">Q49</span><h3>统一策略详情 · 版本、证据与订单溯源夹具</h3></div>
          <span class="status-pill warn">真实订单版本快照未实现</span>
        </div>
        <div class="segmented" role="group" aria-label="Q49 策略详情页签">
          <button type="button" :aria-pressed="strategyPane === 'overview'" @click="strategyPane = 'overview'">策略与表现</button>
          <button type="button" :aria-pressed="strategyPane === 'order'" @click="strategyPane = 'order'">订单溯源</button>
          <button type="button" :aria-pressed="strategyPane === 'evidence'" @click="strategyPane = 'evidence'">证据与篡改拒绝</button>
        </div>
        <template v-if="strategyPane === 'overview'">
          <div class="strategy-head">
            <div><span class="tag warning">离线版本合同</span><h4>{{ report.q49StrategyDetail.cachedStrategy.name }}</h4><code>{{ report.q49StrategyDetail.cachedStrategy.strategyId }} · {{ report.q49StrategyDetail.cachedStrategy.version }}</code></div>
            <span>正式晋级 {{ boolName(report.q49StrategyDetail.cachedStrategy.promotionRecord.approved) }} · 最高阶段 {{ report.q49StrategyDetail.cachedStrategy.promotionRecord.highestStage ?? '无' }}</span>
          </div>
          <p>{{ report.q49StrategyDetail.cachedStrategy.mechanism }}</p>
          <div class="two-col">
            <article class="trace-card">
              <h4>定义、因子与规则</h4>
              <dl class="kv">
                <dt>品种 / 周期</dt><dd>{{ report.q49StrategyDetail.cachedStrategy.products.join(' · ') }} / {{ report.q49StrategyDetail.cachedStrategy.timeframes.join(' · ') }}</dd>
                <dt>因子</dt><dd>{{ report.q49StrategyDetail.cachedStrategy.factors.join(' · ') }}</dd>
                <dt>入场规则</dt><dd>{{ report.q49StrategyDetail.cachedStrategy.entryRules.join(' ') }}</dd>
                <dt>退出规则</dt><dd>{{ report.q49StrategyDetail.cachedStrategy.exitRules.join(' ') }}</dd>
                <dt>失效条件</dt><dd>{{ report.q49StrategyDetail.cachedStrategy.invalidationConditions.join(' · ') }}</dd>
                <dt>定义摘要</dt><dd class="digest">{{ report.q49StrategyDetail.cachedStrategy.definitionDigest }}</dd>
                <dt>证据摘要</dt><dd class="digest">{{ report.q49StrategyDetail.cachedStrategy.evidenceDigest }}</dd>
              </dl>
            </article>
            <article class="trace-card">
              <h4>成本后表现与淘汰记录</h4>
              <dl class="kv">
                <dt>训练净额 / 交易</dt><dd>{{ signed(report.q49StrategyDetail.cachedStrategy.backtest.trainNetUsdt) }} USDT / {{ report.q49StrategyDetail.cachedStrategy.backtest.trainTrades }} 笔</dd>
                <dt>压力净额 / 交易</dt><dd>{{ signed(report.q49StrategyDetail.cachedStrategy.backtest.stressNetUsdt) }} USDT / {{ report.q49StrategyDetail.cachedStrategy.backtest.stressTrades }} 笔</dd>
                <dt>内部验证净额</dt><dd>{{ signed(report.q49StrategyDetail.cachedStrategy.outOfSample.testNetUsdt) }} USDT · {{ report.q49StrategyDetail.cachedStrategy.outOfSample.grade }}</dd>
                <dt>独立样本外</dt><dd>{{ boolName(report.q49StrategyDetail.cachedStrategy.outOfSample.independentOutOfSample) }} · {{ report.q49StrategyDetail.cachedStrategy.outOfSample.kind }}</dd>
                <dt>最大压力回撤</dt><dd>{{ fraction(report.q49StrategyDetail.cachedStrategy.drawdown.stressFraction) }}</dd>
                <dt>淘汰原因</dt><dd>{{ report.q49StrategyDetail.cachedStrategy.eliminationRecords[0].reason }}</dd>
                <dt>影子 / 模拟 / 实盘</dt><dd>未核验 / 未核验 / 未核验</dd>
              </dl>
            </article>
          </div>
          <p class="local-banner">{{ report.q49StrategyDetail.productionGap }}</p>
        </template>
        <template v-else-if="strategyPane === 'order'">
          <div class="two-col">
            <article class="trace-card">
              <h4>夹具订单快照</h4>
              <dl class="kv">
                <dt>订单</dt><dd class="mono">{{ report.q49StrategyDetail.orderTraceFixture.order.orderId }}</dd>
                <dt>环境 / 侧</dt><dd>{{ report.q49StrategyDetail.orderTraceFixture.order.payload.environment }} / {{ sideName(report.q49StrategyDetail.orderTraceFixture.order.payload.side) }}</dd>
                <dt>品种 / 数量</dt><dd>{{ report.q49StrategyDetail.orderTraceFixture.order.payload.symbol }} / {{ report.q49StrategyDetail.orderTraceFixture.order.payload.quantity }}</dd>
                <dt>触发 / 止损</dt><dd>{{ amount(report.q49StrategyDetail.orderTraceFixture.order.payload.trigger, 2) }} / {{ amount(report.q49StrategyDetail.orderTraceFixture.order.payload.stop, 2) }}</dd>
                <dt>目标</dt><dd>{{ report.q49StrategyDetail.orderTraceFixture.order.payload.targets.map(value => amount(value, 2)).join(' / ') }}</dd>
                <dt>创建时间</dt><dd>{{ clock(report.q49StrategyDetail.orderTraceFixture.order.createdAt) }}</dd>
              </dl>
            </article>
            <article class="trace-card">
              <h4>版本与证据追溯</h4>
              <dl class="kv">
                <dt>策略 / 版本</dt><dd>{{ report.q49StrategyDetail.orderTraceFixture.trace.strategyId }} · {{ report.q49StrategyDetail.orderTraceFixture.trace.version }}</dd>
                <dt>可追溯</dt><dd><span class="tag ok">{{ report.q49StrategyDetail.orderTraceFixture.trace.traceable }}</span></dd>
                <dt>版本指纹</dt><dd class="digest">{{ report.q49StrategyDetail.orderTraceFixture.trace.versionFingerprint }}</dd>
                <dt>载荷摘要</dt><dd class="digest">{{ report.q49StrategyDetail.orderTraceFixture.trace.payloadDigest }}</dd>
                <dt>证据引用</dt><dd class="digest">{{ report.q49StrategyDetail.orderTraceFixture.trace.evidenceRefs.join('\n') }}</dd>
              </dl>
            </article>
          </div>
          <button type="button" class="outline-action" @click="strategyPane = 'evidence'">查看证据点击回看 {{ report.q49StrategyDetail.orderTraceFixture.clickbackTarget }}</button>
        </template>
        <template v-else>
          <p class="local-banner">确定性订单夹具 · 不是已发送或已成交订单。点击回看目标为 {{ report.q49StrategyDetail.orderTraceFixture.clickbackTarget }}。</p>
          <div class="three-col">
            <article class="trace-card bad-card" v-for="item in report.q49StrategyDetail.invalidTraceFixtures" :key="item.name">
              <span class="tag bad">已拒绝</span><h4>{{ item.name }}</h4><p>{{ item.reason }}</p>
            </article>
          </div>
          <div class="chips">
            <span>定义随版本变化 {{ boolName(report.q49StrategyDetail.versionSensitivity.definitionDigestChangesWithVersion) }}</span>
            <span>证据摘要随证据变化 {{ boolName(report.q49StrategyDetail.versionSensitivity.evidenceDigestChangesWithEvidence) }}</span>
            <span>同策略跨版本 {{ boolName(report.q49StrategyDetail.versionSensitivity.sameStrategyIdAcrossVersions) }}</span>
            <span>真实订单证据可用 {{ boolName(report.q49StrategyDetail.liveOrderEvidenceAvailable) }}</span>
          </div>
        </template>
      </section>

      <section id="q50" class="panel block" aria-label="Q50 解释交易、等待和拒绝">
        <div class="section-head">
          <div><span class="q">Q50</span><h3>交易、等待与拒绝 · 输入可复算，AI 不得改决定</h3></div>
          <span class="status-pill warn">真实逐笔决策历史未保存</span>
        </div>
        <div class="segmented" role="group" aria-label="Q50 决策夹具">
          <button v-for="item in report.q50DecisionTrace.decisionFixtures" :key="item.name" type="button"
                  :aria-pressed="decisionName === item.name" @click="decisionName = item.name">{{ decisionNameZh(item.name) }}夹具</button>
        </div>
        <template v-if="selectedDecision">
          <div class="decision-head">
            <div><span class="q">{{ selectedDecision.trace.action.toUpperCase() }}</span><h4>{{ selectedDecision.trace.symbol }} · {{ sideName(selectedDecision.trace.side) }}</h4></div>
            <span :class="['tag', selectedDecision.trace.executionAllowed ? 'ok' : 'bad']">executionAllowed = {{ selectedDecision.trace.executionAllowed }}</span>
          </div>
          <p>{{ selectedDecision.trace.summary }}</p>
          <div class="two-col">
            <div class="scroll">
              <table>
                <thead><tr><th>检查项</th><th>实际值</th><th>要求</th><th>结果</th><th>原因</th></tr></thead>
                <tbody>
                  <tr v-for="check in selectedDecision.trace.checks" :key="check.key">
                    <th>{{ check.key }}</th>
                    <td>{{ typeof check.observed === 'boolean' ? boolName(check.observed, '是', '否') : finite(check.observed) ? amount(check.observed, 2) : String(check.observed) }}</td>
                    <td>{{ typeof check.required === 'boolean' ? boolName(check.required, '是', '否') : amount(check.required, 2) }}</td>
                    <td><span :class="['tag', check.passed ? 'ok' : 'bad']">{{ check.passed ? '通过' : '未通过' }}</span></td>
                    <td class="reason-cell">{{ check.reason || '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <article class="trace-card">
              <h4>成本、风险与交易计划</h4>
              <dl class="kv">
                <dt>成本覆盖</dt><dd>{{ amount(selectedDecision.trace.costCoverageUsdt, 2) }} / {{ amount(selectedDecision.trace.minimumCostCoverageUsdt, 2) }} USDT</dd>
                <dt>风险预算</dt><dd>{{ amount(selectedDecision.trace.availableRiskUsdt, 2) }} 可用 / {{ amount(selectedDecision.trace.requiredRiskUsdt, 2) }} 需要</dd>
                <dt>待满足条件</dt><dd>{{ selectedDecision.trace.pendingConditions.join(' · ') || '无' }}</dd>
                <dt>失败检查</dt><dd>{{ selectedDecision.trace.failedChecks.join(' · ') || '无' }}</dd>
                <template v-if="selectedDecision.trace.tradePlan">
                  <dt>触发 / 数量</dt><dd>{{ amount(selectedDecision.trace.tradePlan.trigger, 2) }} / {{ selectedDecision.trace.tradePlan.quantity }}</dd>
                  <dt>止损 / 目标</dt><dd>{{ amount(selectedDecision.trace.tradePlan.stop, 2) }} / {{ selectedDecision.trace.tradePlan.targets.map(value => amount(value, 2)).join(' · ') }}</dd>
                  <dt>退出规则</dt><dd>{{ selectedDecision.trace.tradePlan.exitRules.join(' · ') }}</dd>
                </template>
                <dt>输入摘要</dt><dd class="digest">{{ selectedDecision.trace.inputDigest }}</dd>
                <dt>轨迹摘要</dt><dd class="digest">{{ selectedDecision.trace.traceDigest }}</dd>
              </dl>
            </article>
          </div>
        </template>
        <div class="two-col">
          <article class="trace-card fixture-box">
            <h4>AI 辅助说明夹具</h4>
            <p>{{ report.q50DecisionTrace.aiAdvisoryFixture.note }}</p>
            <dl class="kv">
              <dt>可覆盖决定</dt><dd>false</dd>
              <dt>决定不变</dt><dd>{{ report.q50DecisionTrace.aiAdvisoryFixture.decisionUnchanged }}</dd>
              <dt>规范轨迹摘要</dt><dd class="digest">{{ report.q50DecisionTrace.aiAdvisoryFixture.canonicalTraceDigest }}</dd>
              <dt>历史复算一致</dt><dd>{{ report.q50DecisionTrace.historicalRecompute.matchesStoredTrace }}</dd>
            </dl>
          </article>
          <article class="trace-card">
            <h4>动态文本与生产缺口</h4>
            <div class="chips">
              <span>固定叙事 {{ boolName(report.q50DecisionTrace.dynamicTextPolicy.fixedNarrativeAllowed) }}</span>
              <span>虚构事件 {{ boolName(report.q50DecisionTrace.dynamicTextPolicy.fabricatedEventsAllowed) }}</span>
              <span>AI 猜测原因 {{ boolName(report.q50DecisionTrace.dynamicTextPolicy.aiMayGuessReasons) }}</span>
              <span>摘要由输入推导 {{ boolName(report.q50DecisionTrace.dynamicTextPolicy.summaryDerivedFromInputs) }}</span>
            </div>
            <p class="local-banner">{{ report.q50DecisionTrace.productionGap }}</p>
            <p>成本闸门 · 评估 {{ report.q50DecisionTrace.cachedCostGateSummary.evaluated }} · 双门通过 {{ report.q50DecisionTrace.cachedCostGateSummary.passedBothGates }}</p>
          </article>
        </div>
        <details class="fold">
          <summary>Round 3 八个缓存拒绝决定</summary>
          <div class="scroll compact-table">
            <table>
              <thead><tr><th>来源</th><th>市场</th><th>方向</th><th>动作</th><th>原始检查</th><th>原因</th></tr></thead>
              <tbody>
                <tr v-for="item in report.q50DecisionTrace.cachedRoundThreeDecisions" :key="item.decisionId">
                  <th class="mono">{{ item.sourceId }}</th><td>{{ item.symbol }}</td><td>{{ sideName(item.side) }}</td>
                  <td>{{ item.action }}</td><td>{{ boolName(item.rawChecksAvailable) }}</td>
                  <td class="reason-cell">{{ item.reasons.join(' · ') }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </section>

      <section id="q51" class="panel block" aria-label="Q51 K 线交易图层">
        <div class="section-head">
          <div><span class="q">Q51</span><h3>交易图层 · 12 层与证据回看，混合缓存和夹具</h3></div>
          <span class="status-pill warn">实时成交覆盖未核验</span>
        </div>
        <p class="local-banner">{{ report.q51ChartLayers.actualFillEvidenceBoundary.label }} · exchangeFill = {{ report.q51ChartLayers.actualFillEvidenceBoundary.exchangeFill }} · {{ report.q51ChartLayers.actualFillEvidenceBoundary.source }}。支撑/阻力由前 6 根 4H 高低点叠加 0.15 ATR 带宽派生，不使用计划触发价或失效价冒充区带。</p>
        <div class="layer-controls" role="group" aria-label="交易图层开关">
          <button v-for="layer in layers" :key="layer.key" type="button"
                  :class="{ active: activeLayerSet.has(layer.key), fixture: !layer.availableFromCachedEvidence }"
                  :aria-pressed="activeLayerSet.has(layer.key)" @click="toggleLayer(layer.key)">
            {{ layer.label }} <small>{{ layer.markerCount }}</small>
          </button>
        </div>
        <div class="toolbar-line">
          <span>当前 {{ activeLayerKeys.length }} / 12 层 · 默认 {{ report.q51ChartLayers.defaultEnabledLayers.length }} 层</span>
          <span>缓存标记 {{ report.q51ChartLayers.cachedMarkerCount }} · 夹具标记 {{ report.q51ChartLayers.fixtureMarkerCount }}</span>
          <button type="button" class="outline-action" @click="restoreLayers">恢复默认图层</button>
        </div>
        <div class="subhead"><div><span class="q">MAP</span><h4>证据坐标回放 · 标记位置仅按价格与时间绘制</h4></div></div>
        <div class="symbol-tabs" role="group" aria-label="标记品种">
          <button v-for="symbol in markerSymbols" :key="symbol" type="button" :aria-pressed="activeLayerSymbol === symbol"
                  @click="layerSymbol = symbol">{{ symbol }}</button>
        </div>
        <div class="chart-shell" aria-label="交易标记证据坐标图">
          <p class="chart-caption">不是实时 K 线 · 仅显示已开启图层的证据标记。点击圆点或下方列表查看当时因子、市场、订单和最终盈亏。</p>
          <svg class="marker-chart" viewBox="0 0 760 250" role="img"
               :aria-label="activeLayerSymbol + ' 可见证据标记 ' + markerPlot.points.length + ' 个'">
            <line x1="52" y1="26" x2="52" y2="214" class="axis-line" />
            <line x1="52" y1="214" x2="712" y2="214" class="axis-line" />
            <line x1="52" y1="120" x2="712" y2="120" class="grid-line" />
            <text x="6" y="31" class="axis-text">{{ amount(markerPlot.maxPrice, 2) }}</text>
            <text x="6" y="218" class="axis-text">{{ amount(markerPlot.minPrice, 2) }}</text>
            <text x="52" y="238" class="axis-text">{{ markerPlot.start ? clock(markerPlot.start) : '—' }}</text>
            <text x="650" y="238" class="axis-text">{{ markerPlot.end ? clock(markerPlot.end) : '—' }}</text>
            <g v-for="point in markerPlot.points" :key="point.id" class="plot-point"
               role="button" tabindex="0" :aria-label="point.symbol + ' ' + point.shortLabel + ' ' + amount(point.price, 2)"
               @click="selectMarker(point.id)" @keydown.enter.prevent="selectMarker(point.id)"
               @keydown.space.prevent="selectMarker(point.id)">
              <circle :cx="point.x" :cy="point.y" r="6" class="point-dot" />
              <circle v-if="selectedMarker?.id === point.id" :cx="point.x" :cy="point.y" r="11" class="point-ring" />
              <text :x="point.x" :y="point.labelY" text-anchor="middle" class="point-label">{{ point.shortLabel }}</text>
            </g>
            <text v-if="!markerPlot.points.length" x="382" y="126" text-anchor="middle" class="empty-plot">当前图层与品种没有标记</text>
          </svg>
        </div>
        <div class="marker-layout">
          <div class="marker-list" role="group" aria-label="当前可见标记">
            <button v-for="marker in visibleMarkers" :key="marker.id" type="button"
                    :class="['marker-row', { selected: selectedMarker?.id === marker.id }]"
                    :aria-pressed="selectedMarker?.id === marker.id" @click="selectMarker(marker.id)">
              <span><b>{{ layerName(marker.layer) }}</b> · {{ marker.symbol }} · {{ clock(marker.atUtc) }}</span>
              <strong>{{ amount(marker.price, 2) }}</strong>
              <small :class="marker.provenance === 'cached_evidence' ? 'gain' : 'warn-text'">{{ marker.provenance === 'cached_evidence' ? '缓存证据' : '离线夹具' }} · {{ marker.id }}</small>
            </button>
            <p v-if="!visibleMarkers.length" class="empty-copy">请开启至少一个图层。</p>
          </div>
          <aside v-if="selectedMarker" aria-live="polite">
            <span class="q">MARKER · {{ selectedMarker.layer }}</span>
            <h4>{{ layerName(selectedMarker.layer) }} · {{ selectedMarker.symbol }}</h4>
            <dl class="kv">
              <dt>时间（北京时间）</dt><dd>{{ clock(selectedMarker.atUtc) }}</dd>
              <dt>原始 UTC</dt><dd class="mono">{{ selectedMarker.atUtc }}</dd>
              <dt>价格</dt><dd>{{ positive(selectedMarker.price) ? amount(selectedMarker.price, 3) : '未提供' }}</dd>
              <dt>来源</dt><dd>{{ selectedMarker.provenance }}</dd>
              <template v-if="selectedMarker.zone">
                <dt>派生区带</dt><dd>{{ amount(selectedMarker.zone.lower, 3) }} – {{ amount(selectedMarker.zone.upper, 3) }}</dd>
                <dt>区带方法</dt><dd class="mono">{{ selectedMarker.zoneLevelSource.method }} · bar {{ selectedMarker.zoneLevelSource.barIndex }}</dd>
              </template>
              <template v-if="selectedMarker.layer === 'actual_fill'">
                <dt>成交证据</dt><dd>{{ selectedMarker.fillClassification }} · exchangeFill={{ selectedMarker.exchangeFill }}</dd>
              </template>
              <dt>当时市场</dt><dd class="digest">{{ JSON.stringify(selectedMarker.evidence.marketSnapshot) }}</dd>
              <dt>当时因子</dt><dd class="digest">{{ JSON.stringify(selectedMarker.evidence.factorSnapshot) }}</dd>
              <dt>订单引用</dt><dd class="digest">{{ selectedMarker.evidence.orderRefs.join(' · ') || '无' }}</dd>
              <dt>最终盈亏</dt><dd>{{ signed(selectedMarker.evidence.finalPnlUsdt) }} USDT</dd>
              <dt>证据引用</dt><dd class="digest">{{ selectedMarker.evidenceRefs.join('\n') }}</dd>
            </dl>
          </aside>
        </div>
        <details class="fold">
          <summary>点击回看夹具与默认 / 自定义图层集合</summary>
          <div class="three-col">
            <article class="trace-card">
              <h4>实际成交回看</h4>
              <p>交易 {{ report.q51ChartLayers.clickbackFixtures.actualFill.factorSnapshot.tradeId }}</p>
              <p>最终盈亏 {{ signed(report.q51ChartLayers.clickbackFixtures.actualFill.finalPnlUsdt) }} USDT</p>
              <p class="digest">{{ report.q51ChartLayers.clickbackFixtures.actualFill.evidenceRefs.join('\n') }}</p>
            </article>
            <article class="trace-card">
              <h4>风控拒绝回看</h4>
              <p>机会 {{ report.q51ChartLayers.clickbackFixtures.riskRejection.factorSnapshot.opportunityId }}</p>
              <p>最终盈亏 {{ report.q51ChartLayers.clickbackFixtures.riskRejection.finalPnlUsdt }} · 未成交</p>
              <p class="digest">{{ report.q51ChartLayers.clickbackFixtures.riskRejection.evidenceRefs.join('\n') }}</p>
            </article>
            <article class="trace-card">
              <h4>无缓存证据图层</h4>
              <p>{{ report.q51ChartLayers.layersWithoutCachedEvidence.map(layerName).join(' · ') }}</p>
              <p>自定义夹具开启 {{ report.q51ChartLayers.toggleFixture.custom.enabled.length }} 层。</p>
              <dl class="kv">
                <dt>支撑派生区</dt><dd>{{ amount(report.q51ChartLayers.supportResistanceDerivation.supportZone.lower, 3) }} – {{ amount(report.q51ChartLayers.supportResistanceDerivation.supportZone.upper, 3) }}</dd>
                <dt>阻力派生区</dt><dd>{{ amount(report.q51ChartLayers.supportResistanceDerivation.resistanceZone.lower, 3) }} – {{ amount(report.q51ChartLayers.supportResistanceDerivation.resistanceZone.upper, 3) }}</dd>
                <dt>禁用计划价代替</dt><dd>usesPlanTriggerOrInvalidAsZone = {{ report.q51ChartLayers.supportResistanceDerivation.usesPlanTriggerOrInvalidAsZone }}</dd>
              </dl>
            </article>
          </div>
        </details>
      </section>

      <section id="q52" class="panel block" aria-label="Q52 收益分析中心">
        <div class="section-head">
          <div><span class="q">Q52</span><h3>收益分析中心 · 北京时间自然日与 UTC 结算周期分开</h3></div>
          <span class="status-pill warn">交易所账户与账单未加载</span>
        </div>
        <div class="mode-grid" role="group" aria-label="收益环境模式">
          <button v-for="entry in incomeModes" :key="entry[0]" type="button"
                  :class="['mode-card', { selected: incomeMode === entry[0] }]" :aria-pressed="incomeMode === entry[0]"
                  @click="incomeMode = entry[0]">
            <span>{{ modeName(entry[0]) }}</span>
            <b>{{ entry[1].available ? '证据部分可用' : '不可用' }}</b>
            <small>{{ entry[1].reason }}</small>
          </button>
        </div>
        <p v-if="incomeSelectedMode" class="local-banner">
          {{ modeName(incomeMode) }} · {{ incomeSelectedMode.reason }}。下方数值来自夹具账户 {{ report.q52IncomeCenter.fixture.accountId }} · 环境 {{ report.q52IncomeCenter.fixture.environment }} · 同账户/同环境校验 {{ report.q52IncomeCenter.fixture.cohort.ok }}，不能归入真实 {{ modeName(incomeMode) }} 账户。
        </p>
        <div class="segmented" role="group" aria-label="收益统计周期">
          <button v-for="key in incomePeriodKeys" :key="key" type="button"
                  :aria-pressed="incomePeriod === key" @click="incomePeriod = key">
            {{ report.q52IncomeCenter.fixture.periods[key].label }}
          </button>
        </div>
        <div class="metric-grid" v-if="selectedIncomePeriod">
          <article><small>净收益 · 金额 / 本金收益率</small><strong :class="selectedIncomePeriod.netPnlUsdt < 0 ? 'loss' : 'gain'">{{ signed(selectedIncomePeriod.netPnlUsdt, 2) }} USDT</strong><span>{{ percent(selectedIncomePeriod.actualPrincipalReturnPct) }} · 本金 {{ amount(report.q52IncomeCenter.fixture.principalUsdt, 0) }} USDT</span></article>
          <article><small>期末权益</small><strong>{{ amount(selectedIncomePeriod.totalEquityUsdt, 2) }} USDT</strong><span>{{ boolName(selectedIncomePeriod.complete, '完整窗口', '进行中') }} · {{ selectedIncomePeriod.tradeCount }} 笔</span></article>
          <article><small>当前 / 最大回撤</small><strong>{{ amount(report.q52IncomeCenter.fixture.metrics.currentDrawdownUsdt, 2) }} / {{ amount(report.q52IncomeCenter.fixture.metrics.maxDrawdownUsdt, 2) }}</strong><span>{{ percent(report.q52IncomeCenter.fixture.metrics.currentDrawdownPct) }} / {{ percent(report.q52IncomeCenter.fixture.metrics.maxDrawdownPct) }}</span></article>
          <article><small>风险预算使用 / 最差交易</small><strong>{{ percent(report.q52IncomeCenter.fixture.metrics.riskBudgetUtilizationPct) }} / {{ signed(report.q52IncomeCenter.fixture.metrics.worstTradeNetPnlUsdt, 2) }}</strong><span>最高占用 {{ amount(report.q52IncomeCenter.fixture.metrics.highestMarginUsedUsdt, 2) }} USDT</span></article>
        </div>
        <div class="two-col">
          <div class="scroll">
            <table>
              <thead><tr><th>归因 · {{ selectedIncomePeriod?.label }}</th><th>毛利</th><th>手续费</th><th>资金费</th><th>执行偏差</th><th>净收益</th><th>笔数</th></tr></thead>
              <tbody>
                <tr v-for="(row, symbol) in selectedIncomeAttribution.byProduct" :key="'p-' + symbol">
                  <th>产品 · {{ symbol }}</th><td>{{ signed(row.grossPnlUsdt, 2) }}</td><td>{{ amount(row.feesUsdt, 2) }}</td>
                  <td>{{ signed(row.fundingUsdt, 2) }}</td><td>{{ amount(row.executionDeviationUsdt, 2) }}</td>
                  <td :class="row.netPnlUsdt < 0 ? 'loss' : 'gain'">{{ signed(row.netPnlUsdt, 2) }}</td><td>{{ row.tradeCount }}</td>
                </tr>
                <tr v-for="(row, side) in selectedIncomeAttribution.bySide" :key="'s-' + side">
                  <th>方向 · {{ sideName(side) }}</th><td>{{ signed(row.grossPnlUsdt, 2) }}</td><td>{{ amount(row.feesUsdt, 2) }}</td>
                  <td>{{ signed(row.fundingUsdt, 2) }}</td><td>{{ amount(row.executionDeviationUsdt, 2) }}</td>
                  <td :class="row.netPnlUsdt < 0 ? 'loss' : 'gain'">{{ signed(row.netPnlUsdt, 2) }}</td><td>{{ row.tradeCount }}</td>
                </tr>
                <tr class="total-row"><th>合计</th><td>{{ signed(selectedIncomeAttribution.total.grossPnlUsdt, 2) }}</td><td>{{ amount(selectedIncomeAttribution.total.feesUsdt, 2) }}</td><td>{{ signed(selectedIncomeAttribution.total.fundingUsdt, 2) }}</td><td>{{ amount(selectedIncomeAttribution.total.executionDeviationUsdt, 2) }}</td><td>{{ signed(selectedIncomeAttribution.total.netPnlUsdt, 2) }}</td><td>{{ selectedIncomeAttribution.total.tradeCount }}</td></tr>
              </tbody>
            </table>
          </div>
          <aside>
            <span class="q">RISK · FIXTURE</span><h4>风险与极端损失情景</h4>
            <dl class="kv">
              <dt>最长连亏</dt><dd>{{ report.q52IncomeCenter.fixture.metrics.longestLosingStreak }} 笔</dd>
              <dt>最差交易</dt><dd>{{ report.q52IncomeCenter.fixture.metrics.worstTradeId }} · {{ signed(report.q52IncomeCenter.fixture.metrics.worstTradeNetPnlUsdt, 2) }}</dd>
              <dt>最高资金占用</dt><dd>{{ amount(report.q52IncomeCenter.fixture.metrics.highestMarginUsedUsdt, 2) }} USDT</dd>
              <dt>最高单笔资金占用</dt><dd>{{ amount(report.q52IncomeCenter.fixture.metrics.highestSingleTradeMarginUsdt, 2) }} USDT</dd>
              <dt>最大组合 / 单笔风险</dt><dd>{{ amount(report.q52IncomeCenter.fixture.metrics.maximumPortfolioRiskUsdt, 2) }} / {{ amount(report.q52IncomeCenter.fixture.metrics.maximumSingleTradeRiskUsdt, 2) }} USDT</dd>
              <dt>风险预算</dt><dd>{{ amount(report.q52IncomeCenter.fixture.metrics.riskBudgetUsdt, 2) }} USDT</dd>
              <dt>极端损失夹具</dt><dd>{{ signed(report.q52IncomeCenter.fixture.metrics.adverseLossStressFixture.stressLossUsdt, 2) }} USDT</dd>
              <dt>归因残差</dt><dd class="mono">{{ selectedIncomeAttribution.attributionResidualUsdt }}</dd>
            </dl>
          </aside>
        </div>
        <div class="subhead">
          <div><span class="q">CALENDAR</span><h4>北京时间盈亏日历</h4></div>
          <div class="segmented tight" role="group" aria-label="日历口径">
            <button type="button" :aria-pressed="calendarBasis === 'natural'" @click="calendarBasis = 'natural'">自然日</button>
            <button type="button" :aria-pressed="calendarBasis === 'settlement'" @click="calendarBasis = 'settlement'">UTC 资金费结算周期</button>
          </div>
        </div>
        <div v-if="calendarBasis === 'natural'" class="calendar-layout">
          <div class="calendar-grid">
            <button v-for="day in report.q52IncomeCenter.fixture.calendar" :key="day.beijingDate" type="button"
                    :class="['day-cell', { selected: selectedCalendarDay?.beijingDate === day.beijingDate }]"
                    :aria-pressed="selectedCalendarDay?.beijingDate === day.beijingDate" @click="selectedCalendarDate = day.beijingDate">
              <span>{{ day.beijingDate }}</span>
              <b :class="day.netPnlUsdt < 0 ? 'loss' : day.netPnlUsdt > 0 ? 'gain' : ''">{{ signed(day.netPnlUsdt, 2) }}</b>
              <small>{{ day.tradeCount }} 笔 · 权益 {{ amount(day.totalEquityUsdt, 2) }}</small>
            </button>
          </div>
          <aside v-if="selectedCalendarDay">
            <span class="q">{{ selectedCalendarDay.beijingDate }} · 自然日</span>
            <h4>{{ signed(selectedCalendarDay.netPnlUsdt, 2) }} USDT · {{ selectedCalendarDay.tradeCount }} 笔</h4>
            <p>UTC 原始边界 {{ selectedCalendarDay.fromUtc }} → {{ selectedCalendarDay.toUtc }}，结束不含。</p>
            <p v-if="!selectedCalendarDay.tradeCount">无交易原因 · {{ selectedCalendarDay.noTradeReason?.join(' · ') || '未提供' }}</p>
            <article v-for="trade in selectedCalendarDay.trades" :key="trade.tradeId" class="trade-line">
              <strong>{{ trade.tradeId }} · {{ trade.strategyId }} · {{ trade.strategyVersion }}</strong>
              <span>平仓 {{ trade.closedAtBeijing }} 北京 / {{ trade.closedAtUtc }} UTC</span>
              <span>净收益 {{ signed(trade.netPnlUsdt, 2) }} · 原因 {{ trade.reason }}</span>
              <span>订单 {{ trade.orderIds.join(' · ') }} · 结算周期起点 {{ trade.settlementCycleStartUtc }}</span>
            </article>
          </aside>
        </div>
        <div v-else class="calendar-layout">
          <div class="cycle-list">
            <button v-for="(cycle, index) in report.q52IncomeCenter.fixture.settlementCycles" :key="cycle.settlementCycleStartUtc + index"
                    type="button" :class="{ selected: selectedCycleIndex === index }" :aria-pressed="selectedCycleIndex === index"
                    @click="selectedCycleIndex = index">
              <b>{{ cycle.settlementCycleStartUtc }} → {{ cycle.settlementCycleEndUtc }}</b>
              <span>{{ signed(cycle.netPnlUsdt, 2) }} USDT · {{ cycle.tradeCount }} 笔</span>
            </button>
          </div>
          <aside v-if="selectedSettlementCycle">
            <span class="q">UTC 8H FUNDING CYCLE</span><h4>{{ signed(selectedSettlementCycle.netPnlUsdt, 2) }} USDT</h4>
            <p>UTC 日期 {{ selectedSettlementCycle.utcDates.join(' · ') }} · 北京日期 {{ selectedSettlementCycle.beijingDates.join(' · ') }}。</p>
            <p>交易笔数 {{ selectedSettlementCycle.tradeCount }} · 类型 {{ selectedSettlementCycle.kind }}。此口径与自然日分开展示，不重复汇总。</p>
            <p v-if="report.q52IncomeCenter.periodBoundaryFixture.boundaryTrade">
              边界样例 {{ report.q52IncomeCenter.periodBoundaryFixture.boundaryTrade.tradeId }}，UTC 日期 {{ report.q52IncomeCenter.periodBoundaryFixture.boundaryTrade.utcDate }}，北京日期 {{ report.q52IncomeCenter.periodBoundaryFixture.boundaryTrade.beijingDate }}。
            </p>
          </aside>
        </div>
        <p class="local-banner">{{ report.q52IncomeCenter.periodBoundaryFixture.naturalDayRule }}。{{ report.q52IncomeCenter.periodBoundaryFixture.settlementCycleRule }}。</p>
      </section>

      <section id="q53" class="panel block" aria-label="Q53 AI 研究中心">
        <div class="section-head">
          <div><span class="q">Q53</span><h3>AI 研究中心 · 真实任务为空，隐藏推理字段严格禁止</h3></div>
          <span class="status-pill warn">Provider 未配置 · 0 次调用</span>
        </div>
        <div class="segmented" role="group" aria-label="Q53 AI 研究视图">
          <button type="button" :aria-pressed="aiView === 'actual'" @click="aiView = 'actual'">实际 AI 状态</button>
          <button type="button" :aria-pressed="aiView === 'deterministic'" @click="aiView = 'deterministic'">确定性离线研究任务</button>
          <button type="button" :aria-pressed="aiView === 'fixture'" @click="aiView = 'fixture'">任务账本夹具</button>
        </div>
        <template v-if="aiView === 'actual'">
          <div class="empty-state">
            <span class="tag warning">空状态</span>
            <h4>没有真实 AI 研究任务</h4>
            <p>actualAiTasks = 0，API 调用 0，付费预算 0，服务器成本未知。不会显示虚构进度、运行百分比或模型内部推理。</p>
          </div>
          <div class="metric-grid">
            <article><small>Provider</small><strong>未配置</strong><span>{{ boolName(report.q53AiResearch.actualAiState.providerConfigured) }}</span></article>
            <article><small>API 调用 / 估算费用</small><strong>{{ report.q53AiResearch.actualAiState.calls }} / ${{ amount(report.q53AiResearch.actualAiState.estimatedCostUsd, 2) }}</strong><span>日付费预算 ${{ amount(report.q53AiResearch.actualAiState.payingDailyBudgetUsd, 2) }}</span></article>
            <article><small>流水线</small><strong>契约存在 · 未执行</strong><span>real pipeline {{ report.q53AiResearch.actualAiState.proposalPipelineAvailable }}</span></article>
            <article><small>服务器成本</small><strong>{{ report.q53AiResearch.actualAiState.serverCostKnown ? amount(report.q53AiResearch.actualAiState.serverCostUsd, 2) : '未知' }}</strong><span>未知字段保持 null</span></article>
          </div>
        </template>
        <template v-else>
          <p class="local-banner" v-if="aiView === 'fixture'">任务账本夹具 progressFraction = 1。它只验证字段和失败关闭，未调用真实 AI Provider，也不是实际研究进度。</p>
          <p class="local-banner" v-else>确定性离线研究任务来自 Round 3 报告，未调用 AI，未记录执行时间或本地资源消耗。</p>
          <div :class="['two-col', { fixture: aiView === 'fixture' }]">
            <article class="trace-card" v-if="aiView === 'deterministic' && cachedResearchTask">
              <h4>{{ cachedResearchTask.title }}</h4>
              <p>{{ cachedResearchTask.taskId }} · {{ cachedResearchTask.mode }} · {{ cachedResearchTask.status }}</p>
              <dl class="kv">
                <dt>AI 使用 / API</dt><dd>{{ boolName(cachedResearchTask.aiUsed) }} / {{ cachedResearchTask.apiCalls }}</dd>
                <dt>进度声明</dt><dd>{{ boolName(cachedResearchTask.progressClaimed) }}</dd>
                <dt>执行时间已知</dt><dd>{{ boolName(cachedResearchTask.executionTimestampsKnown) }}</dd>
                <dt>计算资源</dt><dd>未知 · {{ cachedResearchTask.resources.reason }}</dd>
                <dt>内部推理暴露</dt><dd>{{ boolName(cachedResearchTask.internalReasoningExposed) }}</dd>
              </dl>
            </article>
            <article class="trace-card" v-if="aiView === 'fixture' && fixtureResearchTask">
              <h4>{{ fixtureResearchTask.title }}</h4>
              <p>{{ fixtureResearchTask.taskId }} · {{ fixtureResearchTask.mode }} · {{ fixtureResearchTask.status }}</p>
              <dl class="kv">
                <dt>完成阶段</dt><dd>{{ fixtureResearchTask.completedStageCount }} / 7</dd>
                <dt>API 调用 / 费用</dt><dd>{{ fixtureResearchTask.apiCalls }} / ${{ amount(fixtureResearchTask.estimatedCostUsd, 2) }}</dd>
                <dt>计算预算</dt><dd>{{ fixtureResearchTask.resources.computeUnits }} 单位 · CPU {{ fixtureResearchTask.resources.cpuSeconds }} 秒</dd>
                <dt>内存资源</dt><dd>{{ fixtureResearchTask.resources.memoryMegabyteSeconds }} MB·s</dd>
                <dt>内部推理暴露</dt><dd>{{ boolName(fixtureResearchTask.internalReasoningExposed) }}</dd>
              </dl>
            </article>
            <div class="stage-list">
              <article v-for="stage in (aiView === 'fixture' ? fixtureResearchTask.stages : cachedResearchTask.stages)" :key="stage.stage">
                <div><span class="tag" :class="stage.status === 'completed' ? 'ok' : stage.evidenceAvailable ? 'ok' : 'warning'">{{ stage.status || (stage.evidenceAvailable ? 'evidence_available' : 'missing') }}</span><b>{{ stage.stage }}</b></div>
                <p>{{ stage.summary }}</p>
                <small class="mono">{{ stage.evidenceRef }}</small>
                <small v-if="stage.startedAt" class="mono">{{ stage.startedAt }} → {{ stage.completedAt }} · 输入 {{ stage.inputDigest.slice(0, 12) }}… · 输出 {{ stage.outputDigest.slice(0, 12) }}…</small>
              </article>
            </div>
          </div>
          <div class="three-col" v-if="aiView === 'deterministic' && cachedResearchTask">
            <article class="trace-card"><h4>发现</h4><p v-for="item in cachedResearchTask.findings" :key="item.text">{{ item.text }} <small class="mono">{{ item.evidenceRef }}</small></p></article>
            <article class="trace-card"><h4>淘汰</h4><p v-for="item in cachedResearchTask.eliminated" :key="item.kind">{{ item.kind }} · {{ item.count }} · {{ item.reasons.join(' / ') }}</p></article>
            <article class="trace-card"><h4>候选与结论</h4><p>候选 0 · 正式晋级 false</p><p v-for="item in cachedResearchTask.conclusions" :key="item.text">{{ item.text }}</p></article>
          </div>
          <div class="three-col" v-if="aiView === 'fixture' && fixtureResearchTask">
            <article class="trace-card"><h4>发现</h4><p v-for="item in fixtureResearchTask.findings" :key="item">{{ item }}</p></article>
            <article class="trace-card"><h4>淘汰</h4><p v-for="item in fixtureResearchTask.eliminated" :key="item.id">{{ item.id }} · {{ item.reason }}</p></article>
            <article class="trace-card"><h4>候选与结论</h4><p v-for="item in fixtureResearchTask.candidates" :key="item.id">{{ item.id }} · {{ item.status }}</p><p v-for="item in fixtureResearchTask.conclusions" :key="item.text">{{ item.text }}</p></article>
          </div>
        </template>
        <p class="boundary-strip compact">
          <span>禁止字段 {{ report.q53AiResearch.usageAndResourcePolicy.forbiddenInternalReasoningFields.join(' · ') }}</span>
          <span>未知资源字段保持 null = {{ report.q53AiResearch.usageAndResourcePolicy.unknownResourceFieldsRemainNull }}</span>
          <span>已发布任务摘要可复算 = {{ report.q53AiResearch.taskDigestReproducible }}</span>
          <span>planned + failed 拒绝 = {{ report.q53AiResearch.validationRejections.plannedWithFailedStage.rejected }} · {{ report.q53AiResearch.validationRejections.plannedWithFailedStage.error }}</span>
          <span>夹具阶段单调且不晚于报告时点 = {{ report.q53AiResearch.fixtureChronology.monotonicChronology }} / {{ report.q53AiResearch.fixtureChronology.allStageTimestampsWithinReportAsOf }}</span>
        </p>
      </section>

      <section id="q54" class="panel block" aria-label="Q54 自动经营日报与周报">
        <div class="section-head">
          <div><span class="q">Q54</span><h3>经营日报与周报 · 北京时间 08:00 策略已定义，调度未启动</h3></div>
          <span class="status-pill warn">无归档报告 · 未投递</span>
        </div>
        <div class="schedule-grid">
          <article><small>每日</small><b>08:00 · Asia/Shanghai</b><span>上一完整北京自然日</span></article>
          <article><small>每周</small><b>周一 08:00</b><span>上一完整自然周，含跨 UTC 零点规则</span></article>
          <article><small>下次日报</small><b>{{ clock(report.q54OperatingReports.schedulePolicy.nextDailyAfterReportAsOf.runAtBeijing) }}</b><span>UTC {{ report.q54OperatingReports.schedulePolicy.nextDailyAfterReportAsOf.runAtUtc }}</span></article>
          <article><small>下次周报</small><b>{{ clock(report.q54OperatingReports.schedulePolicy.nextWeeklyAfterReportAsOf.runAtBeijing) }}</b><span>UTC {{ report.q54OperatingReports.schedulePolicy.nextWeeklyAfterReportAsOf.runAtUtc }}</span></article>
        </div>
        <p class="local-banner">本轮没有实际日报、周报归档或站内投递。以下三份报告都是确定性离线合同夹具。既有 Round 3 研究任务为 UTC 00:00 且守护进程未运行，不能替代北京时间 08:00 经营报告。</p>
        <div class="segmented" role="group" aria-label="经营报告夹具">
          <button type="button" :aria-pressed="reportType === 'daily'" @click="reportType = 'daily'">日报夹具</button>
          <button type="button" :aria-pressed="reportType === 'weekly'" @click="reportType = 'weekly'">周报夹具</button>
          <button type="button" :aria-pressed="reportType === 'noTrade'" @click="reportType = 'noTrade'">无交易日夹具</button>
          <button type="button" :aria-pressed="reportType === 'completeWeekly'" @click="reportType = 'completeWeekly'">完整复核周报夹具</button>
        </div>
        <template v-if="selectedReport">
          <div class="report-head">
            <div><span class="tag fixture-tag">{{ reportTitle(reportType) }}夹具</span><h4>{{ selectedReport.window.label }}</h4></div>
            <span>生成计划 {{ clock(selectedReport.window.scheduledRunBeijing) }}</span>
          </div>
          <div class="metric-grid">
            <article><small>净损益 / 资金变化</small><strong :class="selectedReport.netPnlUsdt < 0 ? 'loss' : 'gain'">{{ signed(selectedReport.netPnlUsdt, 2) }}</strong><span>资金变化 {{ signed(selectedReport.capitalChangeUsdt, 2) }} USDT</span></article>
            <article><small>手续费 / 资金费</small><strong>{{ amount(selectedReport.feesUsdt, 2) }} / {{ signed(selectedReport.fundingUsdt, 2) }}</strong><span>执行偏差 {{ amount(selectedReport.executionDeviationUsdt, 2) }} USDT</span></article>
            <article><small>预期偏差</small><strong>{{ signed(selectedReport.expectationDeviationUsdt, 2) }}</strong><span>{{ selectedReport.expectationCoverageKnown ? '覆盖已知' : '覆盖未知' }}</span></article>
            <article><small>账户对账</small><strong>{{ boolName(selectedReport.accountReconciled) }}</strong><span>残差 {{ selectedReport.accountReconciliationResidualUsdt }}</span></article>
          </div>
          <div class="two-col">
            <article class="trace-card">
              <h4>交易、异常与保护</h4>
              <dl class="kv">
                <dt>交易笔数</dt><dd>{{ selectedReport.tradeCount }}</dd>
                <dt>覆盖完整</dt><dd>{{ boolName(selectedReport.coverageComplete) }}</dd>
                <dt>最佳交易</dt><dd>{{ selectedReport.bestTrade ? `${selectedReport.bestTrade.symbol} ${sideName(selectedReport.bestTrade.side)} ${signed(selectedReport.bestTrade.netPnlUsdt, 2)} USDT` : '无' }}</dd>
                <dt>最差交易</dt><dd>{{ selectedReport.worstTrade ? `${selectedReport.worstTrade.symbol} ${sideName(selectedReport.worstTrade.side)} ${signed(selectedReport.worstTrade.netPnlUsdt, 2)} USDT` : '无' }}</dd>
                <dt>异常成交</dt><dd>{{ selectedReport.abnormalFills.length ? selectedReport.abnormalFills.map(item => `${item.tradeId}: ${item.reason}`).join(' · ') : '无' }}</dd>
                <dt>保护触发</dt><dd>{{ selectedReport.protectionTriggers.length ? selectedReport.protectionTriggers.map(item => `${item.level}: ${item.reason}`).join(' · ') : '无' }}</dd>
                <dt>无交易原因</dt><dd>{{ selectedReport.noTradeReason || '不适用' }}</dd>
              </dl>
            </article>
            <article class="trace-card">
              <h4>研究、策略健康与 AI 补充</h4>
              <dl class="kv">
                <dt>新因子</dt><dd>{{ selectedReport.newFactors.length ? selectedReport.newFactors.map(item => `${item.id}: ${item.status}`).join(' · ') : '无' }}</dd>
                <dt>失败实验</dt><dd>{{ selectedReport.failedExperiments.length ? selectedReport.failedExperiments.map(item => `${item.id}: ${item.reason}`).join(' · ') : '无' }}</dd>
                <dt>策略健康</dt><dd>{{ selectedReport.strategyHealth.length ? selectedReport.strategyHealth.map(item => `${item.strategyId}: ${item.status}`).join(' · ') : '无' }}</dd>
                <dt>后续任务</dt><dd>{{ selectedReport.followUpTasks.length ? selectedReport.followUpTasks.map(item => `${item.taskId}: ${item.status}`).join(' · ') : '无' }}</dd>
                <dt>AI 补充</dt><dd>{{ boolName(selectedReport.aiSupplement.used) }} · {{ selectedReport.aiSupplement.reason }}</dd>
                <dt>程序统计摘要</dt><dd class="digest">{{ selectedReport.programStatsDigest }}</dd>
              </dl>
            </article>
          </div>
          <p v-if="selectedReport.profitabilityReview" class="local-banner">
            周报盈利复核声明 {{ selectedReport.profitabilityReview.profitabilityClaimed }} · 完整复核 {{ selectedReport.profitabilityReview.reviewComplete }} · {{ selectedReport.profitabilityReview.reason }} · 缺失 {{ selectedReport.profitabilityReview.missingComponents.join(' / ') || '无' }}
          </p>
          <p v-if="selectedReport.profitabilityReview?.allComponentsAvailable" class="trace-line">
            完整成本后净额 {{ signed(selectedReport.profitabilityReview.fullCosts.netAfterFullCostsUsdt, 2) }} USDT · 总成本 {{ amount(selectedReport.profitabilityReview.fullCosts.netTotalCostUsdt, 2) }} USDT · 回撤 {{ fraction(selectedReport.profitabilityReview.drawdown.maxDrawdownPct / 100) }} · 样本外 {{ selectedReport.profitabilityReview.outOfSample.independent ? '独立证据' : '非独立' }} · 资本 {{ amount(selectedReport.profitabilityReview.outOfSample.capitalUsdt, 0) }} / {{ selectedReport.profitabilityReview.outOfSample.elapsedDays }} 天 · 合理性上限 {{ signed(selectedReport.profitabilityReview.outOfSample.maxAbsNetPnlUsdt, 2) }} USDT · 最大交易贡献 {{ fraction(selectedReport.profitabilityReview.concentration.maxTradePnlShare) }}
          </p>
        </template>
        <div class="coverage-list">
          <span v-for="(covered, key) in report.q54OperatingReports.requiredContentCoverage" :key="key" :class="{ covered }">{{ key }} · {{ boolName(covered) }}</span>
        </div>
        <p class="local-banner">完整复核策略 · 回撤范围 {{ report.q54OperatingReports.profitabilityReviewPolicy.requiresDrawdownPctInPercentRange }} · 成本边界 {{ report.q54OperatingReports.profitabilityReviewPolicy.requiresCostsWithinCapitalAndPnlBound }} · 样本外资本/周期与收益合理性 {{ report.q54OperatingReports.profitabilityReviewPolicy.requiresOutOfSamplePeriodAndCapitalBounds }} · 非法输入强制不完整 {{ report.q54OperatingReports.profitabilityReviewPolicy.invalidInputMakesReviewIncomplete }} · 巨额样本外探针 {{ report.q54OperatingReports.profitabilityReviewPolicy.outOfSampleBoundProbe.status }} / withinBounds={{ report.q54OperatingReports.profitabilityReviewPolicy.outOfSampleBoundProbe.withinPlausibilityBounds }}</p>
      </section>

      <section id="q55" class="panel block" aria-label="Q55 分级消息通知">
        <div class="section-head">
          <div><span class="q">Q55</span><h3>分级消息通知 · 站内默认，外发未授权，全部记录为夹具</h3></div>
          <span class="status-pill warn">无持久化收件箱 · 无真实送达</span>
        </div>
        <p class="local-banner">页面现有告警只是临时文本。以下 13 条记录用于验证紧急/重要/普通分级、去重、恢复关联与脱敏。deliveredChannels 仅验证站内合同，不代表真实通知已送达。</p>
        <div class="severity-strip" role="group" aria-label="通知级别筛选">
          <button v-for="key in ['all', 'emergency', 'important', 'normal']" :key="key" type="button"
                  :aria-pressed="notificationSeverity === key" @click="notificationSeverity = key; selectedNotificationId = ''">
            {{ severityName(key) }} <b>{{ key === 'all' ? notificationRecords.length : report.q55Notifications.snapshot.countsBySeverity[key] }}</b>
          </button>
        </div>
        <div class="toolbar-line">
          <label>范围
            <select :value="notificationScope" aria-label="通知范围筛选" @change="changeNotificationScope">
              <option v-for="scope in notificationScopes" :key="scope" :value="scope">{{ scope === 'all' ? '全部' : scope }}</option>
            </select>
          </label>
          <span>当前显示 {{ visibleNotifications.length }} / {{ notificationRecords.length }} 条 · 平台外发 {{ boolName(report.q55Notifications.snapshot.externalAuthorized) }}</span>
        </div>
        <div class="notification-layout">
          <div class="notification-list">
            <button v-for="record in visibleNotifications" :key="record.id" type="button"
                    :class="['notification-row', record.severity, { selected: selectedNotification?.id === record.id }]"
                    :aria-pressed="selectedNotification?.id === record.id" @click="selectedNotificationId = record.id">
              <span class="tag" :class="record.severity === 'emergency' ? 'bad' : record.severity === 'important' ? 'warning' : 'ok'">{{ severityName(record.severity) }}</span>
              <span><b>{{ record.kind }}</b><small>{{ record.scope }} · {{ record.environment }} · {{ record.status }} · {{ clock(record.firstSeenAt) }}</small></span>
              <em>{{ record.escalated ? '升级 · ' : '' }}{{ record.occurrenceCount }}×</em>
            </button>
          </div>
          <aside v-if="selectedNotification" aria-live="polite">
            <span class="tag fixture-tag">策略夹具</span>
            <h4>{{ selectedNotification.summary }}</h4>
            <dl class="kv">
              <dt>级别 / 类型</dt><dd>{{ severityName(selectedNotification.severity) }} · {{ selectedNotification.kind }}</dd>
              <dt>状态</dt><dd>{{ statusName(selectedNotification.status) }} · 出现 {{ selectedNotification.occurrenceCount }} 次</dd>
              <dt>严重度升级</dt><dd>{{ selectedNotification.escalated === true ? '已升级（important → emergency）' : '未升级 / 不适用' }}</dd>
              <dt>严重度轨迹</dt><dd v-if="selectedNotification.severityHistory?.length">{{ selectedNotification.severityHistory.map(item => `${item.from ? severityName(item.from) : '初始'} → ${severityName(item.to)}${item.escalated ? ' ↑' : ''}`).join(' · ') }}</dd><dd v-else>恢复继承关联事件级别</dd>
              <dt>首次 / 最近</dt><dd>{{ selectedNotification.firstSeenAt }} → {{ selectedNotification.lastSeenAt }}</dd>
              <dt>去重键</dt><dd class="mono">{{ selectedNotification.dedupeKey }}</dd>
              <dt>恢复关联</dt><dd class="mono">{{ selectedNotification.recoveryOf || '无' }}</dd>
              <dt>渠道合同</dt><dd>站内夹具 {{ selectedNotification.deliveredChannels.join(' · ') }} · 已阻断 {{ selectedNotification.blockedExternalChannels.join(' · ') || '无' }}</dd>
              <dt>脱敏详情</dt><dd class="digest">{{ JSON.stringify(selectedNotification.details) }}</dd>
            </dl>
          </aside>
        </div>
        <div class="three-col">
          <article class="trace-card">
            <h4>默认渠道</h4>
            <dl class="kv">
              <dt>站内</dt><dd>{{ boolName(report.q55Notifications.defaultChannels.inApp, '启用', '关闭') }}</dd>
              <dt>Email</dt><dd>未配置 · 未授权</dd>
              <dt>企业微信</dt><dd>未配置 · 未授权</dd>
              <dt>钉钉</dt><dd>未配置 · 未授权</dd>
            </dl>
            <button type="button" class="outline-action" disabled>发送外发测试（禁用）</button>
          </article>
          <article class="trace-card">
            <h4>去重与恢复</h4>
            <p>重复事件去重 {{ boolName(report.q55Notifications.dedupeFixture.duplicateDeduplicated) }} · 升级 {{ boolName(report.q55Notifications.dedupeFixture.duplicateEscalated) }} · 2 次出现保留 {{ report.q55Notifications.dedupeFixture.recordCountForIncident }} 条记录。</p>
            <p>升级夹具 {{ report.q55Notifications.escalationFixture.fromSeverity }} → {{ report.q55Notifications.escalationFixture.toSeverity }} · 摘要更新 {{ boolName(report.q55Notifications.escalationFixture.summaryUpdated) }} · 外发阻断更新 {{ report.q55Notifications.escalationFixture.blockedExternalChannelsUpdated.join(' / ') }}。</p>
            <p>乱序输入夹具 · 首次 {{ report.q55Notifications.outOfOrderTimestampFixture.firstSeenAt }} → 最近 {{ report.q55Notifications.outOfOrderTimestampFixture.lastSeenAt }} · 时间单调 {{ boolName(report.q55Notifications.outOfOrderTimestampFixture.lastSeenMonotonic) }} · 较新内容保留 {{ boolName(report.q55Notifications.outOfOrderTimestampFixture.newerContentPreserved) }} · 计数 {{ report.q55Notifications.outOfOrderTimestampFixture.occurrenceCount }}。</p>
            <p>同时间冲突夹具 · 到达顺序决胜 {{ boolName(report.q55Notifications.sameTimestampConflictFixture.arrivalOrderBreaksTie) }} · 内容版本 {{ report.q55Notifications.sameTimestampConflictFixture.contentHistoryVersions.join(' → ') }} · 旧内容忽略 {{ boolName(report.q55Notifications.sameTimestampConflictFixture.olderContentIgnored) }} · 重放一致 {{ boolName(report.q55Notifications.sameTimestampConflictFixture.deterministicReplayMatch) }} · 最近摘要 {{ report.q55Notifications.sameTimestampConflictFixture.record.summary }}。</p>
            <p>恢复通知 {{ boolName(report.q55Notifications.recoveryFixture.recoveryCreated) }} · 关联 {{ report.q55Notifications.recoveryFixture.recoveryOf }} · 重复恢复幂等 {{ boolName(report.q55Notifications.recoveryFixture.repeatedRecoveryIdempotent) }}。</p>
            <p>外发请求夹具 {{ report.q55Notifications.externalChannelFixture.requested.join(' / ') }} · 阻断 {{ report.q55Notifications.externalChannelFixture.blocked.join(' / ') }} · delivered {{ report.q55Notifications.externalChannelFixture.delivered.join(' / ') }}。</p>
          </article>
          <article class="trace-card">
            <h4>隐私脱敏夹具</h4>
            <p>{{ report.q55Notifications.redactionFixture.summaryRedacted }}</p>
            <dl class="kv">
              <dt>账户 / 用户名</dt><dd>[redacted] / [redacted]</dd>
              <dt>邮箱 / 电话</dt><dd>[redacted] / [redacted]</dd>
              <dt>API Key</dt><dd>[redacted]</dd>
              <dt>泄露字段</dt><dd>{{ report.q55Notifications.redactionFixture.leakedFields.join(' / ') || '无' }}</dd>
            </dl>
            <p class="local-banner">{{ report.q55Notifications.productionGap }}</p>
          </article>
        </div>
      </section>

      <section id="q56" class="panel block" aria-label="Q56 一键风险控制">
        <div class="section-head">
          <div><span class="q">Q56</span><h3>一键风险控制 · 八种操作预览与确认合同，执行数 0</h3></div>
          <span class="status-pill warn">仅预览 · 禁用执行</span>
        </div>
        <div class="risk-action-grid" role="group" aria-label="八种风险操作预览">
          <button v-for="action in report.q56RiskControls.actionMatrix.actions" :key="action.action" type="button"
                  :class="['risk-action', { selected: selectedRiskAction === action.action, emergency: action.emergency }]"
                  :aria-pressed="selectedRiskAction === action.action" @click="selectedRiskAction = action.action">
            <b>{{ action.title }}</b>
            <small>{{ action.emergency ? '紧急保护' : action.direction === 'none' ? '无方向' : sideName(action.direction) }} · {{ action.action }}</small>
          </button>
        </div>
        <template v-if="riskPreview && riskMatrixAction">
          <div class="risk-preview-head">
            <div><span class="tag warning">{{ riskPreview.provenance }}</span><h4>{{ riskPreview.title }}</h4></div>
            <span>环境 {{ riskPreview.environment }} · 方向 {{ sideName(riskPreview.direction) }} · executed={{ riskPreview.executed }} · networkCalled={{ riskPreview.networkCalled }}</span>
          </div>
          <p class="trace-line">
            快照 {{ riskPreview.snapshotId }} · 捕获 {{ riskPreview.snapshotCapturedAt }} · 到期 {{ riskPreview.snapshotExpiresAt }}（{{ riskPreview.snapshotMaxAgeSeconds }} 秒） · 对账 {{ riskPreview.reconciliationId }} @ {{ riskPreview.reconciliationCompletedAt }} · 排除策略 {{ riskPreview.excludedStrategyIds.join(' · ') || '无' }}
          </p>
          <div class="three-col">
            <article class="trace-card">
              <h4>范围与影响</h4>
              <dl class="kv">
                <dt>暂停新开仓</dt><dd>{{ boolName(riskPreview.pauseNewEntries) }}</dd>
                <dt>暂停研究</dt><dd>{{ boolName(riskPreview.researchPaused) }}</dd>
                <dt>撤销开仓单</dt><dd>{{ boolName(riskMatrixAction.cancelsOpeningOrders) }}</dd>
                <dt>平仓 / 只减仓</dt><dd>{{ boolName(riskMatrixAction.closesPositions) }} / {{ boolName(riskPreview.reduceOnlyCloseOrders) }}</dd>
                <dt>停止策略</dt><dd>{{ boolName(riskMatrixAction.stopsStrategies) }}</dd>
                <dt>紧急锁存</dt><dd>{{ boolName(riskPreview.emergencyLatch) }}</dd>
                <dt>操作后允许新增风险</dt><dd>{{ boolName(riskPreview.newRiskAllowedAfter) }}</dd>
                <dt>产品范围</dt><dd>{{ riskPreview.scope.product || '全部' }}</dd>
                <dt>预览前已暂停开仓</dt><dd>{{ boolName(riskPreview.newEntriesPausedBefore) }}</dd>
                <dt>未知订单状态</dt><dd>{{ riskPreview.unknownOrderStatuses.length }}</dd>
              </dl>
            </article>
            <article class="trace-card">
              <h4>手动仓位保护</h4>
              <p>默认策略 · {{ report.q56RiskControls.manualProtection.defaultManualPositionsExcluded ? '排除且不接管手动仓位' : '未排除' }}</p>
              <p>手动订单 {{ riskPreview.manualOrdersExcluded.join(' · ') }}</p>
              <p>手动持仓 {{ riskPreview.manualPositionsExcluded.join(' · ') }}</p>
              <p>任意预览触碰手动仓位 · {{ report.q56RiskControls.manualProtection.manualTouchedByAnyPreview }}</p>
              <p>接管尝试阻断 · {{ report.q56RiskControls.manualProtection.takeoverAttemptBlocked }} · {{ report.q56RiskControls.manualProtection.takeoverBlockers.join(' · ') }}</p>
              <p class="local-banner">真实资金需要显式确认。原生浏览器确认不足以替代范围复核与最终权益核账。</p>
            </article>
            <article class="trace-card">
              <h4>幂等与最终交易所状态</h4>
              <dl class="kv">
                <dt>预览 ID</dt><dd class="digest">{{ riskPreview.previewId }}</dd>
                <dt>幂等键</dt><dd class="digest">{{ riskPreview.idempotencyKey }}</dd>
                <dt>状态摘要</dt><dd class="digest">{{ riskPreview.stateDigest }}</dd>
                <dt>交易所最终状态</dt><dd>{{ riskPreview.exchangeFinalStatus }}</dd>
                <dt>同状态同预览</dt><dd>{{ report.q56RiskControls.idempotencyFixture.sameStatePreviewIdEqual }}</dd>
                <dt>同幂等键</dt><dd>{{ report.q56RiskControls.idempotencyFixture.sameIdempotencyKey }}</dd>
                <dt>变更后预览不同</dt><dd>{{ report.q56RiskControls.idempotencyFixture.changedStatePreviewIdDifferent }}</dd>
              </dl>
              <button type="button" class="danger-action" disabled>执行 {{ riskPreview.title }}（离线报告禁用）</button>
            </article>
          </div>
          <div class="three-col">
            <div>
              <h4 class="mini-title">计划命令 · {{ riskPreview.plannedCommands.length }} 项 · 未发送</h4>
              <p class="order-sequence">{{ riskPreview.plannedCommands.map(command => command.kind).join(' → ') }}</p>
              <div class="scroll compact-table">
                <table>
                  <thead><tr><th>类型</th><th>对象</th><th>方向</th><th>原量 / 已成交 / 剩余</th><th>purpose</th><th>reduceOnly</th></tr></thead>
                  <tbody>
                    <tr v-for="(command, index) in riskPreview.plannedCommands" :key="index">
                      <th>{{ command.kind }}</th>
                      <td>{{ command.orderId || command.positionId || command.strategyId || command.scope }}</td>
                      <td>{{ sideName(command.side || command.positionSide || command.orderSide) }}</td>
                      <td>{{ command.kind === 'cancel_order' ? `${amount(command.quantity, 4)} / ${amount(command.previewFilledQuantity, 4)} / ${amount(command.remainingQuantity, 4)}` : amount(command.quantity, 4) }}</td>
                      <td>{{ command.purpose || command.kind }}</td>
                      <td>{{ command.reduceOnly === undefined ? '—' : boolName(command.reduceOnly) }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
            <div>
              <h4 class="mini-title">受影响委托 · {{ riskPreview.ordersToCancel.length }} 项</h4>
              <div class="scroll compact-table">
                <table>
                  <thead><tr><th>订单</th><th>状态</th><th>用途</th><th>剩余 / 数量</th><th>策略</th></tr></thead>
                  <tbody>
                    <tr v-for="order in riskPreview.ordersToCancel" :key="order.orderId">
                      <th>{{ order.orderId }}</th>
                      <td><span class="tag warning">{{ order.status }}</span></td>
                      <td>{{ order.purpose }}</td>
                      <td>{{ amount(order.quantity - order.filledQuantity, 4) }} / {{ order.quantity }}</td>
                      <td>{{ order.strategyId }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
            <div>
              <h4 class="mini-title">受影响持仓 · {{ riskPreview.positionsToClose.length }} 项</h4>
              <div class="scroll compact-table">
                <table>
                  <thead><tr><th>持仓</th><th>品种 / 方向</th><th>数量</th><th>均价</th><th>归属</th></tr></thead>
                  <tbody>
                    <tr v-for="position in riskPreview.positionsToClose" :key="position.positionId">
                      <th>{{ position.positionId }}</th><td>{{ position.symbol }} / {{ sideName(position.side) }}</td>
                      <td>{{ position.contracts }}</td><td>{{ amount(position.averagePrice, 2) }}</td>
                      <td>{{ position.ownerType }} · {{ position.strategyId }}</td>
                    </tr>
                  </tbody>
                </table>
              </div>
            </div>
          </div>
          <p v-if="riskConfirmation" class="trace-line">
            确认夹具 · status {{ riskConfirmation.status }} · authorization {{ riskConfirmation.authorizationId.slice(0, 16) }}… · executed {{ riskConfirmation.executed }} · network {{ riskConfirmation.networkCalled }} · 命令 {{ riskConfirmation.plannedCommands.length }} 项。
          </p>
        </template>
        <div class="subhead"><div><span class="q">STATE</span><h4>部分成交、未知与权益核账夹具</h4></div></div>
        <div class="segmented" role="group" aria-label="风险最终状态夹具">
          <button v-for="key in finalStateKeys" :key="key" type="button" :aria-pressed="selectedFinalState === key"
                  @click="selectedFinalState = key">{{ key }}</button>
        </div>
        <article v-if="selectedFinalFixture" class="trace-card">
          <div class="card-head"><b>{{ selectedFinalFixture.status }}</b><span class="tag" :class="selectedFinalFixture.blocked ? 'bad' : 'ok'">{{ selectedFinalFixture.blocked ? '阻断待核对' : '已核对' }}</span></div>
          <p>模型执行 {{ selectedFinalFixture.executionPerformedByModel }} · 网络调用 {{ selectedFinalFixture.networkCalled }} · 自动重试 {{ selectedFinalFixture.automaticRetryAllowed }} · 手动重试 {{ selectedFinalFixture.manualRetryAllowed }} · 人工复核 {{ selectedFinalFixture.manualReviewRequired }}</p>
          <p>新增风险 {{ selectedFinalFixture.newRiskAllowed }} · 重试需先对账 {{ selectedFinalFixture.retryRequiresReconciliation }} · 最终权益 {{ selectedFinalFixture.finalEquityUsdt === undefined ? '未知' : amount(selectedFinalFixture.finalEquityUsdt, 2) }}</p>
          <p>最终证据 {{ selectedFinalFixture.evidenceVerified === undefined ? '旧版夹具未提供' : boolName(selectedFinalFixture.evidenceVerified) }} · 订单证据 {{ selectedFinalFixture.orderEvidenceCount ?? '—' }} · 目标证据 {{ selectedFinalFixture.targetEvidenceCount ?? '—' }} · 剩余目标 {{ selectedFinalFixture.remainingTargets ?? '—' }}</p>
          <p v-if="selectedFinalFixture.latencyFillOrderIds">撤单延迟成交 {{ selectedFinalFixture.latencyFillOrderIds.join(' · ') || '无' }} · 仓位/风险再对账需要 {{ boolName(selectedFinalFixture.positionRiskReconciliationRequired, '是', '否') }} · 已验证 {{ boolName(selectedFinalFixture.positionRiskReconciliationVerified, '是', '否') }} · 对账 ID {{ selectedFinalFixture.positionRiskReconciliationId || '无' }}</p>
          <p>原因 {{ selectedFinalFixture.reasons.join(' · ') || '无' }}</p>
        </article>
        <div class="two-col">
          <article class="trace-card" v-for="(fixture, name) in report.q56RiskControls.confirmationRecheckFixtures" :key="name">
            <div class="card-head"><b>确认时复核 · {{ name }}</b><span class="tag bad">{{ fixture.status }}</span></div>
            <p>allowed={{ fixture.allowed }} · executed={{ fixture.executed }} · networkCalled={{ fixture.networkCalled }} · 命令 {{ fixture.plannedCommands.length }} · 目标 {{ fixture.targetIds.length }}</p>
            <p>状态快照 {{ fixture.snapshotId }} · 对账 {{ fixture.reconciliationId }}</p>
            <p>拒绝原因 · {{ fixture.reasons.join(' · ') }}</p>
          </article>
        </div>
        <div class="two-col">
          <article class="trace-card fixture-box">
            <h4>真实资金确认夹具</h4>
            <p>无显式确认 · {{ report.q56RiskControls.realMoneyFixture.withoutExplicitConfirmation.status }} · {{ report.q56RiskControls.realMoneyFixture.withoutExplicitConfirmation.reasons.join(' · ') }} · 命令 {{ report.q56RiskControls.realMoneyFixture.withoutExplicitConfirmation.plannedCommands.length }}</p>
            <p>有显式确认 · {{ report.q56RiskControls.realMoneyFixture.withExplicitConfirmation.status }} · 目标 {{ report.q56RiskControls.realMoneyFixture.withExplicitConfirmation.targetIds.length }} · executed {{ report.q56RiskControls.realMoneyFixture.withExplicitConfirmation.executed }} · network {{ report.q56RiskControls.realMoneyFixture.withExplicitConfirmation.networkCalled }}</p>
          </article>
          <article class="trace-card">
            <h4>现有后端能力与缺口</h4>
            <p>已存在 · {{ report.q56RiskControls.cachedBackendCapabilities.existingActions.join(' · ') }}</p>
            <p>缺失 · {{ report.q56RiskControls.cachedBackendCapabilities.missingActions.join(' · ') }}</p>
            <p>后端活动状态 · {{ report.q56RiskControls.orderStatusPolicy.backendStatuses.join(' · ') }} · 终态 {{ report.q56RiskControls.orderStatusPolicy.terminalStatuses.join(' · ') }}</p>
            <p>未知订单状态阻断预览 · {{ report.q56RiskControls.orderStatusPolicy.unknownStatusBlocksPreview }} · 夹具 {{ report.q56RiskControls.unknownOrderStatusFixture.unknownOrderStatuses[0].orderId }} / {{ report.q56RiskControls.unknownOrderStatusFixture.unknownOrderStatuses[0].rawStatus }}</p>
            <p>所有平仓单 reduceOnly · {{ report.q56RiskControls.allCloseOrdersReduceOnly }} · 暂停中减仓仍保持暂停 · {{ report.q56RiskControls.pausedReductionFixture.stillPaused }}</p>
            <p>环境隔离策略 · 纳入 {{ report.q56RiskControls.strategyScopeFixture.includedDemoStrategy }} · 排除实盘 {{ report.q56RiskControls.strategyScopeFixture.excludedStrategyIds.join(' · ') }}</p>
            <p>账户隔离夹具 · allowed={{ report.q56RiskControls.accountIsolationFixture.allowed }} · {{ report.q56RiskControls.accountIsolationFixture.blockers.join(' · ') }}</p>
            <p>最终证据一一对应 · 目标 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresExactOneToOneTargetEvidence }} · 订单 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresExactOneToOneOrderEvidence }} · 去重 {{ report.q56RiskControls.reconciliationEvidencePolicy.duplicateEvidenceCannotVerify }}</p>
            <p>证据上下文绑定 · 目标/订单/权益 {{ report.q56RiskControls.reconciliationEvidencePolicy.bindsEachTargetOrderAndEquityEvidenceContext }} · 授权账户/环境 {{ report.q56RiskControls.reconciliationEvidencePolicy.bindsFinalStateToAuthorizationAccountAndEnvironment }} · 阻断永不放开新增风险 {{ report.q56RiskControls.reconciliationEvidencePolicy.blockedResultNeverAllowsNewRisk }}</p>
            <p>动作终态交叉校验 · 撤单终态 CANCELLED {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresCancelFinallyCancelled }} · 平仓终态 ALLTRADED 且全成交 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresCloseFinallyAllTradedWithFullFill }} · 授权/命令一致 {{ report.q56RiskControls.reconciliationEvidencePolicy.validatesAuthorizationActionAndCommandMetadataConsistency }}</p>
            <p>撤单数量守恒 · 预览已成交 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresCancelPreviewFilledQuantity }} · 最终已成交 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresCancelFinalFilledQuantity }} · 原量=已成交+撤销量 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresCancelQuantityConservation }} · 延迟成交后再对账 {{ report.q56RiskControls.reconciliationEvidencePolicy.requiresPositionRiskRereconciliationAfterLatencyFill }}</p>
          </article>
        </div>
      </section>

      <section id="q57" class="panel block" aria-label="Q57 服务器健康中心">
        <div class="section-head">
          <div><span class="q">Q57</span><h3>服务器健康中心 · 实际快照 10 项 UNKNOWN、4 项 STALE</h3></div>
          <span v-if="healthView === 'actual'" class="status-pill unknown">UNKNOWN · 未执行实时探针</span>
          <span v-else class="status-pill warning">健康策略夹具 · 非实时数据</span>
        </div>
        <div class="health-switch" role="group" aria-label="健康快照选择">
          <button type="button" :aria-pressed="healthView === 'actual'" @click="healthView = 'actual'">实际离线快照</button>
          <button v-for="[name, snapshot] in healthFixtures" :key="name" type="button"
                  :aria-pressed="healthView === name" @click="healthView = name">{{ name }} · {{ snapshot.overallStatus }}</button>
        </div>
        <template v-if="healthSnapshot">
          <div :class="['health-banner', healthSnapshot.overallStatus.toLowerCase()]">
            <div><small>overallStatus</small><strong>{{ statusName(healthSnapshot.overallStatus) }} · {{ healthSnapshot.overallStatus }}</strong></div>
            <div><small>正常</small><b>{{ healthSnapshot.counts.healthy }}</b></div>
            <div><small>降级</small><b>{{ healthSnapshot.counts.degraded }}</b></div>
            <div><small>过期</small><b>{{ healthSnapshot.counts.stale }}</b></div>
            <div><small>故障</small><b>{{ healthSnapshot.counts.down }}</b></div>
            <div><small>未知</small><b>{{ healthSnapshot.counts.unknown }}</b></div>
          </div>
          <p class="local-banner" v-if="healthView === 'actual'">实际快照来源为旧版本机快照与缓存行情，不包含 CPU、内存、WebSocket、实时备份、版本和重启探针。UNKNOWN 保持未知，绝不显示绿色。</p>
          <p class="local-banner" v-else>当前为 {{ healthView }} 确定性健康输入夹具，仅验证阈值和展示合同，不代表当前服务器状态。</p>
          <div class="scroll health-table">
            <table>
              <thead><tr><th>信号</th><th>状态</th><th>当前值</th><th>观测时间</th><th>年龄 / 阈值</th><th>来源</th><th>原因</th></tr></thead>
              <tbody>
                <tr v-for="check in healthSnapshot.checks" :key="check.key">
                  <th>{{ check.label }} <small class="mono">{{ check.key }}</small></th>
                  <td><span :class="['tag', check.status === 'HEALTHY' ? 'ok' : check.status === 'UNKNOWN' ? 'unknown' : 'bad']">{{ statusName(check.status) }}</span></td>
                  <td class="reason-cell">{{ check.value === null ? '未知 / null' : check.value === '' ? '空值（空字符串）' : typeof check.value === 'object' ? (Object.keys(check.value).length ? JSON.stringify(check.value) : '空对象（无键）') : check.value }}</td>
                  <td>{{ check.observedAtUtc ? clock(check.observedAtUtc) : '—' }}</td>
                  <td>{{ duration(check.ageSeconds) }} / {{ duration(check.maxAgeSeconds) }}</td>
                  <td class="reason-cell mono">{{ check.source || '—' }}</td>
                  <td class="reason-cell">{{ check.reason || '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </template>
        <div class="two-col">
          <article class="trace-card">
            <h4>缓存本地快照</h4>
            <dl class="kv">
              <dt>来源</dt><dd class="mono">{{ report.q57ServerHealth.localSnapshot.source }}</dd>
              <dt>时间</dt><dd>{{ clock(report.q57ServerHealth.localSnapshot.atUtc) }}</dd>
              <dt>报告时年龄</dt><dd>{{ duration(report.q57ServerHealth.localSnapshot.ageSecondsAtReport) }}</dd>
              <dt>活动 / 过期</dt><dd>{{ boolName(report.q57ServerHealth.localSnapshot.active) }} / {{ boolName(report.q57ServerHealth.localSnapshot.staleAtReport) }}</dd>
              <dt>研究任务</dt><dd>7 个完成 · {{ Object.keys(report.q57ServerHealth.localSnapshot.jobs).join(' / ') }}</dd>
              <dt>可用磁盘（快照）</dt><dd>{{ bytes(report.q57ServerHealth.localSnapshot.freeBytes) }}</dd>
              <dt>文件摘要</dt><dd class="digest">{{ report.q57ServerHealth.localSnapshot.fileSha256 }}</dd>
            </dl>
          </article>
          <article class="trace-card">
            <h4>重启恢复授权夹具</h4>
            <div class="recovery-grid">
              <div v-for="(fixture, name) in report.q57ServerHealth.recoveryFixtures" :key="name">
                <b>{{ name }}</b>
                <span>环境 {{ fixture.activeEnvironment }} · 模拟恢复 {{ boolName(fixture.demo.resumeAllowed) }} · 实盘恢复 {{ boolName(fixture.live.resumeAllowed) }}</span>
                <small>先对账 {{ boolName(fixture.demo.reconcileFirst) }} · 不补造停机交易 {{ boolName(fixture.fabricateMissedTrades) }} · 不重复订单 {{ boolName(!fixture.duplicateOrdersAllowed) }}</small>
              </div>
            </div>
            <p>本地 Windows 自启保持关闭 · windowsAutoStartEnabled = {{ report.q57ServerHealth.cachedEvidence.windowsAutoStartEnabled }}。</p>
          </article>
        </div>
      </section>

      <section id="q58" class="panel block" aria-label="Q58 全站视觉统一">
        <div class="section-head">
          <div><span class="q">Q58</span><h3>全站视觉统一 · 源码盘点与能力矩阵，浏览器验收未宣称完成</h3></div>
          <span class="status-pill warn">现有 1 · 部分 9 · 缺失 1</span>
        </div>
        <div class="coverage-strip">
          <div><small>保留品牌</small><b>{{ report.q58VisualSystem.policy.brand }}</b><span>品牌矩阵检查 existing</span></div>
          <div><small>主题合同</small><b>{{ report.q58VisualSystem.policy.requiredThemes.join(' / ') }}</b><span>深色主题尚未实现，不伪造通过</span></div>
          <div><small>浏览器验收</small><b>{{ boolName(report.q58VisualSystem.browserAcceptanceVerified, '已验证', '离线报告未宣称') }}</b><span>{{ report.q58VisualSystem.browserAcceptanceVerified ? '归档报告已标记验收通过' : '归档报告保持未宣称，独立 Playwright 1440 / 1024 / 390 smoke 结果另存' }}</span></div>
        </div>
        <div class="scroll">
          <table>
            <thead><tr><th>能力</th><th>状态</th><th>需求</th><th>证据</th><th>缺口</th></tr></thead>
            <tbody>
              <tr v-for="check in report.q58VisualSystem.matrix.checks" :key="check.key">
                <th>{{ check.key }}<br><small>{{ check.acceptanceTest }}</small></th>
                <td><span :class="['tag', check.status === 'existing' ? 'ok' : check.status === 'missing' ? 'bad' : 'warning']">{{ check.status }}</span></td>
                <td class="reason-cell">{{ check.requirement }}</td>
                <td class="reason-cell mono">{{ check.evidence.join('\n') }}</td>
                <td class="reason-cell">{{ check.gap || '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <div class="two-col">
          <article class="trace-card">
            <h4>视觉与交互政策</h4>
            <div class="chips">
              <span>主导航 {{ report.q58VisualSystem.policy.mainNavigation.join(' · ') }}</span>
              <span>最小宽度 {{ report.q58VisualSystem.policy.minimumViewportWidth }}px</span>
              <span>图表 {{ report.q58VisualSystem.policy.requiredChartActions.join(' / ') }}</span>
              <span>表格 {{ report.q58VisualSystem.policy.requiredTableActions.join(' / ') }}</span>
              <span>收益 {{ report.q58VisualSystem.policy.requiredMoneyFormat.join(' + ') }}</span>
              <span>状态 {{ report.q58VisualSystem.policy.requiredStateLabels.join(' / ') }}</span>
              <span>减少动态效果 {{ boolName(report.q58VisualSystem.policy.reducedMotion) }}</span>
            </div>
          </article>
          <article class="trace-card">
            <h4>验收视口矩阵</h4>
            <div class="viewport-grid">
              <span v-for="viewport in report.q58VisualSystem.matrix.viewports" :key="viewport.key">
                <b>{{ viewport.label }}</b>
                <code>{{ viewport.width }} × {{ viewport.height }}</code>
              </span>
            </div>
          </article>
        </div>
        <details class="fold">
          <summary>生产视觉缺口 · {{ report.q58VisualSystem.productionGaps.length }} 项</summary>
          <ul class="gap-list"><li v-for="gap in report.q58VisualSystem.productionGaps" :key="gap">{{ gap }}</li></ul>
        </details>
      </section>

      <section class="panel block audit" aria-label="第五轮来源、摘要与限制">
        <div class="section-head">
          <div><span class="q">AUDIT</span><h3>来源、摘要与限制</h3></div>
          <span class="note">Round 5 离线报告 · {{ report.id }}</span>
        </div>
        <div class="summary-grid">
          <div v-for="(value, key) in report.summary.keyResults" :key="key">
            <small>{{ key }}</small>
            <b>{{ typeof value === 'number' ? compact(value) : String(value) }}</b>
          </div>
        </div>
        <div class="source-grid">
          <div><small>frames</small><code>{{ report.data.framesSha256 }}</code></div>
          <div><small>base</small><code>{{ report.data.baseSha256 }}</code></div>
          <div><small>Round 3</small><code>{{ report.data.roundThree.fileSha256 }}</code></div>
          <div><small>Round 4</small><code>{{ report.data.roundFour.fileSha256 }}</code></div>
          <div><small>manifest</small><code>{{ report.manifest }}</code></div>
          <div><small>reportAsOf UTC</small><code>{{ report.data.reportAsOfUtc }}</code></div>
        </div>
        <details class="fold" open>
          <summary>报告限制 · {{ report.limitations.length }} 项</summary>
          <ul class="gap-list"><li v-for="item in report.limitations" :key="item">{{ item }}</li></ul>
        </details>
      </section>
    </template>
  </section>
</template>

<style scoped>
.round-five{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;min-width:0;container-type:inline-size;color:var(--ink);font-size:13px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
.round-five *,.round-five *::before,.round-five *::after{box-sizing:border-box;min-width:0}
.round-five>header,.section-head,.subhead,.card-head,.chips,.qnav,.segmented,.toolbar-line,.decision-head,.report-head,.risk-preview-head,.strategy-head{display:flex;align-items:center;flex-wrap:wrap;gap:8px 12px}
.round-five .outline-action{max-width:100%;height:auto;min-height:38px;white-space:normal;line-height:1.4;text-align:left;overflow-wrap:anywhere}
.round-five>header{align-items:center}
h2,h3,h4,h5,p,dl,dd,ul,pre{margin:0}
h2{font-size:20px}h2 small,h3 small,h4 small{color:var(--muted);font-weight:400}
h3{font-size:16px}h4{font-size:14px}
p,small,dt,li{font-size:12px;line-height:1.7;color:var(--muted);font-weight:400}
p{margin-top:6px}.stamp{margin-left:auto}
.badge,.status-pill,.tag{display:inline-block;padding:4px 8px;border-radius:4px;font-weight:600}
.badge{padding:4px 8px;border-radius:4px;background:var(--accent-soft);color:var(--accent)}
.status-pill{font-size:11px;white-space:nowrap;background:var(--paper);color:var(--muted)}
.status-pill.ok{background:var(--green-soft);color:var(--green)}.status-pill.warn,.status-pill.warning{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}
.status-pill.unknown{background:var(--paper);color:var(--muted);border:1px solid var(--line-strong)}
.block{padding:16px 20px}.lead{max-width:1120px}
.section-head{justify-content:space-between;margin-bottom:12px}.section-head>div:first-child{display:grid;gap:2px}.section-head h3{margin:0}
.q{color:var(--accent);font:600 11px/1.4 var(--mono);letter-spacing:.2px}
.note{text-align:right}
.console{display:grid;grid-template-columns:minmax(145px,.65fr) minmax(280px,1.45fr) minmax(360px,1.6fr);gap:16px 24px;padding:18px 20px;background:var(--console);border-radius:7px;color:var(--surface);--muted:var(--console-muted)}
.console small,.console p{color:var(--console-muted)}.console-lead,.console-decision{display:grid;align-content:start;gap:4px}
.console-lead strong{font:600 26px/1.15 var(--mono);color:var(--price-display)}.console-lead>span{font-size:12px;color:var(--console-muted)}
.console-decision h3{font-size:16px;line-height:1.45}.console-decision p{margin:0}.console-metrics{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 16px}
.console-metrics>div{padding-left:11px;border-left:1px solid var(--console-rule)}.console-metrics dd{color:var(--surface);font-weight:600}.console-metrics dd small{font-size:10px}.warn-text{color:var(--warning)}.console .warn-text{color:var(--price-display)}
.console-foot{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:6px 14px;padding-top:10px;margin:0;border-top:1px solid var(--console-rule)}.console-foot span{font:10px/1.5 var(--mono);overflow-wrap:anywhere}
.boundary-banner{display:grid;grid-template-columns:minmax(0,1.2fr) minmax(280px,.8fr);gap:8px 16px;padding:13px 16px;border:1px solid color-mix(in srgb,var(--warning) 35%,var(--line));border-left:4px solid var(--warning);border-radius:7px;background:color-mix(in srgb,var(--warning) 7%,var(--surface))}
.boundary-banner>div:first-child{display:flex;align-items:center;gap:9px}.boundary-banner strong{font-size:14px}.boundary-banner p{margin:0;align-self:center}.flag{display:inline-grid;place-items:center;min-width:44px;height:24px;padding:0 6px;border-radius:4px;background:var(--warning);color:white;font:700 10px var(--mono)}
.boundary-grid{grid-column:1/-1;display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}.boundary-grid span{padding:6px 8px;border:1px solid color-mix(in srgb,var(--warning) 22%,var(--line));border-radius:4px;background:var(--surface);color:var(--warning);font:10px/1.55 var(--mono)}
.qnav{position:sticky;top:68px;z-index:2;gap:4px;padding:7px;border:1px solid var(--line);border-radius:6px;background:color-mix(in srgb,var(--surface) 94%,transparent);box-shadow:var(--soft-shadow)}
.qnav a{padding:4px 7px;border-radius:4px;color:var(--muted);font-size:11px;white-space:nowrap}.qnav a:hover{background:var(--accent-soft);color:var(--accent)}
.round-five>section[id]{scroll-margin-top:126px}
.coverage-strip,.metric-grid,.schedule-grid,.summary-grid{display:grid;gap:10px;margin:12px 0}
.coverage-strip{grid-template-columns:repeat(3,minmax(0,1fr))}.schedule-grid{grid-template-columns:repeat(4,minmax(0,1fr))}
.coverage-strip article,.coverage-strip>div,.metric-grid article,.schedule-grid article,.summary-grid>div{display:grid;gap:3px;padding:11px 12px;border-top:3px solid var(--accent);border-radius:6px;background:var(--paper)}
.coverage-strip small,.metric-grid small,.schedule-grid small,.summary-grid small{color:var(--accent);font-weight:600}.coverage-strip b,.metric-grid strong,.schedule-grid b{font-size:16px}.summary-grid b{font:600 11px/1.5 var(--mono)}
.metric-grid{grid-template-columns:repeat(4,minmax(0,1fr))}.metric-grid.dense{margin-top:14px}.metric-grid strong{font-size:17px}.metric-grid span,.coverage-strip span,.schedule-grid span{color:var(--muted);font-size:11px;line-height:1.55}
.summary-grid{grid-template-columns:repeat(5,minmax(0,1fr))}.summary-grid>div{border-top-width:2px;background:var(--surface);border:1px solid var(--line)}.summary-grid small{color:var(--muted);overflow-wrap:anywhere}
.two-col,.three-col{display:grid;gap:12px;align-items:start;margin-top:12px}.two-col{grid-template-columns:repeat(2,minmax(0,1fr))}.three-col{grid-template-columns:repeat(3,minmax(0,1fr))}
.subhead{justify-content:space-between;margin:16px 0 8px;padding-top:14px;border-top:1px solid var(--line)}.subhead>div:first-child{display:flex;align-items:baseline;gap:7px}.subhead h4{margin:0}
.scroll{overflow:auto;max-width:100%;min-width:0;max-height:520px}.compact-table{max-height:360px}
table{width:100%;border-collapse:collapse;font-size:12px;white-space:nowrap;text-align:right}
th,td{padding:9px 7px;border-bottom:1px solid var(--line);vertical-align:top}thead th{position:sticky;top:0;z-index:1;color:var(--muted);background:var(--surface);font-weight:500}th:first-child{text-align:left}tbody th{text-align:left;max-width:240px;white-space:normal}tbody th small{display:block;font-size:10px}
.muted{opacity:.72}.reason-cell{white-space:normal;min-width:140px;max-width:310px;text-align:left}
.total-row{font-weight:650;background:var(--paper)}
aside{background:var(--paper);border-radius:6px;padding:13px;align-self:start}aside p{margin-top:5px}
.trace-card,article.trace-card{padding:13px;border:1px solid var(--line);border-radius:6px;background:var(--paper);min-width:0}.trace-card h4{margin-bottom:6px}
.fixture-box{background:color-mix(in srgb,var(--warning) 6%,var(--surface));border-color:color-mix(in srgb,var(--warning) 30%,var(--line))}
.bad-card{border-color:color-mix(in srgb,var(--red) 30%,var(--line));background:color-mix(in srgb,var(--red) 4%,var(--surface))}
.kv{display:grid;grid-template-columns:minmax(110px,.65fr) minmax(0,1.35fr);gap:5px 10px;margin:8px 0}.kv dt{color:var(--muted)}.kv dd{color:var(--ink);text-align:right;overflow-wrap:anywhere}.kv dd.digest,.digest{font:10px/1.55 var(--mono);color:var(--muted);white-space:normal;overflow-wrap:anywhere}
.segmented{gap:4px;margin:10px 0;padding:4px;border-radius:6px;background:var(--paper);width:fit-content;max-width:100%}.segmented button,.environment-switch button,.mode-card,.severity-strip button,.risk-action-grid button,.symbol-tabs button,.day-cell,.cycle-list button,.notification-row,.health-switch button,.layer-controls button{font:inherit;cursor:pointer}
.segmented button{padding:6px 9px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--muted);font-size:11px}.segmented button[aria-pressed=true]{border-color:var(--accent);background:var(--accent);color:white}.segmented.tight{margin:0}
.tag{font-size:10px;line-height:1.5}.tag.ok{background:var(--green-soft);color:var(--green)}.tag.bad{background:var(--red-soft);color:var(--red)}.tag.warning,.tag.fixture-tag{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}.tag.unknown{background:var(--paper);color:var(--muted);border:1px solid var(--line-strong)}
.local-banner{padding:10px 12px;margin-top:12px;border-left:3px solid var(--warning);border-radius:0 4px 4px 0;background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning)}
.warning-line{padding:8px 10px;border-radius:4px;background:var(--red-soft);color:var(--red)}
.gain{color:var(--green)}.loss{color:var(--red)}
.environment-switch{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px}.env-button{display:grid;gap:2px;padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--surface);text-align:left;color:var(--ink)}.env-button small{font-size:11px}.env-button.selected{border-color:var(--accent);box-shadow:inset 3px 0 var(--accent);background:var(--accent-soft)}.env-button.real.selected{border-color:var(--red);box-shadow:inset 3px 0 var(--red);background:var(--red-soft)}.check-line{display:flex;align-items:flex-start;gap:8px;margin-top:10px;color:var(--muted);font-size:12px}.check-line input{margin-top:4px}
.strategy-head,.report-head,.risk-preview-head,.decision-head{justify-content:space-between;margin:8px 0}.strategy-head>div,.report-head>div,.risk-preview-head>div{display:grid;gap:3px}.strategy-head code{font-size:11px;color:var(--muted)}
.chips{gap:5px}.chips>span{padding:4px 7px;border:1px solid var(--line);border-radius:4px;background:var(--paper);color:var(--muted);font-size:10px;line-height:1.5}
.layer-controls{display:flex;flex-wrap:wrap;gap:5px}.layer-controls button{padding:6px 8px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--muted);font-size:11px}.layer-controls button small{font:10px var(--mono);color:var(--faint)}.layer-controls button.active{border-color:var(--accent);background:var(--accent-soft);color:var(--accent);font-weight:600}.layer-controls button.fixture{border-style:dashed}
.toolbar-line{justify-content:space-between;margin:9px 0}.toolbar-line label{display:flex;align-items:center;gap:6px;color:var(--muted);font-size:11px}.toolbar-line select{padding:5px 8px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--ink)}
.symbol-tabs{display:flex;gap:5px;margin-bottom:6px}.symbol-tabs button{padding:5px 10px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--muted);font-size:11px}.symbol-tabs button[aria-pressed=true]{background:var(--accent);color:white;border-color:var(--accent)}
.chart-shell{padding:10px 12px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}.chart-caption{font-size:11px}
.marker-chart{display:block;width:100%;height:auto;min-height:230px;margin-top:4px}.axis-line{stroke:var(--line-strong);stroke-width:1}.grid-line{stroke:var(--line);stroke-width:1;stroke-dasharray:4 4}.axis-text,.empty-plot{fill:var(--muted);font:10px var(--mono)}.point-dot{fill:var(--accent);stroke:var(--surface);stroke-width:2;cursor:pointer}.point-ring{fill:none;stroke:var(--accent);stroke-width:2;pointer-events:none}.point-label{fill:var(--ink);font:10px var(--body-font);pointer-events:none}.plot-point:focus{outline:none}.plot-point:focus .point-dot{stroke:var(--ink);stroke-width:3}
.marker-layout,.notification-layout,.calendar-layout{display:grid;grid-template-columns:minmax(0,1fr) minmax(300px,.62fr);gap:12px;align-items:start;margin-top:10px}
.marker-list{display:grid;gap:5px;max-height:390px;overflow:auto}.marker-row{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:2px 10px;padding:8px 9px;border:1px solid var(--line);border-radius:5px;background:var(--surface);text-align:left;color:var(--ink)}.marker-row small{grid-column:1/-1;font-size:10px}.marker-row.selected{border-color:var(--accent);background:var(--accent-soft)}.empty-copy{font-size:11px}
.mode-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px}.mode-card{display:grid;gap:2px;padding:10px;border:1px solid var(--line);border-radius:6px;background:var(--surface);text-align:left;color:var(--ink)}.mode-card small{font-size:10px}.mode-card.selected{border-color:var(--accent);background:var(--accent-soft)}
.calendar-grid,.cycle-list{display:grid;gap:6px}.calendar-grid{grid-template-columns:repeat(5,minmax(0,1fr))}.day-cell,.cycle-list button{display:grid;gap:2px;padding:9px;border:1px solid var(--line);border-radius:5px;background:var(--surface);text-align:left;color:var(--ink)}.day-cell.selected,.cycle-list button.selected{border-color:var(--accent);background:var(--accent-soft)}.cycle-list button{grid-template-columns:1fr auto}.trade-line{display:grid;gap:2px;margin-top:8px;padding-top:8px;border-top:1px solid var(--line)}
.empty-state{display:grid;justify-items:start;gap:4px;padding:18px;border:1px dashed var(--line-strong);border-radius:6px;background:var(--paper)}.empty-state h4{font-size:15px}
.stage-list{display:grid;gap:6px}.stage-list article{padding:9px 10px;border:1px solid var(--line);border-radius:5px;background:var(--surface)}.stage-list article>div{display:flex;align-items:center;gap:7px}.stage-list b{font:600 11px var(--mono)}.stage-list small{display:block;font-size:10px}
.boundary-strip.compact{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;margin-top:12px;padding:9px 10px;border:1px solid var(--line);border-radius:5px;background:var(--paper)}.boundary-strip span{font:10px/1.55 var(--mono);color:var(--muted)}
.coverage-list{display:flex;flex-wrap:wrap;gap:5px;margin-top:12px}.coverage-list span{padding:4px 7px;border:1px solid var(--line);border-radius:4px;background:var(--paper);font:10px var(--mono);color:var(--muted)}.coverage-list span.covered{border-color:color-mix(in srgb,var(--green) 30%,var(--line));color:var(--green)}
.severity-strip{display:flex;flex-wrap:wrap;gap:6px;margin:10px 0}.severity-strip button,.health-switch button{padding:6px 10px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--muted);font-size:11px}.severity-strip button[aria-pressed=true],.health-switch button[aria-pressed=true]{border-color:var(--accent);background:var(--accent);color:white}
.notification-list{display:grid;gap:5px;max-height:520px;overflow:auto}.notification-row{display:grid;grid-template-columns:auto minmax(0,1fr) auto;align-items:center;gap:9px;padding:9px;border:1px solid var(--line);border-left:3px solid var(--line-strong);border-radius:5px;background:var(--surface);text-align:left;color:var(--ink)}.notification-row span:not(.tag){display:grid}.notification-row.emergency{border-left-color:var(--red)}.notification-row.important{border-left-color:var(--warning)}.notification-row.selected{border-color:var(--accent);background:var(--accent-soft)}.notification-row em{font:600 11px var(--mono);color:var(--muted);font-style:normal}
.risk-action-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:7px}.risk-action{display:grid;gap:2px;padding:10px;border:1px solid var(--line);border-radius:5px;background:var(--surface);text-align:left;color:var(--ink)}.risk-action small{font-size:10px}.risk-action.selected{border-color:var(--accent);background:var(--accent-soft)}.risk-action.emergency.selected,.risk-action.emergency{border-color:color-mix(in srgb,var(--red) 40%,var(--line))}
.danger-action{margin-top:8px;padding:8px 11px;border:1px solid var(--line);border-radius:5px;background:var(--red-soft);color:var(--red);cursor:not-allowed}
.mini-title{margin:12px 0 6px}.trace-line{padding:8px 10px;margin-top:10px;border-radius:4px;background:var(--paper);font:11px/1.6 var(--mono);color:var(--muted)}
.order-sequence{padding:7px 9px;margin-bottom:6px;border-radius:4px;background:var(--console);color:var(--console-up);font:10px/1.55 var(--mono);overflow-wrap:anywhere}.block-note{display:block;margin-top:3px;font-family:var(--mono)}
.health-switch{display:flex;flex-wrap:wrap;gap:5px}.health-banner{display:grid;grid-template-columns:minmax(190px,1.5fr) repeat(5,minmax(64px,.45fr));gap:8px;padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}.health-banner>div{display:grid;gap:2px}.health-banner strong{font:600 17px var(--mono)}.health-banner b{font:600 17px var(--mono)}.health-banner.unknown{border-left:4px solid var(--line-strong)}.health-banner.healthy{border-left:4px solid var(--green)}.health-banner.stale,.health-banner.degraded{border-left:4px solid var(--warning)}.health-banner.down{border-left:4px solid var(--red)}
.health-table{margin-top:10px}.recovery-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:6px}.recovery-grid>div{display:grid;gap:2px;padding:8px;border:1px solid var(--line);border-radius:4px;background:var(--surface)}.recovery-grid b{font:600 10px var(--mono)}.recovery-grid small{font-size:10px}
.viewport-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px}.viewport-grid span{display:grid;gap:2px;padding:7px;border:1px solid var(--line);border-radius:4px;background:var(--surface)}.viewport-grid code{font:11px var(--mono);color:var(--muted)}
.fold{margin-top:12px;padding-top:10px;border-top:1px solid var(--line)}.fold summary{cursor:pointer;font-size:13px;font-weight:600}.gap-list{padding-left:19px;margin-top:8px}.gap-list li{margin:4px 0}
.source-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:7px;margin:10px 0}.source-grid>div{display:grid;gap:3px;padding:8px;border-radius:4px;background:var(--paper)}.source-grid code{font:10px/1.55 var(--mono);color:var(--muted);overflow-wrap:anywhere}
.audit .fold{margin-top:14px}
@container (max-width:1220px){
  .console{grid-template-columns:minmax(140px,.6fr) minmax(0,1.4fr)}.console-metrics{grid-column:1/-1}
  .metric-grid,.schedule-grid,.summary-grid{grid-template-columns:repeat(3,minmax(0,1fr))}
}
@container (max-width:900px){
  .boundary-banner,.two-col,.three-col,.marker-layout,.notification-layout,.calendar-layout{grid-template-columns:minmax(0,1fr)}
  .coverage-strip,.boundary-grid,.risk-action-grid,.mode-grid,.source-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
  .marker-layout aside,.notification-layout aside,.calendar-layout aside{max-height:none}
  .qnav{position:static}.health-banner{grid-template-columns:repeat(3,minmax(0,1fr))}.health-banner>div:first-child{grid-column:1/-1}.calendar-grid{grid-template-columns:repeat(3,minmax(0,1fr))}
}
@container (max-width:680px){
  .stamp{margin-left:0}.console{grid-template-columns:minmax(0,1fr);padding:14px}.metric-grid,.schedule-grid,.summary-grid,.coverage-strip,.boundary-grid,.risk-action-grid,.mode-grid,.source-grid,.environment-switch,.recovery-grid,.viewport-grid{grid-template-columns:minmax(0,1fr)}
  .block{padding:13px}.boundary-banner{padding:12px}.health-banner{grid-template-columns:repeat(2,minmax(0,1fr))}.calendar-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
  .kv{grid-template-columns:minmax(90px,.8fr) minmax(0,1.2fr)}.section-head{align-items:flex-start}.subhead{align-items:flex-start}
  .qnav{gap:3px;padding:5px}.qnav a{font-size:10px}.marker-chart{min-height:190px}.segmented{width:100%}.segmented button{flex:1 1 calc(50% - 4px)}
  .notification-row{grid-template-columns:auto minmax(0,1fr)}.notification-row em{grid-column:2}.health-switch button{flex:1 1 calc(50% - 3px)}
}
@container (max-width:380px){
  .health-banner,.calendar-grid,.notification-row{grid-template-columns:minmax(0,1fr)}
  .kv{grid-template-columns:minmax(0,1fr)}.kv dd{text-align:left}.coverage-list span{width:100%}
  .console-metrics{grid-template-columns:minmax(0,1fr)}
}
@media (prefers-reduced-motion:reduce){*{animation:none !important;transition:none !important}}
</style>
