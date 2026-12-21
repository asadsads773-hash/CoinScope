<script setup>
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import api from '../utils/api.js'
import { authSession } from '../utils/authSession.js'
import * as aiResearch from '../utils/aiAutonomousResearch.js'

const props = defineProps({
  initialRunId: { type: String, default: '' },
})
const emit = defineEmits(['run-selected'])

const state = ref(aiResearch.initialAiAutonomousState())
let controller = null
let controllerToken = null
let mounted = false

const client = {
  get(path, options) {
    return api.get(path, options)
  },
  post(path, body, options) {
    return api.post(path, body, options)
  },
}

const canSubmit = computed(() => aiResearch.canSubmitAiAutonomousRun(state.value))
const submitBlockReason = computed(() => aiResearch.aiSubmitBlockReason(state.value))
const statusMessage = computed(() => aiResearch.aiStatusMessage(state.value.status))
const selectedRun = computed(() => state.value.run)
const selectedConclusion = computed(() => aiResearch.aiRunConclusion(state.value.run))
const selectedCost = computed(() => aiResearch.aiRunCost(state.value.run))
const permissionItems = Object.freeze([
  ['订单', 'orders'],
  ['实盘', 'live'],
  ['策略启用', 'strategyActivation'],
  ['AI 覆盖', 'aiOverride'],
])

function stopController() {
  controllerToken = null
  controller?.stop()
  controller = null
}

function createController() {
  const token = {}
  controllerToken = token
  return aiResearch.createAiAutonomousController({
    client,
    onState(next) {
      if (controllerToken === token) state.value = next
    },
  })
}

function restartController() {
  stopController()
  state.value = aiResearch.initialAiAutonomousState()
  controller = createController()
  controller.start(props.initialRunId)
}

function refreshNow() {
  void controller?.refresh()
}

async function runNow() {
  if (!controller || !canSubmit.value) return
  const result = await controller.runOnce()
  if (result?.accepted && result.run?.runId) emit('run-selected', result.run.runId)
}

function openRun(run) {
  if (!controller || !run?.runId) return
  void controller.selectRun(run.runId)
  emit('run-selected', run.runId)
}

onMounted(() => {
  mounted = true
  controller.start(props.initialRunId)
})

onBeforeUnmount(() => {
  mounted = false
  stopController()
})

watch(
  () => authSession.value.user?.accountId,
  (next, previous) => {
    if (mounted && next !== previous) restartController()
  },
)

watch(
  () => props.initialRunId,
  (next, previous) => {
    if (!mounted || next === previous || !next) return
    if (aiResearch.isSafeAiResearchId(next)) void controller?.selectRun(next)
  },
)

controller = createController()
</script>

