import { useId, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { useFreeCloudUsage } from '../hooks/useFreeCloudUsage'
import { freeCloudAllowance, type CloudSource } from '../lib/cloudSourceChoice'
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
  children,
}: {
  plan: Plan
  user?: string
  source: CloudSource
  onChange: (source: CloudSource) => void
  hasDevices: boolean
  quota?: HostedError
  busy?: boolean
  children?: ReactNode
}) {
  const { t, i18n } = useTranslation()
  const id = useId()
  const usage = useFreeCloudUsage(plan === 'free' ? user : undefined)
  const { limit, left: knownLeft, exhausted } = freeCloudAllowance(usage)
  const left = quota ? 0 : knownLeft
  const number = new Intl.NumberFormat(i18n?.language)
  const reset = Date.parse(usage?.resetsAt ?? '')
  const quotaNotice =
    quota ??
    (exhausted
      ? {
          code: 'quota_exhausted' as const,
          resetsAtMs: Number.isFinite(reset) ? reset : undefined,
        }
      : undefined)
  const options = [
    { id: 'local', title: t('cloudPlan.local'), detail: t('cloudPlan.localDesktop') },
    { id: 'devices', title: t('cloudPlan.devices'), detail: t('cloudPlan.deviceDetail') },
    {
      id: 'cloud',
      title: 'Koelony Cloud',
      detail:
        plan === 'free'
          ? left === undefined
            ? t('cloudPlan.allowance', { limit: number.format(limit) })
            : t('cloudPlan.allowanceLeft', {
                limit: number.format(limit),
                left: number.format(left),
              })
          : t('cloudPlan.cloudDetail'),
    },
  ] as const

  return (
    <fieldset
      className="cloud-source-options"
      aria-label={t('cloudPlan.settingsTitle')}
      disabled={busy}
    >
      {options.map(({ id: value, title, detail }) => (
        <div className="cloud-source-option" data-selected={source === value} key={value}>
          <div className="cloud-source-choice-row">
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
            {value === 'cloud' && (plan === 'free' || quotaNotice) && (
              <div className="cloud-source-upgrade">
                <CloudUpgradeLink />
              </div>
            )}
          </div>
          {value === 'cloud' && quotaNotice && (
            <p className="cloud-source-device-list text-text-secondary" role="status">
              {hostedErrorMessage(quotaNotice, t, i18n?.language)}
            </p>
          )}
          {value === 'devices' && source === value && children && (
            <div className="cloud-source-device-list">{children}</div>
          )}
        </div>
      ))}
    </fieldset>
  )
}
