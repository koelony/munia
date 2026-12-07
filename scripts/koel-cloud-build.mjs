#!/usr/bin/env node
import { appendFileSync, existsSync, readFileSync } from 'node:fs'
import { Resolver } from 'node:dns/promises'
import { BlockList, isIP } from 'node:net'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const manifests = {
  desktop: 'apps/desktop/src-tauri/Cargo.toml',
  android: 'apps/android/native/Cargo.toml',
}

export function buildSettings(root, platform) {
  if (!Object.hasOwn(manifests, platform)) throw new Error('Choose desktop or android.')
  const read = (file) => {
    const path = join(root, file)
    return existsSync(path) ? readFileSync(path, 'utf8') : ''
  }
  const config = JSON.parse(read('.github/koel-cloud.json'))
  if (!/^[a-f0-9]{40}$/.test(config.relayRevision) ||
      typeof config.release?.[platform] !== 'boolean') {
    throw new Error('Set a full KoelRelay commit and a boolean for each platform in .github/koel-cloud.json.')
  }

  const manifest = read(manifests[platform])
  const desktopCapability = read('apps/desktop/src-tauri/src/commands/misc.rs')
  // Fail closed if the current desktop capability loses its debug-only guard before
  // the release setting is updated. Keep the explicit setting in sync when enabling a build.
  const desktopRelease = /^\s*account_dev: true,/m.test(desktopCapability) &&
    !/#\[cfg\([^\n]*debug_assertions[^\n]*\)\]\s*account_dev: true,/.test(desktopCapability)
  const androidRelease = existsSync(join(root,
    'apps/android/app/src/release/java/dev/munia/android/AccountService.kt'))
  const releaseEnabled = config.release[platform] ||
    (platform === 'desktop' ? desktopRelease : androidRelease)
  return {
    relayRevision: config.relayRevision,
    needsRelay: /\bpath\s*=\s*["'][^"']*\/koel-relay\/?["']/.test(manifest),
    releaseEnabled,
  }
}

export function serviceOrigins(env, requireProduction) {
  const names = ['KOEL_API_URL', 'KOEL_RELAY_URL']
  const missing = names.filter(name => !env[name]?.trim())
  if (requireProduction && missing.length) {
    throw new Error(`Set repository variables ${missing.join(' and ')} to the production HTTPS origins.`)
  }
  const origins = {}
  for (const name of names) {
    const value = env[name]?.trim()
    if (!value) continue
    let parsed
    try {
      parsed = new URL(value)
    } catch {
      throw new Error(`${name} must be a well-formed service origin.`)
    }
    if (!['http:', 'https:'].includes(parsed.protocol) || parsed.username ||
        parsed.password || parsed.search || parsed.hash || parsed.pathname !== '/' ||
        /[\r\n]/.test(value)) {
      throw new Error(`${name} must contain only a service origin, without credentials, a path or a query.`)
    }
    const host = parsed.hostname.replace(/\.$/, '')
    const labels = host.split('.')
    const testName = labels.slice(0, -1).join('.').split(/[.-]/)
      .some(label => /^(dev|staging|test|preview|localhost|local)$/.test(label))
    if (requireProduction && (parsed.protocol !== 'https:' || labels.length < 2 ||
        isIP(host.replace(/^\[|\]$/g, '')) || testName ||
        /\.(local|localhost|test|invalid|example|internal|lan|home)$/.test(host))) {
      throw new Error(`${name} must use a public production HTTPS hostname. Development, local and staging origins are for test builds.`)
    }
    origins[name] = parsed.origin
  }
  return origins
}

export async function requirePublicAddresses(origins, resolveAddresses = async host => {
  const dns = new Resolver({ timeout: 3000, tries: 1 })
  const results = await Promise.allSettled([dns.resolve4(host), dns.resolve6(host)])
  return results.flatMap(result => result.status === 'fulfilled' ? result.value : [])
}) {
  const nonPublicIPv4 = new BlockList()
  for (const [address, prefix] of [
    ['0.0.0.0', 8], ['10.0.0.0', 8], ['100.64.0.0', 10], ['127.0.0.0', 8],
    ['169.254.0.0', 16], ['172.16.0.0', 12], ['192.0.0.0', 24], ['192.0.2.0', 24],
    ['192.168.0.0', 16], ['198.18.0.0', 15], ['198.51.100.0', 24],
    ['203.0.113.0', 24], ['224.0.0.0', 3],
  ]) nonPublicIPv4.addSubnet(address, prefix)
  const globalIPv6 = new BlockList()
  globalIPv6.addSubnet('2000::', 3, 'ipv6')
  const documentationIPv6 = new BlockList()
  documentationIPv6.addSubnet('2001:db8::', 32, 'ipv6')
  const isPublic = address => {
    if (isIP(address) === 4) return !nonPublicIPv4.check(address)
    return isIP(address) === 6 && globalIPv6.check(address, 'ipv6') &&
      !documentationIPv6.check(address, 'ipv6')
  }
  for (const [name, origin] of Object.entries(origins)) {
    const addresses = await resolveAddresses(new URL(origin).hostname)
    if (!addresses.length || !addresses.every(isPublic)) {
      throw new Error(`${name} must resolve to public service addresses. Check the production DNS records.`)
    }
  }
}

async function configure() {
  const [, , platform, mode] = process.argv
  if (mode !== 'test' && mode !== 'release') throw new Error('Choose test or release build mode.')
  const root = process.env.GITHUB_WORKSPACE || process.cwd()
  const settings = buildSettings(root, platform)
  const production = mode === 'release' && settings.releaseEnabled
  const origins = serviceOrigins(process.env, production)
  if (production) await requirePublicAddresses(origins)
  const prefix = platform === 'desktop' ? 'VITE_' : ''
  console.log(`Koel Cloud in ${platform} releases: ${settings.releaseEnabled}; sibling KoelRelay required: ${settings.needsRelay}`)
  for (const [name, value] of Object.entries(origins)) {
    appendFileSync(process.env.GITHUB_ENV, `${prefix}${name}=${value}\n`)
  }
  appendFileSync(process.env.GITHUB_OUTPUT, [
    `needs-relay=${settings.needsRelay}`,
    `relay-revision=${settings.relayRevision}`,
    '',
  ].join('\n'))
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  configure().catch(error => {
    console.error(error.message)
    process.exitCode = 1
  })
}
