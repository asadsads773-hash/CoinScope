<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import AiMarketContext from '../components/AiMarketContext.vue'
import api from '../utils/api'
import {
  auditRows, budgetSummary, clipText, formatUsd, newIdempotencyKey, requestMeta,
} from '../utils/aiAudit'

const endpoint = '/system/llm'
const route = useRoute()
const actions = new AbortController()
const settings = ref(null)
const selectedId = ref(null)
const prompt = ref('')
const result = ref(null)
const resultMeta = ref(null)
const redactionPreview = ref(null)
const testKey = ref(newIdempotencyKey('test'))
const audits = ref([])
const auditBudget = ref(null)
const auditQuery = ref('')
const auditError = ref('')
const auditBusy = ref(false)
const models = ref([])
const busy = ref('')
const error = ref('')
const notice = ref('')
const form = reactive({})
const profile = computed(() => settings.value?.profiles.find(item => item.id === selectedId.value))
const isDefault = computed(() => !!profile.value && settings.value.defaultProfileId === profile.value.id)
const formatInfo = computed(() => settings.value?.formats.find(item => item.id === form.format))
const budget = computed(() => budgetSummary(auditBudget.value || settings.value?.budget))
const priceText = value => value === null || value === undefined ? '' : String(value)
const hasEdits = computed(() => !!profile.value && (
  form.name !== profile.value.name || form.model !== profile.value.model
  || form.format !== profile.value.format || form.baseUrl !== profile.value.baseUrl
  || form.maxTokensField !== profile.value.maxTokensField
  || priceText(form.inputUsdPerMillion) !== priceText(profile.value.inputUsdPerMillion)
  || priceText(form.outputUsdPerMillion) !== priceText(profile.value.outputUsdPerMillion)
  || !!form.apiKey || form.clearKey
))
const needsKey = computed(() => profile.value?.hasKey && (
  form.format !== profile.value.format || (form.baseUrl || formatInfo.value?.defaultBaseUrl) !== profile.value.baseUrl
))

function select(item) {
  selectedId.value = item?.id ?? null
  Object.assign(form, {
    name: item?.name || '', format: item?.format || settings.value?.formats[0]?.id || '',
    model: item?.model || '', baseUrl: item?.baseUrl || '', maxTokensField: item?.maxTokensField || 'max_tokens',
    inputUsdPerMillion: priceText(item?.inputUsdPerMillion),
    outputUsdPerMillion: priceText(item?.outputUsdPerMillion),
    apiKey: '', clearKey: false,
  })
  prompt.value = ''
  result.value = null
  resultMeta.value = null
  redactionPreview.value = null
  testKey.value = newIdempotencyKey('test')
  error.value = ''
  notice.value = ''
}

function failureText(cause) {
  const data = cause.response?.data
  const parts = [data?.detail || 'AI 服务暂不可用，请稍后重试。']
  if (data?.code) parts.push('代码：' + data.code)
  if (data?.requestId) parts.push('请求标识：' + data.requestId)
  return parts.join(' · ')
}

async function perform(operation, request) {
  busy.value = operation
  notice.value = ''
  error.value = ''
  try {
    await request()
  } catch (cause) {
    if (!actions.signal.aborted) {
      error.value = failureText(cause)
      const failedRequestId = cause.response?.data?.requestId
      if (typeof failedRequestId === 'string' && failedRequestId) {
        auditQuery.value = failedRequestId
        await loadAudits(failedRequestId)
      }
    }
  } finally {
    busy.value = ''
  }
}

function load() {
  return perform('读取', async () => {
    const { data } = await api.get(endpoint, { signal: actions.signal })
    settings.value = data
    select(data.profiles.find(item => item.id === data.defaultProfileId) || data.profiles[0])
    const requested = typeof route.query.requestId === 'string' ? route.query.requestId.slice(0, 36) : ''
    auditQuery.value = requested
    await loadAudits(requested)
  })
}

async function loadAudits(requestId = auditQuery.value.trim()) {
  auditBusy.value = true
  auditError.value = ''
  try {
    const { data } = await api.get(endpoint + '/requests', {
      signal: actions.signal,
      params: requestId ? { requestId, limit: 20 } : { limit: 50 },
    })
    audits.value = auditRows(data)
    auditBudget.value = data.budget || auditBudget.value
  } catch (cause) {
    if (!actions.signal.aborted) auditError.value = failureText(cause)
  } finally {
    auditBusy.value = false
  }
}

