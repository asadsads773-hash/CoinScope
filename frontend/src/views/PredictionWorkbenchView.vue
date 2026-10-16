<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import AppIcon from '../components/AppIcon.vue'
import PredictionMarketChart from '../components/PredictionMarketChart.vue'
import PredictionEquityChart from '../components/PredictionEquityChart.vue'
import { usePredictionStore } from '../stores/prediction'
import { availableBacktests, compatibleModels, forecastLabels, pendingTask, predictionDefaults, taskLabels, taskStatusLabels, validatePredictionConfig } from '../utils/prediction'

const workbench = usePredictionStore()
const tab = ref('overview')
const strategyId = ref('')
const modelId = ref('')
const reportId = ref('')
const ruleDirection = ref('LONG')
const syncCount = ref(2000)
const ruleName = ref('BTC 1H 混合规则')
const form = reactive({ ...predictionDefaults })
const actionError = ref('')
const notice = ref('')
const tabs = [{ id: 'overview', label: '预测概览' }, { id: 'rules', label: '规则配置' }, { id: 'models', label: '模型训练' }, { id: 'backtest', label: '历史回测' }, { id: 'history', label: '预测记录' }]
const selectedStrategy = computed(() => workbench.state.strategies.find(row => String(row.id) === strategyId.value))
const models = computed(() => compatibleModels(workbench.state.models, strategyId.value))
const selectedModel = computed(() => models.value.find(row => String(row.id) === modelId.value))
const reports = computed(() => availableBacktests(workbench.state, strategyId.value))
const report = computed(() => reports.value.find(row => String(row.id) === reportId.value)?.result)
const currentPrediction = computed(() => workbench.state.predictions.find(row => String(row.strategyId) === strategyId.value && String(row.modelId) === modelId.value))
const prediction = computed(() => currentPrediction.value?.result)
const shownReasons = computed(() => prediction.value?.reasons?.filter(reason => !reason.direction || reason.direction === ruleDirection.value) || [])
const runningTasks = computed(() => workbench.state.tasks.filter(pendingTask))
const busy = computed(() => workbench.actionCount > 0 || runningTasks.value.length > 0)
const candles = computed(() => workbench.state.data.latestCandles || [])
const lastCandle = computed(() => candles.value.at(-1))
const contiguousCount = computed(() => workbench.state.data.contiguousCount ?? workbench.state.data.count)
const hasData = computed(() => contiguousCount.value >= 600)
const serviceAvailable = computed(() => workbench.state.service?.available === true)
const config = computed(() => selectedStrategy.value?.config || form)
const draftChanged = computed(() => selectedStrategy.value && JSON.stringify(form) !== JSON.stringify({ ...predictionDefaults, ...selectedStrategy.value.config }))
const training = computed(() => selectedModel.value?.result?.training)
const metrics = computed(() => selectedModel.value?.result?.metrics)
const history = computed(() => workbench.state.predictions.filter(row => !strategyId.value || String(row.strategyId) === strategyId.value))
const stage = computed(() => !hasData.value ? 0 : !selectedStrategy.value ? 1 : !selectedModel.value ? 2 : 3)
const workflow = [{ label: '同步真实 K 线', detail: 'BTC 永续 · 1 小时', tab: 'overview' }, { label: '保存规则版本', detail: '指标筛选与风险参数', tab: 'rules' }, { label: '训练预测模型', detail: '按时间划分样本', tab: 'models' }, { label: '生成最新预测', detail: '查看规则通过情况', tab: 'overview' }]

