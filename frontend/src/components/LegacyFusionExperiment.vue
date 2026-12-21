<script setup>
import { onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import api from '../utils/api'
import FusionPulse from './FusionPulse.vue'
import { fusionNames as names, projectFusionReport } from '../utils/fusionReport.js'

defineProps({compact:Boolean,candidate:Object})
defineEmits(['settings'])
const variants = { normal: '正常挂单', delay: '延迟一根', miss: '每三次漏一次', half: '半量入场' }
const scenario = defineModel('scenario', { type: String, default: 'normal' })
const report = shallowRef(null)
let rawReport = null
const state = ref('loading')
const stale = ref(false)
const loading = ref(false)
const controller = new AbortController()
const amount = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4, signDisplay: 'exceptZero' })
const date = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'medium', timeStyle: 'short' })
let timer

async function load() {
  if (loading.value) return
  clearTimeout(timer)
  loading.value = true
  try {
    const { status, data } = await api.get('/quant/fusion', { signal: controller.signal, timeout: 10000 })
    if (status === 204 || status === 202) {
      rawReport = null
      report.value = null
      state.value = status === 204 ? 'disabled' : 'waiting'
      return
    }
    report.value = projectFusionReport(data, scenario.value)
    rawReport = data
    state.value = 'ready'
  } catch (error) {
    if (error.response?.status === 403) {
      rawReport = null
      report.value = null
      state.value = 'forbidden'
    } else {
      state.value = 'failed'
    }
  } finally {
    stale.value = report.value?.mode === 'watch' && Date.now() - Date.parse(report.value.to) > 4 * 3600000 + 300000
    loading.value = false
    if (!controller.signal.aborted && !['disabled', 'forbidden'].includes(state.value)) {
      timer = setTimeout(load, state.value === 'ready' ? 60000 : 15000)
    }
  }
}

function money(value) {
  return Number.isFinite(value) ? amount.format(value) : '—'
}
function localDate(value) {
  return value ? date.format(new Date(value)) : '—'
}
function reviewLabel(account) {
  if (account.reviewReady === true) return '达到复核门槛'
  if (account.reviewReady === false) return '样本不足'
  return '未提供复核状态'
}
watch(scenario, value => {
  if (rawReport) report.value = projectFusionReport(rawReport, value)
})

function download() {
  const link = document.createElement('a')
  link.href = URL.createObjectURL(new Blob([JSON.stringify(rawReport, null, 2)], { type: 'application/json' }))
  link.download = 'BTC-4H-融合实验-' + new Date(report.value.to).toISOString().slice(0, 13).replace('T', '-') + 'UTC.json'
  link.click()
  setTimeout(() => URL.revokeObjectURL(link.href), 1000)
}

onMounted(load)
onBeforeUnmount(() => {
  controller.abort()
  clearTimeout(timer)
})
</script>

