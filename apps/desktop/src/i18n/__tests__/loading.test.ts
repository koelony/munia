import { expect, it } from 'vitest'
import i18n, { setUiLanguage, uiLanguageReady } from '../index'

it('loads only the requested interface locale and keeps a newer selection', async () => {
  await uiLanguageReady
  expect(i18n.hasResourceBundle('en', 'translation')).toBe(true)
  expect(i18n.hasResourceBundle('zh-Hant', 'translation')).toBe(false)

  const pending = setUiLanguage('zh-Hant')
  await setUiLanguage('en')
  await pending
  expect(i18n.language).toBe('en')

  await setUiLanguage('zh-Hant')
  expect(i18n.t('common.cancel')).toBe('取消')
  expect(i18n.hasResourceBundle('zh', 'translation')).toBe(false)
  await setUiLanguage('en')
})
