<script setup>
import { computed, onBeforeUnmount, onMounted, ref, shallowRef } from 'vue'
import api from '../utils/api'
import { boolean, finite, iso, text, validRoundSevenReport } from '../../config/roundSeven.js'

const props = defineProps({ offlineReport: Object })
const embedded = props.offlineReport !== undefined
const latest = shallowRef(null)
const loading = ref(false)
const error = ref('')

const report = computed(() => {
  const value = embedded ? props.offlineReport : latest.value
  return validRoundSevenReport(value) ? value : null
})
const q = computed(() => report.value?.q71Migration ?? null)

const timeFormatter = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hour12: false,
})
const timestamp = value => finite(value) && value > 0 && Number.isFinite(new Date(value).getTime())
const clock = value => {
  if (timestamp(value)) return timeFormatter.format(new Date(value))
  if (iso(value)) return timeFormatter.format(new Date(value))
  return '—'
}
const duration = ms => !finite(ms) || ms < 0 ? '—'
  : ms >= 3_600_000 ? `${(ms / 3_600_000).toFixed(2)} 小时`
    : ms >= 60_000 ? `${(ms / 60_000).toFixed(1)} 分钟`
      : `${(ms / 1000).toFixed(1)} 秒`
const boolName = (value, yes = '是', no = '否') => value ? yes : no
const statusName = value => ({
  UNKNOWN: '未知 / 未核验', NOT_EXECUTED: '未执行', blocking: '阻断',
  HOLD_MANUAL_REVIEW: '暂停并人工复核', PLANNED: '仅离线规划',
  ALREADY_COMPLETE: '已完成且幂等', MANUAL_REVIEW: '人工复核', HALTED: '已中止',
  archived: '已归档', research_only: '仅研究只读', integrated_readonly: '已融合为只读',
  read: '只读', read_only: '只读', write: '写入阶段',
}[value] ?? value)
const phaseName = value => ({
  preflight: '只读预检',
  verifyNewShadow: '验证新统一影子账户',
  verifyGates: '核验四道迁移门禁',
  stopOldWriters: '停止全部旧写入者',
  freezeArchives: '冻结完整历史归档',
  verifyArchive: '校验归档清单与哈希',
  applyDispositions: '应用八项处置',
  enableReadOnlyGuard: '启用归档只读守卫',
}[value] ?? value)
const gateName = value => ({
  deployment: '部署验证', dataIntegrity: '数据完整性',
  riskControl: '风险控制', ledgerConsistency: '账本一致性',
}[value] ?? value)
const unitName = value => ({
  'btc-volatility-control': 'BTC 波动率控制',
  'btc-eth-dual-volatility-control': 'BTC/ETH 双币波动率控制',
  'trend-risk-control': '趋势风险控制',
  'trend-low-turnover-control': '趋势低换手控制',
  'dual-asset-equal-weight-benchmark': '双币等权基准',
  'funding-28d-long-short': '28 天资金费率多空',
  'funding-7d-long-short': '7 天资金费率多空',
  'old-4h-price-action-shadow': '旧 4H 价格行为影子计划',
}[value] ?? value)
const dispositionName = value => ({
  stop_independent_archive_history: '停止独立运行，归档历史',
  research_benchmark: '转为研究对照',
  research_factor_benchmark: '转为研究因子与对照',
  primary_research_factor: '转为重点研究因子',
  integrate_into_unified_decision: '融入统一决策',
}[value] ?? value)
const archiveKindName = value => ({
  account: '旧账户', plan: '旧计划', monitor_snapshot: '监控快照', metadata: '归档元数据',
}[value] ?? value)
const gateKey = value => value.toLowerCase()

const permissionEntries = computed(() => report.value
  ? Object.entries(report.value.permissions) : [])
const gateCards = computed(() => q.value
  ? q.value.fourGates.required.map(gate => {
    const receipt = q.value.fourGates.fixtureReceipts[gate]
    return {
      gate,
      label: gateName(gate),
      currentStatus: q.value.fourGates.currentStatus[gate],
      receipt,
      blocker: report.value.blockers.find(item => item.gate === gate),
      ageMs: report.value.data.asOfMs - receipt.observedAt,
      validityMs: receipt.validUntil - receipt.issuedAt,
      remainingMs: receipt.validUntil - report.value.data.asOfMs,
    }
  }) : [])
const phaseRows = computed(() => q.value
  ? q.value.orderedPhases.map(phase => ({
    ...phase,
    fixture: q.value.fixturePlan.plan.find(item => item.phase === phase.phase),
  })) : [])
const writerRows = computed(() => q.value
  ? q.value.stopOldWriters.plannedWriters.map(planned => ({
    ...planned,
    runtime: q.value.legacyRuntimeFixture.find(item => item.unitId === planned.unitId),
  })) : [])
const archiveRows = computed(() => report.value
  ? report.value.data.expectedArchiveEntries.map(entry => ({
    ...entry,
    fixtureMatched: q.value.archiveManifest.fixtureIntegrityValid &&
      q.value.archiveManifest.fixtureManifestDigest === q.value.archiveManifest.fixtureObservedDigest,
    currentStatus: q.value.archiveManifest.currentArchiveVerified === null ? 'UNKNOWN' : 'VERIFIED',
  })) : [])
const dispositionRows = computed(() => q.value
  ? q.value.dispositions.map(item => ({
    ...item,
    record: q.value.fixtureDispositionRecords.find(record => record.unitId === item.unitId),
  })) : [])
