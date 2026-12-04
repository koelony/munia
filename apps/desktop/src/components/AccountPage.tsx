import { ChevronRight, Cloud } from 'lucide-react'
import { useCallback, useEffect, useRef, useState } from 'react'
import { useRoute } from '../lib/router'
import {
  accountAuthError,
  accountLabel,
  accountRelayUrl,
  enrollSignedInDevice,
  accountRpc as rpc,
  registeredDeviceName,
  rememberAccountDeviceName,
  savedAccountDeviceName,
  validateAccountRegistration,
  type AccountProfile,
} from '../lib/cloudAccount'
import { getRelayClientStatus, type RelayClientStatus } from '../lib/relayClient'
import { useAppStore } from '../stores/appStore'
import { Group, Row } from './ui/Group'
import { PageFrame } from './PageFrame'
import { GoogleSignInButton } from './ui/GoogleSignInButton'

type Device = {
  endpoint: string
  name: string
  platform?: string
  role: string
  revoked?: boolean
  seen?: number
  path?: string
}
type ApprovedCloudClient = {
  endpoint: string
  pairingId: string
  validated: boolean
}
type AccountHostStatus = {
  warning?: string | null
  expired?: boolean
  hostEndpoint?: string | null
  cloudRelay?: boolean
  cloudDirect?: boolean
  approvedClients?: ApprovedCloudClient[]
}

const DEVICE_TYPES: Record<string, string> = {
  windows: 'Desktop',
  macos: 'Desktop',
  linux: 'Desktop',
  android: 'Mobile',
  ios: 'Mobile',
}

