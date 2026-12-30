import { useTranslation } from 'react-i18next'
import { useFreeCloudUsage } from '../hooks/useFreeCloudUsage'
import { useAppStore } from '../stores/appStore'
import { accountPlanUrl, type AccountProfile, type AccountUsage } from './cloudAccount'
import type { HostedError } from './hostedInference'

export type CloudSource = 'local' | 'devices' | 'cloud'

export function isOnlineSpeechDevice(
  device: { seen?: number; speechReady?: boolean },
  now = Date.now(),
) {
  const age = now - (device.seen ?? 0) * 1000
  return device.speechReady !== false && Boolean(device.seen) && age >= -5_000 && age < 60_000
}

export function freeCloudAllowance(usage?: AccountUsage) {
  const limit = usage?.limit
  if (usage?.plan !== 'free' || limit === undefined || !Number.isSafeInteger(limit) || limit <= 0)
    return { limit: 2000 }
  const used = usage.weekUsed ?? '0'
  if (!/^\d+$/.test(used)) return { limit }
  const left = Math.max(0, limit - Number(used))
  return { limit, left, exhausted: left === 0 && (usage.creditBalance ?? '0') === '0' }
}

/** Settings and Relay share the same live balance and Lite threshold. */
export function useCloudAllowance(
  plan: AccountProfile['plan'],
  user?: string,
  quota?: HostedError,
) {
  const { t, i18n } = useTranslation()
  const usage = useFreeCloudUsage(plan === 'free' ? user : undefined)
  const cachedAt = useAppStore((s) => s.accountUsage?.at)
  const warning = useAppStore((s) => s.accountWarning)
  if (plan !== 'free') return { quotaNotice: quota, showLite: false }

  const now = Date.now()
  const reset = Date.parse(usage?.resetsAt ?? '')
  // useFreeCloudUsage can still return the previous balance while it refreshes.
  const fresh =
    cachedAt !== undefined && now - cachedAt < 60_000 && (!usage?.resetsAt || reset > now)
  const allowance = freeCloudAllowance(fresh ? usage : undefined)
  const quotaNotice =
    quota ??
    (allowance.exhausted
      ? { code: 'quota_exhausted' as const, resetsAtMs: Number.isFinite(reset) ? reset : undefined }
      : undefined)
  const left = quotaNotice ? 0 : allowance.left
  const number = new Intl.NumberFormat(i18n?.language)
  const limit = number.format(allowance.limit)
  const balance =
    left === undefined
      ? t('cloudPlan.allowance', { limit })
      : t('cloudPlan.allowanceLeft', { limit, left: number.format(left) })
  const showLite =
    !warning &&
    left !== undefined &&
    left <= allowance.limit / 5 &&
    (quotaNotice?.resetsAtMs === undefined || quotaNotice.resetsAtMs > now) &&
    Boolean(accountPlanUrl())
  return { limit, balance, quotaNotice, showLite }
}
