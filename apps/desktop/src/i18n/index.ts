import i18n from 'i18next'
import { initReactI18next } from 'react-i18next'
import { APP_NAME } from '../lib/constants'
import { UI_LANGUAGES } from './languages'
import en from './locales/en.json'
import { siModePostProcessor } from './siMode'

const savedLang =
  typeof localStorage !== 'undefined' ? localStorage.getItem('ui_language') || 'en' : 'en'

i18n
  .use(initReactI18next)
  .use(siModePostProcessor)
  .init({
    resources: { en: { translation: en } },
    lng: 'en',
    // A string missing from a table shows in English. `zh-Hant` must not fall back to the
    // Simplified table, so the fallback is explicit.
    fallbackLng: { 'zh-Hant': ['en'], default: ['en'] },
    supportedLngs: UI_LANGUAGES.map((language) => language.value),
    // `zh-Hant` is a whole code here, not `zh` plus a region.
    load: 'currentOnly',
    nonExplicitSupportedLngs: false,
    interpolation: { escapeValue: false, defaultVariables: { appName: APP_NAME } },
    // Plan `si-mode`: does nothing until the switch is on.
    postProcess: ['siMode'],
  })

let latestLanguageRequest = 0

export async function setUiLanguage(value: string): Promise<void> {
  const request = ++latestLanguageRequest
  const normalized = value.toLowerCase()
  const locale = UI_LANGUAGES.find((language) => language.value.toLowerCase() === normalized)
  let nextLanguage = locale?.value ?? value
  if (locale && !i18n.hasResourceBundle(locale.value, 'translation')) {
    try {
      i18n.addResourceBundle(locale.value, 'translation', await locale.load())
    } catch (error) {
      console.error('Failed to load interface language:', locale.value, error)
      nextLanguage = 'en'
    }
  }

  // Resolve the chunk before switching so a slow previous request cannot replace a newer choice.
  if (request === latestLanguageRequest && i18n.language !== nextLanguage) {
    await i18n.changeLanguage(nextLanguage)
  }
}

export const uiLanguageReady = setUiLanguage(savedLang)

export default i18n
