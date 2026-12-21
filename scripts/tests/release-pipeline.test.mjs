import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createHash } from 'node:crypto'
import { buildSettings, requirePublicAddresses, serviceOrigins } from '../koel-cloud-build.mjs'
import { releaseVersion } from '../release-check.mjs'

const repo = fileURLToPath(new URL('../../', import.meta.url))
const script = (name) => join(repo, 'scripts', name)
const values = {
  KOEL_API_URL: 'https://api.koelony.com',
  KOEL_RELAY_URL: 'https://relay.koelony.com',
  KOEL_APP_URL: 'https://app.koelony.com',
}

function fixture(t, release = { desktop: false, android: false }) {
  const root = mkdtempSync(join(tmpdir(), 'release-check-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const write = (path, contents, mode = 0o644) => {
    const dest = join(root, path)
    mkdirSync(dirname(dest), { recursive: true })
    writeFileSync(dest, contents, { mode })
  }
  write('.github/koel-cloud.json', JSON.stringify({ release }))
  return { root, write }
}

test('repository release config enables desktop Cloud and keeps Android off', () => {
  assert.equal(buildSettings(repo, 'desktop').releaseEnabled, true)
  assert.equal(buildSettings(repo, 'android').releaseEnabled, false)
})

test('cloud-off fixture does not require production endpoints', (t) => {
  const { root } = fixture(t)
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, false)
  assert.equal(buildSettings(root, 'android').releaseEnabled, false)
  assert.deepEqual(serviceOrigins({}, false), {})
})

test('detects release paths on future branches', (t) => {
  const { root, write } = fixture(t)
  const cloud = JSON.stringify({ build: { features: ['cloud-production'] } })
  write('apps/desktop/src-tauri/tauri.production.conf.json', cloud)
  write('apps/desktop/src-tauri/tauri.windows-production.conf.json', cloud)
  write('apps/desktop/src-tauri/tauri.staging.conf.json', cloud)
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, false)
  write('apps/desktop/src-tauri/tauri.release.conf.json', cloud)
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, true)
  write('apps/desktop/src-tauri/tauri.release.conf.json', '{}')
  write('.github/workflows/release.yml', 'npx tauri build --config src-tauri/tauri.production.conf.json')
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, true)
  write('.github/workflows/release.yml', '# npm run build:staging-app')
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, false)
  write(
    'apps/desktop/scripts/build-portable-windows.ps1',
    '& npm.cmd run tauri -- build --config src-tauri/tauri.windows-production.conf.json',
  )
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, true)
  write('apps/desktop/scripts/build-portable-windows.ps1', '')
  write('.github/workflows/release.yml', 'npm run build:production-app')
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, true)
  write('apps/android/app/src/release/java/dev/munia/android/AccountService.kt', '')
  assert.equal(buildSettings(root, 'android').releaseEnabled, true)
})

test('release origins reject omitted, dev, local, non-HTTPS and credential-bearing URLs', () => {
  assert.deepEqual(serviceOrigins(values, true, 'desktop'), values)
  assert.throws(() => serviceOrigins({}, true, 'android'), /KOEL_API_URL and KOEL_RELAY_URL/)
  for (const KOEL_API_URL of [
    'https://api-dev.koelony.com', 'https://dev.api.koelony.com', 'https://account-staging.koelony.com',
    'https://localhost', 'https://[::1]', 'https://127.1', 'https://app.local',
    'http://api.koelony.com', 'https://user:pass@api.koelony.com', 'https://api.koelony.com/?token=secret',
    'https://api.koelony.com/#fragment', 'https://api.koelony.com/path',
  ]) {
    assert.throws(() => serviceOrigins({ ...values, KOEL_API_URL }, true, 'desktop'), /KOEL_API_URL/)
  }
  assert.deepEqual(serviceOrigins({ KOEL_API_URL: 'http://localhost:8787' }, false),
    { KOEL_API_URL: 'http://localhost:8787' })
})

test('desktop Cloud releases require an HTTPS account site, Android omits it', () => {
  const missing = { ...values, KOEL_APP_URL: '' }
  assert.throws(() => serviceOrigins(missing, true, 'desktop'), /KOEL_APP_URL/)
  assert.throws(() => serviceOrigins({ ...values, KOEL_APP_URL: 'https://app-dev.koelony.com' }, true, 'desktop'), /KOEL_APP_URL/)
  assert.equal(serviceOrigins(values, true, 'android').KOEL_APP_URL, undefined)
})