const fieldGroups = [
  { title: '预测目标', note: '根据未来收盘收益，区分上涨、横盘和下跌。', fields: [
    { key: 'horizon', label: '预测未来小时数', min: 1, max: 24, step: 1 },
    { key: 'moveThreshold', label: '涨跌分类阈值', unit: '%', scale: 100, min: 0.01, max: 10, step: 0.01 },
    { key: 'minProbability', label: '方向估计值门槛', unit: '%', scale: 100, min: 34, max: 99, step: 1 },
    { key: 'minProbabilityGap', label: '多空估计值差距', unit: '%', scale: 100, min: 0, max: 90, step: 1 },
  ] },
  { title: '指标筛选', note: '模型方向与已开启的指标条件同时满足，才产生方向信号。', fields: [
    { key: 'useTrendFilter', label: 'EMA 趋势筛选', boolean: true },
    { key: 'emaFast', label: '快 EMA 周期', min: 2, max: 120, step: 1 },
    { key: 'emaSlow', label: '慢 EMA 周期', min: 3, max: 240, step: 1 },
    { key: 'useRsiFilter', label: 'RSI 区间筛选', boolean: true },
    { key: 'rsiPeriod', label: 'RSI 周期', min: 2, max: 100, step: 1 },
    { key: 'rsiLongMin', label: '看多 RSI 下限', min: 0, max: 100, step: 1 },
    { key: 'rsiLongMax', label: '看多 RSI 上限', min: 0, max: 100, step: 1 },
    { key: 'rsiShortMin', label: '看空 RSI 下限', min: 0, max: 100, step: 1 },
    { key: 'rsiShortMax', label: '看空 RSI 上限', min: 0, max: 100, step: 1 },
    { key: 'useVolumeFilter', label: '成交量筛选', boolean: true },
    { key: 'minVolumeRatio', label: '最低量比', unit: '倍', min: 0, max: 10, step: 0.1 },
    { key: 'maxAtrRatio', label: '最高 ATR / 价格', unit: '%', scale: 100, min: 0.01, max: 20, step: 0.01 },
  ] },
  { title: '回测与风险参数', note: '单一持仓、权益限制仓位，按下一根 K 线开盘价撮合。', fields: [
    { key: 'initialCapital', label: '回测初始资金', unit: 'USDT', min: 100, max: 100000000, step: 100 },
    { key: 'riskFraction', label: '每笔计划风险', unit: '%', scale: 100, min: 0.01, max: 5, step: 0.01 },
    { key: 'stopAtr', label: '止损 ATR 倍数', unit: '倍', min: 0.1, max: 10, step: 0.1 },
    { key: 'rewardRisk', label: '目标盈亏比', unit: '倍', min: 0.1, max: 10, step: 0.1 },
    { key: 'maxHoldingBars', label: '最长持仓小时数', min: 1, max: 120, step: 1 },
    { key: 'feeRate', label: '单边手续费率', unit: '%', scale: 100, min: 0, max: 1, step: 0.01 },
    { key: 'slippageRate', label: '单边滑点', unit: '%', scale: 100, min: 0, max: 2, step: 0.01 },
    { key: 'allowShort', label: '允许看空回测', boolean: true },
  ] },
]

const number = (value, digits = 2) => value == null || !Number.isFinite(Number(value)) ? '—' : Number(value).toLocaleString('en-US', { maximumFractionDigits: digits })
const percent = value => value == null || !Number.isFinite(Number(value)) ? '—' : `${number(Number(value) * 100)}%`
function time(value) {
  if (value == null || value === '') return '—'
  const parsed = typeof value === 'number' || /^\d+$/.test(String(value)) ? Number(value) : Date.parse(value)
  return Number.isFinite(parsed) ? new Date(parsed).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }) : '—'
}
const shortId = value => String(value || '').slice(0, 8)
const directionClass = signal => ['LONG', 'UP'].includes(signal) ? 'positive' : ['SHORT', 'DOWN'].includes(signal) ? 'negative' : 'neutral'
const outcomeLabel = outcome => outcome?.status === 'RESOLVED' ? (outcome.correct ? '判断正确' : '判断未命中') : '等待未来收盘'
const strategyName = id => workbench.state.strategies.find(row => String(row.id) === String(id))?.name || shortId(id)
const displayedField = field => Number((Number(form[field.key]) * (field.scale || 1)).toFixed(8))
function updateField(field, event) { form[field.key] = event.target.value === '' ? '' : Number(event.target.value) / (field.scale || 1) }
function actual(value) {
  if (value == null) return '—'
  if (typeof value === 'number') return number(value, 4)
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (typeof value === 'object' && ['close', 'emaFast', 'emaSlow'].every(key => Number.isFinite(Number(value[key])))) {
    return `收盘 ${number(value.close)} · EMA ${config.value.emaFast} ${number(value.emaFast)} · EMA ${config.value.emaSlow} ${number(value.emaSlow)}`
  }
  return typeof value === 'object' ? JSON.stringify(value) : String(value)
}
function applyStrategy(row) { Object.assign(form, predictionDefaults, row.config); ruleName.value = row.name }

watch(() => workbench.state.strategies, rows => {
  if (!rows.some(row => String(row.id) === strategyId.value)) strategyId.value = rows[0] ? String(rows[0].id) : ''
}, { immediate: true })
watch(strategyId, () => {
  if (selectedStrategy.value) applyStrategy(selectedStrategy.value)
  // Initial state hydration can queue the models watcher before this watcher.
  // Select compatible records here so a later strategy callback never clears
  // the model/report already discovered from that same state response.
  modelId.value = models.value[0] ? String(models.value[0].id) : ''
  reportId.value = reports.value[0] ? String(reports.value[0].id) : ''
})
watch(models, rows => { if (!rows.some(row => String(row.id) === modelId.value)) modelId.value = rows[0] ? String(rows[0].id) : '' }, { immediate: true })
watch(reports, rows => { if (!rows.some(row => String(row.id) === reportId.value)) reportId.value = rows[0] ? String(rows[0].id) : '' }, { immediate: true })
watch(prediction, result => { if (result) ruleDirection.value = result.signal === 'SHORT' || result.mlClass === 'DOWN' ? 'SHORT' : 'LONG' })

