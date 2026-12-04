<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import api from '../utils/api'
import { quantSelectionQuery } from '../utils/quantSelection'

const props = defineProps({ operator: Boolean })
const endpoint = '/quant/btc-monthly-review'
const result = ref(null)
const error = ref('')
const loading = ref(false)
const starting = ref(false)
const runError = ref('')
const settings = ref(null)
const settingsAction = ref(false)
const settingsError = ref('')
const settingsStatus = ref('')
const apiKey = ref('')
const formatter = new Intl.NumberFormat('zh-CN', { maximumFractionDigits: 4, signDisplay: 'exceptZero' })
const phases = {
  WAITING: '等待首次复验', RUNNING: '正在复验', READY: '报告已生成',
  RETRY: '数据读取或复验失败，后台将重试', FAILED: '本次复验失败，可以重新运行',
}
const aiPhases = { NOT_CONFIGURED: '等待配置 API', DISABLED: '已停用', WAITING: '正在等待审阅', RETRY: '审阅失败，请检查密钥、模型及服务端连接' }
const actions = new AbortController()
let request, poll

async function load() {
  clearTimeout(poll)
  request?.abort()
  const current = new AbortController()
  request = current
  loading.value = true
  try {
    const { data } = await api.get(endpoint, { signal: current.signal })
    if (!current.signal.aborted) {
      result.value = data
      error.value = ''
    }
  } catch {
    if (!current.signal.aborted) error.value = '月度复验服务暂不可用。'
  } finally {
    if (!current.signal.aborted) {
      loading.value = false
      const phase = result.value?.state.phase
      if (['WAITING', 'RUNNING'].includes(phase) || (phase === 'READY' && result.value?.ai.phase === 'WAITING')) {
        poll = setTimeout(load, 5000)
      }
    }
  }
}

async function run() {
  starting.value = true
  runError.value = ''
  try {
    await api.post(`${endpoint}/run`, {}, { signal: actions.signal })
    await load()
  } catch (cause) {
    if (actions.signal.aborted) return
    runError.value = cause.response?.status === 409 ? '已有复验正在运行。' : '月度复验未能启动，请重试。'
    await load()
  } finally {
    starting.value = false
  }
}

async function loadSettings() {
  if (!props.operator || settingsAction.value) return
  settingsAction.value = true
  settingsError.value = ''
  try {
    const { data } = await api.get(`${endpoint}/settings`, { signal: actions.signal })
    settings.value = data
  } catch {
    if (!actions.signal.aborted) settingsError.value = '读取 AI 接口设置失败。'
  } finally {
    settingsAction.value = false
  }
}

async function saveSettings() {
  settingsAction.value = true
  settingsError.value = ''
  settingsStatus.value = ''
  const key = apiKey.value.trim()
  const payload = { enabled: settings.value.enabled, model: settings.value.model.trim() }
  if (key) payload.apiKey = key
  try {
    const { data } = await api.put(`${endpoint}/settings`, payload, { signal: actions.signal })
    settings.value = data
    apiKey.value = ''
    settingsStatus.value = data.enabled ? '设置已保存，后台将审阅最新报告。' : '设置已保存，AI 审阅已停用。'
    await load()
  } catch (cause) {
    if (!actions.signal.aborted) settingsError.value = cause.response?.status === 400
      ? '请检查模型 ID 和 API 密钥。' : '保存 AI 接口设置失败，请重试。'
  } finally {
    settingsAction.value = false
  }
}

function demoLink(row) {
  return { name: 'quant-strategies', hash: '#strategy-setup', query: quantSelectionQuery({
    templateId: row.template, instId: 'BTC-USDT-SWAP', bar: '4H', parameters: row.parameters,
    unitNotionalUsdt: row.unitNotionalUsdt,
  }) }
}
onMounted(load)
onBeforeUnmount(() => {
  clearTimeout(poll)
  request?.abort()
  actions.abort()
  apiKey.value = ''
})
</script>