test('only exposes the configured platform origins in the workflow environment', (t) => {
  const { root } = fixture(t)
  for (const [platform, prefix] of [['desktop', 'VITE_'], ['android', '']]) {
    const envFile = join(root, `${platform}.env`)
    const result = spawnSync(process.execPath, [script('koel-cloud-build.mjs'), platform, 'test'], {
      env: { ...process.env, GITHUB_WORKSPACE: root, GITHUB_ENV: envFile, ...values },
      encoding: 'utf8',
    })
    assert.equal(result.status, 0, result.stderr)
    assert.equal(readFileSync(envFile, 'utf8'),
      `${prefix}KOEL_API_URL=${values.KOEL_API_URL}\n${prefix}KOEL_RELAY_URL=${values.KOEL_RELAY_URL}\n` +
      (platform === 'desktop' ? `VITE_KOEL_APP_URL=${values.KOEL_APP_URL}\n` : ''))
  }
})

test('production DNS aliases cannot resolve to a local or catch-all address', async () => {
  await requirePublicAddresses(values, async () => ['1.1.1.1', '2606:4700:4700::1111'])
  for (const addresses of [[], ['127.0.0.1'], ['10.0.0.2'], ['1.1.1.1', 'fc00::1'], ['::ffff:127.0.0.1']]) {
    await assert.rejects(requirePublicAddresses(values, async () => addresses), /KOEL_API_URL.*public/)
  }
})