<template>
  <section class="autonomous" aria-labelledby="ai-autonomous-title">
    <header class="autonomous-head">
      <div>
        <p class="eyebrow">31 · Java 唯一调度</p>
        <h2 id="ai-autonomous-title">AI 自主研究轮次</h2>
      </div>
      <div class="actions">
        <span class="automatic-badge">服务器自动编排 · 无需手动启动</span>
      </div>
    </header>

    <p class="boundary">
      Java 负责唯一调度与预算准入，Python 只处理已校验的结构化提案和研究数据。
      关闭 AI 或研究调度不会停止原有订单管理与风险保护；本页最高只记录研究候选，不授予交易权限。
    </p>

    <p v-if="state.error" class="message error" role="alert">{{ state.error }}</p>
    <p v-if="state.notice" class="message notice" role="status">{{ state.notice }}</p>
    <p v-if="state.stale" class="message warning" role="status">当前显示的是最近一次有效结果，本轮刷新未全部成功。</p>

    <div v-if="state.loading && !state.status" class="empty" role="status">正在读取服务器调度状态和轮次…</div>
    <div v-else-if="!state.status" class="empty" role="alert">
      尚未取得有效的服务状态，不能判断 AI 调度或预算是否可用。
    </div>

    <template v-else>
      <p v-if="statusMessage" class="message status" role="status">{{ statusMessage }}</p>

      <div class="status-grid">
        <article>
          <span>AI 自主研究</span>
          <strong :class="state.status.enabled ? 'good' : 'muted'">
            {{ state.status.enabled ? '已启用' : '已禁用' }}
          </strong>
          <small>{{ state.status.reason || '服务端开关决定是否允许提出新提案' }}</small>
        </article>
        <article>
          <span>服务器自动调度</span>
          <strong :class="state.status.scheduleEnabled ? 'good' : 'muted'">
            {{ state.status.scheduleEnabled ? '已开启' : '已关闭' }}
          </strong>
          <small v-if="state.status.scheduleIntervalMinutes">
            每 {{ state.status.scheduleIntervalMinutes }} 分钟检查一次
          </small>
          <small v-else>未提供调度间隔</small>
        </article>
        <article>
          <span>今日 AI 预算</span>
          <strong :class="aiResearch.aiBudgetBlocked(state.status) ? 'danger' : 'good'">
            {{ aiResearch.aiBudgetBlocked(state.status) ? '已阻塞' : '可用' }}
          </strong>
          <small>
            上限 {{ aiResearch.formatAiUsd(state.status.budget.dailyLimitUsd) }} ·
            已用 {{ aiResearch.formatAiUsd(state.status.budget.spentTodayUsd) }} ·
            剩余 {{ aiResearch.formatAiUsd(state.status.budget.remainingUsd) }}
          </small>
          <small>单轮上限 {{ aiResearch.formatAiUsd(state.status.maxCostPerRunUsd) }}</small>
        </article>
        <article>
          <span>上游配置</span>
          <strong :class="state.status.providerConfigured ? 'good' : 'danger'">
            {{ state.status.providerConfigured ? '供应商已配置' : '供应商缺失' }}
          </strong>
          <small>
            规则校验器 {{ state.status.validatorConfigured ? '已配置' : '缺失' }} ·
            23–27 执行器 {{ state.status.researchJobsConfigured ? '已配置' : '缺失' }}
          </small>
        </article>
      </div>

      <div class="status-strip">
        <div>
          <span>上次运行</span>
          <b>{{ aiResearch.formatAiTime(state.status.lastRunAt) }}</b>
        </div>
        <div>
          <span>下次自动运行</span>
          <b>{{ aiResearch.formatAiTime(state.status.nextRunAt) }}</b>
        </div>
        <div>
          <span>活动轮次</span>
          <b>{{ state.status.activeRunId || '无' }}</b>
        </div>
        <div class="permissions">
          <span>权限边界（固定关闭）</span>
          <b v-for="[label, key] in permissionItems" :key="key">
            {{ label }} {{ state.status.permissions[key] ? '是' : '否' }}
          </b>
        </div>
      </div>

      <div class="workspace">
        <aside class="runs" aria-label="自主研究轮次列表">
          <div class="section-title">
            <h3>最近轮次</h3>
            <span>{{ state.total }} 条</span>
          </div>
          <div v-if="state.runs.length === 0" class="empty compact">
            尚无自主研究轮次。启用且上游就绪后，可由服务器定时调度或手动发起一轮。
          </div>
          <button
            v-for="item in state.runs"
            :key="item.runId"
            type="button"
            class="run-row"
            :aria-pressed="state.selectedRunId === item.runId"
            @click="openRun(item)"
          >
            <span class="row-top">
              <b>{{ item.proposal.title || item.proposal.proposalId || item.runId }}</b>
              <em :class="aiResearch.aiStatusTone(item.status)">
                {{ aiResearch.aiRunStatusLabel(item.status) }}
              </em>
            </span>
            <span class="run-id">{{ item.runId }}</span>
            <span class="row-meta">
              {{ aiResearch.formatAiTime(item.createdAt) }} ·
              费用 {{ aiResearch.formatAiUsd(aiResearch.aiRunCost(item)) }} ·
              {{ item.tasks.length }} 个子任务
            </span>
          </button>
        </aside>

        <article class="detail" aria-live="polite">
          <div v-if="!selectedRun" class="empty detail-empty">
            从左侧选择一轮，查看提案、规则校验、父子任务、资源消耗和最终取舍。
          </div>
          <template v-else>
            <header class="detail-head">
              <div>
                <p class="eyebrow">轮次详情</p>
                <h3>{{ selectedRun.runId }}</h3>
              </div>
              <em :class="aiResearch.aiStatusTone(selectedRun.status)">
                {{ aiResearch.aiRunStatusLabel(selectedRun.status) }}
              </em>
            </header>

            <dl class="identity">
              <div><dt>根任务号</dt><dd>{{ selectedRun.rootTaskId || selectedRun.runId }}</dd></div>
              <div><dt>父任务号</dt><dd>{{ selectedRun.parentTaskId || '无（根轮次）' }}</dd></div>
              <div><dt>请求编号</dt><dd>{{ selectedRun.requestId || '未记录' }}</dd></div>
              <div><dt>创建 / 完成</dt><dd>{{ aiResearch.formatAiTime(selectedRun.createdAt) }} / {{ aiResearch.formatAiTime(selectedRun.completedAt) }}</dd></div>
            </dl>

            <section
              v-if="selectedConclusion"
              class="decision"
              :class="aiResearch.aiStatusTone(selectedConclusion.outcome)"
              aria-label="轮次结论"
            >
              <span>最终取舍</span>
              <strong>{{ aiResearch.aiDecisionLabel(selectedConclusion.outcome) }}</strong>
              <p v-if="selectedConclusion.summary">{{ selectedConclusion.summary }}</p>
              <ul v-if="selectedConclusion.reasons.length">
                <li v-for="reason in selectedConclusion.reasons" :key="reason">{{ reason }}</li>
              </ul>
            </section>

            <section class="block">
              <h4>结构化提案</h4>
              <h5>{{ selectedRun.proposal.title || '未提供标题' }}</h5>
              <p v-if="selectedRun.proposal.hypothesis" class="prose">{{ selectedRun.proposal.hypothesis }}</p>
              <p v-if="selectedRun.proposal.mechanism" class="prose">{{ selectedRun.proposal.mechanism }}</p>
              <dl class="facts">
                <div><dt>提案号</dt><dd>{{ selectedRun.proposal.proposalId || '未记录' }}</dd></div>
                <div><dt>内容摘要</dt><dd class="digest">{{ selectedRun.proposal.proposalHash || '未记录' }}</dd></div>
                <div><dt>标的 / 周期 / 方向</dt><dd>{{ selectedRun.proposal.symbols.join('、') || '未记录' }} / {{ selectedRun.proposal.timeframe || '未记录' }} / {{ selectedRun.proposal.direction || '未记录' }}</dd></div>
                <div><dt>模型来源</dt><dd>{{ selectedRun.proposal.source?.provider || '未记录' }} / {{ selectedRun.proposal.source?.model || '未记录' }}</dd></div>
              </dl>
            </section>

            <section class="block">
              <h4>规则与准入校验</h4>
              <p>
                状态：
                <b :class="aiResearch.aiStatusTone(selectedRun.ruleCheck?.status || selectedRun.proposal.ruleStatus)">
                  {{ selectedRun.ruleCheck?.status || selectedRun.proposal.ruleStatus || '未记录' }}
                </b>
              </p>
              <p v-if="selectedRun.rejectionReasons.length" class="reason-label">拒绝原因</p>
              <ul v-if="selectedRun.rejectionReasons.length" class="reasons">
                <li v-for="reason in selectedRun.rejectionReasons" :key="reason">{{ reason }}</li>
              </ul>
              <p v-else class="muted-copy">未记录规则拒绝原因。</p>
            </section>

            <section class="block">
              <div class="section-title">
                <h4>父子任务与 23–27 类型</h4>
                <span>{{ selectedRun.tasks.length }} 个</span>
              </div>
              <p v-if="selectedRun.tasks.length === 0" class="muted-copy">没有子任务；提案可能在准入阶段被拒绝或尚未映射。</p>
              <div v-else class="task-list">
                <article v-for="task in selectedRun.tasks" :key="task.taskId" class="task">
                  <header>
                    <div>
                      <span class="item-number">{{ task.itemNumber }}</span>
                      <b>{{ aiResearch.aiTaskLabel(task.itemNumber) }}</b>
                    </div>
                    <em :class="aiResearch.aiStatusTone(task.status)">
                      {{ aiResearch.aiTaskStatusLabel(task.status) }}
                    </em>
                  </header>
                  <dl class="facts compact">
                    <div><dt>任务号</dt><dd>{{ task.taskId }}</dd></div>
                    <div><dt>父任务号</dt><dd>{{ task.parentTaskId || selectedRun.rootTaskId || selectedRun.runId }}</dd></div>
                    <div><dt>依赖</dt><dd>{{ task.dependsOn.length ? task.dependsOn.join('、') : '无' }}</dd></div>
                    <div><dt>类型标识</dt><dd>{{ task.taskType || '未记录' }}</dd></div>
                    <div><dt>资源 / Token</dt><dd>{{ aiResearch.formatAiNumber(task.resourceUnits) }} / {{ aiResearch.formatAiNumber(task.tokens) }}</dd></div>
                    <div><dt>费用</dt><dd>{{ aiResearch.formatAiUsd(task.costUsd) }}</dd></div>
                    <div><dt>下次查询 / 截止</dt><dd>{{ aiResearch.formatAiTime(task.nextPollAt) }} / {{ aiResearch.formatAiTime(task.deadlineAt) }}</dd></div>
                  </dl>
                  <p v-if="task.admission" class="outcome-line">
                    准入：{{ task.admission.status || (task.admission.allowed ? '允许' : '拒绝') }}
                    <span v-for="reason in task.admission.reasons" :key="reason"> · {{ reason }}</span>
                  </p>
                  <p v-if="task.failureCode" class="outcome-line danger">终止代码：{{ task.failureCode }}</p>
                  <p v-if="task.failureMessage || task.failureReason" class="outcome-line danger">失败原因：{{ task.failureMessage || task.failureReason }}</p>
                  <p v-if="task.eliminationReason" class="outcome-line muted">淘汰原因：{{ task.eliminationReason }}</p>
                  <p v-if="task.candidateConclusion" class="outcome-line good">结论：{{ task.candidateConclusion }}</p>
                </article>
              </div>
            </section>

            <section class="block">
              <h4>轮次资源与模型调用</h4>
              <dl class="facts">
                <div><dt>模型调用号</dt><dd>{{ selectedRun.budget?.modelCallId || '未记录' }}</dd></div>
                <div><dt>费用 / 成本已知</dt><dd>{{ aiResearch.formatAiUsd(selectedCost) }} / {{ selectedRun.budget?.costKnown ? '是' : '否' }}</dd></div>
                <div><dt>预留 / 实际</dt><dd>{{ aiResearch.formatAiUsd(selectedRun.budget?.reservedUsd) }} / {{ aiResearch.formatAiUsd(selectedRun.budget?.actualCostUsd) }}</dd></div>
                <div><dt>输入 / 输出 / 总 Token</dt><dd>{{ aiResearch.formatAiNumber(selectedRun.budget?.usage?.inputTokens) }} / {{ aiResearch.formatAiNumber(selectedRun.budget?.usage?.outputTokens) }} / {{ aiResearch.formatAiNumber(selectedRun.budget?.usage?.totalTokens) }}</dd></div>
              </dl>
            </section>

            <section class="block">
              <h4>事件时间线</h4>
              <p v-if="selectedRun.events.length === 0" class="muted-copy">尚无持久化事件。</p>
              <ol v-else class="timeline">
                <li v-for="event in selectedRun.events" :key="event.sequence">
                  <span class="sequence">#{{ event.sequence }}</span>
                  <div>
                    <header>
                      <b>{{ event.type }}</b>
                      <time :datetime="event.at">{{ aiResearch.formatAiTime(event.at) }}</time>
                    </header>
                    <p v-if="event.message">{{ event.message }}</p>
                    <p v-if="event.payload?.summary">{{ event.payload.summary }}</p>
                    <small v-if="event.taskId || event.payload?.taskId || event.payload?.status || typeof event.payload?.resourceUnits === 'number' || typeof event.payload?.costUsd === 'number'">
                      <template v-if="event.taskId || event.payload?.taskId">任务 {{ event.taskId || event.payload?.taskId }} · </template>
                      <template v-if="event.payload?.status">状态 {{ event.payload.status }} · </template>
                      <template v-if="typeof event.payload?.resourceUnits === 'number'">资源 {{ aiResearch.formatAiNumber(event.payload?.resourceUnits) }} · </template>
                      <template v-if="typeof event.payload?.costUsd === 'number'">费用 {{ aiResearch.formatAiUsd(event.payload?.costUsd) }}</template>
                    </small>
                  </div>
                </li>
              </ol>
            </section>
          </template>
        </article>
      </div>
    </template>
  </section>