function searchAudits() {
  return loadAudits()
}

function clearAuditSearch() {
  auditQuery.value = ''
  return loadAudits('')
}

function queryRequest(requestId) {
  auditQuery.value = requestId
  return loadAudits(requestId)
}

function connectionFields() {
  const fields = { format: form.format, baseUrl: form.baseUrl.trim() }
  if (selectedId.value) fields.id = selectedId.value
  if (form.clearKey) fields.clearKey = true
  else if (form.apiKey.trim()) fields.apiKey = form.apiKey.trim()
  fields.inputUsdPerMillion = form.inputUsdPerMillion === '' ? null : Number(form.inputUsdPerMillion)
  fields.outputUsdPerMillion = form.outputUsdPerMillion === '' ? null : Number(form.outputUsdPerMillion)
  return fields
}

function refreshModels() {
  return perform('模型', async () => {
    const { data } = await api.post(endpoint + '/models', connectionFields(),
      { signal: actions.signal, timeout: 35000 })
    models.value = data.models
    notice.value = data.truncated ? '已读取部分模型，可继续手填模型 ID。'
      : data.models.length ? '已读取 ' + data.models.length + ' 个模型。' : '供应商未返回可选模型，可继续手填。'
  })
}

function save() {
  return perform('保存', async () => {
    const fields = { ...connectionFields(), name: form.name.trim(), model: form.model.trim(), maxTokensField: form.maxTokensField }
    const { data } = await api.put(endpoint, { action: 'save', profile: fields }, { signal: actions.signal })
    settings.value = data
    select(data.profiles.find(item => item.id === data.savedId))
    notice.value = '连接已保存。'
    await loadAudits()
  })
}

function toggleDefault() {
  return perform('切换', async () => {
    const id = isDefault.value ? null : selectedId.value
    const { data } = await api.put(endpoint, { action: 'default', id }, { signal: actions.signal })
    settings.value = data
    notice.value = id ? '已设为默认，月度复验将使用此连接。' : '已取消默认连接，月度复验使用原有设置。'
  })
}

function remove() {
  if (!window.confirm('删除这条 AI 连接？')) return
  return perform('删除', async () => {
    const { data } = await api.put(endpoint, { action: 'delete', id: selectedId.value }, { signal: actions.signal })
    settings.value = data
    select(data.profiles.find(item => item.id === data.defaultProfileId) || data.profiles[0])
    notice.value = '连接已删除。'
    await loadAudits()
  })
}

function providerChanged() {
  form.baseUrl = ''
  form.maxTokensField = 'max_tokens'
  form.apiKey = ''
  form.clearKey = false
}

function test() {
  return perform('测试', async () => {
    result.value = null
    resultMeta.value = null
    const { data } = await api.post(endpoint + '/test', { id: selectedId.value, prompt: prompt.value },
      { signal: actions.signal, timeout: 35000, headers: { 'Idempotency-Key': testKey.value } })
    result.value = data
    resultMeta.value = requestMeta(data)
    auditQuery.value = data.requestId || ''
    await loadAudits(data.requestId || '')
  })
}

function previewPrompt() {
  return perform('预览', async () => {
    const { data } = await api.post(endpoint + '/redact-preview',
      { prompt: prompt.value.trim() || '请只回复：连接正常。' }, { signal: actions.signal, timeout: 12000 })
    redactionPreview.value = data
  })
}

function newTestRequest() {
  testKey.value = newIdempotencyKey('test')
  redactionPreview.value = null
  result.value = null
  resultMeta.value = null
  error.value = ''
  notice.value = '已创建新的请求标识；下次发送会作为新请求计费。'
}

onMounted(load)
watch([selectedId, () => form.format, () => form.baseUrl, () => form.apiKey, () => form.clearKey], () => { models.value = [] })
watch(prompt, () => {
  testKey.value = newIdempotencyKey('test')
  redactionPreview.value = null
  result.value = null
  resultMeta.value = null
})
onBeforeUnmount(() => { actions.abort(); form.apiKey = '' })
</script>

