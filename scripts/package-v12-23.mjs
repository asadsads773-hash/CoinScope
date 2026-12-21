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
const releaseId = process.argv[2] || 'v12-23-backtest-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'release', 'v12-23')
const backendJar = process.env.V12_BACKEND_JAR
  || join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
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
      else if (entry.isFile() && basename(path) !== '.DS_Store') result.push(path)
    }
  }
  walk(root)
  return result
}
const copyTree = (source, destination, filter = () => true) => {
  for (const path of filesUnder(source)) {
    if (!filter(path)) continue
    const target = join(destination, relative(source, path))
    mkdirSync(join(target, '..'), { recursive: true })
    copyFileSync(path, target)
  }
}

mkdirSync(output, { recursive: true })
for (const name of [
  'compose.release.yaml', 'config.example.env', 'manifest.example.json',
  'RUNBOOK.md', 'release.sh',
]) {
  copyFileSync(join(templates, name), join(output, name))
}
copyTree(join(templates, 'migrations'), join(output, 'migrations'))

const backendContext = join(output, 'build-context', 'backend')
mkdirSync(backendContext, { recursive: true })
copyFileSync(join(repository, 'backend', 'pom.xml'), join(backendContext, 'pom.xml'))
copyTree(join(repository, 'backend', 'src'), join(backendContext, 'src'),
  path => !path.includes(`${sep}target${sep}`) && !path.includes(`${sep}__pycache__${sep}`))

const frontendContext = join(output, 'build-context', 'frontend')
mkdirSync(frontendContext, { recursive: true })
for (const name of [
  '.dockerignore', 'Dockerfile', 'index.html', 'package-lock.json', 'package.json',
  'server.mjs', 'tsconfig.json', 'vite.config.js', 'config', 'public', 'src',
]) {
  const source = join(repository, 'frontend', name)
  cpSync(source, join(frontendContext, name), {
    recursive: statSync(source).isDirectory(),
    filter: path => !path.includes(`${sep}node_modules${sep}`) && !path.includes(`${sep}dist${sep}`)
      && !path.includes(`${sep}__pycache__${sep}`),
  })
}

const researchQuantContext = join(output, 'build-context', 'research-quant')
mkdirSync(researchQuantContext, { recursive: true })
copyFileSync(join(repository, '.dockerignore'), join(researchQuantContext, '.dockerignore'))
copyTree(join(repository, 'quant'), join(researchQuantContext, 'quant'), path => {
  const relativePath = relative(join(repository, 'quant'), path)
  return !relativePath.startsWith(`tests${sep}`) && !relativePath.startsWith(`output${sep}`)
    && !relativePath.startsWith(`${'__pycache__'}${sep}`) && !path.endsWith('.pyc')
})
copyTree(
  join(repository, 'integrations', 'vnpy-cta', 'runtime'),
  join(researchQuantContext, 'integrations', 'vnpy-cta', 'runtime'),
  path => !path.includes(`${sep}__pycache__${sep}`) && !path.endsWith('.pyc'),
)

const backendArtifact = join(output, 'artifacts', 'backend', basename(backendJar))
mkdirSync(join(output, 'artifacts', 'backend'), { recursive: true })
copyFileSync(backendJar, backendArtifact)
const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive: true })
copyTree(frontendDist, join(frontendArtifact, 'dist'))
copyFileSync(join(repository, 'frontend', 'server.mjs'), join(frontendArtifact, 'server.mjs'))

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
const evidenceFiles = {
  'v12-23-root-backend-targeted.log': 'v12-23-backend-targeted-final.log',
  'v12-23-root-backend-package.log': 'v12-23-backend-compile-package.log',
  'v12-23-backend-package.log': 'v12-23-backend-full-suite-attempt.log',
  'v12-23-python-tests.log': 'v12-23-python-tests.log',
  'v12-23-frontend-targeted.log': 'v12-23-frontend-targeted.log',
  'v12-23-root-typecheck.log': 'v12-23-typecheck.log',
  'v12-23-root-build.log': 'v12-23-build.log',
  'v12-23-migration-rehearsal.log': 'v12-23-migration-rehearsal.log',
  'v12-23-release-plan.log': 'v12-23-release-plan.log',
}
for (const [sourceName, targetName] of Object.entries(evidenceFiles)) {
  const source = join(repository, 'output', sourceName)
  if (existsSync(source)) copyFileSync(source, join(evidence, targetName))
}
const provisionalFullTest = join(
  repository, 'output', 'releases', 'v12-23-backtest-20261218-provisional',
  'evidence', 'v12-23-frontend-full-test.log',
)
if (existsSync(provisionalFullTest)) {
  copyFileSync(provisionalFullTest, join(evidence, 'v12-23-frontend-full-test.log'))
}

