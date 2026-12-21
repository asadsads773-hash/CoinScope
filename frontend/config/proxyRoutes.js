export const FACTOR_SCAN_PROXY_PATTERN = '^/api/quant/research/factor-scan(?:/|\\?|$)'
export const RESEARCH_JOBS_PROXY_PATTERN = '^/api/quant/research/jobs(?:/|\\?|$)'
export const RESEARCH_MONITOR_PROXY_PATTERN = '^/api/quant/research/monitor(?:\\?|$)'
export const RESEARCH_LIFECYCLE_PROXY_PATTERN = '^/api/quant/research/lifecycle(?:/|\\?|$)'
export const RESEARCH_STATUS_PROXY_PATTERN = '^/api/quant/research/status(?:\\?|$)'

export function isFactorScanPath(path) {
  return /^\/api\/quant\/research\/factor-scan(?:\/|\?|$)/.test(path || '')
}

export function isResearchJobsPath(path) {
  return /^\/api\/quant\/research\/jobs(?:\/|\?|$)/.test(path || '')
}

export function isResearchMonitorPath(path) {
  return /^\/api\/quant\/research\/monitor(?:\?|$)/.test(path || '')
}

export function isResearchLifecyclePath(path) {
  return /^\/api\/quant\/research\/lifecycle(?:\/|\?|$)/.test(path || '')
}

export function isResearchStatusPath(path) {
  return /^\/api\/quant\/research\/status(?:\?|$)/.test(path || '')
}

export function isResearchTargetPath(path) {
  if (isFactorScanPath(path) || isResearchJobsPath(path) || isResearchMonitorPath(path)
    || isResearchLifecyclePath(path) || isResearchStatusPath(path)) return false
  return /^\/api\/quant\/research(?:\/|\?|$)/.test(path || '')
    || /^\/api\/quant\/factors\/scan(?:\?|$)/.test(path || '')
    || /^\/api\/quant\/live\/instruments\//.test(path || '')
    || /^\/api\/crypto\/watchlist(?:\/|\?|$)/.test(path || '')
    || /^\/api\/crypto\/[^/]+\/(?:candle-outlook|order-flow|advanced-metrics|history(?:\/page)?)(?:\?|$)/.test(path || '')
}

export function createResearchProxyRoutes({ apiTarget, researchTarget }) {
  return {
    [FACTOR_SCAN_PROXY_PATTERN]: { target: apiTarget, changeOrigin: true },
    [RESEARCH_JOBS_PROXY_PATTERN]: { target: apiTarget, changeOrigin: true },
    [RESEARCH_MONITOR_PROXY_PATTERN]: {
      target: apiTarget,
      changeOrigin: true,
      rewrite: () => '/api/system/health',
    },
    [RESEARCH_LIFECYCLE_PROXY_PATTERN]: { target: apiTarget, changeOrigin: true },
    [RESEARCH_STATUS_PROXY_PATTERN]: { target: apiTarget, changeOrigin: true },
    '/api/quant/research': { target: researchTarget, changeOrigin: true },
  }
}
