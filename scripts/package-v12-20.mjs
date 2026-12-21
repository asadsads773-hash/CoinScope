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
const releaseId = process.argv[2] || 'v12-20-capital-efficiency-20261218'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'scripts', 'v12-20-release')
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
if (process.platform !== 'win32') cpSync(join(templates, 'release.sh'), join(output, 'release.sh'))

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
  'v12-20-backend-targeted.log',
  'v12-20-backend-package.log',
  'v12-20-typecheck.log',
  'v12-20-frontend-test.log',
  'v12-20-build.log',
  'v12-20-browser.log',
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

const manifest = {
  schemaVersion: 1,
  releaseId,
  task: '20',
  createdAt: new Date().toISOString(),
  platform: 'linux/amd64',
  status: verification.dockerAvailable && verification.isolatedDeploy && verification.rollback
    ? 'ISOLATED_VERIFIED_CANDIDATE' : 'CANDIDATE_NOT_DEPLOYABLE',
  source: {
    gitHead: execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim(),
    gitDirty: execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0,
    buildInputs: {},
    buildInputDigest: null,
  },
  change: {
    summary: 'Add time-weighted occupied-margin, coverage, net-income and non-annualized interval efficiency over item 17 snapshots and item 18 persisted bills.',
    affectedServices: ['backend', 'frontend'],
    migrations: [],
    prerequisiteMigrations: [
      'V12_17__quant_equity_snapshot.sql / quant_equity_snapshot (item 17)',
      'quant_income_bill and quant_income_sync_state (item 18)',
    ],
    restartTradingCore: true,
    tradingImpact: 'backend restart required for the new read endpoint; check active demo/real sessions, positions and pending orders before apply; no order or credential operation is included',
    rollbackStrategy: 'set COINSCOPE_CAPITAL_EFFICIENCY_READ_ENABLED=false, restore previous backend/frontend images, retain bill and snapshot tables and all data volumes',
  },
  compatibility: {
    javaEndpoints: [
      '/api/quant/live/capital-efficiency',
      '/api/quant/real/capital-efficiency',
      '/api/quant/live/equity-history',
      '/api/quant/live/income-calendar/range',
    ],
    featureFlags: {
      COINSCOPE_CAPITAL_EFFICIENCY_READ_ENABLED: false,
      COINSCOPE_CAPITAL_EFFICIENCY_MAX_GAP_SECONDS: 600,
      COINSCOPE_CAPITAL_EFFICIENCY_MAX_DATA_LAG_SECONDS: 1800,
      COINSCOPE_CAPITAL_EFFICIENCY_MAX_QUERY_DAYS: 31,
    },
    evidence: null,
  },
  images: {
    backend: {
      reference: process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`,
      imageId: null,
      digest: null,
      artifact: `artifacts/backend/${basename(backendJar)}`,
    },
    frontend: {
      reference: process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`,
      imageId: null,
      digest: null,
      entrypoint: relativeTo(output, join(frontendArtifact, 'dist', 'index.html')),
    },
  },
  verification: {
    ...verification,
    deployable: verification.dockerAvailable && verification.isolatedDeploy && verification.rollback,
  },
  previousRelease: {
    releaseId: process.env.PREVIOUS_RELEASE_ID || null,
    manifestSha256: process.env.PREVIOUS_MANIFEST_SHA256 || null,
  },
  artifacts: { files: {} },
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
