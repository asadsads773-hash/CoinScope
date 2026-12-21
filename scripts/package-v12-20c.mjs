import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import {
  copyFileSync,
  cpSync,
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  statSync,
  writeFileSync,
} from 'node:fs'
import { basename, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const repository = resolve(fileURLToPath(new URL('..', import.meta.url)))
const releaseId = process.argv[2] || 'v12-20c-research-jobs-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'scripts', 'v12-20c-release')
const backendJar = join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
const frontendDist = join(repository, 'frontend', 'dist')
if (!existsSync(backendJar)) throw Error(`backend jar not found: ${backendJar}`)
if (!existsSync(frontendDist)) throw Error(`frontend dist not found: ${frontendDist}`)

const sha256 = data => createHash('sha256').update(data).digest('hex')
const fileHash = path => sha256(readFileSync(path))
const relativeTo = (root, path) => relative(root, path).split(sep).join('/')
const filesUnder = root => {
  const result = []
  const walk = directory => {
    for (const entry of readdirSync(directory, { withFileTypes: true })
      .sort((left, right) => left.name.localeCompare(right.name))) {
      const path = join(directory, entry.name)
      if (entry.isDirectory()) walk(path)
      else if (entry.isFile()) result.push(path)
    }
  }
  walk(root)
  return result
}

mkdirSync(output, { recursive: true })
for (const name of ['compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh']) {
  copyFileSync(join(templates, name), join(output, name))
}

const backendContext = join(output, 'build-context', 'backend')
mkdirSync(backendContext, { recursive: true })
copyFileSync(join(repository, 'backend', 'pom.xml'), join(backendContext, 'pom.xml'))
cpSync(join(repository, 'backend', 'src'), join(backendContext, 'src'), { recursive: true })

const frontendContext = join(output, 'build-context', 'frontend')
mkdirSync(frontendContext, { recursive: true })
for (const name of [
  '.dockerignore', 'Dockerfile', 'index.html', 'package-lock.json', 'package.json',
  'server.mjs', 'tsconfig.json', 'vite.config.js', 'config', 'public', 'src',
]) {
  const source = join(repository, 'frontend', name)
  if (!existsSync(source)) continue
  cpSync(source, join(frontendContext, name), {
    recursive: statSync(source).isDirectory(),
    filter: path => !path.includes(`${sep}node_modules${sep}`) && !path.includes(`${sep}dist${sep}`),
  })
}

const backendArtifact = join(output, 'artifacts', 'backend', basename(backendJar))
mkdirSync(join(output, 'artifacts', 'backend'), { recursive: true })
copyFileSync(backendJar, backendArtifact)
const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive: true })
cpSync(frontendDist, join(frontendArtifact, 'dist'), { recursive: true })
copyFileSync(join(repository, 'frontend', 'server.mjs'), join(frontendArtifact, 'server.mjs'))

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
const logNames = [
  'v12-20c-backend-targeted.log',
  'v12-20c-backend-package.log',
  'v12-20c-live-integration.log',
  'v12-20c-typecheck.log',
  'v12-20c-frontend-test.log',
  'v12-20c-build.log',
  'v12-20c-browser.log',
]
for (const name of logNames) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}
const browserSource = join(repository, 'output', 'playwright', 'v12-modules')
if (existsSync(browserSource)) {
  for (const name of readdirSync(browserSource).filter(name => name === 'results.json' || name.endsWith('.png'))) {
    copyFileSync(join(browserSource, name), join(evidence, name === 'results.json' ? 'browser-results.json' : name))
  }
}

