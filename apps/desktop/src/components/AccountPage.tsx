import { cloudIntegrationEnabled } from '../lib/cloudIntegration'
import { ChevronRight, Cloud } from 'lucide-react'
import { useCallback, useEffect, useRef, useState } from 'react'
import { useTranslation } from 'react-i18next'
import type { TFunction } from 'i18next'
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
import { MembershipPanel } from './MembershipPanel'
import { CloudSignIn } from './CloudSignIn'
import { hostedError, hostedErrorMessage, selectCloudHost } from '../lib/hostedInference'

type Device = {
  endpoint: string
  name: string
  platform?: string
  role: string
  revoked?: boolean
  seen?: number
  path?: string
}
const DEVICE_TYPES: Record<string, string> = {
  windows: 'desktop',
  macos: 'desktop',
  linux: 'desktop',
  android: 'mobile',
  ios: 'mobile',
}

function formatPlatform(platform: string | undefined, role: string, t: TFunction): string {
  const kind =
    DEVICE_TYPES[platform?.trim().toLowerCase() ?? ''] ?? (role === 'host' ? 'desktop' : 'device')
  return t(`deviceRows.${kind}`)
}

const username = () => localStorage.getItem('account-user') || ''
const DAY = 86400
function relative(seconds: number, language: string) {
  const age = Math.max(0, Date.now() / 1000 - seconds)
  const [unit, scale] =
    age < 60
      ? (['second', 1] as const)
      : age < 3600
        ? (['minute', 60] as const)
        : age < DAY
          ? (['hour', 3600] as const)
          : (['day', DAY] as const)
  return new Intl.RelativeTimeFormat(language, { style: 'short' }).format(
    -Math.floor(age / scale),
    unit,
  )
}
function inactive(d: Device) {
  return d.revoked || !d.seen || Date.now() / 1000 - d.seen >= 30 * DAY
}
function description(d: Device, own: boolean, offline: boolean, t: TFunction, language: string) {
  const path: Record<string, string> = {
    lan: t('deviceRows.sameWifi'),
    tailscale: 'Tailscale',
    relay: t('deviceRows.relayTransport'),
  }
  const status = d.revoked
    ? t('deviceRows.revoked')
    : !d.seen
      ? ''
      : !offline && Date.now() / 1000 - d.seen < 60
        ? t('deviceRows.online')
        : t('deviceRows.lastSeen', { time: relative(d.seen, language) })
  return [
    formatPlatform(d.platform, d.role, t),
    own && !d.revoked && t('deviceRows.registered'),
    status,
    path[d.path || ''],
  ]
    .filter(Boolean)
    .join(' · ')
}
export function AccountPage() {
  const { t, i18n } = useTranslation()
  const language = i18n?.language ?? 'en'
  const agentTestLogin = import.meta.env.VITE_AGENT_TEST_LOGIN === '1'
  const warning = useAppStore((s) => s.accountWarning)
  const profile = useAppStore((s) => s.accountProfile)
  const relayClientAvailable = useAppStore((s) =>
    Boolean(
      cloudIntegrationEnabled() &&
      s.platformCapabilities?.relayDev &&
      s.platformCapabilities?.accountDev,
    ),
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
  const [deleteOpen, setDeleteOpen] = useState(false)
  const [deleted, setDeleted] = useState<'pending' | 'complete' | null>(null)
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
    useAppStore.setState({ accountWarning: null, accountUsage: null, accountProfile: null })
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
    if (user && !expired) void refresh().catch(() => {})
    return cancelRefresh
  }, [user, expired, refresh, cancelRefresh])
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

  async function finishSignIn(account: string) {
    // A refreshed session should not displace a device picked in Settings.
    let selectionError: string | undefined
    if (cloudIntegrationEnabled() && account && user !== account) {
      try {
        await selectCloudHost()
        useAppStore.setState({ chooseModelsAgain: false })
      } catch (error) {
        const problem = hostedError(error)
        if (problem.code === 'unauthenticated') {
          useAppStore.setState({ accountWarning: 'Sign in again' })
          return
        }
        // Sign-in succeeded even if the speech service is unavailable.
        selectionError = hostedErrorMessage(problem, t, language)
      }
    }
    if (username() !== account) return
    await enrollAfterSignIn()
    if (selectionError) throw selectionError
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
      useAppStore.setState({
        accountWarning: null,
        accountUsage: null,
        accountProfile: session ?? null,
      })
      setUser(login)
      await finishSignIn(login)
    })
  }

  function google(link = false) {
    void run('Waiting for Google…', async () => {
      const session = await rpc<AccountProfile>(link ? 'linkGoogle' : 'google')
      if (user && user !== session.username) forget()
      setPassword('')
      localStorage.setItem('account-user', session.username)
      useAppStore.setState({ accountWarning: null, accountUsage: null, accountProfile: session })
      setUser(session.username)
      if (link) await enrollAfterSignIn()
      else await finishSignIn(session.username)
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
    const action = d.revoked ? 'remove' : 'revoke'
    return (
      <Row key={d.endpoint} label={d.name} help={description(d, false, offline, t, language)}>
        <button
          className="btn-secondary"
          disabled={offline}
          onClick={() => {
            if (window.confirm(t(`deviceRows.${action}Confirm`, { device: d.name }))) {
              void run(t(d.revoked ? 'deviceRows.removing' : 'deviceRows.revoking'), async () => {
                await rpc(action, { endpoint: d.endpoint })
                await refresh()
              })
            }
          }}
        >
          {t(`deviceRows.${action}`)}
        </button>
      </Row>
    )
  }
  const signedIn = Boolean(user) && !expired
  const status = ((!expired && warning) || offline || message || deleted) && (
    <div className="cloud-card mb-4 px-3 py-2" role="status">
      {deleted && (
        <p>{t(deleted === 'pending' ? 'deviceRows.deletePending' : 'deviceRows.deleteDone')}</p>
      )}
      {warning && !expired && <p>{warning}</p>}
      {offline && !expired && (
        <p>
          {!warning && t('deviceRows.serviceUnavailable')}
          {seenAt ? t('deviceRows.refreshed', { time: relative(seenAt / 1000, language) }) : ''}
        </p>
      )}
      {message && !offline && message !== warning && <p>{message}</p>}
    </div>
  )
  const title = (
    <h1 className="page-title">
      {t('nav.account')} <span className="text-[0.8em] text-text-secondary">· Koelony Cloud</span>
    </h1>
  )

  if (!signedIn) {
    return (
      <PageFrame title={title}>
        <div className="account-pane account-sign-in-pane flex min-h-full flex-col justify-center py-4 text-[13px]">
          <fieldset disabled={busy} className="mx-auto min-w-0 w-full max-w-[380px]">
            {status}
            <CloudSignIn
              expired={expired}
              onClick={() => {
                setDeleted(null)
                google()
              }}
            />
            {agentTestLogin && (
              <form
                className="mt-[22px]"
                onSubmit={(e) => {
                  e.preventDefault()
                  submitAuth()
                }}
              >
                <Group label={t('deviceRows.testLogin')}>
                  <Row label={t('deviceRows.username')} htmlFor="account-username" layout="wide">
                    <input
                      id="account-username"
                      className="field w-full"
                      autoComplete="username"
                      required
                      value={login}
                      onChange={(e) => setLogin(e.target.value)}
                    />
                  </Row>
                  <Row label={t('deviceRows.password')} htmlFor="account-password" layout="wide">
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
                        {creating ? t('deviceRows.createTest') : t('deviceRows.passwordSignIn')}
                      </button>
                      <button className="btn-secondary" type="button" onClick={toggleAuthMode}>
                        {creating ? t('deviceRows.backToTest') : t('deviceRows.createTestMode')}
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
    <PageFrame
      title={title}
      subtitle={t('deviceRows.signedInAs', { account: accountLabel(user, profile, true) })}
    >
      <fieldset
        disabled={busy}
        className="account-pane min-w-0 max-w-[660px] text-[13px] [&_.group-label]:mx-0"
      >
        {status}
        {cloudIntegrationEnabled() && <MembershipPanel key={user} user={user} />}
        {(own?.revoked || message.includes('registered to another account')) && (
          <Group label={t('deviceRows.deviceKey')}>
            <Row help={t('deviceRows.localPairings')}>
              <button
                type="button"
                className="btn-secondary"
                onClick={() => {
                  if (window.confirm(t('deviceRows.keyConfirm'))) {
                    void run(t('deviceRows.creatingKey'), async () => {
                      await rpc('newAccountKey')
                      localStorage.removeItem('account-host')
                      localStorage.removeItem('account-endpoint')
                      setEndpoint(null)
                      await refresh()
                    })
                  }
                }}
              >
                Use a new Koelony Cloud device key
              </button>
            </Row>
          </Group>
        )}
        <Group label={t('deviceRows.thisDevice')}>
          {own ? (
            <Row label={own.name} help={description(own, true, offline, t, language)}>
              {!own.revoked && rename === null && (
                <button
                  className="btn-secondary"
                  disabled={offline}
                  onClick={() => setRename(registeredDeviceName(own.name) ?? name)}
                >
                  {t('deviceRows.rename')}
                </button>
              )}
              {!own.revoked && !clientStatus?.registered && (
                <button
                  className="btn-secondary"
                  disabled={offline}
                  onClick={() => register(registeredDeviceName(own.name) ?? name)}
                >
                  {t('deviceRows.verifyDevice')}
                </button>
              )}
            </Row>
          ) : (
            <Row label={t('deviceRows.unregistered')} layout="stacked">
              <form
                className="flex flex-wrap items-stretch gap-2"
                onSubmit={(e) => {
                  e.preventDefault()
                  register(name.trim())
                }}
              >
                <input
                  className="field min-w-0 flex-1"
                  aria-label={t('deviceRows.deviceName')}
                  required
                  value={name}
                  onChange={(e) => setNameDraft(e.target.value)}
                />
                <button className="btn-accent" disabled={offline || !name.trim()}>
                  {t('deviceRows.register')}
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
                  void run(t('deviceRows.renaming'), async () => {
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
                  aria-label={t('deviceRows.newDeviceName')}
                  required
                  maxLength={80}
                  value={rename}
                  onChange={(e) => setRename(e.target.value)}
                />
                <button className="btn-accent" disabled={offline || !rename.trim()}>
                  {t('deviceRows.saveName')}
                </button>
                <button className="btn-secondary" type="button" onClick={() => setRename(null)}>
                  {t('deviceRows.cancel')}
                </button>
              </form>
            </Row>
          )}
        </Group>
        <Group
          label={t('deviceRows.otherDevices')}
          actions={
            <button
              className="btn-secondary normal-case tracking-normal"
              onClick={() => void run(t('deviceRows.refreshing'), refresh)}
            >
              {t('deviceRows.refresh')}
            </button>
          }
        >
          {visible.map(deviceRow)}
          {!visible.length && <Row help={t('deviceRows.noOtherDevices')} />}
          {hidden.length > 0 && (
            <Row>
              <button
                className="text-text-secondary"
                aria-expanded={showInactive}
                onClick={() => setShowInactive(!showInactive)}
              >
                {showInactive ? '▾' : '▸'} {t('deviceRows.inactive', { count: hidden.length })}
              </button>
            </Row>
          )}
          {showInactive && hidden.map(deviceRow)}
        </Group>
        <div className="mt-[22px] flex flex-wrap gap-2">
          {agentTestLogin && (
            <button type="button" className="btn-secondary" onClick={() => google(true)}>
              {t('deviceRows.linkGoogle')}
            </button>
          )}
          <button
            type="button"
            className="btn-secondary"
            onClick={() =>
              void run(t('deviceRows.signingOut'), async () => {
                try {
                  await rpc('signout')
                } finally {
                  forget()
                }
              })
            }
          >
            {t('deviceRows.signOut')}
          </button>
          {cloudIntegrationEnabled() && (
            <button type="button" className="btn-secondary" onClick={() => setDeleteOpen(true)}>
              {t('deviceRows.deleteAccount')}
            </button>
          )}
        </div>
      </fieldset>
      {deleteOpen && (
        <DeleteAccountDialog
          onClose={() => setDeleteOpen(false)}
          onDeleted={(pending) => {
            setDeleteOpen(false)
            setDeleted(pending ? 'pending' : 'complete')
            forget()
          }}
        />
      )}
    </PageFrame>
  )
}

function DeleteAccountDialog({
  onClose,
  onDeleted,
}: {
  onClose: () => void
  onDeleted: (pending: boolean) => void
}) {
  const { t } = useTranslation()
  const dialog = useRef<HTMLDialogElement>(null)
  const [confirmation, setConfirmation] = useState('')
  const [busy, setBusy] = useState(false)
  const [failed, setFailed] = useState(false)
  const [cancelling, setCancelling] = useState(false)
  const attempt = useRef('')
  // While Google verification is pending, Cancel abandons that wait. Nothing is deleted yet,
  // and the challenge expires on its own. Once verified, the deletion request still finishes.
  const cancel = () => {
    if (!busy) return onClose()
    setCancelling(true)
    void rpc('cancelDeleteAccount', { attempt: attempt.current }).catch(() => {})
  }

  useEffect(() => {
    const element = dialog.current
    element?.showModal()
    return () => element?.close()
  }, [])

  return (
    <dialog
      ref={dialog}
      aria-labelledby="delete-account-title"
      className="m-auto w-[min(420px,calc(100%-48px))] rounded-2xl border border-hairline bg-bg-secondary p-5 text-text-primary shadow-2xl backdrop:bg-black/50"
      onCancel={(event) => {
        event.preventDefault()
        cancel()
      }}
    >
      <h2 id="delete-account-title" className="text-[17px] font-semibold">
        {t('deviceRows.deleteAccount')}
      </h2>
      <p className="mt-2 text-[13px] text-text-secondary">{t('deviceRows.deleteHelp')}</p>
      <form
        className="mt-4 space-y-3"
        onSubmit={async (event) => {
          event.preventDefault()
          if (busy || confirmation !== 'DELETE') return
          attempt.current = crypto.randomUUID()
          setBusy(true)
          setFailed(false)
          setCancelling(false)
          try {
            const result = await rpc<{ pending?: boolean }>('deleteAccount', {
              confirmation,
              attempt: attempt.current,
            })
            onDeleted(Boolean(result.pending))
          } catch (error) {
            if (error === 'cancelled') return onClose()
            setBusy(false)
            setFailed(true)
          }
        }}
      >
        <label className="block text-[13px]" htmlFor="delete-account-confirmation">
          {t('deviceRows.deleteType')}
        </label>
        <input
          id="delete-account-confirmation"
          className="field w-full"
          value={confirmation}
          onChange={(event) => setConfirmation(event.target.value)}
          disabled={busy}
          autoComplete="off"
          spellCheck={false}
        />
        {failed && (
          <p role="alert" className="text-[13px] text-error">
            {t('deviceRows.deleteError')}
          </p>
        )}
        <div className="flex justify-end gap-2">
          <button type="button" className="btn-secondary" disabled={cancelling} onClick={cancel}>
            {t('deviceRows.cancel')}
          </button>
          <button
            type="submit"
            className="btn-secondary text-error"
            disabled={busy || confirmation !== 'DELETE'}
          >
            {t(busy ? 'deviceRows.deleteWaiting' : 'deviceRows.deleteVerify')}
          </button>
        </div>
      </form>
    </dialog>
  )
}

export function AccountRelay() {
  const { t } = useTranslation()
  const { navigate } = useRoute()
  const available = useAppStore(
    (s) => cloudIntegrationEnabled() && s.platformCapabilities?.accountDev,
  )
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
            {t('deviceRows.cloud')} ·{' '}
            {warning === 'Offline' ? (
              t('relayClient.offline')
            ) : (
              <>
                {t('deviceRows.connected')} · <bdi>{accountLabel(user, profile)}</bdi>
              </>
            )}
          </>
        ) : (
          t(warning === 'Sign in again' ? 'deviceRows.cloudSignInAgain' : 'deviceRows.cloudSignIn')
        )}
      </span>
      <ChevronRight size={16} aria-hidden="true" />
    </button>
  )
}
