<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'

const props = defineProps({ offlineReport: Object, focus:String })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')
const group = ref(props.focus==='price'?'价格行为':'统一决策')
const choice = ref(null)
const grades = {
  基准: '比较基准', S: '待人工审批', A: '优先模拟', B: '初步观察',
  C: '限制投入', D: '暂停研究', X: '数据不足',
}
const names = { BTC: '比特币', XAU: '黄金', QQQ: '纳指 ETF', SPY: '标普 500 ETF' }
const costs = [0, 3, 5, 8]
const text = s => typeof s === 'string' && !!s.trim()
const count = n => Number.isSafeInteger(n) && n >= 0
const timestamp = t => count(t) && t > 0 && Number.isFinite(new Date(t).getTime())
const optional = n => n == null || Number.isFinite(n)
const positive = n => Number.isFinite(n) && n > 0
function marketCheck(row) {
  if (row.markets == null) return true
  const fields = ['trades','net','price','funding','fees','slippage','longNet','shortNet']
  return row.test && Array.isArray(row.markets) && row.markets.length===4 &&
    Object.keys(names).every(symbol => row.markets.some(m=>m?.symbol===symbol)) &&
    row.markets.every(m => fields.every(k=>Number.isFinite(m[k])) && count(m.trades) &&
      Math.min(m.fees,m.slippage)>=0 && Math.abs(m.net-m.longNet-m.shortNet)<1e-5 &&
      Math.abs(m.net-m.price-m.funding+m.fees+m.slippage)<1e-5) &&
    fields.every(k=>Math.abs(row.markets.reduce((total,m)=>total+m[k],0)-row.test[k])<1e-5)
}
function phaseCheck(row) {
  if (row.phases == null) return true
  return row.frame==='4H' && Array.isArray(row.phases) && row.phases.length===4 &&
    row.phases.every((p,i) => p?.offset===i && typeof p.passes==='boolean' &&
      (p.net == null ? !p.passes && (i!==0 || row.test==null) :
        count(p.trades) && [p.net,p.stress,p.dd,p.excess].every(Number.isFinite) && p.dd>=0 &&
        (!p.passes || Math.min(p.net,p.stress,p.excess)>0) &&
        (i!==0 || (p.net===row.test?.net && p.stress===row.stress?.net && p.excess===row.test?.directionExcess &&
          p.dd===row.test?.dd && p.trades===row.test?.trades))))
}
function stats(s) {
  return s && count(s.trades) &&
    (s.longTrades == null || (count(s.longTrades) && count(s.shortTrades) && s.trades===s.longTrades+s.shortTrades)) &&
    (s.minimumBlocked == null || (count(s.minimumBlocked) && s.rejected && Object.values(s.rejected).every(count) &&
      Object.entries(s.rejected).reduce((n,[reason,v])=>reason.startsWith('未达最小下单量')?n+v:n,0)===s.minimumBlocked)) && [s.price, s.funding, s.fees, s.slippage, s.net, s.dd, s.tail].every(Number.isFinite) &&
    Math.min(s.fees, s.slippage, s.dd, s.tail) >= 0 &&
    Math.abs(s.price + s.funding - s.fees - s.slippage - s.net) < 1e-5 &&
    ((s.longNet == null && s.shortNet == null) || (Number.isFinite(s.longNet) && Number.isFinite(s.shortNet) &&
      Math.abs(s.longNet + s.shortNet - s.net) < 1e-5)) &&
    ((s.active == null && s.windows == null) || (count(s.active) && count(s.windows) && s.active <= s.windows)) &&
    optional(s.withoutBest) && optional(s.fixedStress) &&
    ((s.sameSide == null && s.directionExcess == null) || (Number.isFinite(s.sameSide) &&
      Number.isFinite(s.directionExcess) && Math.abs(s.sameSide + s.directionExcess - s.net) < 1e-5)) &&
    costs.every(k => Number.isFinite(s.capitalCosts?.[k])) && optional(s.riskExcess) &&
    (s.riskInterval == null || (Array.isArray(s.riskInterval) && s.riskInterval.length === 2 &&
      s.riskInterval.every(Number.isFinite) && s.riskInterval[0] <= s.riskInterval[1]))
}
function valid(d) {
  return d?.version === 'V12.2' && d.mode === 'offline' && d.promotion === false && d.capital === 200 &&
    d.permissions?.live === false && d.permissions.orders === false && d.permissions.aiOverride === false &&
    [d.start, d.split, d.end].every(timestamp) && d.start < d.split && d.split < d.end &&
    [d.id, d.primary, d.decision].every(text) && Array.isArray(d.notes) && d.notes.every(text) &&
    ['long','short','gross','net'].every(k => positive(d.caps?.[k]) && d.caps[k] <= 1) &&
    Array.isArray(d.rows) && d.rows.some(r => r?.group === '统一决策') &&
    d.rows.every(r => r && marketCheck(r) && phaseCheck(r) && [r.key, r.name, r.group, r.frame, r.reason].every(text) && Object.hasOwn(grades, r.grade) &&
      [r.train, r.test, r.stress].every(s => stats(s) || (s === null && r.grade === 'X')) &&
      (r.holm == null || (Number.isFinite(r.holm) && r.holm >= 0 && r.holm <= 1)) &&
      (r.test ? Number.isFinite(r.delta) && Math.abs(r.delta - r.test.net) < 1e-5 : r.delta === null)) &&
    new Set(d.rows.map(r => r.key)).size === d.rows.length &&
    Array.isArray(d.markets) && d.markets.length === 4 && Object.keys(names).every(symbol => d.markets.some(m => m?.symbol === symbol)) &&
    d.markets.every(m => text(m.instrument) && [m.unit, m.lot, m.minimum].every(positive) && count(m.bars) &&
      count(m.weekendBars) && m.weekendBars <= m.bars && optional(m.quoteMedian) && text(m.permission)) &&
    Array.isArray(d.plans) && d.plans.length === 4 && Object.keys(names).every(symbol => d.plans.some(p => p?.symbol === symbol)) &&
    d.plans.every(p => timestamp(p.at) && p.at <= d.end && [p.trend, p.volatility, p.liquidity, p.crowding, p.risk, p.pattern].every(text) &&
      [-1,0,1].includes(p.side) && [p.correlation, p.trigger, p.invalid, p.target].every(optional)) &&
    Array.isArray(d.archive?.items) && d.archive.items.every(item => text(item?.name)) &&
    Array.isArray(d.sources) && d.sources.every(s => text(s?.name) && /^https:\/\//i.test(s.url))
}
const report = computed(() => {
  const d = embedded ? props.offlineReport : latest.value
  return valid(d) ? d : null
})
const groups = computed(() => [...new Set(report.value?.rows.map(row => row.group))])
const rows = computed(() => report.value?.rows.filter(row => row.group === group.value) ?? [])
const selected = computed(() => rows.value.find(row => row.key === choice.value) ?? rows.value.find(row => row.grade !== '基准') ?? rows.value[0])
const result = computed(() => selected.value?.test)
const audited = computed(() => report.value?.rows.filter(r => r.phases?.every(p => Number.isFinite(p.net))) ?? [])
const profitable = computed(() => audited.value.filter(r => r.phases.every(p => p.net > 0)).length)
const largest = computed(() => Math.max(.001, ...rows.value.map(r => Math.abs(r.delta ?? 0))))
const width = r => Math.abs(r.delta) / largest.value * 49
const tone = n => n < 0 ? 'loss' : n > 0 ? 'gain' : ''
const money = n => Number.isFinite(n) ? n.toFixed(3) : '—'
const pct = n => Number.isFinite(n) ? (n * 100).toFixed(2) + '%' : '—'
const price = n => Number.isFinite(n) ? n.toLocaleString('zh-CN', {maximumFractionDigits: 5}) : '—'
const clock = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hour12: false,
})
const stamp = t => clock.format(t)

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-two', { signal: controller.signal, timeout: 12000 })
    if (controller.signal.aborted) return
    if (!valid(data)) throw new Error()
    latest.value = data
    if (!groups.value.includes(group.value)) group.value = '统一决策'
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    error.value = [401,403].includes(status) ? '当前账户无权查看策略竞争。' :
      [404,503].includes(status) ? '第二轮结果暂不可用，请检查本机报告和登录服务。' : '第二轮结果读取失败或校验未通过。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-two" aria-label="V12 第二轮策略竞争">
    <header>
      <h2>策略竞争 <small>V12 · 第二轮</small></h2>
      <span class="badge">本地历史回放 · 只读</span>
      <small v-if="report" class="stamp">内部验证　{{ stamp(report.split) }} 至 {{ stamp(report.end) }} 北京时间</small>
      <button v-if="!embedded" type="button" class="outline-action" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>
    <p v-if="error || (embedded && !report)" role="alert" class="panel block loss">{{ error || '此离线报告未通过校验，无法展示。' }}</p>
    <template v-if="report">
      <section v-if="focus==='validation'" class="panel block">
        <h3>独立样本外验证 · 尚缺新样本</h3>
        <p>训练截止 {{ stamp(report.split) }}。其后的内部验证段已用于多次筛选，仅用于检查失效和成本敏感性。下表保留失败方案和双倍成本结果。</p>
      </section>
      <section v-if="focus==='lifecycle'" class="panel block">
        <h3>策略生命周期 · {{report.rows.length-1}} 个挑战者</h3>
        <p>历史证据仅供筛选。前向观察、模拟执行和人工审批分别核验，禁止按回测排名自动晋级。</p>
        <div class="scroll">
          <table aria-label="策略证据与处置"><thead><tr><th>策略</th><th>周期</th><th>处理</th><th>原因</th></tr></thead>
            <tbody><tr v-for="r in report.rows" :key="r.key"><th>{{r.name}}</th><td>{{r.frame}}</td>
              <td>{{r.grade}} · {{grades[r.grade]}}</td><td>{{r.reason}}</td></tr></tbody>
          </table>
        </div>
      </section>
      <section class="console">
        <div>
          <small>第一轮基准</small>
          <strong>{{ report.primary }}</strong>
        </div>
        <div>
          <small>统一本金 · USDT</small>
          <strong>{{ report.capital }}</strong>
        </div>
        <div>
          <small>研究结论</small>
          <h3>{{ report.decision }}</h3>
        </div>
        <p>名义敞口上限　多头 {{ pct(report.caps.long) }}　空头 {{ pct(report.caps.short) }}　总额 {{ pct(report.caps.gross) }}　净额 {{ pct(report.caps.net) }}</p>
      </section>
      <section class="panel block">
        <p v-if="audited.length" class="phase-summary">4H 错峰复测 · {{audited.length}} 个方案中，四个采样起点均盈利的有 <b>{{profitable}}</b> 个。选择方案查看各起点的收益与回撤。</p>
        <nav aria-label="策略分组">
          <button v-for="name in groups" :key="name" type="button" :aria-pressed="name === group"
                  @click="group = name; choice = null">{{ name }}</button>
        </nav>
        <p>各方案使用同一份 200 USDT 本金独立回放，收益不可相加。点击方案查看盈亏来源。表中双倍成本为验证段加压结果。</p>
        <div class="compare">
          <div class="scroll">
            <table aria-label="候选策略成本与风险">
              <thead><tr><th>方案</th><th>周期</th><th>级别</th><th>训练净利</th><th>相对空仓</th>
                <th>验证净利</th><th>双倍成本</th><th>最大回撤</th><th>交易数</th></tr></thead>
              <tbody>
                <tr v-for="r in rows" :key="r.key" :class="{chosen: selected.key === r.key}">
                  <th scope="row"><button type="button" :aria-pressed="selected.key === r.key" @click="choice = r.key">{{ r.name }}</button></th>
                  <td>{{ r.frame }}</td><td>{{ r.grade }}</td><td>{{ money(r.train?.net) }}</td>
                  <td>
                    <svg v-if="r.delta != null" viewBox="0 0 100 12" role="img" :aria-label="money(r.delta) + ' USDT'">
                      <path d="M50,0V12" stroke="var(--control-edge)"/>
                      <rect :x="r.delta < 0 ? 50 - width(r) : 50" y="2" :width="width(r)" height="8" rx="1" :class="tone(r.delta)" fill="currentColor"/>
                    </svg>
                    <span v-else>—</span>
                  </td>
                  <td :class="tone(r.test?.net)"><b>{{ money(r.test?.net) }}</b></td>
                  <td :class="tone(r.stress?.net)">{{ money(r.stress?.net) }}</td>
                  <td>{{ pct(r.test?.dd) }}</td><td>{{ r.test?.trades ?? '—' }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <aside aria-live="polite">
            <h3>{{ selected.name }} <small>{{ selected.grade }} · {{ grades[selected.grade] }}</small></h3>
            <p>{{ selected.reason }}</p>
            <template v-if="result">
              <dl class="ledger">
                <template v-if="result.longTrades!=null">
                  <dt>多头 / 空头笔数</dt><dd>{{result.longTrades}} / {{result.shortTrades}}</dd>
                  <dt>未达最小下单量</dt><dd>{{result.minimumBlocked}} 条腿</dd>
                </template>
                <dt>价格损益 / 资金费</dt><dd>{{ money(result.price) }} / {{ money(result.funding) }}</dd>
                <dt>手续费 / 滑点</dt><dd>{{ money(result.fees) }} / {{ money(result.slippage) }}</dd>
                <dt>验证净利 · USDT</dt><dd :class="tone(result.net)"><b>{{ money(result.net) }}</b></dd>
                <template v-if="result.longNet != null">
                  <dt>多头 / 空头净利</dt><dd>{{ money(result.longNet) }} / {{ money(result.shortNet) }}</dd>
                </template>
                <template v-if="result.active != null">
                  <dt>活跃时段 / 全部时段</dt><dd>{{ result.active }} / {{ result.windows }}</dd>
                </template>
                <template v-if="result.withoutBest != null">
                  <dt>去最佳时段后净利</dt><dd>{{ money(result.withoutBest) }}</dd>
                </template>
                <dt>最差 5% 时段平均损失率</dt><dd>{{ pct(result.tail) }}</dd>
                <dt>同风险超额 · USDT</dt><dd>{{ money(result.riskExcess) }}</dd>
                <template v-if="result.sameSide != null">
                  <dt>同方向基准 / 超额</dt><dd>{{ money(result.sameSide) }} / {{ money(result.directionExcess) }}</dd>
                </template>
                <template v-if="result.fixedStress != null">
                  <dt>固定交易双倍成本</dt><dd>{{ money(result.fixedStress) }}</dd>
                </template>
              </dl>
              <details v-if="result.rejected && Object.keys(result.rejected).length">
                <summary>未成交原因</summary>
                <p v-for="(value,key) in result.rejected" :key="key">{{key}}　{{value}} 次</p>
              </details>
              <p v-if="result.riskInterval">同风险超额 90% 区间 {{ money(result.riskInterval[0]) }} 至 {{ money(result.riskInterval[1]) }} USDT。仅作内部比较。</p>
              <p v-if="selected.holm != null">多重比较校正后 p = {{ selected.holm.toFixed(3) }}（本轮 Holm）</p>
              <p v-if="selected.evaluationFrom && selected.to">预热后自 {{ stamp(selected.evaluationFrom) }} 起，样本截至 {{ stamp(selected.to) }}。</p>
              <h4>再扣年化机会成本 · USDT</h4>
              <dl class="costs">
                <div v-for="c in costs" :key="c" :class="{main: c === 5}"><dt>{{ c }}%</dt><dd>{{ money(result.capitalCosts[c]) }}</dd></div>
              </dl>
            </template>
            <p v-else>没有可比样本，暂不计收益。</p>
          </aside>
        </div>
        <template v-if="selected.markets">
          <h3>{{selected.name}} · 验证期按市场归因</h3>
          <div class="scroll">
            <table aria-label="四市场验证期盈亏归因">
              <thead><tr><th>市场</th><th>交易数</th><th>多头净利</th><th>空头净利</th><th>价格损益</th><th>资金费</th><th>手续费</th><th>滑点</th><th>净收益</th></tr></thead>
              <tbody><tr v-for="m in selected.markets" :key="m.symbol">
                <th>{{m.symbol}} · {{names[m.symbol]}}</th><td>{{m.trades}}</td>
                <td>{{money(m.longNet)}}</td><td>{{money(m.shortNet)}}</td><td>{{money(m.price)}}</td>
                <td>{{money(m.funding)}}</td><td>{{money(m.fees)}}</td><td>{{money(m.slippage)}}</td>
                <td :class="tone(m.net)">{{money(m.net)}}</td>
              </tr></tbody>
            </table>
          </div>
          <p>手续费与滑点按支出列示，已从净收益扣除。多空净利按实际模拟成交方向归属。</p>
        </template>
        <template v-if="selected.phases">
          <h3>{{selected.name}} · 4H 错峰复测</h3>
          <p>每隔四根采样，逐次平移一根重新训练。保留原时点，四组共享历史数据，不合并盈亏。净利、同方向超额和双倍成本净利都为正且未触发停开才通过。</p>
          <div class="scroll">
            <table aria-label="四小时错峰复测">
              <thead><tr><th>采样起点</th><th>验证净利</th><th>同方向超额</th><th>双倍成本</th><th>最大回撤</th><th>交易数</th><th>检查</th></tr></thead>
              <tbody><tr v-for="p in selected.phases" :key="p.offset">
                <th>{{p.offset?'+'+p.offset*4+' 小时':'原时点'}}</th>
                <td :class="tone(p.net)">{{money(p.net)}}</td><td>{{money(p.excess)}}</td><td>{{money(p.stress)}}</td>
                <td>{{pct(p.dd)}}</td><td>{{p.trades??'—'}}</td><td>{{p.net==null?'数据不足':p.passes?'通过':'未通过'}}</td>
              </tr></tbody>
            </table>
          </div>
        </template>
        <p>金额单位为 USDT。横条以空仓为零点，在各组内按净利绝对值缩放。验证段经过研究筛选，结果不计入OKX 模拟盘或实盘，不自动替换策略。</p>
      </section>
      <section class="panel block">
        <h3>四市场状态与价格行为</h3>
        <p>OKX USDT 永续合约 · 仅展示历史研究条件。触发、失效和目标均为参考价格。</p>
        <div class="markets">
          <div v-for="p in report.plans" :key="p.symbol">
            <b>{{ p.symbol }} · {{ names[p.symbol] }}</b>
            <small>　{{ stamp(p.at) }}</small>
            <h4>{{ p.pattern }} · {{ p.side > 0 ? '多' : p.side < 0 ? '空' : '等待' }}</h4>
            <p>{{ p.trend }} · {{ p.volatility }} · {{ p.liquidity }} · {{ p.crowding }}</p>
            <p>风险 {{ p.risk }}　相关性 {{ Number.isFinite(p.correlation) ? p.correlation.toFixed(2) : '—' }}</p>
            <dl class="levels">
              <div><dt>触发</dt><dd>{{ price(p.trigger) }}</dd></div>
              <div><dt>失效</dt><dd>{{ price(p.invalid) }}</dd></div>
              <div><dt>目标</dt><dd>{{ price(p.target) }}</dd></div>
            </dl>
          </div>
        </div>
        <details>
          <summary>市场覆盖与合约限制</summary>
          <p>按 15 分钟 K 线统计，成交额单位为 USDT。周末以 UTC 为准。</p>
          <div class="scroll">
            <table aria-label="四市场合约及数据">
              <thead><tr><th>合约</th><th>合约面值</th><th>步长</th><th>最小张数</th><th>K 线</th><th>周末 K 线</th><th>成交额中位数</th><th>交易权限</th></tr></thead>
              <tbody><tr v-for="m in report.markets" :key="m.symbol"><th>{{ m.instrument }}</th>
                <td>{{ m.unit }}</td><td>{{ m.lot }}</td><td>{{ m.minimum }}</td><td>{{ m.bars }}</td>
                <td>{{ m.weekendBars }}</td><td>{{ price(m.quoteMedian) }}</td><td>{{ m.permission }}</td></tr></tbody>
            </table>
          </div>
        </details>
      </section>
      <section class="panel block">
        <details v-if="report.archive.items.length">
          <summary>历史反证与限制 · {{ report.archive.items.length }} 条</summary>
          <p>以下档案已参与历史筛选，单独列示，不并入本轮收益。</p>
          <article v-for="item in report.archive.items" :key="item.name + item.sample">
            <b>{{ item.name }}</b> <small>{{ item.sample }}</small>
            <p>{{ item.finding }}</p><p>{{ item.limit }}</p><small>{{ item.source }}</small>
          </article>
        </details>
        <details>
          <summary>样本、方法与原始来源</summary>
          <p>行情始于 {{ stamp(report.start) }} 北京时间。实验编号 {{ report.id }}</p>
          <p v-for="note in report.notes" :key="note">{{ note }}</p>
          <p v-for="source in report.sources" :key="source.url">
            <a :href="source.url" target="_blank" rel="noopener noreferrer">{{ source.name }}</a>　{{ source.note }}
          </p>
        </details>
      </section>
    </template>
  </section>
</template>

<style scoped>
.round-two{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;container-type:inline-size;color:var(--ink);font-size:13px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
header,nav{display:flex;align-items:center;flex-wrap:wrap;gap:8px 12px}
h2,h3,h4,p,dd,dl{margin:0}
h2{font-size:20px}h3{font-size:16px}h4{font-size:14px;margin-top:10px}
small,p,dt{font-size:12px;line-height:1.7;color:var(--muted);font-weight:400}
p{margin-top:6px}.stamp{margin-left:auto}
.badge{padding:4px 8px;border-radius:4px;background:var(--accent-soft);color:var(--accent)}
.block{padding:16px 20px}
.console{display:grid;grid-template-columns:auto auto 1fr;gap:14px 28px;padding:18px 20px;background:var(--console);border-radius:7px;color:var(--surface);--muted:var(--console-muted)}
.console p{grid-column:1/-1;padding-top:10px;margin:0;border-top:1px solid var(--console-rule)}
.console strong{display:block;font-size:22px;color:var(--price-display)}
.console h3{margin-top:4px}
nav{gap:6px}
nav button{padding:7px 12px;border:1px solid var(--line);border-radius:5px;background:var(--surface);cursor:pointer}
nav button[aria-pressed=true]{background:var(--accent);border-color:var(--accent);color:white}
nav button:hover{border-color:var(--accent)}
.phase-summary{border-left:3px solid var(--accent);padding:7px 10px;background:var(--accent-soft);margin:0 0 14px}
.compare{display:grid;grid-template-columns:minmax(0,1fr) minmax(335px,28%);gap:18px;margin-top:14px}
.scroll{overflow-x:auto;max-width:100%;min-width:0}
table{width:100%;border-collapse:collapse;font-size:12px;white-space:nowrap;text-align:right}
th,td{padding:10px 8px;border-bottom:1px solid var(--line)}
th{font-weight:500}thead th{color:var(--muted)}
th:first-child{position:sticky;left:0;text-align:left;background:var(--surface)}
.chosen,.chosen th{background:var(--accent-soft)}
.compare tbody th{padding:0;min-width:98px;max-width:165px;white-space:normal}
.compare button{display:block;text-align:left;padding:11px 8px;cursor:pointer;color:var(--accent);background:none;border:0;width:100%;outline-offset:-2px}
.chosen button{font-weight:600}
.compare button:hover,a{text-decoration:underline}a{color:var(--accent)}
svg{width:90px;height:14px;vertical-align:middle}
.loss{color:var(--red)}.gain{color:var(--green)}
aside,.markets>div{background:var(--paper);border-radius:6px;padding:14px}
aside{align-self:start}
.ledger{display:grid;grid-template-columns:auto 1fr;gap:5px;margin:10px 0;padding:10px 0;border-block:1px solid var(--line-strong)}
.ledger dd{text-align:right}.costs,.markets,.levels{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px;margin-top:12px}
.costs,.levels{gap:4px;text-align:center;font-size:12px}
.costs>div{padding:4px 1px;background:var(--surface);border-radius:3px}
.costs .main{box-shadow:inset 0 0 0 1px var(--accent)}
.levels{grid-template-columns:repeat(3,minmax(0,1fr));border-top:1px solid var(--line-strong);padding-top:6px}
details+details,article{margin-top:12px;padding-top:12px;border-top:1px solid var(--line)}
.markets+details{margin-top:12px}
summary{font-size:14px;font-weight:600;cursor:pointer}
@container (max-width:1140px){.compare{grid-template-columns:minmax(0,1fr)}.markets{grid-template-columns:repeat(2,minmax(0,1fr))}}
@container (max-width:700px){.stamp{margin-left:0}.console{grid-template-columns:1fr 1fr}.console>div:nth-child(3){grid-column:1/-1}.console,.block{padding:12px}.markets{grid-template-columns:minmax(0,1fr)}.compare tbody th{max-width:112px}nav button{padding:7px 9px}}
@container (max-width:355px){.costs{grid-template-columns:repeat(2,minmax(0,1fr))}.ledger{grid-template-columns:1fr}.ledger dd{text-align:left}}
</style>
