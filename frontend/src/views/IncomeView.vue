<script setup>
import AccountDesk from '../components/AccountDesk.vue'
import QuantIncomeCalendarPanel from '../components/QuantIncomeCalendarPanel.vue'
</script>
<template>
  <div class="page-stack">
    <h1>收益分析</h1>
    <p class="page-note">
      本页包含多种口径：上方「已实现净收益」来自近 7 天账单，只含结算的成交盈亏、手续费与资金费；
      下方「权益曲线」来自后台定时采样，反映账户实际权益并单列剔除划转后的变化；「盈亏日历」按月读取持久化账单，
      不使用近七天缓存拼接历史。权益变动与已实现收益不可直接相减。
    </p>
    <AccountDesk income />
    <QuantIncomeCalendarPanel />
  </div>
</template>
