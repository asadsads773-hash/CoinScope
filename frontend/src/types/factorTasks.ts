export type FactorTaskStatus =
  | 'QUEUED'
  | 'RUNNING'
  | 'COMPLETED'
  | 'FAILED'
  | 'CANCELLED'
  | 'DISABLED'

export type FactorTrialCategory =
  | 'ACCEPTED'
  | 'ELIMINATED'
  | 'FAILED'
  | 'TIMEOUT'
  | 'BUDGET_EXHAUSTED'
  | 'DUPLICATE'
  | 'OTHER'

export interface FactorTaskProgress {
  completed: number
  total: number
}

export interface FactorTaskRequest {
  instIds: string[]
  bar: string
  bars: number
  horizon: number
}

export interface FactorTaskSchedule {
  enabled: boolean
  workerEnabled: boolean
  operatorEnabled?: boolean
  configuredEnabled?: boolean
}

export interface FactorTaskSummary {
  id: string
  triggerType: string
  status: FactorTaskStatus
  enabled: boolean
  requestSha256: string | null
  inputSha256: string | null
  planSha256: string | null
  idempotencyKey: string | null
  methodVersion: string | null
  codeRevision: string | null
  closedThrough: number | null
  request: FactorTaskRequest | null
  progress: FactorTaskProgress | null
  createdAt: string | null
  startedAt: string | null
  finishedAt: string | null
  failureCode: string | null
  failureReason: string | null
  resultSummary: Record<string, unknown> | null
  result: unknown
}

export interface FactorTrialSegment {
  samples: number | null
  rankIc: number | null
  effectiveSamples: number | null
  costAdjustedContribution: number | null
  costEvidence: Record<string, unknown> | null
  sampleWindow: Record<string, unknown> | null
  raw: Record<string, unknown>
}

export interface FactorTrial {
  evaluationKey: string
  hypothesisKey: string
  rawMetricsKey: string | null
  formulaId: string
  formula: string | null
  formulaVersion: string | null
  instId: string | null
  source: string | null
  applicableMarket: string | null
  predictionTarget: string | null
  direction: string | null
  lookbackBars: number | null
  costBps: number | null
  status: string
  category: FactorTrialCategory
  score: number | null
  stage: string | null
  reason: string | null
  pValue: number | null
  adjustedPValue: number | null
  costAdjustedContribution: number | null
  invalidationCondition: string | null
  duplicateOf: string | null
  development: FactorTrialSegment | null
  holdout: FactorTrialSegment | null
  selectionPolicy: Record<string, unknown> | null
  evidenceSummary: Record<string, unknown> | null
  independentHoldout: boolean | null
  evidenceUse: string | null
  result: Record<string, unknown> | null
}

export interface FactorTaskEvent {
  sequence: number | null
  type: string | null
  at: string | null
  message: string | null
}

export interface FactorLeakageCheck {
  passed: boolean | null
  reason: string | null
  checkedAt: string | null
}

export interface FactorTaskDetail extends FactorTaskSummary {
  trials: FactorTrial[]
  events: FactorTaskEvent[]
  leakageCheck: FactorLeakageCheck | null
}

export interface FactorTaskList {
  tasks: FactorTaskSummary[]
  schedule: FactorTaskSchedule
}

export interface FactorCandidate {
  id: string
  formulaId: string | null
  instId: string | null
  costAdjustedContribution: number | null
  note: string | null
}
