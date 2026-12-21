#!/usr/bin/env node
import { execFileSync } from 'node:child_process'
import { existsSync, readFileSync } from 'node:fs'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { buildSettings, originNames, requirePublicAddresses, serviceOrigins } from './koel-cloud-build.mjs'

const read = (root, file) => readFileSync(join(root, file), 'utf8')
const semver = /^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$/
const desktopSecrets = ['APPLE_CERTIFICATE', 'APPLE_CERTIFICATE_PASSWORD', 'TAURI_SIGNING_PRIVATE_KEY']
const androidSecrets = ['ANDROID_KEYSTORE_BASE64', 'ANDROID_KEYSTORE_PASSWORD', 'ANDROID_KEY_ALIAS', 'ANDROID_KEY_PASSWORD']

function cargoVersion(root, manifest, lock) {
  // Read the package stanza, without matching a dependency's version.
  const fields = manifest.split(/^\[/m).find(section => section.startsWith('package]'))
  const name = fields?.match(/^name\s*=\s*"([^"]+)"/m)?.[1]
  const cargo = fields?.match(/^version\s*=\s*"([^"]+)"/m)?.[1]
  const locked = read(root, lock).split('[[package]]').some(entry =>
    entry.match(/^name\s*=\s*"([^"]+)"/m)?.[1] === name &&
    entry.match(/^version\s*=\s*"([^"]+)"/m)?.[1] === cargo)
  if (!name || !cargo || !locked) {
    throw new Error(`Update the package version and regenerate ${lock}.`)
  }
  return cargo
}

export function releaseVersion(root, platform, { requireNotes = true } = {}) {
  let version
  if (platform === 'desktop') {
    const app = 'apps/desktop'
    const pkg = JSON.parse(read(root, `${app}/package.json`))
    const conf = JSON.parse(read(root, `${app}/src-tauri/tauri.conf.json`))
    const lock = JSON.parse(read(root, `${app}/package-lock.json`))
    const cargo = cargoVersion(root, read(root, `${app}/src-tauri/Cargo.toml`), `${app}/src-tauri/Cargo.lock`)
    version = pkg.version
    if (cargo !== version || lock.version !== version || lock.packages?.['']?.version !== version ||
        ![version, '../package.json'].includes(conf.version)) {
      throw new Error('Synchronize desktop package.json, package-lock.json, Cargo.toml, Cargo.lock and the Tauri version.')
    }
    if (!semver.test(version)) throw new Error('Use an X.Y.Z desktop version.')
    if (requireNotes) {
      const data = read(root, `${app}/src/lib/whatsNew.ts`)
      const escaped = version.replaceAll('.', '\\.')
      const entry = data.match(new RegExp(`version:\\s*'${escaped}'\\s*,\\s*changeKeys:\\s*\\[([^\\]]*)\\]`))
      const keys = entry ? [...entry[1].matchAll(/'([^']+)'/g)].map(match => match[1]) : []
      const strings = JSON.parse(read(root, `${app}/src/i18n/locales/en.json`)).whatsNew
      if (!keys.length || keys.some(key => !strings?.[key]?.trim())) {
        throw new Error(`Add an English What's New entry for desktop ${version} in whatsNew.ts and en.json.`)
      }
    }
  } else if (platform === 'android') {
    const app = 'apps/android'
    if (!existsSync(join(root, app, 'app/build.gradle.kts'))) {
      throw new Error('Android is absent from this checkout. Check out a commit that contains the app.')
    }
    const gradle = read(root, `${app}/app/build.gradle.kts`)
    version = gradle.match(/^\s*versionName\s*=\s*"([^"]+)"/m)?.[1]
    if (!semver.test(version) || !/^\s*versionCode\s*=\s*[1-9][0-9]*\b/m.test(gradle)) {
      throw new Error('Set an X.Y.Z versionName and a positive versionCode in Android app/build.gradle.kts.')
    }
    const nativeManifest = `${app}/native/Cargo.toml`
    if (existsSync(join(root, nativeManifest)) &&
        cargoVersion(root, read(root, nativeManifest), `${app}/native/Cargo.lock`) !== version) {
      throw new Error('Match the Android versionName in the JNI Cargo.toml and Cargo.lock.')
    }
    if (requireNotes) {
      const notesFile = join(root, app, 'CHANGELOG.md')
      const notes = existsSync(notesFile) ? readFileSync(notesFile, 'utf8') : ''
      const section = notes.split(/^##\s+/m).find(part => part.split('\n')[0] === version)
      if (!section?.split('\n').slice(1).join('\n').trim()) {
        throw new Error(`Add a What's New section headed "## ${version}" to apps/android/CHANGELOG.md.`)
      }
    }
  } else {
    throw new Error('Choose desktop or android.')
  }
  return version
}

function gh(args) {
  try {
    return execFileSync('gh', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], timeout: 20000 })
  } catch {
    throw new Error(`Cannot read GitHub ${args[0]} metadata. Run gh auth status and use a maintainer account with access to the repository and its release environment.`)
  }
}

