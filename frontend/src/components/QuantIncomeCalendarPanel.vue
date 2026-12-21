<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { authSession } from '../utils/authSession'
import {
  activityLabel,
  buildMonthGrid,
  formatSigned,
  isIncomeCalendarDayDetail,
  isIncomeCalendarDisabled,
  isIncomeCalendarMonth,
  isIncomeCalendarSyncResult,
  latestActivityDay,
  shiftMonth,
} from '../utils/incomeCalendar'
import {
  createLatestRequestCoordinator,
  createQuantRequestClient,
  createQuantScope,
  quantPath,
} from '../utils/quantRequest'
import type { AuthSnapshot } from '../types/transport'
import type { TradingEnvironment } from '../types/income'
import type {
  IncomeCalendarDay,
  IncomeCalendarDayDetail,
  IncomeCalendarDisabled,
  IncomeCalendarMonth,
  IncomeCalendarTotals,
} from '../types/incomeCalendar'

const route = useRoute()
const month = ref(currentBeijingMonth())
const monthData = ref<IncomeCalendarMonth | IncomeCalendarDisabled | null>(null)
const selectedDate = ref('')
const detail = ref<IncomeCalendarDayDetail | null>(null)
const error = ref('')
const loading = ref(false)
const dayLoading = ref(false)
const syncing = ref(false)
const monthRequests = createLatestRequestCoordinator()
const dayRequests = createLatestRequestCoordinator()
let refreshTimer: ReturnType<typeof setInterval> | undefined
let disposed = false

const session = (): AuthSnapshot => authSession.value as unknown as AuthSnapshot
const operator = computed(() => session().user?.canTrade === true && session().user?.readOnly !== true)
const venue = computed<TradingEnvironment>(() => (
  route.query.env === 'real' && operator.value ? 'REAL' : 'DEMO'
))
const venueLabel = computed(() => venue.value === 'REAL' ? 'OKX 实盘' : 'OKX 模拟盘')
const cells = computed(() => {
  const data = monthData.value
  return data?.enabled === true ? buildMonthGrid(data.month, data.days) : []
})
const coverage = computed(() => monthData.value?.enabled === true ? monthData.value.coverage : null)
const totals = computed<IncomeCalendarTotals | null>(() => (
  monthData.value?.enabled === true ? monthData.value.totals : null
))
const canSync = computed(() => operator.value && monthData.value?.enabled === true
  && monthData.value.coverage.syncEnabled)

function currentBeijingMonth(): string {
  const parts = new Intl.DateTimeFormat('en-CA', {
    timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit',
  }).formatToParts(new Date())
  const year = parts.find(part => part.type === 'year')?.value ?? '2026'
  const value = parts.find(part => part.type === 'month')?.value ?? '12'
  return `${year}-${value}`
}

function scope(environment: TradingEnvironment) {
  return createQuantScope(environment, session().user)
}

function stamp(value: string | null): string {
  if (!value) return '—'
  const millis = Date.parse(value)
  return Number.isFinite(millis)
    ? new Date(millis).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false })
    : '—'
}

function gapLabel(reason: string): string {
  return {
    NEVER_SYNCED: '从未同步',
    BEFORE_EARLIEST_VERIFIABLE: '早于最早可核验时间',
    NOT_YET_SYNCED: '尚未同步到该时段',
  }[reason] ?? reason
}

function dayLabel(day: IncomeCalendarDay): string {
  if (day.status === 'GAP') return gapLabel(day.gapReason ?? '')
  if (day.activity === 'NO_TRADE') return '无交易'
  if (day.activity === 'TRANSFER_ONLY') return '仅划转'
  if (day.activity === 'FUNDING_ONLY') return '仅资金费'
  if (day.activity === 'UNCLASSIFIED') return '含未分类'
  if (day.activity === 'UNRECONCILED') return '待核对'
  return formatSigned(day.netRealizedPnl)
}

function dayClass(day: IncomeCalendarDay): string {
  return [day.status.toLowerCase(), day.activity.toLowerCase(), day.amountsAvailable ? 'available' : 'unavailable'].join(' ')
}

