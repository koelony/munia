import { Check } from 'lucide-react'
import { useId, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useCloudAllowance, type CloudSource } from '../lib/cloudSourceChoice'
import { hostedErrorMessage, type HostedError } from '../lib/hostedInference'
import { CloudUpgradeLink } from './CloudUpgradeLink'
import type { Plan } from './MembershipCard'
import './cloud-source-choice.css'

export function CloudSourceChoice({
  plan,
  user,
  source,
  onChange,
  hasDevices,
  quota,
  busy = false,
  onboarding = false,
  children,
}: {
  plan: Plan
  user?: string
  source: CloudSource
  onChange: (source: CloudSource) => void
  hasDevices: boolean
  quota?: HostedError
  busy?: boolean
  onboarding?: boolean
  children?: ReactNode
}) {
  const { t, i18n } = useTranslation()
  const id = useId()
  const { limit, balance, quotaNotice, showLite } = useCloudAllowance(plan, user, quota)
  const selected = source === 'cloud'
  const showNotice = !selected || onboarding
  const description = quotaNotice ? `${id}-details ${id}-quota` : `${id}-details`
  const detail =
    plan === 'free'
      ? selected
        ? balance
        : t('cloudPlan.freeDetail', { limit })
      : selected && !onboarding
        ? t('cloudPlan.liteActive')
        : t('cloudPlan.cloudDetail')
  const options = [
    { id: 'cloud', title: t('hosted.name'), detail },
    { id: 'local', title: t('cloudPlan.local'), detail: t('cloudPlan.localDesktop') },
    { id: 'devices', title: t('cloudPlan.devices'), detail: t('cloudPlan.deviceDetail') },
  ] as const

  return (
    <fieldset
      className="cloud-source-options"
      aria-label={t('cloudPlan.settingsTitle')}
      disabled={busy}
    >
      {options.map(({ id: value, title, detail }) => (
        <div
          className="cloud-source-option"
          data-source={value}
          data-selected={source === value}
          key={value}
        >
          <div className="cloud-source-choice-row">
            <label className="cloud-source-choice">
              <input
                type="radio"
                name={id}
                value={value}
                checked={source === value}
                aria-describedby={value === 'cloud' ? description : undefined}
                aria-labelledby={value === 'cloud' ? `${id}-cloud` : undefined}
                onChange={() => onChange(value)}
              />
              <span className="cloud-source-copy">
                <strong id={`${id}-${value}`}>{title}</strong>
                <span id={value === 'cloud' ? `${id}-details` : undefined}>
                  {detail}
                  {value === 'cloud' && showNotice && <span>{t('cloudPlan.cloudNotice')}</span>}
                </span>
              </span>
              {value === 'devices' && !hasDevices && (
                <span className="cloud-source-reason">{t('cloudPlan.noDevices')}</span>
              )}
            </label>
            {value === 'cloud' && quotaNotice && (
              <p
                id={`${id}-quota`}
                className="cloud-source-device-list text-text-secondary"
                role="status"
              >
                {hostedErrorMessage(quotaNotice, t, i18n?.language)}
              </p>
            )}
            {value === 'cloud' && (
              <div className="cloud-source-action">
                {!selected ? (
                  <button
                    type="button"
                    className="btn-accent cloud-source-switch"
                    aria-describedby={description}
                    onClick={() => onChange('cloud')}
                  >
                    {t('cloudPlan.switchToCloud')}
                  </button>
                ) : showLite && (!onboarding || quotaNotice) ? (
                  <CloudUpgradeLink />
                ) : (
                  <span className="cloud-source-selected" aria-hidden="true">
                    <Check size={14} /> {t('relayClient.selected')}
                  </span>
                )}
              </div>
            )}
          </div>
          {value === 'devices' && source === value && children && (
            <div className="cloud-source-device-list">{children}</div>
          )}
        </div>
      ))}
    </fieldset>
  )
}
