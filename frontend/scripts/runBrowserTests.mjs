import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const root = fileURLToPath(new URL('..', import.meta.url))
const cli = fileURLToPath(new URL('../node_modules/playwright/cli.js', import.meta.url))
const checks = [
  fileURLToPath(new URL('./checkV12Modules.mjs', import.meta.url)),
  fileURLToPath(new URL('./checkIncomeLoading16A.mjs', import.meta.url)),
]

function run(args) {
  const result = spawnSync(process.execPath, args, { cwd: root, stdio: 'inherit' })
  if (result.error) throw result.error
  return result.status ?? 1
}

if (!process.env.PLAYWRIGHT_EXECUTABLE_PATH && run([cli, 'install', 'chromium', '--only-shell']) !== 0) {
  process.exit(1)
}
const statuses = checks.map(check => run([check, ...process.argv.slice(2)]))
if (statuses.some(status => status !== 0)) process.exitCode = 1