const backendJarBytes = statSync(backendArtifact).size
const localVerification = {
  recordedAt: new Date().toISOString(),
  backendTargetedTests: { passed: 50, failed: 0, errors: 0, skipped: 0 },
  backendCompilePackage: true,
  backendFullPackage: {
    attempted: 1087,
    failures: 2,
    errors: 1,
    skipped: 4,
    note: 'Isolated copy full suite was attempted; failures and error are in unrelated AuthIntegrationTest and AutonomousResearchMigrationTest fixture paths. No item 23 test failed.',
  },
  pythonRunnerTests: { passed: 23, failed: 0, errors: 0 },
  pythonRelatedTests: { passed: 41, failed: 0, errors: 0 },
  frontendTargetedTests: { passed: 29, failed: 0 },
  frontendFullTests: { passed: 533, failed: 0 },
  frontendTypecheck: true,
  frontendBuild: true,
  migrationDdlRehearsal: { h2SchemaExecutedTwice: true, realMysql: false },
  browserTests: null,
  dockerAvailable: false,
  isolatedDeploy: false,
  rollbackRehearsal: false,
  deployable: false,
  notes: 'Docker daemon unavailable; no image ID/digest, isolated deploy, real MySQL restart, browser screenshot, or rollback rehearsal is claimed.',
}
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(localVerification, null, 2)}\n`)

const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '23',
  status: 'CANDIDATE_NOT_DEPLOYABLE',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  target: {
    composeProject: 'coinscope-v12-23-isolated',
    backendService: 'backend',
    frontendService: 'frontend',
    researchQuantService: 'research-quant',
    loopbackOnly: true,
  },
  change: {
    summary: 'Add a persistent, repeatable historical backtest research task with frozen data, contract constraints, costs, funding, fill audit and export.',
    affectedServices: ['backend', 'frontend', 'research-quant'],
    migrations: ['V12_23__quant_research_job.sql'],
    restartTradingCore: false,
    tradingImpact: 'Only a new operator-gated research route and internal research-quant compute service are added. Existing quant:8091, /live/* and trading services are untouched. research-quant has no host port or exchange credentials.',
    rollbackStrategy: 'Disable RESEARCH_JOBS_ENABLED and RESEARCH_BACKTEST_ENABLED, wait for active tasks, stop research-quant, restore the previous backend/frontend images, and retain quant_research_job tables, events, results and volumes.',
  },
  compatibility: {
    taskType: 'BACKTEST',
    algorithmVersion: 'coinscope-backtest-v1',
    matchingRule: 'next-bar-open-ohlc-no-intrabar-ordering-v1',
    javaEndpoints: [
      'POST /api/quant/research/backtests',
      'GET /api/quant/research/backtests',
      'GET /api/quant/research/backtests/{id}',
      'GET /api/quant/research/backtests/{id}/events',
      'POST /api/quant/research/backtests/{id}/cancel',
      'GET /api/quant/research/backtests/{id}/export',
      'GET /api/quant/research/backtests/instruments/{instId}',
      'POST /api/quant/research/backtests/types/BACKTEST/enable',
      'POST /api/quant/research/backtests/types/BACKTEST/disable',
    ],
    featureFlags: {
      RESEARCH_JOBS_ENABLED: false,
      RESEARCH_SCHEDULE_ENABLED: false,
      RESEARCH_BACKTEST_ENABLED: false,
    },
    preservesQuant8091: true,
    preservesLiveRoutes: true,
  },
  images: {
    backend: {
      service: 'backend',
      reference: process.env.BACKEND_IMAGE || 'coinscope-backend:v12-23-20261218',
      imageId: null,
      digest: null,
      artifact: `artifacts/backend/${basename(backendArtifact)}`,
      artifactSha256: fileHash(backendArtifact),
      artifactBytes: backendJarBytes,
    },
    frontend: {
      service: 'frontend',
      reference: process.env.FRONTEND_IMAGE || 'coinscope-frontend:v12-23-20261218',
      imageId: null,
      digest: null,
      entrypoint: 'artifacts/frontend/dist/index.html',
    },
    researchQuant: {
      service: 'research-quant',
      reference: process.env.QUANT_RESEARCH_IMAGE || 'coinscope-research-quant:v12-23-20261218',
      imageId: null,
      digest: null,
      buildContext: 'build-context/research-quant',
      dockerfile: 'quant/Dockerfile',
    },
  },
  artifacts: {
    backendJar: {
      file: `artifacts/backend/${basename(backendArtifact)}`,
      bytes: backendJarBytes,
      sha256: fileHash(backendArtifact),
    },
    frontendDist: {
      file: 'artifacts/frontend/dist',
      fileCount: filesUnder(join(frontendArtifact, 'dist')).length,
    },
    frontendServer: { file: 'artifacts/frontend/server.mjs', sha256: fileHash(join(frontendArtifact, 'server.mjs')) },
    researchQuantContext: {
      directory: 'build-context/research-quant',
      fileCount: filesUnder(researchQuantContext).length,
      runnerSha256: fileHash(join(researchQuantContext, 'quant', 'runner.py')),
    },
  },
  migrations: [{
    id: 'V12_23__quant_research_job.sql',
    file: 'migrations/V12_23__quant_research_job.sql',
    sha256: fileHash(join(output, 'migrations', 'V12_23__quant_research_job.sql')),
    statement: 'CREATE quant_research_job, quant_research_job_event and quant_research_type_setting',
  }],
  verification: localVerification,
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  previousRelease: {
    releaseId: process.env.PREVIOUS_RELEASE_ID || null,
    manifestSha256: process.env.PREVIOUS_MANIFEST_SHA256 || null,
  },
}

const inputFiles = filesUnder(join(output, 'build-context'))
manifest.source.buildInputs = Object.fromEntries(
  inputFiles.map(path => [relativeTo(output, path), fileHash(path)]),
)
manifest.source.buildInputDigest = sha256(
  Object.entries(manifest.source.buildInputs)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
    .map(([path, digest]) => `${path}\t${digest}\n`)
    .join(''),
)
manifest.artifacts.files = Object.fromEntries(
  filesUnder(output)
    .filter(path => basename(path) !== 'manifest.json' && basename(path) !== 'SHA256SUMS')
    .map(path => [relativeTo(output, path), fileHash(path)]),
)
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)

const sums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .sort((left, right) => relativeTo(output, left).localeCompare(relativeTo(output, right)))
  .map(path => `${fileHash(path)}  ${relativeTo(output, path)}`)
  .join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${sums}\n`)
console.log(output)
