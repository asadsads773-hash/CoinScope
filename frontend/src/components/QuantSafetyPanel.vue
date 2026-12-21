<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api'
import { paperAccountHeaders } from '../utils/paperAccount'
import {
  alertSeverityLabels,
  alertStatusLabels,
  isAlertEnvelope,
  isProtectionPreview,
  isProtectionState,
  isRiskSnapshot,
  normalizeAlertSeverity,
  protectionActive,
  riskStatusLabel,
} from '../utils/phaseThree'

const props = defineProps({
  real: Boolean,
  canOperate: Boolean,
  mode: { type: String, default: 'full' },
  refreshToken: { type: Number, default: 0 },
})
const emit = defineEmits(['state', 'refresh'])

const base = computed(() => props.real ? '/quant/real' : '/quant/live')
const expectedVenue = computed(() => props.real ? 'REAL' : 'DEMO')
const risk = ref(null)
const alerts = ref(null)
const protection = ref(null)
const loading = ref(false)
const error = ref('')
const notice = ref('')
const riskFailure = ref('')
const protectionFailure = ref('')
const alertFailure = ref('')
const busy = ref('')
const preview = ref(null)
const previewReason = ref('')
const previewError = ref('')
const now = ref(Date.now())
const confirmProtection = ref(false)
const confirmResume = ref(false)
const confirmReal = ref(false)
const alertStatus = ref('ACTIVE')
const alertSeverity = ref('all')

let controller
let timer
let clockTimer
let disposed = false

const timeValue = value => typeof value === 'number' ? value : Date.parse(value)
const stamp = value => {
  const time = timeValue(value)
  return Number.isFinite(time)
    ? new Date(time).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未知'
}
const number = (value, digits = 2) => value === null || value === undefined || !Number.isFinite(Number(value))
  ? '未知'
  : Number(value).toLocaleString('en-US', { maximumFractionDigits: digits })
const ratio = value => value === null || value === undefined || !Number.isFinite(Number(value))
  ? '未知'
  : (Number(value) * 100).toFixed(1) + '%'
const scopeLabel = value => {
  if (Array.isArray(value)) return value.length ? value.join('、') : '账户全部策略'
  if (value && typeof value === 'object') return scopeLabel(value.scope || value.instId || '')
  return value || '账户全部策略'
}
const message = (problem, fallback) =>
  problem.response?.data?.detail || problem.response?.data?.message || fallback
const visibleAlerts = computed(() => alerts.value?.items || [])
const protectionView = computed(() => protection.value || risk.value?.protection || null)
const activeProtection = computed(() => protectionActive(protectionView.value))
const protectionUnknown = computed(() => props.mode === 'full'
  && (protectionFailure.value !== '' || protection.value === null))
const effectiveNewRiskAllowed = computed(() => props.mode === 'full'
  && risk.value?.newRiskAllowed === true && protection.value !== null
  && !activeProtection.value && !protectionUnknown.value)
const protectionControlsDisabled = computed(() => !props.canOperate || Boolean(busy.value) || protectionUnknown.value)
const riskStatusText = computed(() => protectionUnknown.value ? '保护状态未知'
  : riskStatusLabel(risk.value?.status))
const riskStatusHint = computed(() => effectiveNewRiskAllowed.value ? '允许按规则新增风险'
  : protectionUnknown.value ? '保护状态未知，新增风险已阻断'
    : risk.value?.status === 'UNKNOWN' ? '风险数据未知，新增风险已阻断' : '新增风险已阻断')
const previewExpired = computed(() => preview.value && timeValue(preview.value.expiresAt) <= now.value)
const excludedOrder = order => typeof order === 'string' ? order
  : [order?.instId, order?.clientOrderId || order?.orderId, order?.status].filter(Boolean).join(' · ') || '未知委托'
function safeState() {
  if (props.mode !== 'full') return
  emit('state', {
    loaded: true,
    newRiskAllowed: effectiveNewRiskAllowed.value,
    protection: protection.value,
    risk: risk.value,
    riskFailure: riskFailure.value,
    protectionFailure: protectionFailure.value,
    alertFailure: alertFailure.value,
  })
}

async function loadAlerts(signal) {
  try {
    const params = { limit: 100 }
    if (alertStatus.value !== 'all') params.status = alertStatus.value
    if (alertSeverity.value !== 'all') params.severity = alertSeverity.value
    const { data } = await api.get(`${base.value}/alerts`, {
      headers: paperAccountHeaders(), signal, timeout: 20000, params,
    })
    if (!isAlertEnvelope(data, props.real)) throw new Error('告警响应不完整')
    alerts.value = data
  } catch (problem) {
    if (signal.aborted) return
    alerts.value = null
    throw problem
  }
}

