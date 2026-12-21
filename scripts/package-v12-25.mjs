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
const releaseId = process.argv[2] || 'v12-25-multifactor-fusion-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'scripts', 'v12-25-release')
const backendJar = join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
const frontendDist = join(repository, 'frontend', 'dist')
const sourceOnlyBlocked = process.env.SOURCE_ONLY_BLOCKED === '1'
if (!sourceOnlyBlocked && !existsSync(backendJar)) throw Error(`backend jar not found: ${backendJar}`)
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
const excluded = path => {
  const pieces = path.split(sep)
  return pieces.includes('node_modules') || pieces.includes('__pycache__') || pieces.includes('dist')
    || pieces.includes('target') || pieces.includes('output') || basename(path).startsWith('.env')
    || basename(path).endsWith('.pyc') || basename(path).endsWith('.pem')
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
  cpSync(source, join(frontendContext, name), { recursive: statSync(source).isDirectory(), filter: path => !excluded(path) })
}

const quantContext = join(output, 'build-context', 'quant')
mkdirSync(quantContext, { recursive: true })
cpSync(join(repository, 'quant'), join(quantContext, 'quant'), {
  recursive: true,
  filter: path => !excluded(path) && !basename(path).endsWith('.sqlite')
    && !basename(path).endsWith('.sqlite3'),
})
const runtime = join(repository, 'integrations', 'vnpy-cta', 'runtime')
if (!existsSync(runtime)) throw Error(`quant runtime missing: ${runtime}`)
cpSync(runtime, join(quantContext, 'integrations', 'vnpy-cta', 'runtime'), {
  recursive: true, filter: path => !excluded(path),
})

let backendArtifact = null
if (!sourceOnlyBlocked) {
  backendArtifact = join(output, 'artifacts', 'backend', basename(backendJar))
  mkdirSync(join(output, 'artifacts', 'backend'), { recursive: true })
  copyFileSync(backendJar, backendArtifact)
}
const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive: true })
cpSync(frontendDist, join(frontendArtifact, 'dist'), { recursive: true })
copyFileSync(join(repository, 'frontend', 'server.mjs'), join(frontendArtifact, 'server.mjs'))
const quantArtifact = join(output, 'artifacts', 'quant')
mkdirSync(quantArtifact, { recursive: true })
for (const name of ['server.py', 'factor_scan.py', 'fusion_experiment.py', 'multifactor_fusion.py',
  'requirements.txt', 'Dockerfile']) {
  copyFileSync(join(repository, 'quant', name), join(quantArtifact, name))
}

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
const logNames = [
  'v12-25-python.log',
  'v12-25-backend-targeted.log',
  'v12-25-backend-auth.log',
  'v12-25-backend-package.log',
  'v12-25-current-repo-compile-blocker.log',
  'v12-25-typecheck.log',
  'v12-25-frontend-test.log',
  'v12-25-build.log',
  'v12-25-browser.log',
]
for (const name of logNames) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}

const passed = name => process.env[name] === 'passed'
const verification = {
  recordedAt: new Date().toISOString(),
  pythonTargetedTests: passed('PYTHON_TEST_RESULT'),
  backendTargetedTests: passed('BACKEND_TEST_RESULT'),
  backendPackage: passed('BACKEND_PACKAGE_RESULT'),
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendUnitTests: passed('FRONTEND_UNIT_RESULT'),
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  browserTests: passed('BROWSER_TEST_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  rollback: passed('ROLLBACK_RESULT'),
  browserExecutable: process.env.BROWSER_EXECUTABLE || null,
  notes: process.env.VERIFICATION_NOTES || null,
}
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const deployable = verification.dockerAvailable && verification.isolatedDeploy && verification.rollback
const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '25',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: deployable ? 'ISOLATED_VERIFIED_CANDIDATE'
    : sourceOnlyBlocked ? 'SOURCE_ONLY_BLOCKED_NOT_DEPLOYABLE' : 'CANDIDATE_NOT_DEPLOYABLE',
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Add deterministic multi-factor fusion with locked factor registry, training-only weights and correlations, single-factor, leave-one-out and same-direction/same-exposure benchmarks, plus persistent task reopen and item disable.',
    affectedServices: ['quant', 'backend', 'frontend'],
    migrations: [],
    prerequisiteMigrations: [
      '20C quant_research_job / quant_research_job_event / quant_research_type_setting schema',
      '24 factor_scan.FACTOR_REGISTRY methodVersion=1',
    ],
    restartTradingCore: true,
    tradingImpact: 'Restarting quant can interrupt existing /live/* sessions; isolated rehearsal only until separately authorized. No order, credential, account or strategy-affecting operation is included.',
    rollbackStrategy: 'set COINSCOPE_FUSION_EXPERIMENT_ENABLED=false, restore previous quant/backend/frontend images, retain quant_research_job* tables, type setting and results',
    blockers: sourceOnlyBlocked ? [
      'Current repository backend compilation is blocked by parallel QuantResearchJobService checked-exception errors; no backend JAR is included.',
      'Isolated compatibility copy compiled and ran item-25 tests only; package build context remains the current repository source and must be rebuilt after the prerequisite compiles.',
    ] : [],
  },
  compatibility: {
    javaEndpoints: [
      '/api/quant/research/fusion/settings',
      '/api/quant/research/fusion/experiments',
      '/api/quant/research/fusion/experiments/{taskId}',
    ],
    pythonEndpoint: '/factors/fusion',
    legacyEndpointsPreserved: ['/api/quant/fusion', '/live/*', '/health', '/factors/scan'],
    featureFlags: {
      COINSCOPE_FUSION_EXPERIMENT_ENABLED: false,
      COINSCOPE_FUSION_EXPERIMENT_MAX_RECORDS: 50,
      COINSCOPE_FUSION_EXPERIMENT_LEASE_MS: 180000,
    },
    workerStarted: false,
  },
  images: {
    quant: {
      reference: process.env.QUANT_IMAGE || `coinscope-quant:${releaseId}`,
      imageId: null,
      digest: null,
      buildContext: 'build-context/quant',
    },
    backend: {
      reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`,
      imageId: null,
      digest: null,
      artifact: backendArtifact ? `artifacts/backend/${basename(backendJar)}` : null,
    },
    frontend: {
      reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`,
      imageId: null,
      digest: null,
      entrypoint: relativeTo(output, join(frontendArtifact, 'dist', 'index.html')),
    },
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

const checksums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`)
  .join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${checksums}\n`)
console.log(output)
