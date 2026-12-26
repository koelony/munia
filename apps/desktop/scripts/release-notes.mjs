#!/usr/bin/env node
// Prints the GitHub release notes for one version (see docs/releasing.md).
//
// The changes come from What's New (src/lib/whatsNew.ts, English strings in
// src/i18n/locales/en.json), so the release page and the Home tab say the same thing.
//
// Usage:
//   node scripts/release-notes.mjs 1.0.0 > notes.md
import { readFileSync } from 'node:fs'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const version = (process.argv[2] || '').replace(/^v/, '')
if (!version) {
  console.error('Usage: node scripts/release-notes.mjs <version>')
  process.exit(1)
}

// whatsNew.ts is plain data: find this version's entry and its quoted change keys.
const source = readFileSync(join(root, 'src/lib/whatsNew.ts'), 'utf8')
const entry = source.match(
  new RegExp(`version:\\s*'${version.replace(/\./g, '\\.')}'\\s*,\\s*changeKeys:\\s*\\[([^\\]]*)\\]`),
)
const { productName } = JSON.parse(readFileSync(join(root, 'src-tauri/tauri.conf.json'), 'utf8'))
const strings = JSON.parse(readFileSync(join(root, 'src/i18n/locales/en.json'), 'utf8')).whatsNew
const changes = entry ? [...entry[1].matchAll(/'([^']+)'/g)].map((m) => (strings[m[1]] ?? m[1]).replaceAll('{{appName}}', productName)) : []

const lines = [
  `## What's New in ${version}`,
  '',
  ...(changes.length
    ? changes.map((c) => `- ${c}`)
    : [`No What's New entry for ${version} yet (src/lib/whatsNew.ts).`]),
  '',
  '## Install on Apple Silicon',
  '',
  '1. Download the `aarch64.dmg` (or the `aarch64.zip`) below. It is for Macs with Apple Silicon.',
  `2. Open the DMG and drag ${productName} to Applications.`,
  '3. This build is not signed or notarised by Apple yet, so macOS blocks it the first time.',
  `   Right-click ${productName}.app and choose **Open** (on macOS 15 and later: System Settings →`,
  '   Privacy & Security → **Open Anyway**), or run this once in Terminal:',
  '',
  '   ```sh',
  `   xattr -dr com.apple.quarantine /Applications/${productName}.app`,
  '   ```',
  '',
  '4. Allow Microphone and Accessibility when asked, then follow the guided setup.',
  '',
  '## Install on Windows x64',
  '',
  'Run the NSIS setup executable, or extract the complete portable ZIP and launch Munia.exe.',
  'These builds have no Authenticode signature yet. If SmartScreen warns about an unknown publisher, choose **More info → Run anyway**.',
  'Smart App Control on Windows 11 can block them and has no exception for a single app. See the',
  '[README](https://github.com/koelony/munia#download) before you change it, and the',
  '[code signing policy](https://github.com/koelony/munia/blob/main/docs/code-signing-policy.md).',
  '',
  'Installed copies support signed updates. A portable copy keeps everything in its `userdata` folder.',
  'To update it, quit Munia and extract the new ZIP to the same place, replacing the files.',
  '',
  '`SHA256SUMS.txt` lists the SHA-256 of each file. Check a download with',
  '`shasum -a 256 -c SHA256SUMS.txt --ignore-missing` in the folder you downloaded to.',
]
console.log(lines.join('\n'))
