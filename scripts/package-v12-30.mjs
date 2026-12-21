import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import {
  copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync,
} from 'node:fs'
import { basename, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const repository = resolve(fileURLToPath(new URL('..', import.meta.url)))
const releaseId = process.argv[2] || 'v12-30-ai-gateway-30ab-20261219-final4'
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)
const templates = join(repository, 'release', 'v12-30')
const frontendDist = join(repository, 'frontend', 'dist')
const backendJar = join(repository, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
if (!existsSync(frontendDist)) throw Error(`frontend dist not found: ${frontendDist}`)

const sha256 = data => createHash('sha256').update(data).digest('hex')
const fileHash = path => sha256(readFileSync(path))
const posix = path => path.split(sep).join('/')
const relativeTo = (root, path) => relative(root, path).split(sep).join('/')
const filesUnder = root => {
  const result = []
  const walk = directory => {
    for (const entry of readdirSync(directory, { withFileTypes:true })
      .sort((left, right) => left.name.localeCompare(right.name))) {
      const path = join(directory, entry.name)
      if (entry.isDirectory()) walk(path)
      else if (entry.isFile()) result.push(path)
    }
  }
  walk(root)
  return result
}

mkdirSync(output, { recursive:true })
for (const name of [
  'compose.release.yaml', 'compose.monthly.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh',
  'budget-audit-example.json',
]) {
  copyFileSync(join(templates, name), join(output, name))
}

const backendContext = join(output, 'build-context', 'backend')
mkdirSync(backendContext, { recursive:true })
copyFileSync(join(repository, 'backend', 'pom.xml'), join(backendContext, 'pom.xml'))
cpSync(join(repository, 'backend', 'src'), join(backendContext, 'src'), { recursive:true })

const frontendContext = join(output, 'build-context', 'frontend')
mkdirSync(frontendContext, { recursive:true })
for (const name of [
  '.dockerignore', 'Dockerfile', 'index.html', 'package-lock.json', 'package.json',
  'server.mjs', 'tsconfig.json', 'vite.config.js', 'config', 'public', 'src', 'scripts', 'tests',
]) {
  const source = join(repository, 'frontend', name)
  if (!existsSync(source)) continue
  cpSync(source, join(frontendContext, name), {
    recursive:statSync(source).isDirectory(),
    filter:path => !path.includes(`${sep}node_modules${sep}`) && !path.includes(`${sep}dist${sep}`),
  })
}

const monthlyContext = join(output, 'build-context', 'monthly')
mkdirSync(join(monthlyContext, 'tests'), { recursive:true })
for (const name of [
  'Dockerfile.monthly', 'btc_monthly_market.py', 'btc_monthly_4h.py', 'btc_monthly_review.py',
  'btc_monthly_plan.json', 'llm_gateway.py',
]) {
  copyFileSync(join(repository, 'quant', name), join(monthlyContext, name))
}
for (const name of ['test_llm_gateway.py', 'test_btc_monthly_review.py']) {
  copyFileSync(join(repository, 'quant', 'tests', name), join(monthlyContext, 'tests', name))
}

const migrations = join(output, 'migrations')
mkdirSync(migrations, { recursive:true })
copyFileSync(join(repository, 'backend', 'src', 'main', 'resources', 'db', 'migration',
  'V12_30__quant_ai_gateway.sql'), join(migrations, 'V12_30__quant_ai_gateway.sql'))

const frontendArtifact = join(output, 'artifacts', 'frontend')
mkdirSync(frontendArtifact, { recursive:true })
cpSync(frontendDist, join(frontendArtifact, 'dist'), { recursive:true })
copyFileSync(join(repository, 'frontend', 'server.mjs'), join(frontendArtifact, 'server.mjs'))
let backendArtifact = null
if (existsSync(backendJar) && process.env.BACKEND_PACKAGE_RESULT === 'passed') {
  const directory = join(output, 'artifacts', 'backend')
  mkdirSync(directory, { recursive:true })
  backendArtifact = join(directory, basename(backendJar))
  copyFileSync(backendJar, backendArtifact)
}

const evidence = join(output, 'evidence')
mkdirSync(evidence, { recursive:true })
const logNames = [
  'v12-30-python-gateway.log', 'v12-30-python-monthly.log', 'v12-30-backend-targeted.log',
  'v12-30-java-python-integration.log',
  'v12-30-backend-isolated.log', 'v12-30-backend-compile.log', 'v12-30-backend-package.log',
  'v12-30-typecheck.log', 'v12-30-docker.log',
  'v12-30-frontend-targeted.log', 'v12-30-frontend-test.log', 'v12-30-build.log',
  'v12-30-browser.log', 'v12-30-safety.log',
  'v12-30-migration.log',
]
for (const name of logNames) {
  const source = join(repository, 'output', name)
  if (existsSync(source)) copyFileSync(source, join(evidence, name))
}
const browserSource = join(repository, 'output', 'playwright', 'v12-30-ai')
if (existsSync(browserSource)) {
  for (const name of readdirSync(browserSource).filter(name => name === 'results.json' || name.endsWith('.png'))) {
    copyFileSync(join(browserSource, name), join(evidence, name === 'results.json' ? 'browser-results.json' : name))
  }
}

const passed = name => process.env[name] === 'passed'
const verification = {
  recordedAt:new Date().toISOString(),
  pythonGateway:passed('PYTHON_GATEWAY_RESULT'),
  pythonMonthly:passed('PYTHON_MONTHLY_RESULT'),
  javaPythonIntegration:passed('JAVA_PYTHON_INTEGRATION_RESULT'),
  backendTargeted:passed('BACKEND_TEST_RESULT'),
  backendPackage:passed('BACKEND_PACKAGE_RESULT'),
  backendArtifactPresent:Boolean(backendArtifact),
  frontendTypecheck:passed('FRONTEND_TYPECHECK_RESULT'),
  frontendTargeted:passed('FRONTEND_TARGETED_RESULT'),
  frontendUnitTests:passed('FRONTEND_UNIT_RESULT'),
  frontendBuild:passed('FRONTEND_BUILD_RESULT'),
  browserTests:passed('BROWSER_TEST_RESULT'),
  dockerAvailable:process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy:passed('ISOLATED_DEPLOY_RESULT'),
  rollback:passed('ROLLBACK_RESULT'),
  browserExecutable:process.env.BROWSER_EXECUTABLE || null,
  notes:process.env.VERIFICATION_NOTES || null,
}
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const deployable = verification.pythonGateway && verification.pythonMonthly
  && verification.javaPythonIntegration
  && verification.backendTargeted && verification.backendPackage && verification.backendArtifactPresent
  && verification.frontendTypecheck && verification.frontendTargeted && verification.frontendUnitTests
  && verification.frontendBuild && verification.browserTests && verification.dockerAvailable
  && verification.isolatedDeploy && verification.rollback

const manifest = {
  schemaVersion:1,
  releaseId,
  task:'30',
  createdAt:new Date().toISOString(),
  platform:'linux/amd64',
  status:deployable ? 'ISOLATED_VERIFIED_CANDIDATE' : 'CANDIDATE_NOT_DEPLOYABLE',
  source:{
    gitHead:execFileSync('git', ['rev-parse', 'HEAD'], { cwd:repository, encoding:'utf8' }).trim(),
    gitDirty:execFileSync('git', ['status', '--porcelain'], { cwd:repository, encoding:'utf8' }).trim().length > 0,
    buildInputs:{},
    buildInputDigest:null,
  },
  change:{
    summary:'Add a frozen Java/Python call contract, zero-default daily/monthly/caller budgets, conservative cost bounds, durable overage circuit breaker, restart recovery, request-id reconciliation, redaction, cache and explicit degradation.',
    affectedServices:['backend', 'frontend', 'btc-monthly-review'],
    composeFiles:['compose.release.yaml', 'compose.monthly.release.yaml'],
    migration:'migrations/V12_30__quant_ai_gateway.sql',
    restartTradingCore:true,
    tradingImpact:'backend restart required; preflight active demo/real sessions, positions, pending orders and tasks; no trading or credential operation is included',
    rollbackStrategy:'stop monthly review, set budget to zero, restore previous backend/frontend, retain audit/budget rows and volumes; restore a pre-budget worker only after its provider credentials are disabled',
  },
  compatibility:{
    javaEndpoints:[
      '/api/system/llm', '/api/system/llm/redact-preview', '/api/system/llm/requests',
      '/api/system/llm/test', '/api/system/llm/analyze', '/api/system/llm/internal/complete',
      '/api/system/llm/requests/{requestId}/reconcile',
    ],
    featureFlags:{
      COINSCOPE_AI_MONTHLY_BUDGET_USD:0,
      COINSCOPE_AI_DAILY_BUDGET_USD:0,
      COINSCOPE_AI_MAX_CALL_COST_USD:0.25,
      COINSCOPE_AI_MAX_CALLER_COST_USD:0.25,
      COINSCOPE_AI_CACHE_TTL_SECONDS:300,
      COINSCOPE_AI_MAX_INPUT_BYTES:48000,
      COINSCOPE_AI_TIMEOUT_MS:12000,
      COINSCOPE_AI_RECOVERY_AFTER_MS:300000,
      COINSCOPE_AI_MAX_AUDIT_ROWS:100,
      COINSCOPE_AI_GATEWAY_TOKEN:'',
    },
    evidence:null,
  },
  images:{
    backend:{
      reference:process.env.BACKEND_IMAGE || `coinscope-backend:${releaseId}`,
      imageId:process.env.BACKEND_IMAGE_ID || null,
      digest:process.env.BACKEND_IMAGE_DIGEST || null,
      artifact:backendArtifact ? relativeTo(output, backendArtifact) : null,
    },
    frontend:{
      reference:process.env.FRONTEND_IMAGE || `coinscope-frontend:${releaseId}`,
      imageId:process.env.FRONTEND_IMAGE_ID || null,
      digest:process.env.FRONTEND_IMAGE_DIGEST || null,
      entrypoint:relativeTo(output, join(frontendArtifact, 'dist', 'index.html')),
    },
    monthly:{
      reference:process.env.MONTHLY_IMAGE || `coinscope-btc-monthly:${releaseId}`,
      imageId:process.env.MONTHLY_IMAGE_ID || null,
      digest:process.env.MONTHLY_IMAGE_DIGEST || null,
      artifact:null,
    },
  },
  verification:{ ...verification, deployable },
  previousRelease:{
    releaseId:process.env.PREVIOUS_RELEASE_ID || null,
    manifestSha256:process.env.PREVIOUS_MANIFEST_SHA256 || null,
  },
  artifacts:{ files:{} },
}

const inputFiles = filesUnder(join(output, 'build-context'))
manifest.source.buildInputs = Object.fromEntries(inputFiles.map(path => [relativeTo(output, path), fileHash(path)]))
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

const checksums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`)
  .join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${checksums}\n`)
console.log(output)