async function load() {
  if (!props.canOperate || disposed) return
  controller?.abort()
  controller = new AbortController()
  const { signal } = controller
  loading.value = true
  error.value = ''
  riskFailure.value = protectionFailure.value = alertFailure.value = ''
  if (props.mode === 'full') {
    risk.value = null
    protection.value = null
    emit('state', { loaded: true, newRiskAllowed: false, protection: null, risk: null })
  }
  alerts.value = null
  try {
    if (props.mode === 'alerts') {
      await loadAlerts(signal)
    } else {
      const [riskResult, protectionResult, alertsResult] = await Promise.allSettled([
        api.get(`${base.value}/risk`, { headers: paperAccountHeaders(), signal, timeout: 30000 }),
        api.get(`${base.value}/protection`, { headers: paperAccountHeaders(), signal, timeout: 20000 }),
        loadAlerts(signal),
      ])
      if (signal.aborted) return
      const riskValid = riskResult.status === 'fulfilled' && isRiskSnapshot(riskResult.value?.data, props.real)
      const protectionValid = protectionResult.status === 'fulfilled'
        && isProtectionState(protectionResult.value?.data, props.real)
      if (riskValid) {
        risk.value = riskResult.value.data
      } else {
        risk.value = null
        riskFailure.value = '安全数据不可用：风险快照不可用或环境不匹配；旧快照已清除，新增风险保持阻断。'
      }
      if (protectionValid) {
        protection.value = protectionResult.value.data
      } else {
        protection.value = null
        protectionFailure.value = '保护状态查询失败；无法确认紧急保护开关，新增风险保持阻断，减仓状态需人工核对。'
      }
      if (alertsResult.status === 'rejected') {
        alerts.value = null
        alertFailure.value = '告警列表同步失败；风险与保护状态仍按各自结果显示，告警列表暂不可用。'
      }
      error.value = [riskFailure.value, protectionFailure.value].filter(Boolean).join(' ')
    }
  } catch (problem) {
    if (!signal.aborted) error.value = message(problem, '交易安全数据暂不可用，旧快照已清除。')
  } finally {
    if (!signal.aborted) {
      loading.value = false
      safeState()
      schedule()
    }
  }
}

function schedule() {
  window.clearTimeout(timer)
  if (disposed || !props.canOperate) return
  timer = window.setTimeout(() => { void load() }, props.mode === 'alerts' ? 30000 : 15000)
}

function acknowledged(data, id) {
  const same = value => String(value) === String(id)
  const candidate = same(data?.id) ? data
    : same(data?.alert?.id) ? data.alert
      : data?.items?.find(item => same(item.id))
  if (!candidate || !same(candidate.id) || typeof candidate.status !== 'string') return null
  return candidate
}

async function acknowledge(alert) {
  if (!props.canOperate || busy.value) return
  busy.value = `alert:${alert.id}`
  error.value = notice.value = ''
  try {
    const { data } = await api.post(`${base.value}/alerts/${alert.id}/acknowledge`, {},
      { headers: paperAccountHeaders(), timeout: 20000 })
    if (disposed) return
    const updated = acknowledged(data, alert.id)
    if (updated && alerts.value) {
      alerts.value = {
        ...alerts.value,
        items: alerts.value.items.map(item => item.id === updated.id ? { ...item, ...updated } : item),
      }
    }
    notice.value = '告警已确认，同一故障仍保持去重。'
    await load()
  } catch (problem) {
    if (!disposed) error.value = message(problem, '告警确认失败，请刷新后重试。')
  } finally {
    if (!disposed) busy.value = ''
  }
}

async function previewProtection() {
  if (protectionUnknown.value) {
    previewError.value = '保护状态未知，查询恢复前不能生成保护预览。'
    return
  }
  if (!props.canOperate || busy.value || !previewReason.value.trim()) {
    previewError.value = '请填写紧急保护原因。'
    return
  }
  busy.value = 'preview'
  previewError.value = notice.value = ''
  confirmProtection.value = false
  confirmReal.value = false
  try {
    const { data } = await api.post(`${base.value}/protection/preview`, {
      reason: previewReason.value.trim(),
    }, { headers: paperAccountHeaders(), timeout: 30000 })
    if (disposed) return
    if (!isProtectionPreview(data, props.real)) throw new Error('保护预览响应不完整')
    now.value = Date.now()
    preview.value = data
  } catch (problem) {
    if (!disposed) {
      preview.value = null
      previewError.value = message(problem, '紧急保护预览失败，未执行任何操作。')
    }
  } finally {
    if (!disposed) busy.value = ''
  }
}

