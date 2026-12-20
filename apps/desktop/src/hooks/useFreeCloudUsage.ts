import { useEffect } from 'react'
import { accountRpc, type AccountUsage } from '../lib/cloudAccount'
import { cloudIntegrationEnabled } from '../lib/cloudIntegration'
import { useAppStore } from '../stores/appStore'

export function useFreeCloudUsage(user?: string) {
  const cached = useAppStore((s) => s.accountUsage)
  const enabled = cloudIntegrationEnabled() && Boolean(user)
  useEffect(() => {
    if (!enabled || !user) return
    const saved = useAppStore.getState().accountUsage
    const now = Date.now()
    const reset = Date.parse(saved?.usage.resetsAt ?? '')
    if (saved?.user === user && now - saved.at < 60_000 && (!Number.isFinite(reset) || reset > now))
      return

    let current = true
    void accountRpc<AccountUsage>('wordUsage')
      .then((usage) => {
        if (
          current &&
          localStorage.getItem('account-user') === user &&
          useAppStore.getState().accountWarning !== 'Sign in again' &&
          usage.plan === 'free'
        ) {
          useAppStore.setState({ accountUsage: { user, at: Date.now(), usage } })
        }
      })
      .catch(() => {})
    return () => {
      current = false
    }
  }, [enabled, user])

  if (!enabled || !cached || cached.user !== user || cached.usage.plan !== 'free') return undefined
  const reset = Date.parse(cached.usage.resetsAt ?? '')
  return reset <= Date.now() ? undefined : cached.usage
}
