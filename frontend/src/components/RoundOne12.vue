<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'

const props = defineProps({ offlineReport: Object })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')
const selected = ref('pool')
const symbols = ['BTC', 'XAU', 'QQQ', 'SPY']
const costs = [0, 3, 5, 8]
const targets = [.10, .20, .30, .50, 1]
const states = { met: '达到', missed: '未达到', insufficient: '样本不足', breach: '超回撤' }
const timestamp = t => Number.isSafeInteger(t) && t > 0 && Number.isFinite(new Date(t).getTime())
const count = n => Number.isSafeInteger(n) && n >= 0
const nullableNumber = n => n === null || Number.isFinite(n)
const present = s => typeof s === 'string' && s.trim().length > 0
function covers(rows, key, required) {
  return Array.isArray(rows) && rows.length === required.length &&
    required.every(value => rows.some(row => row?.[key] === value))
}

function ledger(row) {
  return row && [row.net, row.price, row.fees, row.slippage, row.funding].every(Number.isFinite) &&
    row.fees >= 0 && row.slippage >= 0 &&
    Math.abs(row.price + row.funding - row.fees - row.slippage - row.net) < 1e-5
}

function result(row) {
  const s = row?.test
  return present(row?.id) && present(row.label) && Number.isFinite(row.train?.net) && Number.isFinite(row.stress?.net) &&
    ledger(s) && count(s.trades) && [s.rate, s.dd, s.tail, s.usage, s.market, s.timing, s.alpha, s.benchmark, s.excess].every(Number.isFinite) &&
    [s.riskNet, s.riskBenchmark, s.riskExcess].every(n => n === undefined || nullableNumber(n)) &&
    (s.riskInterval == null || (Array.isArray(s.riskInterval) && s.riskInterval.length === 2 && s.riskInterval.every(Number.isFinite))) &&
    costs.every(c => Number.isFinite(s.capitalCosts?.[c]))
}

function fillsMatch(rows, trades, split, to) {
  return Array.isArray(rows) && rows.length <= trades &&
    rows.every(e => ledger(e) && symbols.includes(e.symbol) && [-1, 1].includes(e.side) &&
      timestamp(e.entryAt) && timestamp(e.at) && split <= e.entryAt && e.entryAt < e.at && e.at <= to)
}

