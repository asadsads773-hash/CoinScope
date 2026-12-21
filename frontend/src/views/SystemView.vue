<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import api from '../utils/api'
import { authSession } from '../utils/authSession'
import { healthAlerts, isCredentialStatus, isHealthSnapshot, statusLabel } from '../utils/phaseOne'
import { credentialLastSuccessAt, credentialState } from '../utils/okxConnections'
import { isResearchJobStatusResponse, normalizeResearchJobStatusResponse } from '../utils/researchJobs'
import QuantSafetyPanel from '../components/QuantSafetyPanel.vue'

const health = ref(null)
const venues = ref(null)
const research = ref(null)
const loading = ref(false)
const failure = ref('')
const stamp = value => {
  const time = typeof value === 'number' ? value : Date.parse(value)
  return Number.isFinite(time)
    ? new Date(time).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未核验'
}
const size = value => Number.isFinite(value) ? (value / 2 ** 30).toFixed(2) + ' GiB' : '未知'
const alerts = computed(() => loading.value && !health.value && !venues.value
  ? [] : healthAlerts(health.value, venues.value))
const statusClass = value => String(value || 'UNKNOWN').toLowerCase()
const secondsText = value => Number.isFinite(value) ? `${value} 秒` : '未核验'
const heartbeatAgeText = value => Number.isFinite(value) ? `（${value} 秒前）` : ''
const closingGapText = computed(() => {
  const pending = research.value?.schedule.closingGapCount
  const skipped = research.value?.schedule.skippedCount
  if (!Number.isFinite(pending) || !Number.isFinite(skipped)) return '未核验'
  return `${pending} 个待补 · ${skipped} 个已跳过`
})
const researchErrorLabel = code => ({
  DISABLED: '未启用',
  UNAVAILABLE: '不可用',
  UNAUTHORIZED: '服务身份校验失败',
  CONFIGURED: '未配置',
  NOT_CONFIGURED: '未配置',
  TIMEOUT: '响应超时',
  INVALID_RESPONSE: '响应无效',
}[code] || code || '未核验')
const venueLabel = item => {
  if (!item?.configured) return '未配置'
  switch (credentialState(item)) {
    case 'VERIFIED': return '已核验'
    case 'FAILED': return '核验失败'
    case 'UNRESOLVED': return '待核对'
    default: return '待核验'
  }
}
const venueClass = item => {
  if (!item?.configured) return 'unknown'
  switch (credentialState(item)) {
    case 'VERIFIED': return 'up'
    case 'FAILED': return 'down'
    case 'UNRESOLVED': return 'degraded'
    default: return 'unknown'
  }
}
const venueSummary = item => {
  if (!item?.configured) return '尚未配置 API 凭证'
  const state = credentialState(item)
  if (state === 'VERIFIED') return `${item.accountHint || '已隐藏'} · ${item.message || '只读连接与权限检查完成。'}`
  if (state === 'FAILED' || state === 'UNRESOLVED') {
    const last = credentialLastSuccessAt(item)
    return `${item.message || '本次核验未完成。'}${last ? ' 上次成功时间：' + stamp(last) : ' 无成功记录。'}`
  }
  return item.message || '尚未进行只读连接检查。'
}
const researchBadge = computed(() => {
  const value = research.value
  if (!value) return { label: '未核验', cls: 'unknown' }
  if (!value.enabled || !value.jobsEnabled) return { label: '未启用', cls: 'disabled' }
  if (!value.configured) return { label: '未配置', cls: 'down' }
  if (!value.service.available) return { label: '不可用', cls: 'down' }
  if (value.service.intakeEnabled === false) return { label: '入队关闭', cls: 'disabled' }
  if (value.service.intakeEnabled !== true) return { label: '入队未核验', cls: 'degraded' }
  if (value.service.workerClockSkew === true || value.service.workerHeartbeatState === 'FUTURE') {
    return { label: '心跳时间异常', cls: 'down' }
  }
  if (value.service.claimState === 'NO_WORKER') return { label: '无 Worker', cls: 'stale' }
  if (value.service.claimState === 'PAUSED') return { label: '领取暂停', cls: 'stale' }
  if (value.service.claimEnabled === false) return { label: '领取暂停', cls: 'stale' }
  if (value.service.claimEnabled !== true) return { label: '领取未核验', cls: 'degraded' }
  if (['STALE', 'NONE'].includes(value.service.workerHeartbeatState)) {
    return { label: 'Worker 过期', cls: 'stale' }
  }
  if (value.service.workerHeartbeatValid === false || value.service.workerHealthy === false) {
    return { label: 'Worker 过期', cls: 'stale' }
  }
  if (value.schedule.closingGapCount === null) return { label: '缺口未核验', cls: 'degraded' }
  if (value.schedule.closingGapCount > 0) return { label: '收盘缺口', cls: 'degraded' }
  if ((value.service.queueLength ?? 0) > 0) return { label: '有积压', cls: 'degraded' }
  return { label: '正常', cls: 'up' }
})

