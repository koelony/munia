import { useContext, useState } from 'react'
import { useTranslation } from 'react-i18next'
import { cloudIntegrationEnabled } from '../../lib/cloudIntegration'
import type { CloudDictionary } from '../../lib/tauri'
import { PageFrame } from '../PageFrame'
import { SegmentedControl } from '../Settings/shared/SegmentedControl'
import { CloudDictionaryContext } from './dictionaryBook'
import { DictionaryPresets } from './DictionaryPresets'
import { DictionarySync } from './DictionarySync'

/** The selected book controls editing only. Dictation uses both when Cloud is active. */
export function DictionaryPage() {
  const { t } = useTranslation()
  const cloud = useContext(CloudDictionaryContext)
  const [selected, select] = useState<CloudDictionary>()
  const editingCloud = !!cloud && selected === cloud
  const models = cloudIntegrationEnabled() ? 'Koelony Cloud / Qwen3-ASR' : 'Qwen3-ASR'
  return (
    <PageFrame
      title={t('nav.dictionary')}
      subtitle={t('dictionary.subtitle')}
      toolbar={
        cloud && (
          <div className="flex flex-wrap items-center gap-2.5">
            <SegmentedControl
              ariaLabel={t('dictSync.edit')}
              options={[
                { value: 'local', label: t('dictSync.local') },
                { value: 'cloud', label: t('dictSync.cloud') },
              ]}
              value={editingCloud ? 'cloud' : 'local'}
              onChange={(value) => select(value === 'cloud' ? cloud : undefined)}
            />
            <p className="flex-1 basis-52 text-[12px] text-text-secondary">{t('dictSync.both')}</p>
          </div>
        )
      }
    >
      <div className="mb-4 space-y-0.5 text-[12px] leading-[18px] text-text-secondary">
        <p>{t('dictionary.supportSpeech', { models })}</p>
        <p>{t('dictionary.supportText')}</p>
      </div>
      <DictionarySync />
      <DictionaryPresets
        key={editingCloud ? 'cloud' : 'local'}
        cloud={editingCloud ? cloud : undefined}
      />
    </PageFrame>
  )
}
