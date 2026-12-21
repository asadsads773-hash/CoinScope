import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import {
  copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync,
} from 'node:fs'
import { basename, isAbsolute, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const repository = resolve(fileURLToPath(new URL('..', import.meta.url)))
const releaseId = process.argv[2] || 'v12-26-out-of-sample-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) {
  const releases = resolve(repository, 'output', 'releases')
  const scoped = relative(releases, output)
  if (process.env.FORCE_REPACKAGE !== 'true' || scoped.startsWith('..') || isAbsolute(scoped)) {
    throw Error(`release directory already exists: ${output}`)
  }
  rmSync(output, { recursive: true, force: true })
}
const templates = join(repository, 'scripts', 'v12-26-release')
const backendJar = join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
const frontendDist = join(repository, 'frontend', 'dist')
if (!existsSync(frontendDist)) throw Error(`frontend dist not found: ${frontendDist}`)
const newestSource = paths => Math.max(...paths.map(path => statSync(path).mtimeMs))
const backendInputs = [
  join(repository, 'backend', 'src', 'main', 'java', 'com', 'stockvision', 'quant',
    'QuantOutOfSampleService.java'),
  join(repository, 'backend', 'src', 'main', 'java', 'com', 'stockvision', 'auth',
    'AuthSecurityConfiguration.java'),
  join(repository, 'backend', 'src', 'main', 'resources', 'db', 'migration',
    'V12_26__quant_out_of_sample.sql'),
]
const backendJarFresh = existsSync(backendJar)
  && statSync(backendJar).mtimeMs >= newestSource(backendInputs)
const blockedCandidate = process.env.ALLOW_BLOCKED_CANDIDATE === 'true'
if (!backendJarFresh && !blockedCandidate) {
  throw Error('backend jar is missing or older than item-26 sources; finish a clean backend package or set ALLOW_BLOCKED_CANDIDATE=true')
}
const frontendInputs = [
  join(repository, 'frontend', 'src', 'components', 'QuantOutOfSamplePanel.vue'),
  join(repository, 'frontend', 'src', 'utils', 'outOfSample.js'),
  join(repository, 'frontend', 'src', 'views', 'QuantResearchView.vue'),
]
if (statSync(join(frontendDist, 'index.html')).mtimeMs < newestSource(frontendInputs)) {
  throw Error('frontend dist is older than item-26 sources; rebuild before creating release')
}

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
const passed = name => process.env[name] === 'passed'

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
  cpSync(source, join(frontendContext, name), {
    recursive: statSync(source).isDirectory(),
    filter: path => !path.includes(`${sep}node_modules${sep}`) && !path.includes(`${sep}dist${sep}`),
  })
}

const quantContext = join(output, 'build-context', 'quant-context')
mkdirSync(quantContext, { recursive: true })
cpSync(join(repository, 'quant'), join(quantContext, 'quant'), {
  recursive: true,
  filter: path => !path.includes(`${sep}__pycache__${sep}`) && !path.endsWith('.pyc')
    && !path.includes(`${sep}output${sep}`),
})
cpSync(join(repository, 'integrations', 'vnpy-cta', 'runtime'),
  join(quantContext, 'integrations', 'vnpy-cta', 'runtime'), {
    recursive: true,
    filter: path => !path.includes(`${sep}__pycache__${sep}`) && !path.endsWith('.pyc'),
  })

const migrations = join(output, 'migrations')
mkdirSync(migrations, { recursive: true })
copyFileSync(
  join(repository, 'backend', 'src', 'main', 'resources', 'db', 'migration',
    'V12_26__quant_out_of_sample.sql'),
  join(migrations, 'V12_26__quant_out_of_sample.sql'),
)

const backendArtifact = backendJarFresh
  ? join(output, 'artifacts', 'backend', basename(backendJar))
  : null
if (backendArtifact) {
  mkdirSync(join(output, 'artifacts', 'backend'), { recursive: true })
  copyFileSync(backendJar, backendArtifact)
}
const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive: true })
cpSync(frontendDist, join(frontendArtifact, 'dist'), { recursive: true })
copyFileSync(join(repository, 'frontend', 'server.mjs'), join(frontendArtifact, 'server.mjs'))

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
for (const name of [
  'v12-26-python-tests.log',
  'v12-26-java-targeted.log',
  'v12-26-java-package.log',
  'v12-26-backend-compile-blocker.log',
  'v12-26-typecheck.log',
  'v12-26-frontend-test.log',
  'v12-26-frontend-full-test.log',
  'v12-26-build.log',
  'v12-26-browser.log',
]) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}

