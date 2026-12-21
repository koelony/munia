import { useTranslation } from 'react-i18next'
import { useAppStore } from '../../stores/appStore'
import { activeSpeechPreset } from '../../lib/connectionStatus'
import { LANGUAGES } from '../../lib/constants'
import { Group, Row } from '../ui/Group'
import { ModelPlacement } from './ModelPlacement'
import { useModelPlacement } from '../../hooks/useRelaySources'
import { SpeechEngineChoice } from '../Speech/SpeechEngineChoice'

export function SttPane() {
  const placement = useModelPlacement()
  const config = useAppStore((s) => s.config)
  const updateConfig = useAppStore((s) => s.updateConfig)
  const { t } = useTranslation()
  const active = activeSpeechPreset(config)

  const handleLanguageChange = (language: string) => {
    updateConfig({
      speech_presets: config.speech_presets.map((preset) =>
        preset.id === active.id ? { ...preset, language } : preset,
      ),
    })
  }

  return (
    <div>
      <ModelPlacement placement={placement} model="speech" />
      {!placement.remote && (
        <div className="mt-[22px] first:mt-0">
          <SpeechEngineChoice />
        </div>
      )}

      <Group label={t('speech.languageGroup')}>
        <Row label={t('speech.spokenLanguage')} help={t('speech.spokenLanguageHelp')}>
          <select
            aria-label={t('speech.spokenLanguage')}
            value={active.language || 'auto'}
            onChange={(event) => handleLanguageChange(event.target.value)}
            className="popup"
          >
            {LANGUAGES.map((language) => (
              <option key={language.value} value={language.value}>
                {language.labelKey ? t(language.labelKey) : language.label}
              </option>
            ))}
          </select>
        </Row>
      </Group>
    </div>
  )
}