async function confirmProtectionAction() {
  if (!preview.value || !confirmProtection.value || busy.value || protectionUnknown.value) return
  if (props.real && !confirmReal.value) return
  if (previewExpired.value) {
    previewError.value = '保护预览已过期，请重新预览。'
    return
  }
  busy.value = 'confirm'
  previewError.value = notice.value = error.value = ''
  try {
    const { data } = await api.post(`${base.value}/protection/confirm`, {
      previewId: preview.value.previewId,
      reason: preview.value.reason,
      confirm: true,
      ...(props.real ? { confirmReal: true } : {}),
    }, { headers: paperAccountHeaders(), timeout: 60000 })
    if (disposed) return
    if (typeof data?.active !== 'boolean' || data?.environment !== expectedVenue.value
      || typeof data?.accountId !== 'string' || !data.accountId) throw new Error('保护确认响应不完整')
    const pending = Array.isArray(data.pendingReconciliation) ? data.pendingReconciliation.length
      : data.pendingReconcile === true ? 1 : 0
    notice.value = `紧急风险保护已启用；撤销开仓委托 ${data.cancellations?.length || 0} 项，待核对 ${pending} 项。减仓和平仓通道保持可用。`
    preview.value = null
    previewReason.value = ''
    confirmProtection.value = false
    confirmReal.value = false
    await load()
    emit('refresh')
  } catch (problem) {
    if (!disposed) previewError.value = message(problem, '紧急保护结果未确认，请刷新保护状态和挂单。')
  } finally {
    if (!disposed) busy.value = ''
  }
}

async function resumeProtection() {
  if (!activeProtection.value || !confirmResume.value || busy.value || protectionUnknown.value) return
  if (props.real && !confirmReal.value) return
  busy.value = 'resume'
  error.value = notice.value = ''
  try {
    const { data } = await api.post(`${base.value}/protection/resume`, {
      confirmResume: true,
      ...(props.real ? { confirmReal: true } : {}),
    }, { headers: paperAccountHeaders(), timeout: 60000 })
    if (disposed) return
    if (typeof data?.active !== 'boolean' || data?.environment !== expectedVenue.value
      || typeof data?.accountId !== 'string' || !data.accountId) throw new Error('恢复响应不完整')
    notice.value = '紧急保护已人工恢复，新增风险门禁重新按风险快照判断。'
    confirmResume.value = false
    confirmReal.value = false
    await load()
    emit('refresh')
  } catch (problem) {
    if (!disposed) error.value = message(problem, '保护恢复未完成，请先核对未确认撤单。')
  } finally {
    if (!disposed) busy.value = ''
  }
}

watch(() => props.canOperate, allowed => {
  if (!allowed) {
    window.clearTimeout(timer)
    risk.value = protection.value = alerts.value = preview.value = null
    if (props.mode === 'full') safeState()
  } else void load()
})
watch(() => props.real, () => {
  risk.value = protection.value = alerts.value = preview.value = null
  void load()
})
watch(() => props.refreshToken, () => { void load() })
watch([alertStatus, alertSeverity], () => { void load() })
onMounted(() => {
  clockTimer = window.setInterval(() => { now.value = Date.now() }, 1000)
  void load()
})
onBeforeUnmount(() => {
  disposed = true
  controller?.abort()
  window.clearTimeout(timer)
  window.clearInterval(clockTimer)
})
</script>

