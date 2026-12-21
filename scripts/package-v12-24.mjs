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
const releaseId = process.argv[2] || 'v12-24-factor-mining-20261218-2'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'release', 'v12-24')
const backendJar = join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
const frontendDist = join(repository, 'frontend', 'dist')
if (!existsSync(backendJar)) throw Error(`backend jar not found: ${backendJar}`)
if (!existsSync(frontendDist)) throw Error(`frontend dist not found: ${frontendDist}`)

const sha256 = data => createHash('sha256').update(data).digest('hex')
const fileHash = path => sha256(readFileSync(path))
const posix = path => path.split(sep).join('/')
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
const copyUnless = (source, target, predicate) => {
  cpSync(source, target, {
    recursive: statSync(source).isDirectory(),
    filter: path => !predicate(path),
  })
}

mkdirSync(output, { recursive: true })
for (const name of ['compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh']) {
  copyFileSync(join(templates, name), join(output, name))
}
cpSync(join(templates, 'migrations'), join(output, 'migrations'), { recursive: true })

const rootContext = join(output, 'build-context', 'repo')
const backendContext = join(rootContext, 'backend')
mkdirSync(backendContext, { recursive: true })
copyFileSync(join(repository, 'backend', 'pom.xml'), join(backendContext, 'pom.xml'))
copyFileSync(join(repository, 'backend', 'Dockerfile'), join(backendContext, 'Dockerfile'))
copyUnless(join(repository, 'backend', 'src'), join(backendContext, 'src'),
  path => path.includes(`${sep}target${sep}`))

const quantContext = join(rootContext, 'quant')
mkdirSync(quantContext, { recursive: true })
copyUnless(join(repository, 'quant'), join(quantContext),
  path => path.includes(`${sep}__pycache__${sep}`) || path.endsWith('.pyc'))
copyUnless(join(repository, 'integrations', 'vnpy-cta', 'runtime'),
  join(rootContext, 'integrations', 'vnpy-cta', 'runtime'),
  path => path.includes(`${sep}__pycache__${sep}`) || path.endsWith('.pyc'))

const frontendContext = join(output, 'build-context', 'frontend')
mkdirSync(frontendContext, { recursive: true })
for (const name of [
  '.dockerignore', 'Dockerfile', 'index.html', 'package-lock.json', 'package.json',
  'server.mjs', 'tsconfig.json', 'vite.config.js', 'config', 'public', 'src',
]) {
  const source = join(repository, 'frontend', name)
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
const quantArtifact = join(output, 'artifacts', 'quant')
mkdirSync(quantArtifact, { recursive: true })
for (const name of ['Dockerfile', 'requirements.txt', 'server.py', 'factor_scan.py']) {
  copyFileSync(join(repository, 'quant', name), join(quantArtifact, name))
}

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
for (const name of [
  'v12-24-python-test.log',
  'v12-24-backend-isolated-test.log',
  'v12-24-migration-test.log',
  'v12-24-auth-targeted.log',
  'v12-24-backend-package.log',
  'v12-24-typecheck.log',
  'v12-24-frontend-test.log',
  'v12-24-build.log',
]) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}