function checkAndroidChecklist({ dryRun, allowOpen }) {
  const path = 'koelony/munia/issues/156'
  const issue = `https://github.com/${path}`
  const warnOrFail = (message) => {
    if (dryRun) console.warn(`Warning: ${message}`)
    else throw new Error(message)
  }

  let state
  try {
    state = gh(['api', `repos/${path}`, '--jq', '.state']).trim()
  } catch {
    warnOrFail(`Cannot reach GitHub to verify the Android release checklist. Check connectivity and GitHub CLI access, then retry. ${issue}`)
    return
  }
  if (state === 'closed') {
    console.error(`Android release checklist is closed. ${issue}`)
    return
  }
  if (state !== 'open') {
    warnOrFail(`GitHub returned an unknown Android release checklist state. Retry the check. ${issue}`)
    return
  }

  const message = `Android release checklist is still open. ${issue}`
  if (allowOpen && !dryRun) {
    console.warn(`Warning: ${message} Continuing with --allow-open-android-checklist.`)
  } else {
    warnOrFail(`${message} Complete and close it before releasing, or pass --allow-open-android-checklist if a maintainer approves an exception.`)
  }
}

async function main() {
  const [, , platform = 'desktop', ...args] = process.argv
  let repository = 'koelony/munia'
  let expected
  let metadataOnly = false
  let printBuildVersion = false
  let allowOpenAndroidChecklist = false
  while (args.length) {
    switch (args.shift()) {
      case '--repo': repository = args.shift(); break
      case '--version': expected = args.shift(); if (!semver.test(expected)) throw new Error('Pass --version X.Y.Z.'); break
      case '--metadata-only': metadataOnly = true; break
      case '--print-build-version': printBuildVersion = true; break
      case '--allow-open-android-checklist': allowOpenAndroidChecklist = true; break
      default: throw new Error('Usage: node scripts/release-check.mjs [desktop|android] [--version X.Y.Z] [--repo OWNER/REPO] [--allow-open-android-checklist]')
    }
  }
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(repository)) throw new Error('Pass --repo OWNER/REPO.')
  const root = process.env.GITHUB_WORKSPACE || process.cwd()
  const version = releaseVersion(root, platform, { requireNotes: !printBuildVersion })
  if (expected && expected !== version) throw new Error(`Requested version ${expected} does not match ${version}.`)
  if (allowOpenAndroidChecklist && platform !== 'android') {
    throw new Error('--allow-open-android-checklist is only for Android releases.')
  }
  if (platform === 'android') {
    checkAndroidChecklist({ dryRun: printBuildVersion, allowOpen: allowOpenAndroidChecklist })
  }
  if (printBuildVersion) {
    console.log(version)
    return
  }
  const settings = buildSettings(root, platform)
  const featureFile = join(root, 'features.json')
  const features = existsSync(featureFile) ? JSON.parse(readFileSync(featureFile, 'utf8')) : {}
  for (const [name, value] of Object.entries(features)) {
    if (typeof value !== 'boolean') throw new Error('Feature flags in features.json must be booleans.')
    console.log(`${name}=${value}`)
  }
  console.log(`${platform} ${version}, KoelCloudRelease=${settings.releaseEnabled}`)
  if (metadataOnly) return

  const errors = []
  const names = (kind, extra = []) => new Set(
    JSON.parse(gh([kind, 'list', '--repo', repository, '--json', 'name', ...extra])).map(item => item.name),
  )
  let signingSecrets
  if (platform === 'android') {
    try {
      signingSecrets = names('secret', ['--env', 'release'])
    } catch {
      throw new Error(`Cannot read signing secret names in the release environment. Create that GitHub environment if it is missing, confirm maintainer access and add ${androidSecrets.join(', ')}.`)
    }
  } else {
    signingSecrets = names('secret')
  }
  for (const name of platform === 'android' ? androidSecrets : desktopSecrets) {
    if (!signingSecrets.has(name)) errors.push(`Add ${name} to ${platform === 'android' ? 'the release environment' : 'repository secrets'}.`)
  }
  const repoVariables = names('variable')
  if (platform === 'desktop' && settings.releaseEnabled &&
      !repoVariables.has('KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION')) {
    errors.push('Add KOEL_GOOGLE_DESKTOP_CLIENT_ID_PRODUCTION to repository variables.')
  }
  const values = {}
  for (const name of originNames(platform)) {
    if (repoVariables.has(name)) {
      values[name] = gh(['variable', 'get', name, '--repo', repository]).trim()
    }
  }
  try {
    const origins = serviceOrigins(values, settings.releaseEnabled, platform)
    if (settings.releaseEnabled) await requirePublicAddresses(origins)
    for (const [name, origin] of Object.entries(origins)) {
      if (name === 'KOEL_APP_URL') continue
      try {
        const response = await fetch(new URL('/healthz', origin), {
          redirect: 'error',
          signal: AbortSignal.timeout(8000),
        })
        const body = (await response.text()).trim()
        if (!response.ok || !(body === 'ok' || JSON.parse(body).status === 'ok')) throw new Error()
        console.log(`${name} health check passed.`)
      } catch {
        errors.push(`${name} did not pass /healthz. Check the configured origin, TLS and service status.`)
      }
    }
  } catch (error) {
    errors.push(error.message)
  }
  if (errors.length) throw new Error(errors.join('\n'))
  console.log('Release check passed.')
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => {
    console.error(error.message)
    process.exitCode = 1
  })
}