const extraBlockers = computed(() => report.value
  ? report.value.blockers.filter(item => !q.value.fourGates.required.includes(item.gate)) : [])

const controller = new AbortController()
async function refresh() {
  if (embedded || loading.value) return
  loading.value = true
  error.value = ''
  try {
    const { data } = await api.get('/quant/research/round-seven', {
      signal: controller.signal, timeout: 12000,
    })
    if (controller.signal.aborted) return
    if (!validRoundSevenReport(data)) throw new Error()
    latest.value = data
  } catch (err) {
    if (controller.signal.aborted) return
    latest.value = null
    const status = err.response?.status
    error.value = [401, 403].includes(status) ? '当前账户无权查看第七轮迁移证据报告。' :
      [404, 503].includes(status) ? '第七轮迁移证据报告暂不可用，请检查本机报告与登录服务。' :
        '第七轮迁移证据读取失败或严格校验未通过。'
  } finally {
    loading.value = false
  }
}
onMounted(() => { if (!embedded) refresh() })
onBeforeUnmount(() => controller.abort())
</script>

<template>
  <section class="round-seven" aria-label="V12 第七轮旧账户迁移与收尾">
    <header>
      <h2>旧账户迁移与收尾 <small>V12 · 第七轮</small></h2>
      <span class="badge">本地离线 · 0 迁移执行 · 0 归档修改</span>
      <small v-if="report" class="stamp">报告时点 {{ clock(report.data.asOfMs) }} 北京时间</small>
      <button v-if="!embedded" type="button" class="outline-action" :disabled="loading" @click="refresh">
        {{ loading ? '读取中…' : '重新读取' }}
      </button>
    </header>

    <p v-if="error || (embedded && !report)" role="alert" class="panel block loss">
      {{ error || '此离线报告未通过第七轮严格校验，无法展示。' }}
    </p>
    <p v-else-if="loading && !report" role="status" class="panel block">正在读取第七轮迁移证据报告…</p>

    <template v-if="report">
      <section class="console" aria-label="第七轮结论总览">
        <div class="console-lead">
          <small>迁移生产决策</small>
          <strong>HOLD</strong>
          <span>{{ q.productionDecision }} · productionMigrationVerified = {{ report.summary.productionMigrationVerified }}</span>
        </div>
        <div class="console-decision">
          <span class="q">SUMMARY · {{ report.schemaVersion }}</span>
          <h3>{{ report.summary.decision }}</h3>
          <p>四道门禁、归档清单、唯一影子写入和完成回执均为离线夹具或历史证据。当前服务器状态保持 UNKNOWN，不执行停止旧写入、冻结归档或重新迁移。</p>
        </div>
        <dl class="console-metrics">
          <div><dt>当前有效门禁</dt><dd class="warn-text">{{ report.summary.currentServerGateCount }} / {{ report.summary.gateCount }}</dd></div>
          <div><dt>夹具场景通过</dt><dd>{{ report.summary.fixtureScenariosPassed }} / {{ report.summary.fixtureScenarios }}</dd></div>
          <div><dt>阶段 / 生产已执行</dt><dd>{{ report.summary.phaseCount }} / 0</dd></div>
          <div><dt>预期归档身份</dt><dd>{{ report.summary.expectedArchiveEntryCount }}</dd></div>
          <div><dt>阻断项</dt><dd>{{ report.summary.blockerCount }}</dd></div>
          <div><dt>当前服务器核验</dt><dd class="warn-text">{{ report.serverVerification.status }}</dd></div>
        </dl>
        <p class="console-foot">
          <span>ID {{ report.id }}</span><span>schema {{ report.schemaVersion }}</span>
          <span>mode {{ report.mode }}</span><span>permissions 全部 false</span>
          <span>productionAcceptance {{ report.productionAcceptance }}</span>
        </p>
      </section>

      <section class="boundary-banner" role="note" aria-label="历史证据与当前服务器边界">
        <div><span class="flag">READ ONLY</span><strong>历史 / 夹具可审查 · 当前服务器迁移 UNKNOWN</strong></div>
        <p>页面只读，无重新迁移、停止旧写入、修改归档或执行阶段按钮。四单项当前回执均缺失，L3 当前服务器证据为 0。</p>
        <div class="boundary-grid">
          <span v-for="[key, value] in permissionEntries" :key="key">{{ key }} = {{ value }}</span>
          <span>serverVerification.verified = {{ report.serverVerification.verified }}</span>
          <span>serverVerification.current = {{ report.serverVerification.current ?? 'UNKNOWN' }}</span>
          <span>migrationActionsExecuted = {{ report.summary.migrationActionsExecuted }}</span>
          <span>archiveMutations = {{ report.summary.archiveMutations }}</span>
          <span>L3 SERVER CURRENT = 0</span>
          <span>supportsServerAcceptance = false × {{ report.evidenceRegistry.length }}</span>
        </div>
      </section>

      <nav class="qnav" aria-label="第七轮 Q71 章节">
        <a href="#gates">四道门禁</a><a href="#phases">迁移阶段</a><a href="#writers">旧写入停止</a>
        <a href="#shadow">唯一影子</a><a href="#archive">归档清单</a>
        <a href="#dispositions">八项处置</a><a href="#receipts">回执与守卫</a><a href="#evidence">证据边界</a>
      </nav>

      <section id="gates" class="panel block" aria-label="Q71 四道切换门禁">
        <div class="section-head">
          <div><span class="q">Q71 · FOUR GATES</span><h3>四道切换门禁 · 当前回执缺失，夹具回执新鲜有效</h3></div>
          <span class="status-pill unknown">当前 0 / 4 · 全部 UNKNOWN</span>
        </div>
        <div class="gate-context">
          <span>夹具可信签名者 {{ report.data.fixtureTrustedSignerIds.join(' / ') }}</span>
          <span>预期账户 {{ report.data.fixtureExpectedGateEvidence.accountId }}</span>
          <span>预期环境 {{ report.data.fixtureExpectedGateEvidence.environment }}</span>
          <span>预期账本 {{ report.data.fixtureExpectedGateEvidence.shadowLedgerFingerprint.slice(0, 16) }}…</span>
          <span>预期来源 offline-fixture:&lt;gate&gt;</span>
          <span>签名算法 hmac-sha256 · 仅夹具回执</span>
        </div>
        <div class="gate-grid">
          <article v-for="item in gateCards" :key="item.gate" class="gate-card">
            <div class="card-head">
              <span class="q">{{ item.gate }}</span>
              <span class="tag unknown">{{ item.currentStatus }}</span>
            </div>
            <h4>{{ item.label }}</h4>
            <dl class="kv">
              <dt>当前正式回执</dt><dd><span class="tag bad">未提供</span></dd>
              <dt>当前阻断原因</dt><dd>{{ item.blocker.reason }}</dd>
              <dt>退出条件</dt><dd>{{ item.blocker.exitCriteria }}</dd>
            </dl>
            <div class="fixture-box">
              <strong>FIXTURE ONLY · 不作为当前服务器证据</strong>
              <dl class="kv">
                <dt>审计者 / 来源</dt><dd>{{ item.receipt.auditor }} · {{ item.receipt.source }}</dd>
                <dt>签发 / 观察 / 到期</dt><dd>{{ clock(item.receipt.issuedAt) }} → {{ clock(item.receipt.observedAt) }} → {{ clock(item.receipt.validUntil) }}</dd>
                <dt>观察时效 / 有效期</dt><dd>{{ duration(item.ageMs) }} / {{ duration(item.validityMs) }}（剩余 {{ duration(item.remainingMs) }}）</dd>
                <dt>绑定账户 / 环境</dt><dd>{{ item.receipt.accountId }} · {{ item.receipt.environment }}</dd>
                <dt>账本指纹</dt><dd class="digest">{{ item.receipt.shadowLedgerFingerprint }}</dd>
                <dt>绑定摘要</dt><dd class="digest">{{ item.receipt.bindingDigest }}</dd>
                <dt>签名算法 / 签名</dt><dd class="digest">{{ item.receipt.signingAlgorithm }} · {{ item.receipt.signature }}</dd>
                <dt>来源指纹</dt><dd class="digest">{{ item.receipt.sourceFingerprint }}</dd>
              </dl>
            </div>
          </article>
        </div>
        <div class="blocker-strip">
          <article v-for="blocker in extraBlockers" :key="blocker.id">
            <b>{{ blocker.id }}</b><span class="tag bad">{{ blocker.status }}</span>
            <p>{{ blocker.reason }}</p><small>{{ blocker.exitCriteria }}</small>
          </article>
        </div>
      </section>

      <section id="phases" class="panel block" aria-label="Q71 迁移阶段和状态转换">
        <div class="section-head">
          <div><span class="q">Q71 · TRANSITION</span><h3>迁移阶段与状态转换 · 仅规划，未执行</h3></div>
          <span class="status-pill warning">{{ statusName(q.productionDecision) }} · {{ statusName(q.orderedPhases[0].productionStatus) }}</span>
        </div>
        <div class="metric-grid">
          <article><small>夹具规划允许写入</small><strong>{{ boolName(q.fixturePlan.allowMigrationWrites) }}</strong><span>仅确定性夹具</span></article>
          <article><small>生产执行授权</small><strong>否</strong><span>无执行入口</span></article>
          <article><small>迁移动作</small><strong>0</strong><span>serverCommands = {{ report.summary.serverCommands }}</span></article>
          <article><small>夹具完成动作</small><strong>{{ q.receiptAndGuards.completionFixture.executedActions }}</strong><span>仅离线回执计数</span></article>
          <article><small>夹具上下文摘要</small><strong class="digest">{{ q.fixtureContextDigest.slice(0, 16) }}…</strong><span>fixtureContextDigest</span></article>
        </div>
        <div class="scroll">
          <table>
            <thead><tr><th>顺序</th><th>阶段</th><th>类别</th><th>生产状态</th><th>夹具规划</th><th>夹具执行</th><th>夹具证据上下文</th></tr></thead>
            <tbody><tr v-for="phase in phaseRows" :key="phase.phase">
              <th>{{ phase.order }}</th><td><b>{{ phaseName(phase.phase) }}</b><small>{{ phase.phase }}</small></td>
              <td><span :class="['tag', phase.classification === 'write' ? 'warning' : 'unknown']">{{ statusName(phase.classification) }}</span></td>
              <td><span class="tag bad">{{ statusName(phase.productionStatus) }}</span></td>
              <td>{{ phase.fixture.status }} · {{ statusName(phase.fixture.kind) }}</td>
              <td>{{ boolName(phase.fixture.executed) }}</td>
              <td class="digest">{{ phase.evidenceKind }} · {{ phase.fixtureEvidenceDigest.slice(0, 16) }}…</td>
            </tr></tbody>
          </table>
        </div>
        <details class="fold">
          <summary>查看 {{ report.scenarios.length }} 项离线场景自检</summary>
          <div class="scroll compact-table"><table>
            <thead><tr><th>场景</th><th>期望</th><th>实际</th><th>通过</th><th>阻断原因</th></tr></thead>
            <tbody><tr v-for="scenario in report.scenarios" :key="scenario.key">
              <th>{{ scenario.label }}<small>{{ scenario.key }}</small></th>
              <td>{{ scenario.expected }}</td><td>{{ scenario.actual }}</td>
              <td><span :class="['tag', scenario.passed ? 'ok' : 'bad']">{{ boolName(scenario.passed) }}</span></td>
              <td class="reason-cell">{{ scenario.blockers.join('；') || '无' }}</td>
            </tr></tbody>
          </table></div>
        </details>
      </section>

      <section id="writers" class="panel block" aria-label="Q71 旧写入者停止状态">
        <div class="section-head">
          <div><span class="q">Q71 · OLD WRITERS</span><h3>旧写入者停止顺序与实际状态</h3></div>
          <span class="status-pill unknown">当前状态 {{ q.stopOldWriters.currentStatus }}</span>
        </div>
        <div class="metric-grid">
          <article><small>计划停止旧写入者</small><strong>{{ q.stopOldWriters.plannedWriters.length }}</strong><span>必须先于冻结归档</span></article>
          <article><small>外部执行</small><strong>{{ boolName(q.stopOldWriters.externalExecution) }}</strong><span>无服务器调用</span></article>
          <article><small>当前服务器状态</small><strong>{{ q.stopOldWriters.currentStatus }}</strong><span>未执行停止操作</span></article>
          <article><small>夹具旧写入者</small><strong>0 活跃</strong><span>running=false · writeEnabled=false</span></article>
        </div>
        <div class="scroll">
          <table>
            <thead><tr><th>旧账户 / 计划</th><th>冻结前停止</th><th>切换后允许写</th><th>夹具运行</th><th>夹具状态</th><th>仅归档</th></tr></thead>
            <tbody><tr v-for="item in writerRows" :key="item.unitId">
              <th>{{ unitName(item.unitId) }}<small>{{ item.unitId }}</small></th>
              <td>{{ boolName(item.stopBeforeFreeze) }}</td><td>{{ boolName(item.writeEnabledAfter) }}</td>
              <td><span class="tag unknown">{{ boolName(item.runtime.running) }}</span></td>
              <td>{{ statusName(item.runtime.state) }}</td><td>{{ boolName(item.runtime.archiveOnly) }}</td>
            </tr></tbody>
          </table>
        </div>
      </section>

      <section id="shadow" class="panel block" aria-label="Q71 唯一统一影子账户">
        <div class="section-head">
          <div><span class="q">Q71 · UNIFIED SHADOW</span><h3>只运行唯一 200 USDT 统一影子写入者</h3></div>
          <span class="status-pill unknown">当前写入者数量未知</span>
        </div>
        <div class="two-col">
          <article class="trace-card">
            <h4>当前服务器</h4>
            <dl class="kv">
              <dt>预期账户 / 环境</dt><dd>{{ q.unifiedShadow.expectedAccountId }} · {{ q.unifiedShadow.expectedEnvironment }}</dd>
              <dt>当前活跃写入者</dt><dd><span class="tag unknown">{{ q.unifiedShadow.currentActiveWriterCount ?? 'UNKNOWN' }}</span></dd>
              <dt>当前状态</dt><dd>{{ q.unifiedShadow.currentStatus }}</dd>
              <dt>当前完成回执</dt><dd><span class="tag bad">未提供</span></dd>
            </dl>
          </article>
          <article class="trace-card fixture-box">
            <h4>夹具切换前后状态</h4>
            <dl class="kv">
              <dt>活跃写入者</dt><dd>{{ q.unifiedShadow.fixtureActiveWriterCount }}</dd>
              <dt>切换前完整预检</dt><dd>200 USDT · {{ q.unifiedShadow.fixtureBefore.mode }} · active={{ q.unifiedShadow.fixtureBefore.active }} · writerCount={{ q.unifiedShadow.fixtureBefore.writerCount }}</dd>
              <dt>切换前观察</dt><dd>{{ clock(q.unifiedShadow.fixtureBefore.observedAt) }} · reconciled={{ q.unifiedShadow.fixtureBefore.reconciled }}</dd>
              <dt>账户 / 环境</dt><dd>{{ q.unifiedShadow.fixtureAfter.accountId }} · {{ q.unifiedShadow.fixtureAfter.environment }}</dd>
              <dt>模式 / 写入</dt><dd>{{ q.unifiedShadow.fixtureAfter.mode }} · writeEnabled={{ q.unifiedShadow.fixtureAfter.writeEnabled }}</dd>
              <dt>运行 / 对账</dt><dd>running={{ q.unifiedShadow.fixtureAfter.running }} · reconciled={{ q.unifiedShadow.fixtureAfter.reconciled }}</dd>
              <dt>writerCount</dt><dd>{{ q.unifiedShadow.fixtureAfter.writerCount }}</dd>
              <dt>账本指纹</dt><dd class="digest">{{ q.unifiedShadow.fixtureAfter.ledgerFingerprint }}</dd>
            </dl>
          </article>
        </div>
        <div class="service-grid">
          <article v-for="service in q.archiveServicesFixture" :key="service.serviceId">
            <b>{{ service.serviceId }} · 归档模式</b>
            <span>运行 {{ boolName(service.running) }} · 只读 {{ boolName(service.readOnly) }} · 允许写 {{ boolName(service.writeEnabled) }}</span>
          </article>
        </div>
      </section>

      <section id="archive" class="panel block" aria-label="Q71 归档清单预期与实际差异">
        <div class="section-head">
          <div><span class="q">Q71 · ARCHIVE DIFF</span><h3>预期归档清单与夹具实际差异</h3></div>
          <span class="status-pill unknown">当前归档 {{ q.archiveManifest.currentArchiveStatus }}</span>
        </div>
        <div class="metric-grid">
          <article><small>预期身份</small><strong>{{ q.archiveManifest.expectedIdentityCount }}</strong><span>7 账户 + 1 旧 4H 计划 + 快照 + 元数据</span></article>
          <article><small>旧账户历史</small><strong>{{ q.archiveManifest.fixtureAccountHistoryCount }} × {{ q.archiveManifest.accountHistoryRequiredFields.length }}</strong><span>账户 × 必填历史字段</span></article>
          <article><small>夹具根签名</small><strong>{{ boolName(q.archiveManifest.fixtureRootSigned) }}</strong><span>{{ q.archiveManifest.fixtureRootSigner }}</span></article>
          <article><small>夹具实际差异</small><strong>0</strong><span>fixtureIntegrityValid={{ q.archiveManifest.fixtureIntegrityValid }}</span></article>
          <article><small>当前实际归档</small><strong>UNKNOWN</strong><span>currentArchiveVerified={{ q.archiveManifest.currentArchiveVerified }}</span></article>
          <article><small>监控快照</small><strong>{{ q.archiveManifest.monitorSnapshotEntryId }}</strong><span>纳入统一预期清单</span></article>
        </div>
        <div class="two-col">
          <article class="trace-card">
            <h4>夹具 manifest / observed 摘要</h4>
            <dl class="kv">
              <dt>manifestDigest</dt><dd class="digest">{{ q.archiveManifest.fixtureManifestDigest }}</dd>
              <dt>observedDigest</dt><dd class="digest">{{ q.archiveManifest.fixtureObservedDigest }}</dd>
              <dt>根签名者 / 协议</dt><dd>{{ q.archiveManifest.fixtureRootSigner }} · hmac-sha256</dd>
              <dt>根签名摘要</dt><dd class="digest">{{ q.archiveManifest.fixtureRootSignature }}</dd>
              <dt>冻结 / 观察时间</dt><dd>{{ clock(q.archiveManifest.fixtureFrozenAt) }} → {{ clock(q.archiveManifest.fixtureObservedAt) }}</dd>
              <dt>差异</dt><dd>{{ q.archiveManifest.fixtureManifestDigest === q.archiveManifest.fixtureObservedDigest ? '0（夹具无差异）' : '不一致' }}</dd>
            </dl>
          </article>
          <article class="trace-card fixture-box">
            <h4>分项差异状态</h4>
            <p>夹具逐身份冻结哈希与当前预期一致，缺档、篡改和额外文件由场景自检证明会被拒绝。当前服务器未读取，实际差异保持 UNKNOWN。</p>
          </article>
        </div>
        <div class="scroll">
          <table>
            <thead><tr><th>预期身份</th><th>类别</th><th>相对路径</th><th>夹具实际差异</th><th>当前服务器实际</th></tr></thead>
            <tbody><tr v-for="entry in archiveRows" :key="entry.entryId">
              <th>{{ entry.entryId }}</th><td>{{ archiveKindName(entry.kind) }}</td>
              <td><code>{{ entry.relativePath }}</code></td>
              <td><span :class="['tag', entry.fixtureMatched ? 'ok' : 'bad']">{{ entry.fixtureMatched ? '0 · 一致' : '不一致' }}</span></td>
              <td><span class="tag unknown">{{ entry.currentStatus }}</span></td>
            </tr></tbody>
          </table>
        </div>
      </section>

      <section id="dispositions" class="panel block" aria-label="Q71 八项旧账户处置">
        <div class="section-head">
          <div><span class="q">Q71 · DISPOSITIONS</span><h3>八项旧账户与计划处置 · 严格顺序与唯一映射</h3></div>
          <span class="status-pill unknown">当前服务器未核验 · 夹具 8 / 8</span>
        </div>
        <div class="scroll">
          <table>
            <thead><tr><th>原账户 / 计划</th><th>最终处置</th><th>产物 / 归档类别</th><th>归档路径</th><th>独立运行</th><th>写权限</th><th>保留历史</th><th>夹具回执摘要</th></tr></thead>
            <tbody><tr v-for="item in dispositionRows" :key="item.unitId">
              <th>{{ unitName(item.unitId) }}<small>{{ item.unitId }}</small></th>
              <td class="reason-cell">{{ dispositionName(item.disposition) }}<small>{{ item.disposition }}</small></td>
              <td>{{ item.artifactType }} / {{ item.archiveKind }}</td>
              <td><code>{{ item.relativePath }}</code></td>
              <td><span class="tag unknown">{{ boolName(item.record.independentRunActive) }}</span></td>
              <td>{{ boolName(item.record.writeEnabled) }}</td>
              <td>{{ boolName(item.record.preservedHistory) }}</td>
              <td class="digest">{{ item.record.receiptDigest }}</td>
            </tr></tbody>
          </table>
        </div>
      </section>

      <section id="receipts" class="panel block" aria-label="Q71 完成回执与只读守卫">
        <div class="section-head">
          <div><span class="q">Q71 · RECEIPT & GUARD</span><h3>完成回执、只读守卫与重复迁移幂等</h3></div>
          <span class="status-pill unknown">当前完成回执缺失 · 当前守卫 UNKNOWN</span>
        </div>
        <div class="two-col">
          <article class="trace-card fixture-box">
            <h4>夹具完成回执 · 不可变 ID</h4>
            <dl class="kv">
              <dt>migrationId</dt><dd class="mono">{{ q.receiptAndGuards.completionFixture.migrationId }}</dd>
              <dt>状态 / 环境</dt><dd>{{ q.receiptAndGuards.completionFixture.status }} · {{ q.receiptAndGuards.completionFixture.environment }}</dd>
              <dt>账户</dt><dd>{{ q.receiptAndGuards.completionFixture.accountId }}</dd>
              <dt>开始 / 完成</dt><dd>{{ clock(q.receiptAndGuards.completionFixture.startedAt) }} → {{ clock(q.receiptAndGuards.completionFixture.completedAt) }}</dd>
              <dt>阶段回执</dt><dd>{{ q.receiptAndGuards.completionFixture.phaseReceipts.length }} / 8 按顺序完成</dd>
              <dt>夹具动作数</dt><dd>{{ q.receiptAndGuards.completionFixture.executedActions }}（仅 fixture）</dd>
              <dt>签名者 / 算法</dt><dd>{{ q.receiptAndGuards.completionFixture.signer }} · {{ q.receiptAndGuards.completionFixture.signingAlgorithm }}</dd>
              <dt>完成签名</dt><dd class="digest">{{ q.receiptAndGuards.completionFixture.signature }}</dd>
              <dt>receiptDigest</dt><dd class="digest">{{ q.receiptAndGuards.completionFixture.receiptDigest }}</dd>
              <dt>offlineFixture</dt><dd>{{ boolName(q.receiptAndGuards.completionFixture.offlineFixture) }}</dd>
            </dl>
          </article>
          <article class="trace-card">
            <h4>当前状态与只读守卫</h4>
            <dl class="kv">
              <dt>当前完成回执</dt><dd><span class="tag bad">{{ q.receiptAndGuards.currentCompletionReceipt ?? '未提供' }}</span></dd>
              <dt>当前守卫</dt><dd><span class="tag unknown">{{ q.receiptAndGuards.currentGuardStatus }}</span></dd>
              <dt>夹具守卫健康</dt><dd>{{ boolName(q.receiptAndGuards.guardFixtureHealthy) }}</dd>
              <dt>守卫允许写入</dt><dd>{{ boolName(q.receiptAndGuards.guardFixture.writesAllowed) }}</dd>
              <dt>守卫归档摘要</dt><dd class="digest">{{ q.receiptAndGuards.guardFixture.archiveDigest }}</dd>
              <dt>守卫运行摘要</dt><dd class="digest">{{ q.receiptAndGuards.guardFixture.runtimeDigest }}</dd>
            </dl>
          </article>
        </div>
        <div class="summary-grid">
          <div><small>相同完成回执重放</small><b>{{ q.receiptAndGuards.idempotency.sameCompletedReceipt }}</b></div>
          <div><small>冲突或部分迁移</small><b>{{ q.receiptAndGuards.idempotency.conflictingOrPartialState }}</b></div>
          <div><small>重放允许写入</small><b>{{ boolName(q.receiptAndGuards.idempotency.writesOnReplay) }}</b></div>
          <div><small>阶段顺序夹具</small><b>{{ boolName(q.receiptAndGuards.completionFixtureValid) }}</b></div>
          <div><small>报告不可变 ID</small><b class="digest">{{ report.id }}</b></div>
        </div>
        <p class="local-banner">本页没有一键重新迁移、停止旧写入、冻结归档、修改回执或执行阶段按钮。已完成的迁移不得重做；相同回执只能幂等返回 ALREADY_COMPLETE，冲突或部分状态转人工复核。</p>
      </section>

      <section id="evidence" class="panel block" aria-label="Q71 证据等级与限制">
        <div class="section-head">
          <div><span class="q">EVIDENCE</span><h3>证据等级、历史记录与当前边界</h3></div>
          <span class="status-pill unknown">当前服务器证据 0</span>
        </div>
        <div class="evidence-grid">
          <article v-for="item in report.evidenceRegistry" :key="item.id" class="evidence-card">
            <div class="card-head">
              <b>{{ item.id }}</b>
              <span :class="['tag', item.level === 'L0_MISSING' ? 'unknown' : 'warning']">{{ item.level }}</span>
            </div>
            <dl class="kv">
              <dt>类别</dt><dd>{{ item.kind }}</dd>
              <dt>支持服务器验收</dt><dd>{{ item.supportsServerAcceptance }}</dd>
              <dt v-if="item.paths">源码路径</dt><dd v-if="item.paths"><code>{{ item.paths.join(' · ') }}</code></dd>
              <dt v-if="item.checks !== undefined">夹具检查</dt><dd v-if="item.checks !== undefined">{{ item.checks }} 项 · fixtureOnly={{ item.fixtureOnly }}</dd>
              <dt v-if="item.required">缺少的当前证据</dt><dd v-if="item.required">{{ item.required.join('；') }}</dd>
            </dl>
          </article>
        </div>
        <div class="evidence-grid">
          <article v-for="blocker in report.blockers.slice(4)" :key="blocker.id" class="evidence-card blocker-card">
            <div class="card-head"><b>{{ blocker.id }}</b><span class="tag bad">{{ blocker.status }}</span></div>
            <p>{{ blocker.reason }}</p><small>{{ blocker.exitCriteria }}</small>
          </article>
        </div>
        <details class="fold">
          <summary>限制与不可变归档信息</summary>
          <ul class="gap-list"><li v-for="item in report.limitations" :key="item">{{ item }}</li></ul>
          <p>报告指纹 {{ report.id }} · manifest {{ report.manifest }} · schema {{ report.schemaVersion }}</p>
          <p>数据时点 {{ report.data.asOfUtc }} · 当前服务器核验原因 {{ report.serverVerification.reason }} · 本报告没有连接服务器、数据库、交易所或执行迁移命令。</p>
        </details>
      </section>
    </template>
  </section>
