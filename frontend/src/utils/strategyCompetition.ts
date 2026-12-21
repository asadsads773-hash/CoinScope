export const STRATEGY_COMPETITION_TASK_TYPE = 'STRATEGY_COMPETITION'
export const STRATEGY_COMPETITION_PATH = '/quant/research/competitions'
export const STRATEGY_COMPETITION_ALGORITHM = 'v12-strategy-competition-2'

export interface CompetitionReason {
  code: string
  message: string
}

export interface CompetitionCandidate {
  candidateId: string
  templateId: string
  name: string
  candidateVersion: string
  status: 'BENCHMARK' | 'QUALIFIED' | 'REPLAY_RANKED' | 'ELIMINATED'
  rank: number | null
  tied: boolean
  netUsdt: number | null
  stressNetUsdt: number | null
  maxDrawdownPercent: number | null
  closedTradeCount: number | null
  tradingDays: number | null
  benchmarkNetDeltaUsdt: number | null
  benchmarkStressDeltaUsdt: number | null
  eliminationReasons: CompetitionReason[]
  dataComplete: boolean
  registered: boolean
  strategyVersion: string
}

export interface CompetitionResult {
  taskId: string | null
  algorithmVersion: string
  inputDigest: string
  baselineId: string
  champion: string | null
  allEliminated: boolean
  ranking: string[]
  candidates: CompetitionCandidate[]
  capitalAmountUsdt: number
  costBaseBps: number
  costStressBps: number
  stressMultiplier: number
  selectionWindow: 'ORDINARY_REPLAY_COMPARISON' | 'REGISTERED_VALIDATION'
  holdoutUsedForComparison: false
  independentValidationChampion: boolean
  holdoutWindow: { from: string; to: string } | null
  registrationStatus: 'ABSENT' | 'VERIFIED'
  ordinaryReplayOnly: boolean
  noQualifiedStrategy: boolean
  budgetLimited: boolean
  smallCapital: boolean
  budgetAmountUsdt: number
  deployedCapitalUsdt: number
  dataStatus: 'COMPLETE' | 'INCOMPLETE'
  dataBars: number
  dataWarmupBars: number
  dataFundingEvents: number
  dataCandidateCount: number
  dataComputedCount: number
  warnings: string[]
  references: Array<{ taskType: string; taskId: string; verified: boolean }>
  candidateOnly: boolean
}

export interface CompetitionJob {
  jobId: string
  taskType: typeof STRATEGY_COMPETITION_TASK_TYPE
  status: string
  statusLabel: string
  message: string
  inputDigest: string
  algorithmVersion: string
  strategyVersion: string
  strategyTemplateId: string
  startingBudget: number
  createdAt: string
  updatedAt: string | null
  finishedAt: string | null
  error: string | null
  result: CompetitionResult | null
}

export interface CompetitionTypeState {
  jobsEnabled: boolean
  taskType: string
  configured: boolean
  enabled: boolean
  effectiveEnabled: boolean
  reason: string
  updatedBy: string | null
  updatedAt: string | null
}

type UnknownRecord = Record<string, unknown>

const isRecord = (value: unknown): value is UnknownRecord => (
  value !== null && typeof value === 'object' && !Array.isArray(value)
)

const invalid = (message: string): never => {
  throw new Error(message)
}

const requiredText = (value: unknown, field: string): string => (
  typeof value === 'string' && value.trim() !== '' ? value : invalid(`${field} 无效`)
)

const optionalText = (value: unknown, field: string): string | null => {
  if (value === null || value === undefined) return null
  return typeof value === 'string' && value.trim() !== '' ? value : invalid(`${field} 无效`)
}

const finite = (value: unknown, field: string): number => (
  typeof value === 'number' && Number.isFinite(value) ? value : invalid(`${field} 无效`)
)

const integer = (value: unknown, field: string, minimum = 0): number => {
  const number = finite(value, field)
  if (!Number.isInteger(number) || number < minimum) return invalid(`${field} 无效`)
  return number
}

const optionalInteger = (value: unknown, field: string, minimum = 0): number | null => {
  if (value === null || value === undefined) return null
  return integer(value, field, minimum)
}