<template>
  <section class="panel safety-panel" aria-label="交易安全控制">
    <header>
      <div>
        <h2>{{ mode === 'alerts' ? '持久化交易告警' : '风险与紧急保护' }}</h2>
        <p>{{ real ? 'OKX 实盘 · 真钱' : 'OKX 模拟盘' }} · 按环境与账号独立</p>
      </div>
      <button type="button" class="outline-action" :disabled="loading" @click="load">{{ loading ? '读取中…' : '刷新' }}</button>
    </header>
    <p v-if="error" class="negative" role="alert">{{ error }}</p>
    <p v-else-if="notice" class="notice" role="status">{{ notice }}</p>

    <template v-if="mode === 'full'">
      <div :class="['protection-banner', { active: activeProtection }]">
        <div>
          <b>{{ protectionUnknown ? '保护状态未知' : activeProtection ? '紧急风险保护已启用' : '紧急风险保护未启用' }}</b>
          <small v-if="protectionUnknown">保护查询失败或尚未完成；新增风险已阻断，减仓状态需人工核对。</small>
          <small v-else-if="activeProtection">{{ protectionView.reason || '等待原因记录' }} · 触发 {{ stamp(protectionView.triggeredAt) }}</small>
          <small v-else>缺失风险数据、对账异常或启用保护时禁止新增风险。</small>
        </div>
        <span>{{ protectionUnknown ? '减仓状态需人工核对' : protectionView?.reduceOnlyAllowed === false ? '减仓状态未知' : '减仓 / 平仓通道保留' }}</span>
      </div>

      <div v-if="risk" class="safety-grid">
        <article>
          <small>风险状态</small>
          <strong :class="effectiveNewRiskAllowed ? 'good' : 'danger'">{{ riskStatusText }}</strong>
          <span>{{ riskStatusHint }} · 采样 {{ stamp(risk.at) }}</span>
        </article>
        <article>
          <small>权益 / 可用</small>
          <strong>{{ number(risk.account.equity) }} / {{ number(risk.account.available) }}</strong>
          <span>占用 {{ number(risk.account.occupiedUsdt) }} USDT · 缓冲 {{ ratio(risk.account.availableBufferRatio) }}</span>
        </article>
        <article>
          <small>持仓 + 开仓挂单敞口</small>
          <strong>{{ number(risk.exposure.grossRiskUsdt) }} USDT</strong>
          <span>持仓 {{ number(risk.exposure.positionGrossUsdt) }} · 开仓单 {{ number(risk.exposure.pendingOpeningUsdt) }} · 净额 {{ number(risk.exposure.netUsdt) }}<template v-if="risk.exposure.unknown"> · 含未知项</template></span>
        </article>
        <article>
          <small>预算占用</small>
          <strong>{{ ratio(risk.budget.usageRatio) }}</strong>
          <span>限额 {{ number(risk.budget.limitUsdt) }} · 剩余 {{ number(risk.budget.remainingUsdt) }} · 最低缓冲 {{ number(risk.budget.minimumAvailableBufferUsdt) }}</span>
        </article>
      </div>
      <p v-else-if="!loading" class="unknown" role="status">风险快照未知；在恢复前禁止启动新策略或增加风险。</p>

      <div v-if="risk?.blockers?.length" class="blocker-box" role="alert">
        <b>新增风险阻断项 {{ risk.blockers.length }} 项</b>
        <ul><li v-for="blocker in risk.blockers" :key="blocker.code + blocker.scope">{{ blocker.message }} <code>{{ blocker.code }}</code></li></ul>
      </div>
      <div v-if="risk?.reconciliation?.mismatched?.length" class="blocker-box">
        <b>持仓对账差异</b>
        <p v-for="item in risk.reconciliation.mismatched" :key="item.sessionId">
          {{ item.instId }} · {{ item.status }} · {{ item.message }} · 差异 {{ number(item.differenceContracts, 8) }} 张
        </p>
      </div>
      <p v-if="risk" class="freshness">
        账户核对 {{ stamp(risk.freshness.accountCheckedAt) }} · 最近报价 {{ stamp(risk.freshness.oldestMarketTickAt) }}
        · 最近对账 {{ stamp(risk.freshness.oldestReconciliationAt) }} · 行情过期阈值
        {{ risk.freshness.limits?.marketStaleSeconds ?? risk.freshness.marketMaxAgeSeconds ?? '未知' }} 秒
      </p>

      <div class="protection-controls">
        <h3>紧急保护预览与执行</h3>
        <p>先持久化暂停新增风险，再只撤销策略自有开仓委托。人工/无归属委托排除，所有只减仓和平仓动作保持可用。</p>
        <div class="inline-form">
          <input v-model="previewReason" type="text" maxlength="240" aria-label="紧急保护原因" placeholder="填写触发原因，例如行情断线或对账异常">
          <button type="button" class="danger-action" :disabled="protectionControlsDisabled || !previewReason.trim() || activeProtection" @click="previewProtection">{{ busy === 'preview' ? '生成预览…' : '生成保护预览' }}</button>
        </div>
        <p v-if="previewError" class="negative" role="alert">{{ previewError }}</p>
        <div v-if="preview" class="preview-box">
          <div><b>预览范围</b><span>{{ preview.environment }} · {{ preview.accountId }} · {{ scopeLabel(preview.scope) }}</span></div>
          <p>预览 {{ stamp(preview.createdAt) }} · 有效至 {{ stamp(preview.expiresAt) }} · 摘要 {{ preview.stateDigest.slice(0, 16) }}…</p>
          <h4>受影响策略 {{ preview.affectedSessions.length }} 个</h4>
          <ul><li v-for="item in preview.affectedSessions" :key="item.sessionId">{{ item.instId }} · {{ item.status }} · 策略仓 {{ number(item.managedPosition, 8) }} 张</li></ul>
          <h4>将撤销的策略开仓单 {{ preview.openingOrders.length }} 笔</h4>
          <p v-if="!preview.openingOrders.length">没有需要撤销的策略开仓单。</p>
          <ul><li v-for="order in preview.openingOrders" :key="order.clientOrderId">{{ order.instId }} · {{ order.direction }} · {{ order.status }} · {{ order.clientOrderId }} · {{ number(order.volume, 8) }} 张</li></ul>
          <h4>保留的只减仓单 {{ preview.reduceOnlyOrders.length }} 笔</h4>
          <p v-if="preview.manualOrdersExcluded.length">排除人工/无归属挂单 {{ preview.manualOrdersExcluded.length }} 笔：{{ preview.manualOrdersExcluded.map(excludedOrder).join('、') }}</p>
          <p v-if="previewExpired" class="negative">预览已过期，必须重新生成。</p>
          <label class="check"><input v-model="confirmProtection" type="checkbox" :disabled="previewExpired"> 我核对了环境、范围、策略和委托，确认暂停新增风险并撤销上述策略开仓单。</label>
          <label v-if="real" class="check danger"><input v-model="confirmReal" type="checkbox"> 我理解这是实盘账户，将操作真实委托。</label>
          <button type="button" class="danger-action" :disabled="!confirmProtection || (real && !confirmReal) || previewExpired || protectionControlsDisabled" @click="confirmProtectionAction">{{ busy === 'confirm' ? '正在执行保护…' : '确认启用紧急保护' }}</button>
        </div>
      </div>

      <div v-if="activeProtection && !protectionUnknown" class="resume-box">
        <h3>人工恢复</h3>
        <p>恢复前服务端会复查未确认撤单。原始触发、确认和恢复时间均保留。</p>
        <p v-if="protectionView.pendingReconciliation?.length" class="negative">仍有 {{ protectionView.pendingReconciliation.length }} 项撤单待核对；点击恢复时服务器会重新核对，未确认前不会恢复。</p>
        <label class="check"><input v-model="confirmResume" type="checkbox"> 我确认已完成对账并恢复新增风险。</label>
        <label v-if="real" class="check danger"><input v-model="confirmReal" type="checkbox"> 我理解这是实盘账户。</label>
        <button type="button" class="outline-action" :disabled="!confirmResume || (real && !confirmReal) || protectionControlsDisabled" @click="resumeProtection">{{ busy === 'resume' ? '正在核对恢复…' : '确认恢复新增风险' }}</button>
      </div>
    </template>

    <div class="alerts">
      <div class="alerts-heading">
        <h3>持久化告警</h3>
        <div>
          <select v-model="alertStatus" aria-label="告警状态">
            <option value="all">全部状态</option>
            <option v-for="(label, key) in alertStatusLabels" :key="key" :value="key">{{ label }}</option>
          </select>
          <select v-model="alertSeverity" aria-label="告警级别">
            <option value="all">全部级别</option>
            <option v-for="(label, key) in alertSeverityLabels" :key="key" :value="key">{{ label }}</option>
          </select>
        </div>
      </div>
      <p v-if="alertFailure" class="negative" role="alert">{{ alertFailure }}</p>
      <p v-if="!alerts && !loading" class="unknown">告警记录暂不可用，旧告警已清除。</p>
      <p v-else-if="alerts && !visibleAlerts.length">当前筛选没有告警记录。</p>
      <p v-else-if="alerts?.truncated" class="unknown" role="status">共 {{ alerts.total }} 条符合筛选，当前显示最近 {{ visibleAlerts.length }} 条，其余已截断，请收窄筛选后核对。</p>
      <article v-for="alert in visibleAlerts" :key="alert.id" :class="['alert-row', normalizeAlertSeverity(alert.severity), alert.status.toLowerCase()]">
        <div>
          <b>{{ alertSeverityLabels[normalizeAlertSeverity(alert.severity)] }} · {{ alert.message }}</b>
          <small>{{ alertStatusLabels[alert.status] }} · 首次 {{ stamp(alert.triggeredAt) }} · 最近 {{ stamp(alert.lastSeenAt) }} · 次数 {{ alert.occurrenceCount }}</small>
          <small>范围 {{ scopeLabel(alert.scope) }} · 指纹 <code>{{ alert.fingerprint }}</code><template v-if="alert.resolvedAt"> · 恢复 {{ stamp(alert.resolvedAt) }}</template></small>
          <small v-if="alert.pendingVerification" class="pending-verify">待核对：同类数据本轮未成功读取，恢复未证实，旧告警未解除。</small>
        </div>
        <button v-if="canOperate && alert.status === 'ACTIVE'" type="button" class="outline-action" :disabled="Boolean(busy)" @click="acknowledge(alert)">{{ busy === `alert:${alert.id}` ? '确认中…' : '确认已读' }}</button>
      </article>
    </div>
  </section>
