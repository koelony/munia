import { createContext, useContext, useEffect, useState, type ReactNode } from 'react'
import { useTranslation } from 'react-i18next'
import { invoke } from '@tauri-apps/api/core'
import { RefreshCw } from 'lucide-react'
import { accountOrigin } from '../../lib/cloudAccount'
import { cloudIntegrationEnabled } from '../../lib/cloudIntegration'
import { useRoute } from '../../lib/router'
import type { CloudDictionary } from '../../lib/tauri'
import { useAppStore } from '../../stores/appStore'
import { Toggle } from '../Settings/shared/Toggle'
import { CloudDictionaryContext, dictionaryUpdated } from './dictionaryBook'

type Action = 'state' | 'enable' | 'sync' | 'off' | 'delete' | 'restore'
type Status = {
  state: 'off' | 'on' | 'reset' | 'waiting' | 'failed' | 'rejected' | 'signedOut'
  scope?: string
  last?: number
  again?: boolean
  recoverable?: boolean
}
type View = Status & {
  username: string
  cloud?: CloudDictionary
  busy: boolean
  retry: Action
  run: (action: Action) => void
}
const Context = createContext<View | 'signedOut' | null>(null)
function request(username: string, action: Action) {
  return invoke<Status>('dictionary_sync', { api: accountOrigin(), username, action })
}

// One coordinator per main window. Recording code never waits for this effect.
export function DictionarySyncProvider({ children, open }: { children: ReactNode; open: boolean }) {
  const available = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.accountDev,
  )
  const expired = useAppStore((s) => s.accountWarning === 'Sign in again')
  const user = useAppStore((s) => {
    if (!available) return null
    const saved = localStorage.getItem('account-user')
    return s.accountProfile && s.accountProfile.username !== saved ? null : saved
  })
  const [view, show] = useState<View | null>(null)
  useEffect(() => {
    show(null)
    if (!user || expired) {
      if (expired && user) void request(user, 'off').catch(() => {})
      return
    }
    const username = user
    let active = true
    let busy = false
    let cloud: CloudDictionary | undefined
    let pending = false
    let lastFocus = 0
    let timer = 0
    let status: Status = { state: 'off' }
    let retry: Action = 'state'
    const current = () => active && localStorage.getItem('account-user') === username
    const publish = () => {
      if (current()) show({ ...status, username, busy, cloud, retry, run })
    }
    function schedule() {
      if (!cloud) return
      window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        if (busy) pending = true
        else if (cloud) void run('sync')
      }, 2000)
    }
    function edited(event: Event) {
      if (cloud && (event as CustomEvent).detail === cloud) schedule()
    }
    function apply(result: Status) {
      status = result
      const connected = result.state === 'on' || result.state === 'rejected'
      const offline = result.state === 'waiting' || result.state === 'failed'
      const scope =
        (connected || offline) && typeof result.scope === 'string' ? result.scope : undefined
      if (offline && !scope) return
      if (connected && !scope) {
        status = { state: 'failed' }
        retry = 'state'
      }
      if (scope !== cloud?.cloudScope) {
        window.clearTimeout(timer)
        pending = false
        cloud = scope ? { cloudScope: scope } : undefined
      }
    }
    async function run(action: Action) {
      if (!current() || busy) return
      busy = true
      retry = action
      // A manual refresh includes edits already waiting for the debounce timer.
      if (action === 'sync') window.clearTimeout(timer)
      if (action !== 'state' || status.state !== 'off') publish()
      try {
        const result = await request(username, action)
        if (!current()) return
        apply(result)
        if (action === 'state' && cloud) {
          // Make the cached book available while the first network request is in flight.
          retry = 'sync'
          publish()
          const synced = await request(username, 'sync')
          if (!current()) return
          apply(synced)
        }
        if (cloud) {
          retry = 'sync'
          lastFocus = Date.now()
          dictionaryUpdated(cloud)
          if (status.again) schedule()
        }
      } catch (error) {
        if (!current()) return
        if (error === 'expired') {
          useAppStore.setState({ accountWarning: 'Sign in again' })
          return
        }
        if (action === 'enable' || action === 'restore') {
          // The device may have saved the change before the network went away.
          const saved = await request(username, 'state').catch(() => null)
          if (!current()) return
          if (saved) apply(saved)
          if (cloud) retry = 'sync'
        }
        status = {
          ...status,
          state: error === 'waiting' || !navigator.onLine ? 'waiting' : 'failed',
        }
      } finally {
        busy = false
        publish()
        if (current() && pending && cloud) {
          pending = false
          schedule()
        }
      }
    }
    function refresh() {
      if (cloud && !busy) void run('sync')
    }
    function focus() {
      if (Date.now() - lastFocus >= 300000) {
        lastFocus = Date.now()
        refresh()
      }
    }
    function online() {
      if (status.state === 'waiting' && retry !== 'delete') void run(retry)
      else refresh()
    }
    void run('state')
    window.addEventListener('dictionary-edited', edited)
    window.addEventListener('dictionary-open', refresh)
    window.addEventListener('focus', focus)
    window.addEventListener('online', online)
    return () => {
      active = false
      window.clearTimeout(timer)
      window.removeEventListener('dictionary-edited', edited)
      window.removeEventListener('dictionary-open', refresh)
      window.removeEventListener('focus', focus)
      window.removeEventListener('online', online)
    }
  }, [user, expired])
  useEffect(() => {
    if (available && open) window.dispatchEvent(new Event('dictionary-open'))
  }, [available, open])

  // Hide the previous account synchronously, before the new effect starts.
  const session = user && !expired && view?.username === user ? view : null
  return (
    <Context.Provider value={available && (!user || expired) ? 'signedOut' : session}>
      <CloudDictionaryContext.Provider value={session?.cloud}>
        {children}
      </CloudDictionaryContext.Provider>
    </Context.Provider>
  )
}

