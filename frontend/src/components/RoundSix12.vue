<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'
import { boolean, finite, iso, text, validRoundSixReport } from '../../config/roundSix.js'

const props = defineProps({ offlineReport: Object })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')
const blockerQuestion = ref('all')
const blockerSearch = ref('')
const evidenceQuestion = ref('all')
const evidenceLevel = ref('all')

const report = computed(() => {
  const value = embedded ? props.offlineReport : latest.value
  return validRoundSixReport(value) ? value : null
})

const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})
const clock = value => iso(value) ? timeFormatter.format(new Date(value)) : '—'
const amount = (value, digits = 2) => finite(value)
  ? value.toLocaleString('zh-CN', { minimumFractionDigits: digits, maximumFractionDigits: digits })
  : '—'
const boolName = (value, yes = '是', no = '否') => value ? yes : no
const readableKey = value => String(value)
  .replace(/([a-z0-9])([A-Z])/g, '$1 $2')
  .replaceAll('_', ' ')
const statusName = value => ({
  PASS: '通过', FAIL: '未通过', UNKNOWN: '未核验', PARTIAL: '部分具备', MISSING: '缺失',
  ALLOW: '允许', ALLOWED: '允许', DENY: '拒绝', DENIED: '拒绝', MODEL_VERIFIED: '本地模型已核验',
  BLOCKED: '阻断', NOT_READY: '未就绪', NOT_ACCEPTED: '未验收',
}[value] ?? value)
const evidenceKindName = value => ({
  deterministic_offline_fixture: '确定性离线夹具',
  cached_historical_evidence: '缓存历史证据',
  repository_source_evidence: '仓库源码证据',
  missing_server_evidence: '缺失的服务器证据',
}[value] ?? value)
const evidenceLevelName = value => ({
  offline_fixture: '离线夹具', cached_historical: '历史缓存',
  source_contract: '源码契约', unverified: '未核验',
}[value] ?? value)
const categoryName = value => ({
  tradingCore: '交易核心', profitResearch: '盈利研究', pagesAndOperations: '页面与持续运行',
}[value] ?? value)
const tierName = value => ({
  exploration: '探索级', validation: '验证级', qualified: '合格级',
}[value] ?? value)
const gateKeyName = value => ({
  deployment: '部署验证', dataIntegrity: '数据完整性',
  riskControl: '风险控制', ledgerConsistency: '账本一致性',
}[value] ?? readableKey(value))
const gateLabel = value => ({
  stagedDelivery: '分阶段交付',
  profitabilityGates: '正式盈利门槛',
  separateAcceptance: '工程与盈利分开验收',
  tieredSimulation: '分级模拟权限',
  singleShadow: '单一影子账户',
  lifecycle: 'V12 独立生命周期',
  resourceScheduling: '资源与优先级',
  aiIsolation: 'AI 与生产隔离',
  faultRecovery: '异常保护与恢复',
  releaseRollback: '发布与回滚',
  finalAcceptance: '三十项最终验收',
  migration: '旧影子迁移决定',
}[value] ?? readableKey(value))

function checkLabel(item) {
  if (text(item)) return item
  if (!item || typeof item !== 'object') return '—'
  return item.label ?? item.key ?? item.name ?? Object.values(item).filter(text).join(' · ')
}
function compactValue(value) {
  if (value === null || value === undefined) return '未知'
  if (boolean(value)) return value ? 'true' : 'false'
  if (Array.isArray(value)) return value.map(compactValue).join(' / ') || '无'
  if (typeof value === 'object') {
    return Object.entries(value).map(([key, item]) => `${readableKey(key)}=${compactValue(item)}`).join(' · ')
  }
  return String(value)
}

const permissionEntries = computed(() => report.value
  ? Object.entries(report.value.permissions) : [])
const gates = computed(() => report.value?.readiness.gates ?? [])
const gatesByQuestion = computed(() => new Map(gates.value.map(gate => [gate.question, gate])))
const blockerTotal = computed(() => report.value?.blockers.length ?? 0)
const localGateCount = computed(() => gates.value.filter(gate => gate.localPassed).length)
const serverCurrentEvidenceCount = computed(() => report.value
  ? report.value.evidenceRegistry.filter(item =>
    item.supportsServerAcceptance || item.evidenceKind === 'server_observation').length
  : 0)
const q70Cells = computed(() => report.value
  ? report.value.q70FinalAcceptance.matrix.flatMap(row => Object.values(row.criteria))
  : [])
const localCriteriaCount = computed(() => q70Cells.value.filter(cell => cell.passed).length)
const evidenceQuestions = computed(() => report.value
  ? [...new Set(report.value.evidenceRegistry.map(item => item.question))] : [])
const evidenceLevels = computed(() => report.value
  ? [...new Set(report.value.evidenceRegistry.map(item => item.evidenceLevel))] : [])
const visibleEvidence = computed(() => report.value
  ? report.value.evidenceRegistry.filter(item =>
    (evidenceQuestion.value === 'all' || item.question === evidenceQuestion.value) &&
    (evidenceLevel.value === 'all' || item.evidenceLevel === evidenceLevel.value))
  : [])
const blockerQuestions = computed(() => report.value
  ? [...new Set(report.value.blockers.map(item => item.question))] : [])
const visibleBlockers = computed(() => {
  const query = blockerSearch.value.trim().toLowerCase()
  return (report.value?.blockers ?? []).filter(item =>
    (blockerQuestion.value === 'all' || item.question === blockerQuestion.value) &&
    (!query || [item.id, item.code, item.summary, ...item.requiredEvidence]
      .join(' ').toLowerCase().includes(query)))
})
const readinessCards = computed(() => {
  if (!report.value) return []
  const definitions = [
    { key: 'delivery', label: '分阶段本地交付', questions: ['Q59'] },
    { key: 'simulation', label: '统一模拟与权限分级', questions: ['Q60', 'Q63', 'Q64'] },
    { key: 'profit', label: '独立盈利验证', questions: ['Q61', 'Q62'] },
    { key: 'safety', label: '持续运行与故障保护', questions: ['Q65', 'Q66', 'Q67', 'Q68'] },
    { key: 'release', label: '生产发布与安全回滚', questions: ['Q69'] },
    { key: 'acceptance', label: '最终验收与旧账迁移', questions: ['Q70', 'Q71'] },
  ]
  return definitions.map(card => {
    const items = card.questions.map(question => gatesByQuestion.value.get(question)).filter(Boolean)
    const localPassed = items.filter(item => item.localPassed).length
    return {
      ...card,
      localPassed,
      total: items.length,
      localStatus: localPassed === items.length ? 'MODEL_VERIFIED' : 'BLOCKED',
      serverStatus: 'UNKNOWN',
      missing: items.flatMap(item => item.missing),
      evidenceIds: [...new Set(items.flatMap(item => item.evidenceIds))],
    }
  })
})

