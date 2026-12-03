import { afterEach, describe, expect, it, vi } from 'vitest'
import i18n, { setUiLanguage } from '../../i18n'
import { UI_LANGUAGES } from '../../i18n/languages'
import { APP_NAME } from '../constants'
import { WINDOWS_TEXT_KEYS, platformTextKey, tp } from '../platformText'

const FORBIDDEN_WINDOWS_TERMS = [
  /\bmac\b/i,
  /macos/i,
  /apple\s*silicon/i,
  /applescript/i,
  /keychain/i,
  /鑰匙串/,
  /鑰匙圈/,
  /钥匙串/,
  /キーチェーン/,
  /schlüsselbund/i,
  /trousseau/i,
  /llavero/i,
]

function readPath(obj: unknown, dotPath: string): unknown {
  return dotPath
    .split('.')
    .reduce<unknown>(
      (acc, part) =>
        acc && typeof acc === 'object' ? (acc as Record<string, unknown>)[part] : undefined,
      obj,
    )
}

describe('platformText & Windows copy across all 7 locales', () => {
  const originalPlatformDescriptor = Object.getOwnPropertyDescriptor(window.navigator, 'platform')

  function setPlatform(value: string) {
    Object.defineProperty(window.navigator, 'platform', {
      value,
      configurable: true,
    })
  }

  afterEach(() => {
    if (originalPlatformDescriptor) {
      Object.defineProperty(window.navigator, 'platform', originalPlatformDescriptor)
    } else {
      Reflect.deleteProperty(window.navigator, 'platform')
    }
  })

  it('selects *Windows keys on Win32 and base keys elsewhere without altering unmapped keys', () => {
    setPlatform('MacIntel')
    expect(platformTextKey('webSearch.setupTitle')).toBe('webSearch.setupTitle')
    expect(platformTextKey('settings.generalPane.output')).toBe('settings.generalPane.output')

    setPlatform('Win32')
    expect(platformTextKey('webSearch.setupTitle')).toBe('webSearch.setupTitleWindows')
    expect(platformTextKey('settings.generalPane.output')).toBe('settings.generalPane.output')

    const t = vi.fn((k: string, opts?: Record<string, unknown>) =>
      opts ? `${k}:${JSON.stringify(opts)}` : k,
    )
    expect(tp(t, 'settings.handsFree.needsModel', { name: 'Sam', size: 60 })).toBe(
      'settings.handsFree.needsModelWindows:{"name":"Sam","size":60}',
    )
    expect(tp(t, 'webSearch.thisMacOnly')).toBe('webSearch.thisMacOnlyWindows')
  })

  it('provides non-empty Windows translations without Mac/Keychain wording in all 7 locales', async () => {
    for (const { value: lang, load } of UI_LANGUAGES) {
      const json = await load()
      for (const baseKey of WINDOWS_TEXT_KEYS) {
        const winKey = `${baseKey}Windows`
        const value = readPath(json, winKey)
        expect(typeof value, `${lang}:${winKey} must be a string`).toBe('string')
        expect(
          (value as string).trim().length,
          `${lang}:${winKey} must be non-empty`,
        ).toBeGreaterThan(0)
        for (const forbidden of FORBIDDEN_WINDOWS_TERMS) {
          expect(value, `${lang}:${winKey} leaked ${forbidden}`).not.toMatch(forbidden)
        }
        if (baseKey !== 'whatsNew.renamed') {
          expect(value, `${lang}:${winKey} must not hardcode OraType`).not.toMatch(/oratype/i)
        }
      }
    }
  })

  it('renders Windows web-search strings with Munia and never leaks OraType in any locale', async () => {
    setPlatform('Win32')
    expect(APP_NAME).toBe('Munia')

    for (const { value: lang } of UI_LANGUAGES) {
      await setUiLanguage(lang)
      const t = (key: string, options?: Record<string, unknown>) =>
        i18n.t(key, { ...options, lng: lang })
      for (const key of ['webSearch.builtinDetail', 'webSearch.setupBody', 'whatsNew.webSearch']) {
        const rendered = tp(t, key)
        expect(rendered, `${lang}:${key} must render ${APP_NAME}`).toContain(APP_NAME)
        expect(rendered, `${lang}:${key} must not leak OraType`).not.toMatch(/oratype/i)
        expect(rendered, `${lang}:${key} must resolve {{appName}}`).not.toContain('{{appName}}')
      }
    }
    await setUiLanguage('en')
  })
})
