<script setup>
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '../components/AppIcon.vue'
import { authSession } from '../utils/authSession.js'

const route = useRoute()
const content = computed(() => ({
  profile: { eyebrow: 'YOUR ACCOUNT · 个人中心', title: '账号', description: `当前登录账号：${authSession.value.user?.username || ''}`, icon: 'settings', next: '账号由管理员管理。如需重置密码，请联系管理员；离开公用设备前，请退出登录。' },
}[route.meta.section]))
</script>

<template>
  <div class="workspace-placeholder"><h1>{{ content.title }}</h1><p>{{ content.description }}</p><div class="placeholder-note"><AppIcon name="help" /><span>{{ content.next }}</span></div><RouterLink class="text-action" to="/">返回行情总览 <AppIcon name="arrowRight" /></RouterLink></div>
</template>
