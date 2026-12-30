import { ArrowUpRight } from 'lucide-react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { accountPlanUrl } from '../lib/cloudAccount'
import './cloud-source-choice.css'

export function CloudUpgradeLink({ onOpened }: { onOpened?: () => void }) {
  const { t } = useTranslation()
  const [openFailed, setOpenFailed] = useState(false)
  const billing = accountPlanUrl()
  if (!billing) return null
  return (
    <>
      <button
        type="button"
        className="link-button cloud-source-upgrade-action"
        onClick={() => {
          setOpenFailed(false)
          void openUrl(billing).then(onOpened, () => setOpenFailed(true))
        }}
      >
        {t('cloudPlan.learnLite')} <ArrowUpRight size={14} aria-hidden="true" />
      </button>
      {openFailed && (
        <span role="alert" className="block text-[12px] text-error">
          {t('membership.openFailed')}
        </span>
      )}
    </>
  )
}
