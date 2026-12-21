import { createHash } from 'node:crypto'
import { readFile, rename, rm, writeFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import vue from '@vitejs/plugin-vue'
import { build } from 'vite'
import { readOnlyReport } from '../config/roundOne.js'

const root = fileURLToPath(new URL('../', import.meta.url))
const entry = 'virtual:offline-report'

// The file viewer has no API client, session state, remote resources or router.
const offlineEntry = component => ({
  name: 'coinscope-offline',
  enforce: 'pre',
  resolveId(id) {
    if (id === entry || id === '../utils/api') return '\0' + id
  },
  load(id) {
    if (id === '\0../utils/api') return 'export default Object.freeze({})'
    if (id === '\0' + entry) return `
      import { createApp } from 'vue'
      import '/src/style.css'
      import Report from '/src/components/${component}.vue'
      const offlineReport = JSON.parse(document.getElementById('report').textContent)
      createApp(Report, { offlineReport }).mount('#app')
    `
  },
})

const hash = text => createHash('sha256').update(text).digest('base64')

export function buildRoundOne(folder) {
  return buildOffline('round-one', folder)
}

export function buildRoundTwo(folder) {
  return buildOffline('round-two', folder)
}

export function buildRoundThree(folder) {
  return buildOffline('round-three', folder)
}

export function buildRoundFour(folder) {
  return buildOffline('round-four', folder)
}

export function buildRoundFive(folder) {
  return buildOffline('round-five', folder)
}

export function buildRoundSix(folder) {
  return buildOffline('round-six', folder)
}

export function buildRoundSeven(folder) {
  return buildOffline('round-seven', folder)
}

async function buildOffline(round, folder = resolve(root, '../output/v12-local')) {
  const definitions = {
    'round-one': { title: '第一轮盈利验证', component: 'RoundOne12', filename: '盈利验证.html' },
    'round-two': { title: '第二轮策略竞争', component: 'RoundTwo12', filename: '第二轮策略竞争.html' },
    'round-three': { title: '第三轮小资金与AI', component: 'RoundThree12', filename: '第三轮小资金与AI.html' },
    'round-four': { title: '第四轮仓位与执行审计', component: 'RoundFour12', filename: '第四轮仓位与执行审计.html' },
    'round-five': { title: '第五轮工作台与运营', component: 'RoundFive12', filename: '第五轮工作台与运营.html' },
    'round-six': { title: '第六轮开发部署与验收', component: 'RoundSix12', filename: '第六轮开发部署与验收.html' },
    'round-seven': { title: '第七轮旧账户迁移与收尾', component: 'RoundSeven12', filename: '第七轮旧账户迁移与收尾.html' },
  }
  const definition = definitions[round]
  if (!definition) throw new Error('不支持的 V12 轮次')
  const { title, component, filename } = definition
  const report = JSON.parse(await readFile(join(folder, round + '.json'), 'utf8'))
  if (!readOnlyReport(report, round)) throw new Error('需要只读的 V12 ' + title + '离线报告')
  const { output } = await build({
    root, configFile: false, envFile: false, publicDir: false, logLevel: 'warn',
    plugins: [offlineEntry(component), vue()],
    build: {
      write: false, cssCodeSplit: false, modulePreload: false,
      rollupOptions: { input: entry, output: { format: 'iife', inlineDynamicImports: true } },
    },
  })
  const js = output.find(item => item.type === 'chunk' && item.isEntry)?.code
  const css = output.find(item => item.fileName.endsWith('.css'))?.source
  if (!js || !css || output.length !== 2 || /<\/script/i.test(js) || /<\/style/i.test(css)) {
    throw new Error('离线报告需要独立的脚本和样式')
  }
  // Keep report text inert even if a market or strategy label contains a closing tag.
  const json = JSON.stringify(report).replaceAll('<', '\\u003c')
  const html = `<!doctype html>
<html lang="zh-CN"><head>
<meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'; script-src 'sha256-${hash(js)}'; style-src 'sha256-${hash(css)}'">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>CoinScope V12 · ${title}</title>
<style>${css}</style>
</head><body>
<main id="app" class="page-content">请在启用 JavaScript 的浏览器中打开此离线报告。</main>
<script id="report" type="application/json">${json}</script>
<script>${js}</script>
</body></html>`
  const file = join(folder, filename)
  const tmp = file + '.' + process.pid + '.tmp'
  try {
    await writeFile(tmp, html)
    await rename(tmp, file)
  } finally {
    await rm(tmp, { force: true })
  }
  return file
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const builder = process.argv.includes('--round-seven') ? buildRoundSeven :
    process.argv.includes('--round-six') ? buildRoundSix :
    process.argv.includes('--round-five') ? buildRoundFive :
    process.argv.includes('--round-four') ? buildRoundFour :
    process.argv.includes('--round-three') ? buildRoundThree :
    process.argv.includes('--round-two') ? buildRoundTwo : buildRoundOne
  console.log(await builder())
}
