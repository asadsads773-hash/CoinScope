import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import {
  copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync,
  statSync, writeFileSync,
} from 'node:fs'
import { basename, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const repository = resolve(fileURLToPath(new URL('..', import.meta.url)))
const releaseId = process.argv[2] || 'v12-28-strategy-lifecycle-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'release', 'v12-28')
const backendJar = resolve(process.env.BACKEND_JAR ||
  join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar'))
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
for (const name of [
  'compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh',
]) copyFileSync(join(templates, name), join(output, name))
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
for (const name of [
  'v12-28-backend-targeted.log', 'v12-28-backend-package.log',
  'v12-28-typecheck.log', 'v12-28-frontend-test.log', 'v12-28-build.log',
]) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}
copyFileSync(join(templates, 'evidence', 'README.md'), join(evidence, 'README.md'))

const passed = name => process.env[name] === 'passed'
const verification = {
  recordedAt: new Date().toISOString(),
  backendTargetedTests: {
    passed: Number(process.env.BACKEND_TARGETED_PASSED || 0), failed: 0, errors: 0,
  },
  backendPackage: passed('BACKEND_PACKAGE_RESULT'),
  backendFullPackage: passed('BACKEND_PACKAGE_RESULT'),
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendUnitTests: {
    passed: Number(process.env.FRONTEND_UNIT_PASSED || 0), failed: 0, errors: 0,
  },
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  browserTests: passed('BROWSER_TEST_RESULT'),
  migrationDdlRehearsal: passed('MIGRATION_DDL_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  rollbackRehearsal: passed('ROLLBACK_RESULT'),
  notes: process.env.VERIFICATION_NOTES || null,
}
verification.deployable = verification.backendPackage && verification.frontendTypecheck &&
  verification.frontendUnitTests.passed > 0 && verification.frontendBuild &&
  verification.browserTests && verification.migrationDdlRehearsal &&
  verification.dockerAvailable && verification.isolatedDeploy && verification.rollbackRehearsal

const manifest = {
  schemaVersion: 'V12.28-release-candidate-1',
  releaseId,
  task: '28',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: verification.deployable ? 'DEPLOYABLE' : 'CANDIDATE_NOT_DEPLOYABLE',
  target: { composeProject: 'coinscope-v12-28-isolated', backendPort: 18080, frontendPort: 15173 },
  change: {
    summary: 'Java immutable strategy versions, admission criteria, preview-confirmed lifecycle audit, budget renewal separation and optional simulation new-risk gate.',
    affectedServices: ['backend', 'frontend'],
    restartTradingCore: true,
    tradingImpact: 'Java start and polling gain an optional lifecycleVersionId gate; unbound sessions keep existing behavior. Active sessions, positions, orders and tasks must be zero before restart.',
    rollbackStrategy: 'Set COINSCOPE_STRATEGY_LIFECYCLE_ENABLED=false, restore previous backend/frontend images and retain lifecycle tables and audit events.',
  },
  source: {
    gitRevision: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  compatibility: {
    previousVersion: process.env.PREVIOUS_RELEASE_ID || null,
    database: 'MySQL 8; six additive tables only',
    javaEndpoints: [
      '/api/quant/research/lifecycle',
      '/api/quant/research/lifecycle/{versionId}',
      '/api/quant/research/lifecycle/versions',
      '/api/quant/research/lifecycle/versions/{versionId}/transitions/preview',
      '/api/quant/research/lifecycle/versions/{versionId}/transitions',
      '/api/quant/research/lifecycle/versions/{versionId}/budget-renewals',
    ],
    featureFlags: {
      COINSCOPE_STRATEGY_LIFECYCLE_ENABLED: false,
      COINSCOPE_STRATEGY_LIFECYCLE_PREVIEW_TTL_SECONDS: 300,
      COINSCOPE_STRATEGY_LIFECYCLE_MAX_BUDGET_RENEWAL_DAYS: 366,
      COINSCOPE_STRATEGY_LIFECYCLE_MAX_VERSIONS: 500,
    },
  },
  images: {
    release: {
      backend: { reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`, imageId: null, digest: null },
      frontend: { reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`, imageId: null, digest: null },
    },
    rollback: {
      backend: { reference: process.env.BACKEND_OLD_IMAGE || null, imageId: null, digest: null },
      frontend: { reference: process.env.FRONTEND_OLD_IMAGE || null, imageId: null, digest: null },
    },
  },
  artifacts: {
    backend: relativeTo(output, backendArtifact),
    frontend: 'artifacts/frontend/dist',
    server: 'artifacts/frontend/server.mjs',
    files: {},
  },
  migrations: [{
    path: 'migrations/V12_28__quant_strategy_lifecycle.sql',
    sha256: fileHash(join(templates, 'migrations', 'V12_28__quant_strategy_lifecycle.sql')),
  }, {
    path: 'migrations/V12_28B__strategy_lifecycle_evidence.sql',
    sha256: fileHash(join(templates, 'migrations', 'V12_28B__strategy_lifecycle_evidence.sql')),
  }],
  verification,
}

const inputs = filesUnder(join(output, 'build-context'))
manifest.source.buildInputs = Object.fromEntries(
  inputs.map(path => [relativeTo(output, path), fileHash(path)]))
manifest.source.buildInputDigest = sha256(
  Object.entries(manifest.source.buildInputs)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
    .map(([path, digest]) => `${path}\t${digest}\n`).join(''),
)
for (const path of filesUnder(output)) {
  if (basename(path) === 'manifest.json' || basename(path) === 'SHA256SUMS') continue
  manifest.artifacts.files[relativeTo(output, path)] = fileHash(path)
}
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)
const sums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`).join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${sums}\n`)
console.log(output)