export function DictionarySync() {
  const session = useContext(Context)
  const view = session === 'signedOut' ? null : session
  const { t, i18n } = useTranslation()
  const { navigate } = useRoute()
  const [confirmation, ask] = useState<View | null>(null)
  const confirm = !!view && confirmation?.run === view.run && confirmation.cloud === view.cloud
  const setConfirm = (value: boolean) => ask(value ? view : null)
  const [now, setNow] = useState(Date.now)
  useEffect(() => {
    if (view?.state !== 'on') return
    const timer = window.setInterval(() => setNow(Date.now()), 60000)
    return () => window.clearInterval(timer)
  }, [view?.state])
  if (session === 'signedOut' || view?.state === 'signedOut')
    return (
      <div className="mb-4 flex flex-wrap items-center gap-2 text-[13px] text-text-secondary">
        {t('dictSync.offer')}
        <button className="btn-secondary" onClick={() => navigate('account')}>
          {t('dictSync.signIn')}
        </button>
      </div>
    )
  if (!view) return null
  const { state, run, cloud, busy } = view
  const minutes = view.last ? Math.max(0, Math.floor((now / 1000 - view.last) / 60)) : 0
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
  const failed = ['failed', 'waiting', 'rejected'].includes(state)
  return (
    <fieldset disabled={busy} className="mb-4 min-w-0 border-b border-border pb-3 text-[13px]">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <Toggle
          label={t('dictSync.enable')}
          checked={!!cloud}
          disabled={busy}
          onChange={(on) => {
            setConfirm(false)
            run(on ? 'enable' : 'off')
          }}
        />
        {!confirm && (
          <button className="btn-secondary" onClick={() => setConfirm(true)}>
            {t('dictSync.delete')}
          </button>
        )}
      </div>
      <div className="mt-1.5 flex flex-wrap items-center gap-2">
        <p
          role="status"
          className={`text-[12px] leading-relaxed ${state === 'failed' || state === 'rejected' ? 'text-error' : 'text-text-secondary'}`}
        >
          {status}
        </p>
        {cloud && (
          <button
            className="btn-secondary"
            disabled={busy}
            title={failed ? t('dictSync.retry') : undefined}
            onClick={() => run('sync')}
          >
            <RefreshCw size={13} className={busy ? 'animate-spin' : ''} />
            {t('dictSync.refresh')}
          </button>
        )}
        {cloud && view.recoverable && !confirm && (
          <button className="btn-secondary" disabled={busy} onClick={() => run('restore')}>
            {t('dictSync.restore')}
          </button>
        )}
        {!busy && !confirm && failed && view.retry !== 'sync' && (
          <button
            className="btn-secondary"
            onClick={() => (view.retry === 'delete' ? setConfirm(true) : run(view.retry))}
          >
            {t('dictSync.retry')}
          </button>
        )}
      </div>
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
    </fieldset>
  )
}