const q59 = computed(() => report.value?.q59StagedDelivery)
const q60 = computed(() => report.value?.q60UnifiedSimulation)
const q61 = computed(() => report.value?.q61ProfitabilityGates)
const q62 = computed(() => report.value?.q62SeparateAcceptance)
const q63 = computed(() => report.value?.q63TieredSimulation)
const q64 = computed(() => report.value?.q64SingleShadow)
const q65 = computed(() => report.value?.q65Lifecycle)
const q66 = computed(() => report.value?.q66ResourceScheduling)
const q67 = computed(() => report.value?.q67AiIsolation)
const q68 = computed(() => report.value?.q68FaultRecovery)
const q69 = computed(() => report.value?.q69ReleaseRollback)
const q70 = computed(() => report.value?.q70FinalAcceptance)
const q71 = computed(() => report.value?.q71Migration)

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-six', {
      signal: controller.signal, timeout: 12000,
    })
    if (controller.signal.aborted) return
    if (!validRoundSixReport(data)) throw new Error()
    latest.value = data
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    error.value = [401, 403].includes(status) ? '当前账户无权查看第六轮本地证据报告。' :
      [404, 503].includes(status) ? '第六轮本地证据报告暂不可用，请检查本机报告与登录服务。' :
        '第六轮本地证据读取失败或严格校验未通过。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-six" aria-label="V12 第六轮开发、部署与验收">
    <header>
      <h2>开发、部署与验收 <small>V12 · 第六轮</small></h2>
      <span class="badge">本地离线 · 0 网络调用 · 0 发布 / 回滚 / 迁移执行</span>
      <small v-if="report" class="stamp">
        报告时点 {{ clock(report.data.reportAsOf ?? report.data.reportAsOfUtc) }} 北京时间
      </small>
      <button v-if="!embedded" type="button" class="outline-action" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>

    <p v-if="error || (embedded && !report)" role="alert" class="panel block loss">
      {{ error || '此离线报告未通过第六轮严格校验，无法展示。' }}
    </p>
    <p v-else-if="loading && !report" role="status" class="panel block">正在读取第六轮本地证据报告…</p>

    <template v-if="report">
      <section class="console" aria-label="第六轮结论总览">
        <div class="console-lead">
          <small>生产验收门</small>
          <strong>NOT READY</strong>
          <span>productionAcceptance = {{ report.productionAcceptance }}</span>
        </div>
        <div class="console-decision">
          <span class="q">SUMMARY · {{ report.schemaVersion }}</span>
          <h3>{{ report.summary.decision }}</h3>
          <p>本地契约与确定性夹具可复核。当前服务器、真实模拟成交、重启恢复与回滚演练未核验，不能据此宣称生产验收通过。</p>
        </div>
        <dl class="console-metrics">
          <div><dt>本地模型门 / 全部门</dt><dd>{{ localGateCount }} / {{ gates.length }}</dd></div>
          <div><dt>未解决阻断项</dt><dd>{{ blockerTotal }}</dd></div>
          <div><dt>证据登记 / L3 当前服务器</dt><dd>{{ report.evidenceRegistry.length }} / {{ serverCurrentEvidenceCount }}</dd></div>
          <div><dt>Q70 本地标准 / 正式验收</dt><dd>{{ localCriteriaCount }} / 210 · 0 / 30</dd></div>
          <div><dt>服务器核验</dt><dd class="warn-text">{{ report.serverVerification.status }}</dd></div>
          <div><dt>生产验收 / 实盘授权</dt><dd>{{ boolName(report.productionAcceptance, '是', '否') }} / {{ boolName(report.realTradingAuthorized, '是', '否') }}</dd></div>
        </dl>
        <p class="console-foot">
          <span>ID {{ report.id }}</span><span>schema {{ report.schemaVersion }}</span>
          <span>mode {{ report.mode }}</span><span>permissions 全部 false</span>
          <span>promotion {{ report.promotion }}</span>
        </p>
      </section>

      <section class="boundary-banner" role="note" aria-label="本地证据与服务器核验边界">
        <div>
          <span class="flag">LOCAL</span>
          <strong>本地证据可审查 · 生产验收 false</strong>
        </div>
        <p>证据登记仅包含源码、历史缓存和确定性夹具。L3 当前服务器证据为 0，服务器状态保持 UNKNOWN，所有执行权限为 false。</p>
        <div class="boundary-grid">
          <span v-for="[key, value] in permissionEntries" :key="key">{{ key }} = {{ value }}</span>
          <span>connectionAttemptedByRunner = {{ report.connectionAttemptedByRunner }}</span>
          <span>serverVerification.verified = {{ report.serverVerification.verified }}</span>
          <span>serverVerification.current = {{ report.serverVerification.current ?? 'UNKNOWN' }}</span>
          <span>L3 SERVER CURRENT = {{ serverCurrentEvidenceCount }}</span>
          <span>supportsServerAcceptance = false × {{ report.evidenceRegistry.length }}</span>
        </div>
      </section>

      <nav class="qnav" aria-label="第六轮 Q59 至 Q71 章节">
        <a href="#readiness">就绪门</a><a href="#blockers">阻断项</a><a href="#evidence">证据登记</a>
        <a v-for="number in 13" :key="number" :href="'#q' + (number + 58)">Q{{ number + 58 }}</a>
      </nav>

      <section id="readiness" class="panel block" aria-label="最终就绪门">
        <div class="section-head">
          <div><span class="q">READINESS</span><h3>六组最终就绪摘要 · 本地结果与服务器未核验分开</h3></div>
          <span class="status-pill unknown">{{ report.readiness.status }} · {{ report.readiness.acceptedGateCount }} 门通过</span>
        </div>
        <div class="readiness-grid">
          <article v-for="card in readinessCards" :key="card.key" class="readiness-card">
            <small>{{ card.questions.join(' · ') }}</small>
            <h4>{{ card.label }}</h4>
            <dl class="kv">
              <dt>本地证据</dt><dd><span :class="['tag', card.localStatus === 'MODEL_VERIFIED' ? 'ok' : 'warning']">{{ statusName(card.localStatus) }}</span> {{ card.localPassed }} / {{ card.total }}</dd>
              <dt>服务器证据</dt><dd><span class="tag unknown">{{ card.serverStatus }}</span></dd>
              <dt>未满足原因</dt><dd>{{ card.missing.slice(0, 2).join('；') }}</dd>
            </dl>
          </article>
        </div>
        <div class="scroll compact-table">
          <table>
            <thead><tr><th>门</th><th>本地状态</th><th>服务器状态</th><th>正式通过</th><th>阻断</th><th>证据</th><th>缺失证据</th></tr></thead>
            <tbody>
              <tr v-for="gate in gates" :key="gate.id">
                <th><b>{{ gate.id }} · {{ gate.question }}</b><small>{{ gate.label }}</small></th>
                <td><span :class="['tag', gate.localPassed ? 'ok' : 'warning']">{{ statusName(gate.localStatus) }}</span></td>
                <td><span class="tag unknown">{{ gate.serverStatus }}</span></td>
                <td>{{ boolName(gate.passed) }}</td>
                <td>{{ boolName(gate.blocking) }}</td>
                <td class="digest">{{ gate.evidenceIds.join(' · ') }}</td>
                <td class="reason-cell">{{ gate.missing.join('；') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section id="blockers" class="panel block" aria-label="阻断项">
        <div class="section-head">
          <div><span class="q">BLOCKERS</span><h3>阻断项 · 当前 {{ visibleBlockers.length }} / {{ report.blockers.length }} 条</h3></div>
          <span class="status-pill warning">全部未解决 · 无执行动作</span>
        </div>
        <div class="filters">
          <label>章节
            <select :value="blockerQuestion" aria-label="按问题筛选阻断项" @change="blockerQuestion = $event.target.value">
              <option value="all">全部 Q59–Q71</option>
              <option v-for="item in blockerQuestions" :key="item" :value="item">{{ item }}</option>
            </select>
          </label>
          <label>关键词
            <input :value="blockerSearch" type="search" aria-label="搜索阻断项" placeholder="编号、原因或所需证据" @input="blockerSearch = $event.target.value">
          </label>
        </div>
        <div class="blocker-list">
          <article v-for="blocker in visibleBlockers" :key="blocker.id" class="blocker-card">
            <div class="card-head">
              <b>{{ blocker.question }} · {{ blocker.code }}</b>
              <span class="tag bad">{{ statusName(blocker.severity) }}</span>
              <span class="tag warning">未解决</span>
            </div>
            <p>{{ blocker.summary }}</p>
            <small>所需证据 · {{ blocker.requiredEvidence.join('；') }}</small>
            <small>关联证据 · {{ blocker.evidenceIds.join(' · ') }}</small>
          </article>
        </div>
        <p v-if="!visibleBlockers.length" class="empty-state">当前筛选没有阻断项。</p>
      </section>

      <section id="evidence" class="panel block" aria-label="证据登记册">
        <div class="section-head">
          <div><span class="q">EVIDENCE REGISTRY</span><h3>证据登记册 · 当前 {{ visibleEvidence.length }} / {{ report.evidenceRegistry.length }} 条</h3></div>
          <span class="status-pill unknown">当前服务器证据 0 条</span>
        </div>
        <div class="filters">
          <label>章节
            <select :value="evidenceQuestion" aria-label="按问题筛选证据" @change="evidenceQuestion = $event.target.value">
              <option value="all">全部问题</option>
              <option v-for="item in evidenceQuestions" :key="item" :value="item">{{ item }}</option>
            </select>
          </label>
          <label>证据级别
            <select :value="evidenceLevel" aria-label="按证据级别筛选" @change="evidenceLevel = $event.target.value">
              <option value="all">全部级别</option>
              <option v-for="item in evidenceLevels" :key="item" :value="item">{{ evidenceLevelName(item) }}</option>
            </select>
          </label>
        </div>
        <div class="evidence-grid">
          <article v-for="item in visibleEvidence" :key="item.id" class="evidence-card">
            <div class="card-head">
              <b>{{ item.question }} · {{ item.label }}</b>
              <span :class="['tag', item.evidenceLevel === 'unverified' ? 'unknown' : 'warning']">{{ evidenceLevelName(item.evidenceLevel) }}</span>
            </div>
            <p>{{ item.description }}</p>
            <dl class="kv">
              <dt>证据 ID</dt><dd class="mono">{{ item.id }}</dd>
              <dt>类别</dt><dd>{{ evidenceKindName(item.evidenceKind) }}</dd>
              <dt>来源</dt><dd><code>{{ item.source }}</code></dd>
              <dt>文件 SHA-256</dt><dd class="digest">{{ item.sha256 ?? '—（服务器当前状态未采集）' }}</dd>
              <dt>支持服务器验收</dt><dd>{{ item.supportsServerAcceptance }}</dd>
            </dl>
          </article>
        </div>
      </section>

      <section id="q59" class="panel block" aria-label="Q59 分阶段开发、测试及上线">
        <div class="section-head"><div><span class="q">Q59</span><h3>分阶段开发、测试及上线</h3></div><span class="status-pill unknown">服务器发布未核验</span></div>
        <div class="metric-grid">
          <article><small>阶段</small><strong>{{ q59.stages.length }}</strong><span>V12.1–V12.8</span></article>
          <article><small>本地检查</small><strong>{{ boolName(q59.gate.allLocalChecksPassed) }}</strong><span>全部本地检查结果</span></article>
          <article><small>部分发布</small><strong>{{ boolName(q59.gate.partialReleaseAllowed) }}</strong><span>仅本地获准部分</span></article>
          <article><small>服务器发布</small><strong>{{ boolName(q59.gate.serverReleaseAllowed) }}</strong><span>{{ q59.gate.reasons.join('；') }}</span></article>
        </div>
        <div class="scroll">
          <table>
            <thead><tr><th>版本</th><th>交付内容</th><th>历史部署记载</th><th>本地状态</th><th>服务器状态</th><th>证据</th></tr></thead>
            <tbody><tr v-for="stage in q59.stages" :key="stage.version">
              <th>{{ stage.version }}</th><td class="reason-cell">{{ stage.deliverable }}</td>
              <td class="reason-cell">{{ stage.historicalDeployment }}</td><td>{{ stage.localStatus }}</td>
              <td><span class="tag unknown">{{ stage.serverStatus }}</span></td><td class="digest">{{ stage.evidenceId }}</td>
            </tr></tbody>
          </table>
        </div>
        <p class="local-banner">夹具自检 · {{ q59.fixtureSelfCheck.provenance }} · 通过 {{ boolName(q59.fixtureSelfCheck.passed) }} · 拒绝案例 {{ q59.fixtureSelfCheck.rejectedCases.length }}</p>
      </section>

      <section id="q60" class="panel block" aria-label="Q60 统一 200 USDT 模拟验证">
        <div class="section-head"><div><span class="q">Q60</span><h3>统一 200 USDT 模拟验证</h3></div><span class="status-pill unknown">账户与账本当前值未核验</span></div>
        <div class="metric-grid">
          <article><small>统一预算</small><strong>{{ amount(q60.policy.budgetUsdt, 0) }} USDT</strong><span>影子与模拟盘分别核算</span></article>
          <article><small>合并收益相加</small><strong>{{ boolName(q60.policy.combinedPnlAdditionAllowed) }}</strong><span>combinedPnlUsdt = {{ q60.pnlAggregation.combinedPnlUsdt }}</span></article>
          <article><small>允许比较差额</small><strong>{{ boolName(q60.pnlAggregation.comparisonDeltaPermitted) }}</strong><span>差异可计算，结果不可相加</span></article>
          <article><small>单笔计划风险</small><strong>{{ amount(q60.policy.singleRiskUsdt, 0) }} USDT</strong><span>统一预算约束</span></article>
          <article><small>组合计划风险</small><strong>{{ amount(q60.policy.portfolioRiskUsdt, 0) }} USDT</strong><span>跨产品共同约束</span></article>
          <article><small>回撤研究预算</small><strong>{{ amount(q60.policy.maxDrawdownPct, 0) }}%</strong><span>超出进入研究保护</span></article>
          <article><small>双环境独立账本</small><strong>{{ boolName(q60.policy.shadowSeparateLedger) }} / {{ boolName(q60.policy.demoSeparateLedger) }}</strong><span>影子 / 模拟盘</span></article>
          <article><small>夹具自检</small><strong>{{ boolName(q60.fixtureSelfCheck.passed) }}</strong><span>示例净额 {{ amount(q60.fixtureSelfCheck.shadowPnlUsdt) }} / {{ amount(q60.fixtureSelfCheck.demoPnlUsdt) }} USDT</span></article>
        </div>
        <div class="two-col">
          <article class="trace-card" v-for="key in ['shadow', 'demo']" :key="key">
            <h4>{{ key === 'shadow' ? '内部影子账户' : 'OKX 模拟盘' }}</h4>
            <dl class="kv">
              <dt>初始预算</dt><dd>{{ amount(q60.accountBoundaries[key].initialBudgetUsdt, 0) }} USDT</dd>
              <dt>独立账本必需</dt><dd>{{ boolName(q60.accountBoundaries[key].independentLedgerRequired) }}</dd>
              <dt>{{ key === 'shadow' ? '允许交易所订单' : '允许真实订单' }}</dt>
              <dd>{{ boolName(key === 'shadow' ? q60.accountBoundaries[key].exchangeOrdersAllowed : q60.accountBoundaries[key].realOrdersAllowed) }}</dd>
              <dt>当前服务器状态</dt><dd><span class="tag unknown">{{ q60.accountBoundaries[key].serverCurrent ?? 'UNKNOWN' }}</span></dd>
            </dl>
          </article>
        </div>
      </section>

      <section id="q61" class="panel block" aria-label="Q61 正式盈利验证门槛">
        <div class="section-head"><div><span class="q">Q61</span><h3>正式盈利验证门槛 · 达天数与笔数只开启正式复核</h3></div><span class="status-pill unknown">尚无盈利验证结论</span></div>
        <div class="metric-grid">
          <div v-for="(value, key) in q61.thresholds" :key="key"><small>{{ readableKey(key) }}</small><strong>{{ compactValue(value) }}</strong></div>
        </div>
        <div class="two-col">
          <article class="trace-card">
            <div class="card-head"><h4>历史与样本外门槛</h4><span class="tag warning">{{ statusName('UNKNOWN') }}</span></div>
            <div class="scroll compact-table"><table>
              <thead><tr><th>指标</th><th>比较</th><th>阈值</th><th>观察值</th><th>状态</th></tr></thead>
              <tbody><tr v-for="criterion in q61.historicalGate.criteria" :key="criterion.key">
                <th>{{ criterion.label ?? readableKey(criterion.key) }}</th><td>{{ criterion.comparator }}</td>
                <td>{{ compactValue(criterion.threshold) }}</td><td>{{ compactValue(criterion.observed) }}</td>
                <td><span :class="['tag', criterion.status === 'PASS' ? 'ok' : criterion.status === 'FAIL' ? 'bad' : 'unknown']">{{ statusName(criterion.status) }}</span></td>
              </tr></tbody>
            </table></div>
          </article>
          <article class="trace-card">
            <div class="card-head"><h4>前向复核</h4><span class="tag unknown">{{ statusName('UNKNOWN') }}</span></div>
            <dl class="kv">
              <dt>有效观察日</dt><dd>{{ q61.actualObservation.validDays ?? '未知' }} / ≥ {{ q61.forwardReviewGate.validDaysThreshold }}</dd>
              <dt>完整平仓</dt><dd>{{ q61.actualObservation.closedTrades ?? '未知' }} / ≥ {{ q61.forwardReviewGate.closedTradesThreshold }}</dd>
              <dt>有效独立样本复核</dt><dd>{{ boolName(q61.forwardReviewGate.effectiveSampleReviewRequired) }}</dd>
              <dt>可开始正式复核</dt><dd>{{ boolName(q61.forwardReviewGate.formalReviewEligible) }}</dd>
              <dt>长期盈利已验证</dt><dd>{{ boolName(q61.forwardReviewGate.longTermProfitVerified) }}</dd>
            </dl>
            <div class="scroll compact-table"><table>
              <thead><tr><th>前向标准</th><th>比较</th><th>阈值</th><th>状态</th></tr></thead>
              <tbody><tr v-for="criterion in q61.forwardReviewGate.criteria" :key="criterion.key">
                <th>{{ criterion.label ?? readableKey(criterion.key) }}</th><td>{{ criterion.comparator }}</td><td>{{ compactValue(criterion.threshold) }}</td>
                <td><span :class="['tag', criterion.status === 'PASS' ? 'ok' : criterion.status === 'FAIL' ? 'bad' : 'unknown']">{{ statusName(criterion.status) }}</span></td>
              </tr></tbody>
            </table></div>
          </article>
        </div>
        <p class="local-banner">边界夹具 {{ q61.fixtureSelfCheck.thresholdBoundaryChecks.length }} 项 · 仅开启正式复核 {{ q61.fixtureSelfCheck.formalReviewOnlyStartsReview }} · 不等于长期盈利。</p>
      </section>

      <section id="q62" class="panel block" aria-label="Q62 工程与盈利分开验收">
        <div class="section-head"><div><span class="q">Q62</span><h3>工程与盈利分开验收</h3></div><span class="status-pill unknown">两项均未通过生产验收</span></div>
        <div class="two-col">
          <article class="trace-card">
            <div class="card-head"><h4>工程验收</h4><span class="tag unknown">{{ statusName(q62.engineeringVerdict.status) }}</span></div>
            <p>passed = {{ q62.engineeringVerdict.passed }} · 证据 {{ q62.engineeringVerdict.evidenceIds.join(' · ') }}</p>
            <ul><li v-for="item in q62.engineeringVerdict.checks" :key="checkLabel(item)">{{ checkLabel(item) }}</li></ul>
          </article>
          <article class="trace-card">
            <div class="card-head"><h4>盈利验收</h4><span class="tag unknown">{{ statusName(q62.profitVerdict.status) }}</span></div>
            <p>passed = {{ q62.profitVerdict.passed }} · 证据 {{ q62.profitVerdict.evidenceIds.join(' · ') }}</p>
            <ul><li v-for="item in q62.profitVerdict.checks" :key="checkLabel(item)">{{ checkLabel(item) }}</li></ul>
          </article>
        </div>
        <p class="local-banner">完全分开 {{ boolName(q62.separated) }} · productionAccepted = {{ q62.productionAccepted }} · 系统健康仍允许合格实盘候选数为零。</p>
      </section>

      <section id="q63" class="panel block" aria-label="Q63 分级模拟权限">
        <div class="section-head"><div><span class="q">Q63</span><h3>分级模拟权限 · 任何等级均不自动获准实盘</h3></div><span class="status-pill unknown">当前合格候选 0</span></div>
        <div class="tier-grid">
          <article v-for="tier in q63.tiers" :key="tier.tier" class="trace-card">
            <div class="card-head"><h4>{{ tierName(tier.tier) }}</h4><span class="tag warning">{{ tier.tier }}</span></div>
            <ul><li v-for="item in tier.requirements" :key="item">{{ item }}</li></ul>
            <div class="chips">
              <span>影子信号 {{ boolName(tier.permissions.shadowSignal) }}</span>
              <span>OKX 模拟 {{ boolName(tier.permissions.exchangeDemoOrder) }}</span>
              <span>人工队列 {{ boolName(tier.permissions.manualApprovalQueue) }}</span>
              <span>实盘 {{ boolName(tier.permissions.realOrder) }}</span>
            </div>
          </article>
        </div>
        <div class="scroll compact-table"><table>
          <thead><tr><th>等级</th><th>证据完整</th><th>决定</th><th>授予实盘</th></tr></thead>
          <tbody><tr v-for="item in q63.fixtureDecisions" :key="item.tier + ':' + item.evidenceComplete">
            <th>{{ tierName(item.tier) }}</th><td>{{ boolName(item.evidenceComplete) }}</td>
            <td><span :class="['tag', String(item.decision).startsWith('ALLOW') ? 'warning' : 'bad']">{{ statusName(item.decision) }}</span></td>
            <td>{{ boolName(item.liveGranted) }}</td>
          </tr></tbody>
        </table></div>
      </section>

      <section id="q64" class="panel block" aria-label="Q64 单一影子账户与模块合并">
        <div class="section-head"><div><span class="q">Q64</span><h3>只运行一个影子账户，逐步合并旧模块</h3></div><span class="status-pill unknown">当前运行账户数未核验</span></div>
        <div class="metric-grid">
          <article><small>最大运行影子账户</small><strong>{{ q64.policy.maxRunningShadowAccounts }}</strong><span>统一 200 USDT</span></article>
          <article><small>候选新增本金倍数</small><strong>{{ q64.policy.candidateCapitalMultiplier }}</strong><span>不重复分配本金</span></article>
          <article><small>模块迁移项</small><strong>{{ q64.moduleConsolidation.length }}</strong><span>均保留历史证据</span></article>
          <article><small>夹具自检</small><strong>{{ boolName(q64.fixtureSelfCheck.passed) }}</strong><span>拒绝案例 {{ q64.fixtureSelfCheck.rejectedCases.length }}</span></article>
        </div>
        <div class="scroll compact-table"><table>
          <thead><tr><th>旧模块</th><th>统一目标</th><th>保留历史</th></tr></thead>
          <tbody><tr v-for="item in q64.moduleConsolidation" :key="item.module">
            <th>{{ item.module }}</th><td class="reason-cell">{{ item.destination }}</td><td>{{ boolName(item.preserveHistory) }}</td>
          </tr></tbody>
        </table></div>
      </section>

      <section id="q65" class="panel block" aria-label="Q65 V12 独立生命周期">
        <div class="section-head"><div><span class="q">Q65</span><h3>V12 独立生命周期与 90 天复核</h3></div><span class="status-pill unknown">实际续期未核验</span></div>
        <div class="metric-grid">
          <article><small>冻结截止</small><strong>{{ clock(q65.policy.legacyDeadlineUtc) }}</strong><span>{{ q65.policy.legacyDeadlineUtc }}</span></article>
          <article><small>北京时间</small><strong>{{ q65.policy.legacyDeadlineBeijing.slice(0, 16).replace('T', ' ') }}</strong><span>不得擅自延长</span></article>
          <article><small>自动复核周期</small><strong>{{ q65.policy.reviewIntervalDays }} 天</strong><span>最大续期 {{ q65.policy.maxRenewals }}</span></article>
          <article><small>生命周期隔离</small><strong>{{ boolName(q65.policy.legacyIsolation) }}</strong><span>夹具场景 {{ q65.fixtureScenarios.length }}</span></article>
        </div>
        <div class="scroll compact-table"><table>
          <thead><tr><th>场景</th><th>期望</th><th>实际</th><th>通过</th></tr></thead>
          <tbody><tr v-for="item in q65.fixtureScenarios" :key="item.key">
            <th>{{ readableKey(item.key) }}</th><td>{{ item.expectedDecision }}</td><td>{{ item.actualDecision }}</td>
            <td><span :class="['tag', item.passed ? 'ok' : 'bad']">{{ boolName(item.passed) }}</span></td>
          </tr></tbody>
        </table></div>
      </section>

      <section id="q66" class="panel block" aria-label="Q66 资源分配">
        <div class="section-head"><div><span class="q">Q66</span><h3>资源分配与优先级保护</h3></div><span class="status-pill unknown">服务器实测资源未知</span></div>
        <div class="two-col">
          <article class="trace-card">
            <h4>优先级从高到低</h4>
            <ol><li v-for="item in q66.priorities" :key="item.rank">{{ item.label }} <small>({{ item.key }})</small></li></ol>
          </article>
          <article class="trace-card">
            <h4>资源与任务保护</h4>
            <dl class="kv">
              <dt>重型回测并发</dt><dd>{{ q66.policy.heavyConcurrency }}</dd>
              <dt>超时</dt><dd>{{ compactValue(q66.policy.timeoutsSeconds) }}</dd>
              <dt>资源限制</dt><dd>{{ compactValue(q66.policy.limits) }}</dd>
              <dt>检查点 / 去重</dt><dd>{{ boolName(q66.policy.checkpointRequired) }} / {{ boolName(q66.policy.dedupeRequired) }}</dd>
              <dt>限流 / 低优先级暂停</dt><dd>{{ boolName(q66.policy.rateLimitRequired) }} / {{ boolName(q66.policy.lowPriorityPause) }}</dd>
              <dt>每分钟限流 / 低优先级</dt><dd>{{ q66.policy.rateLimitPerMinute }} 次 · 排名 {{ q66.policy.lowPriorityRanks.join(' / ') }}</dd>
            </dl>
          </article>
        </div>
        <div class="scroll compact-table"><table>
          <thead><tr><th>注入场景</th><th>允许</th><th>原因</th></tr></thead>
          <tbody><tr v-for="item in q66.fixtureCases" :key="item.key">
            <th>{{ readableKey(item.key) }}</th><td><span :class="['tag', item.allowed ? 'warning' : 'bad']">{{ boolName(item.allowed) }}</span></td><td class="reason-cell">{{ item.reason }}</td>
          </tr></tbody>
        </table></div>
      </section>

      <section id="q67" class="panel block" aria-label="Q67 AI 自主改进与生产隔离">
        <div class="section-head"><div><span class="q">Q67</span><h3>AI 自主改进与生产隔离</h3></div><span class="status-pill unknown">实际 AI 任务 0</span></div>
        <div class="two-col">
          <article class="trace-card"><h4>允许的 AI 研究动作</h4><div class="chips"><span v-for="item in q67.allowedActions" :key="item.key">{{ item.label }}</span></div></article>
          <article class="trace-card"><h4>禁止的生产动作</h4><div class="chips"><span v-for="item in q67.prohibitedActions" :key="item.key">{{ item.label }}</span></div></article>
        </div>
        <p class="local-banner">AI 不可用仍保持确定性规则 · 规则不依赖 AI = {{ boolName(q67.deterministicFallback.aiRequiredForRules) }} · 规则继续 = {{ boolName(q67.deterministicFallback.rulesContinue) }} · 风控继续 = {{ boolName(q67.deterministicFallback.riskEngineContinues) }} · 回退 {{ q67.deterministicFallback.fallbackAction }} · 夹具通过 = {{ boolName(q67.deterministicFallback.passed) }}</p>
        <div class="scroll compact-table"><table>
          <thead><tr><th>尝试动作</th><th>允许</th><th>裁决原因</th></tr></thead>
          <tbody><tr v-for="item in q67.fixtureAttempts" :key="item.action + ':' + item.reason">
            <th>{{ item.action }}</th><td><span :class="['tag', item.allowed ? 'warning' : 'bad']">{{ boolName(item.allowed) }}</span></td><td class="reason-cell">{{ item.reason }}</td>
          </tr></tbody>
        </table></div>
      </section>

      <section id="q68" class="panel block" aria-label="Q68 异常保护与恢复">
        <div class="section-head"><div><span class="q">Q68</span><h3>异常保护与恢复 · 十类故障全部失败关闭</h3></div><span class="status-pill unknown">生产主机故障未触发</span></div>
        <div class="scroll">
          <table>
            <thead><tr><th>故障</th><th>要求动作</th><th>新增风险策略</th><th>允许减险</th><th>失败关闭</th></tr></thead>
            <tbody><tr v-for="item in q68.faultCases" :key="item.key">
              <th>{{ item.label }}<small>{{ item.key }}</small></th><td class="reason-cell">{{ item.requiredActions.join('；') }}</td>
              <td class="reason-cell">{{ item.newRiskPolicy }}</td><td>{{ boolName(item.reduceRiskAllowed) }}</td>
              <td><span class="tag warning">{{ boolName(item.failClosed) }}</span></td>
            </tr></tbody>
          </table>
        </div>
      </section>

      <section id="q69" class="panel block" aria-label="Q69 生产发布与回滚">
        <div class="section-head"><div><span class="q">Q69</span><h3>生产发布与安全回滚</h3></div><span class="status-pill unknown">本轮 0 发布 · 0 回滚</span></div>
        <div class="scroll">
          <table>
            <thead><tr><th>顺序</th><th>步骤</th><th>所需证据</th><th>服务器状态</th><th>已完成</th></tr></thead>
            <tbody><tr v-for="step in q69.orderedChecklist" :key="step.key">
              <th>{{ step.order }}</th><td><b>{{ step.label }}</b><small>{{ step.key }}</small></td>
              <td class="reason-cell">{{ step.requiredEvidence }}</td>
              <td><span class="tag unknown">{{ step.serverStatus }}</span></td><td>{{ boolName(step.completed) }}</td>
            </tr></tbody>
          </table>
        </div>
        <div class="summary-grid">
          <div><small>新成交后可覆盖旧库</small><b>{{ boolName(q69.rollbackPolicy.oldDatabaseRestoreAfterNewFillAllowed) }}</b></div>
          <div><small>应用回滚保留新账本</small><b>{{ boolName(q69.rollbackPolicy.applicationRollbackPreservingNewLedgerAllowed) }}</b></div>
          <div><small>要求 Schema 兼容</small><b>{{ boolName(q69.rollbackPolicy.requiresSchemaCompatibility) }}</b></div>
          <div><small>要求无活动写入者</small><b>{{ boolName(q69.rollbackPolicy.requiresNoActiveWriters) }}</b></div>
          <div><small>服务器执行已授权</small><b>{{ boolName(q69.rollbackPolicy.serverExecutionAuthorized) }}</b></div>
          <div><small>回滚服务器状态</small><b>{{ q69.rollbackPolicy.serverCurrent ?? 'UNKNOWN' }}</b></div>
          <div><small>完整清单夹具</small><b>{{ boolName(q69.fixtureSelfCheck.completeChecklistAllowed) }}</b></div>
          <div><small>乱序清单被拒</small><b>{{ boolName(q69.fixtureSelfCheck.reorderedChecklistRejected) }}</b></div>
          <div><small>新成交旧库恢复被拒</small><b>{{ boolName(q69.fixtureSelfCheck.newFillOldDbRestoreRejected) }}</b></div>
        </div>
      </section>

      <section id="q70" class="panel block" aria-label="Q70 最终开发验收清单">
        <div class="section-head"><div><span class="q">Q70</span><h3>最终开发验收清单 · 30 项 × 7 条</h3></div><span class="status-pill warning">{{ q70.acceptedRows }} / {{ q70.itemCount }} 项正式验收通过</span></div>
        <div class="metric-grid">
          <article><small>需求项</small><strong>{{ q70.itemCount }}</strong><span>交易、研究、页面与持续运行</span></article>
          <article><small>本地满足的标准格</small><strong>{{ localCriteriaCount }} / 210</strong><span>不计作生产验收</span></article>
          <article><small>服务器部署证据</small><strong>0 / 30</strong><span>全部保持未核验</span></article>
          <article><small>正式验收行</small><strong>{{ q70.acceptedRows }}</strong><span>{{ q70.acceptanceGate.reason }}</span></article>
        </div>
        <div class="legend">
          <span v-for="item in q70.criteriaDefinitions" :key="item.key"><b>{{ item.label }}</b><small>{{ item.key }}</small></span>
        </div>
        <div class="scroll matrix-scroll">
          <table class="matrix-table">
            <thead>
              <tr>
                <th>#</th><th>分类</th><th>要求</th>
                <th v-for="item in q70.criteriaDefinitions" :key="item.key">{{ item.label }}</th>
                <th>满足</th><th>正式验收</th><th>未完成部分</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in q70.matrix" :key="row.id">
                <th>{{ row.index }}</th><td>{{ categoryName(row.category) }}</td>
                <th class="requirement-cell">{{ row.label }}<small>{{ row.id }}</small></th>
                <td v-for="definition in q70.criteriaDefinitions" :key="definition.key">
                  <span
                    :class="['tag', row.criteria[definition.key].status === 'PASS' ? 'ok' : row.criteria[definition.key].status === 'UNKNOWN' ? 'unknown' : 'warning']"
                    :title="row.criteria[definition.key].note"
                  >{{ statusName(row.criteria[definition.key].status) }}</span>
                </td>
                <td>{{ row.passedCriteria }} / 7</td>
                <td><span :class="['tag', row.accepted ? 'ok' : 'bad']">{{ boolName(row.accepted) }}</span></td>
                <td class="reason-cell">{{ row.unfinished.join('；') }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </section>

      <section id="q71" class="panel block" aria-label="Q71 旧影子账户停用时机与历史处理">
        <div class="section-head"><div><span class="q">Q71</span><h3>旧影子停用时机、四项门槛与历史处理</h3></div><span class="status-pill unknown">历史记载与本轮实测分开</span></div>
        <div class="four-grid">
          <article v-for="gate in q71.gates" :key="gate.key" class="trace-card">
            <div class="card-head"><h4>{{ gateKeyName(gate.key) }}</h4><span class="tag unknown">{{ gate.serverStatus }}</span></div>
            <dl class="kv">
              <dt>本轮通过</dt><dd>{{ boolName(gate.passed) }}</dd>
              <dt>关联证据</dt><dd class="digest">{{ gate.evidenceIds.join(' · ') }}</dd>
            </dl>
          </article>
        </div>
        <p class="local-banner">历史文档记载完成 = {{ boolName(q71.historicalStatus.recordedComplete) }} · 旧账户 {{ q71.historicalStatus.recordedArchivedAccounts }} · 冻结文件 {{ q71.historicalStatus.recordedFrozenFiles }} · 证据级别 {{ q71.historicalStatus.evidenceLevel }} · 当前服务器状态 {{ q71.historicalStatus.serverCurrent ?? 'UNKNOWN' }}。本页不会触发或重做一次性迁移。</p>
        <div class="scroll compact-table"><table>
          <thead><tr><th>原账户或计划</th><th>最终处理</th><th>当前服务器状态</th></tr></thead>
          <tbody><tr v-for="item in q71.dispositions" :key="item.id">
            <th>{{ item.accountOrPlan }}</th><td class="reason-cell">{{ item.finalDisposition }}</td>
            <td><span class="tag unknown">{{ item.serverCurrent ?? 'UNKNOWN' }}</span></td>
          </tr></tbody>
        </table></div>
        <p>归档不可变性夹具 · {{ q71.archiveImmutabilityFixture.provenance }} · 文件 {{ q71.archiveImmutabilityFixture.fileCount }} · manifest {{ q71.archiveImmutabilityFixture.manifestSha256.slice(0, 16) }}… · 未变通过 {{ boolName(q71.archiveImmutabilityFixture.unchangedAccepted) }} · 篡改 / 缺失 / 多文件均拒绝 {{ boolName(q71.archiveImmutabilityFixture.mutationRejected && q71.archiveImmutabilityFixture.missingFileRejected && q71.archiveImmutabilityFixture.extraFileRejected) }}</p>
      </section>

      <details class="fold panel">
        <summary>限制、边界与可复算信息</summary>
        <ul class="gap-list"><li v-for="item in report.limitations" :key="item">{{ item }}</li></ul>
        <p>报告指纹 {{ report.id }} · manifest {{ report.manifest }} · schema {{ report.schemaVersion }}</p>
        <p>服务器核验原因 {{ report.serverVerification.reason }} · 该报告由本机离线运行器读取明确列出的源码、缓存与夹具生成，不包含当前服务器观测。</p>
      </details>
    </template>
  </section>
</template>

<style scoped>
.round-six{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;min-width:0;container-type:inline-size;color:var(--ink);font-size:13px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
.round-six *,.round-six *::before,.round-six *::after{box-sizing:border-box;min-width:0}
.round-six>header,.section-head,.card-head,.chips,.qnav,.filters{display:flex;align-items:center;flex-wrap:wrap;gap:8px 12px}
.round-six>header{align-items:center}
h2,h3,h4,p,dl,dd,ul,ol,pre{margin:0}
h2{font-size:20px}h2 small,h3 small,h4 small{color:var(--muted);font-weight:400}
h3{font-size:16px}h4{font-size:14px}
p,small,dt,li{font-size:12px;line-height:1.7;color:var(--muted);font-weight:400}
p{margin-top:6px}.stamp{margin-left:auto}
.badge,.status-pill,.tag{display:inline-block;padding:4px 8px;border-radius:4px;font-weight:600}
.badge{background:var(--accent-soft);color:var(--accent)}
.status-pill{font-size:11px;white-space:nowrap;background:var(--paper);color:var(--muted)}
.status-pill.ok{background:var(--green-soft);color:var(--green)}
.status-pill.warn,.status-pill.warning{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}
.status-pill.unknown{background:var(--paper);color:var(--muted);border:1px solid var(--line-strong)}
.block{padding:16px 20px}.section-head{justify-content:space-between;margin-bottom:12px}.section-head>div:first-child{display:grid;gap:2px}.section-head h3{margin:0}
.q{color:var(--accent);font:600 11px/1.4 var(--mono);letter-spacing:.2px}
.outline-action{max-width:100%;height:auto;min-height:38px;white-space:normal;line-height:1.4;text-align:left;overflow-wrap:anywhere}
.console{display:grid;grid-template-columns:minmax(145px,.65fr) minmax(280px,1.45fr) minmax(360px,1.6fr);gap:16px 24px;padding:18px 20px;background:var(--console);border-radius:7px;color:var(--surface);--muted:var(--console-muted)}
.console small,.console p{color:var(--console-muted)}.console-lead,.console-decision{display:grid;align-content:start;gap:4px}
.console-lead strong{font:600 25px/1.15 var(--mono);color:var(--price-display)}.console-lead>span{font-size:12px;color:var(--console-muted)}
.console-decision h3{font-size:16px;line-height:1.45}.console-decision p{margin:0}
.console-metrics{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 16px}.console-metrics>div{padding-left:11px;border-left:1px solid var(--console-rule)}.console-metrics dd{color:var(--surface);font-weight:600}.warn-text{color:var(--warning)}.console .warn-text{color:var(--price-display)}
.console-foot{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:6px 14px;padding-top:10px;margin:0;border-top:1px solid var(--console-rule)}.console-foot span{font:10px/1.5 var(--mono)}
.boundary-banner{display:grid;grid-template-columns:minmax(0,1.2fr) minmax(280px,.8fr);gap:8px 16px;padding:13px 16px;border:1px solid color-mix(in srgb,var(--warning) 35%,var(--line));border-left:4px solid var(--warning);border-radius:7px;background:color-mix(in srgb,var(--warning) 7%,var(--surface))}
.boundary-banner>div:first-child{display:flex;align-items:center;gap:9px}.boundary-banner strong{font-size:14px}.boundary-banner p{margin:0;align-self:center}
.flag{display:inline-grid;place-items:center;min-width:44px;height:24px;padding:0 6px;border-radius:4px;background:var(--warning);color:white;font:700 10px var(--mono)}
.boundary-grid{grid-column:1/-1;display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:6px}.boundary-grid span{padding:6px 8px;border:1px solid color-mix(in srgb,var(--warning) 22%,var(--line));border-radius:4px;background:var(--surface);color:var(--warning);font:10px/1.55 var(--mono)}
.qnav{position:sticky;top:68px;z-index:2;gap:4px;padding:7px;border:1px solid var(--line);border-radius:6px;background:color-mix(in srgb,var(--surface) 94%,transparent);box-shadow:var(--soft-shadow)}
.qnav a{padding:4px 7px;border-radius:4px;color:var(--muted);font-size:11px;white-space:nowrap}.qnav a:hover{background:var(--accent-soft);color:var(--accent)}
.round-six>section[id]{scroll-margin-top:126px}
.readiness-grid{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:10px;margin-bottom:14px}.readiness-card{padding:12px;border:1px solid var(--line);border-top:3px solid var(--accent);border-radius:6px;background:var(--paper)}
.readiness-card h4{margin:3px 0 7px}.readiness-card .kv{margin:0}.readiness-card .kv dd{text-align:left}
.metric-grid,.summary-grid,.four-grid{display:grid;gap:9px;margin:11px 0}.metric-grid{grid-template-columns:repeat(4,minmax(0,1fr))}.summary-grid{grid-template-columns:repeat(5,minmax(0,1fr))}.four-grid{grid-template-columns:repeat(4,minmax(0,1fr))}
.metric-grid article,.metric-grid>div,.summary-grid>div{padding:10px 11px;border-top:3px solid var(--accent);border-radius:6px;background:var(--paper)}.metric-grid article,.metric-grid>div{display:grid;gap:3px}.metric-grid small,.summary-grid small{color:var(--accent);font-weight:600}.metric-grid strong{font-size:15px;overflow-wrap:anywhere}.metric-grid span{color:var(--muted);font-size:11px;line-height:1.55}.summary-grid b{display:block;margin-top:4px;font:600 11px/1.5 var(--mono)}
.two-col,.tier-grid{display:grid;gap:12px;align-items:start;margin-top:12px}.two-col{grid-template-columns:repeat(2,minmax(0,1fr))}.tier-grid{grid-template-columns:repeat(3,minmax(0,1fr))}
.trace-card{padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}.trace-card ul,.trace-card ol{padding-left:19px;margin-top:7px}.trace-card li{margin:4px 0}
.card-head{justify-content:space-between}.filters{align-items:flex-end;margin:8px 0 12px}.filters label{display:grid;gap:4px;color:var(--muted);font-size:11px}.filters select,.filters input{min-width:170px;max-width:100%;padding:7px 9px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink);font:inherit}
.blocker-list,.evidence-grid{display:grid;gap:8px}.blocker-card,.evidence-card{padding:11px 12px;border:1px solid var(--line);border-left:3px solid var(--warning);border-radius:6px;background:var(--paper)}.blocker-card h4,.evidence-card h4{font-size:13px}
.blocker-card p,.evidence-card p{margin:5px 0}.evidence-card{border-left-color:var(--accent)}.evidence-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
.kv{display:grid;grid-template-columns:minmax(110px,.65fr) minmax(0,1.35fr);gap:5px 10px;margin:8px 0}.kv dt{color:var(--muted)}.kv dd{color:var(--ink);text-align:right;overflow-wrap:anywhere}.digest,.mono,code{font:10px/1.55 var(--mono);color:var(--muted);overflow-wrap:anywhere}
.scroll{overflow:auto;max-width:100%;min-width:0;max-height:560px}.compact-table{max-height:360px}.matrix-scroll{max-height:680px}
table{width:100%;border-collapse:collapse;font-size:12px;white-space:nowrap;text-align:right}
th,td{padding:8px 7px;border-bottom:1px solid var(--line);vertical-align:top}thead th{position:sticky;top:0;z-index:1;color:var(--muted);background:var(--surface);font-weight:500}th:first-child{text-align:left}tbody th{text-align:left;max-width:240px;white-space:normal}tbody th small{display:block;font-size:10px}
.reason-cell{white-space:normal;min-width:170px;max-width:340px;text-align:left}.requirement-cell{min-width:190px}.matrix-table th,.matrix-table td{text-align:center}.matrix-table tbody th{margin:0;text-align:left}.matrix-table .requirement-cell{max-width:230px;text-align:left}.matrix-table td:last-child{min-width:230px}
.tag{font-size:10px;line-height:1.5}.tag.ok{background:var(--green-soft);color:var(--green)}.tag.bad{background:var(--red-soft);color:var(--red)}.tag.warning{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}.tag.unknown{background:var(--paper);color:var(--muted);border:1px solid var(--line-strong)}
.local-banner{padding:10px 12px;margin-top:12px;border-left:3px solid var(--warning);border-radius:0 4px 4px 0;background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning)}
.chips{gap:5px}.chips>span{padding:4px 7px;border:1px solid var(--line);border-radius:4px;background:var(--surface);color:var(--muted);font-size:10px;line-height:1.5}
.legend{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:6px;margin:10px 0}.legend span{display:grid;gap:2px;padding:7px;border:1px solid var(--line);border-radius:4px;background:var(--paper)}.legend b{font-size:10px}.legend small{font-size:9px}
.empty-state{padding:16px;border:1px dashed var(--line-strong);border-radius:6px;background:var(--paper)}
.fold{margin-top:0}.fold summary{cursor:pointer;font-size:13px;font-weight:600}.gap-list{padding-left:19px;margin-top:8px}.gap-list li{margin:4px 0}
@container (max-width:1150px){.console{grid-template-columns:minmax(140px,.6fr) minmax(0,1.4fr)}.console-metrics{grid-column:1/-1}.readiness-grid,.tier-grid,.four-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.boundary-grid{grid-template-columns:repeat(3,minmax(0,1fr))}}
@container (max-width:860px){.boundary-banner,.two-col,.evidence-grid{grid-template-columns:minmax(0,1fr)}.metric-grid,.summary-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.qnav{position:static}.legend{grid-template-columns:repeat(4,minmax(0,1fr))}}
@container (max-width:620px){.stamp{margin-left:0}.console{grid-template-columns:minmax(0,1fr);padding:14px}.boundary-grid,.readiness-grid,.tier-grid,.four-grid,.metric-grid,.summary-grid,.legend{grid-template-columns:minmax(0,1fr)}.block{padding:13px}.filters{align-items:stretch}.filters label{width:100%}.filters select,.filters input{width:100%}.kv{grid-template-columns:minmax(90px,.8fr) minmax(0,1.2fr)}.section-head{align-items:flex-start}.qnav{gap:3px;padding:5px}.qnav a{font-size:10px}}
@media (prefers-reduced-motion:reduce){*{animation:none !important;transition:none !important}}
</style>