const instant = (value: unknown, field: string): string => {
  const text = requiredText(value, field)
  if (!Number.isFinite(Date.parse(text))) return invalid(`${field} 无效`)
  return text
}

const optionalInstant = (value: unknown, field: string): string | null => {
  if (value === null || value === undefined) return null
  return instant(value, field)
}

const digest = (value: unknown, field: string): string => {
  const text = requiredText(value, field)
  if (!/^[0-9a-f]{64}$/.test(text)) return invalid(`${field} 必须为小写 SHA-256`)
  return text
}

const reasons = (value: unknown, field: string): CompetitionReason[] => {
  if (!Array.isArray(value)) return invalid(`${field} 无效`)
  return value.map((item, index) => {
    if (!isRecord(item)) return invalid(`${field}[${index}] 无效`)
    return {
      code: requiredText(item.code, `${field}[${index}].code`),
      message: requiredText(item.message, `${field}[${index}].message`),
    }
  })
}

function candidate(value: unknown, index: number): CompetitionCandidate {
  if (!isRecord(value)) return invalid(`candidates[${index}] 无效`)
  const status = value.status
  if (status !== 'BENCHMARK' && status !== 'QUALIFIED'
      && status !== 'REPLAY_RANKED' && status !== 'ELIMINATED') {
    return invalid(`candidates[${index}].status 无效`)
  }
  const metrics = value.metrics
  let netUsdt: number | null = null
  let stressNetUsdt: number | null = null
  let maxDrawdownPercent: number | null = null
  let closedTradeCount: number | null = null
  let tradingDays: number | null = null
  if (metrics !== null && metrics !== undefined) {
    if (!isRecord(metrics)) return invalid(`candidates[${index}].metrics 无效`)
    netUsdt = finite(metrics.netUsdt, `candidates[${index}].metrics.netUsdt`)
    stressNetUsdt = finite(metrics.stressNetUsdt, `candidates[${index}].metrics.stressNetUsdt`)
    maxDrawdownPercent = finite(metrics.maxDrawdownPercent, `candidates[${index}].metrics.maxDrawdownPercent`)
    closedTradeCount = integer(metrics.closedTradeCount, `candidates[${index}].metrics.closedTradeCount`)
    tradingDays = finite(metrics.tradingDays, `candidates[${index}].metrics.tradingDays`)
  }
  if ((status === 'BENCHMARK' || status === 'QUALIFIED') && metrics == null) {
    return invalid(`candidates[${index}] 缺少完整指标`)
  }
  const delta = value.benchmarkDelta
  let benchmarkNetDeltaUsdt: number | null = null
  let benchmarkStressDeltaUsdt: number | null = null
  if (delta !== null && delta !== undefined) {
    if (!isRecord(delta)) return invalid(`candidates[${index}].benchmarkDelta 无效`)
    benchmarkNetDeltaUsdt = finite(delta.netUsdt, `candidates[${index}].benchmarkDelta.netUsdt`)
    benchmarkStressDeltaUsdt = finite(delta.stressNetUsdt, `candidates[${index}].benchmarkDelta.stressNetUsdt`)
  }
  const rank = optionalInteger(value.rank, `candidates[${index}].rank`, 1)
  if (status === 'BENCHMARK' && rank !== null) return invalid('基准候选不得参与排名')
  if (status === 'QUALIFIED' && rank === null) return invalid('合格候选缺少排名')
  return {
    candidateId: requiredText(value.candidateId, `candidates[${index}].candidateId`),
    templateId: requiredText(value.templateId, `candidates[${index}].templateId`),
    name: requiredText(value.name, `candidates[${index}].name`),
    candidateVersion: requiredText(value.candidateVersion, `candidates[${index}].candidateVersion`),
    status,
    rank,
    tied: value.tied === true,
    netUsdt,
    stressNetUsdt,
    maxDrawdownPercent,
    closedTradeCount,
    tradingDays,
    benchmarkNetDeltaUsdt,
    benchmarkStressDeltaUsdt,
    eliminationReasons: reasons(value.eliminationReasons, `candidates[${index}].eliminationReasons`),
    dataComplete: value.dataComplete === true,
    registered: value.registered === true,
    strategyVersion: requiredText(value.strategyVersion, `candidates[${index}].strategyVersion`),
  }
}