async function loadMonth(): Promise<void> {
  if (disposed) return
  const environment = venue.value
  const currentScope = scope(environment)
  if (!currentScope) {
    monthRequests.cancel()
    monthData.value = null
    detail.value = null
    error.value = '当前会话无权读取该账户的盈亏日历。'
    return
  }
  const ticket = monthRequests.begin()
  const client = createQuantRequestClient({ scope: currentScope, getSession: session })
  loading.value = true
  try {
    const path = quantPath(environment, `income-calendar?month=${encodeURIComponent(month.value)}`)
    const value = await client.read(path, value => (
      isIncomeCalendarMonth(value, environment, month.value)
      || isIncomeCalendarDisabled(value, environment)
    ), { signal: ticket.controller.signal, timeout: 30000 })
    if (!monthRequests.isCurrent(ticket) || disposed) return
    monthData.value = value
    error.value = ''
    if (value.enabled === true) {
      const latest = latestActivityDay(value.days)
      selectedDate.value = latest?.date ?? ''
      if (!latest) {
        detail.value = null
        dayRequests.cancel()
      }
    } else {
      selectedDate.value = ''
      detail.value = null
    }
  } catch {
    if (!monthRequests.isCurrent(ticket) || disposed) return
    monthData.value = null
    detail.value = null
    error.value = '盈亏日历暂未更新，请重试。'
  } finally {
    if (monthRequests.isCurrent(ticket) && !disposed) {
      monthRequests.finish(ticket)
      loading.value = false
    }
  }
}

async function loadDay(date: string): Promise<void> {
  if (!date || disposed || monthData.value?.enabled !== true) return
  const environment = venue.value
  const currentScope = scope(environment)
  if (!currentScope) return
  const ticket = dayRequests.begin()
  const client = createQuantRequestClient({ scope: currentScope, getSession: session })
  dayLoading.value = true
  try {
    const value = await client.read(
      quantPath(environment, `income-calendar/day?date=${encodeURIComponent(date)}`),
      value => isIncomeCalendarDayDetail(value, environment, date),
      { signal: ticket.controller.signal, timeout: 30000 },
    )
    if (!dayRequests.isCurrent(ticket) || disposed) return
    detail.value = value
  } catch {
    if (!dayRequests.isCurrent(ticket) || disposed) return
    detail.value = null
  } finally {
    if (dayRequests.isCurrent(ticket) && !disposed) {
      dayRequests.finish(ticket)
      dayLoading.value = false
    }
  }
}

async function synchronize(): Promise<void> {
  if (!canSync.value || syncing.value) return
  const environment = venue.value
  const currentScope = scope(environment)
  if (!currentScope) return
  const client = createQuantRequestClient({ scope: currentScope, getSession: session })
  syncing.value = true
  error.value = ''
  try {
    const result = await client.write(
      quantPath(environment, 'income-calendar/sync'),
      {},
      value => isIncomeCalendarSyncResult(value, environment),
      { timeout: 120000 },
    )
    if (result.status === 'DISABLED') error.value = result.message
    await loadMonth()
  } catch {
    error.value = '增量同步未完成；已保存流水与水位不会被删除。'
  } finally {
    syncing.value = false
  }
}

function selectDay(day: IncomeCalendarDay): void {
  if (day.status === 'GAP') {
    selectedDate.value = day.date
    detail.value = null
    return
  }
  selectedDate.value = day.date
}

watch(selectedDate, date => {
  if (date) void loadDay(date)
  else detail.value = null
})
watch([venue, month], () => { void loadMonth() }, { immediate: true })
watch(() => session().user?.accountId, () => { void loadMonth() })

refreshTimer = setInterval(() => {
  if (!disposed && !document.hidden) void loadMonth()
}, 60000)

onBeforeUnmount(() => {
  disposed = true
  if (refreshTimer !== undefined) clearInterval(refreshTimer)
  monthRequests.cancel()
  dayRequests.cancel()
})
</script>

