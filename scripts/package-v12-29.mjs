import { createHash } from 'node:crypto'
import { execFileSync, spawnSync } from 'node:child_process'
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
const releaseId = process.argv[2] || 'v12-29-forward-validation-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'scripts', 'v12-29-release')
const backendJar = join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
const frontendDist = join(repository, 'frontend', 'dist')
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
const jarContainsTask29 = () => {
  if (!existsSync(backendJar)) return false
  const list = spawnSync('jar', ['tf', backendJar], { encoding: 'utf8' })
  return list.status === 0 && list.stdout.includes('QuantForwardValidationService.class')
}

mkdirSync(output, { recursive: true })
for (const name of ['compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'verify.sql', 'release.sh']) {
  copyFileSync(join(templates, name), join(output, name))
}
if (process.platform !== 'win32') cpSync(join(templates, 'release.sh'), join(output, 'release.sh'))

const migrations = join(output, 'migrations')
mkdirSync(migrations, { recursive: true })
const migration = join(repository, 'backend', 'src', 'main', 'resources', 'db', 'migration',
  'V12_29__quant_forward_validation.sql')
copyFileSync(migration, join(migrations, basename(migration)))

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

const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive: true })
cpSync(frontendDist, join(frontendArtifact, 'dist'), { recursive: true })
copyFileSync(join(repository, 'frontend', 'server.mjs'), join(frontendArtifact, 'server.mjs'))

let backendArtifact = null
if (jarContainsTask29()) {
  backendArtifact = join(output, 'artifacts', 'backend', basename(backendJar))
  mkdirSync(join(output, 'artifacts', 'backend'), { recursive: true })
  copyFileSync(backendJar, backendArtifact)
}

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive: true })
const logNames = [
  'v12-29-backend-targeted-live.log',
  'v12-29-backend-compile-failure.log',
  'v12-29-backend-compile-retry.log',
  'v12-29-frontend-typecheck.log',
  'v12-29-frontend-item29-test.log',
  'v12-29-frontend-full-test.log',
  'v12-29-frontend-build.log',
  'v12-29-browser-forward.log',
  'v12-29-browser-full.log',
  'v12-29-release-check.log',
]
for (const name of logNames) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}
const browserSource = join(repository, 'output', 'playwright', 'v12-modules')
for (const name of ['results.json', 'forward-1440.png', 'forward-390.png']) {
  const source = join(browserSource, name)
  if (existsSync(source)) {
    copyFileSync(source, join(evidence, name === 'results.json' ? 'browser-forward-results.json' : name))
  }
}

const passed = name => process.env[name] === 'passed'
const verification = {
  recordedAt: new Date().toISOString(),
  backendTargetedTests: passed('BACKEND_TARGETED_RESULT'),
  backendPackage: passed('BACKEND_PACKAGE_RESULT'),
  frontendTypecheck: passed('FRONTEND_TYPECHECK_RESULT'),
  frontendItem29Tests: passed('FRONTEND_ITEM29_RESULT'),
  frontendFullTests: passed('FRONTEND_FULL_RESULT'),
  frontendBuild: passed('FRONTEND_BUILD_RESULT'),
  browserForward: passed('BROWSER_FORWARD_RESULT'),
  browserFull: passed('BROWSER_FULL_RESULT'),
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: passed('ISOLATED_DEPLOY_RESULT'),
  rollback: passed('ROLLBACK_RESULT'),
  browserExecutable: process.env.BROWSER_EXECUTABLE || null,
  notes: process.env.VERIFICATION_NOTES || null,
  backendBuildBlocker: backendArtifact ? null
    : 'Full Maven compile/package is blocked by unrelated pre-existing research source errors recorded in evidence/v12-29-backend-compile-failure.log.',
}
verification.deployable = Boolean(verification.dockerAvailable && verification.isolatedDeploy
  && verification.rollback && backendArtifact)
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '29',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: !backendArtifact ? 'BUILD_BLOCKED_CANDIDATE'
    : verification.deployable ? 'ISOLATED_VERIFIED_CANDIDATE' : 'CANDIDATE_NOT_DEPLOYABLE',
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Freeze item-29 forward observations before start, match unique post-start demo strategy bills, persist read-only checkpoints, and fail closed on version, attribution, coverage and threshold failures.',
    affectedServices: ['backend', 'frontend'],
    migrations: [{
      file: 'migrations/V12_29__quant_forward_validation.sql',
      sha256: fileHash(migration),
      tables: [
        'quant_forward_observation',
        'quant_forward_observation_sample',
        'quant_forward_order_version',
      ],
    }],
    restartTradingCore: true,
    tradingImpact: 'backend restart required; preflight must verify demo and real sessions, positions, pending orders and tasks; no trading or credential action is included',
    realTradingEnabled: false,
    rollbackStrategy: 'lock read/freeze/sampling flags false, restore previous backend/frontend images, retain all forward observations, samples, order versions and database volumes',
  },
  compatibility: {
    forwardEndpoints: [
      '/api/quant/live/forward-observations',
      '/api/quant/live/forward-observations/*',
      '/api/quant/live/forward-observations/*/sample',
    ],
    featureFlags: {
      COINSCOPE_FORWARD_VALIDATION_READ_ENABLED: false,
      COINSCOPE_FORWARD_VALIDATION_FREEZE_ENABLED: false,
      COINSCOPE_FORWARD_VALIDATION_SAMPLING_ENABLED: false,
    },
    prerequisiteEvidence: [
      'item 15/18 archived demo bills and coverage watermark',
      'stable demo account identity and traceable strategy session/version',
      'item 28 lifecycle admission evidence still requires separate production verification',
    ],
  },
  images: {
    release: {
      backend: process.env.BACKEND_IMAGE || null,
      frontend: process.env.FRONTEND_IMAGE || null,
      backendImageId: null,
      frontendImageId: null,
      digest: null,
    },
    rollback: {
      previousReleaseId: process.env.PREVIOUS_RELEASE_ID || null,
      previousManifestSha256: process.env.PREVIOUS_MANIFEST_SHA256 || null,
      imageId: null,
    },
  },
  artifacts: {
    backend: backendArtifact ? relativeTo(output, backendArtifact) : null,
    frontend: {
      entrypoint: relativeTo(output, join(frontendArtifact, 'dist', 'index.html')),
      server: relativeTo(output, join(frontendArtifact, 'server.mjs')),
    },
    files: {},
  },
  verification,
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