export function parseCompetitionResult(value: unknown): CompetitionResult {
  if (!isRecord(value)) return invalid('策略竞争结果无效')
  if (value.taskType !== STRATEGY_COMPETITION_TASK_TYPE) return invalid('策略竞争任务类型无效')
  if (value.executionMode !== 'research' || value.promotion !== false
      || value.strategyStarted !== false || value.ordersSubmitted !== 0
      || value.paperFillsConfirmedByExchange !== false) {
    return invalid('策略竞争结果越过了只读研究边界')
  }
  const capital = value.capital
  const selection = value.selection
  const integrity = value.dataIntegrity
  if (!isRecord(capital) || !isRecord(selection) || !isRecord(integrity)) {
    return invalid('策略竞争缺少资金、选拔或数据完整性信息')
  }
  if (capital.merged !== false || capital.scope !== 'PER_CANDIDATE_INDEPENDENT') {
    return invalid('策略竞争不得合并独立回测本金')
  }
  if ((selection.window !== 'ORDINARY_REPLAY_COMPARISON' && selection.window !== 'REGISTERED_VALIDATION')
      || selection.holdoutUsedForComparison !== false) {
    return invalid('策略竞争必须标记普通回放或已登记验证，并隔离封存的保留期')
  }
  const registeredMode = selection.window === 'REGISTERED_VALIDATION'
  if ((registeredMode && value.registrationStatus !== 'VERIFIED')
      || (!registeredMode && value.registrationStatus !== 'ABSENT')
      || selection.independentValidationChampion !== (registeredMode && value.champion !== null)) {
    return invalid('策略竞争登记状态与冠军边界不一致')
  }
  if (!Array.isArray(value.candidates) || value.candidates.length < 2) {
    return invalid('策略竞争缺少候选结果')
  }
  const normalizedCandidates = value.candidates.map(candidate)
  const baselineId = requiredText(value.baselineId, 'baselineId')
  if (!normalizedCandidates.some(item => item.candidateId === baselineId && item.status === 'BENCHMARK')) {
    return invalid('策略竞争缺少基准候选')
  }
  if (!Array.isArray(value.ranking)) return invalid('策略竞争缺少排名')
  const ranking = value.ranking.map((item, index) => requiredText(item, `ranking[${index}]`))
  if (normalizedCandidates.some(item => !item.registered)) {
    return invalid('策略竞争包含未登记候选')
  }
  const challengers = normalizedCandidates.filter(item => item.candidateId !== baselineId)
  const challengerIds = new Set(challengers.map(item => item.candidateId))
  if (ranking.length !== challengers.length || new Set(ranking).size !== ranking.length
      || ranking.some(item => !challengerIds.has(item))) {
    return invalid('策略竞争排名与候选不一致')
  }
  if (!registeredMode && normalizedCandidates.some(item => item.status === 'QUALIFIED')) {
    return invalid('普通回放比较不得产生合格策略')
  }
  const champion = value.champion === null ? null
    : challengers.find(item => item.candidateId === value.champion && item.status === 'QUALIFIED')?.candidateId ?? invalid('冠军不在合格候选中')
  const allEliminated = value.allEliminated === true
  const passed = normalizedCandidates.some(item => item.status === 'QUALIFIED' || item.status === 'REPLAY_RANKED')
  if (allEliminated !== !passed) return invalid('全部淘汰标记与候选状态不一致')
  const noQualifiedStrategy = normalizedCandidates.every(item => item.status !== 'QUALIFIED')
  if (value.noQualifiedStrategy !== noQualifiedStrategy) return invalid('无合格策略状态与候选结果不一致')
  const record = value.candidateRecord
  if (record !== null && record !== undefined) {
    if (!isRecord(record) || record.state !== 'CANDIDATE_ONLY' || record.promotion !== false
        || record.executionStarted !== false || record.candidateId !== champion) {
      return invalid('候选记录越过只读边界')
    }
  } else if (champion !== null) {
    return invalid('存在冠军但没有候选记录')
  }
  const cost = value.cost
  if (!isRecord(cost)) return invalid('策略竞争缺少成本口径')
  const stressMultiplier = finite(cost.stressMultiplier, 'cost.stressMultiplier')
  if (stressMultiplier !== 2) return invalid('成本压力倍数必须为 2')
  const refs = Array.isArray(value.references) ? value.references : []
  const references = refs.map((item, index) => {
    if (!isRecord(item)) return invalid(`references[${index}] 无效`)
    return {
      taskType: requiredText(item.taskType, `references[${index}].taskType`),
      taskId: requiredText(item.taskId, `references[${index}].taskId`),
      verified: item.verified === true,
    }
  })
  if (references.some(item => !item.verified)) return invalid('策略竞争包含未核验的引用结果')
  const budget = value.budget
  if (!isRecord(budget) || budget.limited !== true || budget.deployedCapitalUsdt !== 0
      || budget.ordersSubmitted !== 0) {
    return invalid('策略竞争预算必须为受限研究口径')
  }
  const registered = value.registration
  if (!registeredMode && registered !== null && registered !== undefined) {
    return invalid('普通回放不得携带可信验证登记')
  }
  if (registeredMode) {
    if (!isRecord(registered)) return invalid('已登记验证缺少登记信息')
    const evidence = Array.isArray(registered.evidence) ? registered.evidence[0] : null
    if (!isRecord(evidence) || evidence.verified !== true
        || typeof evidence.candidateId !== 'string' || evidence.candidateId.trim() === ''
        || !digest(evidence.inputDigest, 'registration.evidence.inputDigest')
        || !digest(evidence.resultDigest, 'registration.evidence.resultDigest')
        || !Number.isInteger(evidence.versionNumber)) {
      return invalid('策略竞争证据缺少版本、窗口或摘要')
    }
    const registeredCandidates = Array.isArray(registered.candidates) ? registered.candidates : []
    const linked = registeredCandidates.some(item => (
      isRecord(item) && item.candidateId === evidence.candidateId
      && item.strategyVersion === evidence.strategyVersion
    ))
    if (!linked) return invalid('策略竞争证据未绑定登记候选版本')
    for (const item of normalizedCandidates) {
      const frozen = registeredCandidates.find(candidate => (
        isRecord(candidate) && candidate.candidateId === item.candidateId
      ))
      if (!isRecord(frozen) || frozen.templateId !== item.templateId
          || frozen.strategyVersion !== item.strategyVersion) {
        return invalid('策略竞争候选与冻结登记版本不一致')
      }
    }
  }
  const holdout = selection.holdoutWindow
  return {
    taskId: optionalText(value.taskId, 'taskId'),
    algorithmVersion: requiredText(value.algorithmVersion, 'algorithmVersion'),
    inputDigest: digest(value.inputDigest, 'inputDigest'),
    baselineId,
    champion,
    allEliminated,
    ranking,
    candidates: normalizedCandidates,
    capitalAmountUsdt: finite(capital.amountUsdt, 'capital.amountUsdt'),
    costBaseBps: finite(cost.baseBps, 'cost.baseBps'),
    costStressBps: finite(cost.stressBps, 'cost.stressBps'),
    stressMultiplier,
    selectionWindow: selection.window,
    holdoutUsedForComparison: false,
    independentValidationChampion: selection.independentValidationChampion === true,
    holdoutWindow: holdout === null || holdout === undefined ? null : {
      from: instant(isRecord(holdout) ? holdout.from : null, 'selection.holdoutWindow.from'),
      to: instant(isRecord(holdout) ? holdout.to : null, 'selection.holdoutWindow.to'),
    },
    dataStatus: integrity.status === 'COMPLETE' ? 'COMPLETE'
      : integrity.status === 'INCOMPLETE' ? 'INCOMPLETE' : invalid('数据完整性状态无效'),
    dataBars: integer(integrity.bars, 'dataIntegrity.bars'),
    dataWarmupBars: integer(integrity.warmupBars, 'dataIntegrity.warmupBars'),
    dataFundingEvents: integer(integrity.fundingEvents, 'dataIntegrity.fundingEvents'),
    dataCandidateCount: integer(integrity.candidateCount, 'dataIntegrity.candidateCount', 2),
    dataComputedCount: integer(integrity.computedCount, 'dataIntegrity.computedCount'),
    registrationStatus: registeredMode ? 'VERIFIED' : 'ABSENT',
    ordinaryReplayOnly: !registeredMode,
    noQualifiedStrategy,
    budgetLimited: true,
    smallCapital: budget.smallCapital === true,
    budgetAmountUsdt: finite(budget.amountUsdt, 'budget.amountUsdt'),
    deployedCapitalUsdt: integer(budget.deployedCapitalUsdt, 'budget.deployedCapitalUsdt'),
    warnings: Array.isArray(value.warnings)
      ? value.warnings.map((item, index) => requiredText(item, `warnings[${index}]`)) : [],
    references,
    candidateOnly: record !== null && record !== undefined,
  }
}

