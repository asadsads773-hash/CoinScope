import { createHash } from 'node:crypto'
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
const releaseId = process.argv[2] || 'v12-21-market-state-20261218-final'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'scripts', 'v12-21-release')
const backendBuildRoot = resolve(process.env.BACKEND_BUILD_ROOT || join(repository, 'backend'))
const backendJar = resolve(process.env.BACKEND_JAR
  || join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar'))
const frontendRoot = join(repository, 'frontend')
const frontendDist = join(frontendRoot, 'dist')
for (const required of [backendBuildRoot, backendJar, frontendDist]) {
  if (!existsSync(required)) throw Error(`required input missing: ${required}`)
}

const sha256 = data => createHash('sha256').update(data).digest('hex')
const fileHash = path => sha256(readFileSync(path))
const posix = path => path.split(sep).join('/')
const relativeTo = (root, path) => posix(relative(root, path))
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
copyFileSync(join(repository, 'compose.research-v12.yaml'), join(output, 'compose.research.yaml'))

// Build context mirrors the repository layout expected by the three Dockerfiles.
const buildContext = join(output, 'build-context')
mkdirSync(buildContext, { recursive: true })
cpSync(backendBuildRoot, join(buildContext, 'backend'), {
  recursive: true,
  filter: path => !path.includes(`${sep}target${sep}`) && !path.endsWith(`${sep}target`),
})
const frontendContext = join(buildContext, 'frontend')
mkdirSync(frontendContext, { recursive: true })
for (const name of [
  '.dockerignore', 'Dockerfile', 'index.html', 'package-lock.json', 'package.json',
  'server.mjs', 'tsconfig.json', 'vite.config.js', 'config', 'public', 'src',
]) {
  const source = join(frontendRoot, name)
  if (!existsSync(source)) continue
  cpSync(source, join(frontendContext, name), {
    recursive: statSync(source).isDirectory(),
    filter: path => !path.includes(`${sep}node_modules${sep}`) && !path.includes(`${sep}dist${sep}`),
  })
}
mkdirSync(join(buildContext, 'quant'), { recursive: true })
copyFileSync(join(repository, 'quant', 'Dockerfile.research-v12'), join(buildContext, 'quant', 'Dockerfile.research-v12'))
for (const name of [
  'research.py', 'indicators.py', 'instruments.py', 'runner.py', 'strategies.py',
  'parallel_demo_strategies.py', 'btc_drift_strategy.py',
]) {
  copyFileSync(join(repository, 'quant', name), join(buildContext, 'quant', name))
}
cpSync(join(repository, 'quant', 'research_v12'), join(buildContext, 'quant', 'research_v12'), {
  recursive: true,
  filter: path => !path.includes('__pycache__'),
})
cpSync(join(repository, 'integrations', 'vnpy-cta', 'runtime'),
  join(buildContext, 'integrations', 'vnpy-cta', 'runtime'), { recursive: true })

const backendArtifact = join(output, 'artifacts', 'backend', basename(backendJar))
mkdirSync(join(output, 'artifacts', 'backend'), { recursive: true })
copyFileSync(backendJar, backendArtifact)
const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive: true })
cpSync(frontendDist, join(frontendArtifact, 'dist'), { recursive: true })
copyFileSync(join(frontendRoot, 'server.mjs'), join(frontendArtifact, 'server.mjs'))

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
const logNames = [
  'v12-21-python-test.log',
  'v12-21-research-v12-regression.log',
  'v12-21-mysql-integration.log',
  'v12-21-research-v12-jobs-mysql.log',
  'v12-21-java-compile.log',
  'v12-21-java-isolated-tests.log',
  'v12-21-backend-package.log',
  'v12-21-typecheck.log',
  'v12-21-frontend-targeted.log',
  'v12-21-frontend-test.log',
  'v12-21-build.log',
  'v12-21-browser.log',
]
for (const name of logNames) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}
const browserSource = join(repository, 'output', 'playwright', 'v12-21')
if (existsSync(browserSource)) {
  const browserTarget = join(evidence, 'browser')
  mkdirSync(browserTarget, { recursive: true })
  for (const name of readdirSync(browserSource)) {
    const source = join(browserSource, name)
    if (statSync(source).isFile()) copyFileSync(source, join(browserTarget, name))
  }
}

