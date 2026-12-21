<script setup>
import { onMounted, reactive, ref } from 'vue'
import api from '../utils/api'
import { isCredentialStatus, permissionLabel } from '../utils/phaseOne'
import {
  createCredentialAttempts,
  credentialConnectionLabel,
  credentialLastSuccessAt,
  credentialState,
  credentialStateLabel,
  isTimeoutError,
  markCredentialFailure,
  mergeCredentialSnapshot,
} from '../utils/okxConnections'

const status = ref(null)
const error = ref('')
const notice = ref('')
const saving = ref(false)
const checking = ref('')
const attempts = createCredentialAttempts()
let checkingAttempt = null
let loadRequest = 0
let mutationVersion = 0
const environment = ref('demo')
const environments = { demo: '模拟盘', real: '实盘' }
const fields = { apiKey: 'API Key', secretKey: 'Secret Key', passphrase: 'Passphrase' }
const form = reactive({ apiKey: '', secretKey: '', passphrase: '' })

function clear() {
  for (const key of Object.keys(fields)) form[key] = ''
}

function message(problem, fallback) {
  return problem.response?.data?.detail || problem.response?.data?.message || fallback
}

function stamp(value) {
  return Number.isFinite(value)
    ? new Date(value).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '未核验'
}

function positionMode(value) {
  if (value === 'net_mode') return '单向持仓'
  if (value === 'long_short_mode') return '双向持仓'
  return value || '未知'
}

function stateOf(name) {
  return credentialState(status.value?.[name])
}

function lastSuccess(name) {
  return credentialLastSuccessAt(status.value?.[name])
}

function badgeLabel(name) {
  const item = status.value?.[name]
  return item?.configured ? credentialStateLabel(item) : '未配置'
}

function badgeClass(name) {
  if (!status.value?.[name]?.configured) return 'unknown'
  const state = stateOf(name)
  if (state === 'VERIFIED') return 'up'
  if (state === 'FAILED') return 'down'
  if (state === 'UNRESOLVED') return 'stale'
  return 'unknown'
}

async function load() {
  const request = ++loadRequest
  const mutation = mutationVersion
  error.value = ''
  try {
    const data = (await api.get('/system/okx')).data
    if (!isCredentialStatus(data)) throw Error()
    if (request !== loadRequest || mutationVersion !== mutation || checking.value || saving.value) return
    status.value = data
  } catch (problem) {
    if (request === loadRequest && mutationVersion === mutation && !checking.value && !saving.value) {
      error.value = message(problem, '读取 OKX 配置失败。')
    }
  }
}

async function verify(name) {
  if (checking.value || saving.value) return
  const attempt = attempts.begin(name)
  checkingAttempt = attempt
  ++mutationVersion
  checking.value = name
  error.value = ''
  notice.value = ''
  try {
    const data = (await api.post('/system/okx/' + name + '/verify', {}, { timeout: 20000 })).data
    if (!isCredentialStatus(data)) throw Error()
    if (!attempts.current(attempt)) return
    status.value = mergeCredentialSnapshot(status.value, data, name)
    notice.value = environments[name] + '只读连接与权限检查完成。'
  } catch (problem) {
    if (!attempts.current(attempt)) return
    const timedOut = isTimeoutError(problem)
    status.value = markCredentialFailure(status.value, name, timedOut ? 'TIMEOUT' : 'FAILED',
      timedOut ? '' : message(problem, ''), Date.now())
    error.value = timedOut
      ? environments[name] + '连接检查超时，本次结果待核对。'
      : environments[name] + '连接检查失败，本次结果待核对：' + message(problem, '未知错误')
  } finally {
    if (checkingAttempt === attempt) {
      checkingAttempt = null
      checking.value = ''
      ++mutationVersion
    }
  }
}

async function save() {
  if (saving.value || checking.value || !status.value?.editable) return
  saving.value = true
  error.value = ''
  notice.value = ''
  const selected = environment.value
  const attempt = attempts.begin(selected)
  ++mutationVersion
  try {
    const data = (await api.put('/system/okx/' + selected, { ...form }, { timeout: 20000 })).data
    if (!isCredentialStatus(data)) throw Error()
    if (!attempts.current(attempt)) return
    status.value = mergeCredentialSnapshot(status.value, data, selected)
    clear()
    notice.value = 'OKX ' + environments[selected] + '凭证已验证并保存，页面不会回显密钥。'
  } catch (problem) {
    if (!attempts.current(attempt)) return
    error.value = message(problem, '未能保存凭证。请检查网络、环境选择和 OKX 账户权限。')
  } finally {
    saving.value = false
    ++mutationVersion
  }
}

onMounted(load)
</script>

