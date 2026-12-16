import { createContext, useContext, useEffect, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { invoke } from '@tauri-apps/api/core'
import { accountOrigin } from '../../lib/cloudAccount'
import { cloudIntegrationEnabled } from '../../lib/cloudIntegration'
import { useRoute } from '../../lib/router'
import { useAppStore } from '../../stores/appStore'
import { Toggle } from '../Settings/shared/Toggle'

type Action = 'state' | 'enable' | 'sync' | 'combine' | 'replace' | 'off' | 'delete'
type Status = {
  state: 'off' | 'on' | 'choice' | 'reset' | 'waiting' | 'failed' | 'rejected' | 'signedOut'
  local?: number
  last?: number
  again?: boolean
}
type View = Status & {
  enabled: boolean
  busy: boolean
  retry: Action
  run: (action: Action) => void
}
const Context = createContext<View | null>(null)
function request(username: string, action: Action, confirmed?: number) {
  return invoke<Status>('dictionary_sync', { api: accountOrigin(), username, action, confirmed })
}

// One coordinator per main window. Recording code never waits for this effect.
export function DictionarySyncProvider({ children, open }: { children: ReactNode; open: boolean }) {
  const available = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.accountDev,
  )
  const expired = useAppStore((s) => s.accountWarning === 'Sign in again')
  const user =
    useAppStore((s) => s.accountProfile?.username) ||
    (available ? localStorage.getItem('account-user') : '')
  const [view, show] = useState<View | null>(null)
  useEffect(() => {
    if (!available) {
      show(null)
      return
    }
    if (!user || expired) {
      show({ state: 'signedOut', enabled: false, busy: false, retry: 'state', run: () => {} })
      if (expired && user) void request(user, 'off').catch(() => {})
      return
    }
    show(null)
    const username = user
    let active = true
    let busy = false
    let enabled = false
    let pending = false
    let lastFocus = 0
    let timer = 0
    let status: Status = { state: 'off' }
    let retry: Action = 'state'
    const publish = () => {
      if (active) show({ ...status, busy, enabled, retry, run })
    }
    function schedule() {
      if (!enabled && !busy) return
      window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        if (busy) pending = true
        else if (enabled) void run('sync')
      }, 2000)
    }
    async function run(action: Action) {
      if (!active || busy || localStorage.getItem('account-user') !== username) return
      busy = true
      retry = action
      if (action !== 'state') publish()
      try {
        let result = await request(username, action, status.local)
        if (!active) return
        if (action === 'state' && result.state === 'on') {
          enabled = true
          retry = 'sync'
          result = await request(username, 'sync')
          if (!active) return
        }
        status = result
        enabled = result.state === 'on' || result.state === 'rejected'
        if (enabled) {
          retry = 'sync'
          lastFocus = Date.now()
          window.dispatchEvent(new Event('dictionary-updated'))
          if (result.again) schedule()
        } else window.clearTimeout(timer)
      } catch (error) {
        if (!active) return
        if (error === 'expired') {
          useAppStore.setState({ accountWarning: 'Sign in again' })
          return
        }
        status = {
          ...status,
          state: error === 'waiting' || !navigator.onLine ? 'waiting' : 'failed',
        }
        if (action === 'enable' || action === 'combine') {
          const saved = await request(username, 'state').catch(() => null)
          enabled = saved?.state === 'on'
          if (enabled) retry = 'sync'
        }
      } finally {
        busy = false
        publish()
        if (active && pending && enabled) {
          pending = false
          schedule()
        }
      }
    }
    function refresh() {
      if (enabled && !busy) void run('sync')
    }
    function focus() {
      if (Date.now() - lastFocus >= 300000) {
        lastFocus = Date.now()
        refresh()
      }
    }
    function online() {
      if (status.state === 'waiting' && retry !== 'delete' && retry !== 'replace') void run(retry)
      else refresh()
    }
    void run('state')
    window.addEventListener('dictionary-edited', schedule)
    window.addEventListener('dictionary-open', refresh)
    window.addEventListener('focus', focus)
    window.addEventListener('online', online)
    return () => {
      active = false
      window.clearTimeout(timer)
      window.removeEventListener('dictionary-edited', schedule)
      window.removeEventListener('dictionary-open', refresh)
      window.removeEventListener('focus', focus)
      window.removeEventListener('online', online)
    }
  }, [available, user, expired])
  useEffect(() => {
    if (available && open) window.dispatchEvent(new Event('dictionary-open'))
  }, [available, open])
  return <Context.Provider value={available ? view : null}>{children}</Context.Provider>
}