</template>

<style scoped>
.autonomous {
  display: grid;
  gap: 14px;
  min-width: 0;
  padding: 20px;
  border: 1px solid var(--line);
  border-radius: 8px;
  background: var(--surface);
  font-variant-numeric: tabular-nums;
}
.autonomous-head,
.detail-head,
.section-title,
.task header,
.timeline header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.autonomous h2,
.autonomous h3,
.autonomous h4,
.autonomous h5,
.autonomous p {
  margin: 0;
}
.autonomous h2 { font-size: 18px; }
.autonomous h3 { font-size: 16px; }
.autonomous h4 { font-size: 14px; }
.autonomous h5 { font-size: 14px; margin: 8px 0 4px; overflow-wrap: anywhere; }
.eyebrow {
  color: var(--accent);
  font-size: 11px;
  font-weight: 700;
  letter-spacing: .06em;
  text-transform: uppercase;
}
.actions { display: flex; flex-wrap: wrap; gap: 8px; }
.automatic-badge { padding: 8px 11px; border: 1px solid var(--line); border-radius: 5px; color: var(--muted); font-size: 12px; }
.autonomous button {
  border: 1px solid var(--line);
  border-radius: 6px;
  background: var(--paper);
  color: var(--ink);
  cursor: pointer;
  font: inherit;
  font-size: 12px;
  padding: 8px 12px;
}
.autonomous button.primary {
  border-color: var(--accent);
  background: var(--accent);
  color: white;
}
.autonomous button:disabled { cursor: not-allowed; opacity: .5; }
.boundary,
.message,
.empty,
.muted-copy {
  color: var(--muted);
  font-size: 12px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}
