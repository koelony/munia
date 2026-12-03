import { useCallback, useEffect, useRef, useState } from 'react'
import { useRoute } from '../lib/router'
import {
  accountAuthError,
  accountOrigin as origin,
  accountRelayUrl,
  accountRpc as rpc,
  validateAccountRegistration,
} from '../lib/cloudAccount'
import {
  getRelayClientStatus,
  registerRelayClient,
  requestRelayClientPairing,
  type RelayClientStatus,
} from '../lib/relayClient'
import { useAppStore } from '../stores/appStore'
import { Group, Row } from './ui/Group'
import { PageFrame } from './PageFrame'

type Device = {
  endpoint: string
  name: string
  platform?: string
  role: string
  revoked?: boolean
  seen?: number
  path?: string
}
type Pending = { id: string; client: string }
type ApprovedCloudClient = {
  endpoint: string
  pairingId: string
  validated: boolean
}
type AccountHostStatus = {
  warning?: string | null
  expired?: boolean
  hostEndpoint?: string | null
  cloudRunning?: boolean
  approvedClients?: ApprovedCloudClient[]
}

const PLATFORM_LABELS: Record<string, string> = {
  windows: 'Windows',
  macos: 'macOS',
  linux: 'Linux',
  android: 'Android',
  ios: 'iOS',
}

function formatPlatform(platform: string | undefined, role: string): string {
  const trimmed = platform?.trim()
  if (trimmed) {
    return PLATFORM_LABELS[trimmed.toLowerCase()] ?? trimmed
  }
  return role === 'host' ? 'Mac' : 'Phone'
}

