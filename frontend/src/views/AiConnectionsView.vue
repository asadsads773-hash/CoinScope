<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import AiMarketContext from '../components/AiMarketContext.vue'
import api from '../utils/api'

const endpoint = '/system/llm'
const actions = new AbortController()
const settings = ref(null)
const selectedId = ref(null)
const prompt = ref('')
const result = ref(null)
const models = ref([])
const busy = ref('')
const error = ref('')
const notice = ref('')
const form = reactive({})
const profile = computed(() => settings.value?.profiles.find(item => item.id === selectedId.value))
const isDefault = computed(() => !!profile.value && settings.value.defaultProfileId === profile.value.id)
const formatInfo = computed(() => settings.value?.formats.find(item => item.id === form.format))
const hasEdits = computed(() => !!profile.value && (
  form.name !== profile.value.name || form.model !== profile.value.model
  || form.format !== profile.value.format || form.baseUrl !== profile.value.baseUrl
  || form.maxTokensField !== profile.value.maxTokensField || !!form.apiKey || form.clearKey
))
const needsKey = computed(() => profile.value?.hasKey && (
  form.format !== profile.value.format || (form.baseUrl || formatInfo.value?.defaultBaseUrl) !== profile.value.baseUrl
))

function select(item) {
  selectedId.value = item?.id ?? null
  Object.assign(form, {
    name: item?.name || '', format: item?.format || settings.value?.formats[0]?.id || '',
    model: item?.model || '', baseUrl: item?.baseUrl || '', maxTokensField: item?.maxTokensField || 'max_tokens',
    apiKey: '', clearKey: false,
  })
  prompt.value = ''
  result.value = null
  error.value = ''
  notice.value = ''
}

async function perform(operation, request) {
  busy.value = operation
  notice.value = ''
  error.value = ''
  try {
    await request()
  } catch (cause) {
    if (!actions.signal.aborted) error.value = cause.response?.data?.detail || 'AI 服务暂不可用，请稍后重试。'
  } finally {
    busy.value = ''
  }
}

function load() {
  return perform('读取', async () => {
    const { data } = await api.get(endpoint, { signal: actions.signal })
    settings.value = data
    select(data.profiles.find(item => item.id === data.defaultProfileId) || data.profiles[0])
  })
}

function connectionFields() {
  const fields = { format: form.format, baseUrl: form.baseUrl.trim() }
  if (selectedId.value) fields.id = selectedId.value
  if (form.clearKey) fields.clearKey = true
  else if (form.apiKey.trim()) fields.apiKey = form.apiKey.trim()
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
    const { data } = await api.post(endpoint + '/test', { id: selectedId.value, prompt: prompt.value },
      { signal: actions.signal, timeout: 35000 })
    result.value = data
  })
}

onMounted(load)
watch([selectedId, () => form.format, () => form.baseUrl, () => form.apiKey, () => form.clearKey], () => { models.value = [] })
onBeforeUnmount(() => { actions.abort(); form.apiKey = '' })
</script>

<template>
  <section class="ai-settings" aria-labelledby="ai-title">
    <header class="ai-heading">
      <h1 id="ai-title">AI 服务</h1>
      <RouterLink class="outline-action" :to="{ name: 'quant-candidates', hash: '#btc-monthly-review' }">月度复验</RouterLink>
    </header>
    <p v-if="busy === '读取'" role="status">正在读取 AI 连接…</p>
    <p v-if="error" class="ai-feedback ai-error" role="alert">{{ error }}
      <button v-if="!settings" type="button" class="outline-action" @click="load">重试</button>
    </p>
    <p v-if="notice" class="ai-feedback" role="status">{{ notice }}</p>
    <div v-if="settings" class="ai-layout">
      <aside class="panel ai-list" aria-label="已保存的连接">
        <button type="button" class="outline-action" :disabled="!!busy" @click="select()">新增连接</button>
        <p v-if="!settings.profiles.length">保存后可以测试，也可以设为月度复验的默认连接。</p>
        <button v-for="item in settings.profiles" :key="item.id" type="button" class="ai-profile"
          :disabled="!!busy" :aria-pressed="selectedId === item.id" @click="select(item)">
          <span><strong>{{ item.name }}</strong><small v-if="settings.defaultProfileId === item.id">默认</small></span>
          <code>{{ item.model }}</code>
        </button>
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
            <small v-if="hasEdits">保存更改后可以发送测试。</small>
          </div>
          <div v-if="result" class="ai-reply" role="status">
            <strong>{{ result.model }}</strong>
            <p>{{ result.text }}</p>
          </div>
        </form>
      </div>
    </div>
  </section>
</template>

<style scoped>
.ai-settings { display: grid; gap: 16px; min-width: 0; }
.ai-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; }
.ai-heading h1 { margin: 0; font-family: var(--display); }
.ai-layout { display: grid; grid-template-columns: minmax(185px, 245px) minmax(0, 1fr); gap: 14px; align-items: start; }
.ai-list, .ai-form { min-width: 0; padding: 16px; display: grid; gap: 12px; }
.ai-list p, .ai-actions small { margin: 0; color: var(--muted); font-size: 13px; }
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
.ai-reply { border-inline-start: 3px solid var(--accent); padding: 8px 12px; }
.ai-reply p { margin: 6px 0 0; white-space: pre-wrap; overflow-wrap: anywhere; }
@media (max-width: 700px) { .ai-layout, .ai-fields { grid-template-columns: minmax(0, 1fr); } }
</style>