const verification = {
  recordedAt: new Date().toISOString(),
  pythonTests: passed('PYTHON_TEST_RESULT'),
  backendTargetedTests: passed('BACKEND_TEST_RESULT'),
  backendTargetedEvidence: process.env.BACKEND_TEST_EVIDENCE || null,
  backendPackage: passed('BACKEND_PACKAGE_RESULT'),
  backendArtifactIncluded: backendJarFresh,
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendTargetedTests: passed('FRONTEND_TEST_RESULT'),
  frontendFullTests: passed('FRONTEND_FULL_RESULT'),
  frontendFullTestNote: process.env.FRONTEND_FULL_NOTE || null,
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  browserTests: passed('BROWSER_TEST_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  rollback: passed('ROLLBACK_RESULT'),
  formalHoldoutOpened: false,
  notes: process.env.VERIFICATION_NOTES || null,
}
writeFileSync(join(evidence, 'local-verification.json'),
  `${JSON.stringify(verification, null, 2)}\n`)

const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '26',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: !backendJarFresh ? 'BUILD_BLOCKED_CANDIDATE'
    : verification.dockerAvailable && verification.isolatedDeploy && verification.rollback
      ? 'ISOLATED_VERIFIED_CANDIDATE' : 'CANDIDATE_NOT_DEPLOYABLE',
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' })
      .trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Add locked walk-forward out-of-sample tasks with immutable versions, train-only standardization, global consumed-holdout ledger, durable view logs, one-item disable and Vue re-open UI.',
    affectedServices: ['quant', 'backend', 'frontend'],
    migrations: ['V12_26__quant_out_of_sample.sql'],
    prerequisiteNote: 'Repository had no runnable 20B/20C task registry; item 26 supplies its own scoped task tables/API and keeps the existing quant:8091 and /live/* contracts.',
    restartTradingCore: true,
    tradingImpact: 'quant/backend restart required; preflight isolated active sessions, positions and orders; no trading write or credential operation is included',
    rollbackStrategy: 'disable COINSCOPE_OOS_ENABLED, restore previous quant/backend/frontend images, retain task/version/holdout-claim/view-log tables',
  },
  compatibility: {
    javaEndpoints: [
      '/api/quant/out-of-sample/tasks',
      '/api/quant/out-of-sample/tasks/{taskId}/runs',
      '/api/quant/out-of-sample/tasks/{taskId}/holdout',
      '/api/quant/out-of-sample/tasks/{taskId}/disable',
    ],
    quantEndpoint: '/robustness/oos',
    featureFlags: { COINSCOPE_OOS_ENABLED: false },
    evidence: null,
  },
  images: {
    quant: {
      reference: process.env.QUANT_IMAGE || `coinscope-quant:${releaseId}`,
      imageId: null,
      digest: null,
      buildContext: 'build-context/quant-context',
      dockerfile: 'quant/Dockerfile',
    },
    backend: {
      reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`,
      imageId: null,
      digest: null,
      artifact: backendArtifact ? `artifacts/backend/${basename(backendJar)}` : null,
      expectedArtifact: `artifacts/backend/${basename(backendJar)}`,
      artifactIncluded: backendJarFresh,
    },
    frontend: {
      reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`,
      imageId: null,
      digest: null,
      artifact: 'artifacts/frontend/dist/index.html',
    },
  },
  verification: {
    ...verification,
    deployable: backendJarFresh && verification.dockerAvailable
      && verification.isolatedDeploy && verification.rollback,
  },
  previousRelease: {
    releaseId: process.env.PREVIOUS_RELEASE_ID || null,
    manifestSha256: process.env.PREVIOUS_MANIFEST_SHA256 || null,
  },
  artifacts: { files: {} },
}

const buildInputs = [
  ...filesUnder(join(output, 'build-context')),
  ...filesUnder(migrations),
  ...['compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh']
    .map(name => join(output, name)),
]
manifest.source.buildInputs = Object.fromEntries(
  buildInputs.map(path => [relativeTo(output, path), fileHash(path)]))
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