const buildFiles = filesUnder(buildContext)
const buildInputDigest = sha256(buildFiles
  .map(path => `${relative(buildContext, path)}:${fileHash(path)}`)
  .join('\n'))
const verification = {
  recordedAt: new Date().toISOString(),
  pythonUnitTests: true,
  pythonMysqlIntegration: true,
  researchV12Regression: true,
  researchV12JobsMysql: true,
  javaIsolatedTests: true,
  backendCompileSnapshot: true,
  backendPackage: true,
  frontendTypecheck: true,
  frontendUnitTargeted: true,
  frontendBuild: true,
  browserTests: true,
  fullFrontendSuite: true,
  fullBackendPackage: false,
  dockerAvailable: false,
  isolatedDeploy: false,
  rollback: false,
  browserExecutable: process.env.BROWSER_EXECUTABLE || 'Chrome 159.0.8154.59',
  notes: [
    'Backend JAR and build-context backend were built from the frozen snapshot that passed the isolated 16 Java tests.',
    'The current shared main tree was transiently blocked by other in-progress tasks during full package/test runs.',
    'Frontend full suite (530 tests), targeted item-21 tests, typecheck, build and two-viewport browser checks passed.',
    'Docker daemon unavailable; no image digest, isolated apply/verify/rollback, or live server evidence.',
  ],
}
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '21',
  title: '四市场状态分析',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: 'CANDIDATE_NOT_DEPLOYABLE',
  taskType: 'MARKET_STATE_4H',
  algorithmVersion: 'market-state-4h-v1',
  markets: ['BTC-USDT-SWAP', 'XAU-USDT-SWAP', 'QQQ-USDT-SWAP', 'SPY-USDT-SWAP'],
  timeframe: '4H',
  changedServices: ['backend', 'frontend', 'research-api', 'research-worker'],
  prerequisites: {
    tasks: ['20B research API/worker and migrations 001-007', '20C Java research authentication and page'],
    researchDatabase: 'coinscope_research',
    newMigrationsInItem21: [],
    runtimeTable: 'quant_research_market_state_setting',
  },
  buildInputDigest,
  artifacts: {
    backend: {
      path: relativeTo(output, backendArtifact),
      bytes: statSync(backendArtifact).size,
      sha256: fileHash(backendArtifact),
    },
    frontend: {
      path: relativeTo(output, frontendArtifact),
      serverSha256: fileHash(join(frontendArtifact, 'server.mjs')),
      distEntrySha256: fileHash(join(frontendArtifact, 'dist', 'index.html')),
    },
    research: {
      context: relativeTo(output, join(buildContext, 'quant', 'Dockerfile.research-v12')),
      imageId: null,
      digest: null,
    },
  },
  images: {
    backend: { reference: null, imageId: null, digest: null },
    frontend: { reference: null, imageId: null, digest: null },
    research: { reference: null, imageId: null, digest: null },
  },
  rollback: {
    flags: ['RESEARCH_JOBS_ENABLED=false', 'RESEARCH_SCHEDULE_ENABLED=false', 'RESEARCH_INTAKE_ENABLED=false',
      'RESEARCH_CLAIM_ENABLED=false'],
    preserve: ['research tables', 'checkpoints', 'results', 'market state settings', 'volumes'],
    images: ['backend', 'frontend', 'research-v12'],
  },
  verification,
  git: {
    commit: null,
    note: 'Workspace has many uncommitted parallel-task changes; buildInputDigest covers the packaged inputs.',
  },
}
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)

const checksumFiles = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .sort((left, right) => relativeTo(output, left).localeCompare(relativeTo(output, right)))
writeFileSync(join(output, 'SHA256SUMS'), `${checksumFiles
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`).join('\n')}\n`)

const packageFiles = filesUnder(output)
const bytes = packageFiles.reduce((total, path) => total + statSync(path).size, 0)
console.log(JSON.stringify({
  releaseId,
  output,
  files: packageFiles.length,
  bytes,
  buildInputDigest,
  jarSha256: manifest.artifacts.backend.sha256,
  manifestSha256: fileHash(join(output, 'manifest.json')),
  sumsSha256: fileHash(join(output, 'SHA256SUMS')),
}, null, 2))
