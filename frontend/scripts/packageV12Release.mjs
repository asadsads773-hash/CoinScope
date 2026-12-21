import { createHash } from 'node:crypto'
import { execFileSync, spawnSync } from 'node:child_process'
import {
  copyFileSync,
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  statSync,
  writeFileSync,
} from 'node:fs'
import { tmpdir } from 'node:os'
import { basename, dirname, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'

const repository = resolve(fileURLToPath(new URL('../..', import.meta.url)))
const frontend = join(repository, 'frontend')
const releaseId = process.argv[2] || 'v12-16a-frontend-20261218'
const task = process.argv[3] || '16A'
if (!['16A', '16B'].includes(task)) throw Error(`unsupported frontend release task: ${task}`)
const output = resolve(repository, 'output', 'releases', releaseId)
if (existsSync(output)) throw Error(`release directory already exists: ${output}`)

const sha256 = data => createHash('sha256').update(data).digest('hex')
const fileHash = path => sha256(readFileSync(path))
const posix = path => path.split(sep).join('/')
const relativeTo = (root, path) => relative(root, path).split(sep).join('/')
const filesUnder = root => {
  const result = []
  const walk = directory => {
    for (const entry of readdirSync(directory, { withFileTypes: true }).sort((left, right) => left.name.localeCompare(right.name))) {
      const path = join(directory, entry.name)
      if (entry.isDirectory()) walk(path)
      else if (entry.isFile()) result.push(path)
    }
  }
  walk(root)
  return result
}
const run = (command, args, cwd, env = process.env) => {
  const result = spawnSync(command, args, {
    cwd,
    env,
    stdio: 'inherit',
  })
  if (result.error) throw result.error
  if (result.status !== 0) throw Error(`${command} ${args.join(' ')} failed with status ${result.status}`)
}

mkdirSync(output, { recursive: true })
for (const name of ['release.sh', 'compose.release.yaml', 'manifest.example.json']) {
  copyFileSync(join(frontend, 'release', name), join(output, name))
}
if (task === '16B') {
  copyFileSync(join(frontend, 'release', 'RUNBOOK.md'), join(output, 'RUNBOOK_GENERAL.md'))
}
const manifestTemplate = JSON.parse(readFileSync(join(output, 'manifest.example.json'), 'utf8'))
manifestTemplate.releaseId = releaseId
manifestTemplate.task = task
manifestTemplate.images.release.reference = `coinscope-frontend:${releaseId}`
writeFileSync(join(output, 'manifest.example.json'), `${JSON.stringify(manifestTemplate, null, 2)}\n`)
copyFileSync(
  join(frontend, 'release', task === '16B' ? 'RUNBOOK_16B.md' : 'RUNBOOK.md'),
  join(output, 'RUNBOOK.md'),
)
const configExample = readFileSync(join(frontend, 'release', 'config.example.env'), 'utf8')
  .replaceAll('v12-16a', task === '16B' ? 'v12-16b' : 'v12-16a')
  .replace(/^RELEASE_ID=.*$/m, `RELEASE_ID=${releaseId}`)
  .replace(/^COMPOSE_PROJECT_NAME=.*$/m, 'COMPOSE_PROJECT_NAME=coinscope-v12-frontend-isolated')
  .replace(/^FRONTEND_IMAGE=.*$/m, `FRONTEND_IMAGE=coinscope-frontend:${releaseId}`)
writeFileSync(join(output, 'config.example.env'), configExample)

const buildContext = join(output, 'build-context', 'frontend')
mkdirSync(buildContext, { recursive: true })
for (const name of [
  '.dockerignore', 'Dockerfile', 'index.html', 'package-lock.json', 'package.json',
  'server.mjs', 'tsconfig.json', 'vite.config.js', 'config', 'public', 'src',
]) {
  const source = join(frontend, name)
  cpSync(source, join(buildContext, name), {
    recursive: statSync(source).isDirectory(),
    filter: path => !path.includes(`${sep}node_modules${sep}`) && !path.includes(`${sep}dist${sep}`),
  })
}

const built = join(output, 'artifacts', 'frontend')
const buildCheck = mkdtempSync(join(tmpdir(), 'coinscope-v12-release-build-'))
try {
  cpSync(buildContext, buildCheck, { recursive: true })
  const npmCli = join(dirname(process.execPath), 'node_modules', 'npm', 'bin', 'npm-cli.js')
  const npm = existsSync(npmCli) ? process.execPath : (process.platform === 'win32' ? 'npm.cmd' : 'npm')
  const npmArgs = existsSync(npmCli) ? [npmCli] : []
  run(npm, [...npmArgs, 'ci'], buildCheck)
  run(npm, [...npmArgs, 'run', 'typecheck'], buildCheck)
  run(npm, [...npmArgs, 'run', 'build'], buildCheck)
  if (process.env.RELEASE_RUN_BROWSER_TESTS === '1') {
    run(
      process.execPath,
      [join(frontend, 'scripts', 'checkV12Modules.mjs'), join(buildCheck, 'dist')],
      frontend,
      {
        ...process.env,
        PLAYWRIGHT_EXECUTABLE_PATH: process.env.PLAYWRIGHT_EXECUTABLE_PATH
          || process.env.BROWSER_EXECUTABLE
          || '',
      },
    )
  }
  mkdirSync(built, { recursive: true })
  cpSync(join(buildCheck, 'dist'), join(built, 'dist'), { recursive: true })
  copyFileSync(join(buildCheck, 'server.mjs'), join(built, 'server.mjs'))
} finally {
  rmSync(buildCheck, { recursive: true, force: true })
}

const evidence = join(output, 'evidence')
mkdirSync(join(evidence, 'screenshots'), { recursive: true })
const browserResultSource = join(repository, 'output', 'playwright', 'v12-modules')
copyFileSync(join(browserResultSource, 'results.json'), join(evidence, 'browser-results.json'))
for (const name of readdirSync(browserResultSource).filter(name => name.endsWith('.png')).sort()) {
  copyFileSync(join(browserResultSource, name), join(evidence, 'screenshots', name))
}

const browserResults = JSON.parse(readFileSync(join(evidence, 'browser-results.json'), 'utf8'))
const browserErrors = browserResults.results.flatMap(result => result.errors)
if (browserResults.results.length !== 2 || browserErrors.length !== 0) {
  throw Error('browser evidence does not contain two clean viewport runs')
}
const browserScreenshotCount = browserResults.results.reduce(
  (total, result) => total + (Array.isArray(result.screenshots) ? result.screenshots.length : 0),
  0,
)
const verification = {
  recordedAt: new Date().toISOString(),
  typecheck: process.env.TYPE_CHECK_RESULT || null,
  unitTests: process.env.UNIT_TEST_RESULT || null,
  browserTests: process.env.BROWSER_TEST_RESULT
    ? `passed; ${browserResults.results.length} viewports, ${browserScreenshotCount} screenshots, ${browserErrors.length} errors; browser ${browserResults.browserVersion}`
    : null,
  build: process.env.BUILD_RESULT || null,
  dockerAvailable: process.env.DOCKER_AVAILABLE === 'true',
  isolatedDeploy: process.env.ISOLATED_DEPLOY_RESULT || null,
  rollback: process.env.ROLLBACK_RESULT || null,
  browserVersion: browserResults.browserVersion,
  browserExecutable: process.env.BROWSER_EXECUTABLE || null,
  bundledChromiumInstalled: process.env.BUNDLED_CHROMIUM_INSTALLED === 'true',
  notes: process.env.VERIFICATION_NOTES || null,
}
writeFileSync(join(evidence, 'local-verification.json'), `${JSON.stringify(verification, null, 2)}\n`)

const example = JSON.parse(readFileSync(join(output, 'manifest.example.json'), 'utf8'))
const manifest = structuredClone(example)
manifest.releaseId = releaseId
manifest.task = task
manifest.createdAt = new Date().toISOString()
manifest.source.gitHead = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: repository, encoding: 'utf8' }).trim()
manifest.source.gitDirty = execFileSync('git', ['status', '--porcelain'], { cwd: repository, encoding: 'utf8' }).trim().length > 0
const inputFiles = filesUnder(buildContext)
manifest.source.buildInputs = Object.fromEntries(inputFiles.map(path => [relativeTo(output, path), fileHash(path)]))
manifest.source.buildInputDigest = sha256(
  Object.entries(manifest.source.buildInputs)
    .sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
    .map(([path, digest]) => `${path}\t${digest}\n`)
    .join(''),
)
manifest.artifacts.buildContext = 'build-context/frontend'
manifest.artifacts.files = {
  'artifacts/frontend/server.mjs': fileHash(join(built, 'server.mjs')),
  'artifacts/frontend/dist/index.html': fileHash(join(built, 'dist', 'index.html')),
  'evidence/browser-results.json': fileHash(join(evidence, 'browser-results.json')),
  'evidence/local-verification.json': fileHash(join(evidence, 'local-verification.json')),
}
const index = readFileSync(join(built, 'dist', 'index.html'), 'utf8')
const assetUrl = index.match(/src="(\/assets\/[A-Za-z0-9._-]+\.js)"/)?.[1]
if (!assetUrl) throw Error('built index does not reference a JavaScript entry asset')
const assetPath = join(built, 'dist', assetUrl.replace(/^\//, ''))
manifest.artifacts.files[relativeTo(output, assetPath)] = fileHash(assetPath)
manifest.images.release.reference = `coinscope-frontend:${releaseId}`
manifest.images.release.serverMjsFile = 'artifacts/frontend/server.mjs'
manifest.images.release.serverMjsSha256 = fileHash(join(built, 'server.mjs'))
manifest.images.release.entrypoint = {
  indexFile: 'artifacts/frontend/dist/index.html',
  indexSha256: fileHash(join(built, 'dist', 'index.html')),
  assetFile: relativeTo(output, assetPath),
  assetUrl,
  assetSha256: fileHash(assetPath),
}
manifest.compatibility.targetBackendRelease = null
manifest.compatibility.evidence = null
manifest.previousRelease.releaseId = null
manifest.previousRelease.manifestSha256 = null
manifest.verification = {
  typecheck: verification.typecheck === 'passed',
  unitTests: verification.unitTests === 'passed',
  browserTests: typeof verification.browserTests === 'string'
    && verification.browserTests.startsWith('passed'),
  build: verification.build === 'passed',
  dockerAvailable: verification.dockerAvailable,
  isolatedDeploy: verification.isolatedDeploy === 'passed',
  rollback: verification.rollback === 'passed',
  notes: verification.notes,
}
writeFileSync(join(output, 'manifest.json'), `${JSON.stringify(manifest, null, 2)}\n`)

const checksums = filesUnder(output)
  .filter(path => basename(path) !== 'SHA256SUMS')
  .map(path => `${fileHash(path)}  ${posix(relativeTo(output, path))}`)
  .join('\n')
writeFileSync(join(output, 'SHA256SUMS'), `${checksums}\n`)
console.log(output)
