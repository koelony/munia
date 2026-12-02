import { invoke } from '@tauri-apps/api/core'
import { useCallback, useEffect, useState } from 'react'
import { openSettingsPane } from '../../lib/router'
import { useAppStore } from '../../stores/appStore'

const origin = () => localStorage.getItem('account-api') || 'http://127.0.0.1:8787'
function rpc<T>(action: string, fields: Record<string, string> = {}) {
  return invoke<T>('cloud_account', { api: origin(), action, fields })
}
type Device = {
  endpoint: string
  name: string
  role: string
  revoked?: boolean
  seen?: number
  path?: string
}
type Pending = { id: string; client: string }
const username = () => localStorage.getItem('account-user') || ''
export function AccountPane() {
  const warning = useAppStore((s) => s.accountWarning)
  const expired = warning === 'Sign in again'
  const [user, setUser] = useState(username)
  const [login, setLogin] = useState(username)
  const [password, setPassword] = useState('')
  const [name, setName] = useState('My Mac')
  const [api, setApi] = useState(origin)
  const [relay, setRelay] = useState(
    () => localStorage.getItem('account-relay') || 'https://127.0.0.1:8443',
  )
  const [devices, setDevices] = useState<Device[]>(() => {
    try {
      return JSON.parse(localStorage.getItem('account-devices') || '[]')
    } catch {
      return []
    }
  })
  const [offline, setOffline] = useState(false)
  const [seenAt, setSeenAt] = useState(() => Number(localStorage.getItem('account-seen') || 0))
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const forget = useCallback(() => {
    localStorage.removeItem('account-devices')
    localStorage.removeItem('account-seen')
    localStorage.removeItem('account-user')
    localStorage.removeItem('account-host')
    useAppStore.setState({ accountWarning: null })
    setUser('')
    setDevices([])
  }, [])
  const refresh = useCallback(async () => {
    try {
      const r = await rpc<{ devices?: Device[] }>('list')
      const rows = r.devices ?? []
      const seen = Date.now()
      setDevices(rows)
      setOffline(false)
      setSeenAt(seen)
      localStorage.setItem('account-devices', JSON.stringify(rows))
      localStorage.setItem('account-seen', String(seen))
      if (!rows.some((d) => d.endpoint === localStorage.getItem('account-host') && !d.revoked))
        localStorage.removeItem('account-host')
    } catch (e) {
      if (/401|Sign in again/.test(String(e)))
        useAppStore.setState({ accountWarning: 'Sign in again' })
      else setOffline(true)
      throw e
    }
  }, [])
  useEffect(() => {
    if (user) void refresh().catch((e) => setMessage(String(e)))
  }, [user, refresh])
  async function run(label: string, action: () => Promise<void>) {
    setBusy(true)
    setMessage(label)
    try {
      await action()
      setMessage('')
    } catch (e) {
      setMessage(String(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <fieldset disabled={busy} className="max-w-xl space-y-3 text-[13px]">
      <h2 className="page-title">Koelony account (dev)</h2>
      {warning && <p role="status">{warning}</p>}
      {user && !expired ? (
        <>
          <p>Signed in as {user}</p>
          {offline && (
            <p>
              Account service unavailable
              {seenAt ? ' · Last refreshed ' + new Date(seenAt).toLocaleString() : ''}
            </p>
          )}
          <h3 className="group-label">
            This device · Host ·{' '}
            {localStorage.getItem('account-host') ? 'Registered' : 'Unregistered'}
          </h3>
          <input
            className="rounded-md border border-hairline bg-bg-elevated px-3 py-2"
            aria-label="Device name"
            value={name}
            onChange={(e) => setName(e.target.value)}
          />
          <button
            disabled={offline}
            className="btn-secondary"
            onClick={() =>
              void run('Registering…', async () => {
                const host = await rpc<{ endpoint: string }>('register', { name, relay })
                localStorage.setItem('account-host', host.endpoint)
                await refresh()
              })
            }
          >
            Register this Mac
          </button>
          <h3 className="group-label">My devices</h3>
          {devices.map((d) => (
            <div
              className="flex items-center justify-between gap-2 rounded-lg border border-hairline bg-bg-elevated p-3"
              key={d.endpoint}
            >
              {d.name} · {d.role} ·{' '}
              {d.revoked
                ? 'Revoked'
                : d.seen && Date.now() / 1000 - d.seen < 60
                  ? 'Online'
                  : d.seen
                    ? 'Last seen ' + new Date(d.seen * 1000).toLocaleString()
                    : 'Last seen unknown'}{' '}
              · {d.path || 'Unknown path'}{' '}
              {!d.revoked && (
                <button
                  className="btn-secondary"
                  disabled={offline}
                  onClick={() => {
                    if (window.confirm('Revoke ' + d.name + '?'))
                      void run('Revoking…', async () => {
                        await rpc('revoke', { endpoint: d.endpoint })
                        await refresh()
                      })
                  }}
                >
                  Revoke
                </button>
              )}
            </div>
          ))}
          <button className="btn-secondary" onClick={() => void run('Refreshing…', refresh)}>
            Refresh devices
          </button>
          <button
            className="btn-secondary"
            onClick={() =>
              void run('Signing out…', async () => {
                try {
                  await rpc('signout')
                } finally {
                  forget()
                }
              })
            }
          >
            Sign out
          </button>
        </>
      ) : (
        <form
          className="grid max-w-sm gap-3"
          onSubmit={(e) => {
            e.preventDefault()
            void run('Signing in…', async () => {
              await rpc('signin', { username: login, password })
              useAppStore.setState({ accountWarning: null })
              setPassword('')
              if (user && login !== user) forget()
              localStorage.setItem('account-user', login)
              setUser(login)
              await refresh()
            })
          }}
        >
          <input
            className="rounded-md border border-hairline bg-bg-elevated px-3 py-2"
            aria-label="Username"
            placeholder="Username"
            autoComplete="username"
            required
            value={login}
            onChange={(e) => setLogin(e.target.value)}
          />
          <input
            className="rounded-md border border-hairline bg-bg-elevated px-3 py-2"
            aria-label="Password"
            placeholder="Password"
            type="password"
            autoComplete="current-password"
            required
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
          <button className="btn-accent">{expired ? 'Sign in again' : 'Sign in to Koelony'}</button>
        </form>
      )}
      <details className="rounded-lg border border-hairline p-3 [&_label]:my-3 [&_label]:grid [&_label]:gap-1">
        <summary>Advanced</summary>
        <label>
          API URL{' '}
          <input
            className="rounded-md border border-hairline bg-bg-elevated px-3 py-2"
            value={api}
            onChange={(e) => setApi(e.target.value)}
          />
        </label>
        <label>
          Relay URL{' '}
          <input
            className="rounded-md border border-hairline bg-bg-elevated px-3 py-2"
            value={relay}
            onChange={(e) => setRelay(e.target.value)}
          />
        </label>
        <button
          className="btn-secondary"
          onClick={() =>
            void run('Saving…', async () => {
              const r = new URL(relay)
              if (r.protocol !== 'https:' || r.username || r.password || r.search || r.hash)
                throw Error('Enter an HTTPS relay URL')
              if (api !== origin()) {
                if (user) {
                  await rpc('signout')
                  forget()
                }
                localStorage.setItem('account-api', api)
              } else if (user) await rpc('relayUrl', { relay })
              localStorage.setItem('account-relay', relay)
            })
          }
        >
          Save URLs
        </button>
      </details>
      <p role="status">{message}</p>
    </fieldset>
  )
}
export function AccountRelay() {
  const available = useAppStore((s) => s.platformCapabilities?.accountDev)
  const [requests, setRequests] = useState<Pending[]>([])
  const [error, setError] = useState('')
  const warning = useAppStore((s) => s.accountWarning)
  const user = username()
  useEffect(() => {
    if (!available || !user || !localStorage.getItem('account-host')) return
    let active = true
    async function refresh() {
      try {
        const r = await rpc<{ requests?: Pending[] }>('pending')
        if (active) {
          setRequests(r.requests ?? [])
          setError('')
        }
      } catch (e) {
        if (active) setError(String(e))
      }
    }
    void refresh()
    const timer = setInterval(refresh, 5000)
    return () => {
      active = false
      clearInterval(timer)
    }
  }, [available, user])
  if (!available) return null
  async function decide(action: string, id: string) {
    try {
      await rpc(action, {
        id,
        relay: localStorage.getItem('account-relay') || 'https://127.0.0.1:8443',
      })
      setRequests((rows) => rows.filter((row) => row.id !== id))
    } catch (e) {
      setError(String(e))
    }
  }
  return (
    <section>
      <h3 className="group-label">Koelony account (dev)</h3>
      <p>
        {user ? 'Signed in as ' + user : 'Connect from anywhere with a Koelony account'} ·{' '}
        <button className="btn-secondary" onClick={() => openSettingsPane('account')}>
          {user ? 'Manage' : 'Open Account'}
        </button>
      </p>
      {warning && <p role="status">{warning}</p>}
      {requests.map((r) => (
        <div key={r.id}>
          <code>{r.client}</code>{' '}
          <button className="btn-secondary" onClick={() => void decide('approve', r.id)}>
            Approve
          </button>{' '}
          <button className="btn-secondary" onClick={() => void decide('deny', r.id)}>
            Deny
          </button>
        </div>
      ))}
      <p role="status">{error}</p>
    </section>
  )
}
