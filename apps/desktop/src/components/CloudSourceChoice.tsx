import { ExternalLink } from 'lucide-react'
import { openUrl } from '@tauri-apps/plugin-opener'
import { useId, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { accountPlanUrl } from '../lib/cloudAccount'
import type { CloudSource } from '../lib/cloudSourceChoice'
import type { Plan } from './MembershipCard'
import './cloud-source-choice.css'

export function CloudSourceChoice({
  plan,
  source,
  onChange,
  hasDevices,
  busy = false,
  children,
}: {
  plan: Plan
  source: CloudSource
  onChange: (source: CloudSource) => void
  hasDevices: boolean
  busy?: boolean
  children?: ReactNode
}) {
  const { t } = useTranslation()
  const id = useId()
  const [openFailed, setOpenFailed] = useState(false)
  const billing = plan === 'free' ? accountPlanUrl() : null
  const options = [
    { id: 'local', title: t('cloudPlan.local'), detail: t('cloudPlan.localDesktop') },
    { id: 'devices', title: t('cloudPlan.devices'), detail: t('cloudPlan.deviceDetail') },
    { id: 'cloud', title: 'Koelony Cloud', detail: t('cloudPlan.cloudDetail') },
  ] as const

  return (
    <fieldset
      className="cloud-source-options"
      aria-label={t('cloudPlan.settingsTitle')}
      disabled={busy}
    >
      {options.map(({ id: value, title, detail }) => {
        if (value === 'cloud' && plan === 'free') {
          const copy = (
            <span>
              <strong>{title}</strong>
              <span>{t('cloudPlan.excluded')}</span>
            </span>
          )
          return (
            <div className="cloud-source-option" data-disabled="true" key={value}>
              {billing ? (
                <button
                  type="button"
                  className="cloud-source-choice cloud-source-upgrade"
                  onClick={() => {
                    setOpenFailed(false)
                    void openUrl(billing).catch(() => setOpenFailed(true))
                  }}
                >
                  {copy}
                  <span className="cloud-source-upgrade-action">
                    {t('cloudPlan.upgrade')} <ExternalLink size={13} aria-hidden="true" />
                  </span>
                </button>
              ) : (
                <div className="cloud-source-choice cloud-source-unavailable" aria-disabled="true">
                  {copy}
                </div>
              )}
              {openFailed && (
                <p className="px-3 pb-2 text-error" role="alert">
                  {t('membership.openFailed')}
                </p>
              )}
            </div>
          )
        }
        return (
          <div className="cloud-source-option" data-selected={source === value} key={value}>
            <label className="cloud-source-choice">
              <input
                type="radio"
                name={id}
                value={value}
                checked={source === value}
                onChange={() => onChange(value)}
              />
              <span>
                <strong>{title}</strong>
                <span>{detail}</span>
              </span>
              {value === 'devices' && !hasDevices && (
                <span className="cloud-source-reason">{t('cloudPlan.noDevices')}</span>
              )}
            </label>
            {value === 'devices' && source === value && children && (
              <div className="cloud-source-device-list">{children}</div>
            )}
          </div>
        )
      })}
    </fieldset>
  )
}