async function act(operation, message) {
  actionError.value = ''; notice.value = ''
  try { const result = await operation(); notice.value = message; return result }
  catch (error) { actionError.value = error.message; return null }
}
async function saveRules() {
  const invalid = validatePredictionConfig(ruleName.value, form)
  if (invalid) { actionError.value = invalid; notice.value = ''; return }
  const row = await act(() => workbench.saveStrategy({ name: ruleName.value.trim(), config: { ...form } }), '已保存新的规则版本。训练、预测和回测将使用这个版本。')
  if (row?.id) strategyId.value = String(row.id)
}
async function synchronize() {
  if (!Number.isInteger(Number(syncCount.value)) || Number(syncCount.value) < 600 || Number(syncCount.value) > 10000) { actionError.value = '同步数量需为 600 至 10,000 的整数。'; return }
  await act(() => workbench.syncData(Number(syncCount.value)), 'K 线同步任务已提交，可在任务列表查看进度。')
}
const train = () => act(() => workbench.train(strategyId.value), '模型训练已提交，完成后可查看样本外评估和生成预测。')
const runBacktest = () => act(() => workbench.backtest(strategyId.value), '历史回测已提交，完成后会显示权益曲线和交易明细。')
const predict = () => act(() => workbench.predict(strategyId.value, modelId.value), '最新预测已保存，未来目标 K 线收盘后将核对结果。')
function restoreForm() { selectedStrategy.value ? applyStrategy(selectedStrategy.value) : Object.assign(form, workbench.state.defaults || predictionDefaults); actionError.value = ''; notice.value = '' }
function navigateStep(index) { tab.value = workflow[index].tab }
async function viewTask(task) {
  strategyId.value = String(task.strategyId)
  tab.value = task.kind === 'TRAIN' ? 'models' : 'backtest'
  await nextTick()
  if (task.kind === 'TRAIN' && task.result?.id) modelId.value = String(task.result.id)
  if (task.kind === 'BACKTEST') reportId.value = String(task.id)
}

let timer
let disposed = false
function stopPolling() { clearInterval(timer); timer = undefined; workbench.cancelRefresh() }
function startPolling() {
  stopPolling()
  if (disposed || document.visibilityState === 'hidden') return
  void workbench.refresh()
  timer = setInterval(() => { void workbench.refresh() }, 3000)
}
onMounted(() => { document.addEventListener('visibilitychange', startPolling); startPolling() })
onBeforeUnmount(() => { disposed = true; document.removeEventListener('visibilitychange', startPolling); stopPolling() })
</script>