<template>
  <section class="panel fusion" aria-labelledby="legacy-fusion-title">
    <header>
      <h2 id="legacy-fusion-title">BTC 4H · {{compact?'融合与候选复测':'三期融合实验'}}</h2>
      <RouterLink v-if="!compact" class="outline-action" :to="{ name: 'quant-research', query: { tab: 'fusion' } }">
        返回多因子融合
      </RouterLink>
      <button class="outline-action" :disabled="loading" @click="load">刷新报告</button>
      <button v-if="report&&!compact" class="outline-action" @click="download">下载逐笔明细</button>
    </header>
    <FusionPulse :report="report" :scenario="scenario" :candidate="candidate" :compact="compact" :valid="state==='ready'&&!stale" @settings="$emit('settings')" />
    <p v-if="state === 'loading'" role="status">正在读取融合实验报告。</p>
    <p v-if="state === 'disabled'" role="status">当前部署未配置融合报告。配置后可点击刷新报告。</p>
    <p v-if="state === 'forbidden'" role="status">当前账号没有报告读取权限，请使用普通用户或管理员账号登录。</p>
    <p v-if="state === 'waiting'" role="status">等待研究进程发布首份报告。</p>
    <p v-if="state === 'failed'" role="alert">读取失败，正在重试。{{ report ? '当前显示上次成功的报告。' : '' }}</p>
    <template v-if="report">
      <p>历史样本 {{ localDate(report.from) }} 至 {{ localDate(report.to) }}（北京时间） ·
        VectorBT 与 vn.py 对齐 {{ report.matched ?? '—' }} 个交叉信号 · {{ {watch:'按收盘更新', replay:'历史回放'}[report.mode] ?? '未提供更新模式' }}</p>
      <p v-if="report.updatedAt">报告发布于 {{ localDate(report.updatedAt) }}（北京时间）。<template v-if="report.mode === 'watch'"> 本页每分钟检查新报告。</template></p>
      <p v-if="report.workerStatus?.phase === 'RETRY'" role="status">研究进程刷新失败，当前显示上次报告。<template v-if="report.workerStatus.nextRetryAt">预计 {{ localDate(report.workerStatus.nextRetryAt) }} 重试。</template></p>
      <p v-if="report.workerStatus?.phase === 'REFRESHING'" role="status">正在计算新一期结果，当前显示上次完整报告。</p>
      <p v-if="stale" role="status">报告尚未覆盖最近一次 4H 收盘。</p>
      <template v-if="!compact">
      <div class="phases" aria-label="三期实验结果">
        <section>
          <h2>一期 · 信号与成本</h2>
          <p>VectorBT 与 vn.py 对齐 {{ report.matched ?? '—' }} 个交叉信号。</p>
          <p>双倍成本下，原版 {{ money(report.runs.baseline.vnStress) }}，ATR 组 {{ money(report.runs.atr?.vnStress) }} USDT。</p>
        </section>
        <section>
          <h2>二期 · 成交回放</h2>
          <p>NautilusTrader · {{ variants[scenario] }}。</p>
          <p>同一原版策略在当前情景下的压力净收益为 {{ money(report.runs.baseline.barReplay.stress) }} USDT。</p>
        </section>
        <section>
          <h2>三期 · 模型过滤</h2>
          <p>Qlib 放行 {{ report.runs.qlib?.allowed ?? '—' }} 个信号，压力净收益 {{ money(report.runs.qlib?.vnStress) }} USDT。</p>
          <p>相对原版 {{ money(report.runs.qlib?.stressDelta) }} USDT。</p>
        </section>
      </div>
      <label>NautilusTrader 回放情景
        <select v-model="scenario"><option v-for="(label,key) in variants" :key="key" :value="key">{{ label }}</option></select>
      </label>
      <div class="scroll" role="region" aria-label="融合实验分组结果" tabindex="0">
        <table>
          <thead><tr><th>策略</th><th>允许入场信号</th><th>基础净收益</th><th>压力净收益</th><th>较原版</th><th>单段最大回撤</th><th>完整平仓</th><th>Nautilus 压力净收益</th></tr></thead>
          <tbody>
            <tr v-for="(run,key) in report.runs" :key="key">
              <th>{{ names[key] }}</th><td>{{ run.allowed ?? '—' }}</td><td>{{ money(run.vnBase) }}</td>
              <td>{{ money(run.vnStress) }}</td><td>{{ money(run.stressDelta) }}</td>
              <td>{{ run.maxWindowDrawdown?.toFixed(4) ?? '—' }}</td><td>{{ run.closedTrades ?? '—' }}</td>
              <td>{{ money(run.barReplay.stress) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <p>单位 USDT。vn.py 按两条路径逐段取较低净收益，单边成本 7 / 14 基点，含历史资金费。
        Nautilus 表内收益使用 4H K 线撮合。<template v-if="report.depthCheckCount != null">L2 单次入场检查覆盖 {{ report.depthCheckCount }} 个信号。</template></p>
      <details v-if="report.runs.baseline.segments">
        <summary>分段验证 · 原版在 3 段中有 {{ report.runs.baseline.segments.positiveWindows }} 段压力净收益为正</summary>
        <div class="scroll" role="region" aria-label="分段验证" tabindex="0">
          <table>
            <thead><tr><th>策略</th><th v-for="i in 3" :key="i">第 {{ i }} 段</th><th>历史筛选</th></tr></thead>
            <tbody>
              <tr v-for="(run,key) in report.runs" :key="key">
                <th>{{ names[key] }}</th>
                <td v-for="i in 3" :key="i">{{ money(run.segments?.windows[i-1].stressNetUsdt) }} / {{ run.segments?.windows[i-1].closedTrades ?? '—' }} 笔</td>
                <td>{{ run.segments?.paperEligible == null ? '—' : run.segments.paperEligible ? '通过' : '未通过' }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p>按时间先后列出各 28 天的压力净收益（USDT）和完整平仓数。历史筛选要求三段均盈利，合计至少 20 笔完整平仓，末段至少 5 笔。前向复核另行统计。</p>
      </details>
      <details v-if="report.runs.baseline.tradeDiagnostics">
        <summary>压力收益来源 · 剔除最大盈利后，原版剩余 {{ money(report.runs.baseline.tradeDiagnostics.withoutBestUsdt) }} USDT</summary>
        <div class="scroll" role="region" aria-label="压力收益来源" tabindex="0">
          <table>
            <thead><tr><th>策略</th><th>已平仓净收益</th><th>段末持仓净收益</th><th>段末估值笔数</th><th>剔除最大盈利后</th><th>盈亏平衡成本（基点）</th></tr></thead>
            <tbody>
              <tr v-for="(run,key) in report.runs" :key="key">
                <th>{{ names[key] }}</th>
                <td>{{ money(run.tradeDiagnostics?.closedNetUsdt) }}</td>
                <td>{{ money(run.tradeDiagnostics?.markedNetUsdt) }}</td>
                <td>{{ run.tradeDiagnostics?.markedExits ?? '—' }}</td>
                <td>{{ money(run.tradeDiagnostics?.withoutBestUsdt) }}</td>
                <td>{{ money(run.tradeDiagnostics?.breakEvenCostBps) }}</td>
              </tr>
            </tbody>
          </table>
        </div>
        <p>按先高后低路径归因，段末持仓按收盘价估值并计入退出费。剔除最大盈利仅从总额中扣除最大正收益，成交路径保持不变。盈亏平衡成本为负数时，即使零成本也会亏损。</p>
      </details>
      <details v-if="Object.values(report.runs).some(run => run.skipped.missedProfit != null)">
        <summary>被过滤的原版交易 · 先高后低路径，含段末估值</summary>
        <template v-for="(run,key) in report.runs" :key="key">
          <p v-if="key !== 'baseline'">{{ names[key] }} · 错过盈利 {{ money(run.skipped.missedProfit) }} USDT ·
            避开亏损 {{ money(run.skipped.avoidedLoss) }} USDT</p>
        </template>
      </details>
      <details v-if="report.forward" open>
        <summary>前向模拟 · 有效观察 {{ report.forward.observedBars ?? '—' }} 根 · 错过 {{ report.forward.missed ?? '—' }} 根决策</summary>
        <p v-if="report.forward.from">从 {{ localDate(report.forward.from) }} 观察至 {{ localDate(report.to) }}（北京时间）。</p>
        <p v-if="report.forward.reviewDays && report.forward.reviewClosedTrades">复核门槛为有效观察 {{ report.forward.reviewDays }} 天，且本组至少 {{ report.forward.reviewClosedTrades }} 笔完整平仓。</p>
        <div class="scroll" role="region" aria-label="前向模拟账户" tabindex="0">
          <table><thead><tr><th>策略</th><th>完整平仓</th><th>已实现净收益</th><th>浮动盈亏</th><th>估值净收益</th><th>压力估值净收益</th><th>最大估值回撤</th><th>复核状态</th></tr></thead>
            <tbody><tr v-for="(account,key) in report.forward.accounts" :key="key">
              <th>{{ names[key] }}</th><td>{{ account.closedTrades ?? '—' }}</td><td>{{ money(account.netRealizedPnlUsdt) }}</td>
              <td>{{ money(account.unrealizedPnlUsdt) }}</td><td>{{ money(account.netMarkedPnlUsdt) }}</td>
              <td>{{ money(account.stressMarkedPnlUsdt) }}</td><td>{{ money(account.maxMarkedDrawdownUsdt) }}</td>
              <td>{{ reviewLabel(account) }}</td>
            </tr></tbody>
          </table>
        </div>
        <p>估值净收益计入已实现盈亏、浮动盈亏与估算退出费，单位 USDT。达到样本门槛后可复核收益与回撤。</p>
      </details>
      <p v-else>本报告尚无前向模拟账户数据。</p>
      </template>
    </template>
  </section>
</template>

<style scoped>
.fusion { padding: 20px; min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; }
header { display: flex; flex-wrap: wrap; align-items: center; gap: 10px; }
header h2 { margin: 0 auto 0 0; font-size: 18px; }
.phases { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(200px, 100%), 1fr)); gap: 12px; }
.phases section { min-width: 0; display: grid; align-content: start; gap: 5px; padding: 14px; border: 1px solid var(--line); border-radius: 6px; }
.phases h2 { margin: 0; font-size: 15px; }
p { margin: 0; font-size: 13px; color: var(--muted); line-height: 1.7; }
details { min-width: 0; }
.scroll { overflow-x: auto; }
table { border-collapse: collapse; width: 100%; font-size: 13px; font-variant-numeric: tabular-nums; }
th, td { text-align: right; white-space: nowrap; padding: 10px; border-bottom: 1px solid var(--line); }
th:first-child { text-align: left; }
select { background: var(--surface); color: var(--ink); padding: 6px; border: 1px solid var(--line); }
summary { cursor: pointer; }
</style>
