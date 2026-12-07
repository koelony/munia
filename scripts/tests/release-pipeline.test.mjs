import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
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
}

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'release-check-'))
  t.after(() => rmSync(root, { recursive: true, force: true }))
  const write = (path, contents, mode = 0o644) => {
    const dest = join(root, path)
    mkdirSync(dirname(dest), { recursive: true })
    writeFileSync(dest, contents, { mode })
  }
  write('.github/koel-cloud.json', readFileSync(join(repo, '.github/koel-cloud.json')))
  return { root, write }
}

test('main-like source needs neither sibling KoelRelay nor production endpoints', (t) => {
  const { root, write } = fixture(t)
  write('apps/desktop/src-tauri/Cargo.toml', '[package]\nname = "oratype"\n')
  assert.equal(buildSettings(root, 'desktop').needsRelay, false)
  assert.equal(buildSettings(root, 'android').releaseEnabled, false)
  assert.deepEqual(serviceOrigins({}, false), {})
})

test('detects the optional sibling and release paths on future branches', (t) => {
  const { root, write } = fixture(t)
  write('apps/desktop/src-tauri/Cargo.toml', '[dependencies]\nkoel-connect = { path = "../../../../koel-relay", optional = true }')
  const capability = 'apps/desktop/src-tauri/src/commands/misc.rs'
  write(capability, '#[cfg(all(feature = "relay-dev", debug_assertions))]\naccount_dev: true,')
  assert.equal(buildSettings(root, 'desktop').needsRelay, true)
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, false)
  write(capability, '#[cfg(feature = "relay-dev")]\naccount_dev: true,')
  assert.equal(buildSettings(root, 'desktop').releaseEnabled, true)
  write('apps/android/native/Cargo.toml', '[dependencies]\niroh = "=1.5.0"')
  write('apps/android/app/src/release/java/dev/munia/android/AccountService.kt', '')
  assert.equal(buildSettings(root, 'android').needsRelay, false)
  assert.equal(buildSettings(root, 'android').releaseEnabled, true)
})

test('release origins reject omitted, dev, local, non-HTTPS and credential-bearing URLs', () => {
  assert.deepEqual(serviceOrigins(values, true), values)
  assert.throws(() => serviceOrigins({}, true), /KOEL_API_URL and KOEL_RELAY_URL/)
  for (const KOEL_API_URL of [
    'https://api-dev.koelony.com', 'https://dev.api.koelony.com', 'https://account-staging.koelony.com',
    'https://localhost', 'https://[::1]', 'https://127.1', 'https://app.local',
    'http://api.koelony.com', 'https://user:pass@api.koelony.com', 'https://api.koelony.com/?token=secret',
    'https://api.koelony.com/#fragment', 'https://api.koelony.com/path',
  ]) {
    assert.throws(() => serviceOrigins({ ...values, KOEL_API_URL }, true), /KOEL_API_URL/)
  }
  assert.deepEqual(serviceOrigins({ KOEL_API_URL: 'http://localhost:8787' }, false),
    { KOEL_API_URL: 'http://localhost:8787' })
})

test('only exposes the configured platform origins in the workflow environment', (t) => {
  const { root } = fixture(t)
  for (const [platform, prefix] of [['desktop', 'VITE_'], ['android', '']]) {
    const envFile = join(root, `${platform}.env`)
    const outputs = join(root, `${platform}.outputs`)
    const result = spawnSync(process.execPath, [script('koel-cloud-build.mjs'), platform, 'test'], {
      env: { ...process.env, GITHUB_WORKSPACE: root, GITHUB_ENV: envFile, GITHUB_OUTPUT: outputs, ...values },
      encoding: 'utf8',
    })
    assert.equal(result.status, 0, result.stderr)
    assert.equal(readFileSync(envFile, 'utf8'),
      `${prefix}KOEL_API_URL=${values.KOEL_API_URL}\n${prefix}KOEL_RELAY_URL=${values.KOEL_RELAY_URL}\n`)
    assert.match(readFileSync(outputs, 'utf8'), /needs-relay=false/)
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

test('forks receive an actionable error before contacting the private repository', () => {
  const result = spawnSync('bash', [script('checkout-koel-relay.sh')], {
    env: { ...process.env, KOEL_RELAY_DEPLOY_KEY: '' }, encoding: 'utf8',
  })
  assert.equal(result.status, 1)
  assert.match(result.stdout, /KOEL_RELAY_DEPLOY_KEY.*Fork PRs/)
})

test('signing script checks the certificate and stages only a verified APK and checksum', (t) => {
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
  const right = sign(cert)
  assert.equal(right.status, 0, right.stderr)
  assert.equal(readFileSync(join(root, 'dist/signed.apk'), 'utf8'), 'fixture apk')
  const checksum = createHash('sha256').update('fixture apk').digest('hex')
  assert.equal(readFileSync(join(root, 'dist/SHA256SUMS.txt'), 'utf8'), `${checksum}  signed.apk\n`)
  assert.doesNotMatch(right.stdout + right.stderr, /store-fixture|password-fixture|fixture only/)
})
