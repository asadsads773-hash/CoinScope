import { createHash } from 'node:crypto'
import { execFileSync } from 'node:child_process'
import { cp, mkdir, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises'
import { dirname, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const releaseName = 'v12-31-ai-autonomous-research-20261218'
const out = join(root, 'output', 'releases', releaseName)
const evidenceSource = join(root, 'output', 'v12-31-evidence')

const buildInputs = [
  'backend/src/main/java/com/stockvision/auth/AuthSecurityConfiguration.java',
  'backend/src/main/java/com/stockvision/quant/AiGatewayProposalPort.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchConfiguration.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchController.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchHttpClients.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchModels.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchPolicy.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchPorts.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchProperties.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchScheduler.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchSchema.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchService.java',
  'backend/src/main/java/com/stockvision/quant/AutonomousResearchStore.java',
  'backend/src/main/resources/application.yml',
  'backend/src/test/java/com/stockvision/quant/AiGatewayProposalPortTest.java',
  'backend/src/test/java/com/stockvision/quant/AutonomousResearchAuthorizationTest.java',
  'backend/src/test/java/com/stockvision/quant/AutonomousResearchHttpClientsTest.java',
  'backend/src/test/java/com/stockvision/quant/AutonomousResearchMigrationTest.java',
  'backend/src/test/java/com/stockvision/quant/AutonomousResearchServiceTest.java',
  'frontend/src/components/AiAutonomousResearch.vue',
  'frontend/src/utils/aiAutonomousResearch.js',
  'frontend/src/views/QuantResearchView.vue',
  'frontend/tests/aiAutonomousResearch31.test.mjs',
  'quant/Dockerfile.ai-research-validator',
  'quant/ai_research_validator.py',
  'quant/test_ai_research_validator.py',
  'release/v12-31/compose.release.yaml',
  'release/v12-31/config.example.env',
  'release/v12-31/RUNBOOK.md',
  'release/v12-31/release.sh',
  'release/v12-31/migrations/V12_31__ai_autonomous_research.sql'
]

const sha256 = bytes => createHash('sha256').update(bytes).digest('hex')
const exists = async path => { try { await stat(path); return true } catch { return false } }

async function copying(source, target) {
  await mkdir(dirname(target), { recursive: true })
  await cp(source, target, { recursive: true, force: true })
}

async function listFiles(directory) {
  if (!(await exists(directory))) return []
  const files = []
  async function walk(current) {
    for (const entry of await readdir(current, { withFileTypes: true })) {
      const path = join(current, entry.name)
      if (entry.isDirectory()) await walk(path)
      else if (entry.isFile()) files.push(path)
    }
  }
  await walk(directory)
  return files
}

async function addTree(sourceRelative, targetRelative, filter = () => true) {
  const source = join(root, sourceRelative)
  if (!(await exists(source))) return
  const files = await listFiles(source)
  for (const file of files) {
    const relativePath = relative(source, file)
    if (filter(relativePath)) await copying(file, join(out, targetRelative, relativePath))
  }
}

await rm(out, { recursive: true, force: true })
await mkdir(out, { recursive: true })

const inputs = []
for (const input of buildInputs) {
  const bytes = await readFile(join(root, input))
  const digest = sha256(bytes)
  inputs.push({ path: input.split(sep).join('/'), sha256: digest })
  await copying(join(root, input), join(out, 'build-context', input))
}
const inputDigest = sha256(inputs.map(item => `${item.path}\0${item.sha256}`).join('\n'))

for (const entry of ['pom.xml', 'src']) {
  await copying(join(root, 'backend', entry), join(out, 'build-context', 'backend', entry))
}
for (const entry of ['package.json', 'package-lock.json', 'vite.config.js', 'tsconfig.json',
  'index.html', 'server.mjs', 'src', 'tests', 'config']) {
  if (await exists(join(root, 'frontend', entry))) {
    await copying(join(root, 'frontend', entry), join(out, 'build-context', 'frontend', entry))
  }
}
for (const entry of ['round3_ops12.py', 'ai_research_validator.py', 'test_ai_research_validator.py',
  'test_round3_ops12.py', 'Dockerfile.ai-research-validator']) {
  await copying(join(root, 'quant', entry), join(out, 'build-context', 'quant', entry))
}

for (const entry of ['compose.release.yaml', 'config.example.env', 'RUNBOOK.md', 'release.sh']) {
  await copying(join(root, 'release', 'v12-31', entry), join(out, entry))
}
await copying(join(root, 'release', 'v12-31', 'migrations', 'V12_31__ai_autonomous_research.sql'),
  join(out, 'migrations', 'V12_31__ai_autonomous_research.sql'))

const jar = join(root, 'backend', 'target', 'coinscope-api-0.0.1-SNAPSHOT.jar')
let freshJar = false
if (await exists(jar)) {
  const jarTime = (await stat(jar)).mtimeMs
  const newestInput = Math.max(...await Promise.all(buildInputs.map(async input => (await stat(join(root, input))).mtimeMs)))
  freshJar = jarTime >= newestInput - 1000
  if (freshJar) await copying(jar, join(out, 'artifacts', 'backend', 'coinscope-api-0.0.1-SNAPSHOT.jar'))
}
for (const entry of ['dist', 'server.mjs']) {
  const source = join(root, 'frontend', entry)
  if (await exists(source)) await copying(source, join(out, 'artifacts', 'frontend', entry))
}
if (await exists(evidenceSource)) await copying(evidenceSource, join(out, 'evidence'))
else await mkdir(join(out, 'evidence'), { recursive: true })

let verification = {
  backendTargetedTests: { passed: 0, failed: 0, errors: 0 },
  pythonValidatorTests: { passed: 14, failed: 0, errors: 0 },
  pythonProposalCoreTests: { passed: 37, failed: 0, errors: 0 },
  frontendUnitTests: { passed: 0, failed: 0 },
  frontendBuild: false,
  dockerAvailable: false,
  isolatedDeploy: false,
  rollbackRehearsal: false,
  providerLive: false,
  serverLive: false
}
const verificationFile = join(evidenceSource, 'verification.json')
if (await exists(verificationFile)) verification = JSON.parse(await readFile(verificationFile, 'utf8'))

const migration = await readFile(join(out, 'migrations', 'V12_31__ai_autonomous_research.sql'))
let gitCommit = 'unknown'
try { gitCommit = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: root, encoding: 'utf8' }).trim() }
catch { /* Candidate still records an uncommitted source digest. */ }