let timer
let controller
async function refresh() {
  if (loading.value) return
  loading.value = true
  failure.value = ''
  controller = new AbortController()
  const options = { signal: controller.signal, timeout: 35000 }
  const [system, account, researchStatus] = await Promise.allSettled([
    api.get('/system/health', options),
    api.get('/system/okx', options),
    api.get('/quant/research/status', options),
  ])
  if (controller.signal.aborted) return
  const nextHealth = system.status === 'fulfilled' && isHealthSnapshot(system.value?.data) ? system.value.data : null
  const nextVenues = account.status === 'fulfilled' && isCredentialStatus(account.value?.data) ? account.value.data : null
  const nextResearch = researchStatus.status === 'fulfilled' && isResearchJobStatusResponse(researchStatus.value?.data)
    ? normalizeResearchJobStatusResponse(researchStatus.value.data) : null
  health.value = nextHealth
  venues.value = nextVenues
  research.value = nextResearch
  if (!nextHealth || !nextVenues || !nextResearch) failure.value = '部分状态读取失败，旧快照已清除。'
  loading.value = false
}

onMounted(() => {
  refresh()
  timer = setInterval(refresh, 30000)
})
onBeforeUnmount(() => {
  clearInterval(timer)
  controller?.abort()
})
</script>

<template>
  <div class="operations">
    <header>
      <div>
        <h1>系统管理</h1>
        <p v-if="health">当前版本 {{ health.version }} · 采样 {{ stamp(health.sampledAt) }} 北京时间</p>
      </div>
      <div class="heading-actions">
        <span v-if="health" class="status-badge" :class="statusClass(health.status)">{{ statusLabel(health.status) }}</span>
        <button class="outline-action" :disabled="loading" @click="refresh">{{ loading ? '检查中…' : '刷新状态' }}</button>
      </div>
    </header>
    <section class="panel" role="status">
      <h2>状态提示 <small>后台每 10 秒采样 · 页面每 30 秒读取</small></h2>
      <p v-if="failure" class="negative">{{ failure }}</p>
      <p v-for="alert in alerts" :key="alert" class="negative">{{ alert }}</p>
      <p v-if="!failure && !alerts.length">{{ loading ? '正在读取服务状态…' : '当前快照没有告警。' }}</p>
    </section>
    <template v-if="authSession.user?.canTrade === true">
      <QuantSafetyPanel mode="alerts" :real="false" :can-operate="true" />
      <QuantSafetyPanel mode="alerts" :real="true" :can-operate="true" />
    </template>
    <div class="services">
      <section class="panel">
        <h2>服务器健康 <small>当前进程</small></h2>
        <dl v-if="health">
          <dt>采样时间</dt><dd>{{ stamp(health.sampledAt) }} 北京时间</dd>
          <dt>最近启动</dt><dd>{{ stamp(health.started) }}</dd>
          <dt>后端版本</dt><dd>{{ health.version }}</dd>
          <dt>构建标识</dt><dd>{{ health.build?.revision || '未标记' }}</dd>
          <dt>构建时间</dt><dd>{{ health.build?.builtAt || '未标记' }}</dd>
          <dt>进程 CPU</dt><dd>{{ Number.isFinite(health.cpu) ? (health.cpu * 100).toFixed(1) + '%' : '等待采样' }}</dd>
          <dt>JVM 堆使用 / 上限</dt><dd>{{ size(health.heapUsed) }} / {{ size(health.heapMax) }}</dd>
          <dt>工作盘可用 / 总量</dt><dd>{{ size(health.diskAvailable) }} / {{ size(health.diskTotal) }}</dd>
        </dl>
        <p v-else>暂无后端采样。</p>
      </section>

      <section class="panel">
        <h2>数据库与量化服务 <small>实际连通探测</small></h2>
        <template v-if="health">
          <div class="component-row">
            <div><b>数据库</b><small>执行 SELECT 1</small></div>
            <span class="status-badge" :class="statusClass(health.components.database.status)">{{ statusLabel(health.components.database.status) }}</span>
          </div>
          <p>{{ health.components.database.message }} · {{ health.components.database.latencyMs }} ms · {{ stamp(health.components.database.checkedAt) }}</p>
          <div class="component-row">
            <div><b>量化运行服务</b><small>/health 探针</small></div>
            <span class="status-badge" :class="statusClass(health.components.runner.status)">{{ statusLabel(health.components.runner.status) }}</span>
          </div>
          <p>{{ health.components.runner.message }} · {{ stamp(health.components.runner.checkedAt) }}</p>
        </template>
        <p v-else>等待数据库与量化服务采样。</p>
      </section>

      <section class="panel">
        <h2>行情源 <small>独立新鲜度</small></h2>
        <template v-if="health">
          <div class="component-row">
            <div><b>综合行情</b><small>至少一个来源可用</small></div>
            <span class="status-badge" :class="statusClass(health.components.market.status)">{{ statusLabel(health.components.market.status) }}</span>
          </div>
          <div class="source-grid">
            <div>
              <b>OKX 行情快照</b>
              <span class="status-badge" :class="statusClass(health.components.market.okx.status)">{{ statusLabel(health.components.market.okx.status) }}</span>
              <small>{{ health.components.market.okx.message }}</small>
              <small>最近行情 {{ stamp(health.components.market.okx.observedAt) }}</small>
            </div>
            <div>
              <b>辅助实时行情</b>
              <span class="status-badge" :class="statusClass(health.components.market.jin10.status)">{{ statusLabel(health.components.market.jin10.status) }}</span>
              <small>{{ health.components.market.jin10.message }}</small>
              <small>最近报价 {{ stamp(health.components.market.jin10.observedAt) }}</small>
            </div>
          </div>
        </template>
        <p v-else>等待行情新鲜度采样。</p>
      </section>

      <section class="panel">
        <h2>任务心跳 <small>超过 20 秒判定过期</small></h2>
        <template v-if="health">
          <article v-for="task in health.components.tasks.items" :key="task.id" class="task-row">
            <div><b>{{ task.label }}</b><small>{{ task.message }}</small></div>
            <div class="task-meta">
              <span class="status-badge" :class="statusClass(task.status)">{{ statusLabel(task.status) }}</span>
              <small>最近心跳 {{ stamp(task.lastAttemptAt) }}</small>
              <small>最近成功 {{ stamp(task.lastSuccessAt) }}</small>
            </div>
          </article>
          <p v-if="!health.components.tasks.items.length">等待任务首次心跳。</p>
        </template>
        <p v-else>等待任务心跳采样。</p>
      </section>

      <section class="panel" data-testid="research-service-status">
        <h2>研究服务 <small>队列与 Worker 心跳</small></h2>
        <template v-if="research">
          <div class="component-row">
            <div>
              <b>研究任务服务</b>
              <small>{{ research.configured ? '独立研究 API 地址已配置，仅用于任务与事件' : 'RESEARCH_API_URL 未配置，入口保持关闭' }}</small>
            </div>
            <span class="status-badge" :class="researchBadge.cls">{{ researchBadge.label }}</span>
          </div>
          <dl>
            <dt>服务版本</dt><dd>{{ research.service.version || '未报告' }}</dd>
            <dt>服务身份</dt><dd>{{ research.service.service || '未报告' }}</dd>
            <dt>入队开放</dt><dd>{{ research.service.intakeEnabled === true ? '开放' : research.service.intakeEnabled === false ? '关闭' : '未核验' }}</dd>
            <dt>领取开放</dt><dd>{{ research.service.claimState === 'NO_WORKER' ? '无 Worker' : research.service.claimEnabled === true ? '开放' : research.service.claimState === 'PAUSED' || research.service.claimEnabled === false ? '暂停' : '未核验' }}</dd>
            <dt>队列长度</dt><dd>{{ research.service.queueLength ?? '未核验' }}</dd>
            <dt>可消费队列</dt><dd>{{ research.service.executableQueueLength ?? '未核验' }} · {{ research.service.queueState || '未核验' }}</dd>
            <dt>最旧等待时长</dt><dd>{{ secondsText(research.service.oldestWaitingSeconds) }}</dd>
            <dt>Worker 心跳</dt><dd>{{ stamp(research.service.workerHeartbeatAt) }}{{ heartbeatAgeText(research.service.workerHeartbeatAgeSeconds) }}</dd>
            <dt>心跳有效性</dt><dd>{{ research.service.workerClockSkew || research.service.workerHeartbeatState === 'FUTURE' ? '时间异常（未来时间）' : research.service.workerHeartbeatState === 'FRESH' ? '有效' : ['STALE', 'NONE'].includes(research.service.workerHeartbeatState) ? '过期或缺失' : research.service.workerHeartbeatValid === true ? '有效' : research.service.workerHeartbeatValid === false ? '过期或缺失' : '未核验' }}</dd>
            <dt>Worker 状态</dt><dd>{{ research.service.workerHealthy === true ? '正常' : research.service.workerHealthy === false ? '已过期' : '未核验' }}</dd>
            <dt>最近成功</dt><dd>{{ stamp(research.service.lastSuccessAt) }}</dd>
            <dt>手工任务入口</dt><dd>{{ research.jobsEnabled ? '已启用' : '已关闭' }}</dd>
            <dt>周期调度</dt><dd>{{ research.scheduleEnabled ? '已启用' : '已关闭' }}</dd>
            <dt>调度范围</dt><dd>{{ research.schedule.instId }} · {{ research.schedule.bar }}</dd>
            <dt>收盘缺口</dt><dd>{{ closingGapText }}</dd>
            <dt>最近缺口</dt><dd>{{ stamp(research.schedule.lastGapAt) }}</dd>
            <dt>补查范围</dt><dd>最多 {{ research.schedule.maxCatchUpBuckets ?? '未核验' }} 个收盘周期</dd>
            <dt>最近已收盘</dt><dd>{{ stamp(research.schedule.lastClosedAt) }}</dd>
            <dt>最近调度触发</dt><dd>{{ stamp(research.schedule.lastAttemptAt) }}</dd>
            <dt>最近调度成功</dt><dd>{{ stamp(research.schedule.lastSuccessAt) }}</dd>
            <template v-if="research.schedule.markets?.length">
              <dt>四市场状态</dt>
              <dd>
                <span v-for="market in research.schedule.markets" :key="market.instId" class="market-schedule-tag">
                  {{ market.code }} {{ market.enabled ? '启用' : '停用' }}（{{ stamp(market.lastSuccessAt) }}）
                </span>
              </dd>
            </template>
          </dl>
          <p v-if="research.service.error" class="negative">研究服务状态：{{ researchErrorLabel(research.service.error) }}</p>
          <p v-if="research.schedule.lastError" class="negative">最近调度失败：{{ research.schedule.lastError }}</p>
          <RouterLink to="/quant-research?tab=market">打开市场状态分析 →</RouterLink>
          <span> · </span>
          <RouterLink to="/quant-research?tab=jobs">打开研究任务页 →</RouterLink>
        </template>
        <p v-else>{{ loading ? '正在读取研究服务状态…' : '研究服务状态不可用，旧快照已清除。' }}</p>
      </section>

      <section class="panel">
        <h2>OKX 交易环境 <small>凭证与只读核验</small></h2>
        <template v-if="venues">
          <div v-for="(label, key) in {demo:'模拟盘 · 默认',real:'实盘 · 真钱'}" :key="key" class="component-row">
            <div>
              <b>{{ label }}</b>
              <small>{{ venueSummary(venues[key]) }}</small>
            </div>
            <span class="status-badge" :class="venueClass(venues[key])">{{ venueLabel(venues[key]) }}</span>
          </div>
        </template>
        <p v-else>凭证配置状态不可用。</p>
        <RouterLink to="/system/okx">管理两套凭证与权限检查 →</RouterLink>
      </section>

      <section class="panel">
        <h2>版本、备份与研究</h2>
        <p>后端 {{ health?.version || '未知' }} · 两套交易账本的备份时间与恢复状态仍为“未核验”。</p>
        <p>模拟盘和实盘分别核对账单与策略收益；研究候选不会自动启动或转为实盘订单。</p>
        <RouterLink to="/quant-research?tab=forward">查看分环境验证 →</RouterLink>
      </section>
    </div>
  </div>
