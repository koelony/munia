import { ExternalLink } from 'lucide-react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { accountPlanUrl } from '../lib/cloudAccount'

export function CloudUpgradeLink() {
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
          void openUrl(billing).catch(() => setOpenFailed(true))
        }}
      >
        {t('cloudPlan.upgrade')} <ExternalLink size={13} aria-hidden="true" />
      </button>
      {openFailed && (
        <p role="alert" className="text-error">
          {t('membership.openFailed')}
        </p>
      )}
    </>
  )
}