</template>

<style scoped>
.round-seven{display:grid;grid-template-columns:minmax(0,1fr);gap:16px;min-width:0;container-type:inline-size;color:var(--ink);font-size:13px;font-variant-numeric:tabular-nums;overflow-wrap:anywhere}
.round-seven *,.round-seven *::before,.round-seven *::after{box-sizing:border-box;min-width:0}
.round-seven>header,.section-head,.card-head,.qnav{display:flex;align-items:center;flex-wrap:wrap;gap:8px 12px}
.round-seven>header{align-items:center}
h2,h3,h4,p,dl,dd,ul,ol{margin:0}
h2{font-size:20px}h2 small,h3 small,h4 small{color:var(--muted);font-weight:400}
h3{font-size:16px}h4{font-size:14px}
p,small,dt,li{font-size:12px;line-height:1.7;color:var(--muted);font-weight:400}
p{margin-top:6px}.stamp{margin-left:auto}
.badge,.status-pill,.tag{display:inline-block;padding:4px 8px;border-radius:4px;font-weight:600}
.badge{background:var(--accent-soft);color:var(--accent)}
.status-pill{font-size:11px;white-space:nowrap;background:var(--paper);color:var(--muted)}
.status-pill.warn,.status-pill.warning{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}
.status-pill.unknown{background:var(--paper);color:var(--muted);border:1px solid var(--line-strong)}
.block{padding:16px 20px}.section-head{justify-content:space-between;margin-bottom:12px}.section-head>div:first-child{display:grid;gap:2px}.section-head h3{margin:0}
.q{color:var(--accent);font:600 11px/1.4 var(--mono);letter-spacing:.2px}
.outline-action{max-width:100%;height:auto;min-height:38px;white-space:normal;line-height:1.4;text-align:left;overflow-wrap:anywhere}
.console{display:grid;grid-template-columns:minmax(145px,.65fr) minmax(280px,1.45fr) minmax(360px,1.6fr);gap:16px 24px;padding:18px 20px;background:var(--console);border-radius:7px;color:var(--surface);--muted:var(--console-muted)}
.console small,.console p{color:var(--console-muted)}.console-lead,.console-decision{display:grid;align-content:start;gap:4px}
.console-lead strong{font:600 25px/1.15 var(--mono);color:var(--price-display)}.console-lead>span{font-size:12px;color:var(--console-muted)}
.console-decision h3{font-size:16px;line-height:1.45}.console-decision p{margin:0}
.console-metrics{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:9px 16px}.console-metrics>div{padding-left:11px;border-left:1px solid var(--console-rule)}.console-metrics dd{color:var(--surface);font-weight:600}.warn-text{color:var(--warning)}.console .warn-text{color:var(--price-display)}
.console-foot{grid-column:1/-1;display:flex;flex-wrap:wrap;gap:6px 14px;padding-top:10px;margin:0;border-top:1px solid var(--console-rule)}.console-foot span{font:10px/1.5 var(--mono)}
.boundary-banner{display:grid;grid-template-columns:minmax(0,1.2fr) minmax(280px,.8fr);gap:8px 16px;padding:13px 16px;border:1px solid color-mix(in srgb,var(--warning) 35%,var(--line));border-left:4px solid var(--warning);border-radius:7px;background:color-mix(in srgb,var(--warning) 7%,var(--surface))}
.boundary-banner>div:first-child{display:flex;align-items:center;gap:9px}.boundary-banner strong{font-size:14px}.boundary-banner p{margin:0;align-self:center}
.flag{display:inline-grid;place-items:center;min-height:24px;padding:0 8px;border-radius:4px;background:var(--warning);color:white;font:700 10px var(--mono)}
.boundary-grid{grid-column:1/-1;display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:6px}.boundary-grid span{padding:6px 8px;border:1px solid color-mix(in srgb,var(--warning) 22%,var(--line));border-radius:4px;background:var(--surface);color:var(--warning);font:10px/1.55 var(--mono)}
.qnav{position:sticky;top:68px;z-index:2;gap:4px;padding:7px;border:1px solid var(--line);border-radius:6px;background:color-mix(in srgb,var(--surface) 94%,transparent);box-shadow:var(--soft-shadow)}
.qnav a{padding:4px 7px;border-radius:4px;color:var(--muted);font-size:11px;white-space:nowrap}.qnav a:hover{background:var(--accent-soft);color:var(--accent)}
.round-seven>section[id]{scroll-margin-top:126px}
.gate-grid{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px}.gate-card{padding:12px;border:1px solid var(--line);border-top:3px solid var(--warning);border-radius:6px;background:var(--paper)}
.gate-context{display:flex;flex-wrap:wrap;gap:7px;margin-bottom:11px}.gate-context span{padding:6px 8px;border:1px solid var(--line);border-radius:4px;background:var(--paper);color:var(--muted);font:10px/1.5 var(--mono)}
.gate-card h4{margin:5px 0 8px}.fixture-box{margin-top:9px;padding:10px;border:1px dashed color-mix(in srgb,var(--warning) 45%,var(--line));border-radius:5px;background:color-mix(in srgb,var(--warning) 6%,var(--surface))}.fixture-box>strong{display:block;color:var(--warning);font-size:10px}
.blocker-strip{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin-top:11px}.blocker-strip article{padding:10px;border:1px solid var(--line);border-left:3px solid var(--red);border-radius:5px;background:var(--surface)}.blocker-strip article>span{margin-left:7px}
.metric-grid,.summary-grid,.evidence-grid,.service-grid{display:grid;gap:9px;margin:11px 0}.metric-grid{grid-template-columns:repeat(4,minmax(0,1fr))}.summary-grid{grid-template-columns:repeat(5,minmax(0,1fr))}.evidence-grid{grid-template-columns:repeat(3,minmax(0,1fr))}.service-grid{grid-template-columns:repeat(2,minmax(0,1fr))}
.metric-grid article,.summary-grid>div{padding:10px 11px;border-top:3px solid var(--accent);border-radius:6px;background:var(--paper)}.metric-grid article{display:grid;gap:3px}.metric-grid small,.summary-grid small{color:var(--accent);font-weight:600}.metric-grid strong{font-size:15px;overflow-wrap:anywhere}.metric-grid span{color:var(--muted);font-size:11px;line-height:1.55}.summary-grid b{display:block;margin-top:4px;font:600 11px/1.5 var(--mono)}
.two-col{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:12px;align-items:start;margin-top:12px}
.trace-card,.evidence-card{padding:12px;border:1px solid var(--line);border-radius:6px;background:var(--paper)}.trace-card h4{margin-bottom:6px}.evidence-card{border-left:3px solid var(--warning)}.evidence-card.blocker-card{border-left-color:var(--red)}
.service-grid article{display:grid;gap:3px;padding:10px;border:1px solid var(--line);border-radius:5px;background:var(--surface)}.service-grid span{font-size:11px;color:var(--muted)}
.kv{display:grid;grid-template-columns:minmax(110px,.65fr) minmax(0,1.35fr);gap:5px 10px;margin:8px 0}.kv dt{color:var(--muted)}.kv dd{color:var(--ink);text-align:right;overflow-wrap:anywhere}.digest,.mono,code{font:10px/1.55 var(--mono);color:var(--muted);overflow-wrap:anywhere}
.scroll{overflow:auto;max-width:100%;min-width:0;max-height:560px}.compact-table{max-height:360px}
table{width:100%;border-collapse:collapse;font-size:12px;white-space:nowrap;text-align:right}
th,td{padding:8px 7px;border-bottom:1px solid var(--line);vertical-align:top}thead th{position:sticky;top:0;z-index:1;color:var(--muted);background:var(--surface);font-weight:500}th:first-child{text-align:left}tbody th{text-align:left;max-width:250px;white-space:normal}tbody th small{display:block;font-size:10px}
.reason-cell{white-space:normal;min-width:180px;max-width:350px;text-align:left}
.tag{font-size:10px;line-height:1.5}.tag.ok{background:var(--green-soft);color:var(--green)}.tag.bad{background:var(--red-soft);color:var(--red)}.tag.warning{background:color-mix(in srgb,var(--warning) 10%,var(--surface));color:var(--warning)}.tag.unknown{background:var(--paper);color:var(--muted);border:1px solid var(--line-strong)}
.local-banner{padding:10px 12px;margin-top:12px;border-left:3px solid var(--warning);border-radius:0 4px 4px 0;background:color-mix(in srgb,var(--warning) 8%,var(--surface));color:var(--warning)}
.card-head{justify-content:space-between}.fold{margin-top:12px;padding-top:10px;border-top:1px solid var(--line)}.fold summary{cursor:pointer;font-size:13px;font-weight:600}.gap-list{padding-left:19px;margin-top:8px}.gap-list li{margin:4px 0}
@container (max-width:1150px){.console{grid-template-columns:minmax(140px,.6fr) minmax(0,1.4fr)}.console-metrics{grid-column:1/-1}.boundary-grid{grid-template-columns:repeat(3,minmax(0,1fr))}.evidence-grid{grid-template-columns:repeat(2,minmax(0,1fr))}}
@container (max-width:860px){.boundary-banner,.two-col{grid-template-columns:minmax(0,1fr)}.metric-grid,.summary-grid{grid-template-columns:repeat(2,minmax(0,1fr))}.gate-grid{grid-template-columns:minmax(0,1fr)}.blocker-strip{grid-template-columns:minmax(0,1fr)}.qnav{position:static}}
@container (max-width:620px){.stamp{margin-left:0}.console{grid-template-columns:minmax(0,1fr);padding:14px}.boundary-grid,.metric-grid,.summary-grid,.evidence-grid,.service-grid{grid-template-columns:minmax(0,1fr)}.block{padding:13px}.kv{grid-template-columns:minmax(90px,.8fr) minmax(0,1.2fr)}.section-head{align-items:flex-start}.qnav{gap:3px;padding:5px}.qnav a{font-size:10px}}
@media (prefers-reduced-motion:reduce){*{animation:none !important;transition:none !important}}
</style>