export function DictionarySync() {
  const view = useContext(Context)
  const { t, i18n } = useTranslation()
  const { navigate } = useRoute()
  const [confirmation, ask] = useState<View | null>(null)
  const confirm = !!view && confirmation?.run === view.run
  const setConfirm = (value: boolean) => ask(value ? view : null)
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    if (view?.state !== 'on') return
    const timer = window.setInterval(() => setNow(Date.now()), 60000)
    return () => window.clearInterval(timer)
  }, [view?.state])
  if (!view) return null
  if (view.state === 'signedOut')
    return (
      <div className="mb-4 flex flex-wrap items-center gap-2 text-[13px] text-text-secondary">
        {t('dictSync.offer')}
        <button className="btn-secondary" onClick={() => navigate('account')}>
          {t('dictSync.signIn')}
        </button>
      </div>
    )
  const { state, run, enabled, busy } = view
  const minutes = Math.max(0, Math.floor((now / 1000 - (view.last ?? 0)) / 60))
  const age = minutes
    ? new Intl.RelativeTimeFormat(i18n.language, { numeric: 'always' }).format(-minutes, 'minute')
    : null
  const status = busy
    ? t('dictSync.working')
    : state === 'on'
      ? age
        ? t('dictSync.synced', { age })
        : t('dictSync.now')
      : state === 'off'
        ? t('dictSync.info')
        : t('dictSync.' + state)
  return (
    <fieldset disabled={busy} className="mb-4 min-w-0 border-b border-border pb-3 text-[13px]">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Toggle
          label={t('dictSync.enable')}
          checked={enabled}
          disabled={busy || state === 'choice'}
          onChange={(on) => {
            setConfirm(false)
            run(on ? 'enable' : 'off')
          }}
        />
        {!confirm && state !== 'choice' && (
          <button className="btn-secondary" onClick={() => setConfirm(true)}>
            {t('dictSync.delete')}
          </button>
        )}
      </div>
      <p role="status" className="mt-1.5 text-[12px] leading-relaxed text-text-secondary">
        {status}
      </p>
      {confirm && (
        <div className="mt-2 flex flex-wrap gap-2">
          <p className="basis-full">{t('dictSync.confirm')}</p>
          <button className="btn-secondary" onClick={() => setConfirm(false)}>
            {t('common.cancel')}
          </button>
          <button
            className="btn-accent"
            onClick={() => {
              setConfirm(false)
              run('delete')
            }}
          >
            {t('dictSync.delete')}
          </button>
        </div>
      )}
      {!busy && !confirm && state === 'choice' && (
        <div className="mt-2 flex flex-wrap gap-2">
          <p className="basis-full">{t('dictSync.loss', { count: view.local })}</p>
          <button className="btn-accent" onClick={() => run('combine')}>
            {t('dictSync.combine')}
          </button>
          <button className="btn-secondary" onClick={() => run('replace')}>
            {t('dictSync.replace')}
          </button>
          <button className="btn-secondary" onClick={() => run('off')}>
            {t('common.cancel')}
          </button>
        </div>
      )}
      {!busy && !confirm && ['failed', 'waiting', 'rejected'].includes(state) && (
        <button
          className="btn-secondary mt-2"
          onClick={() => (view.retry === 'delete' ? setConfirm(true) : run(view.retry))}
        >
          {t('dictSync.retry')}
        </button>
      )}
    </fieldset>
  )
}