function valid(d) {
  return d?.version === 'V12-round-one-1' && d.mode === 'offline' && d.capital === 200 &&
    d.permissions?.live === false && d.permissions.orders === false && d.permissions.aiOverride === false &&
    d.decision?.promotion === false && covers(d.decision.signals, 'symbol', symbols) &&
    d.decision.signals.every(s => [-1, 0, 1].includes(s.side) && present(s.reason)) &&
    [d.generatedAt, d.from, d.split, d.to].every(timestamp) && d.from < d.split && d.split < d.to &&
    present(d.source) && present(d.runId) && count(d.bars) && d.bars > 0 &&
    d.pool?.id === 'pool' && result(d.pool) && Array.isArray(d.ranking) && d.ranking.length > 0 && d.ranking.every(result) &&
    new Set([d.pool, ...d.ranking].map(r => r.id)).size === d.ranking.length + 1 &&
    covers(d.capacity, 'capital', [100,200,500,1000,5000,10000,50000]) &&
    d.capacity.every(r => count(r.skipped) && Number.isFinite(r.net) && Number.isFinite(r.rate)) &&
    covers(d.budgets, 'budget', [.05,.10,.15,.20,.30]) &&
    d.budgets.every(r => nullableNumber(r.annual) && nullableNumber(r.testDd) &&
      covers(r.goals, 'target', targets) && r.goals.every(goal => Object.hasOwn(states, goal.status))) &&
    Array.isArray(d.limitations) && fillsMatch(d.activity, d.pool.test.trades, d.split, d.to) &&
    d.ranking.every(r => fillsMatch(r.activity ?? [], r.test.trades, d.split, d.to))
}
const report = computed(() => {
  const d = embedded ? props.offlineReport : latest.value
  return valid(d) ? d : null
})
const candidates = computed(() => report.value ? [report.value.pool, ...report.value.ranking] : [])
const fullYear = computed(() => report.value.to - report.value.split >= 365 * 86400000)
const current = computed(() => candidates.value.find(row => row.id === selected.value) ?? report.value?.pool)
const info = computed(() => current.value?.test)
const activity = computed(() => current.value?.id === 'pool' ? report.value.activity : current.value?.activity ?? [])
const amount = n => Number.isFinite(n) ? n.toFixed(3) : '—'
const percent = n => Number.isFinite(n) ? (n * 100).toFixed(2) + '%' : '—'
const whole = n => Number.isFinite(n) ? Math.round(n * 100) + '%' : '—'
const tone = n => n > 0 ? 'gain' : n < 0 ? 'loss' : ''
const direction = n => n === 1 ? '多' : n === -1 ? '空' : '等待'
const date = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})
const stamp = t => timestamp(t) ? date.format(t) : '—'
function goalState(row, target) {
  const status = row.goals.find(g => g.target === target)?.status
  if (status === 'breach' || row.testDd > row.budget) return 'breach'
  if (row.testDd === null || !fullYear.value) return 'insufficient'
  return Number.isFinite(row.annual) && ['met', 'missed'].includes(status) ? status : 'insufficient'
}

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-one', { signal: controller.signal, timeout: 12000 })
    if (controller.signal.aborted) return
    if (!valid(data)) throw new Error()
    latest.value = data
    if (!candidates.value.some(r => r.id === selected.value)) selected.value = 'pool'
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    if (status === 401 || status === 403) error.value = '当前账户无权查看此报告。'
    else if (status === 404 || status === 503) error.value = '报告暂不可用。请检查本地验证结果及登录服务，再重新读取。'
    else error.value = '报告读取失败或数据校验未通过。请检查本地报告后重试。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-one" aria-label="V12 第一轮盈利验证">
    <header>
      <h2>盈利验证 <small>V12 · 第一轮</small></h2>
      <span class="badge">本地历史回放 · 只读</span>
      <span v-if="report" class="stamp">生成于 {{ stamp(report.generatedAt) }} 北京时间</span>
      <button v-if="!embedded" class="outline-action" type="button" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>
    <p v-if="error || (embedded && !report)" class="alert panel" role="alert">{{ error || '此离线报告未通过校验，无法展示。' }}</p>
    <template v-if="report">
      <section class="panel overview" aria-label="统一资金池回放">
        <div class="console">
          <div class="heading">
            <h3>统一资金池 · {{ report.capital }} USDT</h3>
            <span>内部验证段　{{ stamp(report.split) }} 至 {{ stamp(report.to) }}</span>
          </div>
          <dl class="metrics">
            <div><dt>成本后净损益 · USDT</dt><dd :class="tone(report.pool.test.net)">{{ amount(report.pool.test.net) }}</dd></div>
            <div><dt>扣除 5% 年化机会成本后</dt><dd :class="tone(report.pool.test.capitalCosts[5])">{{ amount(report.pool.test.capitalCosts[5]) }}</dd></div>
            <div><dt>净收益率</dt><dd>{{ percent(report.pool.test.rate) }}</dd></div>
            <div><dt>最大回撤</dt><dd>{{ percent(report.pool.test.dd) }}</dd></div>
            <div><dt>平均总敞口 / 本金</dt><dd>{{ percent(report.pool.test.usage) }}</dd></div>
            <div><dt>完整交易</dt><dd>{{ report.pool.test.trades }} 笔</dd></div>
          </dl>
          <div class="decision">
            <strong>{{ report.decision.selected || '保持空仓' }}</strong>
            <span>{{ report.decision.reason }}</span>
          </div>
        </div>
        <div class="signals">
          <div v-for="s in report.decision.signals" :key="s.symbol">
            <b>{{ s.symbol }}</b> <span :class="tone(s.side)">{{ direction(s.side) }}</span>
            <p>{{ s.reason }}</p>
          </div>
        </div>
        <p class="notice">以上为历史信号与估算损益，未计入OKX 模拟盘或实盘。禁止发单、自动晋级及 AI 绕过风控。</p>
      </section>

      <section class="panel block">
        <div class="heading">
          <h3>候选排名与收益归因</h3>
          <span>训练期风险优先排序 · 选择方案查看明细 · 金额均为 USDT</span>
        </div>
        <div class="comparison">
          <div>
            <div class="scroll" tabindex="0" aria-label="训练和内部验证的方案对照">
              <table>
                <thead>
                  <tr><th>方案</th><th>训练净损益</th><th>验证净损益</th><th>双倍成本后</th><th>最大回撤</th><th>尾部均损</th><th>交易数</th></tr>
                </thead>
                <tbody>
                  <tr v-for="(r,i) in candidates" :key="r.id" :class="{ chosen: r === current }">
                    <th scope="row">
                      <button type="button" :aria-pressed="r === current" @click="selected=r.id">
                        {{ i ? i + '. ' : '' }}{{ r.label }}
                      </button>
                    </th>
                    <td :class="tone(r.train.net)">{{ amount(r.train.net) }}</td>
                    <td :class="tone(r.test.net)">{{ amount(r.test.net) }}</td>
                    <td :class="tone(r.stress.net)">{{ amount(r.stress.net) }}</td>
                    <td>{{ percent(r.test.dd) }}</td>
                    <td>{{ percent(r.test.tail) }}</td>
                    <td>{{ r.test.trades }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <p>候选按训练期风险优先排序。单项候选独立回放，收益不可相加。尾部均损取最差 5% 时段的平均损失。</p>
            <p>除训练列外均为内部验证段数据。该时段仅供比较，未通过独立终测。</p>
          </div>
          <aside aria-live="polite">
            <h4>{{ current.label }} · {{ current.status }}</h4>
            <p>{{ current.reason }}</p>
            <dl class="ledger">
              <dt>价格损益</dt><dd>{{ amount(info.price) }}</dd>
              <dt class="part">市场方向 / 仓位调整 / 选品残差</dt>
              <dd class="part">{{ amount(info.market) }} / {{ amount(info.timing) }} / {{ amount(info.alpha) }}</dd>
              <dt>资金费收支</dt><dd>{{ amount(info.funding) }}</dd>
              <dt>手续费 / 滑点支出</dt><dd>{{ amount(info.fees) }} / {{ amount(info.slippage) }}</dd>
              <dt>同名义基准 / 相对超额</dt><dd>{{ amount(info.benchmark) }} / <b :class="tone(info.excess)">{{ amount(info.excess) }}</b></dd>
              <dt class="part">事前波动匹配 · 策略 / 基准 / 超额</dt>
              <dd class="part">{{ amount(info.riskNet) }} / {{ amount(info.riskBenchmark) }} / <b :class="tone(info.riskExcess)">{{ amount(info.riskExcess) }}</b></dd>
              <template v-if="info.riskInterval">
                <dt class="part">超额的 90% 区块重采样范围（未校正多重筛选）</dt>
                <dd class="part">{{ amount(info.riskInterval[0]) }} 至 {{ amount(info.riskInterval[1]) }}</dd>
              </template>
            </dl>
            <p>对照四市场等权做多，分别匹配总名义与事前波动。波动匹配时按相同比例缩放双方，均不超过本金，不加杠杆。缺数据时显示 —。选品残差与超额不能证明独立 Alpha。</p>
            <h4>扣除年化机会成本后的净损益</h4>
            <dl class="costs">
              <div v-for="k in costs" :key="k" :class="{ main: k===5 }">
                <dt>{{ k }}%</dt><dd :class="tone(info.capitalCosts[k])">{{ amount(info.capitalCosts[k]) }}</dd>
              </div>
            </dl>
          </aside>
        </div>
      </section>

      <details class="panel block">
        <summary>{{ current.label }} · 验证段交易记录（{{ info.trades }} 笔）</summary>
        <p v-if="!info.trades">此段没有成交，空仓期继续评估候选。</p>
        <p v-else-if="!activity.length">此报告未附逐笔明细。</p>
        <p v-else-if="activity.length < info.trades">仅展示最近 {{ activity.length }} 笔成交明细。</p>
        <div v-if="activity.length" class="scroll" tabindex="0" aria-label="内部验证段成交与费用">
          <table>
            <thead><tr><th>产品</th><th>策略</th><th>入场时间</th><th>退出时间</th><th>价格损益</th><th>资金费</th><th>手续费</th><th>滑点</th><th>净损益</th><th>原因</th></tr></thead>
            <tbody>
              <tr v-for="(e,i) in activity" :key="i">
                <th scope="row">{{ e.symbol }} · {{ direction(e.side) }}</th><td>{{ e.strategy }}</td>
                <td>{{ stamp(e.entryAt) }}</td><td>{{ stamp(e.at) }}</td><td>{{ amount(e.price) }}</td><td>{{ amount(e.funding) }}</td>
                <td>{{ amount(e.fees) }}</td><td>{{ amount(e.slippage) }}</td><td :class="tone(e.net)">{{ amount(e.net) }}</td><td>{{ e.reason }}</td>
              </tr>
            </tbody>
          </table>
        </div>
      </details>

      <div class="analysis">
        <section class="panel block">
          <h3>本金与容量对照</h3>
          <p>同一内部验证段单独回放，每档本金仅作实验。右侧对照固定使用趋势规则。</p>
          <div class="scroll" tabindex="0" aria-label="不同本金的回放结果">
            <table>
              <thead><tr><th>本金 USDT</th><th>净损益</th><th>收益率</th><th>拒绝数</th><th>趋势净损益</th><th>趋势拒绝数</th></tr></thead>
              <tbody>
                <tr v-for="r in report.capacity" :key="r.capital" :class="{ chosen: r.capital === report.capital }">
                  <th scope="row">{{ r.capital.toLocaleString('zh-CN') }}</th>
                  <td :class="tone(r.net)">{{ amount(r.net) }}</td><td>{{ percent(r.rate) }}</td>
                  <td>{{ r.skipped }}</td><td :class="tone(r.probe?.net)">{{ amount(r.probe?.net) }}</td><td>{{ r.probeSkipped ?? '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
        </section>

        <section class="panel block">
          <h3>回撤预算与年化净收益目标</h3>
          <p>按回撤上限比较验证段结果。重点观察 10% 回撤预算下的 20% 和 30% 目标。</p>
          <div class="scroll" tabindex="0" aria-label="回撤预算与年化收益目标矩阵">
            <table class="matrix">
              <thead><tr><th>预算</th><th>实际回撤</th><th>年化</th><th v-for="t in targets" :key="t">{{ whole(t) }}</th></tr></thead>
              <tbody>
                <tr v-for="b in report.budgets" :key="b.budget" :class="{ chosen: b.budget === .10 }">
                  <th scope="row">{{ whole(b.budget) }}</th>
                  <td>{{ percent(b.testDd) }}</td><td>{{ fullYear ? percent(b.annual) : '—' }}</td>
                  <td v-for="t in targets" :key="t" :class="goalState(b,t)">{{ states[goalState(b,t)] }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <p>验证段不足一年不推算年化达标。30% 回撤仅作压力测试。所有预算仅用于研究。</p>
        </section>
      </div>

      <section class="panel block">
        <h3>数据范围与限制</h3>
        <p>{{ report.source }} · {{ report.bars }} 根 K 线 · {{ stamp(report.from) }} 至 {{ stamp(report.to) }}（北京时间）</p>
        <p v-for="note in report.limitations" :key="note">{{ note }}</p>
        <p>实验编号 {{ report.runId }}</p>
      </section>
    </template>
  </section>
</template>

<style scoped>
.round-one {
  display: grid; gap: 16px; grid-template-columns: minmax(0,1fr); container-type: inline-size;
  color: var(--ink); font-size: 13px; font-variant-numeric: tabular-nums; overflow-wrap: anywhere;
}
header, .heading, .decision { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 14px }
.heading { justify-content: space-between }
h2, h3, h4, dl, dd, p { margin: 0 }
h2 { font-size: 20px }
h3 { font-size: 16px }
h4, summary { font-size: 14px; font-weight: 600 }
small, .stamp, .heading span, p, dt { font-size: 12px; font-weight: 400; line-height: 1.7; color: var(--muted) }
p { margin-top: 6px }
small { margin-left: 4px }
.stamp { margin-left: auto }
.badge { padding: 4px 8px; color: var(--accent); background: var(--accent-soft); border-radius: 4px; font-weight: 600 }
.alert, .block, .console { padding: 18px 20px }
.alert, .loss, .breach { color: var(--red) }
.gain, .met { color: var(--green) }
.console {
  background: var(--console); color: var(--surface); border-radius: 7px 7px 0 0;
  --green: var(--console-up); --red: var(--console-down); --muted: var(--console-muted);
}
.metrics, .signals, .costs { display: grid; gap: 12px; grid-template-columns: repeat(4,minmax(0,1fr)) }
.metrics { grid-template-columns: repeat(6,minmax(0,1fr)); margin: 16px 0 }
.metrics dd { font: 600 20px/1.5 var(--mono) }
.decision { padding-top: 13px; border-top: 1px solid var(--console-rule) }
.decision strong { color: var(--price-display); font-size: 15px }
.signals { padding: 16px 20px 0 }
.signals span { margin-left: 4px }
.signals p { margin-top: 3px }
.notice { padding: 5px 20px 14px }
.comparison, .analysis { display: grid; grid-template-columns: minmax(0,1fr) minmax(370px,33%); gap: 18px }
.comparison { margin-top: 12px }
.analysis { grid-template-columns: repeat(2,minmax(0,1fr)) }
.comparison > div { min-width: 0 }
.scroll { max-width: 100%; overflow-x: auto; margin-top: 8px }
table { width: 100%; border-collapse: collapse; white-space: nowrap; font-size: 12px; text-align: right }
th, td { padding: 11px 8px; border-bottom: 1px solid var(--line); font-variant-numeric: tabular-nums }
th { font-weight: 500 }
thead th, .insufficient { color: var(--muted) }
th:first-child { text-align: left; position: sticky; left: 0; background: var(--surface) }
.chosen, .chosen th { background: var(--accent-soft) }
.chosen th { color: var(--accent); font-weight: 600 }
.comparison tbody th { padding: 0 }
.comparison button { width: 100%; text-align: left; padding: 12px 8px; border: none; background: none; cursor: pointer; color: var(--accent) }
.comparison button:hover { text-decoration: underline }
.comparison button:focus-visible { outline-offset: -2px }
aside { background: var(--paper); border-radius: 6px; padding: 14px }
aside h4:last-of-type { margin-top: 12px }
.ledger { display: grid; grid-template-columns: auto 1fr; gap: 6px; margin: 12px 0; padding: 12px 0; border-block: 1px solid var(--line-strong) }
.ledger dd { text-align: right }
.part { font-size: 12px; color: var(--muted); grid-column: span 2 }
.costs { gap: 4px; margin-top: 8px; text-align: center; font-size: 12px }
.costs div { padding: 6px 2px; background: var(--surface); border-radius: 4px }
.costs .main { box-shadow: inset 0 0 0 1px var(--accent) }
summary { cursor: pointer }
@container (max-width: 1130px) {
  .analysis, .comparison { grid-template-columns: minmax(0,1fr) }
  .metrics { grid-template-columns: repeat(3,minmax(0,1fr)) }
}
@container (max-width: 730px) {
  .stamp { margin-left: 0 }
  .signals, .metrics { grid-template-columns: repeat(2,minmax(0,1fr)) }
  .block, .alert, .console { padding: 14px }
  .metrics dd { font-size: 17px }
  .signals { padding: 12px 14px 0 }
  .notice { padding: 5px 14px 12px }
}
@container (max-width: 390px) {
  .costs { grid-template-columns: repeat(2,minmax(0,1fr)) }
  .ledger { grid-template-columns: minmax(0,1fr) }
  .ledger dd { text-align: left }
  .part { grid-column: auto }
}
</style>