<template>
  <section class="ai-settings" aria-labelledby="ai-title">
    <header class="ai-heading">
      <h1 id="ai-title">AI 服务</h1>
      <RouterLink class="outline-action" :to="{ name: 'quant-research', query: { tab: 'candidates' }, hash: '#btc-monthly-review' }">月度复验</RouterLink>
    </header>
    <p v-if="busy === '读取'" role="status">正在读取 AI 连接…</p>
    <p v-if="error" class="ai-feedback ai-error" role="alert">{{ error }}
      <button v-if="!settings" type="button" class="outline-action" @click="load">重试</button>
    </p>
    <p v-if="notice" class="ai-feedback" role="status">{{ notice }}</p>
    <div v-if="settings" class="ai-layout">
      <section v-if="budget" class="panel ai-budget ai-wide-panel" aria-label="AI 付费预算">
        <div>
          <h2>付费预算 · {{ budget.month }}（{{ budget.timezone }}）</h2>
          <p v-if="budget.circuitOpen" class="ai-warning" role="alert">
            付费调度已熔断{{ budget.circuitReason ? '：' + budget.circuitReason : '，后续付费调用已关闭。' }}
          </p>
          <p v-if="budget.overBudget" class="ai-warning" role="alert">预算账本已超限，请按审计记录核对当次费用。</p>
          <p v-if="settings.directProfileId && !budget.circuitOpen">已授权的连接可直接测试、分析和复核指标。调用仍记入审计，实际费用以服务商账单为准。重新保存连接后需重新授权。</p>
          <p v-else-if="budget.paidCallsDisabled" class="ai-warning">月预算为 0，普通付费调用已关闭。</p>
          <p v-else>预算由服务端预留和结算，未知费用按单次预留上限占用。页面只展示账本状态。</p>
        </div>
        <dl class="ai-budget-grid">
          <div><dt>月预算</dt><dd>{{ formatUsd(budget.limit) }}</dd></div>
          <div><dt>已结算</dt><dd>{{ formatUsd(budget.committed) }}</dd></div>
          <div><dt>处理中预留</dt><dd>{{ formatUsd(budget.reserved) }}</dd></div>
          <div><dt>可用</dt><dd>{{ formatUsd(budget.available) }}</dd></div>
          <div><dt>单次预留上限</dt><dd>{{ formatUsd(budget.maxCallCost) }}</dd></div>
        </dl>
      </section>
      <aside class="panel ai-list" aria-label="已保存的连接">
        <button type="button" class="outline-action" :disabled="!!busy" @click="select()">新增连接</button>
        <p v-if="!settings.profiles.length">保存后可以测试，也可以设为月度复验的默认连接。</p>
        <div v-else class="ai-profiles">
          <button v-for="item in settings.profiles" :key="item.id" type="button" class="ai-profile"
            :disabled="!!busy" :aria-pressed="selectedId === item.id" @click="select(item)">
            <span><strong>{{ item.name }}</strong><small v-if="settings.directProfileId===item.id">直接调用</small><small v-if="settings.defaultProfileId === item.id">默认</small></span>
            <code>{{ item.model }}</code>
          </button>
        </div>
      </aside>

      <div class="ai-main">
        <form class="panel ai-form" @submit.prevent="save">
          <h2>{{ profile ? '编辑连接' : '新增连接' }}</h2>
          <fieldset :disabled="!!busy">
            <div class="ai-fields">
              <label>连接名称<input v-model="form.name" required maxlength="60" placeholder="例如 DeepSeek 研究" /></label>
              <label>接口协议
                <select v-model="form.format" @change="providerChanged">
                  <option v-for="format in settings.formats" :key="format.id" :value="format.id">{{ format.label }}</option>
                </select>
              </label>
              <label class="ai-wide">Base URL
                <input v-model="form.baseUrl" inputmode="url" maxlength="300" :placeholder="formatInfo?.defaultBaseUrl" />
              </label>
              <div class="ai-models">
                <label>模型 ID<input v-model="form.model" required maxlength="160" spellcheck="false" placeholder="选择或填写模型 ID" /></label>
                <button type="button" class="outline-action" @click="refreshModels">{{ busy === '模型' ? '正在读取…' : '刷新模型' }}</button>
                <label v-if="models.length" class="ai-wide">从供应商列表选择
                  <select :value="models.includes(form.model) ? form.model : ''" @change="form.model = $event.target.value">
                    <option value="" disabled>选择模型</option>
                    <option v-for="model in models" :key="model" :value="model">{{ model }}</option>
                  </select>
                </label>
              </div>
              <label>API 密钥
                <input v-model="form.apiKey" type="password" autocomplete="new-password" spellcheck="false" maxlength="512"
                  :disabled="form.clearKey" :required="needsKey && !form.clearKey"
                  :placeholder="profile?.hasKey ? '已配置，留空沿用' : '填入 API 密钥'" />
              </label>
              <label v-if="form.format === 'chat'">输出上限字段
                <select v-model="form.maxTokensField">
                  <option value="max_tokens">max_tokens</option>
                  <option value="max_completion_tokens">max_completion_tokens</option>
                </select>
              </label>
              <label>输入单价（USD / 百万 token）
                <input v-model="form.inputUsdPerMillion" type="number" min="0" max="10000" step="0.000001"
                  inputmode="decimal" placeholder="留空表示费用未知" />
              </label>
              <label>输出单价（USD / 百万 token）
                <input v-model="form.outputUsdPerMillion" type="number" min="0" max="10000" step="0.000001"
                  inputmode="decimal" placeholder="留空表示费用未知" />
              </label>
              <label v-if="profile?.hasKey" class="ai-check">
                <input v-model="form.clearKey" type="checkbox" />清除已保存密钥
              </label>
            </div>
            <div class="ai-actions">
              <button class="outline-action">{{ busy === '保存' ? '正在保存…' : '保存连接' }}</button>
              <template v-if="profile">
                <button type="button" class="outline-action" :disabled="hasEdits" @click="toggleDefault">
                  {{ isDefault ? '取消默认' : '设为默认' }}
                </button>
                <button type="button" class="outline-action" :disabled="isDefault" @click="remove">删除连接</button>
              </template>
            </div>
          </fieldset>
        </form>

        <AiMarketContext v-if="profile" :profile-id="selectedId" :disabled="!!busy || hasEdits" />
        <form v-if="profile" class="panel ai-form" @submit.prevent="test">
          <h2>测试与试跑</h2>
          <label>测试文本<textarea v-model="prompt" rows="3" maxlength="2000" :disabled="!!busy"
            placeholder="可留空，发送一条简短的连接测试。" /></label>
          <div class="ai-actions">
            <button class="outline-action" :disabled="!!busy || hasEdits">{{ busy === '测试' ? '等待模型回复…' : '发送测试' }}</button>
            <button type="button" class="outline-action" :disabled="!!busy || hasEdits" @click="previewPrompt">
              {{ busy === '预览' ? '生成预览…' : '脱敏预览' }}
            </button>
            <button type="button" class="outline-action" :disabled="!!busy || hasEdits" @click="newTestRequest">新请求</button>
            <small v-if="hasEdits">保存更改后可以发送测试。</small>
          </div>
          <p class="ai-request-note">当前幂等键：<code>{{ testKey }}</code>。重复点击会回放同一请求，不重复扣费。</p>
          <div v-if="redactionPreview" class="ai-redaction" role="status">
            <strong>脱敏输入预览</strong>
            <pre>{{ redactionPreview.preview }}</pre>
            <small>已脱敏 {{ redactionPreview.redactions }} 处，原输入 {{ redactionPreview.bytes }} 字节；不包含原始密钥的完整回显。</small>
          </div>
          <div v-if="result" class="ai-reply" role="status">
            <strong>{{ result.model }}</strong>
            <div v-if="resultMeta" class="ai-evidence-grid">
              <section v-if="resultMeta.sourceRequestId" class="ai-evidence-card ai-cache-source">
                <h3>旧缓存来源</h3>
                <code>{{ resultMeta.sourceRequestId }}</code>
                <small>当前调用沿用了该旧请求的结果；旧请求费用不代表当次费用。</small>
              </section>
              <section class="ai-evidence-card">
                <h3>当前调用结果</h3>
                <span>请求 {{ resultMeta.currentCall.requestId || resultMeta.requestId }}</span>
                <span>{{ resultMeta.currentCall.status }}</span>
                <span v-if="resultMeta.usage.total !== null">用量 {{ resultMeta.usage.total }}</span>
                <span v-if="resultMeta.cacheHit">缓存命中</span>
                <span v-if="resultMeta.degraded">降级返回</span>
                <span v-if="resultMeta.replayed">幂等回放</span>
                <span v-for="state in resultMeta.accountingStates" :key="state" class="ai-tag ai-tag-warn">{{ state }}</span>
              </section>
              <section class="ai-evidence-card">
                <h3>当次费用</h3>
                <strong>{{ resultMeta.cost }}</strong>
                <small v-if="resultMeta.costReason">原因：{{ resultMeta.costReason }}</small>
                <button type="button" class="link-button" @click="queryRequest(resultMeta.currentCall.requestId || resultMeta.requestId)">查看审计</button>
              </section>
            </div>
            <p>{{ result.text }}</p>
          </div>
        </form>

        <section class="panel ai-audit" aria-labelledby="ai-audit-title">
          <header class="ai-audit-heading">
            <div>
              <h2 id="ai-audit-title">调用记录</h2>
              <p>仅展示脱敏摘要、状态、用量、费用和结果片段；不返回原始密钥或完整输入。</p>
            </div>
            <button type="button" class="outline-action" :disabled="auditBusy" @click="loadAudits()">
              {{ auditBusy ? '读取中…' : '刷新' }}
            </button>
          </header>
          <form class="ai-audit-search" @submit.prevent="searchAudits">
            <label>请求标识<input v-model="auditQuery" maxlength="36" spellcheck="false" placeholder="按 requestId 精确查询" /></label>
            <button class="outline-action" :disabled="auditBusy">查询</button>
            <button v-if="auditQuery" type="button" class="outline-action" :disabled="auditBusy" @click="clearAuditSearch">清除</button>
          </form>
          <p v-if="auditError" class="ai-feedback ai-error" role="alert">{{ auditError }}</p>
          <p v-else-if="!auditBusy && !audits.length" class="ai-empty">暂无匹配的 AI 调用记录。</p>
          <div v-else class="ai-audit-list">
            <article v-for="item in audits" :key="item.requestId" class="ai-audit-row">
              <header>
                <code>{{ item.requestId }}</code>
                <span class="ai-status">{{ item.status }}</span>
                <span v-if="item.cacheHit" class="ai-tag">缓存</span>
                <span v-if="item.degraded" class="ai-tag ai-tag-warn">降级</span>
                <span v-for="state in item.accountingStates" :key="state" class="ai-tag ai-tag-warn">{{ state }}</span>
              </header>
              <p>{{ item.action }} · {{ item.model }} · {{ item.createdAt }}</p>
              <p><b>当前调用结果</b> · 用量 {{ item.usageTotal ?? '未知' }} · <b>当次费用：</b>{{ item.cost }}
                <template v-if="item.errorCode"> · {{ item.errorCode }}</template>
              </p>
              <p v-if="item.costReason">费用原因：{{ item.costReason }}</p>
              <small v-if="item.sourceRequestId">旧缓存来源：{{ item.sourceRequestId }}；旧缓存费用不计作当次费用。</small>
              <details>
                <summary>脱敏输入与结果摘要</summary>
                <p class="ai-preview"><b>输入</b> {{ clipText(item.inputPreview, 220) || '—' }}</p>
                <p class="ai-preview"><b>当前调用结果摘要</b> {{ clipText(item.resultPreview, 260) || '—' }}</p>
              </details>
            </article>
          </div>
        </section>
      </div>
    </div>
  </section>
