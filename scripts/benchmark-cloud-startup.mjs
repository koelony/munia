// From the repo root on macOS, after npm ci in apps/desktop:
// node scripts/benchmark-cloud-startup.mjs > startup.json
// Each sample starts a fresh process with the same isolated, signed-out profile.
// The probe is only in a temporary copy of the bundled frontend.
import { execFileSync, spawn } from 'node:child_process'
import { once } from 'node:events'
import { cp, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises'
import { homedir, tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

if (process.platform !== 'darwin') throw Error('This benchmark requires macOS')
const cwd = fileURLToPath(new URL('../apps/desktop/', import.meta.url))
const assets = await mkdtemp(join(tmpdir(), 'munia-front-'))
const identifier = 'dev.koelony.munia.relay-dev.ui-preview.startup-samples'
const stamp = join(homedir(), 'Library/Application Support', identifier, 'timing.json')
const env = {
  ...process.env,
  VITE_KOEL_API_URL: 'http://localhost:18801',
  VITE_KOEL_RELAY_URL: 'https://localhost:18802',
  VITE_AGENT_TEST_LOGIN: '',
}

async function probe() {
  const { metadata } = window.__TAURI_INTERNALS__
  const invoke = (...args) => window.__TAURI_INTERNALS__.invoke(...args)
  if (metadata.currentWindow.label !== 'main') return
  const loaded = Date.now()
  const button = () =>
    [...document.querySelectorAll('#root button:enabled')].some(
      (element) =>
        element.offsetWidth > 0 && element.offsetHeight > 0 && element.textContent.trim(),
    )
  const deadline = loaded + 8000
  while (!button() && Date.now() < deadline) await new Promise((done) => setTimeout(done, 5))
  const interactive = Date.now()
  const rid = await invoke('plugin:store|load', { path: 'timing.json', options: {} })
  if (!button()) {
    await invoke('plugin:store|set', {
      rid,
      key: 'probe',
      value: {
        count: document.querySelectorAll('button').length,
        enabled: document.querySelectorAll('button:enabled').length,
        children: document.querySelectorAll('#root *').length,
        ready: document.readyState,
        visibility: document.visibilityState,
      },
    })
    await invoke('plugin:store|save', { rid })
    await invoke('plugin:process|exit', { code: 1 })
    return
  }
  await invoke('plugin:store|set', { rid, key: 'times', value: { loaded, interactive } })
  await invoke('plugin:store|save', { rid })
  await invoke('plugin:process|exit', { code: 0 })
}

function build(...args) {
  execFileSync('npm', args, { cwd, env, stdio: ['ignore', 2, 2] })
}
try {
  build('run', 'build')
  await cp(join(cwd, 'dist'), assets, { recursive: true })
  const html = join(assets, 'index.html')
  await writeFile(join(assets, 'timing.js'), '(' + probe.toString() + ')()')
  await writeFile(
    html,
    (await readFile(html, 'utf8')).replace('</body>', '<script src="/timing.js"></script></body>'),
  )
  const config = JSON.stringify({
    identifier,
    productName: 'Munia Startup Samples',
    build: { beforeBuildCommand: '', frontendDist: assets },
  })
  build(
    'run',
    'tauri',
    '--',
    'build',
    '--no-bundle',
    '--debug',
    '--features',
    'relay-dev,relay-dev-logs',
    '--config',
    config,
  )
} finally {
  await rm(assets, { recursive: true, force: true })
}
const app = resolve(cwd, 'src-tauri/target/debug/munia')
const data = { loaded: [], interactive: [] }
for (let i = -2; i < 12; i++) {
  const start = Date.now()
  const child = spawn(app, [], { cwd, env, stdio: 'ignore', timeout: 20000 })
  const [code, signal] = await once(child, 'exit')
  if (code !== 0) throw Error('Isolated startup probe failed or timed out ' + code + ' ' + signal)
  const { times } = JSON.parse(await readFile(stamp, 'utf8'))
  if (!(times.loaded >= start && times.interactive >= times.loaded))
    throw Error('Invalid startup stamp')
  if (i >= 0) {
    for (const key of Object.keys(data)) data[key].push(times[key] - start)
  }
}
console.log(JSON.stringify(data))