const passed = name => process.env[name] === 'passed'
const verification = {
  recordedAt: new Date().toISOString(),
  backendTargetedTests: passed('BACKEND_TEST_RESULT'),
  backendPackage: passed('BACKEND_PACKAGE_RESULT'),
  live20BIntegration: passed('LIVE_INTEGRATION_RESULT'),
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendUnitTests: passed('FRONTEND_UNIT_RESULT'),
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  browserTests: passed('BROWSER_TEST_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  rollback: passed('ROLLBACK_RESULT'),
  realCloseCycle: passed('REAL_CLOSE_CYCLE_RESULT'),
  browserExecutable: process.env.BROWSER_EXECUTABLE || null,
  notes: process.env.VERIFICATION_NOTES || null,
}
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const deployable = verification.dockerAvailable && verification.isolatedDeploy && verification.rollback
const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '20C',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: deployable ? 'ISOLATED_VERIFIED_CANDIDATE' : 'CANDIDATE_NOT_DEPLOYABLE',
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Add Java-gated research job submission/list/detail/events/cancel, server-side closure scheduling, input freezing and idempotent timeout recovery, Vue research job page and system research status.',
    affectedServices: ['backend', 'frontend'],
    migrations: [],
    prerequisiteMigrations: [
      'quant/research_v12 migrations 001-007 (item 20B, separate research database)',
    ],
    prerequisiteServices: ['research-api (20A/20B)', 'research-worker (20B)', 'research MySQL database'],
    restartTradingCore: true,
    tradingImpact: 'backend restart required for the new routes; check active demo/real sessions, positions and pending orders first; no order, leverage, credential or strategy enablement is included',
    rollbackStrategy: 'set RESEARCH_SCHEDULE_ENABLED=false and RESEARCH_JOBS_ENABLED=false, restore previous backend/frontend images, retain research database and in-flight job state',
  },
  compatibility: {
    javaEndpoints: [
      'POST /api/quant/research/jobs',
      'GET /api/quant/research/jobs',
      'GET /api/quant/research/jobs/{jobId}',
      'GET /api/quant/research/jobs/{jobId}/events?after=N',
      'POST /api/quant/research/jobs/{jobId}/cancel',
      'GET /api/quant/research/status',
    ],
    internalResearchApi: [
      'POST /internal/v1/jobs',
      'GET /internal/v1/jobs',
      'GET /internal/v1/jobs/{jobId}',
      'GET /internal/v1/jobs/{jobId}/events',
      'GET /internal/v1/jobs/{jobId}/result',
      'POST /internal/v1/jobs/{jobId}/cancel',
      'GET /internal/v1/status',
    ],
    featureFlags: {
      RESEARCH_JOBS_ENABLED: false,
      RESEARCH_SCHEDULE_ENABLED: false,
      RESEARCH_API_URL: 'unset in sample; required before enabling',
    },
    evidence: null,
  },
  images: {
    backend: { reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`, imageId: null, digest: null,
      artifact: `artifacts/backend/${basename(backendJar)}` },
    frontend: { reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`, imageId: null, digest: null,
      entrypoint: relativeTo(output, join(frontendArtifact, 'dist', 'index.html')) },
  },
  verification: { ...verification, deployable },
  previousRelease: {
    releaseId: process.env.PREVIOUS_RELEASE_ID || null,
    manifestSha256: process.env.PREVIOUS_MANIFEST_SHA256 || null,
  },
  artifacts: { files: {} },
}

const inputFiles = filesUnder(join(output, 'build-context'))
manifest.source.buildInputs = Object.fromEntries(inputFiles.map(path => [relativeTo(output, path), fileHash(path)]))
manifest.source.buildInputDigest = sha256(
  Object.entries(manifest.source.buildInputs)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
    .map(([path, digest]) => `${path}\t${digest}\n`)
    .join(''),
)
for (const path of filesUnder(output)) {
  if (basename(path) === 'manifest.json' || basename(path) === 'SHA256SUMS') continue
  manifest.artifacts.files[relativeTo(output, path)] = fileHash(path)
}
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)

const checksumTargets = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${relativeTo(output, path)}`)
  .sort()
writeFileSync(join(output, 'SHA256SUMS'), `${checksumTargets.join('\n')}\n`)
const manifestHash = fileHash(join(output, 'manifest.json'))
const checksumHash = fileHash(join(output, 'SHA256SUMS'))
console.log(JSON.stringify({
  releaseId,
  output,
  files: filesUnder(output).length,
  manifestSha256: manifestHash,
  checksumsSha256: checksumHash,
  buildInputDigest: manifest.source.buildInputDigest,
  status: manifest.status,
}, null, 2))
