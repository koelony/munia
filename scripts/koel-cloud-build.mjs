#!/usr/bin/env node
import { appendFileSync, existsSync, readFileSync } from 'node:fs'
import { Resolver } from 'node:dns/promises'
import { BlockList, isIP } from 'node:net'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

export function buildSettings(root, platform) {
  if (platform !== 'desktop' && platform !== 'android') throw new Error('Choose desktop or android.')
  const read = (file) => {
    const path = join(root, file)
    return existsSync(path) ? readFileSync(path, 'utf8') : ''
  }
  const config = JSON.parse(read('.github/koel-cloud.json'))
  if (typeof config.release?.[platform] !== 'boolean') {
    throw new Error('Set a release boolean for each platform in .github/koel-cloud.json.')
  }

  // Only configurations and commands used for signed releases count here.
  // The local staging and production overlays are always available to developers.
  const cloudFeatures = new Set(['cloud-integration', 'cloud-production', 'cloud-staging'])
  const releaseConfigs = ['tauri.conf.json', 'tauri.release.conf.json', 'tauri.windows.conf.json']
  const releaseCommands = [
    '.github/workflows/release.yml',
    'apps/desktop/scripts/build-portable-windows.ps1',
    'apps/desktop/scripts/build-installer-windows.ps1',
  ]
  const desktopRelease = releaseConfigs.some(file => {
    const { build } = JSON.parse(read(`apps/desktop/src-tauri/${file}`) || '{}')
    return build?.features?.some(feature => cloudFeatures.has(feature))
  }) || releaseCommands.some(file => {
    const commands = read(file).replace(/^\s*#.*$/gm, '')
    return /--config[= ]+[^\n]*tauri\.(?:windows-)?(?:production|staging)\.conf\.json/.test(commands) ||
      /--features[= ]+[^\n]*cloud-(?:integration|production|staging)/.test(commands) ||
      /\brun build:(?:production|staging)-app\b/.test(commands)
  })
  const androidRelease = existsSync(join(root,
    'apps/android/app/src/release/java/dev/munia/android/AccountService.kt'))
  const releaseEnabled = config.release[platform] ||
    (platform === 'desktop' ? desktopRelease : androidRelease)
  return { releaseEnabled }
}

export function originNames(platform) {
  const names = ['KOEL_API_URL', 'KOEL_RELAY_URL']
  if (platform === 'desktop') names.push('KOEL_APP_URL')
  return names
}

export function serviceOrigins(env, requireProduction, platform) {
  const names = originNames(platform)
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
    if (name === 'KOEL_APP_URL' && parsed.protocol !== 'https:') {
      throw new Error('KOEL_APP_URL must be an HTTPS account site origin.')
    }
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
  const origins = serviceOrigins(process.env, production, platform)
  if (production) await requirePublicAddresses(origins)
  const prefix = platform === 'desktop' ? 'VITE_' : ''
  console.log(`Koel Cloud in ${platform} releases: ${settings.releaseEnabled}`)
  for (const [name, value] of Object.entries(origins)) {
    appendFileSync(process.env.GITHUB_ENV, `${prefix}${name}=${value}\n`)
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  configure().catch(error => {
    console.error(error.message)
    process.exitCode = 1
  })
}