test('Android preflight checks version and requires release notes only for publishing', (t) => {
  const { root, write } = fixture(t)
  assert.throws(() => releaseVersion(root, 'android'), /Android is absent/)
  write('apps/android/app/build.gradle.kts', 'versionCode = 2\nversionName = "0.1.0"\n')
  write('apps/android/native/Cargo.toml', '[package]\nname = "munia-relay-jni"\nversion = "0.1.0"\n')
  write('apps/android/native/Cargo.lock', '[[package]]\nname = "munia-relay-jni"\nversion = "0.1.0"\n')
  assert.equal(releaseVersion(root, 'android', { requireNotes: false }), '0.1.0')
  assert.throws(() => releaseVersion(root, 'android'), /What's New/)
  write('apps/android/CHANGELOG.md', '# Changes\n\n## 0.1.0\n\nFirst release.\n')
  assert.equal(releaseVersion(root, 'android'), '0.1.0')
  write('apps/android/app/build.gradle.kts', 'versionCode = 2\nversionName = "0.1.1"\n')
  assert.throws(() => releaseVersion(root, 'android'), /JNI Cargo.toml/)
})

test('Android release checks block an open or unverifiable checklist and dry runs warn', (t) => {
  const { root, write } = fixture(t)
  write('apps/android/app/build.gradle.kts', 'versionCode = 1\nversionName = "0.1.0"\n')
  write('apps/android/CHANGELOG.md', '## 0.1.0\n\nFirst release.\n')
  write('bin/gh', `#!/usr/bin/env bash
set -euo pipefail
[[ "$*" == "api repos/koelony/munia/issues/156 --jq .state" ]]
[[ "$ISSUE_STATE" != unreachable ]] || exit 1
printf '%s\n' "$ISSUE_STATE"
`, 0o755)

  const run = (state, ...args) => spawnSync(process.execPath, [
    script('release-check.mjs'), 'android', ...args,
  ], {
    env: { ...process.env, GITHUB_WORKSPACE: root, PATH: `${join(root, 'bin')}:${process.env.PATH}`, ISSUE_STATE: state },
    encoding: 'utf8',
  })
  const issue = /https:\/\/github\.com\/koelony\/munia\/issues\/156/
  for (const args of [[], ['--metadata-only']]) {
    const blocked = run('open', ...args)
    assert.equal(blocked.status, 1)
    assert.match(blocked.stderr, issue)
    assert.match(blocked.stderr, /still open.*--allow-open-android-checklist/)
  }

  const override = run('open', '--metadata-only', '--allow-open-android-checklist')
  assert.equal(override.status, 0, override.stderr)
  assert.match(override.stderr, /Continuing with --allow-open-android-checklist/)
  const closed = run('closed', '--metadata-only')
  assert.equal(closed.status, 0, closed.stderr)
  assert.match(closed.stderr, issue)

  for (const [state, message] of [['unreachable', /Cannot reach GitHub/], ['unexpected', /unknown.*state/]]) {
    const blocked = run(state, '--metadata-only', '--allow-open-android-checklist')
    assert.equal(blocked.status, 1)
    assert.match(blocked.stderr, message)
    assert.match(blocked.stderr, issue)
  }
  for (const [state, message] of [['open', /still open/], ['unreachable', /Cannot reach GitHub/]]) {
    const dry = run(state, '--print-build-version')
    assert.equal(dry.status, 0, dry.stderr)
    assert.equal(dry.stdout, '0.1.0\n')
    assert.match(dry.stderr, /Warning:/)
    assert.match(dry.stderr, message)
    assert.match(dry.stderr, issue)
  }
})

test('signing checks the APK certificate and the Play bundle before staging either artifact', (t) => {
  const { root, write } = fixture(t)
  const cert = createHash('sha256').update('fixture certificate').digest('hex')
  write('bin/keytool', '#!/usr/bin/env bash\nprintf "fixture certificate"\n', 0o755)
  write('bin/zipalign', '#!/usr/bin/env bash\nif [[ "$1" == -f ]]; then cp "$5" "$6"; fi\n', 0o755)
  write('bin/apksigner', `#!/usr/bin/env bash
if [[ "$1" == sign ]]; then
  while [[ "$1" != --out ]]; do shift; done
  cp "$3" "$2"
else
  echo "Signer #1 certificate SHA-256 digest: \${CERT_DIGEST}"
fi
`, 0o755)
  write('unsigned.apk', 'fixture apk')
  write('unsigned.aab', 'fixture bundle')
  write('bin/jarsigner', `#!/usr/bin/env bash
if [[ "$1" == -verify ]]; then
  [[ "$2" == -strict && "\${!#}" == "$ANDROID_KEY_ALIAS" && "$BAD_BUNDLE" != true ]]
else
  while [[ "$1" != -signedjar ]]; do shift; done
  cp "$3" "$2"
fi
`, 0o755)
  const commands = ['bash', [script('sign-android-apk.sh'), 'unsigned.apk', 'dist/signed.apk']]
  const env = {
    ...process.env,
    PATH: `${join(root, 'bin')}:${process.env.PATH}`,
    ANDROID_BUILD_TOOLS: join(root, 'bin'),
    ANDROID_KEYSTORE_BASE64: Buffer.from('fixture only').toString('base64'),
    ANDROID_KEYSTORE_PASSWORD: 'store-fixture',
    ANDROID_KEY_ALIAS: 'alias-fixture',
    ANDROID_KEY_PASSWORD: 'password-fixture',
  }
  const sign = (digest) => spawnSync(...commands, {
    cwd: root, env: { ...env, CERT_DIGEST: digest }, encoding: 'utf8',
  })
  const wrong = sign('0'.repeat(64))
  assert.equal(wrong.status, 1)
  assert.match(wrong.stdout, /does not match/)
  commands[1].push('unsigned.aab', 'play/signed.aab')
  env.BAD_BUNDLE = 'true'
  assert.equal(sign(cert).status, 1)
  assert.equal(existsSync(join(root, 'dist/signed.apk')), false)
  assert.equal(existsSync(join(root, 'play/signed.aab')), false)
  delete env.BAD_BUNDLE
  const right = sign(cert)
  assert.equal(right.status, 0, right.stderr)
  assert.equal(readFileSync(join(root, 'dist/signed.apk'), 'utf8'), 'fixture apk')
  const checksum = createHash('sha256').update('fixture apk').digest('hex')
  assert.equal(readFileSync(join(root, 'dist/SHA256SUMS.txt'), 'utf8'), `${checksum}  signed.apk\n`)
  assert.doesNotMatch(right.stdout + right.stderr, /store-fixture|password-fixture|fixture only/)
  const bundleChecksum = createHash('sha256').update('fixture bundle').digest('hex')
  assert.equal(readFileSync(join(root, 'play/SHA256SUMS.txt'), 'utf8'), `${bundleChecksum}  signed.aab\n`)
})