const passed = name => process.env[name] === 'passed'
const verification = {
  recordedAt: new Date().toISOString(),
  backendTargetedTests: passed('BACKEND_TEST_RESULT'),
  pythonTests: passed('PYTHON_TEST_RESULT'),
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendUnitTests: passed('FRONTEND_UNIT_RESULT'),
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  backendPackage: passed('BACKEND_PACKAGE_RESULT'),
  migrationRehearsal: passed('MIGRATION_REHEARSAL_RESULT'),
  localScheduledMethodTest: passed('LOCAL_SCHEDULED_TEST_RESULT'),
  localWorkerLeaseRecoveryTest: passed('LOCAL_WORKER_RECOVERY_TEST_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  scheduledRun: passed('ISOLATED_SCHEDULED_RUN_RESULT'),
  workerRecovery: passed('ISOLATED_WORKER_RECOVERY_RESULT'),
  rollbackRehearsal: passed('ROLLBACK_RESULT'),
  notes: process.env.VERIFICATION_NOTES || 'Local H2 and mocked compute-service verification only; Docker and isolated deployment not executed.',
}
const deployable = verification.dockerAvailable && verification.isolatedDeploy &&
  verification.scheduledRun && verification.workerRecovery && verification.rollbackRehearsal
verification.deployable = deployable
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '24',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: deployable ? 'ISOLATED_VERIFIED_CANDIDATE' : 'CANDIDATE_NOT_DEPLOYABLE',
  target: {
    composeProject: 'coinscope-v12-24-isolated',
    quantService: 'quant',
    quantPort: 18091,
    backendService: 'backend',
    backendPort: 18080,
    frontendService: 'frontend',
    frontendPort: 15173,
    loopbackOnly: true,
  },
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Persist bounded scheduled factor-mining tasks, lease-based recovery, whitelist search evidence, cost-adjusted contributions, multiplicity control and duplicate hypothesis reuse.',
    affectedServices: ['quant', 'backend', 'frontend'],
    migrations: ['V12_24__quant_factor_task.sql'],
    restartTradingCore: true,
    tradingImpact: 'Backend restart may interrupt strategy supervision. Check active demo/real sessions, positions and pending orders before any separately authorized deployment. This package never places, cancels, closes, changes leverage or enables a strategy.',
    rollbackStrategy: 'Set COINSCOPE_FACTOR_TASKS_ENABLED=false and COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED=false, restore previous quant/backend/frontend images, retain quant_factor_* tables and task history, and leave /api/quant/factors/scan unchanged.',
  },
  compatibility: {
    javaEndpoints: [
      '/api/quant/research/factor-scan/jobs',
      '/api/quant/research/factor-scan/jobs/{id}',
      '/api/quant/research/factor-scan/jobs/{id}/cancel',
      '/api/quant/research/factor-scan/jobs/{id}/disable',
      '/api/quant/research/factor-scan/jobs/{id}/enable',
      '/api/quant/research/factor-scan/schedule',
    ],
    legacyEndpoints: ['/api/quant/factors/scan', '/live/*'],
    featureFlags: {
      COINSCOPE_FACTOR_TASKS_ENABLED: false,
      COINSCOPE_FACTOR_TASKS_SCHEDULE_ENABLED: false,
      COINSCOPE_FACTOR_TASKS_MAX_HYPOTHESES: 24,
      COINSCOPE_FACTOR_TASKS_MAX_DURATION_MS: 15000,
    },
    evidence: null,
  },
  images: {
    release: {
      quant: { reference: process.env.QUANT_IMAGE || `coinscope-quant:${releaseId}`, imageId: null, digest: null },
      backend: { reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`, imageId: null, digest: null },
      frontend: { reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`, imageId: null, digest: null },
    },
    rollback: {
      quant: { reference: process.env.QUANT_OLD_IMAGE || null, imageId: null, digest: null },
      backend: { reference: process.env.BACKEND_OLD_IMAGE || null, imageId: null, digest: null },
      frontend: { reference: process.env.FRONTEND_OLD_IMAGE || null, imageId: null, digest: null },
    },
  },
  migrations: [{
    id: 'V12_24__quant_factor_task.sql',
    file: 'migrations/V12_24__quant_factor_task.sql',
    sha256: fileHash(join(output, 'migrations', 'V12_24__quant_factor_task.sql')),
    appliedAt: null,
    statement: 'CREATE TABLE IF NOT EXISTS quant_factor_*',
  }],
  artifacts: {
    files: {},
    backendJar: relativeTo(output, backendArtifact),
    frontendEntry: relativeTo(output, join(frontendArtifact, 'dist', 'index.html')),
    quantFiles: ['Dockerfile', 'requirements.txt', 'server.py', 'factor_scan.py'],
  },
  verification,
  previousRelease: {
    releaseId: process.env.PREVIOUS_RELEASE_ID || null,
    manifestSha256: process.env.PREVIOUS_MANIFEST_SHA256 || null,
  },
}

const inputFiles = filesUnder(join(output, 'build-context'))
manifest.source.buildInputs = Object.fromEntries(
  inputFiles.map(path => [relativeTo(output, path), fileHash(path)]))
manifest.source.buildInputDigest = sha256(
  Object.entries(manifest.source.buildInputs)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
    .map(([path, digest]) => `${path}\t${digest}\n`)
    .join(''),
)
for (const path of filesUnder(output)) {
  if (basename(path) === 'manifest.json' || basename(path) === 'SHA256SUMS') continue
  const relativePath = relativeTo(output, path)
  if (!relativePath.startsWith('evidence/local-verification.json')) {
    manifest.artifacts.files[relativePath] = fileHash(path)
  }
}
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)

const checksums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`)
  .join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${checksums}\n`)
console.log(output)