function localDeviceCopy(os: string | undefined) {
  switch (os) {
    case 'windows':
      return { defaultName: 'My PC', platformLabel: 'Windows', noun: 'PC' }
    case 'linux':
      return { defaultName: 'My Linux PC', platformLabel: 'Linux', noun: 'computer' }
    default:
      return { defaultName: 'My Mac', platformLabel: 'Mac', noun: 'Mac' }
  }
}
const username = () => localStorage.getItem('account-user') || ''
const DAY = 86400
function relative(seconds: number) {
  const age = Math.max(0, Date.now() / 1000 - seconds)
  const [unit, scale] =
    age < 60
      ? (['second', 1] as const)
      : age < 3600
        ? (['minute', 60] as const)
        : age < DAY
          ? (['hour', 3600] as const)
          : (['day', DAY] as const)
  return new Intl.RelativeTimeFormat(navigator.language, { style: 'short' }).format(
    -Math.floor(age / scale),
    unit,
  )
}
function inactive(d: Device) {
  return d.revoked || !d.seen || Date.now() / 1000 - d.seen >= 30 * DAY
}
function description(d: Device, own: boolean, offline: boolean) {
  const path: Record<string, string> = {
    lan: 'Same Wi-Fi',
    tailscale: 'Tailscale',
    relay: 'Koelony relay',
  }
  const status = d.revoked
    ? 'Revoked'
    : !d.seen
      ? ''
      : !offline && Date.now() / 1000 - d.seen < 60
        ? 'Online'
        : 'Last seen ' + relative(d.seen)
  return [
    formatPlatform(d.platform, d.role),
    own && !d.revoked && 'Registered',
    status,
    path[d.path || ''],
  ]
    .filter(Boolean)
    .join(' · ')
}
export function AccountPage() {
  const { navigate } = useRoute()
  const warning = useAppStore((s) => s.accountWarning)
  const os = useAppStore((s) => s.platformCapabilities?.os)
  const relayClientAvailable = useAppStore((s) =>
    Boolean(s.platformCapabilities?.relayDev && s.platformCapabilities?.accountDev),
  )
  const localCopy = localDeviceCopy(os)
  const expired = warning === 'Sign in again'
  const [user, setUser] = useState(username)
  const [login, setLogin] = useState(username)
  const [password, setPassword] = useState('')
  const [creating, setCreating] = useState(false)
  const [nameDraft, setNameDraft] = useState<string | null>(null)
  const name = nameDraft ?? localCopy.defaultName
  const [rename, setRename] = useState<string | null>(null)
  const [api, setApi] = useState(origin)
  const [relay, setRelay] = useState(accountRelayUrl)
  const [devices, setDevices] = useState<Device[]>(() => {
    try {
      return JSON.parse(localStorage.getItem('account-devices') || '[]')
    } catch {
      return []
    }
  })
  const [endpoint, setEndpoint] = useState(
    () => localStorage.getItem('account-endpoint') || localStorage.getItem('account-host'),
  )
  const [clientStatus, setClientStatus] = useState<RelayClientStatus | null>(null)
  const [showInactive, setShowInactive] = useState(false)
  const [offline, setOffline] = useState(false)
  const [seenAt, setSeenAt] = useState(() => Number(localStorage.getItem('account-seen') || 0))
  const [message, setMessage] = useState('')
  const [busy, setBusy] = useState(false)
  const directoryRequest = useRef(0)
  const cancelRefresh = useCallback(() => {
    directoryRequest.current++
  }, [])
  const forget = useCallback(() => {
    cancelRefresh()
    localStorage.removeItem('account-devices')
    localStorage.removeItem('account-seen')
    localStorage.removeItem('account-user')
    localStorage.removeItem('account-host')
    useAppStore.setState({ accountWarning: null })
    localStorage.removeItem('account-endpoint')
    setRename(null)
    setEndpoint(null)
    setClientStatus(null)
    setSeenAt(0)
    setOffline(false)
    setShowInactive(false)
    setUser('')
    setDevices([])
  }, [cancelRefresh])
  const refresh = useCallback(async () => {
    const request = ++directoryRequest.current
    try {
      const [r, nextClientStatus] = await Promise.all([
        rpc<{ devices?: Device[]; localEndpoint?: string }>('list'),
        relayClientAvailable ? getRelayClientStatus().catch(() => null) : Promise.resolve(null),
      ])
      if (request !== directoryRequest.current) return
      const rows = r.devices ?? []
      const local = r.localEndpoint || localStorage.getItem('account-host')
      if (local) localStorage.setItem('account-endpoint', local)
      setEndpoint(local || localStorage.getItem('account-endpoint'))
      if (relayClientAvailable) setClientStatus(nextClientStatus)
      const seen = Date.now()
      setDevices(rows)
      setOffline(false)
      setSeenAt(seen)
      localStorage.setItem('account-devices', JSON.stringify(rows))
      localStorage.setItem('account-seen', String(seen))
      if (!rows.some((d) => d.endpoint === localStorage.getItem('account-host') && !d.revoked))
        localStorage.removeItem('account-host')
    } catch (e) {
      if (request !== directoryRequest.current) return
      if (/401|Sign in again/.test(String(e)))
        useAppStore.setState({ accountWarning: 'Sign in again' })
      else setOffline(true)
      throw e
    }
  }, [relayClientAvailable])
  useEffect(() => {
    if (user) void refresh().catch(() => {})
    return cancelRefresh
  }, [user, refresh, cancelRefresh])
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
  function submitAuth() {
    if (creating) {
      const error = validateAccountRegistration(login, password)
      if (error) {
        setMessage(error)
        return
      }
    }
    void run(creating ? 'Creating account…' : 'Signing in…', async () => {
      try {
        if (creating) {
          await rpc('createAccount', { username: login, password })
          setCreating(false)
        }
        await rpc('signin', { username: login, password })
      } catch (error) {
        throw accountAuthError(error)
      }
      useAppStore.setState({ accountWarning: null })
      setPassword('')
      if (user && login !== user) forget()
      localStorage.setItem('account-user', login)
      setUser(login)
      if (user === login) await refresh()
    })
  }

  function google(link = false) {
    void run('Waiting for Google…', async () => {
      const session = await rpc<{ username: string }>(link ? 'linkGoogle' : 'google')
      if (user && user !== session.username) forget()
      useAppStore.setState({ accountWarning: null })
      setPassword('')
      localStorage.setItem('account-user', session.username)
      setUser(session.username)
      if (user === session.username) await refresh()
    })
  }

  function toggleAuthMode() {
    setCreating(!creating)
    setPassword('')
    setMessage('')
  }

  const ownClient =
    relayClientAvailable && clientStatus?.registered
      ? devices.find((d) => d.endpoint === clientStatus.clientEndpointId)
      : undefined
  const ownHost = devices.find((d) => d.endpoint === endpoint)
  const own = ownClient ?? ownHost
  const ownIsClient = Boolean(ownClient)
  const others = devices.filter(
    (d) =>
      d.endpoint !== (own?.endpoint ?? endpoint) && d.endpoint !== clientStatus?.clientEndpointId,
  )
  const hidden = others.filter(inactive)
  const visible = others.filter((d) => !inactive(d))
  const register = (deviceName: string) =>
    void run('Registering…', async () => {
      const host = await rpc<{ endpoint: string }>('register', {
        name: deviceName,
        relay: accountRelayUrl(),
      })
      localStorage.setItem('account-host', host.endpoint)
      setEndpoint(host.endpoint)
      await refresh()
    })
  const registerAsClient = (deviceName: string) =>
    void run('Registering client…', async () => {
      const next = await registerRelayClient(origin(), deviceName, accountRelayUrl())
      localStorage.removeItem('account-host')
      setClientStatus(next)
      await refresh()
    })
  function deviceRow(d: Device) {
    const canPairAsClient =
      relayClientAvailable && clientStatus?.registered && d.role === 'host' && !d.revoked
    const isPairedHost = canPairAsClient && clientStatus?.approvedHostId === d.endpoint
    const isPendingHost = canPairAsClient && clientStatus?.pendingHostId === d.endpoint
    return (
      <Row key={d.endpoint} label={d.name} help={description(d, false, offline)}>
        {canPairAsClient &&
          (isPairedHost ? (
            <button type="button" className="btn-secondary" onClick={() => navigate('relay')}>
              Paired
            </button>
          ) : isPendingHost ? (
            <span className="text-[12px] text-text-secondary">Waiting for host approval…</span>
          ) : (
            <button
              type="button"
              className="btn-secondary"
              disabled={offline}
              onClick={() =>
                void run('Requesting pairing…', async () => {
                  const next = await requestRelayClientPairing(origin(), d.endpoint, d.name)
                  setClientStatus(next)
                })
              }
            >
              Request pairing
            </button>
          ))}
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
      </Row>
    )
  }
  const content = (
    <fieldset
      disabled={busy}
      className="account-pane min-w-0 max-w-[660px] text-[13px] [&_.group-label]:mx-0"
    >
      {(warning || offline || message) && (
        <div className="rounded-md bg-bg-elevated px-3 py-2" role="status">
          {warning && (
            <p>
              {expired
                ? `Your session ended. Sign in again to manage this ${localCopy.noun}.`
                : warning}
            </p>
          )}
          {offline && !expired && (
            <p>
              {!warning && 'Account service unavailable. '}
              {seenAt ? 'Devices last refreshed ' + relative(seenAt / 1000) + '.' : ''}
            </p>
          )}
          {message && !offline && message !== warning && <p>{message}</p>}
        </div>
      )}
      {user && !expired ? (
        <>
          <Group label="This device">
            {own ? (
              <Row label={own.name} help={description(own, true, offline)}>
                {!own.revoked && rename === null && (
                  <button
                    className="btn-secondary"
                    disabled={offline}
                    onClick={() => setRename(own.name)}
                  >
                    Rename
                  </button>
                )}
                {!own.revoked && ownIsClient && (
                  <button type="button" className="btn-secondary" onClick={() => navigate('relay')}>
                    Open Relay
                  </button>
                )}
                {!own.revoked && !ownIsClient && !localStorage.getItem('account-host') && (
                  <button
                    className="btn-secondary"
                    disabled={offline}
                    onClick={() => register(own.name)}
                  >
                    Verify this {localCopy.noun}
                  </button>
                )}
              </Row>
            ) : (
              <Row label={localCopy.platformLabel} help="Unregistered" layout="stacked">
                <form
                  className="flex flex-wrap items-stretch gap-2"
                  onSubmit={(e) => {
                    e.preventDefault()
                    register(name.trim())
                  }}
                >
                  <input
                    className="field min-w-0 flex-1"
                    aria-label="Device name"
                    required
                    value={name}
                    onChange={(e) => setNameDraft(e.target.value)}
                  />
                  <button className="btn-accent" disabled={offline || !name.trim()}>
                    Register this {localCopy.noun}
                  </button>
                  {relayClientAvailable && (
                    <button
                      type="button"
                      className="btn-secondary"
                      disabled={offline || !name.trim()}
                      onClick={() => registerAsClient(name.trim())}
                    >
                      Register as Relay Client
                    </button>
                  )}
                </form>
              </Row>
            )}
            {own && !own.revoked && rename !== null && (
              <Row>
                <form
                  className="flex flex-wrap items-stretch gap-2"
                  onSubmit={(e) => {
                    e.preventDefault()
                    void run('Renaming…', async () => {
                      await rpc('rename', { endpoint: own.endpoint, name: rename.trim() })
                      setRename(null)
                      await refresh()
                    })
                  }}
                >
                  <input
                    className="field min-w-0 flex-1"
                    aria-label="New device name"
                    required
                    maxLength={80}
                    value={rename}
                    onChange={(e) => setRename(e.target.value)}
                  />
                  <button className="btn-accent" disabled={offline || !rename.trim()}>
                    Save name
                  </button>
                  <button className="btn-secondary" type="button" onClick={() => setRename(null)}>
                    Cancel
                  </button>
                </form>
              </Row>
            )}
          </Group>
          <Group
            label="Other devices"
            actions={
              <button
                className="btn-secondary normal-case text-[12px] font-normal tracking-normal"
                onClick={() => void run('Refreshing…', refresh)}
              >
                Refresh devices
              </button>
            }
          >
            {visible.map(deviceRow)}
            {!visible.length && <Row help="No other active devices" />}
            {hidden.length > 0 && (
              <Row>
                <button
                  className="text-text-secondary"
                  aria-expanded={showInactive}
                  onClick={() => setShowInactive(!showInactive)}
                >
                  {showInactive ? '▾' : '▸'} Inactive or revoked ({hidden.length})
                </button>
              </Row>
            )}
            {showInactive && hidden.map(deviceRow)}
          </Group>
        </>
      ) : (
        <form
          className="mt-[22px] first:mt-0"
          onSubmit={(e) => {
            e.preventDefault()
            submitAuth()
          }}
        >
          <Group label={creating ? 'Create account' : 'Sign in'}>
            <Row label="Username" htmlFor="account-username" layout="wide">
              <input
                id="account-username"
                className="field w-full"
                autoComplete="username"
                required
                value={login}
                onChange={(e) => setLogin(e.target.value)}
              />
            </Row>
            <Row label="Password" htmlFor="account-password" layout="wide">
              <input
                id="account-password"
                className="field w-full"
                type="password"
                autoComplete={creating ? 'new-password' : 'current-password'}
                required
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
            </Row>
            <Row>
              <div className="flex flex-wrap gap-2">
                <button type="button" className="btn-secondary" onClick={() => google()}>
                  {creating ? 'Continue with Google' : 'Sign in with Google'}
                </button>
                <button className="btn-accent">
                  {creating ? 'Create account' : expired ? 'Sign in again' : 'Sign in to Koelony'}
                </button>
                <button type="button" className="btn-secondary" onClick={toggleAuthMode}>
                  {creating ? 'Back to sign in' : 'Create account'}
                </button>
              </div>
            </Row>
          </Group>
        </form>
      )}
      <details className="mt-[22px]">
        <summary className="cursor-pointer text-text-secondary">Advanced</summary>
        <Group>
          <Row label="API URL" htmlFor="account-api" layout="wide">
            <input
              className="field w-full"
              id="account-api"
              value={api}
              onChange={(e) => setApi(e.target.value)}
            />
          </Row>
          <Row label="Relay URL" htmlFor="account-relay" layout="wide">
            <input
              className="field w-full"
              id="account-relay"
              value={relay}
              onChange={(e) => setRelay(e.target.value)}
            />
          </Row>
          <Row>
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
          </Row>
        </Group>
      </details>
      {user && !expired && (
        <button className="btn-secondary" onClick={() => google(true)}>
          Link Google account
        </button>
      )}
      {user && !expired && (
        <button
          className="btn-secondary mt-[22px]"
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
      )}
    </fieldset>
  )

  return (
    <PageFrame title="Account" subtitle={user && !expired ? 'Signed in as ' + user : undefined}>
      {content}
    </PageFrame>
  )
}
export function AccountRelay() {
  const { navigate } = useRoute()
  const available = useAppStore((s) => s.platformCapabilities?.accountDev)
  const [requests, setRequests] = useState<Pending[]>([])
  const [approvedClients, setApprovedClients] = useState<ApprovedCloudClient[]>([])
  const [cloudRunning, setCloudRunning] = useState(false)
  const [directory, setDirectory] = useState<Device[]>([])
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState('')
  const warning = useAppStore((s) => s.accountWarning)
  const user = username()
  const connected = Boolean(user) && warning !== 'Sign in again'
  const activeRef = useRef(true)

  const refresh = useCallback(async () => {
    if (!available || !connected) return
    const savedHost = localStorage.getItem('account-host')
    let status: AccountHostStatus | null = null
    try {
      status = await rpc<AccountHostStatus>('status')
    } catch (e) {
      if (!activeRef.current) return
      if (savedHost) setError(String(e))
      return
    }
    if (!activeRef.current) return
    const hostEndpoint = status?.hostEndpoint || savedHost
    if (status?.hostEndpoint) {
      localStorage.setItem('account-host', status.hostEndpoint)
    }
    setApprovedClients(status?.approvedClients ?? [])
    setCloudRunning(Boolean(status?.cloudRunning))
    if (!hostEndpoint) {
      setRequests([])
      setError('')
      return
    }
    try {
      const [pendingResult, listResult] = await Promise.all([
        rpc<{ requests?: Pending[] }>('pending'),
        rpc<{ devices?: Device[] }>('list').catch(() => null),
      ])
      if (!activeRef.current) return
      setRequests(pendingResult.requests ?? [])
      if (listResult?.devices) setDirectory(listResult.devices)
      setError('')
    } catch (e) {
      if (activeRef.current) setError(String(e))
    }
  }, [available, connected])

  useEffect(() => {
    activeRef.current = true
    if (!available || !connected) return
    void refresh()
    const timer = setInterval(() => void refresh(), 5000)
    return () => {
      activeRef.current = false
      clearInterval(timer)
    }
  }, [available, connected, user, refresh])

  if (!available) return null

  const directoryByEndpoint = new Map(directory.map((device) => [device.endpoint, device]))

  async function decide(action: string, id: string) {
    setBusy(true)
    setError('')
    try {
      await rpc(action, {
        id,
        relay: accountRelayUrl(),
      })
      setRequests((rows) => rows.filter((row) => row.id !== id))
      await refresh()
    } catch (e) {
      setError(String(e))
    } finally {
      if (activeRef.current) setBusy(false)
    }
  }

  async function revoke(label: string, endpoint: string) {
    if (!window.confirm('Revoke ' + label + '?')) return
    setBusy(true)
    setError('')
    try {
      await rpc('revoke', { endpoint })
      await refresh()
    } catch (e) {
      setError(String(e))
    } finally {
      if (activeRef.current) setBusy(false)
    }
  }

  return (
    <Group label="Koel Cloud" flush className="account-relay [&_.group-label]:mx-0">
      <Row
        label={connected ? 'Koel Cloud connected' : 'Use Koel Cloud for seamless relay'}
        help={
          warning ||
          (connected ? 'Manage your connected devices.' : 'Connect your devices from anywhere.')
        }
      >
        <button type="button" className="btn-secondary" onClick={() => navigate('account')}>
          {connected ? 'Manage account' : 'Open Account'}
        </button>
      </Row>
      {connected &&
        requests.map((r) => {
          const device = directoryByEndpoint.get(r.client)
          return (
            <Row
              key={r.id}
              label={device?.name ? `Pairing request · ${device.name}` : 'Pairing request'}
              help={
                device ? (
                  <span>
                    {formatPlatform(device.platform, device.role)} ·{' '}
                    <code className="break-all" title={r.client}>
                      {r.client.slice(0, 12)}
                    </code>
                  </span>
                ) : (
                  <code className="break-all">{r.client}</code>
                )
              }
            >
              <button
                type="button"
                className="btn-accent"
                disabled={busy}
                onClick={() => void decide('approve', r.id)}
              >
                Approve
              </button>
              <button
                type="button"
                className="btn-secondary"
                disabled={busy}
                onClick={() => void decide('deny', r.id)}
              >
                Deny
              </button>
            </Row>
          )
        })}
      {connected &&
        approvedClients.map((client) => {
          const device = directoryByEndpoint.get(client.endpoint)
          const label = device?.name || 'Paired device'
          const stateLabel = client.validated
            ? cloudRunning
              ? 'Approved via Koel Cloud · Active'
              : 'Approved via Koel Cloud'
            : 'Approved via Koel Cloud · Validating…'
          return (
            <Row
              key={client.endpoint}
              label={label}
              help={
                <span className="flex flex-wrap items-center gap-x-1.5">
                  <span>{formatPlatform(device?.platform, device?.role ?? 'client')}</span>
                  <span>·</span>
                  <code title={client.endpoint}>{client.endpoint.slice(0, 12)}</code>
                  <span>·</span>
                  <span>{stateLabel}</span>
                </span>
              }
            >
              <button
                type="button"
                className="btn-secondary"
                disabled={busy}
                onClick={() => void revoke(label, client.endpoint)}
              >
                Revoke
              </button>
            </Row>
          )
        })}
      {error && (
        <Row>
          <p role="status">{error}</p>
        </Row>
      )}
    </Group>
  )
}
