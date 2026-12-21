export type ResearchJobStatus =
  | 'QUEUED'
  | 'CLAIMED'
  | 'RUNNING'
  | 'RETRYING'
  | 'CANCEL_REQUESTED'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLED'
  | 'CANCELED'

export type ResearchSubscriptionStatus =
  | 'connecting'
  | 'streaming'
  | 'retrying'
  | 'polling'
  | 'stopped'
  | 'failed'

export interface ResearchJobError {
  code: string
  message: string
  at: string | null
}

export interface ResearchJobDataRange {
  start: string
  end: string
}

export interface ResearchJob {
  jobId: string
  jobType: string
  instId: string
  bar: string
  status: ResearchJobStatus
  progress: number
  attempt: number
  maxAttempts: number
  idempotencyKey: string
  inputDigest: string
  algorithmVersion: string
  createdAt: string
  startedAt: string | null
  finishedAt: string | null
  cancelRequested: boolean
  dataRange: ResearchJobDataRange | null
  result: unknown
  error: ResearchJobError | null
  market?: string
  marketCode?: string
  timeframe?: string
  closeAt?: string | null
  triggerKind?: string | null
  terminal?: boolean
  parameters?: Record<string, unknown> | null
}

export interface ResearchJobList {
  jobs: ResearchJob[]
  count: number
  idempotencyKey: string | null
}

export interface ResearchJobSubmitRequest {
  jobType: string
  instId: string
  bar: string
  idempotencyKey: string
  parameters: Record<string, unknown>
}

export interface ResearchJobSubmitResult {
  jobId: string
  status: ResearchJobStatus
  jobType: string
  instId: string
  bar: string
  idempotencyKey: string
  inputDigest: string
  algorithmVersion: string
  createdAt: string
  reused: boolean
  recovered: boolean
}

export interface ResearchJobCancelResult {
  jobId: string
  accepted: boolean
  status: ResearchJobStatus
  cancelRequested: boolean
  at: string | null
}

export interface ResearchJobServiceStatus {
  available: boolean
  service: string | null
  version: string | null
  queueLength: number | null
  oldestWaitingSeconds: number | null
  workerHeartbeatAt: string | null
  workerHeartbeatAgeSeconds: number | null
  workerHealthy: boolean | null
  intakeEnabled?: boolean | null
  claimEnabled?: boolean | null
  claimState?: string | null
  queueState?: string | null
  executableQueueLength?: number | null
  workerHeartbeatState?: string | null
  workerHeartbeatValid?: boolean | null
  workerClockSkew?: boolean | null
  lastSuccessAt: string | null
  error: string | null
}

export interface ResearchScheduleBucket {
  instId: string
  bar: string
  status: string
  attempts: number
  closedAt: string
  lastAttemptAt: string | null
  updatedAt: string
  reason: string | null
  jobId: string | null
}

export interface ResearchScheduleStatus {
  instId: string
  bar: string
  lastClosedAt: string | null
  lastAttemptAt: string | null
  lastSuccessAt: string | null
  lastJobId: string | null
  lastError: string | null
  lastSkipAt?: string | null
  lastSkipReason?: string | null
  pendingCount?: number | null
  skippedCount?: number | null
  closingGapCount?: number | null
  lastGapAt?: string | null
  lastScannedCloseAt?: string | null
  maxCatchUpBuckets?: number
  pendingBuckets?: ResearchScheduleBucket[]
  skippedBuckets?: ResearchScheduleBucket[]
  markets?: ResearchMarketSchedule[]
}

export interface ResearchMarketSchedule {
  instId: string
  code: string
  bar: string
  enabled: boolean
  lastClosedAt: string | null
  lastAttemptAt: string | null
  lastSuccessAt: string | null
  lastSkipAt: string | null
  lastJobId: string | null
  lastError: string | null
  lastSkipReason: string | null
  pendingCount: number | null
  skippedCount: number | null
  closingGapCount: number | null
  lastGapAt: string | null
  lastScannedCloseAt: string | null
  pendingBuckets: ResearchScheduleBucket[]
  skippedBuckets: ResearchScheduleBucket[]
}

export interface ResearchMarketSetting {
  instId: string
  code: string
  enabled: boolean
  updatedBy: string | null
  updatedAt: string | null
}

export interface ResearchMarketSettings {
  taskType: string
  algorithmVersion: string
  bar: string
  markets: ResearchMarketSetting[]
  checkedAt: string
}

export interface ResearchJobStatusResponse {
  enabled: boolean
  jobsEnabled: boolean
  scheduleEnabled: boolean
  configured: boolean
  service: ResearchJobServiceStatus
  schedule: ResearchScheduleStatus
  settings?: ResearchMarketSettings
  checkedAt: string
}

export interface ResearchJobSubscriptionView {
  status: ResearchSubscriptionStatus
  attempt: number
  lastError: string | null
}

export interface ResearchPendingSubmission {
  key: string
  jobType: string
  instId: string
  bar: string
  parameters: Record<string, unknown>
  requestedAt: string
  legacy?: boolean
}

export interface ResearchJobsPanelState {
  jobs: ResearchJob[]
  selected: ResearchJob | null
  subscription: ResearchJobSubscriptionView
  pendingKey: string
  pendingSubmissions: ResearchPendingSubmission[]
  error: string
  notice: string
  loading: boolean
  submitting: boolean
  cancelling: boolean
}