.boundary { padding: 10px 12px; border-left: 3px solid var(--accent); background: var(--paper); }
.message,
.empty {
  padding: 10px 12px;
  border-radius: 6px;
  background: var(--paper);
}
.message.error { border-left: 3px solid var(--red); color: var(--red); }
.message.notice { border-left: 3px solid var(--accent); }
.message.warning { border-left: 3px solid #b7791f; }
.message.status { border-left: 3px solid var(--line-strong); }
.empty.compact { padding: 12px 4px; background: transparent; }
.empty.detail-empty { min-height: 180px; display: grid; place-items: center; text-align: center; }
.status-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.status-grid article,
.status-strip > div,
.decision,
.block,
.detail,
.runs {
  min-width: 0;
  border: 1px solid var(--line);
  border-radius: 7px;
  background: var(--paper);
}
.status-grid article { display: grid; gap: 4px; padding: 11px; }
.status-grid span,
.status-grid small,
.status-strip span,
.status-strip b,
dt,
small,
time { color: var(--muted); font-size: 11px; }
.status-grid strong { font-size: 16px; }
.status-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}
.status-strip > div { display: grid; gap: 3px; padding: 9px 10px; }
.status-strip b { color: var(--ink); font: 600 12px var(--mono); overflow-wrap: anywhere; }
.permissions b { display: inline-block; margin-right: 8px; }
.workspace {
  display: grid;
  grid-template-columns: minmax(230px, .72fr) minmax(0, 1.8fr);
  gap: 12px;
  align-items: start;
}
.runs { padding: 10px; }
.section-title { margin-bottom: 8px; }
.section-title span { color: var(--muted); font-size: 11px; }
.run-row {
  display: grid;
  gap: 4px;
  width: 100%;
  margin-top: 6px;
  padding: 9px;
  text-align: left;
}
.run-row[aria-pressed="true"] { border-color: var(--accent); background: var(--accent-soft); }
.row-top { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; }
.row-top b { overflow-wrap: anywhere; }
.run-row em,
.detail-head em,
.task em {
  flex: none;
  border-radius: 999px;
  padding: 2px 7px;
  font-size: 10px;
  font-style: normal;
  font-weight: 700;
}
.run-id { color: var(--muted); font: 10px var(--mono); overflow-wrap: anywhere; }
.row-meta { color: var(--muted); font-size: 11px; line-height: 1.5; }
.detail { padding: 14px; }
.detail-head h3 { font-family: var(--mono); font-size: 14px; overflow-wrap: anywhere; }
.identity,
.facts {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 8px;
  margin: 12px 0 0;
}
.identity > div,
.facts > div {
  min-width: 0;
  padding: 8px;
  border-radius: 5px;
  background: var(--surface);
}
dt { margin: 0 0 2px; }
dd { margin: 0; font: 12px var(--mono); overflow-wrap: anywhere; }
.facts.compact { grid-template-columns: repeat(3, minmax(0, 1fr)); margin-top: 8px; }
.decision {
  display: grid;
  gap: 4px;
  margin-top: 12px;
  padding: 11px;
  border-left-width: 4px;
}
.decision > span { color: var(--muted); font-size: 11px; }
.decision strong { font-size: 15px; }
.decision p,
.decision li,
.reasons li,
.outcome-line,
.prose,
.timeline p {
  font-size: 12px;
  line-height: 1.65;
  overflow-wrap: anywhere;
}
.decision ul,
.reasons { margin: 5px 0 0; padding-left: 20px; }
.reason-label { color: var(--muted); }
.block { margin-top: 10px; padding: 12px; }
.block > p { margin-top: 6px; font-size: 12px; overflow-wrap: anywhere; }
.prose { white-space: pre-wrap; }
.digest { font-size: 10px; }
.task-list { display: grid; gap: 8px; }
.task { padding: 10px; border: 1px solid var(--line); border-radius: 6px; background: var(--surface); }
.task header > div { display: flex; align-items: center; gap: 7px; }
.item-number {
  display: inline-grid;
  place-items: center;
  width: 24px;
  height: 24px;
  border-radius: 5px;
  background: var(--accent-soft);
  color: var(--accent);
  font: 700 11px var(--mono);
}
.outcome-line { margin-top: 6px; }
.timeline { display: grid; gap: 8px; margin: 8px 0 0; padding: 0; list-style: none; }
.timeline li { display: grid; grid-template-columns: 42px minmax(0, 1fr); gap: 8px; }
.timeline .sequence { color: var(--muted); font: 10px var(--mono); }
.timeline header { justify-content: flex-start; }
.timeline header b { font-size: 12px; overflow-wrap: anywhere; }
.timeline time { margin-left: auto; white-space: nowrap; }
.good { color: var(--green); }
.danger { color: var(--red); }
.active { color: var(--accent); }
.muted,
.neutral { color: var(--muted); }
.decision.good { border-left-color: var(--green); }
.decision.danger { border-left-color: var(--red); }
.decision.active { border-left-color: var(--accent); }
.decision.muted { border-left-color: var(--muted); }
@media (max-width: 900px) {
  .status-grid,
  .status-strip { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .workspace { grid-template-columns: minmax(0, 1fr); }
  .facts.compact { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
@media (max-width: 560px) {
  .autonomous { padding: 12px; }
  .autonomous-head,
  .detail-head { align-items: flex-start; flex-direction: column; }
  .status-grid,
  .status-strip,
  .identity,
  .facts,
  .facts.compact { grid-template-columns: minmax(0, 1fr); }
  .actions { width: 100%; }
  .actions button { flex: 1; }
}
</style>