</template>

<style scoped>
.ai-settings { display: grid; gap: 16px; min-width: 0; }
.ai-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.ai-heading h1 { margin: 0; font-family: var(--display); }
.ai-layout { display: grid; grid-template-columns: minmax(185px, 245px) minmax(0, 1fr); gap: 14px; align-items: start; }
.ai-wide-panel { grid-column: 1 / -1; }
.ai-list, .ai-form { min-width: 0; padding: 16px; display: grid; gap: 12px; }
.ai-list p, .ai-actions small { margin: 0; color: var(--muted); font-size: 13px; }
.ai-profiles {
  display: grid; gap: 8px; padding: 4px;
  max-block-size: min(26rem, 55vh); max-block-size: min(26rem, 55dvh);
  overflow-y: auto;
  scroll-padding-block: 4px;
}
.ai-profile { display: grid; gap: 5px; width: 100%; padding: 10px; text-align: start; color: var(--ink); background: transparent; border: 1px solid var(--line); border-inline-start: 3px solid var(--line); border-radius: 5px; cursor: pointer; }
.ai-profile[aria-pressed="true"] { border-inline-start-color: var(--accent); background: var(--panel-soft, transparent); }
.ai-profile span { display: flex; justify-content: space-between; gap: 8px; overflow-wrap: anywhere; }
.ai-profile code { color: var(--muted); overflow-wrap: anywhere; font-size: 12px; }
.ai-profile small { color: var(--accent); white-space: nowrap; }
.ai-main { display: grid; gap: 14px; }
.ai-form h2 { margin: 0; font: 650 17px/1.4 var(--display); }
.ai-form fieldset { min-width: 0; margin: 0; padding: 0; border: 0; }
.ai-fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.ai-models { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: end; gap: 6px; }
.ai-wide { grid-column: 1 / -1; }
.ai-settings label { display: grid; gap: 6px; font-size: 13px; align-content: start; }
.ai-settings :is(label > input:not([type="checkbox"]), select, textarea) { box-sizing: border-box; width: 100%; min-width: 0; padding: 8px; color: var(--ink); background: var(--panel, transparent); border: 1px solid var(--line); border-radius: 6px; font: inherit; }
.ai-settings textarea { resize: vertical; }
.ai-settings .ai-check, .ai-actions { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.ai-actions { margin-top: 12px; }
.ai-feedback { margin: 0; padding: 8px 12px; border-inline-start: 3px solid var(--accent); overflow-wrap: anywhere; }
.ai-error { border-color: var(--negative, #f0838b); }
.ai-warning { color: var(--negative, #b4232c); }
.ai-budget { padding: 14px 16px; display: grid; gap: 10px; }
.ai-budget h2, .ai-audit h2 { margin: 0; font: 650 16px/1.4 var(--display); }
.ai-budget p, .ai-audit p { margin: 4px 0 0; color: var(--muted); font-size: 13px; }
.ai-budget-grid { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr)); gap: 8px; margin: 0; }
.ai-budget-grid div { min-width: 0; padding: 9px; border: 1px solid var(--line); border-radius: 6px; }
.ai-budget-grid dt { color: var(--muted); font-size: 12px; }
.ai-budget-grid dd { margin: 4px 0 0; font-weight: 650; overflow-wrap: anywhere; }
.ai-request-note { margin: 0; color: var(--muted); font-size: 12px; overflow-wrap: anywhere; }
.ai-request-note code { color: var(--ink); }
.ai-redaction { display: grid; gap: 6px; padding: 10px; border: 1px solid var(--line); border-radius: 6px; }
.ai-redaction pre { max-height: 13rem; margin: 0; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 12px; }
.ai-redaction small, .ai-reply small { color: var(--muted); overflow-wrap: anywhere; }
.ai-result-meta { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.ai-result-meta span, .ai-tag, .ai-status { padding: 2px 6px; border: 1px solid var(--line); border-radius: 999px; font-size: 12px; overflow-wrap: anywhere; }
.ai-evidence-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin-top: 8px; }
.ai-evidence-card { min-width: 0; padding: 9px; display: flex; flex-wrap: wrap; align-content: start; align-items: center; gap: 6px; border: 1px solid var(--line); border-radius: 6px; }
.ai-evidence-card h3 { width: 100%; margin: 0 0 2px; font-size: 13px; }
.ai-evidence-card code, .ai-evidence-card strong, .ai-evidence-card small { overflow-wrap: anywhere; }
.ai-evidence-card small { color: var(--muted); }
.ai-cache-source { border-style: dashed; }
.ai-tag-warn { border-color: var(--negative, #f0838b); }
.link-button { padding: 0; color: var(--accent); background: transparent; border: 0; cursor: pointer; text-decoration: underline; }
.ai-audit { min-width: 0; padding: 16px; display: grid; gap: 12px; }
.ai-audit-heading { display: flex; align-items: start; justify-content: space-between; gap: 10px; }
.ai-audit-search { display: flex; flex-wrap: wrap; align-items: end; gap: 8px; }
.ai-audit-search label { flex: 1 1 220px; }
.ai-audit-list { display: grid; gap: 8px; }
.ai-audit-row { min-width: 0; padding: 10px; border: 1px solid var(--line); border-radius: 6px; }
.ai-audit-row header { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.ai-audit-row code { overflow-wrap: anywhere; }
.ai-audit-row details { margin-top: 6px; }
.ai-preview { padding: 7px; background: var(--panel-soft, transparent); white-space: pre-wrap; overflow-wrap: anywhere; }
.ai-empty { padding: 12px; border: 1px dashed var(--line); border-radius: 6px; }
.ai-reply { border-inline-start: 3px solid var(--accent); padding: 8px 12px; }
.ai-reply p { margin: 6px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
@media (max-width: 850px) { .ai-budget-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 700px) { .ai-layout, .ai-fields, .ai-evidence-grid { grid-template-columns: minmax(0, 1fr); } .ai-audit-heading { display: grid; } }
</style>