function formatPlatform(platform: string | undefined, role: string): string {
  return (
    DEVICE_TYPES[platform?.trim().toLowerCase() ?? ''] ?? (role === 'host' ? 'Desktop' : 'Device')
  )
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
  const agentTestLogin = import.meta.env.VITE_AGENT_TEST_LOGIN === '1'
  const warning = useAppStore((s) => s.accountWarning)
  const profile = useAppStore((s) => s.accountProfile)
  const relayClientAvailable = useAppStore((s) =>
    Boolean(s.platformCapabilities?.relayDev && s.platformCapabilities?.accountDev),
  )
  const expired = warning === 'Sign in again'
  const [user, setUser] = useState(username)
  const [login, setLogin] = useState(username)
  const [password, setPassword] = useState('')
  const [creating, setCreating] = useState(false)
  const [nameDraft, setNameDraft] = useState<string | null>(null)
  const defaultDeviceName = useAppStore((s) => s.platformCapabilities?.defaultDeviceName)
  const name = nameDraft ?? savedAccountDeviceName() ?? defaultDeviceName ?? 'This device'
  const [rename, setRename] = useState<string | null>(null)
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
    useAppStore.setState({ accountWarning: null, accountProfile: null })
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
  async function enrollAfterSignIn() {
    const result = await enrollSignedInDevice(name)
    rememberAccountDeviceName(name)
    localStorage.setItem('account-host', result.endpoint)
    setEndpoint(result.endpoint)
    await refresh()
  }

  function submitAuth() {
    if (!agentTestLogin) return
    if (creating) {
      const error = validateAccountRegistration(login, password)
      if (error) {
        setMessage(error)
        return
      }
    }
    void run(creating ? 'Creating account…' : 'Signing in…', async () => {
      let session: AccountProfile | undefined
      try {
        if (creating) {
          await rpc('createAccount', { username: login, password })
          setCreating(false)
        }
        session = await rpc<AccountProfile>('signin', { username: login, password })
      } catch (error) {
        throw accountAuthError(error)
      }
      setPassword('')
      if (user && login !== user) forget()
      localStorage.setItem('account-user', login)
      useAppStore.setState({ accountWarning: null, accountProfile: session ?? null })
      setUser(login)
      await enrollAfterSignIn()
    })
  }

  function google(link = false) {
    void run('Waiting for Google…', async () => {
      const session = await rpc<AccountProfile>(link ? 'linkGoogle' : 'google')
      if (user && user !== session.username) forget()
      setPassword('')
      localStorage.setItem('account-user', session.username)
      useAppStore.setState({ accountWarning: null, accountProfile: session })
      setUser(session.username)
      await enrollAfterSignIn()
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
      rememberAccountDeviceName(deviceName)
      localStorage.setItem('account-host', host.endpoint)
      setEndpoint(host.endpoint)
      await refresh()
    })
  function deviceRow(d: Device) {
    const action = d.revoked ? 'Remove' : 'Revoke'
    return (
      <Row key={d.endpoint} label={d.name} help={description(d, false, offline)}>
        <button
          className="btn-secondary"
          disabled={offline}
          onClick={() => {
            if (window.confirm(`${action} ${d.name}?`)) {
              void run(d.revoked ? 'Removing…' : 'Revoking…', async () => {
                await rpc(action.toLowerCase(), { endpoint: d.endpoint })
                await refresh()
              })
            }
          }}
        >
          {action}
        </button>
      </Row>
    )
  }
  const signedIn = Boolean(user) && !expired
  const status = (warning || offline || message) && (
    <div className="cloud-card mb-4 px-3 py-2" role="status">
      {warning && (
        <p>{expired ? 'Your session ended. Sign in again to manage this device.' : warning}</p>
      )}
      {offline && !expired && (
        <p>
          {!warning && 'Account service unavailable. '}
          {seenAt ? 'Devices last refreshed ' + relative(seenAt / 1000) + '.' : ''}
        </p>
      )}
      {message && !offline && message !== warning && <p>{message}</p>}
    </div>
  )
  const title = (
    <h1 className="page-title">
      Account <span className="text-[0.8em] text-text-secondary">· Koel Cloud</span>
    </h1>
  )

  if (!signedIn) {
    return (
      <PageFrame title={title}>
        <div className="account-pane account-sign-in-pane flex min-h-full flex-col justify-center py-4 text-[13px]">
          <fieldset disabled={busy} className="mx-auto min-w-0 w-full max-w-[380px]">
            {status}
            <div className="cloud-card flex flex-col items-center gap-4 px-5 py-6 text-center">
              <p className="text-[15px] text-text-secondary">Connect your devices from anywhere</p>
              <GoogleSignInButton onClick={() => google()} />
            </div>
            {agentTestLogin && (
              <form
                className="mt-[22px]"
                onSubmit={(e) => {
                  e.preventDefault()
                  submitAuth()
                }}
              >
                <Group label="Test login (agents)">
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
                      <button className="btn-secondary">
                        {creating ? 'Create test account' : 'Sign in with password'}
                      </button>
                      <button className="btn-secondary" type="button" onClick={toggleAuthMode}>
                        {creating ? 'Back to test sign-in' : 'Create a test account'}
                      </button>
                    </div>
                  </Row>
                </Group>
              </form>
            )}
          </fieldset>
        </div>
      </PageFrame>
    )
  }

  return (
    <PageFrame title={title} subtitle={`Signed in as ${accountLabel(user, profile, true)}`}>
      <fieldset
        disabled={busy}
        className="account-pane min-w-0 max-w-[660px] text-[13px] [&_.group-label]:mx-0"
      >
        {status}
        {(own?.revoked || message.includes('registered to another account')) && (
          <Group label="Device key">
            <Row help="Local pairings stay available when you create a new Koel Cloud key.">
              <button
                type="button"
                className="btn-secondary"
                onClick={() => {
                  if (window.confirm('Create a new Koel Cloud device key?')) {
                    void run('Creating device key…', async () => {
                      await rpc('newAccountKey')
                      localStorage.removeItem('account-host')
                      localStorage.removeItem('account-endpoint')
                      setEndpoint(null)
                      await refresh()
                    })
                  }
                }}
              >
                Use a new Koel Cloud device key
              </button>
            </Row>
          </Group>
        )}
        <Group label="This device">
          {own ? (
            <Row label={own.name} help={description(own, true, offline)}>
              {!own.revoked && rename === null && (
                <button
                  className="btn-secondary"
                  disabled={offline}
                  onClick={() => setRename(registeredDeviceName(own.name) ?? name)}
                >
                  Rename
                </button>
              )}
              {!own.revoked && !clientStatus?.registered && (
                <button
                  className="btn-secondary"
                  disabled={offline}
                  onClick={() => register(registeredDeviceName(own.name) ?? name)}
                >
                  Verify this device
                </button>
              )}
            </Row>
          ) : (
            <Row label="Unregistered" layout="stacked">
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
                  Register this device
                </button>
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
                    const deviceName = rename.trim()
                    await rpc('rename', { endpoint: own.endpoint, name: deviceName })
                    rememberAccountDeviceName(deviceName)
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
              className="btn-secondary normal-case tracking-normal"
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
        <div className="mt-[22px] flex flex-wrap gap-2">
          <button type="button" className="btn-secondary" onClick={() => google(true)}>
            Link Google account
          </button>
          <button
            type="button"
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
        </div>
      </fieldset>
    </PageFrame>
  )
}
export function AccountRelay() {
  const { navigate } = useRoute()
  const available = useAppStore((s) => s.platformCapabilities?.accountDev)
  const warning = useAppStore((s) => s.accountWarning)
  const profile = useAppStore((s) => s.accountProfile)
  const user = username()
  if (!available) return null
  const connected = Boolean(user) && warning !== 'Sign in again'
  return (
    <button
      type="button"
      className="cloud-card cloud-account-link"
      onClick={() => navigate('account')}
    >
      <Cloud size={18} aria-hidden="true" />
      <span className="min-w-0 flex-1 break-words">
        {connected ? (
          <>
            Koel Cloud ·{' '}
            {warning === 'Offline' ? (
              'Offline'
            ) : (
              <>
                Connected · <bdi>{accountLabel(user, profile)}</bdi>
              </>
            )}
          </>
        ) : (
          'Koel Cloud · Sign in'
        )}
      </span>
      <ChevronRight size={16} aria-hidden="true" />
    </button>
  )
}

export function AccountHostDevices() {
  const available = useAppStore((s) => s.platformCapabilities?.accountDev)
  const signedIn = Boolean(username())
  const [devices, setDevices] = useState<Device[]>([])
  const [paths, setPaths] = useState('')
  const [offline, setOffline] = useState(false)

  useEffect(() => {
    if (!available || !signedIn) return
    let current = true
    let timer: number
    async function refresh() {
      try {
        const [status, list] = await Promise.all([
          rpc<AccountHostStatus>('status'),
          rpc<{ devices?: Device[] }>('list'),
        ])
        if (!current) return
        setPaths(
          [status.cloudDirect && 'Local network', status.cloudRelay && 'Koelony relay']
            .filter(Boolean)
            .join(' · '),
        )
        setOffline(status.warning === 'Offline')
        const clients = new Set(
          status.approvedClients
            ?.filter((device) => device.validated)
            .map((device) => device.endpoint),
        )
        setDevices(
          list.devices?.filter((device) => clients.has(device.endpoint) && !device.revoked) ?? [],
        )
      } catch {
        if (current) {
          setOffline(true)
          setPaths('')
          setDevices([])
        }
      } finally {
        if (current) timer = window.setTimeout(() => void refresh(), 3500)
      }
    }
    void refresh()
    return () => {
      current = false
      window.clearTimeout(timer)
    }
  }, [available, signedIn])

  if (!available || !signedIn) return null

  return (
    <Group label="Koel Cloud">
      <Row help={offline ? 'Offline' : paths || 'Waiting for devices to connect'} />
      {devices.map((device) => (
        <Row key={device.endpoint} label={device.name} help="Account device" />
      ))}
    </Group>
  )
}