<template>
  <div class="prediction-workbench page-stack">
    <header class="prediction-head">
      <div><div class="eyebrow"><span class="eyebrow-line"></span> BTC · HYBRID FORECAST</div><h1>行情预测<span class="prediction-beta">研究工作台</span></h1><p>用机器学习判断方向，用指标规则筛选信号，再用历史回测检验。</p></div>
      <div class="prediction-instrument"><span class="prediction-btc">₿</span><div><strong>BTC / USDT</strong><small>OKX 永续合约 · 1 小时</small></div><span class="prediction-service" :class="{ online: serviceAvailable }">{{ serviceAvailable ? '服务就绪' : '服务待连接' }}</span></div>
    </header>

    <div v-if="workbench.error || actionError" class="notice error-notice" role="alert">{{ actionError || workbench.error }}<button v-if="workbench.error" type="button" class="text-action" @click="workbench.refresh()">刷新重试</button></div>
    <div v-if="notice" class="prediction-notice" role="status">{{ notice }}<button type="button" aria-label="关闭提示" @click="notice = ''"><AppIcon name="close" /></button></div>

    <ol class="prediction-workflow" aria-label="预测流程">
      <li v-for="(step, index) in workflow" :key="step.label" :class="{ complete: index < stage, current: index === stage }"><button type="button" @click="navigateStep(index)"><span class="prediction-step-index">{{ index < stage ? '✓' : index + 1 }}</span><span><strong>{{ step.label }}</strong><small>{{ step.detail }}</small></span><AppIcon v-if="index < 3" name="arrowRight" /></button></li>
    </ol>

    <section class="panel prediction-data-bar" aria-label="研究数据与规则版本">
      <div class="prediction-data-status"><span class="prediction-dot" :class="{ online: hasData }"></span><div><strong>{{ number(workbench.state.data.count, 0) }} 根已收盘 K 线</strong><small v-if="workbench.state.data.count">{{ time(workbench.state.data.firstTime) }} → {{ time(workbench.state.data.lastTime) }}<span v-if="workbench.state.data.gaps"> · {{ workbench.state.data.gaps }} 处缺口</span></small><small v-else>同步真实数据后开始训练；至少需要 600 根连续 K 线。</small></div></div>
      <div class="prediction-sync-controls"><label class="sr-only" for="prediction-sync-count">同步 K 线数量</label><select id="prediction-sync-count" v-model.number="syncCount" :disabled="busy"><option :value="600">600 根</option><option :value="2000">2,000 根</option><option :value="5000">5,000 根</option><option :value="10000">10,000 根</option></select><button class="outline-action" type="button" :disabled="busy" @click="synchronize"><AppIcon name="clock" />{{ runningTasks.some(task => task.kind === 'SYNC') ? '正在同步' : '同步 K 线' }}</button></div>
    </section>

    <div class="prediction-version-bar"><label>规则版本<select v-model="strategyId" :disabled="busy"><option value="" disabled>请先保存规则版本</option><option v-for="(row, index) in workbench.state.strategies" :key="row.id" :value="String(row.id)">{{ row.name }} · {{ shortId(row.id) }}</option></select></label><label>预测模型<select v-model="modelId" :disabled="busy || !models.length"><option value="" disabled>{{ selectedStrategy ? '此版本尚未训练模型' : '先选择规则版本' }}</option><option v-for="row in models" :key="row.id" :value="String(row.id)">{{ time(row.createdAt) }} · {{ shortId(row.id) }}</option></select></label><span class="prediction-version-note">{{ selectedStrategy ? `当前操作使用已保存版本 ${shortId(strategyId)}` : '每次保存创建独立版本，方便复现结果。' }}</span><button type="button" class="square-action" aria-label="刷新预测工作台" :disabled="workbench.loading" @click="workbench.refresh()"><AppIcon name="clock" /></button></div>

    <nav class="prediction-tabs" aria-label="预测工作台模块"><button v-for="item in tabs" :key="item.id" type="button" :aria-current="tab === item.id ? 'page' : undefined" :class="{ active: tab === item.id }" @click="tab = item.id">{{ item.label }}<span v-if="item.id === 'history' && history.length">{{ history.length }}</span></button></nav>

    <div v-if="runningTasks.length" class="prediction-task-running" role="status"><span class="prediction-running-marker"></span>{{ runningTasks.map(task => `${taskLabels[task.kind] || task.kind} · ${taskStatusLabels[task.status]}`).join('；') }}<small>任务在后台执行，完成后自动更新。</small></div>

    <section v-if="tab === 'overview'" class="prediction-overview">
      <div class="prediction-main-stack">
        <article class="panel prediction-market-panel">
          <div class="prediction-panel-heading"><div><div class="eyebrow">已收盘行情</div><h2>BTC 永续 <span class="prediction-caption">1H</span></h2></div><div class="prediction-last-price"><strong>{{ number(lastCandle?.close) }}</strong><small>USDT · 最近收盘价</small></div></div>
          <div class="prediction-chart-legend"><span><i class="ema-fast"></i>EMA {{ config.emaFast }}</span><span><i class="ema-slow"></i>EMA {{ config.emaSlow }}</span><span>成交量 · 张</span></div>
          <PredictionMarketChart v-if="candles.length" :candles="candles" :fast="Number(config.emaFast)" :slow="Number(config.emaSlow)" />
          <div v-else class="prediction-chart-empty"><AppIcon name="chart" /><h3>先把研究数据准备好</h3><p>同步 BTC 永续已收盘 K 线，查看行情、均线与成交量。</p><button type="button" class="primary-action" :disabled="busy" @click="synchronize">同步 {{ number(syncCount, 0) }} 根 K 线</button></div>
          <div class="prediction-chart-footer"><span>只使用已收盘 K 线 · 时间显示为北京时间</span><span>最近收盘 {{ lastCandle ? time(Number(lastCandle.time) + 3600000) : '—' }}</span></div>
        </article>

        <article class="panel prediction-explanation"><div><span class="prediction-explanation-symbol">ML<span>+</span>RULES</span><h3>先看模型方向，再看规则是否通过</h3><p>上涨、横盘、下跌三个估计值描述模型判断。均线、RSI、量比和波动过滤共同决定看多、看空或等待。</p></div><div class="prediction-explanation-meta"><span>预测窗口<strong>{{ config.horizon }} 小时</strong></span><span>分类阈值<strong>±{{ percent(config.moveThreshold) }}</strong></span><span>样本要求<strong>连续已收盘 K 线</strong></span></div></article>
      </div>

      <aside class="prediction-signal-stack">
        <article class="panel prediction-signal-panel">
          <div class="prediction-panel-heading"><h2>最新预测</h2><span class="prediction-caption">未来 {{ config.horizon }} 小时</span></div>
          <template v-if="prediction">
            <div class="prediction-direction" :class="directionClass(prediction.signal)"><span>{{ forecastLabels[prediction.signal] || prediction.signal }}</span><small>模型判断：{{ forecastLabels[prediction.mlClass] || prediction.mlClass }}</small></div>
            <div class="prediction-probabilities"><div v-for="item in [{ key: 'up', label: '上涨', style: 'up' }, { key: 'sideways', label: '横盘', style: 'flat' }, { key: 'down', label: '下跌', style: 'down' }]" :key="item.key"><span>{{ item.label }}</span><strong>{{ percent(prediction.probabilities?.[item.key]) }}</strong><div><i :class="item.style" :style="{ width: `${Math.max(0, Math.min(100, Number(prediction.probabilities?.[item.key] || 0) * 100))}%` }"></i></div></div></div>
            <dl class="prediction-signal-details"><div><dt>参考收盘价</dt><dd>{{ number(prediction.referencePrice) }} USDT</dd></div><div><dt>信号生成</dt><dd>{{ time(prediction.signalTime || currentPrediction.createdAt) }}</dd></div><div><dt>目标收盘</dt><dd>{{ time(prediction.horizonTargetTime) }}</dd></div><div><dt>后续验证</dt><dd>{{ outcomeLabel(currentPrediction.outcome) }}</dd></div></dl>
          </template>
          <div v-else class="prediction-signal-empty"><span class="prediction-empty-glyph">—</span><h3>{{ !selectedStrategy ? '保存你的第一份规则' : !selectedModel ? '训练这个规则的模型' : '模型已就绪，生成最新预测' }}</h3><p>{{ !selectedStrategy ? '先配置指标与风险参数，再创建可复现的规则版本。' : !selectedModel ? '用真实历史行情训练，查看样本外判断表现。' : '读取最近已收盘 K 线，检查模型方向与指标规则。' }}</p><button v-if="!selectedStrategy" type="button" class="outline-action" @click="tab = 'rules'">配置规则<AppIcon name="arrowRight" /></button><button v-else-if="!selectedModel" type="button" class="outline-action" @click="tab = 'models'">查看模型训练<AppIcon name="arrowRight" /></button></div>
          <button type="button" class="primary-action prediction-wide-action" :disabled="busy || !modelId || !serviceAvailable" @click="predict">{{ workbench.actionCount ? '处理中…' : '生成最新预测' }}<AppIcon name="arrowRight" /></button>
          <p class="prediction-help">估计值未经概率校准，供研究参考。预测信号需要人工判断。</p>
        </article>
        <article class="panel prediction-rules-panel"><div class="prediction-panel-heading"><h2>规则检查</h2><button type="button" class="text-action" @click="tab = 'rules'">查看配置</button></div><template v-if="prediction?.reasons?.length"><div class="prediction-reason-direction"><button type="button" :class="{ active: ruleDirection === 'LONG' }" @click="ruleDirection = 'LONG'">看多条件</button><button type="button" :class="{ active: ruleDirection === 'SHORT' }" @click="ruleDirection = 'SHORT'">看空条件</button></div><ul class="prediction-checklist"><li v-for="reason in shownReasons" :key="reason.key"><span class="prediction-check" :class="{ passed: reason.passed && reason.enabled !== false, disabled: reason.enabled === false }">{{ reason.enabled === false ? '—' : reason.passed ? '✓' : '×' }}</span><div><strong>{{ String(reason.label).replaceAll('概率', '估计值') }}<span v-if="reason.enabled === false" class="prediction-caption"> · 已关闭</span></strong><small>当前：{{ actual(reason.actual) }}<template v-if="reason.expected != null && reason.enabled !== false"> · 要求：{{ actual(reason.expected) }}</template></small></div></li></ul></template><div v-else class="prediction-compact-empty">生成预测后，这里会逐项显示模型门槛、趋势、RSI、量比与波动条件。</div></article>
      </aside>
    </section>

    <section v-else-if="tab === 'rules'" class="panel prediction-config-panel">
      <div class="prediction-panel-heading"><div><h2>指标规则与回测参数</h2><p>修改后保存为新版本；已有模型和报告继续关联原来的规则。</p></div><span v-if="draftChanged" class="prediction-draft-label">有未保存的修改</span></div>
      <form @submit.prevent="saveRules">
        <label class="prediction-name-field">规则版本名称<input v-model="ruleName" type="text" maxlength="100" required placeholder="例如 BTC 1H 趋势过滤" /></label>
        <fieldset v-for="group in fieldGroups" :key="group.title" class="prediction-fieldset"><legend>{{ group.title }}</legend><p>{{ group.note }}</p><div class="prediction-fields"><label v-for="field in group.fields" :key="field.key"><span>{{ field.label }}</span><select v-if="field.boolean" v-model="form[field.key]"><option :value="true">开启</option><option :value="false">关闭</option></select><span v-else class="prediction-field-input"><input type="number" :value="displayedField(field)" :min="field.min" :max="field.max" :step="field.step" required @input="updateField(field, $event)" /><span v-if="field.unit">{{ field.unit }}</span></span></label></div></fieldset>
        <div class="prediction-config-footer"><p>训练、预测、回测使用顶部选中的已保存版本。</p><div><button type="button" class="outline-action" :disabled="busy" @click="restoreForm">恢复已保存参数</button><button type="submit" class="primary-action" :disabled="busy || !serviceAvailable">保存为新版本<AppIcon name="plus" /></button></div></div>
      </form>
    </section>

    <section v-else-if="tab === 'models'" class="prediction-models">
      <article class="panel prediction-training-intro"><div><div class="eyebrow">HISTOGRAM GRADIENT BOOSTING</div><h2>用过去训练，留出后面的行情检验</h2><p>按时间顺序划分训练与评估样本，并在边界留出预测窗口，避免未来数据泄漏。评估后使用已知历史重新训练最新预测模型。</p><span v-if="selectedStrategy" class="prediction-caption">规则：{{ selectedStrategy.name }} · {{ shortId(strategyId) }}</span></div><button type="button" class="primary-action" :disabled="busy || !strategyId || !hasData || !serviceAvailable" @click="train">{{ runningTasks.some(task => task.kind === 'TRAIN') ? '正在训练…' : '训练新模型' }}<AppIcon name="command" /></button></article>
      <p v-if="!hasData || !strategyId" class="prediction-precondition">{{ !hasData ? '请先同步至少 600 根连续的已收盘 K 线。' : '请先在规则配置中保存一个版本。' }}</p>
      <template v-if="selectedModel && metrics">
        <div class="prediction-metrics-grid"><article class="panel"><span>样本外准确率</span><strong>{{ percent(metrics.accuracy) }}</strong><small>按真实未来分类核对</small></article><article class="panel"><span>Macro F1</span><strong>{{ number(metrics.macroF1, 3) }}</strong><small>三个类别等权衡量</small></article><article class="panel"><span>多数类基准</span><strong>{{ percent(metrics.baselineAccuracy) }}</strong><small>始终预测最多的类别</small></article><article class="panel"><span>评估样本</span><strong>{{ number(training?.testSamples, 0) }}</strong><small>训练 {{ number(training?.trainSamples, 0) }} · 留空 {{ training?.purgeBars ?? '—' }} 根</small></article></div>
        <div class="prediction-model-detail-grid"><article class="panel prediction-detail-panel"><h2>分类混淆矩阵</h2><p>行是实际类别，列是模型预测类别。</p><table class="prediction-matrix"><thead><tr><th>实际 / 预测</th><th v-for="label in metrics.labels" :key="label">{{ forecastLabels[label] || label }}</th></tr></thead><tbody><tr v-for="(row, index) in metrics.confusionMatrix" :key="index"><th>{{ forecastLabels[metrics.labels?.[index]] || metrics.labels?.[index] }}</th><td v-for="(value, column) in row" :key="column" :class="{ diagonal: index === column }">{{ number(value, 0) }}</td></tr></tbody></table></article><article class="panel prediction-detail-panel"><h2>模型版本与数据窗口</h2><dl class="prediction-signal-details"><div><dt>模型版本</dt><dd>{{ shortId(selectedModel.id) }}</dd></div><div><dt>创建时间</dt><dd>{{ time(selectedModel.createdAt) }}</dd></div><div><dt>训练区间</dt><dd>{{ time(training?.trainStart) }} → {{ time(training?.trainEnd) }}</dd></div><div><dt>评估区间</dt><dd>{{ time(training?.testStart) }} → {{ time(training?.testEnd) }}</dd></div></dl><h3 class="prediction-features-title">使用的特征</h3><div class="prediction-feature-tags"><span v-for="feature in selectedModel.result.features" :key="feature">{{ feature }}</span></div></article></div>
      </template>
      <article v-else class="panel prediction-large-empty"><AppIcon name="command" /><h3>还没有这个规则的模型</h3><p>训练完成后可查看准确率、F1、基准表现和分类混淆矩阵。</p></article>
      <article v-if="models.length" class="panel prediction-table-panel"><div class="prediction-panel-heading"><h2>模型版本</h2><span class="prediction-caption">{{ models.length }} 个版本</span></div><div class="prediction-table-scroll"><table><thead><tr><th>模型</th><th>训练时间</th><th>准确率</th><th>Macro F1</th><th>评估样本</th><th></th></tr></thead><tbody><tr v-for="row in models" :key="row.id"><td class="mono">{{ shortId(row.id) }}</td><td>{{ time(row.createdAt) }}</td><td>{{ percent(row.result?.metrics?.accuracy) }}</td><td>{{ number(row.result?.metrics?.macroF1, 3) }}</td><td>{{ number(row.result?.training?.testSamples, 0) }}</td><td><button type="button" class="text-action" @click="modelId = String(row.id)">{{ modelId === String(row.id) ? '当前模型' : '选择模型' }}</button></td></tr></tbody></table></div></article>
    </section>

    <section v-else-if="tab === 'backtest'" class="prediction-backtests">
      <article class="panel prediction-training-intro"><div><div class="eyebrow">OUT-OF-SAMPLE BACKTEST</div><h2>检验规则在后续历史行情中的表现</h2><p>回测单独在前段数据训练，只在后段样本外交易。计入双边手续费和滑点，同根 K 线止盈止损同时触发时先算止损。</p><span class="prediction-caption">单一持仓 · 仓位受权益限制 · 不使用杠杆 · 不计资金费</span></div><button type="button" class="primary-action" :disabled="busy || !strategyId || !hasData || !serviceAvailable" @click="runBacktest">{{ runningTasks.some(task => task.kind === 'BACKTEST') ? '正在回测…' : '运行历史回测' }}<AppIcon name="chart" /></button></article>
      <div v-if="reports.length" class="prediction-report-select"><label>回测报告<select v-model="reportId"><option v-for="row in reports" :key="row.id" :value="String(row.id)">{{ time(row.createdAt) }} · {{ shortId(row.id) }}</option></select></label></div>
      <template v-if="report">
        <div class="prediction-metrics-grid prediction-backtest-metrics"><article class="panel"><span>策略收益</span><strong :class="Number(report.metrics.totalReturn) >= 0 ? 'positive' : 'negative'">{{ percent(report.metrics.totalReturn) }}</strong><small>买入持有 {{ percent(report.metrics.benchmarkReturn) }}</small></article><article class="panel"><span>最大回撤</span><strong class="negative">{{ percent(report.metrics.maxDrawdown) }}</strong><small>样本外权益回撤</small></article><article class="panel"><span>胜率 / 交易笔数</span><strong>{{ percent(report.metrics.winRate) }}<em>/ {{ number(report.metrics.tradeCount, 0) }}</em></strong><small>已平仓交易</small></article><article class="panel"><span>最终权益</span><strong>{{ number(report.metrics.finalEquity) }}</strong><small>手续费 {{ number(report.metrics.totalFees) }} USDT</small></article></div>
        <article class="panel prediction-detail-panel"><div class="prediction-panel-heading"><div><h2>权益与回撤</h2><p>交易区间 {{ time(report.backtestStart ?? report.training?.testStart) }} → {{ time(report.backtestEnd ?? report.training?.testEnd) }}</p></div><div class="prediction-chart-legend"><span><i class="equity"></i>策略权益</span><span><i class="benchmark"></i>买入持有</span></div></div><PredictionEquityChart :points="report.equityCurve || []" /><div class="prediction-backtest-extra"><span>年化夏普<strong>{{ number(report.metrics.sharpe, 3) }}</strong></span><span>盈亏比<strong>{{ number(report.metrics.profitFactor, 3) }}</strong></span><span>年化口径<strong>365 天 · 小时收益</strong></span></div><div v-if="report.assumptions?.length" class="prediction-assumptions"><strong>回测假设</strong><span v-for="assumption in report.assumptions" :key="assumption">{{ assumption }}</span></div></article>
        <article class="panel prediction-table-panel"><div class="prediction-panel-heading"><h2>交易明细</h2><span class="prediction-caption">{{ report.trades?.length || 0 }} 笔</span></div><div v-if="!report.trades?.length" class="prediction-compact-empty">这段历史没有满足全部条件的交易。可调整规则后保存新版本再回测。</div><div v-else class="prediction-table-scroll"><table><thead><tr><th>方向</th><th>入场 / 出场时间</th><th>入场价</th><th>出场价</th><th>BTC 数量</th><th>盈亏 USDT</th><th>手续费</th><th>出场原因</th></tr></thead><tbody><tr v-for="(trade, index) in report.trades" :key="index"><td :class="directionClass(trade.direction)">{{ forecastLabels[trade.direction] || trade.direction }}</td><td>{{ time(trade.entryTime) }}<small>{{ time(trade.exitTime) }}</small></td><td class="mono">{{ number(trade.entryPrice) }}</td><td class="mono">{{ number(trade.exitPrice) }}</td><td class="mono">{{ number(trade.quantity, 6) }}</td><td class="mono" :class="Number(trade.pnl) >= 0 ? 'positive' : 'negative'">{{ number(trade.pnl) }}</td><td class="mono">{{ number(trade.fees) }}</td><td>{{ trade.exitReason }}</td></tr></tbody></table></div></article>
      </template>
      <article v-else class="panel prediction-large-empty"><AppIcon name="chart" /><h3>还没有这个规则的回测报告</h3><p>选择已保存的规则版本，运行历史回测，查看样本外权益与每笔交易。</p><span v-if="!hasData || !strategyId" class="prediction-caption">{{ !hasData ? '先同步至少 600 根连续 K 线。' : '先保存一个规则版本。' }}</span></article>
    </section>

    <section v-else class="panel prediction-table-panel"><div class="prediction-panel-heading"><div><h2>预测与后续结果</h2><p>目标 K 线收盘并完成数据同步后，自动核对方向与真实收益。</p></div><span class="prediction-caption">{{ history.length }} 条记录</span></div><div v-if="!history.length" class="prediction-large-empty"><AppIcon name="clock" /><h3>你的预测会记录在这里</h3><p>生成预测后，保留当时的模型、规则和估计值，等待真实后续行情验证。</p><button type="button" class="outline-action" @click="tab = 'overview'">返回预测概览</button></div><div v-else class="prediction-table-scroll"><table><thead><tr><th>信号生成</th><th>方向 / 模型判断</th><th>上涨 / 横盘 / 下跌估计值</th><th>参考价</th><th>目标收盘</th><th>实际收益</th><th>后续结果</th><th>版本</th></tr></thead><tbody><tr v-for="row in history" :key="row.id"><td>{{ time(row.result?.signalTime || row.createdAt) }}</td><td :class="directionClass(row.result?.signal)">{{ forecastLabels[row.result?.signal] || row.result?.signal }}<small>{{ forecastLabels[row.result?.mlClass] || row.result?.mlClass }}</small></td><td class="mono">{{ percent(row.result?.probabilities?.up) }} / {{ percent(row.result?.probabilities?.sideways) }} / {{ percent(row.result?.probabilities?.down) }}</td><td class="mono">{{ number(row.result?.referencePrice) }}</td><td>{{ time(row.result?.horizonTargetTime) }}</td><td class="mono" :class="row.outcome?.status === 'RESOLVED' ? (Number(row.outcome.actualReturn) >= 0 ? 'positive' : 'negative') : 'neutral'">{{ row.outcome?.status === 'RESOLVED' ? percent(row.outcome.actualReturn) : '—' }}</td><td><span class="prediction-status" :class="{ resolved: row.outcome?.status === 'RESOLVED' }">{{ outcomeLabel(row.outcome) }}</span><small v-if="row.outcome?.actualClass">实际 {{ forecastLabels[row.outcome.actualClass] || row.outcome.actualClass }}</small></td><td class="mono">{{ shortId(row.modelId) }}<small>{{ strategyName(row.strategyId) }}</small></td></tr></tbody></table></div></section>

    <section v-if="workbench.state.tasks.length" class="panel prediction-table-panel prediction-task-panel"><div class="prediction-panel-heading"><h2>最近任务</h2><span class="prediction-caption">后台任务保留执行结果</span></div><div class="prediction-table-scroll"><table><thead><tr><th>任务</th><th>状态</th><th>提交时间</th><th>规则版本</th><th>结果</th></tr></thead><tbody><tr v-for="task in workbench.state.tasks.slice(0, 8)" :key="task.id"><td>{{ taskLabels[task.kind] || task.kind }}</td><td><span class="prediction-status" :class="{ resolved: task.status === 'SUCCEEDED', failed: task.status === 'FAILED' }">{{ taskStatusLabels[task.status] || task.status }}</span></td><td>{{ time(task.createdAt) }}</td><td>{{ task.strategyId ? strategyName(task.strategyId) : '公共 BTC K 线' }}</td><td><span v-if="task.error" class="negative">{{ task.error }}</span><button v-else-if="task.status === 'SUCCEEDED' && task.kind !== 'SYNC'" type="button" class="text-action" @click="viewTask(task)">查看{{ task.kind === 'TRAIN' ? '模型' : '报告' }}</button><span v-else class="prediction-caption">{{ task.status === 'SUCCEEDED' ? '已更新研究数据' : '自动更新进度' }}</span></td></tr></tbody></table></div></section>
    <p class="prediction-workbench-footnote">模型估计和回测表现不保证未来结果。所有结果来自实际数据与所选规则；行情预测不会自动提交交易订单。</p>
  </div>
</template>

<style src="./PredictionWorkbenchView.css"></style>
