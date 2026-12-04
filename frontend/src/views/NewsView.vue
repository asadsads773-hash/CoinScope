<script setup>
import MarketNews from '../components/MarketNews.vue'
</script>

<template>
  <div class="page-stack">
    <section class="terminal-page-head">
      <div><h1>市场资讯</h1></div>
      <div class="terminal-controls"><span class="news-updated">数据来源 · 金十快讯</span></div>
    </section>

    <section class="section-block" aria-label="金十快讯列表">
      <MarketNews :limit="30" title="最新快讯" show-observation />
    </section>
  </div>
</template>
