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
const releaseId = process.argv[2] || 'v12-22-price-behavior-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'release', 'v12-22')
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

mkdirSync(output, { recursive: true })
for (const name of ['compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh']) {
  copyFileSync(join(templates, name), join(output, name))
}
mkdirSync(join(output, 'migrations'), { recursive: true })
cpSync(join(templates, 'migrations'), join(output, 'migrations'), { recursive: true })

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
  'v12-22-backend-targeted.log',
  'v12-22-backend-package.log',
  'v12-22-typecheck.log',
  'v12-22-frontend-test.log',
  'v12-22-build.log',
  'v12-22-browser.log',
  'v12-22-migration-rehearsal.log',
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
  backendFullPackage: passed('BACKEND_PACKAGE_RESULT'),
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendUnitTests: passed('FRONTEND_UNIT_RESULT'),
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  browserTests: passed('BROWSER_TEST_RESULT'),
  migrationDdlRehearsal: passed('MIGRATION_REHEARSAL_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  rollbackRehearsal: passed('ROLLBACK_RESULT'),
  reUpgradeRehearsal: passed('REUPGRADE_RESULT'),
  deployable: false,
  browserExecutable: process.env.BROWSER_EXECUTABLE || null,
  notes: process.env.VERIFICATION_NOTES || null,
}
verification.deployable = verification.backendTargetedTests && verification.backendFullPackage
  && verification.frontendTypecheck && verification.frontendUnitTests && verification.frontendBuild
  && verification.browserTests && verification.migrationDdlRehearsal && verification.dockerAvailable
  && verification.isolatedDeploy && verification.rollbackRehearsal && verification.reUpgradeRehearsal
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const migrationName = 'V12_22__price_behavior_research.sql'
const migrationPath = join(output, 'migrations', migrationName)
const gitHead = (() => {
  try {
    return execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim()
  } catch {
    return null
  }
})()
const dirty = (() => {
  try {
    return execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0
  } catch {
    return true
  }
})()
const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '22',
  status: verification.deployable ? 'DEPLOYABLE' : 'CANDIDATE_NOT_DEPLOYABLE',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  target: {
    composeProject: process.env.COMPOSE_PROJECT_NAME || 'coinscope-v12-22-isolated',
    backendService: 'backend',
    backendPort: Number(process.env.BACKEND_PORT || 18082),
    frontendService: 'frontend',
    frontendPort: Number(process.env.FRONTEND_PORT || 15175),
    loopbackOnly: true,
  },
  source: {
    gitHead,
    gitDirty: dirty,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Add read-only price behavior research over persisted 07/08 market_structure_observation records: per-observation forward-window outcomes, market/direction summary, task registry with idempotency and reopen, and independent PRICE_BEHAVIOR type disable.',
    affectedServices: ['backend', 'frontend'],
    migrations: [migrationName],
    prerequisiteMigrations: [
      'market_structure_observation runtime table from 07/08 (no standalone migration file)'
    ],
    restartTradingCore: false,
    backendRestartRequired: true,
    tradingImpact: 'Research-only. New routes read stored 07/08 observations and closed market bars; they do not read credentials, call private exchange endpoints, or place/cancel/close/leverage orders. Backend image replacement requires active session/order screening before apply.',
    rollbackStrategy: 'Set COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED, COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED and COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED to false, disable PRICE_BEHAVIOR, restore previous backend/frontend images, keep all six tables and rows.',
  },
  compatibility: {
    taskType: 'PRICE_BEHAVIOR',
    algorithmVersion: 'price-behavior-v1',
    javaEndpoints: [
      '/api/quant/research/price-behavior/status',
      '/api/quant/research/price-behavior/summary',
      '/api/quant/research/price-behavior/observations',
      '/api/quant/research/price-behavior/observations/{id}',
      '/api/quant/research/price-behavior/tasks',
      '/api/quant/research/price-behavior/tasks/{id}',
      '/api/quant/research/price-behavior/tasks/{id}/events',
      '/api/quant/research/price-behavior/types',
      '/api/quant/research/price-behavior/types/PRICE_BEHAVIOR/enable',
      '/api/quant/research/price-behavior/types/PRICE_BEHAVIOR/disable',
    ],
    upstream: {
      opportunityTable: 'market_structure_observation',
      zoneVersion: 'zones-v1',
      preservesQuant8091: true,
      preservesLiveRoutes: true,
    },
    featureFlags: {
      COINSCOPE_PRICE_BEHAVIOR_READ_ENABLED: false,
      COINSCOPE_PRICE_BEHAVIOR_RUN_ENABLED: false,
      COINSCOPE_PRICE_BEHAVIOR_SCHEDULE_ENABLED: false,
      COINSCOPE_PRICE_BEHAVIOR_FORWARD_BARS: 6,
      COINSCOPE_PRICE_BEHAVIOR_MAX_OBSERVATIONS: 200,
      COINSCOPE_PRICE_BEHAVIOR_MAX_RANGE_DAYS: 31,
      COINSCOPE_PRICE_BEHAVIOR_LEASE_MS: 120000,
      COINSCOPE_PRICE_BEHAVIOR_MAX_ATTEMPTS: 3,
    },
    evidence: null,
  },
  images: {
    backend: {
      service: 'backend',
      reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`,
      imageId: process.env.BACKEND_IMAGE_ID || null,
      digest: process.env.BACKEND_IMAGE_DIGEST || null,
      platform: 'linux/amd64',
      archive: process.env.BACKEND_ARCHIVE || null,
      archiveSha256: process.env.BACKEND_ARCHIVE_SHA256 || null,
    },
    backendRollback: {
      service: 'backend',
      reference: process.env.BACKEND_OLD_IMAGE || 'coinscope-backend:v12-20-20261218',
      imageId: process.env.BACKEND_OLD_IMAGE_ID || null,
      digest: process.env.BACKEND_OLD_IMAGE_DIGEST || null,
      platform: 'linux/amd64',
      archive: process.env.BACKEND_OLD_ARCHIVE || null,
      archiveSha256: process.env.BACKEND_OLD_ARCHIVE_SHA256 || null,
    },
    frontend: {
      service: 'frontend',
      reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`,
      imageId: process.env.FRONTEND_IMAGE_ID || null,
      digest: process.env.FRONTEND_IMAGE_DIGEST || null,
      platform: 'linux/amd64',
      archive: process.env.FRONTEND_ARCHIVE || null,
      archiveSha256: process.env.FRONTEND_ARCHIVE_SHA256 || null,
      serverCommand: ['node', 'server.mjs'],
    },
    frontendRollback: {
      service: 'frontend',
      reference: process.env.FRONTEND_OLD_IMAGE || 'coinscope-frontend:v12-20-20261218',
      imageId: process.env.FRONTEND_OLD_IMAGE_ID || null,
      digest: process.env.FRONTEND_OLD_IMAGE_DIGEST || null,
      platform: 'linux/amd64',
      archive: process.env.FRONTEND_OLD_ARCHIVE || null,
      archiveSha256: process.env.FRONTEND_OLD_ARCHIVE_SHA256 || null,
      serverCommand: ['node', 'server.mjs'],
    },
  },
  artifacts: {
    files: {},
    buildContext: 'build-context',
    backendJar: relativeTo(output, backendArtifact),
    frontendDist: relativeTo(output, join(frontendArtifact, 'dist')),
  },
  migrations: [
    {
      id: migrationName,
      file: `migrations/${migrationName}`,
      sha256: fileHash(migrationPath),
      appliedAt: null,
      statement: 'CREATE TABLE IF NOT EXISTS price_behavior_task, price_behavior_task_event, price_behavior_type_setting, price_behavior_observation, price_behavior_observation_revision, price_behavior_task_sample',
    },
  ],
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
  manifest.artifacts.files[relativeTo(output, path)] = fileHash(path)
}
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)

const checksums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`)
  .join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${checksums}\n`)
console.log(output)
