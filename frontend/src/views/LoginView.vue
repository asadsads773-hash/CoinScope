<script setup>
import { computed, onMounted, ref } from 'vue'
import { useRoute } from 'vue-router'
import { authSession, finishLogin, login, refreshSession } from '../utils/authSession.js'
import './LoginView.css'

const route = useRoute()
const username = ref('')
const password = ref('')
const passwordVisible = ref(false)
const submitting = ref(false)
const checking = ref(false)
const error = ref('')
const configured = computed(() => authSession.value.configured)
const connectionError = computed(() => authSession.value.error)

async function checkSession() {
  checking.value = true
  try { await refreshSession(true) } catch { /* The connection notice offers a retry. */ }
  finally { checking.value = false }
}

async function submit() {
  if (submitting.value || checking.value) return
  error.value = ''
  submitting.value = true
  try {
    await login(username.value, password.value)
    password.value = ''
    finishLogin(route.query.redirect)
  } catch (failure) {
    password.value = ''
    const status = failure?.response?.status
    error.value = status === 401 ? '账号或密码不正确，请重新输入。'
      : status === 429 ? '登录尝试过于频繁，请稍后再试。'
      : status === 403 ? '登录页面已过期，请重新点击登录。'
      : failure?.response?.data?.detail || connectionError.value || '登录暂未完成，请稍后重试。'
  } finally { submitting.value = false }
}

onMounted(() => { if (!authSession.value.ready) void checkSession() })
</script>

<template>
  <main class="login-page">
    <div class="login-workspace">
      <section class="login-panel" aria-labelledby="login-heading">
        <h2 id="login-heading">账号登录</h2>
        <p class="login-description">使用管理员提供的账号和密码进入工作台。</p>
        <p v-if="route.query.expired" class="login-notice" role="status">登录已过期，请重新登录。</p>
        <div v-if="!configured" class="login-notice" role="status">登录账号尚未配置，请联系管理员完成初始账号设置。</div>
        <div v-else-if="connectionError" class="login-notice login-notice-error" role="alert"><span>{{ connectionError }}</span><button type="button" :disabled="checking || submitting" @click="checkSession">{{ checking ? '连接中…' : '重新连接' }}</button></div>
        <form class="login-form" :aria-busy="submitting || checking" @submit.prevent="submit">
          <label for="login-username">账号</label>
          <input id="login-username" v-model="username" name="username" type="text" autocomplete="username" maxlength="64" placeholder="请输入账号" required :disabled="submitting || !configured" :aria-describedby="error ? 'login-error' : undefined" autocapitalize="none" spellcheck="false" />
          <label for="login-password">密码</label>
          <div class="login-password-field"><input id="login-password" v-model="password" name="password" :type="passwordVisible ? 'text' : 'password'" autocomplete="current-password" maxlength="128" placeholder="请输入密码" required :disabled="submitting || !configured" :aria-describedby="error ? 'login-error' : undefined" /><button type="button" :aria-label="passwordVisible ? '隐藏密码' : '显示密码'" :aria-pressed="passwordVisible" :disabled="submitting" @click="passwordVisible = !passwordVisible">{{ passwordVisible ? '隐藏' : '显示' }}</button></div>
          <p v-if="error" id="login-error" class="login-error" role="alert">{{ error }}</p>
          <button class="login-submit" type="submit" :disabled="submitting || checking || !configured || !username.trim() || !password"><span>{{ submitting ? '正在登录…' : checking ? '正在连接…' : '登录工作台' }}</span><span v-if="!submitting && !checking" aria-hidden="true">→</span></button>
        </form>
        <p class="login-help">账号由管理员管理。如需重置密码，请联系管理员。</p>
      </section>
    </div>
  </main>
</template>