<template>
  <section class="panel okx-settings">
    <h2>OKX 凭证</h2>
    <p>模拟盘和实盘各用一套凭证。保存前只读取账户配置；连接检查不会下单、改杠杆或修改账户模式。</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="notice" role="status">{{ notice }}</p>
    <button v-if="!status" type="button" class="outline-action" @click="load">刷新状态</button>
    <template v-else>
      <div class="connection-list">
        <article v-for="(label, key) in environments" :key="key" class="connection" :class="{ money:key==='real' }"
          :data-environment="key" :data-state="stateOf(key)">
          <div class="connection-head">
            <div><b>{{ label }}</b><small>{{ key === 'demo' ? '默认 · 研究模拟盘' : '真钱 · 独立授权' }}</small></div>
            <span class="badge" :class="badgeClass(key)">{{ badgeLabel(key) }}</span>
          </div>
          <template v-if="stateOf(key) === 'VERIFIED'">
            <dl>
              <dt>脱敏标识</dt><dd>{{ status[key].accountHint || '已隐藏' }}</dd>
              <dt>只读连接</dt><dd>正常</dd>
              <dt>权限</dt><dd>{{ status[key].permissions.length ? status[key].permissions.map(permissionLabel).join('、') : '未返回权限' }}</dd>
              <dt>账户与持仓模式</dt><dd>{{ status[key].accountLevel || '未知' }} · {{ positionMode(status[key].positionMode) }}</dd>
              <dt>最近核验</dt><dd>{{ stamp(status[key].checkedAt) }} 北京时间</dd>
              <dt>上次成功时间</dt><dd>{{ stamp(lastSuccess(key)) }} 北京时间</dd>
            </dl>
          </template>
          <template v-else-if="stateOf(key) === 'FAILED' || stateOf(key) === 'UNRESOLVED'">
            <dl>
              <dt>本次核验</dt><dd>{{ credentialConnectionLabel(status[key]) }}</dd>
              <dt>原因</dt><dd>{{ status[key].message || '本次核验未完成。' }}</dd>
              <dt>最近尝试</dt><dd>{{ stamp(status[key].checkedAt) }} 北京时间</dd>
              <dt>上次成功时间</dt><dd>{{ lastSuccess(key) ? stamp(lastSuccess(key)) + ' 北京时间' : '无成功记录' }}</dd>
            </dl>
          </template>
          <p v-else>{{ status[key].message || '尚未进行只读连接检查。' }}</p>
          <button v-if="status[key].configured" type="button" class="text-action" :disabled="Boolean(checking) || saving" @click="verify(key)">
            {{ checking === key ? '检查中…' : '检查连接与权限' }}
          </button>
        </article>
      </div>
      <p v-if="!status.editable">此部署尚未启用网页凭证存储。</p>
      <form v-else @submit.prevent="save">
        <div class="form-title"><b>验证并保存新凭证</b><small>失败时不会覆盖当前有效凭证</small></div>
        <fieldset :disabled="saving || Boolean(checking)">
          <label>环境
            <select v-model="environment" @change="clear(); notice = ''; error = ''">
              <option v-for="(label, key) in environments" :key="key" :value="key">{{ label }}</option>
            </select>
          </label>
          <label v-for="(label, key) in fields" :key="key">{{ label }}
            <input v-model="form[key]" type="password" maxlength="256" autocomplete="new-password" required>
          </label>
          <button type="submit" class="outline-action">{{ saving ? '正在验证…' : '验证并保存' }}</button>
        </fieldset>
      </form>
    </template>
  </section>
</template>

<style scoped>
.okx-settings { padding: 20px; max-width: 780px; }
.connection-list { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; margin:16px 0; }
.connection { padding:14px; border:1px solid var(--line); border-radius:6px; min-width:0; }
.connection.money { border-left:4px solid var(--red); }
.connection-head { display:flex; align-items:center; justify-content:space-between; gap:12px; }
.connection-head div { display:grid; gap:3px; }
.connection-head small,.connection p,.form-title small,dt { color:var(--muted); font-size:12px; }
.badge { padding:2px 8px; border-radius:999px; font-size:11px; border:1px solid var(--line); }
.badge.up { color:var(--accent); border-color:var(--accent); }.badge.unknown { color:var(--muted); }
.badge.down { color:var(--red); border-color:var(--red); }.badge.stale { color:var(--amber,var(--accent)); border-color:var(--amber,var(--accent)); }
dl { display:grid; grid-template-columns:auto 1fr; gap:6px 12px; margin:12px 0; }
dt { margin:0; } dd { margin:0; text-align:right; overflow-wrap:anywhere; font-size:12px; }
fieldset { border:0; padding:0; margin:0; display:grid; gap:14px; min-width:0; }
label { display:grid; gap:5px; } .form-title { display:grid; gap:3px; margin:16px 0 12px; }
input,select { width:100%; min-width:0; padding:8px; color:var(--ink); background:var(--surface); border:1px solid var(--line); border-radius:6px; }
button { justify-self:start; }
@media(max-width:680px) { .connection-list { grid-template-columns:1fr; } }
</style>
