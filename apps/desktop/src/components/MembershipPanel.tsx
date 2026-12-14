import { openUrl } from '@tauri-apps/plugin-opener'
import { useEffect, useState } from 'react'
import { useTranslation } from 'react-i18next'
import {
  accountLabel,
  accountPlanUrl,
  accountRpc,
  type AccountProfile,
  type AccountUsage,
} from '../lib/cloudAccount'
import { useAppStore } from '../stores/appStore'
import { MembershipCard } from './MembershipCard'

const FRESH_MS = 60_000

function count(value?: string) {
  return typeof value === 'string' && /^\d+$/.test(value) ? BigInt(value) : null
}

function useMembership(user: string) {
  const saved = useAppStore((s) => s.accountProfile)
  const profile = saved?.username === user ? saved : null
  const [visits, setVisits] = useState(0)
  const [usage, setUsage] = useState<AccountUsage | null>(null)
  useEffect(() => {
    let active = true
    const current = () =>
      active &&
      localStorage.getItem('account-user') === user &&
      useAppStore.getState().accountWarning !== 'Sign in again'
    async function load(force: boolean) {
      const last = useAppStore.getState().accountUsage
      if (!force && last?.user === user && Date.now() - last.at < FRESH_MS) {
        setUsage(last.usage)
        return
      }
      const result = await accountRpc<AccountUsage>('wordUsage')
      if (!current() || (result.plan !== 'free' && result.plan !== 'lite')) return
      useAppStore.setState({ accountUsage: { user, at: Date.now(), usage: result } })
      setUsage(result)
      const session = useAppStore.getState().accountProfile
      // Sign-in can return just the name. GetSession supplies the dates.
      if (
        session?.username === user &&
        (force ||
          session.plan !== result.plan ||
          Date.parse(session.planPeriodEnd ?? '') <= Date.now())
      ) {
        const next = await accountRpc<AccountProfile>('session')
        if (current() && next?.username === user) useAppStore.setState({ accountProfile: next })
      }
    }
    const back = () => void load(true).catch(() => {})
    if (visits) window.addEventListener('focus', back, { once: true })
    else void load(false).catch(() => {})
    return () => {
      active = false
      window.removeEventListener('focus', back)
    }
  }, [user, visits])
  return { profile, usage, refreshOnReturn: () => setVisits((n) => n + 1) }
}

export function MembershipPanel({ user }: { user: string }) {
  const { t, i18n } = useTranslation()
  const { profile, usage, refreshOnReturn } = useMembership(user)
  const [openFailed, setOpenFailed] = useState(false)
  const plan = usage?.plan ?? profile?.plan
  if (plan !== 'free' && plan !== 'lite') return null

  const language = i18n?.language ?? 'en'
  const number = new Intl.NumberFormat(language)
  const date = (value?: string, timeZone?: string) => {
    const time = Date.parse(value ?? '')
    return Number.isFinite(time)
      ? new Intl.DateTimeFormat(language, { dateStyle: 'medium', timeZone }).format(time)
      : ''
  }
  const periodEnd = profile?.plan === plan ? date(profile.planPeriodEnd) : ''
  const limit = usage?.limit ?? 0
  const used = count(usage?.weekUsed ?? '0')
  const left = Math.max(0, limit - Number(used))
  const recent = count(usage?.recentWords)
  const bonus = count(usage?.creditBalance)
  const resets = date(usage?.resetsAt, 'Asia/Hong_Kong')
  const expiry = date(usage?.nextExpiry)
  const site = accountPlanUrl()
  return (
    <section className="membership-panel" aria-label={t('nav.account')}>
      <MembershipCard
        plan={plan}
        name={accountLabel(user, profile) ?? ''}
        joinedAt={profile?.joinedAt}
      />
      <div className="min-w-0">
        {plan === 'free' && limit > 0 && used !== null && (
          <>
            <p className="word-count">
              <strong>{number.format(left)}</strong>{' '}
              {t('membership.left', { limit: number.format(limit) })}
            </p>
            <progress
              className="word-progress"
              aria-label={t('membership.used')}
              max={limit}
              value={left}
            />
            {resets && (
              <p className="text-text-secondary">{t('membership.resets', { date: resets })}</p>
            )}
            {bonus !== null && bonus > 0n && (
              <p className="mt-1 text-text-secondary">
                {t(expiry ? 'membership.bonusExpiry' : 'membership.bonus', {
                  words: number.format(bonus),
                  date: expiry,
                })}
              </p>
            )}
          </>
        )}
        {recent !== null && (
          <p className={plan === 'lite' ? 'word-count' : 'mt-1 text-text-secondary'}>
            <strong>{number.format(recent)}</strong> {t('membership.recent')}
          </p>
        )}
        {plan === 'lite' && periodEnd && (
          <p className="mt-1 text-text-secondary">
            {t(profile?.planCancelAtPeriodEnd ? 'membership.ends' : 'membership.renews', {
              date: periodEnd,
            })}
          </p>
        )}
        {site && (
          <button
            type="button"
            className="link-button mt-3"
            onClick={() => {
              setOpenFailed(false)
              void openUrl(site).then(refreshOnReturn, () => setOpenFailed(true))
            }}
          >
            {t('membership.manage')}
          </button>
        )}
        {openFailed && <p role="alert">{t('membership.openFailed')}</p>}
      </div>
    </section>
  )
}