</template>

<style scoped>
.safety-panel{display:grid;gap:14px;padding:18px;min-width:0}
header,.alerts-heading,.inline-form,.alert-row{display:flex;align-items:center;justify-content:space-between;gap:12px;flex-wrap:wrap}
h2,h3,h4,p{margin:0}header p,small,p{font-size:12px;color:var(--muted);line-height:1.7}
.protection-banner{display:flex;align-items:center;justify-content:space-between;gap:12px;padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}
.protection-banner.active{border-color:var(--red);background:var(--red-soft)}
.protection-banner>div{display:grid;gap:3px}.protection-banner span{font-size:12px;color:var(--muted)}
.safety-grid{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:10px}
.safety-grid article{display:grid;gap:6px;padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--surface);min-width:0}
.safety-grid strong{font:600 17px var(--mono);overflow-wrap:anywhere}.safety-grid span{font-size:11px;color:var(--muted);line-height:1.6}
.good{color:var(--green)}.danger,.negative{color:var(--red)}.notice{color:var(--green)}
.unknown{padding:10px 12px;border:1px dashed var(--line);border-radius:5px;color:var(--muted)}
.blocker-box{padding:11px 12px;border:1px solid color-mix(in srgb,var(--red) 30%,var(--line));border-radius:6px;background:var(--red-soft)}
.blocker-box b{color:var(--red);font-size:12px}.blocker-box ul{margin:7px 0 0;padding-left:18px;font-size:12px;line-height:1.8}.blocker-box p{font-size:12px;margin-top:5px}
.freshness{padding-top:10px;border-top:1px solid var(--line)}
.protection-controls,.resume-box,.preview-box{display:grid;gap:9px;padding:12px;border:1px solid var(--line);border-radius:6px}
.resume-box{border-color:color-mix(in srgb,var(--red) 35%,var(--line))}
.inline-form input{flex:1;min-width:220px;padding:9px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink)}
.danger-action{padding:8px 12px;border:1px solid var(--red);border-radius:5px;background:var(--red);color:white;font-weight:600}
.danger-action:disabled,.outline-action:disabled{opacity:.55;cursor:not-allowed}
.preview-box ul{margin:0;padding-left:18px;font-size:12px;line-height:1.7}.preview-box h4{font-size:12px}.check{display:flex;gap:8px;align-items:flex-start;font-size:12px;color:var(--ink);line-height:1.7}.check.danger{color:var(--red)}
.alerts{display:grid;gap:8px;padding-top:10px;border-top:1px solid var(--line)}
.alerts-heading select{padding:6px;border:1px solid var(--line);border-radius:5px;background:var(--surface);color:var(--ink)}
.alert-row{justify-content:flex-start;padding:10px;border:1px solid var(--line);border-left:3px solid var(--line-strong);border-radius:5px}
.alert-row>div{flex:1;min-width:0;display:grid;gap:3px}.alert-row.critical{border-left-color:var(--red)}.alert-row.important{border-left-color:#a36c12}.alert-row.resolved{opacity:.72}.alert-row code{overflow-wrap:anywhere}
.pending-verify{color:#a36c12}
@media(max-width:1050px){.safety-grid{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media(max-width:600px){.safety-grid{grid-template-columns:1fr}.protection-banner{align-items:flex-start}.inline-form input{min-width:0;width:100%}.inline-form{display:grid}.alert-row{align-items:flex-start}}
</style>
