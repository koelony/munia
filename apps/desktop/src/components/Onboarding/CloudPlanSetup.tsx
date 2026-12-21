import { useState } from 'react'
import { useTranslation } from 'react-i18next'
import { accountLabel, type AccountProfile } from '../../lib/cloudAccount'
import {
  initialCloudSource,
  isOnlineSpeechDevice,
  type CloudSource,
} from '../../lib/cloudSourceChoice'
import type { HostedError } from '../../lib/hostedInference'
import { CloudSourceChoice } from '../CloudSourceChoice'
import { MembershipCard, type Plan } from '../MembershipCard'
import type { OnboardingRelay, RelayHostChoice } from './useOnboardingRelay'

export function CloudPlanSetup({
  profile,
  relay,
  formId,
  hidden,
  busy,
  quota,
  onContinue,
}: {
  profile: AccountProfile & { plan: Plan }
  relay: OnboardingRelay
  formId: string
  hidden: boolean
  busy: boolean
  quota?: HostedError
  onContinue: (source: CloudSource, host?: RelayHostChoice) => void
}) {
  const { t, i18n } = useTranslation()
  const [choice, choose] = useState<CloudSource | null>(null)
  const [device, chooseDevice] = useState('')
  const online = relay.hosts.find((host) => isOnlineSpeechDevice(host))
  const source = choice ?? initialCloudSource(Boolean(online))
  const host = relay.hosts.find((host) => host.endpoint === device) ?? online ?? relay.hosts[0]
  const end = Date.parse(profile.planPeriodEnd ?? '')
  const period =
    profile.plan === 'lite' && Number.isFinite(end)
      ? new Intl.DateTimeFormat(i18n.language, { dateStyle: 'medium' }).format(end)
      : null
  return (
    <div hidden={hidden}>
      <form
        className="cloud-source"
        id={formId}
        onSubmit={(event) => {
          event.preventDefault()
          if (!busy && !relay.loading) onContinue(source, host)
        }}
      >
        <div className="cloud-source-summary">
          <MembershipCard
            plan={profile.plan}
            name={accountLabel(profile.username, profile) ?? profile.username}
            joinedAt={profile.joinedAt}
          />
          <div>
            {period && (
              <strong>
                {t(profile.planCancelAtPeriodEnd ? 'membership.ends' : 'membership.renews', {
                  date: period,
                })}
              </strong>
            )}
            <p>
              {t(profile.plan === 'lite' ? 'cloudPlan.liteIncluded' : 'cloudPlan.freeIncluded')}
            </p>
          </div>
        </div>
        <CloudSourceChoice
          plan={profile.plan}
          user={profile.username}
          quota={quota}
          source={source}
          onChange={choose}
          hasDevices={relay.loading || relay.hosts.length > 0}
          busy={busy}
        >
          {host && (
            <select
              aria-label={t('cloudPlan.chooseDevice')}
              value={host.endpoint}
              onChange={(event) => chooseDevice(event.target.value)}
            >
              {relay.hosts.map((device) => (
                <option key={device.endpoint} value={device.endpoint}>
                  {device.name}
                </option>
              ))}
            </select>
          )}
        </CloudSourceChoice>
      </form>
    </div>
  )
}
