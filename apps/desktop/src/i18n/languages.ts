/**
 * Plan `ui-languages`: the interface languages. Each one is a string table in
 * `src/i18n/locales/<code>.json` (see docs/dev/translating.md). To add a language, add its file
 * and one line here; the tray menu labels are in `src-tauri/src/tray.rs`.
 *
 * `zh` is Simplified Chinese: the code older configs stored, so it stays.
 */
import en from './locales/en.json'

export const UI_LANGUAGES = [
  { value: 'en', label: 'English', load: async () => en },
  { value: 'zh', label: '简体中文', load: async () => (await import('./locales/zh.json')).default },
  {
    value: 'zh-Hant',
    label: '繁體中文',
    load: async () => (await import('./locales/zh-Hant.json')).default,
  },
  { value: 'es', label: 'Español', load: async () => (await import('./locales/es.json')).default },
  { value: 'fr', label: 'Français', load: async () => (await import('./locales/fr.json')).default },
  { value: 'de', label: 'Deutsch', load: async () => (await import('./locales/de.json')).default },
  { value: 'ja', label: '日本語', load: async () => (await import('./locales/ja.json')).default },
] as const
