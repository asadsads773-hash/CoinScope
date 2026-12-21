import { readFile, stat } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { validRoundFiveReport } from './roundFive.js'
import { validRoundSixReport } from './roundSix.js'
import { validRoundSevenReport } from './roundSeven.js'

export const roundOneFile = process.env.COINSCOPE_ROUND_ONE_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-one.json', import.meta.url))
export const roundTwoFile = process.env.COINSCOPE_ROUND_TWO_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-two.json', import.meta.url))
export const roundThreeFile = process.env.COINSCOPE_ROUND_THREE_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-three.json', import.meta.url))
export const roundFourFile = process.env.COINSCOPE_ROUND_FOUR_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-four.json', import.meta.url))
export const roundFiveFile = process.env.COINSCOPE_ROUND_FIVE_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-five.json', import.meta.url))
export const roundSixFile = process.env.COINSCOPE_ROUND_SIX_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-six.json', import.meta.url))
export const roundSevenFile = process.env.COINSCOPE_ROUND_SEVEN_FILE ||
  fileURLToPath(new URL('../../output/v12-local/round-seven.json', import.meta.url))

export function readOnlyReport(report, round) {
  if (round === 'round-five') return validRoundFiveReport(report)
  if (round === 'round-six') return validRoundSixReport(report)
  if (round === 'round-seven') return validRoundSevenReport(report)
  if (report?.mode !== 'offline' || report.permissions?.orders !== false ||
      report.permissions.live !== false || report.permissions.aiOverride !== false) return false
  if (round === 'round-one') return report.version === 'V12-round-one-1' && report.decision?.promotion === false
  if (round === 'round-two') return report.version === 'V12.2' && report.promotion === false
  if (round === 'round-three') return report.version === 'V12.3' && report.schemaVersion === 'V12.3-round3-4' &&
    report.round === 3 && report.promotion === false && report.summary?.promotion === false
  return round === 'round-four' && report.version === 'V12.4' && report.schemaVersion === 'V12.4-round4-2' &&
    report.round === 4 && report.promotion === false && report.summary?.promotion === false &&
    report.summary?.failClosed === true && Array.isArray(report.summary?.promoted) &&
    report.summary.promoted.length === 0 && report.connectionAttemptedByRunner === false
}

export const retiredAccountPath = path => /^\/api\/quant\/research\/(unified|accounts)\/?(?:\?|$)/.test(path)
export const reportPath = path =>
  /^\/api\/quant\/research\/(round-one|round-two|round-three|round-four|round-five|round-six|round-seven)(?:\?|$)/.exec(path)?.[1]

// Dev and built apps must authorize through the existing operator controller.
// Only the offline research result is returned. No account data or broker requests.
export function roundReportRoute(apiTarget, first = roundOneFile, second = roundTwoFile,
  third = roundThreeFile, fourth = roundFourFile, fifth = roundFiveFile, sixth = roundSixFile,
  seventh = roundSevenFile) {
  const auth = new URL('/api/system/health', apiTarget)
  return async (req, res, next) => {
    if (retiredAccountPath(req.url)) {
      res.writeHead(410, { 'Cache-Control':'no-store' })
      return res.end()
    }
    const round = reportPath(req.url)
    if (!round) return next()
    const file = round === 'round-one' ? first : round === 'round-two' ? second :
      round === 'round-three' ? third : round === 'round-four' ? fourth :
        round === 'round-five' ? fifth : round === 'round-six' ? sixth : seventh
    res.setHeader('Cache-Control', 'no-store')
    if (req.method !== 'GET') {
      res.writeHead(405, { Allow: 'GET' })
      return res.end()
    }
    try {
      const check = await fetch(auth, {
        headers: { cookie: req.headers.cookie || '', accept: 'application/json' },
        redirect: 'manual', signal: AbortSignal.timeout(8000),
      })
      await check.body?.cancel()
      if (check.status !== 200 || !check.headers.get('content-type')?.startsWith('application/json')) {
        res.writeHead([401, 403].includes(check.status) ? check.status : 503)
        return res.end()
      }
      const meta = await stat(file)
      const sizeLimit = round === 'round-one' ? 262144 :
        ['round-four', 'round-five', 'round-six', 'round-seven'].includes(round) ? 8388608 : 1048576
      if (!meta.isFile() || meta.size > sizeLimit) throw new Error()
      const raw = await readFile(file)
      const report = JSON.parse(raw)
      if (!readOnlyReport(report, round)) throw new Error()
      res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' })
      res.end(raw)
    } catch {
      res.writeHead(503)
      res.end()
    }
  }
}