<template>
  <section class="panel income-calendar" aria-label="盈亏日历">
    <div class="calendar-heading">
      <div>
        <h2>盈亏日历 <small>北京时间 · {{ venueLabel }}</small></h2>
        <p>按月读取持久化账单，不拼接近七天缓存。金额仅含成交及结算盈亏、手续费与资金费；划转单列，不计入收益。</p>
      </div>
      <div class="month-nav" role="group" aria-label="切换月份">
        <button type="button" aria-label="上个月" @click="month = shiftMonth(month, -1)">‹</button>
        <b>{{ month }}</b>
        <button type="button" aria-label="下个月" @click="month = shiftMonth(month, 1)">›</button>
        <button type="button" class="text-action" @click="month = currentBeijingMonth()">本月</button>
        <button v-if="canSync" type="button" class="text-action" :disabled="syncing" @click="synchronize">
          {{ syncing ? '同步中…' : '同步增量' }}
        </button>
        <button type="button" class="text-action" :disabled="loading" @click="loadMonth">{{ loading ? '读取中…' : '刷新' }}</button>
      </div>
    </div>

    <p v-if="error" class="negative" role="alert">{{ error }}</p>
    <template v-if="monthData?.enabled === false">
      <p class="calendar-disabled">{{ monthData.message }}</p>
    </template>
    <template v-else-if="monthData?.enabled === true">
      <div class="coverage-strip">
        <span>最早可核验 <b>{{ stamp(coverage?.earliestVerifiedAt ?? null) }}</b></span>
        <span>已核验至 <b>{{ stamp(coverage?.coveredTo ?? null) }}</b></span>
        <span>同步状态 <b>{{ coverage?.status ?? 'NEVER' }}</b></span>
        <span>缺口 <b>{{ coverage?.gaps.length ?? 0 }}</b> 段</span>
        <span v-if="coverage?.lastError" class="negative">上次错误：{{ coverage.lastError }}</span>
      </div>
      <div v-if="coverage && coverage.gaps.length" class="gap-list" role="status">
        <p v-for="gap in coverage.gaps" :key="[gap.from, gap.to, gap.reason].join('/')">
          {{ gapLabel(gap.reason) }}：{{ stamp(gap.from) }} → {{ stamp(gap.to) }}
        </p>
      </div>
      <div class="calendar-legend">
        <span class="chip complete">已核验</span>
        <span class="chip partial">部分日</span>
        <span class="chip gap">未核验 / 缺口</span>
        <span class="chip transfer">仅划转</span>
        <span class="chip funding">仅资金费</span>
      </div>
      <div class="month-grid" role="grid" aria-label="盈亏月历">
        <div v-for="label in ['一','二','三','四','五','六','日']" :key="label" class="weekday" role="columnheader">{{ label }}</div>
        <template v-for="(cell, index) in cells" :key="index">
          <span v-if="cell.kind === 'blank'" class="blank" role="gridcell"></span>
          <button v-else-if="cell.day" type="button" role="gridcell" :class="['day-cell', dayClass(cell.day)]"
                  :aria-pressed="selectedDate === cell.day.date" @click="selectDay(cell.day)">
            <span class="day-number">{{ Number(cell.day.date.slice(-2)) }}</span>
            <b>{{ dayLabel(cell.day) }}</b>
            <small v-if="cell.day.status === 'PARTIAL'">部分日</small>
            <small v-else-if="cell.day.activity === 'TRANSFER_ONLY'">划转 {{ formatSigned(cell.day.netExternalFlow) }}</small>
            <small v-else-if="cell.day.activity === 'FUNDING_ONLY'">资金费</small>
            <small v-else-if="cell.day.activity === 'NO_TRADE'">已核验</small>
          </button>
        </template>
      </div>
      <div v-if="totals" class="calendar-totals">
        <div><span>已核验净收益</span><strong :class="Number(totals.netRealizedPnl) < 0 ? 'negative' : 'positive'">{{ formatSigned(totals.netRealizedPnl) }}</strong></div>
        <div><span>成交及结算盈亏</span><strong>{{ formatSigned(totals.grossRealizedPnl) }}</strong></div>
        <div><span>手续费收支</span><strong>{{ formatSigned(totals.tradingFees) }}</strong></div>
        <div><span>资金费收支</span><strong>{{ formatSigned(totals.fundingPnl) }}</strong></div>
        <div><span>转入 / 转出</span><strong>{{ formatSigned(totals.transferIn) }} / {{ formatSigned(totals.transferOut) }}</strong></div>
      </div>
      <p class="checks">
        逐笔账单 {{ monthData.checks.persistedBillCount }} 笔，已核验 {{ monthData.checks.verifiedBillCount }} 笔；
        日历合计{{ monthData.checks.sumMatches ? '与逐笔合计一致' : '与逐笔合计不一致' }}。
        未分类 {{ monthData.checks.unclassifiedBillCount }} 笔，单笔不平 {{ monthData.checks.rowBalanceDifferenceCount }} 笔。
      </p>

      <section v-if="selectedDate" class="day-detail" aria-label="日期明细">
        <div class="day-heading">
          <h3>{{ selectedDate }} · 北京时间</h3>
          <span v-if="dayLoading">读取中…</span>
        </div>
        <template v-if="detail">
          <p>
            状态 {{ detail.day.status }} · {{ activityLabel(detail.day.activity) }}
            <template v-if="detail.day.status === 'GAP'"> · {{ gapLabel(detail.day.gapReason ?? '') }}</template>
            <template v-if="detail.day.partialReason"> · {{ detail.day.partialReason }}</template>
          </p>
          <div v-if="detail.day.amountsAvailable" class="day-totals">
            <span>净收益 <b>{{ formatSigned(detail.day.netRealizedPnl) }}</b></span>
            <span>成交盈亏 <b>{{ formatSigned(detail.day.grossRealizedPnl) }}</b></span>
            <span>手续费 <b>{{ formatSigned(detail.day.tradingFees) }}</b></span>
            <span>资金费 <b>{{ formatSigned(detail.day.fundingPnl) }}</b></span>
            <span>划转 <b>{{ formatSigned(detail.day.netExternalFlow) }}</b></span>
          </div>
          <p v-else class="negative">该日未完整核验，金额保持为空，不按零收益处理。</p>
          <div v-if="detail.day.markets && detail.day.markets.length" class="table-wrap market-table">
            <table>
              <thead><tr><th>合约</th><th>账单数</th><th>成交盈亏</th><th>手续费</th><th>资金费</th><th>净收益</th></tr></thead>
              <tbody>
                <tr v-for="market in detail.day.markets" :key="market.instId">
                  <th>{{ market.instId }}</th>
                  <td>{{ market.billCount }}</td>
                  <td>{{ formatSigned(market.grossRealizedPnl) }}</td>
                  <td>{{ formatSigned(market.tradingFees) }}</td>
                  <td>{{ formatSigned(market.fundingPnl) }}</td>
                  <td>{{ formatSigned(market.netRealizedPnl) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-if="detail.bills.length" class="table-wrap">
            <table>
              <thead><tr><th>时间</th><th>合约</th><th>类别</th><th>盈亏</th><th>手续费</th><th>余额变动</th><th>账单号</th></tr></thead>
              <tbody>
                <tr v-for="bill in detail.bills" :key="bill.billId">
                  <td>{{ new Date(bill.ts).toLocaleString('zh-CN', { timeZone: 'Asia/Shanghai', hour12: false }) }}</td>
                  <th>{{ bill.instId || '账户级' }}</th>
                  <td>{{ bill.category }} · {{ bill.type }}/{{ bill.subType }}</td>
                  <td>{{ formatSigned(bill.pnl) }}</td>
                  <td>{{ formatSigned(bill.fee) }}</td>
                  <td>{{ formatSigned(bill.balanceChange) }}</td>
                  <td><code>{{ bill.billId }}</code></td>
                </tr>
              </tbody>
            </table>
          </div>
          <p v-else>该日没有可核验的原始账单。</p>
          <p v-if="detail.truncated">仅显示前 {{ detail.returnedBillCount }} 笔，合计仍按全部 {{ detail.billCount }} 笔计算。</p>
          <details v-if="detail.bills.length" class="raw-bills">
            <summary>查看原始账单 JSON</summary>
            <pre v-for="bill in detail.bills" :key="'raw-' + bill.billId">{{ JSON.stringify({ billId: bill.billId, raw: bill.raw }) }}</pre>
          </details>
        </template>
      </section>
    </template>
    <p v-else-if="!error" class="calendar-disabled">{{ loading ? '正在读取盈亏日历…' : '暂无盈亏日历数据。' }}</p>
  </section>
</template>

<style scoped>
.income-calendar{padding:22px;margin-bottom:22px}
.calendar-heading{display:flex;justify-content:space-between;gap:18px;align-items:flex-start;flex-wrap:wrap}
h2{font-size:18px;margin:0 0 8px}h2 small{font-size:12px;font-weight:400;color:var(--muted)}
p{font-size:12px;color:var(--muted);margin:8px 0 0;line-height:1.7}
.month-nav{display:flex;gap:6px;align-items:center;flex-wrap:wrap}
.month-nav button{background:var(--surface);border:1px solid var(--line);color:var(--muted);border-radius:4px;padding:6px 9px;cursor:pointer}
.month-nav b{font:600 15px var(--mono);min-width:76px;text-align:center}
.coverage-strip{display:flex;gap:8px 20px;flex-wrap:wrap;margin:14px 0;padding:10px 12px;background:var(--surface);border-left:3px solid var(--accent);font-size:12px}
.coverage-strip b{font-family:var(--mono);font-weight:600}
.gap-list{margin:8px 0}
.gap-list p{margin:2px 0;color:var(--red)}
.calendar-legend{display:flex;gap:8px;flex-wrap:wrap;margin:10px 0}
.chip{font-size:11px;padding:2px 7px;border:1px solid var(--line);border-radius:10px;color:var(--muted)}
.chip.complete{border-color:var(--accent);color:var(--accent)}.chip.gap{color:var(--red);border-color:var(--red)}
.month-grid{display:grid;grid-template-columns:repeat(7,minmax(0,1fr));gap:5px;margin:10px 0}
.weekday{text-align:center;font-size:11px;color:var(--muted);padding:4px 0}
.blank{min-height:74px}
.day-cell{display:grid;gap:4px;align-content:start;text-align:left;min-height:74px;padding:7px 6px;background:var(--surface);border:1px solid var(--line);color:var(--muted);cursor:pointer;overflow-wrap:anywhere}
.day-cell .day-number{font:600 13px var(--mono)}
.day-cell b{font:600 12px var(--mono)}
.day-cell small{font-size:10px;color:var(--muted)}
.day-cell[aria-pressed=true]{border-color:var(--accent);box-shadow:inset 0 0 0 1px var(--accent)}
.day-cell.partial{border-style:dashed}.day-cell.gap{background:repeating-linear-gradient(135deg,transparent,transparent 6px,rgba(180,180,180,.08) 6px,rgba(180,180,180,.08) 12px);color:var(--muted)}
.day-cell.transfer_only{border-left:3px solid var(--accent)}.day-cell.funding_only{border-left:3px solid #b48a2c}
.day-cell.no_trade{opacity:.78}
.calendar-totals{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:12px;margin:16px 0;padding-top:12px;border-top:1px solid var(--line)}
.calendar-totals span{display:block;font-size:11px;color:var(--muted);margin-bottom:5px}.calendar-totals strong{font:600 16px var(--mono);overflow-wrap:anywhere}
.checks{font-size:11px}
.day-detail{border-top:1px solid var(--line);padding-top:14px;margin-top:14px}
.day-heading{display:flex;gap:12px;align-items:baseline}.day-heading h3{margin:0;font-size:15px}
.day-totals{display:flex;gap:12px 20px;flex-wrap:wrap;margin:10px 0;font-size:12px}.day-totals b{font-family:var(--mono)}
.table-wrap{max-width:100%;overflow-x:auto}
table{width:100%;border-collapse:collapse;margin-top:8px;white-space:nowrap;font-size:12px}
th,td{padding:7px 8px;text-align:right;border-bottom:1px solid var(--line)}th:first-child{text-align:left}
.raw-bills{margin-top:10px}.raw-bills pre{max-height:180px;overflow:auto;font-size:11px;background:var(--surface);padding:8px}
.calendar-disabled{color:var(--muted)}
.positive{color:var(--accent)}.negative{color:var(--red)}
@media(max-width:900px){.calendar-totals{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media(max-width:620px){.month-grid{gap:3px}.day-cell{min-height:62px;padding:5px 3px;font-size:10px}.day-cell b{font-size:10px}.day-cell small{display:none}.calendar-heading{gap:10px}.income-calendar{padding:12px}}
</style>
