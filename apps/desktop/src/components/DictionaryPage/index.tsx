import { DictionarySync } from './DictionarySync'
import { useTranslation } from 'react-i18next'
import { DictionaryPresets } from './DictionaryPresets'
import { PageFrame } from '../PageFrame'

/** The Dictionary tab: words speech recognition should know, and fixes applied after it. */
export function DictionaryPage() {
  const { t } = useTranslation()
  return (
    <PageFrame title={t('nav.dictionary')} subtitle={t('dictionary.subtitle')}>
      <DictionarySync />
      <DictionaryPresets />
    </PageFrame>
  )
}