</template>

<style scoped>
.operations,.services{display:grid;gap:16px;min-width:0;grid-template-columns:minmax(0,1fr)}
header{display:flex;align-items:center;justify-content:space-between;gap:16px}
header p{margin:6px 0 0}.heading-actions{display:flex;align-items:center;gap:12px;flex-wrap:wrap;justify-content:flex-end}
.services{grid-template-columns:repeat(2,minmax(0,1fr))}
h1,h2{margin:0}h1{font-size:22px}h2{font-size:16px}
section{padding:20px;overflow-wrap:anywhere}
p,small,dt{font-size:13px;font-weight:400;line-height:1.75;color:var(--muted)}
small{display:block;margin-top:3px}a{color:var(--accent);font-size:13px}
dl{display:grid;grid-template-columns:auto 1fr;gap:12px}dd{margin:0;text-align:right;font-family:var(--mono)}
.status-badge{display:inline-flex;padding:2px 8px;border:1px solid var(--line);border-radius:999px;font-size:11px;white-space:nowrap;color:var(--muted)}
.status-badge.up,.status-badge.healthy{color:var(--accent);border-color:var(--accent)}
.status-badge.down,.status-badge.stale{color:var(--red);border-color:var(--red)}
.status-badge.degraded{border-color:var(--amber,var(--accent));color:var(--amber,var(--accent))}
.status-badge.disabled{color:var(--muted);border-color:var(--line)}
.component-row,.task-row{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:10px 0;border-top:1px solid var(--line)}
.component-row:first-of-type,.task-row:first-of-type{border-top:0}
.component-row b,.task-row b{font-size:13px}.task-meta{display:grid;justify-items:end;flex:none}
.source-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px;margin-top:12px}
.source-grid>div{display:grid;gap:4px;padding:12px;border:1px solid var(--line);border-radius:6px}
@media(max-width:1050px){.services{grid-template-columns:minmax(0,1fr)}}
@media(max-width:620px){.operations{padding-inline:0}header{container-type:inline-size;align-items:flex-start}.source-grid{grid-template-columns:1fr}dl{grid-template-columns:1fr;gap:4px}dd{text-align:left;margin-bottom:8px}.task-row{align-items:flex-start}.task-meta{justify-items:end}}
@media(max-width:520px){header{flex-wrap:wrap}.heading-actions{width:100%;justify-content:space-between}}
</style>