<template>
  <section class="panel monthly-review" aria-label="BTC 4 小时月度复验">
    <header>
      <h2>BTC 4 小时月度复验</h2>
      <div class="monthly-actions">
        <RouterLink v-if="operator" class="outline-action" :to="{ name: 'ai-connections' }">AI 服务</RouterLink>
        <button class="outline-action" type="button" :disabled="loading" @click="load">刷新报告</button>
        <button v-if="operator" class="outline-action" type="button"
          :disabled="starting || result?.state.phase === 'RUNNING'" @click="run">
          {{ starting || result?.state.phase === 'RUNNING' ? '正在复验…' : '立即复验' }}
        </button>
      </div>
    </header>
    <p v-if="runError" role="alert">{{ runError }}</p>
    <p v-if="result?.usesSharedAi">AI 审阅使用「AI 服务」中的默认连接。</p>
    <details v-if="operator && result && !result.usesSharedAi" @toggle="$event.target.open && !settings && loadSettings()">
      <summary>AI 接口设置</summary>
      <p>OpenAI Responses API。保存后用于审阅本期及后续月度报告。</p>
      <form v-if="settings" class="monthly-settings" @submit.prevent="saveSettings">
        <label class="monthly-enabled"><input v-model="settings.enabled" type="checkbox" :disabled="settingsAction" />启用 AI 审阅</label>
        <label>模型 ID
          <input v-model="settings.model" type="text" maxlength="160" :required="settings.enabled" :disabled="settingsAction" />
        </label>
        <label>API 密钥
          <input v-model="apiKey" type="password" autocomplete="new-password" spellcheck="false" maxlength="512"
            :required="settings.enabled && !settings.hasKey" :disabled="settingsAction"
            :placeholder="settings.hasKey ? '已配置，留空沿用' : '填入 API 密钥'" />
        </label>
        <button class="outline-action" :disabled="settingsAction">保存设置</button>
      </form>
      <p v-else-if="settingsAction" role="status">正在读取设置…</p>
      <p v-if="settingsError" role="alert">{{ settingsError }}
        <button v-if="!settings" class="outline-action" type="button" @click="loadSettings">重试</button>
      </p>
      <p v-if="settingsStatus" role="status">{{ settingsStatus }}</p>
    </details>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!result" role="status">正在读取月度报告…</p>
    <template v-else>
      <p role="status">{{ phases[result.state.phase] }}</p>
      <p v-if="result.nextReview">下次复验 {{ result.nextReview.slice(0, 16).replace('T', ' ') }}（北京时间）</p>
      <template v-if="result.report">
        <p>{{ result.report.month }} · {{ result.report.bars }} 根 4 小时 K 线 · 截至 {{ result.report.to.slice(0, 16).replace('T', ' ') }}（北京时间）</p>
        <details>
          <summary>查看 {{ result.report.fourHour.length }} 套复验结果</summary>
          <div class="monthly-table" role="region" aria-label="策略月度验证结果" tabindex="0">
            <table>
              <thead><tr><th scope="col">策略</th><th scope="col">后段净收益</th><th scope="col">后段压力净收益</th><th scope="col">筛选状态</th></tr></thead>
              <tbody>
                <tr v-for="row in result.report.fourHour" :key="row.template">
                  <th scope="row">{{ row.name || row.template }}</th>
                  <td>{{ row.later ? formatter.format(row.later.net) + ' USDT' : '—' }}</td>
                  <td>{{ row.laterStress ? formatter.format(row.laterStress.net) + ' USDT' : '—' }}</td>
                  <td><RouterLink v-if="row.eligible" :to="demoLink(row)">已通过 · 填入模拟盘</RouterLink><span v-else>{{ row.error || '未通过' }}</span></td>
                </tr>
              </tbody>
            </table>
          </div>
        </details>
      </template>
      <details v-if="result.ai.phase === 'READY' && result.ai.month === result.report?.month">
        <summary>AI 审阅 · {{ result.ai.model }}</summary>
        <p class="ai-notes">{{ result.ai.text }}</p>
      </details>
      <p v-else>AI 审阅 · {{ aiPhases[result.ai.phase] || '等待审阅' }}</p>
    </template>
  </section>
</template>

<style scoped>
.monthly-review { min-width: 0; padding: 16px 20px; border-inline-start: 3px solid var(--accent); }
.monthly-review header { display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap; }
.monthly-review h2 { margin: 0; font: 650 18px/1.4 var(--display); }
.monthly-actions, .monthly-settings { display: flex; flex-wrap: wrap; align-items: end; gap: 10px; }
.monthly-settings { margin-block: 10px; }
.monthly-settings label { display: grid; gap: 5px; color: var(--ink); font-size: 13px; }
.monthly-settings label.monthly-enabled { display: flex; align-items: center; align-self: center; }
.monthly-settings input:not([type="checkbox"]) { width: min(100%, 240px); box-sizing: border-box; padding: 7px 9px; color: inherit; background: transparent; border: 1px solid var(--line); border-radius: 6px; }
.monthly-review p, .monthly-review summary { margin: 8px 0 0; color: var(--muted); font-size: 13px; }
.monthly-review summary { cursor: pointer; }
.monthly-table { overflow-x: auto; margin-top: 12px; }
.monthly-table table { width: 100%; border-collapse: collapse; white-space: nowrap; font-size: 13px; }
.monthly-table th, .monthly-table td { padding: 8px; border-bottom: 1px solid var(--line); text-align: left; }
.monthly-review .ai-notes { white-space: pre-wrap; color: var(--ink); line-height: 1.6; }
</style>