export function parseCompetitionJob(value: unknown): CompetitionJob {
  if (!isRecord(value)) return invalid('策略竞争任务无效')
  if (value.taskType !== STRATEGY_COMPETITION_TASK_TYPE) return invalid('任务类型不是策略竞争')
  const status = requiredText(value.status, 'status')
  const result = value.result === null || value.result === undefined ? null : parseCompetitionResult(value.result)
  if (status === 'SUCCEEDED' && result === null) return invalid('已完成任务缺少竞争结果')
  if (status !== 'SUCCEEDED' && result !== null) return invalid('未完成任务不得携带结果')
  return {
    jobId: requiredText(value.jobId, 'jobId'),
    taskType: STRATEGY_COMPETITION_TASK_TYPE,
    status,
    statusLabel: requiredText(value.statusLabel, 'statusLabel'),
    message: typeof value.message === 'string' ? value.message : '',
    inputDigest: digest(value.inputDigest, 'inputDigest'),
    algorithmVersion: requiredText(value.algorithmVersion, 'algorithmVersion'),
    strategyVersion: requiredText(value.strategyVersion, 'strategyVersion'),
    strategyTemplateId: requiredText(value.strategyTemplateId, 'strategyTemplateId'),
    startingBudget: finite(value.startingBudget, 'startingBudget'),
    createdAt: instant(value.createdAt, 'createdAt'),
    updatedAt: optionalInstant(value.updatedAt, 'updatedAt'),
    finishedAt: optionalInstant(value.finishedAt, 'finishedAt'),
    error: optionalText(value.error, 'error'),
    result,
  }
}

