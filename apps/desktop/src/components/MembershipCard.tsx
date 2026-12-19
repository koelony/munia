import { useRef, type PointerEvent } from 'react'
import { useTranslation } from 'react-i18next'
import banyan from '../brand/card/banyan.svg?url&no-inline'
import lockup from '../brand/card/koelony-lockup.svg?raw'
import './membership-card.css'

export type Plan = 'free' | 'lite'

const branch = 'translate(430 157)'
const crown = { id: 'sprig', transform: 'translate(581 -468) scale(1.84)', className: 'crown' }
const grown = [
  { id: 'sprig', transform: 'translate(221 -467) scale(1.55)', className: 'crown' },
  ...['roots', 'twigs', 'leaves', 'figs'].map((id) => ({ id, transform: branch, className: id })),
]
const limb = { id: 'limb', transform: branch, className: 'limb' }

/** The Koelony membership card, matching the one on the account website. */
export function MembershipCard({
  plan,
  name,
  joinedAt,
}: {
  plan: Plan
  name: string
  joinedAt?: string
}) {
  const { t, i18n } = useTranslation()
  const card = useRef<HTMLDivElement>(null)
  const lite = plan === 'lite'
  const joined = Date.parse(joinedAt ?? '')
  const since = Number.isFinite(joined)
    ? new Intl.DateTimeFormat(i18n?.language ?? 'en', {
        year: 'numeric',
        month: 'short',
        timeZone: 'UTC',
      }).format(joined)
    : ''

  function tilt(event: PointerEvent<HTMLDivElement>) {
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) return
    const box = event.currentTarget.getBoundingClientRect()
    const { style } = event.currentTarget
    style.setProperty('--tilt-x', String((2 * (event.clientX - box.left)) / box.width - 1))
    style.setProperty('--tilt-y', String((2 * (event.clientY - box.top)) / box.height - 1))
    style.setProperty('--shine', '0.45')
  }
  function rest() {
    for (const name of ['--tilt-x', '--tilt-y', '--shine']) card.current?.style.removeProperty(name)
  }

  return (
    <div ref={card} className="membership" onPointerMove={tilt} onPointerLeave={rest}>
      <div className={lite ? 'pass-face lite' : 'pass-face'}>
        <span
          className="pass-logo"
          aria-hidden="true"
          dangerouslySetInnerHTML={{ __html: lockup }}
        />
        <span className="canopy" aria-hidden="true">
          <svg viewBox="0 0 856 540">
            {[crown, ...(lite ? grown : []), limb].map(({ id, transform, className }) => (
              <use
                key={id + transform}
                href={`${banyan}#${id}`}
                transform={transform}
                className={className}
              />
            ))}
          </svg>
          <span className="koel" />
          {lite && <span className="koel companion" />}
        </span>
        <strong>{lite ? 'Lite' : 'Free'}</strong>
        <bdi className={[...name].length > 16 ? 'pass-name long' : 'pass-name'}>{name}</bdi>
        {since && <span className="pass-date">{t('membership.since', { date: since })}</span>}
      </div>
    </div>
  )
}
