<script setup>
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import AppIcon from '../components/AppIcon.vue'

const route = useRoute()
const content = computed(() => ({
  news: { eyebrow: 'MARKET NOTES · 市场资讯', title: '把消息放回市场里看。', description: '新闻列表与标的关联页面的工作区已留好入口。', icon: 'compass', next: '下一步可接入新闻数据源，并增加按标的筛选。' },
  profile: { eyebrow: 'YOUR ACCOUNT · 个人中心', title: '你的研究空间。', description: '登录、账户设置和偏好管理的工作区已留好入口。', icon: 'settings', next: '当前版本使用访客模式，自选标的保存在本机浏览器。' },
}[route.meta.section]))
</script>

<template>
  <div class="workspace-placeholder"><div class="placeholder-icon"><AppIcon :name="content.icon" /></div><div class="eyebrow"><span class="eyebrow-line"></span>{{ content.eyebrow }}</div><h1>{{ content.title }}</h1><p>{{ content.description }}</p><div class="placeholder-note"><AppIcon name="help" /><span>{{ content.next }}</span></div><RouterLink class="text-action" to="/">返回行情总览 <AppIcon name="arrowRight" /></RouterLink></div>
</template>