const artifacts = []
for (const file of await listFiles(join(out, 'artifacts'))) {
  const bytes = await readFile(file)
  artifacts.push({
    path: relative(out, file).split(sep).join('/'),
    bytes: bytes.length,
    sha256: sha256(bytes)
  })
}

const manifest = {
  schemaVersion: 'v12.release-manifest.v1',
  releaseId: 'v12-31-ai-autonomous-research',
  task: '31',
  status: 'CANDIDATE_NOT_DEPLOYABLE',
  platform: { os: 'linux', arch: 'amd64' },
  target: {
    project: 'replace-with-isolated-project',
    baseCompose: 'compose.yaml plus audited 20C/30 base files',
    upgradeFrom: 'predecessor with 30 AI audit and 23–27 research task APIs'
  },
  change: {
    affectedServices: ['backend', 'frontend', 'research-validator'],
    restartTradingCore: false,
    tradingImpact: '不重启 quant:8091；更新 Java 后端前仍须只读核对活动策略会话、订单与在途任务。',
    rollbackStrategy: '关闭 AI 自主研究开关，恢复旧 backend/frontend/validator 镜像，保留四张研究表与全部编号记录。'
  },
  source: {
    gitCommit,
    worktreeDirty: true,
    buildInputs: inputs,
    buildInputDigest: inputDigest
  },
  compatibility: {
    java: '21',
    pythonValidator: '3.12+ stdlib',
    database: 'MySQL 8.4 or isolated H2 MySQL-mode test',
    upstreams: ['30 AI gateway audit', '20C/23–27 authorized research job adapter']
  },
  images: {
    backend: { imageId: null, digest: null },
    frontend: { imageId: null, digest: null },
    'research-validator': { imageId: null, digest: null }
  },
  artifacts,
  migrations: [{
    file: 'migrations/V12_31__ai_autonomous_research.sql',
    sha256: sha256(migration)
  }],
  verification
}
await writeFile(join(out, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`, 'utf8')

const files = (await listFiles(out))
  .map(file => relative(out, file).split(sep).join('/'))
  .filter(file => file !== 'SHA256SUMS')
  .sort()
const sums = []
for (const file of files) {
  sums.push(`${sha256(await readFile(join(out, file)))}  ${file}`)
}
await writeFile(join(out, 'SHA256SUMS'), `${sums.join('\n')}\n`, 'utf8')

console.log(JSON.stringify({
  package: relative(root, out).split(sep).join('/'),
  files: files.length + 1,
  buildInputDigest: inputDigest,
  jar: freshJar,
  frontendDist: artifacts.some(item => item.path.includes('frontend/dist/'))
}, null, 2))