export function parseCompetitionJobs(value: unknown): CompetitionJob[] {
  if (!isRecord(value) || !Array.isArray(value.jobs)) return invalid('策略竞争任务列表无效')
  return value.jobs.map(parseCompetitionJob)
}

export function parseCompetitionTypes(value: unknown): CompetitionTypeState {
  if (!isRecord(value) || !Array.isArray(value.types)) return invalid('策略竞争开关状态无效')
  const type = value.types.find(item => isRecord(item) && item.taskType === STRATEGY_COMPETITION_TASK_TYPE)
  if (!isRecord(type)) return invalid('缺少策略竞争任务类型配置')
  return {
    jobsEnabled: value.jobsEnabled === true,
    taskType: STRATEGY_COMPETITION_TASK_TYPE,
    configured: type.configured === true,
    enabled: type.enabled === true,
    effectiveEnabled: type.effectiveEnabled === true,
    reason: requiredText(type.reason, 'types.reason'),
    updatedBy: optionalText(type.updatedBy, 'types.updatedBy'),
    updatedAt: optionalInstant(type.updatedAt, 'types.updatedAt'),
  }
}

export function buildCompetitionInput(base: unknown, baselineId: string): Record<string, unknown> {
  if (!isRecord(base) || !Array.isArray(base.cases)) return invalid('缺少候选复测设置')
  if (base.cases.length < 2) return invalid('策略竞争至少需要两套候选')
  const candidateIds = base.cases.map((item, index) => {
    if (!isRecord(item)) return invalid(`cases[${index}] 无效`)
    return requiredText(item.candidateId ?? item.templateId, `cases[${index}].candidateId`)
  })
  if (new Set(candidateIds).size !== candidateIds.length) return invalid('候选唯一 ID 不得重复')
  if (!candidateIds.includes(baselineId)) return invalid('基准必须属于参与竞争的候选')
  return { ...base, baselineId }
}

export function newCompetitionKey(): string {
  const cryptoApi = globalThis.crypto
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') return `competition-${cryptoApi.randomUUID()}`
  return `competition-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 14)}`
}
